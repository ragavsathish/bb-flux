(ns bb-flux.scheduled-user-jobs-test
  "Slice 05 acceptance tests (@item-05-001..@item-05-006):
   Declarative unprivileged user background jobs (:launch-agent) with deterministic XML plist
   rendering (zero raw markup in catalog), idempotent reload-on-change, automatic orphan unload
   & deletion, pre-flight safety guards, and non-mutating check preview."
  (:require [babashka.fs :as fs]
            [babashka.process :as proc]
            [bb-flux.core :as core]
            [bb-flux.shell :as shell]
            [clojure.string :as str]
            [clojure.test :refer [deftest is testing]]))

(defn- make-fake-launchctl []
  (let [loaded (atom #{})
        events (atom [])]
    {:loaded loaded
     :events events
     :fn (fn [action label plist-path]
           (swap! events conj [action label plist-path])
           (case action
             :loaded?   (contains? @loaded label)
             :bootout   (do (swap! loaded disj label) {:ok? true})
             :bootstrap (do (swap! loaded conj label) {:ok? true})))}))

(defn- valid-plist-xml? [plist-path]
  (let [r @(proc/process ["python3" "-c"
                          "import plistlib, sys; d = plistlib.load(open(sys.argv[1], 'rb')); assert d['Label'] and d['ProgramArguments']"
                          plist-path]
                         {:out :string :err :string})]
    (zero? (:exit r))))

(defn- with-tmp-home [f]
  (let [root (str (fs/create-temp-dir {:prefix "bb-flux-s05-"}))
        home (str (fs/path root "home"))
        repo (str (fs/path root "repo"))]
    (fs/create-dirs home)
    (fs/create-dirs repo)
    (try
      (f {:root root :home home :repo repo})
      (finally
        (fs/delete-tree root)))))

(deftest ^{:items ["item-05-001"]}
  t-05-001-declarative-job-renders-and-registers-once
  (testing "@item-05-001: declarative 30-min notification :launch-agent renders valid Apple plist XML and registers once"
    (with-tmp-home
      (fn [{:keys [home repo]}]
        (let [{:keys [loaded events] lfn :fn} (make-fake-launchctl)
              cat (core/catalog
                    (core/vars {:notify-title "Break" :notify-message "Stretch & hydrate"})
                    (core/profile :workstation
                      (core/launch-agent
                        "com.bb-flux.notify-30m"
                        ["/usr/bin/osascript" "-e" "display notification \"{{notify-message}}\" with title \"{{notify-title}}\""]
                        :interval 1800
                        :run-at-load false
                        :env {"LANG" "en_US.UTF-8"})))
              r   (shell/reconcile! {:home-dir home :repo-dir repo :profile :workstation
                                     :launchctl-fn lfn
                                     :sync-fn (fn [_] {:ok? true :rev "s5-r1" :catalog cat})})
              pl  (shell/expand-path home "~/Library/LaunchAgents/com.bb-flux.notify-30m.plist")]
          (is (= 0 (:exit r)) (:output r))
          (is (= 1 (:jobs-applied r)))
          (is (fs/exists? pl))
          (is (valid-plist-xml? pl))
          (let [xml (slurp pl)]
            (is (str/includes? xml "<integer>1800</integer>"))
            (is (str/includes? xml "Stretch &amp; hydrate"))
            (is (str/includes? xml "Break"))
            (is (str/includes? xml "<key>RunAtLoad</key><false/>")))
          (is (contains? @loaded "com.bb-flux.notify-30m"))
          (is (= #{"com.bb-flux.notify-30m"} (get-in r [:status :job-inventory])))
          (is (= 1 (count (filter #(= :bootstrap (first %)) @events)))))))))

(deftest ^{:items ["item-05-002"]}
  t-05-002-repeat-reconcile-unchanged-job-is-strict-noop
  (testing "@item-05-002: forced repeat reconcile on unchanged loaded job performs 0 writes and 0 bootstrap/bootout calls"
    (with-tmp-home
      (fn [{:keys [home repo]}]
        (let [{:keys [events] lfn :fn} (make-fake-launchctl)
              cat (core/catalog
                    (core/profile :workstation
                      (core/launch-agent "com.bb-flux.notify-30m"
                                         ["/usr/bin/osascript" "-e" "display notification \"Ping\""]
                                         :interval 1800 :run-at-load false)))
              r1  (shell/reconcile! {:home-dir home :repo-dir repo :profile :workstation
                                     :launchctl-fn lfn
                                     :sync-fn (fn [_] {:ok? true :rev "s5-r1" :catalog cat})})
              _   (reset! events [])
              r2  (shell/reconcile! {:home-dir home :repo-dir repo :profile :workstation
                                     :force? true :launchctl-fn lfn
                                     :sync-fn (fn [_] {:ok? true :rev "s5-r1" :catalog cat})})]
          (is (= 0 (:exit r1) (:exit r2)))
          (is (= 0 (:writes r2)))
          (is (= 0 (:jobs-applied r2)))
          (is (empty? (filter #(#{:bootstrap :bootout} (first %)) @events))))))))

(deftest ^{:items ["item-05-003"]}
  t-05-003-updating-job-or-local-vars-reloads-cleanly
  (testing "@item-05-003: overriding local notification var or interval re-renders plist and bootout+bootstraps once"
    (with-tmp-home
      (fn [{:keys [home repo]}]
        (let [{:keys [events] lfn :fn} (make-fake-launchctl)
              paths (core/canonical-paths "bb-flux" home)
              cat1  (core/catalog
                      (core/vars {:notify-title "Check-in" :notify-message "Default 30m"})
                      (core/profile :workstation
                        (core/launch-agent "com.bb-flux.notify-30m"
                                           ["/usr/bin/osascript" "-e" "display notification \"{{notify-message}}\" with title \"{{notify-title}}\""]
                                           :interval 1800 :run-at-load false)))
              r1    (shell/reconcile! {:home-dir home :repo-dir repo :profile :workstation
                                       :launchctl-fn lfn
                                       :sync-fn (fn [_] {:ok? true :rev "s5-r1" :catalog cat1})})
              _     (shell/atomic-spit! (:vars-file paths) (pr-str {:notify-title "Focus" :notify-message "Stand up now"}))
              _     (reset! events [])
              r2    (shell/reconcile! {:home-dir home :repo-dir repo :profile :workstation
                                       :force? true :launchctl-fn lfn
                                       :sync-fn (fn [_] {:ok? true :rev "s5-r1" :catalog cat1})})
              pl    (shell/expand-path home "~/Library/LaunchAgents/com.bb-flux.notify-30m.plist")]
          (is (= 0 (:exit r1) (:exit r2)))
          (is (= 1 (:jobs-applied r2)))
          (is (str/includes? (slurp pl) "Stand up now"))
          (is (str/includes? (slurp pl) "Focus"))
          (is (= [:loaded? :bootout :bootstrap] (mapv first @events))))))))

(deftest ^{:items ["item-05-004"]}
  t-05-004-removing-job-or-switching-profile-unloads-and-prunes-only-managed
  (testing "@item-05-004: removing managed job or switching profile unloads & deletes only managed plist, preserving unmanaged job"
    (with-tmp-home
      (fn [{:keys [home repo]}]
        (let [{:keys [loaded events] lfn :fn} (make-fake-launchctl)
              unmanaged-pl (shell/expand-path home "~/Library/LaunchAgents/com.other.unmanaged.plist")
              managed-pl   (shell/expand-path home "~/Library/LaunchAgents/com.bb-flux.notify-30m.plist")
              _            (shell/atomic-spit! unmanaged-pl "<plist/>")
              _            (swap! loaded conj "com.other.unmanaged")
              cat          (core/catalog
                             (core/profile :workstation
                               (core/launch-agent "com.bb-flux.notify-30m"
                                                  ["/usr/bin/osascript" "-e" "display notification \"Hi\""]
                                                  :interval 1800 :run-at-load false)))
              r1           (shell/reconcile! {:home-dir home :repo-dir repo :profile :workstation
                                              :launchctl-fn lfn
                                              :sync-fn (fn [_] {:ok? true :rev "s5-r1" :catalog cat})})
              _            (reset! events [])
              ;; Switch profile to :compact where notify-30m is excluded
              r2           (shell/reconcile! {:home-dir home :repo-dir repo :profile :compact
                                              :launchctl-fn lfn
                                              :sync-fn (fn [_] {:ok? true :rev "s5-r1" :catalog cat})})]
          (is (= 0 (:exit r1) (:exit r2)))
          (is (= ["com.bb-flux.notify-30m"] (:pruned-jobs r2)))
          (is (not (fs/exists? managed-pl)))
          (is (not (contains? @loaded "com.bb-flux.notify-30m")))
          (is (fs/exists? unmanaged-pl))
          (is (contains? @loaded "com.other.unmanaged"))
          (is (= #{} (get-in r2 [:status :job-inventory])))
          (is (= [[:bootout "com.bb-flux.notify-30m" managed-pl]] @events)))))))

(deftest ^{:items ["item-05-005"]}
  t-05-005-preflight-refuses-unsafe-labels-schedules-paths-and-elevation
  (testing "@item-05-005: pre-flight refuses bad labels, empty programs, invalid schedules, home-escaping paths, and sudo wrappers"
    (with-tmp-home
      (fn [{:keys [home repo]}]
        (let [{:keys [events] lfn :fn} (make-fake-launchctl)
              bad-cases
              [[:refused-job-label (core/launch-agent "../escape" ["/usr/bin/true"] :interval 60)]
               [:refused-job-label (core/launch-agent "-flag" ["/usr/bin/true"] :interval 60)]
               [:refused-catalog   (core/launch-agent "com.ok.empty" [] :interval 60)]
               [:refused-catalog   (core/launch-agent "com.ok.zero" ["/usr/bin/true"] :interval 0)]
               [:refused-catalog   (core/launch-agent "com.ok.nosched" ["/usr/bin/true"])]
               [:refused-path      (core/launch-agent "com.ok.out" ["/usr/bin/true"] :interval 60 :stdout "/tmp/out.log")]
               [:refused-elevation (core/launch-agent "com.ok.sudo" ["/usr/bin/sudo" "/usr/bin/true"] :interval 60)]
               [:refused-elevation (core/launch-agent "com.ok.sudo2" ["/bin/sh" "-c" "sudo id"] :interval 60)]]]
          (doseq [[want-outcome res] bad-cases]
            (let [cat (core/catalog (core/profile :workstation res))
                  r   (shell/reconcile! {:home-dir home :repo-dir repo :profile :workstation
                                         :launchctl-fn lfn
                                         :sync-fn (fn [_] {:ok? true :rev "s5-bad" :catalog cat})})]
              (is (= 1 (:exit r)) (str "should refuse: " (:label res)))
              (is (= want-outcome (:outcome r)) (str "wrong outcome for: " (:label res) " -> " (:output r)))))
          (is (empty? @events) "launchctl must never be called when pre-flight refuses"))))))

(deftest ^{:items ["item-05-006"]}
  t-05-006-check-mode-previews-create-reload-and-unload-without-mutating
  (testing "@item-05-006: check mode previews CREATE, RELOAD, and UNLOAD without writing plists or calling launchctl"
    (with-tmp-home
      (fn [{:keys [home repo]}]
        (let [{:keys [events] lfn :fn} (make-fake-launchctl)
              cat1 (core/catalog
                     (core/profile :workstation
                       (core/launch-agent "com.bb-flux.keep" ["/usr/bin/true"] :interval 60)
                       (core/launch-agent "com.bb-flux.drop" ["/usr/bin/true"] :interval 60)))
              _    (shell/reconcile! {:home-dir home :repo-dir repo :profile :workstation
                                      :launchctl-fn lfn
                                      :sync-fn (fn [_] {:ok? true :rev "s5-r1" :catalog cat1})})
              _    (reset! events [])
              cat2 (core/catalog
                     (core/profile :workstation
                       (core/launch-agent "com.bb-flux.keep" ["/usr/bin/true"] :interval 1800)
                       (core/launch-agent "com.bb-flux.new"  ["/usr/bin/true"] :calendar {:hour 9 :minute 0})))
              chk  (shell/reconcile! {:home-dir home :repo-dir repo :profile :workstation
                                      :check? true :launchctl-fn lfn
                                      :sync-fn (fn [_] {:ok? true :rev "s5-r2" :catalog cat2})})]
          (is (= 0 (:exit chk)))
          (is (= :preview (:outcome chk)))
          (is (str/includes? (:output chk) "[RELOAD   ] launch-agent com.bb-flux.keep"))
          (is (str/includes? (:output chk) "[CREATE   ] launch-agent com.bb-flux.new"))
          (is (str/includes? (:output chk) "[UNLOAD   ] launch-agent com.bb-flux.drop"))
          (is (not (fs/exists? (shell/expand-path home "~/Library/LaunchAgents/com.bb-flux.new.plist"))))
          (is (fs/exists? (shell/expand-path home "~/Library/LaunchAgents/com.bb-flux.drop.plist")))
          (is (empty? @events) "check mode must never invoke launchctl"))))))

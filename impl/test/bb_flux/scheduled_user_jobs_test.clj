(ns bb-flux.scheduled-user-jobs-test
  "Slice 05 acceptance tests (@item-05-001..@item-05-006) implemented via the
   Kairos drop-in unit `units/pull.d/60-notify-30m.sh` (unprivileged macOS LaunchAgent):
   deterministic XML plist rendering, idempotent reload-on-change, automatic orphan unload
   & deletion via `prune`, pre-flight safety guards, and non-mutating check preview."
  (:require [babashka.fs :as fs]
            [babashka.process :as proc]
            [bb-flux.core :as core]
            [bb-flux.shell :as shell]
            [clojure.string :as str]
            [clojure.test :refer [deftest is testing]]))

(defn- repo-root []
  (let [cwd (fs/canonicalize (fs/cwd))]
    (if (fs/exists? (fs/path cwd "state.edn"))
      (str cwd)
      (str (fs/canonicalize (fs/path cwd ".."))))))

(defn- valid-plist-xml? [plist-path]
  (let [r @(proc/process ["python3" "-c"
                          "import plistlib, sys; d = plistlib.load(open(sys.argv[1], 'rb')); assert d['Label'] and d['ProgramArguments']"
                          plist-path]
                         {:out :string :err :string})]
    (zero? (:exit r))))

(defn- make-fake-launchctl-bin! [root]
  (let [fbin (str (fs/path root "fake-bin"))
        db   (str (fs/path root "launchctl.db"))
        log  (str (fs/path root "launchctl.log"))
        bin  (str (fs/path fbin "launchctl"))]
    (fs/create-dirs fbin)
    (spit db "")
    (spit log "")
    (spit bin
          (str "#!/usr/bin/env bash\n"
               "set -euo pipefail\n"
               "echo \"$*\" >> " log "\n"
               "DB=" db "\n"
               "case \"${1:-}\" in\n"
               "  print)\n"
               "    LBL=\"${2#gui/*/}\"\n"
               "    grep -qxF \"$LBL\" \"$DB\" && exit 0 || exit 113\n"
               "    ;;\n"
               "  bootstrap)\n"
               "    LBL=$(python3 -c 'import plistlib,sys; print(plistlib.load(open(sys.argv[1],\"rb\"))[\"Label\"])' \"$3\")\n"
               "    grep -qxF \"$LBL\" \"$DB\" || echo \"$LBL\" >> \"$DB\"\n"
               "    exit 0\n"
               "    ;;\n"
               "  bootout)\n"
               "    LBL=\"${2#gui/*/}\"\n"
               "    grep -vxF \"$LBL\" \"$DB\" > \"$DB.tmp\" || true\n"
               "    mv -f \"$DB.tmp\" \"$DB\"\n"
               "    exit 0\n"
               "    ;;\n"
               "  *) exit 1 ;;\n"
               "esac\n"))
    (fs/set-posix-file-permissions bin "rwxr-xr-x")
    {:fbin fbin :db db :log log
     :unit-fn (fn [u act env-map]
                (shell/run-unit! u act (assoc env-map "PATH" (str fbin ":" (System/getenv "PATH")))))}))

(defn- copy-notify-unit! [repo]
  (let [src (fs/path (repo-root) "units" "pull.d" "60-notify-30m.sh")
        dst (fs/path repo "units" "pull.d" "60-notify-30m.sh")]
    (fs/create-dirs (fs/parent dst))
    (fs/copy src dst {:replace-existing true})
    (fs/set-posix-file-permissions dst "rwxr-xr-x")
    (str dst)))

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
  (testing "@item-05-001: 60-notify-30m.sh unit renders valid Apple plist XML and registers once in launchctl"
    (with-tmp-home
      (fn [{:keys [root home repo]}]
        (copy-notify-unit! repo)
        (let [{:keys [db log unit-fn]} (make-fake-launchctl-bin! root)
              cat (core/catalog (core/vars {:notify-title "Break" :notify-message "Stretch & hydrate"}))
              r   (shell/reconcile! {:home-dir home :repo-dir repo :profile :workstation :os :darwin
                                     :unit-fn unit-fn
                                     :sync-fn (fn [_] {:ok? true :rev "s5-r1" :catalog cat})})
              pl  (shell/expand-path home "~/Library/LaunchAgents/com.bb-flux.notify-30m.plist")]
          (is (= 0 (:exit r)) (:output r))
          (is (= ["60-notify-30m.sh"] (:units-applied r)))
          (is (fs/exists? pl))
          (is (valid-plist-xml? pl))
          (let [xml (slurp pl)]
            (is (str/includes? xml "<integer>1800</integer>"))
            (is (str/includes? xml "Stretch &amp; hydrate"))
            (is (str/includes? xml "Break"))
            (is (str/includes? xml "<key>RunAtLoad</key><false/>")))
          (is (str/includes? (slurp db) "com.bb-flux.notify-30m"))
          (is (= #{"60-notify-30m.sh"} (get-in r [:status :unit-inventory])))
          (is (= 1 (count (filter #(str/starts-with? % "bootstrap ") (str/split-lines (slurp log)))))))))))

(deftest ^{:items ["item-05-002"]}
  t-05-002-repeat-reconcile-unchanged-job-is-strict-noop
  (testing "@item-05-002: forced repeat reconcile on unchanged loaded job performs 0 writes and 0 bootstrap/bootout calls"
    (with-tmp-home
      (fn [{:keys [root home repo]}]
        (copy-notify-unit! repo)
        (let [{:keys [log unit-fn]} (make-fake-launchctl-bin! root)
              cat (core/catalog (core/vars {:notify-title "Check-in" :notify-message "Ping"}))
              r1  (shell/reconcile! {:home-dir home :repo-dir repo :profile :workstation :os :darwin
                                     :unit-fn unit-fn
                                     :sync-fn (fn [_] {:ok? true :rev "s5-r1" :catalog cat})})
              _   (spit log "")
              r2  (shell/reconcile! {:home-dir home :repo-dir repo :profile :workstation :os :darwin
                                     :force? true :unit-fn unit-fn
                                     :sync-fn (fn [_] {:ok? true :rev "s5-r1" :catalog cat})})]
          (is (= 0 (:exit r1) (:exit r2)))
          (is (= 0 (:writes r2)))
          (is (empty? (:units-applied r2)))
          (is (= ["60-notify-30m.sh"] (:units-ok r2)))
          (is (empty? (filter #(or (str/starts-with? % "bootstrap ")
                                   (str/starts-with? % "bootout "))
                              (str/split-lines (slurp log))))))))))

(deftest ^{:items ["item-05-003"]}
  t-05-003-updating-job-or-local-vars-reloads-cleanly
  (testing "@item-05-003: overriding local notification var in vars.edn re-renders plist and bootout+bootstraps once"
    (with-tmp-home
      (fn [{:keys [root home repo]}]
        (copy-notify-unit! repo)
        (let [{:keys [log unit-fn]} (make-fake-launchctl-bin! root)
              paths (core/canonical-paths "bb-flux" home)
              cat1  (core/catalog (core/vars {:notify-title "Check-in" :notify-message "Default 30m"}))
              r1    (shell/reconcile! {:home-dir home :repo-dir repo :profile :workstation :os :darwin
                                       :unit-fn unit-fn
                                       :sync-fn (fn [_] {:ok? true :rev "s5-r1" :catalog cat1})})
              _     (shell/atomic-spit! (:vars-file paths) (pr-str {:notify-title "Focus" :notify-message "Stand up now"}))
              _     (spit log "")
              r2    (shell/reconcile! {:home-dir home :repo-dir repo :profile :workstation :os :darwin
                                       :force? true :unit-fn unit-fn
                                       :sync-fn (fn [_] {:ok? true :rev "s5-r1" :catalog cat1})})
              pl    (shell/expand-path home "~/Library/LaunchAgents/com.bb-flux.notify-30m.plist")
              ev    (str/split-lines (str/trim (slurp log)))]
          (is (= 0 (:exit r1) (:exit r2)))
          (is (= ["60-notify-30m.sh"] (:units-applied r2)))
          (is (str/includes? (slurp pl) "Stand up now"))
          (is (str/includes? (slurp pl) "Focus"))
          (is (= 1 (count (filter #(str/starts-with? % "bootout ") ev))))
          (is (= 1 (count (filter #(str/starts-with? % "bootstrap ") ev)))))))))

(deftest ^{:items ["item-05-004"]}
  t-05-004-removing-job-or-switching-profile-unloads-and-prunes-only-managed
  (testing "@item-05-004: switching profile invokes unit prune to unload & delete only managed plist, preserving unmanaged job"
    (with-tmp-home
      (fn [{:keys [root home repo]}]
        (copy-notify-unit! repo)
        (let [{:keys [db unit-fn]} (make-fake-launchctl-bin! root)
              unmanaged-pl (shell/expand-path home "~/Library/LaunchAgents/com.other.unmanaged.plist")
              managed-pl   (shell/expand-path home "~/Library/LaunchAgents/com.bb-flux.notify-30m.plist")
              _            (shell/atomic-spit! unmanaged-pl "<plist/>")
              _            (spit db "com.other.unmanaged\n")
              cat          (core/catalog (core/vars {:notify-title "Hi" :notify-message "Ping"}))
              r1           (shell/reconcile! {:home-dir home :repo-dir repo :profile :workstation :os :darwin
                                              :unit-fn unit-fn
                                              :sync-fn (fn [_] {:ok? true :rev "s5-r1" :catalog cat})})
              ;; Switch profile to :compact where 60-notify-30m.sh is excluded -> pruned!
              r2           (shell/reconcile! {:home-dir home :repo-dir repo :profile :compact :os :darwin
                                              :unit-fn unit-fn
                                              :sync-fn (fn [_] {:ok? true :rev "s5-r1" :catalog cat})})]
          (is (= 0 (:exit r1) (:exit r2)))
          (is (= ["60-notify-30m.sh"] (:pruned-units r2)))
          (is (not (fs/exists? managed-pl)))
          (is (not (str/includes? (slurp db) "com.bb-flux.notify-30m")))
          (is (fs/exists? unmanaged-pl))
          (is (str/includes? (slurp db) "com.other.unmanaged"))
          (is (= #{} (get-in r2 [:status :unit-inventory]))))))))

(deftest ^{:items ["item-05-005"]}
  t-05-005-preflight-refuses-unsafe-labels-schedules-paths-and-elevation
  (testing "@item-05-005: pre-flight refuses unsafe unit names, unresolved vars, and sudo/elevation wrappers in pull.d"
    (with-tmp-home
      (fn [{:keys [home repo]}]
        (let [ran (atom false)
              u-fn (fn [_ _ _] (reset! ran true) {:status :ok})
              bad-cases
              [[:refused-unit      (core/parse-unit-header "../escape.sh" "#!/usr/bin/env bash\nexit 0\n")]
               [:refused-unit      (core/parse-unit-header "-flag.sh" "#!/usr/bin/env bash\nexit 0\n")]
               [:refused-vars      (core/parse-unit-header "60-vars.sh" "#!/usr/bin/env bash\n# bb-flux-vars: missing-var\nexit 0\n")]
               [:refused-elevation (core/parse-unit-header "60-sudo.sh" "#!/usr/bin/env bash\n# bb-flux-sudo: true\nexit 0\n")]
               [:refused-elevation (core/parse-unit-header "60-sudo2.sh" "#!/usr/bin/env bash\nsudo launchctl load x\n")]]]
          (doseq [[want-outcome u] bad-cases]
            (let [r (shell/reconcile! {:home-dir home :repo-dir repo :profile :workstation :os :darwin
                                       :pull-units [u] :unit-fn u-fn
                                       :sync-fn (fn [_] {:ok? true :rev "s5-bad" :catalog (core/catalog)})})]
              (is (= 1 (:exit r)) (str "should refuse: " (:name u)))
              (is (= want-outcome (:outcome r)) (str "wrong outcome for: " (:name u) " -> " (:output r)))))
          (is (false? @ran) "unit-fn must never be called when pre-flight refuses"))))))

(deftest ^{:items ["item-05-006"]}
  t-05-006-check-mode-previews-create-reload-and-unload-without-mutating
  (testing "@item-05-006: check mode previews DRIFT (create/reload) and PRUNE (unload) without writing plists or mutating launchctl"
    (with-tmp-home
      (fn [{:keys [root home repo]}]
        (copy-notify-unit! repo)
        (let [{:keys [log unit-fn]} (make-fake-launchctl-bin! root)
              cat1 (core/catalog (core/vars {:notify-title "Check-in" :notify-message "v1"}))
              ;; Check on fresh machine previews DRIFT without creating plist or mutating launchctl
              chk0 (shell/reconcile! {:home-dir home :repo-dir repo :profile :workstation :os :darwin
                                      :check? true :unit-fn unit-fn
                                      :sync-fn (fn [_] {:ok? true :rev "s5-r1" :catalog cat1})})]
          (is (= 0 (:exit chk0)))
          (is (= :preview (:outcome chk0)))
          (is (str/includes? (:output chk0) "[DRIFT    ] unit         60-notify-30m.sh"))
          (is (not (fs/exists? (shell/expand-path home "~/Library/LaunchAgents/com.bb-flux.notify-30m.plist"))))
          (is (str/blank? (slurp log)))
          ;; Apply once, then preview reload (changed var) AND preview prune (profile switch)
          (shell/reconcile! {:home-dir home :repo-dir repo :profile :workstation :os :darwin
                             :unit-fn unit-fn
                             :sync-fn (fn [_] {:ok? true :rev "s5-r1" :catalog cat1})})
          (spit log "")
          (let [cat2 (core/catalog (core/vars {:notify-title "Check-in" :notify-message "v2"}))
                chk1 (shell/reconcile! {:home-dir home :repo-dir repo :profile :workstation :os :darwin
                                        :check? true :unit-fn unit-fn
                                        :sync-fn (fn [_] {:ok? true :rev "s5-r2" :catalog cat2})})
                chk2 (shell/reconcile! {:home-dir home :repo-dir repo :profile :compact :os :darwin
                                        :check? true :unit-fn unit-fn
                                        :sync-fn (fn [_] {:ok? true :rev "s5-r2" :catalog cat2})})]
            (is (= 0 (:exit chk1) (:exit chk2)))
            (is (str/includes? (:output chk1) "[DRIFT    ] unit         60-notify-30m.sh"))
            (is (str/includes? (:output chk2) "[PRUNE    ] unit         60-notify-30m.sh"))
            (is (fs/exists? (shell/expand-path home "~/Library/LaunchAgents/com.bb-flux.notify-30m.plist")))
            (is (not (str/includes? (slurp log) "bootstrap")))
            (is (not (str/includes? (slurp log) "bootout")))))))))

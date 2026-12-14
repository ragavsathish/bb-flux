(ns bb-flux.reconciliation-core-test
  "Acceptance suite covering all 18 Slice 01 scenarios (@item-01-001..@item-01-018)
   plus Clojure DSL composition, 0444 read-only file update, corrupt status, and D6 paths."
  (:require [babashka.fs :as fs]
            [babashka.process :as proc]
            [bb-flux.core :as core :refer [catalog file profile]]
            [bb-flux.shell :as shell]
            [clojure.string :as str]
            [clojure.test :refer [deftest is testing]])
  (:import [java.nio.channels FileChannel]
           [java.nio.file Paths StandardOpenOption]))

(defn- git! [dir & args]
  (let [r @(proc/process (into ["git"] args) {:dir (str dir) :out :string :err :string})]
    (when-not (zero? (:exit r))
      (throw (ex-info (str "git failed: " (str/join " " args) " -> " (:err r)) r)))
    (str/trim (:out r))))

(defn- make-env []
  (let [root   (fs/real-path (fs/create-temp-dir {:prefix "bb-flux-test-"}))
        home   (fs/path root "home")
        origin (fs/path root "origin.git")
        author (fs/path root "author")
        local  (fs/path home "bb-flux")]
    (fs/create-dirs home)
    (fs/create-dirs origin)
    (git! origin "init" "--bare" "-b" "main")
    (git! root "clone" (str origin) (str author))
    (git! author "config" "user.name" "Owner")
    (git! author "config" "user.email" "owner@example.test")
    (spit (str (fs/path author "state.edn")) (pr-str (catalog)))
    (git! author "add" "state.edn")
    (git! author "commit" "-m" "init")
    (git! author "push" "-u" "origin" "main")
    (git! home "clone" (str origin) (str local))
    (git! local "config" "user.name" "Machine")
    (git! local "config" "user.email" "machine@example.test")
    {:root root :home (str home) :author (str author) :local (str local)
     :opts {:fleet-name "bb-flux" :home-dir (str home) :repo-dir (str local)
            :profile :workstation :now-fn (constantly "2026-12-06T18:00:00Z")}}))

(defn- publish! [env cat-map msg]
  (spit (str (fs/path (:author env) "state.edn")) (pr-str cat-map))
  (git! (:author env) "add" "state.edn")
  (git! (:author env) "commit" "--allow-empty" "-m" msg)
  (git! (:author env) "push" "origin" "main")
  (git! (:author env) "rev-parse" "--short" "HEAD"))

(defmacro with-env [[sym] & body]
  `(let [~sym (make-env)]
     (try ~@body (finally (fs/delete-tree (:root ~sym))))))

(deftest clj-dsl-produces-plain-data
  (testing "Declarative Clojure DSL composes cleanly into plain EDN catalog maps"
    (let [c (catalog
              (profile #{:workstation :compact}
                (file "~/.config/aliases.sh" "alias ll='ls -la'\n" :id "aliases"))
              (profile :workstation
                (file "~/.config/editor.conf" "tab=2\n")))]
      (is (= 2 (count (:resources c))))
      (is (= #{:workstation :compact} (:profiles (first (:resources c)))))
      (is (= #{:workstation} (:profiles (second (:resources c))))))))

(deftest ^{:items ["item-01-001"]} item-01-001-fresh-machine-baseline
  (with-env [env]
    (let [{:keys [exit status output]} (shell/status! (:opts env))]
      (is (= 0 exit))
      (is (false? (:ready? status)))
      (is (false? (:suspended? status)))
      (is (= #{} (:inventory status)))
      (is (str/includes? output "REV: none"))
      (is (str/includes? output "MANAGED FILES: 0"))
      (is (str/includes? output "LAST: never"))
      (is (not (str/includes? output "ERROR:"))))))

(deftest ^{:items ["item-01-002"]} item-01-002-first-reconcile-bootstraps
  (with-env [env]
    (let [rev (publish! env (catalog (profile #{:workstation :compact}
                                       (file "~/.config/aliases.sh" "alias ll='ls -la'\n"))) "rev-101")
          res (shell/reconcile! (:opts env))
          p   (shell/expand-path (:home env) "~/.config/aliases.sh")]
      (is (= 0 (:exit res)))
      (is (= :reconciled (:outcome res)))
      (is (= "alias ll='ls -la'\n" (slurp p)))
      (is (true? (get-in res [:status :ready?])))
      (is (= rev (get-in res [:status :last-applied-rev]) (get-in res [:status :last-attempted-rev])))
      (is (= #{p} (get-in res [:status :inventory]))))))

(deftest ^{:items ["item-01-003"]} item-01-003-strict-idempotency
  (with-env [env]
    (publish! env (catalog (profile :workstation (file "~/.config/aliases.sh" "alias ll='ls -la'\n"))) "rev-101")
    (let [r1 (shell/reconcile! (assoc (:opts env) :force? true))
          r2 (shell/reconcile! (assoc (:opts env) :force? true))]
      (is (= 0 (:exit r1) (:exit r2)))
      (is (= 1 (:writes r1)))
      (is (= 0 (:writes r2))))))

(deftest ^{:items ["item-01-004"]} item-01-004-unchanged-revision-noop
  (with-env [env]
    (let [rev (publish! env (catalog (profile :workstation (file "~/.config/aliases.sh" "v1\n"))) "rev-101")
          _   (shell/reconcile! (:opts env))
          r2  (shell/reconcile! (:opts env))]
      (is (= 0 (:exit r2)))
      (is (= :no-op (:outcome r2)))
      (is (= 0 (:writes r2)))
      (is (str/includes? (:output r2) rev)))))

(deftest ^{:items ["item-01-005"]} item-01-005-force-repairs-drift
  (with-env [env]
    (let [rev (publish! env (catalog (profile :workstation (file "~/.config/aliases.sh" "v1\n"))) "rev-101")
          p   (shell/expand-path (:home env) "~/.config/aliases.sh")]
      (shell/reconcile! (:opts env))
      (spit p "manual-drift\n")
      (let [r2 (shell/reconcile! (assoc (:opts env) :force? true))]
        (is (= 0 (:exit r2)))
        (is (= "v1\n" (slurp p)))
        (is (= rev (get-in r2 [:status :last-applied-rev])))))))

(deftest ^{:items ["item-01-006"]} item-01-006-sync-failure-preserves-state
  (with-env [env]
    (let [rev1 (publish! env (catalog (profile :workstation (file "~/.config/aliases.sh" "v1\n"))) "rev-101")
          p    (shell/expand-path (:home env) "~/.config/aliases.sh")]
      (shell/reconcile! (:opts env))
      (spit (str (fs/path (:local env) "diverge.txt")) "conflict\n")
      (git! (:local env) "add" "diverge.txt")
      (git! (:local env) "commit" "-m" "local diverge")
      (publish! env (catalog) "rev-102")
      (let [r2 (shell/reconcile! (:opts env))]
        (is (= 1 (:exit r2)))
        (is (= :sync-failed (:outcome r2)))
        (is (false? (get-in r2 [:status :ready?])))
        (is (= rev1 (get-in r2 [:status :last-applied-rev]) (get-in r2 [:status :last-attempted-rev])))
        (is (= #{p} (get-in r2 [:status :inventory])))))))

(deftest ^{:items ["item-01-007"]} item-01-007-orphan-pruning-preserves-unmanaged
  (with-env [env]
    (let [p-keep (shell/expand-path (:home env) "~/.config/aliases.sh")
          p-drop (shell/expand-path (:home env) "~/.config/editor.conf")
          p-user (shell/expand-path (:home env) "~/.config/personal.txt")]
      (publish! env (catalog (profile :workstation
                               (file "~/.config/aliases.sh" "a\n")
                               (file "~/.config/editor.conf" "e\n"))) "rev-101")
      (shell/reconcile! (:opts env))
      (spit p-user "keep\n")
      (let [rev2 (publish! env (catalog (profile :workstation (file "~/.config/aliases.sh" "a\n"))) "rev-102")
            r2   (shell/reconcile! (:opts env))]
        (is (= 0 (:exit r2)))
        (is (not (fs/exists? p-drop)))
        (is (fs/exists? p-keep))
        (is (= "keep\n" (slurp p-user)))
        (is (= rev2 (get-in r2 [:status :last-applied-rev])))
        (is (= #{p-keep} (get-in r2 [:status :inventory])))))))

(deftest ^{:items ["item-01-008"]} item-01-008-profile-filtering
  (with-env [env]
    (publish! env (catalog (profile :workstation (file "~/.config/portable.conf" "1\n"))
                           (profile #{:workstation :compact} (file "~/.config/shared.env" "2\n"))) "rev-201")
    (let [r (shell/reconcile! (assoc (:opts env) :profile :compact))]
      (is (= 0 (:exit r)))
      (is (= #{(shell/expand-path (:home env) "~/.config/shared.env")} (get-in r [:status :inventory])))
      (is (not (fs/exists? (shell/expand-path (:home env) "~/.config/portable.conf")))))))

(deftest ^{:items ["item-01-009"]} item-01-009-suspended-skips-cleanly
  (with-env [env]
    (let [rev1   (publish! env (catalog (profile :workstation (file "~/.config/aliases.sh" "v1\n"))) "rev-101")
          _      (shell/reconcile! (:opts env))
          _      (shell/suspend! (:opts env) true)
          synced (atom false)
          r      (shell/reconcile! (assoc (:opts env) :sync-fn (fn [_] (reset! synced true) {:ok? true :rev "x"})))]
      (is (= 0 (:exit r)))
      (is (= :skipped-suspended (:outcome r)))
      (is (false? @synced))
      (is (= rev1 (get-in r [:status :last-applied-rev]))))))

(deftest ^{:items ["item-01-010"]} item-01-010-resume-preserves-status
  (with-env [env]
    (let [rev1 (publish! env (catalog (profile :workstation (file "~/.config/aliases.sh" "v1\n"))) "rev-101")]
      (shell/reconcile! (:opts env))
      (shell/suspend! (:opts env) true)
      (let [res (shell/suspend! (:opts env) false)]
        (is (false? (get-in res [:status :suspended?])))
        (is (true? (get-in res [:status :ready?])))
        (is (= rev1 (get-in res [:status :last-applied-rev])))))))

(deftest ^{:items ["item-01-011"]} item-01-011-force-while-suspended-keeps-suspended
  (with-env [env]
    (let [rev1 (publish! env (catalog (profile :workstation (file "~/.config/aliases.sh" "v1\n"))) "rev-101")
          p    (shell/expand-path (:home env) "~/.config/aliases.sh")]
      (shell/reconcile! (:opts env))
      (shell/suspend! (:opts env) true)
      (spit p "drift\n")
      (let [r (shell/reconcile! (assoc (:opts env) :force? true))]
        (is (= 0 (:exit r)))
        (is (= "v1\n" (slurp p)))
        (is (= rev1 (get-in r [:status :last-applied-rev])))
        (is (true? (get-in r [:status :suspended?])))))))

(deftest ^{:items ["item-01-012"]} item-01-012-partial-failure-journals-and-recovers
  (with-env [env]
    (let [rev1   (publish! env (catalog) "rev-101")
          _      (shell/reconcile! (:opts env))
          p-good (shell/expand-path (:home env) "~/.config/aliases.sh")
          p-bad  (shell/expand-path (:home env) "~/.config/broken-dir")]
      (fs/create-dirs p-bad)
      (let [rev2 (publish! env (catalog (profile :workstation
                                          (file "~/.config/aliases.sh" "a\n")
                                          (file "~/.config/broken-dir" "fail\n"))) "rev-102")
            r2   (shell/reconcile! (:opts env))]
        (is (= 1 (:exit r2)))
        (is (false? (get-in r2 [:status :ready?])))
        (is (= rev2 (get-in r2 [:status :last-attempted-rev])))
        (is (= rev1 (get-in r2 [:status :last-applied-rev])))
        (is (contains? (get-in r2 [:status :inventory]) p-good)))
      (let [rev3 (publish! env (catalog (profile :workstation (file "~/.config/aliases.sh" "a\n"))) "rev-103")
            r3   (shell/reconcile! (:opts env))]
        (is (= 0 (:exit r3)))
        (is (true? (get-in r3 [:status :ready?])))
        (is (= rev3 (get-in r3 [:status :last-applied-rev])))))))

(deftest ^{:items ["item-01-013"]} item-01-013-elevation-refused
  (with-env [env]
    (let [rev1 (publish! env (catalog) "rev-101")
          _    (shell/reconcile! (:opts env))
          rev2 (publish! env (catalog (profile :workstation
                                        (file "~/.config/normal.conf" "ok\n")
                                        (file "~/.config/priv.conf" "no\n" :requires-elevation true))) "rev-102")
          r2   (shell/reconcile! (:opts env))]
      (is (= 1 (:exit r2)))
      (is (= :refused-elevation (:outcome r2)))
      (is (not (fs/exists? (shell/expand-path (:home env) "~/.config/normal.conf"))))
      (is (= rev2 (get-in r2 [:status :last-attempted-rev])))
      (is (= rev1 (get-in r2 [:status :last-applied-rev]))))))

(deftest ^{:items ["item-01-014"]} item-01-014-check-mode-non-mutating-including-git-head-and-suspended
  (with-env [env]
    (let [p-a  (shell/expand-path (:home env) "~/.config/aliases.sh")
          p-e  (shell/expand-path (:home env) "~/.config/editor.conf")
          p-p  (shell/expand-path (:home env) "~/.config/prompt.sh")
          rev1 (publish! env (catalog (profile :workstation
                                        (file "~/.config/aliases.sh" "v1\n")
                                        (file "~/.config/editor.conf" "e\n"))) "rev-101")]
      (shell/reconcile! (:opts env))
      (shell/suspend! (:opts env) true) ;; check mode works read-only even while suspended (S3)
      (publish! env (catalog (profile :workstation
                               (file "~/.config/aliases.sh" "v2\n")
                               (file "~/.config/prompt.sh" "p\n"))) "rev-102")
      (let [r (shell/reconcile! (assoc (:opts env) :check? true))]
        (is (= 0 (:exit r)))
        (is (= :preview (:outcome r)))
        (is (= [p-p] (mapv :path (get-in r [:plan :creates]))))
        (is (= [p-a] (mapv :path (get-in r [:plan :updates]))))
        (is (= [p-e] (get-in r [:plan :prunes])))
        (is (fs/exists? p-e))
        (is (not (fs/exists? p-p)))
        (is (= "v1\n" (slurp p-a)))
        ;; Local git HEAD must NOT advance in check mode (S3)
        (is (= rev1 (git! (:local env) "rev-parse" "--short" "HEAD")))
        (is (= rev1 (get-in (shell/status! (:opts env)) [:status :last-applied-rev])))))))

(deftest ^{:items ["item-01-015"]} item-01-015-status-summary-format
  (let [[l1 l2] (str/split-lines
                  (core/format-status {:ready? false :suspended? false :last-applied-rev "rev-101"
                                       :inventory #{"/a" "/b"} :last-reconcile "2026-12-06T18:00:00Z"
                                       :error "target path not writable"}))]
    (is (str/includes? l1 "READY: false"))
    (is (str/includes? l1 "REV: rev-101"))
    (is (str/includes? l1 "MANAGED FILES: 2"))
    (is (= "ERROR: target path not writable" l2))))

(deftest ^{:items ["item-01-016"]} item-01-016-single-flight-lock
  (with-env [env]
    (let [{:keys [lock-file]} (shell/resolve-opts (:opts env))]
      (fs/create-dirs (fs/parent lock-file))
      (with-open [ch (FileChannel/open (Paths/get lock-file (into-array String []))
                                       (into-array StandardOpenOption [StandardOpenOption/CREATE StandardOpenOption/WRITE]))]
        (is (some? (.tryLock ch)))
        (let [r (shell/reconcile! (:opts env))]
          (is (= 0 (:exit r)))
          (is (= :skipped-locked (:outcome r)))
          (is (str/includes? (:output r) "LOCKED")))))))

(deftest ^{:items ["item-01-017"]} item-01-017-home-containment-refuses-traversal-and-external-paths
  (with-env [env]
    (let [rev1 (publish! env (catalog) "rev-101")
          _    (shell/reconcile! (:opts env))]
      (doseq [bad-path ["/tmp/bb-flux-escape.txt" "~/../../tmp/bb-flux-escape.txt"]]
        (publish! env (catalog (profile :workstation
                                 (file "~/.config/ok.conf" "ok\n")
                                 (file bad-path "escape\n"))) (str "bad-" bad-path))
        (let [r (shell/reconcile! (:opts env))]
          (is (= 1 (:exit r)))
          (is (= :refused-path (:outcome r)))
          (is (not (fs/exists? (shell/expand-path (:home env) "~/.config/ok.conf"))))
          (is (= rev1 (get-in r [:status :last-applied-rev]))))))))

(deftest ^{:items ["item-01-018"]} item-01-018-duplicate-paths-and-unsupported-kinds-refused
  (with-env [env]
    (let [rev1 (publish! env (catalog) "rev-101")
          _    (shell/reconcile! (:opts env))]
      (publish! env (catalog (profile :workstation
                               (file "~/.config/dup.conf" "one\n")
                               (file "~/.config/sub/../dup.conf" "two\n"))) "dup")
      (let [r (shell/reconcile! (:opts env))]
        (is (= 1 (:exit r)))
        (is (= :refused-duplicate (:outcome r)))
        (is (= rev1 (get-in r [:status :last-applied-rev]))))
      (publish! env {:resources [{:type :service :path "~/.config/x" :profiles #{:workstation}}]} "bad-kind")
      (let [r2 (shell/reconcile! (:opts env))]
        (is (= 1 (:exit r2)))
        (is (= :refused-catalog (:outcome r2)))))))

(deftest atomic-readonly-update-and-corrupt-status-safety
  (with-env [env]
    (let [p (shell/expand-path (:home env) "~/.config/readonly.conf")]
      (publish! env (catalog (profile :workstation (file "~/.config/readonly.conf" "v1\n"))) "r1")
      (shell/reconcile! (:opts env))
      ;; Set 0444 read-only inside writable parent dir -> atomic temp+replace must still update cleanly (S5)
      (fs/set-posix-file-permissions p "r--r--r--")
      (publish! env (catalog (profile :workstation (file "~/.config/readonly.conf" "v2\n"))) "r2")
      (let [r (shell/reconcile! (:opts env))]
        (is (= 0 (:exit r)))
        (is (= "v2\n" (slurp p))))
      ;; Corrupt status file -> clean diagnostic error, no uncaught stacktrace (S5)
      (spit (:status-file (shell/resolve-opts (:opts env))) "{:broken")
      (let [sr (shell/status! (:opts env))]
        (is (= 1 (:exit sr)))
        (is (= :corrupt-status (:outcome sr)))
        (is (str/includes? (:output sr) "corrupt status file"))))))

(deftest canonical-fleet-paths-derivation
  (let [p (core/canonical-paths "bb-flux" "/Users/alice")]
    (is (= "/Users/alice/bb-flux" (:working-copy p)))
    (is (= "/Users/alice/.ssh/bb-flux-deploy" (:deploy-key p)))
    (is (= "/Users/alice/.local/state/bb-flux/status.edn" (:status-file p)))
    (is (= "com.local.bb-flux" (:scheduler-label p)))))

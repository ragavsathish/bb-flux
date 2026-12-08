(ns bb-flux.adversarial-probes-test
  "Adversarial, black-box CLI, concurrency, security-boundary, and real-catalog probes
   (PROBE-01..PROBE-12) recorded directly into evidence/evidence-report.md."
  (:require [babashka.fs :as fs]
            [babashka.process :as proc]
            [bb-flux.core :as core]
            [bb-flux.shell :as shell]
            [cheshire.core :as json]
            [clojure.edn :as edn]
            [clojure.string :as str]
            [clojure.test :refer [deftest is testing]]))

(defn- bb-binary []
  (or (some-> (System/getenv "BB_BIN") not-empty)
      (let [local (str (fs/path (or (System/getenv "HOME") (System/getProperty "user.home")) ".local" "bin" "bb"))]
        (when (fs/executable? local) local))
      "bb"))

(defn- repo-root []
  (str (fs/canonicalize (fs/path (fs/cwd) ".."))))

(defn- git! [dir & args]
  (let [r @(proc/process (into ["git"] args) {:dir (str dir) :out :string :err :string})]
    (when-not (zero? (:exit r))
      (throw (ex-info (str "git failed: " (str/join " " args) " -> " (:err r)) r)))
    (str/trim (:out r))))

(defn- with-git-env [f]
  (let [root   (str (fs/create-temp-dir {:prefix "bb-flux-probe-"}))
        home   (str (fs/path root "home"))
        origin (str (fs/path root "origin.git"))
        author (str (fs/path root "author"))
        local  (str (fs/path root "local"))]
    (fs/create-dirs home)
    (fs/create-dirs origin)
    (git! origin "init" "--bare" "-b" "main")
    (git! root "clone" origin author)
    (git! author "config" "user.email" "probe@local")
    (git! author "config" "user.name" "Probe")
    (spit (str (fs/path author "state.edn")) (pr-str {:resources []}))
    (git! author "add" "state.edn")
    (git! author "commit" "-m" "init")
    (git! author "push" "-u" "origin" "main")
    (git! root "clone" origin local)
    (git! local "config" "user.email" "probe@local")
    (git! local "config" "user.name" "Probe")
    (try
      (f {:root root :home home :origin origin :author author :local local})
      (finally (fs/delete-tree root)))))

(defn- publish! [{:keys [author]} catalog msg]
  (spit (str (fs/path author "state.edn")) (pr-str catalog))
  (git! author "add" "state.edn")
  (git! author "commit" "--allow-empty" "-m" msg)
  (git! author "push" "origin" "main")
  (git! author "rev-parse" "--short" "HEAD"))

(defn- bb-cli! [home repo-dir & args]
  (let [cfg (str (fs/path (repo-root) "impl" "bb.edn"))
        r   @(proc/process (into [(bb-binary) "--config" cfg] args)
                           {:dir (str repo-dir)
                            :extra-env {"HOME" home
                                        "BB_FLUX_REPO" (str repo-dir)
                                        "BB_FLUX_PROFILE" "workstation"}
                            :out :string :err :string})]
    {:exit (:exit r) :out (str/trim (or (:out r) "")) :err (str/trim (or (:err r) ""))}))

(deftest ^{:probe "PROBE-01" :probe-title "Black-box CLI subprocess full lifecycle (enroll/status/check/reconcile/suspend/resume/manual/push)"}
  probe-01-blackbox-cli-subprocess-lifecycle
  (testing "PROBE-01: real bb CLI subprocesses execute full operator lifecycle cleanly"
    (with-git-env
      (fn [{:keys [home local] :as env}]
        (let [cat (core/catalog
                    (core/vars {:mini-host "<placeholder>"})
                    (core/profile :workstation
                      (core/dir "~/.config/probe" :mode "rwx------")
                      (core/file "~/.config/probe/app.conf" "host={{mini-host}}\n" :mode "rw-------")
                      (core/line "~/.zshrc" "export PROBE=1"))
                    (core/manual
                      {:type :cmd :host "mini" :profiles #{:workstation} :name "Awake"
                       :check "true" :apply "sudo pmset -a sleep 0" :sudo? true}))]
          (publish! env cat "probe-v1")
          ;; Write local vars override inside temp HOME
          (let [paths (core/canonical-paths "bb-flux" home)]
            (shell/atomic-spit! (:vars-file paths) (pr-str {:mini-host "mini.ts.net"})))
          (let [e1 (bb-cli! home local "enroll")
                s0 (bb-cli! home local "status")
                ck (bb-cli! home local "check")
                r1 (bb-cli! home local "reconcile")
                r2 (bb-cli! home local "reconcile")
                su (bb-cli! home local "suspend")
                r3 (bb-cli! home local "reconcile")
                rs (bb-cli! home local "resume")
                mn (bb-cli! home local "manual")
                ps (bb-cli! home local "push" "--host" "mini" "--dry-run")]
            (is (= 0 (:exit e1)))
            (is (str/includes? (:out e1) "[ENROLLED ]"))
            (is (= 0 (:exit s0)))
            (is (str/includes? (:out s0) "READY: false"))
            (is (= 0 (:exit ck)))
            (is (str/includes? (:out ck) "[CREATE   ]"))
            (is (= 0 (:exit r1)))
            (is (= "host=mini.ts.net\n" (slurp (shell/expand-path home "~/.config/probe/app.conf"))))
            (is (= 0 (:exit r2)))
            (is (str/includes? (:out r2) "[NO-OP    ]"))
            (is (= 0 (:exit su)))
            (is (= 0 (:exit r3)))
            (is (str/includes? (:out r3) "[SUSPENDED]"))
            (is (= 0 (:exit rs)))
            (is (= 0 (:exit mn)))
            (is (str/includes? (:out mn) "sudo pmset -a sleep 0"))
            (is (= 0 (:exit ps)))
            (is (str/includes? (:out ps) "[PUSH-DRY ]"))))))))

(deftest ^{:probe "PROBE-02" :probe-title "8-way concurrent OS subprocess storm on machine advisory lock"}
  probe-02-multiprocess-concurrency-storm
  (testing "PROBE-02: 8 parallel OS bb reconcile subprocesses never corrupt state or race"
    (with-git-env
      (fn [{:keys [home local] :as env}]
        (publish! env (core/catalog
                        (core/profile :workstation
                          (core/file "~/.config/race.conf" "safe=true\n"))) "race-v1")
        (let [cfg   (str (fs/path (repo-root) "impl" "bb.edn"))
              procs (doall (for [_ (range 8)]
                             (proc/process [(bb-binary) "--config" cfg "reconcile" "--force"]
                                           {:dir local
                                            :extra-env {"HOME" home
                                                        "BB_FLUX_REPO" local
                                                        "BB_FLUX_PROFILE" "workstation"}
                                            :out :string :err :string})))
              res   (mapv deref procs)
              st    (shell/read-status (:status-file (core/canonical-paths "bb-flux" home)))]
          (is (every? #(zero? (:exit %)) res))
          (is (true? (:ok? st)))
          (is (true? (get-in st [:status :ready?])))
          (is (= "safe=true\n" (slurp (shell/expand-path home "~/.config/race.conf")))))))))

(deftest ^{:probe "PROBE-03" :probe-title "Symlink parent, symlink leaf, dangling symlink & traversal escape arsenal"}
  probe-03-symlink-and-traversal-escape-arsenal
  (testing "PROBE-03: symlinked parent, symlinked leaf, dangling symlink, and traversal escapes are all refused"
    (let [root    (str (fs/create-temp-dir {:prefix "bb-flux-sym-"}))
          home    (str (fs/path root "home"))
          outside (str (fs/path root "outside"))
          repo    (str (fs/path root "repo"))]
      (fs/create-dirs (fs/path home ".config"))
      (fs/create-dirs outside)
      (fs/create-dirs repo)
      (spit (str (fs/path outside "secret.txt")) "outside-secret\n")
      (fs/create-sym-link (fs/path home ".config" "parent-link") (fs/path outside))
      (fs/create-sym-link (fs/path home ".config" "leaf-link") (fs/path outside "secret.txt"))
      (fs/create-sym-link (fs/path home ".config" "dangling-link") (fs/path outside "new-pwn.txt"))
      (try
        (doseq [bad-cat [(core/catalog (core/profile :workstation (core/file "~/.config/parent-link/pwn" "x")))
                         (core/catalog (core/profile :workstation (core/file "~/.config/leaf-link" "x")))
                         (core/catalog (core/profile :workstation (core/file "~/.config/dangling-link" "x")))
                         (core/catalog (core/profile :workstation (core/dir "~/.config/parent-link/sub" :mode "rwx------")))
                         (core/catalog (core/profile :workstation (core/line "~/.config/leaf-link" "injected")))
                         (core/catalog (core/profile :workstation (core/bun-bundle "~/.config/parent-link")))
                         (core/catalog (core/profile :workstation (core/line "~/../../tmp/escape" "x")))]]
          (let [r (shell/reconcile! {:home-dir home :repo-dir repo :profile :workstation
                                     :sync-fn (fn [_] {:ok? true :rev "r1" :catalog bad-cat})})]
            (is (= 1 (:exit r)))
            (is (= :refused-path (:outcome r)))))
        ;; Confirm outside file untouched and dangling target never created
        (is (= "outside-secret\n" (slurp (str (fs/path outside "secret.txt")))))
        (is (not (fs/exists? (fs/path outside "new-pwn.txt"))))
        (finally (fs/delete-tree root))))))

(deftest ^{:probe "PROBE-04" :probe-title "Q9 elevation & sudo/doas/pkexec/osascript evasion bypass probes"}
  probe-04-elevation-evasion-probes
  (testing "PROBE-04: all sudo/doas/pkexec/osascript elevation variants in automated pull are refused pre-flight"
    (let [root (str (fs/create-temp-dir {:prefix "bb-flux-elev-"}))
          home (str (fs/path root "home"))
          repo (str (fs/path root "repo"))]
      (fs/create-dirs home)
      (fs/create-dirs repo)
      (try
        (doseq [bad-res [(core/cmd "c1" "false" "sudo pmset -a sleep 0")
                         (core/cmd "c2" "false" "/usr/bin/sudo -n id")
                         (core/cmd "c3" "false" "FOO=1 SUDO id")
                         (core/cmd "c4" "sudo -v" "echo ok")
                         (core/cmd "c5" "false" "doas sysctl -w x=1")
                         (core/cmd "c6" "false" "pkexec chmod 000 /etc/hosts")
                         (core/cmd "c7" "false" "osascript -e 'do shell script \"id\" with administrator privileges'")
                         (core/file "~/.config/x" "a" :sudo? true)
                         (core/dir "~/.config/d" :sudo? true)
                         (core/line "~/.zshrc" "x" :sudo? true)]]
          (let [cat (core/catalog (core/profile :workstation bad-res))
                r   (shell/reconcile! {:home-dir home :repo-dir repo :profile :workstation
                                       :sync-fn (fn [_] {:ok? true :rev "r1" :catalog cat})})]
            (is (= 1 (:exit r)))
            (is (= :refused-elevation (:outcome r)))))
        (finally (fs/delete-tree root))))))

(deftest ^{:probe "PROBE-05" :probe-title "Brewfile Ruby DSL & option-injection package name probes"}
  probe-05-brewfile-injection-probes
  (testing "PROBE-05: quotes, newlines, shell metacharacters, spaces, empty names, and leading dashes refused"
    (doseq [bad ["foo\"\nsystem('id')\n#\"" "foo bar" "foo;id" "foo$(id)" "foo`id`" "" "--force" "-rf"]]
      (is (false? (core/valid-pkg-name? bad)) (str "should reject: " (pr-str bad))))
    (doseq [good ["ripgrep" "oven-sh/bun" "borkdude/brew" "python@3.12" "font-source-code-pro" "c++"]]
      (is (true? (core/valid-pkg-name? good)) (str "should accept: " (pr-str good))))))

(deftest ^{:probe "PROBE-06" :probe-title "Template variable edge cases (regex chars $1/\\, non-recursive expansion, corrupt vars.edn)"}
  probe-06-template-variable-edge-cases
  (testing "PROBE-06: $1/\\ chars preserved literally, no double-expansion, corrupt vars.edn handled cleanly"
    (let [root  (str (fs/create-temp-dir {:prefix "bb-flux-vars-"}))
          home  (str (fs/path root "home"))
          repo  (str (fs/path root "repo"))
          paths (core/canonical-paths "bb-flux" home)]
      (fs/create-dirs home)
      (fs/create-dirs repo)
      (try
        ;; Special regex replacement chars ($1, \) and nested {{other}} must NOT explode or double-expand
        (shell/atomic-spit! (:vars-file paths)
                            (pr-str {:sock "/Users/a/$1/\\keeper.sock"
                                     :nested "{{other}}"
                                     :other "SHOULD-NOT-APPEAR"}))
        (let [cat (core/catalog
                    (core/profile :workstation
                      (core/file "~/.config/t.conf" "s={{sock}}\nn={{nested}}\n")))
              r   (shell/reconcile! {:home-dir home :repo-dir repo :profile :workstation
                                     :sync-fn (fn [_] {:ok? true :rev "r1" :catalog cat})})
              txt (slurp (shell/expand-path home "~/.config/t.conf"))]
          (is (= 0 (:exit r)))
          (is (= "s=/Users/a/$1/\\keeper.sock\nn={{other}}\n" txt)))
        ;; Corrupt vars.edn -> clean exit 1, :corrupt-vars, no uncaught stacktrace
        (spit (:vars-file paths) "{:broken")
        (let [r2 (shell/reconcile! {:home-dir home :repo-dir repo :profile :workstation
                                    :sync-fn (fn [_] {:ok? true :rev "r2" :catalog {:resources []}})})]
          (is (= 1 (:exit r2)))
          (is (= :corrupt-vars (:outcome r2))))
        (finally (fs/delete-tree root))))))

(deftest ^{:probe "PROBE-07" :probe-title "Real state.edn full convergence, double-apply idempotency & 3-way drift repair"}
  probe-07-real-state-edn-convergence-idempotency-and-drift
  (testing "PROBE-07: real state.edn converges all 33 resources, is 0-write idempotent on repeat, and repairs drift"
    (let [root  (str (fs/create-temp-dir {:prefix "bb-flux-real-"}))
          home  (str (fs/path root "home"))
          paths (core/canonical-paths "bb-flux" home)
          cat   (edn/read-string (slurp (str (fs/path (repo-root) "state.edn"))))
          pkg-ok (atom false)
          bun-ok (atom false)
          cmd-ok (atom #{})
          job-ok (atom #{})]
      (fs/create-dirs home)
      (try
        (shell/atomic-spit! (:vars-file paths) (slurp (str (fs/path (repo-root) "vars.example.edn"))))
        ;; Pre-seed unmanaged user lines in ~/.ssh/config and ~/.zshrc
        (shell/atomic-spit! (shell/expand-path home "~/.ssh/config") "Host existing\n  HostName 10.0.0.1\n")
        (shell/atomic-spit! (shell/expand-path home "~/.zshrc") "# my custom zshrc\n")
        (let [opts {:home-dir home :repo-dir (repo-root) :profile :workstation
                    :sync-fn (fn [_] {:ok? true :rev "real-1" :catalog cat})
                    :pkg-fn  (fn [_ _] (if @pkg-ok {:ok? true :installed? false}
                                         (do (reset! pkg-ok true) {:ok? true :installed? true})))
                    :bun-fn  (fn [_] (if @bun-ok {:ok? true :installed? false}
                                       (do (reset! bun-ok true) {:ok? true :installed? true})))
                    :cmd-fn  (fn [c] (if (contains? @cmd-ok (:name c)) {:ok? true :applied? false}
                                       (do (swap! cmd-ok conj (:name c)) {:ok? true :applied? true})))
                    :launchctl-fn (fn [action label _]
                                    (case action
                                      :loaded?   (contains? @job-ok label)
                                      :bootout   (do (swap! job-ok disj label) {:ok? true})
                                      :bootstrap (do (swap! job-ok conj label) {:ok? true})))}
              r1   (shell/reconcile! opts)
              r2   (shell/reconcile! (assoc opts :force? true))
              kmin (shell/expand-path home "~/.ssh/config.d/keeper-mini")
              sshc (shell/expand-path home "~/.ssh/config")
              zrc  (shell/expand-path home "~/.zshrc")
              bpkg (shell/expand-path home "~/mac-setup/bun-global/package.json")
              brv  (shell/expand-path home "~/Library/Application Support/BraveSoftware/Brave-Browser/External Extensions/bfogiafebfohielmmehodmfbbebbbpei.json")
              npl  (shell/expand-path home "~/Library/LaunchAgents/com.bb-flux.notify-30m.plist")]
          (is (= 0 (:exit r1)))
          (is (true? (:packages-installed? r1)))
          (is (= 1 (:bundles-installed r1)))
          (is (= 2 (:cmds-applied r1)))
          (is (= 1 (:jobs-applied r1)))
          (is (fs/exists? npl))
          (is (str/includes? (slurp npl) "<integer>1800</integer>"))
          (is (= "rw-------" (fs/posix->str (fs/posix-file-permissions kmin))))
          (is (= "Include config.d/*" (first (str/split-lines (slurp sshc)))))
          (is (str/includes? (slurp sshc) "Host existing"))
          (is (str/includes? (slurp zrc) "# my custom zshrc"))
          (is (= "global-cli-tools" (:name (json/parse-string (slurp bpkg) true))))
          (is (fs/exists? brv))
          ;; Pass 2 (--force): strictly 0 writes, 0 installs, 0 cmd applies, 0 job reloads!
          (is (= 0 (:exit r2)))
          (is (= 0 (:writes r2)))
          (is (false? (:packages-installed? r2)))
          (is (= 0 (:bundles-installed r2)))
          (is (= 0 (:cmds-applied r2)))
          (is (= 0 (:jobs-applied r2)))
          ;; Inject 3 drifts: chmod keeper-mini, strip Include line, tamper keeper.zsh
          (fs/set-posix-file-permissions kmin "rw-r--r--")
          (spit sshc "Host existing\n  HostName 10.0.0.1\n")
          (spit (shell/expand-path home "~/.config/zsh/keeper.zsh") "# tampered\n")
          (let [r3 (shell/reconcile! (assoc opts :force? true))]
            (is (= 0 (:exit r3)))
            (is (= "rw-------" (fs/posix->str (fs/posix-file-permissions kmin))))
            (is (= "Include config.d/*" (first (str/split-lines (slurp sshc)))))
            (is (str/includes? (slurp (shell/expand-path home "~/.config/zsh/keeper.zsh")) "SSH_AUTH_SOCK"))))
        (finally (fs/delete-tree root))))))

(deftest ^{:probe "PROBE-08" :probe-title "Line splicer adversarial edge cases (no trailing NL, CRLF, collision, multi-line injection)"}
  probe-08-line-splicer-edge-cases
  (testing "PROBE-08: CRLF, missing trailing newline, file/line collision, and multi-line injection handled safely"
    (let [root (str (fs/create-temp-dir {:prefix "bb-flux-line-"}))
          home (str (fs/path root "home"))
          repo (str (fs/path root "repo"))
          f    (shell/expand-path home "~/.zshrc")]
      (fs/create-dirs home)
      (fs/create-dirs repo)
      (try
        ;; File with CRLF and no trailing newline
        (spit f "export A=1\r\nexport B=2")
        (let [cat (core/catalog (core/profile :workstation (core/line "~/.zshrc" "export C=3")))
              r1  (shell/reconcile! {:home-dir home :repo-dir repo :profile :workstation
                                     :sync-fn (fn [_] {:ok? true :rev "r1" :catalog cat})})]
          (is (= 0 (:exit r1)))
          (is (= ["export A=1" "export B=2" "export C=3"] (str/split-lines (slurp f)))))
        ;; File/line collision refused pre-flight
        (let [coll (core/catalog (core/profile :workstation
                                   (core/file "~/.zshrc" "overwrite\n")
                                   (core/line "~/.zshrc" "export C=3")))
              r2   (shell/reconcile! {:home-dir home :repo-dir repo :profile :workstation
                                      :sync-fn (fn [_] {:ok? true :rev "r2" :catalog coll})})]
          (is (= :refused-duplicate (:outcome r2))))
        ;; Multi-line injection in :line refused pre-flight
        (let [ml (core/catalog (core/profile :workstation (core/line "~/.zshrc" "a\nb")))
              r3 (shell/reconcile! {:home-dir home :repo-dir repo :profile :workstation
                                    :sync-fn (fn [_] {:ok? true :rev "r3" :catalog ml})})]
          (is (= :refused-catalog (:outcome r3))))
        (finally (fs/delete-tree root))))))

(deftest ^{:probe "PROBE-09" :probe-title "Mid-apply package/cmd failure journaling & clean retry recovery"}
  probe-09-mid-apply-failure-journaling-and-recovery
  (testing "PROBE-09: package failure after file write keeps inventory journaled, preserves last-applied-rev, recovers cleanly"
    (let [root (str (fs/create-temp-dir {:prefix "bb-flux-crash-"}))
          home (str (fs/path root "home"))
          repo (str (fs/path root "repo"))
          fail? (atom true)]
      (fs/create-dirs home)
      (fs/create-dirs repo)
      (try
        (let [cat  (core/catalog (core/profile :workstation
                                   (core/file "~/.config/step1.conf" "ok\n")
                                   (core/pkg "ripgrep")))
              opts {:home-dir home :repo-dir repo :profile :workstation
                    :sync-fn (fn [_] {:ok? true :rev "r2" :catalog cat})
                    :pkg-fn  (fn [_ _] (if @fail? {:ok? false :error "brew offline"} {:ok? true :installed? true}))}
              r1   (shell/reconcile! opts)]
          (is (= 1 (:exit r1)))
          (is (= :failed (:outcome r1)))
          (is (nil? (get-in r1 [:status :last-applied-rev])))
          (is (contains? (get-in r1 [:status :inventory]) (shell/expand-path home "~/.config/step1.conf")))
          ;; Retry after transient failure resolves -> converges cleanly with 0 redundant file writes
          (reset! fail? false)
          (let [r2 (shell/reconcile! opts)]
            (is (= 0 (:exit r2)))
            (is (true? (get-in r2 [:status :ready?])))
            (is (= "r2" (get-in r2 [:status :last-applied-rev])))))
        (finally (fs/delete-tree root))))))

(deftest ^{:probe "PROBE-10" :probe-title "Git force-push / non-fast-forward rejection in both check and reconcile"}
  probe-10-git-force-push-rejection
  (testing "PROBE-10: upstream force-push is rejected by both check and reconcile without mutating HEAD or status inventory"
    (with-git-env
      (fn [{:keys [home author local] :as env}]
        (let [rev1 (publish! env (core/catalog (core/profile :workstation (core/file "~/.config/a.conf" "v1\n"))) "v1")
              opts {:home-dir home :repo-dir local :profile :workstation}
              _    (shell/reconcile! opts)]
          ;; Rewrite upstream history (force push)
          (git! author "reset" "--hard" "HEAD~1")
          (spit (str (fs/path author "state.edn")) (pr-str (core/catalog)))
          (git! author "add" "state.edn")
          (git! author "commit" "--allow-empty" "-m" "rewritten")
          (git! author "push" "--force" "origin" "main")
          (let [ck (shell/reconcile! (assoc opts :check? true))
                rc (shell/reconcile! opts)]
            (is (= 1 (:exit ck)))
            (is (= :sync-failed (:outcome ck)))
            (is (= rev1 (git! local "rev-parse" "--short" "HEAD")))
            (is (= 1 (:exit rc)))
            (is (= :sync-failed (:outcome rc)))
            (is (= rev1 (get-in rc [:status :last-applied-rev])))))))))

(deftest ^{:probe "PROBE-11" :probe-title "Read-only 0444 managed file update & directory-at-line-target resilience"}
  probe-11-readonly-and-directory-obstacle-resilience
  (testing "PROBE-11: 0444 file updates atomically and directory obstacle at line target fails cleanly"
    (let [root (str (fs/create-temp-dir {:prefix "bb-flux-obs-"}))
          home (str (fs/path root "home"))
          repo (str (fs/path root "repo"))
          p    (shell/expand-path home "~/.config/ro.conf")
          d    (shell/expand-path home "~/.config/is-a-dir")]
      (fs/create-dirs home)
      (fs/create-dirs repo)
      (fs/create-dirs d)
      (try
        (shell/reconcile! {:home-dir home :repo-dir repo :profile :workstation
                           :sync-fn (fn [_] {:ok? true :rev "r1"
                                             :catalog (core/catalog (core/profile :workstation (core/file "~/.config/ro.conf" "v1\n")))})})
        (fs/set-posix-file-permissions p "r--r--r--")
        (let [r1 (shell/reconcile! {:home-dir home :repo-dir repo :profile :workstation
                                    :sync-fn (fn [_] {:ok? true :rev "r2"
                                                      :catalog (core/catalog (core/profile :workstation (core/file "~/.config/ro.conf" "v2\n")))})})]
          (is (= 0 (:exit r1)))
          (is (= "v2\n" (slurp p)))
          (let [r2 (shell/reconcile! {:home-dir home :repo-dir repo :profile :workstation
                                      :sync-fn (fn [_] {:ok? true :rev "r3"
                                                        :catalog (core/catalog (core/profile :workstation (core/line "~/.config/is-a-dir" "x")))})})]
            (is (= 1 (:exit r2)))
            (is (= :failed (:outcome r2)))))
        (finally (fs/delete-tree root))))))

(deftest ^{:probe "PROBE-12" :probe-title "Real bun-converge! SHA-256 stamp idempotency & manifest invalidation probe"}
  probe-12-real-bun-converge-stamp-idempotency
  (testing "PROBE-12: real bun-converge! skips on matching SHA-256 stamp and re-runs when package.json changes"
    (let [root   (str (fs/create-temp-dir {:prefix "bb-flux-bun-"}))
          bdir   (str (fs/path root "bun-global"))
          fbin   (str (fs/path root "fake-bin"))
          bun-sh (str (fs/path fbin "bun"))
          log    (str (fs/path root "bun.log"))]
      (fs/create-dirs bdir)
      (fs/create-dirs fbin)
      (spit bun-sh (str "#!/usr/bin/env bash\necho install >> " log "\nmkdir -p node_modules\n"))
      (fs/set-posix-file-permissions bun-sh "rwxr-xr-x")
      (try
        ;; Missing package.json -> clean error
        (let [r0 (shell/bun-converge! bdir)]
          (is (false? (:ok? r0)))
          (is (str/includes? (:error r0) "missing package.json")))
        ;; With package.json + fake bun in PATH via subprocess invoking shell/bun-converge!
        (spit (str (fs/path bdir "package.json")) "{\"name\":\"global-cli-tools\",\"dependencies\":{\"a\":\"1\"}}\n")
        (let [run-bun-check
              (fn []
                (let [r @(proc/process [(bb-binary) "-cp" (str (fs/path (repo-root) "impl" "src"))
                                        "-e" (str "(require '[bb-flux.shell :as s]) (prn (s/bun-converge! \"" bdir "\"))")]
                                       {:extra-env {"PATH" (str fbin ":" (System/getenv "PATH"))}
                                        :out :string :err :string})]
                  (assert (zero? (:exit r)) (:err r))
                  (edn/read-string (str/trim (:out r)))))
              r1 (run-bun-check)
              r2 (run-bun-check)]
          (is (= {:ok? true :installed? true} r1))
          (is (= {:ok? true :installed? false} r2))
          (is (= 1 (count (str/split-lines (slurp log)))))
          ;; Mutate package.json -> stamp invalidates and bun install runs again
          (spit (str (fs/path bdir "package.json")) "{\"name\":\"global-cli-tools\",\"dependencies\":{\"a\":\"2\"}}\n")
          (let [r3 (run-bun-check)]
            (is (= {:ok? true :installed? true} r3))
            (is (= 2 (count (str/split-lines (slurp log)))))))
        (finally (fs/delete-tree root))))))

(deftest ^{:items ["item-03-011"] :probe "PROBE-13" :probe-title "Cycle 03 finding: push --host SSH option injection & env/command/su -c evasion"}
  probe-13-ssh-option-injection-and-wrapper-evasion
  (testing "PROBE-13: leading-dash SSH host option injection refused pre-flight and env/command/su -c wrappers blocked"
    (let [root (str (fs/create-temp-dir {:prefix "bb-flux-ssh-"}))
          home (str (fs/path root "home"))
          repo (str (fs/path root "repo"))
          cat  (core/catalog
                 (core/manual
                   {:type :cmd :host "-oProxyCommand=id" :profiles #{:compact}
                    :name "Evil host" :check "false" :apply "sudo id" :sudo? true}))]
      (fs/create-dirs home)
      (fs/create-dirs repo)
      (try
        (doseq [bad-host ["-oProxyCommand=id" "-F/tmp/evil" "mini;id" "mini $(id)"]]
          (let [r (shell/push! {:home-dir home :repo-dir repo :catalog cat :target-host bad-host :dry-run? true})]
            (is (= 1 (:exit r)))
            (is (= :refused-host (:outcome r)))))
        ;; Also test direct push-step! safety and env/command/su -c elevation wrappers
        (is (false? (:ok? (shell/push-step! {:name "x" :host "-oProxyCommand=id" :apply "id"}))))
        (doseq [evade ["env sudo id" "command sudo id" "sh -c 'sudo id'" "su -c 'id'"]]
          (let [r (shell/reconcile! {:home-dir home :repo-dir repo :profile :workstation
                                     :sync-fn (fn [_] {:ok? true :rev "r1"
                                                       :catalog (core/catalog (core/profile :workstation
                                                                                (core/cmd "evade" "false" evade)))})})]
            (is (= 1 (:exit r)))
            (is (= :refused-elevation (:outcome r)))))
        (finally (fs/delete-tree root))))))

(deftest ^{:items ["item-03-012"] :probe "PROBE-14" :probe-title "Single-session batched sudo push (1 sudo -v prompt for N pending installs, 0 when converged)"}
  probe-14-single-session-batched-sudo-push
  (testing "PROBE-14: multiple pending sudo steps execute in 1 batched sudo -v session, and 0 sessions when already converged"
    (let [root     (str (fs/create-temp-dir {:prefix "bb-flux-batch-"}))
          home     (str (fs/path root "home"))
          repo     (str (fs/path root "repo"))
          cat      (core/catalog
                     (core/manual
                       {:type :brew-service :host "mini" :profiles #{:compact} :service "tailscale" :sudo? true}
                       {:type :cmd :host "mini" :profiles #{:compact}
                        :name "Keep Mac mini awake"
                        :check "pmset -g custom | grep -q 'sleep[[:space:]]*0'"
                        :apply "sudo pmset -a sleep 0 disksleep 0 autorestart 1 womp 1"
                        :sudo? true}))
          done     (atom #{})
          scripts  (atom [])
          chk-fn   (fn [st] (contains? @done (:name st)))
          batch-fn (fn [host script]
                     (swap! scripts conj {:host host :script script})
                     (swap! done into ["Start service tailscale" "Keep Mac mini awake"])
                     {:ok? true})]
      (fs/create-dirs home)
      (fs/create-dirs repo)
      (try
        ;; Pass 1: both pending -> MUST execute in ONE single session starting with set -e + sudo -v
        (let [r1 (shell/push! {:home-dir home :repo-dir repo :catalog cat :target-host "mini"
                               :check-fn chk-fn :batch-push-fn batch-fn})]
          (is (= 0 (:exit r1)))
          (is (= 2 (:applied r1)))
          (is (= 1 (:sessions r1)))
          (is (= 1 (count @scripts)))
          (is (str/starts-with? (:script (first @scripts)) "set -e\nsudo -v\n"))
          (is (str/includes? (:script (first @scripts)) "sudo brew services start tailscale"))
          (is (str/includes? (:script (first @scripts)) "sudo pmset -a sleep 0")))
        ;; Pass 2: all checks pass -> 0 sessions opened (no sudo prompt!)
        (let [r2 (shell/push! {:home-dir home :repo-dir repo :catalog cat :target-host "mini"
                               :check-fn chk-fn :batch-push-fn batch-fn})]
          (is (= 0 (:exit r2)))
          (is (= 0 (:applied r2)))
          (is (= 0 (:sessions r2)))
          (is (= 1 (count @scripts))))
        (finally (fs/delete-tree root))))))

(deftest ^{:items ["item-03-013"] :probe "PROBE-15" :probe-title "Fingerprint/agent-authenticated sync-vars secure copy & SSH option-injection guard"}
  probe-15-sync-vars-secure-copy-and-host-safety
  (testing "PROBE-15: sync-vars previews 0700/0600 copy, refuses missing vars.edn & unsafe hosts, and copies cleanly"
    (let [root  (str (fs/create-temp-dir {:prefix "bb-flux-syncv-"}))
          home  (str (fs/path root "home"))
          repo  (str (fs/path root "repo"))
          paths (core/canonical-paths "bb-flux" home)
          calls (atom [])]
      (fs/create-dirs home)
      (fs/create-dirs repo)
      (try
        ;; Missing local vars.edn -> refused cleanly
        (let [r0 (shell/sync-vars! {:home-dir home :repo-dir repo :target-host "mini" :dry-run? true})]
          (is (= 1 (:exit r0)))
          (is (= :missing-vars (:outcome r0))))
        ;; Write local vars.edn
        (shell/atomic-spit! (:vars-file paths) (pr-str {:mini-host "mini.ts.net" :mini-user "alice"}))
        ;; Unsafe host option injection -> refused
        (let [r-bad (shell/sync-vars! {:home-dir home :repo-dir repo :target-host "-oProxyCommand=id" :dry-run? true})]
          (is (= 1 (:exit r-bad)))
          (is (= :refused-host (:outcome r-bad))))
        ;; Dry-run preview
        (let [r-dry (shell/sync-vars! {:home-dir home :repo-dir repo :target-host "mini" :dry-run? true})]
          (is (= 0 (:exit r-dry)))
          (is (= :preview (:outcome r-dry)))
          (is (str/includes? (:output r-dry) "0600")))
        ;; Actual sync via injectable runner: Pass 1 copies, Pass 2 matches SHA-256 -> :no-op
        (let [remote-sha (atom nil)
              runner     (fn [src host rdir rfile want-sha]
                           (if (= @remote-sha want-sha)
                             {:ok? true :changed? false}
                             (do (reset! remote-sha want-sha)
                                 (swap! calls conj [src host rdir rfile want-sha])
                                 {:ok? true :changed? true})))
              r-ok1      (shell/sync-vars! {:home-dir home :repo-dir repo :target-host "mini" :scp-fn runner})
              r-ok2      (shell/sync-vars! {:home-dir home :repo-dir repo :target-host "mini" :scp-fn runner})]
          (is (= 0 (:exit r-ok1) (:exit r-ok2)))
          (is (= :synced (:outcome r-ok1)))
          (is (= :no-op (:outcome r-ok2)))
          (is (= 1 (count @calls))))
        (finally (fs/delete-tree root))))))

(deftest ^{:items ["item-03-014"] :probe "PROBE-16" :probe-title "1Password op:// vars resolution harness (argv-only, pull ignores *-sudo-op, injection guard)"}
  probe-16-onepassword-op-vars-harness
  (testing "PROBE-16: op:// vars resolve in memory via fake op CLI, pull ignores :mini-sudo-op, bad op:// refused"
    (with-git-env
      (fn [{:keys [root home local] :as env}]
        (let [fbin   (str (fs/path root "fake-op-bin"))
              op-sh  (str (fs/path fbin "op"))
              op-log (str (fs/path root "op.log"))
              paths  (core/canonical-paths "bb-flux" home)
              cat    (core/catalog
                       (core/vars {:mini-host "<placeholder>"})
                       (core/profile :workstation
                         (core/file "~/.config/op-test.conf" "host={{mini-host}}\n")))]
          (fs/create-dirs fbin)
          (spit op-sh (str "#!/usr/bin/env bash\n"
                           "echo \"$*\" >> " op-log "\n"
                           "if [ \"$3\" = \"op://Personal/MacMini/hostname\" ]; then printf 'mini.op.ts.net'; exit 0; fi\n"
                           "exit 1\n"))
          (fs/set-posix-file-permissions op-sh "rwxr-xr-x")
          (publish! env cat "op-v1")
          ;; Local vars.edn has op:// for mini-host AND :mini-sudo-op (pull MUST NOT read :mini-sudo-op!)
          (shell/atomic-spit! (:vars-file paths)
                              (pr-str {:mini-host "op://Personal/MacMini/hostname"
                                       :mini-sudo-op "op://Personal/MacMini/password"}))
          (let [cfg (str (fs/path (repo-root) "impl" "bb.edn"))
                r   @(proc/process [(bb-binary) "--config" cfg "reconcile"]
                                   {:dir local
                                    :extra-env {"HOME" home
                                                "BB_FLUX_REPO" local
                                                "BB_FLUX_PROFILE" "workstation"
                                                "PATH" (str fbin ":" (System/getenv "PATH"))}
                                    :out :string :err :string})]
            (is (= 0 (:exit r)) (:err r))
            (is (= "host=mini.op.ts.net\n" (slurp (shell/expand-path home "~/.config/op-test.conf"))))
            ;; Confirm op read ran ONLY for hostname and NEVER for :mini-sudo-op during pull
            (is (= ["read --no-newline op://Personal/MacMini/hostname"]
                   (str/split-lines (str/trim (slurp op-log))))))
          ;; Unsafe op:// refs refused pre-flight
          (doseq [bad ["op://Personal/Item/f;id" "op://-flag/Item/f" "op://only-one" "op://Vault/Item/$(id)"]]
            (is (false? (core/valid-op-ref? bad)) (str "should reject: " bad)))
          ;; Failing/locked op exits non-zero cleanly
          (let [r-fail (shell/resolve-op-vars {:x "op://Personal/Missing/field"}
                                              (fn [_] {:ok? false :outcome :op-failed :error "locked"}))]
            (is (false? (:ok? r-fail)))
            (is (= :op-failed (:outcome r-fail)))))))))

(deftest ^{:items ["item-03-015"] :probe "PROBE-17" :probe-title "1Password sudo -S stdin-only push harness (real bb push + fake op & ssh shims, 0 secret leaks)"}
  probe-17-onepassword-sudo-stdin-push-harness
  (testing "PROBE-17: real bb push --host mini fetches 1Password secret once via op read and pipes strictly via stdin"
    (let [root      (str (fs/create-temp-dir {:prefix "bb-flux-1p-push-"}))
          home      (str (fs/path root "home"))
          repo      (str (fs/path root "repo"))
          fbin      (str (fs/path root "fake-bin"))
          op-sh     (str (fs/path fbin "op"))
          ssh-sh    (str (fs/path fbin "ssh"))
          op-log    (str (fs/path root "op.log"))
          ssh-argv  (str (fs/path root "ssh-argv.log"))
          ssh-stdin (str (fs/path root "ssh-stdin.log"))
          marker    (str (fs/path root "mini-converged"))
          secret    "s3cr3t-1p-pw-99"
          paths     (core/canonical-paths "bb-flux" home)
          cat       (core/catalog
                      (core/manual
                        {:type :brew-service :host "mini" :profiles #{:compact} :service "tailscale" :sudo? true}
                        {:type :cmd :host "mini" :profiles #{:compact}
                         :name "Keep Mac mini awake"
                         :check "pmset -g custom | grep -q 'sleep 0'"
                         :apply "sudo pmset -a sleep 0 disksleep 0 autorestart 1 womp 1"
                         :sudo? true}))]
      (fs/create-dirs home)
      (fs/create-dirs repo)
      (fs/create-dirs fbin)
      (spit (str (fs/path repo "state.edn")) (pr-str cat))
      (shell/atomic-spit! (:vars-file paths) (pr-str {:mini-sudo-op "op://Personal/MacMini/password"}))
      ;; Fake op shim
      (spit op-sh (str "#!/usr/bin/env bash\n"
                       "echo \"$*\" >> " op-log "\n"
                       "printf '%s' '" secret "'\n"))
      ;; Fake ssh shim: check commands fail until marker exists; batched apply reads stdin and creates marker
      (spit ssh-sh (str "#!/usr/bin/env bash\n"
                        "printf 'ARGV: %s\\n' \"$*\" >> " ssh-argv "\n"
                        "case \"$*\" in\n"
                        "  *'sudo -S'*) cat >> " ssh-stdin "; touch " marker "; exit 0 ;;\n"
                        "  *) test -f " marker "; exit $? ;;\n"
                        "esac\n"))
      (fs/set-posix-file-permissions op-sh "rwxr-xr-x")
      (fs/set-posix-file-permissions ssh-sh "rwxr-xr-x")
      (try
        (let [cfg      (str (fs/path (repo-root) "impl" "bb.edn"))
              run-push (fn []
                         @(proc/process [(bb-binary) "--config" cfg "push" "--host" "mini"]
                                        {:dir repo
                                         :extra-env {"HOME" home
                                                     "BB_FLUX_REPO" repo
                                                     "PATH" (str fbin ":" (System/getenv "PATH"))}
                                         :out :string :err :string}))
              r1       (run-push)
              r2       (run-push)
              argvs    (slurp ssh-argv)
              stdin-s  (str/trim (slurp ssh-stdin))]
          ;; Pass 1 succeeded, Pass 2 succeeded
          (is (= 0 (:exit r1)) (:err r1))
          (is (= 0 (:exit r2)) (:err r2))
          ;; op read called ONCE total across both runs (0 times on converged Pass 2!)
          (is (= ["read --no-newline op://Personal/MacMini/password"]
                 (str/split-lines (str/trim (slurp op-log)))))
          ;; Password delivered STRICTLY via stdin and NEVER leaked to ssh argv, stdout, or stderr
          (is (= secret stdin-s))
          (is (not (str/includes? argvs secret)))
          (is (not (str/includes? (str (:out r1) (:err r1)) secret)))
          (is (str/includes? argvs "ARGV: -- mini set -e"))
          (is (str/includes? argvs "sudo -S -p '' -v"))
          (is (str/includes? (:out r2) "(already converged)")))
        (finally (fs/delete-tree root))))))

(deftest ^{:probe "PROBE-18" :probe-title "Build-the-World 2-Mac external integration harness (Air+Mini+1Password+Brew+Bun+Lima+SSH+sudo)"}
  probe-18-build-the-world-2mac-integration
  (testing "PROBE-18: full simulated 2-Mac world converges real state.edn, passes fault injection, and leaks 0 secrets"
    (let [script (str (fs/path (repo-root) "harness" "world.sh"))
          r      @(proc/process ["bash" script]
                                {:dir (repo-root)
                                 :extra-env {"BB_BIN" (bb-binary)}
                                 :out :string :err :string})]
      (is (= 0 (:exit r)) (str (:out r) "\n" (:err r)))
      (is (str/includes? (:out r) "WORLD OK: 10/10")))))

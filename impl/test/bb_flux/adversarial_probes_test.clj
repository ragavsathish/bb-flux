(ns bb-flux.adversarial-probes-test
  "Adversarial, black-box CLI, concurrency, security-boundary, and real-catalog probes
   (PROBE-01..PROBE-18) recorded directly into evidence/evidence-report.md."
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
      (some-> (fs/which "bb") str)
      (first (filter #(fs/executable? %)
                     ["/opt/homebrew/bin/bb"
                      "/usr/local/bin/bb"
                      (str (fs/path (or (System/getenv "HOME") (System/getProperty "user.home")) ".local" "bin" "bb"))]))
      "bb"))

(defn- repo-root []
  (str (fs/canonicalize (fs/path (fs/cwd) ".."))))

(defn- git! [dir & args]
  (let [r @(proc/process (into ["git"] args) {:dir (str dir) :out :string :err :string})]
    (when-not (zero? (:exit r))
      (throw (ex-info (str "git failed: " (str/join " " args) " -> " (:err r)) r)))
    (str/trim (:out r))))

(defn- write-unit! [dir kind fname body]
  (let [p (str (fs/path dir "units" (if (= kind :push) "push.d" "pull.d") fname))]
    (fs/create-dirs (fs/parent p))
    (spit p body)
    (fs/set-posix-file-permissions p "rwxr-xr-x")
    p))

(defn- copy-real-unit! [dir kind fname]
  (let [sub (if (= kind :push) "push.d" "pull.d")
        src (fs/path (repo-root) "units" sub fname)
        dst (fs/path dir "units" sub fname)]
    (fs/create-dirs (fs/parent dst))
    (fs/copy src dst {:replace-existing true})
    (fs/set-posix-file-permissions dst "rwxr-xr-x")
    (str dst)))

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
  (git! author "add" "-A")
  (git! author "commit" "--allow-empty" "-m" msg)
  (git! author "push" "origin" "main")
  (git! author "rev-parse" "--short" "HEAD"))

(defn- bb-cli! [home repo-dir & args]
  (let [cfg (str (fs/path (repo-root) "impl" "bb.edn"))
        r   @(proc/process (into [(bb-binary) "--config" cfg] args)
                           {:dir (str repo-dir)
                            :extra-env {"HOME" home
                                        "BB_FLUX_REPO" (str repo-dir)
                                        "BB_FLUX_PROFILE" "workstation"
                                        "BB_FLUX_OS" "darwin"}
                            :out :string :err :string})]
    {:exit (:exit r) :out (str/trim (or (:out r) "")) :err (str/trim (or (:err r) ""))}))

(deftest ^{:probe "PROBE-01" :probe-title "Black-box CLI subprocess full lifecycle (enroll/status/check/reconcile/suspend/resume/manual/push)"}
  probe-01-blackbox-cli-subprocess-lifecycle
  (testing "PROBE-01: real bb CLI subprocesses execute full operator lifecycle cleanly across LaunchAgent & systemd --user"
    (with-git-env
      (fn [{:keys [home author local] :as env}]
        (let [cat (core/catalog
                    (core/vars {:mini-host "<placeholder>"})
                    (core/profile :workstation
                      (core/file "~/.config/probe/app.conf" "host={{mini-host}}\n" :mode "rw-------")))]
          (write-unit! author :pull "10-probe-unit.sh"
                       (str "#!/usr/bin/env bash\n"
                            "# bb-flux-description: Probe touch marker\n"
                            "# bb-flux-profiles: workstation\n"
                            "M=\"$HOME/.config/probe/unit.ok\"\n"
                            "case \"$1\" in\n"
                            "  check) [ -f \"$M\" ] && exit 0 || exit 1 ;;\n"
                            "  apply) mkdir -p \"$(dirname \"$M\")\"; echo ok > \"$M\"; exit 0 ;;\n"
                            "esac\n"))
          (write-unit! author :push "30-mini-awake.sh"
                       (str "#!/usr/bin/env bash\n"
                            "# bb-flux-description: Keep mini awake\n"
                            "# bb-flux-profiles: workstation\n"
                            "# bb-flux-host: mini\n"
                            "# bb-flux-sudo: true\n"
                            "case \"$1\" in check) exit 1 ;; apply) sudo pmset -a sleep 0 ;; esac\n"))
          (publish! env cat "probe-v1")
          (let [paths (core/canonical-paths "bb-flux" home)]
            (shell/atomic-spit! (:vars-file paths) (pr-str {:mini-host "mini.ts.net"})))
          (let [e1 (bb-cli! home local "enroll" "--os" "darwin")
                e2 (bb-cli! home local "enroll" "--os" "linux")
                s0 (bb-cli! home local "status")
                ck (bb-cli! home local "check")
                r1 (bb-cli! home local "reconcile")
                r2 (bb-cli! home local "reconcile")
                su (bb-cli! home local "suspend")
                r3 (bb-cli! home local "reconcile")
                rs (bb-cli! home local "resume")
                mn (bb-cli! home local "manual")
                ps (bb-cli! home local "push" "--host" "mini" "--dry-run")]
            (is (= 0 (:exit e1) (:exit e2)))
            (is (str/includes? (:out e1) "[ENROLLED ]"))
            (is (str/includes? (:out e2) "systemd --user"))
            (is (= 0 (:exit s0)))
            (is (str/includes? (:out s0) "READY: false"))
            (is (= 0 (:exit ck)))
            (is (str/includes? (:out ck) "[CREATE   ]"))
            (is (str/includes? (:out ck) "[DRIFT    ]"))
            (is (= 0 (:exit r1)))
            (is (= "host=mini.ts.net\n" (slurp (shell/expand-path home "~/.config/probe/app.conf"))))
            (is (fs/exists? (shell/expand-path home "~/.config/probe/unit.ok")))
            (is (= 0 (:exit r2)))
            (is (str/includes? (:out r2) "[NO-OP    ]"))
            (is (= 0 (:exit su)))
            (is (= 0 (:exit r3)))
            (is (str/includes? (:out r3) "[SUSPENDED]"))
            (is (= 0 (:exit rs)))
            (is (= 0 (:exit mn)))
            (is (str/includes? (:out mn) "30-mini-awake.sh"))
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
  (testing "PROBE-03: symlinked parent, symlinked leaf, dangling symlink, traversal, and escaping unit symlink are all refused"
    (let [root    (str (fs/create-temp-dir {:prefix "bb-flux-sym-"}))
          home    (str (fs/path root "home"))
          outside (str (fs/path root "outside"))
          repo    (str (fs/path root "repo"))]
      (fs/create-dirs (fs/path home ".config"))
      (fs/create-dirs outside)
      (fs/create-dirs repo)
      (spit (str (fs/path outside "secret.txt")) "outside-secret\n")
      (spit (str (fs/path outside "evil-unit.sh")) "#!/usr/bin/env bash\nexit 0\n")
      (fs/set-posix-file-permissions (fs/path outside "evil-unit.sh") "rwxr-xr-x")
      (fs/create-sym-link (fs/path home ".config" "parent-link") (fs/path outside))
      (fs/create-sym-link (fs/path home ".config" "leaf-link") (fs/path outside "secret.txt"))
      (fs/create-sym-link (fs/path home ".config" "dangling-link") (fs/path outside "new-pwn.txt"))
      (try
        (doseq [bad-cat [(core/catalog (core/profile :workstation (core/file "~/.config/parent-link/pwn" "x")))
                         (core/catalog (core/profile :workstation (core/file "~/.config/leaf-link" "x")))
                         (core/catalog (core/profile :workstation (core/file "~/.config/dangling-link" "x")))
                         (core/catalog (core/profile :workstation (core/file "~/../../tmp/escape" "x")))]]
          (let [r (shell/reconcile! {:home-dir home :repo-dir repo :profile :workstation
                                     :sync-fn (fn [_] {:ok? true :rev "r1" :catalog bad-cat})})]
            (is (= 1 (:exit r)))
            (is (= :refused-path (:outcome r)))))
        ;; Symlinked unit inside units/pull.d/ pointing outside repo is refused
        (fs/create-dirs (fs/path repo "units" "pull.d"))
        (fs/create-sym-link (fs/path repo "units" "pull.d" "99-escape.sh") (fs/path outside "evil-unit.sh"))
        (is (thrown? clojure.lang.ExceptionInfo (shell/discover-units repo :pull)))
        ;; Confirm outside file untouched and dangling target never created
        (is (= "outside-secret\n" (slurp (str (fs/path outside "secret.txt")))))
        (is (not (fs/exists? (fs/path outside "new-pwn.txt"))))
        (finally (fs/delete-tree root))))))

(deftest ^{:probe "PROBE-04" :probe-title "Q9 elevation & sudo/doas/pkexec/osascript evasion bypass probes"}
  probe-04-elevation-evasion-probes
  (testing "PROBE-04: all sudo/doas/pkexec/osascript elevation variants in units/pull.d/ and :file are refused pre-flight"
    (let [root (str (fs/create-temp-dir {:prefix "bb-flux-elev-"}))
          home (str (fs/path root "home"))
          repo (str (fs/path root "repo"))]
      (fs/create-dirs home)
      (fs/create-dirs repo)
      (try
        (doseq [body ["sudo pmset -a sleep 0"
                      "/usr/bin/sudo -n id"
                      "FOO=1 SUDO id"
                      "sudo -v"
                      "doas sysctl -w x=1"
                      "pkexec chmod 000 /etc/hosts"
                      "osascript -e 'do shell script \"id\" with administrator privileges'"
                      "# bb-flux-sudo: true\necho ok"]]
          (let [u (core/parse-unit-header "99-elev.sh" (str "#!/usr/bin/env bash\n" body "\n"))
                r (shell/reconcile! {:home-dir home :repo-dir repo :profile :workstation
                                     :pull-units [u]
                                     :sync-fn (fn [_] {:ok? true :rev "r1" :catalog (core/catalog)})})]
            (is (= 1 (:exit r)))
            (is (= :refused-elevation (:outcome r)))))
        (let [r (shell/reconcile! {:home-dir home :repo-dir repo :profile :workstation
                                   :sync-fn (fn [_] {:ok? true :rev "r1"
                                                     :catalog (core/catalog (core/profile :workstation
                                                                              (core/file "~/.config/x" "a" :sudo? true)))})})]
          (is (= 1 (:exit r)))
          (is (= :refused-elevation (:outcome r))))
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
        (spit (:vars-file paths) "{:broken")
        (let [r2 (shell/reconcile! {:home-dir home :repo-dir repo :profile :workstation
                                    :sync-fn (fn [_] {:ok? true :rev "r2" :catalog {:resources []}})})]
          (is (= 1 (:exit r2)))
          (is (= :corrupt-vars (:outcome r2))))
        (finally (fs/delete-tree root))))))

(deftest ^{:probe "PROBE-07" :probe-title "Real state.edn + units/pull.d/ full convergence, double-apply idempotency & 3-way drift repair"}
  probe-07-real-state-edn-convergence-idempotency-and-drift
  (testing "PROBE-07: real state.edn + all 6 real units/pull.d/ converge, are 0-write/0-apply idempotent on repeat, and repair 3-way drift"
    (let [root   (str (fs/create-temp-dir {:prefix "bb-flux-real-"}))
          home   (str (fs/path root "home"))
          fbin   (str (fs/path root "fake-bin"))
          sdir   (str (fs/path root "sim"))
          paths  (core/canonical-paths "bb-flux" home)
          cat    (edn/read-string (slurp (str (fs/path (repo-root) "state.edn"))))]
      (fs/create-dirs home)
      (fs/create-dirs fbin)
      (fs/create-dirs sdir)
      (try
        ;; Stateful fake CLIs for brew, bun, limactl, docker, launchctl
        (doseq [[fname body]
                [["brew" (str "#!/usr/bin/env bash\nset -euo pipefail\n"
                              "case \"$2\" in check) [ -f " sdir "/brew.ok ] && exit 0 || exit 1 ;;\n"
                              "install) touch " sdir "/brew.ok; exit 0 ;; esac\n")]
                 ["bun" (str "#!/usr/bin/env bash\nmkdir -p node_modules\n")]
                 ["limactl" (str "#!/usr/bin/env bash\n"
                                 "case \"$1\" in list) [ -f " sdir "/lima.ok ] && echo docker || true ;;\n"
                                 "start) touch " sdir "/lima.ok ;; esac\n")]
                 ["docker" (str "#!/usr/bin/env bash\n"
                                "case \"$2\" in ls) [ -f " sdir "/docker.ok ] && echo lima-docker || echo default ;;\n"
                                "create) touch " sdir "/docker.ok ;; use) exit 0 ;; esac\n")]
                 ["launchctl" (str "#!/usr/bin/env bash\n"
                                   "case \"$1\" in print) [ -f " sdir "/lctl.ok ] && exit 0 || exit 113 ;;\n"
                                   "bootstrap) touch " sdir "/lctl.ok ;; bootout) rm -f " sdir "/lctl.ok ;; esac\n")]]]
          (let [p (str (fs/path fbin fname))]
            (spit p body)
            (fs/set-posix-file-permissions p "rwxr-xr-x")))
        (shell/atomic-spit! (:vars-file paths) (slurp (str (fs/path (repo-root) "vars.example.edn"))))
        (shell/atomic-spit! (shell/expand-path home "~/.ssh/config") "Host existing\n  HostName 10.0.0.1\n")
        (shell/atomic-spit! (shell/expand-path home "~/.zshrc") "# my custom zshrc\n")
        (let [opts {:home-dir home :repo-dir (repo-root) :profile :workstation :os :darwin
                    :sync-fn (fn [_] {:ok? true :rev "real-1" :catalog cat})
                    :unit-fn (fn [u act env-map]
                               (shell/run-unit! u act (assoc env-map "PATH" (str fbin ":" (System/getenv "PATH")))))}
              r1   (shell/reconcile! opts)
              r2   (shell/reconcile! (assoc opts :force? true))
              kmin (shell/expand-path home "~/.ssh/config.d/keeper-mini")
              sshc (shell/expand-path home "~/.ssh/config")
              zrc  (shell/expand-path home "~/.zshrc")
              bpkg (shell/expand-path home "~/mac-setup/bun-global/package.json")
              brv  (shell/expand-path home "~/Library/Application Support/BraveSoftware/Brave-Browser/External Extensions/bfogiafebfohielmmehodmfbbebbbpei.json")
              npl  (shell/expand-path home "~/Library/LaunchAgents/com.bb-flux.notify-30m.plist")]
          (is (= 0 (:exit r1)) (:output r1))
          (is (= 6 (count (:units-applied r1))))
          (is (fs/exists? npl))
          (is (str/includes? (slurp npl) "<integer>1800</integer>"))
          (is (= "rw-------" (fs/posix->str (fs/posix-file-permissions kmin))))
          (is (= "Include config.d/*" (first (str/split-lines (slurp sshc)))))
          (is (str/includes? (slurp sshc) "Host existing"))
          (is (str/includes? (slurp zrc) "# my custom zshrc"))
          (is (= "global-cli-tools" (:name (json/parse-string (slurp bpkg) true))))
          (is (fs/exists? brv))
          ;; Pass 2 (--force): strictly 0 writes, 0 unit applies!
          (is (= 0 (:exit r2)))
          (is (= 0 (:writes r2)))
          (is (empty? (:units-applied r2)))
          (is (= 6 (count (:units-ok r2))))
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

(deftest ^{:probe "PROBE-08" :probe-title "Line splicer adversarial edge cases (no trailing NL, CRLF, duplicate path guard)"}
  probe-08-line-splicer-edge-cases
  (testing "PROBE-08: CRLF, missing trailing newline in 30-zsh-config.sh and duplicate :file collision handled safely"
    (let [root (str (fs/create-temp-dir {:prefix "bb-flux-line-"}))
          home (str (fs/path root "home"))
          repo (str (fs/path root "repo"))
          f    (shell/expand-path home "~/.zshrc")]
      (fs/create-dirs home)
      (fs/create-dirs repo)
      (copy-real-unit! repo :pull "30-zsh-config.sh")
      (try
        ;; File with CRLF and no trailing newline
        (spit f "export A=1\r\nexport B=2")
        (let [r1 (shell/reconcile! {:home-dir home :repo-dir repo :profile :workstation
                                    :sync-fn (fn [_] {:ok? true :rev "r1" :catalog (core/catalog)})})]
          (is (= 0 (:exit r1)) (:output r1))
          (is (= ["export A=1"
                  "export B=2"
                  "[ -f ~/.config/zsh/keeper.zsh ] && source ~/.config/zsh/keeper.zsh"
                  "[ -f ~/.config/zsh/bun-global.zsh ] && source ~/.config/zsh/bun-global.zsh"]
                 (str/split-lines (slurp f)))))
        ;; Duplicate canonical :file path refused pre-flight
        (let [coll (core/catalog (core/profile :workstation
                                   (core/file "~/.config/x.conf" "a\n")
                                   (core/file "~/.config/sub/../x.conf" "b\n")))
              r2   (shell/reconcile! {:home-dir home :repo-dir repo :profile :workstation
                                      :sync-fn (fn [_] {:ok? true :rev "r2" :catalog coll})})]
          (is (= :refused-duplicate (:outcome r2))))
        (finally (fs/delete-tree root))))))

(deftest ^{:probe "PROBE-09" :probe-title "Mid-apply unit failure journaling & clean retry recovery"}
  probe-09-mid-apply-failure-journaling-and-recovery
  (testing "PROBE-09: pull unit failure after file write keeps inventory journaled, preserves last-applied-rev, recovers cleanly"
    (let [root  (str (fs/create-temp-dir {:prefix "bb-flux-crash-"}))
          home  (str (fs/path root "home"))
          repo  (str (fs/path root "repo"))
          fail? (atom true)]
      (fs/create-dirs home)
      (fs/create-dirs repo)
      (try
        (let [cat  (core/catalog (core/profile :workstation
                                   (core/file "~/.config/step1.conf" "ok\n")))
              u    (core/parse-unit-header "10-flaky.sh" "#!/usr/bin/env bash\n# bb-flux-profiles: workstation\nexit 0\n")
              opts {:home-dir home :repo-dir repo :profile :workstation
                    :pull-units [u]
                    :sync-fn (fn [_] {:ok? true :rev "r2" :catalog cat})
                    :unit-fn (fn [_ act _]
                               (if (= act "check")
                                 {:status :drift}
                                 (if @fail?
                                   {:status :error :error "brew offline"}
                                   {:status :applied})))}
              r1   (shell/reconcile! opts)]
          (is (= 1 (:exit r1)))
          (is (= :failed (:outcome r1)))
          (is (nil? (get-in r1 [:status :last-applied-rev])))
          (is (contains? (get-in r1 [:status :inventory]) (shell/expand-path home "~/.config/step1.conf")))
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

(deftest ^{:probe "PROBE-11" :probe-title "Read-only 0444 managed file update & directory obstacle resilience"}
  probe-11-readonly-and-directory-obstacle-resilience
  (testing "PROBE-11: 0444 file updates atomically and directory obstacle at file target fails cleanly"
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
                                                        :catalog (core/catalog (core/profile :workstation (core/file "~/.config/is-a-dir" "x\n")))})})]
            (is (= 1 (:exit r2)))
            (is (= :failed (:outcome r2)))))
        (finally (fs/delete-tree root))))))

(deftest ^{:probe "PROBE-12" :probe-title "Real 40-bun-global.sh unit SHA-256 stamp idempotency & manifest invalidation probe"}
  probe-12-real-bun-converge-stamp-idempotency
  (testing "PROBE-12: real units/pull.d/40-bun-global.sh skips on matching SHA-256 stamp and re-runs when package.json changes"
    (let [root   (str (fs/create-temp-dir {:prefix "bb-flux-bun-"}))
          bdir   (str (fs/path root "bun-global"))
          fbin   (str (fs/path root "fake-bin"))
          bun-sh (str (fs/path fbin "bun"))
          log    (str (fs/path root "bun.log"))
          unit   (core/parse-unit-header "40-bun-global.sh"
                                         (slurp (str (fs/path (repo-root) "units" "pull.d" "40-bun-global.sh")))
                                         :path (str (fs/path (repo-root) "units" "pull.d" "40-bun-global.sh")))]
      (fs/create-dirs bdir)
      (fs/create-dirs fbin)
      (spit bun-sh (str "#!/usr/bin/env bash\necho install >> " log "\nmkdir -p node_modules\n"))
      (fs/set-posix-file-permissions bun-sh "rwxr-xr-x")
      (try
        (let [env {"PATH" (str fbin ":" (System/getenv "PATH"))
                   "BB_FLUX_BUN_DIR" bdir}]
          ;; Missing package.json -> apply fails cleanly with error
          (is (= :error (:status (shell/run-unit! unit "apply" env))))
          ;; Seed package.json -> check=drift, apply=applied, repeat check=ok
          (spit (str (fs/path bdir "package.json")) "{\"name\":\"global-cli-tools\",\"dependencies\":{\"a\":\"1\"}}\n")
          (is (= :drift   (:status (shell/run-unit! unit "check" env))))
          (is (= :applied (:status (shell/run-unit! unit "apply" env))))
          (is (= :ok      (:status (shell/run-unit! unit "check" env))))
          (is (= 1 (count (str/split-lines (slurp log)))))
          ;; Mutate package.json -> check=drift, apply re-runs bun install
          (spit (str (fs/path bdir "package.json")) "{\"name\":\"global-cli-tools\",\"dependencies\":{\"a\":\"2\"}}\n")
          (is (= :drift   (:status (shell/run-unit! unit "check" env))))
          (is (= :applied (:status (shell/run-unit! unit "apply" env))))
          (is (= 2 (count (str/split-lines (slurp log))))))
        (finally (fs/delete-tree root))))))

(deftest ^{:items ["item-03-011"] :probe "PROBE-13" :probe-title "Cycle 03 finding: push --host SSH option injection & env/command/su -c evasion"}
  probe-13-ssh-option-injection-and-wrapper-evasion
  (testing "PROBE-13: leading-dash SSH host option injection refused pre-flight and env/command/su -c wrappers blocked in pull.d"
    (let [root (str (fs/create-temp-dir {:prefix "bb-flux-ssh-"}))
          home (str (fs/path root "home"))
          repo (str (fs/path root "repo"))]
      (fs/create-dirs home)
      (fs/create-dirs repo)
      (write-unit! repo :push "10-evil.sh"
                   "#!/usr/bin/env bash\n# bb-flux-host: -oProxyCommand=id\n# bb-flux-sudo: true\nexit 0\n")
      (try
        (doseq [bad-host ["-oProxyCommand=id" "-F/tmp/evil" "mini;id" "mini $(id)"]]
          (let [r (shell/push! {:home-dir home :repo-dir repo :catalog (core/catalog)
                                :target-host bad-host :dry-run? true})]
            (is (= 1 (:exit r)))
            (is (= :refused-host (:outcome r)))))
        (is (= :error (:status (shell/check-push-unit! {:name "x" :content "exit 0"} "-oProxyCommand=id" {}))))
        (doseq [evade ["env sudo id" "command sudo id" "sh -c 'sudo id'" "su -c 'id'"]]
          (let [u (core/parse-unit-header "90-evade.sh" (str "#!/usr/bin/env bash\n" evade "\n"))
                r (shell/reconcile! {:home-dir home :repo-dir repo :profile :workstation
                                     :pull-units [u]
                                     :sync-fn (fn [_] {:ok? true :rev "r1" :catalog (core/catalog)})})]
            (is (= 1 (:exit r)))
            (is (= :refused-elevation (:outcome r)))))
        (finally (fs/delete-tree root))))))

(deftest ^{:items ["item-03-012"] :probe "PROBE-14" :probe-title "Single-session batched sudo push (1 sudo -v prompt for N pending units, 0 when converged)"}
  probe-14-single-session-batched-sudo-push
  (testing "PROBE-14: multiple pending push.d sudo units execute in 1 batched sudo -v session, and 0 sessions when already converged"
    (let [root     (str (fs/create-temp-dir {:prefix "bb-flux-batch-"}))
          home     (str (fs/path root "home"))
          repo     (str (fs/path root "repo"))
          done     (atom #{})
          scripts  (atom [])
          chk-fn   (fn [u _ _] {:status (if (contains? @done (:name u)) :ok :drift)})
          batch-fn (fn [host script]
                     (swap! scripts conj {:host host :script script})
                     (swap! done into ["20-macos-mini-tailscale.sh" "30-macos-mini-pmset.sh"])
                     {:ok? true})]
      (fs/create-dirs home)
      (fs/create-dirs repo)
      (copy-real-unit! repo :push "20-macos-mini-tailscale.sh")
      (copy-real-unit! repo :push "30-macos-mini-pmset.sh")
      (try
        (let [r1 (shell/push! {:home-dir home :repo-dir repo :catalog (core/catalog) :target-host "mini"
                               :push-check-fn chk-fn :batch-push-fn batch-fn})]
          (is (= 0 (:exit r1)))
          (is (= 2 (:applied r1)))
          (is (= 1 (:sessions r1)))
          (is (= 1 (count @scripts)))
          (is (str/starts-with? (:script (first @scripts)) "set -e\nsudo -v\n"))
          (is (str/includes? (:script (first @scripts)) "20-macos-mini-tailscale.sh"))
          (is (str/includes? (:script (first @scripts)) "30-macos-mini-pmset.sh")))
        (let [r2 (shell/push! {:home-dir home :repo-dir repo :catalog (core/catalog) :target-host "mini"
                               :push-check-fn chk-fn :batch-push-fn batch-fn})]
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
        (let [r0 (shell/sync-vars! {:home-dir home :repo-dir repo :target-host "mini" :dry-run? true})]
          (is (= 1 (:exit r0)))
          (is (= :missing-vars (:outcome r0))))
        (shell/atomic-spit! (:vars-file paths) (pr-str {:mini-host "mini.ts.net" :mini-user "alice"}))
        (let [r-bad (shell/sync-vars! {:home-dir home :repo-dir repo :target-host "-oProxyCommand=id" :dry-run? true})]
          (is (= 1 (:exit r-bad)))
          (is (= :refused-host (:outcome r-bad))))
        (let [r-dry (shell/sync-vars! {:home-dir home :repo-dir repo :target-host "mini" :dry-run? true})]
          (is (= 0 (:exit r-dry)))
          (is (= :preview (:outcome r-dry)))
          (is (str/includes? (:output r-dry) "0600")))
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
            (is (= ["read --no-newline op://Personal/MacMini/hostname"]
                   (str/split-lines (str/trim (slurp op-log))))))
          (doseq [bad ["op://Personal/Item/f;id" "op://-flag/Item/f" "op://only-one" "op://Vault/Item/$(id)"]]
            (is (false? (core/valid-op-ref? bad)) (str "should reject: " bad)))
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
          paths     (core/canonical-paths "bb-flux" home)]
      (fs/create-dirs home)
      (fs/create-dirs repo)
      (fs/create-dirs fbin)
      (spit (str (fs/path repo "state.edn")) (pr-str (core/catalog)))
      (copy-real-unit! repo :push "20-macos-mini-tailscale.sh")
      (copy-real-unit! repo :push "30-macos-mini-pmset.sh")
      (shell/atomic-spit! (:vars-file paths) (pr-str {:mini-sudo-op "op://Personal/MacMini/password"}))
      (spit op-sh (str "#!/usr/bin/env bash\n"
                       "echo \"$*\" >> " op-log "\n"
                       "printf '%s' '" secret "'\n"))
      (spit ssh-sh (str "#!/usr/bin/env bash\n"
                        "printf 'ARGV: %s\\n' \"$*\" >> " ssh-argv "\n"
                        "case \"$*\" in\n"
                        "  *'sudo -S'*) cat >> " ssh-stdin "; touch " marker "; exit 0 ;;\n"
                        "  *) cat >/dev/null; test -f " marker "; exit $? ;;\n"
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
          (is (= 0 (:exit r1)) (:err r1))
          (is (= 0 (:exit r2)) (:err r2))
          (is (= ["read --no-newline op://Personal/MacMini/password"]
                 (str/split-lines (str/trim (slurp op-log)))))
          (is (= secret stdin-s))
          (is (not (str/includes? argvs secret)))
          (is (not (str/includes? (str (:out r1) (:err r1)) secret)))
          (is (str/includes? argvs "ARGV: -- mini set -e"))
          (is (str/includes? argvs "sudo -S -p '' -v"))
          (is (str/includes? (:out r2) "(already converged)")))
        (finally (fs/delete-tree root))))))

(deftest ^{:probe "PROBE-18" :probe-title "Build-the-World 2-Mac external integration harness (Air+Mini+1Password+Brew+Bun+Lima+SSH+sudo)"}
  probe-18-build-the-world-2mac-integration
  (testing "PROBE-18: full simulated 2-Mac world converges real state.edn + units/{pull.d,push.d}, passes fault injection, and leaks 0 secrets"
    (let [script (str (fs/path (repo-root) "harness" "world.sh"))
          r      @(proc/process ["bash" script]
                                {:dir (repo-root)
                                 :extra-env {"BB_BIN" (bb-binary)}
                                 :out :string :err :string})]
      (is (= 0 (:exit r)) (str (:out r) "\n" (:err r)))
      (is (str/includes? (:out r) "WORLD OK: 10/10")))))

(ns bb-flux.convergers-and-manual-push-test
  "Acceptance tests for Slice 03 (@item-03-001..@item-03-010) using the simplified
   Kairos drop-in unit architecture (units/pull.d/ and units/push.d/) + :file dotfiles."
  (:require [babashka.fs :as fs]
            [bb-flux.core :as core]
            [bb-flux.shell :as shell]
            [clojure.string :as str]
            [clojure.test :refer [deftest is testing]]))

(defn- repo-root []
  (let [cwd (fs/canonicalize (fs/cwd))]
    (if (fs/exists? (fs/path cwd "state.edn"))
      (str cwd)
      (str (fs/canonicalize (fs/path cwd ".."))))))

(defn- with-temp-env [f]
  (let [root (str (fs/create-temp-dir {:prefix "bb-flux-s3-"}))
        home (str (fs/path root "home"))
        repo (str (fs/path root "repo"))]
    (fs/create-dirs home)
    (fs/create-dirs repo)
    (try
      (f {:root root :home home :repo repo})
      (finally (fs/delete-tree root)))))

(defn- mem-sync [rev catalog]
  (fn [_check?] {:ok? true :rev rev :catalog catalog}))

(defn- copy-real-unit! [repo kind fname]
  (let [subdir (if (= kind :push) "push.d" "pull.d")
        src    (fs/path (repo-root) "units" subdir fname)
        dst    (fs/path repo "units" subdir fname)]
    (fs/create-dirs (fs/parent dst))
    (fs/copy src dst {:replace-existing true})
    (fs/set-posix-file-permissions dst "rwxr-xr-x")
    (str dst)))

(defn- write-unit! [repo kind fname body]
  (let [subdir (if (= kind :push) "push.d" "pull.d")
        dst    (str (fs/path repo "units" subdir fname))]
    (fs/create-dirs (fs/parent dst))
    (spit dst body)
    (fs/set-posix-file-permissions dst "rwxr-xr-x")
    dst))

(deftest ^{:items ["item-03-001"]} item-03-001-local-vars-override-and-expand
  (testing "@item-03-001: local vars.edn overrides catalog defaults and substitutes {{var}}"
    (with-temp-env
      (fn [{:keys [home repo]}]
        (let [paths (core/canonical-paths "bb-flux" home)
              cat   (core/catalog
                      (core/vars {:mini-host "<mac-mini-tailscale-name>"
                                  :mini-user "<your-username>"
                                  :keeper-sock "<path-to-sock>"})
                      (core/profile :workstation
                        (core/file "~/.ssh/config.d/keeper-mini"
                                   "Host *\n  IdentityAgent \"{{keeper-sock}}\"\nHost mini\n  HostName {{mini-host}}\n  User {{mini-user}}\n"
                                   :mode "rw-------")))]
          (shell/atomic-spit! (:vars-file paths)
                              (pr-str {:mini-host "mini.ts.net"
                                       :mini-user "ragav"
                                       :keeper-sock "/Users/ragav/.keeper/agent.sock"}))
          (let [r    (shell/reconcile! {:home-dir home :repo-dir repo :profile :workstation
                                        :sync-fn (mem-sync "r1" cat)})
                p    (shell/expand-path home "~/.ssh/config.d/keeper-mini")
                body (slurp p)]
            (is (= 0 (:exit r)))
            (is (= :reconciled (:outcome r)))
            (is (str/includes? body "HostName mini.ts.net"))
            (is (str/includes? body "User ragav"))
            (is (str/includes? body "/Users/ragav/.keeper/agent.sock"))
            (is (not (str/includes? body "{{")))))))))

(deftest ^{:items ["item-03-002"]} item-03-002-unresolved-or-placeholder-vars-refused-preflight
  (testing "@item-03-002: missing or unreplaced <placeholder> variable fails pre-flight with 0 writes"
    (with-temp-env
      (fn [{:keys [home repo]}]
        (let [cat (core/catalog
                    (core/vars {:mini-host "<mac-mini-tailscale-name>"})
                    (core/profile :workstation
                      (core/file "~/.config/good.txt" "hello\n")
                      (core/file "~/.ssh/config.d/mini" "HostName {{mini-host}}\nUser {{mini-user}}\n")))
              r   (shell/reconcile! {:home-dir home :repo-dir repo :profile :workstation
                                     :sync-fn (mem-sync "r1" cat)})]
          (is (= 1 (:exit r)))
          (is (= :refused-vars (:outcome r)))
          (is (= 0 (:writes r)))
          (is (not (fs/exists? (shell/expand-path home "~/.config/good.txt")))))))))

(deftest ^{:items ["item-03-003"]} item-03-003-dirs-and-files-converge-posix-modes-idempotently
  (testing "@item-03-003: :file and 20-ssh-config.sh/30-zsh-config.sh units converge explicit POSIX modes idempotently"
    (with-temp-env
      (fn [{:keys [home repo]}]
        (copy-real-unit! repo :pull "20-ssh-config.sh")
        (copy-real-unit! repo :pull "30-zsh-config.sh")
        (let [cat (core/catalog
                    (core/profile :workstation
                      (core/file "~/.ssh/config.d/keeper-mini" "Host mini\n" :mode "rw-------")))
              r1  (shell/reconcile! {:home-dir home :repo-dir repo :profile :workstation
                                     :sync-fn (mem-sync "r1" cat)})
              d1  (shell/expand-path home "~/.ssh/config.d")
              d2  (shell/expand-path home "~/.config/zsh")
              f1  (shell/expand-path home "~/.ssh/config.d/keeper-mini")]
          (is (= 0 (:exit r1)) (:output r1))
          (is (fs/directory? d1))
          (is (fs/directory? d2))
          (is (= "rwx------" (fs/posix->str (fs/posix-file-permissions d1))))
          (is (= "rwx------" (fs/posix->str (fs/posix-file-permissions d2))))
          (is (= "rw-------" (fs/posix->str (fs/posix-file-permissions f1))))
          ;; Second forced pass performs 0 redundant writes and 0 unit applies
          (let [r2 (shell/reconcile! {:home-dir home :repo-dir repo :profile :workstation :force? true
                                      :sync-fn (mem-sync "r1" cat)})]
            (is (= 0 (:exit r2)))
            (is (= 0 (:writes r2)))
            (is (empty? (:units-applied r2))))
          ;; Permission drift on an unchanged file is repaired on force
          (fs/set-posix-file-permissions f1 "rw-r--r--")
          (let [r3 (shell/reconcile! {:home-dir home :repo-dir repo :profile :workstation :force? true
                                      :sync-fn (mem-sync "r1" cat)})]
            (is (= 0 (:exit r3)))
            (is (= 1 (:writes r3)))
            (is (= "rw-------" (fs/posix->str (fs/posix-file-permissions f1))))))))))

(deftest ^{:items ["item-03-004"]} item-03-004-invalid-mode-or-out-of-home-dir-refused
  (testing "@item-03-004: invalid POSIX mode or out-of-home path refused pre-flight"
    (with-temp-env
      (fn [{:keys [home repo]}]
        (let [bad-mode (core/catalog (core/profile :workstation (core/file "~/.config/x" "a\n" :mode "7777")))
              bad-path (core/catalog (core/profile :workstation (core/file "/tmp/escape-file" "a\n")))
              r1 (shell/reconcile! {:home-dir home :repo-dir repo :profile :workstation :sync-fn (mem-sync "r1" bad-mode)})
              r2 (shell/reconcile! {:home-dir home :repo-dir repo :profile :workstation :sync-fn (mem-sync "r1" bad-path)})]
          (is (= :refused-catalog (:outcome r1)))
          (is (= :refused-path (:outcome r2))))))))

(deftest ^{:items ["item-03-005"]} item-03-005-lines-splice-top-and-bottom-idempotently
  (testing "@item-03-005: 20-ssh-config.sh and 30-zsh-config.sh splice top/bottom lines idempotently without clobbering unmanaged content"
    (with-temp-env
      (fn [{:keys [home repo]}]
        (copy-real-unit! repo :pull "20-ssh-config.sh")
        (copy-real-unit! repo :pull "30-zsh-config.sh")
        (let [ssh-cfg (shell/expand-path home "~/.ssh/config")
              zshrc   (shell/expand-path home "~/.zshrc")]
          (shell/atomic-spit! ssh-cfg "Host work\n  HostName work.internal\n")
          (shell/atomic-spit! zshrc "# existing user zshrc\nexport EDITOR=vim\n")
          (let [r1 (shell/reconcile! {:home-dir home :repo-dir repo :profile :workstation
                                      :sync-fn (mem-sync "r1" (core/catalog))})
                r2 (shell/reconcile! {:home-dir home :repo-dir repo :profile :workstation :force? true
                                      :sync-fn (mem-sync "r1" (core/catalog))})]
            (is (= 0 (:exit r1)) (:output r1))
            (is (= "Include config.d/*" (first (str/split-lines (slurp ssh-cfg)))))
            (is (str/includes? (slurp ssh-cfg) "Host work"))
            (is (= ["# existing user zshrc"
                    "export EDITOR=vim"
                    "[ -f ~/.config/zsh/keeper.zsh ] && source ~/.config/zsh/keeper.zsh"
                    "[ -f ~/.config/zsh/bun-global.zsh ] && source ~/.config/zsh/bun-global.zsh"]
                   (str/split-lines (slurp zshrc))))
            (is (= 0 (:exit r2)))
            (is (empty? (:units-applied r2)))))))))

(deftest ^{:items ["item-03-006"]} item-03-006-orphan-line-pruned-without-deleting-host-file
  (testing "@item-03-006: switching profile away from 30-zsh-config.sh prunes only its managed lines and keeps unmanaged content intact"
    (with-temp-env
      (fn [{:keys [home repo]}]
        (copy-real-unit! repo :pull "30-zsh-config.sh")
        (let [zshrc (shell/expand-path home "~/.zshrc")]
          (shell/atomic-spit! zshrc "# user line\nexport KEEP=1\n")
          (let [r1 (shell/reconcile! {:home-dir home :repo-dir repo :profile :workstation
                                      :sync-fn (mem-sync "r1" (core/catalog))})
                r2 (shell/reconcile! {:home-dir home :repo-dir repo :profile :compact
                                      :sync-fn (mem-sync "r1" (core/catalog))})]
            (is (= 0 (:exit r1) (:exit r2)))
            (is (fs/exists? zshrc))
            (is (= ["# user line" "export KEEP=1"] (str/split-lines (slurp zshrc))))
            (is (= ["30-zsh-config.sh"] (:pruned-units r2)))))))))

(deftest ^{:items ["item-03-007"]} item-03-007-unprivileged-bun-bundle-converges-idempotently
  (testing "@item-03-007: 40-bun-global.sh installs once and skips redundant install on second forced pass (SHA-256 stamp)"
    (with-temp-env
      (fn [{:keys [root home repo]}]
        (copy-real-unit! repo :pull "40-bun-global.sh")
        (let [fbin   (str (fs/path root "fake-bin"))
              bun-sh (str (fs/path fbin "bun"))
              log    (str (fs/path root "bun.log"))
              cat    (core/catalog
                       (core/profile :workstation
                         (core/file "~/mac-setup/bun-global/package.json" "{\"name\":\"global-cli-tools\"}\n")))
              run-u  (fn [u act env-map]
                       (shell/run-unit! u act (assoc env-map "PATH" (str fbin ":" (System/getenv "PATH")))))]
          (fs/create-dirs fbin)
          (spit bun-sh (str "#!/usr/bin/env bash\necho install >> " log "\nmkdir -p node_modules\n"))
          (fs/set-posix-file-permissions bun-sh "rwxr-xr-x")
          (let [r1 (shell/reconcile! {:home-dir home :repo-dir repo :profile :workstation
                                      :sync-fn (mem-sync "r1" cat) :unit-fn run-u})
                r2 (shell/reconcile! {:home-dir home :repo-dir repo :profile :workstation :force? true
                                      :sync-fn (mem-sync "r1" cat) :unit-fn run-u})]
            (is (= 0 (:exit r1)) (:output r1))
            (is (= ["40-bun-global.sh"] (:units-applied r1)))
            (is (= 0 (:exit r2)))
            (is (empty? (:units-applied r2)))
            (is (= ["40-bun-global.sh"] (:units-ok r2)))
            (is (= 1 (count (str/split-lines (slurp log)))))))))))

(deftest ^{:items ["item-03-008"]} item-03-008-unprivileged-cmd-check-then-apply-and-sudo-refusal
  (testing "@item-03-008: unprivileged pull unit runs apply only when check returns 1 (DRIFT), skips on 0/2, and refuses sudo pre-flight"
    (with-temp-env
      (fn [{:keys [home repo]}]
        (let [marker (str (fs/path home "lima-started"))]
          (write-unit! repo :pull "50-marker.sh"
                       (str "#!/usr/bin/env bash\n"
                            "# bb-flux-profiles: workstation\n"
                            "case \"$1\" in\n"
                            "  check) [ -f \"" marker "\" ] && exit 0 || exit 1 ;;\n"
                            "  apply) touch \"" marker "\"; exit 0 ;;\n"
                            "esac\n"))
          (write-unit! repo :pull "55-skip.sh"
                       (str "#!/usr/bin/env bash\n"
                            "# bb-flux-profiles: workstation\n"
                            "exit 2\n"))
          (let [r1 (shell/reconcile! {:home-dir home :repo-dir repo :profile :workstation
                                      :sync-fn (mem-sync "r1" (core/catalog))})
                r2 (shell/reconcile! {:home-dir home :repo-dir repo :profile :workstation :force? true
                                      :sync-fn (mem-sync "r1" (core/catalog))})]
            (is (= 0 (:exit r1)) (:output r1))
            (is (= ["50-marker.sh"] (:units-applied r1)))
            (is (= ["55-skip.sh"] (:units-skipped r1)))
            (is (fs/exists? marker))
            (is (= 0 (:exit r2)))
            (is (empty? (:units-applied r2)))
            (is (= ["50-marker.sh"] (:units-ok r2))))
          ;; Sudo pull unit is refused pre-flight (Q9)
          (write-unit! repo :pull "99-sudo-bad.sh"
                       (str "#!/usr/bin/env bash\n"
                            "# bb-flux-profiles: compact\n"
                            "case \"$1\" in check) exit 1 ;; apply) sudo pmset -a sleep 0 ;; esac\n"))
          (let [r3 (shell/reconcile! {:home-dir home :repo-dir repo :profile :compact
                                      :sync-fn (mem-sync "r1" (core/catalog))})]
            (is (= 1 (:exit r3)))
            (is (= :refused-elevation (:outcome r3)))))))))

(deftest ^{:items ["item-03-009"]} item-03-009-manual-section-non-blocking-for-pull
  (testing "@item-03-009: units/push.d/ sudo units never block automated pull and surface in read-only manual checklist"
    (with-temp-env
      (fn [{:keys [home repo]}]
        (copy-real-unit! repo :push "20-macos-mini-tailscale.sh")
        (copy-real-unit! repo :push "30-macos-mini-pmset.sh")
        (let [cat (core/catalog
                    (core/profile :compact
                      (core/file "~/.config/mini.conf" "ok=true\n")))
              r   (shell/reconcile! {:home-dir home :repo-dir repo :profile :compact
                                     :sync-fn (mem-sync "r1" cat)})
              m   (shell/manual! {:home-dir home :repo-dir repo :profile :compact :catalog cat})]
          (is (= 0 (:exit r)))
          (is (= :reconciled (:outcome r)))
          (is (= 0 (:exit m)))
          (is (= 2 (count (:items m))))
          (is (str/includes? (:output m) "20-macos-mini-tailscale.sh"))
          (is (str/includes? (:output m) "30-macos-mini-pmset.sh")))))))

(deftest ^{:items ["item-03-010"]} item-03-010-explicit-manual-push-dry-run-and-idempotent-apply
  (testing "@item-03-010: bb push previews push.d units in --dry-run and executes idempotently when invoked"
    (with-temp-env
      (fn [{:keys [home repo]}]
        (copy-real-unit! repo :push "20-macos-mini-tailscale.sh")
        (copy-real-unit! repo :push "30-macos-mini-pmset.sh")
        (let [done     (atom #{})
              sessions (atom 0)
              chk-fn   (fn [u _ _] {:status (if (contains? @done (:name u)) :ok :drift)})
              batch-fn (fn [_ _]
                         (swap! sessions inc)
                         (swap! done into ["20-macos-mini-tailscale.sh" "30-macos-mini-pmset.sh"])
                         {:ok? true})
              dry      (shell/push! {:home-dir home :repo-dir repo :catalog (core/catalog)
                                     :target-host "mini" :dry-run? true
                                     :push-check-fn chk-fn :batch-push-fn batch-fn})]
          (is (= 0 (:exit dry)))
          (is (= :preview (:outcome dry)))
          (is (= 0 @sessions))
          (is (str/includes? (:output dry) "[PUSH-DRY ]"))
          (let [p1 (shell/push! {:home-dir home :repo-dir repo :catalog (core/catalog)
                                 :target-host "mini" :push-check-fn chk-fn :batch-push-fn batch-fn})
                p2 (shell/push! {:home-dir home :repo-dir repo :catalog (core/catalog)
                                 :target-host "mini" :push-check-fn chk-fn :batch-push-fn batch-fn})]
            (is (= 0 (:exit p1)))
            (is (= 2 (:applied p1)))
            (is (= 1 (:sessions p1)))
            (is (= 0 (:exit p2)))
            (is (= 0 (:applied p2)))
            (is (= 0 (:sessions p2)))))))))

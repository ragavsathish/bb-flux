(ns bb-flux.convergers-and-manual-push-test
  "Acceptance tests for Slice 03 (@item-03-001..@item-03-010):
   template vars + local overrides, dir/file POSIX modes, idempotent line splicing & line pruning,
   unprivileged bun-bundle & check-apply cmd convergers, and Pull-vs-Sudo-Push separation."
  (:require [babashka.fs :as fs]
            [bb-flux.core :as core]
            [bb-flux.shell :as shell]
            [clojure.string :as str]
            [clojure.test :refer [deftest is testing]]))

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
          (let [r (shell/reconcile! {:home-dir home :repo-dir repo :profile :workstation
                                     :sync-fn (mem-sync "r1" cat)})
                p (shell/expand-path home "~/.ssh/config.d/keeper-mini")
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
  (testing "@item-03-003: :dir and :file converge explicit POSIX permissions idempotently"
    (with-temp-env
      (fn [{:keys [home repo]}]
        (let [cat (core/catalog
                    (core/profile :workstation
                      (core/dir "~/.ssh/config.d" :mode "rwx------")
                      (core/dir "~/.config/zsh" :mode "0700")
                      (core/file "~/.ssh/config.d/keeper-mini" "Host mini\n" :mode "rw-------")))
              r1  (shell/reconcile! {:home-dir home :repo-dir repo :profile :workstation
                                     :sync-fn (mem-sync "r1" cat)})
              d1  (shell/expand-path home "~/.ssh/config.d")
              d2  (shell/expand-path home "~/.config/zsh")
              f1  (shell/expand-path home "~/.ssh/config.d/keeper-mini")]
          (is (= 0 (:exit r1)))
          (is (fs/directory? d1))
          (is (= "rwx------" (fs/posix->str (fs/posix-file-permissions d1))))
          (is (= "rwx------" (fs/posix->str (fs/posix-file-permissions d2))))
          (is (= "rw-------" (fs/posix->str (fs/posix-file-permissions f1))))
          ;; Second forced pass performs 0 redundant writes
          (let [r2 (shell/reconcile! {:home-dir home :repo-dir repo :profile :workstation :force? true
                                      :sync-fn (mem-sync "r1" cat)})]
            (is (= 0 (:exit r2)))
            (is (= 0 (:writes r2))))
          ;; Permission drift on an unchanged file is repaired on force
          (fs/set-posix-file-permissions f1 "rw-r--r--")
          (let [r3 (shell/reconcile! {:home-dir home :repo-dir repo :profile :workstation :force? true
                                      :sync-fn (mem-sync "r1" cat)})]
            (is (= 0 (:exit r3)))
            (is (= 1 (:writes r3)))
            (is (= "rw-------" (fs/posix->str (fs/posix-file-permissions f1))))))))))

(deftest ^{:items ["item-03-004"]} item-03-004-invalid-mode-or-out-of-home-dir-refused
  (testing "@item-03-004: invalid POSIX mode or out-of-home dir/bun-bundle refused pre-flight"
    (with-temp-env
      (fn [{:keys [home repo]}]
        (let [bad-mode (core/catalog (core/profile :workstation (core/dir "~/.config/zsh" :mode "7777")))
              bad-dir  (core/catalog (core/profile :workstation (core/dir "/tmp/escape-dir")))
              bad-bun  (core/catalog (core/profile :workstation (core/bun-bundle "/tmp/escape-bun")))
              r1 (shell/reconcile! {:home-dir home :repo-dir repo :profile :workstation :sync-fn (mem-sync "r1" bad-mode)})
              r2 (shell/reconcile! {:home-dir home :repo-dir repo :profile :workstation :sync-fn (mem-sync "r1" bad-dir)})
              r3 (shell/reconcile! {:home-dir home :repo-dir repo :profile :workstation :sync-fn (mem-sync "r1" bad-bun)})]
          (is (= :refused-catalog (:outcome r1)))
          (is (= :refused-path (:outcome r2)))
          (is (= :refused-path (:outcome r3))))))))

(deftest ^{:items ["item-03-005"]} item-03-005-lines-splice-top-and-bottom-idempotently
  (testing "@item-03-005: :line splices at :top and :bottom without clobbering unmanaged lines"
    (with-temp-env
      (fn [{:keys [home repo]}]
        (let [ssh-cfg (shell/expand-path home "~/.ssh/config")
              zshrc   (shell/expand-path home "~/.zshrc")]
          (shell/atomic-spit! ssh-cfg "Host work\n  HostName work.internal\n")
          (shell/atomic-spit! zshrc "# existing user zshrc\nexport EDITOR=vim\n")
          (let [cat (core/catalog
                      (core/profile :workstation
                        (core/line "~/.ssh/config" "Include config.d/*" :position :top)
                        (core/line "~/.zshrc" "[ -f ~/.config/zsh/keeper.zsh ] && source ~/.config/zsh/keeper.zsh")
                        (core/line "~/.zshrc" "[ -f ~/.config/zsh/bun-global.zsh ] && source ~/.config/zsh/bun-global.zsh")))
                r1  (shell/reconcile! {:home-dir home :repo-dir repo :profile :workstation
                                       :sync-fn (mem-sync "r1" cat)})
                r2  (shell/reconcile! {:home-dir home :repo-dir repo :profile :workstation :force? true
                                       :sync-fn (mem-sync "r1" cat)})]
            (is (= 0 (:exit r1)))
            (is (= "Include config.d/*" (first (str/split-lines (slurp ssh-cfg)))))
            (is (str/includes? (slurp ssh-cfg) "Host work"))
            (is (= ["# existing user zshrc"
                    "export EDITOR=vim"
                    "[ -f ~/.config/zsh/keeper.zsh ] && source ~/.config/zsh/keeper.zsh"
                    "[ -f ~/.config/zsh/bun-global.zsh ] && source ~/.config/zsh/bun-global.zsh"]
                   (str/split-lines (slurp zshrc))))
            (is (= 0 (:exit r2)))
            (is (= 0 (:writes r2)))))))))

(deftest ^{:items ["item-03-006"]} item-03-006-orphan-line-pruned-without-deleting-host-file
  (testing "@item-03-006: removing a :line prunes only that line and keeps unmanaged content intact"
    (with-temp-env
      (fn [{:keys [home repo]}]
        (let [zshrc (shell/expand-path home "~/.zshrc")]
          (shell/atomic-spit! zshrc "# user line\n")
          (let [cat1 (core/catalog
                       (core/profile :workstation
                         (core/line "~/.zshrc" "source ~/.config/zsh/keeper.zsh")
                         (core/line "~/.zshrc" "source ~/.config/zsh/bun-global.zsh")))
                cat2 (core/catalog
                       (core/profile :workstation
                         (core/line "~/.zshrc" "source ~/.config/zsh/keeper.zsh")))
                r1 (shell/reconcile! {:home-dir home :repo-dir repo :profile :workstation :sync-fn (mem-sync "r1" cat1)})
                r2 (shell/reconcile! {:home-dir home :repo-dir repo :profile :workstation :sync-fn (mem-sync "r2" cat2)})]
            (is (= 0 (:exit r1)))
            (is (= 0 (:exit r2)))
            (is (fs/exists? zshrc))
            (is (= ["# user line" "source ~/.config/zsh/keeper.zsh"] (str/split-lines (slurp zshrc))))
            (is (= [[zshrc "source ~/.config/zsh/bun-global.zsh"]] (:pruned-lines r2)))))))))

(deftest ^{:items ["item-03-007"]} item-03-007-unprivileged-bun-bundle-converges-idempotently
  (testing "@item-03-007: :bun-bundle installs once and skips redundant install on second pass"
    (with-temp-env
      (fn [{:keys [home repo]}]
        (let [installed (atom #{})
              calls     (atom 0)
              bun-fn    (fn [dir]
                          (swap! calls inc)
                          (if (contains? @installed dir)
                            {:ok? true :installed? false}
                            (do (swap! installed conj dir) {:ok? true :installed? true})))
              cat       (core/catalog
                          (core/profile :workstation
                            (core/file "~/mac-setup/bun-global/package.json" "{\"name\":\"global-cli-tools\"}\n")
                            (core/bun-bundle "~/mac-setup/bun-global")))
              r1 (shell/reconcile! {:home-dir home :repo-dir repo :profile :workstation
                                    :sync-fn (mem-sync "r1" cat) :bun-fn bun-fn})
              r2 (shell/reconcile! {:home-dir home :repo-dir repo :profile :workstation :force? true
                                    :sync-fn (mem-sync "r1" cat) :bun-fn bun-fn})]
          (is (= 0 (:exit r1)))
          (is (= 1 (:bundles-installed r1)))
          (is (= 0 (:exit r2)))
          (is (= 0 (:bundles-installed r2)))
          (is (= 2 @calls)))))))

(deftest ^{:items ["item-03-008"]} item-03-008-unprivileged-cmd-check-then-apply-and-sudo-refusal
  (testing "@item-03-008: unprivileged :cmd runs apply only when check fails, and refuses sudo commands"
    (with-temp-env
      (fn [{:keys [home repo]}]
        (let [marker (str (fs/path home "lima-started"))
              cat    (core/catalog
                       (core/profile :workstation
                         (core/cmd "Start Lima" (str "test -f " marker) (str "touch " marker))))
              r1 (shell/reconcile! {:home-dir home :repo-dir repo :profile :workstation :sync-fn (mem-sync "r1" cat)})
              r2 (shell/reconcile! {:home-dir home :repo-dir repo :profile :workstation :force? true :sync-fn (mem-sync "r1" cat)})
              sudo-cat (core/catalog
                         (core/profile :compact
                           (core/cmd "Keep awake" "false" "sudo pmset -a sleep 0")))
              r3 (shell/reconcile! {:home-dir home :repo-dir repo :profile :compact :sync-fn (mem-sync "r1" sudo-cat)})]
          (is (= 0 (:exit r1)))
          (is (= 1 (:cmds-applied r1)))
          (is (fs/exists? marker))
          (is (= 0 (:exit r2)))
          (is (= 0 (:cmds-applied r2)))
          (is (= 1 (:exit r3)))
          (is (= :refused-elevation (:outcome r3))))))))

(deftest ^{:items ["item-03-009"]} item-03-009-manual-section-non-blocking-for-pull
  (testing "@item-03-009: :manual sudo steps never block automated pull and appear in read-only manual checklist"
    (with-temp-env
      (fn [{:keys [home repo]}]
        (let [cat (core/catalog
                    (core/profile :compact
                      (core/file "~/.config/mini.conf" "ok=true\n"))
                    (core/manual
                      {:type :brew-service :host "mini" :profiles #{:compact} :service "tailscale" :sudo? true}
                      {:type :cmd :host "mini" :profiles #{:compact}
                       :name "Keep Mac mini awake"
                       :check "pmset -g custom | grep -q 'sleep[[:space:]]*0'"
                       :apply "sudo pmset -a sleep 0 disksleep 0 autorestart 1 womp 1"
                       :sudo? true}))
              r   (shell/reconcile! {:home-dir home :repo-dir repo :profile :compact
                                     :sync-fn (mem-sync "r1" cat)})
              m   (shell/manual! {:home-dir home :repo-dir repo :profile :compact :catalog cat})]
          (is (= 0 (:exit r)))
          (is (= :reconciled (:outcome r)))
          (is (= 0 (:exit m)))
          (is (= 2 (count (:items m))))
          (is (str/includes? (:output m) "sudo brew services start tailscale"))
          (is (str/includes? (:output m) "sudo pmset -a sleep 0")))))))

(deftest ^{:items ["item-03-010"]} item-03-010-explicit-manual-push-dry-run-and-idempotent-apply
  (testing "@item-03-010: bb push previews in --dry-run and executes idempotently when invoked"
    (with-temp-env
      (fn [{:keys [home repo]}]
        (let [cat (core/catalog
                    (core/manual
                      {:type :brew-service :host "mini" :profiles #{:compact} :service "tailscale" :sudo? true}
                      {:type :cmd :host "mini" :profiles #{:compact}
                       :name "Keep Mac mini awake"
                       :check "pmset -g custom | grep -q 'sleep[[:space:]]*0'"
                       :apply "sudo pmset -a sleep 0 disksleep 0 autorestart 1 womp 1"
                       :sudo? true}))
              ran (atom [])
              done (atom #{})
              push-fn (fn [st]
                        (swap! ran conj (:name st))
                        (if (contains? @done (:name st))
                          {:ok? true :applied? false}
                          (do (swap! done conj (:name st)) {:ok? true :applied? true})))
              dry (shell/push! {:home-dir home :repo-dir repo :catalog cat
                                :target-host "mini" :dry-run? true :push-fn push-fn})]
          (is (= 0 (:exit dry)))
          (is (= :preview (:outcome dry)))
          (is (empty? @ran))
          (is (str/includes? (:output dry) "[PUSH-DRY ]"))
          (let [p1 (shell/push! {:home-dir home :repo-dir repo :catalog cat
                                 :target-host "mini" :push-fn push-fn})
                p2 (shell/push! {:home-dir home :repo-dir repo :catalog cat
                                 :target-host "mini" :push-fn push-fn})]
            (is (= 0 (:exit p1)))
            (is (= 2 (:applied p1)))
            (is (= 0 (:exit p2)))
            (is (= 0 (:applied p2)))))))))

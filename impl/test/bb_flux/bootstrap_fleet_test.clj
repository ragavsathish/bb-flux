(ns bb-flux.bootstrap-fleet-test
  "Acceptance suite covering all 11 Slice 02 scenarios (@item-02-001..@item-02-011)
   with Kairos-inspired drop-in units (units/pull.d/ and units/push.d/) and
   cross-platform enrollment (macOS LaunchAgent + Ubuntu systemd --user timer)."
  (:require [babashka.fs :as fs]
            [babashka.process :as proc]
            [bb-flux.core :as core :refer [catalog file hosts profile]]
            [bb-flux.shell :as shell]
            [clojure.string :as str]
            [clojure.test :refer [deftest is testing]]))

(defn- git! [dir & args]
  (let [r @(proc/process (into ["git"] args) {:dir (str dir) :out :string :err :string})]
    (when-not (zero? (:exit r))
      (throw (ex-info (str "git failed: " (str/join " " args) " -> " (:err r)) r)))
    (str/trim (:out r))))

(defn- make-env []
  (let [root   (fs/real-path (fs/create-temp-dir {:prefix "bb-flux-s2-"}))
        home   (fs/path root "home")
        origin (fs/path root "origin.git")
        author (fs/path root "author")
        local  (fs/path home "fleet-ops")]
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
     :opts {:fleet-name "fleet-ops" :home-dir (str home) :repo-dir (str local)
            :hostname "compact-host" :os :darwin
            :now-fn (constantly "2026-12-06T12:00:00Z")}}))

(defn- write-unit! [dir kind fname body]
  (let [udir (fs/path dir "units" (if (= kind :push) "push.d" "pull.d"))
        p    (str (fs/path udir fname))]
    (fs/create-dirs udir)
    (spit p body)
    (fs/set-posix-file-permissions p "rwxr-xr-x")
    p))

(defn- publish! [env cat-map msg]
  (spit (str (fs/path (:author env) "state.edn")) (pr-str cat-map))
  (git! (:author env) "add" "-A")
  (git! (:author env) "commit" "--allow-empty" "-m" msg)
  (git! (:author env) "push" "origin" "main")
  (git! (:author env) "rev-parse" "--short" "HEAD"))

(defmacro with-env [[sym] & body]
  `(let [~sym (make-env)]
     (try ~@body (finally (fs/delete-tree (:root ~sym))))))

(deftest full-clojure-dsl-composition
  (testing "Minimal Clojure DSL composes hosts, vars, profiles, and templated :file entries into plain EDN"
    (let [c (catalog
              (hosts {"macbook-pro" :workstation "mac-mini" :compact "thinkpad-t480" :ubuntu-t480})
              (profile #{:workstation :compact}
                (file "~/.config/aliases.sh" "alias ll='ls -la'\n"))
              (profile :ubuntu-t480
                (file "~/.config/ubuntu.conf" "os=ubuntu\n")))]
      (is (= {"macbook-pro" :workstation "mac-mini" :compact "thinkpad-t480" :ubuntu-t480} (:hosts c)))
      (is (= 2 (count (:resources c))))
      (is (= #{:workstation :compact} (:profiles (first (:resources c)))))
      (is (= #{:ubuntu-t480} (:profiles (second (:resources c))))))))

(deftest ^{:items ["item-02-001" "item-02-002"]} item-02-001-and-002-unprivileged-idempotent-enrollment
  (with-env [env]
    (testing "@item-02-001: macOS LaunchAgent enrollment aligns all operational surfaces to canonical fleet-id without elevation"
      (let [r1    (shell/enroll! (assoc (:opts env) :os :darwin))
            paths (:paths r1)
            plist (:scheduler-plist paths)]
        (is (= 0 (:exit r1)))
        (is (= :launchd (:scheduler r1)))
        (is (= 1 (:writes r1)))
        (is (= (str (:home env) "/fleet-ops") (:working-copy paths)))
        (is (= (str (:home env) "/.ssh/fleet-ops-deploy") (:deploy-key paths)))
        (is (= (str (:home env) "/.local/state/fleet-ops") (:state-dir paths)))
        (is (= "com.local.fleet-ops" (:scheduler-label paths)))
        (is (str/starts-with? plist (str (:home env) "/Library/LaunchAgents/com.local.fleet-ops.plist")))
        (is (fs/exists? plist))
        (is (str/includes? (slurp plist) "<string>com.local.fleet-ops</string>"))))
    (testing "@item-02-002: Repeating macOS enrollment performs zero file mutations"
      (let [r2 (shell/enroll! (assoc (:opts env) :os :darwin))]
        (is (= 0 (:exit r2)))
        (is (= 0 (:writes r2)))))
    (testing "@item-02-001 & @item-02-002: Ubuntu/Linux systemd --user timer enrollment is aligned & idempotent"
      (let [calls (atom [])
            enabled? (atom false)
            ctl-fn (fn [args]
                     (swap! calls conj args)
                     (cond
                       (= "is-enabled" (first args)) {:ok? @enabled?}
                       (= "enable" (first args))     (do (reset! enabled? true) {:ok? true})
                       :else                         {:ok? true}))
            r1 (shell/enroll! (assoc (:opts env) :os :linux :systemctl-fn ctl-fn))
            svc (get-in r1 [:paths :systemd-service])
            tmr (get-in r1 [:paths :systemd-timer])
            r2 (shell/enroll! (assoc (:opts env) :os :linux :systemctl-fn ctl-fn))]
        (is (= 0 (:exit r1) (:exit r2)))
        (is (= :systemd-user (:scheduler r1)))
        (is (= 2 (:writes r1)))
        (is (= 0 (:writes r2)))
        (is (true? (:activated? r1)))
        (is (false? (:activated? r2)))
        (is (fs/exists? svc))
        (is (fs/exists? tmr))
        (is (str/includes? (slurp svc) "fleet-ops/impl/bb.edn reconcile"))
        (is (str/includes? (slurp tmr) "OnUnitActiveSec=900s"))
        (is (= [["is-enabled" "fleet-ops.timer"]
                ["daemon-reload"]
                ["enable" "--now" "fleet-ops.timer"]
                ["is-enabled" "fleet-ops.timer"]]
               @calls))))))

(deftest ^{:items ["item-02-003"]} item-02-003-drift-interval-triggers-convergence
  (with-env [env]
    (let [clock (atom "2026-12-06T00:00:00Z")
          opts  (assoc (:opts env) :profile :workstation :drift-interval-seconds (* 24 3600) :now-fn #(deref clock))
          p     (shell/expand-path (:home env) "~/.config/aliases.sh")]
      (publish! env (catalog (profile :workstation (file "~/.config/aliases.sh" "clean\n"))) "rev-101")
      (shell/reconcile! opts)
      (spit p "local-drift\n")
      ;; After 12 hours (< 24h) -> still no-op
      (reset! clock "2026-12-06T12:00:00Z")
      (let [r12 (shell/reconcile! opts)]
        (is (= :no-op (:outcome r12)))
        (is (= "local-drift\n" (slurp p))))
      ;; After 25 hours (>= 24h) -> drift interval triggers convergence without --force
      (reset! clock "2026-12-07T01:00:00Z")
      (let [r25 (shell/reconcile! opts)]
        (is (= 0 (:exit r25)))
        (is (= :reconciled (:outcome r25)))
        (is (= "clean\n" (slurp p)))))))

(deftest ^{:items ["item-02-004"]} item-02-004-profile-precedence-resolution
  (with-env [env]
    (publish! env (catalog
                    (hosts {"compact-host" :compact "primary-host" :workstation})
                    (profile :compact (file "~/.config/compact.conf" "c\n"))
                    (profile :workstation (file "~/.config/workstation.conf" "w\n"))) "rev-hosts")
    (let [r1 (shell/reconcile! (:opts env))]
      (is (= 0 (:exit r1)))
      (is (= :compact (:profile r1)))
      (is (fs/exists? (shell/expand-path (:home env) "~/.config/compact.conf"))))
    (shell/enroll! (assoc (:opts env) :set-profile :workstation))
    (let [r2 (shell/reconcile! (assoc (:opts env) :force? true))]
      (is (= :workstation (:profile r2)))
      (is (fs/exists? (shell/expand-path (:home env) "~/.config/workstation.conf"))))
    (let [r3 (shell/reconcile! (assoc (:opts env) :profile :compact :force? true))]
      (is (= :compact (:profile r3))))))

(deftest ^{:items ["item-02-005" "item-02-007"]} item-02-005-and-007-unprivileged-packages-additive-and-idempotent
  (with-env [env]
    (let [marker (str (fs/path (:root env) "brew-installed"))
          bf     (str (fs/path (:home env) ".local/state/fleet-ops/Brewfile"))]
      (write-unit! (:author env) :pull "10-packages.sh"
                   (str "#!/usr/bin/env bash\n"
                        "# bb-flux-description: Deterministic sorted Brewfile unit\n"
                        "# bb-flux-profiles: workstation compact\n"
                        "set -euo pipefail\n"
                        "BF=\"$BB_FLUX_STATE_DIR/Brewfile\"\n"
                        "if [ \"$BB_FLUX_PROFILE\" = \"workstation\" ]; then\n"
                        "  WANT=$(printf 'tap \"borkdude/brew\"\\nbrew \"ripgrep\"\\ncask \"ghostty\"')\n"
                        "else\n"
                        "  WANT=$(printf 'tap \"borkdude/brew\"\\nbrew \"ripgrep\"')\n"
                        "fi\n"
                        "case \"$1\" in\n"
                        "  check) [ -f \"$BF\" ] && [ \"$(cat \"$BF\")\" = \"$WANT\" ] && [ -f \"" marker "\" ] && exit 0 || exit 1 ;;\n"
                        "  apply) mkdir -p \"$BB_FLUX_STATE_DIR\"; printf '%s\\n' \"$WANT\" > \"$BF\"; touch \"" marker "\"; exit 0 ;;\n"
                        "esac\n"))
      (publish! env (catalog) "rev-pkgs")
      ;; @item-02-005: compact profile generates deterministic sorted Brewfile without ghostty
      (let [r1 (shell/reconcile! (assoc (:opts env) :profile :compact))]
        (is (= 0 (:exit r1)))
        (is (= ["10-packages.sh"] (:units-applied r1)))
        (is (= "tap \"borkdude/brew\"\nbrew \"ripgrep\"\n" (slurp bf))))
      ;; @item-02-007: forced repeat when already satisfied skips apply (check returns 0)
      (let [r2 (shell/reconcile! (assoc (:opts env) :profile :compact :force? true))]
        (is (= 0 (:exit r2)))
        (is (empty? (:units-applied r2)))
        (is (= ["10-packages.sh"] (:units-ok r2)))
        (is (= 0 (:writes r2)))))))

(deftest ^{:items ["item-02-006"]} item-02-006-elevated-packages-refused-and-listed-in-manual-checklist
  (with-env [env]
    (let [ran (atom false)]
      ;; Elevated pull unit in units/pull.d/ is refused pre-flight (Q9)
      (write-unit! (:author env) :pull "10-kernel-driver.sh"
                   (str "#!/usr/bin/env bash\n"
                        "# bb-flux-description: Elevated kernel driver\n"
                        "# bb-flux-profiles: workstation\n"
                        "# bb-flux-sudo: true\n"
                        "exit 0\n"))
      ;; Privileged push unit in units/push.d/ surfaces in read-only manual checklist
      (write-unit! (:local env) :push "10-kernel-driver.sh"
                   (str "#!/usr/bin/env bash\n"
                        "# bb-flux-description: Install kernel-driver\n"
                        "# bb-flux-profiles: workstation\n"
                        "# bb-flux-host: local\n"
                        "# bb-flux-sudo: true\n"
                        "exit 0\n"))
      (publish! env (catalog) "rev-elev-unit")
      (let [r (shell/reconcile! (assoc (:opts env) :profile :workstation
                                       :unit-fn (fn [_ _ _] (reset! ran true) {:status :ok})))]
        (is (= 1 (:exit r)))
        (is (= :refused-elevation (:outcome r)))
        (is (false? @ran)))
      (let [m (shell/manual! (assoc (:opts env) :profile :workstation :catalog (catalog)))]
        (is (= 0 (:exit m)))
        (is (= ["10-kernel-driver.sh"] (mapv :name (:items m))))
        (is (str/includes? (:output m) "kernel-driver"))))))

(deftest ^{:items ["item-02-008"]} item-02-008-check-mode-previews-packages-without-invoking-pkg-manager
  (with-env [env]
    (let [apply-ran (atom false)
          rev1      (publish! env (catalog) "rev-101")]
      (shell/reconcile! (assoc (:opts env) :profile :compact))
      (write-unit! (:author env) :pull "10-homebrew.sh"
                   (str "#!/usr/bin/env bash\n"
                        "# bb-flux-description: Homebrew packages (ripgrep)\n"
                        "# bb-flux-profiles: compact\n"
                        "case \"$1\" in check) exit 1 ;; apply) exit 0 ;; esac\n"))
      (publish! env (catalog) "rev-102")
      (let [r (shell/reconcile! (assoc (:opts env) :profile :compact :check? true
                                       :unit-fn (fn [u act _]
                                                  (when (= act "apply") (reset! apply-ran true))
                                                  {:status (if (= act "check") :drift :applied)})))]
        (is (= 0 (:exit r)))
        (is (= :preview (:outcome r)))
        (is (false? @apply-ran))
        (is (= ["10-homebrew.sh"] (get-in r [:plan :units :drifts])))
        (is (str/includes? (:output r) "[DRIFT    ] unit         10-homebrew.sh"))
        (is (= rev1 (get-in (shell/status! (:opts env)) [:status :last-applied-rev])))))))

(deftest ^{:items ["item-02-009"]} item-02-009-unsafe-package-name-injection-refused
  (with-env [env]
    (testing "@item-02-009: unsafe package identifiers and unsafe unit names are refused pre-flight"
      (doseq [bad ["ripgrep\"\nbrew \"evil" "foo bar" "foo;id" "--force" ""]]
        (is (false? (core/valid-pkg-name? bad)) (str "should reject pkg: " (pr-str bad))))
      (let [rev1 (publish! env (catalog) "rev-101")
            _    (shell/reconcile! (assoc (:opts env) :profile :compact))
            bad-unit (core/parse-unit-header "../evil.sh" "#!/usr/bin/env bash\nexit 0\n")
            r    (shell/reconcile! (assoc (:opts env) :profile :compact :pull-units [bad-unit]))]
        (is (= 1 (:exit r)))
        (is (= :refused-unit (:outcome r)))
        (is (= rev1 (get-in r [:status :last-applied-rev])))))))

(deftest ^{:items ["item-02-010"]} item-02-010-profile-switch-at-same-revision-converges-and-prunes
  (with-env [env]
    (let [p-ws (shell/expand-path (:home env) "~/.config/ws-only.conf")
          p-cp (shell/expand-path (:home env) "~/.config/cp-only.conf")]
      (publish! env (catalog
                      (profile :workstation (file "~/.config/ws-only.conf" "ws\n"))
                      (profile :compact     (file "~/.config/cp-only.conf" "cp\n"))) "rev-101")
      (let [r1 (shell/reconcile! (assoc (:opts env) :profile :workstation))]
        (is (= 0 (:exit r1)))
        (is (fs/exists? p-ws))
        (is (= :workstation (get-in r1 [:status :last-applied-profile]))))
      (let [r2 (shell/reconcile! (assoc (:opts env) :profile :compact))]
        (is (= 0 (:exit r2)))
        (is (= :reconciled (:outcome r2)))
        (is (fs/exists? p-cp))
        (is (not (fs/exists? p-ws)))
        (is (= :compact (get-in r2 [:status :last-applied-profile])))))))

(deftest ^{:items ["item-02-011"]} item-02-011-invalid-fleet-id-and-symlink-parent-escape-refused
  (with-env [env]
    (doseq [bad ["../escape" "a/b" ".." "." "has space"]]
      (let [re (shell/enroll! (assoc (:opts env) :fleet-name bad))
            rr (shell/reconcile! (assoc (:opts env) :fleet-name bad))]
        (is (= 1 (:exit re) (:exit rr)))
        (is (= :invalid-config (:outcome re) (:outcome rr)))))
    (let [outside (fs/create-temp-dir {:prefix "bb-flux-outside-"})]
      (try
        (fs/create-dirs (fs/path (:home env) ".config"))
        (fs/create-sym-link (fs/path (:home env) ".config" "escape") outside)
        (publish! env (catalog (profile :workstation
                                 (file "~/.config/escape/pwn.conf" "bad\n"))) "rev-sym")
        (let [r (shell/reconcile! (assoc (:opts env) :profile :workstation))]
          (is (= 1 (:exit r)))
          (is (= :refused-path (:outcome r)))
          (is (not (fs/exists? (fs/path outside "pwn.conf")))))
        (finally (fs/delete-tree outside))))))

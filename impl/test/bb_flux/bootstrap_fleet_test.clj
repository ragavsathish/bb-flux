(ns bb-flux.bootstrap-fleet-test
  "Acceptance suite covering all 8 Slice 02 scenarios (@item-02-001..@item-02-008)
   plus full Clojure DSL composition (catalog, hosts, profile, tap, pkg, cask, file)."
  (:require [babashka.fs :as fs]
            [babashka.process :as proc]
            [bb-flux.core :as core :refer [cask catalog file hosts pkg profile tap]]
            [bb-flux.shell :as shell]
            [clojure.string :as str]
            [clojure.test :refer [deftest is testing]]))

(defn- git! [dir & args]
  (let [r @(proc/process (into ["git"] args) {:dir (str dir) :out :string :err :string})]
    (when-not (zero? (:exit r))
      (throw (ex-info (str "git failed: " (str/join " " args) " -> " (:err r)) r)))
    (str/trim (:out r))))

(defn- make-env []
  (let [root   (fs/create-temp-dir {:prefix "bb-flux-s2-"})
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
            :hostname "compact-host"
            :now-fn (constantly "2026-12-06T12:00:00Z")}}))

(defn- publish! [env cat-map msg]
  (spit (str (fs/path (:author env) "state.edn")) (pr-str cat-map))
  (git! (:author env) "add" "state.edn")
  (git! (:author env) "commit" "--allow-empty" "-m" msg)
  (git! (:author env) "push" "origin" "main")
  (git! (:author env) "rev-parse" "--short" "HEAD"))

(defmacro with-env [[sym] & body]
  `(let [~sym (make-env)]
     (try ~@body (finally (fs/delete-tree (:root ~sym))))))

(deftest full-clojure-dsl-composition
  (testing "Slice 02 DSL composes hosts, taps, packages, casks, and files into plain EDN"
    (let [c (catalog
              (hosts {"macbook-pro" :workstation "mac-mini" :compact})
              (profile #{:workstation :compact}
                (tap "borkdude/brew")
                (pkg "ripgrep")
                (file "~/.config/aliases.sh" "alias ll='ls -la'\n"))
              (profile :workstation
                (cask "ghostty")))]
      (is (= {"macbook-pro" :workstation "mac-mini" :compact} (:hosts c)))
      (is (= 4 (count (:resources c))))
      (is (= :tap (:pkg-kind (first (:resources c)))))
      (is (= :cask (:pkg-kind (last (:resources c))))))))

(deftest ^{:items ["item-02-001" "item-02-002"]} item-02-001-and-002-unprivileged-idempotent-enrollment
  (with-env [env]
    (testing "@item-02-001: Enrollment aligns all operational surfaces to canonical fleet-id without elevation"
      (let [r1    (shell/enroll! (:opts env))
            paths (:paths r1)
            plist (:scheduler-plist paths)]
        (is (= 0 (:exit r1)))
        (is (= 1 (:writes r1)))
        (is (= (str (:home env) "/fleet-ops") (:working-copy paths)))
        (is (= (str (:home env) "/.ssh/fleet-ops-deploy") (:deploy-key paths)))
        (is (= (str (:home env) "/.local/state/fleet-ops") (:state-dir paths)))
        (is (= "com.local.fleet-ops" (:scheduler-label paths)))
        (is (str/starts-with? plist (str (:home env) "/Library/LaunchAgents/com.local.fleet-ops.plist")))
        (is (fs/exists? plist))
        (is (str/includes? (slurp plist) "<string>com.local.fleet-ops</string>"))))
    (testing "@item-02-002: Repeating enrollment performs zero file mutations"
      (let [r2 (shell/enroll! (:opts env))]
        (is (= 0 (:exit r2)))
        (is (= 0 (:writes r2)))))))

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
    ;; 1. No explicit override or local file -> hostname matches :compact
    (let [r1 (shell/reconcile! (:opts env))]
      (is (= 0 (:exit r1)))
      (is (= :compact (:profile r1)))
      (is (fs/exists? (shell/expand-path (:home env) "~/.config/compact.conf"))))
    ;; 2. Local profile file overrides hostname -> :workstation
    (shell/enroll! (assoc (:opts env) :set-profile :workstation))
    (let [r2 (shell/reconcile! (assoc (:opts env) :force? true))]
      (is (= :workstation (:profile r2)))
      (is (fs/exists? (shell/expand-path (:home env) "~/.config/workstation.conf"))))
    ;; 3. Explicit invocation override beats local profile file -> :compact
    (let [r3 (shell/reconcile! (assoc (:opts env) :profile :compact :force? true))]
      (is (= :compact (:profile r3))))))

(deftest ^{:items ["item-02-005" "item-02-007"]} item-02-005-and-007-unprivileged-packages-additive-and-idempotent
  (with-env [env]
    (let [calls (atom [])
          installed (atom false)
          pkg-fn (fn [bf-path bf-text]
                   (swap! calls conj {:path bf-path :text bf-text :already-installed? @installed})
                   (if @installed
                     {:ok? true :installed? false}
                     (do (reset! installed true) {:ok? true :installed? true})))]
      (publish! env (catalog
                      (profile #{:workstation :compact}
                        (pkg "ripgrep")
                        (tap "borkdude/brew"))
                      (profile :workstation
                        (cask "ghostty"))) "rev-pkgs")
      ;; @item-02-005: compact profile generates deterministic sorted Brewfile (tap before brew, no ghostty)
      (let [r1 (shell/reconcile! (assoc (:opts env) :profile :compact :pkg-fn pkg-fn))]
        (is (= 0 (:exit r1)))
        (is (true? (:packages-installed? r1)))
        (is (= "tap \"borkdude/brew\"\nbrew \"ripgrep\"\n" (:brewfile r1)))
        (is (= 1 (count @calls))))
      ;; @item-02-007: forced repeat when already satisfied skips installation (0 writes, installed? false)
      (let [r2 (shell/reconcile! (assoc (:opts env) :profile :compact :force? true :pkg-fn pkg-fn))]
        (is (= 0 (:exit r2)))
        (is (false? (:packages-installed? r2)))
        (is (= 0 (:writes r2)))))))

(deftest ^{:items ["item-02-006"]} item-02-006-elevated-packages-refused-and-listed-in-manual-checklist
  (with-env [env]
    (let [pkg-called (atom false)
          cat (catalog
                (profile :workstation
                  (pkg "ripgrep")
                  (cask "kernel-driver" :requires-elevation true)))]
      (publish! env cat "rev-elev-pkg")
      ;; Unattended reconcile refuses before invoking package manager
      (let [r (shell/reconcile! (assoc (:opts env) :profile :workstation
                                       :pkg-fn (fn [_ _] (reset! pkg-called true) {:ok? true})))]
        (is (= 1 (:exit r)))
        (is (= :refused-elevation (:outcome r)))
        (is (false? @pkg-called)))
      ;; Manual checklist lists only elevated items for active profile
      (let [m (shell/manual! (assoc (:opts env) :profile :workstation :catalog cat))]
        (is (= 0 (:exit m)))
        (is (= ["kernel-driver"] (mapv :name (:items m))))
        (is (str/includes? (:output m) "kernel-driver"))
        (is (not (str/includes? (:output m) "ripgrep")))))))

(deftest ^{:items ["item-02-008"]} item-02-008-check-mode-previews-packages-without-invoking-pkg-manager
  (with-env [env]
    (let [pkg-called (atom false)
          rev1 (publish! env (catalog) "rev-101")]
      (shell/reconcile! (assoc (:opts env) :profile :compact))
      (publish! env (catalog (profile :compact (pkg "ripgrep"))) "rev-102")
      (let [r (shell/reconcile! (assoc (:opts env) :profile :compact :check? true
                                       :pkg-fn (fn [_ _] (reset! pkg-called true) {:ok? true})))]
        (is (= 0 (:exit r)))
        (is (= :preview (:outcome r)))
        (is (false? @pkg-called))
        (is (= :CREATE (get-in r [:plan :brewfile-change])))
        (is (str/includes? (:output r) "ripgrep"))
        (is (= rev1 (get-in (shell/status! (:opts env)) [:status :last-applied-rev])))))))

(deftest ^{:items ["item-02-009"]} item-02-009-unsafe-package-name-injection-refused
  (with-env [env]
    (let [pkg-called (atom false)
          rev1 (publish! env (catalog) "rev-101")]
      (shell/reconcile! (assoc (:opts env) :profile :compact))
      (publish! env (catalog (profile :compact (pkg "ripgrep\"\nbrew \"evil"))) "rev-inject")
      (let [r (shell/reconcile! (assoc (:opts env) :profile :compact
                                       :pkg-fn (fn [_ _] (reset! pkg-called true) {:ok? true})))]
        (is (= 1 (:exit r)))
        (is (= :refused-pkg-name (:outcome r)))
        (is (false? @pkg-called))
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
      ;; Switch profile at same revision WITHOUT --force -> must converge & prune ws-only!
      (let [r2 (shell/reconcile! (assoc (:opts env) :profile :compact))]
        (is (= 0 (:exit r2)))
        (is (= :reconciled (:outcome r2)))
        (is (fs/exists? p-cp))
        (is (not (fs/exists? p-ws)))
        (is (= :compact (get-in r2 [:status :last-applied-profile])))))))

(deftest ^{:items ["item-02-011"]} item-02-011-invalid-fleet-id-and-symlink-parent-escape-refused
  (with-env [env]
    ;; Invalid fleet identifiers refused cleanly without stacktrace
    (doseq [bad ["../escape" "a/b" ".." "." "has space"]]
      (let [re (shell/enroll! (assoc (:opts env) :fleet-name bad))
            rr (shell/reconcile! (assoc (:opts env) :fleet-name bad))]
        (is (= 1 (:exit re) (:exit rr)))
        (is (= :invalid-config (:outcome re) (:outcome rr)))))
    ;; Symlinked parent directory pointing outside $HOME refused pre-flight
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

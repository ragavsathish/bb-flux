(ns bb-flux.ubuntu-units-test
  "Slice 06 acceptance tests (@item-06-001..@item-06-006):
   - Ordered drop-in pull/push unit contract (0=OK, 1=DRIFT, 2=SKIP, prune, pre-flight guards, batched push).
   - Cross-platform `bb enroll` (macOS LaunchAgent + Ubuntu `systemd --user` .service and .timer).
   - `units/push.d/40-ubuntu-antigravity.sh` (/opt/Antigravity + 4755 chrome-sandbox + icon + .desktop launcher).
   - `units/push.d/50-ubuntu-t480-fingerprint.sh` (Synaptics 06cb:009a via ppa:ubuntuhandbook1/open-fprintd
     with resolute->noble fallback + python3-validity + open-fprintd-suspend/resume + PAM for sudo).
   - Cross-host verification invariants (real-path canonicalization, GNU/BSD stat setuid fidelity, portable lookup)."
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

(defn- write-exec! [path body]
  (fs/create-dirs (fs/parent path))
  (spit path body)
  (fs/set-posix-file-permissions path "rwxr-xr-x")
  path)

(defn- file-octal-mode
  "Cross-platform (Linux + macOS) octal permission reader including setuid bits (e.g. '4755')."
  [p]
  (str/trim (:out @(proc/process
                     ["python3" "-c"
                      "import os, stat, sys; print(f'{stat.S_IMODE(os.stat(sys.argv[1]).st_mode):o}')"
                      (str p)]
                     {:out :string :err :string}))))

(defn- run-script! [script-path action env-map]
  (let [r @(proc/process [script-path action]
                         {:extra-env env-map :out :string :err :string})]
    {:exit (:exit r) :out (str/trim (or (:out r) "")) :err (str/trim (or (:err r) ""))}))

(deftest ^{:items ["item-06-001"]}
  t-06-001-dropin-pull-unit-tri-state-and-profile-prune
  (testing "@item-06-001: ordered pull.d units honor 0=OK/1=DRIFT/2=SKIP, preview without mutating, repeat idempotently, and prune on profile switch"
    (let [root (str (fs/real-path (fs/create-temp-dir {:prefix "bb-flux-s06-pull-"})))
          home (str (fs/path root "home"))
          repo (str (fs/path root "repo"))
          m-dr (str (fs/path home "managed-drift.ok"))
          m-un (str (fs/path home "unmanaged.txt"))]
      (fs/create-dirs home)
      (fs/create-dirs repo)
      (spit m-un "keep-me\n")
      (try
        (write-exec! (str (fs/path repo "units" "pull.d" "10-ok.sh"))
                     "#!/usr/bin/env bash\n# bb-flux-profiles: workstation\ncase \"$1\" in check) exit 0 ;; prune) exit 2 ;; esac\n")
        (write-exec! (str (fs/path repo "units" "pull.d" "20-drift.sh"))
                     (str "#!/usr/bin/env bash\n"
                          "# bb-flux-profiles: workstation\n"
                          "case \"$1\" in\n"
                          "  check) [ -f \"" m-dr "\" ] && exit 0 || exit 1 ;;\n"
                          "  apply) echo converged > \"" m-dr "\"; exit 0 ;;\n"
                          "  prune) [ -f \"" m-dr "\" ] && rm -f \"" m-dr "\" && exit 0 || exit 2 ;;\n"
                          "esac\n"))
        (write-exec! (str (fs/path repo "units" "pull.d" "30-skip.sh"))
                     "#!/usr/bin/env bash\n# bb-flux-profiles: workstation\nexit 2\n")
        (let [sync-fn (fn [_] {:ok? true :rev "s6-r1" :catalog (core/catalog)})
              chk     (shell/reconcile! {:home-dir home :repo-dir repo :profile :workstation :check? true :sync-fn sync-fn})]
          ;; Preview reports DRIFT & SKIP without mutating disk
          (is (= 0 (:exit chk)))
          (is (= ["20-drift.sh"] (get-in chk [:plan :units :drifts])))
          (is (= ["30-skip.sh"] (get-in chk [:plan :units :skips])))
          (is (not (fs/exists? m-dr)))
          ;; First apply converges only drifted unit, skips ok and skip units
          (let [r1 (shell/reconcile! {:home-dir home :repo-dir repo :profile :workstation :sync-fn sync-fn})]
            (is (= 0 (:exit r1)))
            (is (= ["10-ok.sh"] (:units-ok r1)))
            (is (= ["20-drift.sh"] (:units-applied r1)))
            (is (= ["30-skip.sh"] (:units-skipped r1)))
            (is (fs/exists? m-dr)))
          ;; Forced repeat performs 0 redundant applies
          (let [r2 (shell/reconcile! {:home-dir home :repo-dir repo :profile :workstation :force? true :sync-fn sync-fn})]
            (is (= 0 (:exit r2)))
            (is (empty? (:units-applied r2)))
            (is (= ["10-ok.sh" "20-drift.sh"] (:units-ok r2))))
          ;; Switching profile prunes only unit-owned artifact and preserves unmanaged file
          (let [r3 (shell/reconcile! {:home-dir home :repo-dir repo :profile :compact :sync-fn sync-fn})]
            (is (= 0 (:exit r3)))
            (is (= ["20-drift.sh"] (:pruned-units r3)))
            (is (not (fs/exists? m-dr)))
            (is (= "keep-me\n" (slurp m-un)))))
        (finally (fs/delete-tree root))))))

(deftest ^{:items ["item-06-002"]}
  t-06-002-dropin-pull-preflight-guards-and-batched-push
  (testing "@item-06-002: pull pre-flight refuses unsafe names, repo-escaping symlinks, missing vars, and elevation; push batches pending units"
    (let [root    (str (fs/real-path (fs/create-temp-dir {:prefix "bb-flux-s06-guard-"})))
          home    (str (fs/path root "home"))
          repo    (str (fs/path root "repo"))
          outside (str (fs/path root "outside"))]
      (fs/create-dirs home)
      (fs/create-dirs repo)
      (fs/create-dirs outside)
      (try
        (let [ran  (atom false)
              u-fn (fn [_ _ _] (reset! ran true) {:status :ok})
              bad  [[:refused-unit      (core/parse-unit-header "../escape.sh" "#!/usr/bin/env bash\nexit 0\n")]
                    [:refused-vars      (core/parse-unit-header "10-v.sh" "#!/usr/bin/env bash\n# bb-flux-vars: missing-key\nexit 0\n")]
                    [:refused-elevation (core/parse-unit-header "20-s.sh" "#!/usr/bin/env bash\n# bb-flux-sudo: true\nexit 0\n")]
                    [:refused-elevation (core/parse-unit-header "30-s.sh" "#!/usr/bin/env bash\nsudo id\n")]]]
          (doseq [[want u] bad]
            (let [r (shell/reconcile! {:home-dir home :repo-dir repo :profile :workstation
                                       :pull-units [u] :unit-fn u-fn
                                       :sync-fn (fn [_] {:ok? true :rev "bad" :catalog (core/catalog)})})]
              (is (= 1 (:exit r)))
              (is (= want (:outcome r)))))
          (is (false? @ran)))
        ;; Repo-escaping symlink in units/pull.d/ refused
        (write-exec! (str (fs/path outside "evil.sh")) "#!/usr/bin/env bash\nexit 0\n")
        (fs/create-dirs (fs/path repo "units" "pull.d"))
        (fs/create-sym-link (fs/path repo "units" "pull.d" "99-link.sh") (fs/path outside "evil.sh"))
        (is (thrown? clojure.lang.ExceptionInfo (shell/discover-units repo :pull)))
        ;; Batched push executes multiple pending units in 1 session and 0 on repeat
        (write-exec! (str (fs/path repo "units" "push.d" "10-a.sh"))
                     "#!/usr/bin/env bash\n# bb-flux-host: target1\n# bb-flux-sudo: true\nexit 0\n")
        (write-exec! (str (fs/path repo "units" "push.d" "20-b.sh"))
                     "#!/usr/bin/env bash\n# bb-flux-host: target1\n# bb-flux-sudo: true\nexit 0\n")
        (let [done (atom #{})
              chk  (fn [u _ _] {:status (if (contains? @done (:name u)) :ok :drift)})
              bat  (fn [_ _] (swap! done into ["10-a.sh" "20-b.sh"]) {:ok? true})
              p1   (shell/push! {:home-dir home :repo-dir repo :catalog (core/catalog) :target-host "target1"
                                 :push-check-fn chk :batch-push-fn bat})
              p2   (shell/push! {:home-dir home :repo-dir repo :catalog (core/catalog) :target-host "target1"
                                 :push-check-fn chk :batch-push-fn bat})]
          (is (= 0 (:exit p1) (:exit p2)))
          (is (= 2 (:applied p1)))
          (is (= 1 (:sessions p1)))
          (is (= 0 (:applied p2)))
          (is (= 0 (:sessions p2))))
        (finally (fs/delete-tree root))))))

(deftest ^{:items ["item-06-003"]}
  ubuntu-systemd-user-enroll-renders-and-repeats-idempotently
  (testing "@item-06-003: bb enroll adapts natively across macOS (LaunchAgent) and Ubuntu/Linux (systemd --user .service + .timer) idempotently"
    (let [root (str (fs/real-path (fs/create-temp-dir {:prefix "bb-flux-systemd-"})))
          home (str (fs/path root "home"))]
      (fs/create-dirs home)
      (try
        ;; macOS LaunchAgent enrollment + 0-write repeat
        (let [m1 (shell/enroll! {:home-dir home :os :darwin})
              m2 (shell/enroll! {:home-dir home :os :darwin})]
          (is (= 0 (:exit m1) (:exit m2)))
          (is (= :launchd (:scheduler m1)))
          (is (= 1 (:writes m1)))
          (is (= 0 (:writes m2)))
          (is (fs/exists? (get-in m1 [:paths :scheduler-plist]))))
        ;; Ubuntu/Linux systemd --user service + timer enrollment + 0-write repeat
        (let [calls    (atom [])
              enabled? (atom false)
              ctl-fn   (fn [args]
                         (swap! calls conj args)
                         (cond
                           (= "is-enabled" (first args)) {:ok? @enabled?}
                           (= "enable" (first args))     (do (reset! enabled? true) {:ok? true})
                           :else                         {:ok? true}))
              r1       (shell/enroll! {:home-dir home :os :linux :set-profile :ubuntu-t480
                                       :systemctl-fn ctl-fn})
              svc-path (get-in r1 [:paths :systemd-service])
              tmr-path (get-in r1 [:paths :systemd-timer])
              r2       (shell/enroll! {:home-dir home :os :linux :set-profile :ubuntu-t480
                                       :systemctl-fn ctl-fn})]
          (is (= 0 (:exit r1) (:exit r2)))
          (is (= :systemd-user (:scheduler r1)))
          (is (= 3 (:writes r1))) ;; profile + service + timer
          (is (= 0 (:writes r2)))
          (is (true? (:activated? r1)))
          (is (false? (:activated? r2)))
          (is (= "ubuntu-t480\n" (slurp (str (fs/path home ".local/state/bb-flux/profile")))))
          (let [svc (slurp svc-path)
                tmr (slurp tmr-path)]
            (is (str/includes? svc "Type=oneshot"))
            (is (str/includes? svc "bb-flux/impl/bb.edn reconcile"))
            (is (str/includes? tmr "OnUnitActiveSec=900s"))
            (is (str/includes? tmr "Persistent=true"))
            (is (str/includes? tmr "WantedBy=timers.target")))
          (is (= [["is-enabled" "bb-flux.timer"]
                  ["daemon-reload"]
                  ["enable" "--now" "bb-flux.timer"]
                  ["is-enabled" "bb-flux.timer"]]
                 @calls)))
        (finally (fs/delete-tree root))))))

(deftest ^{:items ["item-06-005"]}
  ubuntu-antigravity-push-unit-lifecycle
  (testing "@item-06-005: units/push.d/40-ubuntu-antigravity.sh skips on darwin, detects drift, converges 4755 chrome-sandbox + icon + .desktop, and repairs drift"
    (let [root    (str (fs/real-path (fs/create-temp-dir {:prefix "bb-flux-ag-"})))
          fbin    (str (fs/path root "fake-bin"))
          src-dir (str (fs/path root "src-ag"))
          opt-dir (str (fs/path root "opt" "Antigravity"))
          bin-lnk (str (fs/path root "usr" "local" "bin" "antigravity"))
          icon-to (str (fs/path root "usr" "share" "icons" "hicolor" "256x256" "apps" "antigravity.png"))
          desk-to (str (fs/path root "usr" "share" "applications" "antigravity.desktop"))
          script  (str (fs/path (repo-root) "units" "push.d" "40-ubuntu-antigravity.sh"))]
      (try
        ;; Fake sudo that skips chown root:root in unprivileged sandbox while executing all other commands faithfully
        (write-exec! (str (fs/path fbin "sudo"))
                     (str "#!/usr/bin/env bash\n"
                          "set -euo pipefail\n"
                          "if [ \"${1:-}\" = \"chown\" ]; then exit 0; fi\n"
                          "exec \"$@\"\n"))
        ;; Fake Antigravity extracted source bundle
        (write-exec! (str (fs/path src-dir "antigravity")) "#!/usr/bin/env bash\necho antigravity\n")
        (write-exec! (str (fs/path src-dir "chrome-sandbox")) "#!/usr/bin/env bash\necho sandbox\n")
        (fs/create-dirs (fs/path src-dir "resources" "app" "resources" "linux"))
        (spit (str (fs/path src-dir "resources" "app" "resources" "linux" "code.png")) "PNGDATA")
        (let [base-env {"PATH"                         (str fbin ":" (System/getenv "PATH"))
                        "BB_FLUX_OS"                   "linux"
                        "BB_FLUX_ANTIGRAVITY_DIR"      opt-dir
                        "BB_FLUX_ANTIGRAVITY_BIN_LINK" bin-lnk
                        "BB_FLUX_ANTIGRAVITY_ICON"     icon-to
                        "BB_FLUX_ANTIGRAVITY_DESKTOP"  desk-to
                        "BB_FLUX_ANTIGRAVITY_SRC"      src-dir
                        "BB_FLUX_SKIP_CHOWN_CHECK"     "1"}]
          ;; 1. Skips on darwin (exit 2)
          (is (= 2 (:exit (run-script! script "check" (assoc base-env "BB_FLUX_OS" "darwin")))))
          ;; 2. Fresh machine -> DRIFT (exit 1)
          (is (= 1 (:exit (run-script! script "check" base-env))))
          ;; 3. Apply converges /opt/Antigravity, 4755 chrome-sandbox, icon, symlink, and .desktop launcher
          (let [ap (run-script! script "apply" base-env)]
            (is (= 0 (:exit ap)) (:err ap))
            (is (fs/exists? (fs/path opt-dir "antigravity")))
            (is (= "4755" (file-octal-mode (fs/path opt-dir "chrome-sandbox"))))
            (is (= "PNGDATA" (slurp icon-to)))
            (is (fs/sym-link? bin-lnk))
            (is (fs/exists? desk-to))
            (let [desktop (slurp desk-to)]
              (is (str/includes? desktop "Name=Antigravity"))
              (is (str/includes? desktop (str "Exec=" opt-dir "/antigravity %F")))
              (is (str/includes? desktop "Icon=antigravity"))
              (is (str/includes? desktop "Categories=Development;IDE;"))))
          ;; 4. Repeat check -> OK (exit 0)
          (is (= 0 (:exit (run-script! script "check" base-env))))
          ;; 5. Drift chrome-sandbox mode back to 0755 -> check detects DRIFT (1), apply restores 4755 -> OK (0)
          (proc/shell "chmod" "0755" (str (fs/path opt-dir "chrome-sandbox")))
          (is (= 1 (:exit (run-script! script "check" base-env))))
          (is (= 0 (:exit (run-script! script "apply" base-env))))
          (is (= 0 (:exit (run-script! script "check" base-env)))))
        (finally (fs/delete-tree root))))))

(deftest ^{:items ["item-06-004"]}
  ubuntu-t480-fingerprint-push-unit-lifecycle
  (testing "@item-06-004: units/push.d/50-ubuntu-t480-fingerprint.sh uses ppa:ubuntuhandbook1/open-fprintd with resolute->noble fallback, enables suspend/resume hooks, and updates PAM for sudo"
    (let [root      (str (fs/real-path (fs/create-temp-dir {:prefix "bb-flux-fp-"})))
          fbin      (str (fs/path root "fake-bin"))
          state-dir (str (fs/path root "sim-state"))
          apt-dir   (str (fs/path root "etc" "apt" "sources.list.d"))
          pam-sudo  (str (fs/path root "etc" "pam.d" "sudo"))
          pkg-db    (str (fs/path state-dir "pkgs.db"))
          svc-en    (str (fs/path state-dir "svc-enabled.db"))
          svc-act   (str (fs/path state-dir "svc-active.db"))
          usb-flag  (str (fs/path state-dir "has-usb"))
          ppa-log   (str (fs/path state-dir "ppa.log"))
          ppa-src   (str (fs/path apt-dir "ubuntuhandbook1-ubuntu-open-fprintd-resolute.sources"))
          script    (str (fs/path (repo-root) "units" "push.d" "50-ubuntu-t480-fingerprint.sh"))]
      (try
        (fs/create-dirs state-dir)
        (fs/create-dirs apt-dir)
        (fs/create-dirs (fs/parent pam-sudo))
        (spit pkg-db "fprintd\n")
        (spit svc-en "")
        (spit svc-act "")
        (spit pam-sudo "#%PAM-1.0\nsession    required   pam_env.so\n@include common-auth\n@include common-account\n")

        (write-exec! (str (fs/path fbin "sudo")) "#!/usr/bin/env bash\nexec \"$@\"\n")
        (write-exec! (str (fs/path fbin "lsusb"))
                     (str "#!/usr/bin/env bash\n"
                          "if [ -f " usb-flag " ]; then\n"
                          "  echo 'Bus 001 Device 004: ID 06cb:009a Synaptics, Inc. Metallica MIS Touch Fingerprint Reader'\n"
                          "  exit 0\n"
                          "fi\n"
                          "exit 1\n"))
        (write-exec! (str (fs/path fbin "add-apt-repository"))
                     (str "#!/usr/bin/env bash\n"
                          "echo \"$*\" >> " ppa-log "\n"
                          "cat > " ppa-src " <<'SRC'\n"
                          "Types: deb\n"
                          "URIs: https://ppa.launchpadcontent.net/ubuntuhandbook1/open-fprintd/ubuntu/\n"
                          "Suites: resolute\n"
                          "Components: main\n"
                          "SRC\n"))
        (write-exec! (str (fs/path fbin "dpkg-query"))
                     (str "#!/usr/bin/env bash\n"
                          "PKG=\"${@: -1}\"\n"
                          "if grep -qxF \"$PKG\" " pkg-db " 2>/dev/null; then\n"
                          "  echo 'install ok installed'\n"
                          "  exit 0\n"
                          "fi\n"
                          "exit 1\n"))
        (write-exec! (str (fs/path fbin "apt-get"))
                     (str "#!/usr/bin/env bash\n"
                          "set -euo pipefail\n"
                          "SUB=\"$1\"; shift\n"
                          "case \"$SUB\" in\n"
                          "  update)\n"
                          "    if grep -rq 'Suites: resolute' " apt-dir " 2>/dev/null; then\n"
                          "      echo 'E: The repository ppa:ubuntuhandbook1/open-fprintd resolute Release does not have a Release file.' >&2\n"
                          "      exit 100\n"
                          "    fi\n"
                          "    exit 0 ;;\n"
                          "  remove)\n"
                          "    for a in \"$@\"; do\n"
                          "      [[ \"$a\" == -* ]] && continue\n"
                          "      grep -vxF \"$a\" " pkg-db " > " pkg-db ".tmp || true\n"
                          "      mv -f " pkg-db ".tmp " pkg-db "\n"
                          "    done ;;\n"
                          "  install)\n"
                          "    for a in \"$@\"; do\n"
                          "      [[ \"$a\" == -* ]] && continue\n"
                          "      grep -qxF \"$a\" " pkg-db " || echo \"$a\" >> " pkg-db "\n"
                          "    done ;;\n"
                          "esac\n"))
        (write-exec! (str (fs/path fbin "systemctl"))
                     (str "#!/usr/bin/env bash\n"
                          "set -euo pipefail\n"
                          "SUB=\"$1\"; shift\n"
                          "case \"$SUB\" in\n"
                          "  is-enabled) grep -qxF \"$1\" " svc-en " ;;\n"
                          "  is-active)  grep -qxF \"$1\" " svc-act " ;;\n"
                          "  list-unit-files)\n"
                          "    case \"${1:-}\" in\n"
                          "      open-fprintd-suspend.service|open-fprintd-resume.service)\n"
                          "        echo \"$1 disabled\" ;;\n"
                          "    esac\n"
                          "    exit 0 ;;\n"
                          "  enable)\n"
                          "    NOW=0\n"
                          "    for a in \"$@\"; do\n"
                          "      if [ \"$a\" = \"--now\" ]; then NOW=1; continue; fi\n"
                          "      grep -qxF \"$a\" " svc-en " || echo \"$a\" >> " svc-en "\n"
                          "      if [ \"$NOW\" -eq 1 ]; then grep -qxF \"$a\" " svc-act " || echo \"$a\" >> " svc-act "; fi\n"
                          "    done ;;\n"
                          "esac\n"))

        (let [base-env {"PATH"                    (str fbin ":" (System/getenv "PATH"))
                        "BB_FLUX_OS"              "linux"
                        "BB_FLUX_PAM_SUDO"        pam-sudo
                        "BB_FLUX_APT_SOURCES_DIR" apt-dir}]
          (is (= 2 (:exit (run-script! script "check" base-env))))
          (spit usb-flag "1")
          (is (= 2 (:exit (run-script! script "check" (assoc base-env "BB_FLUX_OS" "darwin")))))
          (is (= 1 (:exit (run-script! script "check" base-env))))
          (let [ap (run-script! script "apply" base-env)]
            (is (= 0 (:exit ap)) (:err ap))
            (is (str/includes? (slurp ppa-log) "ppa:ubuntuhandbook1/open-fprintd"))
            (is (str/includes? (slurp ppa-src) "Suites: noble"))
            (is (not (str/includes? (slurp ppa-src) "Suites: resolute")))
            (let [pkgs    (set (str/split-lines (str/trim (slurp pkg-db))))
                  enabled (set (str/split-lines (str/trim (slurp svc-en))))
                  pam     (str/split-lines (slurp pam-sudo))
                  fp-i    (.indexOf pam "auth    sufficient    pam_fprintd.so")
                  ca-i    (.indexOf pam "@include common-auth")]
              (is (not (contains? pkgs "fprintd")))
              (is (contains? pkgs "open-fprintd"))
              (is (contains? pkgs "fprintd-clients"))
              (is (contains? pkgs "python3-validity"))
              (is (contains? pkgs "libpam-fprintd"))
              (is (contains? enabled "python3-validity.service"))
              (is (contains? enabled "open-fprintd.service"))
              (is (contains? enabled "open-fprintd-suspend.service"))
              (is (contains? enabled "open-fprintd-resume.service"))
              (is (>= fp-i 0))
              (is (< fp-i ca-i) "pam_fprintd.so must be placed before @include common-auth")))
          (is (= 0 (:exit (run-script! script "check" base-env))))
          (let [m   (shell/manual! {:home-dir root :repo-dir (repo-root) :profile :ubuntu-t480 :os :linux})
                dry (shell/push!   {:home-dir root :repo-dir (repo-root) :profile :ubuntu-t480 :os :linux :dry-run? true})]
            (is (= 0 (:exit m) (:exit dry)))
            (is (= ["40-ubuntu-antigravity.sh" "50-ubuntu-t480-fingerprint.sh"] (mapv :name (:items m))))
            (is (= ["40-ubuntu-antigravity.sh" "50-ubuntu-t480-fingerprint.sh"] (mapv :name (:units dry))))))
        (finally (fs/delete-tree root))))))

(deftest ^{:items ["item-06-006"]}
  t-06-006-cross-host-verification-invariants
  (testing "@item-06-006: canonical symlinked temp paths, macOS BSD stat %Mp%Lp setuid bit fidelity, and portable binary/sftp-server discovery"
    (let [root      (str (fs/real-path (fs/create-temp-dir {:prefix "bb-flux-s06-port-"})))
          real-home (str (fs/path root "private-home"))
          sym-home  (str (fs/path root "var-home"))
          fbin      (str (fs/path root "bsd-bin"))
          src-dir   (str (fs/path root "src-ag"))
          opt-dir   (str (fs/path root "opt" "Antigravity"))
          bin-lnk   (str (fs/path root "usr" "local" "bin" "antigravity"))
          icon-to   (str (fs/path root "usr" "share" "icons" "hicolor" "256x256" "apps" "antigravity.png"))
          desk-to   (str (fs/path root "usr" "share" "applications" "antigravity.desktop"))
          script    (str (fs/path (repo-root) "units" "push.d" "40-ubuntu-antigravity.sh"))]
      (fs/create-dirs real-home)
      (fs/create-sym-link sym-home real-home)
      (try
        ;; 1. Symlinked home dir (simulating macOS /var/folders -> /private/var/folders) canonicalizes cleanly
        (let [en (shell/enroll! {:home-dir sym-home :os :darwin})]
          (is (= 0 (:exit en)))
          (is (= (str real-home "/bb-flux") (get-in en [:paths :working-copy]))))

        ;; 2. Simulate macOS BSD stat (rejects -c, supports -f '%Mp%Lp' and -f '%u:%g') against 40-ubuntu-antigravity.sh
        (write-exec! (str (fs/path fbin "sudo"))
                     "#!/usr/bin/env bash\nset -euo pipefail\nif [ \"${1:-}\" = \"chown\" ]; then exit 0; fi\nexec \"$@\"\n")
        (write-exec! (str (fs/path fbin "stat"))
                     (str "#!/usr/bin/env bash\n"
                          "set -euo pipefail\n"
                          "if [ \"${1:-}\" = \"-c\" ]; then echo 'stat: illegal option -- c' >&2; exit 1; fi\n"
                          "if [ \"${1:-}\" = \"-f\" ] && [ \"${2:-}\" = \"%Mp%Lp\" ]; then\n"
                          "  exec python3 -c 'import os,stat,sys; print(f\"{stat.S_IMODE(os.stat(sys.argv[1]).st_mode):04o}\")' \"$3\"\n"
                          "fi\n"
                          "if [ \"${1:-}\" = \"-f\" ] && [ \"${2:-}\" = \"%u:%g\" ]; then\n"
                          "  exec python3 -c 'import os,sys; s=os.stat(sys.argv[1]); print(f\"{s.st_uid}:{s.st_gid}\")' \"$3\"\n"
                          "fi\n"
                          "exit 1\n"))
        (write-exec! (str (fs/path src-dir "antigravity")) "#!/usr/bin/env bash\necho ok\n")
        (write-exec! (str (fs/path src-dir "chrome-sandbox")) "#!/usr/bin/env bash\necho ok\n")
        (spit (str (fs/path src-dir "antigravity.png")) "PNG")
        (let [env {"PATH"                         (str fbin ":" (System/getenv "PATH"))
                   "BB_FLUX_OS"                   "linux"
                   "BB_FLUX_ANTIGRAVITY_DIR"      opt-dir
                   "BB_FLUX_ANTIGRAVITY_BIN_LINK" bin-lnk
                   "BB_FLUX_ANTIGRAVITY_ICON"     icon-to
                   "BB_FLUX_ANTIGRAVITY_DESKTOP"  desk-to
                   "BB_FLUX_ANTIGRAVITY_SRC"      src-dir
                   "BB_FLUX_SKIP_CHOWN_CHECK"     "1"}]
          (is (= 0 (:exit (run-script! script "apply" env))))
          ;; Under simulated macOS BSD stat, 4755 MUST report exit 0 (OK), and 0755 MUST report exit 1 (DRIFT)
          (is (= 0 (:exit (run-script! script "check" env))))
          (proc/shell "chmod" "0755" (str (fs/path opt-dir "chrome-sandbox")))
          (is (= 1 (:exit (run-script! script "check" env)))))

        ;; 3. World harness probes both Linux and macOS sftp-server paths and Homebrew ARM64 bb
        (let [world-txt (slurp (str (fs/path (repo-root) "harness" "world.sh")))]
          (is (str/includes? world-txt "/usr/lib/openssh/sftp-server"))
          (is (str/includes? world-txt "/usr/libexec/sftp-server"))
          (is (str/includes? world-txt "/opt/homebrew/bin/bb")))
        (finally (fs/delete-tree root))))))

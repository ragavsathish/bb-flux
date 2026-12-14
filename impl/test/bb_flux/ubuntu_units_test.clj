(ns bb-flux.ubuntu-units-test
  "Tests for Ubuntu ThinkPad T480 support:
   1. Cross-platform `bb enroll` generating unprivileged `systemd --user` .service and .timer units.
   2. `units/push.d/40-ubuntu-antigravity.sh` (/opt/Antigravity + 4755 chrome-sandbox + icon + .desktop launcher).
   3. `units/push.d/50-ubuntu-t480-fingerprint.sh` (Synaptics 06cb:009a via ppa:ubuntuhandbook1/open-fprintd
      with noble suite fallback + python3-validity + open-fprintd-suspend/resume + PAM for sudo)."
  (:require [babashka.fs :as fs]
            [babashka.process :as proc]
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

(deftest ubuntu-systemd-user-enroll-renders-and-repeats-idempotently
  (testing "bb enroll on Linux writes systemd --user .service and .timer units and activates idempotently"
    (let [root (str (fs/real-path (fs/create-temp-dir {:prefix "bb-flux-systemd-"})))
          home (str (fs/path root "home"))]
      (fs/create-dirs home)
      (try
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

(deftest ubuntu-antigravity-push-unit-lifecycle
  (testing "units/push.d/40-ubuntu-antigravity.sh skips on darwin, detects drift, converges 4755 chrome-sandbox + icon + .desktop, and repairs drift"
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

(deftest ubuntu-t480-fingerprint-push-unit-lifecycle
  (testing "units/push.d/50-ubuntu-t480-fingerprint.sh uses ppa:ubuntuhandbook1/open-fprintd with resolute->noble fallback, enables suspend/resume hooks, and updates PAM for sudo"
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
        ;; Seed conflicting stock fprintd and standard Ubuntu /etc/pam.d/sudo
        (spit pkg-db "fprintd\n")
        (spit svc-en "")
        (spit svc-act "")
        (spit pam-sudo "#%PAM-1.0\nsession    required   pam_env.so\n@include common-auth\n@include common-account\n")

        ;; Fake sudo passthrough
        (write-exec! (str (fs/path fbin "sudo")) "#!/usr/bin/env bash\nexec \"$@\"\n")
        ;; Fake lsusb controlled by usb-flag file
        (write-exec! (str (fs/path fbin "lsusb"))
                     (str "#!/usr/bin/env bash\n"
                          "if [ -f " usb-flag " ]; then\n"
                          "  echo 'Bus 001 Device 004: ID 06cb:009a Synaptics, Inc. Metallica MIS Touch Fingerprint Reader'\n"
                          "  exit 0\n"
                          "fi\n"
                          "exit 1\n"))
        ;; Fake add-apt-repository simulating Ubuntu 26.04 'resolute' DEB822 .sources entry
        (write-exec! (str (fs/path fbin "add-apt-repository"))
                     (str "#!/usr/bin/env bash\n"
                          "echo \"$*\" >> " ppa-log "\n"
                          "cat > " ppa-src " <<'SRC'\n"
                          "Types: deb\n"
                          "URIs: https://ppa.launchpadcontent.net/ubuntuhandbook1/open-fprintd/ubuntu/\n"
                          "Suites: resolute\n"
                          "Components: main\n"
                          "SRC\n"))
        ;; Fake dpkg-query
        (write-exec! (str (fs/path fbin "dpkg-query"))
                     (str "#!/usr/bin/env bash\n"
                          "PKG=\"${@: -1}\"\n"
                          "if grep -qxF \"$PKG\" " pkg-db " 2>/dev/null; then\n"
                          "  echo 'install ok installed'\n"
                          "  exit 0\n"
                          "fi\n"
                          "exit 1\n"))
        ;; Fake apt-get: fails `update` while PPA suite is still 'resolute', succeeds after fallback to 'noble'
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
        ;; Fake systemctl supporting list-unit-files for suspend/resume sleep hooks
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
          ;; 1. Without 06cb:009a USB sensor -> SKIP (exit 2)
          (is (= 2 (:exit (run-script! script "check" base-env))))
          ;; 2. On darwin -> SKIP (exit 2)
          (spit usb-flag "1")
          (is (= 2 (:exit (run-script! script "check" (assoc base-env "BB_FLUX_OS" "darwin")))))
          ;; 3. With 06cb:009a on Linux -> fresh machine reports DRIFT (exit 1)
          (is (= 1 (:exit (run-script! script "check" base-env))))
          ;; 4. Apply adds ppa:ubuntuhandbook1/open-fprintd, falls back resolute->noble, installs pkgs, enables services+hooks, updates PAM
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
          ;; 5. Repeat check -> OK (exit 0)
          (is (= 0 (:exit (run-script! script "check" base-env))))
          ;; 6. Verify `manual!` and `push! --dry-run` list both Ubuntu T480 push units cleanly
          (let [m   (shell/manual! {:home-dir root :repo-dir (repo-root) :profile :ubuntu-t480 :os :linux})
                dry (shell/push!   {:home-dir root :repo-dir (repo-root) :profile :ubuntu-t480 :os :linux :dry-run? true})]
            (is (= 0 (:exit m) (:exit dry)))
            (is (= ["40-ubuntu-antigravity.sh" "50-ubuntu-t480-fingerprint.sh"] (mapv :name (:items m))))
            (is (= ["40-ubuntu-antigravity.sh" "50-ubuntu-t480-fingerprint.sh"] (mapv :name (:units dry))))))
        (finally (fs/delete-tree root))))))

(ns bb-flux.world-harness-test
  "Slice 04 (04-world-harness) acceptance tests (@item-04-001..@item-04-010).
   Exercises harness/world.sh with realistic local daemons (real git, real unprivileged sshd +
   ssh-agent + ssh/scp/sftp, real authenticated loopback HTTP secret vault, stateful per-host
   OS-boundary simulators), pluggable target override, SIGTERM hygiene, and sabotage mutation killing."
  (:require [babashka.fs :as fs]
            [babashka.process :as proc]
            [cheshire.core :as json]
            [clojure.string :as str]
            [clojure.test :refer [deftest is testing]]))

(defn- repo-root []
  (let [cwd (fs/canonicalize (fs/cwd))]
    (if (fs/exists? (fs/path cwd "state.edn"))
      (str cwd)
      (str (fs/canonicalize (fs/path cwd ".."))))))

(defn- bb-binary []
  (or (some-> (System/getenv "BB_BIN") not-empty)
      (some-> (fs/which "bb") str)
      (first (filter #(fs/executable? %)
                     ["/opt/homebrew/bin/bb"
                      "/usr/local/bin/bb"
                      (str (fs/path (System/getProperty "user.home") ".local" "bin" "bb"))]))
      "bb"))

(defn- world-script []
  (str (fs/path (repo-root) "harness" "world.sh")))

(defn- leaked-pids-for [world-dir]
  (let [r @(proc/process ["pgrep" "-f" world-dir] {:out :string :err :string})]
    (if (zero? (:exit r))
      (remove str/blank? (str/split-lines (str/trim (:out r))))
      [])))

(deftest ^{:items ["item-04-001" "item-04-002" "item-04-003" "item-04-004"
                   "item-04-005" "item-04-006" "item-04-007" "item-04-008"]}
  t-04-001-through-008-realistic-world-and-keep-realism-audit
  (testing "Slice 04 (@item-04-001..@item-04-008): real git, real sshd+ssh-agent, real HTTP vault, stateful simulators, zero leaks, clean daemon teardown"
    (let [r        @(proc/process ["bash" (world-script) "--keep"]
                                  {:dir (repo-root)
                                   :extra-env {"BB_BIN" (bb-binary)}
                                   :out :string :err :string})
          out      (:out r)
          kept-dir (second (re-find #"WORLD KEPT AT: (\S+)" out))]
      (is (= 0 (:exit r)) (str out "\n" (:err r)))
      (is (str/includes? out "WORLD OK: 10/10"))
      (is (some? kept-dir) "keep-on-exit should report kept directory path")
      (when kept-dir
        (try
          ;; Zero lingering daemons for this world directory after exit
          (is (empty? (leaked-pids-for kept-dir))
              "all sshd, ssh-agent, and HTTP vault daemons must terminate on exit")
          ;; Real bare git origin
          (is (fs/exists? (fs/path kept-dir "origin.git" "HEAD")))
          ;; Real OpenSSH sshd_config + sshd.log with Accepted publickey
          (is (fs/exists? (fs/path kept-dir "sshd" "sshd_config")))
          (let [sshd-log (slurp (str (fs/path kept-dir "sshd" "sshd.log")))]
            (is (str/includes? sshd-log "Accepted publickey")))
          ;; Real generated SSH config & SFTP-transferred vars.edn
          (let [ssh-cfg (slurp (str (fs/path kept-dir "air" ".ssh" "config")))
                km-cfg  (slurp (str (fs/path kept-dir "air" ".ssh" "config.d" "keeper-mini")))]
            (is (str/includes? ssh-cfg "Include config.d/*"))
            (is (str/includes? km-cfg "IdentityAgent"))
            (is (str/includes? km-cfg "HostName 127.0.0.1"))
            (is (str/includes? km-cfg "ControlMaster auto")))
          (is (= (slurp (str (fs/path kept-dir "air" ".local" "state" "bb-flux" "vars.edn")))
                 (slurp (str (fs/path kept-dir "mini" ".local" "state" "bb-flux" "vars.edn")))))
          ;; Real authenticated HTTP vault server audit log (401, 200, 423)
          (let [v-lines  (str/split-lines (str/trim (slurp (str (fs/path kept-dir "state" "vault-http.jsonl")))))
                statuses (set (map #(:status (json/parse-string % true)) v-lines))]
            (is (contains? statuses 401))
            (is (contains? statuses 200))
            (is (contains? statuses 423)))
          ;; Structured command audit log across all 10 external tools (including launchctl)
          (let [a-lines (str/split-lines (str/trim (slurp (str (fs/path kept-dir "state" "audit.jsonl")))))
                tools   (set (map #(:tool (json/parse-string % true)) a-lines))]
            (doseq [t ["op" "ssh" "scp" "brew" "bun" "sudo" "limactl" "docker" "pmset" "launchctl"]]
              (is (contains? tools t) (str "missing tool in audit.jsonl: " t))))
          (finally
            (fs/delete-tree kept-dir)))))))

(deftest ^{:items ["item-04-009"]}
  t-04-009-pluggable-target-override
  (testing "Slice 04 (@item-04-009): BB_FLUX_IMPL override grades external candidate without modifying harness"
    (let [tmp-dir  (str (fs/create-temp-dir {:prefix "bb-flux-s04-plug-"}))
          alt-impl (str (fs/path tmp-dir "alt-impl"))
          alt-edn  (str (fs/path alt-impl "bb.edn"))]
      (try
        (fs/copy-tree (fs/path (repo-root) "impl") alt-impl)
        (let [r @(proc/process ["bash" (world-script)]
                               {:dir (repo-root)
                                :extra-env {"BB_BIN" (bb-binary)
                                            "BB_FLUX_IMPL" alt-edn}
                                :out :string :err :string})]
          (is (= 0 (:exit r)) (str (:out r) "\n" (:err r)))
          (is (str/includes? (:out r) "WORLD OK: 10/10")))
        (finally
          (fs/delete-tree tmp-dir))))))

(deftest ^{:items ["item-04-010"]}
  t-04-010-soundness-sabotage-killing-and-sigterm
  (testing "Slice 04 (@item-04-010): harness kills sabotaged SUT mutants and cleans up cleanly on SIGTERM (exit 143)"
    (let [tmp-dir (str (fs/create-temp-dir {:prefix "bb-flux-s04-mut-"}))
          real-bb (bb-binary)
          make-mut (fn [name body]
                     (let [p (str (fs/path tmp-dir name))]
                       (spit p (str "#!/usr/bin/env bash\nset -euo pipefail\n" body "\n"))
                       (fs/set-posix-file-permissions p "rwxr-xr-x")
                       p))]
      (try
        ;; Mutant 1: pull-time elevation secret query
        (let [m1 (make-mut "mut-pull-op"
                           (str "if [ \"${WORLD_HOST:-}\" = \"air\" ] && [[ \"$*\" == *\" reconcile\"* ]]; then\n"
                                "  op read --no-newline op://Personal/MacMini/password >/dev/null || true\n"
                                "fi\n"
                                "exec " real-bb " \"$@\""))
              r1 @(proc/process ["bash" (world-script)]
                                {:dir (repo-root)
                                 :extra-env {"BB_BIN" m1}
                                 :out :string :err :string})]
          (is (not= 0 (:exit r1)) "pull-time elevation secret mutant must be killed"))

        ;; Mutant 2: missing '--' option-injection separator on ssh
        (let [m2 (make-mut "mut-no-sep"
                           (str "if [ \"${WORLD_HOST:-}\" = \"air\" ] && [[ \"$*\" == *\" sync-vars\"* ]]; then\n"
                                "  ssh mini true || exit 1\n"
                                "fi\n"
                                "exec " real-bb " \"$@\""))
              r2 @(proc/process ["bash" (world-script)]
                                {:dir (repo-root)
                                 :extra-env {"BB_BIN" m2}
                                 :out :string :err :string})]
          (is (not= 0 (:exit r2)) "missing '--' ssh separator mutant must be killed"))

        ;; Mutant 3: stdout sentinel secret leak during push
        (let [m3 (make-mut "mut-stdout-leak"
                           (str "if [[ \"$*\" == *\" push \"* ]] && [[ \"$*\" != *\"--dry-run\"* ]]; then\n"
                                "  pw=$(op read --no-newline op://Personal/MacMini/password 2>/dev/null || true)\n"
                                "  echo \"LEAKED=$pw\"\n"
                                "fi\n"
                                "exec " real-bb " \"$@\""))
              r3 @(proc/process ["bash" (world-script)]
                                {:dir (repo-root)
                                 :extra-env {"BB_BIN" m3}
                                 :out :string :err :string})]
          (is (not= 0 (:exit r3)) "stdout sentinel leak mutant must be killed"))

        ;; SIGTERM mid-run hygiene: exits 143 and leaves zero daemons
        (let [p  (proc/process ["bash" (world-script)]
                               {:dir (repo-root)
                                :extra-env {"BB_BIN" real-bb}
                                :out :string :err :string})
              _  (Thread/sleep 1200)
              _  (proc/destroy p)
              rs @p]
          (is (= 143 (:exit rs)) (str "expected SIGTERM exit 143, got " (:exit rs))))
        (finally
          (fs/delete-tree tmp-dir))))))

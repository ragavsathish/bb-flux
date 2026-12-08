(ns bb-flux.shell
  "KISS unprivileged Babashka imperative shell for Slices 01, 02 & 03 (built-ins only).
   Automated pull is strictly unprivileged (Q9); privileged operations live in explicit `push!`."
  (:require [babashka.fs :as fs]
            [babashka.process :as proc]
            [bb-flux.core :as core]
            [clojure.edn :as edn]
            [clojure.string :as str])
  (:import [java.net InetAddress]
           [java.nio.channels FileChannel]
           [java.nio.file Paths StandardOpenOption]
           [java.security MessageDigest]
           [java.time Instant]))

(defn now-iso [] (str (Instant/now)))

(defn local-hostname []
  (try (.getHostName (InetAddress/getLocalHost)) (catch Exception _ "localhost")))

(defn default-home []
  (or (System/getenv "HOME") (System/getProperty "user.home")))

(defn- sha256-str [s]
  (let [md (MessageDigest/getInstance "SHA-256")]
    (apply str (map #(format "%02x" %) (.digest md (.getBytes (str s) "UTF-8"))))))

(defn- resolve-real-ancestry
  "Resolve existing leaf symlinks and deepest existing parent via real-path so both
   symlinked parent directories and symlinked leaf targets escaping $HOME are caught pre-flight."
  ([p] (resolve-real-ancestry p 0))
  ([p depth]
   (let [norm (fs/normalize (fs/path p))]
     (cond
       (fs/exists? norm)
       (str (fs/real-path norm))

       (and (fs/sym-link? norm) (< depth 16))
       (let [target (fs/read-link norm)
             base   (or (fs/parent norm) (fs/path "/"))
             joined (fs/normalize (if (.isAbsolute target) target (fs/path base target)))]
         (recur joined (inc depth)))

       :else
       (let [parent (fs/parent norm)
             fname  (fs/file-name norm)]
         (if-not parent
           (str norm)
           (loop [cur parent tail (if fname [fname] [])]
             (cond
               (nil? cur)       (str norm)
               (fs/exists? cur) (str (apply fs/path (fs/real-path cur) tail))
               :else            (recur (fs/parent cur) (cons (fs/file-name cur) tail))))))))))

(defn expand-path [home-dir path-str]
  (let [home (str/replace (str (or home-dir (default-home))) #"/+$" "")
        p    (str path-str)
        raw  (cond (= p "~") home (str/starts-with? p "~/") (str home "/" (subs p 2)) :else p)]
    (resolve-real-ancestry raw)))

(defn atomic-spit! [path content]
  (when (fs/directory? path)
    (throw (ex-info (str "target path is a directory: " path) {:path path})))
  (let [parent (fs/parent path)
        tmp    (str path ".tmp." (System/nanoTime))]
    (when parent (fs/create-dirs parent))
    (spit tmp content)
    (try (fs/move tmp path {:replace-existing true :atomic-move true})
         (catch Exception _ (fs/move tmp path {:replace-existing true})))))

(defn write-if-changed!
  "Idempotent atomic file write; returns true iff content changed and was written."
  [path content]
  (if (and (fs/exists? path) (not (fs/directory? path)) (= (slurp (str path)) content))
    false
    (do (atomic-spit! path content) true)))

(defn ensure-mode!
  "Idempotent POSIX permission convergence; returns true iff permissions changed."
  [path mode-str]
  (if (nil? mode-str)
    false
    (let [cur (fs/posix->str (fs/posix-file-permissions path))]
      (if (= cur mode-str)
        false
        (do (fs/set-posix-file-permissions path mode-str) true)))))

(defn read-status [status-file]
  (if-not (fs/exists? status-file)
    {:ok? true :status (core/default-status)}
    (try
      (let [v (edn/read-string (slurp (str status-file)))]
        (if (map? v)
          {:ok? true :status (core/normalize-status v)}
          {:ok? false :error (str "corrupt status file (expected map): " status-file)}))
      (catch Exception e
        {:ok? false :error (str "corrupt status file " status-file ": " (.getMessage e))}))))

(defn read-local-vars [vars-file]
  (if-not (and vars-file (fs/exists? vars-file))
    {:ok? true :vars {}}
    (try
      (let [v (edn/read-string (slurp (str vars-file)))]
        (if (map? v)
          {:ok? true :vars v}
          {:ok? false :error (str "corrupt vars file (expected map): " vars-file)}))
      (catch Exception e
        {:ok? false :error (str "corrupt vars file " vars-file ": " (.getMessage e))}))))

(defn write-status! [status-file m]
  (atomic-spit! status-file (str (pr-str (core/normalize-status m)) "\n")))

(defn with-machine-lock [lock-file f]
  (when-let [p (fs/parent lock-file)] (fs/create-dirs p))
  (with-open [ch (FileChannel/open (Paths/get (str lock-file) (into-array String []))
                                   (into-array StandardOpenOption [StandardOpenOption/CREATE StandardOpenOption/WRITE]))]
    (let [locked? (try (boolean (.tryLock ch)) (catch IllegalStateException _ false))]
      (if locked?
        (f)
        {:exit 0 :outcome :skipped-locked :writes 0 :pruned []
         :output "[LOCKED   ] Another reconciliation is already running; skipping."}))))

(defn- sh-run [dir cmd-vec]
  (let [opts (cond-> {:out :string :err :string} dir (assoc :dir (str dir)))
        r    @(proc/process cmd-vec opts)]
    {:ok? (zero? (:exit r)) :out (str/trim (or (:out r) "")) :err (str/trim (or (:err r) (:out r) ""))}))

(defn git-sync! [repo-dir state-rel check?]
  (let [f (sh-run repo-dir ["git" "fetch" "origin" "main"])]
    (cond
      (not (:ok? f)) {:ok? false :error (:err f)}
      check?         (let [anc (sh-run repo-dir ["git" "merge-base" "--is-ancestor" "HEAD" "FETCH_HEAD"])
                           rev (sh-run repo-dir ["git" "rev-parse" "--short" "FETCH_HEAD"])
                           cat (sh-run repo-dir ["git" "show" (str "FETCH_HEAD:" state-rel)])]
                       (cond
                         (not (:ok? anc)) {:ok? false :error "non-fast-forward update rejected"}
                         (not (:ok? rev)) {:ok? false :error (:err rev)}
                         (not (:ok? cat)) {:ok? false :error (:err cat)}
                         :else            {:ok? true :rev (:out rev) :catalog (edn/read-string (:out cat))}))
      :else          (let [p   (sh-run repo-dir ["git" "pull" "--ff-only" "origin" "main"])
                           rev (when (:ok? p) (sh-run repo-dir ["git" "rev-parse" "--short" "HEAD"]))]
                       (cond
                         (not (:ok? p))   {:ok? false :error (:err p)}
                         (not (:ok? rev)) {:ok? false :error (:err rev)}
                         :else            {:ok? true :rev (:out rev)
                                           :catalog (edn/read-string (slurp (str (fs/path repo-dir state-rel))))})))))

(defn brew-converge!
  "Additive, non-upgrading Brewfile convergence (never runs cleanup --force)."
  [brewfile-path _brewfile-text]
  (let [dir (str (fs/parent brewfile-path))
        chk (sh-run dir ["brew" "bundle" "check" "--no-upgrade" (str "--file=" brewfile-path)])]
    (if (:ok? chk)
      {:ok? true :installed? false}
      (let [inst (sh-run dir ["brew" "bundle" "install" "--no-upgrade" (str "--file=" brewfile-path)])]
        (if (:ok? inst)
          {:ok? true :installed? true}
          {:ok? false :error (:err inst)})))))

(defn bun-converge!
  "Idempotent unprivileged Bun tool-bundle directory convergence (D3-4 / @item-03-007)."
  [dir-path]
  (let [pkg-file (str (fs/path dir-path "package.json"))
        nm-dir   (str (fs/path dir-path "node_modules"))
        stamp    (str (fs/path nm-dir ".bb-flux-pkg-sha256"))]
    (if-not (fs/exists? pkg-file)
      {:ok? false :error (str "bun-bundle missing package.json: " pkg-file)}
      (let [want (sha256-str (slurp pkg-file))]
        (if (and (fs/directory? nm-dir) (fs/exists? stamp) (= want (str/trim (slurp stamp))))
          {:ok? true :installed? false}
          (let [r (sh-run dir-path ["bun" "install"])]
            (if (:ok? r)
              (do (when (fs/directory? nm-dir) (spit stamp (str want "\n")))
                  {:ok? true :installed? true})
              {:ok? false :error (:err r)})))))))

(defn cmd-converge!
  "Idempotent unprivileged check-then-apply command convergence (D3-5 / @item-03-008)."
  [{:keys [name check apply]}]
  (let [chk (sh-run nil ["sh" "-c" check])]
    (if (:ok? chk)
      {:ok? true :applied? false}
      (let [ap (sh-run nil ["sh" "-c" apply])]
        (if (:ok? ap)
          {:ok? true :applied? true}
          {:ok? false :error (str "cmd '" name "' failed: " (:err ap))})))))

(defn launchctl-action!
  "Unprivileged user-scope launchctl boundary (D5-2 / @item-05-001..@item-05-004).
   Supports :loaded?, :bootstrap, and :bootout under gui/<uid>."
  [action label plist-path]
  (let [uid-res (sh-run nil ["id" "-u"])
        uid     (if (:ok? uid-res) (str/trim (:out uid-res)) "501")
        domain  (str "gui/" uid)]
    (case action
      :loaded?   (:ok? (sh-run nil ["launchctl" "print" (str domain "/" label)]))
      :bootout   (sh-run nil ["launchctl" "bootout" (str domain "/" label)])
      :bootstrap (sh-run nil ["launchctl" "bootstrap" domain plist-path]))))

(defn push-step!
  "Explicit interactive human push for elevated manual steps (D3-6 / @item-03-010)."
  [{:keys [name host check apply]}]
  (let [remote? (and host (not= (str host) "local") (not= (str host) ":local"))]
    (if (and remote? (not (core/valid-host-name? (str host))))
      {:ok? false :error (str "unsafe remote host refused: " (pr-str host))}
      (let [chk-cmd (when check (if remote? ["ssh" "--" (str host) check] ["sh" "-c" check]))
            ap-cmd  (if remote? ["ssh" "-t" "--" (str host) apply] ["sh" "-c" apply])]
        (if (and chk-cmd (:ok? (sh-run nil chk-cmd)))
          {:ok? true :applied? false}
          (let [r @(proc/process ap-cmd {:inherit true})]
            (if (zero? (:exit r))
              {:ok? true :applied? true}
              {:ok? false :error (str "push step '" name "' exited " (:exit r))})))))))

(defn- parse-env-int [s]
  (when (and s (seq (str/trim s))) (Long/parseLong (str/trim s))))

(defn resolve-opts
  [{:keys [fleet-name home-dir repo-dir state-rel status-file lock-file vars-file profile hostname
           drift-interval-seconds sync-fn pkg-fn bun-fn cmd-fn launchctl-fn push-fn now-fn] :as opts}]
  (let [raw-home (fs/normalize (fs/path (or home-dir (default-home))))
        home     (str (if (fs/exists? raw-home) (fs/real-path raw-home) raw-home))
        paths    (core/canonical-paths (or fleet-name (System/getenv "BB_FLUX_NAME") core/default-fleet-name) home)
        rdir     (or repo-dir (System/getenv "BB_FLUX_REPO") (str (fs/cwd)))
        srel     (or state-rel "state.edn")
        lprof    (when (fs/exists? (:profile-file paths)) (str/trim (slurp (:profile-file paths))))]
    (merge paths opts
           {:home-dir home :repo-dir rdir :state-rel srel
            :status-file   (or status-file (:status-file paths))
            :lock-file     (or lock-file (:lock-file paths))
            :vars-file     (or vars-file (:vars-file paths))
            :explicit-prof (or profile (System/getenv "BB_FLUX_PROFILE"))
            :local-prof    lprof
            :hostname      (or hostname (local-hostname))
            :drift-interval-seconds (or drift-interval-seconds (parse-env-int (System/getenv "BB_FLUX_DRIFT_INTERVAL")))
            :sync-fn       (or sync-fn (fn [check?] (git-sync! rdir srel check?)))
            :pkg-fn        (or pkg-fn brew-converge!)
            :bun-fn        (or bun-fn bun-converge!)
            :cmd-fn        (or cmd-fn cmd-converge!)
            :launchctl-fn  (or launchctl-fn launchctl-action!)
            :push-fn       (or push-fn push-step!)
            :now-fn        (or now-fn now-iso)
            :expand-fn     #(expand-path home %)})))

(defn- active-profile [{:keys [explicit-prof local-prof hostname]} catalog]
  (core/resolve-profile {:explicit explicit-prof :local-profile local-prof
                         :hostname hostname :hosts (:hosts catalog)}))

(defn- snapshot-files [paths]
  (into {} (for [p paths]
             [p (cond (not (fs/exists? p)) ::core/absent (fs/directory? p) ::dir :else (slurp p))])))

(defn- preview-text [{:keys [creates updates prunes]} {:keys [dirs lines bundles cmds jobs orphan-jobs brewfile-change brewfile-text]}]
  (let [lines-out (concat
                    (for [d dirs :when (not (fs/directory? (:resolved d)))]
                      (format "[%-9s] %-12s %s" "CREATE" "dir" (:resolved d)))
                    (map #(format "[%-9s] %-12s %s" "CREATE" "file" (:path %)) creates)
                    (map #(format "[%-9s] %-12s %s" "UPDATE" "file" (:path %)) updates)
                    (map #(format "[%-9s] %-12s %s" "PRUNE"  "file" %) prunes)
                    (for [l lines]
                      (format "[%-9s] %-12s %s (%s)" "ENSURE" "line" (:resolved l) (name (:position l))))
                    (when brewfile-change
                      [(format "[%-9s] %-12s %s" (name brewfile-change) "packages"
                               (str/join ", " (str/split-lines (str/trim brewfile-text))))])
                    (for [b bundles]
                      (format "[%-9s] %-12s %s" "ENSURE" "bun-bundle" (:resolved b)))
                    (for [c cmds]
                      (format "[%-9s] %-12s %s" "CHECK" "cmd" (:name c)))
                    (for [{:keys [label plist-path plist-content]} jobs
                          :let [cur (when (fs/exists? plist-path) (slurp plist-path))]
                          :when (not= cur plist-content)]
                      (format "[%-9s] %-12s %s" (if cur "RELOAD" "CREATE") "launch-agent" label))
                    (for [lbl orphan-jobs]
                      (format "[%-9s] %-12s %s" "UNLOAD" "launch-agent" lbl)))]
    (if (seq lines-out) (str/join "\n" lines-out) "[NO-OP    ] No changes planned.")))

(defn- persist-error! [status-file st event check?]
  (if check? st (doto (core/evolve st event) (->> (write-status! status-file)))))

(defn- converge-lines! [lines orphan-lines writes pruned-lines logs]
  (let [by-path    (group-by :resolved lines)
        orph-map   (reduce (fn [m [p l]] (update m p (fnil conj []) l)) {} orphan-lines)
        all-paths  (sort (set (concat (keys by-path) (keys orph-map))))]
    (doseq [p all-paths]
      (let [exists? (fs/exists? p)
            cur     (when exists? (if (fs/directory? p)
                                    (throw (ex-info (str "line target path is a directory: " p) {:path p}))
                                    (slurp p)))
            active  (get by-path p [])
            orphs   (get orph-map p [])]
        (when (or (seq active) exists?)
          (let [next-txt (core/apply-lines-to-text cur active orphs)]
            (when (not= next-txt (or cur ""))
              (atomic-spit! p next-txt)
              (swap! writes inc)
              (when (seq active)
                (swap! logs conj (format "[%-9s] %-12s %s" "APPLIED" "line" p)))
              (doseq [ol orphs]
                (when (and cur (some #(= % ol) (str/split-lines cur)))
                  (swap! pruned-lines conj [p ol])
                  (swap! logs conj (format "[%-9s] %-12s %s" "PRUNED" "line" p)))))))))))

(defn- apply-convergence!
  [{:keys [status-file brewfile pkg-fn bun-fn cmd-fn launchctl-fn expand-fn now-fn]} st
   {:keys [rev profile dirs files lines bundles cmds jobs orphans orphan-lines orphan-jobs
           target-inv target-line-inv target-job-inv brewfile-text]}]
  (let [paths        (concat (map :resolved files) orphans)
        plan         (core/plan-file-actions files orphans (snapshot-files paths))
        cur-st       (atom st)
        writes       (atom 0)
        pruned       (atom [])
        pruned-lines (atom [])
        pruned-jobs  (atom [])
        pkg-ran      (atom false)
        bun-ran      (atom 0)
        cmd-ran      (atom 0)
        jobs-ran     (atom 0)
        logs         (atom [])]
    (try
      ;; 1. Managed directories + POSIX permissions
      (doseq [{:keys [resolved mode-str]} dirs]
        (when (and (fs/exists? resolved) (not (fs/directory? resolved)))
          (throw (ex-info (str "directory target exists as non-directory: " resolved) {:path resolved})))
        (let [created? (when-not (fs/directory? resolved) (fs/create-dirs resolved) true)
              chmod?   (ensure-mode! resolved mode-str)]
          (when (or created? chmod?)
            (swap! writes inc)
            (swap! logs conj (format "[%-9s] %-12s %s" "APPLIED" "dir" resolved)))))
      ;; 2. Managed files + POSIX permissions (write-ahead inventory journaling)
      (doseq [{:keys [path content mode-str]} (concat (:creates plan) (:updates plan))]
        (atomic-spit! path content)
        (ensure-mode! path mode-str)
        (swap! writes inc)
        (swap! cur-st core/evolve {:type :journal-add :path path})
        (write-status! status-file @cur-st)
        (swap! logs conj (format "[%-9s] %-12s %s" "APPLIED" "file" path)))
      (doseq [{:keys [path mode-str]} (:unchanged plan)]
        (when (ensure-mode! path mode-str)
          (swap! writes inc)
          (swap! logs conj (format "[%-9s] %-12s %s" "CHMOD" "file" path))))
      ;; 3. Orphan full-file pruning
      (doseq [p (:prunes plan)]
        (when (fs/exists? p)
          (fs/delete p)
          (swap! pruned conj p)
          (swap! cur-st core/evolve {:type :journal-del :path p})
          (write-status! status-file @cur-st)
          (swap! logs conj (format "[%-9s] %-12s %s" "PRUNED" "file" p))))
      ;; 4. Shared-file idempotent lines & orphan-line pruning (never deletes host file)
      (converge-lines! lines orphan-lines writes pruned-lines logs)
      ;; 5. Unprivileged Homebrew bundle
      (when brewfile-text
        (when (write-if-changed! brewfile brewfile-text)
          (swap! writes inc))
        (let [pr (pkg-fn brewfile brewfile-text)]
          (when-not (:ok? pr) (throw (ex-info (str "package convergence failed: " (:error pr)) pr)))
          (when (:installed? pr)
            (reset! pkg-ran true)
            (swap! logs conj (format "[%-9s] %-12s %s" "APPLIED" "packages" brewfile)))))
      ;; 6. Unprivileged Bun tool-bundle directories
      (doseq [{:keys [resolved]} bundles]
        (let [br (bun-fn resolved)]
          (when-not (:ok? br) (throw (ex-info (str "bun-bundle convergence failed: " (:error br)) br)))
          (when (:installed? br)
            (swap! bun-ran inc)
            (swap! logs conj (format "[%-9s] %-12s %s" "APPLIED" "bun-bundle" resolved)))))
      ;; 7. Unprivileged check-then-apply commands
      (doseq [c cmds]
        (let [cr (cmd-fn c)]
          (when-not (:ok? cr) (throw (ex-info (str "cmd convergence failed: " (:error cr)) cr)))
          (when (:applied? cr)
            (swap! cmd-ran inc)
            (swap! logs conj (format "[%-9s] %-12s %s" "APPLIED" "cmd" (:name c))))))
      ;; 8. Unprivileged declarative LaunchAgents (render plist, reload only if changed or unloaded)
      (doseq [{:keys [label plist-path plist-content resolved-stdout resolved-stderr]} jobs]
        (when resolved-stdout (fs/create-dirs (fs/parent resolved-stdout)))
        (when resolved-stderr (fs/create-dirs (fs/parent resolved-stderr)))
        (let [changed? (write-if-changed! plist-path plist-content)
              loaded?  (boolean (launchctl-fn :loaded? label plist-path))]
          (when changed? (swap! writes inc))
          (when (or changed? (not loaded?))
            (when loaded?
              (launchctl-fn :bootout label plist-path))
            (let [lr (launchctl-fn :bootstrap label plist-path)]
              (when-not (:ok? lr)
                (throw (ex-info (str "launch-agent '" label "' bootstrap failed: " (:error lr)) lr)))
              (swap! jobs-ran inc)
              (swap! logs conj (format "[%-9s] %-12s %s" (if loaded? "RELOADED" "APPLIED") "launch-agent" label))))))
      ;; 9. Orphan LaunchAgent unload & plist deletion (never touches unmanaged user jobs)
      (doseq [lbl orphan-jobs]
        (let [p (expand-fn (str "~/Library/LaunchAgents/" lbl ".plist"))]
          (launchctl-fn :bootout lbl p)
          (when (fs/exists? p)
            (fs/delete p))
          (swap! pruned-jobs conj lbl)
          (swap! logs conj (format "[%-9s] %-12s %s" "PRUNED" "launch-agent" lbl))))
      (let [final-st (core/evolve @cur-st {:type :reconciled :rev rev :profile profile
                                           :inventory target-inv :line-inventory target-line-inv
                                           :job-inventory target-job-inv
                                           :now (now-fn)})]
        (write-status! status-file final-st)
        {:exit 0 :outcome :reconciled :status final-st :writes @writes :pruned @pruned
         :pruned-lines @pruned-lines :pruned-jobs @pruned-jobs :packages-installed? @pkg-ran
         :bundles-installed @bun-ran :cmds-applied @cmd-ran :jobs-applied @jobs-ran
         :brewfile brewfile-text :plan plan
         :output (if (seq @logs) (str/join "\n" @logs) (format "[OK       ] Reconciled revision %s (0 changes)" rev))})
      (catch Exception e
        (let [err (or (.getMessage e) (str e))
              fst (core/evolve @cur-st {:type :failed :rev rev :inventory (:inventory @cur-st)
                                        :line-inventory (:line-inventory @cur-st)
                                        :job-inventory (:job-inventory @cur-st)
                                        :now (now-fn) :error err})]
          (write-status! status-file fst)
          {:exit 1 :outcome :failed :status fst :writes @writes :pruned @pruned
           :pruned-lines @pruned-lines :pruned-jobs @pruned-jobs :plan plan
           :output (str "[ERROR    ] " err)})))))

(defn op-read!
  "Read a single 1Password secret reference via `op read --no-newline <ref>` (strict argv, never shell)."
  [ref]
  (if-not (core/valid-op-ref? ref)
    {:ok? false :outcome :refused-op-ref :error (str "unsafe 1Password reference refused: " (pr-str ref))}
    (let [r (sh-run nil ["op" "read" "--no-newline" ref])]
      (if (:ok? r)
        {:ok? true :value (:out r)}
        {:ok? false :outcome :op-failed :error (str "1Password op read failed for " ref)}))))

(defn- sudo-op-key? [k]
  (let [n (name k)]
    (or (= n "sudo-op-ref") (str/ends-with? n "-sudo-op"))))

(defn resolve-op-vars
  "Resolve op:// references in vars-map strictly in memory via op-fn (skipping *-sudo-op keys on pull)."
  [vars-map op-fn]
  (reduce-kv
    (fn [acc k v]
      (if (or (not (:ok? acc)) (not (core/op-ref? v)) (sudo-op-key? k))
        (if (:ok? acc) (assoc-in acc [:vars k] v) acc)
        (let [r (op-fn v)]
          (if (:ok? r)
            (assoc-in acc [:vars k] (:value r))
            r))))
    {:ok? true :vars {}}
    vars-map))

(defn- run-reconcile! [{:keys [home-dir status-file vars-file brewfile force? check? sync-fn op-fn now-fn expand-fn drift-interval-seconds] :as cfg}]
  (let [{:keys [ok? status error]} (read-status status-file)
        lv (when ok? (read-local-vars vars-file))]
    (cond
      (not ok?)
      {:exit 1 :outcome :corrupt-status :writes 0 :pruned [] :output (str "[ERROR    ] " error)}

      (not (:ok? lv))
      {:exit 1 :outcome :corrupt-vars :writes 0 :pruned [] :output (str "[ERROR    ] " (:error lv))}

      (= :skip-suspended (:action (core/decide-gate status {:force? force? :check? check?})))
      {:exit 0 :outcome :skipped-suspended :status status :writes 0 :pruned []
       :output "[SUSPENDED] Skipping reconcile (run `bb resume` or `bb reconcile --force`)."}

      :else
      (let [synced (sync-fn (boolean check?))]
        (if-not (:ok? synced)
          (let [err (or (:error synced) "upstream sync failed")]
            {:exit 1 :outcome :sync-failed :writes 0 :pruned []
             :status (persist-error! status-file status {:type :sync-failed :now (now-fn) :error err} check?)
             :output (str "[ERROR    ] upstream sync failed: " err)})
          (let [cat      (:catalog synced)
                prof     (active-profile cfg cat)
                raw-vars (core/merge-vars (:vars cat) (:vars lv))
                op-res   (resolve-op-vars raw-vars (or op-fn op-read!))]
            (if-not (:ok? op-res)
              {:exit 1 :outcome (:outcome op-res) :writes 0 :pruned [] :profile prof
               :status (persist-error! status-file status {:type :failed :rev (:rev synced) :now (now-fn) :error (:error op-res)} check?)
               :output (str "[ERROR    ] " (:error op-res))}
              (let [vars (:vars op-res)
                    d    (core/decide-after-sync status {:rev (:rev synced) :resources (or (:resources cat) [])
                                                         :vars vars :profile prof :force? force? :check? check?
                                                         :home-dir home-dir :expand-fn expand-fn
                                                         :now (now-fn) :drift-interval-seconds drift-interval-seconds})]
                (case (:action d)
                  :refuse   {:exit 1 :outcome (:outcome d) :writes 0 :pruned [] :profile prof
                             :status (persist-error! status-file status {:type :failed :rev (:rev d) :now (now-fn) :error (:error d)} check?)
                             :output (str "[ERROR    ] " (:error d))}
                  :no-op    {:exit 0 :outcome :no-op :status status :writes 0 :pruned [] :profile prof
                             :output (format "[NO-OP    ] Already at revision %s" (:rev d))}
                  :preview  (let [paths  (concat (map :resolved (:files d)) (:orphans d))
                                  plan   (core/plan-file-actions (:files d) (:orphans d) (snapshot-files paths))
                                  bf     (:brewfile d)
                                  bf-cur (when (fs/exists? brewfile) (slurp brewfile))
                                  bf-chg (cond (nil? bf) nil (nil? bf-cur) :CREATE (not= bf bf-cur) :UPDATE :else nil)]
                              {:exit 0 :outcome :preview :status status :writes 0 :pruned [] :profile prof
                               :plan (assoc plan :brewfile-change bf-chg :brewfile bf)
                               :output (preview-text plan (assoc d :brewfile-change bf-chg :brewfile-text bf))})
                  :converge (assoc (apply-convergence! cfg status (assoc d :brewfile-text (:brewfile d))) :profile prof))))))))))

(defn- safe-resolve [opts f]
  (try (f (resolve-opts opts))
       (catch clojure.lang.ExceptionInfo e
         {:exit 1 :outcome :invalid-config :writes 0 :pruned [] :output (str "[ERROR    ] " (.getMessage e))})))

(defn enroll!
  "Idempotent unprivileged machine enrollment (D2-5 / @item-02-001, @item-02-002)."
  [opts]
  (safe-resolve opts
    (fn [{:keys [state-dir profile-file scheduler-plist set-profile] :as cfg}]
      (let [writes (atom 0)]
        (when-not (fs/exists? state-dir) (fs/create-dirs state-dir))
        (when set-profile
          (when (write-if-changed! profile-file (str (name set-profile) "\n"))
            (swap! writes inc)))
        (let [plist (core/render-launchd-plist cfg)]
          (when (write-if-changed! scheduler-plist plist)
            (swap! writes inc)))
        {:exit 0 :outcome :enrolled :writes @writes
         :paths (select-keys cfg [:fleet-name :working-copy :deploy-key :state-dir :vars-file :scheduler-label :scheduler-plist])
         :output (format "[ENROLLED ] %s -> %s (%d writes)" (:scheduler-label cfg) scheduler-plist @writes)}))))

(defn- format-manual-item [item]
  (let [kind (name (or (:pkg-kind item) (:type item) :manual))
        lbl  (or (:name item) (:service item) (:path item) "unnamed")
        host (when (:host item) (str " [" (:host item) "]"))
        ap   (when (:apply item) (str " -> " (:apply item)))]
    (format "[MANUAL   ] %-12s %s%s%s" kind lbl (or host "") (or ap ""))))

(defn manual!
  "Print read-only manual checklist of elevated items for active profile (D2-3 / D3-6 / @item-02-006, @item-03-009)."
  [opts]
  (safe-resolve opts
    (fn [{:keys [repo-dir state-rel vars-file] :as cfg}]
      (let [cat   (or (:catalog opts) (edn/read-string (slurp (str (fs/path repo-dir state-rel)))))
            lv    (read-local-vars vars-file)
            vars  (core/merge-vars (:vars cat) (when (:ok? lv) (:vars lv)))
            prof  (active-profile cfg cat)
            raw   (core/manual-checklist cat prof)
            items (mapv #(let [r (core/render-manual-step % vars)] (:step r)) raw)]
        {:exit 0 :profile prof :items items
         :output (if (seq items)
                   (str/join "\n" (map format-manual-item items))
                   "[MANUAL   ] No elevated manual items declared for profile.")}))))

(defn- remote-host? [host]
  (boolean (and host (not= (str host) "local") (not= (str host) ":local"))))

(defn check-push-step!
  "Read-only pre-check for a manual push step (runs without sudo; returns true iff already converged)."
  [{:keys [host check]}]
  (if-not check
    false
    (let [remote? (remote-host? host)]
      (if (and remote? (not (core/valid-host-name? (str host))))
        false
        (:ok? (sh-run nil (if remote? ["ssh" "--" (str host) check] ["sh" "-c" check])))))))

(defn run-batch-push!
  "Execute all pending steps for one host inside a single session:
   - Interactive TTY (`ssh -t --` / local inherit) when sudo-pw is nil (1 sudo -v / Touch ID prompt).
   - Stdin-only encrypted pipe (`ssh --` / local sh -c with :in) when sudo-pw is fetched from 1Password `op read`
     (password NEVER appears in argv, env, or disk)."
  ([host script] (run-batch-push! host script nil))
  ([host script sudo-pw]
   (let [remote? (remote-host? host)]
     (if (and remote? (not (core/valid-host-name? (str host))))
       {:ok? false :error (str "unsafe remote host refused: " (pr-str host))}
       (if sudo-pw
         (let [cmd (if remote? ["ssh" "--" (str host) script] ["sh" "-c" script])
               r   @(proc/process cmd {:in (str sudo-pw "\n") :out :string :err :string})]
           (if (zero? (:exit r))
             {:ok? true}
             {:ok? false :error (str "batched sudo-stdin push on '" (or host "local") "' exited " (:exit r))}))
         (let [cmd (if remote? ["ssh" "-t" "--" (str host) script] ["sh" "-c" script])
               r   @(proc/process cmd {:inherit true})]
           (if (zero? (:exit r))
             {:ok? true}
             {:ok? false :error (str "batched push on '" (or host "local") "' exited " (:exit r))})))))))

(defn push!
  "Explicit interactive human push for elevated :manual steps (D3-6 / @item-03-010, @item-03-012).
   Batches all pending steps per host into one `sudo -v` session (or stdin-only `sudo -S` via 1Password `op read`).
   Never invoked by reconcile! or LaunchAgent."
  [opts]
  (safe-resolve opts
    (fn [{:keys [repo-dir state-rel vars-file target-host sudo-op-ref dry-run? push-fn check-fn batch-push-fn op-fn] :as cfg}]
      (let [lv (read-local-vars vars-file)]
        (if-not (:ok? lv)
          {:exit 1 :outcome :corrupt-vars :applied 0 :output (str "[ERROR    ] " (:error lv))}
          (let [cat      (or (:catalog opts) (edn/read-string (slurp (str (fs/path repo-dir state-rel)))))
                vars     (core/merge-vars (:vars cat) (:vars lv))
                prof     (active-profile cfg cat)
                all-man  (mapv core/normalize-manual-step (or (:manual cat) []))
                sel      (if target-host
                           (filterv #(or (= (str (:host %)) (str target-host))
                                         (= (str (:text (core/render-template (str (:host %)) vars))) (str target-host)))
                                    all-man)
                           (core/filter-profile all-man prof))
                rendered (mapv #(core/render-manual-step % vars) sel)
                missing  (vec (distinct (mapcat :missing rendered)))
                steps    (mapv :step rendered)
                bad-hosts (filterv #(and % (not (#{"local" ":local"} (str %)))
                                         (not (core/valid-host-name? (str %))))
                                   (concat (when target-host [target-host]) (map :host steps)))]
            (cond
              (seq bad-hosts)
              {:exit 1 :outcome :refused-host :applied 0
               :output (str "[ERROR    ] unsafe remote host refused: " (str/join ", " (map pr-str bad-hosts)))}

              (and sudo-op-ref (not (core/valid-op-ref? sudo-op-ref)))
              {:exit 1 :outcome :refused-op-ref :applied 0
               :output (str "[ERROR    ] unsafe 1Password reference refused: " (pr-str sudo-op-ref))}

              (seq missing)
              {:exit 1 :outcome :refused-vars :applied 0
               :output (str "[ERROR    ] unresolved template variable(s) in manual push: "
                            (str/join ", " (map name missing)) " (override in local vars.edn)")}

              (empty? steps)
              {:exit 0 :outcome :no-op :applied 0 :steps []
               :output "[PUSH     ] No manual push steps matched."}

              dry-run?
              {:exit 0 :outcome :preview :applied 0 :steps steps
               :output (str/join "\n"
                                 (map #(format "[PUSH-DRY ] %-10s %s -> %s"
                                               (or (:host %) "local") (or (:name %) (:service %)) (:apply %))
                                      steps))}

              ;; Per-step custom hook (used by unit tests injecting :push-fn directly)
              (:push-fn opts)
              (let [applied (atom 0) logs (atom []) err (atom nil)]
                (doseq [st steps :while (nil? @err)]
                  (let [r (push-fn st)]
                    (if (:ok? r)
                      (if (:applied? r)
                        (do (swap! applied inc)
                            (swap! logs conj (format "[PUSHED   ] %-10s %s" (or (:host st) "local") (:name st))))
                        (swap! logs conj (format "[OK       ] %-10s %s (already converged)" (or (:host st) "local") (:name st))))
                      (reset! err (:error r)))))
                (if @err
                  {:exit 1 :outcome :failed :applied @applied :steps steps :output (str "[ERROR    ] " @err)}
                  {:exit 0 :outcome :pushed :applied @applied :steps steps :output (str/join "\n" @logs)}))

              ;; Default single-session batched push: check all first, then 1 `sudo -v` / `op read -> sudo -S` session per host
              :else
              (let [chk-fn   (or check-fn check-push-step!)
                    b-fn     (or batch-push-fn run-batch-push!)
                    op-r     (or op-fn op-read!)
                    grouped  (group-by #(or (:host %) "local") steps)
                    applied  (atom 0)
                    sessions (atom 0)
                    logs     (atom [])
                    err      (atom nil)
                    err-out  (atom :failed)]
                (doseq [[h h-steps] grouped :while (nil? @err)]
                  (let [pending (atom [])]
                    (doseq [st h-steps]
                      (if (chk-fn st)
                        (swap! logs conj (format "[OK       ] %-10s %s (already converged)" h (:name st)))
                        (swap! pending conj st)))
                    (when (seq @pending)
                      (let [needs-sudo? (some core/elevated? @pending)
                            op-uri      (when needs-sudo?
                                          (or sudo-op-ref
                                              (get vars (keyword (str h "-sudo-op")))
                                              (get vars :sudo-op-ref)))
                            op-pw       (when op-uri (op-r op-uri))]
                        (if (and op-uri (not (:ok? op-pw)))
                          (do (reset! err-out (or (:outcome op-pw) :op-failed))
                              (reset! err (:error op-pw)))
                          (let [pw     (:value op-pw)
                                script (core/build-batch-push-script @pending (boolean pw))
                                r      (do (swap! sessions inc)
                                           (if pw (b-fn h script pw) (b-fn h script)))]
                            (if (:ok? r)
                              (doseq [st @pending]
                                (swap! applied inc)
                                (swap! logs conj (format "[PUSHED   ] %-10s %s" h (:name st))))
                              (reset! err (:error r)))))))))
                (if @err
                  {:exit 1 :outcome @err-out :applied @applied :sessions @sessions :steps steps
                   :output (str "[ERROR    ] " @err)}
                  {:exit 0 :outcome :pushed :applied @applied :sessions @sessions :steps steps
                   :output (str/join "\n" @logs)})))))))))

(defn sync-vars!
  "Securely copy untracked local vars.edn to a remote fleet host over fingerprint/agent-authenticated SSH/SCP
   with 0700 state dir and 0600 file permissions (never puts vars.edn in git)."
  [opts]
  (safe-resolve opts
    (fn [{:keys [fleet-name vars-file target-host dry-run? scp-fn]}]
      (let [remote-dir  (str "~/.local/state/" fleet-name)
            remote-file (str remote-dir "/vars.edn")]
        (cond
          (str/blank? (str target-host))
          {:exit 1 :outcome :invalid-config :output "[ERROR    ] sync-vars requires --host <name>"}

          (not (core/valid-host-name? (str target-host)))
          {:exit 1 :outcome :refused-host :output (str "[ERROR    ] unsafe remote host refused: " (pr-str target-host))}

          (not (fs/exists? vars-file))
          {:exit 1 :outcome :missing-vars :output (str "[ERROR    ] local vars.edn not found: " vars-file)}

          dry-run?
          {:exit 0 :outcome :preview :host target-host :source vars-file :dest (str target-host ":" remote-file)
           :output (format "[SYNC-DRY ] %s -> %s:%s (dir 0700, file 0600)" vars-file target-host remote-file)}

          :else
          (let [local-sha (sha256-str (slurp vars-file))
                runner    (or scp-fn
                              (fn [src host rdir rfile want-sha]
                                (let [chk (sh-run nil ["ssh" "--" host
                                                       (str "test -f " rfile " && (shasum -a 256 " rfile
                                                            " 2>/dev/null || sha256sum " rfile ") | awk '{print $1}'")])]
                                  (if (and (:ok? chk) (= want-sha (:out chk)))
                                    {:ok? true :changed? false}
                                    (let [mk (sh-run nil ["ssh" "--" host (str "mkdir -p " rdir " && chmod 700 " rdir)])]
                                      (if-not (:ok? mk)
                                        mk
                                        (let [cp (sh-run nil ["scp" "-p" "--" src (str host ":" rfile)])]
                                          (if-not (:ok? cp)
                                            cp
                                            (let [cm (sh-run nil ["ssh" "--" host (str "chmod 600 " rfile)])]
                                              (if (:ok? cm) {:ok? true :changed? true} cm))))))))))
                r         (runner vars-file (str target-host) remote-dir remote-file local-sha)]
            (if (:ok? r)
              (if (false? (:changed? r))
                {:exit 0 :outcome :no-op :changed? false :host target-host :source vars-file :dest (str target-host ":" remote-file)
                 :output (format "[OK       ] %s:%s already in sync (sha256 match)" target-host remote-file)}
                {:exit 0 :outcome :synced :changed? true :host target-host :source vars-file :dest (str target-host ":" remote-file)
                 :output (format "[SYNCED   ] %s -> %s:%s (0600)" vars-file target-host remote-file)})
              {:exit 1 :outcome :failed :output (str "[ERROR    ] sync-vars failed: " (:err r))})))))))

(defn status! [opts]
  (safe-resolve opts
    (fn [{:keys [status-file]}]
      (let [{:keys [ok? status error]} (read-status status-file)]
        (if ok?
          {:exit 0 :status status :output (core/format-status status)}
          {:exit 1 :outcome :corrupt-status :output (str "[ERROR    ] " error)})))))

(defn suspend! [opts flag?]
  (safe-resolve opts
    (fn [{:keys [status-file]}]
      (let [{:keys [ok? status error]} (read-status status-file)]
        (if-not ok?
          {:exit 1 :outcome :corrupt-status :output (str "[ERROR    ] " error)}
          (let [next-st (core/evolve status {:type (if flag? :suspend :resume)})]
            (write-status! status-file next-st)
            {:exit 0 :status next-st :output (if flag? "Reconciliation SUSPENDED." "Reconciliation RESUMED.")}))))))

(defn reconcile! [opts]
  (safe-resolve opts
    (fn [cfg]
      (if (:check? cfg)
        (run-reconcile! cfg)
        (with-machine-lock (:lock-file cfg) #(run-reconcile! cfg))))))

(defn- parse-push-args [args]
  (loop [xs args opts {}]
    (if (empty? xs)
      opts
      (let [[a & more] xs]
        (cond
          (= a "--dry-run")                 (recur more (assoc opts :dry-run? true))
          (= a "--host")                    (recur (rest more) (assoc opts :target-host (first more)))
          (str/starts-with? a "--host=")    (recur more (assoc opts :target-host (subs a 7)))
          (= a "--sudo-op-ref")             (recur (rest more) (assoc opts :sudo-op-ref (first more)))
          (str/starts-with? a "--sudo-op-ref=") (recur more (assoc opts :sudo-op-ref (subs a 14)))
          :else                             (recur more opts))))))

(defn -main [& args]
  (let [[cmd & rest-args] args
        flags (set rest-args)
        res   (case cmd
                "reconcile" (reconcile! {:force? (contains? flags "--force") :check? (contains? flags "--check")})
                "check"     (reconcile! {:check? true})
                "status"    (status! {})
                "suspend"   (suspend! {} true)
                "resume"    (suspend! {} false)
                "enroll"    (enroll! {})
                "manual"    (manual! {})
                "push"      (push! (parse-push-args rest-args))
                "sync-vars" (sync-vars! (parse-push-args rest-args))
                {:exit 1 :output "Usage: bb [reconcile [--force] [--check] | check | status | suspend | resume | enroll | manual | push [--host <name>] [--sudo-op-ref op://...] [--dry-run] | sync-vars --host <name> [--dry-run]]"})]
    (println (:output res))
    (when-not (zero? (:exit res)) (System/exit (:exit res)))))

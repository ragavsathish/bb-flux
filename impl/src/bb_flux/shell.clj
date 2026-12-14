(ns bb-flux.shell
  "KISS unprivileged Babashka imperative shell for bb-flux (Kairos drop-in unit architecture).
   Built-ins only: single-flight lock, non-mutating check sync, atomic :file writes,
   numbered units/pull.d/ execution (check 0=OK/1=DRIFT/2=SKIP -> apply/prune),
   cross-platform enroll (macOS LaunchAgent + Ubuntu systemd --user timer),
   and explicit interactive `push!` for privileged units/push.d/ (Q9)."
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

(defn detect-os []
  (core/normalize-os (or (System/getenv "BB_FLUX_OS") (System/getProperty "os.name"))))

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

(defn- sh-run
  ([dir cmd-vec] (sh-run dir cmd-vec nil))
  ([dir cmd-vec opts]
   (let [proc-opts (cond-> (merge {:out :string :err :string} opts)
                     dir (assoc :dir (str dir)))
         r         @(proc/process cmd-vec proc-opts)]
     {:ok?  (zero? (:exit r))
      :exit (:exit r)
      :out  (str/trim (or (:out r) ""))
      :err  (str/trim (or (:err r) (:out r) ""))})))

;; --- Drop-in Unit Discovery & Execution ---

(defn discover-units
  "Discover numbered executable drop-in unit scripts under <repo-dir>/units/{pull.d,push.d}."
  [repo-dir kind]
  (let [subdir (if (= kind :push) "push.d" "pull.d")
        udir   (fs/path repo-dir "units" subdir)]
    (if-not (fs/directory? udir)
      []
      (let [repo-real (str (fs/real-path repo-dir))]
        (->> (fs/list-dir udir)
             (sort-by #(str (fs/file-name %)))
             (keep (fn [p]
                     (let [fname (str (fs/file-name p))]
                       (when (and (not (str/starts-with? fname "."))
                                  (not (str/starts-with? (str/upper-case fname) "README"))
                                  (not (fs/directory? p))
                                  (fs/executable? p))
                         (let [real (str (fs/real-path p))]
                           (when-not (str/starts-with? real (str repo-real "/"))
                             (throw (ex-info (str "unit symlink escapes repository: " fname) {:unit fname})))
                           (core/parse-unit-header fname (slurp real) :path real :kind kind))))))
             vec)))))

(defn- discover-git-units [repo-dir ref kind]
  (let [subdir (if (= kind :push) "units/push.d" "units/pull.d")
        ls     (sh-run repo-dir ["git" "ls-tree" "--name-only" ref (str subdir "/")])]
    (if (or (not (:ok? ls)) (str/blank? (:out ls)))
      []
      (->> (str/split-lines (:out ls))
           (remove str/blank?)
           sort
           (keep (fn [rel]
                   (let [fname (str (fs/file-name rel))]
                     (when (and (not (str/starts-with? fname "."))
                                (not (str/starts-with? (str/upper-case fname) "README")))
                       (let [blob (sh-run repo-dir ["git" "show" (str ref ":" rel)])]
                         (when (:ok? blob)
                           (assoc (core/parse-unit-header fname (:out blob) :kind kind)
                                  :from-git? true)))))))
           vec))))

(defn unit-env
  "Build sanitized environment variables passed to drop-in units (never exposes *-sudo-op keys)."
  [{:keys [home-dir fleet-name repo-dir state-dir os]} profile vars dry-run?]
  (merge {"HOME"              (str home-dir)
          "BB_FLUX_FLEET"     (str fleet-name)
          "BB_FLUX_PROFILE"   (name profile)
          "BB_FLUX_OS"        (name (or os (detect-os)))
          "BB_FLUX_HOME"      (str home-dir)
          "BB_FLUX_REPO"      (str repo-dir)
          "BB_FLUX_STATE_DIR" (str state-dir)
          "BB_FLUX_DRY_RUN"   (if dry-run? "1" "0")}
         (core/vars->env vars)))

(defn run-unit!
  "Execute a drop-in unit script with action 'check' (0=OK, 1=DRIFT, 2=SKIP), 'apply', or 'prune'."
  [unit action env-map]
  (let [use-path? (and (:path unit) (not (:from-git? unit)) (fs/executable? (:path unit)))
        cmd       (if use-path? [(:path unit) action] ["bash" "-s" "--" action])
        opts      (cond-> {:extra-env env-map}
                    (not use-path?) (assoc :in (str (:content unit) "\n")))
        r         (sh-run nil cmd opts)
        code      (:exit r)]
    (case action
      "check" (case code
                0 {:status :ok    :exit 0 :out (:out r)}
                1 {:status :drift :exit 1 :out (:out r)}
                2 {:status :skip  :exit 2 :out (:out r)}
                {:status :error :exit code :error (str "unit '" (:name unit) "' check failed (exit " code "): " (:err r))})
      "apply" (case code
                0 {:status :applied :exit 0 :out (:out r)}
                2 {:status :skip    :exit 2 :out (:out r)}
                {:status :error :exit code :error (str "unit '" (:name unit) "' apply failed (exit " code "): " (:err r))})
      "prune" (case code
                0 {:status :pruned :exit 0 :out (:out r)}
                2 {:status :skip   :exit 2 :out (:out r)}
                {:status :error :exit code :error (str "unit '" (:name unit) "' prune failed (exit " code "): " (:err r))})
      {:status :error :exit 1 :error (str "unsupported unit action: " action)})))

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
                         :else            {:ok?        true
                                           :rev        (:out rev)
                                           :catalog    (edn/read-string (:out cat))
                                           :pull-units (discover-git-units repo-dir "FETCH_HEAD" :pull)}))
      :else          (let [p   (sh-run repo-dir ["git" "pull" "--ff-only" "origin" "main"])
                           rev (when (:ok? p) (sh-run repo-dir ["git" "rev-parse" "--short" "HEAD"]))]
                       (cond
                         (not (:ok? p))   {:ok? false :error (:err p)}
                         (not (:ok? rev)) {:ok? false :error (:err rev)}
                         :else            {:ok?        true
                                           :rev        (:out rev)
                                           :catalog    (edn/read-string (slurp (str (fs/path repo-dir state-rel))))
                                           :pull-units (discover-units repo-dir :pull)})))))

(defn- parse-env-int [s]
  (when (and s (seq (str/trim s))) (Long/parseLong (str/trim s))))

(defn resolve-opts
  [{:keys [fleet-name home-dir repo-dir state-rel status-file lock-file vars-file profile hostname os
           drift-interval-seconds sync-fn unit-fn systemctl-fn push-check-fn batch-push-fn op-fn now-fn] :as opts}]
  (let [raw-home (fs/normalize (fs/path (or home-dir (default-home))))
        home     (str (if (fs/exists? raw-home) (fs/real-path raw-home) raw-home))
        paths    (core/canonical-paths (or fleet-name (System/getenv "BB_FLUX_NAME") core/default-fleet-name) home)
        rdir     (or repo-dir (System/getenv "BB_FLUX_REPO") (str (fs/cwd)))
        srel     (or state-rel "state.edn")
        lprof    (when (fs/exists? (:profile-file paths)) (str/trim (slurp (:profile-file paths))))
        os-k     (if os (core/normalize-os os) (detect-os))]
    (merge paths opts
           {:home-dir home :repo-dir rdir :state-rel srel :os os-k
            :status-file            (or status-file (:status-file paths))
            :lock-file              (or lock-file (:lock-file paths))
            :vars-file              (or vars-file (:vars-file paths))
            :explicit-prof          (or profile (System/getenv "BB_FLUX_PROFILE"))
            :local-prof             lprof
            :hostname               (or hostname (local-hostname))
            :drift-interval-seconds (or drift-interval-seconds (parse-env-int (System/getenv "BB_FLUX_DRIFT_INTERVAL")))
            :sync-fn                (or sync-fn (fn [check?] (git-sync! rdir srel check?)))
            :unit-fn                (or unit-fn run-unit!)
            :now-fn                 (or now-fn now-iso)
            :expand-fn              #(expand-path home %)})))

(defn- active-profile [{:keys [explicit-prof local-prof hostname]} catalog]
  (core/resolve-profile {:explicit explicit-prof :local-profile local-prof
                         :hostname hostname :hosts (:hosts catalog)}))

(defn- snapshot-files [paths]
  (into {} (for [p paths]
             [p (cond (not (fs/exists? p)) ::core/absent (fs/directory? p) ::dir :else (slurp p))])))

(defn- persist-error! [status-file st event check?]
  (if check? st (doto (core/evolve st event) (->> (write-status! status-file)))))

(defn- preview-units! [cfg profile vars units orphan-units]
  (let [u-fn    (:unit-fn cfg)
        env-map (unit-env cfg profile vars true)]
    (reduce (fn [acc u]
              (if (:error acc)
                acc
                (let [r (u-fn u "check" env-map)]
                  (case (:status r)
                    :ok    (update acc :lines conj (format "[%-9s] %-12s %s" "OK" "unit" (:name u)))
                    :drift (-> acc
                               (update :drifts conj (:name u))
                               (update :lines conj (format "[%-9s] %-12s %s (%s)" "DRIFT" "unit" (:name u) (:description u))))
                    :skip  (-> acc
                               (update :skips conj (:name u))
                               (update :lines conj (format "[%-9s] %-12s %s" "SKIP" "unit" (:name u))))
                    (assoc acc :error (:error r))))))
            {:lines [] :drifts [] :skips [] :prunes (vec orphan-units) :error nil}
            units)))

(defn- preview-text [{:keys [creates updates prunes]} unit-prev]
  (let [lines-out (concat
                    (map #(format "[%-9s] %-12s %s" "CREATE" "file" (:path %)) creates)
                    (map #(format "[%-9s] %-12s %s" "UPDATE" "file" (:path %)) updates)
                    (map #(format "[%-9s] %-12s %s" "PRUNE"  "file" %) prunes)
                    (:lines unit-prev)
                    (map #(format "[%-9s] %-12s %s" "PRUNE" "unit" %) (:prunes unit-prev)))]
    (if (seq lines-out) (str/join "\n" lines-out) "[NO-OP    ] No changes planned.")))

(defn- apply-convergence!
  [{:keys [status-file unit-fn now-fn] :as cfg} st
   {:keys [rev profile files units all-pull-units orphans orphan-units target-inv vars]}]
  (let [paths        (concat (map :resolved files) orphans)
        plan         (core/plan-file-actions files orphans (snapshot-files paths))
        cur-st       (atom st)
        writes       (atom 0)
        pruned       (atom [])
        pruned-units (atom [])
        units-ok     (atom [])
        units-applied (atom [])
        units-skipped (atom [])
        active-unit-inv (atom #{})
        logs         (atom [])
        env-map      (unit-env cfg profile vars false)
        all-by-name  (into {} (map (juxt :name identity) (or all-pull-units units)))]
    (try
      ;; 1. Managed small templated dotfiles (:file) + POSIX permissions (write-ahead inventory journaling)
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
      ;; 2. Orphan managed file pruning
      (doseq [p (:prunes plan)]
        (when (fs/exists? p)
          (fs/delete p)
          (swap! pruned conj p)
          (swap! cur-st core/evolve {:type :journal-del :path p})
          (write-status! status-file @cur-st)
          (swap! logs conj (format "[%-9s] %-12s %s" "PRUNED" "file" p))))
      ;; 3. Numbered executable drop-in units (units/pull.d/): check (0=OK, 1=DRIFT, 2=SKIP) -> apply
      (doseq [u units]
        (let [chk (unit-fn u "check" env-map)]
          (case (:status chk)
            :ok    (do (swap! units-ok conj (:name u))
                       (swap! active-unit-inv conj (:name u)))
            :skip  (do (swap! units-skipped conj (:name u))
                       (swap! logs conj (format "[%-9s] %-12s %s" "SKIP" "unit" (:name u))))
            :drift (let [ap (unit-fn u "apply" env-map)]
                     (case (:status ap)
                       :applied (do (swap! units-applied conj (:name u))
                                    (swap! active-unit-inv conj (:name u))
                                    (swap! logs conj (format "[%-9s] %-12s %s" "APPLIED" "unit" (:name u))))
                       :skip    (do (swap! units-skipped conj (:name u))
                                    (swap! logs conj (format "[%-9s] %-12s %s" "SKIP" "unit" (:name u))))
                       (throw (ex-info (or (:error ap) (str "unit '" (:name u) "' apply failed")) ap))))
            (throw (ex-info (or (:error chk) (str "unit '" (:name u) "' check failed")) chk)))))
      ;; 4. Orphan unit pruning (when a unit is excluded by profile switch, call optional `prune`)
      (doseq [uname orphan-units]
        (when-let [u (get all-by-name uname)]
          (let [pr (unit-fn u "prune" env-map)]
            (when (= :pruned (:status pr))
              (swap! pruned-units conj uname)
              (swap! logs conj (format "[%-9s] %-12s %s" "PRUNED" "unit" uname))))))
      (let [final-st (core/evolve @cur-st {:type :reconciled :rev rev :profile profile
                                           :inventory target-inv
                                           :unit-inventory @active-unit-inv
                                           :now (now-fn)})]
        (write-status! status-file final-st)
        {:exit 0 :outcome :reconciled :status final-st
         :writes @writes :pruned @pruned :pruned-units @pruned-units
         :units-ok @units-ok :units-applied @units-applied :units-skipped @units-skipped
         :plan plan
         :output (if (seq @logs) (str/join "\n" @logs) (format "[OK       ] Reconciled revision %s (0 changes)" rev))})
      (catch Exception e
        (let [err (or (.getMessage e) (str e))
              fst (core/evolve @cur-st {:type :failed :rev rev
                                        :inventory (:inventory @cur-st)
                                        :unit-inventory (into (:unit-inventory @cur-st) @active-unit-inv)
                                        :now (now-fn) :error err})]
          (write-status! status-file fst)
          {:exit 1 :outcome :failed :status fst :writes @writes :pruned @pruned
           :pruned-units @pruned-units :units-applied @units-applied :plan plan
           :output (str "[ERROR    ] " err)})))))

;; --- 1Password op:// In-Memory Resolution ---

(defn op-read!
  "Read a single 1Password secret reference via `op read --no-newline <ref>` (strict argv, never shell)."
  [ref]
  (if-not (core/valid-op-ref? ref)
    {:ok? false :outcome :refused-op-ref :error (str "unsafe 1Password reference refused: " (pr-str ref))}
    (let [r (sh-run nil ["op" "read" "--no-newline" ref])]
      (if (:ok? r)
        {:ok? true :value (:out r)}
        {:ok? false :outcome :op-failed :error (str "1Password op read failed for " ref)}))))

(defn resolve-op-vars
  "Resolve op:// references in vars-map strictly in memory via op-fn (skipping *-sudo-op keys on pull)."
  [vars-map op-fn]
  (reduce-kv
    (fn [acc k v]
      (if (or (not (:ok? acc)) (not (core/op-ref? v)) (core/sudo-op-key? k))
        (if (:ok? acc) (assoc-in acc [:vars k] v) acc)
        (let [r (op-fn v)]
          (if (:ok? r)
            (assoc-in acc [:vars k] (:value r))
            r))))
    {:ok? true :vars {}}
    vars-map))

;; --- Core Reconcile Loop ---

(defn- resolve-pull-units [cfg synced]
  (cond
    (contains? cfg :pull-units)   (:pull-units cfg)
    (contains? synced :pull-units) (:pull-units synced)
    :else                         (discover-units (:repo-dir cfg) :pull)))

(defn- run-reconcile! [{:keys [home-dir status-file vars-file force? check? sync-fn op-fn now-fn expand-fn drift-interval-seconds os] :as cfg}]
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
              (let [vars       (:vars op-res)
                    all-units  (resolve-pull-units cfg synced)
                    d          (core/decide-after-sync status {:rev (:rev synced)
                                                               :resources (or (:resources cat) [])
                                                               :pull-units all-units
                                                               :vars vars :profile prof :os os
                                                               :force? force? :check? check?
                                                               :home-dir home-dir :expand-fn expand-fn
                                                               :now (now-fn)
                                                               :drift-interval-seconds drift-interval-seconds})]
                (case (:action d)
                  :refuse   {:exit 1 :outcome (:outcome d) :writes 0 :pruned [] :profile prof
                             :status (persist-error! status-file status {:type :failed :rev (:rev d) :now (now-fn) :error (:error d)} check?)
                             :output (str "[ERROR    ] " (:error d))}
                  :no-op    {:exit 0 :outcome :no-op :status status :writes 0 :pruned [] :profile prof
                             :output (format "[NO-OP    ] Already at revision %s" (:rev d))}
                  :preview  (let [paths     (concat (map :resolved (:files d)) (:orphans d))
                                  plan      (core/plan-file-actions (:files d) (:orphans d) (snapshot-files paths))
                                  unit-prev (preview-units! cfg prof vars (:units d) (:orphan-units d))]
                              (if (:error unit-prev)
                                {:exit 1 :outcome :failed :status status :writes 0 :pruned [] :profile prof
                                 :output (str "[ERROR    ] " (:error unit-prev))}
                                {:exit 0 :outcome :preview :status status :writes 0 :pruned [] :profile prof
                                 :plan (assoc plan :units unit-prev)
                                 :output (preview-text plan unit-prev)}))
                  :converge (assoc (apply-convergence! cfg status (assoc d :all-pull-units all-units :vars vars))
                                   :profile prof))))))))))

(defn- safe-resolve [opts f]
  (try (f (resolve-opts opts))
       (catch clojure.lang.ExceptionInfo e
         {:exit 1 :outcome :invalid-config :writes 0 :pruned [] :output (str "[ERROR    ] " (.getMessage e))})))

;; --- Cross-Platform Enrollment (macOS LaunchAgent + Ubuntu systemd --user timer) ---

(defn- live-systemd-user? []
  (and (some? (System/getenv "XDG_RUNTIME_DIR"))
       (:ok? (sh-run nil ["systemctl" "--user" "show-environment"]))))

(defn- default-systemctl-user! [args]
  (sh-run nil (into ["systemctl" "--user"] args)))

(defn enroll!
  "Idempotent unprivileged machine enrollment supporting BOTH macOS (LaunchAgent plist)
   and Ubuntu/Linux (systemd --user .service + .timer)."
  [opts]
  (safe-resolve opts
    (fn [{:keys [os fleet-name state-dir profile-file scheduler-plist systemd-service systemd-timer
                 set-profile systemctl-fn] :as cfg}]
      (let [writes (atom 0)]
        (when-not (fs/exists? state-dir) (fs/create-dirs state-dir))
        (when set-profile
          (when (write-if-changed! profile-file (str (name set-profile) "\n"))
            (swap! writes inc)))
        (if (= :darwin os)
          (let [plist (core/render-launchd-plist cfg)]
            (when (write-if-changed! scheduler-plist plist)
              (swap! writes inc))
            {:exit 0 :outcome :enrolled :os :darwin :scheduler :launchd :writes @writes
             :paths (select-keys cfg [:fleet-name :working-copy :deploy-key :state-dir :vars-file
                                      :scheduler-label :scheduler-plist])
             :output (format "[ENROLLED ] %s -> %s (%d writes)" (:scheduler-label cfg) scheduler-plist @writes)})
          (let [svc-txt    (core/render-systemd-service cfg)
                tmr-txt    (core/render-systemd-timer cfg)
                svc-chg?   (write-if-changed! systemd-service svc-txt)
                tmr-chg?   (write-if-changed! systemd-timer tmr-txt)
                _          (when svc-chg? (swap! writes inc))
                _          (when tmr-chg? (swap! writes inc))
                timer-unit (str fleet-name ".timer")
                ctl-fn     (or systemctl-fn (when (live-systemd-user?) default-systemctl-user!))
                activated? (atom false)]
            (when ctl-fn
              (let [enabled? (:ok? (ctl-fn ["is-enabled" timer-unit]))]
                (when (or svc-chg? tmr-chg? (not enabled?))
                  (let [r1 (ctl-fn ["daemon-reload"])
                        r2 (when (:ok? r1) (ctl-fn ["enable" "--now" timer-unit]))]
                    (when (and (:ok? r1) (:ok? r2))
                      (reset! activated? true))))))
            {:exit 0 :outcome :enrolled :os :linux :scheduler :systemd-user
             :writes @writes :activated? @activated?
             :paths (select-keys cfg [:fleet-name :working-copy :deploy-key :state-dir :vars-file
                                      :scheduler-label :systemd-service :systemd-timer])
             :output (format "[ENROLLED ] systemd --user %s -> %s (%d writes)"
                             timer-unit systemd-timer @writes)}))))))

;; --- Read-Only Manual Checklist & Explicit Interactive Push (units/push.d/) ---

(defn- format-push-unit [u]
  (format "[MANUAL   ] %-10s %-30s %s" (or (:host u) "local") (:name u) (:description u)))

(defn manual!
  "Print read-only checklist of privileged units/push.d/ for the active profile (Q9)."
  [opts]
  (safe-resolve opts
    (fn [{:keys [repo-dir state-rel vars-file os] :as cfg}]
      (let [cat   (or (:catalog opts) (edn/read-string (slurp (str (fs/path repo-dir state-rel)))))
            lv    (read-local-vars vars-file)
            vars  (core/merge-vars (:vars cat) (when (:ok? lv) (:vars lv)))
            prof  (active-profile cfg cat)
            all-u (or (:push-units cfg) (discover-units repo-dir :push))
            items (core/filter-units all-u {:profile prof :os os :vars vars})]
        {:exit 0 :profile prof :items items
         :output (if (seq items)
                   (str/join "\n" (map format-push-unit items))
                   "[MANUAL   ] No privileged push.d units matched for profile.")}))))

(defn- remote-host? [host]
  (boolean (and host (not= (str host) "local") (not= (str host) ":local"))))

(defn check-push-unit!
  "Read-only unprivileged pre-check for a push.d unit (0=OK, 1=DRIFT, 2=SKIP). Never uses sudo."
  [unit host env-map]
  (if (remote-host? host)
    (if-not (core/valid-host-name? (str host))
      {:status :error :exit 1 :error (str "unsafe remote host refused: " (pr-str host))}
      (let [exports (str/join "; " (for [[k v] (sort-by key env-map)]
                                     (str "export " k "=" (core/shell-single-quote v))))
            rcmd    (if (seq exports) (str exports "; bash -s -- check") "bash -s -- check")
            r       (sh-run nil ["ssh" "--" (str host) rcmd] {:in (str (:content unit) "\n")})
            code    (:exit r)]
        (case code
          0 {:status :ok    :exit 0 :out (:out r)}
          1 {:status :drift :exit 1 :out (:out r)}
          2 {:status :skip  :exit 2 :out (:out r)}
          {:status :error :exit code :error (str "remote check '" (:name unit) "' on " host " failed (exit " code "): " (:err r))})))
    (run-unit! unit "check" env-map)))

(defn run-batch-push!
  "Execute all pending push.d units for one host inside a single session:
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
  "Explicit interactive operator push for privileged units/push.d/ (Q9).
   Batches all pending units per host into ONE `sudo -v` session (or stdin-only `sudo -S` via 1Password `op read`).
   Never invoked by reconcile! or scheduled background ticks."
  [opts]
  (safe-resolve opts
    (fn [{:keys [repo-dir state-rel vars-file target-host sudo-op-ref dry-run? os
                 push-check-fn batch-push-fn op-fn] :as cfg}]
      (let [lv (read-local-vars vars-file)]
        (if-not (:ok? lv)
          {:exit 1 :outcome :corrupt-vars :applied 0 :output (str "[ERROR    ] " (:error lv))}
          (let [cat       (or (:catalog opts) (edn/read-string (slurp (str (fs/path repo-dir state-rel)))))
                vars      (core/merge-vars (:vars cat) (:vars lv))
                prof      (active-profile cfg cat)
                all-u     (or (:push-units cfg) (discover-units repo-dir :push))
                sel       (core/filter-units all-u {:profile prof :os (when-not target-host os)
                                                    :target-host target-host :vars vars})
                resolved  (mapv (fn [u]
                                  (let [tr (core/render-template (str (:host u)) vars)]
                                    {:unit (assoc u :host (:text tr)) :missing (:missing tr)}))
                                sel)
                missing-h (mapcat :missing resolved)
                units     (mapv :unit resolved)
                missing-v (->> units (mapcat :vars) (filter #(core/placeholder-value? (get vars %))))
                missing   (vec (distinct (concat missing-h missing-v)))
                bad-hosts (filterv #(and % (remote-host? %) (not (core/valid-host-name? (str %))))
                                   (concat (when target-host [target-host]) (map :host units)))]
            (cond
              (seq bad-hosts)
              {:exit 1 :outcome :refused-host :applied 0
               :output (str "[ERROR    ] unsafe remote host refused: " (str/join ", " (map pr-str bad-hosts)))}

              (and sudo-op-ref (not (core/valid-op-ref? sudo-op-ref)))
              {:exit 1 :outcome :refused-op-ref :applied 0
               :output (str "[ERROR    ] unsafe 1Password reference refused: " (pr-str sudo-op-ref))}

              (seq missing)
              {:exit 1 :outcome :refused-vars :applied 0
               :output (str "[ERROR    ] unresolved template variable(s) in push: "
                            (str/join ", " (map name missing)) " (override in local vars.edn)")}

              (empty? units)
              {:exit 0 :outcome :no-op :applied 0 :units [] :steps []
               :output "[PUSH     ] No push.d units matched."}

              dry-run?
              {:exit 0 :outcome :preview :applied 0 :units units :steps units
               :output (str/join "\n"
                                 (map #(format "[PUSH-DRY ] %-10s %-30s (%s)"
                                               (or (:host %) "local") (:name %) (:description %))
                                      units))}

              :else
              (let [chk-fn   (or push-check-fn check-push-unit!)
                    b-fn     (or batch-push-fn run-batch-push!)
                    op-r     (or op-fn op-read!)
                    grouped  (group-by #(or (:host %) "local") units)
                    applied  (atom 0)
                    skipped  (atom 0)
                    sessions (atom 0)
                    logs     (atom [])
                    err      (atom nil)
                    err-out  (atom :failed)]
                (doseq [[h h-units] grouped :while (nil? @err)]
                  (let [remote?  (remote-host? h)
                        env-map  (if remote?
                                   (merge {"BB_FLUX_FLEET" (:fleet-name cfg)
                                           "BB_FLUX_PROFILE" (name prof)}
                                          (core/vars->env vars))
                                   (unit-env cfg prof vars false))
                        pending  (atom [])]
                    (doseq [u h-units :while (nil? @err)]
                      (let [r (chk-fn u h env-map)]
                        (case (:status r)
                          :ok    (swap! logs conj (format "[OK       ] %-10s %s (already converged)" h (:name u)))
                          :skip  (do (swap! skipped inc)
                                     (swap! logs conj (format "[SKIP     ] %-10s %s" h (:name u))))
                          :drift (swap! pending conj u)
                          (reset! err (or (:error r) (str "push check failed for " (:name u)))))))
                    (when (and (nil? @err) (seq @pending))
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
                                tok    (format "%x" (System/nanoTime))
                                script (core/build-batch-push-script @pending {:remote? remote?
                                                                               :stdin-sudo? (boolean pw)
                                                                               :env-map env-map
                                                                               :token tok})
                                r      (do (swap! sessions inc)
                                           (if pw (b-fn h script pw) (b-fn h script)))]
                            (if (:ok? r)
                              (doseq [u @pending]
                                (swap! applied inc)
                                (swap! logs conj (format "[PUSHED   ] %-10s %s" h (:name u))))
                              (reset! err (:error r)))))))))
                (if @err
                  {:exit 1 :outcome @err-out :applied @applied :skipped @skipped :sessions @sessions
                   :units units :steps units :output (str "[ERROR    ] " @err)}
                  {:exit 0 :outcome :pushed :applied @applied :skipped @skipped :sessions @sessions
                   :units units :steps units :output (str/join "\n" @logs)})))))))))

;; --- Secure Local Variables Sync (SSH/SCP) ---

(defn sync-vars!
  "Securely copy untracked local vars.edn to a remote fleet host over agent-authenticated SSH/SCP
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

;; --- Status, Suspend/Resume, Reconcile & CLI Entrypoint ---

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

(defn- parse-cli-args [args]
  (loop [xs args opts {}]
    (if (empty? xs)
      opts
      (let [[a & more] xs]
        (cond
          (= a "--dry-run")                      (recur more (assoc opts :dry-run? true))
          (= a "--force")                        (recur more (assoc opts :force? true))
          (= a "--check")                        (recur more (assoc opts :check? true))
          (= a "--host")                         (recur (rest more) (assoc opts :target-host (first more)))
          (str/starts-with? a "--host=")         (recur more (assoc opts :target-host (subs a 7)))
          (= a "--profile")                      (recur (rest more) (assoc opts :profile (first more)))
          (str/starts-with? a "--profile=")      (recur more (assoc opts :profile (subs a 10)))
          (= a "--os")                           (recur (rest more) (assoc opts :os (first more)))
          (str/starts-with? a "--os=")           (recur more (assoc opts :os (subs a 5)))
          (= a "--sudo-op-ref")                  (recur (rest more) (assoc opts :sudo-op-ref (first more)))
          (str/starts-with? a "--sudo-op-ref=")  (recur more (assoc opts :sudo-op-ref (subs a 14)))
          :else                                  (recur more opts))))))

(defn -main [& args]
  (let [[cmd & rest-args] args
        opts (parse-cli-args rest-args)
        res  (case cmd
               "reconcile" (reconcile! (select-keys opts [:force? :check? :profile :os]))
               "check"     (reconcile! (assoc (select-keys opts [:profile :os]) :check? true))
               "status"    (status! {})
               "suspend"   (suspend! {} true)
               "resume"    (suspend! {} false)
               "enroll"    (enroll! (select-keys opts [:os :profile]))
               "manual"    (manual! (select-keys opts [:profile :os]))
               "push"      (push! (select-keys opts [:target-host :sudo-op-ref :dry-run? :profile :os]))
               "sync-vars" (sync-vars! (select-keys opts [:target-host :dry-run?]))
               {:exit 1 :output "Usage: bb [reconcile [--force] [--check] | check | status | suspend | resume | enroll [--os darwin|linux] | manual | push [--host <name>] [--profile <p>] [--sudo-op-ref op://...] [--dry-run] | sync-vars --host <name> [--dry-run]]"})]
    (println (:output res))
    (when-not (zero? (:exit res)) (System/exit (:exit res)))))

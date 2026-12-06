(ns bb-flux.shell
  "KISS unprivileged Babashka imperative shell for Slices 01 & 02 (built-ins only).
   Handles single-flight locking, non-mutating check sync, atomic writes, idempotent
   user-scope enrollment, additive --no-upgrade Brewfile convergence, and manual checklists."
  (:require [babashka.fs :as fs]
            [babashka.process :as proc]
            [bb-flux.core :as core]
            [clojure.edn :as edn]
            [clojure.string :as str])
  (:import [java.net InetAddress]
           [java.nio.channels FileChannel]
           [java.nio.file Paths StandardOpenOption]
           [java.time Instant]))

(defn now-iso [] (str (Instant/now)))

(defn local-hostname []
  (try (.getHostName (InetAddress/getLocalHost)) (catch Exception _ "localhost")))

(defn default-home []
  (or (System/getenv "HOME") (System/getProperty "user.home")))

(defn- resolve-real-ancestry
  "Resolve the deepest existing parent via real-path so symlink parent escapes are caught pre-flight."
  [p]
  (let [norm (fs/normalize (fs/path p))
        parent (fs/parent norm)
        fname  (fs/file-name norm)]
    (if-not parent
      (str norm)
      (loop [cur parent tail (if fname [fname] [])]
        (cond
          (nil? cur)        (str norm)
          (fs/exists? cur)  (str (apply fs/path (fs/real-path cur) tail))
          :else             (recur (fs/parent cur) (cons (fs/file-name cur) tail)))))))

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
  (let [r @(proc/process cmd-vec {:dir (str dir) :out :string :err :string})]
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

(defn- parse-env-int [s]
  (when (and s (seq (str/trim s))) (Long/parseLong (str/trim s))))

(defn resolve-opts
  [{:keys [fleet-name home-dir repo-dir state-rel status-file lock-file profile hostname
           drift-interval-seconds sync-fn pkg-fn now-fn] :as opts}]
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
            :explicit-prof (or profile (System/getenv "BB_FLUX_PROFILE"))
            :local-prof    lprof
            :hostname      (or hostname (local-hostname))
            :drift-interval-seconds (or drift-interval-seconds (parse-env-int (System/getenv "BB_FLUX_DRIFT_INTERVAL")))
            :sync-fn       (or sync-fn (fn [check?] (git-sync! rdir srel check?)))
            :pkg-fn        (or pkg-fn brew-converge!)
            :now-fn        (or now-fn now-iso)
            :expand-fn     #(expand-path home %)})))

(defn- active-profile [{:keys [explicit-prof local-prof hostname]} catalog]
  (core/resolve-profile {:explicit explicit-prof :local-profile local-prof
                         :hostname hostname :hosts (:hosts catalog)}))

(defn- snapshot-files [paths]
  (into {} (for [p paths]
             [p (cond (not (fs/exists? p)) ::core/absent (fs/directory? p) ::dir :else (slurp p))])))

(defn- preview-text [{:keys [creates updates prunes]} brewfile-change brewfile-text]
  (let [lines (concat (map #(format "[%-9s] %-12s %s" "CREATE" "file" (:path %)) creates)
                      (map #(format "[%-9s] %-12s %s" "UPDATE" "file" (:path %)) updates)
                      (map #(format "[%-9s] %-12s %s" "PRUNE"  "file" %) prunes)
                      (when brewfile-change
                        [(format "[%-9s] %-12s %s" (name brewfile-change) "packages"
                                 (str/join ", " (str/split-lines (str/trim brewfile-text))))]))]
    (if (seq lines) (str/join "\n" lines) "[NO-OP    ] No changes planned.")))

(defn- persist-error! [status-file st event check?]
  (if check? st (doto (core/evolve st event) (->> (write-status! status-file)))))

(defn- apply-convergence! [{:keys [status-file brewfile pkg-fn now-fn]} st {:keys [rev profile files orphans target-inv brewfile-text]}]
  (let [paths  (concat (map :resolved files) orphans)
        plan   (core/plan-file-actions files orphans (snapshot-files paths))
        cur-st (atom st) writes (atom 0) pruned (atom []) pkg-ran (atom false) logs (atom [])]
    (try
      (doseq [{:keys [path content]} (concat (:creates plan) (:updates plan))]
        (atomic-spit! path content)
        (swap! writes inc)
        (swap! cur-st core/evolve {:type :journal-add :path path})
        (write-status! status-file @cur-st)
        (swap! logs conj (format "[%-9s] %-12s %s" "APPLIED" "file" path)))
      (doseq [p (:prunes plan)]
        (when (fs/exists? p)
          (fs/delete p)
          (swap! pruned conj p)
          (swap! cur-st core/evolve {:type :journal-del :path p})
          (write-status! status-file @cur-st)
          (swap! logs conj (format "[%-9s] %-12s %s" "PRUNED" "file" p))))
      (when brewfile-text
        (when (write-if-changed! brewfile brewfile-text)
          (swap! writes inc))
        (let [pr (pkg-fn brewfile brewfile-text)]
          (when-not (:ok? pr) (throw (ex-info (str "package convergence failed: " (:error pr)) pr)))
          (when (:installed? pr)
            (reset! pkg-ran true)
            (swap! logs conj (format "[%-9s] %-12s %s" "APPLIED" "packages" brewfile)))))
      (let [final-st (core/evolve @cur-st {:type :reconciled :rev rev :profile profile :inventory target-inv :now (now-fn)})]
        (write-status! status-file final-st)
        {:exit 0 :outcome :reconciled :status final-st :writes @writes :pruned @pruned
         :packages-installed? @pkg-ran :brewfile brewfile-text :plan plan
         :output (if (seq @logs) (str/join "\n" @logs) (format "[OK       ] Reconciled revision %s (0 changes)" rev))})
      (catch Exception e
        (let [err (or (.getMessage e) (str e))
              fst (core/evolve @cur-st {:type :failed :rev rev :inventory (:inventory @cur-st) :now (now-fn) :error err})]
          (write-status! status-file fst)
          {:exit 1 :outcome :failed :status fst :writes @writes :pruned @pruned :plan plan
           :output (str "[ERROR    ] " err)})))))

(defn- run-reconcile! [{:keys [home-dir status-file brewfile force? check? sync-fn now-fn expand-fn drift-interval-seconds] :as cfg}]
  (let [{:keys [ok? status error]} (read-status status-file)]
    (cond
      (not ok?)
      {:exit 1 :outcome :corrupt-status :writes 0 :pruned [] :output (str "[ERROR    ] " error)}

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
          (let [cat  (:catalog synced)
                prof (active-profile cfg cat)
                d    (core/decide-after-sync status {:rev (:rev synced) :resources (or (:resources cat) [])
                                                     :profile prof :force? force? :check? check?
                                                     :home-dir home-dir :expand-fn expand-fn
                                                     :now (now-fn) :drift-interval-seconds drift-interval-seconds})]
            (case (:action d)
              :refuse   {:exit 1 :outcome (:outcome d) :writes 0 :pruned [] :profile prof
                         :status (persist-error! status-file status {:type :failed :rev (:rev d) :now (now-fn) :error (:error d)} check?)
                         :output (str "[ERROR    ] " (:error d))}
              :no-op    {:exit 0 :outcome :no-op :status status :writes 0 :pruned [] :profile prof
                         :output (format "[NO-OP    ] Already at revision %s" (:rev d))}
              :preview  (let [paths    (concat (map :resolved (:files d)) (:orphans d))
                              plan     (core/plan-file-actions (:files d) (:orphans d) (snapshot-files paths))
                              bf       (:brewfile d)
                              bf-cur   (when (fs/exists? brewfile) (slurp brewfile))
                              bf-chg   (cond (nil? bf) nil (nil? bf-cur) :CREATE (not= bf bf-cur) :UPDATE :else nil)]
                          {:exit 0 :outcome :preview :status status :writes 0 :pruned [] :profile prof
                           :plan (assoc plan :brewfile-change bf-chg :brewfile bf)
                           :output (preview-text plan bf-chg bf)})
              :converge (assoc (apply-convergence! cfg status (assoc d :brewfile-text (:brewfile d))) :profile prof))))))))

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
         :paths (select-keys cfg [:fleet-name :working-copy :deploy-key :state-dir :scheduler-label :scheduler-plist])
         :output (format "[ENROLLED ] %s -> %s (%d writes)" (:scheduler-label cfg) scheduler-plist @writes)}))))

(defn manual!
  "Print manual checklist of elevated items for active profile (D2-3 / @item-02-006)."
  [opts]
  (safe-resolve opts
    (fn [{:keys [repo-dir state-rel] :as cfg}]
      (let [cat   (or (:catalog opts) (edn/read-string (slurp (str (fs/path repo-dir state-rel)))))
            prof  (active-profile cfg cat)
            items (core/manual-checklist (or (:resources cat) []) prof)]
        {:exit 0 :profile prof :items items
         :output (if (seq items)
                   (str/join "\n" (map #(format "[MANUAL   ] %-8s %s" (name (or (:pkg-kind %) (:type %))) (or (:name %) (:path %))) items))
                   "[MANUAL   ] No elevated manual items declared for profile.")}))))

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
                {:exit 1 :output "Usage: bb [reconcile [--force] [--check] | check | status | suspend | resume | enroll | manual]"})]
    (println (:output res))
    (when-not (zero? (:exit res)) (System/exit (:exit res)))))

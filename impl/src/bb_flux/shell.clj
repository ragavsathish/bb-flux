(ns bb-flux.shell
  "KISS unprivileged Babashka imperative shell (built-ins only, zero external deps).
   Enforces single-flight locking (S1), non-mutating check sync (S3), atomic file
   replacement (S5), corrupt-status diagnostics (S5), and incremental journaling (D4/S6)."
  (:require [babashka.fs :as fs]
            [babashka.process :as proc]
            [bb-flux.core :as core]
            [clojure.edn :as edn]
            [clojure.string :as str])
  (:import [java.nio.channels FileChannel]
           [java.nio.file Paths StandardOpenOption]
           [java.time Instant]))

(defn now-iso [] (str (Instant/now)))

(defn expand-path [home-dir path-str]
  (let [home (str/replace (str (or home-dir (System/getProperty "user.home"))) #"/+$" "")
        p    (str path-str)
        raw  (cond (= p "~") home (str/starts-with? p "~/") (str home "/" (subs p 2)) :else p)]
    (str (fs/normalize raw))))

(defn atomic-spit!
  "Write via same-dir temp file + atomic rename (handles 0444 read-only files & symlinks)."
  [path content]
  (when (fs/directory? path)
    (throw (ex-info (str "target path is a directory: " path) {:path path})))
  (let [parent (fs/parent path)
        tmp    (str path ".tmp." (System/nanoTime))]
    (when parent (fs/create-dirs parent))
    (spit tmp content)
    (try (fs/move tmp path {:replace-existing true :atomic-move true})
         (catch Exception _ (fs/move tmp path {:replace-existing true})))))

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

(defn with-machine-lock
  "Kernel advisory lock for single-flight mutating reconciliation (S1 / @item-01-016)."
  [lock-file f]
  (when-let [p (fs/parent lock-file)] (fs/create-dirs p))
  (with-open [ch (FileChannel/open (Paths/get (str lock-file) (into-array String []))
                                   (into-array StandardOpenOption [StandardOpenOption/CREATE StandardOpenOption/WRITE]))]
    (let [locked? (try (boolean (.tryLock ch))
                       (catch IllegalStateException _ false))]
      (if locked?
        (f)
        {:exit 0 :outcome :skipped-locked :writes 0 :pruned []
         :output "[LOCKED   ] Another reconciliation is already running; skipping."}))))

(defn- git [dir & args]
  (let [r @(proc/process (into ["git"] args) {:dir (str dir) :out :string :err :string})]
    {:ok? (zero? (:exit r)) :out (str/trim (or (:out r) "")) :err (str/trim (or (:err r) (:out r) ""))}))

(defn git-sync!
  "Non-mutating FETCH_HEAD inspect in check mode (S3); strict --ff-only pull otherwise."
  [repo-dir state-rel check?]
  (let [f (git repo-dir "fetch" "origin" "main")]
    (cond
      (not (:ok? f)) {:ok? false :error (:err f)}
      check?         (let [anc (git repo-dir "merge-base" "--is-ancestor" "HEAD" "FETCH_HEAD")
                           rev (git repo-dir "rev-parse" "--short" "FETCH_HEAD")
                           cat (git repo-dir "show" (str "FETCH_HEAD:" state-rel))]
                       (cond
                         (not (:ok? anc)) {:ok? false :error "non-fast-forward update rejected"}
                         (not (:ok? rev)) {:ok? false :error (:err rev)}
                         (not (:ok? cat)) {:ok? false :error (:err cat)}
                         :else            {:ok? true :rev (:out rev) :catalog (edn/read-string (:out cat))}))
      :else          (let [p   (git repo-dir "pull" "--ff-only" "origin" "main")
                           rev (when (:ok? p) (git repo-dir "rev-parse" "--short" "HEAD"))]
                       (cond
                         (not (:ok? p))   {:ok? false :error (:err p)}
                         (not (:ok? rev)) {:ok? false :error (:err rev)}
                         :else            {:ok? true :rev (:out rev)
                                           :catalog (edn/read-string (slurp (str (fs/path repo-dir state-rel))))})))))

(defn resolve-opts [{:keys [fleet-name home-dir repo-dir state-rel status-file lock-file profile sync-fn now-fn] :as opts}]
  (let [home  (str (fs/normalize (or home-dir (System/getProperty "user.home"))))
        paths (core/canonical-paths (or fleet-name (System/getenv "BB_FLUX_NAME") core/default-fleet-name) home)
        rdir  (or repo-dir (System/getenv "BB_FLUX_REPO") (str (fs/cwd)))
        srel  (or state-rel "state.edn")]
    (merge paths opts
           {:home-dir home :repo-dir rdir :state-rel srel
            :status-file (or status-file (:status-file paths))
            :lock-file   (or lock-file (:lock-file paths))
            :profile     (keyword (or profile (System/getenv "BB_FLUX_PROFILE") "workstation"))
            :sync-fn     (or sync-fn (fn [check?] (git-sync! rdir srel check?)))
            :now-fn      (or now-fn now-iso)
            :expand-fn   #(expand-path home %)})))

(defn- snapshot-files [paths]
  (into {} (for [p paths]
             [p (cond (not (fs/exists? p)) ::core/absent (fs/directory? p) ::dir :else (slurp p))])))

(defn- preview-text [{:keys [creates updates prunes]}]
  (let [lines (concat (map #(format "[%-9s] %-12s %s" "CREATE" "file" (:path %)) creates)
                      (map #(format "[%-9s] %-12s %s" "UPDATE" "file" (:path %)) updates)
                      (map #(format "[%-9s] %-12s %s" "PRUNE"  "file" %) prunes))]
    (if (seq lines) (str/join "\n" lines) "[NO-OP    ] No changes planned.")))

(defn- persist-error! [status-file st event check?]
  (if check? st (doto (core/evolve st event) (->> (write-status! status-file)))))

(defn- apply-convergence! [{:keys [status-file now-fn]} st {:keys [rev resolved orphans target-inv]}]
  (let [paths  (concat (map :resolved resolved) orphans)
        plan   (core/plan-file-actions resolved orphans (snapshot-files paths))
        cur-st (atom st) writes (atom 0) pruned (atom []) logs (atom [])]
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
      (let [final-st (core/evolve @cur-st {:type :reconciled :rev rev :inventory target-inv :now (now-fn)})]
        (write-status! status-file final-st)
        {:exit 0 :outcome :reconciled :status final-st :writes @writes :pruned @pruned :plan plan
         :output (if (seq @logs) (str/join "\n" @logs) (format "[OK       ] Reconciled revision %s (0 changes)" rev))})
      (catch Exception e
        (let [err (or (.getMessage e) (str e))
              fst (core/evolve @cur-st {:type :failed :rev rev :inventory (:inventory @cur-st) :now (now-fn) :error err})]
          (write-status! status-file fst)
          {:exit 1 :outcome :failed :status fst :writes @writes :pruned @pruned :plan plan
           :output (str "[ERROR    ] " err)})))))

(defn- run-reconcile! [{:keys [home-dir status-file profile force? check? sync-fn now-fn expand-fn] :as cfg}]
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
          (let [d (core/decide-after-sync status {:rev (:rev synced) :resources (or (:resources (:catalog synced)) [])
                                                  :profile profile :force? force? :check? check?
                                                  :home-dir home-dir :expand-fn expand-fn})]
            (case (:action d)
              :refuse   {:exit 1 :outcome (:outcome d) :writes 0 :pruned []
                         :status (persist-error! status-file status {:type :failed :rev (:rev d) :now (now-fn) :error (:error d)} check?)
                         :output (str "[ERROR    ] " (:error d))}
              :no-op    {:exit 0 :outcome :no-op :status status :writes 0 :pruned []
                         :output (format "[NO-OP    ] Already at revision %s" (:rev d))}
              :preview  (let [paths (concat (map :resolved (:resolved d)) (:orphans d))
                              plan  (core/plan-file-actions (:resolved d) (:orphans d) (snapshot-files paths))]
                          {:exit 0 :outcome :preview :status status :writes 0 :pruned [] :plan plan :output (preview-text plan)})
              :converge (apply-convergence! cfg status d))))))))

(defn status! [opts]
  (let [{:keys [ok? status error]} (read-status (:status-file (resolve-opts opts)))]
    (if ok?
      {:exit 0 :status status :output (core/format-status status)}
      {:exit 1 :outcome :corrupt-status :output (str "[ERROR    ] " error)})))

(defn suspend! [opts flag?]
  (let [{:keys [status-file]} (resolve-opts opts)
        {:keys [ok? status error]} (read-status status-file)]
    (if-not ok?
      {:exit 1 :outcome :corrupt-status :output (str "[ERROR    ] " error)}
      (let [next-st (core/evolve status {:type (if flag? :suspend :resume)})]
        (write-status! status-file next-st)
        {:exit 0 :status next-st :output (if flag? "Reconciliation SUSPENDED." "Reconciliation RESUMED.")}))))

(defn reconcile! [opts]
  (let [cfg (resolve-opts opts)]
    (if (:check? cfg)
      (run-reconcile! cfg)
      (with-machine-lock (:lock-file cfg) #(run-reconcile! cfg)))))

(defn -main [& args]
  (let [[cmd & rest-args] args
        flags (set rest-args)
        res   (case cmd
                "reconcile" (reconcile! {:force? (contains? flags "--force") :check? (contains? flags "--check")})
                "check"     (reconcile! {:check? true})
                "status"    (status! {})
                "suspend"   (suspend! {} true)
                "resume"    (suspend! {} false)
                {:exit 1 :output "Usage: bb [reconcile [--force] [--check] | check | status | suspend | resume]"})]
    (println (:output res))
    (when-not (zero? (:exit res)) (System/exit (:exit res)))))

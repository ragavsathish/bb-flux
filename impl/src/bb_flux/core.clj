(ns bb-flux.core
  "KISS, pure portable Clojure core + declarative DSL for Slice 01 (01-reconciliation-core).
   Zero Babashka-specific imports: runs identically on Babashka (bb) and JVM Clojure (clj)."
  (:require [clojure.set :as set]
            [clojure.string :as str]))

;; --- Declarative DSL (evaluates to plain EDN data) ---

(defn file
  "Declare a managed user-space file resource."
  [path content & {:keys [id profiles requires-elevation]}]
  (cond-> {:type :file :path path :content (str content) :profiles (set (map keyword profiles))}
    id                 (assoc :id id)
    requires-elevation (assoc :requires-elevation true)))

(defn profile
  "Attach one profile keyword or set of profile keywords to nested resources."
  [p & resources]
  (let [ps (if (set? p) (set (map keyword p)) #{(keyword p)})]
    (mapv #(update % :profiles (fnil into #{}) ps) (flatten resources))))

(defn catalog
  "Compose resources (flat or nested via `profile`) into a desired-state catalog map."
  [& resources]
  {:resources (vec (flatten resources))})

;; --- Status, Canonical Paths & Validation ---

(def default-fleet-name "bb-flux")

(defn default-status []
  {:ready? false :suspended? false :last-applied-rev nil :last-attempted-rev nil
   :inventory #{} :last-reconcile nil :error nil})

(defn normalize-status [m]
  (-> (merge (default-status) (or m {}))
      (update :inventory #(set (or % #{})))))

(defn canonical-paths
  "Derive all four operational surfaces from one canonical fleet identifier (D6)."
  [fleet-name home-dir]
  (let [fleet (or fleet-name default-fleet-name)
        home  (str/replace (str home-dir) #"/+$" "")
        sdir  (str home "/.local/state/" fleet)]
    {:fleet-name fleet :working-copy (str home "/" fleet)
     :deploy-key (str home "/.ssh/" fleet "-deploy")
     :state-dir sdir :status-file (str sdir "/status.edn") :lock-file (str sdir "/reconcile.lock")
     :scheduler-label (str "com.local." fleet)}))

(defn within-home?
  "True iff canonical path `p` is strictly inside canonical `home-dir` (S2 / @item-01-017)."
  [home-dir p]
  (let [h (str/replace (str home-dir) #"/+$" "")]
    (str/starts-with? (str p) (str h "/"))))

(defn filter-profile [resources active-profile]
  (let [prof (keyword active-profile)]
    (filterv #(contains? (set (map keyword (:profiles %))) prof) resources)))

(defn validate-matched
  "Pre-flight guard: rejects elevated declarations (Q9), unsupported kinds, out-of-home
   paths/traversals (@item-01-017), and duplicate canonical paths (@item-01-018)."
  [matched home-dir expand-fn]
  (let [elevated    (filterv :requires-elevation matched)
        bad-kinds   (filterv #(not= :file (:type %)) matched)
        resolved    (mapv #(assoc % :resolved (expand-fn (:path %))) matched)
        out-of-home (filterv #(not (within-home? home-dir (:resolved %))) resolved)
        dups        (->> resolved (map :resolved) frequencies (filter #(> (val %) 1)) (map key) sort vec)]
    (cond
      (seq elevated)    {:ok? false :outcome :refused-elevation
                         :error (str "elevated privilege resource refused in unprivileged mode: "
                                     (str/join ", " (map #(or (:id %) (:path %) "unnamed") elevated)))}
      (seq bad-kinds)   {:ok? false :outcome :refused-catalog
                         :error (str "unsupported resource kind in slice 01: "
                                     (str/join ", " (map (comp name :type) bad-kinds)))}
      (seq out-of-home) {:ok? false :outcome :refused-path
                         :error (str "target path outside user home refused: "
                                     (str/join ", " (map :path out-of-home)))}
      (seq dups)        {:ok? false :outcome :refused-duplicate
                         :error (str "duplicate canonical target path refused: " (str/join ", " dups))}
      :else             {:ok? true :resolved resolved})))

;; --- Pure Control Decider & State Transitions ---

(defn decide-gate [status {:keys [force? check?]}]
  (if (and (:suspended? status) (not force?) (not check?))
    {:action :skip-suspended}
    {:action :sync}))

(defn decide-after-sync
  [status {:keys [rev resources profile force? check? home-dir expand-fn]}]
  (let [matched (filter-profile resources profile)
        valid   (validate-matched matched home-dir expand-fn)]
    (if-not (:ok? valid)
      (assoc valid :action :refuse :rev rev)
      (let [resolved   (:resolved valid)
            target-inv (set (map :resolved resolved))
            orphans    (vec (sort (set/difference (set (:inventory status)) target-inv)))]
        (cond
          check?                                                    {:action :preview  :rev rev :resolved resolved :target-inv target-inv :orphans orphans}
          (and (:ready? status) (= rev (:last-applied-rev status)) (not force?)) {:action :no-op :rev rev}
          :else                                                     {:action :converge :rev rev :resolved resolved :target-inv target-inv :orphans orphans})))))

(defn plan-file-actions [resolved orphans existing-map]
  (let [base (reduce (fn [acc {:keys [resolved content id]}]
                       (let [cur (get existing-map resolved ::absent)]
                         (cond
                           (= cur ::absent) (update acc :creates conj {:path resolved :content (str content) :id id})
                           (= cur content)  (update acc :unchanged conj {:path resolved :id id})
                           :else            (update acc :updates conj {:path resolved :content (str content) :id id}))))
                     {:creates [] :updates [] :unchanged []}
                     resolved)]
    (assoc base :prunes (filterv #(not= ::absent (get existing-map % ::absent)) orphans))))

(defn evolve [status {:keys [type rev inventory path now error]}]
  (let [st (normalize-status status)]
    (case type
      :suspend     (assoc st :suspended? true)
      :resume      (assoc st :suspended? false)
      :sync-failed (assoc st :ready? false :last-reconcile now :error error)
      :journal-add (update st :inventory conj path)
      :journal-del (update st :inventory disj path)
      :reconciled  {:ready? true :suspended? (boolean (:suspended? st))
                    :last-applied-rev rev :last-attempted-rev rev
                    :inventory (set inventory) :last-reconcile now :error nil}
      :failed      (assoc st :ready? false :last-attempted-rev rev
                          :inventory (set (or inventory (:inventory st)))
                          :last-reconcile now :error error))))

(defn format-status [status]
  (let [{:keys [ready? suspended? last-applied-rev last-reconcile error inventory]} (normalize-status status)
        line (format "READY: %-5s | SUSPENDED: %-5s | REV: %-8s | MANAGED FILES: %d | LAST: %s"
                     (boolean ready?) (boolean suspended?) (or last-applied-rev "none")
                     (count inventory) (or last-reconcile "never"))]
    (if error (str line "\nERROR: " error) line)))

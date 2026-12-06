(ns bb-flux.core
  "KISS, pure portable Clojure core + declarative DSL for Slices 01 & 02.
   Zero Babashka-specific imports: runs identically on Babashka (bb) and JVM Clojure (clj)."
  (:require [clojure.set :as set]
            [clojure.string :as str])
  (:import [java.time Instant]))

;; --- Declarative Clojure DSL (compiles to plain EDN data) ---

(defn file [path content & {:keys [id profiles requires-elevation]}]
  (cond-> {:type :file :path path :content (str content) :profiles (set (map keyword profiles))}
    id                 (assoc :id id)
    requires-elevation (assoc :requires-elevation true)))

(defn- make-pkg [pkg-kind pkg-name & {:keys [id profiles requires-elevation]}]
  (cond-> {:type :package :pkg-kind pkg-kind :name (str pkg-name) :profiles (set (map keyword profiles))}
    id                 (assoc :id id)
    requires-elevation (assoc :requires-elevation true)))

(defn tap  [name & opts] (apply make-pkg :tap  name opts))
(defn pkg  [name & opts] (apply make-pkg :brew name opts))
(defn cask [name & opts] (apply make-pkg :cask name opts))

(defn hosts [host->profile]
  {::hosts (into {} (map (fn [[h p]] [(str h) (keyword p)]) host->profile))})

(defn profile [p & resources]
  (let [ps (if (set? p) (set (map keyword p)) #{(keyword p)})]
    (mapv #(update % :profiles (fnil into #{}) ps) (flatten resources))))

(defn catalog [& entries]
  (let [flat  (flatten entries)
        hmaps (filter ::hosts flat)
        res   (vec (remove ::hosts flat))]
    (cond-> {:resources res}
      (seq hmaps) (assoc :hosts (apply merge (map ::hosts hmaps))))))

;; --- Status, Canonical Paths, Profile Resolution & Drift ---

(def default-fleet-name "bb-flux")
(def supported-kinds #{:file :package})

(defn valid-fleet-name?
  "Strict safe fleet identifier (C2-3 / @item-02-011): rejects slashes, traversal, spaces."
  [s]
  (boolean (and (string? s) (re-matches #"[A-Za-z0-9][A-Za-z0-9._-]*" s) (not (#{"." ".."} s)))))

(defn valid-pkg-name?
  "Strict safe package identifier (C2-1 / @item-02-009): rejects quotes, newlines, whitespace."
  [s]
  (boolean (and (string? s) (re-matches #"[A-Za-z0-9@._/+-]+" s))))

(defn default-status []
  {:ready? false :suspended? false :last-applied-rev nil :last-attempted-rev nil
   :last-applied-profile nil :inventory #{} :last-reconcile nil :error nil})

(defn normalize-status [m]
  (-> (merge (default-status) (or m {}))
      (update :inventory #(set (or % #{})))))

(defn canonical-paths
  "Derive all per-machine operational surfaces from one canonical fleet identifier (D6/D2-1)."
  [fleet-name home-dir]
  (let [fleet (or fleet-name default-fleet-name)
        _     (when-not (valid-fleet-name? fleet)
                (throw (ex-info (str "invalid fleet identifier: " (pr-str fleet)) {:fleet-name fleet})))
        home  (str/replace (str home-dir) #"/+$" "")
        sdir  (str home "/.local/state/" fleet)
        lbl   (str "com.local." fleet)]
    {:fleet-name      fleet
     :working-copy    (str home "/" fleet)
     :deploy-key      (str home "/.ssh/" fleet "-deploy")
     :state-dir       sdir
     :status-file     (str sdir "/status.edn")
     :lock-file       (str sdir "/reconcile.lock")
     :profile-file    (str sdir "/profile")
     :brewfile        (str sdir "/Brewfile")
     :scheduler-label lbl
     :scheduler-plist (str home "/Library/LaunchAgents/" lbl ".plist")}))

(defn resolve-profile
  "4-step precedence (D2-4 / @item-02-004): explicit > local file > catalog hosts > default."
  [{:keys [explicit local-profile hostname hosts default-profile]}]
  (let [clean #(when (some? %) (let [s (str/trim (name %))] (when (seq s) (keyword s))))]
    (or (clean explicit)
        (clean local-profile)
        (when (and hostname (map? hosts))
          (some-> (or (get hosts hostname) (get hosts (keyword hostname))) clean))
        (clean default-profile)
        :workstation)))

(defn drift-expired?
  "True when positive drift-interval-seconds has elapsed since last-reconcile (D2-2 / @item-02-003)."
  [last-reconcile now-iso drift-interval-seconds]
  (boolean
    (when (and (number? drift-interval-seconds) (pos? drift-interval-seconds) last-reconcile now-iso)
      (let [elapsed (- (.getEpochSecond (Instant/parse (str now-iso)))
                       (.getEpochSecond (Instant/parse (str last-reconcile))))]
        (>= elapsed drift-interval-seconds)))))

;; --- Pre-flight Validation & Renderers ---

(defn within-home? [home-dir p]
  (let [h (str/replace (str home-dir) #"/+$" "")]
    (str/starts-with? (str p) (str h "/"))))

(defn filter-profile [resources active-profile]
  (let [prof (keyword active-profile)]
    (filterv #(contains? (set (map keyword (:profiles %))) prof) resources)))

(defn manual-checklist
  "Return matched resources requiring administrative elevation for manual execution (@item-02-006)."
  [resources active-profile]
  (filterv :requires-elevation (filter-profile resources active-profile)))

(defn render-brewfile
  "Render deterministic sorted Brewfile text for unprivileged packages (@item-02-005)."
  [packages]
  (let [rank {:tap 0 :brew 1 :cask 2}
        unpriv (->> packages
                    (remove :requires-elevation)
                    (sort-by (fn [{:keys [pkg-kind name]}] [(get rank pkg-kind 9) (str name)])))]
    (when (seq unpriv)
      (str (str/join "\n" (map #(format "%s \"%s\"" (name (:pkg-kind %)) (:name %)) unpriv)) "\n"))))

(defn render-launchd-plist
  "Render deterministic per-user LaunchAgent plist (zero root / Q9 / @item-02-001)."
  [{:keys [scheduler-label working-copy state-dir bb-bin interval-seconds]}]
  (let [bb  (or bb-bin "/opt/homebrew/bin/bb")
        sec (or interval-seconds 900)]
    (str "<?xml version=\"1.0\" encoding=\"UTF-8\"?>\n"
         "<!DOCTYPE plist PUBLIC \"-//Apple//DTD PLIST 1.0//EN\" \"http://www.apple.com/DTDs/PropertyList-1.0.dtd\">\n"
         "<plist version=\"1.0\">\n<dict>\n"
         "  <key>Label</key><string>" scheduler-label "</string>\n"
         "  <key>ProgramArguments</key><array>\n"
         "    <string>" bb "</string>\n"
         "    <string>--config</string><string>" working-copy "/impl/bb.edn</string>\n"
         "    <string>reconcile</string>\n"
         "  </array>\n"
         "  <key>WorkingDirectory</key><string>" working-copy "</string>\n"
         "  <key>StartInterval</key><integer>" sec "</integer>\n"
         "  <key>RunAtLoad</key><true/>\n"
         "  <key>StandardOutPath</key><string>" state-dir "/reconcile.log</string>\n"
         "  <key>StandardErrorPath</key><string>" state-dir "/reconcile.err.log</string>\n"
         "</dict>\n</plist>\n")))

(defn validate-matched
  "Pre-flight guard: rejects elevated items (Q9), unsupported kinds, unsafe package names
   (@item-02-009), out-of-home paths/symlink escapes (@item-01-017/@item-02-011), and duplicates."
  [matched home-dir expand-fn]
  (let [elevated    (filterv :requires-elevation matched)
        bad-kinds   (filterv #(not (contains? supported-kinds (:type %))) matched)
        files       (mapv #(assoc % :resolved (expand-fn (:path %))) (filter #(= :file (:type %)) matched))
        pkgs        (filterv #(= :package (:type %)) matched)
        bad-pkgs    (filterv #(not (valid-pkg-name? (:name %))) pkgs)
        out-of-home (filterv #(not (within-home? home-dir (:resolved %))) files)
        dup-files   (->> files (map :resolved) frequencies (filter #(> (val %) 1)) (map key) sort vec)
        dup-pkgs    (->> pkgs (map (juxt :pkg-kind :name)) frequencies (filter #(> (val %) 1)) (map key) sort vec)]
    (cond
      (seq elevated)    {:ok? false :outcome :refused-elevation
                         :error (str "elevated privilege resource refused in unprivileged mode: "
                                     (str/join ", " (map #(or (:id %) (:name %) (:path %) "unnamed") elevated)))}
      (seq bad-kinds)   {:ok? false :outcome :refused-catalog
                         :error (str "unsupported resource kind: " (str/join ", " (map (comp name :type) bad-kinds)))}
      (seq bad-pkgs)    {:ok? false :outcome :refused-pkg-name
                         :error (str "unsafe package identifier refused: " (str/join ", " (map (comp pr-str :name) bad-pkgs)))}
      (seq out-of-home) {:ok? false :outcome :refused-path
                         :error (str "target path outside user home refused: " (str/join ", " (map :path out-of-home)))}
      (seq dup-files)   {:ok? false :outcome :refused-duplicate
                         :error (str "duplicate canonical target path refused: " (str/join ", " dup-files))}
      (seq dup-pkgs)    {:ok? false :outcome :refused-duplicate
                         :error (str "duplicate package declaration refused: " (str/join ", " (map pr-str dup-pkgs)))}
      :else             {:ok? true :files files :packages pkgs})))

;; --- Pure Control Decider & State Transitions ---

(defn decide-gate [status {:keys [force? check?]}]
  (if (and (:suspended? status) (not force?) (not check?))
    {:action :skip-suspended}
    {:action :sync}))

(defn decide-after-sync
  [status {:keys [rev resources profile force? check? home-dir expand-fn now drift-interval-seconds]}]
  (let [prof    (keyword profile)
        matched (filter-profile resources prof)
        valid   (validate-matched matched home-dir expand-fn)]
    (if-not (:ok? valid)
      (assoc valid :action :refuse :rev rev)
      (let [{:keys [files packages]} valid
            target-inv (set (map :resolved files))
            orphans    (vec (sort (set/difference (set (:inventory status)) target-inv)))
            brewfile   (render-brewfile packages)
            expired?   (drift-expired? (:last-reconcile status) now drift-interval-seconds)]
        (cond
          check?
          {:action :preview :rev rev :profile prof :files files :packages packages :brewfile brewfile
           :target-inv target-inv :orphans orphans}

          (and (:ready? status)
               (= rev (:last-applied-rev status))
               (= prof (:last-applied-profile status))
               (not force?)
               (not expired?))
          {:action :no-op :rev rev :profile prof}

          :else
          {:action :converge :rev rev :profile prof :files files :packages packages :brewfile brewfile
           :target-inv target-inv :orphans orphans})))))

(defn plan-file-actions [files orphans existing-map]
  (let [base (reduce (fn [acc {:keys [resolved content id]}]
                       (let [cur (get existing-map resolved ::absent)]
                         (cond
                           (= cur ::absent) (update acc :creates conj {:path resolved :content (str content) :id id})
                           (= cur content)  (update acc :unchanged conj {:path resolved :id id})
                           :else            (update acc :updates conj {:path resolved :content (str content) :id id}))))
                     {:creates [] :updates [] :unchanged []}
                     files)]
    (assoc base :prunes (filterv #(not= ::absent (get existing-map % ::absent)) orphans))))

(defn evolve [status {:keys [type rev profile inventory path now error]}]
  (let [st (normalize-status status)]
    (case type
      :suspend     (assoc st :suspended? true)
      :resume      (assoc st :suspended? false)
      :sync-failed (assoc st :ready? false :last-reconcile now :error error)
      :journal-add (update st :inventory conj path)
      :journal-del (update st :inventory disj path)
      :reconciled  {:ready? true :suspended? (boolean (:suspended? st))
                    :last-applied-rev rev :last-attempted-rev rev
                    :last-applied-profile profile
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

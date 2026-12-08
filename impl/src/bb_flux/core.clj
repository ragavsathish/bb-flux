(ns bb-flux.core
  "KISS, pure portable Clojure core + declarative DSL for Slices 01, 02 & 03.
   Zero Babashka-specific imports: runs identically on Babashka (bb) and JVM Clojure (clj)."
  (:require [clojure.set :as set]
            [clojure.string :as str])
  (:import [java.time Instant]))

;; --- Declarative Clojure DSL (compiles to plain EDN data) ---

(defn file [path content & {:keys [id profiles mode requires-elevation sudo?]}]
  (cond-> {:type :file :path path :content (str content) :profiles (set (map keyword profiles))}
    id                 (assoc :id id)
    mode               (assoc :mode mode)
    (or requires-elevation sudo?) (assoc :requires-elevation true)))

(defn dir [path & {:keys [id profiles mode requires-elevation sudo?]}]
  (cond-> {:type :dir :path path :profiles (set (map keyword profiles))}
    id                 (assoc :id id)
    mode               (assoc :mode mode)
    (or requires-elevation sudo?) (assoc :requires-elevation true)))

(defn line [path text & {:keys [id profiles position requires-elevation sudo?]}]
  (cond-> {:type :line :path path :line (str text) :profiles (set (map keyword profiles))}
    id                 (assoc :id id)
    position           (assoc :position position)
    (or requires-elevation sudo?) (assoc :requires-elevation true)))

(defn bun-bundle [dir-path & {:keys [id profiles requires-elevation sudo?]}]
  (cond-> {:type :bun-bundle :dir dir-path :profiles (set (map keyword profiles))}
    id                 (assoc :id id)
    (or requires-elevation sudo?) (assoc :requires-elevation true)))

(defn cmd [cmd-name check-cmd apply-cmd & {:keys [id profiles requires-elevation sudo?]}]
  (cond-> {:type :cmd :name (str cmd-name) :check (str check-cmd) :apply (str apply-cmd)
           :profiles (set (map keyword profiles))}
    id                 (assoc :id id)
    (or requires-elevation sudo?) (assoc :requires-elevation true)))

(defn launch-agent [label program & {:keys [id profiles interval calendar keep-alive run-at-load working-dir env stdout stderr requires-elevation sudo?]}]
  (cond-> {:type :launch-agent :label (str label) :program (vec program)
           :profiles (set (map keyword profiles))}
    id                  (assoc :id id)
    (some? interval)    (assoc :interval interval)
    (some? calendar)    (assoc :calendar calendar)
    (some? keep-alive)  (assoc :keep-alive keep-alive)
    (some? run-at-load) (assoc :run-at-load (boolean run-at-load))
    working-dir         (assoc :working-dir working-dir)
    env                 (assoc :env env)
    stdout              (assoc :stdout stdout)
    stderr              (assoc :stderr stderr)
    (or requires-elevation sudo?) (assoc :requires-elevation true)))

(defn- make-pkg [pkg-kind pkg-name & {:keys [id profiles requires-elevation sudo?]}]
  (cond-> {:type :package :pkg-kind pkg-kind :name (str pkg-name) :profiles (set (map keyword profiles))}
    id                 (assoc :id id)
    (or requires-elevation sudo?) (assoc :requires-elevation true)))

(defn tap  [name & opts] (apply make-pkg :tap  name opts))
(defn pkg  [name & opts] (apply make-pkg :brew name opts))
(defn cask [name & opts] (apply make-pkg :cask name opts))

(defn hosts [host->profile]
  {::hosts (into {} (map (fn [[h p]] [(str h) (keyword p)]) host->profile))})

(defn vars [m]
  {::vars (into {} (map (fn [[k v]] [(keyword k) v]) m))})

(defn manual [& steps]
  {::manual (vec (flatten steps))})

(defn profile [p & resources]
  (let [ps (if (set? p) (set (map keyword p)) #{(keyword p)})]
    (mapv #(update % :profiles (fnil into #{}) ps) (flatten resources))))

(defn catalog [& entries]
  (let [flat   (flatten entries)
        hmaps  (filter ::hosts flat)
        vmaps  (filter ::vars flat)
        mmaps  (filter ::manual flat)
        res    (vec (remove #(or (::hosts %) (::vars %) (::manual %)) flat))]
    (cond-> {:resources res}
      (seq hmaps) (assoc :hosts (apply merge (map ::hosts hmaps)))
      (seq vmaps) (assoc :vars (apply merge (map ::vars vmaps)))
      (seq mmaps) (assoc :manual (vec (mapcat ::manual mmaps))))))

;; --- Status, Canonical Paths, Profile Resolution, Vars & Drift ---

(def default-fleet-name "bb-flux")
(def supported-kinds #{:file :package :dir :line :bun-bundle :cmd :launch-agent})
(def ^:private sudo-re #"(?i)(?:^|[^A-Za-z0-9_-])(?:sudo|doas|pkexec|su\s+-c)(?:$|[^A-Za-z0-9_-])|with\s+administrator\s+privileges")
(def ^:private template-re #"\{\{([A-Za-z0-9_.-]+)\}\}")

(defn elevated? [r]
  (boolean (or (:requires-elevation r)
               (:sudo? r)
               (and (= :cmd (:type r))
                    (or (re-find sudo-re (str (:check r)))
                        (re-find sudo-re (str (:apply r)))))
               (and (= :launch-agent (:type r))
                    (sequential? (:program r))
                    (or (some #(re-find sudo-re (str %)) (:program r))
                        (re-find sudo-re (str/join " " (map str (:program r)))))))))

(defn valid-fleet-name?
  "Strict safe fleet identifier (C2-3 / @item-02-011): rejects slashes, traversal, spaces."
  [s]
  (boolean (and (string? s) (re-matches #"[A-Za-z0-9][A-Za-z0-9._-]*" s) (not (#{"." ".."} s)))))

(defn valid-job-label?
  "Strict safe background job label (D5-4 / @item-05-005): rejects slashes, traversal ('..'), spaces, leading dashes."
  [s]
  (boolean (and (string? s)
                (re-matches #"[A-Za-z0-9][A-Za-z0-9._-]*" s)
                (not (str/includes? s "..")))))

(defn valid-host-name?
  "Strict safe remote SSH host target (Cycle 03 adv-09): rejects leading dashes (-oProxyCommand=...) and whitespace."
  [s]
  (boolean (and (string? s) (re-matches #"[A-Za-z0-9][A-Za-z0-9._@:-]*" s))))

(defn op-ref?
  "True when v is a 1Password secret reference URI (op://Vault/Item/Field)."
  [v]
  (boolean (and (string? v) (str/starts-with? v "op://"))))

(defn valid-op-ref?
  "Strict safe 1Password op:// reference: requires op://Vault/Item/Field with safe identifier segments."
  [s]
  (boolean (and (string? s)
                (re-matches #"op://[A-Za-z0-9][A-Za-z0-9._ -]*/[A-Za-z0-9][A-Za-z0-9._ -]*(?:/[A-Za-z0-9][A-Za-z0-9._ -]*)+" s))))

(defn valid-pkg-name?
  "Strict safe package identifier (C2-1 / @item-02-009): rejects quotes, newlines, whitespace, leading dashes."
  [s]
  (boolean (and (string? s) (re-matches #"[A-Za-z0-9@][A-Za-z0-9@._/+-]*" s))))

(defn- octal-digit->rwx [ch]
  (let [n (- (int ch) (int \0))]
    (str (if (pos? (bit-and n 4)) \r \-)
         (if (pos? (bit-and n 2)) \w \-)
         (if (pos? (bit-and n 1)) \x \-))))

(defn parse-mode
  "Normalize optional POSIX permission mode ('rwx------', 'rw-------', '0700', '600') to 9-char symbolic."
  [m]
  (cond
    (nil? m) nil
    (not (string? m)) ::invalid
    (re-matches #"[r-][w-][x-][r-][w-][x-][r-][w-][x-]" m) m
    (re-matches #"0?[0-7]{3}" m)
    (let [oct (if (= 4 (count m)) (subs m 1) m)]
      (apply str (map octal-digit->rwx oct)))
    :else ::invalid))

(defn merge-vars
  "Overlay untracked local variable overrides over catalog defaults (D3-1)."
  [catalog-vars local-vars]
  (into {} (map (fn [[k v]] [(keyword k) v]) (merge (or catalog-vars {}) (or local-vars {})))))

(defn placeholder-value? [v]
  (or (nil? v)
      (str/blank? (str v))
      (boolean (re-matches #"<[^<>]+>" (str/trim (str v))))))

(defn render-template
  "Expand {{var}} placeholders; fail with :missing list if any key is unset or still a <placeholder>."
  [s vars-map]
  (if-not (string? s)
    {:ok? true :text s}
    (let [missing (atom [])
          out (str/replace s template-re
                           (fn [[_ k]]
                             (let [kw (keyword k)
                                   v  (get vars-map kw)]
                               (if (placeholder-value? v)
                                 (do (swap! missing conj kw) (str "{{" k "}}"))
                                 (str v)))))]
      (if (seq @missing)
        {:ok? false :missing (vec (distinct @missing))}
        {:ok? true :text out}))))

(defn- expand-launch-agent-templates [r vars-map]
  (let [miss (atom [])
        exp  (fn [v]
               (if (string? v)
                 (let [tr (render-template v vars-map)]
                   (when-not (:ok? tr) (swap! miss into (:missing tr)))
                   (:text tr))
                 v))
        res  (cond-> r
               (sequential? (:program r)) (assoc :program (mapv exp (:program r)))
               (map? (:env r))            (assoc :env (into {} (map (fn [[k v]] [(name k) (exp (str v))]) (:env r))))
               (:working-dir r)           (update :working-dir exp)
               (:stdout r)                (update :stdout exp)
               (:stderr r)                (update :stderr exp))]
    {:res res :missing (vec (distinct @miss))}))

(defn- expand-resource-templates [r vars-map]
  (if (= :launch-agent (:type r))
    (expand-launch-agent-templates r vars-map)
    (let [fields (case (:type r)
                   :file       [:path :content]
                   :dir        [:path]
                   :line       [:path :line]
                   :bun-bundle [:dir]
                   :cmd        [:check :apply]
                   [])]
      (reduce (fn [{:keys [res missing]} k]
                (if-let [v (get res k)]
                  (let [tr (render-template (str v) vars-map)]
                    (if (:ok? tr)
                      {:res (assoc res k (:text tr)) :missing missing}
                      {:res res :missing (into missing (:missing tr))}))
                  {:res res :missing missing}))
              {:res r :missing []}
              fields))))

(defn default-status []
  {:ready? false :suspended? false :last-applied-rev nil :last-attempted-rev nil
   :last-applied-profile nil :inventory #{} :line-inventory #{} :job-inventory #{}
   :last-reconcile nil :error nil})

(defn normalize-status [m]
  (-> (merge (default-status) (or m {}))
      (update :inventory #(set (or % #{})))
      (update :line-inventory #(set (or % #{})))
      (update :job-inventory #(set (or % #{})))))

(defn canonical-paths
  "Derive all per-machine operational surfaces from one canonical fleet identifier (D6/D2-1/D3-1)."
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
     :vars-file       (str sdir "/vars.edn")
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

(defn normalize-manual-step
  "Normalize a manual-push step (including :brew-service shorthand) into {:name :host :check :apply}."
  [step]
  (if (= :brew-service (:type step))
    (let [svc (str (:service step))]
      (assoc step
             :name  (or (:name step) (str "Start service " svc))
             :check (or (:check step) (str "brew services list | grep -Eq '^" svc "[[:space:]]+started'"))
             :apply (or (:apply step) (str (when (elevated? step) "sudo ") "brew services start " svc))))
    step))

(defn manual-checklist
  "Return elevated/manual items for active profile (D2-3 / D3-6 / @item-02-006, @item-03-009).
   Accepts either a catalog map ({:resources ... :manual ...}) or a resources vector."
  ([catalog-or-resources active-profile]
   (if (map? catalog-or-resources)
     (let [from-res (filterv elevated? (filter-profile (or (:resources catalog-or-resources) []) active-profile))
           from-man (mapv normalize-manual-step (filter-profile (or (:manual catalog-or-resources) []) active-profile))]
       (into from-res from-man))
     (filterv elevated? (filter-profile (or catalog-or-resources []) active-profile)))))

(defn render-manual-step
  "Render template placeholders in a normalized manual step."
  [step vars-map]
  (let [norm (normalize-manual-step step)
        fields [:host :check :apply :service]]
    (reduce (fn [{:keys [step missing]} k]
              (if-let [v (get step k)]
                (let [tr (render-template (str v) vars-map)]
                  (if (:ok? tr)
                    {:step (assoc step k (:text tr)) :missing missing}
                    {:step step :missing (into missing (:missing tr))}))
                {:step step :missing missing}))
            {:step norm :missing []}
            fields)))

(defn build-batch-push-script
  "Combine pending manual push steps into one `set -e` shell script with a single upfront `sudo -v`
   (or `sudo -S -p '' -v` when piping password via stdin from 1Password `op read`)."
  ([steps] (build-batch-push-script steps false))
  ([steps stdin-sudo?]
   (when (seq steps)
     (let [needs-sudo? (some elevated? steps)
           sudo-line   (if stdin-sudo? "sudo -S -p '' -v" "sudo -v")
           parts       (cond-> ["set -e"]
                         needs-sudo? (conj sudo-line)
                         true        (into (map :apply steps)))]
       (str/join "\n" parts)))))

(defn render-brewfile
  "Render deterministic sorted Brewfile text for unprivileged packages (@item-02-005)."
  [packages]
  (let [rank {:tap 0 :brew 1 :cask 2}
        unpriv (->> packages
                    (remove elevated?)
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

(defn xml-escape
  "Escape special XML characters for deterministic plist rendering."
  [s]
  (-> (str s)
      (str/replace "&" "&amp;")
      (str/replace "<" "&lt;")
      (str/replace ">" "&gt;")
      (str/replace "\"" "&quot;")
      (str/replace "'" "&apos;")))

(def ^:private calendar-keys
  {:month "Month" :day "Day" :weekday "Weekday" :hour "Hour" :minute "Minute"})

(defn valid-calendar-spec? [cal]
  (let [valid-entry? (fn [m]
                       (and (map? m) (seq m)
                            (every? (fn [[k v]] (and (contains? calendar-keys (keyword k))
                                                     (integer? v) (not (neg? v))))
                                    m)))]
    (boolean (if (vector? cal)
               (and (seq cal) (every? valid-entry? cal))
               (valid-entry? cal)))))

(defn- render-calendar-dict [m indent]
  (str indent "<dict>\n"
       (apply str (for [[k v] (sort-by (comp name key) m)]
                    (str indent "  <key>" (get calendar-keys (keyword k)) "</key><integer>" v "</integer>\n")))
       indent "</dict>\n"))

(defn render-launch-agent-plist
  "Render deterministic Apple PropertyList XML for a declarative :launch-agent resource (D5-1 / @item-05-001)."
  [{:keys [label program interval calendar keep-alive run-at-load resolved-working-dir env resolved-stdout resolved-stderr]}]
  (str "<?xml version=\"1.0\" encoding=\"UTF-8\"?>\n"
       "<!DOCTYPE plist PUBLIC \"-//Apple//DTD PLIST 1.0//EN\" \"http://www.apple.com/DTDs/PropertyList-1.0.dtd\">\n"
       "<plist version=\"1.0\">\n<dict>\n"
       "  <key>Label</key><string>" (xml-escape label) "</string>\n"
       "  <key>ProgramArguments</key>\n  <array>\n"
       (apply str (for [arg program]
                    (str "    <string>" (xml-escape arg) "</string>\n")))
       "  </array>\n"
       (when (some? interval)
         (str "  <key>StartInterval</key><integer>" interval "</integer>\n"))
       (when (some? calendar)
         (if (vector? calendar)
           (str "  <key>StartCalendarInterval</key>\n  <array>\n"
                (apply str (map #(render-calendar-dict % "    ") calendar))
                "  </array>\n")
           (str "  <key>StartCalendarInterval</key>\n"
                (render-calendar-dict calendar "  "))))
       (when (some? keep-alive)
         (str "  <key>KeepAlive</key>" (if keep-alive "<true/>" "<false/>") "\n"))
       "  <key>RunAtLoad</key>" (if run-at-load "<true/>" "<false/>") "\n"
       (when resolved-working-dir
         (str "  <key>WorkingDirectory</key><string>" (xml-escape resolved-working-dir) "</string>\n"))
       (when (seq env)
         (str "  <key>EnvironmentVariables</key>\n  <dict>\n"
              (apply str (for [[k v] (sort-by (comp str key) env)]
                           (str "    <key>" (xml-escape (name k)) "</key><string>" (xml-escape v) "</string>\n")))
              "  </dict>\n"))
       (when resolved-stdout
         (str "  <key>StandardOutPath</key><string>" (xml-escape resolved-stdout) "</string>\n"))
       (when resolved-stderr
         (str "  <key>StandardErrorPath</key><string>" (xml-escape resolved-stderr) "</string>\n"))
       "</dict>\n</plist>\n"))

(defn validate-matched
  "Pre-flight guard: rejects elevated items (Q9), unsupported kinds, unresolved {{vars}},
   invalid modes, unsafe package names/job labels, out-of-home paths/symlink escapes, and collisions."
  ([matched home-dir expand-fn] (validate-matched matched home-dir expand-fn {}))
  ([matched home-dir expand-fn vars-map]
   (let [elevated   (filterv elevated? matched)
         bad-kinds  (filterv #(not (contains? supported-kinds (:type %))) matched)
         expanded   (mapv #(expand-resource-templates % vars-map) matched)
         missing-vs (vec (distinct (mapcat :missing expanded)))
         items      (mapv :res expanded)
         dirs       (mapv #(assoc % :resolved (expand-fn (:path %)) :mode-str (parse-mode (:mode %)))
                          (filter #(= :dir (:type %)) items))
         files      (mapv #(assoc % :resolved (expand-fn (:path %)) :mode-str (parse-mode (:mode %)))
                          (filter #(= :file (:type %)) items))
         lines      (mapv #(assoc % :resolved (expand-fn (:path %)) :position (or (:position %) :bottom))
                          (filter #(= :line (:type %)) items))
         bundles    (mapv #(assoc % :resolved (expand-fn (:dir %)))
                          (filter #(= :bun-bundle (:type %)) items))
         cmds       (filterv #(= :cmd (:type %)) items)
         pkgs       (filterv #(= :package (:type %)) items)
         raw-jobs   (filterv #(= :launch-agent (:type %)) items)
         bad-labels (filterv #(not (valid-job-label? (:label %))) raw-jobs)
         bad-progs  (filterv #(not (and (vector? (:program %))
                                        (seq (:program %))
                                        (every? (fn [a] (and (string? a) (not (str/blank? a)))) (:program %))))
                             raw-jobs)
         bad-scheds (filterv #(or (and (some? (:interval %))
                                       (not (and (integer? (:interval %)) (pos? (:interval %)))))
                                  (and (some? (:calendar %))
                                       (not (valid-calendar-spec? (:calendar %))))
                                  (and (nil? (:interval %))
                                       (nil? (:calendar %))
                                       (not (:keep-alive %))
                                       (not (:run-at-load %))))
                             raw-jobs)
         jobs       (mapv (fn [j]
                            (let [j2 (cond-> (assoc j :plist-path (expand-fn (str "~/Library/LaunchAgents/" (:label j) ".plist")))
                                       (:working-dir j) (assoc :resolved-working-dir (expand-fn (:working-dir j)))
                                       (:stdout j)      (assoc :resolved-stdout (expand-fn (:stdout j)))
                                       (:stderr j)      (assoc :resolved-stderr (expand-fn (:stderr j))))]
                              (assoc j2 :plist-content
                                     (when (and (valid-job-label? (:label j2))
                                                (vector? (:program j2))
                                                (seq (:program j2))
                                                (or (nil? (:calendar j2)) (valid-calendar-spec? (:calendar j2))))
                                       (render-launch-agent-plist j2)))))
                          raw-jobs)
         job-paths  (mapcat (fn [j]
                              (keep identity
                                    [{:path (:label j) :resolved (:plist-path j)}
                                     (when (:resolved-working-dir j) {:path (:working-dir j) :resolved (:resolved-working-dir j)})
                                     (when (:resolved-stdout j)      {:path (:stdout j) :resolved (:resolved-stdout j)})
                                     (when (:resolved-stderr j)      {:path (:stderr j) :resolved (:resolved-stderr j)})]))
                            jobs)
         bad-pkgs   (filterv #(not (valid-pkg-name? (:name %))) pkgs)
         bad-modes  (filterv #(= ::invalid (:mode-str %)) (concat dirs files))
         bad-lines  (filterv #(or (not (#{:top :bottom} (:position %)))
                                  (str/includes? (str (:line %)) "\n")
                                  (str/includes? (str (:line %)) "\r")) lines)
         bad-cmds   (filterv #(or (str/blank? (str (:check %))) (str/blank? (str (:apply %)))) cmds)
         out-home   (filterv #(not (within-home? home-dir (:resolved %)))
                             (concat dirs files lines bundles job-paths))
         dup-files  (->> files (map :resolved) frequencies (filter #(> (val %) 1)) (map key) sort vec)
         dup-dirs   (->> dirs (map :resolved) frequencies (filter #(> (val %) 1)) (map key) sort vec)
         dup-lines  (->> lines (map (juxt :resolved :line)) frequencies (filter #(> (val %) 1)) (map key) vec)
         dup-pkgs   (->> pkgs (map (juxt :pkg-kind :name)) frequencies (filter #(> (val %) 1)) (map key) sort vec)
         dup-jobs   (->> jobs (map :label) frequencies (filter #(> (val %) 1)) (map key) sort vec)
         line-coll  (vec (sort (set/intersection (set (map :resolved files)) (set (map :resolved lines)))))
         job-coll   (vec (sort (set/intersection (set (map :plist-path jobs))
                                                 (set (concat (map :resolved files) (map :resolved lines))))))]
     (cond
       (seq elevated)   {:ok? false :outcome :refused-elevation
                         :error (str "elevated privilege resource refused in unprivileged mode: "
                                     (str/join ", " (map #(or (:id %) (:label %) (:name %) (:service %) (:path %) "unnamed") elevated)))}
       (seq bad-kinds)  {:ok? false :outcome :refused-catalog
                         :error (str "unsupported resource kind: " (str/join ", " (map (comp name :type) bad-kinds)))}
       (seq missing-vs) {:ok? false :outcome :refused-vars
                         :error (str "unresolved template variable(s): " (str/join ", " (map name missing-vs))
                                     " (override in local vars.edn)")}
       (seq bad-labels) {:ok? false :outcome :refused-job-label
                         :error (str "unsafe background job label refused: " (str/join ", " (map (comp pr-str :label) bad-labels)))}
       (seq bad-progs)  {:ok? false :outcome :refused-catalog
                         :error "invalid launch-agent resource (requires non-empty :program vector of non-blank strings)"}
       (seq bad-scheds) {:ok? false :outcome :refused-catalog
                         :error "invalid launch-agent schedule (requires positive :interval, valid :calendar, :keep-alive, or :run-at-load)"}
       (seq bad-modes)  {:ok? false :outcome :refused-catalog
                         :error (str "invalid POSIX mode refused: " (str/join ", " (map (comp pr-str :mode) bad-modes)))}
       (seq bad-lines)  {:ok? false :outcome :refused-catalog
                         :error "invalid line resource (must be single-line with position :top or :bottom)"}
       (seq bad-cmds)   {:ok? false :outcome :refused-catalog
                         :error "invalid command resource (requires non-blank :check and :apply)"}
       (seq bad-pkgs)   {:ok? false :outcome :refused-pkg-name
                         :error (str "unsafe package identifier refused: " (str/join ", " (map (comp pr-str :name) bad-pkgs)))}
       (seq out-home)   {:ok? false :outcome :refused-path
                         :error (str "target path outside user home refused: "
                                     (str/join ", " (map #(or (:path %) (:dir %)) out-home)))}
       (seq dup-files)  {:ok? false :outcome :refused-duplicate
                         :error (str "duplicate canonical target path refused: " (str/join ", " dup-files))}
       (seq dup-dirs)   {:ok? false :outcome :refused-duplicate
                         :error (str "duplicate directory declaration refused: " (str/join ", " dup-dirs))}
       (seq line-coll)  {:ok? false :outcome :refused-duplicate
                         :error (str "line resource collides with managed file path: " (str/join ", " line-coll))}
       (seq job-coll)   {:ok? false :outcome :refused-duplicate
                         :error (str "launch-agent plist collides with managed file/line path: " (str/join ", " job-coll))}
       (seq dup-lines)  {:ok? false :outcome :refused-duplicate
                         :error (str "duplicate line declaration refused: " (str/join ", " (map pr-str dup-lines)))}
       (seq dup-pkgs)   {:ok? false :outcome :refused-duplicate
                         :error (str "duplicate package declaration refused: " (str/join ", " (map pr-str dup-pkgs)))}
       (seq dup-jobs)   {:ok? false :outcome :refused-duplicate
                         :error (str "duplicate launch-agent label refused: " (str/join ", " dup-jobs))}
       :else            {:ok? true :dirs dirs :files files :lines lines :bundles bundles :cmds cmds :packages pkgs :jobs jobs}))))

;; --- Pure Line Splicer, Control Decider & State Transitions ---

(defn apply-lines-to-text
  "Pure idempotent line splicer & orphan-line pruner (D3-3 / @item-03-005, @item-03-006)."
  [existing-text line-specs orphan-lines]
  (let [drop-set (set orphan-lines)
        initial  (if (or (nil? existing-text) (empty? existing-text))
                   []
                   (vec (remove drop-set (str/split-lines existing-text))))
        final    (reduce (fn [acc {:keys [line position]}]
                           (if (some #(= % line) acc)
                             acc
                             (if (= :top position)
                               (into [line] acc)
                               (conj acc line))))
                         initial
                         line-specs)]
    (if (seq final) (str (str/join "\n" final) "\n") "")))

(defn decide-gate [status {:keys [force? check?]}]
  (if (and (:suspended? status) (not force?) (not check?))
    {:action :skip-suspended}
    {:action :sync}))

(defn decide-after-sync
  [status {:keys [rev resources vars profile force? check? home-dir expand-fn now drift-interval-seconds]}]
  (let [prof    (keyword profile)
        matched (filter-profile resources prof)
        valid   (validate-matched matched home-dir expand-fn (or vars {}))]
    (if-not (:ok? valid)
      (assoc valid :action :refuse :rev rev)
      (let [{:keys [dirs files lines bundles cmds packages jobs]} valid
            target-inv      (set (map :resolved files))
            orphans         (vec (sort (set/difference (set (:inventory status)) target-inv)))
            target-line-inv (set (map (juxt :resolved :line) lines))
            orphan-lines    (vec (sort (set/difference (set (:line-inventory status)) target-line-inv)))
            target-job-inv  (set (map :label jobs))
            orphan-jobs     (vec (sort (set/difference (set (:job-inventory status)) target-job-inv)))
            brewfile        (render-brewfile packages)
            expired?        (drift-expired? (:last-reconcile status) now drift-interval-seconds)
            payload         {:rev rev :profile prof :dirs dirs :files files :lines lines
                             :bundles bundles :cmds cmds :packages packages :jobs jobs :brewfile brewfile
                             :target-inv target-inv :orphans orphans
                             :target-line-inv target-line-inv :orphan-lines orphan-lines
                             :target-job-inv target-job-inv :orphan-jobs orphan-jobs}]
        (cond
          check?
          (assoc payload :action :preview)

          (and (:ready? status)
               (= rev (:last-applied-rev status))
               (= prof (:last-applied-profile status))
               (not force?)
               (not expired?))
          {:action :no-op :rev rev :profile prof}

          :else
          (assoc payload :action :converge))))))

(defn plan-file-actions [files orphans existing-map]
  (let [base (reduce (fn [acc {:keys [resolved content id mode-str]}]
                       (let [cur (get existing-map resolved ::absent)]
                         (cond
                           (= cur ::absent) (update acc :creates conj {:path resolved :content (str content) :id id :mode-str mode-str})
                           (= cur content)  (update acc :unchanged conj {:path resolved :id id :mode-str mode-str})
                           :else            (update acc :updates conj {:path resolved :content (str content) :id id :mode-str mode-str}))))
                     {:creates [] :updates [] :unchanged []}
                     files)]
    (assoc base :prunes (filterv #(not= ::absent (get existing-map % ::absent)) orphans))))

(defn evolve [status {:keys [type rev profile inventory line-inventory job-inventory path now error]}]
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
                    :inventory (set inventory)
                    :line-inventory (set (or line-inventory (:line-inventory st)))
                    :job-inventory (set (or job-inventory (:job-inventory st)))
                    :last-reconcile now :error nil}
      :failed      (assoc st :ready? false :last-attempted-rev rev
                          :inventory (set (or inventory (:inventory st)))
                          :line-inventory (set (or line-inventory (:line-inventory st)))
                          :job-inventory (set (or job-inventory (:job-inventory st)))
                          :last-reconcile now :error error))))

(defn format-status [status]
  (let [{:keys [ready? suspended? last-applied-rev last-reconcile error inventory]} (normalize-status status)
        line (format "READY: %-5s | SUSPENDED: %-5s | REV: %-8s | MANAGED FILES: %d | LAST: %s"
                     (boolean ready?) (boolean suspended?) (or last-applied-rev "none")
                     (count inventory) (or last-reconcile "never"))]
    (if error (str line "\nERROR: " error) line)))

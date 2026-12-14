(ns bb-flux.core
  "KISS, pure portable Clojure core for bb-flux (Kairos-inspired drop-in unit architecture).
   Zero Babashka-specific imports: runs identically on Babashka (bb) and JVM Clojure (clj).
   Supports small templated :file dotfiles + numbered executable units in units/pull.d/ and units/push.d/."
  (:require [clojure.set :as set]
            [clojure.string :as str])
  (:import [java.time Instant]))

;; --- Minimal Declarative DSL (compiles to plain EDN data) ---

(defn file [path content & {:keys [id profiles mode requires-elevation sudo?]}]
  (cond-> {:type :file :path path :content (str content) :profiles (set (map keyword profiles))}
    id                            (assoc :id id)
    mode                          (assoc :mode mode)
    (or requires-elevation sudo?) (assoc :requires-elevation true)))

(defn hosts [host->profile]
  {::hosts (into {} (map (fn [[h p]] [(str h) (keyword p)]) host->profile))})

(defn vars [m]
  {::vars (into {} (map (fn [[k v]] [(keyword k) v]) m))})

(defn profile [p & resources]
  (let [ps (if (set? p) (set (map keyword p)) #{(keyword p)})]
    (mapv #(update % :profiles (fnil into #{}) ps) (flatten resources))))

(defn catalog [& entries]
  (let [flat  (flatten entries)
        hmaps (filter ::hosts flat)
        vmaps (filter ::vars flat)
        res   (vec (remove #(or (::hosts %) (::vars %)) flat))]
    (cond-> {:resources res}
      (seq hmaps) (assoc :hosts (apply merge (map ::hosts hmaps)))
      (seq vmaps) (assoc :vars (apply merge (map ::vars vmaps))))))

;; --- Constants, Identifiers & Safety Validators ---

(def default-fleet-name "bb-flux")
(def supported-kinds #{:file})
(def ^:private sudo-re
  #"(?i)(?:^|[^A-Za-z0-9_-])(?:sudo|doas|pkexec|su\s+-c)(?:$|[^A-Za-z0-9_-])|with\s+administrator\s+privileges")
(def ^:private template-re #"\{\{([A-Za-z0-9_.-]+)\}\}")

(defn valid-fleet-name?
  "Strict safe fleet identifier (rejects slashes, traversal, spaces)."
  [s]
  (boolean (and (string? s) (re-matches #"[A-Za-z0-9][A-Za-z0-9._-]*" s) (not (#{"." ".."} s)))))

(defn valid-unit-name?
  "Strict safe drop-in unit filename (rejects slashes, traversal, spaces, leading dashes)."
  [s]
  (boolean (and (string? s)
                (re-matches #"[A-Za-z0-9][A-Za-z0-9._-]*" s)
                (not (str/includes? s "..")))))

(defn valid-host-name?
  "Strict safe remote SSH host target (rejects leading dashes and shell metacharacters)."
  [s]
  (boolean (and (string? s) (re-matches #"[A-Za-z0-9][A-Za-z0-9._@:-]*" s))))

(defn valid-pkg-name?
  "Strict safe package identifier (rejects quotes, newlines, whitespace, leading dashes)."
  [s]
  (boolean (and (string? s) (re-matches #"[A-Za-z0-9@][A-Za-z0-9@._/+-]*" s))))

(defn op-ref?
  "True when v is a 1Password secret reference URI (op://Vault/Item/Field)."
  [v]
  (boolean (and (string? v) (str/starts-with? v "op://"))))

(defn valid-op-ref?
  "Strict safe 1Password op:// reference: requires op://Vault/Item/Field with safe identifier segments."
  [s]
  (boolean (and (string? s)
                (re-matches #"op://[A-Za-z0-9][A-Za-z0-9._ -]*/[A-Za-z0-9][A-Za-z0-9._ -]*(?:/[A-Za-z0-9][A-Za-z0-9._ -]*)+" s))))

(defn normalize-os
  "Normalize OS name to :darwin or :linux."
  [s]
  (let [v (str/lower-case (str/trim (str (or s ""))))]
    (cond
      (or (str/includes? v "mac") (str/includes? v "darwin")) :darwin
      (or (str/includes? v "linux") (str/includes? v "ubuntu")) :linux
      :else :linux)))

(defn sudo-op-key?
  "True for vars.edn keys holding elevation secrets (ignored during pull, used only by push)."
  [k]
  (let [n (name k)]
    (or (= n "sudo-op-ref") (str/ends-with? n "-sudo-op"))))

(defn- strip-shell-comments [text]
  (->> (str/split-lines (str (or text "")))
       (remove #(re-find #"^\s*#" %))
       (str/join "\n")))

(defn elevated?
  "True when a :file resource or drop-in unit requests or invokes administrative elevation (Q9)."
  [item]
  (boolean (or (:requires-elevation item)
               (:sudo? item)
               (and (string? (:content item))
                    (:unit? item)
                    (re-find sudo-re (strip-shell-comments (:content item)))))))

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

;; --- Variables & Template Expansion ---

(defn merge-vars
  "Overlay untracked local variable overrides over catalog defaults."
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

(defn var-key->env-name
  "Convert keyword :mini-host -> \"BB_FLUX_VAR_MINI_HOST\"."
  [k]
  (str "BB_FLUX_VAR_"
       (-> (name k)
           (str/upper-case)
           (str/replace #"[^A-Z0-9]+" "_"))))

(defn vars->env
  "Export safe non-elevation resolved vars into BB_FLUX_VAR_* env map (excludes *-sudo-op keys)."
  [vars-map]
  (reduce-kv (fn [acc k v]
               (if (or (sudo-op-key? k) (placeholder-value? v))
                 acc
                 (assoc acc (var-key->env-name k) (str v))))
             {}
             (or vars-map {})))

;; --- Kairos-Inspired Drop-In Unit Parsing, Filtering & Batching ---

(defn parse-unit-header
  "Parse `# bb-flux-<key>: <val>` metadata headers from the top of a drop-in unit script."
  [unit-name script-text & {:keys [path kind]}]
  (let [lines  (take 30 (str/split-lines (str (or script-text ""))))
        hdrs   (reduce (fn [m line]
                         (if-let [[_ k v] (re-matches #"^\s*#\s*bb-flux-([a-z0-9-]+)\s*:\s*(.+?)\s*$" line)]
                           (assoc m (keyword k) v)
                           m))
                       {}
                       lines)
        split-kw (fn [s] (when (and s (not (str/blank? s)))
                           (mapv #(keyword (str/lower-case %)) (str/split (str/trim s) #"\s+"))))]
    (cond-> {:unit?       true
             :name        (str unit-name)
             :kind        (or kind :pull)
             :description (or (:description hdrs) (str unit-name))
             :host        (or (:host hdrs) "local")
             :sudo?       (= "true" (str/lower-case (str (or (:sudo hdrs) "false"))))
             :content     (str (or script-text ""))}
      path                (assoc :path (str path))
      (:profiles hdrs)    (assoc :profiles (set (split-kw (:profiles hdrs))))
      (:os hdrs)          (assoc :os (set (split-kw (:os hdrs))))
      (:vars hdrs)        (assoc :vars (split-kw (:vars hdrs))))))

(defn filter-units
  "Select drop-in units by profile/os (or by explicit target-host across profiles for `bb push --host`)."
  [units {:keys [profile os target-host vars]}]
  (let [prof (when profile (keyword profile))
        os-k (when os (normalize-os os))]
    (filterv
      (fn [u]
        (if target-host
          (let [rendered-host (if (and vars (string? (:host u)))
                                (:text (render-template (:host u) vars))
                                (:host u))]
            (or (= (str (:host u)) (str target-host))
                (= (str rendered-host) (str target-host))))
          (and (or (nil? prof) (nil? (:profiles u)) (contains? (:profiles u) prof))
               (or (nil? os-k) (nil? (:os u)) (contains? (:os u) os-k)))))
      units)))

(defn shell-single-quote [s]
  (str "'" (str/replace (str s) "'" "'\"'\"'") "'"))

(defn build-batch-push-script
  "Combine pending push.d units for one host into a single `set -e` shell script with ONE upfront
   `sudo -v` (interactive) or `sudo -S -p '' -v` (stdin-only 1Password).
   For local hosts executes unit paths directly; for remote hosts bundles unit scripts via unique heredocs."
  ([units] (build-batch-push-script units {}))
  ([units {:keys [remote? stdin-sudo? env-map token]}]
   (when (seq units)
     (let [needs-sudo? (some elevated? units)
           sudo-line   (if stdin-sudo? "sudo -S -p '' -v" "sudo -v")
           tok         (or token "BBFLUX")
           env-lines   (for [[k v] (sort-by key (or env-map {}))]
                         (str "export " k "=" (shell-single-quote v)))
           stdin-redir (if stdin-sudo? " </dev/null" "")
           body        (if remote?
                         (into ["_bb_dir=\"$(mktemp -d \"${TMPDIR:-/tmp}/bb-flux-push.XXXXXX\")\""
                                "trap 'rm -rf \"$_bb_dir\"' EXIT"]
                               (mapcat
                                 (fn [idx u]
                                   (let [delim (str "__BB_FLUX_UNIT_" idx "_" tok "__")
                                         fname (str "$_bb_dir/" (:name u))
                                         text  (str/replace (str (:content u)) #"\r\n" "\n")
                                         text  (if (str/ends-with? text "\n") text (str text "\n"))]
                                     [(str "cat <<'" delim "' > \"" fname "\"\n" text delim)
                                      (str "chmod 700 \"" fname "\"")
                                      (str "\"" fname "\" apply" stdin-redir)]))
                                 (range)
                                 units))
                         (mapv (fn [u]
                                 (str (shell-single-quote (:path u)) " apply" stdin-redir))
                               units))
           parts       (cond-> ["set -e"]
                         needs-sudo?   (conj sudo-line)
                         (seq env-lines) (into env-lines)
                         true          (into body))]
       (str/join "\n" parts)))))

;; --- Status, Canonical Paths, Profile Resolution & Drift ---

(defn default-status []
  {:ready? false :suspended? false :last-applied-rev nil :last-attempted-rev nil
   :last-applied-profile nil :inventory #{} :unit-inventory #{}
   :last-reconcile nil :error nil})

(defn normalize-status [m]
  (-> (merge (default-status) (or m {}))
      (update :inventory #(set (or % #{})))
      (update :unit-inventory #(set (or % #{})))))

(defn canonical-paths
  "Derive all per-machine operational surfaces (macOS + Ubuntu/Linux) from one canonical fleet identifier."
  [fleet-name home-dir]
  (let [fleet (or fleet-name default-fleet-name)
        _     (when-not (valid-fleet-name? fleet)
                (throw (ex-info (str "invalid fleet identifier: " (pr-str fleet)) {:fleet-name fleet})))
        home  (str/replace (str home-dir) #"/+$" "")
        sdir  (str home "/.local/state/" fleet)
        lbl   (str "com.local." fleet)
        sydir (str home "/.config/systemd/user")]
    {:fleet-name      fleet
     :working-copy    (str home "/" fleet)
     :deploy-key      (str home "/.ssh/" fleet "-deploy")
     :state-dir       sdir
     :status-file     (str sdir "/status.edn")
     :lock-file       (str sdir "/reconcile.lock")
     :profile-file    (str sdir "/profile")
     :vars-file       (str sdir "/vars.edn")
     :scheduler-label lbl
     :scheduler-plist (str home "/Library/LaunchAgents/" lbl ".plist")
     :systemd-service (str sydir "/" fleet ".service")
     :systemd-timer   (str sydir "/" fleet ".timer")}))

(defn resolve-profile
  "4-step precedence: explicit > local file > catalog hosts > default (:workstation)."
  [{:keys [explicit local-profile hostname hosts default-profile]}]
  (let [clean #(when (some? %) (let [s (str/trim (name %))] (when (seq s) (keyword s))))]
    (or (clean explicit)
        (clean local-profile)
        (when (and hostname (map? hosts))
          (some-> (or (get hosts hostname) (get hosts (keyword hostname))) clean))
        (clean default-profile)
        :workstation)))

(defn drift-expired?
  "True when positive drift-interval-seconds has elapsed since last-reconcile."
  [last-reconcile now-iso drift-interval-seconds]
  (boolean
    (when (and (number? drift-interval-seconds) (pos? drift-interval-seconds) last-reconcile now-iso)
      (let [elapsed (- (.getEpochSecond (Instant/parse (str now-iso)))
                       (.getEpochSecond (Instant/parse (str last-reconcile))))]
        (>= elapsed drift-interval-seconds)))))

;; --- Cross-Platform Scheduler Renderers (macOS LaunchAgent + Ubuntu systemd --user) ---

(defn render-launchd-plist
  "Render deterministic per-user macOS LaunchAgent plist (zero root / Q9)."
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

(defn render-systemd-service
  "Render deterministic unprivileged systemd --user oneshot service unit for Ubuntu/Linux (zero root / Q9)."
  [{:keys [fleet-name working-copy state-dir bb-bin]}]
  (let [bb (or bb-bin "%h/.local/bin/bb")]
    (str "[Unit]\n"
         "Description=bb-flux unprivileged declarative reconciler (" fleet-name ")\n"
         "After=network-online.target\n\n"
         "[Service]\n"
         "Type=oneshot\n"
         "WorkingDirectory=" working-copy "\n"
         "ExecStart=" bb " --config " working-copy "/impl/bb.edn reconcile\n"
         "StandardOutput=append:" state-dir "/reconcile.log\n"
         "StandardError=append:" state-dir "/reconcile.err.log\n")))

(defn render-systemd-timer
  "Render deterministic unprivileged systemd --user timer unit for Ubuntu/Linux (zero root / Q9)."
  [{:keys [fleet-name interval-seconds]}]
  (let [sec (or interval-seconds 900)]
    (str "[Unit]\n"
         "Description=Periodic timer for bb-flux (" fleet-name ")\n\n"
         "[Timer]\n"
         "OnBootSec=2min\n"
         "OnUnitActiveSec=" sec "s\n"
         "Persistent=true\n\n"
         "[Install]\n"
         "WantedBy=timers.target\n")))

;; --- Pre-flight Validation (Files + Pull Units) ---

(defn within-home? [home-dir p]
  (let [h (str/replace (str home-dir) #"/+$" "")]
    (str/starts-with? (str p) (str h "/"))))

(defn filter-profile [resources active-profile]
  (let [prof (keyword active-profile)]
    (filterv #(contains? (set (map keyword (:profiles %))) prof) resources)))

(defn- expand-file-templates [r vars-map]
  (let [tp (render-template (str (:path r)) vars-map)
        tc (render-template (str (:content r)) vars-map)
        missing (vec (distinct (concat (:missing tp) (:missing tc))))]
    {:res (assoc r :path (:text tp) :content (:text tc)) :missing missing}))

(defn validate-pull-units
  "Pre-flight guard for units/pull.d/: refuses unsafe names, any elevation (Q9), and missing declared vars."
  [units vars-map]
  (let [bad-names (filterv #(not (valid-unit-name? (:name %))) units)
        elevated  (filterv elevated? units)
        missing-v (->> units
                       (mapcat :vars)
                       (filter #(placeholder-value? (get vars-map %)))
                       distinct
                       vec)]
    (cond
      (seq bad-names) {:ok? false :outcome :refused-unit
                       :error (str "unsafe unit name refused: " (str/join ", " (map (comp pr-str :name) bad-names)))}
      (seq elevated)  {:ok? false :outcome :refused-elevation
                       :error (str "elevated privilege pull unit refused in unprivileged mode: "
                                   (str/join ", " (map :name elevated)))}
      (seq missing-v) {:ok? false :outcome :refused-vars
                       :error (str "unresolved template variable(s): " (str/join ", " (map name missing-v))
                                   " (override in local vars.edn)")}
      :else           {:ok? true :units (vec units)})))

(defn validate-matched
  "Pre-flight guard for matched :file resources and pull.d units:
   rejects elevated items (Q9), unsupported kinds, unresolved {{vars}}, invalid modes,
   out-of-home paths/symlink escapes, and duplicate paths."
  ([matched home-dir expand-fn] (validate-matched matched home-dir expand-fn {} []))
  ([matched home-dir expand-fn vars-map] (validate-matched matched home-dir expand-fn vars-map []))
  ([matched home-dir expand-fn vars-map pull-units]
   (let [elevated   (filterv elevated? matched)
         bad-kinds  (filterv #(not (contains? supported-kinds (:type %))) matched)
         expanded   (mapv #(expand-file-templates % vars-map) matched)
         missing-vs (vec (distinct (mapcat :missing expanded)))
         files      (mapv #(assoc (:res %)
                                  :resolved (expand-fn (:path (:res %)))
                                  :mode-str (parse-mode (:mode (:res %))))
                          expanded)
         bad-modes  (filterv #(= ::invalid (:mode-str %)) files)
         out-home   (filterv #(not (within-home? home-dir (:resolved %))) files)
         dup-files  (->> files (map :resolved) frequencies (filter #(> (val %) 1)) (map key) sort vec)
         u-valid    (validate-pull-units (or pull-units []) vars-map)]
     (cond
       (seq elevated)   {:ok? false :outcome :refused-elevation
                         :error (str "elevated privilege resource refused in unprivileged mode: "
                                     (str/join ", " (map #(or (:id %) (:path %) "unnamed") elevated)))}
       (seq bad-kinds)  {:ok? false :outcome :refused-catalog
                         :error (str "unsupported resource kind: " (str/join ", " (map (comp name :type) bad-kinds)))}
       (seq missing-vs) {:ok? false :outcome :refused-vars
                         :error (str "unresolved template variable(s): " (str/join ", " (map name missing-vs))
                                     " (override in local vars.edn)")}
       (seq bad-modes)  {:ok? false :outcome :refused-catalog
                         :error (str "invalid POSIX mode refused: " (str/join ", " (map (comp pr-str :mode) bad-modes)))}
       (seq out-home)   {:ok? false :outcome :refused-path
                         :error (str "target path outside user home refused: "
                                     (str/join ", " (map :path out-home)))}
       (seq dup-files)  {:ok? false :outcome :refused-duplicate
                         :error (str "duplicate canonical target path refused: " (str/join ", " dup-files))}
       (not (:ok? u-valid)) u-valid
       :else            {:ok? true :files files :units (:units u-valid)}))))

;; --- Control Decider & State Transitions ---

(defn decide-gate [status {:keys [force? check?]}]
  (if (and (:suspended? status) (not force?) (not check?))
    {:action :skip-suspended}
    {:action :sync}))

(defn decide-after-sync
  [status {:keys [rev resources pull-units vars profile os force? check? home-dir expand-fn now drift-interval-seconds]}]
  (let [prof         (keyword profile)
        matched      (filter-profile (or resources []) prof)
        matched-u    (filter-units (or pull-units []) {:profile prof :os os})
        valid        (validate-matched matched home-dir expand-fn (or vars {}) matched-u)]
    (if-not (:ok? valid)
      (assoc valid :action :refuse :rev rev)
      (let [{:keys [files units]} valid
            target-inv      (set (map :resolved files))
            orphans         (vec (sort (set/difference (set (:inventory status)) target-inv)))
            target-unit-inv (set (map :name units))
            orphan-units    (vec (sort (set/difference (set (:unit-inventory status)) target-unit-inv)))
            expired?        (drift-expired? (:last-reconcile status) now drift-interval-seconds)
            payload         {:rev rev :profile prof :files files :units units
                             :target-inv target-inv :orphans orphans
                             :target-unit-inv target-unit-inv :orphan-units orphan-units}]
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

(defn evolve [status {:keys [type rev profile inventory unit-inventory path now error]}]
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
                    :unit-inventory (set (or unit-inventory (:unit-inventory st)))
                    :last-reconcile now :error nil}
      :failed      (assoc st :ready? false :last-attempted-rev rev
                          :inventory (set (or inventory (:inventory st)))
                          :unit-inventory (set (or unit-inventory (:unit-inventory st)))
                          :last-reconcile now :error error))))

(defn format-status [status]
  (let [{:keys [ready? suspended? last-applied-rev last-reconcile error inventory unit-inventory]} (normalize-status status)
        line (format "READY: %-5s | SUSPENDED: %-5s | REV: %-8s | MANAGED FILES: %d | UNITS: %d | LAST: %s"
                     (boolean ready?) (boolean suspended?) (or last-applied-rev "none")
                     (count inventory) (count unit-inventory) (or last-reconcile "never"))]
    (if error (str line "\nERROR: " error) line)))

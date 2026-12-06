# Initial Reconciler & Naming Notes (2026-12-06)

- **Date:** 2026-12-06
- **Participant:** Product Owner
- **Capture method:** Verbatim notes pasted at the start of the `bb-flux` discovery session
- **Status:** Immutable raw source evidence (never edit verbatim text below; cite from `docs/wiki/`)

---

## Excerpt 1 — Repository & Operational Naming

```text
 * Plain & descriptive: mac-gitops, mac-fleet, mac-state, workstation-ops
 * Flux / Clojure flavored: mac-flux, bb-flux, converge, edn-fleet
 * Short & minimal: fleet, machines, dotfiles (if you want it to also hold all your shell/editor configs long-term)
mac-fleet or mac-gitops tends to age best if you later add a third machine or Linux box, since it stays obvious what the repo does without tying the name to a specific tool. Whatever you pick, match it across the local clone path (~/<repo>), the deploy key (~/.ssh/<repo>-deploy), and the launchd label (com.local.<repo>).
```

---

## Excerpt 2 — Flux-Style Reconciliation Primitives & Daily Workflow

````markdown
To make your Babashka reconciler behave like Flux CD, add four primitives: a status/inventory file (status.edn), revision tracking, file pruning, and suspend/resume.
| Flux CD Concept | Babashka Equivalent | What It Gives You |
|---|---|---|
| GitRepository revision | git rev-parse HEAD vs. :last-applied-rev | Skips work when main hasn't moved (unless --force or drift interval hits) |
| Kustomization status | ~/.local/state/mac-setup/status.edn | Persists :ready?, :last-applied-rev, :last-attempted-rev, and errors |
| prune: true (Inventory) | :inventory set of managed :file paths | Removes orphaned drop-in files when you delete them from state.edn |
| flux suspend / resume | :suspended? flag in status.edn | Pauses background launchd runs while you debug, without touching launchctl |
| flux get all | bb status | One-line summary of revision, readiness, and suspended state |
1. Add Flux-Style State, Pruning, and Reconcile Loop (converge.clj)
Add these functions to the bottom of converge.clj (replacing the previous reconcile!):
(def state-dir   (fs/expand-home "~/.local/state/mac-setup"))
(def status-file (fs/path state-dir "status.edn"))

(defn read-status []
  (if (fs/exists? status-file)
    (edn/read-string (slurp (str status-file)))
    {:ready? false :suspended? false :inventory #{}}))

(defn write-status! [m]
  (fs/create-dirs state-dir)
  (spit (str status-file) (pr-str m)))

(defn git-rev []
  (str/trim (:out (sh-out :local "git rev-parse --short HEAD"))))

(defn prune-files! [old-inv new-inv check?]
  (let [orphans (remove new-inv old-inv)]
    (doseq [p orphans]
      (when (fs/exists? p)
        (when-not check? (fs/delete p))
        (println (format "[%-9s] %-12s %s" "PRUNED" "file" p))))
    (count orphans)))

(defn suspend! [flag?]
  (let [st (assoc (read-status) :suspended? flag?)]
    (write-status! st)
    (println (if flag? "Reconciliation SUSPENDED." "Reconciliation RESUMED."))))

(defn print-status! []
  (let [{:keys [ready? suspended? last-applied-rev last-reconcile error inventory]} (read-status)]
    (println (format "READY: %-5s | SUSPENDED: %-5s | REV: %-8s | MANAGED FILES: %d | LAST: %s"
                     (boolean ready?) (boolean suspended?)
                     (or last-applied-rev "none") (count inventory) (or last-reconcile "never")))
    (when error (println "ERROR:" error))))

(defn reconcile! [& args]
  (let [force? (boolean (some #{"--force"} args))
        st     (read-status)]
    (when (and (:suspended? st) (not force?))
      (println "[SUSPENDED] Skipping reconcile (run `bb resume` or `bb reconcile --force`).")
      (System/exit 0))
    (let [pull (sh-out :local "git fetch origin main && git pull --ff-only origin main")]
      (when-not (zero? (:exit pull))
        (let [err (str/trim (:err pull))]
          (write-status! (assoc st :ready? false :error err :last-reconcile (str (java.time.Instant/now))))
          (println "[ERROR    ] git pull failed:" err)
          (System/exit 1))))
    (let [rev       (git-rev)
          profile   (detect-profile)
          {:keys [resources]} (edn/read-string (slurp "state.edn"))
          items     (filter #(contains? (:profiles %) profile) resources)
          new-inv   (->> items
                         (filter #(= :file (:type %)))
                         (map #(str (fs/expand-home (:path %))))
                         set)]
      (if (and (= rev (:last-applied-rev st)) (:ready? st) (not force?))
        (println (format "[NO-OP    ] Already at revision %s" rev))
        (try
          (run! "--unattended")
          (prune-files! (:inventory st) new-inv false)
          (write-status! {:ready?            true
                          :suspended?        (:suspended? st)
                          :last-applied-rev  rev
                          :last-attempted-rev rev
                          :inventory         new-inv
                          :last-reconcile    (str (java.time.Instant/now))
                          :error             nil})
          (catch Exception e
            (write-status! (assoc st
                                  :ready? false
                                  :last-attempted-rev rev
                                  :last-reconcile (str (java.time.Instant/now))
                                  :error (.getMessage e)))
            (println "[ERROR    ]" (.getMessage e))
            (System/exit 1)))))))

2. Add Flux-Style CLI Tasks (bb.edn)
  :reconcile {:doc "Pull main and reconcile if revision changed (pass --force to ignore cache)"
              :task (do (require 'converge) (apply converge/reconcile! *command-line-args*))}

  :status    {:doc "Show Flux-style reconciliation status (like `flux get all`)"
              :task (do (require 'converge) (converge/print-status!))}

  :suspend   {:doc "Pause background launchd reconciliation"
              :task (do (require 'converge) (converge/suspend! true))}

  :resume    {:doc "Resume background launchd reconciliation"
              :task (do (require 'converge) (converge/suspend! false))}

3. Daily Workflow
 * Check state: bb status (or ssh mini 'cd ~/mac-setup && /opt/homebrew/bin/bb status')
 * Force drift check without a new commit: bb reconcile --force
 * Pause while experimenting locally: bb suspend → make manual tweaks → bb resume && bb reconcile --force
 * Prune a config: Delete a :file map from state.edn, commit, and push—the next reconcile automatically removes the orphaned file from disk and logs [PRUNED   ].
````

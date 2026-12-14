(ns bb-flux.evidence-runner
  "Live acceptance test & real-catalog evidence recorder (zero external deps).
   Captures per-deftest :items metadata, pass/fail/error assertion counts, and real state.edn +
   units/{pull.d,push.d} checks into evidence/test-results.json for end-to-end traceability."
  (:require [babashka.fs :as fs]
            [babashka.process :as proc]
            [bb-flux.core :as core]
            [bb-flux.shell :as shell]
            [cheshire.core :as json]
            [clojure.edn :as edn]
            [clojure.string :as str]
            [clojure.test :as t]
            [bb-flux.reconciliation-core-test]
            [bb-flux.bootstrap-fleet-test]
            [bb-flux.convergers-and-manual-push-test]
            [bb-flux.world-harness-test]
            [bb-flux.scheduled-user-jobs-test]
            [bb-flux.ubuntu-units-test]
            [bb-flux.adversarial-probes-test])
  (:import [java.time Instant]))

(def test-namespaces
  ['bb-flux.reconciliation-core-test
   'bb-flux.bootstrap-fleet-test
   'bb-flux.convergers-and-manual-push-test
   'bb-flux.world-harness-test
   'bb-flux.scheduled-user-jobs-test
   'bb-flux.ubuntu-units-test
   'bb-flux.adversarial-probes-test])

(defn- git-info [repo-root]
  (let [run #(let [r @(proc/process % {:dir (str repo-root) :out :string :err :string})]
               (when (zero? (:exit r)) (str/trim (:out r))))]
    {:sha       (or (run ["git" "rev-parse" "HEAD"]) "unknown")
     :short-sha (or (run ["git" "rev-parse" "--short" "HEAD"]) "unknown")
     :dirty?    (boolean (seq (run ["git" "status" "--porcelain"])))}))

(defn- verify-real-catalog [repo-root]
  (let [state-path (str (fs/path repo-root "state.edn"))
        vars-ex    (str (fs/path repo-root "vars.example.edn"))
        tmp-home   (str (fs/create-temp-dir {:prefix "bb-flux-ev-"}))]
    (try
      (let [cat        (edn/read-string (slurp state-path))
            pull-units (shell/discover-units repo-root :pull)
            push-units (shell/discover-units repo-root :push)
            no-vars    (core/decide-after-sync (core/default-status)
                                               {:rev "head" :resources (:resources cat)
                                                :pull-units pull-units :vars (:vars cat)
                                                :profile :workstation :os :darwin :home-dir tmp-home
                                                :expand-fn #(shell/expand-path tmp-home %)})
            paths      (core/canonical-paths "bb-flux" tmp-home)
            _          (shell/atomic-spit! (:vars-file paths) (slurp vars-ex))
            ws-prev    (shell/reconcile! {:home-dir tmp-home :repo-dir (str repo-root)
                                          :profile :workstation :os :darwin :check? true
                                          :sync-fn (fn [_] {:ok? true :rev "head" :catalog cat})})
            cp-prev    (shell/reconcile! {:home-dir tmp-home :repo-dir (str repo-root)
                                          :profile :compact :os :darwin :check? true
                                          :sync-fn (fn [_] {:ok? true :rev "head" :catalog cat})})
            cp-man     (shell/manual! {:home-dir tmp-home :repo-dir (str repo-root)
                                       :profile :compact :os :darwin :catalog cat})
            ub-man     (shell/manual! {:home-dir tmp-home :repo-dir (str repo-root)
                                       :profile :ubuntu-t480 :os :linux :catalog cat})
            push-dry   (shell/push! {:home-dir tmp-home :repo-dir (str repo-root)
                                     :catalog cat :target-host "mini" :dry-run? true})]
        {:ok? (and (= :refused-vars (:outcome no-vars))
                   (zero? (:exit ws-prev))
                   (zero? (:exit cp-prev))
                   (zero? (:exit cp-man))
                   (= 2 (count (:items cp-man)))
                   (zero? (:exit ub-man))
                   (= 2 (count (:items ub-man)))
                   (zero? (:exit push-dry))
                   (= :preview (:outcome push-dry))
                   (= 2 (count (:steps push-dry))))
         :placeholder-refused?     (= :refused-vars (:outcome no-vars))
         :workstation-preview-exit (:exit ws-prev)
         :compact-preview-exit     (:exit cp-prev)
         :compact-manual-count     (count (:items cp-man))
         :ubuntu-t480-manual-count (count (:items ub-man))
         :mini-push-dry-run-count  (count (:steps push-dry))
         :total-resources          (+ (count (:resources cat)) (count pull-units))
         :total-file-resources     (count (:resources cat))
         :total-pull-units         (count pull-units)
         :total-manual-steps       (count push-units)})
      (finally (fs/delete-tree tmp-home)))))

(defn run-and-record!
  ([] (run-and-record! (str (fs/canonicalize (fs/path (fs/cwd) "..")))))
  ([repo-root]
   (let [records   (atom [])
         current   (atom nil)
         orig-rep  t/report
         out-file  (str (fs/path repo-root "evidence" "test-results.json"))
         summary   (with-redefs
                     [t/report
                      (fn [m]
                        (case (:type m)
                          :begin-test-var
                          (let [v  (:var m)
                                mt (meta v)]
                            (reset! current (cond-> {:ns         (str (ns-name (:ns mt)))
                                                     :test       (str (:name mt))
                                                     :items      (vec (or (:items mt) []))
                                                     :pass       0
                                                     :fail       0
                                                     :error      0
                                                     :start-ms   (System/currentTimeMillis)
                                                     :started-ns (System/nanoTime)}
                                              (:probe mt) (assoc :probe (:probe mt)
                                                                 :probe-title (:probe-title mt)))))

                          :pass
                          (when @current (swap! current update :pass inc))

                          :fail
                          (when @current (swap! current update :fail inc))

                          :error
                          (when @current (swap! current update :error inc))

                          :end-test-var
                          (when-let [c @current]
                            (let [ms (/ (- (System/nanoTime) (:started-ns c)) 1e6)]
                              (swap! records conj
                                     (-> c
                                         (dissoc :started-ns)
                                         (assoc :stop-ms (System/currentTimeMillis)
                                                :duration-ms (Double/parseDouble (format "%.2f" ms))
                                                :verdict (if (and (pos? (:pass c))
                                                                  (zero? (:fail c))
                                                                  (zero? (:error c)))
                                                           "pass"
                                                           "fail")))))
                            (reset! current nil))

                          nil)
                        (orig-rep m))]
                     (apply t/run-tests test-namespaces))
         cat-check (verify-real-catalog repo-root)
         payload   {:schema-version "bb-flux-evidence/1.0"
                    :generated-at   (str (Instant/now))
                    :runtime        {:tool "babashka" :version (or (System/getProperty "babashka.version") "unknown")}
                    :git            (git-info repo-root)
                    :summary        {:tests      (count @records)
                                     :pass       (:pass summary)
                                     :fail       (:fail summary)
                                     :error      (:error summary)
                                     :all-passed (and (zero? (:fail summary))
                                                      (zero? (:error summary))
                                                      (:ok? cat-check))}
                    :catalog-check  cat-check
                    :tests          (vec (sort-by (juxt :ns :test) @records))}]
     (fs/create-dirs (fs/parent out-file))
     (spit out-file (str (json/generate-string payload {:pretty true}) "\n"))
     (println (str "Recorded test evidence -> " out-file))
     (when-not (get-in payload [:summary :all-passed])
       (System/exit 1)))))

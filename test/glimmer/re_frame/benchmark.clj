(ns glimmer.re-frame.benchmark
  (:require [glimmer.backend :as b]
            [glimmer.core :as ui]
            [glimmer.mock-backend :as mock]
            [glimmer.re-frame :as rf]
            [glimmer.re-frame.db :as db]
            [glimmer.re-frame.events :as events]
            [glimmer.re-frame.subs :as subs]))

(def baseline-handlers @events/kind->id->handler)

(defn reset-state! []
  (subs/clear-subscription-cache!)
  (events/purge-event-queue)
  (reset! events/scheduled? false)
  (reset! events/kind->id->handler baseline-handlers)
  (reset! db/app-db {})
  (mock/install!)
  (reset! b/loop-running? false)
  nil)

(defn run-next-task! [tasks]
  (let [[old _] (swap-vals! tasks #(vec (rest %)))]
    (if-let [task (first old)]
      (task)
      (throw (ex-info "no scheduled task" {})))))

(defn run-all-tasks! [tasks]
  (loop [n 0]
    (if (seq @tasks)
      (do
        (when (> n 20000)
          (throw (ex-info "scheduled tasks did not settle" {})))
        (run-next-task! tasks)
        (recur (inc n)))
      n)))

(defn benchmark! [label operations workload]
  (let [started (System/nanoTime)
        details (workload)
        elapsed-ms (/ (- (System/nanoTime) started) 1000000.0)
        result {:benchmark label
                :elapsed-ms elapsed-ms
                :operations operations
                :ops-per-ms (/ operations (max elapsed-ms 0.000001))
                :details details}]
    (prn result)
    result))

(defn event-db-sync []
  (reset-state!)
  (rf/reg-event-db ::inc (fn [db _] (update db :n (fnil inc 0))))
  (benchmark!
   :event-db/sync-10000 10000
   #(dotimes [_ 10000]
      (rf/dispatch-sync [::inc])))
  (assert (= 10000 (:n @db/app-db)) "synchronous event count"))

(defn event-db-queued []
  (reset-state!)
  (let [tasks (atom [])]
    (b/register! (assoc mock/backend :schedule #(swap! tasks conj %)))
    (rf/reg-event-db ::inc (fn [db _] (update db :n (fnil inc 0))))
    (benchmark!
     :event-db/queued-10000 10000
     (fn []
       (dotimes [_ 10000]
         (rf/dispatch [::inc]))
       (run-all-tasks! tasks)))
    (assert (= 10000 (:n @db/app-db)) "queued event count")
    (assert (empty? @events/event-queue) "queued events drained")))

(defn event-fx-cascade []
  (reset-state!)
  (let [tasks (atom [])]
    (b/register! (assoc mock/backend :schedule #(swap! tasks conj %)))
    (rf/reg-event-db ::child (fn [db _] (update db :n (fnil inc 0))))
    (rf/reg-event-fx ::parent (fn [_ _] {:dispatch [::child]}))
    (benchmark!
     :event-fx/cascade-1000 2000
     (fn []
       (dotimes [_ 1000]
         (rf/dispatch-sync [::parent]))
       (run-all-tasks! tasks)))
    (assert (= 1000 (:n @db/app-db)) "cascade child count")))

(defn shared-query-components []
  (reset-state!)
  (reset! db/app-db {:count 0})
  (let [query-runs (atom 0)
        renders (atom 0)
        win (mock/widget :window {})]
    (rf/reg-event-db ::inc (fn [db _] (update db :count inc)))
    (rf/reg-sub :count
                (fn [db _]
                  (swap! query-runs inc)
                  (:count db)))
    (let [components (mapv (fn [_]
                             (fn []
                               (swap! renders inc)
                               [:label {:label (str @(rf/subscribe [:count]))}]))
                           (range 50))
          root (ui/mount win :window (into [:vbox] (mapv vector components)))]
      (benchmark!
       :subs/shared-50x100 100
       (fn []
         (dotimes [_ 100]
           (rf/dispatch-sync [::inc]))))
      (assert (= 100 (:count @db/app-db)) "shared query db value")
      (assert (= 101 @query-runs) "shared query computes once per change")
      (assert (= 5050 @renders) "each component renders initially and per change")
      (ui/unmount! root win :window)
      (assert (empty? @subs/query->reaction) "shared query disposed after unmount"))))

(defn single-query-component []
  (reset-state!)
  (reset! db/app-db {:count 0})
  (let [query-runs (atom 0)
        renders (atom 0)
        win (mock/widget :window {})]
    (rf/reg-event-db ::inc (fn [db _] (update db :count inc)))
    (rf/reg-sub :count
                (fn [db _]
                  (swap! query-runs inc)
                  (:count db)))
    (let [component (fn []
                      (swap! renders inc)
                      [:label {:label (str @(rf/subscribe [:count]))}])
          root (ui/mount win :window [component])
          query (rf/subscribe [:count])]
      (benchmark!
       :subs/single-1x100 100
       (fn []
         (dotimes [_ 100]
           (rf/dispatch-sync [::inc]))))
      (assert (= 101 @query-runs) "single query computes once per change")
      (assert (= 101 @renders) "single component renders initially and per change")
      (assert (identical? query (rf/subscribe [:count]))
              "single component keeps the same query across renders")
      (ui/unmount! root win :window)
      (assert (empty? @subs/query->reaction) "single query disposed after unmount"))))

(defn subscription-chain []
  (reset-state!)
  (reset! db/app-db {:n 0})
  (let [runs (atom {})]
    (rf/reg-event-db ::inc (fn [db _] (update db :n inc)))
    (rf/reg-sub :level-0
                (fn [db _]
                  (swap! runs update :level-0 (fnil inc 0))
                  (:n db)))
    (doseq [n (range 1 4)]
      (let [level (keyword (str "level-" n))
            previous (keyword (str "level-" (dec n)))]
        (rf/reg-sub level :<- [previous] :->
                    (fn [value]
                      (swap! runs update level (fnil inc 0))
                      (inc value)))))
    (let [result (rf/subscribe [:level-3])]
      (assert (= 3 @result) "initial chain value")
      (benchmark!
       :subs/chain-4x100 100
       (fn []
         (dotimes [_ 100]
           (rf/dispatch-sync [::inc]))))
      (assert (= 103 @result) "final chain value")
      (assert (every? #(= 101 (get @runs %)) [:level-0 :level-1 :level-2 :level-3])
              "every chain node computes once per change"))))

(defn subscription-fanout []
  (reset-state!)
  (reset! db/app-db {:n 0})
  (let [runs (atom {})]
    (rf/reg-event-db ::inc (fn [db _] (update db :n inc)))
    (rf/reg-sub :root
                (fn [db _]
                  (swap! runs update :root (fnil inc 0))
                  (:n db)))
    (doseq [n (range 20)]
      (let [leaf (keyword (str "leaf-" n))]
        (rf/reg-sub leaf :<- [:root] :->
                    (fn [value]
                      (swap! runs update leaf (fnil inc 0))
                      (* (inc n) value)))))
    (let [results (mapv #(rf/subscribe [(keyword (str "leaf-" %))]) (range 20))]
      (benchmark!
       :subs/fanout-20x100 100
       (fn []
         (dotimes [_ 100]
           (rf/dispatch-sync [::inc]))))
      (doseq [n (range 20)]
        (assert (= (* (inc n) 100) @(nth results n)) "final fanout value")
        (assert (= 101 (get @runs (keyword (str "leaf-" n))))
                "every fanout leaf computes once per change"))
      (assert (= 101 (:root @runs)) "fanout root computes once per change"))))

(defn -main [& _]
  (event-db-sync)
  (event-db-queued)
  (event-fx-cascade)
  (shared-query-components)
  (single-query-component)
  (subscription-chain)
  (subscription-fanout)
  (println "benchmark sanity checks passed"))

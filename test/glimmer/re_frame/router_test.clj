(ns glimmer.re-frame.router-test
  (:require [clojure.test :refer [deftest is use-fixtures]]
            [glimmer.backend :as b]
            [glimmer.mock-backend :as mock]
            [glimmer.re-frame.db :as db]
            [glimmer.re-frame.events :as events]))

(def baseline-handlers @events/kind->id->handler)

(defn install-collecting-scheduler! [tasks]
  (b/register! (assoc mock/backend :schedule #(swap! tasks conj %))))

(defn run-next-task! [tasks]
  (let [[old _] (swap-vals! tasks #(vec (rest %)))]
    (if-let [task (first old)]
      (task)
      (throw (ex-info "no scheduled task" {})))))

(defn run-all-tasks! [tasks]
  (loop [n 0]
    (when (seq @tasks)
      (when (> n 10000)
        (throw (ex-info "scheduled tasks did not settle" {})))
      (run-next-task! tasks)
      (recur (inc n)))))

(use-fixtures :each
  (fn [test]
    (let [backend (b/current)]
      (mock/install!)
      (reset! b/loop-running? false)
      (reset! db/app-db {})
      (reset! events/kind->id->handler baseline-handlers)
      (events/purge-event-queue)
      (reset! events/scheduled? false)
      (try
        (test)
        (finally
          (b/register! backend)
          (reset! b/loop-running? false)
          (reset! db/app-db {})
          (reset! events/kind->id->handler baseline-handlers)
          (events/purge-event-queue)
          (reset! events/scheduled? false))))))

(deftest dispatch-drains-one-snapshot-per-scheduled-turn
  (let [tasks (atom [])]
    (install-collecting-scheduler! tasks)
    (events/reg-event-db ::record
                         (fn [db [_ i]] (update db ::records (fnil conj []) i)))
    (dotimes [i 1000] (events/dispatch [::record i]))
    (is (= 1 (count @tasks)))
    (run-next-task! tasks)
    (is (= (range 1000) (::records @db/app-db)))
    (is (empty? @tasks))))

(deftest dispatch-effect-child-waits-for-next-turn
  (let [tasks (atom [])]
    (install-collecting-scheduler! tasks)
    (events/reg-event-fx ::parent (fn [_ _] {:dispatch [::child]}))
    (events/reg-event-db ::child
                         (fn [db _] (update db ::children (fnil conj []) :child)))
    (events/dispatch-sync [::parent])
    (is (empty? (::children @db/app-db)))
    (run-next-task! tasks)
    (is (= [:child] (::children @db/app-db)))))

(deftest queued-parent-yields-before-its-child
  (let [tasks (atom [])]
    (install-collecting-scheduler! tasks)
    (events/reg-event-fx ::parent (fn [_ _] {:dispatch [::child]}))
    (events/reg-event-db ::child
                         (fn [db _] (update db ::children (fnil conj []) :child)))
    (events/dispatch [::parent])
    (run-next-task! tasks)
    (is (empty? (::children @db/app-db)))
    (is (= 1 (count @tasks)))
    (run-next-task! tasks)
    (is (= [:child] (::children @db/app-db)))))

(deftest dispatch-n-preserves-event-order-and-ignores-nil
  (let [tasks (atom [])]
    (install-collecting-scheduler! tasks)
    (events/reg-event-db ::record
                         (fn [db [_ i]] (update db ::records (fnil conj []) i)))
    (events/reg-event-fx ::parent
                         (fn [_ _] {:dispatch-n [[::record 1] nil [::record 2]]}))
    (events/dispatch-sync [::parent])
    (run-next-task! tasks)
    (is (= [1 2] (::records @db/app-db)))))

(deftest headless-default-scheduler-drains-inline
  (events/reg-event-db ::inc (fn [db _] (update db :n (fnil inc 0))))
  (is (nil? (events/dispatch [::inc])))
  (is (= 1 (:n @db/app-db))))

(deftest dispatch-rejects-invalid-event-vectors
  (let [tasks (atom [])]
    (install-collecting-scheduler! tasks)
    (is (thrown-with-msg? Exception #"event vector" (events/dispatch nil)))
    (is (thrown-with-msg? Exception #"event vector" (events/dispatch [])))
    (is (empty? @tasks))))


(deftest purge-event-queue-discards-pending-work
  (let [tasks (atom [])]
    (install-collecting-scheduler! tasks)
    (events/reg-event-db ::record
                         (fn [db [_ i]] (update db ::records (fnil conj []) i)))
    (events/dispatch [::record 1])
    (is (nil? (events/purge-event-queue)))
    (run-next-task! tasks)
    (is (empty? (::records @db/app-db)))
    (is (empty? @events/event-queue))
    (is (false? @events/scheduled?))))

(deftest handler-failure-purges-queue-and-allows-later-dispatch
  (let [tasks (atom [])]
    (install-collecting-scheduler! tasks)
    (events/reg-event-db ::boom (fn [_ _] (throw (ex-info "boom" {}))))
    (events/reg-event-db ::record
                         (fn [db [_ i]] (update db ::records (fnil conj []) i)))
    (events/dispatch [::boom])
    (events/dispatch [::record :discarded])
    (is (thrown-with-msg? Exception #"boom" (run-next-task! tasks)))
    (is (empty? @events/event-queue))
    (is (false? @events/scheduled?))
    (is (empty? (::records @db/app-db)))
    (events/dispatch [::record :later])
    (run-next-task! tasks)
    (is (= [:later] (::records @db/app-db)))))

(deftest scheduler-failure-keeps-event-and-restores-idle-state
  (let [tasks (atom [])]
    (b/register! (assoc mock/backend :schedule
                        (fn [_] (throw (ex-info "schedule failed" {})))))
    (events/reg-event-db ::record
                         (fn [db [_ i]] (update db ::records (fnil conj []) i)))
    (is (thrown-with-msg? Exception #"schedule failed"
                          (events/dispatch [::record 1])))
    (is (= 1 (count @events/event-queue)))
    (is (false? @events/scheduled?))
    (install-collecting-scheduler! tasks)
    (events/finish-drain!)
    (run-next-task! tasks)
    (is (= [1] (::records @db/app-db)))))

(deftest dispatch-racing-finish-drain-never-strands-events
  (events/reg-event-db ::record
                       (fn [db [_ value]] (update db ::records (fnil conj []) value)))
  (dotimes [iteration 100]
    (let [tasks (atom [])
          start (promise)]
      (install-collecting-scheduler! tasks)
      (events/dispatch [::record [iteration :initial]])
      (let [worker (Thread.
                    (fn []
                      @start
                      (dotimes [j 100]
                        (events/dispatch [::record [iteration j]]))))]
        (.start worker)
        (deliver start true)
        (events/finish-drain!)
        (.join worker))
      (run-all-tasks! tasks)
      (let [records (::records @db/app-db)]
        (is (= 101 (count records)))
        (is (= 101 (count (set records)))))
      (is (empty? @events/event-queue))
      (is (false? @events/scheduled?))
      (events/purge-event-queue)
      (reset! db/app-db {}))))

(deftest dispatch-sync-fx-dispatch-cascade-with-inline-scheduler
  ;; Ported from re-frame's router_test dispatch-sync-fx-dispatch-cascade-test.
  ;; With no backend scheduler the child drains inline, but only once the parent
  ;; handler has finished.
  (let [order (atom [])]
    (events/reg-event-fx ::cascade-parent
                         (fn [_ _]
                           (swap! order conj :parent)
                           {:fx [[:dispatch [::cascade-child]]]}))
    (events/reg-event-db ::cascade-child
                         (fn [db _]
                           (swap! order conj :child)
                           (assoc db ::child-ran? true)))
    (is (nil? (events/dispatch-sync [::cascade-parent])))
    (is (true? (::child-ran? @db/app-db)))
    (is (= [:parent :child] @order))
    (is (empty? @events/event-queue))
    (is (false? @events/scheduled?))))

(deftest inline-cascade-runs-each-generation-after-its-parent
  (events/reg-event-fx ::countdown
                       (fn [{:keys [db]} [_ n]]
                         (cond-> {:db (update db ::seen (fnil conj []) n)}
                           (pos? n) (assoc :dispatch-n [[::countdown (dec n)]
                                                        [::tick n]]))))
  (events/reg-event-db ::tick (fn [db [_ n]] (update db ::seen conj [:tick n])))
  (events/dispatch [::countdown 2])
  (is (= [2 1 [:tick 2] 0 [:tick 1]] (::seen @db/app-db))))

(deftest dispatch-inside-a-handler-does-not-drain-inside-it
  (let [during (atom nil)]
    (events/reg-event-db ::child (fn [db _] (assoc db ::child true)))
    (events/reg-event-db ::parent
                         (fn [db _]
                           (events/dispatch [::child])
                           (reset! during (::child @db/app-db))
                           db))
    (events/dispatch-sync [::parent])
    (is (nil? @during))
    (is (true? (::child @db/app-db)))))

(deftest dispatching-from-many-threads-onto-a-ui-thread
  ;; Ported from re-frame's router_test dispatching-race-condition-469-test,
  ;; with a scheduler that runs drains on a single worker thread.
  (let [executor (java.util.concurrent.Executors/newSingleThreadExecutor)
        p (promise)]
    (try
      (b/register! (assoc mock/backend :schedule #(.execute executor %)))
      (events/reg-event-db ::test (fn [db [_ i]] (update db ::test (fnil conj []) i)))
      (events/reg-fx ::promise (fn [{:keys [p val]}] (deliver p val)))
      (events/reg-event-fx ::sentinel (fn [_ [_ p val]] {::promise {:p p :val val}}))
      (is (nil? (dotimes [i 1000] (events/dispatch [::test i]))))
      (is (nil? (events/dispatch [::sentinel p ::done])))
      (is (= ::done (deref p 5000 ::timed-out)))
      (is (= (range 1000) (::test @db/app-db)))
      (finally
        (.shutdown executor)))))

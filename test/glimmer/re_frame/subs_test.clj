(ns glimmer.re-frame.subs-test
  (:require [clojure.test :refer [deftest is use-fixtures]]
            [glimmer.ratom :as r]
            [glimmer.re-frame.db :as db]
            [glimmer.re-frame.events :as events]
            [glimmer.re-frame.subs :as subs]))

(def baseline-handlers @events/kind->id->handler)

(use-fixtures :each
  (fn [test]
    (reset! db/app-db {})
    (reset! events/kind->id->handler baseline-handlers)
    (subs/clear-subscription-cache!)
    (try
      (test)
      (finally
        (subs/clear-subscription-cache!)
        (reset! db/app-db {})
        (reset! events/kind->id->handler baseline-handlers)))))

(deftest default-input-reads-app-db
  (subs/reg-sub :db (fn [db _] db))
  (let [sub (subs/subscribe [:db])]
    (reset! db/app-db {:a 1})
    (is (= {:a 1} @sub))))

(deftest scalar-input-signal
  (reset! db/app-db {:a 1})
  (subs/reg-sub :a (fn [db _] (:a db)))
  (subs/reg-sub :scalar
                (fn [_ _] (subs/subscribe [:a]))
                (fn [a _] {:a a}))
  (is (= {:a 1} @(subs/subscribe [:scalar]))))

(deftest vector-input-signals
  (reset! db/app-db {:a 1 :b 2})
  (subs/reg-sub :a (fn [db _] (:a db)))
  (subs/reg-sub :b (fn [db _] (:b db)))
  (subs/reg-sub :both
                (fn [_ _] [(subs/subscribe [:a]) (subs/subscribe [:b])])
                (fn [[a b] _] {:a a :b b}))
  (is (= {:a 1 :b 2} @(subs/subscribe [:both]))))

(deftest map-input-signals
  (reset! db/app-db {:a 1 :b 2})
  (subs/reg-sub :a (fn [db _] (:a db)))
  (subs/reg-sub :b (fn [db _] (:b db)))
  (subs/reg-sub :both
                (fn [_ _] {:left (subs/subscribe [:a]) :right (subs/subscribe [:b])})
                (fn [{:keys [left right]} _] [left right]))
  (is (= [1 2] @(subs/subscribe [:both]))))

(deftest chained-parameterized-subscriptions
  (reset! db/app-db {:a 1 :b 2})
  (subs/reg-sub :a (fn [db [_ value]] [(:a db) value]))
  (subs/reg-sub :b (fn [db [_ value]] [(:b db) value]))
  (subs/reg-sub :combined
                (fn [[_ value] _]
                  [(subs/subscribe [:a value]) (subs/subscribe [:b value])])
                (fn [[a b] _] {:a a :b b}))
  (is (= {:a [1 :x] :b [2 :x]} @(subs/subscribe [:combined :x]))))

(deftest input-arrow-sugar
  (reset! db/app-db {:a 1 :b 2})
  (subs/reg-sub :a (fn [db _] (:a db)))
  (subs/reg-sub :b (fn [db _] (:b db)))
  (subs/reg-sub :single :<- [:a] (fn [a _] {:a a}))
  (subs/reg-sub :multiple :<- [:a] :<- [:b] (fn [[a b] _] [a b]))
  (is (= {:a 1} @(subs/subscribe [:single])))
  (is (= [1 2] @(subs/subscribe [:multiple]))))

(deftest computation-arrow-sugar
  (reset! db/app-db {:a 1 :b 2 :values [2 1]})
  (subs/reg-sub :a :-> :a)
  (subs/reg-sub :b :-> :b)
  (subs/reg-sub :values (fn [db _] (:values db)))
  (subs/reg-sub :first-value :<- [:values] :-> first)
  (subs/reg-sub :parameters :<- [:a] :=> vector)
  (subs/reg-sub :equal? :<- [:b] :=> =)
  (is (= 2 @(subs/subscribe [:first-value])))
  (is (= [1 :x] @(subs/subscribe [:parameters :x])))
  (is (true? @(subs/subscribe [:equal? 2])))
  (is (false? @(subs/subscribe [:equal? 3]))))

(deftest registration-does-not-construct-subscriptions
  (let [calls (atom 0)]
    (subs/reg-sub :a (fn [_ _] (swap! calls inc) 1))
    (subs/reg-sub :b :<- [:a] :-> inc)
    (is (zero? @calls))
    (is (nil? (subs/cache-lookup [:a])))
    (is (nil? (subs/cache-lookup [:b])))))

(deftest equal-live-queries-share-one-reaction
  (let [runs (atom 0)]
    (subs/reg-sub :count (fn [db _] (swap! runs inc) (:count db)))
    (let [a (subs/subscribe [:count])
          b (subs/subscribe [:count])]
      (is (identical? a b))
      (is (= 1 @runs))
      (reset! db/app-db {:count 2})
      (is (= 2 @a))
      (is (= 2 @runs)))))

(deftest query-parameters-select-independent-cache-nodes
  (subs/reg-sub :item (fn [db [_ id]] (get-in db [:items id])))
  (reset! db/app-db {:items {1 :one 2 :two}})
  (let [one (subs/subscribe [:item 1])
        two (subs/subscribe [:item 2])]
    (is (= :one @one))
    (is (= :two @two))
    (is (identical? one (subs/subscribe [:item 1])))
    (is (not (identical? one two)))))

(deftest unchanged-derived-output-suppresses-downstream-recompute
  (let [runs (atom 0)]
    (reset! db/app-db {:n 1})
    (subs/reg-sub :parity (fn [db _] (mod (:n db) 2)))
    (subs/reg-sub :text :<- [:parity] :->
                  (fn [parity]
                    (swap! runs inc)
                    (str parity)))
    (let [sub (subs/subscribe [:text])]
      (is (= "1" @sub))
      (is (= 1 @runs))
      (reset! db/app-db {:n 3})
      (is (= "1" @sub))
      (is (= 1 @runs)))))

(deftest clear-subscription-cache-disposes-live-reactions
  (subs/reg-sub :a (fn [db _] (:a db)))
  (let [sub (subs/subscribe [:a])]
    (is (some? (subs/cache-lookup [:a])))
    (subs/clear-subscription-cache!)
    (is (nil? (subs/cache-lookup [:a])))
    (is (r/disposed? sub))
    (is (empty? @(:watches db/app-db)))))

(deftest last-unwatch-recursively-evicts-query-graph
  (reset! db/app-db {:a 1})
  (subs/reg-sub :a (fn [db _] (:a db)))
  (subs/reg-sub :b :<- [:a] :-> inc)
  (let [b (subs/subscribe [:b])
        w (fn [_])]
    (binding [r/*current-watcher* w] @b)
    (r/unwatch! b w)
    (is (nil? (subs/cache-lookup [:a])))
    (is (nil? (subs/cache-lookup [:b])))
    (is (empty? @(:watches db/app-db)))))

(deftest old-reaction-disposal-does-not-evict-newer-cache-entry
  (subs/reg-sub :a (fn [db _] (:a db)))
  (let [old (subs/subscribe [:a])]
    (reset! subs/query->reaction {})
    (let [new (subs/subscribe [:a])]
      (is (not (identical? old new)))
      (r/dispose! old)
      (is (identical? new (subs/cache-lookup [:a]))))))

(deftest failed-outer-computation-disposes-inner-query
  (reset! db/app-db {:a 1})
  (subs/reg-sub :inner (fn [db _] (:a db)))
  (subs/reg-sub :outer
                (fn [_ _] (subs/subscribe [:inner]))
                (fn [_ _] (throw (ex-info "outer failed" {}))))
  (is (thrown-with-msg? Exception #"outer failed"
                        (subs/subscribe [:outer])))
  (is (nil? (subs/cache-lookup [:inner])))
  (is (nil? (subs/cache-lookup [:outer])))
  (is (empty? @(:watches db/app-db))))

(deftest dependency-refresh-keeps-still-used-upstream-query
  (let [trigger (r/atom 0)
        a-runs (atom 0)
        selected-runs (atom 0)]
    (reset! db/app-db {:a 1})
    (subs/reg-sub :a (fn [db _]
                       (swap! a-runs inc)
                       (:a db)))
    (subs/reg-sub :selected
                  (fn [db _]
                    (swap! selected-runs inc)
                    @trigger
                    @(subs/subscribe [:a])))
    (let [selected (subs/subscribe [:selected])
          upstream (subs/cache-lookup [:a])]
      (is (= 1 @selected))
      (is (= 1 @a-runs))
      (swap! trigger inc)
      (is (= 1 @selected))
      (is (= 2 @selected-runs))
      (is (= 1 @a-runs))
      (is (identical? upstream (subs/cache-lookup [:a]))))))

(deftest clear-sub-does-not-clear-live-cache
  (subs/reg-sub :a (fn [db _] (:a db)))
  (let [sub (subs/subscribe [:a])]
    (subs/clear-sub :a)
    (is (identical? sub (subs/cache-lookup [:a])))
    (is (identical? sub (subs/subscribe [:a])))))

(deftest missing-handler-warns-and-invalid-queries-throw
  (let [warnings (atom [])]
    (with-redefs [events/warn! #(swap! warnings conj (vec %&))]
      (is (nil? (subs/subscribe [:missing]))))
    (is (= 1 (count @warnings))))
  (is (thrown-with-msg? Exception #"query vector" (subs/subscribe nil)))
  (is (thrown-with-msg? Exception #"query vector" (subs/subscribe [])))
  (is (thrown-with-msg? Exception #"query vector" (subs/subscribe {}))))


(deftest failed-input-signal-construction-cleans-only-new-queries
  (reset! db/app-db {:a 1 :existing 2})
  (subs/reg-sub :existing (fn [db _] (:existing db)))
  (subs/reg-sub :inner (fn [db _] (:a db)))
  (let [existing (subs/subscribe [:existing])]
    (subs/reg-sub :outer
                  (fn [_ _]
                    (subs/subscribe [:inner])
                    (throw (ex-info "inputs failed" {})))
                  (fn [_ _] :unreachable))
    (is (thrown-with-msg? Exception #"inputs failed"
                          (subs/subscribe [:outer])))
    (is (nil? (subs/cache-lookup [:inner])))
    (is (nil? (subs/cache-lookup [:outer])))
    (is (identical? existing (subs/cache-lookup [:existing])))
    (is (= 1 (count @(:watches db/app-db))))))

(deftest concurrent-equal-subscribe-calls-return-one-canonical-reaction
  (reset! db/app-db {:a 1})
  (let [runs (atom 0)
        arrived (atom 0)
        both-looked-up (promise)
        release (promise)
        original-lookup subs/cache-lookup
        first-result (atom nil)
        second-result (atom nil)]
    (subs/reg-sub :a (fn [db _]
                       (swap! runs inc)
                       (:a db)))
    (with-redefs [subs/cache-lookup
                  (fn [query]
                    (let [cached (original-lookup query)]
                      (when (= 2 (swap! arrived inc))
                        (deliver both-looked-up true))
                      @release
                      cached))]
      (let [first-thread (Thread. #(reset! first-result (subs/subscribe [:a])))
            second-thread (Thread. #(reset! second-result (subs/subscribe [:a])))]
        (.start first-thread)
        (.start second-thread)
        (let [ready (deref both-looked-up 1000 :timeout)]
          (deliver release true)
          (.join first-thread 1000)
          (.join second-thread 1000)
          (is (true? ready)))
        (is (not (.isAlive first-thread)))
        (is (not (.isAlive second-thread)))))
    (is (= 1 @runs))
    (is (identical? @first-result @second-result))
    (is (identical? @first-result (subs/cache-lookup [:a])))
    (subs/clear-subscription-cache!)
    (is (empty? @(:watches db/app-db)))))

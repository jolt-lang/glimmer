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

(deftest one-argument-signal-fn
  ;; ClojureScript lets a one-argument signal fn ignore re-frame's second
  ;; argument; Jolt needs the call adapted.
  (reset! db/app-db {:items {1 {:name "one"} 2 {:name "two"}}})
  (subs/reg-sub :item (fn [db [_ id]] (get-in db [:items id])))
  (subs/reg-sub :item-name
                (fn [[_ id]] (subs/subscribe [:item id]))
                (fn [item _] (:name item)))
  (is (= "one" @(subs/subscribe [:item-name 1])))
  (is (= "two" @(subs/subscribe [:item-name 2]))))

(deftest two-argument-signal-fn-receives-query-and-nil
  (let [args (atom nil)]
    (subs/reg-sub :a (fn [db _] (:a db)))
    (subs/reg-sub :b
                  (fn [query-v dynamic-v]
                    (reset! args [query-v dynamic-v])
                    (subs/subscribe [:a]))
                  (fn [a _] a))
    (reset! db/app-db {:a 1})
    (is (= 1 @(subs/subscribe [:b :x])))
    (is (= [[:b :x] nil] @args))))

(deftest arity-error-inside-a-signal-fn-is-not-masked
  (subs/reg-sub :broken
                (fn [_ _] ((fn [x] x) 1 2))
                (fn [v _] v))
  (is (thrown? clojure.lang.ArityException (subs/subscribe [:broken]))))

(deftest repl-subscription-follows-later-swaps
  ;; Ported from re-frame's subs_test.clj test-reg-sub-clj-repl.
  (subs/reg-sub :a-sub (fn [db _] (:a db)))
  (subs/reg-sub :b-sub (fn [db _] (:b db)))
  (subs/reg-sub :a-b-sub
                (fn [_ _] [(subs/subscribe [:a-sub]) (subs/subscribe [:b-sub])])
                (fn [[a b] _] {:a a :b b}))
  (let [test-sub (subs/subscribe [:a-b-sub])]
    (reset! db/app-db {:a 1 :b 2})
    (is (= {:a 1 :b 2} @test-sub))
    (swap! db/app-db assoc :b 3)
    (is (= {:a 1 :b 3} @test-sub))))

(deftest arrow-sugar-with-non-fn-computations
  ;; Ported from re-frame's subs_test.cljs test-sub-macros-->.
  (subs/reg-sub :a-sub :-> :a)
  (subs/reg-sub :b-sub :-> :b)
  (subs/reg-sub :c-sub :-> :c)
  (subs/reg-sub :d-sub :-> :d)
  (subs/reg-sub :d-first-sub :<- [:d-sub] :-> first)
  (subs/reg-sub :e-first-sub :-> (comp first :e))
  (subs/reg-sub :c-foo?-sub :<- [:c-sub] :-> #{:foo})
  (subs/reg-sub :a-b-sub :<- [:a-sub] :<- [:b-sub] :-> (partial zipmap [:a :b]))
  (let [test-sub (subs/subscribe [:a-b-sub])
        test-sub-c (subs/subscribe [:c-foo?-sub])
        test-sub-d (subs/subscribe [:d-first-sub])
        test-sub-e (subs/subscribe [:e-first-sub])]
    (is (= nil @test-sub-c))
    (reset! db/app-db {:a 1 :b 2 :c :foo :d [1 2] :e [3 4]})
    (is (= {:a 1 :b 2} @test-sub))
    (is (= :foo @test-sub-c))
    (is (= 1 @test-sub-d))
    (is (= 3 @test-sub-e))))

(deftest diamond-subscription-is-glitch-free
  (let [seen (atom [])]
    (reset! db/app-db {:n 1})
    (subs/reg-sub :x (fn [db _] (:n db)))
    (subs/reg-sub :y (fn [db _] (* 10 (:n db))))
    (subs/reg-sub :sum :<- [:x] :<- [:y]
                  (fn [[x y] _] (swap! seen conj [x y]) (+ x y)))
    (let [sum (subs/subscribe [:sum])]
      (is (= 11 @sum))
      (reset! seen [])
      (reset! db/app-db {:n 2})
      (is (= [[2 20]] @seen))
      (is (= 22 @sum)))))

(deftest event-shrinking-a-collection-does-not-fail-a-dependent-query
  (reset! db/app-db {:items [1 2 3] :idx 2})
  (subs/reg-sub :items :-> :items)
  (subs/reg-sub :idx :-> :idx)
  (subs/reg-sub :current :<- [:items] :<- [:idx]
                (fn [[items idx] _] (nth items idx)))
  (events/reg-event-db ::shrink (fn [_ _] {:items [9] :idx 0}))
  (let [current (subs/subscribe [:current])]
    (is (= 3 @current))
    (events/dispatch-sync [::shrink])
    (is (= 9 @current))))


(deftest multiple-input-signals-are-vectors
  (reset! db/app-db {:a 1 :b 2})
  (subs/reg-sub :a (fn [db _] (:a db)))
  (subs/reg-sub :b (fn [db _] (:b db)))
  (subs/reg-sub :explicit-shape
                (fn [_ _] [(subs/subscribe [:a]) (subs/subscribe [:b])])
                (fn [inputs _]
                  {:vector? (vector? inputs) :values inputs}))
  (subs/reg-sub :sugar-shape :<- [:a] :<- [:b]
                (fn [inputs _]
                  {:vector? (vector? inputs) :values inputs}))
  (is (= {:vector? true :values [1 2]} @(subs/subscribe [:explicit-shape])))
  (is (= {:vector? true :values [1 2]} @(subs/subscribe [:sugar-shape]))))

(deftest clearing-the-cache-disposes-past-a-failing-hook
  (subs/reg-sub :a (fn [db _] (:a db)))
  (subs/reg-sub :b (fn [db _] (:b db)))
  (let [a (subs/subscribe [:a])
        b (subs/subscribe [:b])
        failure (ex-info "hook failed" {})]
    (r/add-on-dispose! a #(throw failure))
    (r/add-on-dispose! b #(throw failure))
    (let [error (try (subs/clear-subscription-cache!) nil (catch Throwable e e))]
      (is (identical? failure error)))
    (is (r/disposed? a))
    (is (r/disposed? b))
    (is (empty? @subs/query->reaction))
    (is (empty? @(:watches db/app-db)))))

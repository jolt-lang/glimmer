(ns glimmer.re-frame.interceptor-test
  (:require [clojure.test :refer [deftest is testing]]
            [glimmer.re-frame.interceptor :as i]))

(defn- inject-db [db]
  {:id :inject-test-db :before #(i/assoc-coeffect % :db db)})

(deftest interceptor-recognition
  (is (i/interceptor? (i/->interceptor :id :x :before identity)))
  (is (i/interceptor? (i/->interceptor :id :x :after identity :comment "x")))
  (is (not (i/interceptor? {:id :x})))
  (is (not (i/interceptor? {:id :x :before identity :unknown true}))))

(deftest execute-runs-before-forward-and-after-in-reverse
  (let [seen (atom [])
        mark (fn [id] {:id id
                       :before #(do (swap! seen conj [:before id]) %)
                       :after #(do (swap! seen conj [:after id]) %)})]
    (i/execute [:event] [(mark :a) (mark :b)])
    (is (= [[:before :a] [:before :b] [:after :b] [:after :a]] @seen))))

(deftest enqueue-appends-after-already-queued-interceptors
  (let [result (i/execute
                [:event]
                [{:id :a
                  :before (fn [ctx]
                            (-> ctx
                                (assoc :seen [:a])
                                (i/enqueue [{:id :c :before #(update % :seen conj :c)}])))}
                 {:id :b :before #(update % :seen conj :b)}])]
    (is (= [:a :b :c] (:seen result)))))

(deftest interceptor-errors-retain-context-and-cause
  (let [cause (ex-info "boom" {:source :test})
        error (try (i/execute [:event] [{:id :bad :before (fn [_] (throw cause))}]) nil
                   (catch Exception e e))]
    (is (= :bad (:interceptor (ex-data error))))
    (is (= :before (:direction (ex-data error))))
    (is (= [:event] (:event-v (ex-data error))))
    (is (= {:source :test} (ex-data cause)))
    (is (identical? cause (ex-cause error)))))

(deftest coeffect-and-effect-updaters
  (let [ctx (-> {}
                (i/assoc-coeffect :n 1)
                (i/update-coeffect :n inc)
                (i/assoc-effect :n 4)
                (i/update-effect :n * 2))]
    (is (= 2 (i/get-coeffect ctx :n)))
    (is (= 8 (i/get-effect ctx :n)))
    (is (= :missing (i/get-coeffect ctx :x :missing)))
    (is (= :missing (i/get-effect ctx :x :missing)))))

(deftest db-handler-adapter-produces-db-effect
  (let [ctx (i/execute [:set 3]
                       [(inject-db {:n 1})
                        (i/db-handler->interceptor (fn [db [_ n]] (assoc db :n n)))])]
    (is (= {:n 3} (i/get-effect ctx :db)))))

(deftest fx-handler-adapter-receives-all-coeffects
  (let [ctx (i/execute [:event]
                       [{:id :inject :before #(i/assoc-coeffect % :answer 42)}
                        (i/fx-handler->interceptor
                         (fn [cofx event]
                           {:db {:answer (:answer cofx)}
                            :event event}))])]
    (is (= {:answer 42} (i/get-effect ctx :db)))
    (is (= [:event] (i/get-effect ctx :event)))))

(deftest ctx-handler-adapter-returns-context
  (let [ctx (i/execute [:event]
                       [(i/ctx-handler->interceptor #(i/assoc-effect % :done true))])]
    (is (true? (i/get-effect ctx :done)))))

(deftest path-narrows-and-grafts-nested-db
  (let [ctx (i/execute [:set 4]
                       [(inject-db {:a {:b 1} :other 2})
                        (i/path :a)
                        (i/path :b)
                        (i/db-handler->interceptor (fn [_ [_ n]] n))])]
    (is (= {:a {:b 4} :other 2} (i/get-effect ctx :db)))
    (is (= {:a {:b 1} :other 2} (i/get-coeffect ctx :db)))))

(deftest path-with-no-db-effect-leaves-effects-alone
  (let [ctx (i/execute [:event]
                       [(inject-db {:a 1})
                        (i/path :a)
                        (i/fx-handler->interceptor (fn [_ _] {:other true}))])]
    (is (nil? (i/get-effect ctx :db)))
    (is (true? (i/get-effect ctx :other)))))

(deftest trim-v-removes-only-the-handler-event-id
  (let [ctx (i/execute [:event 1 2]
                       [i/trim-v
                        (i/fx-handler->interceptor (fn [_ event] {:args event}))])]
    (is (= [1 2] (i/get-effect ctx :args)))
    (is (= [:event 1 2] (i/get-coeffect ctx :event)))
    (is (= [:event 1 2] (i/get-coeffect ctx :original-event)))))

(deftest unwrap-promotes-a-payload-map
  (let [ctx (i/execute [:event {:x 1}]
                       [i/unwrap
                        (i/fx-handler->interceptor (fn [_ event] {:payload event}))])]
    (is (= {:x 1} (i/get-effect ctx :payload)))
    (is (= [:event {:x 1}] (i/get-coeffect ctx :event))))
  (is (thrown? Exception (i/execute [:event :not-a-map] [i/unwrap]))))

(deftest after-distinguishes-missing-nil-and-false-db-effects
  (testing "present nil effect"
    (let [seen (atom [])]
      (i/execute [:event]
                 [(i/after (fn [db _] (swap! seen conj db)))
                  {:id :nil-db :before #(i/assoc-effect % :db nil)}])
      (is (= [nil] @seen))))
  (testing "present false effect"
    (let [seen (atom [])]
      (i/execute [:event]
                 [(i/after (fn [db _] (swap! seen conj db)))
                  {:id :false-db :before #(i/assoc-effect % :db false)}])
      (is (= [false] @seen))))
  (testing "absent effect uses original coeffect"
    (let [seen (atom [])]
      (i/execute [:event]
                 [(inject-db false)
                  (i/after (fn [db _] (swap! seen conj db)))])
      (is (= [false] @seen)))))

(deftest enrich-uses-effect-db-and-preserves-db-on-nil
  (testing "uses an existing effect"
    (let [ctx (i/execute [:event]
                         [(inject-db {:n 1})
                          {:id :effect :before #(i/assoc-effect % :db {:n 2})}
                          (i/enrich (fn [db _] (update db :n inc)))])]
      (is (= {:n 3} (i/get-effect ctx :db)))))
  (testing "nil return preserves the previous db"
    (let [ctx (i/execute [:event]
                         [(inject-db {:n 1})
                          (i/enrich (fn [_ _] nil))])]
      (is (= {:n 1} (i/get-effect ctx :db))))))

(deftest on-changes-runs-only-for-changed-inputs
  (let [calls (atom 0)
        interceptor (i/on-changes (fn [a b]
                                    (swap! calls inc)
                                    (+ a b))
                                  [:sum] [:a] [:b])]
    (testing "changed input computes output"
      (let [old {:a 1 :b 2}
            ctx (i/execute [:event]
                           [(inject-db old)
                            {:id :change :before #(i/assoc-effect % :db (assoc old :a 3))}
                            interceptor])]
        (is (= 1 @calls))
        (is (= 5 (get-in (i/get-effect ctx :db) [:sum])))))
    (testing "present unchanged db does not call f"
      (let [old {:a 1 :b 2}]
        (i/execute [:event]
                   [(inject-db old)
                    {:id :same :before #(i/assoc-effect % :db old)}
                    interceptor])
        (is (= 1 @calls))))
    (testing "absent db effect does not call f"
      (i/execute [:event]
                 [(inject-db {:a 1 :b 2}) interceptor])
      (is (= 1 @calls)))))

(deftest two-level-path-grafts-nil-db
  ;; Ported from re-frame's interceptor_test.cljs test-two-level-path.
  (let [p (i/path [:1 :2])
        before ((:before p) (i/assoc-coeffect {} :db {:1 {:2 :target}}))]
    (is (= :target (i/get-coeffect before :db)))
    (is (= {:1 {:2 :4}}
           (-> before (i/assoc-effect :db :4) ((:after p)) (i/get-effect :db))))
    (is (= {:1 {:2 nil}}
           (-> before (i/assoc-effect :db nil) ((:after p)) (i/get-effect :db))))))

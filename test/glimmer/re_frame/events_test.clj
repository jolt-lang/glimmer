(ns glimmer.re-frame.events-test
  (:require [clojure.test :refer [deftest is use-fixtures]]
            [glimmer.re-frame.db :as db]
            [glimmer.re-frame.events :as events :refer [dispatch-sync]]
            [glimmer.re-frame.interceptor :as i]))

(def baseline-handlers @events/kind->id->handler)

(use-fixtures :each
  (fn [test]
    (reset! db/app-db {})
    (reset! events/kind->id->handler baseline-handlers)
    (try
      (test)
      (finally
        (reset! db/app-db {})
        (reset! events/kind->id->handler baseline-handlers)))))

(deftest reg-event-db-updates-reactive-app-db
  (events/reg-event-db ::inc (fn [db _] (update db :n (fnil inc 0))))
  (is (nil? (dispatch-sync [::inc])))
  (is (= 1 (:n @db/app-db))))

(deftest db-effect-is-applied-before-custom-effects
  (let [seen (atom [])]
    (events/reg-fx ::observe #(swap! seen conj [:fx @db/app-db %]))
    (events/reg-event-fx ::event
                         (fn [_ _] {::observe :payload :db {:value 1}}))
    (dispatch-sync [::event])
    (is (= [[:fx {:value 1} :payload]] @seen))
    (is (= {:value 1} @db/app-db))))

(deftest reg-event-fx-receives-original-db-and-event
  (reset! db/app-db {:n 1})
  (events/reg-event-fx ::event
                       (fn [cofx event]
                         {:db {:before (:db cofx) :event event}}))
  (dispatch-sync [::event])
  (is (= {:before {:n 1} :event [::event]} @db/app-db)))

(deftest reg-event-ctx-can-modify-context-directly
  (events/reg-fx :answer identity)
  (events/reg-event-ctx ::event
                        (fn [context]
                          (-> context
                              (i/assoc-effect :answer 42)
                              (i/assoc-effect :db {:done true}))))
  (dispatch-sync [::event])
  (is (= {:done true} @db/app-db)))

(deftest custom-interceptors-run-in-order-and-flatten-nils
  (let [seen (atom [])
        mark (fn [id]
               (i/->interceptor
                :id id
                :before #(do (swap! seen conj [:before id]) %)
                :after #(do (swap! seen conj [:after id]) %)))]
    (events/reg-event-db ::event
                         [nil [(mark :a)] nil [(mark :b)]]
                         (fn [db _] db))
    (dispatch-sync [::event])
    (is (= [[:before :a] [:before :b] [:after :b] [:after :a]] @seen))))

(deftest inject-cofx-supports-value-and-no-value-arities
  (events/reg-cofx ::answer #(assoc % :answer 42))
  (events/reg-cofx ::with-value #(assoc % :value %2))
  (events/reg-event-fx ::event
                       [(events/inject-cofx ::answer)
                        (events/inject-cofx ::with-value :given)]
                       (fn [cofx _] {:db (select-keys cofx [:answer :value])}))
  (dispatch-sync [::event])
  (is (= {:answer 42 :value :given} @db/app-db)))

(deftest fx-effect-runs-in-declared-order-and-ignores-nil
  (let [seen (atom [])]
    (events/reg-fx ::a #(swap! seen conj [:a %]))
    (events/reg-fx ::b #(swap! seen conj [:b %]))
    (events/reg-event-fx ::event
                         (fn [_ _] {:fx [[::a 1] nil [::b 2]]}))
    (dispatch-sync [::event])
    (is (= [[:a 1] [:b 2]] @seen))))

(deftest replacement-registration-uses-latest-handler-without-warning
  (let [warnings (atom [])]
    (with-redefs [events/warn! #(swap! warnings conj (vec %&))]
      (events/reg-event-db ::event (fn [_ _] {:version 1}))
      (events/reg-event-db ::event (fn [_ _] {:version 2}))
      (dispatch-sync [::event]))
    (is (= {:version 2} @db/app-db))
    (is (empty? @warnings))))

(deftest clear-event-removes-one-or-all-event-handlers
  (let [warnings (atom [])]
    (with-redefs [events/warn! #(swap! warnings conj (vec %&))]
      (events/reg-event-db ::a (fn [db _] db))
      (events/reg-event-db ::b (fn [db _] db))
      (events/clear-event ::a)
      (dispatch-sync [::a])
      (dispatch-sync [::b])
      (events/clear-event)
      (dispatch-sync [::b]))
    (is (= 2 (count @warnings)))))

(deftest clear-fx-and-cofx-remove-registrations
  (let [warnings (atom [])]
    (with-redefs [events/warn! #(swap! warnings conj (vec %&))]
      (events/reg-fx ::custom identity)
      (events/reg-cofx ::custom identity)
      (events/clear-fx ::custom)
      (events/clear-cofx ::custom)
      (events/reg-event-fx ::fx-event (fn [_ _] {::custom true}))
      (dispatch-sync [::fx-event])
      (events/reg-event-fx ::cofx-event
                           [(events/inject-cofx ::custom)]
                           (fn [_ _] {}))
      (dispatch-sync [::cofx-event]))
    (is (= 2 (count @warnings)))))

(deftest dispatch-sync-inside-handler-is-rejected
  (events/reg-event-db ::outer (fn [db _] (dispatch-sync [::inner]) db))
  (events/reg-event-db ::inner (fn [db _] db))
  (is (thrown-with-msg? Exception #"dispatch-sync"
                        (dispatch-sync [::outer]))))

(deftest missing-event-handler-warns-and-returns-nil
  (let [warnings (atom [])]
    (with-redefs [events/warn! #(swap! warnings conj (vec %&))]
      (is (nil? (dispatch-sync [::missing]))))
    (is (= 1 (count @warnings)))))

(deftest unknown-effect-warns-and-other-effects-continue
  (let [warnings (atom [])]
    (with-redefs [events/warn! #(swap! warnings conj (vec %&))]
      (events/reg-event-fx ::event (fn [_ _] {::unknown true :db {:done true}}))
      (dispatch-sync [::event]))
    (is (= {:done true} @db/app-db))
    (is (= 1 (count @warnings)))))

(deftest invalid-event-vector-is-rejected
  (is (thrown-with-msg? Exception #"event vector" (dispatch-sync nil)))
  (is (thrown-with-msg? Exception #"event vector" (dispatch-sync []))))


(deftest present-nil-and-false-db-effects-are-applied
  (doseq [value [nil false]]
    (reset! db/app-db {:old true})
    (let [seen (atom nil)]
      (events/reg-fx ::observe #(reset! seen [@db/app-db %]))
      (events/reg-event-fx ::event (fn [_ _] {:db value ::observe :observed}))
      (dispatch-sync [::event])
      (is (= value @db/app-db))
      (is (= [value :observed] @seen)))))


(deftest plain-events-bypass-general-interceptor-execution
  (events/reg-event-db ::plain-db (fn [db _] (assoc db :db true)))
  (events/reg-event-fx ::plain-fx (fn [_ _] {:db {:fx true}}))
  (events/reg-event-db ::custom
                       [(i/->interceptor :id :custom)]
                       (fn [db _] db))
  (with-redefs [i/execute (fn [_ _] (throw (ex-info "general path" {})))]
    (is (nil? (dispatch-sync [::plain-db])))
    (is (= {:db true} @db/app-db))
    (is (nil? (dispatch-sync [::plain-fx])))
    (is (= {:fx true} @db/app-db))
    (is (thrown-with-msg? Exception #"general path"
                          (dispatch-sync [::custom])))))

(deftest plain-handler-errors-preserve-interceptor-context
  (let [cause (ex-info "handler failed" {:source :test})
        failing (fn [_ _] (throw cause))
        error-for (fn [interceptors]
                    (events/reg-event-db ::failing interceptors failing)
                    (try
                      (dispatch-sync [::failing])
                      nil
                      (catch Exception e e)))
        plain-error (error-for nil)
        general-error (error-for [(i/->interceptor :id :identity)])]
    (is (= (select-keys (ex-data plain-error) [:interceptor :direction :event-v])
           (select-keys (ex-data general-error) [:interceptor :direction :event-v])))
    (is (= {:interceptor :db-handler :direction :before :event-v [::failing]}
           (select-keys (ex-data plain-error) [:interceptor :direction :event-v])))
    (is (identical? cause (ex-cause plain-error)))
    (is (identical? cause (ex-cause general-error)))))


(deftest replacing-db-coeffect-applies-to-plain-handlers
  (events/reg-cofx :db #(assoc % :db {:replacement true} :extra 42))
  (events/reg-event-db ::db-event (fn [db _] {:received db}))
  (events/reg-event-fx ::fx-event
                       (fn [cofx _]
                         {:db {:received (:db cofx) :extra (:extra cofx)}}))
  (dispatch-sync [::db-event])
  (is (= {:replacement true} (:received @db/app-db)))
  (dispatch-sync [::fx-event])
  (is (= {:received {:replacement true} :extra 42} @db/app-db)))

(deftest clearing-db-coeffect-applies-to-plain-handlers
  (let [warnings (atom [])]
    (events/clear-cofx :db)
    (events/reg-event-fx ::event
                         (fn [cofx _]
                           {:db {:db-present? (contains? cofx :db)}}))
    (with-redefs [events/warn! #(swap! warnings conj (vec %&))]
      (dispatch-sync [::event]))
    (is (= {:db-present? false} @db/app-db))
    (is (= 1 (count @warnings)))))

(deftest throwing-db-coeffect-replacement-uses-general-error-path
  (let [cause (ex-info "replacement failed" {})]
    (events/reg-cofx :db (fn [_] (throw cause)))
    (events/reg-event-db ::event (fn [db _] db))
    (let [error (try (dispatch-sync [::event]) nil (catch Exception e e))]
      (is (= :coeffects (:interceptor (ex-data error))))
      (is (= :before (:direction (ex-data error))))
      (is (identical? cause (ex-cause error))))))

(deftest handle-returns-general-context-for-plain-events
  (events/reg-event-db ::plain (fn [db _] (assoc db :n 1)))
  (let [context (events/handle [::plain])]
    (is (= {:n 1} (i/get-effect context :db)))
    (is (= [::plain] (i/get-coeffect context :event)))
    (is (= [::plain] (i/get-coeffect context :original-event)))
    (is (contains? (i/get-coeffect context) :db))
    (is (= [:coeffects :do-fx :db-handler]
           (map :id (take 3 (:stack context)))))
    (is (= 6 (count (:stack context))))
    (is (empty? (:queue context)))))

(ns glimmer.re-frame-test
  (:require [clojure.test :refer [deftest is use-fixtures]]
            [glimmer.backend :as b]
            [glimmer.core :as ui]
            [glimmer.mock-backend :as mock]
            [glimmer.ratom :as r]
            [glimmer.re-frame :as rf]
            [glimmer.re-frame.db :as db]
            [glimmer.re-frame.events :as events]
            [glimmer.re-frame.subs :as subs]))

(def baseline-handlers @events/kind->id->handler)

(defn run-next-task! [tasks]
  (let [[old _] (swap-vals! tasks #(vec (rest %)))]
    (if-let [task (first old)]
      (task)
      (throw (ex-info "no scheduled task" {})))))

(defn run-all-tasks! [tasks]
  (loop [n 0]
    (when (seq @tasks)
      (when (> n 1000)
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
      (subs/clear-subscription-cache!)
      (try
        (test)
        (finally
          (b/register! backend)
          (reset! b/loop-running? false)
          (reset! db/app-db {})
          (reset! events/kind->id->handler baseline-handlers)
          (events/purge-event-queue)
          (reset! events/scheduled? false)
          (subs/clear-subscription-cache!))))))

(deftest facade-exposes-the-retained-api
  (is (identical? db/app-db rf/app-db))
  (doseq [sym '[app-db dispatch dispatch-sync
                reg-event-db reg-event-fx reg-event-ctx clear-event
                reg-fx clear-fx reg-cofx clear-cofx inject-cofx
                reg-sub subscribe clear-sub clear-subscription-cache!
                ->interceptor enqueue get-coeffect assoc-coeffect
                get-effect assoc-effect path trim-v unwrap enrich after on-changes
                purge-event-queue]]
    (is (some? (resolve (symbol "glimmer.re-frame" (name sym))))
        (str "missing facade var " sym))))

(deftest counter-dispatches-subscribes-renders-and-cleans-up
  (let [tasks (atom [])
        win (mock/widget :window {})]
    (b/register! (assoc mock/backend :schedule #(swap! tasks conj %)))
    (reset! b/loop-running? true)
    (reset! db/app-db {:count 0})
    (rf/reg-event-db ::inc (fn [db _] (update db :count inc)))
    (rf/reg-sub :count (fn [db _] (:count db)))
    (let [counter (fn []
                    [:button {:label (str "Count: " @(rf/subscribe [:count]))
                              :on-click #(rf/dispatch [::inc])}])
          mirror (fn []
                   [:label {:label (str "Count: " @(rf/subscribe [:count]))}])
          root (ui/mount win :window [:vbox [counter] [mirror]])
          vbox (first (mock/children win))
          button (first (mock/children vbox))
          label (second (mock/children vbox))]
      (is (= "Count: 0" (get-in @button [:props :label])))
      (is (= "Count: 0" (get-in @label [:props :label])))
      (is (= 1 (count @subs/query->reaction)))
      ((get-in @button [:props :on-click]))
      (is (= "Count: 0" (get-in @button [:props :label])))
      (run-next-task! tasks)
      (is (= "Count: 0" (get-in @button [:props :label])))
      (run-all-tasks! tasks)
      (is (= "Count: 1" (get-in @button [:props :label])))
      (is (= "Count: 1" (get-in @label [:props :label])))
      (is (= 2 (count @(:watches (subs/subscribe [:count])))))
      (ui/unmount! root win :window)
      (is (empty? @subs/query->reaction))
      (is (empty? @(:watches db/app-db))))))

(deftest facade-supports-context-events-custom-effects-and-clearing
  (let [seen (atom nil)]
    (rf/reg-cofx ::answer #(assoc % :answer 42))
    (rf/reg-fx ::save #(reset! seen %))
    (rf/reg-event-ctx ::event
                      [rf/trim-v (rf/inject-cofx ::answer)]
                      (fn [context]
                        (-> context
                            (rf/assoc-effect ::save {:answer (rf/get-coeffect context :answer)
                                                     :event (rf/get-coeffect context :event)})
                            (rf/assoc-effect :db {:done true}))))
    (rf/dispatch-sync [::event :payload])
    (is (= {:answer 42 :event [:payload]} @seen))
    (is (= {:done true} @db/app-db))
    (rf/clear-event ::event)
    (rf/clear-fx ::save)
    (rf/clear-cofx ::answer)
    (is (nil? (events/get-handler :event ::event)))
    (is (nil? (events/get-handler :fx ::save)))
    (is (nil? (events/get-handler :cofx ::answer)))
    (is (nil? (rf/purge-event-queue)))))

(deftest facade-supports-fx-events-and-sub-cleanup
  (rf/reg-event-fx ::event (fn [_ _] {:db {:done true}}))
  (rf/dispatch-sync [::event])
  (is (= {:done true} @db/app-db))
  (rf/reg-sub :done (fn [db _] (:done db)))
  (is (true? @(rf/subscribe [:done])))
  (rf/clear-sub :done)
  (is (nil? (events/get-handler :sub :done)))
  (rf/clear-subscription-cache!)
  (is (empty? @subs/query->reaction)))


(deftest single-component-query-is-stable-across-rerenders
  (let [win (mock/widget :window {})
        runs (atom 0)
        local (r/atom 0)]
    (reset! db/app-db {:count 0})
    (rf/reg-event-db ::inc (fn [db _] (update db :count inc)))
    (rf/reg-sub :count (fn [db _]
                         (swap! runs inc)
                         (:count db)))
    (let [counter (fn []
                    [:label {:label (str @local ":" @(rf/subscribe [:count]))}])
          root (ui/mount win :window [counter])
          query (subs/subscribe [:count])]
      (is (= 1 @runs))
      (rf/dispatch-sync [::inc])
      (is (= 2 @runs))
      (is (identical? query (subs/subscribe [:count])))
      (is (= 1 (count @(:watches query))))
      (reset! local 1)
      (is (= 2 @runs))
      (is (identical? query (subs/subscribe [:count])))
      (ui/unmount! root win :window)
      (is (empty? @subs/query->reaction))
      (is (empty? @(:watches db/app-db))))))

(deftest single-component-nested-query-chain-is-stable
  (let [win (mock/widget :window {})
        runs (atom {:count 0 :doubled 0})]
    (reset! db/app-db {:count 0})
    (rf/reg-event-db ::inc (fn [db _] (update db :count inc)))
    (rf/reg-sub :count (fn [db _]
                         (swap! runs update :count inc)
                         (:count db)))
    (rf/reg-sub :doubled :<- [:count] :->
                (fn [count]
                  (swap! runs update :doubled inc)
                  (* 2 count)))
    (let [component (fn [] [:label {:label (str @(rf/subscribe [:doubled]))}])
          root (ui/mount win :window [component])
          count-query (subs/subscribe [:count])
          doubled-query (subs/subscribe [:doubled])]
      (rf/dispatch-sync [::inc])
      (is (= {:count 2 :doubled 2} @runs))
      (is (identical? count-query (subs/subscribe [:count])))
      (is (identical? doubled-query (subs/subscribe [:doubled])))
      (is (= "2" (get-in @(first (mock/children win)) [:props :label])))
      (ui/unmount! root win :window)
      (is (empty? @subs/query->reaction))
      (is (empty? @(:watches db/app-db))))))

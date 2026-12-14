(ns glimmer.re-frame.subs
  "Cached reactive subscriptions for glimmer.re-frame.
  Adapted from re-frame.subs (MIT), using glimmer.ratom reactions."
  (:require [glimmer.ratom :as r]
            [glimmer.re-frame.db :as db]
            [glimmer.re-frame.events :as events]))

(defonce query->reaction (atom {}))
(defonce ^:private construction-lock (Object.))

(defn cache-lookup [query-v]
  (get @query->reaction query-v))

(defn clear-subscription-cache! []
  (doseq [[_ reaction] @query->reaction]
    (r/dispose! reaction))
  (when (seq @query->reaction)
    (events/warn! "subscription cache is not empty after clearing"))
  nil)

(defn clear-sub
  ([] (events/clear-handlers :sub))
  ([query-id] (events/clear-handlers :sub query-id)))

(defn cache-and-return [query-v reaction]
  (r/add-on-dispose!
   reaction
   (fn []
     (swap! query->reaction
            (fn [cache]
              (if (identical? reaction (get cache query-v))
                (dissoc cache query-v)
                cache)))))
  (let [canonical (get (swap! query->reaction
                              (fn [cache]
                                (if (contains? cache query-v)
                                  cache
                                  (assoc cache query-v reaction))))
                       query-v)]
    (if (identical? reaction canonical)
      reaction
      (do (r/dispose! reaction)
          canonical))))

(defn- dispose-new-subscriptions! [previous-cache]
  (doseq [[query-v reaction] @query->reaction
          :when (not (contains? previous-cache query-v))]
    (r/dispose! reaction)))

(defn subscribe [query-v]
  (when-not (and (vector? query-v) (seq query-v))
    (throw (ex-info "subscribe requires a non-empty query vector" {:query query-v})))
  (or (cache-lookup query-v)
      (locking construction-lock
        (or (cache-lookup query-v)
            (when-let [handler-fn (events/get-handler :sub (first query-v) true)]
              (let [previous-cache @query->reaction]
                (try
                  (cache-and-return query-v (handler-fn db/app-db query-v))
                  (catch Throwable error
                    (dispose-new-subscriptions! previous-cache)
                    (throw error)))))))))

(defn- map-vals [f m]
  (into (empty m)
        (map (fn [[k v]] [k (f v)]))
        m))

(defn map-signals [f signals]
  (cond
    (satisfies? r/IReactiveCell signals) (f signals)
    (sequential? signals) (map f signals)
    (map? signals) (map-vals f signals)
    :else (throw (ex-info "subscription inputs must be a cell, sequence or map"
                          {:signals signals}))))

(defn deref-input-signals [signals]
  (map-signals deref signals))

(defn- sugar [query-id & args]
  (let [[op f :as computation] (take-last 2 args)
        [input-args computation-fn]
        (if (or (= 1 (count computation)) (fn? op) (vector? op))
          [(butlast args) (last args)]
          (let [input-args (drop-last 2 args)]
            (case op
              :-> [input-args (fn [db _] (f db))]
              :=> [input-args (fn [db query-v]
                                (let [[_ & parameters] query-v]
                                  (apply f db parameters)))]
              (throw (ex-info "reg-sub expects :-> or :=> before the computation function"
                              {:query-id query-id :operator op})))))
        inputs-fn
        (case (count input-args)
          0 (fn [_ _] db/app-db)
          1 (let [inputs-fn (first input-args)]
              (when-not (fn? inputs-fn)
                (throw (ex-info "reg-sub expects an input signals function"
                                {:query-id query-id :inputs inputs-fn})))
              inputs-fn)
          2 (let [[marker query-v] input-args]
              (when-not (and (= :<- marker) (vector? query-v))
                (throw (ex-info "reg-sub expects :<- followed by a query vector"
                                {:query-id query-id :inputs input-args})))
              (fn [_ _] (subscribe query-v)))
          (let [pairs (partition 2 input-args)]
            (when-not (every? (fn [[marker query-v]]
                                (and (= :<- marker) (vector? query-v)))
                              pairs)
              (throw (ex-info "reg-sub expects :<- query-vector pairs"
                              {:query-id query-id :inputs input-args})))
            (fn [_ _]
              (map (fn [[_ query-v]] (subscribe query-v)) pairs))))]
    [inputs-fn computation-fn]))

(defn reg-sub [query-id & args]
  (let [[inputs-fn computation-fn] (apply sugar query-id args)]
    (events/register-handler
     :sub query-id
     (fn [_ query-v]
       (let [subscriptions (inputs-fn query-v nil)]
         (r/make-reaction
          (fn []
            (computation-fn (deref-input-signals subscriptions) query-v))
          {:auto-dispose? true}))))))

(ns glimmer.re-frame.interceptor
  "Interceptors and standard event-handler adapters for glimmer.re-frame.
  Adapted from re-frame's interceptor.cljc and std_interceptors.cljc (MIT)."
  (:require [clojure.set :as set]))

(def mandatory-interceptor-keys #{:id :after :before})
(def optional-interceptor-keys #{:comment})

(defn interceptor? [m]
  (and (map? m)
       (= mandatory-interceptor-keys
          (set/difference (set (keys m)) optional-interceptor-keys))))

(defn ->interceptor
  [& {:keys [id comment before after]}]
  (cond-> {:id (or id :unnamed) :before before :after after}
    comment (assoc :comment comment)))

(defn get-effect
  ([context] (:effects context))
  ([context key] (get-in context [:effects key]))
  ([context key not-found] (get-in context [:effects key] not-found)))

(defn assoc-effect [context key value]
  (assoc-in context [:effects key] value))

(defn update-effect [context key f & args]
  (apply update-in context [:effects key] f args))

(defn get-coeffect
  ([context] (:coeffects context))
  ([context key] (get-in context [:coeffects key]))
  ([context key not-found] (get-in context [:coeffects key] not-found)))

(defn assoc-coeffect [context key value]
  (assoc-in context [:coeffects key] value))

(defn update-coeffect [context key f & args]
  (apply update-in context [:coeffects key] f args))

(defn- exception->ex-info [error interceptor direction]
  (ex-info (str "Interceptor Exception: " (ex-message error))
           {:direction direction :interceptor (:id interceptor)}
           error))

(defn- invoke-interceptor-fn [context interceptor direction]
  (if-let [f (get interceptor direction)]
    (try
      (f context)
      (catch Exception error
        (throw (exception->ex-info error interceptor direction))))
    context))

(defn- invoke-interceptors [context direction]
  (loop [context context]
    (if-let [queue (seq (:queue context))]
      (let [interceptor (first queue)]
        (recur (-> context
                   (assoc :queue (next queue)
                          :stack (conj (:stack context) interceptor))
                   (invoke-interceptor-fn interceptor direction))))
      context)))

(defn enqueue [context interceptors]
  (update context :queue
          (fn [queue]
            (seq (concat (or queue []) interceptors)))))

(defn- context [event interceptors]
  (-> {:stack []}
      (assoc-coeffect :event event)
      (assoc-coeffect :original-event event)
      (enqueue interceptors)))

(defn- change-direction [context]
  (assoc context :queue (reverse (:stack context))))

(defn- execute* [ctx]
  (-> ctx
      (invoke-interceptors :before)
      change-direction
      (invoke-interceptors :after)))

(defn execute
  "Execute interceptors before-forward/after-reverse around event-v.
  Exceptions carry :event-v, :interceptor and :direction, retaining the cause."
  [event-v interceptors]
  (try
    (execute* (context event-v interceptors))
    (catch Exception error
      (throw (ex-info (ex-message error)
                      (assoc (ex-data error) :event-v event-v)
                      (or (ex-cause error) error))))))

(def unwrap
  (->interceptor
   :id :unwrap
   :before (fn [context]
             (let [[_ payload :as event] (get-coeffect context :event)]
               (when-not (and (vector? event) (= 2 (count event)) (map? payload))
                 (throw (ex-info "unwrap expects [event-id payload-map]" {:event event})))
               (assoc-coeffect context :event payload)))
   :after (fn [context]
            (assoc-coeffect context :event
                            (get-coeffect context :original-event)))))

(def trim-v
  (->interceptor
   :id :trim-v
   :before (fn [context]
             (let [event (get-coeffect context :event)]
               (when-not (vector? event)
                 (throw (ex-info "trim-v expects an event vector" {:event event})))
               (update-coeffect context :event subvec 1)))
   :after (fn [context]
            (assoc-coeffect context :event
                            (get-coeffect context :original-event)))))

(defn db-handler->interceptor [handler-fn]
  (->interceptor
   :id :db-handler
   :before (fn [context]
             (let [{:keys [db event]} (get-coeffect context)]
               (assoc-effect context :db (handler-fn db event))))))

(defn fx-handler->interceptor [handler-fn]
  (->interceptor
   :id :fx-handler
   :before (fn [context]
             (let [{:keys [event] :as coeffects} (get-coeffect context)]
               (assoc context :effects (handler-fn coeffects event))))))

(defn ctx-handler->interceptor [handler-fn]
  (->interceptor :id :ctx-handler :before handler-fn))

(defn path [& args]
  (let [path (vec (flatten args))
        history-key ::path-history]
    (when (empty? path)
      (throw (ex-info "path interceptor requires at least one path element" {})))
    (->interceptor
     :id :path
     :comment {:path path}
     :before (fn [context]
               (let [original-db (get-coeffect context :db)]
                 (-> context
                     (update history-key conj original-db)
                     (assoc-coeffect :db (get-in original-db path)))))
     :after (fn [context]
              (let [history (history-key context)
                    original-db (peek history)
                    context' (-> (assoc context history-key (pop history))
                                 (assoc-coeffect :db original-db))
                    db (get-effect context :db ::not-found)]
                (if (= db ::not-found)
                  context'
                  (assoc-effect context' :db (assoc-in original-db path db))))))))

(defn enrich [f]
  (->interceptor
   :id :enrich
   :after (fn [context]
            (let [event (get-coeffect context :event)
                  previous-db (if (contains? (get-effect context) :db)
                                (get-effect context :db)
                                (get-coeffect context :db))
                  new-db (f previous-db event)]
              (assoc-effect context :db (or new-db previous-db))))))

(defn after [f]
  (->interceptor
   :id :after
   :after (fn [context]
            (let [db (if (contains? (get-effect context) :db)
                       (get-effect context :db)
                       (get-coeffect context :db))
                  event (get-coeffect context :event)]
              (f db event)
              context))))

(defn on-changes [f out-path & in-paths]
  (->interceptor
   :id :on-changes
   :after (fn [context]
            (let [new-db (get-effect context :db)
                  old-db (get-coeffect context :db)
                  new-inputs (map #(get-in new-db %) in-paths)
                  old-inputs (map #(get-in old-db %) in-paths)
                  changed? (and (contains? (get-effect context) :db)
                                (some false? (map identical? new-inputs old-inputs)))]
              (if changed?
                (assoc-effect context :db
                              (assoc-in new-db out-path (apply f new-inputs)))
                context)))))

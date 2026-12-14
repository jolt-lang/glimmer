(ns glimmer.re-frame.events
  "Registration, event handling, effects and coeffects for glimmer.re-frame.
  Adapted from re-frame's registrar, events, cofx, fx and router namespaces (MIT)."
  (:require [glimmer.backend :as b]
            [glimmer.re-frame.db :as db]
            [glimmer.re-frame.interceptor :as i]))

(def kinds #{:event :sub :fx :cofx})
(defonce kind->id->handler (atom {}))

(defn warn! [& args]
  (binding [*out* *err*]
    (apply println "glimmer.re-frame:" args))
  nil)

(defn get-handler
  ([kind id] (get-handler kind id false))
  ([kind id required?]
   (let [handler (get-in @kind->id->handler [kind id])]
     (when (and required? (nil? handler))
       (warn! "no" kind "handler registered for" id))
     handler)))

(defn register-handler [kind id handler-fn]
  (assert (kinds kind))
  (swap! kind->id->handler assoc-in [kind id] handler-fn)
  handler-fn)

(defn clear-handlers
  ([kind]
   (assert (kinds kind))
   (swap! kind->id->handler dissoc kind)
   nil)
  ([kind id]
   (assert (kinds kind))
   (if (get-handler kind id)
     (swap! kind->id->handler update kind dissoc id)
     (warn! "can't clear" kind "handler for" id "- not found"))
   nil))

(defn reg-fx [id handler]
  (register-handler :fx id handler))

(defn clear-fx
  ([] (clear-handlers :fx))
  ([id] (clear-handlers :fx id)))

(defn reg-cofx [id handler]
  (register-handler :cofx id handler))

(defn clear-cofx
  ([] (clear-handlers :cofx))
  ([id] (clear-handlers :cofx id)))

(defn inject-cofx
  ([id]
   (i/->interceptor
    :id :coeffects
    :before (fn [context]
              (if-let [handler (get-handler :cofx id)]
                (update context :coeffects handler)
                (do (warn! "no cofx handler registered for" id)
                    context)))))
  ([id value]
   (i/->interceptor
    :id :coeffects
    :before (fn [context]
              (if-let [handler (get-handler :cofx id)]
                (update context :coeffects handler value)
                (do (warn! "no cofx handler registered for" id)
                    context))))))

(def initial-db-coeffect (fn [coeffects] (assoc coeffects :db @db/app-db)))
(reg-cofx :db initial-db-coeffect)
(def inject-db (inject-cofx :db))

(declare dispatch)

(defn- run-effects! [effects]
  (when (contains? effects :db)
    (when-let [handler (get-handler :fx :db true)]
      (handler (:db effects))))
  (doseq [[effect-key effect-value] (dissoc effects :db)]
    (if-let [handler (get-handler :fx effect-key)]
      (handler effect-value)
      (warn! "no handler registered for effect" effect-key "- ignoring"))))

(def do-fx
  (i/->interceptor
   :id :do-fx
   :after (fn [context]
            (run-effects! (:effects context))
            context)))

(reg-fx :db
        (fn [value]
          (when-not (identical? @db/app-db value)
            (reset! db/app-db value))))

(reg-fx :fx
        (fn [effects]
          (if-not (sequential? effects)
            (warn! ":fx expects a sequential collection, got" (type effects))
            (doseq [[effect-key effect-value] (remove nil? effects)]
              (if (= :db effect-key)
                (warn! ":fx should not contain a :db effect")
                (if-let [handler (get-handler :fx effect-key)]
                  (handler effect-value)
                  (warn! "no handler registered for effect" effect-key "- ignoring")))))))

(reg-fx :dispatch
        (fn [event]
          (if-not (vector? event)
            (warn! ":dispatch expects an event vector, got" event)
            (dispatch event))))

(reg-fx :dispatch-n
        (fn [events]
          (if-not (sequential? events)
            (warn! ":dispatch-n expects a sequential collection, got" events)
            (doseq [event (remove nil? events)]
              (dispatch event)))))

(defn- flatten-interceptors [interceptors]
  (vec (remove nil? (flatten interceptors))))

(defn- -reg-event [id interceptors handler->interceptor handler kind]
  (let [custom (flatten-interceptors interceptors)
        chain (flatten-interceptors
               [inject-db do-fx custom (handler->interceptor handler)])]
    (register-handler
     :event id
     (if (and (empty? custom) (#{:db :fx} kind))
       (with-meta chain {::plain-handler handler ::handler-kind kind})
       chain))))

(defn reg-event-db
  ([id handler] (reg-event-db id nil handler))
  ([id interceptors handler]
   (-reg-event id interceptors i/db-handler->interceptor handler :db)))

(defn reg-event-fx
  ([id handler] (reg-event-fx id nil handler))
  ([id interceptors handler]
   (-reg-event id interceptors i/fx-handler->interceptor handler :fx)))

(defn reg-event-ctx
  ([id handler] (reg-event-ctx id nil handler))
  ([id interceptors handler]
   (-reg-event id interceptors i/ctx-handler->interceptor handler :ctx)))

(defn clear-event
  ([] (clear-handlers :event))
  ([id] (clear-handlers :event id)))

(def ^:dynamic *handling* nil)

(defn- plain-error [error interceptor direction event-v]
  (ex-info (str "Interceptor Exception: " (ex-message error))
           {:interceptor interceptor :direction direction :event-v event-v}
           error))

(defn- execute-plain! [kind handler event-v]
  (let [effects (try
                  (case kind
                    :db {:db (handler @db/app-db event-v)}
                    :fx (handler {:db @db/app-db
                                  :event event-v
                                  :original-event event-v}
                                 event-v))
                  (catch Exception error
                    (throw (plain-error error
                                        (if (= :db kind) :db-handler :fx-handler)
                                        :before event-v))))]
    (try
      (run-effects! effects)
      (catch Exception error
        (throw (plain-error error :do-fx :after event-v))))))

(defn- original-db-coeffect? []
  (identical? initial-db-coeffect (get-handler :cofx :db)))

(defn- handle* [event-v allow-fast-path?]
  (when-not (and (vector? event-v) (seq event-v))
    (throw (ex-info "dispatch requires a non-empty event vector" {:event event-v})))
  (let [event-id (first event-v)]
    (if-let [interceptors (get-handler :event event-id true)]
      (if *handling*
        (throw (ex-info "dispatch-sync cannot run inside an event handler; use dispatch"
                        {:current-event *handling* :event event-v}))
        (binding [*handling* event-v]
          (let [{::keys [plain-handler handler-kind]} (meta interceptors)]
            (if (and allow-fast-path? plain-handler (original-db-coeffect?))
              (execute-plain! handler-kind plain-handler event-v)
              (i/execute event-v interceptors)))))
      nil)))

(defn handle [event-v]
  (handle* event-v false))

(defn- dispatch-event! [event-v]
  (handle* event-v true))

(declare schedule-pending!)

(defn dispatch-sync [event-v]
  (try
    (dispatch-event! event-v)
    (finally
      ;; Events the handler dispatched were queued without scheduling a drain,
      ;; so that they run after this handler finishes rather than inside it.
      (when-not *handling*
        (schedule-pending!))))
  nil)


(defonce event-queue (atom []))
(defonce scheduled? (atom false))

(declare drain-queue!)

(defn purge-event-queue []
  (reset! event-queue [])
  nil)

(defn- schedule-drain! []
  (try
    (b/schedule drain-queue!)
    (catch Throwable error
      (reset! scheduled? false)
      (throw error))))

(defn- schedule-pending!
  "Schedule a drain when events are queued and no drain is scheduled."
  []
  (when (and (seq @event-queue)
             (compare-and-set! scheduled? false true))
    (schedule-drain!))
  nil)

(defn dispatch [event]
  (when-not (and (vector? event) (seq event))
    (throw (ex-info "dispatch requires a non-empty event vector" {:event event})))
  (swap! event-queue conj event)
  ;; Inside a handler (or a render a handler's effects caused) the event only
  ;; queues: with an inline scheduler a drain here would run the child inside
  ;; its parent. dispatch-sync and drain-queue! schedule it once the handler
  ;; returns.
  (when-not *handling*
    (schedule-pending!))
  nil)

(defn finish-drain! []
  (reset! scheduled? false)
  (schedule-pending!))

(defn drain-queue! []
  (let [[batch _] (swap-vals! event-queue (constantly []))]
    (try
      (doseq [event batch]
        (dispatch-event! event))
      (catch Throwable error
        (purge-event-queue)
        (throw error))
      (finally
        (finish-drain!)))))

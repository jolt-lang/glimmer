(ns glimmer.re-frame
  "Lean re-frame API for Jolt and Glimmer reactive components.
  Event and subscription mechanics are adapted from re-frame (MIT)."
  (:require [glimmer.re-frame.db :as db]
            [glimmer.re-frame.events :as events]
            [glimmer.re-frame.interceptor :as i]
            [glimmer.re-frame.subs :as subs]))

(def app-db db/app-db)

(def dispatch events/dispatch)
(def dispatch-sync events/dispatch-sync)
(def purge-event-queue events/purge-event-queue)

(def reg-event-db events/reg-event-db)
(def reg-event-fx events/reg-event-fx)
(def reg-event-ctx events/reg-event-ctx)
(def clear-event events/clear-event)

(def reg-fx events/reg-fx)
(def clear-fx events/clear-fx)
(def reg-cofx events/reg-cofx)
(def clear-cofx events/clear-cofx)
(def inject-cofx events/inject-cofx)

(def reg-sub subs/reg-sub)
(def subscribe subs/subscribe)
(def clear-sub subs/clear-sub)
(def clear-subscription-cache! subs/clear-subscription-cache!)

(def ->interceptor i/->interceptor)
(def enqueue i/enqueue)
(def get-coeffect i/get-coeffect)
(def assoc-coeffect i/assoc-coeffect)
(def get-effect i/get-effect)
(def assoc-effect i/assoc-effect)
(def path i/path)
(def trim-v i/trim-v)
(def unwrap i/unwrap)
(def enrich i/enrich)
(def after i/after)
(def on-changes i/on-changes)

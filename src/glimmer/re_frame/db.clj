(ns glimmer.re-frame.db
  "Application state for glimmer.re-frame. Adapted from re-frame.db (MIT)."
  (:require [glimmer.ratom :as r]))

(def app-db (r/atom {}))

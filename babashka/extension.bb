(ns vis-reel.extension
  (:require [vis-reel.core :as core]))

(defn- guide
  []
  (core/guide))

(defn- timeline
  [script opts]
  (core/timeline script opts))

(defn- frames
  [script opts]
  (core/frames script opts))

(defn- render
  [script opts]
  (core/render script opts))

(defn- gif
  [script output opts]
  (core/gif script output opts))

(defn- flicker
  [path opts]
  (core/flicker path opts))

(defn- inspect
  [script opts]
  (core/inspect script opts))

(defn- strip
  [script opts]
  (core/strip script opts))

(defn- new
  [path opts]
  (core/new path opts))

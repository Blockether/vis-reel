(ns vis-reel.extension
  (:require [vis-reel.core :as core]))

(defn- reel--guide
  []
  (core/guide))

(defn- reel--timeline
  [script opts]
  (core/timeline script opts))

(defn- reel--frames
  [script opts]
  (core/frames script opts))

(defn- reel--render
  [script opts]
  (core/render script opts))

(defn- reel--gif
  [script output opts]
  (core/gif script output opts))

(defn- reel--flicker
  [path opts]
  (core/flicker path opts))

(defn- reel--inspect
  [script opts]
  (core/inspect script opts))

(defn- reel--strip
  [script opts]
  (core/strip script opts))

(defn- reel--new
  [path opts]
  (core/new path opts))

(def vis-prompt
  "Use `reel` to make a video in one Python file with `fframes`.
Before the first video in this session, read the full guide with `(reel/guide)`.
Start with `(reel/new \"videos/intro.py\")`, then write the video. Run `(reel/frames \"videos/intro.py\")` and look at the attached PNGs. Fix the findings. Check the motion with `(reel/strip \"videos/intro.py\")` and run `(reel/inspect \"videos/intro.py\")`. Then run `(reel/render \"videos/intro.py\")`.
")

(defn- prompt
  [_env]
  ;; The runtime supplies this text in the bind reply.
  nil)

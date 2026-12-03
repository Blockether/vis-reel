(ns vis-reel.pixels
  (:require [clojure.java.io :as io]
            [clojure.string :as str])
  (:import [java.io BufferedInputStream ByteArrayOutputStream]
           [java.util Arrays]))

(defn- fail! [message] (throw (ex-info message {})))

(defn- ppm-line [^BufferedInputStream stream]
  (let [out (ByteArrayOutputStream.)]
    (loop []
      (let [b (.read stream)]
        (cond
          (= b 10) (.toString out "US-ASCII")
          (= b -1) (when (pos? (.size out)) (fail! "ffmpeg produced an incomplete RGB frame"))
          (>= (.size out) 128) (fail! "ffmpeg did not produce RGB frames")
          :else (do (.write out b) (recur)))))))

(defn- read-frame [stream]
  (when-let [magic (ppm-line stream)]
    (when-not (= "P6" magic) (fail! "ffmpeg did not produce RGB frames"))
    (let [[width height :as dims] (mapv parse-long (str/split (or (ppm-line stream) "") #"\s+"))]
      (when-not (and (= 2 (count dims)) (every? #(and % (<= 1 % 320)) dims))
        (fail! "ffmpeg did not produce RGB frames"))
      (when-not (= "255" (ppm-line stream)) (fail! "ffmpeg did not produce 8-bit RGB frames"))
      (let [size (* width height 3)
            data (.readNBytes ^BufferedInputStream stream (int size))]
        (when-not (= size (alength ^bytes data)) (fail! "ffmpeg produced an incomplete RGB frame"))
        [width height data]))))

(defn- channel [^bytes data i] (bit-and 255 (aget data i)))

(defn- distance [a b i]
  (+ (abs (- (channel a i) (channel b i)))
     (abs (- (channel a (+ i 1)) (channel b (+ i 1))))
     (abs (- (channel a (+ i 2)) (channel b (+ i 2))))))

(defn- compare-frames [^bytes before ^bytes current ^bytes after width height]
  (if (or (Arrays/equals before current) (Arrays/equals current after))
    [0.0 0.0]
    (let [tile 12
          cols (quot (+ width (dec tile)) tile)
          rows (quot (+ height (dec tile)) tile)
          n (* cols rows)
          counts (int-array n)
          low (int-array (repeat (* 3 n) 255))
          high (int-array (* 3 n))]
      (dotimes [y height]
        (dotimes [x width]
          (let [i (* 3 (+ x (* width y)))]
            (when (and (not (zero? (distance current after i)))
                       (> (distance before current i) 24)
                       (<= (distance before after i) 12))
              (let [k (+ (quot x tile) (* cols (quot y tile)))]
                (aset counts k (int (inc (aget counts k))))
                (dotimes [c 3]
                  (let [j (+ (* k 3) c)
                        value (channel current (+ i c))]
                    (aset low j (int (min (aget low j) value)))
                    (aset high j (int (max (aget high j) value))))))))))
      (let [dense (reduce (fn [sum k]
                            (let [area (* (min tile (- width (* (mod k cols) tile)))
                                          (min tile (- height (* (quot k cols) tile))))
                                  flashed (aget counts k)
                                  spread (reduce + (for [c (range (* k 3) (+ (* k 3) 3))]
                                                     (- (aget high c) (aget low c))))]
                              (if (and (>= (* 4 flashed) (* 3 area)) (<= spread 24))
                                (+ sum flashed) sum))) 0 (range n))
            size (* width height)]
        [(/ (* 100.0 (reduce + counts)) size) (/ (* 100.0 dense) size)]))))

(defn check-frames [file flash-limit flat-limit]
  (with-open [stream (BufferedInputStream. (io/input-stream (str file)))]
    (loop [before nil current nil index 0 flashes [] vanished []]
      (if-let [[width height after] (read-frame stream)]
        (if (>= index 2)
          (do
            (when-not (= (alength ^bytes before) (alength ^bytes current) (alength ^bytes after))
              (fail! "frame size changed during the flicker check"))
            (let [[flash flat] (compare-frames before current after width height)]
              (recur current after (inc index)
                     (cond-> flashes (>= flash flash-limit) (conj {:frame (dec index) :percent flash}))
                     (cond-> vanished (>= flat flat-limit) (conj {:frame (dec index) :percent flat})))))
          (recur current after (inc index) flashes vanished))
        {:checked-frames index :flicker-frames flashes :vanished-frames vanished}))))

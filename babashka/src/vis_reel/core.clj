(ns vis-reel.core
  (:require [babashka.fs :as fs]
            [cheshire.core :as json]
            [clojure.java.io :as io]
            [clojure.string :as str]
            [vis-reel.pixels :as pixels]
            [vis.extension :as vis]))

(def ^:private max-attachment-bytes (* 64 1024 1024))
(def ^:private release-url "https://github.com/Blockether/fframes-python/releases")
(def ^:private fframes-version "0.1.2")

(defn- fail! [message] (throw (ex-info message {})))

(defn- service! [symbol & args]
  (if-let [f (resolve symbol)]
    (apply f args)
    (fail! (str "Update Vis to use the " (name symbol) " service."))))

(defn- root [] (fs/path (service! 'vis.extension/workspace-root)))
(defn- tmp [] (fs/path (service! 'vis.extension/temp-dir)))

(defn- path-in [base path]
  (let [path (fs/expand-home path)]
    (if (fs/absolute? path) path (fs/path base path))))

(defn- script-stem [path]
  (let [filename (str (fs/file-name path))
        dot (str/last-index-of filename ".")]
    (if (and dot (pos? dot) (< dot (dec (count filename)))) (subs filename 0 dot) filename)))

(defn- scratch [script kind]
  (fs/path (tmp) "vis-reel" (script-stem script) kind))

(defn- wheel-url []
  (let [os (str/lower-case (System/getProperty "os.name"))
        arch (System/getProperty "os.arch")
        arm? (#{"aarch64" "arm64"} arch)
        x64? (#{"x86_64" "amd64"} arch)
        platform (cond
                   (and (str/includes? os "mac") arm?) "macosx_15_0_arm64"
                   (and (str/includes? os "linux") arm?) "manylinux_2_35_aarch64"
                   (and (str/includes? os "linux") x64?) "manylinux_2_35_x86_64"
                   (and (str/includes? os "windows") x64?) "win_amd64")]
    (when-not platform
      (fail! "No fframes wheel for this platform. Set FFRAMES_PYTHON to a Python with fframes."))
    (str release-url "/download/v" fframes-version "/fframes-" fframes-version
         "-cp310-abi3-" platform ".whl")))

(defn- venv-python [script]
  (let [real-script (fs/real-path script)]
    (some (fn [parent]
            (let [venv (fs/path parent ".venv")]
              (when (and (fs/directory? venv)
                         (or (seq (fs/glob venv "lib/python3*/site-packages/fframes-*.dist-info"))
                             (seq (fs/glob venv "Lib/site-packages/fframes-*.dist-info"))))
                (some #(when (fs/exists? %) (str %))
                      [(fs/path venv "bin" "python") (fs/path venv "Scripts" "python.exe")]))))
          (rest (take-while some? (iterate fs/parent (fs/normalize real-script)))))))

(defn- interpreter [script python]
  (if-let [configured (or (not-empty python) (not-empty (vis/getenv "FFRAMES_PYTHON"))
                          (venv-python script))]
    {:argv [configured]}
    (let [cache (fs/create-dirs (fs/path (tmp) "reel-uv"))]
      {:argv ["uv" "run" "--no-project" "--python" "3.12" "--with" (wheel-url) "--" "python"]
       :env {"UV_CACHE_DIR" (str (fs/path cache "cache"))
             "UV_PYTHON_INSTALL_DIR" (str (fs/path cache "python"))}
       :read-write [(str cache)]})))

(defn- shell-quote [arg]
  (str "'" (str/replace (str arg) "'" "'\"'\"'") "'"))

(defn- exit-code [result] (or (:exit result) (get result "exit")))

(defn- captured-text [^java.io.InputStream stream]
  (let [limit (* 16 1024 1024)
        bytes (.readNBytes stream (inc limit))]
    (when (> (alength bytes) limit) (fail! "Process output exceeds 16 MiB."))
    (String. bytes "UTF-8")))

(defn- process! [argv {:keys [dir timeout-secs env read-write]}]
  (let [folder (fs/create-temp-dir {:dir (tmp) :prefix "vis-reel-run-"})
        out (fs/path folder "stdout")
        err (fs/path folder "stderr")
        command (str (str/join " " (map shell-quote argv))
                     " </dev/null >" (shell-quote out) " 2>" (shell-quote err))
        id (volatile! nil)
        done (volatile! false)]
    (try
      (fs/create-file out)
      (fs/create-file err)
      ;; Open our own files before the jailed command can rename them.
      (with-open [stdout (io/input-stream (str out))
                  stderr (io/input-stream (str err))]
        (let [opts (cond-> {:cwd dir :timeout-secs timeout-secs
                           :read-write (into [(str folder)] read-write)}
                     env (assoc :env env))
              started (System/nanoTime)
              handle (service! 'vis.extension/shell! command opts)
              _ (vreset! id (or (:id handle) (get handle "id")))
              exit (or (exit-code handle)
                       (when @id
                         (let [remaining (- timeout-secs (/ (- (System/nanoTime) started) 1e9))]
                           (when (pos? remaining)
                             (exit-code (service! 'vis.extension/shell-wait @id remaining))))))]
          (when-not (integer? exit)
            (fail! (str (first argv) " did not finish in " timeout-secs " s")))
          (vreset! done true)
          {:exit-code exit :out (captured-text stdout) :err (captured-text stderr)}))
      (finally
        (try (when (and @id (not @done)) (service! 'vis.extension/shell-cancel! @id))
             (finally (fs/delete-tree folder)))))))

(defn- parse-json [text]
  (let [parse #(try (json/parse-string-strict %) (catch Exception _ nil))]
    (or (parse text) (some parse (reverse (str/split-lines (str/trim text)))))))

(defn- tail [text] (str/join "\n" (take-last 15 (str/split-lines (str/trim text)))))

(defn- traceback [text]
  (when-let [start (str/last-index-of text "Traceback (most recent call last)")]
    (tail (subs text start))))

(defn- run-json [script command {:keys [renderer scale script-args python timeout-s exit-codes]
                                 :or {timeout-s 3600 exit-codes #{0}}}]
  (when-not (fs/regular-file? script) (fail! (str "no video script at " script)))
  (when (and scale (not (pos? scale))) (fail! (str "scale must be positive, not " scale)))
  (let [{:keys [argv env read-write]} (interpreter script python)
        provision-error "Cannot provision fframes with uv. Install uv or set FFRAMES_PYTHON to a Python with fframes."
        args (concat argv [(str script)] script-args ["--json"]
                     (when (not-empty renderer) ["--renderer" renderer])
                     (when scale [(str "--scale=" scale)]) command)
        {:keys [exit-code out err]}
        (try (process! args (cond-> {:dir (str (root)) :timeout-secs timeout-s}
                             env (assoc :env env :read-write read-write)))
             (catch Exception e
               (if env (fail! (str provision-error "\n" (ex-message e))) (throw e))))
        data (parse-json (or out ""))
        err (or err "")
        cause (traceback err)]
    (cond
      (and (map? data) (= #{"error"} (set (keys data))))
      (fail! (or cause (str/trim (str/replace (str (data "error")) #"\u001b\[[0-9;]*m" ""))))

      (or (not (exit-codes exit-code)) (nil? data))
      (let [reason (or cause (not-empty (tail err)) (str (fs/file-name script) " exited with " exit-code))
            hint (cond
                   (str/includes? err "No module named 'fframes'")
                   (str "fframes is not installed for " (first argv) ". Pass :python or set FFRAMES_PYTHON. " release-url)
                   (and env (not cause) (nil? data)) provision-error)]
        (fail! (str reason (when hint (str "\n" hint)))))

      :else data)))

(defn- attach! [path label & [audience]]
  (let [row (vis/attach-file! (str (path-in (root) path))
                              (cond-> {:label label} audience (assoc :audience audience)))]
    (or (get row "id") (:id row) (fail! "Vis did not return an attachment ID."))))

(defn- attach-small! [enabled path size]
  (when (and enabled (<= size max-attachment-bytes))
    (attach! path (str (fs/file-name path)) "user")))

(defn guide [] (str/trim (slurp (io/resource "vis_reel/guide.md") :encoding "UTF-8")))

(defn- read-timeline [script opts]
  (let [{:strs [fps width height duration_frames duration_seconds scenes audio]}
        (run-json script ["timeline"] (dissoc opts :renderer :scale))]
    {:fps fps :width width :height height :duration-frames duration_frames
     :duration-seconds duration_seconds :scenes (vec scenes) :audio (vec audio)}))

(defn timeline [script opts]
  (read-timeline (path-in (root) script) (assoc opts :timeout-s 300)))

(defn- read-frames [script at output opts]
  (mapv (fn [{:strs [spec path frame seconds scenes diagnostics]}]
          {:spec spec :path path :frame frame :seconds seconds
           :scenes (mapv str scenes) :diagnostics (vec diagnostics)})
        (run-json script ["frame" at "-o" output]
                  (update opts :renderer #(or (not-empty %) "skia-cpu")))))

(defn frames [script {:keys [at output-dir attach] :or {at "0s,50%,end" attach true} :as opts}]
  (let [script (path-in (root) script)
        output (if (not-empty output-dir) (path-in (root) output-dir) (scratch script "frames"))
        shots (read-frames script at output opts)]
    {:shots shots
     :attachment-ids (if attach (mapv #(attach! (:path %) (str (script-stem script) " " (:spec %)))
                                      (take 8 shots)) [])}))

(defn render [script {:keys [output range draft attach] :or {attach true} :as opts}]
  (let [workspace (root)
        script (path-in workspace script)
        target (if (not-empty output) (path-in workspace output)
                   (fs/path workspace "out" (str (script-stem script) ".mp4")))
        _ (fs/create-dirs (fs/parent target))
        data (run-json script (cond-> ["render" "-o" target] draft (conj "--draft")
                                (not-empty range) (conj range)) opts)
        {:strs [output width height elapsed_seconds] {start "start" end "end"} "frames"} data
        _ (when-not (fs/regular-file? target {:nofollow-links true})
            (fail! "fframes did not write the requested video file."))
        size (fs/size target)
        frames (- end start)
        elapsed (double elapsed_seconds)]
    {:rendered {:output output :start-frame start :end-frame end :width width :height height
                :elapsed-seconds elapsed :frames frames
                :frames-per-second (if (pos? elapsed) (/ frames elapsed) 0.0) :size-bytes size}
     :attachment-id (attach-small! attach target size)}))

(defn inspect [script opts]
  (let [data (run-json (path-in (root) script) ["inspect"] (assoc opts :exit-codes #{0 1}))]
    {:checked-frames (data "checked_frames") :findings (vec (data "findings"))}))

(defn strip [script {:keys [output attach] :or {attach true} :as opts}]
  (let [script (path-in (root) script)
        output (if (not-empty output) (path-in (root) output)
                   (fs/path (scratch script "strip") (str (script-stem script) ".png")))
        _ (fs/create-dirs (fs/parent output))
        data (run-json script ["strip" "-o" output] opts)]
    {:output (data "output") :frames (vec (data "frames"))
     :diagnostics (vec (for [{:strs [frame diagnostics]} (data "diagnostics") item diagnostics]
                         (merge {"frame" frame} item)))
     :attachment-id (when attach (attach! (data "output") (str (script-stem script) " contact sheet")))}))

(defn- ffmpeg! []
  (or (fs/which "ffmpeg") (fail! "GIF export and flicker checks need ffmpeg on PATH")))

(defn- encode! [binary args timeout]
  (let [{:keys [exit-code err]} (process! (into [(str binary) "-v" "error" "-nostdin" "-y"] args)
                                         {:dir (str (root)) :timeout-secs timeout})]
    (when-not (zero? exit-code)
      (fail! (or (not-empty (str/trim (or err ""))) (str "ffmpeg exited with " exit-code))))))

(defn- frame-file [folder path]
  (let [file (fs/normalize (path-in (root) path))]
    (when-not (and (= (fs/normalize folder) (fs/parent file))
                   (fs/regular-file? file {:nofollow-links true})
                   (not (fs/sym-link? folder)))
      (fail! "fframes reported a frame outside the requested output files."))
    file))

(defn- dump-frames! [script folder indices opts]
  (let [target #(fs/path folder (format "frame_%08d.png" %))]
    (loop [batches (seq (partition-all 512 indices)) start 0 previous nil]
      (when-let [batch (first batches)]
        (let [at (str/join "," (map #(str % "f") (distinct batch)))
              shots (into {} (map (fn [{:keys [frame path]}] [frame (frame-file folder path)]))
                           (read-frames script at folder opts))
              last-index (reduce (fn [previous [n index]]
                                   (let [path (target (+ start n))]
                                     (if (= index previous)
                                       (fs/copy (target (dec (+ start n))) path {:replace-existing true})
                                       (fs/move (shots index) path {:replace-existing true})))
                                   index)
                                 previous (map-indexed vector batch))]
          (doseq [path (vals shots)] (fs/delete-if-exists path))
          (recur (next batches) (+ start (count batch)) last-index))))))

(defn- with-temp [dir prefix f]
  (let [folder (fs/create-temp-dir {:dir dir :prefix prefix})]
    (try (f folder) (finally (fs/delete-tree folder)))))

(defn gif [script output {:keys [fps width attach timeout-s]
                          :or {fps 15 attach true timeout-s 3600} :as opts}]
  (let [workspace (root)
        target (fs/canonicalize (path-in workspace output))]
    (when-not (str/ends-with? (str/lower-case (str target)) ".gif")
      (fail! "GIF output must end in .gif"))
    (when-not (<= 1 fps 50) (fail! "GIF fps must be between 1 and 50 (GIF delays are in centiseconds)"))
    (when (and width (not (<= 1 width 65535))) (fail! "GIF width must be between 1 and 65535"))
    (let [binary (ffmpeg!)
          started (System/nanoTime)
          script (path-in workspace script)
          {sw :width sh :height source-fps :fps duration :duration-frames} (read-timeline script opts)
          width (or width sw)
          height (max 1 (long (Math/rint (/ (* sh (double width)) sw))))
          count (quot (+ (* duration fps) (dec source-fps)) source-fps)
          indices (map #(quot (* % source-fps) fps) (clojure.core/range count))]
      (when (> (max width height) 65535) (fail! "GIF dimensions must be at most 65535 pixels"))
      (fs/create-dirs (fs/parent target))
      (with-temp (tmp) "vis-reel-frames-"
        (fn [folder]
          (dump-frames! script folder indices (assoc opts :scale (/ (double width) sw)))
          (with-temp (fs/parent target) ".vis-reel-gif-"
            (fn [staging]
              (let [rgb (str "scale=" width ":" height ",format=rgb24")
                    source ["-framerate" fps "-i" (fs/path folder "frame_%08d.png")]
                    palette (fs/path folder "palette.png")
                    encoded (fs/path staging "out.gif")]
                (encode! binary (into source ["-vf" (str rgb ",palettegen=max_colors=128:stats_mode=full:reserve_transparent=0")
                                              "-frames:v" "1" palette]) timeout-s)
                (encode! binary (into source ["-i" palette "-lavfi" (str "[0:v]" rgb "[opaque];[opaque][1:v]paletteuse=dither=none")
                                              "-gifflags" "-offsetting-transdiff" "-loop" "0" encoded]) timeout-s)
                (fs/move encoded target {:replace-existing true :atomic-move true}))))))
      (let [size (fs/size target)]
        {:rendered {:output (str target) :frames count :fps fps :width width :height height
                    :elapsed-seconds (/ (- (System/nanoTime) started) 1e9) :size-bytes size}
         :attachment-id (attach-small! attach target size)}))))

(defn flicker [path {:keys [threshold-pct vanished-pct timeout-s]
                     :or {threshold-pct 0.25 vanished-pct 5.0 timeout-s 3600} :as opts}]
  (when-not (and (< 0 threshold-pct) (<= threshold-pct 100) (< 0 vanished-pct) (<= vanished-pct 100))
    (fail! "flicker thresholds must be between 0 (exclusive) and 100"))
  (let [path (fs/canonicalize (path-in (root) path))
        ext (str/lower-case (or (second (fs/split-ext path)) ""))]
    (when-not (fs/regular-file? path) (fail! (str "no video or script at " path)))
    (let [binary (ffmpeg!)]
      (with-temp (tmp) "vis-reel-flicker-"
        (fn [folder]
          (let [source (case ext
                         "py" (let [{:keys [width height duration-frames]} (read-timeline path opts)]
                                (dump-frames! path folder (range duration-frames)
                                              (assoc opts :scale (min 1.0 (/ 320.0 (max width height)))))
                                (fs/path folder "frame_%08d.png"))
                         ("gif" "mp4") path
                         (fail! "flicker checks support .gif, .mp4 and .py files"))
                rgb (fs/path folder "frames.ppm")]
            (encode! binary ["-i" source "-map" "0:v:0" "-vf"
                             "scale=min(iw\\,320):min(ih\\,320):force_original_aspect_ratio=decrease"
                             "-fps_mode" "passthrough" "-c:v" "ppm" "-f" "image2pipe" rgb] timeout-s)
            (pixels/check-frames rgb threshold-pct vanished-pct)))))))

(defn new [path {:keys [title width height fps duration]
                :or {title "Hello fframes" width 1920 height 1080 fps 30 duration 5.0}}]
  (let [target (path-in (root) path)]
    (when (fs/exists? target) (fail! (str target " exists")))
    (when-not (every? pos? [width height fps duration])
      (fail! "width, height, fps and duration must be positive"))
    (let [title (str/replace (json/generate-string title {:escape-non-ascii true}) #"\\u[0-9A-Fa-f]{4}" str/lower-case)
          substitutions [["__TITLE__" title]
                         ["__WIDTH__" width] ["__HEIGHT__" height] ["__FPS__" fps]
                         ["__DURATION__" (double duration)] ["__CX__" (quot width 2)]
                         ["__CY__" (- (quot height 2) 60)] ["__TY__" (+ (quot height 2) 140)]]
          text (reduce (fn [text [key value]] (str/replace text key (str value)))
                       (slurp (io/resource "vis_reel/starter.py.in") :encoding "UTF-8")
                       substitutions)]
      (fs/create-dirs (fs/parent target))
      (java.nio.file.Files/write target (.getBytes text "UTF-8")
        (into-array java.nio.file.OpenOption [java.nio.file.StandardOpenOption/CREATE_NEW
                                             java.nio.file.StandardOpenOption/WRITE]))
      (str target))))

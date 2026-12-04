;; Generate vis-extension.json from a Vis checkout:
;; clojure -X com.blockether.vis.internal.extension.implementation/print-manifest!
;; Add :directory with the package path as an EDN string, and write stdout to vis-extension.json.

(ns vis-reel.extension
  (:require [vis-reel.core :as core]))

(defn- guide
  "# Make a video with fframes (`reel`)

A video is one Python file. It builds templates and timelines once, has a video
class with a `render_frame` method, and ends with `fframes.cli(video)`. The Rust
engine renders the frames in parallel and encodes them. Python only fills in values.

## Procedure

The tools run each script in a new process with the first interpreter of: the `python=`
argument, `$FFRAMES_PYTHON`, the nearest `.venv` above the script that has the `fframes`
package, then the interpreter of this extension, which has `fframes` installed.

1. Start from `await reel.new(\"videos/intro.py\", title=\"...\", duration=8)`, or from
   an example in the fframes-python repository (`examples/`).
2. Write the video (rules below).
3. Look at it: `await reel.frames(\"videos/intro.py\", \"0s,25%,50%,end\")`. The PNGs
   are attached, so look at them. Fix each finding (clipped text, missing media).
4. Check the motion: `await reel.strip(\"videos/intro.py\")`, then
   `await reel.inspect(\"videos/intro.py\")`.
5. Render: `await reel.render(\"videos/intro.py\", \"out/intro.mp4\")`. Use `draft=True`
   or `range=\"2s..4s\"` while you iterate.
6. For a silent looping GIF, use `await reel.gif(\"videos/intro.py\", \"out/intro.gif\", width=960)`.
   GIFs use Skia, one palette and full opaque frames. `fps` defaults to 15 and
   `width` to the video's width; smaller GIFs take less space.
7. Check a GIF, MP4 or script with `await reel.flicker(\"out/intro.gif\")`.
   It reports frame indices for brief flashes and possible element dropouts. Look at
   flagged frames to tell intentional motion from errors. Both tools need `ffmpeg` 5.1 or
   later on PATH.

## The video object

```python
import sys
import fframes as ff
from fframes import Color, Easing, Transform

FADE = ff.timeline(((0, 1), 0.0, 1.0, Easing.EASE_OUT))  # built once
SLIDE = ff.timeline(((0.5, 1.5), Transform.translate(-400, 0), Transform.translate(0, 0)))
FRAME = ff.template(\"\"\"
<svg xmlns=\"http://www.w3.org/2000/svg\" viewBox=\"0 0 1920 1080\" width=\"{width}\" height=\"{height}\">
  <rect width=\"1920\" height=\"1080\" fill=\"#0f172a\"/>
  <text x=\"960\" y=\"540\" text-anchor=\"middle\" font-size=\"120\" fill=\"#fff\"
        opacity=\"{fade}\" transform=\"{slide}\">{title}</text>
</svg>
\"\"\")


class Intro:
    fps = 30  # default 30
    width, height = 1920, 1080
    duration = 4.0  # seconds, ff.Duration.frames(n), ff.Duration.from_audio(f) or None (auto)
    audio = [ff.AudioTrack(\"music.mp3\").fade_out(1.0)]  # optional
    background_color = \"#000\"  # optional

    def render_frame(self, frame: ff.Frame, ctx: ff.Context) -> ff.Svgr:
        return FRAME(
            width=ctx.width,
            height=ctx.height,
            fade=frame.animate(FADE),
            slide=frame.animate(SLIDE),
            title=\"Hello\",
        )


if __name__ == \"__main__\":
    sys.exit(ff.cli(Intro(), media=ff.Media(\"media\")))
```

- **Scenes**: instead of `render_frame`, give the video `scenes = [A(), B()]`. Each
  scene has `duration`, `render_frame(frame, ctx)` and optionally `name` (default: the
  class name, used in time specs such as `Intro@1s`), `audio` and `overlap` (seconds
  shared with the next scene, or `(previous, next)`). A video with scenes can omit
  `duration`: it is then the sum of the scenes. In a scene,
  `frame.index` and `frame.seconds` count from the scene start; `frame.into_global()`
  gives the video time.
- **Media**: `ff.Media(\"media\", ...)` loads images, audio, video, subtitles, Lottie and
  fonts from folders once. Refer to files by name: `<image href=\"{img}\"/>` with
  `img=ctx.image(\"logo.png\")`, `ff.AudioTrack(\"voice.wav\")`.
- **Own CLI arguments**: parse them with `argparse` and `parse_known_args()`, then pass
  `[sys.argv[0], *rest]` as `ff.cli(video, argv)`.

## Templates

- `ff.template(markup)` parses SVG once. `{name}` holes fill attribute values or whole
  child nodes. A hole value can be a number, a string, a `Color`, a `Transform`, a
  `Path`, an `Image`, another `Svgr`, a list of them, or `None` (drops the attribute).
- `ff.svgr(markup, **values)` is a one-shot template; prefer `ff.template` in
  `render_frame`. Lists of `Svgr` join, `Svgr.concat(items)` too.
- Supported: the SVG elements of resvg (shapes, paths, text, gradients, filters,
  masks, clip paths, images). Static `style=\"...\"` becomes attributes.

## Animation

- `ff.timeline(*keyframes)`: each keyframe is `(at, from, to[, easing])`. `at` is a
  start second (the tween ends at the next keyframe) or `(start, end)`. Values are
  numbers, tuples, colors (`Color` or CSS strings) or `Transform`s. Easing:
  `Easing.LINEAR`, `EASE_IN`, `EASE_OUT`, `EASE_IN_OUT`, `Easing.cubic_bezier(...)`,
  `Easing.spring(mass, stiffness, damping)`, or the names `\"ease-out\"` etc.
- `frame.animate(tl)` gives the value at this frame; `frame.animate_loop(tl)` repeats it.
- `Transform(translate=(x, y), rotate=deg, scale=s, skew=(x, y))`, `Transform.translate(x, y)`.
  Like SVG, rotation and scale turn around the point (0, 0): use
  `Transform(rotate=(deg, (cx, cy)))`, or put the shape at (0, 0) in a translated `<g>`.

## Text, audio, video, shaders

- **Fonts**: text without `font-family` uses Arial (`ff.cli(video, default_font=\"Arial\")`).
  System fonts differ per machine: Helvetica is not found on macOS and falls back to
  another font. Name `Arial`, or put `.ttf`/`.otf` files in a media folder, pass
  `media=ff.Media(\"media\")` and use their family name. With `load_system_fonts=False`
  in `ff.cli`, every machine uses the same fonts. `reel.frames` and `reel.inspect`
  report a missing font.
- `frame.text_width(ctx, text, family=, size=, weight=)`, `frame.text_fit(ctx, text, max_width, ...)`,
  `frame.text_layout(ctx, text, width=, size=, align=, x=, y=)` (wrapped lines, `.svgr()`).
- `frame.visualize_audio(ctx, \"music.mp3\", sample_size=512, smooth_level=3)` gives a spectrum
  list; `ff.center_spectrum_low_frequencies(spectrum)` mirrors it.
- `frame.subtitle_phrase(ctx, \"talk.srt\")`: the subtitle text at this frame.
- `frame.video_frame(ctx, \"clip.mp4\", start_from=, speed=, looping=)` gives a `VideoFrame`
  whose `.image` goes into `<image href>`. `ff.Clip(\"clip.mp4\", 2, 6).speed(2).image(frame, ctx)`.
- `frame.play_lottie(ctx, \"anim.json\", x=, y=, width=, height=)` gives an `Svgr`.
- `ff.Shader.sksl(src)` / `ff.Shader.shadertoy(src)`, built once; `shader.draw(frame, {\"color\": Color(...)})`.
- `AudioTrack(file, start, end)` with `.volume() .fade_in() .fade_out() .offset() .pan()
  .voice() .duck_under_voice() .normalize_lufs()`.

## Speed rules

- Build templates, timelines, paths and shaders at module level or in `__init__`.
- `render_frame` only computes values and calls one template. No file reads, no image
  decoding, no per-pixel Python.
- Large repeated shapes: put them in the static part of the template; a static subtree
  is built once and shared by every frame.
- Typical speed: hundreds of 1080p frames per second on the CPU renderer. The
  `reel.render(...)` result gives `.rendered.frames_per_second` and `.rendered.size_bytes`.

## CLI

Every script has these commands: `render [-o out.mp4] [RANGE] [--draft]`, `frame SPECS -o DIR`,
`strip -o sheet.png`, `inspect`, `timeline`, `svg SPEC`, `audio`. Global options:
`--renderer cpu|skia-cpu|gpu`, `--scale 0.5`, `--json`. Time specs: `120f`, `3.2s`, `1:05.5`,
`50%`, `start`, `end`, a scene name, `Intro@1.2s`, `#3`."
  []
  (core/guide))

(defn- timeline
  "Size, fps, duration, scenes and audio tracks, without rendering."
  [script opts]
  (core/timeline script opts))

(defn- frames
  "Render single frames to PNG and report problems in them (clipped text, missing media).

Use it to look at the result before a full render. Without `output_dir`, PNGs go to
a scratch directory. At most 8 frames are attached. Defaults to Skia to avoid
dropped static groups in the CPU renderer."
  [script opts]
  (core/frames script opts))

(defn- render
  "Render and encode the video (audio mixed in). Writes `output`, replacing it."
  [script opts]
  (core/render script opts))

(defn- gif
  "Write a silent looping GIF with one palette and full opaque frames.

Requires `ffmpeg` on PATH. Skia is the default so scripts using an older
external fframes interpreter also avoid the CPU static-group dropout bug."
  [script output opts]
  (core/gif script output opts))

(defn- flicker
  "Find one-frame flashes and possible element dropouts. Requires `ffmpeg` on PATH.

Compare each frame to its neighbors at reduced resolution. Review flagged frames:
intentional flashes can also match. Checks the file's frames, not viewer playback."
  [path opts]
  (core/flicker path opts))

(defn- inspect
  "Check sampled frames for missing media and fonts, clipped text and errors, without encoding."
  [script opts]
  (core/inspect script opts))

(defn- strip
  "One PNG with 12 labelled, evenly spaced frames: review the motion of the whole video."
  [script opts]
  (core/strip script opts))

(defn- new
  "Write a starter video script (a timeline, a template, a video class) to `path`.

Refuses to overwrite a file. Returns the written path."
  [path opts]
  (core/new path opts))

{:vis/extension
 {:name "vis-reel"
  :version "0.3.0"
  :description "Make videos in Python with fframes: scaffold, inspect, render frames and video."
  :category :tools
  :alias :reel
  :prompts {:python "Use `reel` to make a video in one Python file with `fframes`.
Before the first video in this session, read the full guide with `doc(\"reel.guide\")`.
Start with `reel.new`, then write the video. Run `reel.frames` and look at the attached PNGs. Fix the findings. Check the motion with `reel.strip` and run `reel.inspect`. Then run `reel.render`.
"
            :babashka "Use `reel` to make a video in one Python file with `fframes`.
Before the first video in this session, read the full guide with `(reel/guide)`.
Start with `(reel/new \"videos/intro.py\")`, then write the video. Run `(reel/frames \"videos/intro.py\")` and look at the attached PNGs. Fix the findings. Check the motion with `(reel/strip \"videos/intro.py\")` and run `(reel/inspect \"videos/intro.py\")`. Then run `(reel/render \"videos/intro.py\")`.
"}
  :env ["FFRAMES_PYTHON" "TMPDIR"]
  :implementations {:python {:entry "extension.py"}}
  :tools [{:id :guide :fn #'guide :parameters [] :result {:type "string"}}
          {:id :timeline
           :fn #'timeline
           :parameters [{:name :script :type :string :required true}
                        {:name :script-args
                         :type [:array :null]
                         :required false
                         :default nil}
                        {:name :python
                         :type [:string :null]
                         :required false
                         :default nil}]
           :result {:type "object"
                    :additionalProperties false
                    :properties {:fps {:type "integer"}
                                 :width {:type "integer"}
                                 :height {:type "integer"}
                                 :duration_frames {:type "integer"}
                                 :duration_seconds {:type "number"}
                                 :scenes {:type "array" :items {:type "object"}}
                                 :audio {:type "array" :items {:type "object"}}}
                    :required ["fps"
                               "width"
                               "height"
                               "duration_frames"
                               "duration_seconds"
                               "scenes"
                               "audio"]}}
          {:id :frames
           :fn #'frames
           :tag :verification
           :parameters [{:name :script :type :string :required true}
                        {:name :at
                         :type :string
                         :required false
                         :default "0s,50%,end"
                         :doc "Comma-separated time specs: 0s, 2.5s, 120f, 50%, end, a scene name, Intro@1s"}
                        {:name :output-dir
                         :type [:string :null]
                         :required false
                         :default nil}
                        {:name :renderer
                         :type [:string :null]
                         :required false
                         :default nil}
                        {:name :scale
                         :type [:number :null]
                         :required false
                         :default nil
                         :doc "Resolution factor, for example 0.5"}
                        {:name :script-args
                         :type [:array :null]
                         :required false
                         :default nil}
                        {:name :python
                         :type [:string :null]
                         :required false
                         :default nil}
                        {:name :attach
                         :type :boolean
                         :required false
                         :default true
                         :doc "Attach the PNGs so that you and the person see them"}]
           :result {:type "object"
                    :additionalProperties false
                    :properties {:shots {:type "array"
                                         :items {:type "object"
                                                 :additionalProperties false
                                                 :properties {:spec {:type "string"
                                                                     :description "The time spec that selected the frame"}
                                                              :path {:type "string"
                                                                     :description "The PNG file"}
                                                              :frame {:type "integer"}
                                                              :seconds {:type "number"}
                                                              :scenes {:type "array"
                                                                       :items {:type "string"}}
                                                              :diagnostics {:type "array"
                                                                            :items {:type "object"}}}
                                                 :required ["spec"
                                                            "path"
                                                            "frame"
                                                            "seconds"
                                                            "scenes"
                                                            "diagnostics"]}}
                                 :attachment_ids {:type "array"
                                                  :items {:type "string"}
                                                  :description "Attached PNGs, in shot order"}}
                    :required ["shots" "attachment_ids"]}}
          {:id :render
           :fn #'render
           :tag :mutation
           :parameters [{:name :script :type :string :required true}
                        {:name :output
                         :type [:string :null]
                         :required false
                         :default nil
                         :doc "Video file; default out/<script name>.mp4 in the workspace"}
                        {:name :range
                         :type [:string :null]
                         :required false
                         :default nil
                         :doc "Only this range: 10s..20s, ..5s, a scene name"}
                        {:name :draft
                         :type :boolean
                         :required false
                         :default false
                         :doc "Half resolution and the fastest encoder preset"}
                        {:name :renderer
                         :type [:string :null]
                         :required false
                         :default nil}
                        {:name :scale
                         :type [:number :null]
                         :required false
                         :default nil}
                        {:name :script-args
                         :type [:array :null]
                         :required false
                         :default nil}
                        {:name :python
                         :type [:string :null]
                         :required false
                         :default nil}
                        {:name :timeout-s
                         :type :number
                         :required false
                         :default 3600.0}
                        {:name :attach
                         :type :boolean
                         :required false
                         :default true
                         :doc "Attach the video for the person when it is at most 64 MiB"}]
           :result {:type "object"
                    :additionalProperties false
                    :properties {:rendered {:type "object"
                                            :additionalProperties false
                                            :properties {:output {:type "string"
                                                                  :description "The video file"}
                                                         :start_frame {:type "integer"}
                                                         :end_frame {:type "integer"
                                                                     :description "Exclusive"}
                                                         :width {:type "integer"}
                                                         :height {:type "integer"}
                                                         :elapsed_seconds {:type "number"
                                                                           :description "Wall time of the render, encoding included"}
                                                         :frames {:type "integer"
                                                                  :description "end_frame - start_frame"}
                                                         :frames_per_second {:type "number"
                                                                             :description "Rendering speed: frames / elapsed_seconds"}
                                                         :size_bytes {:type "integer"
                                                                      :description "Size of the video file in bytes"}}
                                            :required ["output"
                                                       "start_frame"
                                                       "end_frame"
                                                       "width"
                                                       "height"
                                                       "elapsed_seconds"
                                                       "frames"
                                                       "frames_per_second"
                                                       "size_bytes"]}
                                 :attachment_id {:type ["string" "null"]
                                                 :description "The attached video, when it is small enough"}}
                    :required ["rendered" "attachment_id"]}}
          {:id :gif
           :fn #'gif
           :tag :mutation
           :parameters [{:name :script :type :string :required true}
                        {:name :output
                         :type :string
                         :required true
                         :doc "GIF file to write"}
                        {:name :fps
                         :type :integer
                         :required false
                         :default 15
                         :doc "Frames per second, from 1 to 50"}
                        {:name :width
                         :type [:integer :null]
                         :required false
                         :default nil
                         :doc "Width in pixels; defaults to the script's width"}
                        {:name :renderer
                         :type [:string :null]
                         :required false
                         :default nil}
                        {:name :script-args
                         :type [:array :null]
                         :required false
                         :default nil}
                        {:name :python
                         :type [:string :null]
                         :required false
                         :default nil}
                        {:name :timeout-s
                         :type :number
                         :required false
                         :default 3600.0}
                        {:name :attach
                         :type :boolean
                         :required false
                         :default true
                         :doc "Attach the GIF if it is at most 64 MiB"}]
           :result {:type "object"
                    :additionalProperties false
                    :properties {:rendered {:type "object"
                                            :additionalProperties false
                                            :properties {:output {:type "string"
                                                                  :description "The GIF file"}
                                                         :frames {:type "integer"}
                                                         :fps {:type "integer"}
                                                         :width {:type "integer"}
                                                         :height {:type "integer"}
                                                         :elapsed_seconds {:type "number"}
                                                         :size_bytes {:type "integer"}}
                                            :required ["output"
                                                       "frames"
                                                       "fps"
                                                       "width"
                                                       "height"
                                                       "elapsed_seconds"
                                                       "size_bytes"]}
                                 :attachment_id {:type ["string" "null"]
                                                 :description "The attached GIF, when it is small enough"}}
                    :required ["rendered" "attachment_id"]}}
          {:id :flicker
           :fn #'flicker
           :tag :verification
           :parameters [{:name :path
                         :type :string
                         :required true
                         :doc "GIF, MP4 or fframes Python script"}
                        {:name :threshold-pct
                         :type :number
                         :required false
                         :default 0.25
                         :doc "Minimum percentage of pixels that flash"}
                        {:name :vanished-pct
                         :type :number
                         :required false
                         :default 5.0
                         :doc "Minimum percentage of pixels in flattened tiles"}
                        {:name :renderer
                         :type [:string :null]
                         :required false
                         :default nil}
                        {:name :script-args
                         :type [:array :null]
                         :required false
                         :default nil}
                        {:name :python
                         :type [:string :null]
                         :required false
                         :default nil}
                        {:name :timeout-s
                         :type :number
                         :required false
                         :default 3600.0}]
           :result {:type "object"
                    :additionalProperties false
                    :properties {:checked_frames {:type "integer"
                                                  :description "Decoded frames; only interior frames have two neighbors"}
                                 :flicker_frames {:type "array"
                                                  :items {:type "object"
                                                          :additionalProperties false
                                                          :properties {:frame {:type "integer"
                                                                               :description "Zero-based frame index"}
                                                                       :percent {:type "number"
                                                                                 :description "Percentage of analyzed pixels"}}
                                                          :required ["frame"
                                                                     "percent"]}}
                                 :vanished_frames {:type "array"
                                                   :items {:type "object"
                                                           :additionalProperties false
                                                           :properties {:frame {:type "integer"
                                                                                :description "Zero-based frame index"}
                                                                        :percent {:type "number"
                                                                                  :description "Percentage of analyzed pixels"}}
                                                           :required ["frame"
                                                                      "percent"]}
                                                   :description "Possible brief element dropouts"}}
                    :required ["checked_frames" "flicker_frames" "vanished_frames"]}}
          {:id :inspect
           :fn #'inspect
           :tag :verification
           :parameters [{:name :script :type :string :required true}
                        {:name :script-args
                         :type [:array :null]
                         :required false
                         :default nil}
                        {:name :python
                         :type [:string :null]
                         :required false
                         :default nil}]
           :result {:type "object"
                    :additionalProperties false
                    :properties {:checked_frames {:type "integer"}
                                 :findings {:type "array" :items {:type "object"}}}
                    :required ["checked_frames" "findings"]}}
          {:id :strip
           :fn #'strip
           :parameters [{:name :script :type :string :required true}
                        {:name :output
                         :type [:string :null]
                         :required false
                         :default nil}
                        {:name :script-args
                         :type [:array :null]
                         :required false
                         :default nil}
                        {:name :python
                         :type [:string :null]
                         :required false
                         :default nil}
                        {:name :attach :type :boolean :required false :default true}]
           :result {:type "object"
                    :additionalProperties false
                    :properties {:output {:type "string"}
                                 :frames {:type "array" :items {:type "integer"}}
                                 :attachment_id {:type ["string" "null"]}
                                 :diagnostics {:type "array"
                                               :items {:type "object"}
                                               :description "Findings, each with its frame"}}
                    :required ["output" "frames" "attachment_id" "diagnostics"]}}
          {:id :new
           :fn #'new
           :tag :mutation
           :parameters [{:name :path :type :string :required true}
                        {:name :title
                         :type :string
                         :required false
                         :default "Hello fframes"}
                        {:name :width :type :integer :required false :default 1920}
                        {:name :height :type :integer :required false :default 1080}
                        {:name :fps :type :integer :required false :default 30}
                        {:name :duration
                         :type :number
                         :required false
                         :default 5.0
                         :doc "Seconds"}]
           :result {:type "string"}}]}}

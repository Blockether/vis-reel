(ns vis-reel.core-test
  (:require [babashka.fs :as fs]
            [babashka.process :as process]
            [cheshire.core :as json]
            [clojure.string :as str]
            [clojure.walk :as walk]
            [clojure.test :refer [deftest is testing run-tests]]
            [vis-reel.core :as reel]
            [vis-reel.pixels :as pixels]
            [vis.extension :as vis]))

(defn- wire [data]
  (walk/postwalk
    #(if (map? %) (into {} (map (fn [[k v]] [(if (keyword? k) (str/replace (name k) "-" "_") k) v])) %) %)
    data))

(defn- host [workspace scratch python attachments]
  (fn [op data]
    (case op
      :workspace-root (str workspace)
      :temp-dir (str scratch)
      :env (when (= data "FFRAMES_PYTHON") python)
      :attach (do (swap! attachments conj data) {"id" (:label data)})
      ;; Tests only: run the shell command without a Vis host.
      :shell (let [[command {:keys [cwd env]}] data
                   result @(process/process {:cmd ["bash" "-c" command] :dir cwd :extra-env env
                                             :out :string :err :string :in ""})]
               {"exit" (:exit result)}))))

(defn- declared-tools []
  (let [contract (json/parse-string (slurp "../vis-extension.json" :encoding "UTF-8") true)
        [entry ns-name] (str/split (get-in contract [:implementations :babashka]) #"#" 2)]
    (load-file (str "../" entry))
    (into {}
          (for [{:keys [namespace methods]} (:groups contract)
                 {:keys [id]} methods
                :let [id (str/replace id "_" "-")
                      handler-var (ns-resolve (symbol ns-name) (symbol (str namespace "--" id)))]]
            [(keyword id) handler-var]))))

(defn parity [workspace scratch python]
  (let [tools (declared-tools)
        attachments (atom [])]
    (binding [vis/*host-call* (host workspace scratch python attachments)]
      (let [new ((tools :new) "copy.py" {:title "Hello é😀" :width 96 :height 72 :fps 10 :duration 0.6})
            starter (slurp new :encoding "UTF-8")
            t ((tools :timeline) "fixture.py" {})
            shots ((tools :frames) "fixture.py" {:at "0s,20%,end" :output-dir "frames"})
            strip ((tools :strip) "fixture.py" {:output "contact.png"})
            findings ((tools :inspect) "fixture.py" {})
            render ((tools :render) "fixture.py" {:output "fixed.mp4" :range "0s..end" :draft true})
            gif ((tools :gif) "fixture.py" "clip.gif" {:width 65 :fps 15})
            flicker ((tools :flicker) "fixture.py" {})]
        (wire {:guide ((tools :guide)) :new new :starter starter :timeline t :frames shots :strip strip
               :inspect findings :render render :gif gif
               :flicker flicker :attachments @attachments})))))

(deftest tool-errors
  (let [workspace (fs/create-temp-dir {:prefix "vis-reel-test-"})
        path (fs/path workspace "broken.py")
        attachments (atom [])
        python (or (System/getenv "FFRAMES_PYTHON") "python3")
        base-host (host workspace workspace python attachments)]
    (try
      (spit (str path) "raise ValueError('synthetic failure')\n")
      (binding [vis/*host-call* base-host]
        (is (str/includes? (reel/guide) "(reel/frames"))
        (is (thrown-with-msg? Exception #"exists" (reel/new "broken.py" {})))
        (is (thrown-with-msg? Exception #"must be positive" (reel/new "bad.py" {:width 0})))
        (is (thrown-with-msg? Exception #"no video script" (reel/timeline "missing.py" {})))
        (is (thrown-with-msg? Exception #"scale must be positive" (reel/frames "broken.py" {:scale 0})))
        (is (thrown-with-msg? Exception #"ValueError: synthetic failure" (reel/frames "broken.py" {})))
        (is (thrown-with-msg? Exception #"ValueError: synthetic failure" (reel/render "broken.py" {})))
        (is (thrown-with-msg? Exception #"ValueError: synthetic failure" (reel/inspect "broken.py" {})))
        (is (thrown-with-msg? Exception #"ValueError: synthetic failure" (reel/strip "broken.py" {})))
        (is (thrown-with-msg? Exception #"must end in .gif" (reel/gif "broken.py" "wrong.png" {})))
        (is (thrown-with-msg? Exception #"GIF fps" (reel/gif "broken.py" "out.gif" {:fps 51})))
        (is (thrown-with-msg? Exception #"thresholds" (reel/flicker "broken.py" {:vanished-pct 101})))
        (is (thrown-with-msg? Exception #"no video or script" (reel/flicker "missing.gif" {}))))
      (testing "a host refusal never falls back to an unjailed process"
        (binding [vis/*host-call* #(if (= %1 :shell) (throw (ex-info "Jail refused" {})) (base-host %1 %2))]
          (is (thrown-with-msg? Exception #"Jail refused" (reel/timeline "broken.py" {})))))
      (testing "a missing uv or jail provisioning grant has a repair message"
        (binding [vis/*host-call* #(case %1 :env nil :shell (throw (ex-info "not available" {})) (base-host %1 %2))]
          (is (thrown-with-msg? Exception #"Cannot provision fframes.*FFRAMES_PYTHON"
                                (reel/timeline "broken.py" {})))))
      (finally (fs/delete-tree workspace)))))

(deftest mocked-process-contract
  (let [workspace (fs/create-temp-dir {:prefix "vis-reel-test-"})]
    (try
      (spit (str (fs/path workspace "clip.py")) "")
      (binding [vis/*host-call* (fn [op data]
                                 (case op
                                   :workspace-root (str workspace)
                                   :temp-dir (str workspace)
                                   :env nil
                                   :shell (let [[command opts] data
                                                spool (first (:read-write opts))]
                                            (is (str/starts-with? command
                                                  (str "'override' '" (fs/path workspace "clip.py")
                                                       "' 'a'\"'\"'da' '--json' 'inspect'")))
                                            (is (= (str workspace) (:cwd opts)))
                                            (spit (str (fs/path spool "stdout")) "progress\n{\"checked_frames\":1}\n")
                                            (spit (str (fs/path spool "stderr")) "diagnostic stream")
                                            {"exit" 1})))]
        (is (= {:checked-frames 1 :findings []}
               (reel/inspect "clip.py" {:python "override" :script-args ["a'da"]}))))
      (finally (fs/delete-tree workspace)))))

(deftest timeout-cancels-and-cleans-up
  (let [workspace (fs/create-temp-dir {:prefix "vis-reel-test-"})
        calls (atom [])
        base-host (host workspace workspace "python3" (atom []))]
    (try
      (spit (str (fs/path workspace "clip.py")) "")
      (binding [vis/*host-call* (fn [op data]
                                 (case op
                                   :shell (do (swap! calls conj :started) {:id "clip"})
                                   :shell-wait (do (swap! calls conj [:wait (first data)]) {})
                                   :shell-cancel (swap! calls conj [:cancel data])
                                   (base-host op data)))]
        (is (thrown-with-msg? Exception #"did not finish" (reel/timeline "clip.py" {})))
        (is (= [:started [:wait "clip"] [:cancel "clip"]] @calls))
        (is (empty? (fs/glob workspace "vis-reel-run-*"))))
      (finally (fs/delete-tree workspace)))))

(deftest invalid-ppm
  (let [workspace (fs/create-temp-dir {:prefix "vis-reel-test-"})]
    (try
      (let [ppm (fs/path workspace "frames.ppm")]
        (spit (str ppm) "P6\n10 10\n255\nshort")
        (is (thrown-with-msg? Exception #"incomplete RGB frame"
                              (pixels/check-frames ppm 0.25 5.0))))
      (finally (fs/delete-tree workspace)))))

(defn -main [& [workspace scratch python]]
  (if workspace
    (println (json/generate-string (parity workspace scratch python)))
    (let [{:keys [fail error]} (run-tests 'vis-reel.core-test)]
      (when (pos? (+ fail error)) (System/exit 1)))))

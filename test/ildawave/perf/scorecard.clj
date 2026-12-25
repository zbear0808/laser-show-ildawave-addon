(ns ildawave.perf.scorecard
  "The allocation scorecard's measurer, after the host's
   (laser-show.perf.scorecard-test): bytes this thread allocates per call
   on the per-frame path, a count, not a timing. Each metric is warmed
   3,000 calls, then averaged over 500. Run in a JVM of its own with
   escape analysis off (jvm-opts), so a count doesn't depend on what the
   JIT happened to scalar-replace; scorecard-test does that and compares
   against scorecard.edn.

   clojure -M:dev:scorecard           print the counts
   clojure -M:dev:scorecard --write   rewrite scorecard.edn from them"
  (:require [clojure.java.io :as io]
            [clojure.pprint :as pprint]
            [ildawave.ilw.driver :as driver]
            [ildawave.ilw.pacing :as pacing]
            [ildawave.ilw.wire :as wire]
            [laser-show.animation.frame :as frame])
  (:import [com.sun.management ThreadMXBean]
           [java.lang.management ManagementFactory]
           [java.net DatagramSocket InetAddress]
           [java.nio ByteBuffer]))

(set! *warn-on-reflection* true)

(def baseline-file "test/ildawave/perf/scorecard.edn")

(def jvm-opts
  "The JVM the counts are taken in."
  ["-XX:-DoEscapeAnalysis" "-XX:+UseSerialGC" "-Xmx512m"])

(def ^:private ^:const warm-up 3000)
(def ^:private ^:const measured 500)

(def ^:private ^ThreadMXBean mx (ManagementFactory/getThreadMXBean))

(defn- allocated ^long []
  (.getThreadAllocatedBytes mx (.getId (Thread/currentThread))))

(defn- bytes-per-call ^double [f]
  (dotimes [i warm-up] (f i))
  (let [before (allocated)]
    (dotimes [i measured] (f (+ warm-up i)))
    (/ (- (allocated) before) (double measured))))

(defn- host-frame
  "A packed host frame of n lit points, as the host's renderer makes."
  [n]
  (frame/from-vectors (vec (for [i (range n)] [(- (/ (* 2.0 i) n) 1.0) 0.5 0.8 0.2 0.9]))))

(defn measure
  "{metric bytes-per-call}, rounded to whole bytes."
  []
  (let [f500 (host-frame 500)
        point-layout (wire/layout :xyrgbi16)
        ^ByteBuffer buf (wire/datagram-buffer :xyrgbi16 wire/MAX_POINTS_PER_PACKET)
        discard (fn [_] nil)
        pacer (pacing/make {:rate 30000})]
    ;; A sink the datagrams go to and are never read from: the kernel drops
    ;; them once its buffer fills, and the sends stay real.
    (with-open [sink (DatagramSocket. 0 (InetAddress/getLoopbackAddress))]
      (let [session (driver/open {:host "127.0.0.1" :port (.getLocalPort sink) :web-api? false}
                                 {:id :scorecard :scan-rate 30000 :fps 60 :cancelled? (constantly false)})]
        (try
          (into (sorted-map)
                (map (fn [[k f]] [k (Math/round (bytes-per-call f))]))
                [[:send-segments-500 (fn [_] (wire/send-segments! discard buf point-layout [[f500 0 500]]
                                                                 wire/MAX_POINTS_PER_PACKET))]
                 [:pacing-sent #(pacing/sent! pacer 500 (* (long %) 1000000))]
                 [:pacing-buffer-state #(pacing/buffer-state pacer (* (long %) 1000000))]
                 [:send-frame-500 (fn [_] (driver/send-frame! session f500 {:point-budget 500}))]
                 [:send-frame-blank-500 (fn [_] (driver/send-frame! session [] {:point-budget 500}))]
                 [:buffer-state (fn [_] (driver/buffer-state session (System/nanoTime)))]])
          (finally
            (driver/close! session)))))))

(defn -main [& args]
  (let [counts (measure)]
    (prn counts)
    (when (= ["--write"] args)
      (with-open [w (io/writer (io/file baseline-file))]
        (.write w ";; Bytes allocated per call, escape analysis off (ildawave.perf.scorecard).\n")
        (.write w ";; Rewrite with clojure -M:dev:scorecard --write, and quote before and after.\n")
        (pprint/pprint counts w)))
    (shutdown-agents)))

(ns ildawave.perf.scorecard-test
  "The allocation scorecard against scorecard.edn: a metric fails more
   than 15% + 64 bytes (slack for the small ones) above or below its baseline,
   so a saving is written down as well as a regression caught. The counts
   come from a JVM of its own (ildawave.perf.scorecard)."
  (:require [clojure.edn :as edn]
            [clojure.java.io :as io]
            [clojure.java.shell :as sh]
            [clojure.string :as str]
            [clojure.test :refer [deftest is testing]]
            [ildawave.perf.scorecard :as scorecard]))

(defn- counts []
  (let [java (str (io/file (System/getProperty "java.home") "bin" "java"))
        {:keys [exit out err]} (apply sh/sh java
                                      (concat scorecard/jvm-opts
                                              ["-cp" (System/getProperty "java.class.path")
                                               "clojure.main" "-m" "ildawave.perf.scorecard"]))]
    (is (zero? exit) err)
    (some->> (str/split-lines out) (filter #(str/starts-with? % "{")) last edn/read-string)))

(deftest allocation-scorecard-test
  (let [baseline (edn/read-string (slurp scorecard/baseline-file))
        measured (counts)]
    (is (= (set (keys baseline)) (set (keys measured))) "every metric has a baseline")
    (doseq [[k ^long base] baseline
            :let [n (get measured k)]
            :when n]
      (testing (str k " " n " B against " base " B")
        (is (<= (long n) (+ (* base 1.15) 64)) "allocates more than its baseline")
        (is (>= (long n) (- (* base 0.85) 64)) "allocates less: lower the baseline (--write)")))))

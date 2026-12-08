(ns ildawave.ilw.pacing-test
  (:require [clojure.test :refer [deftest is testing]]
            [ildawave.ilw.pacing :as pacing]))

(deftest lead-never-below-start-floor-test
  (testing "docs/ilw-contract.md D.1's table"
    (is (= [4 4 12] (map pacing/prefill-blocks [10000 30000 100000])))
    (is (= [1280 1280 3328] (map pacing/start-floor [10000 30000 100000])))
    (is (= [1280 1800 6000] (map #(pacing/lead-points % 60) [10000 30000 100000]))))
  (testing "the firmware's clamp at both ends"
    (is (= 4 (pacing/prefill-blocks 1000)))
    (is (= 12 (pacing/prefill-blocks 200000)))
    (is (= 5 (pacing/prefill-blocks 40000))))
  (testing "W-5: every lead starts output"
    (doseq [rate [1000 5000 10000 25000 30000 50000 100000]
            lead-ms [20 60 250]]
      (is (> (pacing/lead-points rate lead-ms) (* 256 (pacing/prefill-blocks rate))) (pr-str [rate lead-ms])))))

(deftest top-up-to-the-lead-test
  (let [p (pacing/make {:rate 30000 :lead-ms 60})
        t0 1000000000]
    (is (= 1800 (pacing/wanted p t0)))
    (pacing/sent! p 1800 t0)
    (is (= 0 (pacing/wanted p t0)))
    (testing "20 ms later, 600 points have played"
      (is (= 600 (pacing/wanted p (+ t0 20000000)))))
    (pacing/sent! p 600 (+ t0 20000000))
    (testing "a long pause drains it to zero, never below"
      (is (= 0.0 (pacing/fill p (+ t0 5000000000))))
      (is (= 1800 (pacing/wanted p (+ t0 5000000000)))))
    (pacing/sent! p 1800 (+ t0 5000000000))
    (pacing/forget! p)
    (is (= 1800 (pacing/wanted p (+ t0 5000000000))))))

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

(deftest buffer-state-table-test
  (let [p (pacing/make {:rate 30000 :lead-ms 60})
        t0 1000000000
        ms #(+ t0 (* (long %) 1000000))]
    (testing "just opened, nothing sent"
      (is (= {:queued-points 0 :capacity-points 16384 :scan-rate 30000 :measured? false}
             (pacing/buffer-state p t0))))
    (testing "1,800 sent 20 ms ago, no poll yet"
      (pacing/sent! p 1800 t0)
      (is (= {:queued-points 1200 :capacity-points 16384 :scan-rate 30000 :measured? false}
             (pacing/buffer-state p (ms 20)))))
    (testing "a poll's deficit comes off the estimate, and marks it measured"
      (pacing/corrected! p 80 (ms 20))
      (is (= {:queued-points 1120 :capacity-points 16384 :scan-rate 30000 :measured? true}
             (pacing/buffer-state p (ms 20)))))
    (testing "after a CLEAR: empty, unmeasured"
      (pacing/forget! p)
      (is (= {:queued-points 0 :capacity-points 16384 :scan-rate 30000 :measured? false}
             (pacing/buffer-state p (ms 20)))))
    (testing "never above the ring"
      (pacing/sent! p 40000 (ms 20))
      (is (= 16384 (:queued-points (pacing/buffer-state p (ms 20))))))))

(deftest correction-never-negative-test
  (let [p (pacing/make {:rate 30000 :lead-ms 60})
        t0 1000000000]
    (pacing/sent! p 300 t0)
    (pacing/corrected! p 5000 t0)
    (is (= 0 (:queued-points (pacing/buffer-state p t0))))
    (is (= 0.0 (pacing/fill p t0)))
    (testing "a negative deficit is no correction"
      (pacing/sent! p 300 t0)
      (pacing/corrected! p -50 t0)
      (is (= 300 (:queued-points (pacing/buffer-state p t0)))))))

(deftest run-counts-points-since-the-queue-emptied-test
  (let [p (pacing/make {:rate 30000 :lead-ms 60})
        t0 1000000000]
    (is (= 0 (pacing/run p)))
    (pacing/sent! p 900 t0)
    (pacing/sent! p 500 (+ t0 10000000))
    (is (= 1400 (pacing/run p)))
    (pacing/forget! p)
    (is (= 0 (pacing/run p)))))

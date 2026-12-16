(ns ildawave.ilw.fake-board-test
  "The fake against the firmware's rules (docs/ilw-contract.md Part A), with raw datagrams."
  (:require [clojure.test :refer [deftest is testing use-fixtures]]
            [ildawave.ilw.fake-board :as fake]))

(def ^:dynamic *board* nil)

(use-fixtures :each (fn [t]
                      (let [b (fake/start!)]
                        (try (binding [*board* b] (t)) (finally (fake/stop! b))))))

(defn- bytes* ^bytes [& xs] (byte-array (map unchecked-byte (flatten xs))))

(defn- send! [& xs] (fake/send! *board* (apply bytes* xs)))

(defn- settle [] (Thread/sleep 30) (fake/snapshot *board*))

(defn- point16 [x y r g b i]
  (let [le (fn [v] [(bit-and v 0xFF) (bit-and (bit-shift-right v 8) 0xFF)])]
    (mapcat le [x y r g b i])))

(defn- points16 [pts]
  (bytes* 0x49 2 (count pts) (map #(apply point16 %) pts)))

(deftest fake-follows-the-firmware-test
  (testing "bad CONFIGs are ignored"
    (send! 0x49 1 1 3 7 0x2C)            ; 6 bytes
    (send! 0x49 1 2 3 7 0x2C 1)          ; version 2
    (send! 0x49 1 1 9 7 0x2C 1)          ; no format 9
    (send! 0x49 1 1 3 7 0 0)             ; rate 0
    (send! 0x4A 1 1 3 7 0x2C 1)          ; not the magic
    (is (false? (:configured? (settle))))
    (is (= 5 (:ignored (settle)))))
  (testing "POINTS before CONFIG are ignored"
    (fake/send! *board* (points16 [[0 0 0 0 0 0]]))
    (is (zero? (:accepted (settle)))))
  (testing "CONFIG at 30,000 pts/s, XYRGBI16, enable + clear + defaults"
    (send! 0x49 1 1 3 7 0x2C 1)
    (let [st (settle)]
      (is (:configured? st))
      (is (:enabled? st))
      (is (= 30000 (:pps st)))
      (is (= 4 (:prefill st)))))
  (testing "a POINTS whose length doesn't match its count is ignored"
    (let [b (points16 [[0 0 0 0 0 0] [1 1 1 1 1 1]])]
      (fake/send! *board* (java.util.Arrays/copyOf b (dec (alength b))))
      (is (zero? (:accepted (settle))))))
  (testing "points decode as decode_point does"
    (fake/send! *board* (points16 [[0 0 0 0 0 0] [16384 -16384 65535 0 0 65535]]))
    (is (= [[0 0 -32768 -32768 -32768 -32768 -32768 -32768]
            [16384 -16384 32767 -32768 -32768 32767 -32768 -32768]]
           (:samples (settle)))))
  (testing "output starts once 4 blocks of 256 are in"
    (fake/send! *board* (points16 (repeat 200 [0 0 0 0 0 0])))
    (fake/send! *board* (points16 (repeat 200 [0 0 0 0 0 0])))
    (fake/send! *board* (points16 (repeat 200 [0 0 0 0 0 0])))
    (fake/send! *board* (points16 (repeat 200 [0 0 0 0 0 0])))
    (fake/send! *board* (points16 (repeat 200 [0 0 0 0 0 0])))
    (is (false? (:started? (settle))) "1,002 points")
    (fake/send! *board* (points16 (repeat 30 [0 0 0 0 0 0])))
    (is (:started? (settle)) "1,032 points"))
  (testing "100 ms without points: dark and emptied, still enabled"
    (Thread/sleep 150)
    (let [st (fake/snapshot *board*)]
      (is (false? (:started? st)))
      (is (:enabled? st))
      (is (some #{:blanked} (:log st)))))
  (testing "500 ms: disabled, and OUTPUT_ON can't bring it back"
    ;; OUTPUT_ON doesn't restart the 500 ms timer, so the check before the
    ;; next datagram disables ILW again: after a timeout only a CONFIG
    ;; re-enables it (ilw_protocol.c handle_control, safety_check).
    (Thread/sleep 450)
    (is (false? (:enabled? (fake/snapshot *board*))))
    (let [before (:accepted (fake/snapshot *board*))]
      (fake/send! *board* (points16 [[0 0 0 0 0 0]]))
      (is (= before (:accepted (settle))))
      (send! 0x49 3 1)
      (fake/send! *board* (points16 [[0 0 0 0 0 0]]))
      (is (= before (:accepted (settle))))
      (send! 0x49 1 1 3 7 0x2C 1)
      (fake/send! *board* (points16 [[0 0 0 0 0 0]]))
      (is (= (inc before) (:accepted (settle))))))
  (testing "OUTPUT_ON within 500 ms of the last points does re-enable"
    (send! 0x49 3 2)
    (is (false? (:enabled? (settle))))
    (send! 0x49 3 1)
    (fake/send! *board* (points16 [[0 0 0 0 0 0]]))
    (is (:enabled? (settle))))
  (testing "CLEAR_BUFFER stops and stays enabled; STOP disables"
    (send! 0x49 3 3)
    (let [st (settle)] (is (:enabled? st)) (is (false? (:started? st))))
    (send! 0x49 3 0)
    (is (false? (:enabled? (settle)))))
  (testing "a format without intensity leaves it at full"
    (send! 0x49 1 1 2 7 0x2C 1)
    (fake/send! *board* (bytes* 0x49 2 1 0 0 0 0 0 0 0 0 0 0))
    (is (= [0 0 -32768 -32768 -32768 32767 -32768 -32768] (peek (:samples (settle)))))))

(deftest fake-loses-and-drifts-when-asked-test
  (let [b (fake/start! {:drop-every 3 :clock-ppm 1000000})]
    (try
      (fake/send! b (bytes* 0x49 1 1 3 7 0x2C 1))
      (dotimes [_ 6] (fake/send! b (points16 (repeat 200 [0 0 0 0 0 0]))))
      (Thread/sleep 30)
      (let [st (fake/snapshot b)]
        (testing "every 3rd POINTS datagram is lost before the board sees it"
          (is (= 800 (:accepted st)))
          (is (= 2 (:lost st)))
          (is (= 4 (:points-packets st))))
        (testing "queued is the ring's fill"
          (is (= (long (:queued st)) (fake/queued b)))))
      (finally (fake/stop! b))))
  (testing "off by default"
    (is (zero? (:lost (fake/snapshot *board*))))))

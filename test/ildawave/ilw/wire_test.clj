(ns ildawave.ilw.wire-test
  (:require [clojure.edn :as edn]
            [clojure.java.io :as io]
            [clojure.string :as str]
            [clojure.test :refer [deftest is testing]]
            [ildawave.ilw.test-support :refer [host-frame]]
            [ildawave.ilw.wire :as wire])
  (:import [java.nio ByteBuffer]
           [java.util Arrays]))

(def vectors
  (edn/read-string (slurp (io/resource "ildawave/ilw/sender_vectors.edn"))))

(defn- hex->bytes ^bytes [s]
  (byte-array (map #(unchecked-byte (Integer/parseInt % 16)) (str/split s #" "))))

(defn- bytes->hex [^bytes b]
  (str/join " " (map #(format "%02X" (bit-and (long %) 0xFF)) b)))

(defn- datagrams
  "Every datagram send-segments! sends for frame's first n points copies
   times over, as hex strings."
  [format frame n copies ppp]
  (let [out (atom [])
        buf (wire/datagram-buffer format ppp)
        sent (wire/send-segments! (fn [^ByteBuffer b]
                                    (swap! out conj (bytes->hex (Arrays/copyOfRange (.array b) 0 (.limit b)))))
                                  buf (wire/layout format)
                                  (vec (repeat copies [(host-frame frame) 0 n])) ppp)]
    (is (= sent (count @out)))
    @out))

(deftest config-packet-matches-sender-test
  (is (= "c545ef30852f375f5377ca38f95c18a10a473e3c" (:ildawave-commit vectors)))
  (is (false? (:sender-dirty? vectors)))
  (doseq [{:keys [format pps flags bytes]} (:configs vectors)]
    (testing (str format " " pps)
      (is (= bytes (bytes->hex (wire/config-packet format (wire/pps100 pps nil) flags))))
      (is (= bytes (bytes->hex (wire/config-packet format (wire/pps100 pps nil))))))))

(deftest control-packets-match-sender-test
  (doseq [{:keys [command bytes]} (:controls vectors)]
    (is (= bytes (bytes->hex (wire/control-packet command))) (str command))))

(deftest points-packet-matches-sender-test
  (doseq [{:keys [format frame bytes]} (:points vectors)]
    (testing (str format " " (count frame))
      (is (= [bytes] (datagrams format frame (count frame) 1 120)))))
  (testing "the contract's B.1 examples"
    (is (= ["49 02 02 00 00 00 00 00 00 00 00 00 00 00 00 00 40 00 C0 FF FF 00 00 00 00 FF FF"]
           (datagrams :xyrgbi16 [[0 0 0 0 0] [0.5 -0.5 1 0 0]] 2 1 80)))
    (is (= ["49 02 02 00 00 00 00 00 00 00 00 00 40 00 C0 FF 00 00 FF"]
           (datagrams :xyrgbi8 [[0 0 0 0 0] [0.5 -0.5 1 0 0]] 2 1 80)))
    (is (= 27 (alength (hex->bytes "49 02 02 00 00 00 00 00 00 00 00 00 00 00 00 00 40 00 C0 FF FF 00 00 00 00 FF FF"))))))

(deftest datagrams-split-at-points-per-packet-test
  (let [frame (vec (cons [0 0 0 0 0] (for [i (range 499)] [(/ i 500.0) 0 1 1 1])))
        out (datagrams :xyrgbi16 frame 500 4 80)
        sizes (map #(count (str/split % #" ")) out)]
    (testing "2,000 points at 80 a packet: 25 datagrams, all full"
      (is (= 25 (count out)))
      (is (every? #{(+ 3 (* 80 12))} sizes)))
    (testing "W-1: each datagram's count byte matches its length"
      (doseq [h out
              :let [b (hex->bytes h)]]
        (is (= (alength b) (+ 3 (* 12 (bit-and (aget b 2) 0xFF)))))))
    (testing "copies follow each other: datagram 6 starts at point 480, and point 500 is the frame's first again"
      (let [all (vec (mapcat #(partition 12 (drop 3 (str/split % #" "))) out))]
        (is (= 2000 (count all)))
        (is (= (nth all 0) (nth all 500) (nth all 1500)))
        (is (= (nth all 499) (nth all 999))))))
  (testing "the last datagram is the short one"
    (let [out (datagrams :xyrgbi8 [[0 0 0 0 0] [1 1 1 1 1] [0 0 1 0 0]] 3 7 16)]
      (is (= [16 5] (map #(bit-and (aget (hex->bytes %) 2) 0xFF) out))))))

(deftest rate-rounds-to-hundreds-and-board-limit-test
  (is (= 300 (wire/pps100 30000 nil)))
  (is (= 303 (wire/pps100 30303 nil)))
  (is (= 304 (wire/pps100 30350 nil)))
  (is (= 250 (wire/pps100 30000 25000)))
  (is (= 250 (wire/pps100 30000 25099)))
  (is (= 300 (wire/pps100 30000 40000)))
  (is (= 2000 (wire/pps100 500000 nil)))
  (is (= 1 (wire/pps100 10 nil)))
  (is (thrown? clojure.lang.ExceptionInfo (wire/layout :xyrgb16))))

(deftest an-unknown-format-is-refused-alike-test
  (is (thrown-with-msg? clojure.lang.ExceptionInfo #"Unknown ILW point format :xyrgb16" (wire/layout :xyrgb16)))
  (is (thrown-with-msg? clojure.lang.ExceptionInfo #"Unknown ILW point format :xyrgb16" (wire/config-packet :xyrgb16 300))))

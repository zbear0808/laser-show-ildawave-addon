(ns ildawave.ilw.driver-test
  "The driver against the fake board on loopback (docs/ilw-contract.md Part B)."
  (:require [clojure.test :refer [deftest is testing use-fixtures]]
            [ildawave.ilw.driver :as driver]
            [ildawave.ilw.fake-board :as fake]
            [laser-show.output.api :as api])
  (:import [java.util.concurrent.locks ReentrantLock]))

(def ^:dynamic *board* nil)

(use-fixtures :each (fn [t]
                      (let [b (fake/start!)]
                        (try (binding [*board* b] (t)) (finally (fake/stop! b))))))

(defn- ctx
  ([] (ctx 30000))
  ([rate] {:id :p1 :scan-rate rate :fps 60 :cancelled? (constantly false)}))

(defn- open!
  ([] (open! {} (ctx)))
  ([config c]
   (driver/open (merge {:host "127.0.0.1" :port (fake/port *board*) :web-api? false} config) c)))

(defn- settle [] (Thread/sleep 40) (fake/snapshot *board*))

(defn- stream!
  "Call send-frame! about every 16 ms for ms, with (frame-of i) for the
   i-th call."
  [session ms frame-of]
  (let [end (+ (System/currentTimeMillis) ms)]
    (loop [i 0]
      (when (< (System/currentTimeMillis) end)
        (driver/send-frame! session (frame-of i))
        (Thread/sleep 16)
        (recur (inc i))))))

(defn- ramp
  "A frame of n points, dark first, whose x says which point it is."
  [n colour]
  (vec (cons [-1.0 0.0 0.0 0.0 0.0]
             (for [i (range 1 n)] [(- (/ (* 2.0 i) n) 1.0) 0.5 colour colour colour]))))

(defn- x-of [point] (api/scale-xy (first point) :s16))

(deftest open-sends-two-configs-then-points-test
  (let [s (open!)]
    (try
      (stream! s 200 (constantly (ramp 500 1.0)))
      (let [{:keys [log configs pps]} (settle)]
        (is (= [:config :config] (take 2 log)) "W-2: CONFIG first, twice")
        (is (= 2 configs))
        (is (not-any? #{:config} (drop 2 log)) "no CONFIG later")
        (is (= 30000 pps)))
      (finally (driver/close! s)))))

(deftest rate-goes-out-in-hundreds-test
  (let [s (open! {} (ctx 30303))]
    (try
      (is (= 30300 (:rate s)))
      (is (= 30300 (:pps (settle))))
      (is (= 30300 (get-in (driver/status s) [:info :scan-rate])))
      (finally (driver/close! s)))))

(deftest frames-reach-the-board-in-order-test
  (let [f (ramp 500 1.0)
        g (ramp 300 0.5)
        s (open!)]
    (try
      (stream! s 150 (constantly f))
      (stream! s 150 (constantly g))
      (let [{:keys [samples errors]} (settle)
            xs (mapv first samples)
            fx (mapv x-of f)
            gx (mapv x-of g)
            first-g (some (fn [i] (when (and (= (subvec xs i (+ i 3)) (subvec gx 0 3))
                                             (not= (nth xs (inc i)) (nth fx 1)))
                                    i))
                          (range 0 (- (count xs) 3)))]
        (is (nil? errors))
        (is (some? first-g) "g arrived")
        (testing "W-4: f repeats whole and in order until g takes over at one of f's boundaries"
          (is (zero? (mod first-g 500)))
          (is (= (take first-g (cycle fx)) (take first-g xs))))
        (testing "then g repeats, whole"
          (let [rest-xs (drop first-g xs)
                whole (* 300 (quot (count rest-xs) 300))]
            (is (= (take whole (cycle gx)) (take whole rest-xs)))))
        (testing "intensity is the brightest colour, 0 when dark"
          (is (= [-32768 -32768 -32768 -32768] (subvec (nth samples 0) 2 6)))
          (is (= [32767 32767 32767 32767] (subvec (nth samples 1) 2 6)))))
      (finally (driver/close! s)))))

(deftest output-starts-at-every-rate-test
  (doseq [[rate lead-ms] [[10000 60] [30000 60] [30000 20] [100000 60]]]
    (testing (str rate " pts/s, lead " lead-ms " ms")
      (fake/reset-board! *board*)
      (let [s (open! {:lead-ms lead-ms} (ctx rate))]
        (try
          (driver/send-frame! s (ramp 400 1.0))
          (is (:started? (settle)) "W-5")
          (finally (driver/close! s)))))))

(deftest stream-keeps-the-lead-test
  (let [s (open!)]
    (try
      (stream! s 600 (constantly (ramp 500 1.0)))
      (driver/send-frame! s (ramp 500 1.0))
      (Thread/sleep 5)
      (let [{:keys [queued underruns dropped-full log]} (fake/snapshot *board*)]
        (is (< 1000 queued 2400) (str "about 1,800 points queued, not " queued))
        (is (zero? underruns))
        (is (zero? dropped-full))
        (is (not-any? #{:blanked :disabled} log)))
      (finally (driver/close! s)))))

(deftest empty-frame-clears-then-streams-blank-test
  (let [s (open!)]
    (try
      (stream! s 100 (constantly (ramp 500 1.0)))
      (let [lit-count (count (:samples (settle)))]
        (stream! s 200 (constantly []))
        (let [{:keys [log samples started?]} (settle)
              after (drop (count (take-while (complement #{:clear-buffer}) log)) log)]
          (is (= [:clear-buffer :clear-buffer] (take 2 after)) "S-6: CLEAR twice")
          (is (= 2 (count (filter #{:clear-buffer} log))) "only on the lit → dark edge")
          (is (= [:points] (distinct (drop 2 after))) "then blank points")
          (is (> (count samples) lit-count))
          (testing "W-3: nothing lit after the clear"
            (is (every? #(= [0 0 -32768 -32768 -32768 -32768] (subvec % 0 6)) (drop lit-count samples))))
          (is started? "the blank stream keeps the board running"))
        (testing "lit again: the new frame starts at once"
          (let [before (count (:samples (settle)))]
            (driver/send-frame! s (ramp 500 1.0))
            (is (some #(< -32768 (nth % 2)) (drop before (:samples (settle))))))))
      (finally (driver/close! s)))))

(deftest own-gap-sends-config-again-test
  (let [s (open!)]
    (try
      (stream! s 100 (constantly (ramp 500 1.0)))
      (testing "a 200 ms stall: the board blanked, still enabled; no CONFIG needed"
        (Thread/sleep 200)
        (stream! s 100 (constantly (ramp 500 1.0)))
        (let [{:keys [configs started? enabled?]} (settle)]
          (is (= 2 configs))
          (is enabled?)
          (is started? "restarted from the blanked state")))
      (testing "a 600 ms stall: the board disabled ILW; the driver sends CONFIG again"
        (Thread/sleep 600)
        (is (false? (:enabled? (fake/snapshot *board*))))
        (stream! s 150 (constantly (ramp 500 1.0)))
        (let [{:keys [configs started? enabled?]} (settle)]
          (is (= 4 configs))
          (is enabled?)
          (is started?)))
      (finally (driver/close! s)))))

(deftest board-stop-holds-test
  (let [s (open!)]
    (try
      (stream! s 100 (constantly (ramp 500 1.0)))
      (fake/send! *board* (byte-array (map unchecked-byte [0x49 3 0])))
      (let [accepted (:accepted (settle))]
        (stream! s 300 (constantly (ramp 500 1.0)))
        (let [{:keys [enabled? configs log] :as st} (settle)]
          (is (false? enabled?) "the board's Stop holds (S-7)")
          (is (= 2 configs))
          (is (not-any? #{:output-on} log))
          (is (= accepted (:accepted st)))))
      (finally (driver/close! s)))))

(deftest huge-frame-plays-whole-test
  (let [f (ramp 20000 1.0)
        g (ramp 300 0.5)
        s (open! {} (ctx 100000))]
    (try
      (driver/send-frame! s f)
      (stream! s 350 (constantly g))
      (let [xs (mapv first (:samples (settle)))]
        (is (= (map x-of f) (take 20000 xs)) "all of it, in order")
        (is (= (map x-of g) (take 300 (drop 20000 xs))) "then the newest frame"))
      (finally (driver/close! s)))))

(deftest close-sends-two-stops-test
  (let [s (open!)]
    (stream! s 100 (constantly (ramp 500 1.0)))
    (driver/close! s)
    (driver/close! s)
    (let [{:keys [log enabled? started?]} (settle)]
      (is (= [:stop :stop] (take-last 2 log)) "W-6")
      (is (= 2 (count (filter #{:stop} log))) "a second close! does nothing")
      (is (false? enabled?))
      (is (false? started?)))
    (is (thrown? clojure.lang.ExceptionInfo (driver/send-frame! s (ramp 500 1.0))))))

(deftest close-ends-a-stuck-send-test
  (let [s (open!)
        held (promise)
        release (promise)
        holder (future
                 (let [^ReentrantLock lock (:lock s)]
                   (.lock lock)
                   (deliver held true)
                   @release
                   (.unlock lock)))]
    @held
    (let [t0 (System/nanoTime)]
      (driver/close! s)
      (is (< (/ (- (System/nanoTime) t0) 1e6) 500) "C-4: within CLOSE_MS"))
    (is (.isClosed ^java.net.DatagramSocket (:socket s)))
    (is (= [:stop :stop] (take-last 2 (:log (settle)))) "the STOPs come from a socket of its own")
    (deliver release true)
    @holder))

(deftest status-reads-atoms-only-test
  (let [s (open!)]
    (try
      (driver/send-frame! s (ramp 500 1.0))
      (let [{:keys [level info]} (driver/status s)]
        (is (= :ok level))
        (is (= 30000 (:scan-rate info)))
        (is (= 60 (:lead-ms info)))
        (is (pos? (:sent-pts info))))
      (finally (driver/close! s))))
  (let [s (open! {} (assoc (ctx) :fps 10))]
    (try
      (is (= {:level :warning :message "ILW needs 20 fps or more; this projector runs at 10"}
             (select-keys (driver/status s) [:level :message])))
      (finally (driver/close! s)))))

(deftest bad-config-is-refused-test
  (is (thrown-with-msg? clojure.lang.ExceptionInfo #"address is missing" (driver/open {:host " "} (ctx))))
  (is (thrown-with-msg? clojure.lang.ExceptionInfo #"Buffer lead" (open! {:lead-ms 5} (ctx))))
  (is (thrown-with-msg? clojure.lang.ExceptionInfo #"point format" (open! {:format :full16} (ctx))))
  (is (thrown-with-msg? clojure.lang.ExceptionInfo #"Stopped while opening"
                        (open! {} (assoc (ctx) :cancelled? (constantly true))))))

(ns ildawave.ilw.driver-test
  "The driver against the fake board on loopback (docs/ilw-contract.md Part B)."
  (:require [clojure.test :refer [deftest is testing use-fixtures]]
            [ildawave.ilw.board-api :as board-api]
            [ildawave.ilw.discovery :as discovery]
            [ildawave.ilw.driver :as driver]
            [ildawave.ilw.fake-board :as fake]
            [ildawave.ilw.pacing :as pacing]
            [ildawave.ilw.test-support :refer [board-stop! ctx elapsed-ms host-frame send! stream!]]
            [ildawave.ilw.wire :as wire]
            [laser-show.output.api :as api]
            [laser-show.output.driver :as host-driver])
  (:import [java.net DatagramPacket DatagramSocket InetAddress]
           [java.util Arrays]
           [java.util.concurrent.locks ReentrantLock]))

(def ^:dynamic *board* nil)

(use-fixtures :each (fn [t]
                      (let [b (fake/start!)]
                        (try (binding [*board* b] (t)) (finally (fake/stop! b))))))

(defn- open!
  ([] (open! {} (ctx)))
  ([config c]
   (driver/open (merge {:host "127.0.0.1" :port (fake/port *board*) :web-api? false} config) c)))

(defn- settle [] (Thread/sleep 40) (fake/snapshot *board*))

(defn- ramp
  "A frame of n points, dark first, whose x says which point it is."
  [n colour]
  (vec (cons [-1.0 0.0 0.0 0.0 0.0]
             (for [i (range 1 n)] [(- (/ (* 2.0 i) n) 1.0) 0.5 colour colour colour]))))

(defn- marked
  "n points, dark first, all at x = mark, lit."
  [n mark]
  (vec (cons [mark 0.0 0.0 0.0 0.0] (repeat (dec n) [mark 0.0 1.0 1.0 1.0]))))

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
        (testing "the first send, two whole fs, is padded dark at f's last point up to the start floor"
          (is (= (concat fx fx (repeat 280 (peek fx))) (take 1280 xs))))
        (testing "W-4: then f repeats whole and in order until g takes over at one of f's boundaries"
          (is (zero? (mod (- first-g 1280) 500)))
          (is (= (take (- first-g 1280) (cycle fx)) (take (- first-g 1280) (drop 1280 xs)))))
        (testing "then g repeats, whole"
          (let [rest-xs (drop first-g xs)
                whole (* 300 (quot (count rest-xs) 300))]
            (is (= (take whole (cycle gx)) (take whole rest-xs)))))
        (testing "intensity is the brightest colour, 0 when dark"
          (is (= [-32768 -32768 -32768 -32768] (subvec (nth samples 0) 2 6)))
          (is (= [32767 32767 32767 32767] (subvec (nth samples 1) 2 6)))))
      (finally (driver/close! s)))))

(deftest output-starts-at-every-rate-test
  (doseq [rate [1000 10000 30000 100000]]
    (testing (str rate " pts/s")
      (fake/reset-board! *board*)
      (let [s (open! {} (ctx rate))]
        (try
          (send! s (ramp 400 1.0) 400)
          (is (:started? (settle)) "W-5")
          (finally (driver/close! s)))))))

(deftest stream-keeps-the-lead-test
  (let [s (open!)]
    (try
      (stream! s 600 (constantly (ramp 500 1.0)))
      (let [{:keys [queued underruns dropped-full log]} (fake/snapshot *board*)]
        (is (< 400 queued 1500) (str "about the 30 ms lead, 900 points, queued, not " queued))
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
            (send! s (ramp 500 1.0) 900)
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
      (board-stop! *board*)
      (let [accepted (:accepted (settle))]
        (stream! s 300 (constantly (ramp 500 1.0)))
        (let [{:keys [enabled? configs log] :as st} (settle)]
          (is (false? enabled?) "the board's Stop holds (S-7)")
          (is (= 2 configs))
          (is (not-any? #{:output-on} log))
          (is (= accepted (:accepted st)))))
      (finally (driver/close! s)))))

(deftest ring-sized-frame-plays-whole-test
  (let [f (ramp driver/MAX_FRAME_POINTS 1.0)
        g (ramp 300 0.5)
        s (open! {} (ctx 100000))]
    (try
      (is (= 16384 (:max-points-per-frame (driver/session-info s))) "the ring, A.3")
      (send! s f driver/MAX_FRAME_POINTS)
      (stream! s 350 (constantly g))
      (let [{:keys [samples dropped-full]} (settle)
            xs (mapv first samples)]
        (is (zero? dropped-full))
        (is (= (map x-of f) (take 16384 xs)) "all of it, in order")
        (is (= (map x-of g) (take 300 (drop 16384 xs))) "then the newest frame"))
      (finally (driver/close! s)))))

(deftest longer-frame-is-cut-to-the-ring-test
  (let [f (ramp 20000 1.0)
        s (open! {} (ctx 100000))]
    (try
      (send! s f 20000)
      (let [{:keys [samples dropped-full]} (settle)
            cut (api/cut-frame (host-frame f) driver/MAX_FRAME_POINTS)]
        (is (zero? dropped-full) "the host cut it, so the board drops nothing")
        (is (= 16384 (api/point-count cut) (count samples)))
        (is (= (map #(api/scale-xy (api/x cut %) :s16) (range (api/point-count cut))) (map first samples))))
      (finally (driver/close! s)))))

(deftest ring-sized-frames-stream-without-a-drop-test
  (let [s (open! {} (ctx 100000))]
    (try
      (stream! s 600 (constantly (ramp driver/MAX_FRAME_POINTS 1.0)))
      (let [{:keys [dropped-full samples]} (settle)]
        (is (zero? dropped-full))
        (is (zero? (mod (count samples) driver/MAX_FRAME_POINTS)) "each frame whole")
        (is (< 1 (quot (count samples) driver/MAX_FRAME_POINTS))))
      (finally (driver/close! s)))))

(deftest dark-without-a-budget-test
  (let [s (open!)]
    (try
      (send! s (marked 1300 0.5) 1300)
      (testing "the host's recovery and dark tail send [] with no :point-budget"
        (let [now (System/nanoTime)]
          (driver/send-frame! s [] {:tick nil :rendered-at-ns now :present-at-ns now :point-budget nil})
          (driver/send-frame! s [] {:tick nil :rendered-at-ns now :present-at-ns now :point-budget nil})))
      (let [{:keys [samples log]} (settle)]
        (is (= 2 (count (filter #{:clear-buffer} log))))
        (is (= (+ 1300 1280) (count samples)) "the floor's blanks, then nothing more"))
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
    (is (thrown? clojure.lang.ExceptionInfo (send! s (ramp 500 1.0) 900)))))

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
      (is (< (elapsed-ms t0) 500) "C-4: within CLOSE_MS"))
    (is (.isClosed ^java.net.DatagramSocket (:socket s)))
    (is (= [:stop :stop] (take-last 2 (:log (settle)))) "the STOPs come from a socket of its own")
    (deliver release true)
    @holder))

(deftest status-reads-atoms-only-test
  (let [s (open!)]
    (try
      (send! s (ramp 500 1.0) 900)
      (let [{:keys [level info]} (driver/status s)]
        (is (= :ok level))
        (is (= 30000 (:scan-rate info)))
        (is (nil? (:lead-ms info)) "the host shows its own lead")
        (is (< 1000 (:queued-pts info) 1281))
        (is (false? (:measured? info)))
        (is (pos? (:sent-pts info))))
      (finally (driver/close! s)))))

(deftest bad-config-is-refused-test
  (is (thrown-with-msg? clojure.lang.ExceptionInfo #"address is missing" (driver/open {:host " "} (ctx))))
  (is (thrown-with-msg? clojure.lang.ExceptionInfo #"point format" (open! {:format :full16} (ctx))))
  (is (thrown-with-msg? clojure.lang.ExceptionInfo #"Stopped while opening"
                        (open! {} (assoc (ctx) :cancelled? (constantly true))))))

(deftest pull-sends-each-frame-once-test
  (testing "B-3: each point of a frame reaches the wire once, the newest frame at once"
    (let [s (open!)]
      (try
        (send! s (marked 1300 0.1) 1300)
        (send! s (marked 500 0.2) 500)
        (send! s (marked 700 0.3) 500)
        (let [xs (mapv first (:samples (settle)))
              x (fn [m] (api/scale-xy m :s16))]
          (is (= (concat (repeat 1300 (x 0.1)) (repeat 500 (x 0.2)) (repeat 700 (x 0.3))) xs)))
        (finally (driver/close! s))))))

;; Deliberately not Counted, Indexed, Seqable or a stack (peek).
(deftype OpaqueFrame [points])

(deftest opaque-frame-and-driver-generated-blanks-test
  (let [encode api/encode-points!
        npoints api/point-count x api/x y api/y]
    (doseq [format [:xyrgbi8 :xyrgbi16]]
      (testing format
        (fake/reset-board! *board*)
        (let [s (open! {:format format} (ctx))
              frame (OpaqueFrame. (host-frame (into [[0 0 0 0 0]] (repeat 82 [1.25 -0.5 1 0 0]))))
              ranges (atom [])]
          (try
            (with-redefs [api/point-count (fn ^long [^OpaqueFrame f] (npoints (.-points f)))
                          api/x (fn ^double [^OpaqueFrame f ^long i] (x (.-points f) i))
                          api/y (fn ^double [^OpaqueFrame f ^long i] (y (.-points f) i))
                          api/encode-points! (fn [layout buf ^OpaqueFrame f start end]
                                               (swap! ranges conj [start end])
                                               (encode layout buf (.-points f) start end))]
              (is (= 16 (:transfers (driver/send-frame! s frame {:point-budget 83}))))
              (driver/send-frame! s (OpaqueFrame. []) {:point-budget 300}))
            (let [{:keys [samples log points-packets]} (settle)
                  pad [32767 -16384 -32768 -32768 -32768 -32768]
                  centre [0 0 -32768 -32768 -32768 -32768]]
              (is (= [[0 80] [80 83]] @ranges) "only supplied points go through the host encoder")
              (is (= 32 points-packets) "the frame and its pad share a datagram")
              (is (= 2560 (count samples)))
              (is (= [32767 -16384 32767 -32768 -32768 32767] (subvec (nth samples 82) 0 6)))
              (is (every? #(= pad (subvec % 0 6)) (subvec samples 83 1280)))
              (is (= 2 (count (filter #{:clear-buffer} log))))
              (is (every? #(= centre (subvec % 0 6)) (subvec samples 1280))))
            (finally (driver/close! s))))))))

(deftest pads-to-start-floor-test
  (let [s (open!)
        floor (pacing/start-floor 30000)
        lit? #(< -32768 (nth % 2))]
    (try
      (is (= 1280 floor))
      (testing "not running: 900 lit, then 380 dark at the frame's last point"
        (send! s (marked 900 0.5) 900)
        (let [{:keys [samples started?]} (settle)]
          (is (= 1280 (count samples)))
          (is (every? lit? (subvec samples 1 900)))
          (is (not-any? lit? (subvec samples 900)) "B-4: padding is dark only")
          (is (every? #(= (api/scale-xy 0.5 :s16) (first %)) (subvec samples 900)))
          (is started?)))
      (testing "running: 500 lit, nothing more"
        (send! s (marked 500 0.5) 500)
        (is (= 1780 (count (:samples (settle))))))
      (testing "after a CLEAR, dark: blanks up to the floor, so the board runs"
        (send! s [] 900)
        (let [{:keys [samples started? log]} (settle)]
          (is (some #{:clear-buffer} log))
          (is (= (+ 1780 1280) (count samples)))
          (is started?)))
      (testing "dark and running: the budget's blanks"
        (send! s [] 300)
        (is (= (+ 1780 1280 300) (count (:samples (settle))))))
      (finally (driver/close! s)))))

(deftest dead-socket-throws-reopen-test
  (let [s (open!)]
    (is (map? (driver/buffer-state s (System/nanoTime))))
    (swap! (:board s) assoc :reopen-reason "The board restarted")
    (is (= {:reopen? true} (try (driver/buffer-state s (System/nanoTime)) nil
                                (catch clojure.lang.ExceptionInfo e (ex-data e)))))
    (swap! (:board s) dissoc :reopen-reason)
    (driver/close! s)
    (is (= {:reopen? true} (try (driver/buffer-state s (System/nanoTime)) nil
                                (catch clojure.lang.ExceptionInfo e (ex-data e)))))))

(deftest driver-map-validates-test
  (is (= [] (host-driver/validate-addon-driver driver/driver)))
  (is (fn? (:buffer-state driver/driver)))
  (is (fn? (:session-info driver/driver)))
  (is (not (contains? driver/driver :ready?)))
  (is (= 200000 (get-in driver/driver [:capabilities :scan-rate :max])) "Q1: the firmware's ceiling")
  (is (not-any? #{:lead-ms} (map :key (:fields driver/driver))) "the host owns the lead"))

(deftest open-reports-true-rate-test
  (let [b (fake/start! {:rate-limit 25000 :web? true})]
    (try
      (let [s (driver/open {:host "127.0.0.1" :port (fake/port b) :web-port (fake/web-port b)} (ctx 30000))]
        (try
          (is (= {:scan-rate 25000 :max-points-per-frame 16384} ((:session-info driver/driver) s)))
          (is (= 25000 (:scan-rate ((:buffer-state driver/driver) s (System/nanoTime)))))
          (finally (driver/close! s))))
      (finally (fake/stop! b)))))

(defn- estimate-error
  "How far the driver's estimate is from the fake's ring, after streaming
   ms through the host's pull loop against board, and 10 ms for the fake
   to take the last datagrams."
  [board ms]
  (let [s (driver/open {:host "127.0.0.1" :port (fake/port board) :web-port (fake/web-port board)
                        :monitor-ms 150}
                       (ctx 30000))]
    (try
      (stream! s ms (constantly (ramp 500 1.0)))
      (Thread/sleep 10)
      (let [{:keys [queued-points measured?]} (driver/buffer-state s (System/nanoTime))
            truth (fake/queued board)]
        {:error (Math/abs (- (long queued-points) truth)) :measured? measured?
         :lost (:lost (fake/snapshot board))})
      (finally (driver/close! s)))))

(deftest estimate-tracks-lossy-board-test
  (let [b (fake/start! {:web? true :drop-every 10})]
    (try
      (let [{:keys [error measured? lost]} (estimate-error b 2000)]
        (is (pos? lost))
        (is measured?)
        (is (< error 600) "B-6: within one poll's loss: 150 ms × 30,000 pts/s × 10 %"))
      (finally (fake/stop! b)))))

(deftest estimate-tracks-drifting-board-test
  (let [b (fake/start! {:web? true :clock-ppm 50})]
    (try
      (is (< (:error (estimate-error b 10000)) 600) "no worse than a lossy board's")
      (finally (fake/stop! b)))))

(defn- open-dry! [config]
  ((:open-dry driver/driver) config (ctx)))

(defn- coloured [n rgb]
  (host-frame (vec (for [i (range n)] (into [(- (/ (* 2.0 i) n) 1.0) 0.5] rgb)))))

(def ^:private warm-up-frames
  "Every colour path at every datagram split, [] among them, then the
   longest frame in each colour."
  (let [colours [[0.0 0.0 0.0] [1.0 0.0 0.0] [0.0 1.0 0.0] [0.0 0.0 1.0] [0.8 0.2 0.9]]
        frames (fn [sizes] (for [n sizes, rgb colours] (if (zero? n) [] (coloured n rgb))))]
    (vec (concat (apply concat (repeat 6 (frames [1 2 79 80 81 500 1300 0])))
                 (frames [driver/MAX_FRAME_POINTS])))))

(defn- results
  "What the driver's fns say for each of warm-up-frames, on a clock that
   steps 5 ms a frame, with gaps past the board's blanking (S-7's 100 ms)
   and its timeout (400 ms) among them."
  [session-of]
  (let [clock (atom 0)
        {:keys [send-frame! buffer-state session-info status close!]} driver/driver]
    (with-redefs [driver/now-ns (fn ^long [] (long @clock))]
      (let [s (session-of)]
        (try
          (into [(session-info s)]
                (map-indexed (fn [i frame]
                               (swap! clock + (* 1000000 (cond (zero? (mod (inc i) 70)) 450
                                                               (zero? (mod (inc i) 50)) 150
                                                               :else 5)))
                               [(send-frame! s frame {:point-budget 300}) (buffer-state s @clock) (status s)]))
                warm-up-frames)
          (finally (close! s)))))))

(deftest dry-session-answers-as-a-real-one-test
  (doseq [format [:xyrgbi16 :xyrgbi8]]
    (testing format
      (is (= (results #(open! {:format format} (ctx)))
             (results #(open-dry! {:format format})))))))

(defn- received
  "The next datagram waiting at a dry session's receiver, its bytes."
  [session]
  (let [^DatagramSocket receiver (:receiver session)
        packet (DatagramPacket. (byte-array 2048) 2048)]
    (.setSoTimeout receiver 1000)
    (.receive receiver packet)
    (vec (Arrays/copyOf (.getData packet) (.getLength packet)))))

(deftest dry-session-reaches-only-loopback-test
  (let [refuse (fn [what] (fn [& _] (throw (AssertionError. (str what " called")))))
        logged (atom [])]
    (with-redefs [driver/resolve-host (refuse "resolve-host")
                  driver/open (refuse "open")
                  board-api/preflight (refuse "preflight")
                  board-api/start-monitor! (refuse "start-monitor!")
                  discovery/discover (refuse "discover")
                  api/log (fn [level & _] (swap! logged conj level))]
      (doseq [config [{} {:host "192.0.2.1" :port 1 :web-api? true} {:host "no-such-board.invalid"}
                      {:format :xyrgbi8 :points-per-packet 16 :web-api? true}]]
        (testing config
          (let [s (open-dry! config)
                ^DatagramSocket receiver (:receiver s)]
            (try
              (is (.isLoopbackAddress (.getLocalAddress receiver)))
              (is (= [(.getLocalAddress receiver) (.getLocalPort receiver)] [(:address s) (:port s)])
                  "every send goes to the session's address: its own receiver")
              (let [config-bytes (vec (wire/config-packet (:format config :xyrgbi16) 300))]
                (is (= [config-bytes config-bytes] [(received s) (received s)]) "S-1's CONFIGs"))
              (send! s (marked 500 0.5) 500)
              (is (= [wire/MAGIC wire/TYPE_POINTS (:points-per-packet config 80)] (take 3 (received s))))
              (finally (driver/close! s)))))))
    (is (not-any? #{:info :warn :error} @logged))))

(deftest dry-session-closes-everything-test
  (let [threads #(set (keys (Thread/getAllStackTraces)))
        before (threads)
        closed? (fn [s] (mapv #(.isClosed ^DatagramSocket (% s)) [:socket :receiver]))
        a (open-dry! {})
        b (open-dry! {})]
    (driver/close! a)
    (driver/close! a)
    (is (= [true true] (closed? a)))
    (testing "another dry session runs on"
      (is (= [false false] (closed? b)))
      (is (map? (send! b (marked 500 0.5) 500))))
    (testing "with a send stuck"
      (let [^ReentrantLock lock (:lock b)
            holder (doto (Thread. (fn [] (.lock lock) (Thread/sleep 300) (.unlock lock))) .start)]
        (while (not (.isLocked lock)) (Thread/onSpinWait))
        (let [t0 (System/nanoTime)]
          (driver/close! b)
          (is (< (elapsed-ms t0) 500)))
        (is (= [true true] (closed? b)))
        (.join holder)))
    (is (empty? (remove before (threads))) "no thread of its own")))

(deftest failed-dry-open-leaves-nothing-open-test
  (is (thrown-with-msg? clojure.lang.ExceptionInfo #"Stopped while opening"
                        ((:open-dry driver/driver) {} (assoc (ctx) :cancelled? (constantly true)))))
  (let [opened (atom nil)]
    (with-redefs [driver/send-config! (fn [session] (reset! opened session) (throw (ex-info "no send" {})))]
      (is (thrown-with-msg? clojure.lang.ExceptionInfo #"no send" (open-dry! {}))))
    (is (.isClosed ^DatagramSocket (:socket @opened)))
    (with-open [again (DatagramSocket. (int (:port @opened)) (InetAddress/getLoopbackAddress))]
      (is (.isBound again) "the receiver's port is free again"))))

(ns ildawave.ilw.test-support
  "Helpers the driver's tests share: the host's ctx, the host's pull loop
   (docs/OUTPUT_DRIVERS.md §1.6a), the board's own Stop, and elapsed time."
  (:require [ildawave.ilw.driver :as driver]
            [ildawave.ilw.fake-board :as fake]))

(defn ctx
  "The ctx the host gives :open (its streaming engine's keys)."
  ([] (ctx 30000))
  ([rate] {:id :p1 :scan-rate rate :fps 60 :cancelled? (constantly false)}))

(defn filled
  "frame repeated whole until it has at least budget points, as the host
   fills a buffered driver's frame; [] stays []."
  [frame budget]
  (if (empty? frame)
    frame
    (into [] cat (repeat (max 1 (long (Math/ceil (/ (double budget) (count frame))))) frame))))

(defn send!
  "One send as the host's pull loop makes it, with budget points asked
   for."
  [session frame budget]
  (let [now (System/nanoTime)]
    (driver/send-frame! session (filled frame budget)
                        {:tick nil :rendered-at-ns now :present-at-ns now :point-budget budget})))

(def lead-ms
  "The host's default Lead (docs/OUTPUT_DRIVERS.md §1.6a)."
  30)

(defn stream!
  "The host's pull loop for ms: whenever :buffer-state says the queue is
   under the lead, send (frame-of i), filled to the missing points, for
   the i-th send; else wait a millisecond."
  [session ms frame-of]
  (let [end (+ (System/currentTimeMillis) ms)]
    (loop [i 0]
      (when (< (System/currentTimeMillis) end)
        (let [{:keys [queued-points scan-rate]} (driver/buffer-state session (System/nanoTime))
              target (long (Math/ceil (/ (* (double scan-rate) lead-ms) 1000.0)))]
          (if (< (long queued-points) target)
            (do (send! session (frame-of i) (- target (long queued-points)))
                (recur (inc i)))
            (do (Thread/sleep 1)
                (recur i))))))))

(defn board-stop!
  "The board's own Stop, as its web page's ilw_protocol_stop leaves ILW:
   disabled, still configured. Sent as CONTROL STOP, which does the same."
  [board]
  (fake/send! board (byte-array (map unchecked-byte [0x49 3 0]))))

(defn elapsed-ms
  "Milliseconds since t0, a System/nanoTime."
  ^double [^long t0]
  (/ (- (System/nanoTime) t0) 1e6))

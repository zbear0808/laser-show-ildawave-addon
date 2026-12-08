(ns ildawave.ilw.test-support
  "Helpers the driver's tests share: the host's ctx, a stream of sends at
   about 60 fps, the board's own Stop, and elapsed time."
  (:require [ildawave.ilw.driver :as driver]
            [ildawave.ilw.fake-board :as fake]))

(defn ctx
  "The ctx the host gives :open (its streaming engine's keys)."
  ([] (ctx 30000))
  ([rate] {:id :p1 :scan-rate rate :fps 60 :cancelled? (constantly false)}))

(defn stream!
  "Call send-frame! about every 16 ms for ms, with (frame-of i) for the
   i-th call."
  [session ms frame-of]
  (let [end (+ (System/currentTimeMillis) ms)]
    (loop [i 0]
      (when (< (System/currentTimeMillis) end)
        (driver/send-frame! session (frame-of i))
        (Thread/sleep 16)
        (recur (inc i))))))

(defn board-stop!
  "The board's own Stop, as its web page's ilw_protocol_stop leaves ILW:
   disabled, still configured. Sent as CONTROL STOP, which does the same."
  [board]
  (fake/send! board (byte-array (map unchecked-byte [0x49 3 0]))))

(defn elapsed-ms
  "Milliseconds since t0, a System/nanoTime."
  ^double [^long t0]
  (/ (- (System/nanoTime) t0) 1e6))

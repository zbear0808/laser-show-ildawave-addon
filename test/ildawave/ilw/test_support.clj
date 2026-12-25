(ns ildawave.ilw.test-support
  "Helpers the driver's tests share: the host's ctx, the host's pull loop
   (docs/OUTPUT_DRIVERS.md §1.6a, C-14) with its own pull-step and
   point-budget/fill, the board's own Stop, and elapsed time."
  (:require [ildawave.ilw.driver :as driver]
            [ildawave.ilw.fake-board :as fake]
            [laser-show.animation.frame :as frame]
            [laser-show.animation.point-budget :as point-budget]
            [laser-show.backend.streaming-engine :as engine]
            [laser-show.output.api :as api]
            [laser-show.output.driver :as host-driver])
  (:import [java.util.concurrent.locks LockSupport]))

(defn ctx
  "The ctx the host gives :open (its streaming engine's keys)."
  ([] (ctx 30000))
  ([rate] {:id :p1 :scan-rate rate :fps 60 :cancelled? (constantly false)}))

(def lead-ms
  "The host's default Lead (docs/OUTPUT_DRIVERS.md §1.6a)."
  30)

(def ^:private interval-ns
  "One frame interval at ctx's 60 fps."
  (quot 1000000000 60))

(defn- info
  "The host's pull-info: the session's :session-info over its defaults."
  [session]
  (let [{:keys [scan-rate max-points-per-frame points-multiple]}
        (merge {:points-multiple 1} (host-driver/sanitize-session-info (driver/session-info session)))]
    {:scan-rate scan-rate :max-points max-points-per-frame :points-multiple points-multiple
     :interval-ns interval-ns}))

(defn- frame-limit
  "The host's frame limit: the session's, capped at the queue's capacity
   while the queue is known."
  [info state]
  (let [static (:max-points info)]
    (cond
      (nil? state) static
      static (min (long static) (long (:capacity-points state)))
      :else (:capacity-points state))))

(defn host-frame
  "points, a vector of [x y r g b], as the host hands it over: a packed
   Frame, since the output API reads no vector of points. A Frame or []
   passes through."
  [points]
  (if (and (vector? points) (seq points)) (frame/from-vectors points) points))

(defn- made
  "frame as the host makes it for budget: repeated whole up to the budget
   within limit (point-budget/fill), then cut to limit (C-12)."
  [frame budget limit]
  (cond-> (point-budget/fill (host-frame frame) budget limit)
    limit (api/cut-frame limit)))

(defn- send-made!
  [session frame present-at-ns budget]
  (driver/send-frame! session frame {:tick nil :rendered-at-ns (System/nanoTime)
                                     :present-at-ns present-at-ns :point-budget budget}))

(defn- state-now
  [session now]
  (host-driver/sanitize-buffer-state (driver/buffer-state session now)))

(defn send!
  "One send as the host's pull loop makes it, with budget points asked
   for, the frame filled and cut as the host does."
  [session frame budget]
  (let [now (System/nanoTime)]
    (send-made! session (made frame budget (frame-limit (info session) (state-now session now))) now budget)))

(defn- park-until! [^long at-ns]
  (let [d (- at-ns (System/nanoTime))]
    (when (pos? d) (LockSupport/parkNanos d))))

(defn stream!
  "The host's pull loop (streaming-engine/pull-loop) for ms: its own
   pull-step sizes each send of (frame-of i), the i-th; a frame longer than
   the room (capacity − queued) isn't sent, and the loop waits for the
   queue to drain by the overflow (C-14); a nil :buffer-state is push
   pacing, one frame an interval with no budget."
  [session ms frame-of]
  (let [end (+ (System/nanoTime) (* 1000000 (long ms)))
        info (info session)
        gap-ns 1000000]
    (loop [i 0]
      (let [now (System/nanoTime)]
        (when (< now end)
          (let [state (state-now session now)
                step (when state (engine/pull-step state lead-ms info now))
                budget (long (:budget step 0))]
            (cond
              (nil? state)
              (do (send-made! session (made (frame-of i) nil (:max-points info)) now nil)
                  (park-until! (+ now interval-ns))
                  (recur (inc i)))

              (pos? budget)
              (let [f (made (frame-of i) budget (frame-limit info state))
                    room (- (long (:capacity-points state)) (long (:queued-points state)))
                    over (- (count f) room)]
                (if (pos? over)
                  (do (park-until! (+ now (max gap-ns (long (/ (* 1e9 over) (double (:scan-rate state)))))))
                      (recur i))
                  (do (send-made! session f (:present-at-ns step) budget)
                      (recur (inc i)))))

              :else
              (do (park-until! (max (+ now gap-ns) (long (:wake-at-ns step))))
                  (recur i)))))))))

(defn board-stop!
  "The board's own Stop, as its web page's ilw_protocol_stop leaves ILW:
   disabled, still configured. Sent as CONTROL STOP, which does the same."
  [board]
  (fake/send! board (byte-array (map unchecked-byte [0x49 3 0]))))

(defn elapsed-ms
  "Milliseconds since t0, a System/nanoTime."
  ^double [^long t0]
  (/ (- (System/nanoTime) t0) 1e6))

(ns ildawave.ilw.pacing
  "An estimate of how many points are queued on the board, for a stream it
   plays at a fixed rate and never reports on (ILW has no replies). The
   estimate drains at the rate since the last update, grows by every point
   sent, and loses what the board's web API says it never accepted
   (corrected!). The host reads it as :buffer-state and sizes its frames
   by it. The idea is the Pangolin add-on's FIFO estimate
   (pangolin.flashback.pacing), rewritten for a point stream.

   The board starts output only once prefill-blocks blocks of 256 points
   have reached its output processor, and holds a partial block back
   (ilw_protocol.c prefill_packets_for_pps and feed_task), so the driver
   pads a run to start-floor (W-5).")

(set! *warn-on-reflection* true)
(set! *unchecked-math* :warn-on-boxed)

(def ^:const BLOCK
  "Points per block the board forwards to its output processor
   (rp_manager.h RP_STREAM_SAMPLES_PER_PACKET)."
  256)

(defn prefill-blocks
  "The blocks the board queues before it starts output at rate:
   clamp(ceil(ceil(rate × 30 ms) / 256), 4, 12), as the firmware's
   prefill_packets_for_pps."
  ^long [rate]
  (let [samples (quot (+ (* (long rate) 30000) 999999) 1000000)
        blocks (quot (+ samples (dec BLOCK)) BLOCK)]
    (-> blocks (max 4) (min 12))))

(defn start-floor
  "The fewest points at rate that always start output: one block more than
   the start threshold."
  ^long [rate]
  (* (inc (prefill-blocks rate)) BLOCK))

(def ^:const CAPACITY
  "The board's ring of points (docs/ilw-contract.md A.3, ilw.c:50)."
  16384)

(deftype ^:private Queue [^double fill ^boolean timed? ^long at-ns ^long run ^boolean measured?])

;; A Queue, not a map: the host reads :buffer-state every pull and the
;; driver records every send, and a map of boxed numbers per update was
;; most of what a frame allocated (test/ildawave/perf/scorecard.edn).
(def ^:private empty-queue (Queue. 0.0 false 0 0 false))

(defn make
  "A pacer for a stream played at rate pts/s."
  [{:keys [rate]}]
  {:rate (double rate)
   :state (atom empty-queue)})

(defn- drained
  "q at now-ns: fill less what the board played since q's time."
  ^Queue [^double rate ^Queue q ^long now-ns]
  (Queue. (if (.-timed? q)
            (max 0.0 (- (.-fill q) (* rate (/ (- now-ns (.-at-ns q)) 1e9))))
            (.-fill q))
          true now-ns (.-run q) (.-measured? q)))

(defn- drain! [pacer ^long now-ns]
  (let [rate (double (:rate pacer))]
    (swap! (:state pacer) #(drained rate % now-ns))))

(defn fill
  "The estimated number of points still queued at now-ns."
  ^double [pacer ^long now-ns]
  (.-fill ^Queue (drain! pacer now-ns)))

(defn sent!
  "Record that points went out at now-ns."
  [pacer ^long points ^long now-ns]
  (let [rate (double (:rate pacer))]
    (swap! (:state pacer) (fn [st] (let [^Queue q (drained rate st now-ns)]
                                     (Queue. (+ (.-fill q) points) true now-ns
                                             (+ (.-run q) points) (.-measured? q))))))
  nil)

(defn corrected!
  "Take deficit points the board never accepted (UDP loss, a full ring)
   off the estimate at now-ns, and mark it measured."
  [pacer deficit ^long now-ns]
  (let [rate (double (:rate pacer))
        taken (max 0.0 (double deficit))]
    (swap! (:state pacer) (fn [st] (let [^Queue q (drained rate st now-ns)]
                                     (Queue. (max 0.0 (- (.-fill q) taken)) true now-ns
                                             (.-run q) true)))))
  nil)

(defn run
  "The points sent since the queue last emptied: once they reach
   start-floor the board is playing."
  ^long [pacer]
  (.-run ^Queue @(:state pacer)))

(defn buffer-state
  "The host's :buffer-state at now-ns: the estimate, whole and within the
   ring, measured once a poll has corrected it since the queue emptied."
  [pacer ^long now-ns]
  (let [^Queue q (drain! pacer now-ns)]
    {:queued-points (min CAPACITY (Math/round (.-fill q)))
     :capacity-points CAPACITY
     :scan-rate (long (:rate pacer))
     :measured? (.-measured? q)}))

(defn forget!
  "Forget the estimate: the board emptied its queue (a CLEAR, or its own
   100 ms timeout)."
  [pacer]
  (reset! (:state pacer) empty-queue)
  nil)

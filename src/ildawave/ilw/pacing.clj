(ns ildawave.ilw.pacing
  "An estimate of how many points are queued on the board, for a stream it
   plays at a fixed rate and never reports on (ILW has no replies). The
   estimate drains at the rate since the last update and grows by every
   point sent; each send tops it up to the lead. The idea is the Pangolin
   add-on's FIFO estimate (pangolin.flashback.pacing), rewritten for a
   point stream instead of whole frame copies.

   The lead never goes below start-floor: the board starts output only once
   prefill-blocks blocks of 256 points have reached its output processor,
   and holds a partial block back (ilw_protocol.c prefill_packets_for_pps
   and feed_task), so a smaller lead would never start (W-5).")

(set! *warn-on-reflection* true)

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
  "The smallest lead at rate that always starts output: one block more than
   the start threshold."
  ^long [rate]
  (* (inc (prefill-blocks rate)) BLOCK))

(defn lead-points
  "The lead at rate for lead-ms: rate × lead-ms, at least start-floor."
  ^long [rate lead-ms]
  (max (Math/round (/ (* (double rate) (double lead-ms)) 1000.0))
       (start-floor rate)))

(def ^:private empty-queue {:fill 0.0 :at-ns nil})

(defn make
  "A pacer for a stream played at rate pts/s, keeping about lead-ms
   queued."
  [{:keys [rate lead-ms]}]
  {:rate (double rate)
   :lead (lead-points rate lead-ms)
   :state (atom empty-queue)})

(defn- drained [{:keys [rate]} {:keys [fill at-ns] :as st} now-ns]
  (if at-ns
    (assoc st
           :fill (max 0.0 (- (double fill) (* (double rate) (/ (- (long now-ns) (long at-ns)) 1e9))))
           :at-ns now-ns)
    (assoc st :at-ns now-ns)))

(defn fill
  "The estimated number of points still queued at now-ns."
  ^double [pacer now-ns]
  (:fill (swap! (:state pacer) #(drained pacer % now-ns))))

(defn wanted
  "How many points to send at now-ns to bring the queue up to the lead: 0
   when it is there already."
  ^long [pacer now-ns]
  (max 0 (long (Math/ceil (- (double (:lead pacer)) (fill pacer now-ns))))))

(defn sent!
  "Record that points went out at now-ns."
  [pacer points now-ns]
  (swap! (:state pacer) (fn [st] (update (drained pacer st now-ns) :fill + (double points))))
  nil)

(defn forget!
  "Forget the estimate: the board emptied its queue (a CLEAR, or its own
   100 ms timeout)."
  [pacer]
  (reset! (:state pacer) empty-queue)
  nil)

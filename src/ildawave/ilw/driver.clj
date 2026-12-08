(ns ildawave.ilw.driver
  "The :ildawave/ilw output driver: Laser Show's frames to an ILDAWaveX16
   board over ILW v1 (docs/ilw-contract.md has the rules S-1…S-10 cited
   here).

   ILW wants an unbroken point stream at one fixed rate and never replies,
   while the app hands over a frame per tick. So the session keeps a stream
   cursor: each send tops the board's estimated queue up to the lead,
   continuing the current frame where it left off, repeating it, and moving
   to the newest frame only at a frame boundary, where its first point is
   dark (host C-1). A frame never goes out cut short."
  (:require [clojure.string :as str]
            [ildawave.ilw.board-api :as board-api]
            [ildawave.ilw.discovery :as discovery]
            [ildawave.ilw.pacing :as pacing]
            [ildawave.ilw.wire :as wire]
            [laser-show.output.api :as api])
  (:import [java.net DatagramPacket DatagramSocket InetAddress UnknownHostException]
           [java.nio ByteBuffer]
           [java.util.concurrent TimeUnit]
           [java.util.concurrent.locks ReentrantLock]))

(set! *warn-on-reflection* true)

(def ^:private logger "ildawave.ilw")

(def ^:const OWN_GAP_MS
  "A gap of the driver's own this long may have let the board's 500 ms
   timeout disable ILW. Only a CONFIG re-enables it then: OUTPUT_ON doesn't
   restart the board's timer, so its next check disables ILW again
   (ilw_protocol.c handle_control, safety_check). So the next send sends
   the session's CONFIG again first (S-7)."
  400)

(def ^:const BOARD_BLANK_MS
  "The board stops output and empties its queue after this long without
   points (ilw_protocol.c ILW_BLANK_TIMEOUT_US)."
  100)

(def ^:const MIN_FPS
  "Below this the app's sends come further apart than BOARD_BLANK_MS."
  20)

(def ^:const CLOSE_LOCK_MS
  "How long close! waits for a send in progress before it closes the
   socket under it (host C-4)."
  100)

(def ^:private blank-frame
  "Dark points at the centre, for the stream while the show is dark (S-6)."
  (vec (repeat pacing/BLOCK [0.0 0.0 0.0 0.0 0.0])))

(def ^:const MIN_LEAD_MS
  "The smallest buffer lead a projector may ask for; pacing raises any lead
   to the board's start floor (W-5)."
  20)

(def ^:const MAX_LEAD_MS
  "The largest buffer lead a projector may ask for: latency against
   smoothness."
  250)

(def defaults
  "Every setting's default, merged in check-config. :web-port and
   :monitor-ms have no field: tests set them for the fake board."
  {:port wire/DEFAULT_PORT :format :xyrgbi16 :lead-ms 60 :points-per-packet 80 :web-api? true
   :web-port board-api/WEB_PORT :monitor-ms board-api/MONITOR_MS})

(def fields
  [{:key :host :label "Board address" :type :host :required? true :summary? true
    :hint "192.168.1.50 or ildawavex16v2.local"}
   {:key :port :label "ILW port" :type :int :min 1 :max 65535 :default (:port defaults) :summary? true}
   {:key :format :label "Point format" :type :choice :default (:format defaults)
    :options [[:xyrgbi16 "16-bit colour + intensity"] [:xyrgbi8 "8-bit colour + intensity"]]}
   {:key :lead-ms :label "Buffer lead (ms)" :type :int :min MIN_LEAD_MS :max MAX_LEAD_MS
    :default (:lead-ms defaults)}
   {:key :points-per-packet :label "Points per packet" :type :int
    :min wire/MIN_POINTS_PER_PACKET :max wire/MAX_POINTS_PER_PACKET :default (:points-per-packet defaults)}
   {:key :web-api? :label "Read the board's settings" :type :boolean :default (:web-api? defaults)}])

(defn- now-ns ^long [] (System/nanoTime))

(defn- check-config [config]
  (let [{:keys [host port format lead-ms points-per-packet web-api?] :as config} (merge defaults config)]
    (when-not (and (string? host) (not (str/blank? host)))
      (throw (ex-info "The board's address is missing" {:config config})))
    (when-not (and (int? port) (<= 1 port 65535))
      (throw (ex-info (str "ILW port must be 1–65535, not " (pr-str port)) {:config config})))
    (when-not (wire/formats format)
      (throw (ex-info (str "Unknown point format " (pr-str format)) {:config config})))
    (when-not (and (int? lead-ms) (<= MIN_LEAD_MS lead-ms MAX_LEAD_MS))
      (throw (ex-info (str "Buffer lead must be " MIN_LEAD_MS "–" MAX_LEAD_MS " ms, not " (pr-str lead-ms))
                      {:config config})))
    (when-not (and (int? points-per-packet)
                   (<= wire/MIN_POINTS_PER_PACKET points-per-packet wire/MAX_POINTS_PER_PACKET))
      (throw (ex-info (str "Points per packet must be " wire/MIN_POINTS_PER_PACKET "–" wire/MAX_POINTS_PER_PACKET
                           ", not " (pr-str points-per-packet))
                      {:config config})))
    (when-not (boolean? web-api?)
      (throw (ex-info "Read the board's settings must be true or false" {:config config})))
    (assoc config :host (str/trim host))))

(defn- resolve-host ^InetAddress [host]
  (try
    (InetAddress/getByName host)
    (catch UnknownHostException _
      (throw (ex-info (str "Can't find the board " host) {:host host})))))

(defn- send-bytes! [session ^bytes data]
  (let [^DatagramSocket socket (:socket session)]
    (.send socket (DatagramPacket. data (alength data) ^InetAddress (:address session) (int (:port session))))))

(defn- send-twice!
  "Twice, for UDP loss: CONFIG (S-1, S-7) and CLEAR (S-6)."
  [session ^bytes data]
  (send-bytes! session data)
  (send-bytes! session data))

(defn- send-config! [session]
  (send-twice! session (:config-bytes session)))

(defn- stream-of
  "The stream cursor at frame's start, with no newer frame waiting."
  [frame]
  {:frame frame :n (count frame) :cursor 0 :next nil})

(defn- cancelled! [ctx]
  (when-let [cancelled? (:cancelled? ctx)]
    (when (cancelled?)
      (throw (ex-info "Stopped while opening" {})))))

(defn open-session
  "Open a session to the board at config's host (config already checked)
   at pps100, the rate on the wire (S-2), and send its two CONFIGs (S-1).
   The session runs at pps100 × 100 pts/s. board is the :board atom's
   first value (board-api/board-info, or {} without the web API)."
  [config ctx pps100 board]
  (cancelled! ctx)
  (let [{:keys [host port format lead-ms points-per-packet]} config
        address (resolve-host host)
        _ (cancelled! ctx)
        rate (* 100 (long pps100))
        config-bytes (wire/config-packet format pps100)
        point-layout (wire/layout format)
        buf (wire/datagram-buffer format points-per-packet)
        socket (DatagramSocket.)
        packet (DatagramPacket. (.array buf) 0 ^InetAddress address (int port))
        session {:host host :port port :address address :socket socket
                 :layout point-layout :buf buf :packet packet
                 :points-per-packet points-per-packet
                 :config-bytes config-bytes
                 :rate rate :fps (:fps ctx)
                 :pacer (pacing/make {:rate rate :lead-ms lead-ms})
                 :lock (ReentrantLock.) :closed? (atom false)
                 :stream (atom (stream-of nil))
                 :state (atom {:lit? false :last-send-ns (now-ns) :points-sent 0 :datagrams 0
                               :clears 0 :reconfigs 0 :sends 0})
                 :board (atom board)}]
    (try
      (send-config! session)
      (swap! (:state session) assoc :last-send-ns (now-ns))
      (api/log :info logger (str "ILW to " host ":" port " at " rate " pts/s, "
                                 (name format) ", lead " (:lead (:pacer session)) " points"))
      session
      (catch Throwable t
        (.close socket)
        (throw t)))))

(declare close!)

(defn open
  "The driver's :open. With :web-api?, the board's web API is read
   first: a board that can't take the session refuses it, the rate is
   lowered to the board's limit, and a monitor watches the session. A
   board whose web API doesn't answer still gets its stream."
  [config ctx]
  (let [config (check-config config)
        requested (:scan-rate ctx)
        unlimited (wire/pps100 requested nil)]
    (if-not (:web-api? config)
      (open-session config ctx unlimited {})
      (do
        (cancelled! ctx)
        (let [web-port (:web-port config)
              pre (board-api/preflight (:host config) web-port)
              _ (board-api/check! pre config)
              pps100 (wire/pps100 requested (:rate-limit pre))
              warn (board-api/warning pre (* 100 unlimited) (* 100 pps100))
              session (open-session config ctx pps100 (board-api/board-info pre warn))]
          (try
            (assoc session :stop-monitor!
                   (board-api/start-monitor! session web-port (:monitor-ms config)))
            (catch Throwable t
              (close! session)
              (throw t))))))))

(defn- datagram-sender
  "A send! for wire/send-segments!: the session's one packet over buf."
  [session]
  (let [^DatagramSocket socket (:socket session)
        ^DatagramPacket packet (:packet session)]
    (fn [^ByteBuffer buf]
      (.setData packet (.array buf) 0 (.limit buf))
      (.send socket packet))))

(defn- next-segments
  "Take k points from the stream: [segments stream'], where segments are
   [frame start end] runs. The current frame continues from its cursor and
   repeats; a newer frame (:next) takes over at the current one's end."
  [stream k]
  (loop [k (long k)
         frame (:frame stream)
         n (long (:n stream))
         cursor (long (:cursor stream))
         newer (:next stream)
         out []]
    (if (zero? k)
      [out (assoc stream :frame frame :n n :cursor cursor :next newer)]
      (if (= cursor n)
        (if newer
          (recur k newer (long (count newer)) 0 nil out)
          (recur k frame n 0 nil out))
        (let [m (min k (- n cursor))]
          (recur (- k m) frame n (+ cursor m) newer (conj out [frame cursor (+ cursor m)])))))))

(defn- send-run!
  "Top the board up to the lead from the stream. Returns [points datagrams]."
  [session now]
  (let [k (pacing/wanted (:pacer session) now)]
    (if (zero? k)
      [0 0]
      (let [[segments stream] (next-segments @(:stream session) k)
            datagrams (wire/send-segments! (datagram-sender session) (:buf session) (:layout session)
                                           segments (:points-per-packet session))]
        (reset! (:stream session) stream)
        (pacing/sent! (:pacer session) k now)
        [k datagrams]))))

(defn send-frame!
  "The driver's :send-frame!: tops the board's queue up to the lead."
  [session frame]
  (let [^ReentrantLock lock (:lock session)]
    (.lock lock)
    (try
      (when @(:closed? session)
        (throw (ex-info "The ILW session is closed" {})))
      (when-let [reason (:reopen-reason @(:board session))]
        (throw (ex-info reason {:reopen? true})))
      (let [now (now-ns)
            gap-ms (quot (- now (long (:last-send-ns @(:state session)))) 1000000)
            reconfig? (>= gap-ms OWN_GAP_MS)]
        (when (>= gap-ms BOARD_BLANK_MS)
          ;; The board has emptied its queue by now, whatever the estimate says.
          (pacing/forget! (:pacer session)))
        (when reconfig?
          (send-config! session)
          (reset! (:stream session) (stream-of blank-frame))
          (swap! (:state session) #(-> % (assoc :lit? false) (update :reconfigs inc))))
        (let [n (count frame)
              lit? (:lit? @(:state session))
              clear? (and lit? (zero? n))]
          (when clear?
            (send-twice! session (wire/control-packet :clear-buffer))
            (pacing/forget! (:pacer session))
            (swap! (:state session) #(-> % (assoc :lit? false) (update :clears inc))))
          (cond
            (zero? n) (when-not (identical? blank-frame (:frame @(:stream session)))
                        (reset! (:stream session) (stream-of blank-frame)))
            lit? (swap! (:stream session) assoc :next frame)
            ;; After dark, the blanks have no boundary worth keeping.
            :else (reset! (:stream session) (stream-of frame)))
          (let [[points datagrams] (send-run! session now)
                extra (+ (if reconfig? 2 0) (if clear? 2 0))]
            (swap! (:state session) #(-> % (assoc :lit? (pos? n) :last-send-ns now)
                                         (update :points-sent + points)
                                         (update :datagrams + datagrams extra)
                                         (update :sends inc)))
            (when (pos? n)
              {:transfers (max 1 (+ (long datagrams) extra))
               :duration-us (api/scan-duration-us (max 1 (long points)) (:rate session))}))))
      (finally
        (.unlock lock)))))

(defn close!
  "The driver's :close!: two STOPs, then the socket closes (S-8). With a send
   stuck on the streaming thread, the socket closes first, which ends it,
   and the STOPs go out from a short-lived socket. A second call does
   nothing."
  [session]
  (when (compare-and-set! (:closed? session) false true)
    (when-let [stop-monitor! (:stop-monitor! session)]
      (stop-monitor!))
    (let [^ReentrantLock lock (:lock session)
          ^DatagramSocket socket (:socket session)
          stop (wire/control-packet :stop)
          send-stops! (fn [^DatagramSocket s]
                        (dotimes [_ 2]
                          (.send s (DatagramPacket. stop (alength stop) ^InetAddress (:address session)
                                                    (int (:port session))))))]
      (if (.tryLock lock CLOSE_LOCK_MS TimeUnit/MILLISECONDS)
        (try
          (try
            (send-stops! socket)
            (finally
              (.close socket)))
          (finally
            (.unlock lock)))
        (do
          (.close socket)
          (with-open [s (DatagramSocket.)]
            (send-stops! s))))))
  nil)

(defn status
  "The driver's :status: from the session's atoms only (host C-9)."
  [session]
  (let [{:keys [points-sent]} @(:state session)
        board @(:board session)
        fps (:fps session)
        info (cond-> {:scan-rate (:rate session)
                      :lead-ms (Math/round (/ (* 1000.0 (double (:lead (:pacer session)))) (double (:rate session))))
                      :sent-pts points-sent}
               (:product board) (assoc :board (:product board))
               (:esp-fw board) (assoc :firmware (str (:esp-fw board) "/" (:rp-fw board)))
               (:accepted-pts board) (assoc :accepted-pts (:accepted-pts board))
               (:web-api board) (assoc :web-api (:web-api board)))
        problem (or (:error board)
                    (when (and (number? fps) (< (long fps) MIN_FPS))
                      {:level :warning :message (str "ILW needs " MIN_FPS " fps or more; this projector runs at " fps)})
                    (:warning board))]
    (cond-> {:level :ok :info info}
      problem (merge problem))))

(defn describe [config]
  (let [{:keys [host port]} (merge defaults config)]
    (str "ILW " host ":" port)))

(defn make-driver
  "The driver map around open and an optional discover."
  [{:keys [open discover]}]
  (cond-> {:id :ildawave/ilw
           :name "ILDAWaveX16 ILW (UDP)"
           :short-name "ILW"
           :api 1
           :transport :network
           :fields fields
           :capabilities {:scan-rate {:min 1000 :max 100000 :default 30000}
                          :max-points-per-frame nil}
           :open open
           :send-frame! (fn [session frame] (send-frame! session frame))
           :close! (fn [session] (close! session))
           :status (fn [session] (status session))
           :describe (fn [config] (describe config))}
    discover (assoc :discover discover)))

(def driver
  (make-driver {:open (fn [config ctx] (open config ctx))
                :discover (fn [opts] (discovery/discover opts))}))

(ns ildawave.ilw.driver
  "The :ildawave/ilw output driver: Laser Show's frames to an ILDAWaveX16
   board over ILW v1 (docs/ilw-contract.md has the rules S-1…S-10 cited
   here).

   ILW wants an unbroken point stream at one fixed rate and never replies.
   The driver is a buffered one (host §1.6a): :buffer-state reports the
   pacer's estimate of the board's queue, the app sends a frame sized to
   what is missing, and each frame goes out once, whole (S-5)."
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
(set! *unchecked-math* :warn-on-boxed)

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

(def ^:const CLOSE_LOCK_MS
  "How long close! waits for a send in progress before it closes the
   socket under it (host C-4)."
  100)

(def defaults
  "Every setting's default, merged in check-config. :web-port and
   :monitor-ms have no field: tests set them for the fake board."
  {:port wire/DEFAULT_PORT :format :xyrgbi16 :points-per-packet 80 :web-api? true
   :web-port board-api/WEB_PORT :monitor-ms board-api/MONITOR_MS})

(def fields
  [{:key :host :label "Board address" :type :host :required? true :summary? true
    :hint "192.168.1.50 or ildawavex16v2.local"}
   {:key :port :label "ILW port" :type :int :min 1 :max 65535 :default (:port defaults) :summary? true}
   {:key :format :label "Point format" :type :choice :default (:format defaults)
    :options [[:xyrgbi16 "16-bit colour + intensity"] [:xyrgbi8 "8-bit colour + intensity"]]}
   {:key :points-per-packet :label "Points per packet" :type :int
    :min wire/MIN_POINTS_PER_PACKET :max wire/MAX_POINTS_PER_PACKET :default (:points-per-packet defaults)}
   {:key :web-api? :label "Read the board's settings" :type :boolean :default (:web-api? defaults)}])

(def ^:const MAX_FRAME_POINTS
  "The longest frame the board always takes: its ring (pacing/CAPACITY,
   docs/ilw-contract.md A.3), which a frame sent to a stopped board must
   fit, since a datagram that doesn't fit is dropped. Nothing is reserved:
   the start-floor pad only lengthens a frame shorter than the floor, and
   [] sends only blanks."
  pacing/CAPACITY)

(defn- now-ns ^long [] (System/nanoTime))

;; What the session last sent, in the :state atom: a record, so the readers
;; (status, the monitor) keep their keyword lookups, and one is built per
;; frame instead of a map of boxed counters copied per key.
(defrecord SendState [lit? ^long last-send-ns ^long points-sent])

(defn- check-config [config]
  (let [{:keys [host port format points-per-packet web-api?] :as config} (merge defaults config)]
    (when-not (and (string? host) (not (str/blank? host)))
      (throw (ex-info "The board's address is missing" {:config config})))
    (when-not (and (int? port) (<= 1 port 65535))
      (throw (ex-info (str "ILW port must be 1–65535, not " (pr-str port)) {:config config})))
    (when-not (wire/formats format)
      (throw (ex-info (str "Unknown point format " (pr-str format)) {:config config})))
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

(defn- datagram-sender
  "A send! for wire/send-segments!: packet over buf through socket."
  [^DatagramSocket socket ^DatagramPacket packet]
  (fn [^ByteBuffer buf]
    (.setData packet (.array buf) 0 (.limit buf))
    (.send socket packet)))

(defn- cancelled! [ctx]
  (when-let [cancelled? (:cancelled? ctx)]
    (when (cancelled?)
      (throw (ex-info "Stopped while opening" {})))))

(defn- start-session
  "A session to config's port at address (config already checked), its two
   CONFIGs sent (S-1). The rest as open-session's."
  [config ^InetAddress address pps100 board]
  (let [{:keys [host port format points-per-packet]} config
        rate (* 100 (long pps100))
        config-bytes (wire/config-packet format pps100)
        point-layout (wire/layout format)
        buf (wire/datagram-buffer format points-per-packet)
        socket (DatagramSocket.)
        packet (DatagramPacket. (.array buf) 0 address (int port))
        session {:host host :port port :address address :socket socket
                 :layout point-layout :buf buf :packet packet
                 :send! (datagram-sender socket packet)
                 :points-per-packet points-per-packet
                 :config-bytes config-bytes
                 :clear-bytes (wire/control-packet :clear-buffer)
                 :rate rate
                 :pacer (pacing/make {:rate rate})
                 :lock (ReentrantLock.) :closed? (atom false)
                 :state (atom (->SendState false (now-ns) 0))
                 :board (atom board)}]
    (try
      (send-config! session)
      (swap! (:state session) assoc :last-send-ns (now-ns))
      session
      (catch Throwable t
        (.close socket)
        (throw t)))))

(defn open-session
  "Open a session to the board at config's host (config already checked)
   at pps100, the rate on the wire (S-2), and send its two CONFIGs (S-1).
   The session runs at pps100 × 100 pts/s. board is the :board atom's
   first value (board-api/board-info, or {} without the web API)."
  [config ctx pps100 board]
  (cancelled! ctx)
  (let [{:keys [host port format]} config
        address (resolve-host host)
        _ (cancelled! ctx)
        session (start-session config address pps100 board)]
    (api/log :info logger (str "ILW to " host ":" port " at " (:rate session) " pts/s, "
                               (name format)))
    session))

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

(defn open-dry
  "The driver's :open-dry: a session to a loopback socket of its own
   (:receiver, which close! closes too), whatever address, port or
   :web-api? config has. No lookup, no web API, no monitor.

   Nothing reads the receiver: the kernel drops what doesn't fit its
   buffer, as for a board that is behind, and a bound socket is enough to
   keep an ICMP refusal off the sending one. A thread to drain it would
   take CPU from the JIT at launch."
  [config ctx]
  (cancelled! ctx)
  (let [loopback (InetAddress/getLoopbackAddress)
        receiver (DatagramSocket. 0 loopback)]
    (try
      (let [config (check-config (assoc config
                                        :host (.getHostAddress loopback)
                                        :port (.getLocalPort receiver)))]
        (assoc (start-session config loopback (wire/pps100 (:scan-rate ctx) nil) {})
               :receiver receiver))
      (catch Throwable t
        (.close receiver)
        (throw t)))))

(defn- run-points
  "How many points the run for a frame of n points takes: the frame, or
   more when the board needs more to start (S-5), or budget for an empty
   frame (S-6)."
  ^long [session ^long n budget]
  (let [floor-left (- (pacing/start-floor (:rate session)) (pacing/run (:pacer session)))]
    (max n floor-left (if (and (zero? n) budget) (long budget) 0))))

(defn- send-run!
  "Send the host frame once, then points - n dark records at its last
   position, or at centre for an empty frame. Returns the datagrams."
  [session frame n points now]
  (if (zero? (long points))
    0
    (let [n (long n)
          blanks (- (long points) n)
          lit [frame 0 n]
          dark (when (pos? blanks)
                 (wire/dark-segment (:layout session) blanks
                                    (if (pos? n) (api/x frame (dec n)) 0.0)
                                    (if (pos? n) (api/y frame (dec n)) 0.0)))
          segments (cond (and (pos? n) dark) [lit dark]
                         (pos? n) [lit]
                         :else [dark])
          datagrams (long (wire/send-segments! (:send! session) (:buf session) (:layout session)
                                               segments (:points-per-packet session)))]
      (pacing/sent! (:pacer session) points now)
      datagrams)))

(defn- check-open!
  "Throw when the session can't send: closed, or the board restarted."
  [session]
  (when @(:closed? session)
    (throw (ex-info "The ILW session is closed" {:reopen? true})))
  (when-let [reason (:reopen-reason @(:board session))]
    (throw (ex-info reason {:reopen? true}))))

(defn send-frame!
  "The driver's :send-frame!: frame once, as the host sized it (S-5), or
   blanks for [] (S-6)."
  [session frame ctx]
  (let [^ReentrantLock lock (:lock session)]
    (.lock lock)
    (try
      (check-open! session)
      (let [now (now-ns)
            gap-ms (quot (- now (long (:last-send-ns @(:state session)))) 1000000)
            reconfig? (>= gap-ms OWN_GAP_MS)]
        (when (>= gap-ms BOARD_BLANK_MS)
          (pacing/forget! (:pacer session)))
        (when reconfig?
          (send-config! session)
          (swap! (:state session) assoc :lit? false))
        (let [n (api/point-count frame)
              clear? (and (:lit? @(:state session)) (zero? n))]
          (when clear?
            (send-twice! session (:clear-bytes session))
            (pacing/forget! (:pacer session))
            (swap! (:state session) assoc :lit? false))
          (let [points (run-points session n (:point-budget ctx))
                datagrams (long (send-run! session frame n points now))
                extra (+ (if reconfig? 2 0) (if clear? 2 0))]
            (swap! (:state session) (fn [^SendState st]
                                      (->SendState (pos? n) now (+ (.-points-sent st) points))))
            (when (pos? n)
              {:transfers (max 1 (+ datagrams extra))
               :duration-us (api/scan-duration-us (max 1 points) (:rate session))}))))
      (finally
        (.unlock lock)))))

(defn buffer-state
  "The driver's :buffer-state: the pacer's estimate (S-11), from atoms
   only, no lock."
  [session now-ns]
  (check-open! session)
  (pacing/buffer-state (:pacer session) now-ns))

(defn session-info
  "The driver's :session-info: the rate the board was opened at, after its
   limit (D.2), and the longest frame it takes (MAX_FRAME_POINTS), so the
   host cuts a longer one."
  [session]
  {:scan-rate (:rate session) :max-points-per-frame MAX_FRAME_POINTS})

(defn close!
  "The driver's :close!: two STOPs, then the socket closes (S-8). With a send
   stuck on the streaming thread, the socket closes first, which ends it,
   and the STOPs go out from a short-lived socket. A dry session's receiver
   closes last, so the STOPs have somewhere to go. A second call does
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
      (try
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
              (send-stops! s))))
        (finally
          (when-let [^DatagramSocket receiver (:receiver session)]
            (.close receiver))))))
  nil)

(defn status
  "The driver's :status: from the session's atoms only (host C-9)."
  [session]
  (let [{:keys [points-sent]} @(:state session)
        board @(:board session)
        {:keys [queued-points measured?]} (pacing/buffer-state (:pacer session) (now-ns))
        info (cond-> {:scan-rate (:rate session)
                      :queued-pts queued-points
                      :measured? measured?
                      :sent-pts points-sent}
               (:product board) (assoc :board (:product board))
               (:esp-fw board) (assoc :firmware (str (:esp-fw board) "/" (:rp-fw board)))
               (:accepted-pts board) (assoc :accepted-pts (:accepted-pts board))
               (:web-api board) (assoc :web-api (:web-api board)))
        problem (or (:error board) (:warning board))]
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
           :transport :network
           :fields fields
           :capabilities {:scan-rate {:min 1000 :max (* 100 wire/MAX_PPS100) :default 30000}
                          :max-points-per-frame nil}
           :open open
           :open-dry (fn [config ctx] (open-dry config ctx))
           :send-frame! (fn [session frame ctx] (send-frame! session frame ctx))
           :buffer-state (fn [session now-ns] (buffer-state session now-ns))
           :session-info (fn [session] (session-info session))
           :close! (fn [session] (close! session))
           :status (fn [session] (status session))
           :describe (fn [config] (describe config))}
    discover (assoc :discover discover)))

(def driver
  (make-driver {:open (fn [config ctx] (open config ctx))
                :discover (fn [opts] (discovery/discover opts))}))

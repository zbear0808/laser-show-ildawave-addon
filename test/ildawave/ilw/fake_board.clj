(ns ildawave.ilw.fake-board
  "A loopback stand-in for an ILDAWaveX16 board's ILW server, following its
   firmware (ILDAWaveX16V2 c545ef3, firmware/ESP32S3/main/ilw_protocol.c;
   docs/ilw-contract.md Part A). An outside fact:
   when the driver and this disagree, check the firmware and change the
   driver, not this.

   What it models: the datagram checks (magic, lengths, version, format,
   count), the configured and enabled flags, CONFIG's and CONTROL's
   effects, the 16,384-point ring (and an output stage behind it), output
   starting after prefill blocks of 256, draining at the configured rate in
   real time, and the 100 ms and 500 ms timeouts, checked every 10 ms as
   the firmware's receive timeout does. Every accepted point is decoded to
   the board's 8 channels (decode_point) and kept.

   With :web? it also serves the board's web API on another loopback port
   (web-port), shaped as web_server.c writes it, from (:web board), an atom
   tests edit: {:ilw-enabled? :ilw-port :rate-limit :ilda-running?
   :test-running? :hang-ms :down? :omit-rate-limit?}. Its stream_ilw_samples
   is the fake's own count of accepted points.

   (start! opts) → board; (port board); @(:state board); (stop! board)."
  (:require [ildawave.ilw.pacing :as pacing])
  (:import [com.sun.net.httpserver HttpExchange HttpHandler HttpServer]
           [java.net DatagramPacket DatagramSocket InetAddress InetSocketAddress SocketTimeoutException]
           [java.nio ByteBuffer ByteOrder]))

(set! *warn-on-reflection* true)

(def ^:const RING 16384)
(def ^:const OUTPUT_STAGE
  "The output processor's buffer at ILW's high-water mark (ILW_RP_BUFFER_HIGH_WATER_SAMPLES)."
  15360)

(def point-size {1 4 2 10 3 12 4 16 5 7 6 8 7 10})

(def default-channels [0 0 32767 32767 32767 32767 -32768 -32768])

(defn- initial-state []
  {:configured? false :enabled? false :format 7 :pps 0 :defaults default-channels
   :queued 0.0 :received 0 :started? false :prefill 4 :at-ns nil
   :last-points-ns nil :timeout-blanked? false
   :configs 0 :points-packets 0 :accepted 0 :dropped-full 0 :ignored 0 :underruns 0
   :controls [] :log [] :samples [] :stops 0 :starts 0
   :drop-every nil :clock-ppm 0 :points-seen 0 :lost 0})

(defn- drain
  "Play the queue at the configured rate, off by the crystal's clock-ppm,
   up to now-ns."
  [{:keys [started? queued pps at-ns clock-ppm] :as st} now-ns]
  (let [st (assoc st :at-ns now-ns)]
    (if (and started? at-ns)
      (let [played (* (double pps) (+ 1.0 (/ (double clock-ppm) 1e6)) (/ (- (long now-ns) (long at-ns)) 1e9))
            left (- (double queued) played)]
        (if (neg? left)
          (-> st (assoc :queued 0.0) (update :underruns inc))
          (assoc st :queued left)))
      st)))

(defn- force-stop
  "rp_manager_output_force_stop + mark_stream_inactive: dark, queue emptied."
  [st]
  (-> st (assoc :started? false :queued 0.0 :received 0) (update :stops inc)))

(defn- u16 ^long [^ByteBuffer b ^long i] (bit-and (long (.getShort b (int i))) 0xFFFF))
(defn- u8 ^long [^ByteBuffer b ^long i] (bit-and (long (.get b (int i))) 0xFF))

(defn- decode
  "decode_point: one point at offset i, in format, over the defaults."
  [^ByteBuffer b ^long i fmt defaults]
  (let [x (long (.getShort b (int i)))
        y (long (.getShort b (int (+ i 2))))
        s16 (fn [^long k] (- (u16 b (+ i k)) 32768))
        s8 (fn [^long k] (let [v (u8 b (+ i k))] (- (bit-or (bit-shift-left v 8) v) 32768)))
        chans (case (long fmt)
                1 []
                2 (mapv s16 [4 6 8])
                3 (mapv s16 [4 6 8 10])
                4 (mapv s16 [4 6 8 10 12 14])
                5 (mapv s8 [4 5 6])
                6 (mapv s8 [4 5 6 7])
                7 (mapv s8 [4 5 6 7 8 9]))]
    (into [x y] (map-indexed (fn [k d] (get chans k d)) (drop 2 defaults)))))

(defn- handle-config [st ^ByteBuffer b n now]
  (let [ok-length? (= n 7)
        fmt (when ok-length? (u8 b 3))
        flags (when ok-length? (u8 b 4))
        pps100 (when ok-length? (u16 b 5))]
    (if (or (not ok-length?) (not= 1 (u8 b 2)) (nil? (point-size fmt)) (zero? (long pps100)))
      (update st :ignored inc)
      (let [pps (min (* 100 pps100) 200000 (:rate-limit st Long/MAX_VALUE))
            st (cond-> st (pos? (bit-and flags 4)) (assoc :defaults default-channels))
            st (-> st
                   (assoc :format fmt :configured? true :timeout-blanked? false :last-points-ns now
                          :pps pps :prefill (pacing/prefill-blocks pps)
                          :queued (if (:started? st) (:queued st) 0.0) :received 0)
                   (update :configs inc))
            st (cond-> st (pos? (bit-and flags 2)) force-stop)
            enabled? (pos? (bit-and flags 1))]
        (cond-> (assoc st :enabled? enabled?)
          (not enabled?) force-stop)))))

(defn- handle-points [st ^ByteBuffer b n now]
  (let [cnt (if (>= n 3) (u8 b 2) 0)
        size (long (point-size (:format st)))]
    (cond
      (or (not (:configured? st)) (< n 3) (zero? cnt) (not= n (+ 3 (* cnt size))) (not (:enabled? st)))
      (update st :ignored inc)

      (> (+ (:queued st) cnt) (if (:started? st) (+ RING OUTPUT_STAGE) RING))
      (update st :dropped-full inc)

      :else
      (let [pts (mapv #(decode b (+ 3 (* (long %) size)) (:format st) (:defaults st)) (range cnt))
            received (+ (long (:received st)) cnt)
            start? (and (not (:started? st)) (>= (quot received pacing/BLOCK) (long (:prefill st))))]
        (cond-> (-> st
                    (update :queued + cnt)
                    (assoc :received received :last-points-ns now :timeout-blanked? false)
                    (update :accepted + cnt)
                    (update :points-packets inc)
                    (update :samples into pts))
          start? (-> (assoc :started? true :at-ns now) (update :starts inc)))))))

(defn- handle-control [st ^ByteBuffer b n]
  (if (not= n 3)
    (update st :ignored inc)
    (let [c (u8 b 2)
          st (update st :controls conj c)]
      (case c
        (0 2 4) (-> st force-stop (assoc :enabled? false))
        1 (cond-> st (:configured? st) (assoc :enabled? true :timeout-blanked? false))
        3 (force-stop st)
        st))))

(defn- safety-check
  "safety_check: the 100 ms and 500 ms timeouts."
  [{:keys [configured? enabled? last-points-ns timeout-blanked?] :as st} now]
  (if (and configured? enabled? last-points-ns)
    (let [age-ms (/ (- (long now) (long last-points-ns)) 1e6)]
      (cond
        (> age-ms 500) (-> st force-stop (assoc :enabled? false) (update :log conj :disabled))
        (and (> age-ms 100) (not timeout-blanked?)) (-> st force-stop (assoc :timeout-blanked? true)
                                                        (update :log conj :blanked))
        :else st))
    st))

(defn- points-datagram? [^ByteBuffer b n]
  (and (>= (long n) 2) (= 0x49 (u8 b 0)) (= 2 (u8 b 1))))

(defn- receive [st ^ByteBuffer b n now]
  (let [st (-> st (drain now) (safety-check now))]
    (if (or (< (long n) 2) (not= 0x49 (u8 b 0)))
      (update st :ignored inc)
      (let [type (u8 b 1)
            st (update st :log conj (case type
                                      1 :config
                                      2 :points
                                      3 ({0 :stop 1 :output-on 2 :output-off 3 :clear-buffer 4 :park}
                                         (when (>= (long n) 3) (u8 b 2)) :control)
                                      :unknown))]
        (case type
          1 (handle-config st b n now)
          2 (handle-points st b n now)
          3 (handle-control st b n)
          (update st :ignored inc))))))

(defn- handle!
  "One datagram in; with :drop-every, every drop-every-th POINTS datagram
   is lost on the way, as UDP loss, before the board sees it."
  [state ^bytes data n]
  (let [now (System/nanoTime)
        b (doto (ByteBuffer/wrap data 0 n) (.order ByteOrder/LITTLE_ENDIAN))]
    (swap! state
           (fn [{:keys [drop-every] :as st}]
             (if (points-datagram? b n)
               (let [st (update st :points-seen inc)]
                 (if (and drop-every (zero? (mod (long (:points-seen st)) (long drop-every))))
                   (update st :lost inc)
                   (receive st b n now)))
               (receive st b n now))))))

(defn- json-str [v]
  (str "\"" (-> (str v) (.replace "\\" "\\\\") (.replace "\"" "\\\"")) "\""))

(defn- protocols-json
  "/api/protocols/config as web_server.c's protocol_config_get_handler writes it."
  [{:keys [ilw-enabled? ilw-port]}]
  (str "{\"sd_ilda_enabled\":true,\"sd_ilda_locked\":true,\"sd_ilda_transport\":\"Local SD\","
       "\"sd_ilda_ports\":\"None\",\"idn_enabled\":true,\"idn_transport\":\"UDP\",\"idn_udp_port\":7255,"
       "\"etherdream_enabled\":true,\"etherdream_transport\":\"TCP + UDP\",\"etherdream_tcp_port\":7765,"
       "\"etherdream_udp_port\":7654,\"ilw_enabled\":true,\"ilw_transport\":\"UDP\",\"ilw_udp_port\":" ilw-port ","
       "\"reboot_required\":" (if ilw-enabled? "false" "true") ","
       "\"active\":{\"sd_ilda_enabled\":true,\"idn_enabled\":true,\"etherdream_enabled\":true,"
       "\"ilw_enabled\":" (if ilw-enabled? "true" "false") "}}"))

(defn- status-json
  "/api/rp/status as web_server.c's rp_status_get_handler writes it (the
   keys the driver reads, among others of the same kinds)."
  [{:keys [rate-limit ilda-running? test-running? omit-rate-limit?]} accepted]
  (str "{\"product\":\"ILDAWaveX16 V2\",\"esp_fw\":\"0.2.0\",\"rp_fw\":\"0.2.0\","
       "\"initialized\":true,\"remote_running\":false,\"remote_sample_rate\":30000,"
       "\"remote_buffer_fill_samples\":0,\"remote_buffer_size_samples\":16384,"
       (when-not omit-rate-limit? (str "\"rate_limit\":" (or rate-limit 30000) ","))
       "\"remote_underruns\":0,\"stream_idn_samples\":0,\"stream_ilw_samples\":" accepted ","
       "\"stream_ilw_dropped\":0,\"test_stream_running\":" (boolean test-running?) ","
       "\"ilda_running\":" (boolean ilda-running?) ",\"ilda_file\":" (json-str "shows/a \"b\".ild") ","
       "\"ilda_folder\":false}"))

(defn- start-http! [state web]
  (let [server (HttpServer/create (InetSocketAddress. (InetAddress/getLoopbackAddress) 0) 0)
        handler (fn [body-fn]
                  (reify HttpHandler
                    (handle [_ ex]
                      (let [^HttpExchange ex ex
                            {:keys [hang-ms down?]} @web]
                        (swap! web update :requests (fnil inc 0))
                        (when (pos? (long (or hang-ms 0))) (Thread/sleep (long hang-ms)))
                        (try
                          (if down?
                            (.sendResponseHeaders ex 500 -1)
                            (let [b (.getBytes ^String (body-fn) "UTF-8")]
                              (.add (.getResponseHeaders ex) "Content-Type" "application/json")
                              (.sendResponseHeaders ex 200 (alength b))
                              (with-open [o (.getResponseBody ex)] (.write o b))))
                          (catch java.io.IOException _ nil)
                          (finally (.close ex)))))))]
    (.createContext server "/api/protocols/config" (handler #(protocols-json @web)))
    (.createContext server "/api/rp/status" (handler #(status-json @web (:accepted @state))))
    (.setExecutor server (java.util.concurrent.Executors/newCachedThreadPool))
    (.start server)
    server))

(defn start!
  "Start a fake board on 127.0.0.1 and an ephemeral UDP port.
   opts: :rate-limit, the board's scanner limit (pts/s); :web?, serve the
   web API too (web-port); :drop-every n, lose every nth POINTS datagram
   (UDP loss); :clock-ppm, the board's crystal that much fast (or slow,
   negative)."
  ([] (start! {}))
  ([{:keys [rate-limit web? drop-every clock-ppm]}]
   (let [socket (DatagramSocket. 0 (InetAddress/getLoopbackAddress))
         state (atom (cond-> (initial-state)
                       rate-limit (assoc :rate-limit rate-limit)
                       drop-every (assoc :drop-every drop-every)
                       clock-ppm (assoc :clock-ppm clock-ppm)))
         web (atom {:ilw-enabled? true :ilw-port (.getLocalPort socket) :rate-limit rate-limit})
         http (when web? (start-http! state web))
         running (atom true)
         buf (byte-array 4096)
         thread (Thread.
                 (fn []
                   (.setSoTimeout socket 10)
                   (while @running
                     (let [p (DatagramPacket. buf (alength buf))]
                       (try
                         (.receive socket p)
                         (handle! state (java.util.Arrays/copyOf buf (.getLength p)) (.getLength p))
                         (catch SocketTimeoutException _
                           (let [now (System/nanoTime)]
                             (swap! state #(-> % (drain now) (safety-check now)))))
                         (catch Exception e
                           (when @running
                             (swap! state update :errors (fnil conj []) (str e))))))))
                 "fake-ilw-board")]
     (.setDaemon thread true)
     (.start thread)
     {:socket socket :state state :running running :thread thread :web web :http http})))

(defn web-port ^long [board] (.getPort (.getAddress ^HttpServer (:http board))))

(defn port ^long [board] (.getLocalPort ^DatagramSocket (:socket board)))

(defn snapshot
  "The board's state now, drained to now."
  [board]
  (let [now (System/nanoTime)]
    (swap! (:state board) #(-> % (drain now) (safety-check now)))))

(defn queued
  "The points in the board's ring now, the truth the driver estimates."
  ^long [board]
  (long (:queued (snapshot board))))

(defn reset-board!
  "Power-cycle: everything forgotten, as after a reboot."
  [board]
  (swap! (:state board) (fn [st] (merge (initial-state) (select-keys st [:rate-limit :drop-every :clock-ppm])))))

(defn stop! [board]
  (reset! (:running board) false)
  (when-let [^HttpServer http (:http board)] (.stop http 0))
  (.close ^DatagramSocket (:socket board))
  (.join ^Thread (:thread board) 1000))

(defn send!
  "Send raw bytes to the board (for its own tests)."
  [board ^bytes data]
  (with-open [s (DatagramSocket.)]
    (.send s (DatagramPacket. data (alength data) (InetAddress/getLoopbackAddress) (int (port board))))))

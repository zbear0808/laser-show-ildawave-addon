(ns ildawave.ilw.discovery
  "Scan for ILDAWaveX16 boards. ILW has no discovery of its own,
   but the board answers IDN-Hello's scan request, naming itself
   \"ILDAWaveX16\" with its MAC as the unit id (ILDAWaveX16V2
   firmware/ESP32S3/main/idn_protocol.c handle_scan_req), whenever its IDN
   server is on. So the scan sends that request itself (an add-on may not
   use the app's IDN code), keeps the replies named ILDAWave…, asks each
   board's web API whether ILW runs and on which port, and lists one ILW
   output per board, keyed by its MAC."
  (:require [clojure.string :as str]
            [ildawave.ilw.board-api :as board-api]
            [ildawave.ilw.wire :as wire]
            [laser-show.output.api :as api])
  (:import [java.io IOException]
           [java.net DatagramPacket DatagramSocket InetAddress SocketTimeoutException]
           [java.nio.charset StandardCharsets]
           [java.util.concurrent TimeUnit TimeoutException]))

(set! *warn-on-reflection* true)
(set! *unchecked-math* :warn-on-boxed)

(def ^:private logger "ildawave.ilw.discovery")

(def ^:const IDN_HELLO_PORT 7255)
(def ^:const CMD_SCAN_REQUEST 0x10)
(def ^:const CMD_SCAN_RESPONSE 0x11)
(def ^:const SCAN_RESPONSE_BYTES
  "The 4-byte header and the 40-byte idn_scan_resp_t."
  44)
(def ^:const HOST_NAME_OFFSET
  "idn_scan_resp_t's 20-byte host name, to the reply's end."
  24)

(def ^:const LISTEN_MS
  "How long to collect replies: a board on the LAN answers in milliseconds."
  1000)

(defn scan-request
  "IDN-Hello's scan request: command 0x10, flags 0, a big-endian sequence."
  ^bytes [sequence]
  (byte-array (map unchecked-byte [CMD_SCAN_REQUEST 0
                                   (bit-and (bit-shift-right (long sequence) 8) 0xFF)
                                   (bit-and (long sequence) 0xFF)])))

(defn parse-scan-reply
  "{:mac \"24:6F:28:AA:BB:CC\" :host-name \"ILDAWaveX16\"} from a scan
   reply's first n bytes, or nil for anything else. The unit id is the
   firmware's: length 7, category 1 (EUI-48), then the MAC."
  [^bytes data n]
  (let [n (long n)]
    (when (and (>= n SCAN_RESPONSE_BYTES) (= CMD_SCAN_RESPONSE (bit-and (aget data 0) 0xFF)))
      (let [unit-len (bit-and (aget data 8) 0xFF)
            category (bit-and (aget data 9) 0xFF)
            name-end (or (first (filter #(zero? (aget data (int %))) (range HOST_NAME_OFFSET SCAN_RESPONSE_BYTES)))
                         SCAN_RESPONSE_BYTES)
            host-name (String. data HOST_NAME_OFFSET (int (- (long name-end) HOST_NAME_OFFSET)) StandardCharsets/US_ASCII)]
        (when (and (= 7 unit-len) (= 1 category))
          {:mac (str/join ":" (map #(format "%02X" (bit-and (long (aget data (int %))) 0xFF)) (range 10 16)))
           :host-name host-name})))))

(defn ildawave?
  "Whether a reply comes from an ILDAWave board."
  [{:keys [host-name]}]
  (str/starts-with? (str/lower-case (str host-name)) "ildawave"))

(defn- targets
  "Where to send the request: every interface's broadcast, the scan's own."
  [{:keys [broadcast-address broadcast-addresses]}]
  (distinct (remove str/blank? (concat broadcast-addresses [broadcast-address]))))

(defn- collect!
  "Send the request to every target, then gather replies until deadline-ns:
   {mac {:mac :host-name :address}}, the first reply per MAC."
  [targets port ^long deadline-ns]
  (with-open [socket (DatagramSocket.)]
    (.setBroadcast socket true)
    (let [request (scan-request 1)]
      (doseq [t targets]
        (try
          (.send socket (DatagramPacket. request (alength request) (InetAddress/getByName t) (int port)))
          (catch IOException e
            (api/log :debug logger (str "No scan request to " t ": " (.getMessage e)))))))
    (let [buf (byte-array 1500)]
      (loop [found {}]
        (let [left-ms (quot (- deadline-ns (System/nanoTime)) 1000000)]
          (if (<= left-ms 0)
            found
            (let [p (DatagramPacket. buf (alength buf))]
              (.setSoTimeout socket (int (max 1 left-ms)))
              (if-let [reply (try
                               (.receive socket p)
                               (parse-scan-reply buf (.getLength p))
                               (catch SocketTimeoutException _ nil))]
                (recur (if (or (contains? found (:mac reply)) (not (ildawave? reply)))
                         found
                         (assoc found (:mac reply)
                                (assoc reply :address (.getHostAddress (.getAddress p))))))
                (recur found)))))))))

(defn- ilw-of
  "What the board's web API says of its ILW (board-api/protocols), or nil
   when it doesn't answer (its ILW may still work)."
  [address web-port]
  (board-api/or-no-answer #(board-api/protocols address web-port)))

(defn- device
  "The board's card. Its port is the one its web API names, else ILW's
   default."
  [{:keys [mac host-name address]} ilw]
  {:device-key mac
   :name (str host-name " " (str/replace (subs mac 9) ":" ""))
   :outputs [{:output-id 0
              :name "ILW"
              :driver-config {:host address
                              :port (or (:ilw-port ilw) wire/DEFAULT_PORT)}}]})

(def ^:private ports
  "Where a board answers: tests give opts ports of their fakes."
  {:idn-port IDN_HELLO_PORT :web-port board-api/WEB_PORT})

(defn discover
  "The driver's :discover. opts as the host gives them, with :timeout-ms;
   :idn-port and :web-port are for tests."
  [opts]
  (let [{:keys [timeout-ms idn-port web-port] :as opts} (merge ports opts)
        start (System/nanoTime)
        listen-ms (max 100 (min LISTEN_MS (- (long timeout-ms) (* 2 board-api/TIMEOUT_MS))))
        boards (vals (collect! (targets opts) idn-port (+ start (* listen-ms 1000000))))
        checks (mapv (fn [b] [b (future (ilw-of (:address b) web-port))]) boards)]
    (vec (keep (fn [[b check]]
                 (let [ilw (try (.get ^java.util.concurrent.Future check
                                      (+ board-api/TIMEOUT_MS 100) TimeUnit/MILLISECONDS)
                                (catch TimeoutException _ (future-cancel check) nil))]
                   (if (false? (:ilw-active? ilw))
                     (do (api/log :info logger (str (:host-name b) " at " (:address b) " has ILW off"))
                         nil)
                     (device b ilw))))
               checks))))

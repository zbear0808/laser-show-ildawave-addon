(ns ildawave.ilw.wire
  "ILW v1's bytes, as the board's firmware reads them (ILDAWaveX16V2
   firmware/ESP32S3/main/ilw_protocol.c; docs/ilw-contract.md Part A).
   Pure: no sockets.

   - config-packet, control-packet: the 7- and 3-byte datagrams;
   - layout: the point record for a format (S-3), for the API's encoder;
   - pps100: the rate on the wire (S-2);
   - send-segments!, send-points!: a run of points as POINTS datagrams of
     at most points-per-packet points each (S-4)."
  (:require [laser-show.output.api :as api])
  (:import [java.nio ByteBuffer ByteOrder]))

(set! *warn-on-reflection* true)
(set! *unchecked-math* :warn-on-boxed)

(def ^:const MAGIC 0x49)
(def ^:const VERSION 1)
(def ^:const TYPE_CONFIG 1)
(def ^:const TYPE_POINTS 2)
(def ^:const TYPE_CONTROL 3)

(def ^:const FLAG_OUTPUT_ENABLE 0x01)
(def ^:const FLAG_CLEAR_BUFFER 0x02)
(def ^:const FLAG_APPLY_DEFAULTS 0x04)

(def ^:const DEFAULT_PORT 45457)
(def ^:const HEADER_BYTES 3)

(def ^:const MIN_POINTS_PER_PACKET 16)
(def ^:const MAX_POINTS_PER_PACKET
  "3 + 120 × 12 = 1,443 bytes, under a 1,500-byte MTU's 1,472 of UDP payload."
  120)

(def ^:const MAX_PPS100
  "The firmware's ILW_MAX_PPS, 200,000, in hundreds."
  2000)

(def commands
  {:stop 0 :output-on 1 :output-off 2 :clear-buffer 3 :park 4})

(def formats
  "The two formats the add-on sends. Intensity is the brightest
   colour, which the API's encoder writes as 0 on a dark point (E-3)."
  {:xyrgbi16 {:id 3 :colour :u16}
   :xyrgbi8 {:id 6 :colour :u8}})

(def ^:private compiled
  (into {}
        (for [[k {:keys [colour]}] formats]
          [k (api/compile-layout {:byte-order :little
                                  :fields [[:x :s16] [:y :s16]
                                           [:r colour] [:g colour] [:b colour] [:i colour]]})])))

(defn- known [m format]
  (or (m format)
      (throw (ex-info (str "Unknown ILW point format " (pr-str format)) {:format format}))))

(defn layout
  "The compiled point layout for format (:xyrgbi16 or :xyrgbi8)."
  [format]
  (known compiled format))

(defn point-bytes
  "Bytes a point takes in format."
  ^long [format]
  (api/bytes-per-point (layout format)))

(defn config-packet
  "CONFIG: version 1, format, flags (OUTPUT_ENABLE | CLEAR_BUFFER |
   APPLY_DEFAULTS by default), the rate in hundreds, little-endian."
  (^bytes [format pps100]
   (config-packet format pps100 (bit-or FLAG_OUTPUT_ENABLE FLAG_CLEAR_BUFFER FLAG_APPLY_DEFAULTS)))
  (^bytes [format ^long pps100 ^long flags]
   (let [id (long (:id (known formats format)))]
     (when-not (<= 1 pps100 0xFFFF)
       (throw (ex-info (str "ILW rate must be 1–65535 hundreds, not " pps100) {:pps100 pps100})))
     (byte-array (map unchecked-byte
                      [MAGIC TYPE_CONFIG VERSION id flags
                       (bit-and pps100 0xFF) (bit-shift-right pps100 8)])))))

(defn control-packet
  "CONTROL: one of commands' keys."
  ^bytes [command]
  (let [c (or (commands command)
              (throw (ex-info (str "Unknown ILW command " (pr-str command)) {:command command})))]
    (byte-array (map unchecked-byte [MAGIC TYPE_CONTROL c]))))

(defn pps100
  "The rate on the wire (S-2): rate rounded to hundreds, lowered to the
   board's limit (rounded down to hundreds) when rate-limit is a number,
   kept in 1 to MAX_PPS100."
  ^long [rate rate-limit]
  (let [wanted (Math/round (/ (double rate) 100.0))
        cap (if (number? rate-limit) (quot (long rate-limit) 100) MAX_PPS100)]
    (-> (min wanted cap MAX_PPS100) (max 1))))

(defn datagram-buffer
  "A buffer for one POINTS datagram of up to points-per-packet points."
  ^ByteBuffer [format points-per-packet]
  (ByteBuffer/allocate (+ HEADER_BYTES (* (long points-per-packet) (point-bytes format)))))

(defn dark-segment
  "A run of n copies of one wire record with zero RGB and intensity.
   A driver-generated blank is not a host frame."
  [point-layout n x y]
  (let [b (doto (ByteBuffer/allocate (int (api/bytes-per-point point-layout)))
            (.order ByteOrder/LITTLE_ENDIAN)
            (.putShort (unchecked-short (api/scale-xy x :s16)))
            (.putShort (unchecked-short (api/scale-xy y :s16))))]
    [nil 0 n (.array b)]))

(defn- start-datagram! [^ByteBuffer buf]
  (.clear buf)
  (.put buf (unchecked-byte MAGIC))
  (.put buf (unchecked-byte TYPE_POINTS))
  (.put buf (unchecked-byte 0)))

(defn- finish-datagram! [send! ^ByteBuffer buf ^long m]
  (.put buf 2 (unchecked-byte m))
  (.flip buf)
  (send! buf))

(defn- segment-start
  "Where segment si starts, or 0 past the last."
  ^long [segments ^long si]
  (if (< si (count segments)) (long (nth (nth segments si) 1)) 0))

(defn send-segments!
  "Send a run of points as POINTS datagrams of at most points-per-packet
   points. segments is a vector of [opaque-frame start end] or
   dark-segments. Ranges [start,end) are sent in order and packed across
   segment boundaries, so only the last datagram can be short. Each
   datagram is encoded into buf, then (send! buf) is called with buf's
   position 0 and its limit the datagram's length, then the next. Returns
   the number of datagrams."
  [send! ^ByteBuffer buf point-layout segments points-per-packet]
  ;; An index and a cursor into segments, not a seq rebuilt for each
  ;; datagram: this runs once a frame on the streaming thread.
  (let [ppp (long points-per-packet)
        segment-count (count segments)]
    (loop [si 0
           start (segment-start segments 0)
           in-datagram 0
           datagrams 0]
      (if (< si segment-count)
        (let [segment (nth segments si)
              end (long (nth segment 2))]
          (if (>= start end)
            (let [si (inc si)]
              (recur si (segment-start segments si) in-datagram datagrams))
            (let [_ (when (zero? in-datagram) (start-datagram! buf))
                  k (min (- end start) (- ppp in-datagram))
                  in-datagram (+ in-datagram k)
                  dark-record (nth segment 3 nil)]
              (if dark-record
                (dotimes [_ k] (.put buf ^bytes dark-record))
                (api/encode-points! point-layout buf (nth segment 0) start (+ start k)))
              (if (= in-datagram ppp)
                (do (finish-datagram! send! buf in-datagram)
                    (recur si (+ start k) 0 (inc datagrams)))
                (recur si (+ start k) in-datagram datagrams)))))
        (if (pos? in-datagram)
          (do (finish-datagram! send! buf in-datagram) (inc datagrams))
          datagrams)))))

(defn send-points!
  "Send frame's first n points copies times over (send-segments!)."
  [send! buf point-layout frame n copies points-per-packet]
  (send-segments! send! buf point-layout (vec (repeat copies [frame 0 n])) points-per-packet))

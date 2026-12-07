(ns ildawave.ilw.wire
  "ILW v1's bytes, as the board's firmware reads them (ILDAWaveX16V2
   firmware/ESP32S3/main/ilw_protocol.c; the host's
   plans/2026-12-06-ildawave-addon/01 Part A). Pure: no sockets.

   - config-packet, control-packet: the 7- and 3-byte datagrams;
   - layout: the point record for a format (S-3), for the API's encoder;
   - pps100: the rate on the wire (S-2);
   - send-points!: a run of points, whole copies of a frame, as POINTS
     datagrams of at most points-per-packet points each (S-4)."
  (:require [laser-show.output.api :as api])
  (:import [java.nio ByteBuffer]))

(set! *warn-on-reflection* true)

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
  "The two formats the add-on sends (IW-2). Intensity is the brightest
   colour, which the API's encoder writes as 0 on a dark point (E-3)."
  {:xyrgbi16 {:id 3 :colour :u16}
   :xyrgbi8 {:id 6 :colour :u8}})

(def ^:private compiled
  (into {}
        (for [[k {:keys [colour]}] formats]
          [k (api/compile-layout {:byte-order :little
                                  :fields [[:x :s16] [:y :s16]
                                           [:r colour] [:g colour] [:b colour] [:i colour]]})])))

(defn layout
  "The compiled point layout for format (:xyrgbi16 or :xyrgbi8)."
  [format]
  (or (compiled format)
      (throw (ex-info (str "Unknown ILW point format " (pr-str format)) {:format format}))))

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
   (let [id (long (:id (formats format)))]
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

(defn send-points!
  "Send copies × n points, frame's first n points repeated copies times, as
   POINTS datagrams of at most points-per-packet points: each one is
   encoded into buf, then (send! buf) is called with buf's position 0 and
   its limit the datagram's length, then the next. Points flow across copy
   boundaries, so only the last datagram can be short. Returns the number
   of datagrams."
  [send! ^ByteBuffer buf compiled frame n copies points-per-packet]
  (let [n (long n)
        points-per-packet (long points-per-packet)
        total (* n (long copies))]
    (loop [sent 0, i 0, datagrams 0]
      (if (>= sent total)
        datagrams
        (let [m (min points-per-packet (- total sent))]
          (.clear buf)
          (.put buf (unchecked-byte MAGIC))
          (.put buf (unchecked-byte TYPE_POINTS))
          (.put buf (unchecked-byte m))
          (let [i (loop [left m, i i]
                    (if (zero? left)
                      i
                      (let [k (min left (- n i))]
                        (api/encode-points! compiled buf frame i (+ i k))
                        (recur (- left k) (let [j (+ i k)] (if (= j n) 0 j))))))]
            (.flip buf)
            (send! buf)
            (recur (+ sent m) (long i) (inc datagrams))))))))

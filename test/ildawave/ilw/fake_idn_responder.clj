(ns ildawave.ilw.fake-idn-responder
  "Answers IDN-Hello scan requests on a loopback port with canned replies,
   shaped as the board's handle_scan_req sends them (idn_protocol.c):
   the 4-byte header, then struct size 40, version 1, status 1, pad, the
   unit id (7, 1, the MAC, zeros) and a 20-byte host name."
  (:import [java.net DatagramPacket DatagramSocket InetAddress SocketException]))

(set! *warn-on-reflection* true)

(defn reply
  "A scan reply for host-name and mac (six bytes), to the request's sequence."
  ^bytes [host-name mac seq-hi seq-lo]
  (let [b (byte-array 44)
        name-bytes (.getBytes ^String host-name "US-ASCII")]
    (aset-byte b 0 (unchecked-byte 0x11))
    (aset-byte b 2 (unchecked-byte seq-hi))
    (aset-byte b 3 (unchecked-byte seq-lo))
    (aset-byte b 4 (unchecked-byte 40))
    (aset-byte b 5 (unchecked-byte 1))
    (aset-byte b 6 (unchecked-byte 1))
    (aset-byte b 8 (unchecked-byte 7))
    (aset-byte b 9 (unchecked-byte 1))
    (doseq [[i m] (map-indexed vector mac)] (aset-byte b (+ 10 i) (unchecked-byte m)))
    (System/arraycopy name-bytes 0 b 24 (min 19 (alength name-bytes)))
    b))

(defn start!
  "Answer every scan request with one reply per unit, [host-name mac]."
  [units]
  (let [socket (DatagramSocket. 0 (InetAddress/getLoopbackAddress))
        requests (atom 0)
        thread (Thread.
                (fn []
                  (let [buf (byte-array 64)]
                    (try
                      (while true
                        (let [p (DatagramPacket. buf (alength buf))]
                          (.receive socket p)
                          (when (= 0x10 (bit-and (aget buf 0) 0xFF))
                            (swap! requests inc)
                            (doseq [[host-name mac] units]
                              (let [r (reply host-name mac (aget buf 2) (aget buf 3))]
                                (.send socket (DatagramPacket. r (alength r) (.getAddress p) (.getPort p))))))))
                      (catch SocketException _ nil))))
                "fake-idn-responder")]
    (.setDaemon thread true)
    (.start thread)
    {:socket socket :requests requests}))

(defn port ^long [r] (.getLocalPort ^DatagramSocket (:socket r)))

(defn stop! [r] (.close ^DatagramSocket (:socket r)))

(ns ildawave.ilw.discovery-test
  (:require [clojure.test :refer [deftest is testing]]
            [ildawave.ilw.discovery :as discovery]
            [ildawave.ilw.driver :as driver]
            [ildawave.ilw.fake-board :as fake]
            [ildawave.ilw.fake-idn-responder :as responder]
            [ildawave.ilw.test-support :refer [elapsed-ms]]))

(def ^:private mac-1 [0x24 0x6F 0x28 0xAA 0xBB 0xCC])
(def ^:private mac-2 [0x24 0x6F 0x28 0x01 0x02 0x03])

(defn- with-setup* [units web f]
  (let [board (fake/start! {:web? true})
        r (responder/start! units)]
    (try
      (swap! (:web board) merge web)
      (f board r {:timeout-ms 1500 :broadcast-address "127.0.0.1" :broadcast-addresses ["127.0.0.1"]
                  :idn-port (responder/port r) :web-port (fake/web-port board)})
      (finally (responder/stop! r) (fake/stop! board)))))

(deftest scan-request-and-reply-bytes-test
  (is (= [0x10 0 0 1] (map #(bit-and % 0xFF) (discovery/scan-request 1))))
  (is (= {:mac "24:6F:28:AA:BB:CC" :host-name "ILDAWaveX16"}
         (discovery/parse-scan-reply (responder/reply "ILDAWaveX16" mac-1 0 1) 44)))
  (testing "short, another command, or another unit id kind: nothing"
    (is (nil? (discovery/parse-scan-reply (responder/reply "ILDAWaveX16" mac-1 0 1) 43)))
    (is (nil? (discovery/parse-scan-reply (doto (responder/reply "ILDAWaveX16" mac-1 0 1) (aset-byte 0 0x13)) 44)))
    (is (nil? (discovery/parse-scan-reply (doto (responder/reply "ILDAWaveX16" mac-1 0 1) (aset-byte 9 2)) 44)))))

(deftest ildawave-reply-becomes-a-device-test
  (with-setup* [["ILDAWaveX16" mac-1]] {}
    (fn [board r opts]
      (let [t0 (System/nanoTime)
            devices (discovery/discover opts)]
        (is (< (elapsed-ms t0) 1500) "within :timeout-ms")
        (is (= 1 @(:requests r)) "one request per distinct target")
        (is (= [{:device-key "24:6F:28:AA:BB:CC"
                 :name "ILDAWaveX16 AABBCC"
                 :outputs [{:output-id 0 :name "ILW"
                            :driver-config {:host "127.0.0.1" :port (fake/port board)}}]}]
               devices))
        (testing "the driver map's :discover is this"
          (is (= devices ((:discover driver/driver) opts))))))))

(deftest other-idn-units-are-left-out-test
  (with-setup* [["Mock IDN" mac-2] ["ILDAWaveX16" mac-1] ["ILDAWaveX16" mac-1]] {}
    (fn [_ _ opts]
      (is (= ["24:6F:28:AA:BB:CC"] (map :device-key (discovery/discover opts)))
          "another unit left out, a second reply from the same board counted once"))))

(deftest ilw-off-is-left-out-test
  (with-setup* [["ILDAWaveX16" mac-1]] {:ilw-enabled? false}
    (fn [_ _ opts] (is (= [] (discovery/discover opts)))))
  (testing "a board whose web API doesn't answer is listed, on ILW's default port"
    (with-setup* [["ILDAWaveX16" mac-1]] {:hang-ms 1000}
      (fn [_ _ opts]
        (is (= [{:host "127.0.0.1" :port 45457}]
               (map #(get-in % [:outputs 0 :driver-config]) (discovery/discover opts))))))))

(deftest ilw-port-is-read-as-the-preflight-reads-it-test
  (with-setup* [["ILDAWaveX16" mac-1]] {:ilw-port 45458.0}
    (fn [_ _ opts]
      (is (= [{:host "127.0.0.1" :port 45458}]
             (map #(get-in % [:outputs 0 :driver-config]) (discovery/discover opts))))))
  (with-setup* [["ILDAWaveX16" mac-1]] {:ilw-port 70000}
    (fn [_ _ opts]
      (is (= [{:host "127.0.0.1" :port 45457}]
             (map #(get-in % [:outputs 0 :driver-config]) (discovery/discover opts)))
          "no port at all: ILW's default"))))

(deftest nothing-there-test
  (let [t0 (System/nanoTime)]
    (is (= [] (discovery/discover {:timeout-ms 800 :broadcast-address "127.0.0.1" :broadcast-addresses []
                                   :idn-port 9 :web-port 9})))
    (is (< (elapsed-ms t0) 800))))

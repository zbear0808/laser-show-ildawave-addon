(ns ildawave.ilw.board-api-test
  "The web API's preflight and monitor (docs/ilw-contract.md D.2, D.3), against
   the fake board's web server."
  (:require [clojure.test :refer [deftest is testing]]
            [ildawave.ilw.board-api :as board-api]
            [ildawave.ilw.driver :as driver]
            [ildawave.ilw.fake-board :as fake]
            [ildawave.ilw.test-support :refer [board-stop! ctx elapsed-ms send! stream!]]))

(defn- with-board* [opts web f]
  (let [b (fake/start! (assoc opts :web? true))]
    (try
      (swap! (:web b) merge web)
      (f b)
      (finally (fake/stop! b)))))

(defn- open! [b config rate]
  (driver/open (merge {:host "127.0.0.1" :port (fake/port b) :web-port (fake/web-port b)} config)
               (ctx rate)))

(defn- opened
  "Open, return [rate status], close."
  [b config rate]
  (let [s (open! b config rate)]
    (try
      [(:rate s) (select-keys (driver/status s) [:level :message])]
      (finally (driver/close! s)))))

(defn- refusal [b config rate]
  (try (opened b config rate) nil
       (catch clojure.lang.ExceptionInfo e [(ex-message e) (ex-data e)])))

(deftest preflight-table-test
  (testing "limit 30,000, projector 30,000"
    (with-board* {:rate-limit 30000} {}
      #(is (= [30000 {:level :ok}] (opened % {} 30000)))))
  (testing "limit 25,000, projector 30,000: lowered, and the board runs at it"
    (with-board* {:rate-limit 25000} {}
      (fn [b]
        (is (= [25000 {:level :warning :message "Scan rate lowered to 25000, the board's limit"}]
               (opened b {} 30000)))
        (is (= 25000 (:pps (fake/snapshot b)))))))
  (testing "a rate the limit doesn't touch isn't called lowered"
    (with-board* {:rate-limit 40000} {}
      #(is (= [30300 {:level :ok}] (opened % {} 30303)))))
  (testing "ILW off"
    (with-board* {} {:ilw-enabled? false}
      #(is (= ["ILW is off on this board: turn on ILW-UDP in its web page (Protocols) and restart it" {}]
              (refusal % {} 30000)))))
  (testing "another ILW port"
    (with-board* {} {:ilw-port 45458}
      #(is (= ["The board listens for ILW on port 45458" {}] (refusal % {} 30000))))
    (with-board* {} {:ilw-port 45458.0}
      #(is (= ["The board listens for ILW on port 45458" {}] (refusal % {} 30000)) "a whole number, read as Scan reads it")))
  (testing "busy: SD playback, the test pattern"
    (with-board* {} {:ilda-running? true}
      #(is (= {:busy? true :holder "the board's SD player"} (second (refusal % {} 30000)))))
    (with-board* {} {:test-running? true}
      #(is (= {:busy? true :holder "the board's test pattern"} (second (refusal % {} 30000))))))
  (testing "no answer: streams at the projector's rate, within the host's STUCK_MS"
    (with-board* {} {:hang-ms 1500}
      (fn [b]
        (let [t0 (System/nanoTime)
              result (opened b {} 30000)]
          (is (< (elapsed-ms t0) 1000))
          (is (= [30000 {:level :warning :message "The board's web page didn't answer: its rate limit wasn't checked"}]
                 result))))))
  (testing "an HTTP error counts as no answer"
    (with-board* {} {:down? true}
      #(is (= :warning (:level (second (opened % {} 30000)))))))
  (testing "older firmware without rate_limit"
    (with-board* {} {:omit-rate-limit? true}
      #(is (= [30000 {:level :warning :message "This firmware doesn't report its rate limit"}]
              (opened % {} 30000)))))
  (testing "a rate_limit that isn't a finite number counts as none"
    (with-board* {} {:rate-limit "1e999"}
      #(is (= [30000 {:level :warning :message "This firmware doesn't report its rate limit"}]
              (opened % {} 30000)))))
  (testing ":web-api? false: no request at all"
    (with-board* {} {}
      (fn [b]
        (is (= [30000 {:level :ok}] (opened b {:web-api? false} 30000)))
        (is (nil? (:requests @(:web b))))))))

(deftest monitor-table-test
  (let [obs (fn [board m sent poll] (board-api/observe board m sent poll))
        memory board-api/monitor-memory]
    (testing "accepted went up"
      (is (= [{:accepted-pts 2000} {:accepted 2000 :sent 900 :misses 0 :stuck 0 :deficit 0 :credit -100}]
             (obs {} (memory 1000 0) 900 {:stream_ilw_samples 2000}))))
    (testing "accepted didn't move while the driver sent: once is nothing, twice is the error"
      (let [[b1 m1] (obs {} (memory 1000 0) 900 {:stream_ilw_samples 1000})
            [b2 _] (obs b1 m1 1800 {:stream_ilw_samples 1000})]
        (is (nil? (:error b1)))
        (is (= board-api/not-taking (:error b2)))
        (testing "and it clears once points are taken again"
          (is (nil? (:error (first (obs b2 (memory 1000 1800) 2700 {:stream_ilw_samples 1900}))))))))
    (testing "nothing sent, nothing taken: fine"
      (is (nil? (:error (first (obs {} (assoc (memory 1000 900) :stuck 5) 900 {:stream_ilw_samples 1000}))))))
    (testing "the counters went back: the board restarted"
      (is (= "The board restarted"
             (:reopen-reason (first (obs {} (memory 50000 0) 900 {:stream_ilw_samples 12}))))))
    (testing "three misses: no answer"
      (let [[b m] (obs {} (memory nil 0) 0 nil)
            [b m] (obs b m 0 nil)
            [b3 m] (obs b m 0 nil)]
        (is (nil? (:web-api b)))
        (is (= "no answer" (:web-api b3)))
        (is (nil? (:web-api (first (obs b3 m 0 {:stream_ilw_samples 1})))))))
    (testing "no counter in the reply: unchanged"
      (is (= {:x 1} (first (obs {:x 1} (memory 5 0) 9 {:product "ILDAWaveX16 V2"})))))))

(deftest monitor-deficit-table-test
  (let [deficit (fn [m sent poll] (:deficit (second (board-api/observe {} m sent poll))))
        memory board-api/monitor-memory]
    (testing "sent 60,000, accepted 59,920 since the last poll: 80 lost"
      (is (= 80 (deficit (memory 1000 5000) 65000 {:stream_ilw_samples 60920}))))
    (testing "all accepted: none"
      (is (= 0 (deficit (memory 1000 5000) 65000 {:stream_ilw_samples 61000}))))
    (testing "more accepted than sent since (points in flight at the last poll): none, never negative"
      (is (= 0 (deficit (memory 1000 5000) 6000 {:stream_ilw_samples 2100}))))
    (testing "points in flight at one poll are accepted by the next: a credit, never a deficit"
      (let [[_ m1] (board-api/observe {} (memory 1000 5000) 6000 {:stream_ilw_samples 2100})
            [_ m2] (board-api/observe {} m1 7000 {:stream_ilw_samples 3000})]
        (is (= [0 -100] [(:deficit m1) (:credit m1)]))
        (is (= [0 0] [(:deficit m2) (:credit m2)]))
        (let [[_ m3] (board-api/observe {} m2 8000 {:stream_ilw_samples 3950})]
          (is (= [50 0] [(:deficit m3) (:credit m3)])))))
    (testing "accepted didn't move: the stuck check's, not a deficit"
      (is (= 0 (deficit (memory 1000 5000) 6000 {:stream_ilw_samples 1000}))))
    (testing "nothing sent since: none"
      (is (= 0 (deficit (memory 1000 5000) 5000 {:stream_ilw_samples 1200}))))
    (testing "the first poll, a restart, no answer, no counter: none"
      (is (= 0 (deficit (memory nil 5000) 6000 {:stream_ilw_samples 900})))
      (is (= 0 (deficit (memory 50000 5000) 6000 {:stream_ilw_samples 12})))
      (is (= 0 (deficit (memory 1000 5000) 6000 nil)))
      (is (= 0 (deficit (memory 1000 5000) 6000 {:product "ILDAWaveX16 V2"}))))))

(def ^:private frame (vec (cons [0 0 0 0 0] (repeat 300 [0.2 0.2 1 1 1]))))

(deftest monitor-sees-stop-and-restart-test
  (with-board* {} {}
    (fn [b]
      (let [s (open! b {:monitor-ms 150} 30000)]
        (try
          (stream! s 400 (constantly frame))
          (is (= :ok (:level (driver/status s))))
          (is (pos? (get-in (driver/status s) [:info :accepted-pts])))
          (testing "the board's own Stop shows as an error, and holds"
            (board-stop! b)
            (stream! s 600 (constantly frame))
            (is (= (select-keys board-api/not-taking [:level :message])
                   (select-keys (driver/status s) [:level :message])))
            (is (false? (:enabled? (fake/snapshot b)))))
          (testing "a restart: the next send asks the host to reopen"
            (fake/reset-board! b)
            (swap! (:state b) assoc :accepted 0)
            (let [e (try (stream! s 600 (constantly frame)) nil (catch clojure.lang.ExceptionInfo e e))]
              (is (= ["The board restarted" {:reopen? true}] [(ex-message e) (ex-data e)]))))
          (finally (driver/close! s)))))))

(defn- monitor-threads []
  (filter #(.startsWith (.getName ^Thread %) "ildawave-ilw-monitor-") (keys (Thread/getAllStackTraces))))

(deftest monitor-stops-with-close-test
  (with-board* {} {}
    (fn [b]
      (let [s (open! b {:monitor-ms 50} 30000)]
        (send! s frame 900)
        (swap! (:web b) assoc :hang-ms 250)
        (Thread/sleep 120)
        (is (seq (monitor-threads)))
        (let [t0 (System/nanoTime)]
          (driver/close! s)
          (is (< (elapsed-ms t0) 500) "within CLOSE_MS"))
        (Thread/sleep 400)
        (is (empty? (filter #(.isAlive ^Thread %) (monitor-threads))))))))

(deftest a-host-no-url-can-hold-is-no-answer-test
  (testing "the preflight never throws for a web page it can't reach (D.2)"
    (is (= {:answered? false :problem "No URL for the host my_host"}
           (board-api/preflight "my_host" 80)))))

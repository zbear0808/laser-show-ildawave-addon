(ns ildawave.ilw.board-api
  "The board's web API (HTTP), which ILW itself lacks: before a
   session, whether ILW runs, its scanner rate limit and whether the board
   is busy; during one, whether the board takes the points it is sent.

   Reads /api/protocols/config and /api/rp/status (ILDAWaveX16V2
   firmware/ESP32S3/main/web_server.c). The output processor's own numbers
   in the status (buffer fill, underruns) are stale while ILW streams
   (rp_manager.c rp_manager_get_remote_status), so only the board's count
   of accepted ILW points, stream_ilw_samples, is watched.

   Requests go through java.net.HttpURLConnection on the caller's thread,
   with short timeouts, so no client threads outlive the session."
  (:require [ildawave.ilw.json :as json]
            [ildawave.ilw.pacing :as pacing]
            [laser-show.output.api :as api])
  (:import [java.io IOException InputStream]
           [java.net HttpURLConnection URI URISyntaxException URL]
           [java.nio.charset StandardCharsets]))

(set! *warn-on-reflection* true)
(set! *unchecked-math* :warn-on-boxed)

(def ^:private logger "ildawave.ilw")

(def ^:const TIMEOUT_MS
  "Connect and read timeouts, each (S-10). A board that doesn't answer
   fails the preflight's first GET within about this long, under the
   host's STUCK_MS of 1000; one that answers slowly can take a connect and
   a read timeout for each of the two GETs."
  300)

(def ^:const MONITOR_MS
  "How often the monitor polls while the show is dark: as often as the
   board's own page does."
  2000)

(def ^:const MONITOR_LIT_MS
  "How often the monitor polls while points are lit: the pacer's
   correction (D.3) is as fresh as the last poll."
  500)

(def ^:const MAX_BODY 65536)

(def ^:const WEB_PORT
  "The board's web server (web_server.c)."
  80)

(defn- url
  "A host the app's config takes, such as my_host, can be one no URI
   holds: that is a web page the add-on can't reach, so an IOException."
  ^URL [host port path]
  (try
    (.toURL (URI. "http" nil host (int port) path nil nil))
    (catch URISyntaxException _
      (throw (IOException. (str "No URL for the host " host))))))

(defn get-json
  "GET path from the board's web server at host:port and read the JSON.
   Throws an IOException when it doesn't answer within TIMEOUT_MS, and an
   ex-info when the reply isn't JSON."
  [host port path]
  (let [^HttpURLConnection c (.openConnection (url host port path))]
    (try
      (.setConnectTimeout c TIMEOUT_MS)
      (.setReadTimeout c TIMEOUT_MS)
      (.setUseCaches c false)
      (.setRequestProperty c "Accept" "application/json")
      (let [code (.getResponseCode c)]
        (when-not (= 200 code)
          (throw (IOException. (str "HTTP " code " for " path))))
        (with-open [^InputStream in (.getInputStream c)]
          (let [body (.readNBytes in MAX_BODY)]
            (json/read-str (String. body StandardCharsets/UTF_8)))))
      (finally
        (.disconnect c)))))

(defn or-no-answer
  "(f), a get-json or a read over one, or nil when the board doesn't
   answer or its reply isn't JSON."
  [f]
  (try
    (f)
    (catch IOException _ nil)
    (catch clojure.lang.ExceptionInfo _ nil)))

(defn- finite
  "v when it is a finite number, else nil: the reader turns 1e999 into
   Infinity, which (long v) refuses."
  [v]
  (when (and (number? v) (Double/isFinite (double v))) v))

(defn- port-number [v]
  (when-let [v (finite v)]
    (when (and (== (double v) (Math/rint (double v))) (<= 1 v 65535))
      (long v))))

(defn protocols
  "What /api/protocols/config says of ILW: {:ilw-active? :ilw-port}.
   :ilw-active? is active.ilw_enabled, what runs now (the top-level key is
   the setting for the next boot); :ilw-port is a whole number 1-65535, or
   nil. Throws as get-json does."
  [host port]
  (let [reply (get-json host port "/api/protocols/config")]
    {:ilw-active? (get-in reply [:active :ilw_enabled])
     :ilw-port (port-number (:ilw_udp_port reply))}))

(defn preflight
  "What the board says before a session. Never throws for a board that
   doesn't answer: {:answered? false :problem message} then."
  [host port]
  (try
    (let [ilw (protocols host port)
          status (get-json host port "/api/rp/status")]
      {:answered? true
       :ilw-active? (:ilw-active? ilw)
       :ilw-port (:ilw-port ilw)
       :rate-limit (finite (:rate_limit status))
       :product (:product status)
       :esp-fw (:esp_fw status)
       :rp-fw (:rp_fw status)
       :ilda-running? (true? (:ilda_running status))
       :test-running? (true? (:test_stream_running status))
       :accepted (finite (:stream_ilw_samples status))})
    (catch IOException e
      {:answered? false :problem (str (.getMessage e))})
    (catch clojure.lang.ExceptionInfo e
      {:answered? false :problem (str "unreadable reply: " (.getMessage e))})))

(defn check!
  "Refuse a session the board can't take (docs/ilw-contract.md D.2)."
  [{:keys [answered? ilw-active? ilw-port ilda-running? test-running?]} {:keys [port]}]
  (when answered?
    (when (false? ilw-active?)
      (throw (ex-info "ILW is off on this board: turn on ILW-UDP in its web page (Protocols) and restart it" {})))
    (when (and ilw-port (not= (long ilw-port) (long port)))
      (throw (ex-info (str "The board listens for ILW on port " ilw-port) {})))
    (when ilda-running?
      (throw (ex-info "The board's SD player is running" {:busy? true :holder "the board's SD player"})))
    (when test-running?
      (throw (ex-info "The board's test pattern is running" {:busy? true :holder "the board's test pattern"})))))

(defn warning
  "The status warning a preflight leaves, or nil. unlimited is the rate the
   session would run at without the board's limit, rate the one it runs at."
  [{:keys [answered? rate-limit]} unlimited rate]
  (cond
    (not answered?)
    {:level :warning :message "The board's web page didn't answer: its rate limit wasn't checked"}

    (nil? rate-limit)
    {:level :warning :message "This firmware doesn't report its rate limit"}

    (< (long rate) (long unlimited))
    {:level :warning :message (str "Scan rate lowered to " rate ", the board's limit")}))

(defn board-info
  "The session's :board atom's first value."
  [pre warn]
  (cond-> (select-keys pre [:product :esp-fw :rp-fw])
    (:accepted pre) (assoc :accepted-pts (:accepted pre))
    warn (assoc :warning warn)))

(def not-taking
  {:level :error
   :message "The board isn't taking points (stopped from its web page?). Stop and start this projector to resume"})

(defn monitor-memory
  "The monitor's memory before its first poll: the board's count of
   accepted points (or nil) and the points the driver had sent."
  [accepted sent]
  {:accepted accepted :sent sent :stuck 0 :misses 0 :deficit 0 :credit 0})

(defn observe
  "The monitor's step (docs/ilw-contract.md D.3), pure: board' from the board atom's
   value, the monitor's memory m (monitor-memory), the
   points the driver has sent in all, and the poll (a status map, or nil
   for no answer). Returns [board' m']. When both counts moved, m'
   :deficit is the points sent since the last poll that the board never
   accepted; more accepted than sent (points in flight at the last poll)
   is :credit against the next deficit, so in-flight points never count
   as lost."
  [board m sent poll]
  (if (nil? poll)
    (let [misses (inc (long (:misses m)))]
      [(cond-> board (>= misses 3) (assoc :web-api "no answer")) (assoc m :misses misses :deficit 0)])
    (let [accepted (finite (:stream_ilw_samples poll))
          {prev :accepted prev-sent :sent stuck :stuck} m
          board (dissoc board :web-api)
          excess (when (and accepted prev prev-sent (> (long accepted) (long prev)) (> (long sent) (long prev-sent)))
                   (+ (long (:credit m)) (- (- (long sent) (long prev-sent)) (- (long accepted) (long prev)))))
          m (assoc m :misses 0 :accepted accepted :sent sent
                   :deficit (if excess (max 0 (long excess)) 0)
                   :credit (if excess (min 0 (long excess)) (:credit m)))]
      (cond
        (nil? accepted) [board m]

        (and prev (< (long accepted) (long prev)))
        [(assoc board :reopen-reason "The board restarted" :accepted-pts accepted) m]

        (and prev (= accepted prev) prev-sent (> (long sent) (long prev-sent)))
        (let [stuck (inc (long stuck))]
          [(cond-> (assoc board :accepted-pts accepted) (>= stuck 2) (assoc :error not-taking))
           (assoc m :stuck stuck)])

        :else
        [(-> board (assoc :accepted-pts accepted) (dissoc :error)) (assoc m :stuck 0)]))))

(defn start-monitor!
  "Poll the board every interval-ms on a daemon thread of its own (at most
   MONITOR_LIT_MS while lit), folding each answer into (:board session)
   with observe and taking its deficit off the pacer's estimate. The sent
   count is read before the request, so points still in flight are never
   counted lost. Returns a function that stops it, waiting at most about
   TIMEOUT_MS for a request in flight."
  [session web-port interval-ms]
  (let [running (atom true)
        host (:host session)
        memory (atom (monitor-memory (:accepted-pts @(:board session)) (:points-sent @(:state session))))
        thread (Thread.
                (fn []
                  (try
                    (while @running
                      (Thread/sleep (if (:lit? @(:state session))
                                      (min (long interval-ms) MONITOR_LIT_MS)
                                      (long interval-ms)))
                      (when @running
                        (let [sent (:points-sent @(:state session))
                              poll (or-no-answer #(get-json host web-port "/api/rp/status"))]
                          (when @running
                            (let [[board m] (observe @(:board session) @memory sent poll)]
                              (reset! memory m)
                              (reset! (:board session) board)
                              (when (pos? (long (:deficit m)))
                                (pacing/corrected! (:pacer session) (:deficit m) (System/nanoTime))))))))
                    (catch InterruptedException _ nil)
                    (catch Throwable t
                      (api/log :warn logger t (str "The board monitor for " host " stopped")))))
                (str "ildawave-ilw-monitor-" host))]
    (.setDaemon thread true)
    (.start thread)
    (fn []
      (reset! running false)
      (.interrupt thread)
      (.join thread (+ TIMEOUT_MS 50)))))

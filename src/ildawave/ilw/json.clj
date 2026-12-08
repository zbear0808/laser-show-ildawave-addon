(ns ildawave.ilw.json
  "A small JSON reader for the board's web API replies. An add-on may not
   rely on the app's JSON library, and bundling one could clash with
   another add-on's (host docs/OUTPUT_DRIVERS.md §4.4).

   (read-str s) → Clojure data: objects become maps with keyword keys,
   arrays vectors, numbers longs or doubles. Throws an ex-info on anything
   that isn't one JSON value.")

(set! *warn-on-reflection* true)

(defn- fail [^String s ^long i what]
  (throw (ex-info (str "Bad JSON at " i ": " what) {:at i :near (subs s i (min (count s) (+ i 20)))})))

(defn- skip-ws ^long [^String s ^long i]
  (loop [i i]
    (if (and (< i (.length s)) (Character/isWhitespace (.charAt s i)))
      (recur (inc i))
      i)))

(declare read-value)

(defn- read-hex4
  "The code unit of \\uXXXX's four hex digits at i, or -1 when any isn't one
   or the text ends: Integer/parseInt would take a sign and throw outside
   ex-info."
  ^long [^String s ^long i]
  (if (> (+ i 4) (.length s))
    -1
    (loop [j i, v 0]
      (if (= j (+ i 4))
        v
        (let [d (Character/digit (.charAt s j) 16)]
          (if (neg? d) -1 (recur (inc j) (+ (* v 16) d))))))))

(defn- read-string* [^String s ^long i]
  ;; i is just past the opening quote
  (let [sb (StringBuilder.)]
    (loop [i i]
      (when (>= i (.length s)) (fail s i "unterminated string"))
      (let [c (.charAt s i)]
        (cond
          (= c \") [(str sb) (inc i)]
          (= c \\) (let [e (when (< (inc i) (.length s)) (.charAt s (inc i)))]
                     (case e
                       \" (do (.append sb \") (recur (+ i 2)))
                       \\ (do (.append sb \\) (recur (+ i 2)))
                       \/ (do (.append sb \/) (recur (+ i 2)))
                       \b (do (.append sb \backspace) (recur (+ i 2)))
                       \f (do (.append sb \formfeed) (recur (+ i 2)))
                       \n (do (.append sb \newline) (recur (+ i 2)))
                       \r (do (.append sb \return) (recur (+ i 2)))
                       \t (do (.append sb \tab) (recur (+ i 2)))
                       \u (let [v (read-hex4 s (+ i 2))]
                            (if (neg? v)
                              (fail s i "bad \\u escape")
                              (do (.append sb (char v))
                                  (recur (+ i 6)))))
                       (fail s i "bad escape")))
          :else (do (.append sb c) (recur (inc i))))))))

(defn- read-number [^String s ^long i]
  (let [end (loop [j i]
              (if (and (< j (.length s)) (let [c (.charAt s j)] (or (Character/isDigit c) (#{\- \+ \. \e \E} c))))
                (recur (inc j))
                j))
        text (subs s i end)]
    (try
      [(if (re-find #"[.eE]" text) (Double/parseDouble text) (Long/parseLong text)) end]
      (catch NumberFormatException _ (fail s i (str "bad number " text))))))

(defn- read-literal [^String s ^long i ^String word value]
  (if (.startsWith s word i)
    [value (+ i (.length word))]
    (fail s i "unknown literal")))

(defn- read-array [^String s ^long i]
  (let [i (skip-ws s i)]
    (if (and (< i (.length s)) (= \] (.charAt s i)))
      [[] (inc i)]
      (loop [i i, out []]
        (let [[v i] (read-value s i)
              i (skip-ws s i)]
          (cond
            (>= i (.length s)) (fail s i "unterminated array")
            (= \, (.charAt s i)) (recur (inc i) (conj out v))
            (= \] (.charAt s i)) [(conj out v) (inc i)]
            :else (fail s i "expected , or ]")))))))

(defn- read-object [^String s ^long i]
  (let [i (skip-ws s i)]
    (if (and (< i (.length s)) (= \} (.charAt s i)))
      [{} (inc i)]
      (loop [i i, out {}]
        (let [i (skip-ws s i)
              _ (when-not (and (< i (.length s)) (= \" (.charAt s i))) (fail s i "expected a key"))
              [k i] (read-string* s (inc i))
              i (skip-ws s i)
              _ (when-not (and (< i (.length s)) (= \: (.charAt s i))) (fail s i "expected :"))
              [v i] (read-value s (inc i))
              out (assoc out (keyword k) v)
              i (skip-ws s i)]
          (cond
            (>= i (.length s)) (fail s i "unterminated object")
            (= \, (.charAt s i)) (recur (inc i) out)
            (= \} (.charAt s i)) [out (inc i)]
            :else (fail s i "expected , or }")))))))

(defn- read-value [^String s ^long i]
  (let [i (skip-ws s i)]
    (when (>= i (.length s)) (fail s i "nothing to read"))
    (let [c (.charAt s i)]
      (case c
        \{ (read-object s (inc i))
        \[ (read-array s (inc i))
        \" (read-string* s (inc i))
        \t (read-literal s i "true" true)
        \f (read-literal s i "false" false)
        \n (read-literal s i "null" nil)
        (if (or (= c \-) (Character/isDigit c))
          (read-number s i)
          (fail s i "unexpected character"))))))

(defn read-str
  "The JSON value in s."
  [^String s]
  (when-not (string? s) (throw (ex-info "Bad JSON: not a string" {})))
  (let [[v i] (read-value s 0)
        i (skip-ws s i)]
    (when (< i (.length s)) (fail s i "trailing characters"))
    v))

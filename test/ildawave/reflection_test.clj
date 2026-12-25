(ns ildawave.reflection-test
  "Every source namespace loads without a reflection or boxed-math warning
   (AGENTS.md). Each src/ file sets both flags after its ns form."
  (:require [clojure.java.io :as io]
            [clojure.string :as str]
            [clojure.test :refer [deftest is]]))

(defn- source-namespaces []
  (for [f (file-seq (io/file "src"))
        :when (str/ends-with? (.getName ^java.io.File f) ".clj")]
    (-> (str (.relativize (.toPath (io/file "src")) (.toPath ^java.io.File f)))
        (str/replace #"\.clj$" "")
        (str/replace "/" ".")
        (str/replace "_" "-")
        symbol)))

(deftest no-reflection-or-boxed-math-test
  (doseq [ns-sym (source-namespaces)]
    (let [err (java.io.StringWriter.)]
      (binding [*err* err]
        (require ns-sym :reload))
      (is (not (re-find #"(?i)reflection warning|boxed math warning" (str err)))
          (str ns-sym ": " err)))))

(deftest every-source-file-sets-both-flags-test
  ;; A file that drops a flag would load clean here and never be checked.
  (doseq [f (file-seq (io/file "src"))
          :when (str/ends-with? (.getName ^java.io.File f) ".clj")
          :let [text (slurp f)]]
    (is (str/includes? text "(set! *warn-on-reflection* true)") (str f))
    (is (str/includes? text "(set! *unchecked-math* :warn-on-boxed)") (str f))))

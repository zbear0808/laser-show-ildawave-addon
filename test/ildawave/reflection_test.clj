(ns ildawave.reflection-test
  "Every source namespace loads without a reflection warning (AGENTS.md)."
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

(deftest no-reflection-test
  (doseq [ns-sym (source-namespaces)]
    (let [err (java.io.StringWriter.)]
      (binding [*err* err]
        (require ns-sym :reload))
      (is (not (str/includes? (str err) "Reflection warning")) (str ns-sym ": " err)))))

(ns ildawave.jar-load-test
  "Builds the add-on jar (clojure -T:build jar) and loads it through the
   host's own loader, laser-show.output.addons/load-all!, in a fresh JVM
   whose classpath has the host and nothing of this repo, so the driver
   really comes from the jar. Adapted from the Pangolin add-on's test."
  (:require [clojure.edn :as edn]
            [clojure.java.basis :as basis]
            [clojure.java.io :as io]
            [clojure.java.shell :as sh]
            [clojure.string :as str]
            [clojure.test :refer [deftest is testing]])
  (:import [java.nio.file Files]
           [java.nio.file.attribute FileAttribute]))

(defn- temp-dir ^java.io.File [prefix]
  (.toFile (Files/createTempDirectory prefix (make-array FileAttribute 0))))

(defn- delete-tree [^java.io.File f]
  (when (.isDirectory f) (run! delete-tree (.listFiles f)))
  (.delete f))

(def ^:private script
  "(require '[laser-show.output.addons :as addons] '[laser-show.output.driver :as driver])
   (let [statuses (addons/load-all! {:dir (System/getProperty \"addons.dir\") :classpath-loader nil
                                      :platform {:os :linux :arch :x86-64}})
         ilw (driver/lookup :ildawave/ilw)]
     (prn {:statuses (mapv #(dissoc % :load-ms) statuses)
           :problems (driver/validate-addon-driver ilw)
           :loader (some-> ilw ::driver/loader class .getName)
           :describe ((:describe ilw) {:host \"10.0.0.9\"})
           :descriptor (select-keys (get (driver/descriptors) :ildawave/ilw)
                                    [:name :short-name :transport :addon :discover? :capabilities])}))
   (shutdown-agents)")

(deftest jar-loads-through-the-host-loader-test
  (let [built (sh/sh "clojure" "-T:build" "jar")
        jar (io/file "target/ildawave-ilw-0.1.0.jar")
        host-root (get-in (basis/current-basis) [:libs 'laser-show/laser-show :deps/root])
        work (temp-dir "ildawave-addon-load")
        addons (io/file work "addons")]
    (try
      (is (zero? (:exit built)) (:err built))
      (is (some? host-root) "the host checkout is on the :dev classpath")
      (testing "the jar bundles neither Clojure nor laser-show"
        (with-open [jf (java.util.jar.JarFile. jar)]
          (let [names (map #(.getName ^java.util.jar.JarEntry %) (enumeration-seq (.entries jf)))]
            (is (some #{"laser-show-addon.edn"} names))
            (is (not-any? #(or (str/starts-with? % "clojure/") (str/starts-with? % "laser_show/")) names)))))
      (.mkdirs addons)
      (io/copy jar (io/file addons "ildawave-ilw.jar"))
      (spit (io/file work "deps.edn")
            (pr-str {:deps {'laser-show/laser-show {:local/root host-root}}
                     :mvn/repos {"jitpack" {:url "https://jitpack.io"}}}))
      (let [{:keys [exit out err]} (sh/sh "clojure" (str "-J-Daddons.dir=" (.getAbsolutePath addons))
                                          "-M" "-e" script :dir (str work))
            result (some->> (str/split-lines out) (filter #(str/starts-with? % "{")) last edn/read-string)]
        (is (zero? exit) err)
        (testing "loaded, the driver registered"
          (is (= [{:id :ildawave/addon :name "ILDAWaveX16 (ILW)" :version "0.1.0"
                   :source (.getAbsolutePath (io/file addons "ildawave-ilw.jar"))
                   :state :loaded :drivers [:ildawave/ilw]}]
                 (:statuses result))))
        (testing "it passes validate-addon-driver"
          (is (= [] (:problems result))))
        (testing "the code comes from the jar's own loader"
          (is (= "java.net.URLClassLoader" (:loader result))))
        (is (= "ILW 10.0.0.9:45457" (:describe result)))
        (is (= {:name "ILDAWaveX16 ILW (UDP)" :short-name "ILW" :transport :network :addon :ildawave/addon
                :discover? true}
               (select-keys (:descriptor result) [:name :short-name :transport :addon :discover?]))))
      (finally
        (delete-tree work)))))

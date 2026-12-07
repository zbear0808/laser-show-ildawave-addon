(ns build
  "Builds the add-on jar: clojure -T:build jar → target/ildawave-ilw-<version>.jar.

   The jar holds this add-on's sources and laser-show-addon.edn only.
   Clojure and laser-show are provided by the app (the loader refuses jars
   that bundle either), and the add-on has no other dependencies.
   Adapted from the Pangolin add-on's build."
  (:require [clojure.edn :as edn]
            [clojure.java.io :as io]
            [clojure.set :as set]
            [clojure.string :as str]
            [clojure.tools.build.api :as b])
  (:import [java.nio.file Files]
           [java.util Arrays]
           [java.util.jar JarFile]))

(def descriptor (edn/read-string (slurp "resources/laser-show-addon.edn")))
(def version (:version descriptor))
(def class-dir "target/classes")
(def jar-file (format "target/ildawave-ilw-%s.jar" version))

(defn clean [_]
  (b/delete {:path "target"}))

(defn jar [_]
  (clean nil)
  (b/copy-dir {:src-dirs ["src" "resources"] :target-dir class-dir})
  (b/jar {:class-dir class-dir
          :jar-file jar-file
          :manifest {"Implementation-Title" (:name descriptor)
                     "Implementation-Version" version}})
  (println "Built" jar-file)
  jar-file)

(defn- check! [ok message data]
  (when-not ok
    (throw (ex-info message data))))

(defn- source-files []
  (into {}
        (for [root ["src" "resources"]
              :let [base (.toPath (io/file root))]
              file (file-seq (io/file root))
              :when (.isFile file)]
          [(str/replace (str (.relativize base (.toPath file))) "\\" "/") file])))

(defn verify-jar
  "Checks the existing source-only jar without loading drivers or the host app.
   Run after jar: clojure -T:build verify-jar."
  [_]
  (check! (and (= :ildawave/addon (:id descriptor))
               (= 1 (:api descriptor))
               (string? (:name descriptor)) (not (str/blank? (:name descriptor)))
               (string? version) (not (str/blank? version))
               (vector? (:drivers descriptor)) (seq (:drivers descriptor))
               (every? qualified-symbol? (:drivers descriptor)))
          "Invalid add-on descriptor" {:descriptor descriptor})
  (with-open [jf (JarFile. ^String jar-file)]
    (let [entries (->> (enumeration-seq (.entries jf))
                       (remove #(.isDirectory ^java.util.jar.JarEntry %)))
          names (mapv #(.getName ^java.util.jar.JarEntry %) entries)
          actual (set names)
          sources (source-files)
          expected (conj (set (keys sources)) "META-INF/MANIFEST.MF")
          allowed? #(or (#{"laser-show-addon.edn" "META-INF/MANIFEST.MF"} %)
                        (re-matches #"ildawave/(?:[A-Za-z0-9_]+/)*[A-Za-z0-9_]+\.(?:clj|cljc)" %))]
      (check! (= (count names) (count actual)) "Duplicate jar entries" {:entries names})
      ;; An allowlist also keeps host and Clojure classes out of the jar.
      (check! (every? allowed? names) "Forbidden files in source-only jar"
              {:entries (vec (remove allowed? names))})
      (check! (= expected actual) "Jar contents differ from src/resources"
              {:missing (set/difference expected actual)
               :extra (set/difference actual expected)})
      (doseq [[name file] sources]
        (with-open [in (.getInputStream jf (.getJarEntry jf name))]
          (check! (Arrays/equals ^bytes (Files/readAllBytes (.toPath ^java.io.File file))
                                 ^bytes (.readAllBytes in))
                  "Packaged file differs from checkout" {:entry name})))
      (doseq [driver (:drivers descriptor)
              :let [path (-> (namespace driver)
                             (str/replace "." "/")
                             (str/replace "-" "_"))]]
        (check! (or (actual (str path ".clj")) (actual (str path ".cljc")))
                "Descriptor driver namespace is absent from jar" {:driver driver}))
      (let [attrs (.getMainAttributes (.getManifest jf))]
        (check! (and (= version (.getValue attrs "Implementation-Version"))
                     (= (:name descriptor) (.getValue attrs "Implementation-Title")))
                "Jar manifest does not match descriptor" {:jar jar-file}))
      (println "Verified" jar-file "(" (count names) "files; source-only packaging)")))
  jar-file)

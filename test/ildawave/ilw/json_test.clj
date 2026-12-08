(ns ildawave.ilw.json-test
  (:require [clojure.test :refer [deftest is testing]]
            [ildawave.ilw.json :as json]))

(deftest reads-the-boards-json-test
  (testing "shaped as web_server.c writes /api/protocols/config"
    (is (= {:ilw_enabled true :ilw_udp_port 45457 :active {:idn_enabled true :ilw_enabled false}}
           (json/read-str (str "{\"ilw_enabled\":true,\"ilw_udp_port\":45457,"
                               "\"active\":{\"idn_enabled\":true,\"ilw_enabled\":false}}")))))
  (testing "strings with escapes, numbers, null, arrays, whitespace"
    (is (= {:ilda_file "shows/a \"b\"\\c\u00e9.ild" :n -12 :f 1.5 :e 2.0E3 :z nil :v [1 [2] {}] :s ""}
           (json/read-str (str " { \"ilda_file\" : \"shows/a \\\"b\\\"\\\\c\\u00e9.ild\" , \"n\":-12,"
                               "\"f\":1.5,\"e\":2e3,\"z\":null,\"v\":[1,[2],{}],\"s\":\"\" } ")))))
  (testing "a uint32 counter stays a long"
    (is (= {:stream_ilw_samples 4294967295} (json/read-str "{\"stream_ilw_samples\":4294967295}"))))
  (testing "not JSON"
    (doseq [bad ["" "{" "{\"a\":}" "{\"a\":1,}" "[1 2]" "{\"a\":1} x" "tru" "\"abc" "<html>"
                 "\"\\u00zz\"" "\"\\u+041\"" "\"\\u 041\""]]
      (is (thrown? clojure.lang.ExceptionInfo (json/read-str bad)) bad))))

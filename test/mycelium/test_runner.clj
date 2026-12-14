(ns mycelium.test-runner
  "Runs the test suite without kaocha (used on jolt: `jolt -M:jolt:jolt-test`).
   Pass namespace names to run only those."
  (:require [clojure.java.io :as io]
            [clojure.string :as str]
            [clojure.test :as t]))

(defn- test-namespaces []
  (->> (file-seq (io/file "test"))
       (map str)
       (filter #(str/ends-with? % "_test.clj"))
       (map #(-> %
                 (str/replace #"^test/" "")
                 (str/replace #"\.clj$" "")
                 (str/replace "/" ".")
                 (str/replace "_" "-")
                 symbol))
       sort))

(defn -main [& only]
  (let [nses (or (seq (map symbol only)) (test-namespaces))]
    (apply require nses)
    (let [{:keys [fail error]} (apply t/run-tests nses)]
      (shutdown-agents)
      (System/exit (if (zero? (+ fail error)) 0 1)))))

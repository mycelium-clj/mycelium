(ns mycelium.graph-test
  (:require [clojure.test :refer [deftest is testing]]
            [mycelium.graph :as graph]))

(deftest explores-terminal-labeled-paths-test
  (let [result (graph/explore {:start {:ok :work :failed :failed}
                               :work {:done :end}
                               :failed :halt})]
    (is (false? (:truncated result)))
    (is (= #{:end :halt} (into #{} (map :terminal) (:paths result))))
    (is (= #{[:start :work] [:start :failed]}
           (into #{} (map :cells) (:paths result))))
    (is (= [:ok :done]
           (mapv :transition
                 (:steps (first (filter #(= :end (:terminal %)) (:paths result)))))))))

(deftest explores-self-loop-cycle-witness-test
  (let [result (graph/explore {:start {:again :start :done :end}})]
    (is (= 1 (count (:paths result))))
    (is (= 1 (count (:cycles result))))
    (let [cycle (first (:cycles result))]
      (is (= [:start :start] (:cells cycle)))
      (is (= [:start :start] (:cycle cycle)))
      (is (= :again (-> cycle :steps last :transition))))))

(deftest explores-multi-node-cycle-with-prefix-test
  (let [result (graph/explore {:start :a
                               :a :b
                               :b {:again :a :done :end}})
        cycle (first (:cycles result))]
    (is (= [:start :a :b :a] (:cells cycle)))
    (is (= [:a :b :a] (:cycle cycle)))
    (is (= [:start :a :b] (-> result :paths first :cells)))
    (is (false? (:truncated result)))))

(deftest exploration-marks-join-steps-test
  (let [result (graph/explore {:start :gather :gather :end}
                              {:join-names #{:gather}})
        step (-> result :paths first :steps second)]
    (is (true? (:join? step)))
    (is (= :end (:target step)))))

(deftest exploration-limit-is-explicit-test
  (let [limited (graph/explore {:start {:again :start :done :end}}
                               {:max-states 1})
        complete (graph/explore {:start :end} {:max-states 2})]
    (is (true? (:truncated limited)))
    (is (false? (:truncated complete)))
    (is (= 1 (count (:paths complete))))))

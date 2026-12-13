(ns mycelium.transition-identity-test
  (:require [clojure.test :refer [deftest is testing use-fixtures]]
            [mycelium.cell :as cell]
            [mycelium.core :as myc]))

(use-fixtures :each (fn [f] (cell/clear-registry!) (f)))

(defn- register-finish! []
  (defmethod cell/cell-spec :transition/finish [_]
    {:id :transition/finish
     :handler (fn [_ data] data)
     :schema {:input [:map] :output [:map]}}))

(defn- register-router! []
  (defmethod cell/cell-spec :transition/router [_]
    {:id :transition/router
     :handler (fn [_ data]
                (case (:route data)
                  :a (assoc data :a "A")
                  :b (assoc data :b "B")))
     :schema {:input [:map [:route [:enum :a :b]]]
              :output [:per-transition
                       {:a [:map [:a :string]]
                        :b [:map [:b :string]]}]}})
  (register-finish!))

(defn- router-workflow []
  {:cells {:start :transition/router
           :finish :transition/finish}
   :edges {:start {:a :finish :b :finish}
           :finish :end}
   :dispatches {:start [[:a #(= :a (:route %))]
                        [:b #(= :b (:route %))]]}})

(deftest same-target-uses-selected-schema-and-trace-test
  (register-router!)
  (doseq [route [:a :b]]
    (testing (str "route " route)
      (let [result (myc/run-workflow (router-workflow) {} {:route route})]
        (is (nil? (myc/workflow-error result)))
        (is (= route (-> result :mycelium/trace first :transition)))
        (is (some? (get result route)))))))

(deftest same-target-uses-selected-output-transform-test
  (register-router!)
  (let [workflow (assoc (router-workflow)
                        :transforms
                        {:start {:a {:output {:fn #(assoc % :transformed :a)}}
                                 :b {:output {:fn #(assoc % :transformed :b)}}}})]
    (doseq [route [:a :b]]
      (let [result (myc/run-workflow workflow {} {:route route})]
        (is (nil? (myc/workflow-error result)))
        (is (= route (:transformed result)))
        (is (= route (-> result :mycelium/trace first :transition)))))))

(deftest same-target-uses-selected-coercion-test
  (defmethod cell/cell-spec :transition/coercing-router [_]
    {:id :transition/coercing-router
     :handler (fn [_ data]
                (assoc data :value (if (= :a (:route data)) 1.0 1)))
     :schema {:input [:map [:route [:enum :a :b]]]
              :output [:per-transition
                       {:a [:map [:value :int]]
                        :b [:map [:value :double]]}]}})
  (register-finish!)
  (let [workflow (-> (router-workflow)
                     (assoc-in [:cells :start] :transition/coercing-router))
        result-a (myc/run-workflow workflow {} {:route :a} {:coerce? true})
        result-b (myc/run-workflow workflow {} {:route :b} {:coerce? true})]
    (is (nil? (myc/workflow-error result-a)))
    (is (int? (:value result-a)))
    (is (= :a (-> result-a :mycelium/trace first :transition)))
    (is (nil? (myc/workflow-error result-b)))
    (is (double? (:value result-b)))
    (is (= :b (-> result-b :mycelium/trace first :transition)))))

(deftest same-target-async-callback-preserves-transition-test
  (defmethod cell/cell-spec :transition/async-router [_]
    {:id :transition/async-router
     :async? true
     :handler (fn [_ data callback _error]
                (future
                  (callback
                   (case (:route data)
                     :a (assoc data :a "A")
                     :b (assoc data :b "B")))))
     :schema {:input [:map [:route [:enum :a :b]]]
              :output [:per-transition
                       {:a [:map [:a :string]]
                        :b [:map [:b :string]]}]}})
  (register-finish!)
  (let [workflow (assoc-in (router-workflow) [:cells :start] :transition/async-router)]
    (doseq [route [:a :b]]
      (let [result (myc/run-workflow workflow {} {:route route})]
        (is (nil? (myc/workflow-error result)))
        (is (= route (-> result :mycelium/trace first :transition)))))))

(deftest same-target-halt-resume-preserves-transition-test
  (defmethod cell/cell-spec :transition/halting-router [_]
    {:id :transition/halting-router
     :handler (fn [_ data]
                (assoc data :a "A" :mycelium/halt {:reason :review}))
     :schema {:input [:map [:route [:enum :a :b]]]
              :output [:per-transition
                       {:a [:map [:a :string]]
                        :b [:map [:b :string]]}]}})
  (register-finish!)
  (let [workflow (assoc-in (router-workflow) [:cells :start] :transition/halting-router)
        compiled (myc/pre-compile workflow)
        halted (myc/run-compiled compiled {} {:route :a})
        result (myc/resume-compiled compiled {} halted)]
    (is (some? (:mycelium/resume halted)))
    (is (= :a (-> halted :mycelium/trace first :transition)))
    (is (= :finish (-> result :mycelium/trace second :cell)))
    (is (nil? (myc/workflow-error result)))))

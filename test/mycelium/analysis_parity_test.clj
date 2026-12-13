(ns mycelium.analysis-parity-test
  (:require [clojure.test :refer [deftest is testing use-fixtures]]
            [mycelium.cell :as cell]
            [mycelium.core :as myc]
            [mycelium.dev :as dev]))

(use-fixtures :each (fn [f] (cell/clear-registry!) (f)))

(defn- register-cell!
  ([id] (register-cell! id nil))
  ([id defaults]
   (defmethod cell/cell-spec id [_]
     (cond-> {:id id
              :handler (fn [_ data] data)
              :schema {:input [:map] :output [:map]}}
       defaults (assoc :default-dispatches defaults)))))

(deftest pipeline-analysis-matches-compiler-test
  (register-cell! :analysis/pipe-a)
  (register-cell! :analysis/pipe-b)
  (let [workflow {:cells {:start :analysis/pipe-a :next :analysis/pipe-b}
                  :pipeline [:start :next]}
        analysis (dev/analyze-workflow workflow)]
    (is (some? (myc/pre-compile workflow)))
    (is (= #{:start :next} (:reachable analysis)))
    (is (empty? (:unreachable analysis)))
    (is (empty? (:no-path-to-end analysis)))))

(deftest error-group-analysis-matches-compiler-test
  (register-cell! :analysis/work)
  (register-cell! :analysis/error)
  (let [workflow {:cells {:start :analysis/work :err :analysis/error}
                  :edges {:start :end :err :end}
                  :error-groups {:main {:cells [:start] :on-error :err}}}
        analysis (dev/analyze-workflow workflow)]
    (is (some? (myc/pre-compile workflow)))
    (is (= #{:start :err} (:reachable analysis)))
    (is (empty? (:unreachable analysis)))))

(deftest timeout-and-default-edge-analysis-matches-compiler-test
  (register-cell! :analysis/timeout-work)
  (register-cell! :analysis/fallback)
  (let [workflow {:cells {:start :analysis/timeout-work :fallback :analysis/fallback}
                  :edges {:start {:done :end :timeout :fallback :default :fallback}
                          :fallback :end}
                  :dispatches {:start [[:done (constantly true)]]}
                  :timeouts {:start 10}}
        analysis (dev/analyze-workflow workflow)]
    (is (some? (myc/pre-compile workflow)))
    (is (= #{:start :fallback} (:reachable analysis)))
    (is (empty? (:unreachable analysis)))))

(deftest cell-default-dispatch-analysis-matches-compiler-test
  (register-cell! :analysis/defaulted [[:done (constantly true)]])
  (let [workflow {:cells {:start :analysis/defaulted}
                  :edges {:start {:done :end}}}
        analysis (dev/analyze-workflow workflow)]
    (is (some? (myc/pre-compile workflow)))
    (is (= #{:start} (:reachable analysis)))
    (is (empty? (:unreachable analysis)))
    (is (empty? (:no-path-to-end analysis)))))

(deftest join-analysis-matches-compiler-test
  (doseq [id [:analysis/start :analysis/member-a :analysis/member-b :analysis/after]]
    (register-cell! id))
  (let [workflow {:cells {:start :analysis/start
                          :member-a :analysis/member-a
                          :member-b :analysis/member-b
                          :after :analysis/after}
                  :joins {:gather {:cells [:member-a :member-b] :strategy :parallel}}
                  :edges {:start :gather :gather :after :after :end}}
        analysis (dev/analyze-workflow workflow)]
    (is (some? (myc/pre-compile workflow)))
    (is (= #{:start :gather :after} (:reachable analysis)))
    (is (empty? (:unreachable analysis)))))

(deftest analysis-still-reports-no-path-to-end-test
  (register-cell! :analysis/router)
  (register-cell! :analysis/dead)
  (let [analysis (dev/analyze-workflow
                  {:cells {:start :analysis/router :dead :analysis/dead}
                   :edges {:start {:dead :dead :done :end}
                           :dead :halt}
                   :dispatches {:start [[:dead (constantly true)]
                                        [:done (constantly false)]]}})]
    (is (= #{:dead} (:no-path-to-end analysis)))
    (is (= #{:start :dead} (:reachable analysis)))))


(deftest parameterized-cell-reference-analysis-matches-compiler-test
  (register-cell! :analysis/parameterized)
  (let [workflow {:cells {:start {:id :analysis/parameterized
                                  :params {:mode :test}}}
                  :edges {:start :end}}
        analysis (dev/analyze-workflow workflow)]
    (is (some? (myc/pre-compile workflow)))
    (is (= #{:start} (:reachable analysis)))
    (is (empty? (:unreachable analysis)))))

(ns mycelium.constraints-test
  (:require [clojure.test :refer [deftest is testing use-fixtures]]
            [mycelium.cell :as cell]
            [mycelium.core :as myc]))

(use-fixtures :each (fn [f] (cell/clear-registry!) (f)))

(defn- make-cell [id]
  (defmethod cell/cell-spec id [_]
    {:id id
     :handler (fn [_ data] (assoc data id true))
     :schema {:input [:map] :output [:map]}}))

;; ===== Round 1: :must-follow — satisfied =====

(deftest must-follow-satisfied-test
  (testing ":must-follow passes when :then cell appears after :if cell"
    (make-cell :c/flag)
    (make-cell :c/fix)
    (make-cell :c/done)

    (let [result (myc/run-workflow
                   {:cells {:start :c/flag, :fix :c/fix, :done :c/done}
                    :pipeline [:start :fix :done]
                    :constraints [{:type :must-follow, :if :start, :then :fix}]}
                   {} {})]
      (is (some? result) "Workflow compiles and runs"))))

;; ===== Round 2: :must-follow — violated =====

(deftest must-follow-violated-test
  (testing ":must-follow throws when :then cell does not follow :if cell"
    (make-cell :c/flag2)
    (make-cell :c/skip)

    (is (thrown-with-msg? Exception #"must-follow.*:start.*:skip"
          (myc/run-workflow
            {:cells {:start :c/flag2, :other :c/skip}
             :edges {:start {:a :other, :b :end}
                     :other :end}
             :dispatches {:start [[:a (fn [_] true)]
                                   [:b (fn [_] false)]]}
             :constraints [{:type :must-follow, :if :start, :then :skip}]}
            {} {})))))

;; ===== Round 3: :must-follow — cell absent (vacuous truth) =====

(deftest must-follow-cell-absent-test
  (testing ":must-follow is satisfied vacuously when :if cell is not on a path"
    (make-cell :c/a3)
    (make-cell :c/b3)
    (make-cell :c/c3)

    (let [result (myc/run-workflow
                   {:cells {:start :c/a3, :next :c/b3}
                    :pipeline [:start :next]
                    ;; :nonexistent is not on any path, so constraint is vacuously true
                    :constraints [{:type :must-follow, :if :nonexistent, :then :start}]}
                   {} {})]
      (is (some? result)))))

;; ===== Round 4: :must-precede — satisfied =====

(deftest must-precede-satisfied-test
  (testing ":must-precede passes when :cell appears before :before on all paths"
    (make-cell :c/validate)
    (make-cell :c/process)

    (let [result (myc/run-workflow
                   {:cells {:start :c/validate, :proc :c/process}
                    :pipeline [:start :proc]
                    :constraints [{:type :must-precede, :cell :start, :before :proc}]}
                   {} {})]
      (is (some? result)))))

;; ===== Round 5: :must-precede — violated =====

(deftest must-precede-violated-test
  (testing ":must-precede throws when :cell does not appear before :before"
    (make-cell :c/validate5)
    (make-cell :c/process5)
    (make-cell :c/other5)

    ;; :proc appears on a path without :validate before it
    (is (thrown-with-msg? Exception #"must-precede.*:validate.*:proc"
          (myc/run-workflow
            {:cells {:start :c/other5, :proc :c/process5, :validate :c/validate5}
             :edges {:start {:a :proc, :b :validate}
                     :proc :end
                     :validate {:done :proc}
                     }
             :dispatches {:start    [[:a (fn [_] true)] [:b (fn [_] false)]]
                          :validate [[:done (constantly true)]]}
             :constraints [{:type :must-precede, :cell :validate, :before :proc}]}
            {} {})))))

;; ===== Round 6: :never-together — satisfied =====

(deftest never-together-satisfied-test
  (testing ":never-together passes when cells are on different branches"
    (make-cell :c/manual)
    (make-cell :c/auto)
    (make-cell :c/start6)

    (let [result (myc/run-workflow
                   {:cells {:start :c/start6, :manual :c/manual, :auto :c/auto}
                    :edges {:start {:a :manual, :b :auto}
                            :manual :end, :auto :end}
                    :dispatches {:start [[:a (fn [_] true)] [:b (fn [_] false)]]}
                    :constraints [{:type :never-together, :cells [:manual :auto]}]}
                   {} {})]
      (is (some? result)))))

;; ===== Round 7: :never-together — violated =====

(deftest never-together-violated-test
  (testing ":never-together throws when both cells appear on the same path"
    (make-cell :c/manual7)
    (make-cell :c/auto7)

    (is (thrown-with-msg? Exception #"never-together"
          (myc/run-workflow
            {:cells {:start :c/manual7, :auto :c/auto7}
             :pipeline [:start :auto]
             :constraints [{:type :never-together, :cells [:start :auto]}]}
            {} {})))))

;; ===== Round 8: :always-reachable — satisfied =====

(deftest always-reachable-satisfied-test
  (testing ":always-reachable passes when cell appears on every path to :end"
    (make-cell :c/audit)
    (make-cell :c/work)

    (let [result (myc/run-workflow
                   {:cells {:start :c/work, :audit :c/audit}
                    :pipeline [:start :audit]
                    :constraints [{:type :always-reachable, :cell :audit}]}
                   {} {})]
      (is (some? result)))))

;; ===== Round 9: :always-reachable — violated =====

(deftest always-reachable-violated-test
  (testing ":always-reachable throws when a path to :end skips the cell"
    (make-cell :c/audit9)
    (make-cell :c/work9)
    (make-cell :c/skip9)

    (is (thrown-with-msg? Exception #"always-reachable.*:audit"
          (myc/run-workflow
            {:cells {:start :c/work9, :audit :c/audit9, :fast :c/skip9}
             :edges {:start {:normal :audit, :fast :fast}
                     :audit :end
                     :fast  :end}
             :dispatches {:start [[:normal (fn [_] true)] [:fast (fn [_] false)]]}
             :constraints [{:type :always-reachable, :cell :audit}]}
            {} {})))))

;; ===== Round 10: :always-reachable — ignores error/halt paths =====

(deftest always-reachable-ignores-error-halt-paths-test
  (testing ":always-reachable only checks paths to :end, not :error or :halt"
    (make-cell :c/audit10)
    (make-cell :c/work10)

    ;; Two paths: start → audit → end (has :audit), start → halt (no :audit)
    ;; :always-reachable should pass because the halt path is ignored
    (let [result (myc/run-workflow
                   {:cells {:start :c/work10, :audit :c/audit10}
                    :edges {:start {:ok :audit, :fail :halt}
                            :audit :end}
                    :dispatches {:start [[:ok (fn [_] true)] [:fail (fn [_] false)]]}
                    :constraints [{:type :always-reachable, :cell :audit}]}
                   {} {})]
      (is (some? result)))))

;; ===== Round 11: Multiple constraints =====

(deftest multiple-constraints-test
  (testing "Multiple constraints are all checked"
    (make-cell :c/a11)
    (make-cell :c/b11)

    ;; Two paths: start→b→end and start→end
    ;; First constraint passes (:b and :start on same path but that's fine for never-together with non-existent combo)
    ;; Second constraint fails: start→end has no :b after :start
    (is (thrown-with-msg? Exception #"must-follow"
          (myc/run-workflow
            {:cells {:start :c/a11, :b :c/b11}
             :edges {:start {:x :b, :y :end}
                     :b :end}
             :dispatches {:start [[:x (fn [_] true)] [:y (fn [_] false)]]}
             :constraints [{:type :never-together, :cells [:b :nonexistent]}  ;; passes (nonexistent not on any path)
                           {:type :must-follow, :if :start, :then :b}]}  ;; fails (start→end has no :b)
            {} {})))))

;; ===== Round 12: Constraints with join nodes =====

(deftest constraints-with-join-node-test
  (testing "Constraints work with join node names on paths"
    (make-cell :c/start12)
    (make-cell :c/branch-a)
    (make-cell :c/branch-b)
    (make-cell :c/after12)

    ;; :gather is a join name — it should appear on paths and be constrainable
    (let [result (myc/run-workflow
                   {:cells {:start    :c/start12
                            :branch-a :c/branch-a
                            :branch-b :c/branch-b
                            :after    :c/after12}
                    :joins {:gather {:cells [:branch-a :branch-b] :strategy :parallel}}
                    :edges {:start  :gather
                            :gather :after
                            :after  :end}
                    :constraints [{:type :must-follow, :if :start, :then :gather}
                                  {:type :must-precede, :cell :gather, :before :after}
                                  {:type :always-reachable, :cell :gather}]}
                   {} {})]
      (is (some? result) "All constraints pass with join node on path"))))

;; ===== Round 13: Invalid constraint type =====

(deftest invalid-constraint-type-throws-test
  (testing "Unknown constraint :type throws"
    (make-cell :c/x12)

    (is (thrown-with-msg? Exception #"[Uu]nknown constraint type"
          (myc/run-workflow
            {:cells {:start :c/x12}
             :edges {:start :end}
             :constraints [{:type :bogus}]}
            {} {})))))


(defn- compile-failure
  ([workflow]
   (compile-failure workflow {}))
  ([workflow opts]
   (try
     (myc/pre-compile workflow opts)
     nil
     (catch clojure.lang.ExceptionInfo e e))))

(deftest must-follow-rejects-then-free-self-loop-test
  (make-cell :c/cycle-start)
  (make-cell :c/cycle-audit)
  (let [error (compile-failure
               {:cells {:start :c/cycle-start :audit :c/cycle-audit}
                :edges {:start {:loop :start :finish :audit}
                        :audit :end}
                :dispatches {:start [[:loop (constantly false)]
                                     [:finish (constantly true)]]}
                :constraints [{:type :must-follow :if :start :then :audit}]})]
    (is (some? error))
    (is (= :must-follow (get-in (ex-data error) [:constraint :type])))
    (is (= [:start :start] (get-in (ex-data error) [:cycle :cycle])))))

(deftest must-follow-rejects-cycle-entered-after-trigger-test
  (make-cell :c/prefix-start)
  (make-cell :c/prefix-work)
  (make-cell :c/prefix-audit)
  (let [error (compile-failure
               {:cells {:start :c/prefix-start
                        :work :c/prefix-work
                        :audit :c/prefix-audit}
                :edges {:start :work
                        :work {:loop :work :finish :audit}
                        :audit :end}
                :dispatches {:work [[:loop (constantly false)]
                                    [:finish (constantly true)]]}
                :constraints [{:type :must-follow :if :start :then :audit}]})]
    (is (some? error))
    (is (= [:work :work] (get-in (ex-data error) [:cycle :cycle])))
    (is (= [:start :work :work] (get-in (ex-data error) [:cycle :cells])))))

(deftest must-follow-allows-cycle-containing-required-cell-test
  (make-cell :c/hot-start)
  (make-cell :c/hot-audit)
  (let [compiled (myc/pre-compile
                  {:cells {:start :c/hot-start :audit :c/hot-audit}
                   :edges {:start :audit
                           :audit {:loop :start :finish :end}}
                   :dispatches {:audit [[:loop (constantly false)]
                                        [:finish (constantly true)]]}
                   :constraints [{:type :must-follow :if :start :then :audit}]})]
    (is (some? compiled))))

(deftest constraint-violation-includes-terminal-path-evidence-test
  (make-cell :c/evidence-start)
  (make-cell :c/evidence-other)
  (make-cell :c/evidence-required)
  (let [error (compile-failure
               {:cells {:start :c/evidence-start
                        :other :c/evidence-other
                        :required :c/evidence-required}
                :edges {:start {:other :other :required :required}
                        :other :end
                        :required :end}
                :dispatches {:start [[:other (constantly true)]
                                     [:required (constantly false)]]}
                :constraints [{:type :must-follow :if :start :then :required}]})]
    (is (some? error))
    (is (= [:start :other] (get-in (ex-data error) [:path :cells])))
    (is (= :end (get-in (ex-data error) [:path :terminal])))))

(deftest truncated-constraint-exploration-fails-closed-test
  (make-cell :c/truncated-start)
  (make-cell :c/truncated-audit)
  (let [error (compile-failure
               {:cells {:start :c/truncated-start :audit :c/truncated-audit}
                :edges {:start {:loop :start :finish :audit}
                        :audit :end}
                :dispatches {:start [[:loop (constantly false)]
                                     [:finish (constantly true)]]}
                :constraints [{:type :must-follow :if :start :then :audit}]}
               {:constraint-max-states 1})]
    (is (some? error))
    (is (= :mycelium.constraint/exploration-truncated
           (:type (ex-data error))))
    (is (= 1 (:max-states (ex-data error))))))

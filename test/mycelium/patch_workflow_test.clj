(ns mycelium.patch-workflow-test
  (:require [clojure.test :refer [deftest is testing]]
            [mycelium.patch :as patch]))

(def workflow
  {:description "workflow with registered cells"
   :input-schema [:map]
   :cells {:start :t/parse
           :process :t/process
           :journal :t/journal
           :err {:id :t/err :params {:retries 2}}}
   :edges {:start {:success :process :failure :err}
           :process :journal
           :journal :end
           :err :end}
   :dispatches {:start [[:success (fn [d] (:ok d))]
                        [:failure (fn [d] (not (:ok d)))]]}
   :constraints [{:type :must-follow :if :process :then :journal}]})

(defn- refuse-transform [m]
  (when (contains? (:cells m) :transform)
    (throw (ex-info "no such handler" {})))
  m)

(deftest caller-validator-controls-input-and-output-test
  (let [seen (atom [])
        validator (fn [m] (swap! seen conj m) m)
        result (patch/apply-ops workflow
                                {:ops [{:op "rename-cell" :from :process :to :transform}]
                                 :validator validator})]
    (is (contains? (:cells result) :transform))
    (is (= 2 (count @seen)))
    (is (= workflow (first @seen)))
    (is (= result (second @seen)))))

(deftest caller-validator-refusal-is-propagated-test
  (is (thrown-with-msg? Exception #"no such handler"
        (patch/apply-ops workflow
                         {:ops [{:op "rename-cell" :from :process :to :transform}]
                          :validator refuse-transform}))))

(deftest custom-validator-supplies-fragment-context-test
  (let [expanded (assoc-in workflow [:cells :from-fragment] :t/fragment)]
    (is (thrown-with-msg? Exception #"already exists"
          (patch/apply-ops workflow
                           {:ops [{:op "add-cell" :name :from-fragment :id :t/new}]
                            :validator (fn [_] expanded)})))))

(deftest add-cell-supports-workflow-reference-forms-test
  (testing "only an id writes a bare registered-cell reference"
    (let [result (patch/apply-ops workflow
                                  {:ops [{:op "add-cell" :name :audit :id :t/audit :after :journal}]
                                   :validator identity})]
      (is (= :t/audit (get-in result [:cells :audit])))
      (is (= :audit (get-in result [:edges :journal])))
      (is (= :end (get-in result [:edges :audit])))))
  (testing "params produce an id map"
    (let [result (patch/apply-ops workflow
                                  {:ops [{:op "add-cell" :name :audit :id :t/audit
                                          :params {:depth 3} :edges :end}]
                                   :validator identity})]
      (is (= {:id :t/audit :params {:depth 3}} (get-in result [:cells :audit])))))
  (testing "inline documentation retains the self-describing form"
    (let [result (patch/apply-ops workflow
                                  {:ops [{:op "add-cell" :name :audit :id :t/audit
                                          :doc "audit" :edges :end}]
                                   :validator identity})]
      (is (= {:id :t/audit :doc "audit"
              :schema {:input [:map] :output [:map]} :on-error nil}
             (get-in result [:cells :audit]))))))

(deftest set-cell-field-understands-bare-references-test
  (testing "setting id swaps the handler without promoting the keyword"
    (let [result (patch/apply-ops workflow
                                  {:ops [{:op "set-cell-field" :name :process :field :id
                                          :value :t/process2 :expect :t/process}]
                                   :validator identity})]
      (is (= :t/process2 (get-in result [:cells :process])))))
  (testing "another field promotes the keyword to an id map"
    (let [result (patch/apply-ops workflow
                                  {:ops [{:op "set-cell-field" :name :process :field :params
                                          :value {:retries 1}}]
                                   :validator identity})]
      (is (= {:id :t/process :params {:retries 1}}
             (get-in result [:cells :process])))))
  (testing "expect reads the bare keyword as its id"
    (is (thrown-with-msg? Exception #"expected :t/stale but found :t/process"
          (patch/apply-ops workflow
                           {:ops [{:op "set-cell-field" :name :process :field :id
                                   :value :t/x :expect :t/stale}]
                            :validator identity}))))
  (testing "id maps continue to edit in place"
    (let [result (patch/apply-ops workflow
                                  {:ops [{:op "set-cell-field" :name :err :field :params
                                          :value {:retries 5} :expect {:retries 2}}]
                                   :validator identity})]
      (is (= {:id :t/err :params {:retries 5}} (get-in result [:cells :err]))))))

(deftest diff-normalizes-bare-cell-references-test
  (let [swapped (patch/apply-ops workflow
                                 {:ops [{:op "set-cell-field" :name :process :field :id
                                         :value :t/process2}]
                                  :validator identity})
        promoted (patch/apply-ops workflow
                                  {:ops [{:op "set-cell-field" :name :process :field :params
                                          :value {:depth 1}}]
                                   :validator identity})]
    (is (= {:id [:t/process :t/process2]}
           (get-in (patch/diff-manifests workflow swapped) [:cells :changed :process])))
    (is (= {:params [nil {:depth 1}]}
           (get-in (patch/diff-manifests workflow promoted) [:cells :changed :process])))
    (is (true? (:same? (patch/diff-manifests workflow workflow))))))


(deftest inline-cell-addition-preserves-params-test
  (let [result (patch/apply-ops workflow
                                {:ops [{:op "add-cell" :name :audit :id :t/audit
                                        :doc "audit" :params {:depth 3} :edges :end}]
                                 :validator identity})]
    (is (= {:id :t/audit
            :doc "audit"
            :schema {:input [:map] :output [:map]}
            :on-error nil
            :params {:depth 3}}
           (get-in result [:cells :audit])))))


(deftest diff-treats-bare-and-equivalent-id-map-as-same-test
  (let [promoted (assoc-in workflow [:cells :process] {:id :t/process})
        diff (patch/diff-manifests workflow promoted)]
    (is (true? (:same? diff)))
    (is (= {} (get-in diff [:cells :changed])))))

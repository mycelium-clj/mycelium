(ns mycelium.registry-trial-test
  (:require [clojure.test :refer [deftest is testing use-fixtures]]
            [mycelium.cell :as cell]
            [mycelium.compose :as compose]
            [mycelium.manifest :as manifest]))

(use-fixtures :each (fn [f] (cell/clear-registry!) (f)))

(defn- spec
  ([id] (spec id {}))
  ([id extra]
   (merge {:id id :doc "test cell" :handler (fn [_ data] data)} extra)))

(deftest trial-undoes-registrations-and-overrides-on-return-test
  (cell/register-spec! :registry/base (spec :registry/base))
  (let [result (cell/trial
                (fn []
                  (cell/register-spec! :registry/trial (spec :registry/trial))
                  (cell/set-cell-meta! :registry/base {:requires [:db]})
                  :result))]
    (is (= :result result))
    (is (nil? (cell/get-cell :registry/trial)))
    (is (nil? (:requires (cell/get-cell :registry/base))))))

(deftest trial-undoes-on-exception-test
  (cell/register-spec! :registry/base (spec :registry/base {:version :old}))
  (is (thrown-with-msg? Exception #"trial failed"
        (cell/trial
         (fn []
           (cell/register-spec! :registry/base (spec :registry/base {:version :new}))
           (cell/register-spec! :registry/new (spec :registry/new))
           (throw (ex-info "trial failed" {}))))))
  (is (= :old (:version (cell/get-cell :registry/base))))
  (is (nil? (cell/get-cell :registry/new))))

(deftest nested-recorders-undo-independently-test
  (let [outer (cell/recorder)
        inner (cell/recorder)]
    (cell/recording outer
      (fn []
        (cell/register-spec! :registry/outer (spec :registry/outer))
        (cell/recording inner
          (fn []
            (cell/register-spec! :registry/inner (spec :registry/inner))))))
    (cell/undo! inner)
    (is (some? (cell/get-cell :registry/outer)))
    (is (nil? (cell/get-cell :registry/inner)))
    (cell/undo! outer)
    (is (nil? (cell/get-cell :registry/outer)))
    (is (nil? (cell/get-cell :registry/inner)))))

(deftest trial-preserves-unrecorded-registration-test
  (let [other (spec :registry/other)]
    (cell/trial
     (fn []
       (binding [cell/*recorders* ()]
         (cell/register-spec! :registry/other other))
       (cell/register-spec! :registry/trial (spec :registry/trial))))
    (is (= other (cell/get-cell :registry/other)))
    (is (nil? (cell/get-cell :registry/trial)))
    (cell/remove-cell! :registry/other)))

(deftest remove-cell-is-surgical-test
  (cell/register-spec! :registry/a (spec :registry/a))
  (cell/register-spec! :registry/b (spec :registry/b))
  (cell/remove-cell! :registry/a)
  (is (nil? (cell/get-cell :registry/a)))
  (is (some? (cell/get-cell :registry/b))))

(deftest registry-restore-keeps-snapshot-ids-visible-test
  (cell/register-spec! :registry/a (spec :registry/a))
  (cell/register-spec! :registry/b (spec :registry/b))
  (let [snapshot (cell/registry-snapshot)
        _ (cell/register-spec! :registry/stray (spec :registry/stray))
        missing (atom [])
        original cell/register-spec!]
    (with-redefs [cell/register-spec!
                  (fn [id cell-spec]
                    (doseq [snapshot-id (keys (:specs snapshot))]
                      (when (and (not= snapshot-id id)
                                 (nil? (cell/get-cell snapshot-id)))
                        (swap! missing conj snapshot-id)))
                    (original id cell-spec))]
      (cell/registry-restore! snapshot))
    (is (empty? @missing))
    (is (= #{:registry/a :registry/b} (set (cell/list-cells))))))

(deftest overlay-isolates-registration-updates-and-removal-test
  (cell/register-spec! :registry/base (spec :registry/base))
  (let [overlay (atom {})]
    (binding [cell/*overlay* overlay]
      (is (some? (cell/get-cell :registry/base)))
      (cell/register-spec! :registry/ghost (spec :registry/ghost))
      (is (some? (cell/get-cell :registry/ghost)))
      (cell/set-cell-meta! :registry/ghost {:requires [:db]})
      (is (= [:db] (:requires (cell/get-cell :registry/ghost))))
      (cell/remove-cell! :registry/ghost)
      (is (nil? (cell/get-cell :registry/ghost))))
    (is (nil? (cell/get-cell :registry/ghost)))
    (is (nil? (:requires (cell/get-cell :registry/base))))))

(deftest overlay-covers-composed-cell-registration-test
  (cell/register-spec! :registry/child (spec :registry/child))
  (let [overlay (atom {})
        child {:cells {:start :registry/child}
               :pipeline [:start]}]
    (binding [cell/*overlay* overlay]
      (compose/register-workflow-cell! :registry/composed child {:input [:map] :output [:map]})
      (is (some? (cell/get-cell :registry/composed))))
    (is (nil? (cell/get-cell :registry/composed)))))


(defn- registry-manifest
  [id]
  {:id :registry/test-manifest
   :cells {:start {:id id
                   :doc "test cell"
                   :schema {:input [:map] :output [:map]}
                   :on-error nil}}
   :edges {:start :end}})

(deftest trial-covers-manifest-created-cells-test
  (cell/trial
   (fn []
     (manifest/manifest->workflow (registry-manifest :registry/from-manifest))
     (is (some? (cell/get-cell :registry/from-manifest)))))
  (is (nil? (cell/get-cell :registry/from-manifest)))
  (is (thrown-with-msg? Exception #"manifest trial failed"
        (cell/trial
         (fn []
           (manifest/manifest->workflow (registry-manifest :registry/failed-manifest))
           (throw (ex-info "manifest trial failed" {}))))))
  (is (nil? (cell/get-cell :registry/failed-manifest))))

(deftest overlay-covers-manifest-created-cells-test
  (let [overlay (atom {})]
    (binding [cell/*overlay* overlay]
      (manifest/manifest->workflow (registry-manifest :registry/manifest-overlay))
      (is (some? (cell/get-cell :registry/manifest-overlay))))
    (is (nil? (cell/get-cell :registry/manifest-overlay)))))

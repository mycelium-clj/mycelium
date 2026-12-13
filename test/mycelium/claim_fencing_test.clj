(ns mycelium.claim-fencing-test
  (:require [clojure.test :refer [deftest is testing use-fixtures]]
            [mycelium.cell :as cell]
            [mycelium.core :as myc]
            [mycelium.queue :as q]
            [mycelium.store :as store]))

(use-fixtures :each (fn [f] (cell/clear-registry!) (f)))

(deftest claim-id-fences-queue-operations-test
  (let [mq (q/memory-queue)
        _ (q/enqueue! mq :wf {})
        task (q/claim! mq "worker")
        wrong-id (java.util.UUID/randomUUID)]
    (is (uuid? (:claim-id task)))
    (is (false? (q/claimed? mq (:task-id task) "worker" wrong-id)))
    (is (false? (q/heartbeat! mq (:task-id task) "worker" wrong-id)))
    (is (false? (q/complete! mq (:task-id task) "worker" wrong-id {:bad true})))
    (is (false? (q/fail! mq (:task-id task) "worker" wrong-id (ex-info "bad" {}))))
    (is (= 1 (q/queue-depth mq)))
    (is (true? (q/claimed? mq (:task-id task) "worker" (:claim-id task))))
    (is (true? (q/heartbeat! mq (:task-id task) "worker" (:claim-id task))))
    (is (true? (q/complete! mq (:task-id task) "worker" (:claim-id task) {:ok true})))
    (is (= 0 (q/queue-depth mq)))))

(deftest replacement-claim-with-same-worker-is-fenced-test
  (let [mq (q/memory-queue {:claim-timeout-ms 250})
        _ (q/enqueue! mq :wf {} {:max-attempts 2})
        original (q/claim! mq "same-worker")]
    (Thread/sleep 300)
    (is (nil? (q/claim! mq "same-worker")))
    (Thread/sleep 1100)
    (let [replacement (q/claim! mq "same-worker")]
      (is (some? replacement))
      (is (not= (:claim-id original) (:claim-id replacement)))
      (is (false? (q/complete! mq (:task-id original) "same-worker" (:claim-id original) {:stale true})))
      (is (= 1 (q/queue-depth mq)))
      (is (true? (q/complete! mq (:task-id replacement) "same-worker" (:claim-id replacement) {:ok true}))))))

(deftest newer-store-claim-invalidates-stale-writes-test
  (let [s (store/memory-store)]
    (store/save-workflow! s "session" {:version-name :original})
    (let [old (store/claim-workflow! s "session")
          new (store/claim-workflow! s "session")]
      (is (< (:version old) (:version new)))
      (is (false? (store/save-workflow-if-version! s "session" (:version old) {:version-name :stale})))
      (is (true? (store/save-workflow-if-version! s "session" (:version new) {:version-name :current})))
      (is (= :current (:version-name (store/load-workflow s "session"))))
      (is (false? (store/delete-workflow-if-version! s "session" (:version old)))))))

(deftest deleted-session-version-cannot-be-reused-test
  (let [s (store/memory-store)]
    (store/save-workflow! s "session" {:generation :old})
    (let [old (store/claim-workflow! s "session")]
      (is (true? (store/delete-workflow-if-version! s "session" (:version old))))
      (is (nil? (store/load-workflow s "session")))
      (is (empty? (store/list-workflows s)))
      (store/save-workflow! s "session" {:generation :new})
      (is (false? (store/save-workflow-if-version! s "session" (:version old) {:generation :stale})))
      (is (false? (store/delete-workflow-if-version! s "session" (:version old))))
      (is (= :new (:generation (store/load-workflow s "session"))))
      (is (= ["session"] (vec (store/list-workflows s)))))))

(defn- recording-queue
  [queue completed failed]
  (reify q/WorkQueue
    (enqueue! [_ workflow-name data]
      (q/enqueue! queue workflow-name data))
    (enqueue! [_ workflow-name data opts]
      (q/enqueue! queue workflow-name data opts))
    (claim! [_ worker-id]
      (q/claim! queue worker-id))
    (complete! [_ task-id worker-id claim-id result]
      (let [accepted (q/complete! queue task-id worker-id claim-id result)]
        (when accepted (deliver completed result))
        accepted))
    (fail! [_ task-id worker-id claim-id error]
      (let [accepted (q/fail! queue task-id worker-id claim-id error)]
        (when accepted (deliver failed error))
        accepted))
    (heartbeat! [_ task-id worker-id claim-id]
      (q/heartbeat! queue task-id worker-id claim-id))
    (claimed? [_ task-id worker-id claim-id]
      (q/claimed? queue task-id worker-id claim-id))
    (queue-depth [_]
      (q/queue-depth queue))
    (dead-lettered [_]
      (q/dead-lettered queue))))

(defn- run-conflicting-resume
  [halt-again?]
  (defmethod cell/cell-spec :fencing/start [_]
    {:id :fencing/start
     :handler (fn [_ data] (assoc data :mycelium/halt true))
     :schema {:input [:map] :output [:map]}})
  (defmethod cell/cell-spec :fencing/next [_]
    {:id :fencing/next
     :handler (fn [{:keys [store session-id]} data]
                (store/claim-workflow! store session-id)
                (cond-> (assoc data :conflicting-write true)
                  halt-again? (assoc :mycelium/halt true)))
     :schema {:input [:map] :output [:map]}})
  (let [compiled (myc/pre-compile {:cells {:start :fencing/start :next :fencing/next}
                                   :edges {:start :next :next :end}})
        halted (myc/run-compiled compiled {} {})
        s (store/memory-store)
        session-id "session"
        _ (store/save-workflow! s session-id halted)
        completed (promise)
        failed (promise)
        queue (recording-queue (q/memory-queue) completed failed)
        _ (store/enqueue-resume queue :wf compiled {} session-id s)
        worker (store/start-worker-with-store queue {:wf compiled}
                                              {:store s :session-id session-id} s
                                              {:poll-ms 10})
        outcome (deref completed 3000 ::timeout)]
    (future-cancel worker)
    {:outcome outcome
     :failure (deref failed 0 ::none)
     :stored (store/load-workflow s session-id)
     :queue queue}))

(deftest stale-rehalt-does-not-save-and-settles-as-superseded-test
  (let [{:keys [outcome failure stored queue]} (run-conflicting-resume true)]
    (is (true? (:mycelium/superseded outcome)))
    (is (= ::none failure))
    (is (some? stored))
    (is (not (:conflicting-write stored)))
    (is (= 0 (q/queue-depth queue)))
    (is (empty? (q/dead-lettered queue)))))

(deftest stale-completion-does-not-delete-and-settles-as-superseded-test
  (let [{:keys [outcome failure stored queue]} (run-conflicting-resume false)]
    (is (true? (:mycelium/superseded outcome)))
    (is (= ::none failure))
    (is (some? stored))
    (is (not (:conflicting-write stored)))
    (is (= 0 (q/queue-depth queue)))
    (is (empty? (q/dead-lettered queue)))))

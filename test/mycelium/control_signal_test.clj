(ns mycelium.control-signal-test
  (:require [clojure.test :refer [deftest is testing use-fixtures]]
            [mycelium.cell :as cell]
            [mycelium.compose :as compose]
            [mycelium.core :as myc]))

(use-fixtures :each (fn [f] (cell/clear-registry!) (f)))

(def ^:private signal (ex-info "control" {:control true}))

(defn- control? [e]
  (true? (:control (ex-data e))))

(defn- thrown [f]
  (try
    (f)
    nil
    (catch Throwable e e)))

(defn- has-control-cause? [e]
  (loop [current e]
    (cond
      (identical? signal current) true
      (ex-cause current) (recur (ex-cause current))
      :else false)))

(defn- register-handler!
  ([id handler] (register-handler! id handler false))
  ([id handler async?]
   (cell/register-spec! id
     (cond-> {:id id
              :handler handler
              :schema {:input [:map] :output [:map]}}
       async? (assoc :async? true)))))

(deftest error-group-rethrows-control-signal-test
  (register-handler! :control/start (fn [_ _] (throw signal)))
  (register-handler! :control/error (fn [_ data] data))
  (let [workflow {:cells {:start :control/start :err :control/error}
                  :edges {:start :end :err :end}
                  :error-groups {:main {:cells [:start] :on-error :err}}}]
    (testing "accepted signal propagates unchanged"
      (is (identical? signal
                      (thrown #(myc/run-workflow workflow {} {} {:rethrow? control?})))))
    (testing "default still routes the same exception as a cell error"
      (let [result (myc/run-workflow workflow {} {})]
        (is (= :handler (:error-type (myc/workflow-error result))))))))

(deftest async-error-callback-rethrows-control-signal-test
  (register-handler! :control/async-start
                     (fn [_ _ _ error-callback]
                       (future (error-callback signal)))
                     true)
  (register-handler! :control/async-error (fn [_ data] data))
  (let [workflow {:cells {:start :control/async-start :err :control/async-error}
                  :edges {:start :end :err :end}
                  :error-groups {:main {:cells [:start] :on-error :err}}}
        result (thrown #(myc/run-workflow workflow {} {} {:rethrow? control?}))]
    (is (has-control-cause? result))))

(deftest join-member-rethrows-control-signal-test
  (register-handler! :control/join-member (fn [_ _] (throw signal)))
  (let [workflow {:cells {:start :control/join-member}
                  :joins {:gather {:cells [:start] :strategy :sequential}}
                  :edges {:gather :end}}
        ;; The join is the start node in this workflow dialect only when a
        ;; separate :start cell exists, so route through a pure entry cell.
        entry {:id :control/entry :handler (fn [_ data] data)
               :schema {:input [:map] :output [:map]}}
        _ (cell/register-spec! :control/entry entry)
        workflow (assoc workflow
                        :cells {:start :control/entry :member :control/join-member}
                        :joins {:gather {:cells [:member] :strategy :sequential}}
                        :edges {:start :gather :gather :end})]
    (is (identical? signal
                    (thrown #(myc/run-workflow workflow {} {} {:rethrow? control?}))))))

(deftest retry-does-not-retry-control-signal-test
  (let [attempts (atom 0)]
    (register-handler! :control/retry
                       (fn [_ _]
                         (swap! attempts inc)
                         (throw signal)))
    (let [workflow {:cells {:start :control/retry}
                    :edges {:start :end}
                    :resilience {:start {:retry {:max-attempts 3 :wait-ms 0}}}}
          result (thrown #(myc/run-workflow workflow {} {} {:rethrow? control?}))]
      (is (identical? signal result))
      (is (= 1 @attempts)))))

(deftest breaker-does-not-count-control-signal-test
  (let [attempts (atom 0)]
    (register-handler! :control/breaker
                       (fn [_ _]
                         (swap! attempts inc)
                         (throw signal)))
    (let [workflow {:cells {:start :control/breaker}
                    :edges {:start :end}
                    :resilience {:start {:circuit-breaker
                                         {:minimum-calls 1
                                          :failure-rate 1
                                          :wait-in-open-ms 60000}}}}
          compiled (myc/pre-compile workflow {:rethrow? control?})]
      (doseq [_ [1 2]]
        (is (identical? signal
                        (thrown #(myc/run-compiled compiled {} {})))))
      (is (= 2 @attempts)))))

(deftest graph-timeout-does-not-convert-control-signal-test
  (register-handler! :control/timeout (fn [_ _] (throw signal)))
  (let [workflow {:cells {:start :control/timeout}
                  :edges {:start {:done :end :timeout :end}}
                  :dispatches {:start [[:done (constantly true)]]}
                  :timeouts {:start 1000}}
        result (thrown #(myc/run-workflow workflow {} {} {:rethrow? control?}))]
    (is (has-control-cause? result))))

(deftest composed-workflow-rethrows-control-signal-test
  (register-handler! :control/composed-child (fn [_ _] (throw signal)))
  (let [child {:cells {:start :control/composed-child}
               :pipeline [:start]}
        spec (compose/workflow->cell :control/composed child
                                     {:input [:map] :output [:map]}
                                     {:rethrow? control?})]
    (is (identical? signal (thrown #((:handler spec) {} {}))))))


(deftest async-interceptors-forward-control-signals-test
  (doseq [failure-point [:pre :post]
          callback-mode [:immediate :delayed]]
    (register-handler! :control/intercepted
                       (fn [_ data callback _]
                         (case callback-mode
                           :immediate (callback data)
                           :delayed (future (callback data))))
                       true)
    (let [interceptor (fn [_] (throw signal))
          workflow {:cells {:start :control/intercepted}
                    :pipeline [:start]
                    :interceptors [(if (= :pre failure-point)
                                     {:scope :all :pre interceptor}
                                     {:scope :all :post interceptor})]}
          result (thrown #(myc/run-workflow workflow {} {} {:rethrow? control?}))]
      (is (has-control-cause? result)
          (str failure-point " / " callback-mode)))))

(deftest async-interceptors-preserve-ordinary-error-routing-test
  (register-handler! :control/ordinary-intercepted
                     (fn [_ data callback _]
                       (future (callback data)))
                     true)
  (let [ordinary (ex-info "ordinary" {})
        workflow {:cells {:start :control/ordinary-intercepted}
                  :pipeline [:start]
                  :interceptors [{:scope :all :post (fn [_] (throw ordinary))}]}
        result (thrown #(myc/run-workflow workflow {} {} {:rethrow? control?}))]
    (is (some #(= "execution error" %)
              (map ex-message (take-while some? (iterate ex-cause result)))))
    (is (not (has-control-cause? result)))))

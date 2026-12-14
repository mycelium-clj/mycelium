(ns mycelium.resilience
  "Resilience policies for Mycelium cells.
   Wraps cell handlers with warden circuit breakers, retries,
   timeouts, bulkheads, and rate limiters."
  (:require [clojure.set :as set]
            [mycelium.control :as control]
            [warden.bulkhead :as bulkhead]
            [warden.circuit-breaker :as circuit-breaker]
            [warden.core :as warden]
            [warden.rate-limiter :as rate-limiter]
            [warden.retry :as retry]
            [warden.time-limiter :as time-limiter]))

;; ===== Policy builders =====

(defn- build-timeout
  "Builds a time limiter from config map.
   Config keys: :timeout-ms (required)."
  [cell-name {:keys [timeout-ms]}]
  (time-limiter/time-limiter {:name            (str (name cell-name) "-timeout")
                              :timeout-ms      timeout-ms
                              :cancel-running? true}))

(defn- build-retry
  "Builds a retry from config map.
   Config keys: :max-attempts (default 3), :wait-ms (default 500)."
  [cell-name {:keys [max-attempts wait-ms]} rethrow?]
  (retry/retry {:name                (str (name cell-name) "-retry")
                :max-attempts        (or max-attempts 3)
                :wait-ms             (or wait-ms 500)
                :retry-on-exception? (fn [e] (nil? (control/signal rethrow? e)))}))

(defn- build-circuit-breaker
  "Builds a circuit breaker from config map.
   Config keys: :failure-rate (default 50), :wait-in-open-ms (default 60000),
   :sliding-window-size (default 100), :minimum-calls (default 10)."
  [cell-name {:keys [failure-rate wait-in-open-ms sliding-window-size minimum-calls]} rethrow?]
  (circuit-breaker/circuit-breaker
   {:name                   (str (name cell-name) "-cb")
    :failure-rate-threshold (or failure-rate 50)
    :record-exception?      (fn [e] (nil? (control/signal rethrow? e)))
    :wait-in-open-ms        (or wait-in-open-ms 60000)
    :sliding-window-size    (or sliding-window-size 100)
    :minimum-calls          (or minimum-calls 10)}))

(defn- build-bulkhead
  "Builds a bulkhead from config map.
   Config keys: :max-concurrent (default 25), :max-wait-ms (default 0)."
  [cell-name {:keys [max-concurrent max-wait-ms]}]
  (bulkhead/bulkhead {:name                 (str (name cell-name) "-bh")
                      :max-concurrent-calls (or max-concurrent 25)
                      :max-wait-ms          (or max-wait-ms 0)}))

(defn- build-rate-limiter
  "Builds a rate limiter from config map.
   Config keys: :limit-for-period (default 50), :limit-refresh-period-ms (default 500),
   :timeout-ms (default 5000)."
  [cell-name {:keys [limit-for-period limit-refresh-period-ms timeout-ms]}]
  (rate-limiter/rate-limiter {:name                    (str (name cell-name) "-rl")
                              :limit-for-period        (or limit-for-period 50)
                              :limit-refresh-period-ms (or limit-refresh-period-ms 500)
                              :timeout-ms              (or timeout-ms 5000)}))

;; ===== Error classification =====

(def ^:private warden-error-types
  {:timeout               :timeout
   :call-not-permitted    :circuit-open
   :bulkhead-full         :bulkhead-full
   :request-not-permitted :rate-limited})

(defn- root-cause
  "Unwraps ExecutionException wrappers."
  [^Throwable e]
  (if (and (instance? java.util.concurrent.ExecutionException e) (ex-cause e))
    (recur (ex-cause e))
    e))

(defn- classify-error
  "Classifies a resilience failure into a :mycelium/resilience-error map."
  [cell-name ^Throwable e]
  (let [cause (root-cause e)]
    (if-let [type (warden-error-types (warden/error-kind cause))]
      {:type type :cell cell-name :message (ex-message cause)}
      {:type :unknown :cell cell-name :message (ex-message cause)
       :exception-type (str (type cause))})))

;; ===== Handler wrapping =====

(defn- wrap-with-decorators
  "Wraps a thunk with non-timeout resilience policies.
   Applied innermost-first: circuit-breaker → bulkhead → rate-limiter → retry (outermost)."
  [thunk {:keys [circuit-breaker retry bulkhead rate-limiter]}]
  (let [f (if circuit-breaker #(circuit-breaker/execute circuit-breaker thunk) thunk)
        f (if bulkhead        (let [g f] #(bulkhead/execute bulkhead g)) f)
        f (if rate-limiter    (let [g f] #(rate-limiter/execute rate-limiter g)) f)
        f (if retry           (let [g f] #(retry/execute retry g)) f)]
    f))

(def ^:private default-async-timeout-ms
  "Default timeout in ms for blocking on async handler promises."
  30000)

(defn- invoke-handler-sync
  "Invokes a handler synchronously. For async (4-arity) handlers, blocks on a promise.
   For sync (2-arity) handlers, calls directly.
   `async-timeout-ms` controls how long to wait for the async promise (default 30s)."
  [handler async? resources data async-timeout-ms]
  (if async?
    (let [p (promise)]
      (handler resources data
              (fn [result] (deliver p {:ok result}))
              (fn [error]  (deliver p {:error error})))
      (let [v (deref p (or async-timeout-ms default-async-timeout-ms)
                      {:error (ex-info "Async cell timed out in resilience wrapper" {})})]
        (if (:error v)
          (throw (if (instance? Throwable (:error v))
                   (:error v)
                   (ex-info (str (:error v)) {})))
          (:ok v))))
    (handler resources data)))

(defn wrap-handler
  "Wraps a cell handler with resilience policies.
   `cell-name` — the workflow cell name (for error reporting).
   `policies` — map of policy configs, e.g. {:timeout {:timeout-ms 5000}, :retry {:max-attempts 3}}.
   `opts` — optional map with :async? flag for async handlers.
   Returns a wrapped handler that catches resilience failures
   and returns data with :mycelium/resilience-error.
   Supports both sync (2-arity) and async (4-arity) handlers."
  ([handler cell-name policies]
   (wrap-handler handler cell-name policies {}))
  ([handler cell-name policies opts]
  (let [timeout-cfg     (:timeout policies)
        retry-cfg       (:retry policies)
        cb-cfg          (:circuit-breaker policies)
        bulkhead-cfg    (:bulkhead policies)
        rate-limiter-cfg (:rate-limiter policies)
        rethrow?       (or (:rethrow? opts) (constantly false))
        ;; Build warden instances (stateful — built once at compile time)
        tl    (when timeout-cfg (build-timeout cell-name timeout-cfg))
        r     (when retry-cfg (build-retry cell-name retry-cfg rethrow?))
        cb    (when cb-cfg (build-circuit-breaker cell-name cb-cfg rethrow?))
        bh    (when bulkhead-cfg (build-bulkhead cell-name bulkhead-cfg))
        rl    (when rate-limiter-cfg (build-rate-limiter cell-name rate-limiter-cfg))
        has-decorators? (or r cb bh rl)
        async? (:async? opts)
        async-timeout-ms (:async-timeout-ms policies)
        decorators {:circuit-breaker cb :retry r :bulkhead bh :rate-limiter rl}
        invoke (fn [resources data]
                 (try
                   (let [thunk #(invoke-handler-sync handler async? resources data async-timeout-ms)
                         thunk (if has-decorators? (wrap-with-decorators thunk decorators) thunk)]
                     (if tl
                       (time-limiter/execute tl thunk)
                       (thunk)))
                   (catch Exception e
                     (control/rethrow! rethrow? e)
                     (assoc data :mycelium/resilience-error
                            (classify-error cell-name e)))))]
    (fn
      ([resources data]
       (invoke resources data))
      ([resources data callback error-callback]
       (future
         (try
           (callback (invoke resources data))
           (catch Throwable e
             (error-callback e))))
       nil)))))

;; ===== Validation =====

(def ^:private valid-policy-keys
  #{:timeout :retry :circuit-breaker :bulkhead :rate-limiter :async-timeout-ms})

(defn validate-resilience!
  "Validates the :resilience map in a workflow definition.
   Each key must be a cell name in the cells map, each value a map of policy configs."
  [resilience-map cells]
  (let [cell-names (set (keys cells))]
    (doseq [[cell-name policies] resilience-map]
      (when-not (contains? cell-names cell-name)
        (throw (ex-info (str "Resilience policy references cell " cell-name
                             " which is not in :cells")
                        {:cell-name cell-name :valid-cells cell-names})))
      (when-not (map? policies)
        (throw (ex-info (str "Resilience policies for " cell-name " must be a map")
                        {:cell-name cell-name :policies policies})))
      (let [unknown (set/difference (set (keys policies)) valid-policy-keys)]
        (when (seq unknown)
          (throw (ex-info (str "Unknown resilience policy keys for " cell-name ": " unknown)
                          {:cell-name cell-name :unknown-keys unknown
                           :valid-keys valid-policy-keys}))))
      (when-let [timeout (:timeout policies)]
        (when-not (and (:timeout-ms timeout) (pos? (:timeout-ms timeout)))
          (throw (ex-info (str "Resilience :timeout for " cell-name
                               " requires positive :timeout-ms")
                          {:cell-name cell-name :timeout timeout}))))
      (when-let [async-timeout (:async-timeout-ms policies)]
        (when-not (and (integer? async-timeout) (pos? async-timeout))
          (throw (ex-info (str "Resilience :async-timeout-ms for " cell-name
                               " must be a positive integer")
                          {:cell-name cell-name :async-timeout-ms async-timeout})))))))

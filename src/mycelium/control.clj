(ns mycelium.control
  "Control-signal recognition shared by workflow execution policies.")

(defn signal
  "Returns the first throwable in the cause chain accepted by rethrow?, or nil."
  [rethrow? throwable]
  (when rethrow?
    (loop [current throwable]
      (cond
        (nil? current) nil
        (rethrow? current) current
        :else (recur (ex-cause current))))))

(defn rethrow!
  "Rethrows the accepted control signal in throwable's cause chain, if present."
  [rethrow? throwable]
  (when-let [accepted (signal rethrow? throwable)]
    (throw accepted))
  nil)

(ns mycelium.graph
  "Shared, bounded exploration of workflow graphs."
  (:import [clojure.lang PersistentQueue]))

(def ^:private terminal-states
  #{:end :error :halt})

(defn- step
  [cell-name transition target join-names]
  (cond-> {:cell cell-name :transition transition :target target}
    (contains? join-names cell-name) (assoc :join? true)))

(defn- successors
  [edges join-names {:keys [node cells steps visited]}]
  (let [edge-def (get edges node)
        cells' (conj cells node)
        visited' (conj visited node)
        transitions (if (keyword? edge-def)
                      [[:unconditional edge-def]]
                      edge-def)]
    (mapv (fn [[transition target]]
            {:node target
             :cells cells'
             :steps (conj steps (step node transition target join-names))
             :visited visited'})
          transitions)))

(defn- cycle-witness
  [{:keys [node cells steps]}]
  (let [cells' (conj cells node)
        cycle-start (.indexOf ^java.util.List cells node)]
    {:cells cells'
     :steps steps
     :cycle (subvec cells' cycle-start)}))

(defn explore
  "Explores terminal paths and cycle witnesses from :start.
   Terminal path :cells exclude the terminal state. Cycle :cells include the
   prefix and repeated node; :cycle begins at the node's first occurrence and
   includes its repeated occurrence. At most :max-states frontier entries are
   dequeued (default 10000); remaining work makes :truncated true."
  ([edges]
   (explore edges {}))
  ([edges {:keys [join-names max-states]
           :or {join-names #{} max-states 10000}}]
   (when-not (and (integer? max-states) (pos? max-states))
     (throw (ex-info ":max-states must be a positive integer"
                     {:max-states max-states})))
   (loop [queue (conj PersistentQueue/EMPTY
                      {:node :start :cells [] :steps [] :visited #{}})
          paths []
          cycles []
          visited-count 0]
     (if (empty? queue)
       {:paths paths :cycles cycles :truncated false}
       (if (>= visited-count max-states)
         {:paths paths :cycles cycles :truncated true}
         (let [{:keys [node] :as current} (peek queue)
               queue' (pop queue)
               visited-count' (inc visited-count)]
           (cond
             (contains? terminal-states node)
             (recur queue'
                    (conj paths (assoc (select-keys current [:cells :steps])
                                       :terminal node))
                    cycles
                    visited-count')

             (contains? (:visited current) node)
             (recur queue' paths (conj cycles (cycle-witness current))
                    visited-count')

             :else
             (recur (into queue' (successors edges join-names current))
                    paths
                    cycles
                    visited-count'))))))))

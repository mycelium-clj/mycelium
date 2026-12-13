(ns mycelium.workflow
  "Workflow DSL compiler: transforms workflow definitions into Maestro FSM specs."
  (:require [clojure.set :as set]
            [clojure.string :as str]
            [malli.core :as m]
            [mycelium.cell :as cell]
            [mycelium.control :as control]
            [mycelium.graph :as graph]
            [mycelium.resilience :as resilience]
            [mycelium.schema :as schema]
            [mycelium.validation :as v]
            [maestro.core :as fsm]))

;; ===== Cell reference normalization =====

(defn- normalize-cell-ref
  "Normalizes a cell reference to {:id cell-id, :params params-map-or-nil}.
   Accepts either a keyword (bare cell-id) or a map with :id and optional :params."
  [cell-name cell-ref]
  (cond
    (keyword? cell-ref)
    {:id cell-ref :params nil}

    (and (map? cell-ref) (:id cell-ref))
    {:id (:id cell-ref) :params (:params cell-ref)}

    (map? cell-ref)
    (throw (ex-info (str "Cell " cell-name " map ref missing :id")
                    {:cell-name cell-name :cell-ref cell-ref}))

    :else
    (throw (ex-info (str "Cell " cell-name " has invalid ref type: " (type cell-ref))
                    {:cell-name cell-name :cell-ref cell-ref}))))

(defn ^:no-doc cells->ids
  "Extracts a {cell-name → cell-id} map from cells, normalizing map refs."
  [cells]
  (into {} (map (fn [[cell-name cell-ref]]
                  [cell-name (:id (normalize-cell-ref cell-name cell-ref))]))
        cells))

(defn- resolve-cells
  "Looks up each cell once and compiles its schemas with `opts`."
  [cell-ids opts]
  (update-vals
   cell-ids
   (fn [cell-id]
     (let [cell (cell/get-cell! cell-id)]
       (try
         (schema/compile-cell-schemas cell opts)
         (catch Exception e
           (throw (ex-info (str "Invalid schema for cell " cell-id ": "
                                (ex-message e))
                           {:cell-id cell-id}
                           e))))))))

(defn- cells->params
  "Extracts a {cell-name → params} map from cells, only for cells with params."
  [cells]
  (into {} (keep (fn [[cell-name cell-ref]]
                   (let [{:keys [params]} (normalize-cell-ref cell-name cell-ref)]
                     (when params
                       [cell-name params]))))
        cells))

;; ===== State ID resolution =====

(def ^:private special-states
  {:start ::fsm/start
   :end   ::fsm/end
   :error ::fsm/error
   :halt  ::fsm/halt})

(defn resolve-state-id
  "Maps special keywords (:start, :end, :error, :halt) to Maestro reserved states.
   Other keywords are namespaced to :mycelium.workflow/name."
  [kw]
  (or (get special-states kw)
      (keyword "mycelium.workflow" (name kw))))

;; ===== Edge compilation =====

(defn compile-edges
  "Compiles edge definitions into Maestro dispatch pairs.
   If edges is a keyword → unconditional dispatch to that target.
   If edges is a map → uses dispatch-vec (vector of [label pred] pairs) to
   produce ordered [[target pred label] ...] matching Maestro's format.
   :default dispatches are always placed last to ensure catch-all semantics."
  [edges dispatch-vec]
  (if (keyword? edges)
    [[(resolve-state-id edges) (constantly true)]]
    (let [;; Partition into non-default and default, then concat so :default is last
          {defaults true others false} (group-by #(= :default (first %)) dispatch-vec)
          ordered (concat others defaults)]
      (mapv (fn [[label pred]]
              (let [target (get edges label)]
                (when-not target
                  (throw (ex-info (str "No edge target for dispatch label " label)
                                  {:label label})))
                [(resolve-state-id target) pred label]))
            ordered))))

;; ===== Schema key utilities =====

(defn- get-map-keys
  "Extracts top-level keys from a resolved Malli :map schema. Returns nil if
  not a map schema.

  Dereferences named schemas before reading their map entries.
  Skips Malli property maps (e.g. `{:closed true}` in
  `[:map {:closed true} [:x :int]]`).

  `:include-optional?` (default true) — when false, child entries
  carrying `{:optional true}` are filtered out. The schema-chain
  validator uses :include-optional? false when collecting a cell's
  REQUIRED inputs, so that upstream cells aren't forced to produce
  keys the downstream cell has declared optional."
  ([schema]
   (get-map-keys schema {}))
  ([schema {:keys [include-optional?] :or {include-optional? true}}]
   (when schema
     (let [schema (m/deref-all schema)]
       (when (= :map (m/type schema))
         (into #{}
               (keep (fn [[k properties _]]
                       (when (or include-optional?
                                 (not (:optional properties)))
                         k)))
               (m/children schema)))))))

(defn- get-required-input-keys
  "Required (non-optional) input keys for a cell."
  [cell]
  (get-map-keys (get-in cell [:schema :input])
                {:include-optional? false}))

(defn- per-transition-output? [output]
  (schema/per-transition? output))

(defn- transitions [output]
  (schema/transitions-map output))

(defn- get-output-keys-for-transition
  "Gets output keys for a specific transition of a cell.
   For single-schema outputs, returns its keys (same for any transition).
   For explicit per-transition outputs, returns keys for that
   transition (or the union across transitions when the transition
   isn't present — handles composed cells where the parent workflow's
   edge labels don't match the composed cell's transitions)."
  [cell transition]
  (let [output (get-in cell [:schema :output])]
    (cond
      (nil? output) nil

      (per-transition-output? output)
      (if-let [output-schema (get (transitions output) transition)]
        (get-map-keys output-schema)
        (reduce (fn [acc [_ output-schema]]
                  (into acc (get-map-keys output-schema)))
                #{}
                (transitions output)))

      :else (get-map-keys output))))

(defn- get-all-output-keys
  "Gets the union of all output keys across all transitions.
   Used for unconditional edges where all transitions route to the same target."
  [cell]
  (let [output (get-in cell [:schema :output])]
    (cond
      (nil? output) nil

      (per-transition-output? output)
      (reduce (fn [acc [_ output-schema]]
                (into acc (get-map-keys output-schema)))
              #{}
              (transitions output))

      :else (get-map-keys output))))

(defn- get-join-member-output-keys
  "Gets the union of all output keys from a single join member cell."
  [cell]
  (or (get-all-output-keys cell) #{}))

;; ===== Join validation =====

(defn- validate-join-defs!
  "Validates join definitions against the workflow."
  [joins cells edges]
  (let [cell-names (set (keys cells))
        join-names (set (keys joins))]
    ;; Join names must not collide with cell names
    (let [collisions (set/intersection cell-names join-names)]
      (when (seq collisions)
        (throw (ex-info (str "Join name collision with cell names: " collisions)
                        {:collisions collisions}))))
    ;; Check no cell appears in multiple joins
    (let [seen (atom {})]
      (doseq [[join-name join-def] joins
              member (:cells join-def)]
        (if-let [other-join (get @seen member)]
          (throw (ex-info (str "Cell " member " is member of multiple joins: "
                               other-join " and " join-name)
                          {:cell member :joins [other-join join-name]}))
          (swap! seen assoc member join-name))))
    (doseq [[join-name join-def] joins]
      (let [member-cells (:cells join-def)
            strategy     (:strategy join-def :parallel)]
        ;; Empty :cells vector rejected
        (when (empty? member-cells)
          (throw (ex-info (str "Join " join-name " has empty :cells vector")
                          {:join-name join-name})))
        ;; :strategy must be :parallel or :sequential
        (when-not (contains? #{:parallel :sequential} strategy)
          (throw (ex-info (str "Join " join-name " has invalid strategy: " strategy
                               ". Must be :parallel or :sequential")
                          {:join-name join-name :strategy strategy})))
        ;; Member cells must exist in :cells map
        (doseq [member member-cells]
          (when-not (contains? cell-names member)
            (throw (ex-info (str "Join " join-name " references " member
                                 " which is not found in :cells map")
                            {:join-name join-name :member member}))))
        ;; Member cells must NOT have entries in :edges
        (doseq [member member-cells]
          (when (contains? edges member)
            (throw (ex-info (str "Join member " member " in join " join-name
                                 " must not have its own entry in :edges")
                            {:join-name join-name :member member}))))
        ;; :on-failure must reference valid cell/terminal or not be present
        (when-let [on-failure (:on-failure join-def)]
          (when-not (or (contains? cell-names on-failure)
                        (contains? #{:end :error :halt} on-failure)
                        (contains? join-names on-failure))
            (throw (ex-info (str "Join " join-name " :on-failure references "
                                 on-failure " which is not found in :cells or terminal states")
                            {:join-name join-name :on-failure on-failure}))))))))

(defn- validate-join-output-conflicts!
  "For each join, checks that member cells don't produce overlapping output keys
   unless a :merge-fn is provided."
  [joins cells]
  (doseq [[join-name join-def] joins]
    (when-not (:merge-fn join-def)
      (let [member-cells (:cells join-def)
            cell-key-pairs (mapv (fn [member]
                                   [member
                                    (get-join-member-output-keys
                                     (get cells member))])
                                 member-cells)]
        ;; Check for overlapping keys between any pair
        (doseq [i (range (count cell-key-pairs))
                j (range (inc i) (count cell-key-pairs))]
          (let [[name-a keys-a] (nth cell-key-pairs i)
                [name-b keys-b] (nth cell-key-pairs j)
                conflicts (set/intersection keys-a keys-b)]
            (when (seq conflicts)
              (throw (ex-info (str "Join " join-name " has output key conflict between "
                                   name-a " and " name-b ": " conflicts
                                   ". Provide :merge-fn to resolve.")
                              {:join-name join-name
                               :cell-a    name-a
                               :cell-b    name-b
                               :conflicts conflicts})))))))))

;; ===== Join handler construction =====

(def ^:private default-async-timeout-ms
  "Default timeout in ms for async cell invocations within joins."
  30000)

(defn- invoke-cell-handler
  "Invokes a cell handler, handling both sync and async cells.
   Returns the result data map (blocking for async cells).
   `timeout-ms` overrides the default async timeout."
  ([cell resources data]
   (invoke-cell-handler cell resources data default-async-timeout-ms))
  ([cell resources data timeout-ms]
   (if (:async? cell)
     (let [p (promise)]
       ((:handler cell) resources data
        (fn [result] (deliver p {:ok result}))
        (fn [error]  (deliver p {:error error})))
       (let [v (deref p timeout-ms {:error (ex-info "Async cell timed out" {:cell-id (:id cell)})})]
         (if (:error v)
           (throw (if (instance? Throwable (:error v))
                    (:error v)
                    (ex-info (str (:error v)) {:cell-id (:id cell)})))
           (:ok v))))
     ((:handler cell) resources data))))

(defn- build-join-handler
  "Builds a synthetic handler function for a join node.
   The handler runs member cells (parallel or sequential) with snapshot semantics,
   merges results, and collects errors."
  [_join-name join-def cells-map rethrow?]
  (let [member-names (:cells join-def)
        strategy     (:strategy join-def :parallel)
        merge-fn     (:merge-fn join-def)
        timeout-ms   (:timeout-ms join-def default-async-timeout-ms)
        member-cells (mapv (fn [member]
                             {:name member :cell (get cells-map member)})
                           member-names)]
    (fn [resources data]
      (let [snapshot data ;; each branch gets the same snapshot
            run-member (fn [{:keys [name cell]}]
                         (let [start-ns (System/nanoTime)]
                           (try
                             (let [result (invoke-cell-handler cell resources snapshot timeout-ms)
                                   dur-ms (/ (- (System/nanoTime) start-ns) 1e6)]
                               {:name     name
                                :cell-id  (:id cell)
                                :result   result
                                :duration-ms dur-ms
                                :status   :ok})
                             (catch Throwable e
                               (control/rethrow! rethrow? e)
                               (let [dur-ms (/ (- (System/nanoTime) start-ns) 1e6)]
                                 {:name     name
                                  :cell-id  (:id cell)
                                  :error    (or (ex-message e) (.toString e))
                                  :duration-ms dur-ms
                                  :status   :error})))))
            outcomes (if (= strategy :parallel)
                       (let [futures (mapv #(future (run-member %)) member-cells)]
                         (mapv deref futures))
                       ;; Sequential
                       (mapv run-member member-cells))
            errors  (filterv #(= :error (:status %)) outcomes)
            successes (filterv #(= :ok (:status %)) outcomes)
            ;; Build join trace entries
            join-traces (mapv (fn [o]
                                (cond-> {:cell     (:name o)
                                         :cell-id  (:cell-id o)
                                         :duration-ms (:duration-ms o)
                                         :status   (:status o)}
                                  (:error o) (assoc :error (:error o))))
                              outcomes)
            merged-data (if (seq errors)
                          (assoc data :mycelium/join-error
                                 (mapv (fn [e] {:cell (:name e) :error (:error e)}) errors))
                          (if merge-fn
                            (merge-fn data (mapv :result successes))
                            (apply merge data (map :result successes))))]
        (assoc merged-data :mycelium/join-traces join-traces)))))

(defn- get-map-entries
  "Extracts top-level entries from a resolved Malli :map schema.
   Returns full entries with properties preserved, or [] if not a :map schema."
  [schema]
  (if schema
    (let [schema (m/deref-all schema)]
      (if (= :map (m/type schema))
        (mapv (fn [[k properties child]]
                (if properties
                  [k properties child]
                  [k child]))
              (m/children schema))
        []))
    []))

(defn- build-join-input-schema
  "Builds a synthesized input schema for a join node.
   Union of all member cells' input entries with their actual types and properties preserved.
   When the same key appears in multiple members with different types,
   the first type encountered wins (they must be compatible for the
   workflow to function correctly)."
  [join-def cells-map]
  (let [all-entries
        (reduce (fn [acc member]
                  (let [entries (get-map-entries
                                 (get-in cells-map
                                         [member :schema :input]))
                        entries-by-key (into {}
                                             (map (juxt first identity))
                                             entries)]
                    (merge entries-by-key acc)))
                {}
                (:cells join-def))]
    (if (empty? all-entries)
      [:map]
      (into [:map] (vals all-entries)))))

(defn- build-join-output-keys
  "Gets the union of all output keys from all join member cells."
  [join-def cells-map]
  (reduce (fn [acc member]
            (into acc (get-join-member-output-keys (get cells-map member))))
          #{}
          (:cells join-def)))

;; ===== Pipeline expansion =====

(defn- expand-pipeline
  "Expands a :pipeline vector into :edges and :dispatches for programmatic workflows.
   Pipeline is mutually exclusive with :edges, :dispatches, and :joins.

   The first element of :pipeline must be the cell named :start. The
   reachability validator BFS-roots at :start, so any other entry name
   leaves every cell in the workflow reported as unreachable. We catch
   that misuse here with an actionable error rather than letting it
   surface as `Unreachable cells: #{...}` later."
  [{:keys [pipeline cells edges dispatches joins] :as workflow}]
  (if-not pipeline
    workflow
    (do
      (when edges
        (throw (ex-info ":pipeline is mutually exclusive with :edges" {})))
      (when dispatches
        (throw (ex-info ":pipeline is mutually exclusive with :dispatches" {})))
      (when joins
        (throw (ex-info ":pipeline is mutually exclusive with :joins" {})))
      (when (empty? pipeline)
        (throw (ex-info ":pipeline must have at least 1 element" {})))
      (when (not= :start (first pipeline))
        (throw (ex-info (str "Pipeline must begin with a cell named :start, got "
                             (first pipeline) ". Reachability is BFS-rooted at "
                             ":start; any other entry name is reported as "
                             "unreachable. Rename the first cell in :cells from "
                             (first pipeline) " to :start, or use :edges + "
                             ":dispatches directly if you need a custom entry.")
                        {:pipeline   pipeline
                         :first-cell (first pipeline)})))
      (let [cell-names (set (keys cells))]
        (doseq [name pipeline]
          (when-not (contains? cell-names name)
            (throw (ex-info (str "Pipeline references " name " which is not in :cells")
                            {:pipeline-ref name :valid-cells cell-names})))))
      (let [pairs (partition 2 1 pipeline)
            expanded-edges (into {} (concat
                                      (map (fn [[from to]] [from to]) pairs)
                                      [[(last pipeline) :end]]))]
        (-> workflow
            (dissoc :pipeline)
            (assoc :edges expanded-edges :dispatches {}))))))

;; ===== Validation =====

(defn- validate-cells-exist!
  "Checks all cells referenced in :cells exist in the registry.
   Accepts both bare keyword and map cell refs."
  [cells]
  (doseq [[cell-name cell-ref] cells]
    (let [{:keys [id]} (normalize-cell-ref cell-name cell-ref)]
      (cell/get-cell! id))))

(defn- validate-default-edges!
  "Validates :default edge usage. Throws if :default is the only edge for a cell."
  [edges-map]
  (doseq [[cell-name edge-def] edges-map]
    (when (and (map? edge-def)
               (contains? edge-def :default)
               (= 1 (count edge-def)))
      (throw (ex-info (str "Cell " cell-name " has :default as its only edge. "
                           "Use an unconditional edge (keyword) instead.")
                      {:cell-name cell-name})))))

(defn- inject-default-dispatches
  "For cells with a :default edge and no explicit :default dispatch predicate,
   auto-appends [:default (constantly true)] as the last dispatch predicate."
  [dispatches-map edges-map]
  (reduce (fn [acc [cell-name edge-def]]
            (if (and (map? edge-def)
                     (contains? edge-def :default))
              (let [dispatch-vec (get acc cell-name [])
                    has-default? (some #(= :default (first %)) dispatch-vec)]
                (if has-default?
                  acc
                  (assoc acc cell-name
                         (conj (vec dispatch-vec)
                               [:default (constantly true)]))))
              acc))
          (or dispatches-map {})
          edges-map))

(defn- merge-default-dispatches
  "Merges default dispatches from cell specs into the workflow dispatches.
   For each cell with map edges and no explicit dispatch, checks the cell spec
   for :default-dispatches and uses that as fallback."
  [dispatches-map edges-map cells-map]
  (reduce (fn [acc [cell-name edge-def]]
            (if (and (map? edge-def) (not (get acc cell-name)))
              (let [cell-id (get cells-map cell-name)
                    cell (when cell-id (cell/get-cell cell-id))]
                (if-let [defaults (:default-dispatches cell)]
                  (assoc acc cell-name defaults)
                  acc))
              acc))
          (or dispatches-map {})
          edges-map))

(defn- resolve-schema-form
  "Compiles one transform schema; lite maps compile like any other form."
  [form opts]
  (schema/compile-schema form opts))

(defn- resolve-transform-spec [spec opts]
  (if-let [schemas (:schema spec)]
    (assoc spec :schema
           (reduce (fn [resolved k]
                     (if (contains? resolved k)
                       (update resolved k resolve-schema-form opts)
                       resolved))
                   schemas
                   [:input :output]))
    spec))

(defn- resolve-transforms
  "Compiles every transform input and output schema once."
  [transforms opts]
  (update-vals
   transforms
   (fn [transform-def]
     (update-vals
      transform-def
      (fn [entry]
        (cond
          (and (map? entry) (contains? entry :fn))
          (resolve-transform-spec entry opts)

          (map? entry)
          (update-vals entry #(resolve-transform-spec % opts))

          :else entry))))))

(defn- get-transform-output-keys
  "Extracts output keys from a transform spec's :schema :output, if present."
  [transform-spec]
  (some-> transform-spec
          (get-in [:schema :output])
          get-map-keys))

(defn- get-transform-input-keys
  "Extracts required input keys from a transform spec's :schema :input,
   if present. Optional keys are filtered out so the schema-chain
   validator doesn't demand them from upstream producers."
  [transform-spec]
  (some-> transform-spec
          (get-in [:schema :input])
          (get-map-keys {:include-optional? false})))

(defn- schema-chain
  "Walks every path from :start, accumulating the keys each cell's output
   declares, and returns {:errors [...] :requires {cell #{keys}}
   :established {cell #{keys}}}.

   Each error names the cell, the keys it lacks, and the :path that reaches
   it lacking them — per-transition output schemas pass only the matching
   transition's keys along each edge, so one path can fail where another
   holds, and the path is what an author needs to fix the right edge.
   :established is what holds at a cell on EVERY path in: the intersection
   over the paths that reach it. :requires is each cell's required input
   keys (or its input transform's).

   Join nodes validate each member's inputs, then add the union of member
   outputs. When transforms are present, their schemas stand in for the
   cell's."
  [edges-map cells-map joins-map transforms]
  (let [;; Required (non-optional) input keys only. A downstream cell that
        ;; declares `[:k {:optional true} ...]` doesn't force upstream cells
        ;; to produce :k.
        get-input-keys get-required-input-keys
        errors      (atom [])
        requires    (atom {})
        established (atom {})
        note!  (fn [cell-name available-keys]
                 (swap! established update cell-name
                        (fn [prior]
                          (if prior (set/intersection prior available-keys) available-keys))))
        visit  (fn visit [cell-name available-keys path]
                 (when-not (or (some #{cell-name} path)
                               (contains? #{:end :error :halt} cell-name))
                   (let [here (conj path cell-name)]
                     (note! cell-name available-keys)
                     (if-let [join-def (get joins-map cell-name)]
                       ;; A join node — validate member inputs and accumulate
                       ;; the union of outputs
                       (let [member-names (:cells join-def)]
                         (doseq [member member-names]
                           (note! member available-keys)
                           (let [cell       (get cells-map member)
                                 input-keys (get-input-keys cell)
                                 missing    (when input-keys
                                              (set/difference input-keys available-keys))]
                             (swap! requires assoc member (or input-keys #{}))
                             (when (seq missing)
                               (swap! errors conj
                                      {:cell-name      member
                                       :cell-id        (:id cell)
                                       :missing-keys   missing
                                       :available-keys available-keys
                                       :path           here}))))
                         (let [out-keys (build-join-output-keys join-def cells-map)
                               new-keys (into available-keys out-keys)
                               edge-def (get edges-map cell-name)]
                           (if (keyword? edge-def)
                             (visit edge-def new-keys here)
                             (doseq [[_transition target] edge-def]
                               (visit target new-keys here)))))
                       ;; A regular cell
                       (let [cell        (get cells-map cell-name)
                             xf-def      (get transforms cell-name)
                             input-xf    (:input xf-def)
                             effective-input-keys (if input-xf
                                                    (get-transform-input-keys input-xf)
                                                    (get-input-keys cell))
                             missing     (when effective-input-keys
                                           (set/difference effective-input-keys available-keys))]
                         (swap! requires assoc cell-name (or effective-input-keys #{}))
                         (when (seq missing)
                           (swap! errors conj
                                  {:cell-name      cell-name
                                   :cell-id        (:id cell)
                                   :missing-keys   missing
                                   :available-keys available-keys
                                   :path           here}))
                         ;; Traverse edges, using per-transition output keys
                         (let [edge-def (get edges-map cell-name)]
                           (if (keyword? edge-def)
                             (let [out-keys (get-all-output-keys cell)
                                   xf-out-keys (when-let [xf (:output xf-def)]
                                                 (get-transform-output-keys xf))
                                   new-keys (into available-keys
                                                  (concat (or out-keys #{})
                                                          (or xf-out-keys #{})))]
                               (visit edge-def new-keys here))
                             (doseq [[transition target] edge-def]
                               (let [out-keys (get-output-keys-for-transition cell transition)
                                     xf-out-keys (when-let [edge-xf (get xf-def transition)]
                                                   (get-transform-output-keys (:output edge-xf)))
                                     new-keys (into available-keys
                                                    (concat (or out-keys #{})
                                                            (or xf-out-keys #{})))]
                                 (visit target new-keys here))))))))))]
    ;; The :start cell: its declared input is what the driver hands in.
    (let [start-cell       (get cells-map :start)
          start-input-keys (when start-cell (get-input-keys start-cell))
          initial-keys     (or start-input-keys #{})
          edge-def         (get edges-map :start)
          xf-def           (get transforms :start)]
      (note! :start initial-keys)
      (swap! requires assoc :start initial-keys)
      (if (keyword? edge-def)
        (let [out-keys (get-all-output-keys start-cell)
              xf-out-keys (when-let [xf (:output xf-def)]
                            (get-transform-output-keys xf))
              new-keys (into initial-keys
                             (concat (or out-keys #{})
                                     (or xf-out-keys #{})))]
          (visit edge-def new-keys [:start]))
        (doseq [[transition target] edge-def]
          (let [out-keys (get-output-keys-for-transition start-cell transition)
                xf-out-keys (when-let [edge-xf (get xf-def transition)]
                              (get-transform-output-keys (:output edge-xf)))
                new-keys (into initial-keys
                               (concat (or out-keys #{})
                                       (or xf-out-keys #{})))]
            (visit target new-keys [:start])))))
    {:errors @errors :requires @requires :established @established}))

(defn- validate-schema-chain!
  "Throws one exception containing every schema-chain error — see `schema-chain`.
   The message names each cell, its missing keys, and the path that reaches it
   lacking them."
  ([edges-map cells-map joins-map]
   (validate-schema-chain! edges-map cells-map joins-map nil))
  ([edges-map cells-map joins-map transforms]
   (let [{:keys [errors]} (schema-chain edges-map cells-map joins-map transforms)]
     (when (seq errors)
       (let [msg (str "Schema chain error: "
                      (str/join
                       "; "
                       (map (fn [{:keys [cell-name cell-id missing-keys available-keys path]}]
                              (str cell-id " at " cell-name
                                   " requires keys " missing-keys
                                   " but only " available-keys " available"
                                   " on path " path))
                            errors)))]
         (throw (ex-info msg {:errors errors})))))))

(def ^:private join-default-dispatches
  "Default dispatch predicates for join nodes.
   :failure if :mycelium/join-error is present, :done otherwise."
  [[:failure (fn [d] (some? (:mycelium/join-error d)))]
   [:done    (fn [d] (not (:mycelium/join-error d)))]])

(defn- compute-join-dispatches
  "Computes effective dispatches for join nodes, filtering join-default-dispatches
   to only include labels that match existing edge keys. Also appends a :default
   catch-all predicate if the join's edge map contains a :default target.
   Returns a dispatches map keyed by join name."
  [joins-map edges]
  (reduce (fn [acc [join-name _]]
            (let [edge-def (get edges join-name)]
              (if (and (map? edge-def)
                       (not (get acc join-name)))
                (let [edge-keys (set (keys edge-def))
                      filtered  (filterv (fn [[label _]]
                                           (contains? edge-keys label))
                                         join-default-dispatches)
                      ;; Append :default catch-all if edge map has :default target
                      with-default (if (contains? edge-def :default)
                                     (conj (vec filtered) [:default (constantly true)])
                                     filtered)]
                  (if (seq with-default)
                    (assoc acc join-name with-default)
                    acc))
                acc)))
          {}
          joins-map))

;; ===== Graph-level timeout wrapping =====

(defn- validate-timeouts!
  "Validates :timeouts map entries. Each key must be a cell in :cells,
   value must be a positive integer, and the cell must have a :timeout edge."
  [timeouts cells edges]
  (let [cell-names (set (keys cells))]
    (doseq [[cell-name timeout-ms] timeouts]
      (when-not (contains? cell-names cell-name)
        (throw (ex-info (str "timeout references unknown cell " cell-name
                             " — timeout cell must be in :cells")
                        {:cell-name cell-name})))
      (when-not (and (integer? timeout-ms) (pos? timeout-ms))
        (throw (ex-info (str "Timeout for " cell-name " must be a positive integer, got: " timeout-ms)
                        {:cell-name cell-name :timeout timeout-ms})))
      (let [edge-def (get edges cell-name)]
        (when-not (and (map? edge-def) (contains? edge-def :timeout))
          (throw (ex-info (str "Cell " cell-name " has a timeout but no :timeout edge target")
                          {:cell-name cell-name})))))))

(defn- inject-timeout-dispatches
  "For cells with a :timeout edge and a timeout value, auto-injects a
   [:timeout (fn [d] (:mycelium/timeout d))] dispatch predicate.
   Inserted before any :default predicate so timeout takes priority."
  [dispatches-map timeouts edges]
  (if (empty? timeouts)
    dispatches-map
    (reduce (fn [acc [cell-name _timeout-ms]]
              (let [edge-def (get edges cell-name)]
                (if (and (map? edge-def) (contains? edge-def :timeout))
                  (let [dispatch-vec (get acc cell-name [])
                        has-timeout? (some #(= :timeout (first %)) dispatch-vec)]
                    (if has-timeout?
                      acc
                      (let [timeout-pred [:timeout (fn [d] (some? (:mycelium/timeout d)))]
                            ;; Insert first (before user predicates) but before :default
                            {defaults true others false} (group-by #(= :default (first %)) dispatch-vec)]
                        (assoc acc cell-name (vec (concat [timeout-pred] others defaults))))))
                  acc)))
            (or dispatches-map {})
            timeouts)))

(defn- wrap-handler-with-timeout
  "Wraps a cell handler to enforce a graph-level timeout.
   On timeout, returns the original input data with :mycelium/timeout true.
   Works for both sync and async handlers."
  [handler timeout-ms async?]
  (if async?
    ;; Async: deliver to promise, deref with timeout
    (fn [resources data]
      (let [p (promise)]
        (handler resources data
                 (fn [result] (deliver p {:ok result}))
                 (fn [error] (deliver p {:error error})))
        (let [v (deref p timeout-ms ::timed-out)]
          (if (= v ::timed-out)
            (assoc data :mycelium/timeout true)
            (if (:error v)
              (throw (if (instance? Throwable (:error v))
                       (:error v)
                       (ex-info (str (:error v)) {})))
              (:ok v))))))
    ;; Sync: run in future, deref with timeout
    (fn [resources data]
      (let [f (future (handler resources data))
            v (deref f timeout-ms ::timed-out)]
        (if (= v ::timed-out)
          (assoc data :mycelium/timeout true)
          v)))))

(defn- apply-graph-timeouts
  "Wraps handlers for cells that have graph-level timeouts.
   state->cell: {resolved-state-id -> cell-map}
   timeouts: {cell-name -> ms}"
  [state->cell timeouts]
  (if (empty? timeouts)
    state->cell
    (reduce (fn [acc [cell-name timeout-ms]]
              (let [state-id (resolve-state-id cell-name)]
                (if-let [cell (get acc state-id)]
                  (assoc acc state-id
                         (-> cell
                             (update :handler wrap-handler-with-timeout timeout-ms (:async? cell))
                             ;; Timeout wrapper blocks, so the cell becomes sync
                             (dissoc :async?)))
                  acc)))
            state->cell
            timeouts)))

;; ===== Error group expansion =====

(defn- validate-error-groups!
  "Validates :error-groups. Each group's cells must exist in :cells,
   :on-error must reference a cell in :cells, and no cell may appear
   in multiple groups."
  [error-groups cells]
  (let [cell-names (set (keys cells))
        seen (atom {})]
    (doseq [[group-name {:keys [cells on-error]}] error-groups]
      (when-not (contains? cell-names on-error)
        (throw (ex-info (str "error group " group-name " :on-error references nonexistent cell " on-error)
                        {:group group-name :on-error on-error})))
      (doseq [cell-name cells]
        (when-not (contains? cell-names cell-name)
          (throw (ex-info (str "error group " group-name " references nonexistent cell " cell-name)
                          {:group group-name :cell cell-name})))
        (when-let [other-group (get @seen cell-name)]
          (throw (ex-info (str "Cell " cell-name " appears in multiple error groups: "
                               other-group " and " group-name)
                          {:cell cell-name :groups [other-group group-name]})))
        (swap! seen assoc cell-name group-name)))))

(defn- expand-error-group-edges
  "Expands edges for cells in error groups. For cells with unconditional edges,
   converts to map edge adding :on-error target. For cells with map edges,
   adds :on-error entry if not already present."
  [edges error-groups]
  (let [cell->handler (into {}
                        (mapcat (fn [[_ {:keys [cells on-error]}]]
                                  (map (fn [c] [c on-error]) cells)))
                        error-groups)]
    (reduce (fn [acc [cell-name handler-name]]
              (let [edge-def (get acc cell-name)]
                (cond
                  ;; No edge — shouldn't happen (validation catches), skip
                  (nil? edge-def) acc
                  ;; Unconditional edge → convert to map with :on-error
                  (keyword? edge-def)
                  (assoc acc cell-name {:done edge-def :on-error handler-name})
                  ;; Map edge — add :on-error if not present
                  (and (map? edge-def) (not (contains? edge-def :on-error)))
                  (assoc acc cell-name (assoc edge-def :on-error handler-name))
                  ;; Already has :on-error — leave as-is
                  :else acc)))
            edges
            cell->handler)))

(defn- inject-error-group-dispatches
  "For cells in error groups, auto-injects an :on-error dispatch predicate
   that checks for :mycelium/error. Also injects a :done predicate for cells
   whose edges were expanded from unconditional to map."
  [dispatches-map error-groups edges]
  (let [cell->handler (into {}
                        (mapcat (fn [[_ {:keys [cells on-error]}]]
                                  (map (fn [c] [c on-error]) cells)))
                        error-groups)]
    (reduce (fn [acc [cell-name _]]
              (let [dispatch-vec (get acc cell-name [])
                    has-on-error? (some #(= :on-error (first %)) dispatch-vec)
                    error-pred [:on-error (fn [d] (some? (:mycelium/error d)))]]
                (if has-on-error?
                  acc
                  (let [;; If cell had unconditional edge (now expanded to {:done X :on-error Y}),
                        ;; add [:done (constantly true)] if not present
                        edge-def (get edges cell-name)
                        has-done? (some #(= :done (first %)) dispatch-vec)
                        needs-done? (and (map? edge-def) (contains? edge-def :done) (not has-done?))
                        with-done (if needs-done?
                                    (conj (vec dispatch-vec) [:done (constantly true)])
                                    dispatch-vec)
                        ;; Insert :on-error first so it takes priority
                        {defaults true others false} (group-by #(= :default (first %)) with-done)]
                    (assoc acc cell-name (vec (concat [error-pred] others defaults)))))))
            (or dispatches-map {})
            cell->handler)))

(defn- wrap-handler-with-error-catch
  "Wraps a cell handler with try/catch. On error, returns data with
   :mycelium/error {:cell cell-name, :message msg}.
   Handles both sync (2-arity) and async (4-arity) handlers."
  [handler cell-name async? rethrow?]
  (let [make-error (fn [data e]
                     (assoc data :mycelium/error
                            {:cell    cell-name
                             :message (or (ex-message e) (.toString e))}))]
    (if async?
      (fn [resources data callback error-callback]
        (try
          (handler resources data
                   callback
                   (fn [e]
                     (if (control/signal rethrow? e)
                       (error-callback e)
                       (callback (make-error data e)))))
          (catch Throwable e
            (control/rethrow! rethrow? e)
            (callback (make-error data e)))))
      (fn [resources data]
        (try
          (handler resources data)
          (catch Throwable e
            (control/rethrow! rethrow? e)
            (make-error data e)))))))

(defn- apply-error-group-wrapping
  "Wraps handlers of cells in error groups with try/catch error catching."
  [state->cell error-groups rethrow?]
  (if (empty? error-groups)
    state->cell
    (let [grouped-cells (set (mapcat :cells (vals error-groups)))]
      (reduce (fn [acc cell-name]
                (let [state-id (resolve-state-id cell-name)]
                  (if-let [cell (get acc state-id)]
                    (assoc acc state-id
                           (update cell :handler wrap-handler-with-error-catch cell-name (:async? cell) rethrow?))
                    acc)))
              state->cell
              grouped-cells))))

(defn ^:no-doc normalize-workflow
  "Expands workflow shorthand and error groups for validation, compilation, and analysis."
  [raw-workflow]
  (let [workflow (expand-pipeline raw-workflow)
        error-groups (or (:error-groups workflow) {})
        edges (if (seq error-groups)
                (expand-error-group-edges (:edges workflow) error-groups)
                (:edges workflow))
        dispatches (if (seq error-groups)
                     (inject-error-group-dispatches (:dispatches workflow) error-groups edges)
                     (:dispatches workflow))]
    (assoc workflow :edges edges :dispatches dispatches)))

(defn ^:no-doc effective-dispatches
  "Computes dispatch predicates in the same order for compilation and analysis."
  [{:keys [cells edges dispatches joins timeouts]}]
  (let [cell-ids (cells->ids cells)
        timeouts-map (or timeouts {})
        joins-map (or joins {})]
    (merge (merge-default-dispatches
            (inject-default-dispatches
             (inject-timeout-dispatches dispatches timeouts-map edges)
             edges)
            edges cell-ids)
           (compute-join-dispatches joins-map edges))))

;; ===== Constraint validation =====

(defn- path-violation
  [message path]
  {:message message :path path})

(defn- must-follow-cycle-violation
  [{:keys [if then]} cycles]
  (some (fn [{cycle-cells :cycle cells :cells :as witness}]
          (when-not (some #(= then %) cycle-cells)
            (let [unmet-indexes
                  (keep-indexed
                   (fn [index cell-name]
                     (when (and (= if cell-name)
                                (not (some #(= then %) (drop (inc index) cells))))
                       index))
                   cells)]
              (when (seq unmet-indexes)
                {:message (str "Constraint :must-follow violated: " if
                               " can remain without a following " then
                               " on cycle " cycle-cells " reached by " cells)
                 :cycle witness}))))
        cycles))

(defn- check-constraint
  "Checks a single constraint against explored paths and cycles."
  [constraint {:keys [paths cycles]}]
  (let [type (:type constraint)]
    (case type
      :must-follow
      (let [{:keys [if then]} constraint]
        (or (some (fn [{:keys [cells] :as path}]
                    (when (contains? (set cells) if)
                      (let [if-idx (.indexOf ^java.util.List (vec cells) if)
                            after  (set (drop (inc if-idx) cells))]
                        (when-not (contains? after then)
                          (path-violation
                           (str "Constraint :must-follow violated: " if
                                " appears on path " cells " but " then
                                " does not follow it")
                           path)))))
                  paths)
            (must-follow-cycle-violation constraint cycles)))

      :must-precede
      (let [{:keys [cell before]} constraint]
        (some (fn [{:keys [cells] :as path}]
                (when (contains? (set cells) before)
                  (let [before-idx (.indexOf ^java.util.List (vec cells) before)
                        preceding  (set (take before-idx cells))]
                    (when-not (contains? preceding cell)
                      (path-violation
                       (str "Constraint :must-precede violated: " cell
                            " must appear before " before " on path " cells
                            " but does not")
                       path)))))
              paths))

      :never-together
      (let [constraint-cells (set (:cells constraint))]
        (some (fn [{:keys [cells] :as path}]
                (let [cell-set (set cells)
                      overlap  (set/intersection cell-set constraint-cells)]
                  (when (= (count overlap) (count constraint-cells))
                    (path-violation
                     (str "Constraint :never-together violated: "
                          (seq constraint-cells) " all appear on path " cells)
                     path))))
              paths))

      :always-reachable
      (let [target-cell (:cell constraint)
            end-paths   (filter #(= :end (:terminal %)) paths)]
        (when (seq end-paths)
          (some (fn [{:keys [cells] :as path}]
                  (when-not (contains? (set cells) target-cell)
                    (path-violation
                     (str "Constraint :always-reachable violated: " target-cell
                          " does not appear on path " cells " (which reaches :end)")
                     path)))
                end-paths)))

      (throw (ex-info (str "Unknown constraint type: " type)
                      {:constraint constraint})))))

(defn- validate-constraints!
  "Validates all constraints against bounded graph exploration.
   Throws on truncation, the first violation, or an unknown constraint."
  [constraints edges opts]
  (when (seq constraints)
    (let [max-states (or (:constraint-max-states opts) 10000)
          exploration (graph/explore edges {:max-states max-states})]
      (when (:truncated exploration)
        (throw (ex-info (str "Constraint exploration truncated at " max-states
                             " states; increase :constraint-max-states or simplify the graph")
                        {:type :mycelium.constraint/exploration-truncated
                         :max-states max-states
                         :truncated true})))
      (doseq [constraint constraints]
        (when-let [{:keys [message] :as error}
                   (check-constraint constraint exploration)]
          (throw (ex-info message
                          (-> error
                              (dissoc :message)
                              (assoc :constraint constraint)))))))))

(declare validate-transforms!)

(defn validate-workflow
  "Runs all validations on a workflow definition.
   Merges :default-dispatches from cell specs as fallback for cells without explicit dispatches.
   Returns resolved cell specs keyed by workflow cell name for reuse during compilation.
   opts:
     :malli/registry — local Malli registry used to resolve named schemas."
  ([raw-workflow]
   (validate-workflow raw-workflow {}))
  ([raw-workflow opts]
   (let [{:keys [cells edges dispatches joins input-schema] :as workflow}
         (normalize-workflow raw-workflow)
         error-groups (or (:error-groups raw-workflow) {})]
     (validate-cells-exist! cells)
     (when (seq error-groups)
       (validate-error-groups! error-groups cells))
     (validate-default-edges! edges)
     (let [cell-ids        (cells->ids cells)
           resolved        (resolve-cells cell-ids opts)
           joins-map       (or joins {})
           cell-names      (set (keys cell-ids))
           join-names      (set (keys joins-map))
           join-members    (set (mapcat :cells (vals joins-map)))
           edge-cell-names (set/difference cell-names join-members)
           valid-names     (set/union edge-cell-names join-names)]
       (when input-schema
         (v/validate-malli-schema! input-schema "input-schema" opts))
       (when-let [resilience (:resilience raw-workflow)]
         (resilience/validate-resilience! resilience cell-ids))
       (when (seq joins-map)
         (validate-join-defs! joins-map cell-ids edges)
         (validate-join-output-conflicts! joins-map resolved))
       (v/validate-edge-targets! edges valid-names)
       (v/validate-reachability! edges valid-names)
       (v/validate-dispatch-coverage! edges (effective-dispatches workflow))
       (when-let [transforms (:transforms raw-workflow)]
         (validate-transforms! transforms cells edges opts))
       (when-not (:skip-schema-chain? opts)
         (let [resolved-transforms
               (some-> (:transforms raw-workflow)
                       (resolve-transforms opts))]
           (validate-schema-chain!
            edges resolved joins-map resolved-transforms)))
       (when-let [timeouts (:timeouts raw-workflow)]
         (validate-timeouts! timeouts cells edges))
       (when-let [constraints (:constraints raw-workflow)]
         (validate-constraints! constraints edges opts))
       resolved))))

(defn- validate-transform-spec!
  "Validates a single transform spec {:fn f, :schema {:input [...] :output [...]}}."
  [cell-name label spec opts]
  (when-not (and (map? spec) (ifn? (:fn spec)))
    (throw (ex-info (str "Transform " label " on cell " cell-name " must be a function (:fn key required)")
                    {:cell-name cell-name :label label :spec spec})))
  (when-let [schema (:schema spec)]
    (when (:input schema)
      (v/validate-malli-schema!
       (:input schema) (str "Transform " label " on " cell-name " :input") opts))
    (when (:output schema)
      (v/validate-malli-schema!
       (:output schema) (str "Transform " label " on " cell-name " :output") opts))))

(defn- validate-transforms!
  "Validates the :transforms map at compile time.
   Each key must be a valid cell name, edge labels must match the cell's edges,
   and transform specs must have :fn (function) and optional :schema."
  [transforms cells edges opts]
  (let [cell-names (set (keys cells))]
    (doseq [[cell-name transform-def] transforms]
      (when-not (contains? cell-names cell-name)
        (throw (ex-info (str "Transform references nonexistent cell " cell-name)
                        {:cell-name cell-name :valid-cells cell-names})))
      (let [edge-def (get edges cell-name)]
        (if (map? edge-def)
          ;; Branching cell: keys are edge labels or :input
          (doseq [[k v] transform-def]
            (cond
              (= k :input)
              (validate-transform-spec! cell-name :input v opts)

              (contains? edge-def k)
              (do
                (when-not (map? v)
                  (throw (ex-info (str "Transform edge " k " on cell " cell-name
                                       " must be a map with :input/:output keys")
                                  {:cell-name cell-name :label k :value v})))
                (when (:input v)
                  (validate-transform-spec!
                   cell-name (str k " :input") (:input v) opts))
                (when (:output v)
                  (validate-transform-spec!
                   cell-name (str k " :output") (:output v) opts)))

              :else
              (throw (ex-info (str "Transform on cell " cell-name " has invalid edge label " k
                                   ". Valid edges: " (keys edge-def))
                              {:cell-name cell-name :label k :valid-edges (keys edge-def)}))))
          ;; Unconditional cell: keys are :input/:output
          (let [invalid-keys (disj (set (keys transform-def)) :input :output)]
            (when (seq invalid-keys)
              (throw (ex-info (str "Transform on cell " cell-name " has invalid keys " invalid-keys
                                   ". Unconditional cells only support :input and :output")
                              {:cell-name cell-name :invalid-keys invalid-keys})))
            (when (:input transform-def)
              (validate-transform-spec!
               cell-name :input (:input transform-def) opts))
            (when (:output transform-def)
              (validate-transform-spec!
               cell-name :output (:output transform-def) opts))))))))

(defn- build-transform-maps
  "Builds input and output transform lookup maps from the :transforms workflow key.
   Returns {:input {state-id -> fn}, :output {state-id -> fn-or-{transition -> fn}}}."
  [transforms edges]
  (reduce
    (fn [acc [cell-name transform-def]]
      (let [state-id (resolve-state-id cell-name)
            edge-def (get edges cell-name)]
        (if (map? edge-def)
          ;; Branching cell: extract top-level :input and per-edge :output
          (let [input-fn (some-> (:input transform-def) :fn)
                output-map (into {}
                                 (keep (fn [[k v]]
                                         (when (and (not= k :input) (map? v) (:output v))
                                           [k (get-in v [:output :fn])])))
                                 transform-def)]
            (cond-> acc
              input-fn       (assoc-in [:input state-id] input-fn)
              (seq output-map) (assoc-in [:output state-id] output-map)))
          ;; Unconditional cell
          (cond-> acc
            (:input transform-def)  (assoc-in [:input state-id] (get-in transform-def [:input :fn]))
            (:output transform-def) (assoc-in [:output state-id] (get-in transform-def [:output :fn]))))))
    {:input {} :output {}}
    transforms))

;; ===== Workflow-level interceptor matching =====

(defn- glob-match?
  "Simple glob matching: supports * as a wildcard for a single path segment.
   E.g., \"ui/*\" matches \"ui/render-dashboard\" but not \"ui/sub/thing\"."
  [pattern s]
  (let [regex-str (-> pattern
                      (clojure.string/replace "." "\\.")
                      (clojure.string/replace "*" "[^/]*"))
        regex (re-pattern (str "^" regex-str "$"))]
    (some? (re-matches regex s))))

(defn- match-scope
  "Checks if a cell matches an interceptor scope.
   scope can be:
     :all — matches everything
     {:id-match \"ui/*\"} — cell :id matches glob
     {:cells [:x :y]} — cell name is in the list"
  [scope cell-name cell-id]
  (cond
    (= scope :all)
    true

    (and (map? scope) (:id-match scope))
    (glob-match? (:id-match scope) (str (namespace cell-id) "/" (name cell-id)))

    (and (map? scope) (:cells scope))
    (contains? (set (:cells scope)) cell-name)

    :else false))

(def ^:private preserved-mycelium-keys
  "Mycelium keys that survive key propagation (stripped from input, re-attached after merge)."
  #{:mycelium/warnings :mycelium/trace})

(defn- strip-mycelium-keys
  "Removes :mycelium/* keys from a data map for key propagation.
   Preserves keys listed in `preserved-mycelium-keys`."
  [data]
  (into {} (remove (fn [[k _]] (and (keyword? k)
                                     (= "mycelium" (namespace k))
                                     (not (contains? preserved-mycelium-keys k))))) data))

(defn- wrap-handler-with-propagation
  "Wraps a cell handler so that input keys automatically propagate to output.
   Output = (merge (strip-mycelium-keys input) (handler resources input)).
   Handler output takes precedence over input keys.
   Handles both sync (2-arity) and async (4-arity) handlers."
  [handler]
  (fn
    ([resources data]
     (let [result (handler resources data)]
       (merge (strip-mycelium-keys data) result)))
    ([resources data callback error-callback]
     (handler resources data
              (fn [result]
                (callback (merge (strip-mycelium-keys data) result)))
              error-callback))))

(defn- wrap-handler-with-params
  "Wraps a cell handler to inject :mycelium/params into data before invocation.
   Handles both sync (2-arity) and async (4-arity) handlers."
  [handler params]
  (fn
    ([resources data]
     (handler resources (assoc data :mycelium/params params)))
    ([resources data callback error-callback]
     (handler resources (assoc data :mycelium/params params) callback error-callback))))

(defn- apply-interceptor-fns [data fns]
  (reduce #(%2 %1) data fns))

(defn- wrap-handler-with-interceptors
  "Wraps a cell handler with matching workflow-level interceptors.
   Handles both sync (2-arity) and async (4-arity) handlers.
   Interceptors apply in declaration order: first pre runs first, first post runs first."
  [handler matching-interceptors]
  (if (empty? matching-interceptors)
    handler
    (let [pres  (seq (keep :pre matching-interceptors))
          posts (seq (keep :post matching-interceptors))]
      (fn
        ;; Sync: (fn [resources data] -> data)
        ([resources data]
         (let [data'   (if pres (apply-interceptor-fns data pres) data)
               result  (handler resources data')
               result' (if posts (apply-interceptor-fns result posts) result)]
           result'))
        ;; Async: (fn [resources data callback error-callback])
        ([resources data callback error-callback]
         (try
           (let [data' (if pres (apply-interceptor-fns data pres) data)]
             (handler resources data'
                      (fn [result]
                        (try
                          (callback (if posts (apply-interceptor-fns result posts) result))
                          (catch Throwable e
                            (error-callback e))))
                      error-callback))
           (catch Throwable e
             (error-callback e))))))))

(defn- apply-workflow-interceptors
  "For each cell, finds matching interceptors and wraps the handler.
   cells-map: {cell-name -> cell-id}
   interceptors: [{:id :scope :pre :post}]
   Returns updated state->cell map with wrapped handlers."
  [state->cell cells-map interceptors]
  (if (empty? interceptors)
    state->cell
    (reduce (fn [acc [state-id cell]]
              (let [cell-name (some (fn [[cname _]]
                                     (when (= (resolve-state-id cname) state-id)
                                       cname))
                                   cells-map)
                    cell-id   (:id cell)
                    matching  (filterv #(match-scope (:scope %) cell-name cell-id) interceptors)]
                (if (seq matching)
                  (assoc acc state-id
                         (update cell :handler wrap-handler-with-interceptors matching))
                  acc)))
            state->cell
            state->cell)))

;; ===== Compilation =====

(defn compile-workflow
  "Compiles a workflow definition into a Maestro FSM.
   Returns the compiled (ready-to-run) FSM."
  ([workflow] (compile-workflow workflow {}))
  ([raw-workflow opts]
   (let [rethrow? (or (:rethrow? opts) (constantly false))
         {:keys [cells edges dispatches joins] :as workflow}
         (normalize-workflow raw-workflow)
         resolved (validate-workflow workflow opts)
         ;; Expand error groups before other processing.
         error-groups (or (:error-groups workflow) {})
           ;; Normalize cells to {name → cell-id} for compilation
           cell-ids (cells->ids cells)
           cell-params (cells->params cells)
           joins-map (or joins {})
         ;; Determine which cells are consumed by joins
         join-members (set (mapcat :cells (vals joins-map)))
         ;; Merge timeout, default, and join dispatches
         timeouts-map       (or (:timeouts workflow) {})
         effective-dispatches (effective-dispatches workflow)
         ;; Build state->cell map for non-join-member cells
         state->cell (into {}
                           (keep (fn [[cell-name _]]
                                   (when-not (contains? join-members cell-name)
                                     [(resolve-state-id cell-name)
                                      (get resolved cell-name)])))
                           cell-ids)
         ;; Build synthetic join cell specs for state->cell
         join-cell-specs (into {}
                               (map (fn [[join-name join-def]]
                                      (let [handler (build-join-handler
                                                     join-name join-def resolved rethrow?)
                                            in-schema (build-join-input-schema
                                                       join-def resolved)]
                                        [(resolve-state-id join-name)
                                         {:id       (keyword "mycelium.join" (name join-name))
                                          :handler  handler
                                          :schema   {:input  in-schema
                                                     :output :map}
                                          :default-dispatches join-default-dispatches}])))
                               joins-map)
         state->cell (merge state->cell join-cell-specs)
         ;; Pre-compile all Malli schemas so interceptors use compiled objects
         state->cell (schema/pre-compile-schemas state->cell opts)
         ;; Apply params wrapping for parameterized cells
         state->cell (reduce (fn [acc [cell-name params]]
                               (let [state-id (resolve-state-id cell-name)]
                                 (if-let [cell (get acc state-id)]
                                   (assoc acc state-id
                                          (update cell :handler wrap-handler-with-params params))
                                   acc)))
                             state->cell
                             cell-params)
         ;; Apply resilience policies
         resilience-map (:resilience workflow)
         state->cell (if (seq resilience-map)
                       (reduce (fn [acc [cell-name policies]]
                                 (let [state-id (resolve-state-id cell-name)]
                                   (if-let [cell (get acc state-id)]
                                     (assoc acc state-id
                                            (update cell :handler
                                                    resilience/wrap-handler cell-name policies
                                                    {:async? (:async? cell)
                                                     :rethrow? (:rethrow? opts)}))
                                     acc)))
                               state->cell
                               resilience-map)
                       state->cell)
         ;; Apply graph-level timeouts (wraps handlers with timeout logic)
         state->cell (apply-graph-timeouts state->cell timeouts-map)
         ;; Apply error group wrapping (try/catch → :mycelium/error)
         state->cell (apply-error-group-wrapping state->cell error-groups rethrow?)
         ;; Apply workflow-level interceptors (wraps cell handlers)
         wf-interceptors (:interceptors workflow)
         state->cell (apply-workflow-interceptors state->cell cell-ids wf-interceptors)
         ;; Apply key propagation wrapping (merge input → output)
         ;; Enabled by default — aligns runtime with schema chain validator's
         ;; key accumulation assumption. Disable with :propagate-keys? false.
         state->cell (if (not (false? (:propagate-keys? opts)))
                       (into {} (map (fn [[state-id cell]]
                                       [state-id (update cell :handler wrap-handler-with-propagation)]))
                             state->cell)
                       state->cell)
         ;; Build state->names for human-readable trace entries
         state->names (merge
                       (into {}
                             (map (fn [[cell-name _]]
                                    [(resolve-state-id cell-name) cell-name]))
                             cell-ids)
                       (into {}
                             (map (fn [[join-name _]]
                                    [(resolve-state-id join-name) join-name]))
                             joins-map))
         ;; Build Maestro FSM states — non-join-member cells only
         fsm-cell-states (into {}
                               (keep (fn [[cell-name _]]
                                       (when-not (contains? join-members cell-name)
                                         (let [state-id  (resolve-state-id cell-name)
                                               cell      (get state->cell state-id)
                                               edge-def  (get edges cell-name)
                                               dispatch-vec (get effective-dispatches cell-name)]
                                           [state-id
                                            (merge
                                             {:handler    (:handler cell)
                                              :dispatches (compile-edges edge-def dispatch-vec)}
                                             (when (:async? cell)
                                               {:async? true}))]))))
                               cell-ids)
         ;; Build FSM states for joins (use interceptor-wrapped handlers from state->cell)
         fsm-join-states (into {}
                               (map (fn [[join-name _join-def]]
                                      (let [state-id     (resolve-state-id join-name)
                                            join-cell    (get state->cell state-id)
                                            edge-def     (get edges join-name)
                                            dispatch-vec (get effective-dispatches join-name)]
                                        [state-id
                                         {:handler    (:handler join-cell)
                                          :dispatches (compile-edges edge-def dispatch-vec)}])))
                               joins-map)
         fsm-states (merge fsm-cell-states fsm-join-states)
         ;; Build transform maps from :transforms
         transform-maps (when-let [transforms (:transforms workflow)]
                          (build-transform-maps transforms edges))
         ;; Build interceptors — compose custom pre/post with schema interceptors
         schema-opts (-> (select-keys opts [:coerce? :on-trace :validate])
                        (assoc :state->names state->names)
                        (cond->
                          transform-maps (assoc :input-transforms  (:input transform-maps)
                                                :output-transforms (:output transform-maps))))
         schema-pre  (schema/make-pre-interceptor state->cell schema-opts)
         schema-post (schema/make-post-interceptor state->cell state->names schema-opts)
         pre  (if-let [custom-pre (:pre opts)]
                (fn [fsm-state resources]
                  (-> (schema-pre fsm-state resources)
                      (custom-pre resources)))
                schema-pre)
         post (if-let [custom-post (:post opts)]
                (fn [fsm-state resources]
                  (-> (schema-post fsm-state resources)
                      (custom-post resources)))
                schema-post)
         ;; Merge custom on-end / on-error handlers
         spec {:fsm  (merge fsm-states
                            (when-let [on-error (:on-error opts)]
                              {::fsm/error {:handler on-error}})
                            (when-let [on-end (:on-end opts)]
                              {::fsm/end {:handler on-end}}))
               :opts {:pre  pre
                      :post post
                      :rethrow? rethrow?}}
         ;; Static analysis: catch structural issues Maestro can detect
         analysis (fsm/analyze spec)]
     (when (seq (:no-path-to-end analysis))
       (let [names (mapv #(get state->names % %) (:no-path-to-end analysis))]
         (throw (ex-info (str "States with no path to end: " names)
                         {:no-path-to-end names :analysis analysis}))))
     (let [undeclared (keep (fn [[cell-name cell-id]]
                              (when (:undeclared (cell/effects-info cell-id))
                                {:type :undeclared-effects
                                 :cell cell-name
                                 :cell-id cell-id}))
                            cell-ids)]
       (cond-> (fsm/compile spec)
         (seq undeclared) (assoc :mycelium/compile-warnings (vec undeclared)))))))

(defn schema-chain-report
  "Returns schema-chain findings as data without throwing for missing keys:
   {:errors [...] :requires {cell #{keys}} :established {cell #{keys}}}.
   Errors include the path that reaches each cell without its required keys."
  ([workflow-def]
   (schema-chain-report workflow-def {}))
  ([workflow-def opts]
   (let [resolved (validate-workflow workflow-def
                                     (assoc opts :skip-schema-chain? true))
         {:keys [cells edges joins]} (normalize-workflow workflow-def)
         transforms (some-> (:transforms workflow-def) (resolve-transforms opts))]
     (schema-chain edges resolved (or joins {}) transforms))))

(defn workflow-effects
  "Returns cell-name to {:pure true}, {:effects #{...}}, or {:undeclared true}.
   Undeclared cells are not pure."
  [{:keys [cells]}]
  (into {}
        (map (fn [[cell-name cell-ref]]
               [cell-name (cell/effects-info
                           (:id (normalize-cell-ref cell-name cell-ref)))]))
        cells))

# Changelog

## Unreleased

### Runs on jolt

Mycelium now runs on [jolt](https://github.com/jolt-lang/jolt) (Clojure on
Chez Scheme) as well as the JVM.

- Resilience policies are built on
  [warden](https://github.com/jlt-commons/warden), a Clojure port of the
  resilience4j primitives, instead of the resilience4j Java library. The
  `:resilience` configuration, the `:mycelium/resilience-error` map and the
  policy defaults are unchanged. A timed-out handler is now interrupted.
- `org.clojure/spec.alpha` is declared explicitly (jolt does not pull it in
  through `org.clojure/clojure`, and `malli.generator` needs it).
- New aliases: `:jolt` adds jolt-lang/time and jolt-lang/crypto, which
  provide the `java.time` formatters and `MessageDigest` on jolt, and
  `:jolt-test` runs the suite without kaocha: `jolt -M:jolt:jolt-test`.

### Feature: agent CLI (`myc`)

Scoped reads, checked edits, and version-matched skills over EDN manifests —
the manifest is the program database, the CLI is the agent's door into it.

- `myc validate/hash/status/brief/briefs/region/plan/paths/schema/dot` —
  query commands over a manifest file; `status` exits 3 unless all cells
  pass; `--require <ns>` loads handler namespaces. `validate` is strict by
  default like `load-manifest` (`--lenient` to relax). Cell names accept a
  leading colon, so names copied from output work as arguments.
- `myc test <path> <cell> [--input <edn>]` — run one cell in isolation with
  full schema validation and manifest dispatch predicates; prints output,
  matched label and phase-tagged errors; exit 3 on failure.
- `myc refs <path> <cell>` — every reference site for a cell (edges both
  directions, dispatches, joins, regions, constraints, timeouts, resilience,
  error-groups, on-error, pipeline, fragment aliases and exits).
- `myc patch --op <name> ...` — checked structural edits on the manifest
  *as written*: `:fragments`, `:pipeline` and `:schema :inherit` are kept,
  and the result is validated before writing. Ops: `rename-cell` (rewrites
  every reference, including fragment `:as`/`:exits`), `add-cell`
  (`--after` splices into an unconditional edge or `:pipeline`),
  `remove-cell` (`--rewire` retargets incoming references, else it refuses
  and lists them), `set-edge`, `delete-edge`, `set-cell-field` (`--expect`
  guards the current value), `set-dispatches`. Repeated `--op` batches with
  one validation, so a cell can be added and wired in the same patch. The
  write preserves comments and layout — only changed entries are reprinted,
  added entries follow the map's indentation — and is atomic. Ops that
  touch a cell living inside a fragment are refused with a pointer to the
  fragment file. `--expect-hash` guards against stale edits (hash from
  `myc hash`, over the file's own content); `--dry-run` validates without
  writing; `myc patch --op help` lists ops.
- `myc diff <a> <b>` — semantic diff of two manifests (cells per field,
  edges, dispatches, other sections); exit 1 when they differ.
- `myc run <path> --input <edn> [--resources <ns/var>] [--stubs]` — run the
  workflow and print the trace, outcome and data; schema failures and
  handler exceptions are reported with cell and key-diff (exit 3). Refuses
  unregistered cells unless `--stubs` runs them as identity.
- `--json` on every command: `{"ok": bool, "exit": n, ...}` with the
  command's structured fields, or `"error"` + `"data"` on failure.
- `myc skills` lists bundled, version-matched agent docs
  (agent/manifest/cells/testing/patterns) with sizes and descriptions;
  `myc skills get <topic> [--section <id>]` serves one topic or section.
- `bin/myc` launcher works from any directory (paths relative to the caller;
  a local `deps.edn` is merged so `--require` can load app cells) + `:cli`
  alias.
- `load-manifest` now resolves fragment `:ref` paths relative to the manifest
  file (its directory and the directory's parent) in addition to the
  classpath — `myc validate examples/.../user-onboarding.edn` works outside
  an app classpath. New `manifest/expand-manifest` exposes the
  expand-and-validate step for callers holding raw EDN.
- New deps: `rewrite-clj/rewrite-clj` (format-preserving patch writes),
  `org.clojure/data.json`.
- Docs: see `docs/cli.md`.

### Breaking: per-transition output schemas require explicit `[:per-transition ...]` wrapper

Cells whose downstream edge selection depends on the cell's output
declare a different schema per transition. Pre-1.0 the wrapper was
implicit — a plain map whose values were all vectors was inferred
to be per-transition. That heuristic silently misclassified lite
map output schemas whose values happened to be vector schemas
(e.g. `{:user/profile [:maybe :map]}` — every value is a vector,
so it got treated as per-transition with transitions `:user/profile`).

The wrapper is now mandatory:

```clojure
;; Before — implicit, ambiguous
:output {:high [:map [:result [:= :high]]]
         :low  [:map [:result [:= :low]]]}

;; After — explicit
:output [:per-transition {:high [:map [:result [:= :high]]]
                          :low  [:map [:result [:= :low]]]}]
```

Bare map output schemas are now ALWAYS lite-map syntax, never
per-transition. The migration error message includes the exact
rewrite for each cell that needs updating. EDN manifest files
follow the same form.

### Breaking: schemas stored verbatim; `normalize-*` functions removed

Registration no longer rewrites schemas. `(cell/get-cell :id)` returns
the schema exactly as written — a lite map like `{:name :string}` stays
a map and is not converted to `[:map [:name :string]]`. Compilation runs
lite maps through `malli.experimental.lite` itself, so the two dialects
can no longer be mixed: a lite map nested inside a Malli vector form is
invalid Malli and is rejected at compile time.

The custom normalization layer is removed. Three previously public
functions are gone: `normalize-schema`, `normalize-output-schema`, and
`normalize-cell-schema`. Compile raw schema forms with
`compile-schema` / `compile-cell-schemas` instead — both accept a
`:malli/registry` and pass already-compiled schemas through untouched.

### Feature: custom Malli registries

Compilation takes a `:malli/registry` option. Named schemas resolve against
your registry instead of Malli's global one, so you can use namespaced schema
references without touching global state or wrapping every schema in
`m/schema` by hand:

```clojure
(def registry
  (mr/composite-registry
   (m/default-schemas)
   {:app/id      :uuid
    :app/request [:map [:id :app/id]]}))

(myc/pre-compile workflow {:malli/registry registry})
```

One registry at pre-compile covers the whole workflow: cell schemas,
transform schemas, joins, and the workflow input schema. Manifests,
generators, composed workflows, and `invoke-cell` take the same option.
Nothing writes to the global registry, so two workflows in one process can
use different registries and tests stay isolated.

The registry is baked into each schema at compile time. If you use an
`mr/mutable-registry`, changes made after compilation don't reach a compiled
workflow; recompile to pick them up.

Two helpers behind this are now public: `mycelium.schema/compile-schema` and
`mycelium.schema/compile-cell-schemas`. Both compile raw schema forms against
a registry and pass already-compiled schemas through untouched.

### Fix: schema-chain validator honors `{:optional true}` on inputs

A cell that declared `[:k {:optional true} <schema>]` in its input
was previously rejected by `compile-workflow` unless every
upstream cell on the cell's path produced `:k`. The validator now
filters out optional keys when computing a cell's required inputs.

```clojure
;; This now compiles — :b is optional, upstream needn't produce it
(cell/defcell :downstream
  {:input [:map [:a :int] [:b {:optional true} [:maybe :string]]]
   :output [:map [:done :boolean]]}
  ...)
```
### Fix: schemas are stored verbatim; lite maps compile through Malli itself

Registration used to rewrite schemas, treating any map inside a schema vector
as lite syntax. That corrupted ordinary Malli property maps: `[:string {:min 5}]`
became `[:string [:map [:min 5]]]`, which doesn't compile, and the error only
surfaced later at workflow compile time.

The two dialects cannot be mixed: a lite map inside a Malli vector form is
invalid Malli and is rejected at compile time.

### Fix: `validate-manifest` is strict for every arity

The docstring said `:strict?` (require `:on-error` on every cell) defaults
to true, but the default only applied to the one-argument call. Passing any
opts map without `:strict?` silently ran in lenient mode, so
`(validate-manifest m {})` skipped the `:on-error` check entirely. The
default now applies whenever `:strict?` is absent. Pass `{:strict? false}`
explicitly for the lenient behavior.

### Fix: explicit error when a workflow has no `:start` cell

Reachability is BFS-rooted at `:start`, so a workflow whose entry cell is
named anything else reported every cell as `Unreachable cells: #{...}` —
which buries the real cause. `validate-reachability!` now throws
`No start cell: ...` (ex-data `{:missing-start :start, :cells #{...}}`)
before the BFS runs, naming the missing cell and listing the cells that do
exist. This covers `validate-manifest` and `compile-workflow` alike.
`dev/analyze-workflow` (and `mycelium/analyze-workflow`) gain a
`:missing-start true` key in the same situation instead of leaving the
caller to infer it from an all-unreachable report.

### Fix: `validate-manifest` names the unexpanded `:fragments` mistake

`validate-manifest` does not expand `:fragments`, so handing it a raw
manifest that uses them validated the pre-expansion cells and edges and
could report a misleading `Unreachable cells` error. It now throws
`Manifest has unexpanded :fragments [...]` (ex-data
`{:id ..., :fragments [...]}`) pointing at `fragment/expand-all-fragments`
(or `load-manifest`, which expands first).

## 2026-03-07

### Unified Error Inspection

`workflow-error` and `error?` functions for consistent error handling. Instead of checking 6 different `:mycelium/*` keys with different shapes, use one function:

```clojure
(let [result (myc/run-workflow wf resources data opts)]
  (if (myc/error? result)
    (let [{:keys [error-type cell-id message details]} (myc/workflow-error result)]
      (log/error error-type cell-id message))
    (handle-success result)))
```

Error types: `:schema/input`, `:schema/output`, `:handler`, `:resilience/timeout`, `:resilience/circuit-open`, `:resilience/bulkhead-full`, `:resilience/rate-limited`, `:join`, `:timeout`, `:input`. All return a consistent map with `:error-type`, `:message`, and `:details`.

### Live Execution Tracing

`:on-trace` callback for real-time observation of workflow execution. Called after each cell completes with the trace entry (cell name, cell-id, transition, duration, data snapshot, errors). No more `println` in handlers.

```clojure
;; Custom callback
(myc/run-workflow wf resources data
  {:on-trace (fn [entry] (log/info (:cell entry) (:duration-ms entry)))})

;; Built-in logger for REPL debugging
(myc/run-workflow wf resources data {:on-trace (dev/trace-logger)})
```

Also adds `dev/format-trace` to pretty-print a `:mycelium/trace` vector after the fact.

### Auto Key Propagation

Automatic key propagation, enabled by default. Each cell's output is automatically merged with its input — cells only need to return new or changed keys. Eliminates the boilerplate of explicitly passing through all upstream keys in every cell's output and output schema. Disable with `:propagate-keys? false` if needed.

```clojure
;; Before: handler must include ALL keys downstream cells need
(defmethod cell/cell-spec :process/compute-tax [_]
  {:handler (fn [_ data]
              (assoc data :tax (* (:subtotal data) 0.1)))
   :schema {:output [:map [:subtotal :double] [:items :any] [:tax :double]]}})

;; After: handler returns only new/changed keys
(defmethod cell/cell-spec :process/compute-tax [_]
  {:handler (fn [_ data] {:tax (* (:subtotal data) 0.1)})
   :schema {:output [:map [:tax :double]]}})

;; Key propagation is on by default — no opt-in needed
(myc/run-workflow workflow-def resources data)
```

Handler output takes precedence over input keys (explicit override). Internal `:mycelium/*` keys are excluded from propagation. Works with both sync and async cells, and combines with `:coerce? true`. Disable with `{:propagate-keys? false}`.

### Schema Coercion

Automatic numeric type coercion via `:coerce? true` in compilation options. Eliminates `int` vs `double` mismatches — when a cell produces `949.0` (double) but the next cell's schema expects `:int`, coercion converts it automatically. Handles both `double→int` and `int→double`. Non-numeric values still fail validation normally.

```clojure
(myc/run-workflow workflow-def resources data {:coerce? true})

;; Or with pre-compile:
(def compiled (myc/pre-compile workflow-def {:coerce? true}))
```

Fractional values like `949.5` are never silently truncated — only whole-valued doubles (`949.0`) are coerced. Uses Malli's built-in `json-transformer` under the hood. New public functions in `mycelium.schema`: `coerce-input`, `coerce-output`.

### Improved Schema Error Messages

Schema validation errors now include enriched diagnostics:

- **`:failed-keys`** — per-key map showing the actual `:value`, its Java `:type`, and the error `:message`
- **`:cell-path`** — vector of cell names that executed before the failure
- **`:data`** — stripped of `:mycelium/*` internal keys to reduce noise

```clojure
;; Before:
{:cell-id :step-b, :phase :input,
 :errors {:count ["should be an integer"]},
 :data {:count 42.5, :mycelium/trace [...200 lines...]}}

;; After:
{:cell-id :step-b, :phase :input,
 :errors {:count ["should be an integer"]},
 :data {:count 42.5},
 :failed-keys {:count {:value 42.5, :type "java.lang.Double",
                        :message "should be an integer"}},
 :cell-path [:start]}
```

## 2026-03-06

### WorkflowStore Persistence Protocol

Formal persistence layer for halt/resume. `WorkflowStore` protocol with `save-workflow!`, `load-workflow`, `delete-workflow!`, `list-workflows`. Includes an in-memory implementation for dev/testing. Store-aware helpers (`run-with-store`, `resume-with-store`) auto-persist on halt, auto-delete on completion, and reuse session IDs across re-halts.

```clojure
(def s (store/memory-store))
(def halted (store/run-with-store compiled resources data s))
(store/resume-with-store compiled resources (:mycelium/session-id halted) s {:approved true})
```

## 2026-03-05

### Error Groups

Shared error handling across sets of cells. Instead of wiring `:on-error` on every cell, declare a group with a single error handler. The framework injects try/catch at compile time, captures error details in `:mycelium/error`, and routes to the handler. Works with both sync and async cells.

```clojure
{:error-groups {:pipeline {:cells [:fetch :transform]
                            :on-error :err}}}
```

### Region Briefs

Named cell groupings for LLM orchestration. `region-brief` generates a scoped summary of a subgraph: member cells with schemas, internal edges, entry points, and exit points. Purely informational — no runtime behavior change.

```clojure
{:regions {:auth [:parse-request :validate-session]}}

(orch/region-brief manifest :auth)
```

### Graph-Level Timeouts

Declarative timeout routing on edges. Specify a timeout in milliseconds and a `:timeout` edge target — the framework races the cell against the clock and routes to the fallback on expiry. Handlers stay pure with no timeout logic. Distinct from resilience4j time limiters, which produce errors rather than route.

```clojure
{:timeouts {:fetch 5000}
 :edges    {:fetch {:done :process, :timeout :fallback}}}
```

### Compile-Time Path Constraints

Declare structural invariants that are validated against all enumerated workflow paths at compile time. Catches misrouted workflows before they run.

- `:must-follow` — if cell A runs, cell B must appear later on the same path
- `:must-precede` — cell A must appear before cell B on every path containing B
- `:never-together` — cells never appear on the same path
- `:always-reachable` — cell must be reachable from every non-terminal cell

```clojure
{:constraints [{:type :must-follow :if :flag-missing :then :apply-tags}
               {:type :never-together :cells [:manual-review :auto-approve]}]}
```

### Default Transitions

`:default` edge label acts as a catch-all fallback. Auto-generates `(constantly true)` as the last dispatch predicate — a safety net when no other predicate matches. Particularly useful for agent-generated routing logic.

```clojure
{:edges {:start {:success :process, :default :error-handler}}}
```

### Halt/Resume (Human-in-the-Loop)

Workflows can halt mid-execution at designated points and resume later with new input. Workflow state is serializable for persistence across sessions, enabling human review steps, approval gates, and multi-session workflows.

### Parameterized Cells and Resilience Policies

Cells accept runtime parameters, and handlers can be wrapped with resilience4j policies (retry with backoff, circuit breaker, bulkhead, time limiter) declared in the workflow manifest. Policies are applied at compile time — cell handlers stay focused on domain logic.

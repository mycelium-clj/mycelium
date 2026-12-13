# Pavlov-inspired Mycelium Hardening Implementation Plan

> **For agentic workers:** REQUIRED SUB-SKILL: Use superpowers:subagent-driven-development (recommended) or superpowers:executing-plans to implement this plan task-by-task. Steps use checkbox (`- [ ]`) syntax for tracking.

**Goal:** Fix exact transition identity, stale queue/store claims, compiler/analyzer drift, and cycle-blind `:must-follow` constraints with focused regression proof for each fix.

**Architecture:** Maestro retains an optional dispatch label and Mycelium consumes it directly. Queue claims gain unique fencing IDs and workflow sessions gain monotonic versions with conditional writes. Shared normalization and graph traversal mechanisms replace duplicated compiler/analyzer and constraint/dev walkers.

**Tech Stack:** JVM Clojure 1.12, Maestro, Malli, Promesa, Kaocha, tools.deps.

**Spec:** `docs/superpowers/specs/2026-12-13-pavlov-inspired-hardening-design.md`

## Global Constraints

- Work in Mycelium worktree `/Users/yogthos/src/mycelium-clj/mycelium/.worktrees/pavlov-inspired-hardening` on branch `pavlov-inspired-hardening`.
- Create Maestro worktree `/Users/yogthos/src/mycelium-clj/mycelium/.worktrees/maestro` from exactly `279b7284cf10ddaa84c70f4b8878be73114b1622`, on branch `pavlov-inspired-hardening`.
- For each task: write tests, run them and observe the expected failure, implement, and observe focused tests pass before starting the next task.
- Existing two-element Maestro dispatches and inline WorkflowStore operations remain supported; queued claim/store protocols change as specified.
- Do not introduce Pavlov as a dependency, mutable label side channels, or exactly-once claims.
- Do not push either repository without separate approval. Leave unrelated untracked files untouched.
- Use `clojure -Sdeps '{:aliases {:local-maestro {:override-deps {io.github.yogthos/maestro {:local/root "/Users/yogthos/src/mycelium-clj/mycelium/.worktrees/maestro"}}}}}' -M:local-maestro:test ...` for Mycelium tests until the Maestro commit is remotely available.

## Review Focus

- Asynchronous same-target dispatches must retain their own labels even when callbacks arrive on different threads; Task 1 pins this.
- A stale worker using the same worker ID as a newer claim must still be fenced by claim ID; Task 2 pins this.
- Deleting and recreating a session ID must not allow an older expected version to match; Task 2 pins this.
- Analysis must still return `:no-path-to-end` rather than invoking compilation's rejection; Task 3 pins this.
- A cycle containing both `:if` and `:then` must pass eventual-follow, while truncated exploration must not silently pass; Task 4 pins both.

---

### Task 1: Exact Transition Identity

**Files:**
- Modify: `/Users/yogthos/src/mycelium-clj/mycelium/.worktrees/maestro/src/maestro/core.cljc`
- Modify: `/Users/yogthos/src/mycelium-clj/mycelium/.worktrees/maestro/test/maestro/core_test.cljc`
- Modify: `/Users/yogthos/src/mycelium-clj/mycelium/.worktrees/maestro/README.md` if dispatch syntax is documented there
- Create: `test/mycelium/transition_identity_test.clj`
- Modify: `test/mycelium/schema_test.clj`, `error_messages_test.clj`, and `coercion_test.clj` for the post-interceptor signature
- Modify: `src/mycelium/workflow.clj` (`compile-edges`, `build-edge-targets`, `compile-workflow`)
- Modify: `src/mycelium/schema.clj` (`make-post-interceptor`)
- Modify: `deps.edn` with the committed Maestro SHA

**Interfaces:**
- Consumes: existing Maestro `[target predicate]` dispatches.
- Produces: Maestro `[target predicate label]` dispatches and FSM state `:last-transition`; Mycelium post-interceptor transition is the exact selected label or nil. `make-post-interceptor` changes to `[state->cell state->names]` and `[state->cell state->names opts]`.

- [ ] **Step 1: Create the Maestro worktree and verify its baseline**

Run `git -C /Users/yogthos/src/maestro worktree add /Users/yogthos/src/mycelium-clj/mycelium/.worktrees/maestro -b pavlov-inspired-hardening 279b7284cf10ddaa84c70f4b8878be73114b1622`, then `clojure -M:test` in that worktree. Expected: existing Maestro suite passes.

- [ ] **Step 2: Write failing Maestro dispatch-label tests**

Add tests proving a labeled two-branch dispatch to one target records the selected label as `:last-transition`, sync and async; also prove a two-element dispatch records nil. Use a post interceptor to capture the state immediately after selection.

- [ ] **Step 3: Run Maestro tests and observe RED**

Run `clojure -M:test --focus maestro.core-test/<label-test-vars>`. Expected: labeled cases fail because `:last-transition` is absent; existing tests remain green.

- [ ] **Step 4: Implement optional dispatch labels in Maestro**

Keep the selected dispatch entry in `resolve-next-state`, associate its optional third element as `:last-transition` before `post`, and preserve that element through `compile-state-handler`. Update dispatch documentation.

- [ ] **Step 5: Run Maestro tests and commit**

Run the full `clojure -M:test`. Expected: all pass. Commit Maestro with `git add src test README.md` (only paths actually changed) and `git commit -m "Retain selected dispatch labels"`; record the new SHA.

- [ ] **Step 6: Write failing Mycelium same-target regression tests**

In `transition_identity_test.clj`, register a cell whose `:a` and `:b` outputs differ and route both to `:finish`. Assert both inputs succeed and trace labels equal their selected routes. Add separate cases proving per-edge output transforms and output coercion use the selected label, an async callback retains it, and halt/resume continues to the shared target with the correct trace.

- [ ] **Step 7: Run Mycelium transition tests and observe RED**

Run the local-root override test command with `--focus mycelium.transition-identity-test`. Expected: at least the original `:a` case validates as `:b` or records a nil/wrong transition; do not proceed on an unrelated error.

- [ ] **Step 8: Implement Mycelium exact-label consumption**

Emit `[target predicate label]` for map edges, remove target-to-label reverse inference, and read `:last-transition` in the post interceptor. Change `make-post-interceptor` to `[state->cell state->names]` and `[state->cell state->names opts]`, updating its direct test callers. Keep unconditional edges nil-labeled. Update the stale docstrings and set `deps.edn` to the new Maestro SHA.

- [ ] **Step 9: Verify Task 1 and commit Mycelium**

Run the focused transition namespace, then `schema_test`, `transform_test`, `coercion_test`, and `halt_resume_test` using the local-root override. Expected: all pass. Commit the Mycelium source, tests, and dependency update with `git commit -m "Preserve exact workflow transition labels"`.

### Task 2: Fenced Queue Claims and Versioned Resume State

**Files:**
- Modify: `src/mycelium/queue.clj`
- Modify: `src/mycelium/store.clj`
- Modify: `src/mycelium/core.clj` (`start-worker`)
- Modify: `test/mycelium/queue_test.clj`, `store_test.clj`, and `queue_integration_test.clj`
- Create: `test/mycelium/claim_fencing_test.clj`
- Modify: `docs/durable-queues.md` and queue/store references in `docs/quick-reference.md`

**Interfaces:**
- Consumes: Task 1 workflows without changing execution semantics.
- Produces: `claim!` results with `:claim-id`; `heartbeat!`/`claimed?` take `[queue task-id worker-id claim-id]`; `complete!`/`fail!` additionally take their result/error after claim ID. WorkflowStore adds `claim-workflow!`, `save-workflow-if-version!`, and `delete-workflow-if-version!` with the design's version semantics. Worker options use `:resume-claim`, versioned `:resume-save`, and versioned `:resume-delete`.

- [ ] **Step 1: Write failing queue claim-fencing tests**

Assert every claim gets a fresh ID; wrong IDs make heartbeat/claimed?/complete/fail return false and leave state untouched. Reclaim with the same worker ID and prove the old claim ID still cannot complete the new claim. Update existing queue calls to include the claimed ID.

- [ ] **Step 2: Write failing store-version and stale-worker tests**

Cover two successive store claims, stale re-halt save rejection, stale completion delete rejection, tombstoned delete/recreate, and unchanged inline load/save/resume behavior. Worker tests must prove a version conflict performs no stale write and calls fenced `complete!` with `:mycelium/superseded`, not `fail!`; use deterministic claim/store callbacks rather than lease sleeps.

- [ ] **Step 3: Run queue/store tests and observe RED**

Run local-root override Kaocha with focuses `mycelium.queue-test`, `mycelium.store-test`, `mycelium.queue-integration-test`, and `mycelium.claim-fencing-test`. Expected: failures for missing claim-ID arities/store operations and stale behavior.

- [ ] **Step 4: Implement fenced memory-queue claims**

Generate a claim ID on every claim, store it on the claimed task, and require worker ID, claim ID, and live lease for every claim-bound operation. Return booleans indicating whether mutation/check succeeded. Preserve retry, backoff, dead-letter, FIFO, and lease behavior.

- [ ] **Step 5: Implement versioned memory-store claims and worker integration**

Store `{:data ... :version ...}`, make claim and conditional mutations atomic with `swap!`, retain version tombstones, and omit them from `list-workflows`. Use `:resume-claim` in workers; conditionally save re-halts/delete completions, guard with exact queue claim IDs, and settle version conflicts as superseded. `start-worker-with-store` wires the new callbacks; inline store helpers retain their public behavior.

- [ ] **Step 6: Update adapter documentation**

Document the exact new protocol signatures, boolean results, monotonic versions/tombstones, superseded settlement, and the remaining cross-resource non-transaction and idempotency requirements.

- [ ] **Step 7: Verify Task 2 and commit**

Run all four queue/store namespaces plus `halt_resume_test`; expected all pass. Commit with `git commit -m "Fence queued workflow resume state"`.

### Task 3: Shared Compiler/Analyzer Normalization

**Files:**
- Modify: `src/mycelium/workflow.clj` (`expand-pipeline`, error-group/dispatch helpers, `validate-workflow`, `compile-workflow`)
- Modify: `src/mycelium/dev.clj` (`analyze-workflow`)
- Create: `test/mycelium/analysis_parity_test.clj`
- Modify: `test/mycelium/dev_test.clj` only if existing assertions need clarification

**Interfaces:**
- Consumes: existing raw workflow definitions and cell registry.
- Produces: `workflow/normalize-workflow [raw-workflow] -> workflow` and `workflow/effective-dispatches [workflow] -> dispatch-map`, both internal/`^:no-doc`, used by validation, compilation, and analysis.

- [ ] **Step 1: Write failing analysis-parity tests**

Assert analysis marks all cells reachable for a valid pipeline, an error-group handler, a graph-timeout fallback, default dispatches, and a join. Assert valid definitions still compile. Include an invalid-end-path definition whose analysis returns `:no-path-to-end` without calling compiler rejection.

- [ ] **Step 2: Run analysis tests and observe RED**

Run local-root override Kaocha with `--focus mycelium.analysis-parity-test`. Expected: pipeline/error-group reachability failures matching the reviewed reproductions.

- [ ] **Step 3: Extract and reuse normalization**

`normalize-workflow` performs pipeline expansion and error-group edge/dispatch expansion once. `effective-dispatches` applies timeout, default-edge, cell-default, and join dispatches in the compiler's existing order. Use these functions in validation, compilation, and `dev/analyze-workflow`; do not route analysis through public `compile-workflow`.

- [ ] **Step 4: Verify Task 3 and commit**

Run `analysis_parity_test`, `dev_test`, `validation_test`, `workflow_test`, `error_groups_test`, `default_transition_test`, `timeout_test`, and `join_test`. Expected: all pass. Commit with `git commit -m "Share workflow normalization with analysis"`.

### Task 4: Cycle-Aware Constraint Checking

**Files:**
- Create: `src/mycelium/graph.clj`
- Create: `test/mycelium/graph_test.clj`
- Modify: `src/mycelium/dev.clj` (`enumerate-paths`)
- Modify: `src/mycelium/workflow.clj` (replace private path walker and constraint validation)
- Modify: `src/mycelium/core.clj` (document `:constraint-max-states` in execution opts)
- Modify: `test/mycelium/constraints_test.clj`
- Modify: `docs/developing-workflows.md`, `docs/cookbook.md`, and `docs/quick-reference.md`

**Interfaces:**
- Consumes: normalized/raw edge maps and optional join names.
- Produces: `graph/explore [edges opts] -> {:paths ... :cycles ... :truncated ...}` with default `:max-states 10000`; `dev/enumerate-paths` gains an optional opts argument, retains its vector-of-step-maps result, and attaches `:cycles`/`:truncated` metadata. Workflow compilation accepts `:constraint-max-states` (default 10000). Constraint exceptions include path/cycle evidence and fail on truncation.

- [ ] **Step 1: Write failing traversal and cycle-constraint tests**

Pin terminal labeled paths and self-loop/multi-node cycle witnesses. Add `:must-follow` cases for a then-free self-loop, a then-free cycle entered after `:if`, a cycle containing both cells (passes), and existing acyclic behavior. Assert structured evidence and that exceeding `:max-states` produces `:truncated` and cannot silently validate constraints.

- [ ] **Step 2: Run graph/constraint tests and observe RED**

Run local-root override Kaocha with focuses `mycelium.graph-test` and `mycelium.constraints-test`. Expected: missing `graph/explore` and the new cycle assertions fail while existing acyclic cases establish the baseline.

- [ ] **Step 3: Implement shared bounded graph exploration**

Use a breadth-first frontier carrying cell path, labeled steps, and visited-on-this-path. Return terminal paths plus cycle witnesses with full and repeated cycle cell vectors. Count dequeued states against optional `:max-states` (default 10000); if frontier work remains at the limit, set `:truncated true`. Adapt `dev/enumerate-paths` through its optional opts argument without changing its path element shape. Pass `:constraint-max-states` from workflow validation opts into exploration.

- [ ] **Step 4: Implement cycle-aware `:must-follow` validation**

Keep existing checks for terminal paths. For each cycle witness, reject an `:if` with no later `:then` when the repeated cycle contains no `:then`; allow cycles containing both cells. Keep other constraint types on finite-path semantics. Throw a dedicated truncation error with `:max-states`, and include path/cycle data in violations.

- [ ] **Step 5: Update constraint and path documentation**

Document cycle witness shape, eventual-follow behavior, unchanged safety constraints, result metadata, and explicit truncation handling.

- [ ] **Step 6: Verify Task 4 and commit**

Run `graph_test`, `constraints_test`, `dev_test`, and `workflow_test`. Expected: all pass. Commit with `git commit -m "Check workflow follow constraints across cycles"`.

### Task 5: Whole-Branch Verification

**Files:**
- Modify only files required to correct a verified regression from the final checks.

**Interfaces:**
- Consumes: all four completed fixes.
- Produces: verified local branches and an explicit Maestro publication prerequisite if no push is approved.

- [ ] **Step 1: Run both complete suites**

Run Maestro `clojure -M:test`, then Mycelium's full local-root override `clojure ... -M:test`. Expected: zero failures. Any regression returns to its owning task's red/green cycle.

- [ ] **Step 2: Exercise the original scenarios end to end**

Run the same-target workflow for both labels, pipeline/error-group analysis, stale-resume version conflict, and then-free cycle constraint through public APIs. Confirm exact outputs rather than only namespace loading.

- [ ] **Step 3: Inspect final state**

Run `git diff --check`, `git status --short`, and `git log --oneline` in both worktrees; inspect the complete diff for stale target-inference docs, old queue/store signatures, accidental files, and unrelated edits. Do not push without approval. Report that Mycelium's new Maestro git SHA must be published before clean remote dependency resolution.

# Pavlov-inspired Mycelium hardening

## Intent

Apply the lessons from Pavlov's exact event matching, shared transition kernel,
and explicit liveness checks to four reproduced Mycelium weaknesses. Work is
test-first: each fix gets failing regression tests, implementation, and a green
focused test run before the next fix begins.

## Goals

1. Preserve the exact dispatch label when multiple transitions target the same
   state, so output validation, coercion, transforms, and traces agree.
2. Prevent stale queue workers from mutating queue entries after a newer queue
   claim, and prevent stale resume writes after a newer store claim. Store
   ordering begins when a worker atomically claims the persisted session, not
   merely when its queue task is claimed.
3. Make `dev/analyze-workflow` analyze the same normalized graph that the
   compiler validates and runs, including pipelines, error groups, timeouts,
   defaults, and joins.
4. Preserve existing finite-path constraint behavior while reporting
   `:must-follow` obligations that can remain unmet forever in a cycle.
5. Return useful path/cycle evidence and make bounded graph exploration
   explicit rather than silently accepting incomplete constraint results.

## Non-goals

- Do not introduce Pavlov, bthreads, or a general runtime model checker as
  Mycelium dependencies.
- Do not change cell handlers into routing policy or require handlers to return
  `:mycelium/transition`.
- Do not promise exactly-once side effects. Queue leases still require
  idempotent cell handlers, and generic WorkQueue and WorkflowStore backends
  cannot provide a distributed transaction across two independent resources.
- Do not redesign unrelated workflow, queue, or schema APIs.
- Do not push commits without separate approval.

## Approaches considered

### Chosen: full local hardening

Make an additive Maestro dispatch representation change, move Mycelium to the
resulting exact label, add claim IDs to WorkQueue operations, add versioned
resume claims and conditional writes to WorkflowStore, share workflow
normalization, and add cycle-aware constraint exploration.

This fixes the causes rather than hiding ambiguous transitions or relying only
on a check-then-write lease check. The cost is a coordinated Maestro commit and
intentional queue/store protocol changes for adapter authors.

### Backward-compatible subset

Keep existing queue/store protocols and add only `claimed?` checks around resume
writes. This is smaller but leaves stale-store-write and check-then-write races.
Rejected because the selected scope explicitly includes full hardening.

### Mycelium-only ambiguity rejection

Reject same-target transitions when label-specific schemas or transforms make
them ambiguous. This avoids a Maestro change but rejects otherwise meaningful
graphs and still leaves traces without an exact label. Rejected.

## 1. Exact transition identity

### Maestro

Extend dispatch entries from `[target predicate]` to accept an optional third
element, `[target predicate label]`. Existing two-element entries remain valid.
During dispatch resolution, retain the whole selected entry and associate its
label as `:last-transition` in the FSM state before invoking the post
interceptor. Unlabeled dispatches produce nil.

Test both existing unlabeled dispatches and same-target labeled dispatches, for
synchronous and asynchronous execution. Labels are dispatch metadata; predicates
remain pure and no shared mutable label registry is permitted.

### Mycelium

`compile-edges` emits the edge label as the third dispatch element for map
edges. The post interceptor reads `:last-transition` directly instead of
inferring labels through `state->edge-targets`. Remove the reverse target map
from compilation and update docstrings that describe target-based inference.

Regression tests run two different per-transition outputs to the same target,
check both labels and traces, exercise per-edge output transforms and coercion,
and cover halt/resume from such a branch. Tests must demonstrate the old failure
before implementation.

## 2. Fenced queue claims and versioned resume state

### WorkQueue

Every successful `claim!` returns a fresh `:claim-id` in addition to the worker
ID. Claim-bound operations require both IDs:

```clojure
(heartbeat! queue task-id worker-id claim-id)
(claimed?  queue task-id worker-id claim-id)
(complete! queue task-id worker-id claim-id result)
(fail!    queue task-id worker-id claim-id error)
```

A memory-queue operation succeeds only when the task is claimed, both IDs match,
and its lease is live. Replaced or expired claims cannot heartbeat, complete, or
fail a newer claim. The worker captures the claim ID per task and uses it for
heartbeat and completion/failure calls. Update the protocol docs and durable
queue documentation for adapter authors.

### WorkflowStore

The memory store internally keeps `{:data ... :version ...}` per session while
`load-workflow` retains its existing data-only return. Versions are monotonic
for a session ID, including across deletion and recreation. Conditional deletion
retains a tombstone with nil data and an incremented version; `list-workflows`
omits tombstones. This prevents an old writer from matching a recreated session
with the same ID (the ABA case). Add three operations:

```clojure
(claim-workflow! store session-id)
;; atomically increments the version and returns
;; {:data halted-data :version n}, or nil when absent

(save-workflow-if-version! store session-id expected-version data)
;; writes and returns true only if expected-version is current

(delete-workflow-if-version! store session-id expected-version)
;; deletes and returns true only if expected-version is current
```

Unconditional `save-workflow!`, `delete-workflow!`, inline `run-with-store`, and
inline `resume-with-store` remain for non-queue use; unconditional saves and
deletes advance the version. Initial queue halts retain their deterministic,
task-derived session IDs, so two unrelated initial tasks cannot share a session;
their existing queue-claim check remains the ownership guard before `on-halt`.

The queue worker's resume callbacks become a claim/read model: resume-claim
returns the versioned entry, resume-save receives the expected version and new
data, and resume-delete receives the expected version. A false conditional write
means a newer resume claim owns the session, so the stale worker must not retry
or overwrite it. Re-halts conditionally save; successful completion
conditionally deletes. Queue claim checks use the exact claim ID before side
effects and queue completion.

After a version conflict, the worker calls fenced `complete!` with a
`:mycelium/superseded` result rather than `fail!`: it must not create another
retry for work now owned by a newer store claim. If its queue claim is already
stale, this completion is a no-op; if it is still valid, the queue task settles
as superseded instead of dead-lettering or expiring into a retry.

A newer store claim establishes ordering: if it occurs before an old write, the
old write fails; if it occurs after an old write, it reads the newly saved state.
Losing only the queue lease does not by itself invalidate an already-loaded
store version, so a write can still succeed before a replacement claims the
store. This is deliberate last-writer ordering, not exactly-once execution, and
protects store contents without claiming a cross-resource transaction.

Tests cover wrong/expired claim IDs, two successive claims, stale re-halt saves,
stale completion deletes, superseded queue settlement, version conflicts,
session-ID deletion/recreation, normal halt/resume, and existing inline store
behavior. Use deterministic callbacks/queues for stale cases rather than sleeps
where practical.

## 3. Shared compiler/analyzer normalization

Extract internal workflow preparation from `compile-workflow` and
`validate-workflow` into named, reusable steps:

```text
raw workflow
  -> expand-pipeline
  -> expand error-group edges and dispatches
  -> inject timeout/default/join/cell-default dispatches
  -> compiler or analyzer
```

`compile-workflow`, `validate-workflow`, and `dev/analyze-workflow` must use the
same normalized edges and effective-dispatch construction. Analysis may build
handlers without production wrappers, but may not independently reimplement
pipeline or error-group expansion. Do not call public `compile-workflow` from
analysis because compilation intentionally rejects no-path-to-end graphs that
analysis must report.

Regression tests compare successful compilation with analysis for pipelines,
error groups, graph timeouts, default dispatches, and joins. Existing missing
start, unreachable, cycle, and no-path-to-end reports must remain intact.

## 4. Cycle-aware constraint checking

Extract one graph traversal mechanism for the existing two path enumerators.
It returns terminal paths and explicit cycle witnesses with labeled steps:

```clojure
{:paths [{:cells [...] :steps [...] :terminal :end}]
 :cycles [{:cells [...] :steps [...] :cycle [...]}]
 :truncated false}
```

`dev/enumerate-paths` retains its existing vector-of-labeled-steps result. The
constraint validator uses cell paths and cycle witnesses. A `:must-follow`
violation exists when an execution can reach a cycle in which an `:if` occurrence
has no following `:then`, including a then-free cycle reachable after `:if`.
Cycles containing `:then` satisfy eventual follow for occurrences in that cycle.
Other constraint types retain their current finite-path safety semantics.

Violation exceptions include structured path/cycle evidence. Exploration accepts
a state limit; constraint validation fails explicitly on truncation rather than
passing on a partial graph. Document the cycle semantics and the distinction
between safety constraints and this eventual-follow check.

Tests cover self-loops, multi-node cycles, then-free cycles entered after `:if`,
cycles that do contain `:then`, existing acyclic constraints, path/cycle witness
contents, and truncation.

## Dependency and branch strategy

Mycelium work is on `pavlov-inspired-hardening` in its isolated worktree. Create
a same-named Maestro branch from the exact SHA currently required by Mycelium,
`279b7284cf10ddaa84c70f4b8878be73114b1622`, in a separate worktree. Run focused
Mycelium tests with a tools.deps local-root override to that Maestro worktree.
After committing Maestro, update Mycelium's git SHA to the new commit. Clean
network resolution of that SHA requires the Maestro commit to be pushed; request
approval before any push and otherwise report this integration prerequisite.

## Verification sequence

1. Maestro dispatch tests red, then green; Mycelium transition tests red, then
   green using the local Maestro override; commit both increments.
2. Queue/store regression tests red, then green; update docs; commit.
3. Compiler/analyzer parity tests red, then green; commit.
4. Graph/constraint tests red, then green; update docs; commit.
5. Run the complete Maestro and Mycelium suites, inspect both diffs and status,
   and exercise the original same-target and analysis scenarios end to end.

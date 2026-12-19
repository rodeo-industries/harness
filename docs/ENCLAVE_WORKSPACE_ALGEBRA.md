# Enclave, Workspace, and External Effect-Tier Algebra (Agreed Specification — v5)

> **Status:** **Implemented & Verified (Structurally Separate Extension)** — converged after 7 alternating-role rounds (`VERDICT: SATISFIED`) between Optimistic Neon, Adversarial Astra 6.2, Optimistic Astra 6.2, and Adversarial Neon; mechanized as a structurally separate Lean 4 extension (`CordisExt.{EnclaveTypes, EffectGrant, Enclave, WorkspaceTx, SystemRefinement}` + `CordisExtCheck`), implemented as an optional Clojure + sealed SCI 0.8.43 package (`impl/extensions/enclave/`), and verified end-to-end via `proofs/bindings/ext/check` and `clojure -Srepro -M:ext-enclave-test`.
> **Builds on:** [`docs/DEREGISTRATION_ALGEBRA.md`](DEREGISTRATION_ALGEBRA.md) (`CordisHost.{Separation, Drain, Reconcile, Capability, HostRefinement}`).
> **Kernel & core manifest invariants:** `impl/core/src/cordis/core.clj` remains **completely untouched**, `impl/application/deps.edn` adds **zero external Maven dependencies**, and all new Lean proofs, oracle checks, and SCI runtime code live strictly under dedicated extension paths (`proofs/CordisExt/`, `proofs/CordisExtCheck/`, `proofs/bindings/ext/`, `impl/extensions/enclave/`).

---

## 0. Core Architectural Thesis

**The host admits operations, owns executable lifetimes, and publishes immutable views.**
Plugins execute inside a closed-world capability environment with zero ambient JVM authority. A plugin may hold pure data and opaque host-issued references, but **only the host** can turn a reference into a running callback, Enclave state update, Workspace mutation, or External dispatch.

This specification cleanly separates two orthogonal dimensions:
1. **Effect Reversibility Class** (*what happens on detach, abort, or crash*):
   - **`reversible` (Enclave):** Host-owned logical control-plane contributions (entrypoint wiring, owner-partitioned state, dual-endpoint registrations, preview overlays, timer/worker descriptions). Withdrawal denies new work at one linearization point; confirmed quiescence + collection leaves **zero executable residue** from managed host roots without running any plugin-authored cleanup hook.
   - **`workspace` (Durable Domain State — Explicitly "Okay to Not Reverse" on Detach):** Named durable storage under host-enforced roots, offered in **two explicit modes**:
     - **`workspaceDirect`:** Jailed user-visible files, OS locks, and direct SQLite operations that legitimately persist after plugin detach (no false rollback claim; excluded entirely from `workspaceTx`).
     - **`workspaceTx`:** Single-SQLite-decision + host-private immutable content-addressed blobs with SQLite `SAVEPOINT` nesting, per-stage blob reservations, pre-decision opacity/abort omission, and crash-recoverable durable decisions.
   - **`irreversible` (External):** Effects outside the rollback boundary (network/LLM HTTP requests, SSE client writes, desktop display actions, OS subprocess trees). Governed by an immutable-header 5-state durable ledger (`intent`, `cancelledBeforeDispatch`, `dispatchPossible`, `confirmed`, `unknown`), bounded local cancellation, and platform containment.
2. **Scoped Capability Authorization** (*who may invoke which operation on which object in which phase*):
   - Separate from effect class. An authoritative finite host grant table with complete ancestor-chain verification, object-bound export admission, exact `ExecPhase` + `EffectMask` narrowing, and 3-principal dispatch `(caller, callee, targetOwner)`.

---

## 1. Modular Lean 4 Decomposition

Shared IDs (`AppEpoch`, `IncId`, `HostReconcileTxId`, `WsTxId`, `GrantId`, `ExportGenId`, `CallGenId`, `AttemptId`, `ClaimId`, `StageId`, `TypedObjId`), canonical values (`Key`, `Data`, `Wire`), and request/witness types live in a small shared base module, feeding **three independent finite executable algebras** coupled by a **substantive refinement layer** onto existing `CordisHost.{Separation, Drain, Reconcile, HostRefinement}`:

```mermaid
flowchart TB
  Base["CordisHost.EnclaveTypes\n(Shared IDs, Key/KeyWF/floatRank, Data, Wire,\nExecPhase, EffectMask, CanonicalCall)"]
  EG["Algebra 5: CordisHost.EffectGrant\n(HostOpId vs PluginExportId, Grant Table,\nallowsChain, Object-Bound Admit, grantCollectible)"]
  EN["Algebra 6: CordisHost.Enclave\n(Owner-Partitioned Store, Dual Registrations,\nRevDomain OCC, applyPatchLive, PreviewStatus)"]
  WT["Algebra 7: CordisHost.WorkspaceTx\n(Direct vs Tx Workspace, Blob Reservations,\n6-Field Savepoints, ExtHeader/ExtStatus)"]
  SR["CordisHost.SystemRefinement\n(SystemCouplingWF, closePending Latch,\nStaged Slot Replay, Unified Linearization)"]
  Base --> EG
  Base --> EN
  Base --> WT
  EG --> SR
  EN --> SR
  WT --> SR
```

Every Lean structure is finite and executable (`List (K × V)` with canonical unique keys, tagged `Nat` IDs, finite enums, inductive trees — **zero** non-computable `Set`, **zero** infinite functions, **zero** JVM object equality).

---

## 2. Shared Values, Keys & Effect Classification (`CordisHost.EnclaveTypes`)

### 2.1 Canonical `Key`, Numerical `f64Bits` Order, `Data` & `Wire`

```lean
inductive Key where
  | bool    (b : Bool)
  | i64     (n : Int)             -- range-checked: -2^63 ≤ n < 2^63
  | f64Bits (bits : UInt64)       -- canonical finite IEEE-754 (no NaN/±Inf; -0.0 normalized to +0.0)
  | utf8    (s : String)          -- valid Unicode scalar sequence
  | kw      (ns : Option String) (name : String)
  deriving DecidableEq, Repr

def sign64 : UInt64 := 0x8000000000000000
def exp64  : UInt64 := 0x7ff0000000000000

def floatKeyWF (u : UInt64) : Bool :=
  (u &&& exp64) != exp64 && u != sign64

def floatRank (u : UInt64) : UInt64 :=
  if (u &&& sign64) != 0 then ~~~u else u ^^^ sign64
```

- **Total Canonical Key Comparator:** Fixed tag rank `bool(0) < i64(1) < f64Bits(2) < utf8(3) < kw(4)`. Within-tag orders: `false < true`; signed integer order for `i64`; unsigned `compare (floatRank a) (floatRank b)` for `f64Bits` (strictly matching IEEE-754 numerical order including subnormals: `-maxFinite < -2.0 < -1.0 < -minSubnormal < +0.0 < +minSubnormal < +1.0 < +maxFinite`, while keeping `i64 0 ≠ f64Bits 0`); unsigned UTF-8 lexicographic byte order for `utf8`; `(ns, name)` with `none < some` for `kw`.
- **`KeyWF`:** Enforced recursively by every codec and state invariant; duplicate keys are rejected **after** normalization (e.g. `-0.0` → `+0.0`).
- **Proof Obligation (`key_compare_eq`):** On `KeyWF`, `compare a b = .eq ↔ a = b`, and `.lt` is a strict total order on unequal keys agreeing with numerical order within `f64Bits`.

```lean
inductive Data where
  | nil
  | scalar (k : Key)
  | bytes  (bs : ByteArray)
  | vec    (xs : List Data)
  | set    (ks : List Key)           -- canonical unique KeyWF keys
  | map    (kvs : List (Key × Data)) -- canonical unique KeyWF keys
  deriving Repr

inductive Wire where
  | nil
  | scalar      (k : Key)
  | bytes       (bs : ByteArray)
  | vec         (xs : List Wire)
  | set         (ks : List Key)
  | map         (kvs : List (Key × Wire))
  | callableRef (appEpoch : AppEpoch) (refId : CallableId)
  | portRef     (appEpoch : AppEpoch) (refId : PortId)
  deriving Repr
```

- **Boundary vs. Intra-Plugin Discipline:** Inside a plugin's closed-world SCI evaluator, ergonomic pure Clojure idioms (`defn`, multi-arity, destructuring, `loop/recur`, `cond`, `case`, `try/catch`, `assoc-in`, bounded `mapv`/`reduce`) operate normally. At **every boundary** (export calls/results/errors, host ports, queue payloads, Enclave writes, callbacks), the host codec decodes fresh eager values from exact concrete classes, rejects **all metadata** at every node (including keys), rejects raw functions/lazy-seqs/atoms/streams/exceptions/Vars/sorted collections/unknown interfaces, enforces depth/node/width/byte caps, and checks nested `CallableRef`/`PortRef` delivery audiences against the authenticated session table.
- **Durable storage (`Data` only):** SQLite rows, manifests, audit logs, and restart checkpoints accept `Data` only.
- **Stale Wire Ref Inertness:** `CallableRef`/`PortRef` carry zero pointers to executable code (`reachesExec` treats wire refs as leaves). After withdrawal, a surviving plugin's `Data`/`Wire` partition may still hold the inert ID; invocation deterministically denies.

### 2.2 Separate Execution Phase & Effect Mask

```lean
inductive EffectClass where
  | reversible | workspaceDirect | workspaceTx | irreversible
  deriving DecidableEq, Repr

inductive ExecPhase where
  | normal | wiring | workspaceTx | settling
  deriving DecidableEq, Repr

structure EffectMask where
  reversible      : Bool
  workspaceDirect : Bool
  workspaceTx     : Bool
  irreversible    : Bool
  deriving DecidableEq, Repr

def EffectMask.inter (a b : EffectMask) : EffectMask :=
  ⟨a.reversible && b.reversible, a.workspaceDirect && b.workspaceDirect,
   a.workspaceTx && b.workspaceTx, a.irreversible && b.irreversible⟩
```

- **Phase Masks** `(reversible, workspaceDirect, workspaceTx, irreversible)`:
  - `normal = 1111`, `wiring = 1000`, `workspaceTx = 1010`, `settling = 1000`.
  - `settling` additionally requires `callee = Principal.host`, a live `settlementToken`, and membership in a finite **host settlement-opcode catalog**.
  - Host-only `cleanup(ticket, evidence)` transitions (discharging typed obligations such as closing a stream, releasing a quota/blob reservation, or retracting a preview) are authorized by their typed host cleanup-opcode catalog and live ticket, not by plugin `EffectMask`s.

---

## 3. Algebra 5 — Scoped Grants & Object-Bound 3-Principal Dispatch (`CordisHost.EffectGrant`)

### 3.1 Two Operation Namespaces & `CanonicalCall`
- **`HostOpId` (Static Host TCB Catalog):** Fixed enum of host primitives with fixed `EffectClass`, allowed `OpMode`s, canonical target type, and `CanonicalCall` sum constructor containing the resolved target, mode, and **every operand consumed by the adapter** (for SQL: catalog statement ID + typed bindings with characterized affected rows; uncharacterizable dynamic SQL is ineligible for confined exports).
- **`PluginExportId` (Dynamic Plugin Exports):** Identified by `(incId : IncId, exportKey : ExportKey)` with generation `ExportGenId`. Each export generation carries an immutable host-checked `GenSpec` specifying:
  - `argSchema / resSchema`, `envelope : EffectMask`, `targetRule` (`callerOwned` | `serviceOwned` | `explicitTarget`), `requiredEdges : List EdgeId`,
  - `argBinder : GenSpec → AuthCaller → TypedObjId → Wire → Option ExportBinding`,
  - `targetRelation : GenSpec → ExportBinding → CanonicalCall → Bool` (implemented by pattern matching on a finite catalog or closed host-interpreted rule AST — never plugin-supplied predicates).

### 3.2 Authoritative Finite Grant Table & Complete Ancestor-Chain Verification

```lean
inductive Principal where
  | host
  | plugin (incId : IncId)
  deriving DecidableEq, Repr

inductive TargetScope where
  | exact     (obj : TypedObjId)
  | pathRoot  (rootId : RootId) (relComponents : List String)
  | finiteSet (objs : List TypedObjId)
  deriving DecidableEq, Repr

inductive GrantOp where
  | hostOp       (op : HostOpId)
  | pluginExport (incId : IncId) (exportKey : ExportKey)
  deriving DecidableEq, Repr

inductive GrantStatus where | active | withdrawn deriving DecidableEq, Repr

structure Grant where
  id              : GrantId       -- strictly monotonic, never recycled within appEpoch
  appEpoch        : AppEpoch
  issuer          : Principal
  holder          : Principal
  audience        : Principal     -- authenticated exerciser (personal grant: holder = audience)
  op              : GrantOp
  scope           : TargetScope
  modes           : List OpMode
  phases          : List ExecPhase
  expiryTick      : Option Nat    -- none = unbounded
  delegationDepth : Nat
  parentGrant     : Option GrantId
  requiredEdges   : List EdgeId
  status          : GrantStatus
  deriving DecidableEq, Repr

def expiryLE : Option Nat → Option Nat → Bool
  | none,   none   => true
  | none,   some _ => false
  | some _, none   => true
  | some x, some y => decide (x ≤ y)

def unexpired (now : Nat) : Option Nat → Bool
  | none   => true
  | some t => decide (now < t)
```

- **Personal Grants & Issuance Rules:**
  - Root grant (`parentGrant = none`): requires `issuer = .host` and authenticated host issuance.
  - Child grant (`parentGrant = some pid`): requires `pid < child.id`, `authenticatedIssuer = child.issuer = parent.holder = parent.audience`, recipient `child.holder = child.audience`, and `linkOK child parent` (same `appEpoch` and `op`, semantic `scopeSubset child.scope parent.scope`, `child.modes ⊆ parent.modes`, `child.phases ⊆ parent.phases`, `expiryLE child.expiryTick parent.expiryTick`, `child.delegationDepth < parent.delegationDepth`).
- **Complete Ancestor Verification (`allowsChain`):**
  - `rowOK s g q` (checked for **every** node in the chain, **without** checking `holder = q.exerciser`): same `appEpoch`, `g.status = .active`, all plugin principals named in `g` live, `g.op = q.op`, canonical target in `g.scope`, `q.mode ∈ g.modes`, `q.phase ∈ g.phases`, `unexpired s.now g.expiryTick`, and **every `e ∈ g.requiredEdges` live now**.
  - `leafOK s g q := rowOK s g q && g.holder == q.exerciser && g.audience == q.exerciser`.
  - Structural recursion on fuel `leaf.toNat + 1`: `chain` verifies `rowOK` at every node, `linkOK` at every `(child, parent)` link, terminates at a valid `.host` root, and returns the exact path `List GrantId`. `allowsChain` checks `leafOK` on the leaf and runs `chain`.
  - For an export leaf: `q.exerciser = parentFrame.callee`, `op = pluginExport service key`, `child.callee = .plugin service`. For a host-op leaf: `q.exerciser = frame.callee`, `op = hostOp actual.op`.

### 3.3 Object-Bound 3-Principal Dispatch, `Frame`, & Queue Causality

```lean
structure ExportBinding where
  exportGen   : ExportGenId
  caller      : Principal
  callee      : IncId
  publicObj   : TypedObjId
  targetOwner : Principal
  boundArgs   : Data

structure AdmissionWitness where
  epoch    : AppEpoch
  step     : Nat
  frameId  : FrameId
  bindings : List ExportBinding
  actual   : CanonicalCall
  grantIds : List GrantId

structure Frame where
  frameId         : FrameId
  rootId          : IngressId
  caller          : Principal
  callee          : Principal
  targetOwner     : Principal
  phase           : ExecPhase
  mask            : EffectMask
  wsTxId          : Option WsTxId
  settlementToken : Option SettlementToken
  bindings        : List ExportBinding
  grantWitnesses  : List GrantId      -- duplicate-free union of complete grant paths
  callGenPins     : List CallGenId    -- exact transitive executable generation deps
  pins            : List PinId        -- physical RequestPin / admission tickets
  deps            : List IncId        -- ancestor incarnation liveness deps
```

- **Frame Invariants & Host-Only Phase Entry:** `wsTxId.isSome ↔ phase = .workspaceTx` and `settlementToken.isSome ↔ phase = .settling`. Only a host transaction-entry transition from an authorized `.normal` frame may enter `.workspaceTx` (allocating a fresh `WsTxId` and intersecting `mask` with `1010`); nested synchronous enlistment preserves that `WsTxId`. Only host settlement ingress creates `.settling` frames.
- **Two-Step Object-Bound Admission:**
  1. **Export / Callback Entry:** Resolve the live export generation (or active dual-endpoint registration) and verify **all independent authority predicates atomically**:
     - every `e ∈ genSpec.requiredEdges` is live now (independent of `Grant.requiredEdges`),
     - for callbacks: **both** `subscriberInc` and `publisherInc` are live, the authenticated invoking principal matches the registration's invocation audience (distinct from wire-transfer delivery audience), and the registered object restriction holds,
     - `allowsChain` succeeds for the authenticated caller on `(pluginExport service key)`,
     - `argBinder` verifies schema, wire audiences, canonical `publicObj`, `targetRule` against the object's authoritative owner, and equality of object-designating operands; for `explicitTarget`, a current same-object authority witness is required whose complete grant path is added to `frame.grantWitnesses`,
     - preserve `rootId`, `phase`, `wsTxId`, `settlementToken`; set `child.mask := parent.mask ∩ export.envelope` (empty mask valid); append the new `ExportBinding` to `bindings`; atomically reserve `grantWitnesses`, `callGenPins`, and `pins`.
  2. **Primitive Admission (`HostOpId`):** Construct `actual : CanonicalCall` once; verify `hostOpClass actual.op` is allowed by **both** `phaseMask frame.phase` AND `frame.mask`; verify `allowsChain` for `frame.callee` on `(hostOp actual.op)`; verify `targetRelation spec b actual = true` for **every** inherited binding `b ∈ frame.bindings`; execute **exactly `actual`**.
     - *Scope of auxiliary partitions:* A `GenSpec`'s `targetRelation` strictly binds all Workspace, External, and explicit-target operands to `b.publicObj` and `b.boundArgs`, and may explicitly permit `callee`-owned auxiliary `reversible` partitions `(part, callee, key)` (e.g., internal metrics/caches). This guarantees **write confinement** (preventing mutation of any other owner's rows); it does **not** by itself establish cross-tenant confidentiality against a malicious shared service (which requires separate tenant-isolated incarnations or explicit read/release policies).
- **Queue Causality & Post-Commit Delivery Rules:**
  - *Dormant registration* (e.g., wiring installs a callback registration with a delivery envelope) does **not** enqueue work or form a causal execution edge to future independent host publishers. A later host event starts a fresh root with `event.mask ∩ reg.deliveryMask ∩ callback.envelope`.
  - *Plugin-originated enqueue* (from `.normal` or `.wiring` frames) carries the emitting `rootId`, principal, `phase`, `mask`, and `bindings`; dequeue revalidates dependencies and can only narrow `mask` (wiring-originated items stay `.wiring`; neither `wsTxId` nor `settlementToken` may cross a queue).
  - *Post-commit outbox delivery* (from `.workspaceTx`) is **not** a queued `.workspaceTx` frame: an outbox entry stores only validated committed `Data` + catalogued delivery target, becomes eligible only upon outer SQLite `decided`, and is dispatched later by the host as a **fresh `.normal`-phase root** with fresh authorization against the committed payload.

### 3.4 Closed-Subtree Grant Collection (`grantCollectible`)
Let `G(D)` be the least descendant-closed set seeded by grants touching `D` via principal, op, scoped resource dependency, or `requiredEdges` (recorded at withdrawal before erasing those relations):
```lean
grantCollectible(s, D) :=
  (∀ g ∈ G(D), g.status = .withdrawn)
  ∧ (∀ t ∈ outstandingTickets(s), t.grantWitnesses ∩ G(D) = ∅)
  ∧ (∀ g ∉ G(D), g.parentGrant ∉ G(D))
```

### 3.5 Proof Obligations (`CordisHost.EffectGrant`)
1. `grant_step_preserves_wf`: Issuance, attenuation, closed-subtree withdrawal, and `grantCollectible`-guarded collection preserve grant-table well-formedness.
2. `attenuate_sound`: `allowsChain s leaf q = some ids` implies the exact root path is in `ids`, every member satisfies `rowOK s · q`, `leaf` satisfies `leafOK`, and every `(child, parent)` satisfies `linkOK`; ancestor expiry, withdrawal, or edge loss denies the leaf immediately at next admission.
3. `authorized_actual`: Every emitted managed primitive event has an `AdmissionWitness` whose `actual` equals the adapter input, whose grant chains authorize it, and whose every inherited `ExportBinding` satisfies `targetRelation` (coupled with adapter obligation `observedEffects ⊆ catalogEffects actual`).
4. `causal_mask`: Along synchronous calls and plugin-caused queue edges, `EffectMask` only narrows; zero wiring-root causal chains emit workspace or irreversible events; zero enlisted `workspaceTx` frames emit `workspaceDirect` or `irreversible` events.
5. `collect_grant_projection`: Collection remains disabled (`grantCollectible = false`) while **any** outstanding ticket's `grantWitnesses` intersects `G(D)` (including any surviving frame holding an ancestor grant witness `g₁ ← g₂ ← frame`). Once the **last** such ticket releases its witnesses—provided the remaining `grantCollectible` conjuncts (`∀ g ∈ G(D), g.status = .withdrawn` and `∀ g ∉ G(D), g.parentGrant ∉ G(D)`) also hold—`grantCollectible` becomes true and collection removes `G(D)` atomically without breaking `wf`.

---

## 4. Algebra 6 — Enclave Store, Versioned-Domain OCC, Live Patch Fold & Unified Previews (`CordisHost.Enclave`)

### 4.1 Complete Observation-to-Revision Mapping (`RevDomain`)

```lean
inductive RevDomain where
  | graph
  | part         (p : PartId)
  | partsAll
  | regsBus      (b : BusId)
  | regsOwner    (o : IncId)
  | regsAll
  | previewsSlot (k : SlotId)
  | previewsAll
  deriving DecidableEq, Repr

abbrev ReadFootprint := List (RevDomain × Nat)
```

- Define `obs s d` as a canonical finite observation for every domain `d`:
  - `graph`: branch-readable logical cut, slot generation pointers, dependency edges, grant rows, conflict keys, `appPhase`, and `closePending`.
  - `part p`: partition existence + logical `(owner, key) ↦ Data` rows; `partsAll`: existing partition IDs.
  - `regsBus b` / `regsOwner o` / `regsAll`: all matching `DualRegistration` rows including visibility/status.
  - `previewsSlot k` / `previewsAll`: readable `PreviewRecord` rows for slot `k` (or all slots).
- **Universal Revision Update Law:** On every public transition `s → s'`, for every `d : RevDomain`:
  $$\mathsf{rev}'(d) := \mathsf{rev}(d) + (\text{if } \mathsf{obs}(s', d) = \mathsf{obs}(s, d) \text{ then } 0 \text{ else } 1)$$
  *(Stored sparsely with initial `0` and persistent tombstones so recreation never reuses a revision; implementations may update only affected old/new buckets if they prove equivalence to this law.)*

### 4.2 Scoped-Footprint OCC & Live-Store Ordered Patch Fold
- Every branch opens against one immutable snapshot of branch-readable pure state (no live wall-clock, mutable adapter, or raw handle access). Every lookup, miss, predicate, scan, or composed view records the base revisions of **all examined `RevDomain`s** in `ReadFootprint`.
- **Blind & Read-Guarded Patch Semantics (`applyPatchLive`):**
  ```lean
  def applyPatchLive (live : Store) (ops : List PatchOp) : Option Store :=
    ops.foldlM applyOne live
  ```
  where `applyOne` checks the full `(part, owner, key)` precondition against its evolving live accumulator (`insertAbsent` requires `lookup = none`; `replacePresent` and `deletePresent` require `lookup = some old`, distinguishing `none` from `some Data.nil`). Any precondition or invariant failure discards the entire fold and publishes nothing.
- **`commitBranch(b)`:** Atomically validates `appPhase = open ∧ ¬closePending`, sponsor & dependency liveness, object-bound grants for every patch op, exact `∀ (d, r) ∈ b.footprint, rev(d) = r`, and `applyPatchLive live b.ops = some live'` + live invariants, then publishes `live'` and advances affected `RevDomain` revisions in one step.

### 4.3 Single-Winner `PreviewRecord` & Deadlock-Free Lock Order

```lean
inductive PreviewStatus where
  | active
  | accepting  (tx : WsTxId)
  | retracting (reason : RetractReason) -- detach | replace | expire | settling
  | accepted
  | retracted
  deriving DecidableEq, Repr
```

- **Atomic Single-Winner Claim:** All transitions compare `(previewId, generation, expectedStatus)`:
  - `active → accepting tx` checks authority, `baseFingerprint`, non-self-approval, and `¬closePending`, installing the unique decision ticket.
  - `active → retracting reason` (triggered uniformly by **owner detach, replacement, fenced timer expiry, or `BeginSettling`**) removes discovery immediately and installs a unique host cleanup ticket.
  - Either claim removes the generation from active discovery immediately and advances `previewsSlot`. Only the `accepting tx` holder can decide, and **at decision time under the decision fence** (both for durable SQLite commit and for purely in-memory promotion) the host **rechecks exact `(previewId, generation)`, current `baseFingerprint`, current caller authority, owner liveness, and `¬closePending`**. Durable acceptance records `(previewId, gen, txId, accepted)` in the same SQLite commit; an ambiguous commit retains the `accepting tx` claim until authoritative `txId` lookup resolves it. Withdrawal or close fences an undecided accept (`accepting tx → retracting reason` once abort is established); a decided accept transitions only to `accepted` (withdrawal may suppress live activation, never revert the durable decision).
  - `retracting → retracted` requires confirmation of all cleanup obligations; on timeout, the record stays `retracting`, retains its cleanup ticket, and schedules an idempotent retry **outside all publication locks**.
- **Strict Total Lock Order & Suspension Rule (Zero Deadlock):**
  $$\text{SQLite writer reservation} \;<\; \texttt{snapshot} \;<\; \texttt{ResourceManager.lock} \;<\; \texttt{authoring}$$
  *(Same-rank locks acquired in canonical ID order; no code holding `snapshot`, `ResourceManager.lock`, or `authoring` may acquire/await a SQLite writer; while holding an outer SQLite writer reservation, no user callbacks run and no thread may suspend waiting on any party that waits for that writer; timer joins, worker waits, and cleanup retries run outside all locks. Thus `gui-modifier` splits its current authoring-held save into capture/release → private SQLite save → guarded publication.)*

### 4.4 Proof Obligations (`CordisHost.Enclave`)
1. `put_frame`: Authorized `put` on `(p, o, k)` changes no lookup outside `(p, o, *)`; failure changes nothing.
2. `commit_serial`: If validation and `applyPatchLive` succeed at `s`, replaying the branch's deterministic observations against `s` (including its own preceding tentative writes) reproduces the recorded answers and patch with the same public result. **Directional conflict:** if `b` recorded `(d, r)` and an earlier publication changes `obs(d)` (advancing `rev(d) > r`), `b` cannot subsequently commit with that footprint. *(A reading `p` & writing `q` followed by B reading unchanged `p` & writing `p` is validly serializable; competing writes that mutate `obs(d)` on a shared read-set domain `d` cannot both succeed.)*
3. `independent_branch_noninterference`: Modifying domains outside `b.footprint` does not invalidate `b`'s footprint.
4. `blind_insert_single_winner`: With an initially absent key and no intervening delete, at most one of two single-op blind `insertAbsent` branches succeeds.
5. `preview_one_decision` & `lock_wait_acyclic`: Per `(previewId, gen)`, retraction excludes accept decision, durable accept excludes retraction, and stale `baseFingerprint` cannot commit; strictly increasing lock-wait order + no-callback/no-contender-wait-under-writer + no-join-under-lock guarantees deadlock freedom.

---

## 5. Algebra 7 — Two-Mode Workspace, Blob Reservations & External Ledger (`CordisHost.WorkspaceTx`)

### 5.1 Two Explicit Workspace Modes (Strict Exclusion of `workspaceDirect` in `workspaceTx`)
1. **Durable Direct Workspace (`workspaceDirect`):** `ws.fs.read`, `ws.fs.writeDirect`, `ws.fs.atomicMove`, `ws.sql.read`, `ws.sql.writeDirect`, `ws.lock.withLock`. Explicitly *"okay to not reverse"* on detach; jailed via held directory handles & component-relative traversal, secure creation modes, bounded lock acquisition with ticketed release, and DB-level read-only enforcement on read grants.
   - **Strict Enlistment Exclusion (`enlisted_event_class`):** `frame.wsTxId.isSome → hostOpClass op ∉ {workspaceDirect, irreversible}` (excludes direct file/SQL **reads** as well as writes! Reading external data inside `workspaceTx` requires an explicitly imported immutable snapshot bound by identity & digest via a `workspaceTx` op).
2. **Transactional Workspace (`workspaceTx`):** One outer SQLite transaction in one named store + immutable blobs in a host-private managed root governed by committed SQLite manifest rows:
   - **Per-Stage Blob Reservations & Decision/Release Handoff:** Every staged blob receives a fresh `StageId` and durable host-private `Reservation(stageId, txId, digest)` **before** becoming eligible for shared lookup or GC (serialized per digest across reserve/install/unlink).
     - **Decision guard:** A `decided` commit requires BOTH a live `Reservation` AND durable verified blob contents on disk for every new manifest reference.
     - **Release guard:** A reservation may be released **only** after committed manifest reachability is durably visible OR after authoritative abort/rollback (and crash recovery fences abandoned writers and resolves any uncertain SQLite `txId` before releasing reservations).
     ```text
     unlinkAllowed(d) :=
       no committed manifest references d
       ∧ no outstanding Reservation references d
       ∧ no outstanding physical read/install ticket references d
     ```
   - **6-Field Savepoints & Pre-Decision Opacity:** Each savepoint record stores 6 fields: `(sqlName, manifestRoot, obligationRoot, enclaveOverlayRoot, resultRoot, stageIdsAtEntry)`. `ROLLBACK TO k` restores all five private host components alongside SQLite, invalidates all checkpoints newer than `k` (keeping `k` reusable), and transfers suffix-only stage reservations to cleanup (preserving reservations still reachable from the restored prefix). `RELEASE k` removes `k` and its nested checkpoints on both SQLite and the host while merging work and reservations into the parent. Outer abort discards all private roots and returns a fixed host error without staged payload.
   - **Evaluator Environment Sealing (Enlisted Confinement):** During enlisted execution, plugin SCI definition environments (`def`/`defn` bindings) are **sealed and immutable** (zero runtime `def`/`defn` or environment mutation is permitted after wiring), and writes/errors/registrations/overlays/outbox entries remain strictly transaction-private (a reversible primitive without an enlisted overlay denies). Thus a staged `Data` value returned synchronously inside `workspaceTx` can **never** escape into surviving plugin definitions or ordinary Enclave state before `decided`; outbox entries become eligible only upon outer SQLite commit and run later as fresh `.normal`-phase host dispatches.

### 5.2 Immutable-Header 5-State External Ledger (`irreversible`)

```lean
inductive ExtStatus where
  | intent
  | cancelledBeforeDispatch
  | dispatchPossible (claim : ClaimId)
  | confirmed        (ack : Ack)
  | unknown          (why : UnknownReason)
  deriving DecidableEq, Repr

structure ExtHeader where
  attempt : AttemptId
  op      : ExternalOpId
  dest    : DestProfileId
  digest  : RedactedDigest
  idemKey : Option IdempotencyKey
  deriving DecidableEq, Repr

structure ExtRecord where
  header : ExtHeader
  status : ExtStatus
  deriving DecidableEq, Repr
```

- **Durable Single-Claim Dispatch & Claim-Bound Confirmation:** Durable CAS selects one of `intent → cancelledBeforeDispatch` or `intent → dispatchPossible freshClaim`. Only the winning live claimant receives the single-use send capability after durability; recovery never reissues it; `header` is immutable across all updates. The transition `dispatchPossible c → confirmed ack` **explicitly requires** adapter evidence bound to **this exact `claim` `c` and `header`** satisfying `ackOK header ack` (preventing cross-attempt misattribution when two attempts share a destination).
- **Adapter-Specific `ackOK`:** HTTP confirms specified response receipt; process-start confirms supervised process identity; SSE flush confirms local transport write; display confirms compositor action; streams identify acknowledged frame/offset prefix.
- **Exact Recovery Rule:** Recovery preserves `confirmed ack` and `cancelledBeforeDispatch` **unchanged**, maps only records whose **last durable state** is `dispatchPossible` to `unknown` (after fencing the old claimant), and may cancel unclaimed `intent`. Late evidence appends a claim-bound audit entry while `unknown` stays terminal; automatic retry after `unknown` requires a fresh `AttemptId` and endpoint-enforced idempotency on the same `(dest, op, digest, idemKey)`.

### 5.3 Proof Obligations (`CordisHost.WorkspaceTx`)
1. `enlisted_event_class`: Every admitted primitive in an enlisted frame is transaction-private reversible work or a `workspaceTx` op on the enlisted store / bound immutable snapshot.
2. `blob_ready_preserved` & `manifest_blobs_durable` & `rollback_to_prefix`: GC never unlinks any reserved or committed-manifest-reachable digest; every committed manifest reference resolves to durable verified contents; `ROLLBACK TO k` restores SQLite + all five host-private roots identically to checkpoint `k` and invalidates newer checkpoints.
3. `predecision_opacity` (`abort_omission`): Under sealed post-wiring plugin environments, erasing private steps of a pre-decision aborted `workspaceTx` preserves public committed rows, manifests, eligible deliveries, Enclave values/views, and boundary payloads of the same interleaved committed history (preserving all concurrent commits!).
4. `decision_recovery` & `external_recovery`: Every crash prefix resolves deterministically by `txId`; `confirmed ack` is preserved across crashes; `cancelledBeforeDispatch` implies zero adapter entries; each attempt has at most one adapter entry and only claim+header-bound `ackOK` evidence confirms it.

---

## 6. System Composition, Staged Slot Replay & Close Linearization (`CordisHost.SystemRefinement`)

### 6.1 Staged `:transform` Slot-Replay Generations
- Slot generations use `GenKey := (appEpoch, slot, freshSerial)` with status `staged candidateId | published | withdrawn`.
- Replay forces all delayed layers and validation inside a private candidate overlay before publication (old pinned views read already-materialized values; stale delay forcing cannot mutate live generation state).
- One atomic transition validates `(cutRev, slotGen, upstreamGens)` and publishes the completed overlay while withdrawing superseded generations unique to the old publication (discarding the candidate on failure or mismatch).
- Admitted calls pin the exact execution generation closure; collection of a withdrawn generation occurs only when execution, candidate, snapshot, and publication refcounts reach zero.

### 6.2 `closePending` Latch (Resolving Lean vs. Runtime `beginSettling`)
- Introduce distinct wrappers `HostReconcileTxId` (projects to `HostState.activeTx`) and `WsTxId` (SQLite enlistment) — never interchangeable.
- `requestClose` sets `closePending := true` under the coordinator, immediately denies new ordinary admissions, new host reconcile starts, and undecided workspace decisions, advances `graph` revision, and **releases locks** while any in-flight non-close `hostReconcileTx` finishes/aborts/degrades.
- Only `appPhase = .open ∧ closePending = true ∧ hostReconcileTx = none` executes `beginSettling` (installing the close tx + `settlementToken`), preserving `HostRefinement.lean`'s exact guard! Repeated `close!` callers join the same pending close. A `workspaceTx` that won the SQLite commit fence before `closePending` survives; an undecided tx fenced afterward aborts.

### 6.3 Cross-Layer Coupling Invariant (`SystemCouplingWF`) & Theorems
`SystemCouplingWF s` conjoins the 4 local invariants (`EffectGrant.wf`, `Enclave.wf`, `WorkspaceTx.wf`, `HostRefinement.wf`) with six substantive cross-layer relations:
1. **Authority Observation:** Cut, slot generation pointers, discovery, edge liveness, `appPhase`/`closePending`, resolved targets, and `RevDomain` buckets read at admission are projections of the **same** published system state.
2. **Unified Ticket Accounting:** Every strong executable or physical edge belongs to a named root or ticket (`grantWitnesses`, `callGenPins`, `pins`, cleanup tickets); physical tickets resolve to `HostRefinement.RequestPin` multiplicities; `quiet(s, D)` includes `grantCollectible(s, D)` + zero execution/generation/snapshot/physical/cleanup roots for `D` + confirmed retirement evidence.
3. **Enlistment:** Every executable enlisted frame resolves to one live `WorkspaceTx` with matching epoch/store; every stage reservation or obligation has one owning tx or cleanup ticket; terminal transactions have zero executable enlisted frames.
4. **Durable Decision:** Every `decided tx` is witnessed by its unique committed SQLite `txId` row; live convergence is `pendingApply`/`applied`/`degraded` against that exact `txId`.
5. **Single Linearization Point:** Admission linearizes at checked ticket installation, withdrawal at fenced cut publication, branch commit at validation + fold + publication, and durable decision at SQLite commit under the decision fence (live apply is a subsequent guarded transition, never assuming cross-RAM/SQLite atomicity).
6. **Zero-Residue Reachability (`reachesExec`):** `reachesExec` walks strong edges (registries, frames, tickets, queues, candidates, snapshots, obligations); stale `Wire` refs are leaves.

**Composed Proof Obligations (`CordisHost.SystemRefinement`):**
- `system_step_simulates`: `SystemCouplingWF s → SystemStep s e s' → SystemCouplingWF s'` with reflexive-transitive `HostStep` + `cordis.core` kernel projection at the same serial position.
- `replay_atomic` & `gen_drain`: Failed/stale replay preserves the current slot pointer; retired generations deny fresh calls and have zero managed-root reachability after collection.
- `withdraw_no_fresh_admission` & `quiet_collect_zero_residue`: Withdrawal immediately prevents new admission depending on `D`; post-quiescence `collect(D)` removes all contributions, active dependent registrations, closed withdrawn grant subtree `G(D)`, and executable reachability for `D` (scoped to managed host roots & adapter evidence, excluding JVM GC timing, durable Workspace history, user screen, and remote services).

---

## 7. Managed SCI 0.8.43 Runtime, TCB & Nine-Plugin Migration Contracts

### 7.1 Fail-Closed Managed Distribution & Verified Catch-Only SCI 0.8.43 Profile
- `impl/application/deps.edn` stays zero-external-dep (only local `cordis/core`). Managed profiles (`:enclave-inproc`, `:enclave-isolated`) ship in the managed distribution and **fail closed** (`:managed-runtime-unavailable`) if absent on every ingress (load, define, reload, authored EDN/Clojure, boot activation, checkpoint restore). Legacy `default-clojure-evaluator` requires explicit `:unrestricted`.
- **Verified SCI 0.8.43 Catch-Only Profile (exception fragment verified live against cached `sci-0.8.43.jar`):**
  - Pre-eval closed reader, trusted macro lowering, and post-lowering AST validator parse bounded source, reject `#=`, reader tags, metadata/type hints, Java member/static/constructor syntax, `ns`/`in-ns`/`require`/`use`/`refer`, untrusted macro expansion, and runtime `def`/`defn` mutation after wiring, and permit class syntax **exclusively** in the `catch` type slot for `#{Exception java.lang.Exception clojure.lang.ExceptionInfo}`.
  - The sealed SCI context installs a **closed, versioned manifest** (`managed-allowlist`, bound by cryptographic digest at managed-runtime ingress) consisting solely of:
    1. **Core special/exception forms:** `do`, `if`, `let`, `fn`, `loop`, `recur`, `quote`, `try`, `catch`, `finally`, `throw`, `ex-info`, `ex-message`, `ex-data` (and trusted macro-lowered equivalents verified post-lowering),
    2. **Audited bounded stdlib wrappers (`cordis.pure.*`):** Host-supplied eager, size- and step-bounded wrappers for collections, maps, sets, strings, checked arithmetic, and bounded regex (never raw `clojure.core/vec`, `repeat`, `apply`, `reduce`, `re-find`, `eval`, `atom`, `ref`, `agent`, `volatile!`, `read-string`, `add-tap`, `with-redefs`, `alter-var-root`, or `ns-map`), and
    3. **Per-plugin capability port bindings (`cordis.ports.*`):** Only the opaque host port wrappers authorized for that plugin's manifest.
    Every symbol outside this enumerated manifest is rejected by SCI `:allow`; the exact symbol list is frozen in the managed distribution manifest (only the 5-symbol exception fragment has been executed live against `sci-0.8.43.jar` so far). Context sealing preserves SCI's option shapes for the two catch-only classes:
    ```clojure
    (def catch-classes '[java.lang.Exception clojure.lang.ExceptionInfo])
    (def ctx (sci/init {:allow managed-allowlist
                        :classes {'clojure.lang.ExceptionInfo clojure.lang.ExceptionInfo}}))
    (swap! (:env ctx)
           #(-> %
                (update :class->opts select-keys catch-classes)
                (update :raw-classes select-keys catch-classes)
                (assoc :imports '{Exception java.lang.Exception})))
    ```
    Startup asserts exact keys/values on `:class->opts`, `:raw-classes`, and `:imports` before sealing the private context (requiring an upgrade from the current legacy `impl/application/sci-src/cordis/sci_evaluator.clj` context). Catch-local exceptions expose only sanitized accessors (`ex-message`, pure `Data` `ex-data`); the `Wire` codec rejects exception objects.
- **Two Honest Enforcement Profiles:**
  - **`:enclave-inproc` (SCI 0.8.43):** Enforces closed-world capability confinement, zero ambient authority, `Data`/`Wire` confinement, and bounded stdlib wrappers **conditional on** the closed reader, trusted lowering, post-lowering AST validator (`catch_class_confinement`), sealed SCI context, codecs, and audited host adapters (honestly does **not** claim preemptive JVM wall-clock termination of an adversarial spin-loop or single-primitive allocation).
  - **`:enclave-isolated` (OS worker):** Supervised OS worker process with `Wire` IPC, OS resource limits, wall-clock kill deadlines, and platform containment (returns `unknown` where the platform lacks whole-tree containment; rejects unsupported platforms fail-closed).

### 7.2 Nine-Plugin Contracts (Complete, Non-Handwaved)

| Plugin | Enclave (`reversible`) | Workspace (`workspaceTx` / `workspaceDirect`) | External (`irreversible`) |
|---|---|---|---|
| **`llm/events`** | Dual-endpoint registrations tied to bus incarnation + filter + callback audience; host `bus-closed` terminal signal on bus replacement | `workspaceTx`: commits row + durable cursor in caller's SQL tx; subscribe-before-replay + monotonic cursor merge with duplicate suppression | `ext.sse`: byte-bounded SSE queues; overflow/disconnect closes stream and resumes from client cursor |
| **`llm/gui-modifier`** | First-class `PreviewRecord` (`active → accepting \| retracting → accepted \| retracted`) on preview-aware `:desktop/presentation` view + fenced host timer + unified `retractPreview` (detach/replace/expire/settling) | `workspaceTx` (on save/activate): single SQLite commit records `(previewId, gen, txId, accepted)` + manifest following strict lock order (no authoring lock held across SQLite/snapshot!) | Desktop display action + lifecycle notifications (observable, not undone by overlay drop) |
| **`llm/authoring`** | Data-only host-indexed proposal IDs (no approval closures!) binding exact source digest, format, expected rev, requested grants, policy/evaluator digest, proposer, approver; parent detach cascades live children | `workspaceTx` (staged proposals & activation manifests) + `workspaceDirect` (user-visible `.clj` saves under expected-revision & scoped lock) | — |
| **`llm/attachments`** | Owner-scoped quota cell with unique charge IDs (`held → released` conditional transition, never reset across in-flight uploads) | `workspaceTx`: per-stage `Reservation(stageId, txId, digest)` + immutable staged blobs + `uploading → ready → claimed` SQL rows; crash recovery reconciles rows/blobs/accounting | Host-owned upload ingress stream |
| **`llm/runs`** | Owner-scoped active-run registry + leased watcher/executor pins; drain stops watcher admission → joins watchers → cancels runs → drains executor | `workspaceTx`: durable admission + store-allocated monotonic fencing epoch & attempt ID (stale completions update 0 rows) | Provider/tool dispatch via `ExtRecord` (`intent → dispatchPossible → confirmed/unknown`) |
| **`llm/subagents`** | Service-owned job pins with retained parent/root cancellation edges + tree cache | `workspaceTx`: serialized idempotency/depth/budget spawn + unique `(root, child, fence)` permit rows; await atomically parks/releases permit, resume conditionally reacquires on live parent & fence | — |
| **`llm/provider/openai`** | Owner-local modality cache + leased watchdog timer; single terminal-state owner of body close + watchdog cancel | — | `ext.http`: host-resolved credential bound to allowed HTTPS destination (redacted from errors/audit), bounded incremental SSE delivery, JDK 21+ confirmed close |
| **`llm/server-owner`** | Shared-server service pins vs. ephemeral-client lease + cross-app JVM conflict arbiter + host idle/shutdown scheduler | `workspaceDirect`: scoped OS `FileLock` (`ws.lock` with timeout) + atomic `0600` rendezvous file with instance nonce | `ext.process` (bounded JSON stdout handshake + continued pipe drain + unique `owner-eof` stdin controller) + `ext.http` health probe + listener |
| **`rodeo/thread-search`** | Per-store worker arbitration + incarnation/request-ID response fencing; disabled in `workspaceTx` preview unless given an explicit immutable history+index snapshot | `workspaceDirect`: authorized read of history/uploads + explicit durable write to `historyPath + ".search.sqlite3"` and SQLite side files | `ext.process`: managed Node worker with confirmed pending-queue failure, reader join, and containment (`unknown` retains exclusion) |

---

## 8. Differential Conformance & Acceptance Fixture

Executable Lean oracle endpoints (`CordisHostCheck`) and Clojure conformance tests compare decisions, ordered events, `RevDomain` revisions, `targetOwner`, `grantWitnesses`, `callGenPins`, physical pins/tickets, `ExtStatus`, committed manifests, and observer projections at every step, starting with the **Round 1 Combined Counterexample**:
- Admit B's subscription on A's bus → enqueue callback → open branch reading `regsBus` (and a second branch with surviving sponsor, dependencies, grants, and valid patch preconditions reading an unrelated `part`) → withdraw A or B → verify **both** dequeue schedules (withdrawal wins dequeue vs. dequeue wins), `regsBus` branch conflicts while the unrelated `part` branch commits cleanly, `decided` SQLite tx survives while undecided tx aborts with zero deliveries, `closePending` waits cleanly for any in-flight `hostReconcileTx`, collection **refuses** while a surviving frame holds an ancestor grant witness `g₁ ← g₂ ← frame`, and post-release quiescent `collect` removes all executable reachability and closed grant subtrees (including after same-name replacement where old `CallableRef`s stay inert).

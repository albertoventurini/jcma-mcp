# Milestone — Lombok `@SuperBuilder` synthetic members

> **Status:** planned. **Type:** synthetic-member provider extension (rides the existing platform under
> `jcma.synth`; the only new-behaviour code lives in `LombokProvider` + one neutral `TypeContext`
> widening). **How to use this doc:** each task is self-contained and pickable in a fresh session. Read
> "Locked decisions" and the **[OPEN]** before Task 1. Honor the repo's red-pause-green gate per task.

## Context

**The trigger.** After the record chained/var work landed (`docs/record-members-milestone.md`), a QA
re-run on `tiko-trust-rule-engine` (2026-07-12) put the member axis at **in-repo recall 68.3% /
precision 100%**. Digging into the 289 remaining in-repo member misses (and the disjoint
`members·synthetic` partition) showed the residual gap is **not** records and **not** a resolver bug —
it is one unmodeled Lombok feature. Measured on the synthetic partition (the cleanest signal):

| synthetic use | oracle | matched | recall | verdict |
|---|---:|---:|---:|---|
| getters (`get*`/`is*`) | 112 | 99 | **88%** | platform works |
| plain **`@Builder`** fluent-setters | 58 | 58 | **100%** | platform works |
| **`@SuperBuilder`** fluent-setters | ~347 | 0 | **0%** | unmodeled |
| `@SuperBuilder` `builder()` / `build()` / `BuilderImpl` / `ctor(Builder)` | ~180 | ~23 | ~13% | unmodeled |
| constructors / equals·hashCode / `$default$` | 82 | 0 | 0% | tail |

`members·synthetic` overall: **170 / 791 = 21.5%**. Roughly **500 of the 621 misses are
`@SuperBuilder` builder machinery.**

**Root cause is pinned — the platform is sound; one provider branch is missing.** Verified directly:

- **Plain `@Builder` resolves end-to-end, 100%, zero misses** across all 5 `@Builder` builder types on
  the repo (`ServiceValidationEnrichedJpa` 25/25, `MergeConflictsItemRawJpa` 16/16, `RafikiMergeEnrichedJpa`
  4/4, `SgbvServicesValidationEnrichedJpa` 9/9, `MergeConflictEnrichedJpa` 4/4). So `SyntheticAugmentation`
  injection, the moniker bridge, **and JavaSymbolSolver's fluent-chain typing all work.**
- **Every missed builder use is on a `@SuperBuilder` type** (`CountOccurrences`, `ActionJpa`,
  `BaseEventJpa`, `ServiceValidationRawJpa`, …). `@SuperBuilder` (31 types) outnumbers `@Builder` (20) and
  covers every JPA entity — the types tests construct most.
- The cause is explicit in the code: `LombokProvider.addBuilder` fires only for `@Builder`, and the class
  Javadoc pins the v1 simplification *"`@Builder` is type-level only."* `@SuperBuilder` is simply never
  recognised → no builder synthesized → `.builder()`, every fluent setter, `.build()`, `XBuilderImpl`, and
  the `X(XBuilder)` constructor all safe-degrade (precision holds at 100%, recall drops).

**Why the fix is a provider extension, not a resolver change.** jcma already ships the whole two-half
platform: `SyntheticMemberProvider` → `SyntheticMemberRegistry` wired into the index half
(`Indexer.emitSynthetic`) and the resolve half (`SyntheticAugmentation.inject`, which already builds a
nested builder `TYPE` with fluent setters + `build()`). `@SuperBuilder` needs the provider to **emit the
same flat builder shape it already emits for `@Builder`** — with one twist that is the real cost (below).

**Expected payoff.** Closing `@SuperBuilder` recovers ~500 of the ~620 synthetic misses →
`members·synthetic` 21.5% → high-80s (bounded by the getter rate), and clears most of the
Lombok-fingerprinted misses dragging the in-repo `MEMBERREF` number as well. Precision stays 100% by
construction (safe-degrade → resolved; injected nodes carry no source range so no new use-sites).

## Locked decisions — do not relitigate

- **Reuse the provider platform.** All new behaviour lives in `LombokProvider` (recognise `@SuperBuilder`,
  emit its builder). No new subsystem, no new provider class.
- **Model a FLATTENED, NON-GENERIC builder — do not reproduce Lombok's real generic self-type hierarchy.**
  Lombok's `@SuperBuilder` generates `XBuilder<C extends X, B extends XBuilder<C,B>>` + `XBuilderImpl` +
  inheritance. Self-referential generics through a fluent chain are exactly what JavaSymbolSolver chokes
  on. Instead synthesize the **proven-working plain-`@Builder` shape**: a concrete `XBuilder` whose fluent
  setters return `XBuilder`, `build()` returns `X`. Plain `@Builder` is at 100% *because* it is this shape.
- **Only concrete `@SuperBuilder` types get `builder()` / `XBuilderImpl`.** Faithful to Lombok: an
  *abstract* `@SuperBuilder` type (e.g. `ServiceValidationRawJpa`) gets no static `builder()` and no impl —
  you call `.builder()` only on a concrete leaf. This **simplifies** the model: no builder hierarchy to
  mirror; each concrete leaf gets **one flat builder carrying every field up its `@SuperBuilder` chain.**
- **Flatten inherited fields into the leaf's builder.** `@SuperBuilder`'s entire purpose is builder
  inheritance; a leaf's chain calls setters for ancestor fields (`MockServiceValidationRawJpa.builder()
  .occurredAt(...)` — `occurredAt` is 2 levels up). Own-fields-only would resolve almost nothing for these
  deep JPA hierarchies. This flattening is the load-bearing work — see **[OPEN]**.
- **Two-half lock-step is the invariant.** Index and resolve build `TypeContext` independently and must
  synthesize byte-identical members. Any new field on `TypeContext` (supertype info) must be populated
  **symmetrically** by both builders (`Indexer.typeContext` and `SyntheticAugmentation.contextOf`).
- **Provider stays generator-agnostic.** `TypeContext` never names "SuperBuilder" or "Lombok" in core;
  new fields are neutral structural facts (a supertype name / inherited fields / abstract flag).
- **Test-first, red-pause-green per task.** Failing tests + fixture, STOP for confirmation, then implement.
  Full unit suite + `./gradlew nativeCompile` + the native builder-chain smoke green.

## [OPEN] — confirm with the user before Task 2

**How to gather inherited `@SuperBuilder` fields, keeping the two halves in lock-step.** This is the only
hard design choice. Both synthesis paths are **per-compilation-unit** today: `TypeContext` carries one
type's own fields and no `extends` clause. Flattening needs the ancestor chain's fields — cross-type
information neither half has at synthesis time. Options:

- **(A) Resolve-half resolves `extends` via the type solver; index-half folds over persisted `EXTENDS`
  edges (recommended).** Resolve half: at augmentation, resolve the `extends` clause through the
  `CombinedTypeSolver` (available in the resolving engine), recursively pulling ancestor `@SuperBuilder`
  fields. Index half: synthesis currently runs per-type during indexing (the supertype may be unindexed
  yet), so add a **post-index fold pass** that walks the persisted `EXTENDS` edges (the supertypes axis is
  already 96.7% — the edges exist) and re-synthesizes each concrete `@SuperBuilder` leaf's builder with
  ancestor fields folded in. Two mechanisms, one shared field-collection contract; verify they agree.
- **(B) Own-fields-only (cheap, partial).** Ship Task 1's flat builder with only the leaf's own fields.
  Resolves shallow / single-level cases; leaf types that add zero own fields (many mocks) stay at ~0.
  Fallback only if (A) proves too costly.

Recommendation: **(A)**, but Task 1 (own-fields) is built and green first so the inheritance work lands on
a proven base and (B) is the safety net if (A) slips.

## Tasks

### Task 1 — Recognise `@SuperBuilder`; emit a flat own-fields builder (both halves green)
- **`LombokProvider`:** recognise `@SuperBuilder` (simple-name gate + `lombok` import guard, as `@Builder`).
  For a **concrete** `@SuperBuilder` type, emit the same shape as `addBuilder` (nested `XBuilder` `TYPE`
  with `field(T) → XBuilder` per own field + `build() → X`; static `builder() → XBuilder`), **plus**:
  - an `XBuilderImpl` nested `TYPE` (the uses reference it — `ctor(Builder)`/`BuilderImpl#` buckets), and
  - the `X(XBuilder)` constructor (`SyntheticMember.constructor`) that `build()` invokes.
  For an **abstract** `@SuperBuilder` type: emit no `builder()` / impl (faithful; requires knowing
  abstractness — see `TypeContext` note).
- **`TypeContext` (small neutral touch):** add an `isAbstract` flag (structural). Populate symmetrically —
  index `Indexer.typeContext` (from `Outline` modifiers) and resolve `SyntheticAugmentation.contextOf`
  (from AST modifiers).
- **Conflict-skip** unchanged (`existingMembers`): a hand-written `builder()`/`build()` is yielded.
- **Red-first tests:** a standalone `@SuperBuilder` fixture with **own fields only, no inheritance** →
  assert the synthesized member set (index half via `index-dump --symbols`) and that
  `X.builder().field(v).build()` resolves to `XBuilder#field(..)` / `XBuilder#build()` / `X#builder()`
  (resolve half, engine-level + native smoke).

### Task 2 — Inherited-field flattening (the load-bearing part; resolves the deep hierarchies)
- **Implement the [OPEN] decision (A):** collect own + all ancestor `@SuperBuilder` fields for each
  concrete leaf, and emit one flat `XBuilder` carrying setters for the whole set.
  - `TypeContext`: add neutral supertype info (the `extends` name, or a resolved `inheritedFields` list —
    whichever keeps both halves symmetric; prefer resolving inherited fields **upstream** of `TypeContext`
    so the provider stays a pure function of its context).
  - Index half: post-index fold over `EXTENDS` edges. Resolve half: `extends`-chain resolution at
    augmentation. Share the ancestor-field-collection logic; assert byte-identical output.
- **Red-first tests:** the 3-level fixture mirroring tiko (`BaseEventJpa` → `ServiceValidationRawJpa`
  (abstract) → `MockServiceValidationRawJpa` (concrete)) → `Mock.builder().<inherited-field>(v)
  .<own-field>(w).build()` resolves every hop, inherited setters included. **Pause at red.**
- **Simplifications to note (faithful-enough v1):** `@Singular` setters (add/addAll) modelled as a plain
  setter or skipped; `@Builder.Default` ignored (already a documented Lombok-provider simplification);
  `toBuilder = true` (`X#toBuilder()`) added only if it shows in the miss set.

### Task 3 — QA re-run + tail + docs
- **Re-run** `qa/scripts/qa-deps-accuracy.sh ~/Work/tiko-trust-rule-engine`: `members·synthetic` rises
  from 21.5% toward high-80s; in-repo `MEMBERREF` recall rises; **precision stays 100%**; supertypes /
  type-refs / fields / overrides / subtypes **do not move** (regression guard). Refresh `qa/out/*`.
- **Tail (size against the refreshed miss set, don't pre-build):** `X(XBuilder)` ctor uses (mostly fall
  out of Task 1); `equals`/`hashCode`/`toString` (`@Value`/`@EqualsAndHashCode`, ~10 — cheap, mechanical);
  **`$default$*` — recommend treating as out-of-contract** (Lombok-internal static methods an agent never
  navigates to; exclude from the denominator like `TYPEREF_INFERRED` rather than synthesize).
- **Docs:** fold the measured result back here (record actuals per the M0/M1 convention) and update the
  `LombokProvider` class Javadoc (drop *"`@Builder` is type-level only"*).

## Critical files
- `src/main/java/jcma/synth/LombokProvider.java` — recognise `@SuperBuilder`; emit its flat builder +
  impl + `X(XBuilder)` ctor; the inherited-field flattening (the only new-behaviour code).
- `src/main/java/jcma/synth/TypeContext.java` — add `isAbstract` (Task 1) + supertype/inherited-field info
  (Task 2), neutral; both are the core touch.
- `src/main/java/jcma/index/Indexer.java` (`typeContext` ~289, `emitSynthetic` ~320) — index-half
  `TypeContext` + the Task-2 post-index `EXTENDS`-fold pass.
- `src/main/java/jcma/engine/SyntheticAugmentation.java` (`contextOf` ~105, `inject` ~127) — resolve-half
  `TypeContext` + `extends`-chain resolution; `inject` already handles nested `TYPE`/`CONSTRUCTOR`.
- `build.gradle.kts` — extend the native synthetic/record-chain smoke with a `@SuperBuilder` chain.
- `qa/scripts/…`, `qa/out/*` — Task 3 re-run; `$default$` out-of-contract reconciliation if adopted.

## Verification
- **Per task (red-pause-green):** failing tests on the fixtures above, confirmed with the user, then
  green; full unit suite + `./gradlew nativeCompile` + native builder-chain smoke green.
- **End-to-end:** tiko `members·synthetic` recall jumps (21.5% → high-80s target); in-repo member recall
  rises; precision holds at 100%; all other axes unchanged.
- **Regression guard:** plain-`@Builder` (100%) and getter (88%) recall must not drop; record-member
  resolution unchanged; the `-Djcma.synthetic=off` / `JCMA_SYNTHETIC=off` switch disables all providers
  together.

## Open decisions (recommendations; confirm at the noted task)
- **Inherited-field gathering** — see **[OPEN]**. Recommend (A) (resolve `extends` / fold `EXTENDS`),
  after Task 1's own-fields base is green.
- **`$default$*`** — recommend out-of-contract (Task 3), not synthesized.
- **Milestone number.** Same status as the record milestone — a `docs/` feature milestone unless it
  graduates to `milestones/<id>/`.

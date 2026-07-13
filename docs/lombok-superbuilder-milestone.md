# Milestone — Lombok `@SuperBuilder` synthetic members

> **Status:** planned. **Type:** synthetic-member provider extension plus a neutral Tier-1 hierarchy
> widening (rides the existing `jcma.synth` and edge-store platforms; no new persisted segment or resolver
> subsystem). **How to use this doc:** each task is self-contained and pickable in a fresh session. Read
> "Locked decisions" before starting. Honor the repo's red-pause-green gate per task.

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
  deep JPA hierarchies. This flattening is the load-bearing work; the repository-edge design below is
  locked for Task 2.
- **Two-half lock-step is the invariant.** Index and resolve build `TypeContext` independently and must
  synthesize byte-identical members. Any new field on `TypeContext` (supertype info) must be populated
  **symmetrically** by both builders (`Indexer.typeContext` and `SyntheticAugmentation.contextOf`).
- **Core stays generator-agnostic.** `TypeContext` never names "SuperBuilder" or "Lombok"; new fields are
  neutral structural facts (ordered source-ancestor descriptions / abstract flag). `LombokProvider` alone
  decides which ancestors participate in a `@SuperBuilder` chain and how their fields become setters.
- **Task 2 is repository-bounded.** Flatten fields only from ancestors whose source is in the indexed
  codebase. An external/JAR or unresolved ancestor ends collection; fields already collected from nearer
  in-repo ancestors are retained. Do not add classpath or bytecode inspection solely for `@SuperBuilder`.
- **Use the existing edge store, not a type-metadata segment.** Tier 1 emits repository-local `EXTENDS`
  edges into the ordinary per-file `FileIndex`; `LsmStore` persists them through `overlay.log` and
  `edges.seg`. No `type-meta.seg` or `symbols.seg` metadata section is introduced.
- **Tier-1 supertype linking is precision-first.** Link an `extends` clause only when package/import/FQN
  lookup finds one unambiguous repository declaration. Ambiguous or missing targets safe-degrade (no
  Tier-1 edge); Tier 2 may still resolve them semantically later.
- **Hidden builder fields use a v1 leaf-wins rule.** While folding root-to-leaf, a nearer field replaces
  an ancestor field with the same name, regardless of type. Real Lombok retains different-typed overloads,
  but modelling those would widen the existing name+arity conflict contract for a rare edge case.
- **Newly resolvable supertypes are discovered incrementally.** Adding or renaming a type queries the
  existing usage-name index for files mentioning its simple name, reparses those candidates, and retains
  only files whose actual `extends` clause now links to that type.
- **Test-first, red-pause-green per task.** Failing tests + fixture, STOP for confirmation, then implement.
  Full unit suite + `./gradlew nativeCompile` + the native builder-chain smoke green.

## Task-2 design — repository-local `EXTENDS` edges + targeted reparsing

Both synthesis paths are per-compilation-unit today, while flattening needs cross-type facts. Task 2 keeps
the provider pure and uses the existing graph rather than adding a persisted type catalog:

- **Neutral structural seam.** Extend `Outline`/the structural parse result with the direct class
  superclass as written and carry a transient, neutral description of each parsed source type (FQN,
  package/imports, annotations, modifiers, declared fields, file id). Extend `TypeContext` with an ordered
  root-to-parent list of source-ancestor descriptions (annotations + declared fields); it remains AST-free
  and generator-agnostic. `LombokProvider` alone selects the contiguous `@SuperBuilder` suffix and folds
  those fields.
- **Cold index is two-phase.** Parse/extract all files as today, retain their transient type descriptions,
  then link unambiguous repository-local superclass names. Emit `EXTENDS` edges and fold ancestor fields
  root-to-leaf before final synthetic-member emission and `LsmStore.applyEdit`. This adds no second full
  parse, JavaSymbolSolver pass, or new persisted segment.
- **Incremental invalidation uses the graph.** Before replacing a changed/deleted file, walk the existing
  reverse `EXTENDS` closure from its declared types. Reparse those descendant files and the ancestor source
  files needed to rebuild their contexts, caching each parse within the run. A changed leaf's newly linked
  ancestor chain is collected from its new parse. For added/renamed types, query usage-name candidates as
  locked above so formerly unresolved `extends` clauses are reconsidered. Re-emit complete `FileIndex`
  records; do not patch individual synthetic symbols.
- **Resolve half mirrors the same contract.** `SyntheticAugmentation` resolves the direct `extends` chain
  only while each declaration maps back to indexed project source, converts each source declaration to the
  same neutral type description, and populates the ordered ancestor list. Stop structural collection safely
  on a cycle, ambiguity, missing source AST, or external/JAR type; the provider stops Lombok field folding
  at the first non-`@SuperBuilder` ancestor.
- **Edge coexistence.** Tier-2 hierarchy resolution must not append a duplicate location-less `EXTENDS`
  edge when the identical `(src, dst, EXTENDS)` edge already came from Tier 1. A later semantic Tier-2 edge
  may coexist only when Tier 1 deliberately emitted none; Tier 1 never guesses an ambiguous target.
- **Shared fold contract.** Traverse only the contiguous `@SuperBuilder` source chain, root-to-leaf; ignore
  static fields. Maintain insertion order with a name-keyed map; on a duplicate, remove the old entry and
  insert the nearer declaration so the winning field occupies its leaf-relative position. Append the
  leaf's own fields last under the same rule. Guard structural traversal with visited type monikers, and
  assert that index and resolve contexts produce identical `SyntheticMember` trees.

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
- **Implement the repository-edge design above:** collect inherited + own fields for each concrete leaf
  and emit one flat `XBuilder` carrying the whole contiguous in-repo `@SuperBuilder` chain.
  - Structural/index half: extract direct superclass text, perform the cold two-phase link/fold, emit
    unambiguous repository-local Tier-1 `EXTENDS` edges, and add reverse-edge/candidate-based incremental
    invalidation with targeted reparsing.
  - Resolve half: walk only source-backed resolved ancestors and populate the same neutral inherited-field
    input. Assert byte-identical provider output for equivalent contexts.
  - Provider: generate inherited setters before own setters using leaf-wins-by-name; all existing
    conflict-skip and flat/non-generic builder rules remain unchanged.
- **Red-first tests:** the 3-level fixture mirroring tiko (`BaseEventJpa` → `ServiceValidationRawJpa`
  (abstract) → `MockServiceValidationRawJpa` (concrete)) → `Mock.builder().<inherited-field>(v)
  .<own-field>(w).build()` resolves every hop, inherited setters included. Add index assertions for both
  Tier-1 `EXTENDS` edges and the inherited synthetic setters, plus an explicit index/resolve member-tree
  equality assertion. **Pause at red.**
- **Incremental tests:** changing/removing an ancestor field removes/retypes the leaf setter; adding or
  renaming a base type repairs a formerly unresolved candidate `extends` edge; unrelated edits do not
  reparse descendants. Ambiguous same-simple-name bases emit no Tier-1 edge. A hidden same-name leaf field
  wins. An external/unresolved ancestor stops the fold without failing or inventing a setter.
- **Simplifications to note (faithful-enough v1):** `@Singular` setters (add/addAll) modelled as a plain
  setter or skipped; `@Builder.Default` ignored (already a documented Lombok-provider simplification);
  `toBuilder = true` (`X#toBuilder()`) added only if it shows in the miss set; different-typed hidden fields
  do not produce overloads (leaf wins); external/JAR ancestors are out of scope.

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
  impl + `X(XBuilder)` ctor; select and flatten the neutral ancestor descriptions for Task 2.
- `src/main/java/jcma/synth/TypeContext.java` — add `isAbstract` (Task 1) + ordered neutral source-ancestor
  descriptions (Task 2); both are populated symmetrically.
- `src/main/java/jcma/index/Indexer.java` (`typeContext` ~289, `emitSynthetic` ~320) — two-phase cold
  synthesis, Tier-1 `EXTENDS` emission, and the hierarchy-aware targeted-reparse seam used by incremental
  indexing.
- `src/main/java/jcma/engine/SyntheticAugmentation.java` (`contextOf` ~105, `inject` ~127) — resolve-half
  source-backed `extends`-chain collection; `inject` already handles nested `TYPE`/`CONSTRUCTOR`.
- `src/main/java/jcma/engine/Outline.java` / `StructuralParser.java` — neutral direct-superclass extraction;
  no symbol solving or external-classpath inspection.
- `src/main/java/jcma/workspace/Reconciler.java` — reverse-`EXTENDS` invalidation and usage-name candidate
  expansion before applying complete replacement file slices.
- `build.gradle.kts` — extend the native synthetic/record-chain smoke with a `@SuperBuilder` chain.
- `qa/scripts/…`, `qa/out/*` — Task 3 re-run; `$default$` out-of-contract reconciliation if adopted.

## Verification
- **Per task (red-pause-green):** failing tests on the fixtures above, confirmed with the user, then
  green; full unit suite + `./gradlew nativeCompile` + native builder-chain smoke green.
- **Task-2 structural/incremental:** cold index contains the two repository-local `EXTENDS` edges and the
  leaf builder's inherited setters; warm ancestor edits update all affected leaf builders and no unrelated
  files; ambiguous/external ancestors safe-degrade; Tier-2 warming creates no duplicate hierarchy edge.
- **End-to-end:** tiko `members·synthetic` recall jumps (21.5% → high-80s target); in-repo member recall
  rises; precision holds at 100%; all other axes unchanged.
- **Regression guard:** plain-`@Builder` (100%) and getter (88%) recall must not drop; record-member
  resolution unchanged; the `-Djcma.synthetic=off` / `JCMA_SYNTHETIC=off` switch disables all providers
  together.

## Remaining open decisions (Task 3 only)
- **`$default$*`** — recommend out-of-contract (Task 3), not synthesized.
- **Milestone number.** Same status as the record milestone — a `docs/` feature milestone unless it
  graduates to `milestones/<id>/`.

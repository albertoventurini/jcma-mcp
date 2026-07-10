# Milestone — Record implicit members (accessors + canonical constructor)

> **Status:** planned. **Type:** core resolution (rides the existing synthetic-member platform under
> `jcma.synth`). **How to use this doc:** each task is self-contained and pickable in a fresh session —
> point a new agent at this file and a task number. Read the "Locked decisions" and the one **[OPEN]**
> before touching Task 1.

## Context

**The trigger.** The full-navigation-axis QA harness (`docs/qa-navigation-axes-milestone.md`), run
against `tiko-trust-rule-engine`, surfaced exactly **one** genuine non-Lombok gap after Lombok and
oracle artifacts are stripped out: **jcma does not resolve member references to a Java record's
implicit members.** Measured, member-reference axis, in-repo partition (jcma's headline correctness
signal): **55.2% recall**, ~216 genuine misses — of which **144 are accessor calls** (`r.component()`)
and **72 are canonical-constructor calls** (`new R(...)` member side). Every other axis is either clean
(supertypes/subtypes 100%), classpath-bound external resolution (expected safe-degrade), or an oracle
labelling artifact (the entire FIELDREF "gap" is Lombok-generated field-uses javac pins to the
component span — jcma is *correct* not to emit them).

**Root cause is pinned.** A minimal fixture through the native binary:

```java
record Point(int x, int y) { int sum() { return x + y; } }
// in another type:
p.x() + p.y() + p.sum()   →  MEMBERREF Point#sum()   (real method: resolved)
                             UNRESOLVED x, UNRESOLVED y   (record accessors: safe-degraded)
new Point(1, 2)           →  no MEMBERREF Point#<init>   (canonical ctor: safe-degraded)
```

JavaSymbolSolver (JP 3.28.2) does **not** synthesize a record's implicit accessors or canonical
constructor — the same *class* of gap as Lombok (a member JP can't see unless it is injected), and
consistent with the record-nesting JP limitation already worked around in `resolveTypeRef`. jcma tries,
JP fails, jcma safe-degrades. This is why precision stays 100% (no silent-wrong) and recall drops.

**Why this is small.** jcma already ships the whole platform for exactly this shape: a
`SyntheticMemberProvider` (contract) → `SyntheticMemberRegistry` (seam) wired into **both halves** —
`Indexer` mints synthetic `Symbol` nodes, `SyntheticAugmentation` injects AST nodes so the stock solver
resolves uses natively. `LombokProvider` is one implementation; the interface doc promises a new
generator is "another implementation plus a registration, with no core changes." Records are the
**simplest possible provider**: accessor name = component name, canonical ctor = component types in
declared order, all public — **no annotation interpretation, no access-level or `@Accessors` nuance**
(the hard parts of Lombok). The current index half already models components as `FIELD` symbols
(`StructuralParser.java:352`, *"the implicit canonical constructor is not emitted"*); this milestone adds
the **accessor methods + the canonical constructor** on top, and makes the resolve half inject them.

## Locked decisions — do not relitigate

Carried from repo conventions + the synthetic-members platform design.

- **Reuse the provider platform.** A new `RecordProvider implements SyntheticMemberProvider`, registered
  in `SyntheticMemberRegistry.defaultRegistry()` beside `LombokProvider`. No new subsystem.
- **Keep record components as `FIELD` symbols.** They already are, and the oracle emits `FIELDREF` for
  component field-uses — do not remove them. This milestone is purely *additive* (accessor methods +
  canonical constructor).
- **Two-half lock-step is the invariant.** Index and resolve build `TypeContext` independently and must
  synthesize byte-identical members (the moniker-consistency invariant the QA harness verifies
  indirectly via neutral descriptors). Any record info added to `TypeContext` must be populated
  **symmetrically** by both builders.
- **Provider stays pure / generator-agnostic** (`TypeContext` never names "record" in core beyond a
  neutral structural flag, exactly as it never names Lombok).
- **Test-first, red-pause-green per task:** failing tests + fixture, STOP for confirmation, then
  implement. Full unit suite + `nativeCompile` green.

## [SUPERSEDED 2026-07-10] — the `MEMBERREF_IMPLICIT` slice was later dropped

The Task 2 QA reconciliation below shipped a distinct `MEMBERREF_IMPLICIT` label + a `language-implicit`
slice. A follow-on investigation ("record library gap is a label artifact") retired it: the label is a
`resolve-file`/QA-only artifact that never reaches the coding agent, and jar record accessors resolve
natively as plain `MEMBERREF` anyway. Record-member uses now emit **plain `MEMBERREF`** (byte-identical
descriptor, same resolution mechanism); the implicit-vs-generator distinction stays on the node
(`SYNTHETIC` + the `"record"` `inducingAnnotation` sentinel, surfaced as `@record; no source body`), **not**
a use-site label. The QA `language-implicit` slice is gone; the `synthetic (generator)` (Lombok) slice
stays. The label-blind headline is unchanged by construction. The Task 2 QA-reconciliation text below is
kept as the historical plan-of-record.

## [OPEN] — confirm with the user before Task 1

**Synthetic vs. real: how record members are labelled.** The provider path flags injected members
`SYNTHETIC` (the flag means "JP-invisible, injected" — true for record accessors). But a record accessor
*has a source span* (its component), so the **javac oracle labels its uses plain `MEMBERREF`, not
`_SYNTHETIC`**. The two definitions coincided for Lombok; they diverge for records.

- **Blast radius is small:** the QA headline recall/precision use the **label-blind union**
  (`MEMBERREF` ∪ `MEMBERREF_SYNTHETIC` matched on `(owner, descriptor)`), so the numbers we report are
  correct either way. Only the **synthetic *slice*** would show record accessors as jcma-synthetic /
  oracle-real.
- **Recommendation (lean):** ship record members through the provider (flagged synthetic internally —
  it *is* an injected member), and on the QA side treat "language-implicit" (record) distinctly from
  "generator-synthetic" (Lombok) so the slice reads honestly — a small `Compare.java`/`Oracle.java`
  reconciliation in Task 2, not a core change. Alternative (heavier, rejected unless the user wants
  strict label parity): teach the augmentation a "real, not synthetic" injection mode so record members
  carry no synthetic flag.

## Tasks

### Task 1 — `RecordProvider` + record-aware `TypeContext` (index half green)
- **`TypeContext` (core touch, small):** add neutral record-awareness — an `isRecord` flag + the
  components (name + textual type, in declared order). Populate it **symmetrically**:
  - index half — `Indexer.java:~302` (from the `Outline`; components already present as fields via
    `StructuralParser`).
  - resolve half — `SyntheticAugmentation.java:~108` (from the AST; **note the asymmetry** — a
    `RecordDeclaration`'s components are `Parameter`s, *not* `FieldDeclaration`s, so today they are
    absent from the resolve-half `fields`; capture them here).
- **`RecordProvider implements SyntheticMemberProvider`:** for a record `TypeContext`, emit
  - one `SyntheticMember.method(component, componentType, [], {}, "record", target)` per component (the
    accessor), and
  - one `SyntheticMember.constructor(typeName, componentTypes, "record", target)` (the canonical ctor).
  - Conflict-skip via `existingMembers` (an explicit accessor or a compact/explicit canonical
    constructor is yielded, not synthesized) — reuse the existing mechanism.
  - Gate on `isRecord` only (no import gate — records are core language, unlike Lombok's `lombok` guard).
- **Register** in `SyntheticMemberRegistry.defaultRegistry()` beside Lombok; confirm the
  `-Djcma.synthetic=off` / `JCMA_SYNTHETIC=off` switch still disables *both* providers.
- **Index-half payoff:** `index-dump --symbols` shows accessor `METHOD` + canonical `CONSTRUCTOR`
  symbols on record types, with monikers consistent with `SyntheticMonikers`.
- **Red-first tests:** a small in-repo record fixture (plain record, record with an explicit accessor,
  record with a compact constructor, nested record) → assert the synthesized member set + conflict-skip.

### Task 2 — Resolve-half wiring + QA reconciliation (the payoff)
- **Resolve half:** with Task 1's record-aware `TypeContext`, `SyntheticAugmentation` injects the
  accessor methods + canonical ctor (already generic over `METHOD`/`CONSTRUCTOR`), so JP resolves
  `r.component()` and `new R(...)`. Verify on the fixture from the Context section: `p.x()`, `p.y()`,
  `new Point(1,2)` resolve to `Point#x()`, `Point#y()`, `Point#<init>(int,int)`.
- **`resolve-file` / `find_references` / `find_definition`:** confirm the member ref emits and a real
  `find_references Point#x()` returns the call sites (the actual tool payoff, not just the QA surface).
- **QA reconciliation** (the [OPEN] decision): make the synthetic slice read honestly — record accessors
  are language-implicit, not generator-synthetic. Small change to `qa/oracle/Oracle.java` +
  `qa/compare/Compare.java`; headline recall/precision must be **unchanged in definition**.
- **End-to-end:** re-run `qa/scripts/qa-deps-accuracy.sh ~/Work/tiko-trust-rule-engine`; the member-axis
  in-repo recall rises materially (the ~216 record misses resolve — e.g. pure-record `Event`, today
  **0 of 19** member refs, approaches full), **precision stays 100%** (safe-degrade → resolved, never a
  new extra), and the type-ref / supertype / subtype numbers do **not** move (regression guard).

## Critical files
- `src/main/java/jcma/synth/RecordProvider.java` — **new**, the only record-aware code.
- `src/main/java/jcma/synth/TypeContext.java` — add `isRecord` + components (neutral, the one core touch).
- `src/main/java/jcma/synth/SyntheticMemberRegistry.java` — register `RecordProvider` in `defaultRegistry()`.
- `src/main/java/jcma/index/Indexer.java` (~302) + `src/main/java/jcma/engine/SyntheticAugmentation.java`
  (~108) — the two symmetric `TypeContext` builders.
- `src/main/java/jcma/engine/StructuralParser.java` (~352) — where record components become `FIELD`
  symbols today (context; likely unchanged).
- `src/main/java/jcma/index/SyntheticMonikers.java` — verify moniker rendering for record members.
- `qa/oracle/Oracle.java` + `qa/compare/Compare.java` — Task 2 synthetic-slice reconciliation only.

## Verification
- **Per task (red-pause-green):** failing tests on a record fixture, confirmed with the user, then green;
  full unit suite + `./gradlew nativeCompile` green.
- **End-to-end:** the tiko member-axis in-repo recall jumps; precision holds at 100%; all other axes
  unchanged. Pure-record accessor-only types (`Event`) go from ~0 to ~full on the member axis.
- **Regression guard:** existing synthetic-members (Lombok) tests + the type-ref/supertype/subtype
  numbers must not move; the `-Djcma.synthetic=off` switch disables record + Lombok together.

## Open decisions (recommendations; confirm before/at Task 1)
- **Synthetic-vs-real labelling** — see **[OPEN]** above. Recommend: provider path + QA slice
  reconciliation (small, no core change).
- **Milestone number.** M0–M3 taken; the QA track is unnumbered. Assign a number (M6?) or keep as a
  `docs/` feature milestone if it does not graduate to `milestones/<id>/`.
</content>
</invoke>

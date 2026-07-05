# Milestone — QA harness: full navigation-axis coverage

> **Status:** planned. **Type:** QA infrastructure (under `qa/`, never touches jcma's native path).
> **How to use this doc:** each task below is self-contained and pickable in a fresh agent context —
> point a new session at this file and a task number. Read [`qa/README.md`](../qa/README.md) for how
> the harness runs today, and the "Design principles" section here before touching any task.

## Context

**The trigger.** We shipped Lombok synthetic-members support (commits `d773c02`, `408e207`,
`554a237`). The question "does the QA harness test it?" surfaced a much larger gap: **the harness
measures only *type-reference* resolution.** `qa/oracle/Oracle.java` collects `SUPERTYPE` + `TYPEREF`
(type names written in source) and nothing else; `jcma resolve-file`
(`src/main/java/jcma/cli/ResolveFile.java`) emits only type dependencies; `qa/compare/Compare.java`
scores only those two relations. So the harness never exercises what are arguably jcma's most-used
tools — `find_references`/`find_definition` on **methods and fields**, `find_subtypes`, override
navigation — and cannot see Lombok synthetic members at all (getters, setters, builder methods,
constructors are member references, not type references). The oracle also compiles with `-proc:none`
(`Oracle.java:112`), so Lombok-generated members aren't even in the javac truth set.

**Key framing — this is mostly harness work, not new core resolution.** jcma *already* resolves
member references (find_references / call_hierarchy on methods and fields shipped in M2 task-07); the
synthetic-members feature already resolves Lombok member uses natively. What's missing is the **QA
surface, oracle, and comparator** for those axes. So each new axis is: extend the oracle's
`TreePathScanner`, extend the `resolve-file` emission, add a comparator section — reusing resolution
that already exists.

**Goal.** Point the harness at *any* repo on the filesystem (Maven or Gradle, not a hardcoded path),
run jcma's real resolution against it, and diff **every navigation axis** against an independent
javac oracle — with Lombok synthetic members as a *partition* of the member axis, not a bolt-on.

## Design principles (carried from repo conventions — do not relitigate)

- **Oracle stays an independent javac AST truth set.** Comparison uses **neutral erased-FQN
  descriptors** (`owner` → `declTypeFqn#name(erasedParamFqns)`), never jcma's internal monikers — the
  oracle must not reproduce `SyntheticMonikers`. Moniker-consistency is verified *indirectly*: both
  sides emit the same neutral descriptor for the same member.
- **Recall = safe-degrade (tolerable); precision extras = silent-wrong (scrutinize).** Every axis
  reports both, partitioned **intra/external** and (new) **synthetic/real**.
- **Navigation contract:** only what a syntactic scan can see counts toward headline recall;
  inferred-only positions stay out-of-contract (existing `TYPEREF_INFERRED` treatment, generalized).
- **Arbitrary repo, build-system-agnostic.** Repo is a path arg (already is); Maven **and** Gradle
  classpath/source-roots (jcma already discovers both).
- **Stock-JDK single-file oracle/comparator.** No `javac`/`com.sun.source` on jcma's native path
  (unchanged constraint).
- **Test-first, red-pause-green per task:** write failing tests + fixtures, STOP for confirmation,
  then implement. One task ≈ 30–40% of a context window.

## Axis inventory

| Axis | Today | jcma tool it validates | Status |
|---|---|---|---|
| Supertypes (extends/implements) | ✅ `SUPERTYPE` | find_supertypes (type) | covered |
| Type references (written) | ✅ `TYPEREF` | find_references/def (type) | covered |
| Type refs (inferred `var`/lambda) | ✅ out-of-contract | — | covered |
| **Method references** (invocations, `Foo::m`) | ❌ | find_references/def (method), call_hierarchy | **Task 1** |
| **Constructor references** (`new Foo(..)`) | ❌ (only the *type* is counted, never the ctor) | find_references/def (ctor) | **Task 2** |
| **Field references** (read/write) | ❌ | find_references/def (field) | **Task 2** |
| **Lombok synthetic members** | ❌ (oracle `-proc:none`) | the whole synthetic-members feature | **Task 3** |
| **Type subtypes** | ⚠️ only reverse-of-supertype, tool unvalidated | find_subtypes (type) | **Task 4** |
| **Method overrides** | ❌ | find_subtypes/supertypes (method) | **Task 4** |

## Tasks

### Task 0 — Harness hygiene + arbitrary-repo (prereq, small)
- **Remove the hardcoded repo.** Strip `~/Work/tiko-trust-rule-engine` from `qa/README.md:46,60`;
  make the run example a generic `<repo-path>`. The script already takes a path arg — this is
  doc-only, plus deciding what the committed evidence artifact becomes (see Open decisions).
- **Genericize the MapStruct comment.** `Oracle.java:318` documents class-literal collection with a
  real `@SubclassMapping(source = FooJpa.class)` case drawn from the tiko analysis (introduced in
  `16d2dd8`, the harness's own commit). Replace with a library-neutral example (a plain
  `SomeType.class` in an annotation value) so the generic oracle isn't tied to one library's idiom.
- **Gradle parity in the runner.** `qa-deps-accuracy.sh:37` hardcodes `src/main/java`+`src/test/java`.
  Confirm/extend so a Gradle repo's roots + persisted classpath resolve (jcma already persists the
  Gradle classpath at index time). No axis change.

### Task 1 — Member-reference axis: methods (the core gap)
- **Oracle** (`Oracle.java`): add `visitMethodInvocation` and the *member* side of
  `visitMemberReference` → resolve the `ExecutableElement`, emit
  `MEMBERREF  <callerTypeFqn>  <declTypeFqn>#<name>(<erasedParamFqns>)`. Reuse the existing
  erased-FQN reduction (`collectType` recursion) for the descriptor parts.
- **jcma** (`ResolveFile.java` + `JavaParserEngine`): extend `resolveFileDependencies` (or add a
  sibling `resolveFileMemberReferences`) to emit member deps in the same neutral descriptor form,
  running the **same per-node resolve `find_references` already uses**; safe-degrade → `UNRESOLVED`.
- **Compare** (`Compare.java`): add a `MEMBERREF` section — recall/precision, intra/external,
  micro+macro, worst offenders — mirroring the type-ref section.
- Red-first tests on a small in-repo fixture with known call sites.

### Task 2 — Constructor + field references
- **Oracle:** extend `visitNewClass` to *also* emit the constructor
  (`MEMBERREF owner <typeFqn>#<init>(params)`; keep the existing TYPEREF for the type); add field
  access (member-select / identifier resolving to a `VariableElement` field) →
  `FIELDREF owner <declTypeFqn>#<field>`.
- **jcma:** extend `resolve-file` emission to constructors + field accesses.
- **Compare:** fold into the member section with a `FIELDREF`/ctor sub-bucket.

### Task 3 — Lombok synthetic-member partition (the original ask)
- **Oracle Lombok mode:** add `--lombok <lombok.jar>` → replace `-proc:none` with
  `-processorpath <jar> -processor lombok.launch.AnnotationProcessorHider$AnnotationProcessor` so
  **only Lombok** runs (this is the MapStruct guard — an un-scoped `processing on` would also run
  MapStruct, whose generated `*MapperImpl` types jcma never models, producing phantom oracle-only
  members / a failed compile). javac then attributes Lombok members, so getters/setters/builders/
  ctors enter the member truth set. **Spike JDK-25 feasibility first** (needs `--add-opens
  jdk.compiler/...` on the `java` oracle launch); **fallback** = a `delombok` pre-pass producing a
  temp source tree whose real members the existing oracle reads.
- **Synthetic tagging:** mark a resolved member `MEMBERREF_SYNTHETIC` when its element has no real
  source span (Lombok-generated) — a clean, name-free synthetic partition.
- **jcma side already works:** synthetic member uses resolve via the injected nodes; the descriptor
  built from `ResolvedTarget.Synthetic` (owner path + name + erased params) must equal the oracle's
  neutral descriptor for the generated member — the moniker-consistency invariant expressed at the
  QA-descriptor level. Add the descriptor bridge if resolve-file doesn't already render it.
- **Runner:** discover `lombok.jar` from the repo's persisted `classpath.txt`; pass `--lombok`.
  Non-Lombok repos → empty synthetic partition automatically (so the axis runs **with and without
  Lombok** from one code path).
- **Compare:** synthetic-vs-real partition on the member axis — the headline Lombok numbers.

### Task 4 — Type subtypes + method overrides
- **Oracle:** subtypes derive from the `SUPERTYPE` relation already collected (reverse edge); method
  overrides via `Elements.overrides` → `OVERRIDE <subMethodDesc> <superMethodDesc>`.
- **jcma:** drive `supertypes` + subtypes and override navigation. Note there is **no `subtypes` CLI
  today** (only `supertypes` — `cli/Supertypes.java`); add a `subtypes` CLI surface (or drive the
  reverse walk via `index-dump`) so the harness can compare it.
- **Compare:** a hierarchy section (type subtypes, method overrides).

### Task 5 — Unified multi-axis report + evidence
- **Compare.java:** one report with a per-axis table (type-ref / member / field / hierarchy /
  synthetic), each intra/external, micro+macro, worst offenders, plus the existing performance block.
- **Evidence:** replace the tiko-specific committed `spotcheck.md` with a **repo-agnostic methodology
  doc** (how to read each axis; what a real miss vs a safe-degrade vs an oracle artifact looks like),
  since results are host/repo-dependent and uncommitted (see Open decisions).

## Critical files
- `qa/oracle/Oracle.java` — the javac `TreePathScanner`; every axis adds visitor methods here.
- `qa/compare/Compare.java` — scoring + report; each axis adds a section.
- `qa/scripts/qa-deps-accuracy.sh` — runner; Gradle parity + lombok.jar pass-through.
- `qa/README.md` — de-hardcode the repo; document the axes.
- `src/main/java/jcma/cli/ResolveFile.java` + `jcma/engine/JavaParserEngine` — emit member/field/ctor
  deps (reuse existing resolution). New `subtypes` CLI (`jcma/cli/`) for Task 4.
- `qa/out/tiko-trust-rule-engine-spotcheck.md` — becomes a repo-agnostic methodology doc.

## Verification
- **Per task (red-pause-green):** failing tests on an in-repo fixture with known call/field/override
  sites, confirmed with the user, then implemented to green; full unit suite + `nativeCompile` green.
- **End-to-end:** `./gradlew nativeCompile` then `qa/scripts/qa-deps-accuracy.sh <any-repo>` on a
  Maven repo, a Gradle repo, and a Lombok-using repo — inspect the new per-axis sections. The
  synthetic partition should show high recall on getter/setter/builder/ctor uses (the payoff), and
  the previously-parked `*Builder` misses should now resolve on the member axis. Precision extras
  (silent-wrong) get hand-classified, as today.
- **Regression guard:** existing synthetic-members unit tests + the type-ref numbers must not move.

## Open decisions (recommendations; confirm before/at Task 0)
- **Committed evidence.** Recommend keeping the harness **fixture-free / real-repo** (matches the
  "any unseen repo" ethos) and rewriting the committed artifact as a **methodology doc**, not a
  hardcoded-repo spotcheck. (A small committed Lombok-only fixture for a deterministic regression is
  the alternative — a new pattern for `qa/`, which currently commits no fixtures.)
- **Milestone number.** M0–M3 are taken; the M2 doc loosely reserves "M4" for large-repo perf. Assign
  this a number (M5, or a parallel `QA` track) if these tasks graduate into `milestones/<id>/`.

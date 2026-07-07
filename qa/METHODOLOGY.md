# QA methodology — reading a run and classifying its divergences

This is the **human counterpart** to the harness's auto-generated numbers: how to read any repo's
run and hand-classify each divergence. The harness (`qa/scripts/qa-deps-accuracy.sh <repo-path>`,
see [`README.md`](README.md)) points at any compilable Maven or Gradle repo and diffs jcma's
source-level resolution against a javac AST oracle across seven navigation axes. Its output —
`qa/out/<repo>-report.md`, `<repo>-diffs.tsv`, and the raw `<repo>-{oracle,jcma}.tsv` — is
host- and repo-dependent, so it is **not committed**; this guide is. Re-run the script to refresh
the numbers, then use the decision path below to turn each divergence into a verdict.

## What you get

- **`<repo>-report.md`** opens with a compact **Overview** table (per-axis micro recall/precision,
  intra + external), then one detailed section per axis (micro + macro, worst offenders), then the
  inferred-only category and performance. The Overview is the dashboard; the detailed sections and
  the diffs file are where you investigate.
- **`<repo>-diffs.tsv`** — every per-type divergence as `relation  MISS|EXTRA  owner  dep
  partition`. This is the working set for classification.
- **`<repo>-{oracle,jcma}.tsv`** — the raw dependency sets each side produced, for when you need to
  see the full context around a single divergence.

## The mental model

Read the two numbers for what they mean about jcma's failure behaviour (the `## Method` block in
the report defines each axis precisely; this is the *interpretation*, not a restatement):

- **recall** = did jcma find what javac sees? A **miss** (oracle has it, jcma doesn't) lowers
  recall and is the **safe-degrading** mode — jcma resolved nothing rather than guessing. Tolerable
  under the PRD safe-degrade contract.
- **precision** = is everything jcma reports real? An **extra** (jcma has it, oracle doesn't)
  lowers precision and is the **silent-wrong** mode — the one to scrutinise, because an agent would
  act on a wrong edge. Precision extras are where the real bugs hide; recall misses are mostly
  contract boundaries.
- **intra-repo** (the dep is a repo-declared type) is jcma's headline correctness signal.
  **external** (JDK/library) depends on classpath completeness and is reported separately — a low
  external number is usually a classpath gap, not a resolver defect.
- **micro** (Overview + the detailed partition rows) pools all pairs; **macro** (per-type mean, in
  each detailed section) surfaces whether misses concentrate in a few pathological types or spread
  thin. A big micro/macro gap means "a handful of owners dominate" — go read those owners.

## Classifying a divergence

Take a row from `<repo>-diffs.tsv` and walk this path. The goal is a verdict, not a fix — most
divergences are *contract boundaries*, not defects.

**If it's an `EXTRA` (jcma reports it, oracle doesn't) — scrutinise first, this is silent-wrong
territory:**

1. **Oracle artifact** — javac counts something jcma's contract deliberately excludes, so jcma is
   arguably *more* right. Check whether the oracle under-counts a real written dependency (e.g. a
   `permits` target, a `Foo.class` literal, a qualified-name qualifier `Outer` in `Outer.Inner`, a
   switch record-pattern type, a method-reference type qualifier). If jcma's edge is a genuine
   source mention the oracle missed, it's an oracle artifact — the oracle is the outlier. *These are
   the extras worth turning into oracle improvements.*
2. **Real jcma extra** — if the edge is genuinely not a dependency in the source, this is a true
   silent-wrong answer and the highest-value finding in the whole run. Rare; investigate the
   resolver.

**If it's a `MISS` (oracle has it, jcma doesn't) — usually a tolerable boundary; identify which:**

3. **Safe-degrade (resolve threw)** — jcma's per-node resolve threw and the mention was tagged
   `UNRESOLVED` (visible as the "jcma unresolved type mentions" coverage counter). The dependency is
   simply absent from jcma's set. This is the *designed* failure mode: nothing wrong emitted, just
   nothing. Tolerable. A cluster of these on one owner (see the "never emitted" coverage line + the
   macro number) can indicate a whole-file degradation worth a look, but individually they are fine.
4. **Classpath gap (external)** — an external miss where the dep's jar wasn't on the resolved
   classpath, so neither side can fully attribute it (or only the oracle can, via a transitive jar).
   Read it off the **external** partition; it says nothing about intra-repo correctness. Fix the
   classpath, not the resolver.
5. **Inferred-only (out of contract)** — the dep appears in the oracle *only* through an inferred
   position: a `var` local or an implicit lambda parameter, where the type name is never written in
   source. jcma's syntactic scan (like IntelliJ's *Find Usages* on a type) cannot reach these by
   design. These are **not** headline misses — the report already moves them into their own
   "Inferred-only" section with ~0% coverage *by design*. Confirm the position really is inferred
   (empty source span, the literal `var`, or a lambda param-name token) and move on. Making these
   resolve is a deliberate index change, not a resolver fix.
6. **Real jcma miss** — a *written* intra-repo dependency jcma should have resolved but didn't, and
   resolve did **not** throw (so it's not a plain safe-degrade — jcma resolved to the wrong thing or
   skipped the node). This is a genuine recall bug. Uncommon, but the recall misses worth fixing.

**Synthetic-slice rows are their own thing.** The member/field headline is **label-blind** (base ∪
`_SYNTHETIC`, matched on `(owner, descriptor)`), so a member that one side calls synthetic and the
other calls real is a *slice* disagreement, never a headline miss. A divergence that appears only in
the `synthetic` partition row (or the `· synthetic` Overview sub-row) is a label disagreement on a
byte-identical Lombok-generated member — classify it as a slice artifact, not a headline defect.

## A worked example of the two most instructive classes

Two divergence classes recur across repos and are worth internalising as the neutral template:

- **Resolution class — a type nested *through* a record.** A type declared inside a `record` inside
  another type (`Outer.Inner.Leaf` where `Inner` is a record), written as a return type or in a
  `new Outer.Inner.Leaf(…)`, can safe-degrade on the descend-through-record hop while the outer
  levels resolve. This traces to a JavaParser limitation (its type adapter recurses into
  class/interface/enum/annotation containers but historically not records). jcma carries a guarded,
  recursive scope-nested fallback for it — so a modern run should resolve these; if you see one
  miss, it's a resolution-class regression, not a contract boundary. This is the shape of a *real
  jcma miss* (class 6) that is worth fixing at the resolver.
- **Category — inferred-only deps.** The bulk of an apparent "recall gap" is often types the oracle
  sees only via `var`/lambda inference (class 5). A `.map(row -> …)` whose element type is never
  written, or a `final var x = …` binding, puts the type in the oracle but not in any syntactic
  scan. Correct to exclude from the recall denominator: jcma's contract is "resolve what is
  written", matching IntelliJ's navigation semantics. Seeing these dominate the miss list is
  *healthy*, not a defect.

## Per-axis reading notes

What a healthy vs suspicious result looks like, axis by axis:

- **Supertypes** (`extends`/`implements`). Intra should be very high — direct supertypes are written
  in source and easy to resolve; a real intra miss here is a genuine resolver bug. External recall
  drops with classpath completeness (library supertypes), which is expected, not alarming.
- **Type references** (written). The headline recall axis. Intra misses that survive after removing
  inferred-only should be near zero on a healthy repo; if intra precision dips, hunt oracle
  artifacts first (the oracle under-counting a written position), then real extras.
- **Members** (calls + constructors + method refs). The usual miss is a **builder-method** or
  fluent-chain call where the receiver type resolves but the specific overload descriptor doesn't —
  typically safe-degrade. Constructor references (`X::new`) can be unresolvable at the engine level
  and safe-degrade even where `new X(..)` resolves fine; treat those as expected misses, not bugs.
- **Fields** (reads/writes, enum constants). Inherited fields attribute to their *declaring*
  supertype, so a field miss often means the declaring-type hop (not the field) is what
  safe-degraded. Low field recall on a repo with deep inheritance usually points at the ancestor
  scan, not field resolution itself.
- **Overrides.** The oracle uses javac `Elements.overrides` (**transitive**); jcma reuses its
  `resolve-file` **direct-ancestor** scan. So an override that reaches its target only through a
  non-redeclaring abstract intermediary is a jcma miss **by construction** — a safe-degrade, not a
  bug. Expect external override recall to be low (overriding library methods); focus on intra.
- **Subtypes.** The one axis driven by the **index reverse-edge walk** (`find_subtypes`), not
  `resolve-file`, so it validates the actual tool. The oracle set is its supertype edges transposed,
  restricted to repo-declared supers — effectively intra-repo. A subtype miss means the reverse edge
  wasn't indexed; a subtype extra means a spurious reverse edge, which is the one to scrutinise.
- **Synthetic** (Lombok-generated members). Only populated on a repo that uses Lombok (the harness
  passes `--lombok` when it finds the jar; otherwise the slice is empty by construction). A healthy
  result is high recall on getter/setter/builder/generated-constructor uses. Any divergence here is
  a *label* disagreement on a byte-identical member — never a headline miss (see above).

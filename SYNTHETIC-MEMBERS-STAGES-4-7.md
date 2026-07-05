# Synthetic-member feature — execution handoff (Stages 4–7)

Working handoff for continuing the Lombok/synthetic-member feature in a fresh context.
Original design/rationale: `~/.claude-personal/plans/composed-frolicking-river.md`.
This file is the **executable** remainder. Delete it when the feature lands.

## How to use this file (new context)

Start the new context in the repo and say something like:
> "Read `SYNTHETIC-MEMBERS-STAGES-4-7.md` and continue with Stage 4. Follow the
> red-pause-green gate: write the failing test(s), STOP for my confirmation, then implement."

Honor the repo's **red-pause-green** gate (write failing tests → pause for the human → implement)
and the "commit only when asked" rule. Use jcma's own MCP tools to navigate Java (not grep/Read).

## Current state (checkpoint — full suite GREEN, uncommitted)

Stages 1–3 are done and green. 16 files changed, none committed. See memory
`synthetic-members-wip` for the one-paragraph version.

**Platform + index half already in tree:**
- `jcma.synth` (pure, neutral): `SyntheticMember`, `Target`, `FieldInfo`, `MemberSig`,
  `TypeContext`, `SyntheticMemberProvider` (SPI), `SyntheticMemberRegistry`
  (`defaultRegistry()`/`lombok()`/`disabled()` — the deactivation switch, `-Djcma.synthetic=off`),
  `LombokProvider` (Standard set + `@Builder`, unit-tested), `Signatures.eraseGenerics`.
- `Outline` gained `annotations`+`modifiers`; FIELD `signature` carries the field type;
  `FileOutline` gained `imports`; `StructuralParser` captures them.
- `Indexer.walk`→`synthesize`/`emitSynthetic` emits synthetic `Symbol`s + CONTAINS edges via the
  registry; `Symbol.SYNTHETIC` flag; `SyntheticSymbol` (encode/parse/render the surfaced marker);
  `SyntheticMonikers.moniker(...)` (the shared index+resolve moniker minting).
- `Shaping.display` + CLI `Search`/`IndexDump` render the marker.

**Fixtures:** live under `src/test/resources/fixtures/synth/` — keep new fixtures OUT of
`fixtures/indexer/` (scanned by `IndexRepoTest`/`MetricsWiringTest`, which count files/types).
Stage-4 resolve fixtures already exist: `fixtures/synth/resolve/lombokfix/{A.java (@Data int value),
B.java (new A().getValue())}`.

**Central invariant (do not break):** index-time synthetic node moniker == resolve-time synthetic
target moniker — both via `SyntheticMonikers.moniker`. Occurrence pollution is avoided for free:
injected AST nodes are range-less and `Occurrences.add` (Occurrences.java:50) already skips
range-less nodes.

**Note:** a draft `jcma.engine.SyntheticAugmentation` was written then removed (messy node marking).
Rewrite it per Stage 4a below.

---

## Stage 4+5 — augmentation Processor + moniker bridge (the payoff: confirmed refs)

GOAL: a use of a synthetic member resolves **CONFIRMED**, and its edge `dst` equals the index
moniker. Payoff test uses the fixtures above.

### 4a. NEW `jcma.engine.SyntheticAugmentation implements com.github.javaparser.Processor`
- ctor takes a `SyntheticMemberRegistry`. `static final DataKey<Boolean> SYNTHETIC` (mark injected
  nodes) + `AUGMENTED` (CU guard).
- `postProcess`: if `registry.isEnabled()` and `result.getResult()` is a `CompilationUnit` → augment.
- `augment(cu)`: guard via `AUGMENTED`; `imports = cu.getImports().getNameAsString()`;
  `reals = new ArrayList<>(cu.findAll(TypeDeclaration.class))` **before injecting** (injected builder
  types must not be re-processed); for each `td`: `registry.membersFor(contextOf(td, imports))` →
  `inject`.
- `contextOf(td, imports) -> TypeContext`: `FieldInfo` from each `FieldDeclaration`'s vars
  (`var.getType().asString()`, `hasModifier(STATIC/FINAL)`, field simple-annotation names);
  `MemberSig(name, getParameters().size())` from `MethodDeclaration`/`ConstructorDeclaration`;
  type simple annotations; imports.
- `inject(td, member)` by kind. **GOTCHA:** `td.addMember(node)` returns the *TypeDeclaration*, not
  the node; `td.addField(...)` returns the `FieldDeclaration`. Build node → add → then
  `setData(SYNTHETIC, true)` on the node reference.
  - METHOD: `new MethodDeclaration()`; `setName`; `setType(returnText)`; `addModifier(PUBLIC)`
    (+`STATIC` if `Mod.STATIC`); `addParameter(new Parameter(StaticJavaParser.parseType(pType),
    "p"+i))`; `setBody(null)` (no body — resolution reads only declared types); add + mark.
  - CONSTRUCTOR: `new ConstructorDeclaration(member.name())`; PUBLIC; params; add + mark.
  - FIELD: `fd = td.addField(returnText, name, PRIVATE, STATIC, FINAL)`; mark `fd` **and each
    `VariableDeclarator`** (a resolved field's `toAst()` may be the VariableDeclarator).
  - TYPE (builder — Stage 6): `ClassOrInterfaceDeclaration` PUBLIC STATIC; nested methods add + mark;
    `outer.addMember(bld)`; mark `bld`.

### 4b. Wire into BOTH parser configs in `JavaParserEngine`
- Add field `synthetics = SyntheticMemberRegistry.defaultRegistry()` + overloaded ctor
  `JavaParserEngine(Workspace, SyntheticMemberRegistry)` (tests pass `disabled()`).
- `sourceSolverConfig` (JavaParserEngine.java ~104, RAW): in the **constructor, before**
  `buildParser()`, do `sourceSolverConfig.getProcessors().add(() -> new
  SyntheticAugmentation(synthetics))`. (Governs the cross-file `JavaParserTypeSolver` parses — this is
  what makes B see A's synthetic members.)
- `resolvingConfig(level, solver)` is **static and pinned by `JavaParserEngineLevelTest`** — DO NOT
  change its signature. In `buildParser()`: `rc = resolvingConfig(...); rc.getProcessors().add(() ->
  new SyntheticAugmentation(synthetics)); return new JavaParser(rc);` (governs the file under
  analysis — same-file `this.getX()`).
- The language validator is already stripped (the index-3 surgery), so injecting a bodyless method
  into a concrete class won't trip validation.

### 4c. `describe()` synthetic detection (`JavaParserEngine` ~633)
At the TOP of `describe(Object r)`: `ResolvedTarget st = syntheticTarget(r); if (st != null) return st;`
- `syntheticTarget(r)`: `r instanceof AssociableToAST` → `node = toAst()`; require `node` has
  `SYNTHETIC` data (check node AND parent for the FIELD/VariableDeclarator case) else return null.
- kind / name / erased params from node type (`Signatures.eraseGenerics` on
  `param.getType().asString()`): MethodDeclaration→METHOD, ConstructorDeclaration→CONSTRUCTOR (name =
  type name), Field/VariableDeclarator→FIELD, TypeDeclaration→CLASS.
- Nearest REAL ancestor type + synthetic-type path:
  `container = node.findAncestor(TypeDeclaration.class)`; `while (container has SYNTHETIC data) {
  synthPath.add(0, container.getNameAsString()); container = container.findAncestor(TypeDeclaration)
  }`; if `container == null` return null; `site = locate` the real container (file + real range).
- Return `ResolvedTarget` (7-arg) with `declFile/declLine/declCol = site` (the REAL ancestor type
  site) and `Synthetic(synthPath, name, erasedParams)`.

### 4d. `ResolvedTarget` — add a nested carrier (avoids rippling every constructor)
- Add `record Synthetic(List<String> typePath, String name, List<String> erasedParams) {}` and a 7th
  component `Synthetic synthetic`. Add a **6-arg convenience constructor** delegating with
  `synthetic = null`, so every existing `new ResolvedTarget(...6...)` in `describe()` compiles
  unchanged.

### 4e. `EdgeResolver.targetMoniker` (~876) — synthetic branch (BEFORE the existing `declFile` block)
```
if (t.synthetic() != null) { String m = syntheticMoniker(t); if (m != null) return m; }
```
`syntheticMoniker(t)`: `parent = enclosingMoniker(fileIdOf(t.declFile()), t.declLine(), t.declCol())`
(the REAL type's moniker); if null return null; `for (typeName : t.synthetic().typePath()) parent =
Moniker.forType(parent, typeName);` `return SyntheticMonikers.moniker(declKindToSynthKind(t.kind()),
parent, t.synthetic().name(), t.synthetic().erasedParams());`
- `declKindToSynthKind`: METHOD→METHOD, CONSTRUCTOR→CONSTRUCTOR, FIELD→FIELD,
  CLASS/INTERFACE/ENUM/ANNOTATION→TYPE.

### 4f. Occurrence-skip
Already handled by the range-less guard. Add a regression assertion: an augmented file yields no
spurious use-sites (the synthetic methods don't appear in `resolveOccurrences`).

### 4g. TEST (the payoff + moniker-consistency, Stage 5)
`SyntheticResolveTest` — mirror an existing end-to-end test under `src/test/java/jcma/resolve/` that
indexes a fixture dir + builds `JavaParserEngine` + `EdgeResolver`. Assert:
- `find_references("lombokfix/A#getValue().")` returns B's call as a **CONFIRMED** edge (in `groups`,
  not the unconfirmed tail).
- The confirmed edge `dst` == `"lombokfix/A#getValue()."` (index/resolve moniker consistency).

---

## Stage (go-to-def) — a synthetic call site lands on the inducing field
Depends on Stage 4.
- Add default to `AnalysisEngine`: `Optional<ResolvedTarget> resolveDefinitionTarget(ParsedUnit,
  Position)` default empty. Override in `JavaParserEngine`: find the smallest enclosing
  `MethodCallExpr`/`ObjectCreationExpr` (like `resolveMethodCall` ~247), resolve, and **only if the
  resolved decl is synthetic** return `syntheticTarget(d)`, else empty (ADDITIVE — non-synthetic
  go-to-def stays on the existing path, zero regression).
- `EdgeResolver.findDefinitionAt` (~837): try `engine.resolveDefinitionTarget` FIRST; if present
  (synthetic): `moniker = targetMoniker(t)`; look up the store `Symbol` via `symbolByMoniker`; build
  `Definition` from the STORE node (`file = absPathOf(sym.fileId)`, `line =
  sym.range().startLine()`, snippet) — for a getter this lands on the inducing `value` field. Else
  fall back to the existing `resolveMethodCall`/`resolveType` path.
- TEST: go-to-def at B's `new A().getValue()` call site → `Definition` file = A.java, line = the
  `value` field's line.

---

## Stage (@Builder) — nested-type chain resolves confirmed
Depends on Stage 4 (augmentation TYPE injection + `describe` synth-path already cover it). Provider
builder rules + index nested-TYPE emission are done & green.
- Fixture: a `@Builder` class + caller `A.builder().value(3).build()`.
- Assert the chain RESOLVES CONFIRMED (`build()` returns A, `value()` returns the builder).
  Optionally assert `find_references` on the synthetic `builder()`/`value` map to the synthetic nodes
  (`.../A#ABuilder#value(int).`). The fluent setter's declaring type is the synthetic builder →
  `describe()`'s synthPath handles it (`typePath=[ABuilder]`, real ancestor = A); verify
  `targetMoniker` walks `Moniker.forType` through the path.
- Verify the nested builder type resolves by simple name within A (JavaSymbolSolver). If
  `A.builder()` doesn't resolve the nested type, confirm `injectBuilder` adds it as a member of the
  outer type before `builder()` is resolved.

---

## Stage 7 — deactivation-resolve + extensibility + regression + dogfood
Depends on Stage 4.
- Deactivation resolve test: `new JavaParserEngine(workspace, SyntheticMemberRegistry.disabled())` →
  `new A().getValue()` does NOT resolve (unconfirmed), behaviour identical to pre-feature. (Index side
  already covered by `SyntheticIndexTest.disabledRegistrySynthesizesNothing`.)
- Extensibility: a throwaway non-Lombok `SyntheticMemberProvider` end-to-end with zero core changes
  (registry-level already green in `SyntheticMemberRegistryTest`).
- Regression: FULL suite green; confirm no spurious use-sites for an augmented file.
- Native-image: verify the augmentation path under the native binary (validator stays stripped; pure
  JavaParser, no javac).
- Dogfood: index a small Lombok fixture project and drive the native binary's MCP
  `find_references`/`find_definition` via `XDG_CACHE_HOME` (see memory `dogfood-serve-xdg-cache`).
- JP-version pin: behavior-pin the `SyntheticAugmentation` processor wiring so a JavaParser bump
  fails loudly (cf. `JavaParserEngineLevelTest`).

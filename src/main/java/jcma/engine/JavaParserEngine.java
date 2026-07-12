package jcma.engine;

import com.github.javaparser.JavaParser;
import com.github.javaparser.ParseResult;
import com.github.javaparser.ParserConfiguration;
import com.github.javaparser.ParserConfiguration.LanguageLevel;
import com.github.javaparser.Processor;
import com.github.javaparser.ast.CompilationUnit;
import com.github.javaparser.ast.Node;
import com.github.javaparser.ast.body.ClassOrInterfaceDeclaration;
import com.github.javaparser.ast.body.ConstructorDeclaration;
import com.github.javaparser.ast.body.FieldDeclaration;
import com.github.javaparser.ast.body.MethodDeclaration;
import com.github.javaparser.ast.body.Parameter;
import com.github.javaparser.ast.body.RecordDeclaration;
import com.github.javaparser.ast.body.TypeDeclaration;
import com.github.javaparser.ast.body.VariableDeclarator;
import com.github.javaparser.ast.expr.AnnotationExpr;
import com.github.javaparser.ast.expr.Expression;
import com.github.javaparser.ast.expr.FieldAccessExpr;
import com.github.javaparser.ast.expr.InstanceOfExpr;
import com.github.javaparser.ast.expr.LambdaExpr;
import com.github.javaparser.ast.expr.MethodCallExpr;
import com.github.javaparser.ast.expr.MethodReferenceExpr;
import com.github.javaparser.ast.expr.NameExpr;
import com.github.javaparser.ast.expr.ObjectCreationExpr;
import com.github.javaparser.ast.nodeTypes.NodeWithExtends;
import com.github.javaparser.ast.nodeTypes.NodeWithImplements;
import com.github.javaparser.ast.nodeTypes.NodeWithTypeArguments;
import com.github.javaparser.ast.type.ClassOrInterfaceType;
import com.github.javaparser.ast.validator.postprocessors.Java10PostProcessor;
import com.github.javaparser.resolution.TypeSolver;
import com.github.javaparser.resolution.declarations.AssociableToAST;
import com.github.javaparser.resolution.declarations.ResolvedConstructorDeclaration;
import com.github.javaparser.resolution.declarations.ResolvedMethodDeclaration;
import com.github.javaparser.resolution.declarations.ResolvedMethodLikeDeclaration;
import com.github.javaparser.resolution.declarations.ResolvedReferenceTypeDeclaration;
import com.github.javaparser.resolution.declarations.ResolvedTypeDeclaration;
import com.github.javaparser.resolution.declarations.ResolvedValueDeclaration;
import com.github.javaparser.resolution.model.SymbolReference;
import com.github.javaparser.resolution.types.ResolvedReferenceType;
import com.github.javaparser.symbolsolver.JavaSymbolSolver;
import com.github.javaparser.symbolsolver.javaparsermodel.JavaParserFacade;
import com.github.javaparser.symbolsolver.javaparsermodel.JavaParserFactory;
import com.github.javaparser.symbolsolver.resolution.typesolvers.CombinedTypeSolver;
import com.github.javaparser.symbolsolver.resolution.typesolvers.JarTypeSolver;
import com.github.javaparser.symbolsolver.resolution.typesolvers.JavaParserTypeSolver;
import com.github.javaparser.symbolsolver.resolution.typesolvers.ReflectionTypeSolver;

import jcma.synth.Signatures;
import jcma.synth.SyntheticMemberRegistry;
import jcma.workspace.Workspace;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.function.Supplier;

/**
 * Default {@link AnalysisEngine}: JavaParser + JavaSymbolSolver, ported from the M0 spike wiring
 * ({@code SolverSetup.build()} type-solver stack, {@code HarnessSmoke} parse loop,
 * {@code SpikeA.attempt()}/{@code locate()} guarded-resolve + declaration-location). Constructed
 * from a {@link Workspace} (source roots + classpath jars).
 *
 * <p>Every resolution is guarded down to {@link Throwable} (incl. {@code StackOverflowError}, which
 * the deep SymbolSolver recursion can raise) and degrades to {@link Optional#empty()} — never a
 * silent-wrong answer (PRD §4 / M0 safe-degrade principle).
 */
public final class JavaParserEngine implements AnalysisEngine {

    /** Set {@code JCMA_DEBUG} to print the underlying cause of a guarded (swallowed) resolve. */
    private static final boolean DEBUG = System.getenv("JCMA_DEBUG") != null;

    // The immutable input solvers (JDK + dependency jars), each wrapped so it tolerates being re-added
    // to a fresh CombinedTypeSolver on every refresh() — the wrapper holds the (once-built) jar/JDK
    // index, so refresh re-indexes nothing. Source roots are NOT wrapped: a fresh JavaParserTypeSolver
    // is built per refresh so its parsed-AST cache starts empty (task-11c freshness).
    private final TypeSolver jdkSolver; // null if the native-image JDK index is unavailable
    private final List<TypeSolver> jarSolvers;
    private final List<Path> sourceRoots;
    private volatile JavaParser parser;
    // The CombinedTypeSolver backing the current parser, retained so attempt() can solve a name as a
    // *type* in its AST context (the static-qualifier fallback). Rebuilt in lockstep with parser on
    // refresh() — always the same solver the parser's SymbolResolver uses.
    private volatile TypeSolver typeSolver;

    // The language level the resolving parser parses at (buildParser()/resolvingConfig). Derived from
    // the build's discovered source level, else jcma's runtime JDK feature version (clamped to the
    // JavaParser enum range by levelFor). A non-null level makes yield/records/sealed/patterns parse so
    // the compilation unit is problem-free and JavaParser attaches its SymbolResolver to the whole CU
    // (including inside a switch-expression's yield block arm, which RAW's error recovery discarded).
    private final LanguageLevel resolvingLevel;

    /** The synthetic-member registry both parser configs augment through (default-on; {@code disabled()} = off). */
    private final SyntheticMemberRegistry synthetics;

    public JavaParserEngine(Workspace workspace) {
        this(workspace, SyntheticMemberRegistry.defaultRegistry());
    }

    /** As {@link #JavaParserEngine(Workspace)} but with an explicit synthetic registry (tests pass {@code disabled()}). */
    public JavaParserEngine(Workspace workspace, SyntheticMemberRegistry synthetics) {
        this.synthetics = synthetics;
        // JDK (kept first, mirroring the M0 spike order). Native-image serves reflection only for
        // build-time-registered classes, so under native-image we resolve the JDK from a host-derived
        // byte-parsed jar (Task-02b); on the JVM/dev path reflection is a known-good fallback (host
        // classes are loaded). Selector avoids any GraalVM class dependency.
        TypeSolver jdk = null;
        if ("runtime".equals(System.getProperty("org.graalvm.nativeimage.imagecode"))) {
            var jarOpt = HostJdkIndex.resolveCacheJar();
            if (jarOpt.isPresent()) {
                try {
                    jdk = new JarTypeSolver(jarOpt.get());
                } catch (IOException e) {
                    if (DEBUG) {
                        System.err.println("  skip JDK index: " + e);
                    }
                }
            }
        } else {
            jdk = new ReflectionTypeSolver(false);
        }
        this.jdkSolver = jdk == null ? null : new StableSolver(jdk);
        List<TypeSolver> jars = new ArrayList<>();
        for (Path jar : workspace.classpathJars()) {
            try {
                jars.add(new StableSolver(new JarTypeSolver(jar)));
            } catch (IOException e) {
                System.err.println("  skip jar (" + e.getMessage() + "): " + jar);
            }
        }
        this.jarSolvers = List.copyOf(jars);
        List<Path> roots = new ArrayList<>();
        for (Path sourceRoot : workspace.sourceRoots()) {
            if (Files.isDirectory(sourceRoot)) {
                roots.add(sourceRoot);
            }
        }
        this.sourceRoots = List.copyOf(roots);
        // Parse the resolving CU at the build's source level (else jcma's runtime JDK) so version-gated
        // contextual features — yield/records/sealed/patterns — parse. Derived from the build, not
        // forced to newest: contextual keywords cut both ways, and an old-level project may use
        // `record`/`yield` as identifiers, which the newest grammar would misparse.
        int level = workspace.discoveredJavaLevel().orElse(Runtime.version().feature());
        this.resolvingLevel = levelFor(level);
        this.parser = buildParser();
    }

    /**
     * Map a JDK feature version to a JavaParser {@link LanguageLevel}, clamped to the enum's supported
     * range {@code [8, 26]} (3.28.2) — so a JDK newer than JavaParser knows maps to the newest known
     * level, and an ancient declared level maps to the oldest we still parse with full features.
     */
    private static LanguageLevel levelFor(int feature) {
        int n = Math.max(8, Math.min(26, feature));
        return LanguageLevel.valueOf("JAVA_" + n);
    }

    /**
     * Build a parser over a <b>fresh</b> {@code CombinedTypeSolver} = JDK + source roots + jars (the M0
     * spike order). A fresh combined solver is what sheds the stale view on {@link #refresh()}: it has
     * its own type cache (and a new {@code JavaParserFacade} keyed by it), and its source
     * {@link JavaParserTypeSolver}s start with empty AST caches. The wrapped jar/JDK solvers are reused
     * as-is (their indexes are not rebuilt) and tolerate the re-parenting a fresh combined solver does.
     */
    private JavaParser buildParser() {
        CombinedTypeSolver solver = new CombinedTypeSolver();
        if (jdkSolver != null) {
            solver.add(jdkSolver);
        }
        // Path A: give the source-root solvers a RESOLVING config circularly bound to `solver`, replacing
        // a resolver-less config. resolvingConfig strips the native-hazard validator (index-3, see
        // docs/native-jdk-resolution-gap.md); the resolver lets JavaParser materialize a record's implicit
        // members (accessors + canonical ctor) cross-file natively — subsuming the direct/chained/var/ctor
        // cases. SyntheticAugmentation stays on (Lombok + the record index-half synthetic nodes). The
        // resolve half re-mints native implicit record members onto the SyntheticMonikers key in
        // syntheticTarget(), preserving moniker-consistency with the index node.
        ParserConfiguration sourceCfg = resolvingConfig(resolvingLevel, solver);
        sourceCfg.getProcessors().add(() -> new SyntheticAugmentation(synthetics));
        for (Path sourceRoot : sourceRoots) {
            // Fresh solver per rebuild → empty parsed-AST cache (task-11c freshness).
            solver.add(new JavaParserTypeSolver(sourceRoot, sourceCfg));
        }
        for (TypeSolver jar : jarSolvers) {
            solver.add(jar);
        }
        this.typeSolver = solver; // retained for attempt()'s name-as-type fallback (same solver as above)
        // Augment the file-under-analysis parse too, so a same-file use of a generated member (e.g.
        // this.getX()) resolves. resolvingConfig's signature is pinned by a guard test — add the
        // processor here rather than change it.
        ParserConfiguration rc = resolvingConfig(resolvingLevel, solver);
        rc.getProcessors().add(() -> new SyntheticAugmentation(synthetics));
        return new JavaParser(rc);
    }

    /**
     * The resolving parser's configuration: parse at the project's {@link #resolvingLevel} (so
     * {@code yield}/records/sealed/patterns parse and the symbol resolver attaches to the whole CU),
     * resolve through {@code solver}, but <b>strip the language-level validator</b>.
     *
     * <p>JavaParser's {@link ParserConfiguration} constructor installs a fixed processor pipeline; the
     * entry at <b>index 3</b> runs the level's {@code PostProcessor} <em>and</em> its {@code Validator}.
     * The validator walks the AST through JavaParser's reflective meta-model
     * ({@code PropertyMetaModel.getValue}) — the native-image {@code NoSuchFieldError} hazard that made
     * RAW the original choice (docs/native-jdk-resolution-gap.md) — and we emit no diagnostics, so it is
     * pure cost. We replace index 3 with a processor that runs <em>only</em> the post-processor's
     * {@code var}→{@code VarType} conversion ({@link Java10PostProcessor}, inherited unchanged by every
     * level 10–26), keeping {@code var} resolvable while touching no reflective meta-model. Index 3 is
     * the constructor-fixed slot for the language post-processor+validator in javaparser 3.28.2 (the
     * pinned dependency); the engine guard test ({@code JavaParserEngineLevelTest}) pins this layout
     * behaviorally, so a version bump that shifts it fails loudly rather than silently re-enabling the
     * validator. The other slots (resolver injection at index 4, etc.) are untouched.
     *
     * <p>Package-private static so the guard test can build the exact same config and pin the index-3
     * surgery directly (yield resolves, var resolves, a validator-flagged construct yields no problem).
     */
    static ParserConfiguration resolvingConfig(LanguageLevel level, TypeSolver solver) {
        ParserConfiguration config = new ParserConfiguration()
                .setLanguageLevel(level)
                .setSymbolResolver(new JavaSymbolSolver(solver));
        List<Supplier<Processor>> processors = config.getProcessors();
        processors.set(3, () -> new Processor() {
            @Override
            public void postProcess(ParseResult<? extends Node> result, ParserConfiguration configuration) {
                // var→VarType only; NOT languageLevel.validator.accept(...) — see method javadoc.
                new Java10PostProcessor().postProcess(result, configuration);
            }
        });
        return config;
    }

    /**
     * Shed the engine's stale cross-file view so the next resolution reflects the current bytes on disk
     * (task-11c). A fresh {@code CombinedTypeSolver}/parser drops <em>all</em> the stale caches at once —
     * the source parsed-AST caches, the combined solver's type cache, and the per-solver
     * {@link JavaParserFacade} resolution cache — while the wrapped jar/JDK indexes are reused (no
     * re-indexing). {@link JavaParserFacade#clearInstances()} also evicts the now-dead facade for the
     * old solver so its static map does not grow across edits.
     */
    @Override
    public void refresh() {
        JavaParserFacade.clearInstances();
        this.parser = buildParser();
    }

    @Override
    public ParsedUnit parse(Path file) throws IOException {
        ParseResult<CompilationUnit> r = parser.parse(file);
        CompilationUnit cu = r.getResult().orElseThrow(
                () -> new IOException("parse failed: " + file + " — " + r.getProblems()));
        return new ParsedUnit(cu, file);
    }

    @Override
    public Optional<ResolvedRef> resolveMethodCall(ParsedUnit unit, Position pos) {
        // Method calls and constructor (object-creation) calls are both "method-like" refs.
        Node node = smallestEnclosing(unit, pos, MethodCallExpr.class, ObjectCreationExpr.class);
        if (node == null) {
            return Optional.empty();
        }
        try {
            ResolvedMethodLikeDeclaration d = node instanceof MethodCallExpr m
                    ? m.resolve()
                    : ((ObjectCreationExpr) node).resolve();
            Loc loc = locate(d);
            return Optional.of(new ResolvedRef(d.getQualifiedName(), d.getQualifiedSignature(),
                    loc.file(), loc.line(), loc.col()));
        } catch (Throwable t) {
            if (DEBUG) t.printStackTrace();
            return Optional.empty();
        }
    }

    @Override
    public Optional<ResolvedTarget> resolveDefinitionTarget(ParsedUnit unit, Position pos) {
        // Go-to-def, synthetic-only: resolve the enclosing method-like call and surface a target ONLY
        // when it bound to an injected synthetic member. syntheticTarget() returns null for a normal
        // decl, so a non-synthetic hit yields empty and EdgeResolver falls through to its stock path —
        // zero regression to ordinary go-to-def.
        Node node = smallestEnclosing(unit, pos, MethodCallExpr.class, ObjectCreationExpr.class);
        if (node == null) {
            return Optional.empty();
        }
        try {
            // Route through the record fallback too, so go-to-def at a cross-file record accessor / ctor
            // call lands on the record's synthetic index node (a RecordImplicitMember → synthetic target).
            Object d = node instanceof MethodCallExpr m
                    ? resolveCallOrRecord(m)
                    : resolveInstantiationOrRecord((ObjectCreationExpr) node);
            if (d instanceof RecordImplicitMember impl) {
                return Optional.of(describeRecordImplicit(impl));
            }
            return Optional.ofNullable(syntheticTarget(d));
        } catch (Throwable t) {
            if (DEBUG) t.printStackTrace();
            return Optional.empty();
        }
    }

    @Override
    public Optional<ResolvedType> resolveType(ParsedUnit unit, Position pos) {
        ClassOrInterfaceType type = (ClassOrInterfaceType)
                smallestEnclosing(unit, pos, ClassOrInterfaceType.class);
        if (type == null) {
            return Optional.empty();
        }
        try {
            com.github.javaparser.resolution.types.ResolvedType rt = type.resolve();
            if (!rt.isReferenceType()) {
                return Optional.empty();
            }
            var ref = rt.asReferenceType();
            Loc loc = ref.getTypeDeclaration().map(this::locate).orElse(Loc.EXTERNAL);
            return Optional.of(new ResolvedType(ref.getQualifiedName(), loc.file(), loc.line(), loc.col()));
        } catch (Throwable t) {
            if (DEBUG) t.printStackTrace();
            return Optional.empty();
        }
    }

    @Override
    public List<ResolvedOccurrence> resolveOccurrences(ParsedUnit unit, String simpleName) {
        List<ResolvedOccurrence> out = new ArrayList<>();
        for (Occurrences.Occ o : Occurrences.scan(unit.cu())) {
            // Name-scope before .resolve(): only the queried name's value use-sites pay the cubic cost.
            if (isValueKind(o.kind()) && o.targetName().equals(simpleName)) {
                out.add(attempt(o));
            }
        }
        return out;
    }

    @Override
    public List<ResolvedOccurrence> resolveTypeReferences(ParsedUnit unit, String simpleName) {
        List<ResolvedOccurrence> out = new ArrayList<>();
        for (Occurrences.Occ o : Occurrences.scan(unit.cu())) {
            // Name-scope before .resolve(): only the queried type's use-sites are surfaced (B1).
            if ((o.kind() == OccurrenceKind.TYPE_REF || o.kind() == OccurrenceKind.ANNOTATION)
                    && o.targetName().equals(simpleName)) {
                out.add(attempt(o));
            }
        }
        return out;
    }

    /** The cubic-cost value-name kinds (vs the cheap type-solver kinds {@code TYPE_REF}/{@code ANNOTATION}). */
    private static boolean isValueKind(OccurrenceKind kind) {
        return switch (kind) {
            case CALL, NAME, FIELD_ACCESS, METHOD_REF, INSTANTIATION -> true;
            case TYPE_REF, ANNOTATION -> false;
        };
    }

    /** Resolve one enumerated use-site; never throws (guards {@code Throwable}, incl. StackOverflow). */
    private ResolvedOccurrence attempt(Occurrences.Occ o) {
        try {
            // NAME / FIELD_ACCESS are the syntactically *ambiguous* use-sites (JLS §6.5): a bare or
            // qualified name resolved as an ambiguous name — a value, else a type — by decision. Every
            // other kind denotes one committed thing.
            ResolvedTarget target = switch (o.kind()) {
                case NAME         -> resolveAmbiguousName((NameExpr) o.node());
                case FIELD_ACCESS -> resolveAmbiguousName((FieldAccessExpr) o.node());
                default           -> describe(resolveCommitted(o));
            };
            return target != null
                    ? resolved(o, target)
                    : unresolved(o, unsolvedName(o.node(), o.targetName()));
        } catch (Throwable t) {
            // Safe-degrade net (PRD §4): any resolution can fail *unexpectedly* (UnsupportedOperation,
            // StackOverflow in deep inference, …) — never a wrong answer; carry the miss in the tail.
            if (DEBUG) {
                t.printStackTrace();
            }
            return unresolved(o, failureOf(o.node(), t));
        }
    }

    /** The committed-role kinds: each denotes exactly one thing, so resolution either binds or misses. */
    private Object resolveCommitted(Occurrences.Occ o) {
        return switch (o.kind()) {
            case CALL          -> resolveCallOrRecord((MethodCallExpr) o.node());
            case INSTANTIATION -> resolveInstantiationOrRecord((ObjectCreationExpr) o.node());
            case METHOD_REF    -> ((MethodReferenceExpr) o.node()).resolve();
            case TYPE_REF      -> resolveTypeRef((ClassOrInterfaceType) o.node());
            case ANNOTATION    -> ((AnnotationExpr) o.node()).resolve();
            case NAME, FIELD_ACCESS ->
                    throw new IllegalStateException(o.kind() + " resolves as an ambiguous name");
        };
    }

    /**
     * Resolve a type-reference node, with a fallback for a JavaParser 3.28.2 bug: its
     * {@code JavaParserTypeAdapter.solveType} recurses into class/interface/enum/annotation containers
     * but <em>not</em> {@code record}s, throwing {@link UnsupportedOperationException} for any type
     * nested <em>through</em> a record (e.g. {@code Action.CreateCase.Indicator} where {@code CreateCase}
     * is a record). The stock resolver is tried first (unchanged on the happy path); only on failure do
     * we descend via the node's scope. On a genuine miss the original failure is rethrown so
     * {@link #attempt} records it as a safe-degrading miss, exactly as before.
     */
    private Object resolveTypeRef(ClassOrInterfaceType type) {
        try {
            return type.resolve();
        } catch (Throwable stockFailed) {
            ResolvedTypeDeclaration viaScope = resolveViaScope(type);
            if (viaScope != null) {
                return viaScope;
            }
            // Not a record-nesting case (or the scope/nested type genuinely doesn't resolve): preserve
            // the original failure for the classifier rather than masking it.
            if (stockFailed instanceof RuntimeException re) {
                throw re;
            }
            if (stockFailed instanceof Error err) {
                throw err;
            }
            throw new RuntimeException(stockFailed);
        }
    }

    /**
     * The scope-nested fallback: resolve {@code type}'s scope (itself recursively — the scope may be a
     * broken record hop too, so this generalises to any nesting depth) and look up the nested type by
     * exact simple name among the scope's declared inner types ({@code internalTypes()} is record-safe,
     * unlike the buggy {@code solveType}). Returns {@code null} when there is no scope, the scope does
     * not resolve, or no such inner type exists — a precision-preserving miss, never a guessed name.
     */
    private ResolvedTypeDeclaration resolveViaScope(ClassOrInterfaceType type) {
        Optional<ClassOrInterfaceType> scope = type.getScope();
        if (scope.isEmpty()) {
            return null;
        }
        ResolvedTypeDeclaration scopeDecl = resolveTypeDecl(scope.get());
        if (scopeDecl == null) {
            return null;
        }
        String simple = type.getNameAsString();
        return scopeDecl.hasInternalType(simple) ? scopeDecl.getInternalType(simple) : null;
    }

    /** Resolve a type node to its declaration — stock first, then {@link #resolveViaScope}; {@code null} on miss. */
    private ResolvedTypeDeclaration resolveTypeDecl(ClassOrInterfaceType type) {
        try {
            com.github.javaparser.resolution.types.ResolvedType rt = type.resolve();
            return rt.isReferenceType() ? rt.asReferenceType().getTypeDeclaration().orElse(null) : null;
        } catch (Throwable stockFailed) {
            return resolveViaScope(type);
        }
    }

    // ---------------------------------------------------------------- record implicit-member fallback

    /**
     * Marker for a Java record's language-mandated <b>implicit</b> member — a component accessor or the
     * canonical constructor — resolved by identity from the record's own declaration when JavaParser's
     * native resolve of the <em>use</em> throws. Under Path A the record's source CU is parsed
     * resolver-bearing, so implicit members themselves now materialize natively (see
     * {@code RecordChainNativeResolveTest}); this fallback rescues the residual uses where native resolve
     * throws on the <em>surrounding expression</em>, not the member — a type reached through a
     * record/interface encloser, a Java 21 switch pattern-binding argument, or a Lombok-generated
     * (source-absent) type/method. Those upstream JavaParser limitations are pinned by
     * {@code JavaParserRecordLimitationCanaryTest}, whose failure is the signal to revisit this fallback.
     * Carries the facts {@link #describe}/{@link #resolveMember} need: the record's own AST (its FQN +
     * source site), the member name (a component name; the record's own name for a constructor), whether
     * it is the constructor, the component types as <em>written</em> (generics-erased — the moniker key,
     * byte-identical to {@link jcma.synth.RecordProvider}'s index node) and <em>FQN</em>-erased (the QA
     * descriptor key, byte-identical to the javac oracle).
     */
    private record RecordImplicitMember(RecordDeclaration record, String name, boolean constructor,
            List<String> writtenParams, List<String> fqnParams) {}

    /**
     * Resolve a method call, falling back to the record accessor fallback when JavaParser's native
     * resolve throws — post-Path-A typically because the receiver context is one JavaParser cannot
     * resolve natively (a type nested through a record/interface, a switch pattern binding, a Lombok
     * synthetic; see {@code JavaParserRecordLimitationCanaryTest}), not the record member itself. Only a
     * genuine miss (no record fallback) rethrows the original failure, so a non-record miss safe-degrades
     * exactly as before.
     */
    private Object resolveCallOrRecord(MethodCallExpr call) {
        Object resolved;
        try {
            resolved = call.resolve();
        } catch (Throwable nativeFailed) {
            Object fallback = synthetics.isEnabled() ? recordAccessorFallback(call) : null;
            if (fallback != null) {
                return fallback;
            }
            throw rethrow(nativeFailed);
        }
        return suppressWhenSynthesisOff(resolved);
    }

    /** As {@link #resolveCallOrRecord}, for {@code new R(..)} → the record's canonical constructor. */
    private Object resolveInstantiationOrRecord(ObjectCreationExpr oce) {
        Object resolved;
        try {
            resolved = oce.resolve();
        } catch (Throwable nativeFailed) {
            RecordImplicitMember impl = synthetics.isEnabled() ? recordCtorFallback(oce) : null;
            if (impl != null) {
                return impl;
            }
            throw rethrow(nativeFailed);
        }
        return suppressWhenSynthesisOff(resolved);
    }

    /**
     * With synthesis off, the record feature is off on <em>both</em> halves — so a natively-resolved
     * implicit record member must safe-degrade to a miss (as it did pre-Path-A, when the resolver-less
     * source solver threw), never silently attribute the use to the record TYPE moniker. Thrown here so
     * every caller ({@code attempt}, {@code resolveMember}, {@code resolveDefinitionTarget} — all of which
     * catch) records it as an unconfirmed miss, uniformly. A no-op when synthesis is on or {@code r} is a
     * real (explicit/non-record) member.
     */
    private Object suppressWhenSynthesisOff(Object r) {
        if (!synthetics.isEnabled() && isNativeImplicitRecordMember(r)) {
            throw new UnsupportedOperationException("record implicit member resolution off (synthesis disabled)");
        }
        return r;
    }

    /**
     * A {@code scope.name()} whose native resolve threw (post-Path-A: the receiver's type is one JavaParser
     * cannot resolve natively) → the member it denotes, resolved from the scope's record type. Returns a
     * {@link RecordImplicitMember} for a component
     * accessor the record does not explicitly declare; the <em>real</em> {@link ResolvedMethodDeclaration}
     * when the record wrote its own accessor of that name (native resolve of the record crashes even for its
     * explicit accessor, but resolving that explicit declaration <em>directly</em> does not need the implicit
     * members that crash — yield-to-real, plain {@code MEMBERREF}); {@code null} otherwise (a precision-
     * preserving miss → the original failure is rethrown by the caller).
     */
    private Object recordAccessorFallback(MethodCallExpr call) {
        if (call.getScope().isEmpty() || !call.getArguments().isEmpty()) {
            return null; // only a scoped, no-arg call can be a record component accessor
        }
        RecordDeclaration rd = resolveRecordType(call.getScope().get());
        if (rd == null) {
            return null;
        }
        String name = call.getNameAsString();
        MethodDeclaration explicit = explicitAccessor(rd, name);
        if (explicit != null) {
            // The real, written accessor. Wrapping the declaration with the engine's own solver (rather
            // than calling explicit.resolve(), which routes through the record CU's absent resolver and
            // re-crashes) yields a ResolvedMethodDeclaration that flows through the normal MEMBERREF path.
            try {
                return new com.github.javaparser.symbolsolver.javaparsermodel.declarations
                        .JavaParserMethodDeclaration(explicit, typeSolver);
            } catch (Throwable t) {
                return null; // couldn't bind the explicit member → rethrow the original miss
            }
        }
        boolean isComponent = rd.getParameters().stream().anyMatch(p -> p.getNameAsString().equals(name));
        return isComponent ? new RecordImplicitMember(rd, name, false, List.of(), List.of()) : null;
    }

    /**
     * A {@code new R(args)} that failed to resolve natively → the record's canonical constructor, if
     * {@code R} is a record with no written canonical ctor (compact or full) and {@code args} arity matches
     * the component count. The component types are erased twice — generics-only (the moniker key) and to
     * FQN (the QA descriptor key) — the latter via {@link #erasedComponentType}, which resolves each
     * component's type through the engine's own solver (never the record CU's absent resolver).
     */
    private RecordImplicitMember recordCtorFallback(ObjectCreationExpr oce) {
        RecordDeclaration rd = resolveRecordTypeRef(oce.getType());
        if (rd == null) {
            return null;
        }
        List<Parameter> comps = rd.getParameters();
        if (oce.getArguments().size() != comps.size() || declaresCanonicalCtor(rd)) {
            return null; // not the canonical arity, or a written canonical ctor to yield to
        }
        List<String> written = new ArrayList<>();
        List<String> fqn = new ArrayList<>();
        for (Parameter comp : comps) {
            written.add(Signatures.eraseGenerics(comp.getType().asString()));
            fqn.add(erasedComponentType(comp));
        }
        return new RecordImplicitMember(rd, rd.getNameAsString(), true, written, fqn);
    }

    /**
     * The record whose instance is {@code scope}, or {@code null}. A {@code new R(..)} scope resolves the
     * created <em>type</em> directly (side-stepping the record-ctor resolution that itself crashes); any
     * other scope's type is computed in the caller's resolver context (which works — the crash is only
     * when JavaParser reaches into the record's own resolver-less CU for an implicit member).
     */
    private RecordDeclaration resolveRecordType(Expression scope) {
        if (scope instanceof ObjectCreationExpr oce) {
            return resolveRecordTypeRef(oce.getType());
        }
        try {
            com.github.javaparser.resolution.types.ResolvedType rt = scope.calculateResolvedType();
            return rt.isReferenceType()
                    ? recordDeclOf(rt.asReferenceType().getTypeDeclaration().orElse(null))
                    : null;
        } catch (Throwable t) {
            return null;
        }
    }

    /** The record a type node refers to, or {@code null} — via {@link #resolveTypeDecl} (record-nesting-safe). */
    private RecordDeclaration resolveRecordTypeRef(ClassOrInterfaceType type) {
        return recordDeclOf(resolveTypeDecl(type));
    }

    /** The {@link RecordDeclaration} AST behind a resolved type declaration, or {@code null} (not a source record). */
    private static RecordDeclaration recordDeclOf(ResolvedTypeDeclaration decl) {
        if (!(decl instanceof AssociableToAST associable)) {
            return null;
        }
        return associable.toAst().orElse(null) instanceof RecordDeclaration rd ? rd : null;
    }

    /** The explicit 0-arg accessor {@code rd} declares named {@code name} (the yield-to-real case), or {@code null}. */
    private static MethodDeclaration explicitAccessor(RecordDeclaration rd, String name) {
        return rd.getMethods().stream()
                .filter(m -> m.getNameAsString().equals(name) && m.getParameters().isEmpty())
                .findFirst()
                .orElse(null);
    }

    /** True if {@code rd} writes its own canonical constructor — compact form, or a full ctor at component arity. */
    private static boolean declaresCanonicalCtor(RecordDeclaration rd) {
        int arity = rd.getParameters().size();
        boolean compact = rd.getMembers().stream()
                .anyMatch(m -> m instanceof com.github.javaparser.ast.body.CompactConstructorDeclaration);
        boolean full = rd.getConstructors().stream().anyMatch(c -> c.getParameters().size() == arity);
        return compact || full;
    }

    /**
     * A record component's declared type, erased to its FQN (the QA descriptor contract) — resolved through
     * the engine's own {@link #typeSolver} via {@code convertToUsage}, which uses the passed solver + the
     * component node's lexical context (imports) and so never routes through the record CU's absent
     * SymbolResolver (the crash path the native member resolve hit).
     */
    private String erasedComponentType(Parameter comp) {
        com.github.javaparser.resolution.types.ResolvedType t =
                JavaParserFacade.get(typeSolver).convertToUsage(comp.getType());
        return erasedParam(t);
    }

    /** Rethrow a guarded failure preserving its type ({@link RuntimeException}/{@link Error}), else wrap it. */
    private static RuntimeException rethrow(Throwable t) {
        if (t instanceof RuntimeException re) {
            return re;
        }
        if (t instanceof Error err) {
            throw err;
        }
        return new RuntimeException(t);
    }

    /**
     * Resolve an <b>ambiguous name</b> (JLS §6.5): a name denotes a <em>value</em> if one is in scope,
     * else a <em>type</em>, else a package (which we do not track). The two ambiguous syntactic shapes:
     * <ul>
     *   <li>a bare {@link NameExpr} — e.g. {@code Foo} in {@code Foo.bar()} / {@code Foo.FIELD};</li>
     *   <li>a <em>qualified</em> {@link FieldAccessExpr} (JLS §6.5.2) — e.g. {@code Outer.Inner} in
     *       {@code Outer.Inner.staticCall()}, a nested-type reference.</li>
     * </ul>
     * The choice is a decision over the non-throwing {@code isSolved()} API — a type qualifier is a
     * first-class outcome, not a value-resolution failure recovered from a {@code catch}.
     */
    private ResolvedTarget resolveAmbiguousName(NameExpr name) {
        // A bare name is always a type candidate (its simple name).
        return ambiguous(name, JavaParserFacade.get(typeSolver).solve(name), name.getNameAsString());
    }

    private ResolvedTarget resolveAmbiguousName(FieldAccessExpr name) {
        // A field access is a type candidate only when it is a pure name path (Outer.Inner); a real
        // field access (obj.field, foo().bar, this.x) gets typeName == null → value-only resolution.
        return ambiguous(name, JavaParserFacade.get(typeSolver).solve(name),
                isQualifiedName(name) ? qualifiedName(name) : null);
    }

    /**
     * The shared ambiguous-name decision: value first, then type. {@code typeName} is the dotted name to
     * try as a type ({@code null} when the node cannot denote a type — a real field access).
     * {@code solveType} handles dotted names like {@code "Outer.Inner"} via recursive contexts. Returns
     * {@code null} when the name denotes neither a value nor a type in scope (a genuine miss).
     */
    private ResolvedTarget ambiguous(Expression node,
            SymbolReference<? extends ResolvedValueDeclaration> asValue, String typeName) {
        if (asValue.isSolved()) {
            return describe(asValue.getCorrespondingDeclaration());
        }
        if (typeName == null) {
            return null;
        }
        SymbolReference<ResolvedTypeDeclaration> asType =
                JavaParserFactory.getContext(node, typeSolver).solveType(typeName, List.of());
        return asType.isSolved() ? describe(asType.getCorrespondingDeclaration()) : null;
    }

    /** A pure name path (a {@link NameExpr}, or a field-access chain of names) — the only shape that can denote a type. */
    private static boolean isQualifiedName(Expression e) {
        if (e.isNameExpr()) {
            return true;
        }
        return e.isFieldAccessExpr() && isQualifiedName(e.asFieldAccessExpr().getScope());
    }

    /** The dotted name of a pure name-path field access, e.g. {@code Outer.Inner}. */
    private static String qualifiedName(FieldAccessExpr fae) {
        Expression s = fae.getScope();
        String prefix = s.isFieldAccessExpr()
                ? qualifiedName(s.asFieldAccessExpr())
                : s.asNameExpr().getNameAsString();
        return prefix + "." + fae.getNameAsString();
    }

    private ResolvedOccurrence resolved(Occurrences.Occ o, ResolvedTarget target) {
        return new ResolvedOccurrence(o.kind(), o.targetName(),
                o.startLine(), o.startCol(), o.endLine(), o.endCol(), target, null);
    }

    private ResolvedOccurrence unresolved(Occurrences.Occ o, ResolveFailure failure) {
        return new ResolvedOccurrence(o.kind(), o.targetName(),
                o.startLine(), o.startCol(), o.endLine(), o.endCol(), null, failure);
    }

    // ---------------------------------------------------------------- hierarchy resolution

    @Override
    public List<ResolvedHierarchy> resolveHierarchy(ParsedUnit unit) {
        List<ResolvedHierarchy> out = new ArrayList<>();
        for (TypeDeclaration<?> td : unit.cu().findAll(TypeDeclaration.class)) {
            int[] at = namePos(td.getName());
            if (td instanceof NodeWithExtends<?> ext) {
                for (ClassOrInterfaceType sup : ext.getExtendedTypes()) {
                    addSupertype(out, HierarchyKind.EXTENDS, at, sup);
                }
            }
            if (td instanceof NodeWithImplements<?> impl) {
                for (ClassOrInterfaceType iface : impl.getImplementedTypes()) {
                    addSupertype(out, HierarchyKind.IMPLEMENTS, at, iface);
                }
            }
        }
        for (MethodDeclaration md : unit.cu().findAll(MethodDeclaration.class)) {
            addOverrides(out, md);
        }
        return out;
    }

    /**
     * Whole-file dependency extraction behind the QA {@code resolve-file} surface: for every declared
     * type in {@code unit}, its direct supertypes ({@code EXTENDS}/{@code IMPLEMENTS}) and every
     * resolved type/annotation mention in its body, each attributed to its <em>immediately enclosing</em>
     * declared type. Unlike the name-scoped {@link #resolveTypeReferences}, this drops the name filter
     * so every type-mention is resolved — but through the <em>same</em> per-node {@link #attempt}, so the
     * per-mention resolution (the accuracy-determining step) is identical to a real {@code
     * find_references}; only the selection is exhaustive. Triples are deduped per {@code (relation,
     * owner, target)}. Unresolved mentions safe-degrade to a {@code resolved=false} entry keyed by the
     * use-site's simple name (never a guessed FQN).
     */
    public List<TypeDependency> resolveFileDependencies(ParsedUnit unit) {
        return resolveFileDependencies(unit, Long.MAX_VALUE);
    }

    /**
     * As above, bounded by an absolute wall-clock {@code deadlineNanos} ({@link System#nanoTime} basis):
     * the supertype pass always runs (bounded, one per declared type), then the type-mention loop stops
     * once the deadline passes, returning what resolved so far — the same cooperative, single-threaded
     * safe-degrade as {@link #resolveFileMemberDependencies(ParsedUnit, long)}. Pass {@link Long#MAX_VALUE}
     * for the unbounded default (the product path).
     */
    public List<TypeDependency> resolveFileDependencies(ParsedUnit unit, long deadlineNanos) {
        // owner attribution for supertypes: resolveHierarchy reports the declaring type's name
        // position, so map each declared type's name position → its canonical FQN once.
        Map<Long, String> ownerByNamePos = new HashMap<>();
        for (TypeDeclaration<?> td : unit.cu().findAll(TypeDeclaration.class)) {
            int[] at = namePos(td.getName());
            td.getFullyQualifiedName().ifPresent(fqn -> ownerByNamePos.put(posKey(at[0], at[1]), fqn));
        }

        Set<TypeDependency> out = new LinkedHashSet<>();
        for (ResolvedHierarchy h : resolveHierarchy(unit)) {
            if (h.kind() == HierarchyKind.OVERRIDES) {
                continue; // OVERRIDES is method→method, not a type dependency
            }
            String owner = ownerByNamePos.get(posKey(h.srcLine(), h.srcCol()));
            if (owner != null && h.target() != null && h.target().fqn() != null) {
                out.add(new TypeDependency(TypeDependency.SUPERTYPE, owner, h.target().fqn(), true));
            }
        }
        for (Occurrences.Occ o : Occurrences.scan(unit.cu())) {
            if (System.nanoTime() >= deadlineNanos) {
                break; // budget exhausted — safe-degrade the tail (partial result, never wrong)
            }
            if (o.kind() != OccurrenceKind.TYPE_REF && o.kind() != OccurrenceKind.ANNOTATION) {
                continue;
            }
            String owner = enclosingTypeFqn(o.node());
            if (owner == null) {
                continue; // a local/anonymous type's mention has no canonical owner — skip (the oracle does too)
            }
            ResolvedOccurrence r = attempt(o);
            if (r.isResolved() && r.target().fqn() != null) {
                out.add(new TypeDependency(TypeDependency.TYPEREF, owner, r.target().fqn(), true));
            } else {
                out.add(new TypeDependency(TypeDependency.TYPEREF, owner, o.targetName(), false));
            }
        }
        return new ArrayList<>(out);
    }

    /**
     * Whole-file <em>member</em>-dependency extraction behind the QA {@code resolve-file} surface: every
     * method invocation ({@code foo.bar()}, {@code bar()}, {@code super.m()}), the member side of every
     * method reference ({@code Type::method}), every constructor use ({@code new X(..)}, {@code X::new}),
     * and every field / enum-constant use ({@code obj.f}, {@code x}, {@code Type.CONST}) in {@code unit},
     * each resolved through the <em>same</em> resolve a real {@code find_references} uses and projected to
     * an erased descriptor, attributed to its immediately enclosing declared type. A method-like use
     * yields a {@code MEMBERREF declTypeFqn#name(erasedParams)} ({@code <init>} for a constructor); a
     * field / enum-constant use yields a {@code FIELDREF declTypeFqn#field} (no params).
     *
     * <p>This is purely additive to the type axis ({@link #resolveFileDependencies}) — it touches no
     * shared primitive: it only <em>reads</em> {@code resolveCommitted}/{@code Occurrences} (plus the same
     * ambiguous-name {@code JavaParserFacade.solve} the type axis uses for {@code NAME}/{@code FIELD_ACCESS})
     * and builds the descriptor in the {@link #memberDescriptor}/{@link #constructorDescriptor}/
     * {@link #fieldDescriptor} helpers. Rows are deduped per {@code (relation, owner, descriptor)}. A
     * {@code NAME}/{@code FIELD_ACCESS} that resolves to a non-field value (local/param/type) is skipped
     * (not the field axis); any unresolved use-site safe-degrades to a {@code resolved=false} entry keyed
     * by the use-site's simple name (never a guessed descriptor).
     */
    public List<MemberDependency> resolveFileMemberDependencies(ParsedUnit unit) {
        return resolveFileMemberDependencies(unit, Long.MAX_VALUE);
    }

    /**
     * As above, but bounded by an absolute wall-clock {@code deadlineNanos} ({@link System#nanoTime}
     * basis): once the deadline passes the loop stops and returns the deps resolved so far. This is a
     * cooperative, single-threaded budget — no worker threads, so it never reintroduces the concurrent
     * {@code JavaParserFacade} access that made parallel resolve silent-wrong. A pathological file (a
     * huge one whose per-occurrence symbol-solver cost accumulates superlinearly, e.g. commons-lang's
     * {@code ArrayUtilsTest} with ~6.7k calls) safe-degrades to a partial result — a recall miss on the
     * unprocessed tail, never a wrong answer — instead of hanging a whole-repo QA sweep. Overshoot is at
     * most one occurrence's resolve (bounded, since no single solve is the pathology here). Pass
     * {@link Long#MAX_VALUE} for the unbounded default (the product path; only the QA batch sets it).
     */
    public List<MemberDependency> resolveFileMemberDependencies(ParsedUnit unit, long deadlineNanos) {
        Set<MemberDependency> out = new LinkedHashSet<>();
        for (Occurrences.Occ o : Occurrences.scan(unit.cu())) {
            if (System.nanoTime() >= deadlineNanos) {
                break; // budget exhausted — safe-degrade the tail (partial result, never wrong)
            }
            if (!isMemberUseSite(o.kind())) {
                continue;
            }
            String owner = enclosingTypeFqn(o.node());
            if (owner == null) {
                continue; // a local/anonymous type's use-site has no canonical owner — skip (oracle does too)
            }
            MemberDependency dep = resolveMember(o, owner);
            if (dep != null) {
                out.add(dep);
            }
        }
        return new ArrayList<>(out);
    }

    /**
     * Whole-file <em>override</em> extraction behind the QA {@code resolve-file} surface: for every
     * method declared in {@code unit}, an {@code OVERRIDE} edge to each direct ancestor method it
     * overrides / implements (same name + erased parameter list). Reuses the same {@code md.resolve()} +
     * ancestor scan as {@link #addOverrides}, but carries <em>both</em> descriptors so the row is a
     * self-contained {@code subDesc → superDesc} edge diffable against the javac oracle's
     * {@code Elements.overrides} scan. Purely additive: it touches no shared type/member primitive, so
     * the type and member axes are unaffected. Deduped per {@code (sub, super)}. A method whose
     * declaration does not resolve safe-degrades to a {@code resolved=false} row keyed by its simple name.
     */
    public List<MethodOverride> resolveFileOverrides(ParsedUnit unit) {
        return resolveFileOverrides(unit, Long.MAX_VALUE);
    }

    /** As above, bounded by an absolute wall-clock {@code deadlineNanos} ({@link System#nanoTime} basis). */
    public List<MethodOverride> resolveFileOverrides(ParsedUnit unit, long deadlineNanos) {
        Set<MethodOverride> out = new LinkedHashSet<>();
        for (MethodDeclaration md : unit.cu().findAll(MethodDeclaration.class)) {
            if (System.nanoTime() >= deadlineNanos) {
                break; // budget exhausted — safe-degrade the tail (partial result, never wrong)
            }
            collectOverrides(md, out);
        }
        return new ArrayList<>(out);
    }

    /**
     * Append an {@code OVERRIDE subDesc → superDesc} edge for {@code md} to each direct ancestor method
     * it overrides / implements — the same {@code md.resolve()} + {@code getAncestors(true)} + erased
     * name/param match as {@link #addOverrides}, but carrying <em>both</em> the overriding method's
     * descriptor and each overridden ancestor's, so the row is a self-contained edge. Guarded down to
     * {@link Throwable}: a method whose declaration does not resolve contributes one
     * {@code resolved=false} row keyed by its simple name (a safe-degraded miss, never a guessed
     * descriptor), matching the oracle's silent skip of an unresolved method.
     */
    private void collectOverrides(MethodDeclaration md, Set<MethodOverride> out) {
        if (!isNavigableType(md)) {
            return;     // anonymous / local / enum-constant-body class — no navigable declaring-type
                        // FQN, so its override edge can't be named consistently against the oracle
                        // (which renders such a type's qualified name empty); skip on both sides.
        }
        try {
            ResolvedMethodDeclaration rm = md.resolve();
            String subDesc = memberDescriptor(rm);
            String name = rm.getName();
            int n = rm.getNumberOfParams();
            for (ResolvedReferenceType ancestor : rm.declaringType().getAncestors(true)) {
                ResolvedReferenceTypeDeclaration decl = ancestor.getTypeDeclaration().orElse(null);
                if (decl == null) {
                    continue;
                }
                for (ResolvedMethodDeclaration cand : decl.getDeclaredMethods()) {
                    if (cand.getName().equals(name) && cand.getNumberOfParams() == n && sameParams(rm, cand)) {
                        out.add(new MethodOverride(subDesc, memberDescriptor(cand), true));
                    }
                }
            }
        } catch (Throwable t) {
            if (DEBUG) {
                t.printStackTrace();
            }
            out.add(new MethodOverride(md.getNameAsString(), md.getNameAsString(), false));
        }
    }

    /** The use-site kinds the member axis resolves: calls, ctors, method/ctor refs, and field/name accesses. */
    private static boolean isMemberUseSite(OccurrenceKind kind) {
        return switch (kind) {
            case CALL, INSTANTIATION, METHOD_REF, NAME, FIELD_ACCESS -> true;
            case TYPE_REF, ANNOTATION -> false;
        };
    }

    /**
     * Resolve one member use-site to its descriptor, guarded down to {@link Throwable} (safe-degrade —
     * never a wrong answer). A {@code NAME}/{@code FIELD_ACCESS} routes through the ambiguous-name
     * resolver (the field path); every other kind resolves via the committed role. A method binds a
     * {@code MEMBERREF declType#name(params)}, a constructor a {@code MEMBERREF declType#<init>(params)},
     * a field / enum-constant a {@code FIELDREF declType#field}. Returns {@code null} to <em>skip</em> a
     * name that resolves to a non-field value (a local/param/type — not the field axis); a
     * {@code resolved=false} entry on any miss.
     */
    private MemberDependency resolveMember(Occurrences.Occ o, String owner) {
        if (o.kind() == OccurrenceKind.NAME || o.kind() == OccurrenceKind.FIELD_ACCESS) {
            return resolveFieldUse(o, owner);
        }
        try {
            Object d = resolveCommitted(o);
            if (d instanceof RecordImplicitMember impl) {
                // A record's implicit accessor / canonical ctor hand-resolved by the cross-file fallback.
                // Byte-identical to a real member (plain MEMBERREF); the implicit provenance lives on the
                // record's SYNTHETIC node (inducingAnnotation == "record"), not on this use's label.
                return new MemberDependency(MemberDependency.MEMBERREF, owner,
                        recordImplicitDescriptor(impl), true);
            }
            if (d instanceof ResolvedConstructorDeclaration rc) {
                return new MemberDependency(memberLabel(rc), owner, constructorDescriptor(rc), true);
            }
            if (d instanceof ResolvedMethodDeclaration rm) {
                return new MemberDependency(memberLabel(rm), owner, memberDescriptor(rm), true);
            }
            // A method-like use-site that resolved to neither a method nor a constructor: degrade.
            return new MemberDependency(MemberDependency.MEMBERREF, owner, o.targetName(), false);
        } catch (Throwable t) {
            if (DEBUG) {
                t.printStackTrace();
            }
            return new MemberDependency(MemberDependency.MEMBERREF, owner, o.targetName(), false);
        }
    }

    /**
     * The field axis: resolve a syntactically ambiguous {@code NAME}/{@code FIELD_ACCESS} use-site
     * through the <em>same</em> {@link JavaParserFacade#solve} a real {@code find_references} uses, to a
     * {@link ResolvedValueDeclaration}. If it is a field or enum constant, emit
     * {@code FIELDREF declType#field}; if it is a local/param/pattern value, return {@code null} to skip
     * (definitively not the field axis, so no row at all). An unsolved name safe-degrades to a
     * {@code resolved=false} entry keyed by its simple name (never a guessed descriptor).
     */
    private MemberDependency resolveFieldUse(Occurrences.Occ o, String owner) {
        try {
            JavaParserFacade facade = JavaParserFacade.get(typeSolver);
            SymbolReference<? extends ResolvedValueDeclaration> ref = o.node() instanceof FieldAccessExpr fa
                    ? facade.solve(fa)
                    : facade.solve((NameExpr) o.node());
            if (!ref.isSolved()) {
                return new MemberDependency(MemberDependency.FIELDREF, owner, o.targetName(), false);
            }
            ResolvedValueDeclaration decl = ref.getCorrespondingDeclaration();
            String desc = fieldDescriptor(decl);
            return desc == null
                    ? null // a local/param/type — resolved, but not a field: skip (no emission)
                    : new MemberDependency(fieldLabel(decl), owner, desc, true);
        } catch (Throwable t) {
            if (DEBUG) {
                t.printStackTrace();
            }
            return new MemberDependency(MemberDependency.FIELDREF, owner, o.targetName(), false);
        }
    }

    /**
     * The member label for a resolved method/constructor: {@link MemberDependency#MEMBERREF_SYNTHETIC}
     * when its backing AST is a synthetic (e.g. Lombok-generated) node injected by
     * {@link SyntheticAugmentation}, else plain {@link MemberDependency#MEMBERREF}. Jar/JDK-backed decls
     * have an empty {@code toAst()} → never synthetic. Pure tagging — the descriptor is identical either way.
     */
    private static String memberLabel(Object decl) {
        return isSyntheticDecl(decl) ? MemberDependency.MEMBERREF_SYNTHETIC : MemberDependency.MEMBERREF;
    }

    /** The field label, {@link MemberDependency#FIELDREF_SYNTHETIC} for a synthetic-backed field, else {@link MemberDependency#FIELDREF}. */
    private static String fieldLabel(Object decl) {
        return isSyntheticDecl(decl) ? MemberDependency.FIELDREF_SYNTHETIC : MemberDependency.FIELDREF;
    }

    /** True if the resolved declaration's backing AST is a synthetic injected node (empty {@code toAst()} → false). */
    private static boolean isSyntheticDecl(Object decl) {
        if (!(decl instanceof AssociableToAST associable)) {
            return false;
        }
        return associable.toAst().map(JavaParserEngine::isSynthetic).orElse(false);
    }

    /**
     * The erased descriptor of a hand-resolved record implicit member — byte-identical to a real member's:
     * {@code declTypeFqn#name()} for an accessor (0-arg), {@code declTypeFqn#<init>(fqnParam,…)} for the
     * canonical constructor (FQN-erased component types, so it matches the javac oracle).
     */
    private static String recordImplicitDescriptor(RecordImplicitMember impl) {
        RecordDeclaration rd = impl.record();
        String owner = rd.getFullyQualifiedName().orElse(rd.getNameAsString());
        return impl.constructor()
                ? owner + "#<init>(" + String.join(",", impl.fqnParams()) + ")"
                : owner + '#' + impl.name() + "()";
    }

    /**
     * The canonical member descriptor {@code declTypeFqn#name(erasedParam,…)} of a resolved method — the
     * byte-identity contract shared with the javac oracle. The declaring type is the type that declares
     * the method ({@code rm.declaringType()}, an inherited call's declaring supertype), and the params are
     * read from the <em>declaration</em> (not call-site-inferred), each erased via {@link #erasedParam}.
     */
    private String memberDescriptor(ResolvedMethodDeclaration rm) {
        return rm.declaringType().getQualifiedName() + '#' + rm.getName() + erasedParams(rm);
    }

    /**
     * The canonical constructor descriptor {@code declTypeFqn#<init>(erasedParam,…)} of a resolved
     * constructor — the byte-identity contract shared with the javac oracle, whose ctor {@code Element}'s
     * simple name is already {@code <init>}. The declaring type is {@code rc.declaringType()}; params are
     * the declaration's formals, each erased via {@link #erasedParam} (so overloads stay distinct).
     */
    private String constructorDescriptor(ResolvedConstructorDeclaration rc) {
        return rc.declaringType().getQualifiedName() + "#<init>" + erasedParams(rc);
    }

    /**
     * The canonical field descriptor {@code declTypeFqn#field} of a resolved value — the byte-identity
     * contract shared with the javac oracle. A field keys on its <em>declaring</em> type
     * ({@code declaringType()}, so an inherited field attributes to the declaring supertype); an enum
     * constant has no {@code declaringType()} of its own, but its type <em>is</em> its enum, so that is
     * the declaring type. Returns {@code null} for any other value (local/param/pattern) — not the field
     * axis, so the caller skips it.
     */
    private String fieldDescriptor(ResolvedValueDeclaration v) {
        if (v.isField()) {
            return v.asField().declaringType().getQualifiedName() + '#' + v.getName();
        }
        if (v.isEnumConstant()) {
            com.github.javaparser.resolution.types.ResolvedType t = v.getType();
            return t.isReferenceType() ? t.asReferenceType().getQualifiedName() + '#' + v.getName() : null;
        }
        return null;
    }

    /** The erased {@code (param,…)} suffix of a resolved method-like, each param erased via {@link #erasedParam}. */
    private String erasedParams(ResolvedMethodLikeDeclaration m) {
        StringBuilder sb = new StringBuilder("(");
        for (int i = 0; i < m.getNumberOfParams(); i++) {
            if (i > 0) {
                sb.append(',');
            }
            sb.append(erasedParam(m.getParam(i).getType()));
        }
        return sb.append(')').toString();
    }

    /**
     * Render one resolved parameter type as its erasure, matching {@code Types.erasure} on the oracle side:
     * primitive/{@code void} → its keyword; array → {@code <erased component>[]} (varargs {@code T...} is
     * already an array type, so no special-casing); reference type → its raw canonical FQN with no type
     * arguments (dotted nested names {@code Outer.Inner}); type variable → the erasure of its leftmost
     * bound ({@code <T extends Number>} → {@code java.lang.Number}; unbounded → {@code java.lang.Object}).
     */
    private String erasedParam(com.github.javaparser.resolution.types.ResolvedType t) {
        if (t.isArray()) {
            return erasedParam(t.asArrayType().getComponentType()) + "[]";
        }
        if (t.isTypeVariable()) {
            var bounds = t.asTypeVariable().asTypeParameter().getBounds();
            return bounds.isEmpty() ? "java.lang.Object" : erasedParam(bounds.get(0).getType());
        }
        if (t.isReferenceType()) {
            return t.asReferenceType().getQualifiedName(); // raw FQN, no type args
        }
        return t.describe(); // primitive / void
    }

    /** The canonical FQN of the nearest enclosing declared type of {@code node}, or {@code null}. */
    private static String enclosingTypeFqn(Node node) {
        TypeDeclaration<?> td = node.findAncestor(TypeDeclaration.class).orElse(null);
        return td == null ? null : td.getFullyQualifiedName().orElse(null);
    }

    /** Pack a 1-based {@code (line, col)} into one long key for the supertype owner map. */
    private static long posKey(int line, int col) {
        return ((long) line << 20) | (col & 0xFFFFF);
    }

    /** Resolve one {@code extends}/{@code implements} type and append its edge; guarded — skip on miss. */
    private void addSupertype(List<ResolvedHierarchy> out, HierarchyKind kind, int[] at, ClassOrInterfaceType type) {
        try {
            var rt = type.resolve();
            if (!rt.isReferenceType()) {
                return;
            }
            ResolvedReferenceType ref = rt.asReferenceType();
            ResolvedTarget target = ref.getTypeDeclaration()
                    .map(this::describe)                       // project decl → locatable; jar/JDK → external
                    .orElseGet(() -> {                         // resolvable name but no declaration handle
                        String fqn = safe(ref::getQualifiedName);
                        return new ResolvedTarget(fqn, fqn, null, -1, -1, DeclKind.OTHER);
                    });
            out.add(new ResolvedHierarchy(kind, at[0], at[1], target));
        } catch (Throwable t) {
            if (DEBUG) t.printStackTrace();
        }
    }

    /**
     * Append an {@code OVERRIDES} relation for {@code md} to each <b>direct</b> ancestor method it
     * overrides/implements (same name + erased parameter list). Guarded — a method that does not
     * override, or whose ancestors don't resolve, contributes nothing.
     */
    private void addOverrides(List<ResolvedHierarchy> out, MethodDeclaration md) {
        try {
            ResolvedMethodDeclaration rm = md.resolve();
            int[] at = namePos(md.getName());
            String name = rm.getName();
            int n = rm.getNumberOfParams();
            for (ResolvedReferenceType ancestor : rm.declaringType().getAncestors(true)) {
                ResolvedReferenceTypeDeclaration decl = ancestor.getTypeDeclaration().orElse(null);
                if (decl == null) {
                    continue;
                }
                for (ResolvedMethodDeclaration cand : decl.getDeclaredMethods()) {
                    if (cand.getName().equals(name) && cand.getNumberOfParams() == n && sameParams(rm, cand)) {
                        out.add(new ResolvedHierarchy(HierarchyKind.OVERRIDES, at[0], at[1], describe(cand)));
                    }
                }
            }
        } catch (Throwable t) {
            if (DEBUG) t.printStackTrace();
        }
    }

    /**
     * True if {@code md} is a direct member of a <em>named</em>, FQN-bearing type (top-level or nested) —
     * not an anonymous class, an enum-constant body, or a local class. Only such a method has a
     * navigable declaring-type FQN for its override descriptor; the javac oracle renders the others'
     * qualified name empty, so both sides skip them to keep the override edge set apples-to-apples.
     */
    private static boolean isNavigableType(MethodDeclaration md) {
        return md.getParentNode().orElse(null) instanceof TypeDeclaration<?> td
                && td.getFullyQualifiedName().isPresent()
                && !(td instanceof ClassOrInterfaceDeclaration c && c.isLocalClassDeclaration());
    }

    /** True if two same-arity methods have erasure-equal parameter types (the override-match test). */
    private static boolean sameParams(ResolvedMethodLikeDeclaration a, ResolvedMethodLikeDeclaration b) {
        for (int i = 0; i < a.getNumberOfParams(); i++) {
            int idx = i;
            if (!safe(() -> a.getParam(idx).getType().describe())
                    .equals(safe(() -> b.getParam(idx).getType().describe()))) {
                return false;
            }
        }
        return true;
    }

    /** 1-based {@code [line, col]} of a declaration's name node (the moniker-bridge attribution key). */
    private static int[] namePos(com.github.javaparser.ast.expr.SimpleName name) {
        return name.getBegin().map(p -> new int[] {p.line, p.column}).orElse(new int[] {-1, -1});
    }

    /** A resolved declaration → engine-neutral {@link ResolvedTarget} (fqn/signature/site/kind). */
    private ResolvedTarget describe(Object r) {
        if (r instanceof RecordImplicitMember impl) {
            return describeRecordImplicit(impl);
        }
        ResolvedTarget synthetic = syntheticTarget(r);
        if (synthetic != null) {
            return synthetic;
        }
        Loc loc = locate(r);
        if (r instanceof ResolvedMethodLikeDeclaration m) {
            DeclKind kind = m instanceof ResolvedConstructorDeclaration ? DeclKind.CONSTRUCTOR : DeclKind.METHOD;
            return new ResolvedTarget(safe(m::getQualifiedName), safe(m::getQualifiedSignature),
                    loc.file(), loc.line(), loc.col(), kind);
        }
        if (r instanceof ResolvedTypeDeclaration t) {
            String fqn = safe(t::getQualifiedName);
            return new ResolvedTarget(fqn, fqn, loc.file(), loc.line(), loc.col(), typeKind(t));
        }
        if (r instanceof ResolvedValueDeclaration v) {
            String type = safe(() -> v.getType().describe());
            return new ResolvedTarget(v.getName(), type + " " + v.getName(),
                    loc.file(), loc.line(), loc.col(), DeclKind.FIELD);
        }
        if (r instanceof com.github.javaparser.resolution.types.ResolvedType rt) {
            // A reference type carries a type *declaration*; unwrap to it so a reference to a PROJECT
            // type locates its source (→ real moniker app/Foo#), not the external-phantom fallback
            // (task-11c). A jar/JDK type's declaration has no AST → still resolves to a ~fqn phantom.
            if (rt.isReferenceType()) {
                Optional<ResolvedReferenceTypeDeclaration> decl = rt.asReferenceType().getTypeDeclaration();
                if (decl.isPresent()) {
                    return describe(decl.get());
                }
            }
            String desc = safe(rt::describe);
            return new ResolvedTarget(desc, desc, loc.file(), loc.line(), loc.col(), DeclKind.OTHER);
        }
        String s = String.valueOf(r);
        return new ResolvedTarget(s, s, loc.file(), loc.line(), loc.col(), DeclKind.OTHER);
    }

    /**
     * If {@code r} resolved to a member injected by {@link SyntheticAugmentation}, describe it as a
     * <b>synthetic</b> target anchored on its nearest <em>real</em> ancestor type (the site the moniker
     * bridge attributes to) plus the chain of synthetic enclosing types and the member's erased params —
     * the facts {@link jcma.index.SyntheticMonikers} needs to reproduce the index-time moniker. Returns
     * {@code null} for a normal (source/jar/JDK) declaration, so {@code describe()} falls through to its
     * existing path — additive, zero regression.
     */
    private ResolvedTarget syntheticTarget(Object r) {
        if (!(r instanceof AssociableToAST associable)) {
            return null;
        }
        Node node = associable.toAst().orElse(null);
        if (node == null) {
            return null;
        }
        // Native implicit record member: with resolver-bearing source solvers (Path A), JavaParser
        // resolves a record's implicit accessor / canonical ctor natively (see the recognizer). Re-mint
        // via the same SyntheticMonikers key the index half (RecordProvider) used, so the resolved edge
        // lands on the synthetic index node (the moniker-consistency invariant). Only reachable with
        // synthesis on: resolveCallOrRecord/resolveInstantiationOrRecord already safe-degrade these to a
        // miss when synthesis is off, so no confirmed edge (let alone this re-mint) is produced then.
        if (node instanceof RecordDeclaration rd && isNativeImplicitRecordMember(r)) {
            if (r instanceof ResolvedConstructorDeclaration) {
                return describeRecordImplicit(new RecordImplicitMember(
                        rd, rd.getNameAsString(), true, erasedParams(rd.getParameters()), List.of()));
            }
            ResolvedMethodDeclaration rm = (ResolvedMethodDeclaration) r;
            return describeRecordImplicit(new RecordImplicitMember(
                    rd, rm.getName(), false, List.of(), List.of()));
        }
        if (!isSynthetic(node)) {
            return null;
        }
        DeclKind kind;
        String name;
        List<String> params = List.of();
        if (node instanceof MethodDeclaration md) {
            kind = DeclKind.METHOD;
            name = md.getNameAsString();
            params = erasedParams(md.getParameters());
        } else if (node instanceof ConstructorDeclaration cd) {
            kind = DeclKind.CONSTRUCTOR;
            name = cd.getNameAsString();
            params = erasedParams(cd.getParameters());
        } else if (node instanceof VariableDeclarator vd) {
            kind = DeclKind.FIELD;
            name = vd.getNameAsString();
        } else if (node instanceof FieldDeclaration fd) {
            kind = DeclKind.FIELD;
            name = fd.getVariable(0).getNameAsString();
        } else if (node instanceof TypeDeclaration<?> td) {
            kind = DeclKind.CLASS;
            name = td.getNameAsString();
        } else {
            return null;
        }
        // Walk to the nearest REAL ancestor type, recording the synthetic types passed through (a builder
        // chain). findAncestor never returns the node itself, so a synthetic TYPE node contributes its own
        // name via `name`, not via the path.
        List<String> synthPath = new ArrayList<>();
        TypeDeclaration<?> owner = node.findAncestor(TypeDeclaration.class).orElse(null);
        while (owner != null && isSynthetic(owner)) {
            synthPath.add(0, owner.getNameAsString());
            owner = owner.findAncestor(TypeDeclaration.class).orElse(null);
        }
        if (owner == null) {
            return null;
        }
        Loc site = locateNode(owner);
        if (site.file() == null) {
            return null;
        }
        return new ResolvedTarget(name, name, site.file(), site.line(), site.col(), kind,
                new ResolvedTarget.Synthetic(synthPath, name, params));
    }

    /**
     * Describe a hand-resolved record implicit member as a <b>synthetic</b> {@link ResolvedTarget} anchored
     * on the record type's real source site — so the moniker bridge mints its moniker via the same {@link
     * jcma.index.SyntheticMonikers} the indexer ({@code RecordProvider}) used, and a cross-file reference /
     * go-to-def lands on the index-time node (the moniker-consistency invariant). {@code typePath} is empty:
     * the implicit member sits directly on the real record type (no synthetic enclosing type). The carrier's
     * params are the <em>written</em> (generics-erased) component types — the moniker key, not the FQN form.
     */
    private ResolvedTarget describeRecordImplicit(RecordImplicitMember impl) {
        RecordDeclaration rd = impl.record();
        Loc site = locateNode(rd);
        String fqn = rd.getFullyQualifiedName().orElse(rd.getNameAsString());
        DeclKind kind = impl.constructor() ? DeclKind.CONSTRUCTOR : DeclKind.METHOD;
        return new ResolvedTarget(fqn, fqn, site.file(), site.line(), site.col(), kind,
                new ResolvedTarget.Synthetic(List.of(), impl.name(), impl.writtenParams()));
    }

    /**
     * True if {@code r} is a record's <b>implicit</b> member (a component accessor or the canonical
     * constructor) that JavaParser materialized <em>natively</em> under Path A. Recognized structurally:
     * the implicit member has no source body, so its {@code toAst()} is the {@link RecordDeclaration}
     * itself — whereas an <em>explicit</em> accessor/ctor's {@code toAst()} is its own {@code
     * MethodDeclaration}/{@code ConstructorDeclaration}, which cleanly excludes the yield-to-real case.
     * The shared discriminator behind two behaviors: {@code syntheticTarget} re-mints it onto the
     * SyntheticMonikers key (synthesis on), and the record-aware resolve entry points safe-degrade it to
     * a miss (synthesis off) so the record feature is uniformly off on both halves.
     */
    private static boolean isNativeImplicitRecordMember(Object r) {
        if (!(r instanceof ResolvedMethodDeclaration || r instanceof ResolvedConstructorDeclaration)) {
            return false;
        }
        return r instanceof AssociableToAST a && a.toAst().orElse(null) instanceof RecordDeclaration;
    }

    /** True if {@code node} (or its parent — a field's {@code toAst()} may be the VariableDeclarator) is injected. */
    private static boolean isSynthetic(Node node) {
        if (node.containsData(SyntheticAugmentation.SYNTHETIC)) {
            return true;
        }
        return node.getParentNode().map(p -> p.containsData(SyntheticAugmentation.SYNTHETIC)).orElse(false);
    }

    /** Generics-erased textual parameter types of an injected member (the moniker key). */
    private static List<String> erasedParams(List<Parameter> parameters) {
        List<String> out = new ArrayList<>(parameters.size());
        for (Parameter p : parameters) {
            out.add(Signatures.eraseGenerics(p.getType().asString()));
        }
        return out;
    }

    private static DeclKind typeKind(ResolvedTypeDeclaration t) {
        try {
            if (t.isInterface()) {
                return DeclKind.INTERFACE;
            }
            if (t.isEnum()) {
                return DeclKind.ENUM;
            }
            if (t.isAnnotation()) {
                return DeclKind.ANNOTATION;
            }
            return DeclKind.CLASS;
        } catch (Throwable ignore) {
            return DeclKind.OTHER;
        }
    }

    /** Neutral facts for a safe-degrading miss (the node-inspecting half of the M0 FailureClassifier). */
    private static ResolveFailure failureOf(Node node, Throwable t) {
        String msg = t.getMessage() == null ? "" : t.getMessage().replaceAll("\\s+", " ").trim();
        return failure(node, t.getClass().getSimpleName(), msg, t instanceof StackOverflowError);
    }

    /**
     * Neutral facts for an ambiguous name that resolved to <em>neither</em> a value nor a type — the
     * same facts the equivalent {@code UnsolvedSymbolException} carries, so the classifier buckets it
     * identically (typically {@code MISSING_CLASSPATH}). No exception is thrown: the non-throwing
     * {@code solve()}/{@code solveType()} reported the miss cleanly; this only records its cause.
     */
    private static ResolveFailure unsolvedName(Node node, String name) {
        return failure(node, "UnsolvedSymbolException", "Unsolved symbol : " + name, false);
    }

    private static ResolveFailure failure(Node node, String throwableType, String message, boolean stackOverflow) {
        return new ResolveFailure(throwableType, message, stackOverflow,
                involvesLambdaOrMethodRef(node), inPatternRecordSealed(node),
                involvesVar(node), hasTypeArguments(node));
    }

    private static boolean involvesLambdaOrMethodRef(Node node) {
        if (node instanceof MethodReferenceExpr) {
            return true;
        }
        if (node.findAncestor(LambdaExpr.class).isPresent()
                || node.findAncestor(MethodReferenceExpr.class).isPresent()) {
            return true;
        }
        if (node instanceof MethodCallExpr mce) {
            return mce.getArguments().stream()
                    .anyMatch(a -> a instanceof LambdaExpr || a instanceof MethodReferenceExpr);
        }
        return false;
    }

    private static boolean inPatternRecordSealed(Node node) {
        if (node.findAncestor(com.github.javaparser.ast.expr.PatternExpr.class).isPresent()
                || node.findAncestor(RecordDeclaration.class).isPresent()) {
            return true;
        }
        return node.findAncestor(InstanceOfExpr.class).map(io -> io.getPattern().isPresent()).orElse(false);
    }

    private static boolean involvesVar(Node node) {
        return node.findAncestor(VariableDeclarator.class).map(vd -> vd.getType().isVarType()).orElse(false);
    }

    private static boolean hasTypeArguments(Node node) {
        return node instanceof NodeWithTypeArguments<?> nwta
                && nwta.getTypeArguments().isPresent() && !nwta.getTypeArguments().get().isEmpty();
    }

    private static String safe(java.util.function.Supplier<String> s) {
        try {
            return s.get();
        } catch (Throwable t) {
            return "?";
        }
    }

    // ---------------------------------------------------------------- node lookup + locate

    /** The smallest-range node of the given AST type(s) whose range contains {@code pos}. */
    @SafeVarargs
    private static Node smallestEnclosing(ParsedUnit unit, Position pos, Class<? extends Node>... types) {
        com.github.javaparser.Position jp = new com.github.javaparser.Position(pos.line(), pos.col());
        Node best = null;
        long bestSpan = Long.MAX_VALUE;
        for (Class<? extends Node> type : types) {
            for (Node n : unit.cu().findAll(type)) {
                var range = n.getRange().orElse(null);
                if (range == null || !range.contains(jp)) {
                    continue;
                }
                long span = (long) (range.end.line - range.begin.line) * 1_000_000
                        + (range.end.column - range.begin.column);
                if (span < bestSpan) {
                    bestSpan = span;
                    best = n;
                }
            }
        }
        return best;
    }

    /** Declaration site of a resolved symbol; {@link Loc#EXTERNAL} when it lives in a jar/the JDK. */
    private record Loc(Path file, int line, int col) {
        static final Loc EXTERNAL = new Loc(null, -1, -1);
    }

    private Loc locate(Object resolved) {
        Node n = resolved instanceof AssociableToAST a ? a.toAst().orElse(null) : null;
        return n == null ? Loc.EXTERNAL : locateNode(n);
    }

    /** The source site of an AST {@code node} (its file + range begin), or {@link Loc#EXTERNAL} on failure. */
    private static Loc locateNode(Node n) {
        try {
            Path file = n.findCompilationUnit()
                    .flatMap(CompilationUnit::getStorage)
                    .map(CompilationUnit.Storage::getPath)
                    .orElse(null);
            int line = n.getRange().map(r -> r.begin.line).orElse(-1);
            int col = n.getRange().map(r -> r.begin.column).orElse(-1);
            return file == null ? Loc.EXTERNAL : new Loc(file, line, col);
        } catch (Throwable t) {
            return Loc.EXTERNAL;
        }
    }

    // ---------------------------------------------------------------- reusable stable solver

    /**
     * Wraps an immutable input solver (a {@link JarTypeSolver} or {@link ReflectionTypeSolver}) so it
     * can be re-added to a fresh {@code CombinedTypeSolver} on every {@link #refresh()} without its
     * index being rebuilt and without the one-parent rule tripping (task-11c). The inner solver's
     * parent is fixed to this wrapper once; the wrapper's own parent is re-settable, so each rebuild
     * re-points the delegation chain at the current combined solver while the wrapped index is reused.
     */
    private static final class StableSolver implements TypeSolver {

        private final TypeSolver inner;
        private TypeSolver parent;

        StableSolver(TypeSolver inner) {
            this.inner = inner;
            inner.setParent(this); // inner delegates upward through this wrapper (set exactly once)
        }

        @Override
        public TypeSolver getParent() {
            return parent;
        }

        @Override
        public void setParent(TypeSolver parent) {
            this.parent = parent; // lenient: a fresh combined solver re-parents us on each rebuild
        }

        @Override
        public SymbolReference<ResolvedReferenceTypeDeclaration> tryToSolveType(String name) {
            return inner.tryToSolveType(name);
        }

        @Override
        public SymbolReference<ResolvedReferenceTypeDeclaration> tryToSolveTypeInModule(String module, String name) {
            return inner.tryToSolveTypeInModule(module, name);
        }
    }
}

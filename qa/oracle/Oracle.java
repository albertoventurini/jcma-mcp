import com.sun.source.tree.AnnotatedTypeTree;
import com.sun.source.tree.AnnotationTree;
import com.sun.source.tree.ArrayTypeTree;
import com.sun.source.tree.BindingPatternTree;
import com.sun.source.tree.ClassTree;
import com.sun.source.tree.CompilationUnitTree;
import com.sun.source.tree.DeconstructionPatternTree;
import com.sun.source.tree.InstanceOfTree;
import com.sun.source.tree.LambdaExpressionTree;
import com.sun.source.tree.MemberReferenceTree;
import com.sun.source.tree.MemberSelectTree;
import com.sun.source.tree.MethodInvocationTree;
import com.sun.source.tree.MethodTree;
import com.sun.source.tree.NewArrayTree;
import com.sun.source.tree.NewClassTree;
import com.sun.source.tree.ParameterizedTypeTree;
import com.sun.source.tree.Tree;
import com.sun.source.tree.TypeCastTree;
import com.sun.source.tree.TypeParameterTree;
import com.sun.source.tree.VariableTree;
import com.sun.source.tree.WildcardTree;
import com.sun.source.util.JavacTask;
import com.sun.source.util.SourcePositions;
import com.sun.source.util.TreePath;
import com.sun.source.util.TreePathScanner;
import com.sun.source.util.Trees;

import javax.lang.model.element.Element;
import javax.lang.model.element.ElementKind;
import javax.lang.model.element.ExecutableElement;
import javax.lang.model.element.TypeElement;
import javax.lang.model.element.VariableElement;
import javax.lang.model.type.ArrayType;
import javax.lang.model.type.DeclaredType;
import javax.lang.model.type.TypeKind;
import javax.lang.model.type.TypeMirror;
import javax.lang.model.util.Elements;
import javax.lang.model.util.Types;
import javax.tools.JavaCompiler;
import javax.tools.JavaFileObject;
import javax.tools.StandardJavaFileManager;
import javax.tools.ToolProvider;

import java.io.IOException;
import java.io.PrintWriter;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Deque;
import java.util.HashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeSet;
import java.util.stream.Stream;

/**
 * The javac AST accuracy oracle for the jcma dependency-resolution QA harness. Run as a JDK
 * single-file source-launch ({@code java Oracle.java <out.tsv> <classpath> <srcRoot>...}); needs no
 * build wiring and never touches jcma's sources, so the "no javac in the native path" rule is
 * untouched — this is stock-JDK QA tooling.
 *
 * <p>It full-compiles ({@code parse() + analyze()}) every source under the given roots with the given
 * classpath, then walks each compilation unit with a {@link TreePathScanner}. For every declared type
 * (top-level + nested) it emits, deduped, line-oriented TSV — the exact shape {@code jcma resolve-file}
 * produces, so the two are diffed directly:
 * <pre>
 *   SUPERTYPE       &lt;ownerFqn&gt; &lt;depFqn&gt;   # a direct extends/implements target
 *   TYPEREF         &lt;ownerFqn&gt; &lt;depFqn&gt;   # a type written in source (jcma's navigation contract)
 *   TYPEREF_INFERRED &lt;ownerFqn&gt; &lt;depFqn&gt;  # a type only javac infers: `var` local / implicit lambda param
 *   MEMBERREF       &lt;ownerFqn&gt; &lt;declType&gt;#name(erasedParams)  # a method call / method-ref / constructor (#&lt;init&gt;)
 *   FIELDREF        &lt;ownerFqn&gt; &lt;declType&gt;#field   # a field or enum-constant use (keyed on the declaring type)
 *   OVERRIDE        &lt;subDesc&gt;  &lt;superDesc&gt;         # an overriding method → each direct ancestor method it overrides
 * </pre>
 *
 * <p>A type mention is collected at the same syntactic positions jcma's occurrence scan covers —
 * field/local/param types, method return/param/throws, type parameters and bounds, generic type
 * arguments, {@code extends}/{@code implements}, {@code new}, casts, {@code instanceof}, annotations —
 * reduced to the erased type-element FQN (type arguments are themselves recursed into, not flattened).
 * A {@code var} local or implicit lambda parameter has no type written in source: javac infers it, but
 * jcma's syntactic scan (like IntelliJ's Find Usages) cannot, so those go out as {@code TYPEREF_INFERRED}
 * — the comparator reports them as an out-of-contract category, not against headline recall. Primitives
 * and {@code java.lang.Object} are dropped. Each mention attributes to its nearest enclosing
 * <em>named</em> type (an anonymous/local class body attributes to the enclosing named type — matching
 * jcma's enclosing-type attribution).
 */
public final class Oracle {

    private final Trees trees;
    private final Types types;
    private final Elements elements;
    private final Set<String> rows = new TreeSet<>();
    /** Per-file source text cache for the synthetic-member span check (a member's decl may be in any unit). */
    private final Map<JavaFileObject, CharSequence> sourceCache = new HashMap<>();

    private Oracle(Trees trees, Types types, Elements elements) {
        this.trees = trees;
        this.types = types;
        this.elements = elements;
    }

    public static void main(String[] args) throws Exception {
        if (args.length < 3) {
            System.err.println("usage: java Oracle.java <out.tsv> <classpath> <srcRoot>...");
            System.exit(2);
        }
        Path out = Path.of(args[0]);
        String classpath = args[1];
        // Optional `--lombok <lombok.jar>` (anywhere after the classpath): run Lombok as javac's
        // annotation processor so generated members (getters/setters/builders) are attributed and their
        // uses can be labeled *_SYNTHETIC. Absent → the unchanged -proc:none path (no processing).
        String lombokJar = null;
        List<Path> roots = new ArrayList<>();
        for (int i = 2; i < args.length; i++) {
            if (args[i].equals("--lombok")) {
                lombokJar = args[++i];
            } else {
                roots.add(Path.of(args[i]));
            }
        }

        List<Path> sources = new ArrayList<>();
        for (Path root : roots) {
            if (Files.isDirectory(root)) {
                try (Stream<Path> walk = Files.walk(root)) {
                    walk.filter(p -> p.toString().endsWith(".java")).forEach(sources::add);
                }
            }
        }
        if (sources.isEmpty()) {
            System.err.println("oracle: no .java sources under " + roots);
            System.exit(1);
        }

        JavaCompiler compiler = ToolProvider.getSystemJavaCompiler();
        StandardJavaFileManager fm = compiler.getStandardFileManager(null, null, null);
        Iterable<? extends JavaFileObject> units = fm.getJavaFileObjectsFromPaths(sources);
        List<String> options = new ArrayList<>(List.of("-classpath", classpath));
        if (lombokJar != null) {
            // Lombok-only annotation processing (the MapStruct-etc. guard: only Lombok's processor is
            // named). javac attributes the generated members into the AST; the collector then detects
            // them by their missing source span and tags their uses *_SYNTHETIC.
            options.add("-processorpath");
            options.add(lombokJar);
            options.add("-processor");
            options.add("lombok.launch.AnnotationProcessorHider$AnnotationProcessor");
        } else {
            options.add("-proc:none");     // no annotation processing — we only need resolved types
        }

        JavacTask task = (JavacTask) compiler.getTask(
                new PrintWriter(System.err), fm, diagnostic -> { /* swallow: partial resolution is fine */ },
                options, null, units);
        Trees trees = Trees.instance(task);
        Oracle oracle = new Oracle(trees, task.getTypes(), task.getElements());

        Iterable<? extends CompilationUnitTree> parsed = task.parse();
        task.analyze();                    // attribute types so getElement resolves
        for (CompilationUnitTree cu : parsed) {
            oracle.new Collector().scan(cu, null);
        }

        Files.write(out, oracle.rows.stream().sorted().toList());
        System.err.println("oracle: " + oracle.rows.size() + " dependency rows from "
                + sources.size() + " source file(s) → " + out);
    }

    private void emit(String relation, String owner, String dep) {
        if (owner == null || dep == null || dep.isEmpty() || owner.isEmpty()) {
            return;
        }
        if (dep.equals("java.lang.Object") || owner.equals(dep)) {
            return;                        // Object is universal noise; a self-edge is not a dependency
        }
        rows.add(relation + "\t" + owner + "\t" + dep);
    }

    /**
     * The canonical member descriptor {@code declTypeFqn#name(erasedParam,…)} of a resolved method — the
     * byte-identity contract shared with jcma. The declaring type is the method's enclosing type (an
     * inherited call's declaring supertype); the params are the <em>declaration's</em> formal params
     * (type variables intact), each erased via {@link #erasedParam}.
     */
    private String memberDescriptor(ExecutableElement m) {
        Element owner = m.getEnclosingElement();
        String declType = owner instanceof TypeElement te ? te.getQualifiedName().toString() : "";
        StringBuilder sb = new StringBuilder();
        sb.append(declType).append('#').append(m.getSimpleName()).append('(');
        List<? extends VariableElement> params = m.getParameters();
        for (int i = 0; i < params.size(); i++) {
            if (i > 0) {
                sb.append(',');
            }
            sb.append(erasedParam(params.get(i).asType()));
        }
        return sb.append(')').toString();
    }

    /**
     * The canonical field descriptor {@code declTypeFqn#field} of a resolved field or enum constant — the
     * byte-identity contract shared with jcma. The declaring type is the field's enclosing element (an
     * inherited field's declaring supertype); an enum constant's enclosing element is its enum. No params.
     */
    private String fieldDescriptor(VariableElement v) {
        Element owner = v.getEnclosingElement();
        String declType = owner instanceof TypeElement te ? te.getQualifiedName().toString() : "";
        return declType + '#' + v.getSimpleName();
    }

    /**
     * Erase one parameter type to match jcma's rendering exactly. {@link Types#erasure} drops type
     * arguments and reduces a type variable to its leftmost bound's erasure ({@code <T extends Number>} →
     * {@code java.lang.Number}; unbounded → {@code java.lang.Object}); a declared type then renders as its
     * raw canonical FQN (dotted nested names {@code Outer.Inner}), an array as {@code <erased component>[]}
     * (varargs {@code T...} is already an array type → no special-casing), a primitive as its keyword.
     */
    private String erasedParam(TypeMirror t) {
        TypeMirror e = types.erasure(t);
        if (e.getKind() == TypeKind.ARRAY) {
            return erasedParam(((ArrayType) e).getComponentType()) + "[]";
        }
        if (e.getKind() == TypeKind.DECLARED) {
            Element el = ((DeclaredType) e).asElement();
            return el instanceof TypeElement te ? te.getQualifiedName().toString() : e.toString();
        }
        return e.toString(); // primitive / void
    }

    /**
     * Is this resolved method/constructor a <em>synthetic</em> (e.g. Lombok-generated) member? A
     * constructor's real-declaration token is the enclosing type's simple name (a real ctor's source
     * spells the class name, never {@code <init>}); a method's is its own name. See {@link #isGenerated}.
     */
    private boolean isSyntheticMember(ExecutableElement m) {
        String token = m.getKind() == ElementKind.CONSTRUCTOR
                ? enclosingSimpleName(m)
                : m.getSimpleName().toString();
        return isGenerated(m, token);
    }

    /** Is this resolved field/enum-constant a synthetic (generated) member? Its token is its own name. */
    private boolean isSyntheticField(VariableElement v) {
        return isGenerated(v, v.getSimpleName().toString());
    }

    /**
     * Is this resolved method/constructor a Java record's <b>language-implicit</b> member — a component
     * accessor or the canonical constructor the compiler synthesizes (never written in source)? Distinct
     * from {@link #isSyntheticMember} (a Lombok generator member): a language-implicit member gets
     * {@code MEMBERREF_IMPLICIT}, a generator one {@code MEMBERREF_SYNTHETIC}.
     *
     * <p>Two detectors, because javac reports the two origins differently (measured on JDK 25): the
     * synthesized <b>canonical constructor</b> is {@code Elements.Origin.MANDATED} (a written canonical
     * ctor is {@code EXPLICIT}); a synthesized <b>component accessor</b> is reported {@code EXPLICIT} like a
     * hand-written one, so it is instead detected structurally — a 0-arg method whose name is a record
     * component's <b>and</b> which has <b>no source tree</b> ({@code trees.getTree == null}; a hand-written
     * accessor brackets its own {@code METHOD} tree). The enclosing type must be a {@code RECORD} either way.
     */
    private boolean isLanguageImplicit(ExecutableElement m) {
        if (!(m.getEnclosingElement() instanceof TypeElement te) || te.getKind() != ElementKind.RECORD) {
            return false;
        }
        if (m.getKind() == ElementKind.CONSTRUCTOR) {
            return elements.getOrigin(m) == Elements.Origin.MANDATED;
        }
        if (m.getKind() == ElementKind.METHOD && m.getParameters().isEmpty() && trees.getTree(m) == null) {
            return te.getRecordComponents().stream()
                    .anyMatch(rc -> rc.getSimpleName().contentEquals(m.getSimpleName()));
        }
        return false;
    }

    /**
     * The synthetic-vs-real discriminator. A member is generated iff its enclosing type <b>is</b>
     * source-attributed <b>and</b> the member's own declaration span does not textually contain its
     * name-token. Lombok pins a generated member's tree to the source position that <em>induced</em> it
     * (a getter → its field, a setter/equals → {@code @Data}, a builder method → {@code @Builder}), so
     * {@code getValue()}'s span is the {@code value} field text, not a real method — its name is absent.
     * A hand-written member's span always brackets its own name.
     *
     * <p>Two gates are correctness-critical. (1) <b>Source-attributed owner</b>: an external classfile
     * member also lacks a source declaration, but is library — not synthetic — so it stays plain
     * MEMBERREF/FIELDREF (the conjunction the plan calls out). (2) <b>Valid own span required</b>: a
     * javac-<em>implicit</em> member (a defaulted no-arg constructor) has no source span at all
     * ({@code end < start}); that is not a Lombok member either, so it is left plain — symmetric with
     * jcma, whose {@code toAst()} for an implicit constructor is empty (never tagged synthetic).
     */
    private boolean isGenerated(Element member, String token) {
        Element enclosing = member.getEnclosingElement();
        if (!(enclosing instanceof TypeElement te) || trees.getPath(te) == null) {
            return false;                  // external / non-type owner → not synthetic (today's behavior)
        }
        Tree tree = trees.getTree(member);
        TreePath path = trees.getPath(member);
        if (tree == null || path == null) {
            return false;                  // no tree (e.g. implicit default ctor) → not a Lombok member
        }
        CompilationUnitTree cu = path.getCompilationUnit();
        SourcePositions sp = trees.getSourcePositions();
        long start = sp.getStartPosition(cu, tree);
        long end = sp.getEndPosition(cu, tree);
        CharSequence src = sourceOf(cu);
        if (start < 0 || end <= start || src == null || end > src.length()) {
            return false;                  // no valid own span (implicit member) → not Lombok
        }
        return !src.subSequence((int) start, (int) end).toString().contains(token);
    }

    /** The simple name of {@code member}'s enclosing type (the real-declaration token for a constructor). */
    private static String enclosingSimpleName(Element member) {
        Element e = member.getEnclosingElement();
        return e instanceof TypeElement te ? te.getSimpleName().toString() : "";
    }

    /** The source text of {@code cu}'s file (cached — a member's declaration may live in any unit). */
    private CharSequence sourceOf(CompilationUnitTree cu) {
        return sourceCache.computeIfAbsent(cu.getSourceFile(), f -> {
            try {
                return f.getCharContent(true);
            } catch (IOException e) {
                return "";
            }
        });
    }

    /** Walk one compilation unit, tracking the nearest enclosing named type as the attribution owner. */
    private final class Collector extends TreePathScanner<Void, Void> {

        private final Deque<String> owners = new ArrayDeque<>();
        private CharSequence src;          // this unit's source text, lazily read for span checks

        private String owner() {
            return owners.peek();
        }

        @Override
        public Void visitClass(ClassTree node, Void p) {
            Element el = trees.getElement(getCurrentPath());
            String fqn = (el instanceof TypeElement te) ? te.getQualifiedName().toString() : "";
            // Anonymous/local classes have an empty qualified name → attribute their bodies to the
            // nearest enclosing named type (jcma's enclosing-type rule), so push that instead.
            String pushed = fqn.isEmpty() ? owner() : fqn;
            owners.push(pushed == null ? "" : pushed);

            String owner = owner();
            if (!fqn.isEmpty()) {
                // Supertypes: the direct extends/implements targets of THIS type.
                collectSupertype(node.getExtendsClause(), fqn);
                for (Tree iface : node.getImplementsClause()) {
                    collectSupertype(iface, fqn);
                }
            }
            // The extends/implements clauses are also type mentions (the oracle double-counts, as the
            // plan specifies) — collected as TYPEREF here, attributed to the current owner.
            collectType(node.getExtendsClause(), owner);
            for (Tree iface : node.getImplementsClause()) {
                collectType(iface, owner);
            }
            // A sealed type's `permits` entries are type mentions (compile-time coupling to the
            // permitted subtypes) — jcma's type scan sees them, so the oracle must too.
            for (Tree permit : node.getPermitsClause()) {
                collectType(permit, owner);
            }
            for (TypeParameterTree tp : node.getTypeParameters()) {
                for (Tree bound : tp.getBounds()) {
                    collectType(bound, owner);
                }
            }
            Void r = super.visitClass(node, p);
            owners.pop();
            return r;
        }

        @Override
        public Void visitVariable(VariableTree node, Void p) {
            // A field/param/local with a written type is a syntactic mention jcma's scan sees (TYPEREF).
            // A `var` local or an implicit lambda parameter has NO type written in source — javac infers
            // it, but jcma's syntactic ClassOrInterfaceType scan (like IntelliJ's Find Usages) cannot
            // see it. Tag those TYPEREF_INFERRED so the comparator can report them out-of-contract
            // instead of charging them against the headline navigation recall.
            String relation = isInferredType(node) ? "TYPEREF_INFERRED" : "TYPEREF";
            collectType(node.getType(), owner(), relation);
            return super.visitVariable(node, p);
        }

        /**
         * Was this variable's type <em>inferred</em> (not written in source)? True for a {@code var}
         * local and for an implicit lambda parameter. The test is source-faithful: the type position
         * carries no text, the text {@code var}, or — for a lambda param whose synthesized type javac
         * pins to the name token — text equal to the parameter name.
         */
        private boolean isInferredType(VariableTree node) {
            Tree typeTree = node.getType();
            if (typeTree == null) {
                return true;                   // implicit lambda parameter: no type node at all
            }
            CompilationUnitTree cu = getCurrentPath().getCompilationUnit();
            SourcePositions sp = trees.getSourcePositions();
            long start = sp.getStartPosition(cu, typeTree);
            long end = sp.getEndPosition(cu, typeTree);
            if (start < 0 || end < 0 || end <= start) {
                return true;                   // no / zero-width span → synthesized type
            }
            CharSequence s = source();
            if (s == null || end > s.length()) {
                return false;
            }
            String text = s.subSequence((int) start, (int) end).toString().strip();
            if (text.isEmpty() || text.equals("var")) {
                return true;
            }
            // An implicit lambda parameter's synthesized type can be pinned to the parameter-name token
            // (`row -> …` resolves to EvaluationRow but spans "row"). An explicitly-typed param has a
            // distinct type token, so name-coincidence under a lambda parent means it was inferred.
            TreePath parent = getCurrentPath().getParentPath();
            boolean lambdaParam = parent != null && parent.getLeaf() instanceof LambdaExpressionTree;
            return lambdaParam && text.equals(node.getName().toString());
        }

        /** The current compilation unit's source text (cached; one Collector per unit). */
        private CharSequence source() {
            if (src == null) {
                try {
                    src = getCurrentPath().getCompilationUnit().getSourceFile().getCharContent(true);
                } catch (IOException e) {
                    src = "";
                }
            }
            return src;
        }

        @Override
        public Void visitMethod(MethodTree node, Void p) {
            collectType(node.getReturnType(), owner());
            for (Tree thrown : node.getThrows()) {
                collectType(thrown, owner());
            }
            for (TypeParameterTree tp : node.getTypeParameters()) {
                for (Tree bound : tp.getBounds()) {
                    collectType(bound, owner());
                }
            }
            collectOverrides(getCurrentPath());
            return super.visitMethod(node, p);
        }

        /**
         * Emit an {@code OVERRIDE subDesc superDesc} row for every direct ancestor method this method
         * declaration overrides / implements. The method's {@link ExecutableElement} is walked against
         * each transitive supertype's declared methods, testing {@link Elements#overrides}; both sides
         * reuse {@link #memberDescriptor(ExecutableElement)} so the edge is the byte-identical
         * {@code declTypeFqn#name(erasedParams)} pair jcma's {@code resolve-file} emits. A constructor,
         * a static method, or an unresolved declaration contributes nothing (a safe-degraded skip,
         * symmetric with jcma).
         */
        private void collectOverrides(TreePath path) {
            Element el = trees.getElement(path);
            if (!(el instanceof ExecutableElement method) || el.getKind() != ElementKind.METHOD) {
                return;
            }
            if (!(method.getEnclosingElement() instanceof TypeElement enclosing)) {
                return;
            }
            if (enclosing.getQualifiedName().isEmpty()) {
                return;     // anonymous / local / enum-constant-body class — no navigable FQN, so its
                            // override edge cannot be named consistently on both sides; skip (symmetric
                            // with jcma, which skips a method with no navigable declaring type).
            }
            String subDesc = memberDescriptor(method);
            for (TypeElement ancestor : ancestors(enclosing)) {
                for (Element member : ancestor.getEnclosedElements()) {
                    if (member instanceof ExecutableElement cand && cand.getKind() == ElementKind.METHOD
                            && elements.overrides(method, cand, enclosing)) {
                        emit("OVERRIDE", subDesc, memberDescriptor(cand));
                    }
                }
            }
        }

        /** The transitive supertype set of {@code type} (all ancestor classes/interfaces), as TypeElements. */
        private Set<TypeElement> ancestors(TypeElement type) {
            Set<TypeElement> out = new LinkedHashSet<>();
            collectAncestors(type.asType(), out);
            return out;
        }

        private void collectAncestors(TypeMirror t, Set<TypeElement> out) {
            for (TypeMirror sup : types.directSupertypes(t)) {
                if (sup instanceof DeclaredType dt && dt.asElement() instanceof TypeElement te && out.add(te)) {
                    collectAncestors(sup, out);
                }
            }
        }

        @Override
        public Void visitNewClass(NewClassTree node, Void p) {
            collectType(node.getIdentifier(), owner());
            // The member side of `new Foo(..)`: the invoked constructor, emitted as MEMBERREF
            // declType#<init>(erasedParams) (its Element's simple name is already `<init>`).
            collectMember(getCurrentPath(), owner());
            return super.visitNewClass(node, p);
        }

        @Override
        public Void visitNewArray(NewArrayTree node, Void p) {
            collectType(node.getType(), owner());
            return super.visitNewArray(node, p);
        }

        @Override
        public Void visitTypeCast(TypeCastTree node, Void p) {
            collectType(node.getType(), owner());
            return super.visitTypeCast(node, p);
        }

        @Override
        public Void visitInstanceOf(InstanceOfTree node, Void p) {
            collectType(node.getType(), owner());
            return super.visitInstanceOf(node, p);
        }

        @Override
        public Void visitBindingPattern(BindingPatternTree node, Void p) {
            // A type pattern `case Foo f` / `x instanceof Foo f` names Foo.
            collectType(node.getVariable().getType(), owner());
            return super.visitBindingPattern(node, p);
        }

        @Override
        public Void visitDeconstructionPattern(DeconstructionPatternTree node, Void p) {
            // A record deconstruction pattern `case Foo(int a, String b)` names Foo (nested component
            // patterns are visited by recursion).
            collectType(node.getDeconstructor(), owner());
            return super.visitDeconstructionPattern(node, p);
        }

        @Override
        public Void visitAnnotation(AnnotationTree node, Void p) {
            collectType(node.getAnnotationType(), owner());
            return super.visitAnnotation(node, p);
        }

        @Override
        public Void visitMethodInvocation(MethodInvocationTree node, Void p) {
            // The member side of a call `foo.bar()` / `bar()` / `super.m()`: the resolved method, emitted
            // as MEMBERREF declType#name(erasedParams). (A constructor is a NewClassTree, not a
            // MethodInvocationTree — handled in visitNewClass.)
            collectMember(getCurrentPath(), owner());
            return super.visitMethodInvocation(node, p);
        }

        @Override
        public Void visitMemberReference(MemberReferenceTree node, Void p) {
            // A type method reference `Type::method` names Type. (An instance reference `expr::method`
            // has a value qualifier → not a TypeElement → harmlessly dropped by collectType.)
            collectType(node.getQualifierExpression(), owner());
            // The member side of the reference: the resolved method or constructor (`Type::new` resolves
            // to a CONSTRUCTOR → declType#<init>(erasedParams)).
            collectMember(getCurrentPath(), owner());
            return super.visitMemberReference(node, p);
        }

        /**
         * Emit the {@code MEMBERREF declType#name(erasedParams)} of the method or constructor the
         * use-site at {@code path} resolves to, attributed to {@code owner}. Only {@link ElementKind#METHOD}
         * and {@link ElementKind#CONSTRUCTOR} elements qualify (a constructor's simple name is already
         * {@code <init>}); an unresolved use-site contributes nothing (a safe-degraded miss, symmetric
         * with jcma).
         */
        private void collectMember(TreePath path, String owner) {
            if (owner == null || owner.isEmpty()) {
                return;
            }
            Element el = trees.getElement(path);
            if (el == null || !(el instanceof ExecutableElement m)
                    || (el.getKind() != ElementKind.METHOD && el.getKind() != ElementKind.CONSTRUCTOR)) {
                return;
            }
            // Three-way label: a record's language-mandated implicit member (accessor / canonical ctor) →
            // MEMBERREF_IMPLICIT; a Lombok generator member → MEMBERREF_SYNTHETIC; else a real MEMBERREF.
            String label = isLanguageImplicit(m) ? "MEMBERREF_IMPLICIT"
                    : isSyntheticMember(m) ? "MEMBERREF_SYNTHETIC" : "MEMBERREF";
            emit(label, owner, memberDescriptor(m));
        }

        @Override
        public Void visitMemberSelect(MemberSelectTree node, Void p) {
            // A class literal `Foo.class` / `Outer.Inner.class` is a type mention — the selected
            // expression resolves to the type. (jcma's ClassOrInterfaceType scan catches it; e.g. a
            // class literal in an annotation value, `@SomeAnnotation(target = SomeType.class)`,
            // references SomeType.)
            if (node.getIdentifier().contentEquals("class")) {
                collectType(node.getExpression(), owner());
            } else {
                // A qualified field access `obj.field` / `this.x` / `Type.CONST` / enum `Color.RED`: the
                // selected identifier is the field/enum-constant. (The qualifier `obj`/`Type` is an
                // IdentifierTree visited separately — no double-count, mirroring jcma's FieldAccessExpr
                // vs NameExpr split.)
                collectField(getCurrentPath());
            }
            return super.visitMemberSelect(node, p);
        }

        @Override
        public Void visitIdentifier(com.sun.source.tree.IdentifierTree node, Void p) {
            // A bare name `x` / `field` / an enum constant in a switch case: emit a FIELDREF when it
            // resolves to a field or enum constant. Non-field identifiers — type names, bare method
            // names, package segments, locals, parameters — are strictly excluded by collectField.
            collectField(getCurrentPath());
            return super.visitIdentifier(node, p);
        }

        /**
         * Emit the {@code FIELDREF declType#field} of the use-site at {@code path} when it resolves to a
         * {@link VariableElement} that is a {@link ElementKind#FIELD} or {@link ElementKind#ENUM_CONSTANT},
         * attributed to the current owner. Every other element — a type, a method, a package, a
         * {@code LOCAL_VARIABLE}/{@code PARAMETER}/{@code EXCEPTION_PARAMETER}/{@code BINDING_VARIABLE} —
         * is skipped (not the field axis), so bare method/type names and locals never emit.
         */
        private void collectField(TreePath path) {
            String owner = owner();
            if (owner == null || owner.isEmpty()) {
                return;
            }
            Element el = trees.getElement(path);
            if (!(el instanceof VariableElement v)) {
                return;
            }
            // `this` / `super` resolve to a synthetic var javac reports with FIELD kind, but they are
            // keywords, not field references — jcma models them as ThisExpr/SuperExpr (never a NAME
            // occurrence), so exclude them here to keep the two sides apples-to-apples.
            if (v.getSimpleName().contentEquals("this") || v.getSimpleName().contentEquals("super")) {
                return;
            }
            if (el.getKind() == ElementKind.FIELD || el.getKind() == ElementKind.ENUM_CONSTANT) {
                emit(isSyntheticField(v) ? "FIELDREF_SYNTHETIC" : "FIELDREF", owner, fieldDescriptor(v));
            }
        }

        private void collectSupertype(Tree typeTree, String owner) {
            if (typeTree == null) {
                return;
            }
            Element el = trees.getElement(new TreePath(getCurrentPath(), erase(typeTree)));
            if (el instanceof TypeElement te) {
                emit("SUPERTYPE", owner, te.getQualifiedName().toString());
            }
        }

        /** Collect every named type referenced by {@code typeTree} (recursing into type arguments). */
        private void collectType(Tree typeTree, String owner) {
            collectType(typeTree, owner, "TYPEREF");
        }

        /** As above, but emitting under {@code relation} (TYPEREF for written types, TYPEREF_INFERRED for var/lambda). */
        private void collectType(Tree typeTree, String owner, String relation) {
            if (typeTree == null || owner == null || owner.isEmpty()) {
                return;
            }
            collectType(new TreePath(getCurrentPath(), typeTree), owner, relation);
        }

        private void collectType(TreePath path, String owner, String relation) {
            Tree t = path.getLeaf();
            switch (t.getKind()) {
                case PARAMETERIZED_TYPE -> {
                    ParameterizedTypeTree pt = (ParameterizedTypeTree) t;
                    collectType(new TreePath(path, pt.getType()), owner, relation);
                    for (Tree arg : pt.getTypeArguments()) {
                        collectType(new TreePath(path, arg), owner, relation);
                    }
                }
                case ARRAY_TYPE -> collectType(new TreePath(path, ((ArrayTypeTree) t).getType()), owner, relation);
                case ANNOTATED_TYPE ->
                        collectType(new TreePath(path, ((AnnotatedTypeTree) t).getUnderlyingType()), owner, relation);
                case EXTENDS_WILDCARD, SUPER_WILDCARD -> {
                    Tree bound = ((WildcardTree) t).getBound();
                    if (bound != null) {
                        collectType(new TreePath(path, bound), owner, relation);
                    }
                }
                case PRIMITIVE_TYPE, UNBOUNDED_WILDCARD -> { /* no named type */ }
                default -> {
                    Element el = trees.getElement(path);
                    if (el instanceof TypeElement te) {
                        emit(relation, owner, te.getQualifiedName().toString());
                    }
                    // A qualified type name `Outer.Inner` (a MEMBER_SELECT in a type position) names
                    // its qualifier too — recurse so `Outer` counts, matching jcma's per-node scan,
                    // which sees the nested ClassOrInterfaceType scope. A package qualifier resolves to
                    // a PackageElement (not a TypeElement) and is harmlessly dropped.
                    if (t instanceof MemberSelectTree ms) {
                        collectType(new TreePath(path, ms.getExpression()), owner, relation);
                    }
                }
            }
        }

        /** Strip a parameterized type down to its raw type tree (for supertype-element resolution). */
        private Tree erase(Tree typeTree) {
            return typeTree.getKind() == Tree.Kind.PARAMETERIZED_TYPE
                    ? ((ParameterizedTypeTree) typeTree).getType()
                    : typeTree;
        }
    }
}

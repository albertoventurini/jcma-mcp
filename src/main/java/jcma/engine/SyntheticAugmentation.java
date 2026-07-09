package jcma.engine;

import com.github.javaparser.ParseResult;
import com.github.javaparser.ParserConfiguration;
import com.github.javaparser.Processor;
import com.github.javaparser.StaticJavaParser;
import com.github.javaparser.ast.CompilationUnit;
import com.github.javaparser.ast.DataKey;
import com.github.javaparser.ast.Modifier;
import com.github.javaparser.ast.Node;
import com.github.javaparser.ast.body.BodyDeclaration;
import com.github.javaparser.ast.body.ClassOrInterfaceDeclaration;
import com.github.javaparser.ast.body.CompactConstructorDeclaration;
import com.github.javaparser.ast.body.ConstructorDeclaration;
import com.github.javaparser.ast.body.FieldDeclaration;
import com.github.javaparser.ast.body.MethodDeclaration;
import com.github.javaparser.ast.body.Parameter;
import com.github.javaparser.ast.body.RecordDeclaration;
import com.github.javaparser.ast.body.TypeDeclaration;
import com.github.javaparser.ast.body.VariableDeclarator;
import com.github.javaparser.ast.expr.AnnotationExpr;

import jcma.synth.FieldInfo;
import jcma.synth.MemberSig;
import jcma.synth.SyntheticMember;
import jcma.synth.SyntheticMemberRegistry;
import jcma.synth.TypeContext;

import java.util.ArrayList;
import java.util.List;

/**
 * A JavaParser {@link Processor} that <b>injects</b> a code generator's synthetic members (from the
 * {@link SyntheticMemberRegistry}) into every parsed compilation unit's real types — so JavaSymbolSolver
 * resolves a use of a generated member (e.g. Lombok's {@code getValue()}) <em>natively</em>, exactly as
 * if it were written in source. This is the resolve-half twin of the index half's {@code Indexer}
 * synthesis: both consume the same registry, so an injected node and an index node describe the same
 * member — the moniker-consistency invariant (plan §Design overview).
 *
 * <p>Injected nodes are bodyless (resolution reads only the declared types) and are marked with the
 * {@link #SYNTHETIC} data key so {@code describe()} can recognise a resolved-to-synthetic declaration
 * and route it to the synthetic moniker bridge. Injected nodes carry no source range, so the occurrence
 * scanner ({@code Occurrences.add}) already skips them — an augmented file yields no spurious use-sites.
 *
 * <p>Wired into both parser configs of {@link JavaParserEngine}: the source-solver config (so a file
 * <em>sees</em> another file's generated members cross-file) and the resolving config (same-file uses).
 * A {@code disabled()} registry makes {@link #postProcess} a no-op — the feature's deactivation switch.
 */
public final class SyntheticAugmentation extends Processor {

    /** Marks an AST node injected by this processor — the flag {@code describe()} keys synthetic detection on. */
    public static final DataKey<Boolean> SYNTHETIC = new DataKey<>() {};

    /** Guards a compilation unit against double-augmentation (idempotence). */
    private static final DataKey<Boolean> AUGMENTED = new DataKey<>() {};

    private final SyntheticMemberRegistry registry;

    public SyntheticAugmentation(SyntheticMemberRegistry registry) {
        this.registry = registry;
    }

    @Override
    public void postProcess(ParseResult<? extends Node> result, ParserConfiguration configuration) {
        if (!registry.isEnabled()) {
            return;
        }
        result.getResult()
                .filter(n -> n instanceof CompilationUnit)
                .map(n -> (CompilationUnit) n)
                .ifPresent(this::augment);
    }

    private void augment(CompilationUnit cu) {
        if (cu.containsData(AUGMENTED)) {
            return;
        }
        cu.setData(AUGMENTED, true);
        List<String> imports = new ArrayList<>();
        cu.getImports().forEach(i -> imports.add(i.getNameAsString()));
        // Snapshot the real types BEFORE injecting: an injected builder is itself a TypeDeclaration, and
        // must not be re-augmented (its members are already the generator's).
        List<TypeDeclaration<?>> reals = new ArrayList<>();
        cu.findAll(TypeDeclaration.class).forEach(reals::add);
        for (TypeDeclaration<?> td : reals) {
            for (SyntheticMember member : registry.membersFor(contextOf(td, imports))) {
                inject(td, member);
            }
        }
    }

    /** The neutral {@link TypeContext} for a parsed type — built from its AST, mirroring the index half. */
    private static TypeContext contextOf(TypeDeclaration<?> td, List<String> imports) {
        List<FieldInfo> fields = new ArrayList<>();
        List<MemberSig> members = new ArrayList<>();
        for (BodyDeclaration<?> m : td.getMembers()) {
            if (m instanceof FieldDeclaration fd) {
                boolean isStatic = fd.hasModifier(Modifier.Keyword.STATIC);
                boolean isFinal = fd.hasModifier(Modifier.Keyword.FINAL);
                List<String> anns = simpleAnnotations(fd.getAnnotations());
                for (VariableDeclarator v : fd.getVariables()) {
                    fields.add(new FieldInfo(v.getNameAsString(), v.getType().asString(), isStatic, isFinal, anns));
                }
            } else if (m instanceof MethodDeclaration md) {
                members.add(new MemberSig(md.getNameAsString(), md.getParameters().size()));
            } else if (m instanceof ConstructorDeclaration cd) {
                members.add(new MemberSig(cd.getNameAsString(), cd.getParameters().size()));
            }
        }
        boolean isRecord = false;
        List<FieldInfo> components = List.of();
        if (td instanceof RecordDeclaration rd) {
            // A record's components are Parameters, not FieldDeclarations — absent from getMembers(), so
            // they must be captured here (the index/resolve asymmetry the plan calls out).
            isRecord = true;
            List<FieldInfo> comps = new ArrayList<>();
            for (Parameter p : rd.getParameters()) {
                comps.add(new FieldInfo(p.getNameAsString(), p.getType().asString(), false, true,
                        simpleAnnotations(p.getAnnotations())));
            }
            components = comps;
            // A compact canonical constructor has no explicit parameters; register it at component arity
            // so the record provider yields to it (a full canonical ctor is a ConstructorDeclaration,
            // already captured above).
            for (BodyDeclaration<?> m : rd.getMembers()) {
                if (m instanceof CompactConstructorDeclaration) {
                    members.add(new MemberSig(rd.getNameAsString(), comps.size()));
                }
            }
        }
        return new TypeContext(td.getNameAsString(), simpleAnnotations(td.getAnnotations()), fields,
                members, imports, isRecord, components);
    }

    /** Inject one synthetic member into {@code td}, marking the created node with {@link #SYNTHETIC}. */
    private static void inject(TypeDeclaration<?> td, SyntheticMember member) {
        switch (member.kind()) {
            case METHOD -> {
                MethodDeclaration md = new MethodDeclaration();
                md.setName(member.name());
                md.setType(member.returnType());
                md.addModifier(Modifier.Keyword.PUBLIC);
                if (member.modifiers().contains(SyntheticMember.Mod.STATIC)) {
                    md.addModifier(Modifier.Keyword.STATIC);
                }
                addParams(md.getParameters()::add, member.paramTypes());
                md.setBody(null); // bodyless — resolution reads only the declared types
                td.addMember(md);
                md.setData(SYNTHETIC, true);
            }
            case CONSTRUCTOR -> {
                ConstructorDeclaration cd = new ConstructorDeclaration(member.name());
                cd.addModifier(Modifier.Keyword.PUBLIC);
                addParams(cd.getParameters()::add, member.paramTypes());
                td.addMember(cd);
                cd.setData(SYNTHETIC, true);
            }
            case FIELD -> {
                List<Modifier.Keyword> mods = new ArrayList<>();
                mods.add(Modifier.Keyword.PRIVATE);
                if (member.modifiers().contains(SyntheticMember.Mod.STATIC)) {
                    mods.add(Modifier.Keyword.STATIC);
                }
                if (member.modifiers().contains(SyntheticMember.Mod.FINAL)) {
                    mods.add(Modifier.Keyword.FINAL);
                }
                FieldDeclaration fd = td.addField(member.returnType(), member.name(),
                        mods.toArray(Modifier.Keyword[]::new));
                fd.setData(SYNTHETIC, true);
                // A resolved field's toAst() may be the VariableDeclarator, not the FieldDeclaration.
                fd.getVariables().forEach(v -> v.setData(SYNTHETIC, true));
            }
            case TYPE -> {
                ClassOrInterfaceDeclaration bld = new ClassOrInterfaceDeclaration();
                bld.setName(member.name());
                bld.addModifier(Modifier.Keyword.PUBLIC, Modifier.Keyword.STATIC);
                td.addMember(bld);
                bld.setData(SYNTHETIC, true);
                for (SyntheticMember nested : member.members()) {
                    inject(bld, nested);
                }
            }
        }
    }

    private static void addParams(java.util.function.Consumer<Parameter> add, List<String> paramTypes) {
        for (int i = 0; i < paramTypes.size(); i++) {
            add.accept(new Parameter(StaticJavaParser.parseType(paramTypes.get(i)), "p" + i));
        }
    }

    private static List<String> simpleAnnotations(List<AnnotationExpr> annotations) {
        List<String> out = new ArrayList<>();
        for (AnnotationExpr a : annotations) {
            out.add(simpleName(a.getNameAsString()));
        }
        return out;
    }

    /** The last dotted segment of a possibly-qualified name ({@code lombok.Data} → {@code Data}). */
    private static String simpleName(String name) {
        int dot = name.lastIndexOf('.');
        return dot < 0 ? name : name.substring(dot + 1);
    }
}

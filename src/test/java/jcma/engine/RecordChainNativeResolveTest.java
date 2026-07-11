package jcma.engine;

import static org.junit.jupiter.api.Assertions.assertEquals;

import com.github.javaparser.JavaParser;
import com.github.javaparser.ParserConfiguration;
import com.github.javaparser.ParserConfiguration.LanguageLevel;
import com.github.javaparser.ast.CompilationUnit;
import com.github.javaparser.ast.expr.MethodCallExpr;
import com.github.javaparser.ast.expr.ObjectCreationExpr;
import com.github.javaparser.symbolsolver.resolution.typesolvers.CombinedTypeSolver;
import com.github.javaparser.symbolsolver.resolution.typesolvers.JavaParserTypeSolver;
import com.github.javaparser.symbolsolver.resolution.typesolvers.ReflectionTypeSolver;

import java.nio.file.Path;
import org.junit.jupiter.api.Test;

/**
 * Positive counterpart to {@link RecordResolutionCanaryTest} — pins the JavaParser recipe the engine
 * adopts under Path A. The canary pins that a <em>resolver-less</em> source solver makes JavaParser's
 * native record-member materialization throw on the plain JVM (the abandoned shape); this test flips
 * exactly one variable — give the source-root {@link JavaParserTypeSolver} a real
 * {@link com.github.javaparser.symbolsolver.JavaSymbolSolver} via the package-private
 * {@link JavaParserEngine#resolvingConfig} recipe, wired circularly to the {@link CombinedTypeSolver}
 * that contains it — and asserts that direct, chained ({@code Optional}/{@code List} unwrap), and
 * {@code var} record-accessor calls plus the canonical constructor now resolve natively.
 *
 * <p>No {@code SyntheticAugmentation} is added, so a green here means JavaParser resolves records
 * natively — not that jcma's injected nodes were found. The hand-built parser is deliberate: it
 * isolates the JavaParser recipe from the engine, so this test pins the recipe itself. The
 * engine-level assertions (the same resolution reached through {@link JavaParserEngine}) live in
 * {@link ResolveFileRecordMemberTest}.
 */
class RecordChainNativeResolveTest {

    private static final Path SRC_ROOT = Path.of("src/test/resources/fixtures/synth/resolve");
    private static final Path RECORDFIX = SRC_ROOT.resolve("recordfix");
    private static final Path RECORDCHAIN = SRC_ROOT.resolve("recordchain");

    /** A parser whose cross-file source solver is <b>resolving</b> (the Path-A shape), wired circularly. */
    private static JavaParser resolvingCrossFileParser() {
        CombinedTypeSolver combined = new CombinedTypeSolver();
        combined.add(new ReflectionTypeSolver(false));
        ParserConfiguration sourceCfg = JavaParserEngine.resolvingConfig(LanguageLevel.JAVA_21, combined);
        // Late-bound: the JavaParserTypeSolver's resolver already points at `combined`, which now also
        // contains the solver itself — records under SRC_ROOT resolve through their own resolving config.
        combined.add(new JavaParserTypeSolver(SRC_ROOT, sourceCfg));
        return new JavaParser(JavaParserEngine.resolvingConfig(LanguageLevel.JAVA_21, combined));
    }

    private static CompilationUnit parse(Path file) throws Exception {
        return resolvingCrossFileParser().parse(file).getResult().orElseThrow();
    }

    private static MethodCallExpr call(CompilationUnit cu, String name) {
        return cu.findAll(MethodCallExpr.class).stream()
                .filter(m -> m.getNameAsString().equals(name))
                .findFirst()
                .orElseThrow(() -> new AssertionError("no " + name + "() call found"));
    }

    @Test
    void directAccessorResolvesNatively() throws Exception {
        CompilationUnit cu = parse(RECORDFIX.resolve("Uses.java"));
        var x = call(cu, "x").resolve();
        assertEquals("x", x.getName());
        assertEquals("recordfix.Point", x.declaringType().getQualifiedName());
    }

    @Test
    void directCanonicalCtorResolvesNatively() throws Exception {
        CompilationUnit cu = parse(RECORDFIX.resolve("Uses.java"));
        ObjectCreationExpr ctor = cu.findAll(ObjectCreationExpr.class).stream()
                .filter(c -> c.getType().getNameAsString().equals("Point"))
                .findFirst()
                .orElseThrow(() -> new AssertionError("no new Point(...) call found"));
        assertEquals("recordfix.Point", ctor.resolve().declaringType().getQualifiedName());
    }

    @Test
    void chainedOptionalAccessorResolvesNatively() throws Exception {
        CompilationUnit cu = parse(RECORDCHAIN.resolve("ChainUses.java"));
        var latitude = call(cu, "latitude").resolve();
        assertEquals("latitude", latitude.getName());
        assertEquals("recordchain.Coordinates", latitude.declaringType().getQualifiedName());
    }

    @Test
    void varListAccessorResolvesNatively() throws Exception {
        CompilationUnit cu = parse(RECORDCHAIN.resolve("ChainUses.java"));
        var displayName = call(cu, "displayName").resolve();
        assertEquals("displayName", displayName.getName());
        assertEquals("recordchain.Event", displayName.declaringType().getQualifiedName());
    }
}

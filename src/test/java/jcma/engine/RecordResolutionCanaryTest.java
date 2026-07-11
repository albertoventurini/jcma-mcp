package jcma.engine;

import static org.junit.jupiter.api.Assertions.assertThrows;

import com.github.javaparser.JavaParser;
import com.github.javaparser.ParserConfiguration;
import com.github.javaparser.ParserConfiguration.LanguageLevel;
import com.github.javaparser.ast.CompilationUnit;
import com.github.javaparser.ast.expr.MethodCallExpr;
import com.github.javaparser.ast.expr.ObjectCreationExpr;
import com.github.javaparser.symbolsolver.JavaSymbolSolver;
import com.github.javaparser.symbolsolver.resolution.typesolvers.CombinedTypeSolver;
import com.github.javaparser.symbolsolver.resolution.typesolvers.JavaParserTypeSolver;
import com.github.javaparser.symbolsolver.resolution.typesolvers.ReflectionTypeSolver;

import java.nio.file.Path;
import org.junit.jupiter.api.Test;

/**
 * JavaParser-behavior <b>canary</b> — pins the current-version limitation the record-member resolve
 * fallback exists to work around, so a future JavaParser that fixes record resolution natively fails
 * this test loudly instead of letting the fallback silently drift.
 *
 * <p><b>Under Path A the engine has moved to resolver-bearing source solvers</b>, so this canary now
 * documents the <em>abandoned</em> resolver-less shape — a pure JavaParser-behavior pin, no longer the
 * engine's live configuration. Its resolving counterpart, {@link RecordChainNativeResolveTest}, pins
 * that flipping this one variable (a real {@code SymbolResolver} on the source solver) resolves the
 * same accessors natively. (Full retirement of this canary and the Path-B fallback is a later step.)
 *
 * <p>The setup reproduces the pre-Path-A split: the cross-file record CU is indexed by a
 * {@link JavaParserTypeSolver} built on a <b>resolver-less</b> {@link LanguageLevel#RAW} config (the
 * former frozen {@code sourceSolverConfig}), while the file under analysis is parsed by a resolving
 * parser. When JavaParser then
 * materializes a record's implicit accessor / canonical constructor, it reaches for the record CU's own
 * (absent) symbol resolver, so {@code .resolve()} <b>throws</b> — today an {@code IllegalStateException:
 * Symbol resolution not configured} (from {@code JavaParserRecordDeclaration$ImplicitGetterMethod
 * .declaringType()} → {@code RecordDeclaration.resolve()}, and {@code containsCanonicalConstructor} →
 * {@code PrimitiveType.resolve()}). The assertion is on the observable — resolution does not succeed —
 * not the exact exception; if a newer JavaParser resolves it natively, {@code resolve()} stops throwing
 * and this test fails: revisit the record fallback (and re-check for the injection-collision it avoids).
 */
class RecordResolutionCanaryTest {

    private static final Path SRC_ROOT = Path.of("src/test/resources/fixtures/synth/resolve");
    private static final Path RECORDFIX = SRC_ROOT.resolve("recordfix");

    /** A parser whose cross-file source solver is resolver-less (the frozen {@code sourceSolverConfig} shape). */
    private static JavaParser resolverlessCrossFileParser() {
        ParserConfiguration sourceConfig = new ParserConfiguration().setLanguageLevel(LanguageLevel.RAW);
        CombinedTypeSolver solver = new CombinedTypeSolver();
        solver.add(new ReflectionTypeSolver(false));
        solver.add(new JavaParserTypeSolver(SRC_ROOT, sourceConfig)); // recordfix.* resolves from here
        ParserConfiguration resolving = new ParserConfiguration()
                .setLanguageLevel(LanguageLevel.JAVA_21)
                .setSymbolResolver(new JavaSymbolSolver(solver));
        return new JavaParser(resolving);
    }

    private static CompilationUnit usesCu() throws Exception {
        return resolverlessCrossFileParser().parse(RECORDFIX.resolve("Uses.java")).getResult().orElseThrow();
    }

    @Test
    void crossFileRecordAccessorDoesNotResolveNatively() throws Exception {
        MethodCallExpr accessor = usesCu().findAll(MethodCallExpr.class).stream()
                .filter(m -> m.getNameAsString().equals("x"))
                .findFirst()
                .orElseThrow(() -> new AssertionError("Uses.java has no p.x() accessor call"));
        // Today: IllegalStateException "Symbol resolution not configured" from inside JavaParser's
        // ImplicitGetterMethod.declaringType(). The observable pinned here is: it does NOT resolve.
        assertThrows(Throwable.class, accessor::resolve);
    }

    @Test
    void crossFileRecordCanonicalCtorDoesNotResolveNatively() throws Exception {
        ObjectCreationExpr ctor = usesCu().findAll(ObjectCreationExpr.class).stream()
                .filter(c -> c.getType().getNameAsString().equals("Point"))
                .findFirst()
                .orElseThrow(() -> new AssertionError("Uses.java has no new Point(...) call"));
        // Today: containsCanonicalConstructor → PrimitiveType.resolve() throws (resolver-less record CU).
        assertThrows(Throwable.class, ctor::resolve);
    }
}

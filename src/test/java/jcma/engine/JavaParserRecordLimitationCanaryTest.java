package jcma.engine;

import static org.junit.jupiter.api.Assertions.assertThrows;

import com.github.javaparser.JavaParser;
import com.github.javaparser.ParserConfiguration;
import com.github.javaparser.ParserConfiguration.LanguageLevel;
import com.github.javaparser.ast.CompilationUnit;
import com.github.javaparser.ast.expr.ObjectCreationExpr;
import com.github.javaparser.symbolsolver.resolution.typesolvers.CombinedTypeSolver;
import com.github.javaparser.symbolsolver.resolution.typesolvers.JavaParserTypeSolver;
import com.github.javaparser.symbolsolver.resolution.typesolvers.ReflectionTypeSolver;

import java.nio.file.Path;
import org.junit.jupiter.api.Test;

/**
 * JavaParser-behavior <b>tripwire</b> canary — pins the specific upstream JavaParser 3.28.2 resolution
 * bugs that the record-member resolve fallback ({@code recordCtorFallback}/{@code recordAccessorFallback}
 * in {@link JavaParserEngine}) currently works around, evaluated under the engine's <em>live</em> Path-A
 * resolving config (resolver-bearing source solvers), not the abandoned resolver-less shape.
 *
 * <p>Unlike {@link RecordResolutionCanaryTest} — which pins the pre-Path-A resolver-less limitation that
 * Path A already fixed (implicit record members now materialize natively) — the limitations pinned here
 * are <b>not</b> fixed by Path A. They are genuine JavaParser defects in resolving the <em>surrounding
 * expression</em>, wholly independent of record-member materialization:
 * <ul>
 *   <li><b>Record nested through a record / in an interface</b> — {@code JavaParserTypeAdapter.solveType}'s
 *       nested-type dispatch block omits the {@code RecordDeclaration} case that its sibling block has, so
 *       a type reached through a record encloser throws {@code UnsupportedOperationException}
 *       (javaparser/javaparser#4303 family: #4303, #4758, #3556, #4939).</li>
 *   <li><b>Java 21 switch pattern-binding variables</b> — the symbol solver does not resolve a type- or
 *       record-deconstruction-pattern-bound variable, so typing a constructor argument that references the
 *       binding throws {@code UnsolvedSymbolException}.</li>
 * </ul>
 *
 * <p><b>Each test asserts JavaParser currently FAILS to resolve.</b> When a future JavaParser fixes one of
 * these bugs, its {@code resolve()} stops throwing and the corresponding assertion fails loudly — the
 * intended signal to revisit (and potentially retire part of) the record fallback. The observable pinned
 * is "does not resolve", not the exact exception, so a change in which exception is thrown does not trip it.
 *
 * <p>The Lombok-invisible-member limitation the fallback also rescues (a {@code @Builder}/{@code @Value}
 * type or {@code .builder()} method absent from source) is deliberately <em>not</em> pinned here:
 * JavaParser not running annotation processors is by design, not a bug that will be fixed upstream.
 */
class JavaParserRecordLimitationCanaryTest {

    private static final Path SRC_ROOT = Path.of("src/test/resources/fixtures/synth/resolve");
    private static final Path RECORDLIMIT = SRC_ROOT.resolve("recordlimit");

    /** The engine's Path-A recipe: a resolving source solver wired circularly to its CombinedTypeSolver. */
    private static JavaParser resolvingCrossFileParser() {
        CombinedTypeSolver combined = new CombinedTypeSolver();
        combined.add(new ReflectionTypeSolver(false));
        ParserConfiguration sourceCfg = JavaParserEngine.resolvingConfig(LanguageLevel.JAVA_21, combined);
        combined.add(new JavaParserTypeSolver(SRC_ROOT, sourceCfg));
        return new JavaParser(JavaParserEngine.resolvingConfig(LanguageLevel.JAVA_21, combined));
    }

    private static CompilationUnit parse(Path file) throws Exception {
        return resolvingCrossFileParser().parse(file).getResult().orElseThrow();
    }

    private static ObjectCreationExpr instantiation(CompilationUnit cu, String typeName) {
        return cu.findAll(ObjectCreationExpr.class).stream()
                .filter(c -> c.getType().getNameAsString().equals(typeName))
                .findFirst()
                .orElseThrow(() -> new AssertionError("no new " + typeName + "(...) found"));
    }

    @Test
    void recordNestedInInterfaceCtorDoesNotResolveNatively() throws Exception {
        CompilationUnit cu = parse(RECORDLIMIT.resolve("LimitUses.java"));
        // `new CreateCase(...)` — CreateCase is a record in interface Action; solving the type reaches the
        // missing RecordDeclaration branch in JavaParserTypeAdapter.solveType → UnsupportedOperationException.
        assertThrows(Throwable.class, instantiation(cu, "CreateCase")::resolve);
    }

    @Test
    void recordNestedThroughRecordCtorDoesNotResolveNatively() throws Exception {
        CompilationUnit cu = parse(RECORDLIMIT.resolve("LimitUses.java"));
        // `new Indicator(...)` — Indicator is a record nested in record CreateCase (nested-through-record).
        assertThrows(Throwable.class, instantiation(cu, "Indicator")::resolve);
    }

    @Test
    void recordDeconstructionPatternBindingDoesNotResolveNatively() throws Exception {
        CompilationUnit cu = parse(RECORDLIMIT.resolve("PatternUses.java"));
        // `new FromDeconstruction(r)` — `r` is a record-deconstruction pattern binding (`case Circle(double r)`);
        // JavaParser cannot type `r`, so the ctor's overload resolution throws UnsolvedSymbolException.
        assertThrows(Throwable.class, instantiation(cu, "FromDeconstruction")::resolve);
    }

    @Test
    void typePatternBindingDoesNotResolveNatively() throws Exception {
        CompilationUnit cu = parse(RECORDLIMIT.resolve("PatternUses.java"));
        // `new FromTypePattern(sq)` — `sq` is a type-pattern binding (`case Square sq`); same failure mode.
        assertThrows(Throwable.class, instantiation(cu, "FromTypePattern")::resolve);
    }
}

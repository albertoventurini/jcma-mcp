package jcma.resolve;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import jcma.IndexFixture;
import jcma.engine.Position;
import jcma.index.Symbol;
import jcma.index.SyntheticSymbol;
import jcma.obs.Metrics;
import jcma.workspace.Workspace;

import java.nio.file.Path;
import java.util.Optional;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/**
 * Stage 4+5 payoff (red-first) — a use of a <b>synthetic</b> member resolves CONFIRMED and its edge
 * lands on the index-time node. The fixture {@code synth/resolve/lombokfix} has {@code @Data class A}
 * (a single {@code int value} field → synthetic {@code getValue()}) and {@code class B} whose {@code
 * h()} calls {@code new A().getValue()}.
 *
 * <p>For {@code find_references(A#getValue())} to return B's call, the resolve half must (a) augment
 * A's parsed AST with the synthetic {@code getValue()} so JavaSymbolSolver binds the call, and (b)
 * mint — via the shared {@link jcma.index.SyntheticMonikers} — the identical moniker the indexer used,
 * so the confirmed edge's {@code dst} equals the index node's moniker. Either half missing and the
 * rev-walk over {@code A#getValue().} is empty: the confirmed group here is the moniker-consistency
 * invariant made observable.
 */
class SyntheticResolveTest {

    private static final Path RESOLVE = Path.of("src/test/resources/fixtures/synth/resolve");
    private static final String GET_VALUE = "lombokfix/A#getValue().";

    /** The indexed synthetic declaration with {@code moniker} (simple name {@code simpleName}), or fail. */
    private static Symbol declaration(EdgeResolver resolver, String simpleName, String moniker) {
        return resolver.declarations(simpleName).stream()
                .filter(s -> moniker.equals(s.moniker()))
                .findFirst()
                .orElseThrow(() -> new AssertionError("synthetic " + moniker + " not indexed"));
    }

    @Test
    void confirmedReferenceToASyntheticGetterLandsOnItsIndexNode(@TempDir Path indexDir) throws Exception {
        IndexFixture.build(RESOLVE, indexDir);
        try (EdgeResolver resolver =
                EdgeResolver.open(indexDir, Workspace.ofSourceRoot(RESOLVE), Metrics.create())) {
            Symbol getValue = resolver.declarations("getValue").stream()
                    .filter(s -> GET_VALUE.equals(s.moniker()))
                    .findFirst()
                    .orElseThrow(() -> new AssertionError("synthetic A#getValue() not indexed"));
            assertTrue(getValue.isSynthetic(), "the target is the synthetic getter node");

            References refs = resolver.findReferences(getValue);

            // Exactly B's one call — the injected getter is range-less, so it pollutes no use-site (4f).
            assertEquals(1, refs.totalRefs(), "only B.h()'s new A().getValue() — no spurious self-ref");
            assertEquals(1, refs.groups().size(), "one enclosing group");
            assertEquals("lombokfix/B#h().", refs.groups().get(0).enclosingMoniker(),
                    "the confirmed reference is enclosed by B.h(), keyed on the index-time moniker");
            assertTrue(refs.groups().get(0).refs().stream()
                            .anyMatch(r -> r.file().toString().endsWith("B.java")
                                    && r.snippet().contains("getValue()")),
                    "the confirmed ref carries B's call site");
        }
    }

    /**
     * Go-to-def payoff (red-first) — a use of a <b>synthetic</b> member resolves its <em>definition</em>
     * to the member that induced it. A generated getter has no source body, so {@code
     * find_definition(new A().getValue())} lands on {@code A.java}, the line of the {@code value} field
     * that {@code @Data} generated it from — the same compromise IntelliJ's Lombok plugin makes — and
     * the surfaced signature says "synthetic" so an agent following the jump is never misled into
     * thinking the field is the getter.
     */
    @Test
    void goToDefAtASyntheticGetterCallLandsOnItsInducingField(@TempDir Path indexDir) throws Exception {
        IndexFixture.build(RESOLVE, indexDir);
        Path bJava = RESOLVE.resolve("lombokfix/B.java");
        try (EdgeResolver resolver =
                EdgeResolver.open(indexDir, Workspace.ofSourceRoot(RESOLVE), Metrics.create())) {
            // B.h(), line 5: `        new A().getValue();` — a column inside the getValue() call.
            Optional<Definition> def = resolver.findDefinitionAt(bJava, new Position(5, 20));

            assertTrue(def.isPresent(), "go-to-def resolves the synthetic getter call");
            assertTrue(def.get().file() != null && def.get().file().toString().endsWith("A.java"),
                    "the generated getter's definition points at A.java, the file that induced it");
            assertEquals(7, def.get().line(),
                    "no source body → the definition lands on the inducing `value` field (A.java:7)");
            assertTrue(SyntheticSymbol.render(def.get().signature()).contains("synthetic (@Data"),
                    "the definition is surfaced as synthetic so the agent is not misled");
        }
    }

    /**
     * {@code @Builder} payoff (red-first) — a fluent builder chain over synthetic members resolves
     * CONFIRMED end-to-end. The fixture's {@code @Builder class C} (one {@code int value} field) induces
     * a <em>nested</em> {@code CBuilder} type carrying a fluent {@code value(int)} setter and {@code
     * build()}, plus a static {@code builder()}. {@code D.h()}'s {@code C.builder().value(3).build()}
     * only type-checks if the augmentation injected the nested builder type <b>and</b> its methods, and
     * a rev-walk only lands here if the moniker bridge walked {@link jcma.index.Moniker#forType} through
     * the synthetic type path — so a confirmed ref on {@code lombokfix/C#CBuilder#value(int).} is the
     * whole chain ({@code builder()→CBuilder}, {@code value()→CBuilder}, {@code build()→C}) plus
     * nested-type moniker consistency, made observable.
     */
    @Test
    void builderChainResolvesConfirmedThroughTheNestedSyntheticBuilder(@TempDir Path indexDir) throws Exception {
        IndexFixture.build(RESOLVE, indexDir);
        try (EdgeResolver resolver =
                EdgeResolver.open(indexDir, Workspace.ofSourceRoot(RESOLVE), Metrics.create())) {
            Symbol fluentSetter = declaration(resolver, "value", "lombokfix/C#CBuilder#value(int).");
            assertTrue(fluentSetter.isSynthetic(), "the fluent setter is a synthetic builder member");

            References refs = resolver.findReferences(fluentSetter);

            assertEquals(1, refs.groups().size(), "one enclosing group");
            assertEquals("lombokfix/D#h().", refs.groups().get(0).enclosingMoniker(),
                    "D.h()'s chain resolved the nested builder's value(int)");
            assertTrue(refs.groups().get(0).refs().stream()
                            .anyMatch(r -> r.file().toString().endsWith("D.java")
                                    && r.snippet().contains("value(3)")),
                    "the confirmed ref carries D's .value(3) call site");

            // build() closes the chain — it must resolve to C for .value(3) to have been reached at all.
            Symbol build = declaration(resolver, "build", "lombokfix/C#CBuilder#build().");
            assertEquals(1, resolver.findReferences(build).totalRefs(),
                    "D.h()'s .build() is a confirmed ref to the synthetic build()");
        }
    }
}

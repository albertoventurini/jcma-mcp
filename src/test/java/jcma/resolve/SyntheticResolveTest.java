package jcma.resolve;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import jcma.IndexFixture;
import jcma.engine.AnalysisEngine;
import jcma.engine.JavaParserEngine;
import jcma.engine.Position;
import jcma.index.CompactionPolicy;
import jcma.index.LsmStore;
import jcma.index.Symbol;
import jcma.index.SyntheticSymbol;
import jcma.index.UsageNameIndex;
import jcma.index.UsageNameIndexer;
import jcma.obs.Metrics;
import jcma.synth.SyntheticMemberRegistry;
import jcma.workspace.FileTable;
import jcma.workspace.Workspace;

import java.nio.file.Files;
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

    /**
     * A resolver whose engine has synthesis <b>off</b> ({@link SyntheticMemberRegistry#disabled()})
     * behaves as it did before the feature — a resolver-side deactivation switch, symmetric with the
     * index-side {@code SyntheticIndexTest.disabledRegistrySynthesizesNothing}. The store is still built
     * default-on, so {@code A#getValue().} <em>is</em> an indexed node; but with the augmentation
     * injecting nothing, JavaSymbolSolver cannot bind {@code new A().getValue()}, so it produces
     * <b>zero</b> confirmed references. This is the guard that the confirmed edge in the payoff test is
     * the augmentation's doing and nothing else. The call is not lost either: it surfaces in the
     * unconfirmed tail (name-matched, resolution-failed), exactly as a pre-feature miss would.
     */
    @Test
    void withSynthesisOffTheEngineConfirmsNoSyntheticReference(@TempDir Path indexDir) throws Exception {
        IndexFixture.build(RESOLVE, indexDir); // default-on index: the synthetic getValue() IS a node
        Workspace ws = Workspace.ofSourceRoot(RESOLVE);
        AnalysisEngine off = new JavaParserEngine(ws, SyntheticMemberRegistry.disabled());
        try (EdgeResolver resolver = openWith(indexDir, ws, off)) {
            Symbol getValue = declaration(resolver, "getValue", GET_VALUE);
            assertTrue(getValue.isSynthetic(), "the target node is still the indexed synthetic getter");

            References refs = resolver.findReferences(getValue);

            assertEquals(0, refs.totalRefs(),
                    "synthesis off → new A().getValue() does not bind, so no confirmed reference");
            assertTrue(refs.groups().isEmpty(), "and therefore no confirmed group");
            assertTrue(refs.unconfirmed().stream().anyMatch(u -> u.file().toString().endsWith("B.java")),
                    "B's getValue() call is reported as an unconfirmed candidate, never silently dropped");
        }
    }

    /** An {@link EdgeResolver} over {@code indexDir} driven by an explicit {@code engine} (the {@link
     * EdgeResolver#over} seam) — the way a test injects a synthesis-off or custom-provider engine. */
    private static EdgeResolver openWith(Path indexDir, Workspace ws, AnalysisEngine engine) throws Exception {
        LsmStore store = LsmStore.open(indexDir, CompactionPolicy.manual(), Metrics.create());
        Path usagePath = indexDir.resolve(UsageNameIndexer.FILE_NAME);
        UsageNameIndex usageIndex = Files.exists(usagePath) ? UsageNameIndex.load(usagePath) : null;
        FileTable fileTable = FileTable.load(indexDir);
        Path repoRoot = ws.projectRoot().toAbsolutePath().normalize();
        return EdgeResolver.over(store, usageIndex, fileTable, engine, repoRoot, Metrics.create());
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

    /**
     * {@code @SuperBuilder} payoff (red-first) — the flat own-fields builder Task 1 emits resolves a
     * fluent chain CONFIRMED end-to-end, exactly as plain {@code @Builder} does. The fixture's
     * concrete {@code @SuperBuilder class S} (one {@code int value} field) induces a nested {@code
     * SBuilder} carrying a fluent {@code value(int)} setter and {@code build()}, plus a static {@code
     * builder()}. {@code T.h()}'s {@code S.builder().value(3).build()} only type-checks if the
     * augmentation injected the nested builder and its methods, and a rev-walk only lands here if the
     * moniker bridge walked the synthetic nested-type path — so a confirmed ref on {@code
     * superbuilder/S#SBuilder#value(int).} is the whole flat chain plus nested-type moniker
     * consistency, made observable for {@code @SuperBuilder}.
     */
    @Test
    void superBuilderChainResolvesConfirmedThroughTheNestedSyntheticBuilder(@TempDir Path indexDir) throws Exception {
        IndexFixture.build(RESOLVE, indexDir);
        try (EdgeResolver resolver =
                EdgeResolver.open(indexDir, Workspace.ofSourceRoot(RESOLVE), Metrics.create())) {
            Symbol fluentSetter = declaration(resolver, "value", "superbuilder/S#SBuilder#value(int).");
            assertTrue(fluentSetter.isSynthetic(), "the fluent setter is a synthetic builder member");

            References refs = resolver.findReferences(fluentSetter);

            assertEquals(1, refs.groups().size(), "one enclosing group");
            assertEquals("superbuilder/T#h().", refs.groups().get(0).enclosingMoniker(),
                    "T.h()'s chain resolved the nested builder's value(int)");
            assertTrue(refs.groups().get(0).refs().stream()
                            .anyMatch(r -> r.file().toString().endsWith("T.java")
                                    && r.snippet().contains("value(3)")),
                    "the confirmed ref carries T's .value(3) call site");

            // build() closes the chain — it must resolve to S for .value(3) to have been reached at all.
            Symbol build = declaration(resolver, "build", "superbuilder/S#SBuilder#build().");
            assertEquals(1, resolver.findReferences(build).totalRefs(),
                    "T.h()'s .build() is a confirmed ref to the synthetic build()");
        }
    }
}

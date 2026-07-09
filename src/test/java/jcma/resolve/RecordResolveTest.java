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
 * Task 2 payoff (red-first) — a <b>cross-file</b> use of a Java record's <b>implicit</b> member (an
 * accessor {@code p.x()}) resolves CONFIRMED and its edge lands on the index-time synthetic node. The
 * record-member resolve fallback binds a use JavaParser cannot resolve natively cross-file (see {@code
 * RecordResolutionCanaryTest}), and mints — via the shared {@link jcma.index.SyntheticMonikers} — the
 * identical moniker the indexer's {@link jcma.synth.RecordProvider} used, so the confirmed edge's
 * {@code dst} equals the index node's moniker (the moniker-consistency invariant).
 *
 * <p>Fixture {@code synth/resolve/recordfix}: {@code record Point(int x, int y)} induces {@code x()};
 * {@code Uses.usePoint()} calls {@code p.x()} cross-file.
 */
class RecordResolveTest {

    private static final Path RESOLVE = Path.of("src/test/resources/fixtures/synth/resolve");
    private static final String POINT_X = "recordfix/Point#x().";

    /** The indexed synthetic declaration with {@code moniker} (simple name {@code simpleName}), or fail. */
    private static Symbol declaration(EdgeResolver resolver, String simpleName, String moniker) {
        return resolver.declarations(simpleName).stream()
                .filter(s -> moniker.equals(s.moniker()))
                .findFirst()
                .orElseThrow(() -> new AssertionError("synthetic " + moniker + " not indexed"));
    }

    /** An {@link EdgeResolver} over {@code indexDir} driven by an explicit {@code engine}. */
    private static EdgeResolver openWith(Path indexDir, Workspace ws, AnalysisEngine engine) throws Exception {
        LsmStore store = LsmStore.open(indexDir, CompactionPolicy.manual(), Metrics.create());
        Path usagePath = indexDir.resolve(UsageNameIndexer.FILE_NAME);
        UsageNameIndex usageIndex = Files.exists(usagePath) ? UsageNameIndex.load(usagePath) : null;
        FileTable fileTable = FileTable.load(indexDir);
        Path repoRoot = ws.projectRoot().toAbsolutePath().normalize();
        return EdgeResolver.over(store, usageIndex, fileTable, engine, repoRoot, Metrics.create());
    }

    @Test
    void confirmedReferenceToARecordAccessorLandsOnItsIndexNode(@TempDir Path indexDir) throws Exception {
        IndexFixture.build(RESOLVE, indexDir);
        try (EdgeResolver resolver =
                EdgeResolver.open(indexDir, Workspace.ofSourceRoot(RESOLVE), Metrics.create())) {
            Symbol accessor = declaration(resolver, "x", POINT_X);
            assertTrue(accessor.isSynthetic(), "the target node is the indexed synthetic record accessor");

            References refs = resolver.findReferences(accessor);

            // Exactly Uses.usePoint()'s one p.x() call — the record has no same-file accessor use.
            assertEquals(1, refs.totalRefs(), "only Uses.usePoint()'s p.x() — no spurious self-ref");
            assertEquals(1, refs.groups().size(), "one enclosing group");
            assertEquals("recordfix/Uses#usePoint().", refs.groups().get(0).enclosingMoniker(),
                    "the confirmed reference is enclosed by Uses.usePoint(), keyed on the index-time moniker");
            assertTrue(refs.groups().get(0).refs().stream()
                            .anyMatch(r -> r.file().toString().endsWith("Uses.java")
                                    && r.snippet().contains("x()")),
                    "the confirmed ref carries Uses' cross-file call site");
        }
    }

    /**
     * Synthesis-off guard — with the registry disabled the whole record feature is off on <em>both</em>
     * halves: the indexer synthesizes no {@code Point#x().} node here (index built default-on so it still
     * exists as a target), and the resolve fallback is registry-gated, so the cross-file {@code p.x()}
     * does not bind → zero confirmed references, the call surfacing in the unconfirmed tail. This pins the
     * confirmed edge in the payoff test as the record feature's doing and nothing else.
     */
    @Test
    void withSynthesisOffTheEngineConfirmsNoRecordReference(@TempDir Path indexDir) throws Exception {
        IndexFixture.build(RESOLVE, indexDir); // default-on index: the synthetic x() IS a node
        Workspace ws = Workspace.ofSourceRoot(RESOLVE);
        AnalysisEngine off = new JavaParserEngine(ws, SyntheticMemberRegistry.disabled());
        try (EdgeResolver resolver = openWith(indexDir, ws, off)) {
            Symbol accessor = declaration(resolver, "x", POINT_X);
            assertTrue(accessor.isSynthetic(), "the target node is still the indexed synthetic accessor");

            References refs = resolver.findReferences(accessor);

            assertEquals(0, refs.totalRefs(),
                    "synthesis off → p.x() does not bind cross-file, so no confirmed reference");
            assertTrue(refs.groups().isEmpty(), "and therefore no confirmed group");
            assertTrue(refs.unconfirmed().stream().anyMatch(u -> u.file().toString().endsWith("Uses.java")),
                    "Uses' p.x() call is reported as an unconfirmed candidate, never silently dropped");
        }
    }

    /**
     * Go-to-def payoff (red-first) — go-to-def at a cross-file record accessor call lands on the record's
     * synthetic index node (the accessor has no source body), surfaced as synthetic so an agent following
     * the jump is not misled into thinking a component field is the accessor.
     */
    @Test
    void goToDefAtARecordAccessorCallLandsOnItsIndexNode(@TempDir Path indexDir) throws Exception {
        IndexFixture.build(RESOLVE, indexDir);
        Path usesJava = RESOLVE.resolve("recordfix/Uses.java");
        try (EdgeResolver resolver =
                EdgeResolver.open(indexDir, Workspace.ofSourceRoot(RESOLVE), Metrics.create())) {
            // Uses.usePoint(), line 13: `        int a = p.x();` — a column inside the x() call.
            Optional<Definition> def = resolver.findDefinitionAt(usesJava, new Position(13, 19));

            assertTrue(def.isPresent(), "go-to-def resolves the record accessor call");
            assertTrue(def.get().file() != null && def.get().file().toString().endsWith("Point.java"),
                    "the record accessor's definition points at Point.java, the record that induced it");
            assertTrue(SyntheticSymbol.render(def.get().signature()).contains("synthetic"),
                    "the definition is surfaced as synthetic so the agent is not misled");
        }
    }
}

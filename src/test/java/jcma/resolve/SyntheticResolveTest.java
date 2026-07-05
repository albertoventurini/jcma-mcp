package jcma.resolve;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import jcma.IndexFixture;
import jcma.index.Symbol;
import jcma.obs.Metrics;
import jcma.workspace.Workspace;

import java.nio.file.Path;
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
}

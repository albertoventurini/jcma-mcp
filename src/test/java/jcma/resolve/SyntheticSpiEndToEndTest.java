package jcma.resolve;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import jcma.IndexFixture;
import jcma.engine.AnalysisEngine;
import jcma.engine.JavaParserEngine;
import jcma.index.CompactionPolicy;
import jcma.index.LsmStore;
import jcma.index.Symbol;
import jcma.index.UsageNameIndex;
import jcma.index.UsageNameIndexer;
import jcma.obs.Metrics;
import jcma.synth.SyntheticMember;
import jcma.synth.SyntheticMemberProvider;
import jcma.synth.SyntheticMemberRegistry;
import jcma.synth.Target;
import jcma.synth.TypeContext;
import jcma.workspace.FileTable;
import jcma.workspace.Workspace;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Set;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/**
 * Stage 7 extensibility — a <b>non-Lombok</b> {@link SyntheticMemberProvider} works end-to-end with
 * zero core changes, proving the platform is generic and not Lombok-shaped. {@link GreeterProvider} is
 * a throwaway house-annotation provider ({@code @Greeter} on a type induces a {@code String greet()}),
 * registered on the same {@link SyntheticMemberRegistry} that drives <em>both</em> halves: the index
 * (which mints the synthetic {@code greet()} node) and the resolve engine (which injects it so {@code
 * new G().greet()} binds). A confirmed reference on {@code greeter/G#greet().} therefore exercises the
 * whole SPI — registration → index synthesis → augmentation → moniker bridge — with no reference to
 * Lombok anywhere. The registry is the single seam; this is that claim made observable.
 */
class SyntheticSpiEndToEndTest {

    private static final Path SPI = Path.of("src/test/resources/fixtures/synth/spi");
    private static final String GREET = "greeter/G#greet().";

    /** A house-annotation provider: {@code @Greeter} on a type contributes a {@code String greet()}. */
    static final class GreeterProvider implements SyntheticMemberProvider {
        @Override
        public List<SyntheticMember> membersFor(TypeContext type) {
            if (!type.hasAnnotation("Greeter")) {
                return List.of();
            }
            return List.of(SyntheticMember.method(
                    "greet", "String", List.of(), Set.of(), "Greeter", Target.type()));
        }
    }

    @Test
    void aCustomProviderResolvesAConfirmedReferenceEndToEnd(@TempDir Path indexDir) throws Exception {
        SyntheticMemberRegistry registry = SyntheticMemberRegistry.of(new GreeterProvider());
        IndexFixture.build(SPI, indexDir, registry);
        Workspace ws = Workspace.ofSourceRoot(SPI);
        AnalysisEngine engine = new JavaParserEngine(ws, registry);

        LsmStore store = LsmStore.open(indexDir, CompactionPolicy.manual(), Metrics.create());
        Path usagePath = indexDir.resolve(UsageNameIndexer.FILE_NAME);
        UsageNameIndex usageIndex = Files.exists(usagePath) ? UsageNameIndex.load(usagePath) : null;
        FileTable fileTable = FileTable.load(indexDir);
        Path repoRoot = ws.projectRoot().toAbsolutePath().normalize();
        try (EdgeResolver resolver =
                EdgeResolver.over(store, usageIndex, fileTable, engine, repoRoot, Metrics.create())) {
            Symbol greet = resolver.declarations("greet").stream()
                    .filter(s -> GREET.equals(s.moniker()))
                    .findFirst()
                    .orElseThrow(() -> new AssertionError("the custom provider's greet() was not indexed"));
            assertTrue(greet.isSynthetic(), "greet() is a synthetic member, minted by the SPI provider");

            References refs = resolver.findReferences(greet);

            assertEquals(1, refs.totalRefs(), "only H.h()'s new G().greet() — no spurious use-site");
            assertEquals(1, refs.groups().size(), "one enclosing group");
            assertEquals("greeter/H#h().", refs.groups().get(0).enclosingMoniker(),
                    "the confirmed reference is enclosed by H.h(), keyed on the index-time moniker");
            assertTrue(refs.groups().get(0).refs().stream()
                            .anyMatch(r -> r.file().toString().endsWith("H.java")
                                    && r.snippet().contains("greet()")),
                    "the confirmed ref carries H's call site");
        }
    }
}

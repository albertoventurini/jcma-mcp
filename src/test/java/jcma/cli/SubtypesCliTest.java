package jcma.cli;

import static org.junit.jupiter.api.Assertions.assertEquals;

import jcma.IndexFixture;
import jcma.obs.Metrics;
import jcma.workspace.FreshnessSource;
import jcma.workspace.Workspace;

import java.io.ByteArrayOutputStream;
import java.io.PrintStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.time.Duration;
import java.util.List;
import java.util.Set;
import java.util.stream.Collectors;
import java.util.stream.Stream;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/**
 * Task 4b (red-first) — the {@code jcma subtypes} QA surface drives the real index-backed reverse-edge
 * walk ({@code QueryService.subtypes}, the {@code find_subtypes} primitive): fed a repo type's FQN, it
 * emits a {@code SUBTYPE<TAB>superFqn<TAB>subFqn} row per direct {@code EXTENDS}/{@code IMPLEMENTS}
 * in-edge. Over the {@code resolve/subtypes} fixture — interface {@code Shape} with two implementors,
 * class {@code Base} with a subclass — the two queried super types yield their three direct subtypes.
 */
class SubtypesCliTest {

    private static final Path FIXTURE = Path.of("src/test/resources/fixtures/resolve/subtypes");

    private static PrintStream discard() {
        return new PrintStream(new ByteArrayOutputStream());
    }

    @Test
    void emitsDirectSubtypeEdges(@TempDir Path indexDir) throws Exception {
        IndexFixture.build(FIXTURE, indexDir);

        ByteArrayOutputStream buf = new ByteArrayOutputStream();
        try (QuerySessions.Held held = QuerySessions.open(
                indexDir, Workspace.ofSourceRoot(FIXTURE), FreshnessSource.none(), Metrics.noop(), discard())) {
            Subtypes.emit(held.service(), List.of("app.Shape", "app.Base"),
                    Duration.ofSeconds(5), new PrintStream(buf, true, StandardCharsets.UTF_8));
        }

        Set<String> got = Stream.of(buf.toString(StandardCharsets.UTF_8).split("\n"))
                .filter(l -> l.startsWith("SUBTYPE\t"))
                .collect(Collectors.toSet());
        assertEquals(Set.of(
                "SUBTYPE\tapp.Shape\tapp.Circle",
                "SUBTYPE\tapp.Shape\tapp.Square",
                "SUBTYPE\tapp.Base\tapp.Derived"),
                got, got.toString());
    }
}

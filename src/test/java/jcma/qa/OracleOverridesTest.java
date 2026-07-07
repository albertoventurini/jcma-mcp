package jcma.qa;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/**
 * Task 4a (red-first) — the QA javac oracle emits an {@code OVERRIDE subDesc superDesc} row for every
 * method that overrides / implements a direct ancestor method, via {@code Elements.overrides}. The
 * oracle is a JDK single-file source-launch ({@code java qa/oracle/Oracle.java …}); this test drives it
 * in a subprocess over the committed override fixture and asserts the three expected edges — a
 * directly-implemented interface method, an abstract superclass method, and a bounded-generic method
 * whose parameter erases to {@code java.lang.Number} on both descriptors. The descriptors are
 * byte-identical to what {@code jcma resolve-file} emits, so the two diff directly.
 */
class OracleOverridesTest {

    @Test
    void emitsOverrideEdges(@TempDir Path tmp) throws Exception {
        Path oracle = Path.of("qa/oracle/Oracle.java");
        Path fixture = Path.of("src/test/resources/fixtures/engine/overrides");
        assumeTrue(Files.exists(oracle) && Files.isDirectory(fixture), "QA oracle/fixture missing");

        Path out = tmp.resolve("oracle.tsv");
        String java = Path.of(System.getProperty("java.home"), "bin", "java").toString();

        Process p = new ProcessBuilder(java, oracle.toString(), out.toString(), "", fixture.toString())
                .redirectErrorStream(true).start();
        String log = new String(p.getInputStream().readAllBytes());
        int code = p.waitFor();
        assertEquals(0, code, "oracle exited non-zero:\n" + log);

        List<String> rows = Files.readAllLines(out);
        String detail = "\ngot:\n" + String.join("\n", rows) + "\n---oracle log---\n" + log;
        assertTrue(rows.contains("OVERRIDE\tov.Circle#area()\tov.Shape#area()"),
                "expected the directly-implemented interface override edge" + detail);
        assertTrue(rows.contains("OVERRIDE\tov.Circle#describe()\tov.AbstractShape#describe()"),
                "expected the superclass override edge" + detail);
        assertTrue(rows.contains(
                "OVERRIDE\tov.Circle#pick(java.lang.Number)\tov.AbstractShape#pick(java.lang.Number)"),
                "expected the generic (bound-erased) override edge" + detail);
    }
}

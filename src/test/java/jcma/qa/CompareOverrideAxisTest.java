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
 * Task 4a (red-first) — the accuracy comparator scores a <b>Method overrides</b> ({@code OVERRIDE})
 * axis, partitioning each {@code subDesc → superDesc} edge on the declaring type of the overridden
 * (super) method. Runs the single-file {@code Compare.java} in a subprocess over hand-written TSV
 * fixtures: the oracle has two override edges onto a repo-declared super type and one onto an external
 * one; jcma reports the external edge plus one of the two intra edges. So the intra partition is
 * recall 1/2 = 50.0%, precision 1/1 = 100.0% — the missed intra edge is a safe-degraded miss.
 */
class CompareOverrideAxisTest {

    @Test
    void reportScoresOverrideAxis(@TempDir Path tmp) throws Exception {
        Path compare = Path.of("qa/compare/Compare.java");
        assumeTrue(Files.exists(compare), "QA comparator missing");

        Path oracle = tmp.resolve("oracle.tsv");
        Path jcma = tmp.resolve("jcma.tsv");
        Path repoTypes = tmp.resolve("repo-types.txt");
        Path perf = tmp.resolve("perf.properties");
        Path report = tmp.resolve("report.md");
        Path diffs = tmp.resolve("diffs.tsv");

        Files.write(oracle, List.of(
                "OVERRIDE\tapp.Circle#area()\tapp.Shape#area()",
                "OVERRIDE\tapp.Circle#describe()\tapp.Base#describe()",
                "OVERRIDE\tapp.Circle#toString()\tjava.lang.Object#toString()"));
        Files.write(jcma, List.of(
                "OVERRIDE\tapp.Circle#area()\tapp.Shape#area()",
                "OVERRIDE\tapp.Circle#toString()\tjava.lang.Object#toString()"));
        // app.Base is a repo type but app.Circle#describe→app.Base#describe is the missed intra edge;
        // java.lang.Object is external. app.Shape is repo-declared → the matched intra edge.
        Files.write(repoTypes, List.of("app.Shape", "app.Base", "app.Circle"));
        Files.write(perf, List.of());

        String java = Path.of(System.getProperty("java.home"), "bin", "java").toString();
        ProcessBuilder pb = new ProcessBuilder(java, compare.toString(),
                oracle.toString(), jcma.toString(), repoTypes.toString(), perf.toString(),
                report.toString(), diffs.toString(), "fixture")
                .redirectErrorStream(true);
        pb.environment().put("LC_ALL", "C"); // dot decimals in String.format (mirrors the runner)
        Process p = pb.start();
        String log = new String(p.getInputStream().readAllBytes());
        int code = p.waitFor();
        assertEquals(0, code, "compare exited non-zero:\n" + log);

        String md = Files.readString(report);
        assertTrue(md.contains("## Method overrides"), "expected a Method overrides section:\n" + md);
        // Intra partition: oracle=2 (onto Shape, Base), jcma=1 (onto Shape), matched=1.
        assertTrue(md.contains("| intra-repo | 2 | 1 | 1 | 50.0% | 100.0% |"),
                "expected the intra override partition row; report was:\n" + md);
    }
}

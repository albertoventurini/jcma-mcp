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
 * Task 4b (red-first) — the comparator scores a <b>Type subtypes</b> ({@code SUBTYPE}) axis. The oracle
 * emits no SUBTYPE rows; the truth set is its {@code SUPERTYPE} rows <em>transposed</em>
 * (owner=super, dep=sub), <b>restricted to rows whose super FQN is repo-declared</b> — the harness only
 * queries repo types, so an external supertype's repo subtype is out of query scope and must not count
 * as a false miss. jcma's SUBTYPE rows are read straight from its tsv.
 *
 * <p>Fixture: three repo-declared supertype edges (two onto {@code Shape}, one onto {@code Base}) plus
 * one onto external {@code java.util.ArrayList}. The external one must NOT invert into a SUBTYPE oracle
 * edge, so the oracle SUBTYPE set is 3; jcma reports exactly those 3 → intra recall/precision 100%.
 */
class CompareSubtypeAxisTest {

    @Test
    void reportScoresSubtypeAxisInvertingSupertypes(@TempDir Path tmp) throws Exception {
        Path compare = Path.of("qa/compare/Compare.java");
        assumeTrue(Files.exists(compare), "QA comparator missing");

        Path oracle = tmp.resolve("oracle.tsv");
        Path jcma = tmp.resolve("jcma.tsv");
        Path repoTypes = tmp.resolve("repo-types.txt");
        Path perf = tmp.resolve("perf.properties");
        Path report = tmp.resolve("report.md");
        Path diffs = tmp.resolve("diffs.tsv");

        // Oracle emits only SUPERTYPE rows (sub → super). app.Ext extends external ArrayList.
        Files.write(oracle, List.of(
                "SUPERTYPE\tapp.Circle\tapp.Shape",
                "SUPERTYPE\tapp.Square\tapp.Shape",
                "SUPERTYPE\tapp.Derived\tapp.Base",
                "SUPERTYPE\tapp.Ext\tjava.util.ArrayList"));
        // jcma emits the transposed SUBTYPE rows for the repo-declared supers only.
        Files.write(jcma, List.of(
                "SUBTYPE\tapp.Shape\tapp.Circle",
                "SUBTYPE\tapp.Shape\tapp.Square",
                "SUBTYPE\tapp.Base\tapp.Derived"));
        Files.write(repoTypes, List.of("app.Shape", "app.Base", "app.Circle", "app.Square",
                "app.Derived", "app.Ext"));
        Files.write(perf, List.of());

        String java = Path.of(System.getProperty("java.home"), "bin", "java").toString();
        ProcessBuilder pb = new ProcessBuilder(java, compare.toString(),
                oracle.toString(), jcma.toString(), repoTypes.toString(), perf.toString(),
                report.toString(), diffs.toString(), "fixture")
                .redirectErrorStream(true);
        pb.environment().put("LC_ALL", "C");
        Process p = pb.start();
        String log = new String(p.getInputStream().readAllBytes());
        int code = p.waitFor();
        assertEquals(0, code, "compare exited non-zero:\n" + log);

        String md = Files.readString(report);
        assertTrue(md.contains("## Type subtypes"), "expected a Type subtypes section:\n" + md);
        // Inverted oracle set = 3 (external ArrayList→Ext excluded); jcma = 3; matched = 3.
        assertTrue(md.contains("| intra-repo | 3 | 3 | 3 | 100.0% | 100.0% |"),
                "expected the intra subtype partition row (external super excluded); report was:\n" + md);
    }
}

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
 * Task 3 (red-first) — the accuracy comparator reports a <b>synthetic-vs-real slice</b> of the member
 * axis, keyed on the {@code _SYNTHETIC} label (like the intra/external partition rows), while the
 * member <em>headline</em> stays label-blind (matched on {@code (owner, descriptor)}) so a byte-identical
 * member counted synthetic on one side and real on the other never becomes a phantom headline miss.
 *
 * <p>Runs the single-file {@code Compare.java} in a subprocess over hand-written TSV fixtures. The
 * oracle set has two generator-synthetic uses ({@code getValue}, {@code getName}), two
 * language-implicit record uses ({@code amount}, {@code label}) and one real one; jcma reports one of
 * each synthetic/implicit pair and the real one. So the {@code synthetic (generator)} slice is recall
 * 1/2 = 50.0%, precision 1/1 = 100.0%; the {@code language-implicit} slice is likewise 50.0% / 100.0%
 * — two clean {@code rp}s on matching labels, no set-subtraction. The label-blind headline unions
 * {@code MEMBERREF ∪ MEMBERREF_SYNTHETIC ∪ MEMBERREF_IMPLICIT} (matched on {@code (owner, descriptor)}),
 * so a label disagreement on a byte-identical member is a slice difference, never a phantom headline miss.
 */
class CompareSyntheticSliceTest {

    @Test
    void reportShowsPopulatedSyntheticAndImplicitSlices(@TempDir Path tmp) throws Exception {
        Path compare = Path.of("qa/compare/Compare.java");
        assumeTrue(Files.exists(compare), "QA comparator missing");

        Path oracle = tmp.resolve("oracle.tsv");
        Path jcma = tmp.resolve("jcma.tsv");
        Path repoTypes = tmp.resolve("repo-types.txt");
        Path perf = tmp.resolve("perf.properties");
        Path report = tmp.resolve("report.md");
        Path diffs = tmp.resolve("diffs.tsv");

        Files.write(oracle, List.of(
                "MEMBERREF_SYNTHETIC\tapp.Caller\tapp.Model#getValue()",
                "MEMBERREF_SYNTHETIC\tapp.Caller\tapp.Model#getName()",
                "MEMBERREF_IMPLICIT\tapp.Caller\tapp.Rec#amount()",
                "MEMBERREF_IMPLICIT\tapp.Caller\tapp.Rec#label()",
                "MEMBERREF\tapp.Caller\tapp.Model#realMethod()"));
        Files.write(jcma, List.of(
                "MEMBERREF_SYNTHETIC\tapp.Caller\tapp.Model#getValue()",
                "MEMBERREF_IMPLICIT\tapp.Caller\tapp.Rec#amount()",
                "MEMBERREF\tapp.Caller\tapp.Model#realMethod()"));
        Files.write(repoTypes, List.of("app.Model", "app.Rec", "app.Caller"));
        Files.write(perf, List.of());

        String java = Path.of(System.getProperty("java.home"), "bin", "java").toString();
        ProcessBuilder pb = new ProcessBuilder(java, compare.toString(),
                oracle.toString(), jcma.toString(), repoTypes.toString(), perf.toString(),
                report.toString(), diffs.toString(), "fixture")
                .redirectErrorStream(true);
        // Mirror the runner (qa-deps-accuracy.sh sets LC_ALL=C): C locale → dot decimals in String.format.
        pb.environment().put("LC_ALL", "C");
        Process p = pb.start();
        String log = new String(p.getInputStream().readAllBytes());
        int code = p.waitFor();
        assertEquals(0, code, "compare exited non-zero:\n" + log);

        String md = Files.readString(report);
        // The member section carries two clean slice rows, each oracle=2, jcma=1, matched=1,
        // recall 50.0%, precision 100.0% (mirrors the intra/external partition-row rendering).
        assertTrue(md.contains("| synthetic (generator) | 2 | 1 | 1 | 50.0% | 100.0% |"),
                "expected a populated generator-synthetic slice row in the member section; report was:\n" + md);
        assertTrue(md.contains("| language-implicit | 2 | 1 | 1 | 50.0% | 100.0% |"),
                "expected a populated language-implicit slice row in the member section; report was:\n" + md);
        // Headline is label-blind: in-repo oracle unions all three member labels (getValue, getName,
        // amount, label, realMethod = 5). A label disagreement never becomes a phantom headline miss.
        assertTrue(md.contains("| in-repo | 5 | 3 | 3 | 60.0% | 100.0% |"),
                "expected a label-blind in-repo member headline unioning all three labels; report was:\n" + md);
    }
}

package jcma.qa;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

import java.nio.file.Files;
import java.nio.file.Path;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/**
 * Task 5 (red-first) — the accuracy comparator opens the report with a compact <b>per-axis Overview</b>
 * table (micro recall/precision, intra + external) rendered <em>before</em> the detailed per-axis
 * sections but computed from the same numbers. Members and fields each carry a {@code · synthetic}
 * sub-row (external N/A → {@code —}), matching the detailed sections' synthetic slice.
 *
 * <p>Runs the single-file {@code Compare.java} in a subprocess over the committed
 * {@code qa/fixtures/overview/} TSVs, whose edges span every axis with hand-computable recall/precision:
 * <ul>
 *   <li>supertypes — intra oracle {Sub→Base, Circle→Shape, B→Base}=3, jcma {Sub→Base, Circle→Shape,
 *       C→Shape}=3, matched 2 → 66.7% / 66.7%; ext {A→List} 1/1 → 100% / 100%.
 *   <li>type refs — intra oracle {A→B, C→Base}=2, jcma {A→B, A→C}=2, matched {A→B} → 50.0% / 50.0%;
 *       ext {A→List} → 100% / 100%.
 *   <li>members (label-blind ∪ synthetic) — intra oracle {B#foo(), C#getName()}=2, jcma {B#foo()}=1,
 *       matched 1 → 50.0% / 100.0%; ext {List#add} → 100% / 100%.
 *   <li>members · synthetic — oracle {C#getName()}=1, jcma {}=0 → 0.0% / 100.0%.
 *   <li>fields — intra {B#field1, C#value} both sides → 100% / 100%.
 *   <li>fields · synthetic — {C#value} both sides → 100% / 100%.
 *   <li>overrides — intra {Sub#foo()→Base#foo()} both sides → 100% / 100%.
 *   <li>subtypes — inverted oracle {Base→Sub, Shape→Circle, Base→B}=3, jcma 2, matched 2 → 66.7% / 100%.
 * </ul>
 */
class CompareOverviewTest {

    @Test
    void reportOpensWithPerAxisOverviewTable(@TempDir Path tmp) throws Exception {
        Path compare = Path.of("qa/compare/Compare.java");
        Path oracle = Path.of("qa/fixtures/overview/oracle.tsv");
        Path jcma = Path.of("qa/fixtures/overview/jcma.tsv");
        Path repoTypes = Path.of("qa/fixtures/overview/repo-types.txt");
        assumeTrue(Files.exists(compare) && Files.exists(oracle), "QA comparator / fixtures missing");

        Path perf = tmp.resolve("perf.properties");
        Path report = tmp.resolve("report.md");
        Path diffs = tmp.resolve("diffs.tsv");
        Files.writeString(perf, "");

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
        assertTrue(md.contains("## Overview"), "expected an Overview section; report was:\n" + md);

        // The Overview must precede the first detailed section (## Supertypes ...).
        assertTrue(md.indexOf("## Overview") < md.indexOf("## Supertypes"),
                "Overview must come before the detailed sections; report was:\n" + md);

        String[] rows = {
                "| supertypes | 66.7% | 66.7% | 100.0% | 100.0% |",
                "| type refs | 50.0% | 50.0% | 100.0% | 100.0% |",
                "| members | 50.0% | 100.0% | 100.0% | 100.0% |",
                "| members · synthetic (generator) | 0.0% | 100.0% | — | — |",
                "| fields | 100.0% | 100.0% | 100.0% | 100.0% |",
                "| fields · synthetic (generator) | 100.0% | 100.0% | — | — |",
                "| overrides | 100.0% | 100.0% | 100.0% | 100.0% |",
                "| subtypes | 66.7% | 100.0% | 100.0% | 100.0% |",
        };
        for (String row : rows) {
            assertTrue(md.contains(row), "expected Overview row:\n  " + row + "\nin report:\n" + md);
        }
    }
}

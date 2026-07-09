package jcma.qa;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/**
 * Task 3 (red-first) — the QA javac oracle, run in {@code --lombok} mode, attributes a use of a
 * Lombok-generated member the {@code MEMBERREF_SYNTHETIC} label. The oracle is a JDK single-file
 * source-launch ({@code java qa/oracle/Oracle.java …}); this test drives it in a subprocess over the
 * committed {@code qa/fixtures/lombok} fixture with Lombok on the annotation-processor path, so javac
 * actually attributes the generated getter/setter/builder members. A member whose enclosing type is
 * source-attributed but whose own declaration has no real source span is Lombok-generated → its uses
 * carry {@code MEMBERREF_SYNTHETIC}, byte-identical to a real {@code MEMBERREF} except for the label.
 *
 * <p>The Lombok jar comes from a test-only Gradle configuration, handed in as the
 * {@code jcma.test.lombok.jar} system property (see build.gradle.kts). Outside Gradle the property is
 * absent and the test skips rather than failing.
 */
class OracleLombokModeTest {

    /** The exact {@code --add-opens} set Lombok needs to run inside javac on JDK 25 (spike-pinned). */
    private static final List<String> ADD_OPENS = List.of(
            "--add-opens", "jdk.compiler/com.sun.tools.javac.code=ALL-UNNAMED",
            "--add-opens", "jdk.compiler/com.sun.tools.javac.comp=ALL-UNNAMED",
            "--add-opens", "jdk.compiler/com.sun.tools.javac.file=ALL-UNNAMED",
            "--add-opens", "jdk.compiler/com.sun.tools.javac.main=ALL-UNNAMED",
            "--add-opens", "jdk.compiler/com.sun.tools.javac.model=ALL-UNNAMED",
            "--add-opens", "jdk.compiler/com.sun.tools.javac.parser=ALL-UNNAMED",
            "--add-opens", "jdk.compiler/com.sun.tools.javac.processing=ALL-UNNAMED",
            "--add-opens", "jdk.compiler/com.sun.tools.javac.tree=ALL-UNNAMED",
            "--add-opens", "jdk.compiler/com.sun.tools.javac.util=ALL-UNNAMED",
            "--add-opens", "jdk.compiler/com.sun.tools.javac.jvm=ALL-UNNAMED",
            "--add-opens", "jdk.compiler/com.sun.tools.javac.api=ALL-UNNAMED");

    @Test
    void syntheticMemberUsesAreLabeledSynthetic(@TempDir Path tmp) throws Exception {
        String lombok = System.getProperty("jcma.test.lombok.jar");
        assumeTrue(lombok != null && Files.exists(Path.of(lombok)),
                "jcma.test.lombok.jar not set (run under Gradle) — skipping oracle Lombok-mode test");

        Path oracle = Path.of("qa/oracle/Oracle.java");
        Path fixture = Path.of("qa/fixtures/lombok");
        assumeTrue(Files.exists(oracle) && Files.isDirectory(fixture), "QA oracle/fixture missing");

        Path out = tmp.resolve("oracle.tsv");
        String java = Path.of(System.getProperty("java.home"), "bin", "java").toString();

        List<String> cmd = new ArrayList<>();
        cmd.add(java);
        cmd.addAll(ADD_OPENS);
        cmd.add(oracle.toString());
        cmd.add(out.toString());
        cmd.add(lombok);            // classpath: the fixture imports lombok.Data / lombok.Builder
        cmd.add("--lombok");        // Lombok mode (replaces -proc:none with Lombok's processor)
        cmd.add(lombok);
        cmd.add(fixture.toString()); // source root

        Process p = new ProcessBuilder(cmd).redirectErrorStream(true).start();
        String log = new String(p.getInputStream().readAllBytes());
        int code = p.waitFor();
        assertEquals(0, code, "oracle exited non-zero:\n" + log);

        List<String> rows = Files.readAllLines(out);
        // The @Data getter call m.getValue() binds only because Lombok generated getValue() → the
        // oracle tags it MEMBERREF_SYNTHETIC, attributed to the calling type, byte-identical
        // descriptor to a real member call.
        assertTrue(rows.contains("MEMBERREF_SYNTHETIC\tlombokfix.Caller\tlombokfix.Model#getValue()"),
                "expected a MEMBERREF_SYNTHETIC row for the generated getter; got:\n"
                        + String.join("\n", rows) + "\n---oracle log---\n" + log);
        // Rec.amount() is a language-mandated record accessor — NOT a Lombok generator member — so the
        // oracle tags it MEMBERREF_IMPLICIT (Elements.getOrigin == MANDATED), the clean 3-way split.
        assertTrue(rows.contains("MEMBERREF_IMPLICIT\tlombokfix.Caller\tlombokfix.Rec#amount()"),
                "expected a MEMBERREF_IMPLICIT row for the record accessor; got:\n"
                        + String.join("\n", rows) + "\n---oracle log---\n" + log);
    }
}

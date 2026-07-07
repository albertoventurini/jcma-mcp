package jcma.engine;

import static org.junit.jupiter.api.Assertions.assertTrue;

import jcma.workspace.Workspace;

import java.nio.file.Path;
import java.util.List;
import java.util.Set;
import java.util.stream.Collectors;
import org.junit.jupiter.api.Test;

/**
 * Task 3 (red-first) — the member axis tags a use of a <b>synthetic</b> (Lombok-generated) member
 * with the {@code MEMBERREF_SYNTHETIC} label, distinct from a real-member {@code MEMBERREF}. jcma
 * already resolves synthetic members natively (the synthetic-members feature injects bodyless nodes,
 * default-on in the engine's {@code resolve-file} builds), so this is pure <em>tagging</em>: after a
 * successful resolve, the resolved declaration's backing AST is synthetic
 * ({@link JavaParserEngine#isSynthetic}), so the row's label is {@code MEMBERREF_SYNTHETIC}.
 *
 * <p>Reuses the existing synthetic resolve fixtures ({@code synth/resolve/lombokfix}): {@code @Data
 * class A} induces a synthetic {@code getValue()}, and {@code B.h()} calls {@code new A().getValue()};
 * {@code @Builder class C} induces a nested {@code CBuilder} with a fluent {@code value(int)} setter,
 * and {@code D.h()} calls {@code C.builder().value(3).build()}. No Lombok jar — the augmentation is
 * source-level.
 */
class ResolveFileSyntheticMemberTest {

    private static final Path DIR = Path.of("src/test/resources/fixtures/synth/resolve");

    private static JavaParserEngine engine() {
        Workspace ws = Workspace.ofSourceRoot(DIR);
        return new JavaParserEngine(ws); // default-on synthesis (defaultRegistry())
    }

    /** Resolved member deps rendered as a stable {@code RELATION owner -> descriptor} set. */
    private static Set<String> resolvedMembers(List<MemberDependency> deps) {
        return deps.stream()
                .filter(MemberDependency::resolved)
                .map(d -> d.relation() + " " + d.ownerFqn() + " -> " + d.descriptor())
                .collect(Collectors.toSet());
    }

    @Test
    void syntheticGetterCallIsTaggedSynthetic() throws Exception {
        JavaParserEngine engine = engine();
        ParsedUnit unit = engine.parse(DIR.resolve("lombokfix/B.java"));

        Set<String> got = resolvedMembers(engine.resolveFileMemberDependencies(unit));

        // B.h()'s new A().getValue() binds to the synthetic getter → tagged MEMBERREF_SYNTHETIC,
        // NOT a plain MEMBERREF (the byte-identical descriptor is unchanged; only the label differs).
        assertTrue(got.contains("MEMBERREF_SYNTHETIC lombokfix.B -> lombokfix.A#getValue()"),
                "synthetic getter call must be tagged MEMBERREF_SYNTHETIC: " + got);
    }

    @Test
    void syntheticBuilderSetterCallIsTaggedSynthetic() throws Exception {
        JavaParserEngine engine = engine();
        ParsedUnit unit = engine.parse(DIR.resolve("lombokfix/D.java"));

        Set<String> got = resolvedMembers(engine.resolveFileMemberDependencies(unit));

        // D.h()'s .value(3) binds to the fluent setter on the nested synthetic CBuilder → synthetic.
        assertTrue(got.contains("MEMBERREF_SYNTHETIC lombokfix.D -> lombokfix.C.CBuilder#value(int)"),
                "synthetic builder setter call must be tagged MEMBERREF_SYNTHETIC: " + got);
    }
}

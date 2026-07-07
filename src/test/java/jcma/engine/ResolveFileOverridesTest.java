package jcma.engine;

import static org.junit.jupiter.api.Assertions.assertEquals;

import jcma.workspace.Workspace;

import java.nio.file.Path;
import java.util.List;
import java.util.Set;
import java.util.stream.Collectors;
import org.junit.jupiter.api.Test;

/**
 * Task 4a (red-first) — the whole-file <em>override</em> extraction behind the QA {@code resolve-file}
 * surface: for every method declared in a unit, the {@code OVERRIDE subDesc superDesc} edge to each
 * direct ancestor method it overrides/implements (same name + erased parameter list). Both descriptors
 * are the erased {@code declTypeFqn#name(erasedParams)} byte-identity contract shared with the javac
 * oracle, so these assertions pin the exact override edge set (interface-through-abstract, superclass,
 * and generic → bound-erasure param matching).
 */
class ResolveFileOverridesTest {

    private static final Path DIR = Path.of("src/test/resources/fixtures/engine/overrides");

    private static JavaParserEngine engine() {
        Workspace ws = new Workspace(DIR, List.of(DIR), List.of());
        return new JavaParserEngine(ws);
    }

    /** Render the resolved override edges as a stable {@code sub -> super} set for assertion. */
    private static Set<String> resolvedOverrides(List<MethodOverride> overrides) {
        return overrides.stream()
                .filter(MethodOverride::resolved)
                .map(o -> o.subDescriptor() + " -> " + o.superDescriptor())
                .collect(Collectors.toSet());
    }

    @Test
    void extractsOverrideEdgesAcrossTheHierarchy() throws Exception {
        JavaParserEngine engine = engine();
        ParsedUnit unit = engine.parse(DIR.resolve("ov/Circle.java"));

        Set<String> got = resolvedOverrides(engine.resolveFileOverrides(unit));

        // Circle.area overrides the directly-implemented interface method Shape.area; Circle.describe
        // overrides the abstract superclass method; Circle.pick overrides the generic superclass
        // method, its param erased to the leftmost bound Number on BOTH sides of the edge.
        assertEquals(Set.of(
                "ov.Circle#area() -> ov.Shape#area()",
                "ov.Circle#describe() -> ov.AbstractShape#describe()",
                "ov.Circle#pick(java.lang.Number) -> ov.AbstractShape#pick(java.lang.Number)"),
                got, got.toString());
    }

    @Test
    void skipsAnonymousClassOverridesWithNoNavigableType() throws Exception {
        JavaParserEngine engine = engine();
        ParsedUnit unit = engine.parse(DIR.resolve("ov/AnonUser.java"));

        // The anonymous Shape.area() override has no navigable declaring-type FQN, so the axis skips it
        // (the oracle renders such a type's qualified name empty) — and make() overrides nothing. So the
        // file yields no override edges: a fairness skip, symmetric with the javac oracle.
        assertEquals(Set.of(), resolvedOverrides(engine.resolveFileOverrides(unit)),
                "anonymous-class overrides must be skipped (no navigable declaring type)");
    }
}

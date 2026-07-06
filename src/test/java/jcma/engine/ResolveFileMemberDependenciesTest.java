package jcma.engine;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import jcma.workspace.Workspace;

import java.nio.file.Path;
import java.util.List;
import java.util.Set;
import java.util.stream.Collectors;
import org.junit.jupiter.api.Test;

/**
 * The whole-file <em>member</em>-dependency extraction behind the QA {@code resolve-file} surface: for
 * every method invocation and the member side of every method reference in a unit, the erased
 * {@code declTypeFqn#name(erasedParams)} descriptor of the resolved method, attributed to its
 * immediately enclosing type. Reuses the same per-node resolve a real {@code find_references} uses —
 * exhaustive selection, identical resolution. The descriptor is the byte-identity contract shared with
 * the javac oracle, so these assertions pin the exact rendering (overload discrimination, generic →
 * bound erasure, varargs → array, inherited → declaring type, method-ref member side).
 */
class ResolveFileMemberDependenciesTest {

    private static final Path DIR = Path.of("src/test/resources/fixtures/engine/resolve-file");

    private static JavaParserEngine engine() {
        Workspace ws = new Workspace(DIR, List.of(DIR), List.of());
        return new JavaParserEngine(ws);
    }

    /** Render the resolved member deps as a stable {@code RELATION owner -> descriptor} set for assertion. */
    private static Set<String> resolvedMembers(List<MemberDependency> deps) {
        return deps.stream()
                .filter(MemberDependency::resolved)
                .map(d -> d.relation() + " " + d.ownerFqn() + " -> " + d.descriptor())
                .collect(Collectors.toSet());
    }

    @Test
    void extractsMethodDescriptorsWithErasedParams() throws Exception {
        JavaParserEngine engine = engine();
        ParsedUnit unit = engine.parse(DIR.resolve("q/Caller.java"));

        List<MemberDependency> deps = engine.resolveFileMemberDependencies(unit);
        Set<String> got = resolvedMembers(deps);

        // Overload discrimination: the two f(...) overloads render as distinct descriptors.
        assertTrue(got.contains("MEMBERREF q.Caller -> q.CallTargets#f(int)"), got.toString());
        assertTrue(got.contains("MEMBERREF q.Caller -> q.CallTargets#f(java.lang.String)"), got.toString());
        // Generic method: the param renders as the erasure of its leftmost bound (Number), not the
        // call-site-inferred Integer.
        assertTrue(got.contains("MEMBERREF q.Caller -> q.CallTargets#g(java.lang.Number)"), got.toString());
        // Varargs T... is an array type on both sides -> java.lang.String[] (no special-casing).
        assertTrue(got.contains("MEMBERREF q.Caller -> q.CallTargets#h(java.lang.String[])"), got.toString());
        // Plain array param -> int[].
        assertTrue(got.contains("MEMBERREF q.Caller -> q.CallTargets#arr(int[])"), got.toString());
        // Inherited call -> the DECLARING supertype, not the receiver's static type.
        assertTrue(got.contains("MEMBERREF q.Caller -> q.CallBase#inherited()"), got.toString());
    }

    @Test
    void methodReferenceMemberSideResolves() throws Exception {
        JavaParserEngine engine = engine();
        ParsedUnit unit = engine.parse(DIR.resolve("q/Caller.java"));

        List<MemberDependency> deps = engine.resolveFileMemberDependencies(unit);
        Set<String> got = resolvedMembers(deps);

        // stat(String) is referenced ONLY via the CallTargets::stat method reference (never called
        // directly), so its presence proves the member side of a method reference is resolved and
        // projected to the descriptor. (JavaParser 3.28.2 resolves a static Type::method reference but
        // not an unbound-instance overloaded one, so a static method is the resolvable representative.)
        assertTrue(got.contains("MEMBERREF q.Caller -> q.CallTargets#stat(java.lang.String)"),
                "method-ref member side must resolve to stat(String): " + got);

        // Dedup: f(int) is reachable from a single call site — exactly one row, keyed by descriptor.
        long fInt = deps.stream()
                .filter(MemberDependency::resolved)
                .filter(d -> d.descriptor().equals("q.CallTargets#f(int)"))
                .count();
        assertEquals(1, fInt, "member deps must dedup per (relation, owner, descriptor)");
    }
}

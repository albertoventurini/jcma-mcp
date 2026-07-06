package jcma.engine;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import jcma.workspace.Workspace;

import java.nio.file.Path;
import java.util.List;
import java.util.Set;
import java.util.stream.Collectors;
import org.junit.jupiter.api.Test;

/**
 * The constructor + field member axes behind the QA {@code resolve-file} surface (Task 2). Every
 * {@code new X(..)} / {@code X::new} renders a {@code declType#<init>(erasedParams)} MEMBERREF
 * (overloads stay distinct, the literal {@code <init>} pinned); every field / enum-constant use renders
 * a {@code declType#field} FIELDREF keyed on the <em>declaring</em> type (so an inherited field
 * attributes to its supertype); a local / parameter use emits no FIELDREF. The descriptor is the
 * byte-identity contract shared with the javac oracle, so these assertions pin the exact rendering.
 */
class ResolveFileFieldCtorDependenciesTest {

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
    void constructorDescriptorsDiscriminateOverloads() throws Exception {
        JavaParserEngine engine = engine();
        ParsedUnit unit = engine.parse(DIR.resolve("q/MemberUses.java"));
        Set<String> got = resolvedMembers(engine.resolveFileMemberDependencies(unit));

        // A `new X(..)` binds a constructor: emitted as MEMBERREF declType#<init>(erasedParams), with the
        // literal <init> pinned and the two overloads kept distinct (int vs String).
        assertTrue(got.contains("MEMBERREF q.MemberUses -> q.CtorTargets#<init>(int)"), got.toString());
        assertTrue(got.contains("MEMBERREF q.MemberUses -> q.CtorTargets#<init>(java.lang.String)"), got.toString());
        // A base-class ctor.
        assertTrue(got.contains("MEMBERREF q.MemberUses -> q.CtorBase#<init>()"), got.toString());

        // A constructor REFERENCE `CtorRef::new` is unresolvable by JavaParser 3.28.2 — its
        // MethodReferenceExpr.resolve() throws "Constructor calls not yet resolvable" — so it
        // safe-degrades to a miss (like Task-1's unbound-instance overloaded method refs), never a
        // guessed descriptor. The oracle (javac) resolves it, so this is a tolerable recall miss.
        assertFalse(got.contains("MEMBERREF q.MemberUses -> q.CtorRef#<init>(java.lang.String)"), got.toString());
    }

    @Test
    void fieldReferencesRenderDeclaringType() throws Exception {
        JavaParserEngine engine = engine();
        ParsedUnit unit = engine.parse(DIR.resolve("q/MemberUses.java"));
        List<MemberDependency> deps = engine.resolveFileMemberDependencies(unit);
        Set<String> got = resolvedMembers(deps);

        // Instance field read+write -> FIELDREF declType#field.
        assertTrue(got.contains("FIELDREF q.MemberUses -> q.FieldTargets#count"), got.toString());
        // Static field.
        assertTrue(got.contains("FIELDREF q.MemberUses -> q.FieldTargets#total"), got.toString());
        // Inherited field -> the DECLARING supertype, not the accessing subtype.
        assertTrue(got.contains("FIELDREF q.MemberUses -> q.FieldBase#inheritedField"), got.toString());
        // An enum constant counts as a field reference.
        assertTrue(got.contains("FIELDREF q.MemberUses -> q.Color#RED"), got.toString());

        // Dedup: the instance field is read AND written -> exactly one row, keyed by descriptor.
        long count = deps.stream()
                .filter(MemberDependency::resolved)
                .filter(d -> d.descriptor().equals("q.FieldTargets#count"))
                .count();
        assertEquals(1, count, "field deps must dedup per (relation, owner, descriptor)");
    }

    @Test
    void deadlineSafeDegradesToPartialResult() throws Exception {
        JavaParserEngine engine = engine();
        ParsedUnit unit = engine.parse(DIR.resolve("q/MemberUses.java"));

        // An already-elapsed deadline stops before the first occurrence -> no rows, and crucially NOT a
        // throw (a cooperative single-threaded budget, the batch's safe-degrade for a pathological file).
        List<MemberDependency> truncated = engine.resolveFileMemberDependencies(unit, Long.MIN_VALUE);
        assertTrue(truncated.isEmpty(), "a past deadline must safe-degrade to no rows: " + truncated);

        // The unbounded default (Long.MAX_VALUE, what the no-arg overload passes) resolves the full set,
        // so the truncated run is a subset — a recall miss on the tail, never extra/wrong rows.
        List<MemberDependency> full = engine.resolveFileMemberDependencies(unit, Long.MAX_VALUE);
        assertFalse(full.isEmpty(), "unbounded resolution must produce the full set");
        assertEquals(full, engine.resolveFileMemberDependencies(unit),
                "the no-arg overload must equal the unbounded (MAX_VALUE) overload");
    }

    @Test
    void localsAndParametersEmitNoFieldRef() throws Exception {
        JavaParserEngine engine = engine();
        ParsedUnit unit = engine.parse(DIR.resolve("q/MemberUses.java"));
        List<MemberDependency> deps = engine.resolveFileMemberDependencies(unit);

        // The local `read` and the parameter `param` resolve to non-field values -> no FIELDREF may be
        // emitted for them (the exclusion guard). A local/param is skipped, never guessed as a field.
        boolean localOrParamField = deps.stream()
                .filter(MemberDependency::resolved)
                .filter(d -> d.relation().equals("FIELDREF"))
                .anyMatch(d -> d.descriptor().endsWith("#read") || d.descriptor().endsWith("#param"));
        assertFalse(localOrParamField, "locals/params must not emit FIELDREF: " + deps);
    }
}

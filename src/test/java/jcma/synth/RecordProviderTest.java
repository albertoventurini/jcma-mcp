package jcma.synth;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.List;
import java.util.Optional;
import org.junit.jupiter.api.Test;

/**
 * The {@link RecordProvider} contract: a Java record's components → the implicit members the language
 * synthesizes (a public accessor per component + the canonical constructor). Pure — no JavaParser, no
 * index — mirroring {@link LombokProviderTest}. Each case builds a neutral {@link TypeContext} with
 * {@code isRecord=true} and a {@code components} list, and asserts the synthesized members (kind,
 * name, return/param types, anchor, {@code "record"} inducing label), the conflict-skip against an
 * explicit accessor / written canonical constructor, and that a non-record synthesizes nothing.
 */
class RecordProviderTest {

    private final RecordProvider provider = new RecordProvider();

    // ---- helpers -----------------------------------------------------------------------------

    /** A record component — implicitly final, non-static, no annotations. */
    private static FieldInfo comp(String name, String type) {
        return new FieldInfo(name, type, false, true, List.of());
    }

    private static TypeContext record(String name, List<FieldInfo> components) {
        return new TypeContext(name, List.of(), List.of(), List.of(), List.of(), true, components);
    }

    private static TypeContext record(String name, List<FieldInfo> components, List<MemberSig> existing) {
        return new TypeContext(name, List.of(), List.of(), existing, List.of(), true, components);
    }

    private static Optional<SyntheticMember> find(List<SyntheticMember> members, SyntheticMember.Kind kind,
            String name, int arity) {
        return members.stream()
                .filter(m -> m.kind() == kind && m.name().equals(name) && m.arity() == arity)
                .findFirst();
    }

    private static SyntheticMember require(List<SyntheticMember> members, SyntheticMember.Kind kind,
            String name, int arity) {
        return find(members, kind, name, arity)
                .orElseThrow(() -> new AssertionError("expected " + kind + " " + name + "/" + arity
                        + " in " + members));
    }

    private static boolean has(List<SyntheticMember> members, SyntheticMember.Kind kind, String name, int arity) {
        return find(members, kind, name, arity).isPresent();
    }

    // ---- plain record ------------------------------------------------------------------------

    @Test
    void plainRecordGeneratesAccessorsAndCanonicalConstructor() {
        var members = provider.membersFor(record("Point", List.of(comp("x", "int"), comp("y", "int"))));

        SyntheticMember x = require(members, SyntheticMember.Kind.METHOD, "x", 0);
        assertEquals("int", x.returnType());
        assertEquals(List.of(), x.paramTypes());
        assertEquals("record", x.inducingAnnotation());
        assertEquals(Target.Anchor.FIELD, x.target().anchor(), "accessor anchors on its component");
        assertEquals("x", x.target().fieldName());

        SyntheticMember y = require(members, SyntheticMember.Kind.METHOD, "y", 0);
        assertEquals("int", y.returnType());

        SyntheticMember ctor = require(members, SyntheticMember.Kind.CONSTRUCTOR, "Point", 2);
        assertEquals(List.of("int", "int"), ctor.paramTypes());
        assertEquals("record", ctor.inducingAnnotation());
        assertEquals(Target.Anchor.TYPE, ctor.target().anchor(), "canonical ctor anchors on the type");
    }

    // ---- conflict-skip: explicit accessor ----------------------------------------------------

    @Test
    void explicitAccessorIsNotSynthesized() {
        var members = provider.membersFor(record("Point",
                List.of(comp("x", "int"), comp("y", "int")),
                List.of(new MemberSig("x", 0))));
        assertFalse(has(members, SyntheticMember.Kind.METHOD, "x", 0), "yields to an explicit accessor");
        assertTrue(has(members, SyntheticMember.Kind.METHOD, "y", 0), "but still generates the rest");
        assertTrue(has(members, SyntheticMember.Kind.CONSTRUCTOR, "Point", 2), "ctor still synthesized");
    }

    // ---- conflict-skip: written canonical constructor (compact or full) -----------------------

    @Test
    void writtenCanonicalConstructorIsNotSynthesized() {
        var members = provider.membersFor(record("Point",
                List.of(comp("x", "int"), comp("y", "int")),
                List.of(new MemberSig("Point", 2))));
        assertFalse(has(members, SyntheticMember.Kind.CONSTRUCTOR, "Point", 2),
                "yields to a written canonical constructor");
        assertTrue(has(members, SyntheticMember.Kind.METHOD, "x", 0), "accessors still synthesized");
        assertTrue(has(members, SyntheticMember.Kind.METHOD, "y", 0));
    }

    // ---- empty record ------------------------------------------------------------------------

    @Test
    void emptyRecordGeneratesOnlyTheCanonicalConstructor() {
        var members = provider.membersFor(record("Empty", List.of()));
        assertTrue(members.stream().noneMatch(m -> m.kind() == SyntheticMember.Kind.METHOD),
                "no accessors for a component-less record");
        SyntheticMember ctor = require(members, SyntheticMember.Kind.CONSTRUCTOR, "Empty", 0);
        assertEquals(List.of(), ctor.paramTypes());
    }

    // ---- non-record --------------------------------------------------------------------------

    @Test
    void nonRecordGeneratesNothing() {
        var ctx = new TypeContext("Plain", List.of(), List.of(comp("x", "int")), List.of(), List.of(),
                false, List.of());
        assertTrue(provider.membersFor(ctx).isEmpty(), "a non-record synthesizes nothing");
    }
}

package jcma.synth;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.List;
import java.util.Optional;
import org.junit.jupiter.api.Test;

/**
 * The {@link LombokProvider} contract: a type's Lombok annotations → the members Lombok would
 * generate (plan §Coverage). Pure — no JavaParser, no index. Each case builds a neutral {@link
 * TypeContext} and asserts the synthesized members (kind, name, return/param types, anchor, inducing
 * annotation), the conflict-skip, and the {@code lombok}-import gate.
 */
class LombokProviderTest {

    private final LombokProvider provider = new LombokProvider();

    // ---- helpers -----------------------------------------------------------------------------

    private static FieldInfo field(String name, String type) {
        return new FieldInfo(name, type, false, false, List.of());
    }

    private static FieldInfo finalField(String name, String type) {
        return new FieldInfo(name, type, false, true, List.of());
    }

    private static TypeContext type(String name, List<String> annotations, List<FieldInfo> fields) {
        return new TypeContext(name, annotations, fields, List.of(), List.of("lombok.Data"));
    }

    private List<SyntheticMember> members(String name, List<String> annotations, List<FieldInfo> fields) {
        return provider.membersFor(type(name, annotations, fields));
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

    // ---- @Getter -----------------------------------------------------------------------------

    @Test
    void typeLevelGetterGeneratesGettersForAllFields() {
        var members = members("Person", List.of("Getter"),
                List.of(field("name", "String"), field("age", "int")));
        SyntheticMember get = require(members, SyntheticMember.Kind.METHOD, "getName", 0);
        assertEquals("String", get.returnType());
        assertEquals(List.of(), get.paramTypes());
        assertEquals("Getter", get.inducingAnnotation());
        assertEquals(Target.Anchor.FIELD, get.target().anchor(), "getter anchors on its field");
        assertEquals("name", get.target().fieldName());
        assertTrue(has(members, SyntheticMember.Kind.METHOD, "getAge", 0));
    }

    @Test
    void booleanGetterUsesIsPrefix() {
        var members = members("Flag", List.of("Getter"), List.of(field("active", "boolean")));
        SyntheticMember get = require(members, SyntheticMember.Kind.METHOD, "isActive", 0);
        assertEquals("boolean", get.returnType());
        assertFalse(has(members, SyntheticMember.Kind.METHOD, "getActive", 0), "boolean uses is-, not get-");
    }

    @Test
    void boxedBooleanUsesGetPrefix() {
        var members = members("Flag", List.of("Getter"), List.of(field("active", "Boolean")));
        assertTrue(has(members, SyntheticMember.Kind.METHOD, "getActive", 0), "boxed Boolean uses get-");
    }

    @Test
    void fieldLevelGetterGeneratesOnlyThatField() {
        var members = provider.membersFor(new TypeContext("Person", List.of(),
                List.of(new FieldInfo("name", "String", false, false, List.of("Getter")),
                        field("age", "int")),
                List.of(), List.of("lombok.Getter")));
        assertTrue(has(members, SyntheticMember.Kind.METHOD, "getName", 0));
        assertFalse(has(members, SyntheticMember.Kind.METHOD, "getAge", 0), "only the annotated field");
    }

    @Test
    void staticFieldGetsNoGetter() {
        var members = provider.membersFor(new TypeContext("C", List.of("Getter"),
                List.of(new FieldInfo("VERSION", "int", true, true, List.of())),
                List.of(), List.of("lombok.Getter")));
        assertFalse(has(members, SyntheticMember.Kind.METHOD, "getVERSION", 0), "static fields excluded");
    }

    // ---- @Setter -----------------------------------------------------------------------------

    @Test
    void setterGeneratesVoidSetterTakingTheFieldType() {
        var members = members("Person", List.of("Setter"), List.of(field("name", "String")));
        SyntheticMember set = require(members, SyntheticMember.Kind.METHOD, "setName", 1);
        assertEquals("void", set.returnType());
        assertEquals(List.of("String"), set.paramTypes());
        assertEquals(Target.Anchor.FIELD, set.target().anchor());
    }

    @Test
    void setterSkipsFinalFields() {
        var members = members("Person", List.of("Setter"),
                List.of(field("name", "String"), finalField("id", "long")));
        assertTrue(has(members, SyntheticMember.Kind.METHOD, "setName", 1));
        assertFalse(has(members, SyntheticMember.Kind.METHOD, "setId", 1), "final field gets no setter");
    }

    // ---- conflict-skip -----------------------------------------------------------------------

    @Test
    void handWrittenGetterIsNotSynthesized() {
        var ctx = new TypeContext("Person", List.of("Getter"),
                List.of(field("name", "String"), field("age", "int")),
                List.of(new MemberSig("getName", 0)),
                List.of("lombok.Getter"));
        var members = provider.membersFor(ctx);
        assertFalse(has(members, SyntheticMember.Kind.METHOD, "getName", 0), "yields to hand-written getter");
        assertTrue(has(members, SyntheticMember.Kind.METHOD, "getAge", 0), "but still generates the rest");
    }

    // ---- @Data -------------------------------------------------------------------------------

    @Test
    void dataGeneratesGettersSettersRequiredCtorAndObjectMethods() {
        var members = members("Order", List.of("Data"),
                List.of(finalField("id", "long"), field("note", "String")));
        // getters for all fields
        assertTrue(has(members, SyntheticMember.Kind.METHOD, "getId", 0));
        assertTrue(has(members, SyntheticMember.Kind.METHOD, "getNote", 0));
        // setter only for the non-final field
        assertTrue(has(members, SyntheticMember.Kind.METHOD, "setNote", 1));
        assertFalse(has(members, SyntheticMember.Kind.METHOD, "setId", 1), "final field: no setter");
        // @RequiredArgsConstructor: the final field is required
        SyntheticMember ctor = require(members, SyntheticMember.Kind.CONSTRUCTOR, "Order", 1);
        assertEquals(List.of("long"), ctor.paramTypes());
        assertEquals(Target.Anchor.TYPE, ctor.target().anchor(), "ctor anchors on the type");
        // equals/hashCode/toString/canEqual
        assertTrue(has(members, SyntheticMember.Kind.METHOD, "equals", 1));
        assertEquals("boolean", require(members, SyntheticMember.Kind.METHOD, "equals", 1).returnType());
        assertEquals(List.of("Object"), require(members, SyntheticMember.Kind.METHOD, "equals", 1).paramTypes());
        assertTrue(has(members, SyntheticMember.Kind.METHOD, "hashCode", 0));
        assertEquals("int", require(members, SyntheticMember.Kind.METHOD, "hashCode", 0).returnType());
        assertTrue(has(members, SyntheticMember.Kind.METHOD, "toString", 0));
        assertEquals("String", require(members, SyntheticMember.Kind.METHOD, "toString", 0).returnType());
        assertTrue(has(members, SyntheticMember.Kind.METHOD, "canEqual", 1));
    }

    // ---- @Value ------------------------------------------------------------------------------

    @Test
    void valueGeneratesGettersAllArgsCtorAndObjectMethodsButNoSetters() {
        var members = members("Point", List.of("Value"),
                List.of(field("x", "int"), field("y", "int")));
        assertTrue(has(members, SyntheticMember.Kind.METHOD, "getX", 0));
        assertTrue(has(members, SyntheticMember.Kind.METHOD, "getY", 0));
        assertFalse(has(members, SyntheticMember.Kind.METHOD, "setX", 1), "@Value is immutable: no setters");
        SyntheticMember ctor = require(members, SyntheticMember.Kind.CONSTRUCTOR, "Point", 2);
        assertEquals(List.of("int", "int"), ctor.paramTypes());
        assertTrue(has(members, SyntheticMember.Kind.METHOD, "equals", 1));
        assertTrue(has(members, SyntheticMember.Kind.METHOD, "toString", 0));
    }

    // ---- constructors ------------------------------------------------------------------------

    @Test
    void noArgsConstructor() {
        var members = members("C", List.of("NoArgsConstructor"), List.of(field("a", "int")));
        SyntheticMember ctor = require(members, SyntheticMember.Kind.CONSTRUCTOR, "C", 0);
        assertEquals(List.of(), ctor.paramTypes());
    }

    @Test
    void allArgsConstructorTakesEveryField() {
        var members = members("C", List.of("AllArgsConstructor"),
                List.of(field("a", "int"), field("b", "String")));
        SyntheticMember ctor = require(members, SyntheticMember.Kind.CONSTRUCTOR, "C", 2);
        assertEquals(List.of("int", "String"), ctor.paramTypes());
    }

    @Test
    void requiredArgsConstructorTakesFinalAndNonNullFields() {
        var ctx = new TypeContext("C", List.of("RequiredArgsConstructor"),
                List.of(finalField("a", "int"),
                        new FieldInfo("b", "String", false, false, List.of("NonNull")),
                        field("c", "double")),
                List.of(), List.of("lombok.RequiredArgsConstructor"));
        var members = provider.membersFor(ctx);
        SyntheticMember ctor = require(members, SyntheticMember.Kind.CONSTRUCTOR, "C", 2);
        assertEquals(List.of("int", "String"), ctor.paramTypes(), "only final + @NonNull, in order");
    }

    // ---- @Slf4j family -----------------------------------------------------------------------

    @Test
    void slf4jGeneratesStaticLogField() {
        var members = provider.membersFor(new TypeContext("Svc", List.of("Slf4j"),
                List.of(), List.of(), List.of("lombok.extern.slf4j.Slf4j")));
        SyntheticMember log = require(members, SyntheticMember.Kind.FIELD, "log", 0);
        assertEquals("org.slf4j.Logger", log.returnType());
        assertTrue(log.modifiers().contains(SyntheticMember.Mod.STATIC), "log is static");
        assertEquals(Target.Anchor.TYPE, log.target().anchor());
        assertEquals("Slf4j", log.inducingAnnotation());
    }

    @Test
    void log4j2GeneratesItsOwnLoggerType() {
        var members = provider.membersFor(new TypeContext("Svc", List.of("Log4j2"),
                List.of(), List.of(), List.of("lombok.extern.log4j.Log4j2")));
        assertEquals("org.apache.logging.log4j.Logger",
                require(members, SyntheticMember.Kind.FIELD, "log", 0).returnType());
    }

    // ---- @Builder ----------------------------------------------------------------------------

    @Test
    void builderGeneratesNestedBuilderTypeWithFluentSettersAndStaticBuilder() {
        var members = provider.membersFor(new TypeContext("Person", List.of("Builder"),
                List.of(field("name", "String"), field("age", "int")),
                List.of(), List.of("lombok.Builder")));
        // static builder() returning the nested builder type
        SyntheticMember builder = require(members, SyntheticMember.Kind.METHOD, "builder", 0);
        assertEquals("PersonBuilder", builder.returnType());
        assertTrue(builder.modifiers().contains(SyntheticMember.Mod.STATIC));
        // nested PersonBuilder type
        SyntheticMember nested = members.stream()
                .filter(m -> m.kind() == SyntheticMember.Kind.TYPE && m.name().equals("PersonBuilder"))
                .findFirst().orElseThrow(() -> new AssertionError("no PersonBuilder type in " + members));
        // fluent setter per field, returning the builder
        SyntheticMember nameSetter = require(nested.members(), SyntheticMember.Kind.METHOD, "name", 1);
        assertEquals("PersonBuilder", nameSetter.returnType());
        assertEquals(List.of("String"), nameSetter.paramTypes());
        assertTrue(has(nested.members(), SyntheticMember.Kind.METHOD, "age", 1));
        // build() returning the outer type
        SyntheticMember build = require(nested.members(), SyntheticMember.Kind.METHOD, "build", 0);
        assertEquals("Person", build.returnType());
    }

    // ---- @SuperBuilder -----------------------------------------------------------------------

    @Test
    void concreteSuperBuilderGeneratesFlatBuilderPlusImplAndConstructor() {
        var members = provider.membersFor(new TypeContext("Person", List.of("SuperBuilder"),
                List.of(field("name", "String"), field("age", "int")),
                List.of(), List.of("lombok.experimental.SuperBuilder")));
        // static builder() returning the nested builder type — every member induced by SuperBuilder
        SyntheticMember builder = require(members, SyntheticMember.Kind.METHOD, "builder", 0);
        assertEquals("PersonBuilder", builder.returnType());
        assertTrue(builder.modifiers().contains(SyntheticMember.Mod.STATIC));
        assertEquals("SuperBuilder", builder.inducingAnnotation());
        // the flat nested PersonBuilder: a fluent setter per own field + build() → outer type
        SyntheticMember nested = require(members, SyntheticMember.Kind.TYPE, "PersonBuilder", 0);
        SyntheticMember nameSetter = require(nested.members(), SyntheticMember.Kind.METHOD, "name", 1);
        assertEquals("PersonBuilder", nameSetter.returnType());
        assertEquals(List.of("String"), nameSetter.paramTypes());
        assertEquals("SuperBuilder", nameSetter.inducingAnnotation());
        assertTrue(has(nested.members(), SyntheticMember.Kind.METHOD, "age", 1));
        assertEquals("Person", require(nested.members(), SyntheticMember.Kind.METHOD, "build", 0).returnType());
        // empty PersonBuilderImpl nested type (the bare impl name only needs to resolve)
        SyntheticMember impl = require(members, SyntheticMember.Kind.TYPE, "PersonBuilderImpl", 0);
        assertTrue(impl.members().isEmpty(), "XBuilderImpl is an empty type");
        assertEquals("SuperBuilder", impl.inducingAnnotation());
        // the X(XBuilder) constructor build() invokes
        SyntheticMember ctor = require(members, SyntheticMember.Kind.CONSTRUCTOR, "Person", 1);
        assertEquals(List.of("PersonBuilder"), ctor.paramTypes());
        assertEquals("SuperBuilder", ctor.inducingAnnotation());
    }

    @Test
    void abstractSuperBuilderGeneratesNoBuilderMachinery() {
        // 8-arg canonical TypeContext: non-record (isRecord=false, no components), isAbstract=true.
        var members = provider.membersFor(new TypeContext("Base", List.of("SuperBuilder"),
                List.of(field("name", "String")), List.of(),
                List.of("lombok.experimental.SuperBuilder"), false, List.of(), true));
        assertFalse(has(members, SyntheticMember.Kind.METHOD, "builder", 0), "abstract: no static builder()");
        assertFalse(has(members, SyntheticMember.Kind.TYPE, "BaseBuilder", 0), "abstract: no nested builder");
        assertFalse(has(members, SyntheticMember.Kind.TYPE, "BaseBuilderImpl", 0), "abstract: no impl type");
        assertFalse(has(members, SyntheticMember.Kind.CONSTRUCTOR, "Base", 1), "abstract: no X(XBuilder) ctor");
    }

    // ---- the lombok-import gate --------------------------------------------------------------

    @Test
    void noLombokImportMeansNoSynthesis() {
        var ctx = new TypeContext("Person", List.of("Getter"),
                List.of(field("name", "String")),
                List.of(), List.of("java.util.List"));
        assertTrue(provider.membersFor(ctx).isEmpty(), "an unrelated @Getter is not synthesized");
    }

    @Test
    void noLombokAnnotationMeansNoSynthesis() {
        var members = members("Plain", List.of(), List.of(field("name", "String")));
        assertTrue(members.isEmpty());
    }
}

package jcma.synth;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * The only Lombok-aware code in jcma: maps a type's Lombok annotations to the members Lombok would
 * generate (plan §Coverage — the Standard set + {@code @Builder}). Everything else in the synthetic
 * platform is generic and registry-gated; swapping this out (or adding another provider beside it)
 * needs no core change.
 *
 * <p>Recognition is by annotation <b>simple name</b>, gated on the compilation unit importing {@code
 * lombok} (a cheap false-positive guard so an unrelated {@code @Getter} from another library is not
 * synthesized). Conflict-skip is faithful to Lombok: a member whose name+arity already exists in
 * source is yielded, not generated.
 *
 * <p>Deliberate v1 simplifications (plan §Coverage): {@code AccessLevel} nuances are ignored
 * (presence ⇒ generate); {@code @Accessors} prefix/chain config is ignored; {@code @Builder} is
 * type-level only; {@code @RequiredArgsConstructor}'s "required" set is {@code final} + {@code
 * @NonNull} fields (initializers are invisible to Tier-1, so a {@code final} field with an
 * initializer is over-counted).
 */
public final class LombokProvider implements SyntheticMemberProvider {

    /** Logger field type per {@code @Slf4j}-family annotation (plan §Coverage). */
    private static final Map<String, String> LOGGER_TYPES = Map.of(
            "Slf4j", "org.slf4j.Logger",
            "Log4j2", "org.apache.logging.log4j.Logger",
            "Log4j", "org.apache.log4j.Logger",
            "Log", "java.util.logging.Logger",
            "CommonsLog", "org.apache.commons.logging.Log",
            "JBossLog", "org.jboss.logging.Logger",
            "Flogger", "com.google.common.flogger.FluentLogger",
            "XSlf4j", "org.slf4j.ext.XLogger");

    @Override
    public List<SyntheticMember> membersFor(TypeContext type) {
        if (!lombokImported(type)) {
            return List.of();
        }
        // Collect in a signature-keyed map so a member induced by two annotations (e.g. a getter from
        // both @Data and a type-level @Getter) is minted once, and a hand-written member wins.
        Map<String, SyntheticMember> out = new LinkedHashMap<>();

        boolean data = type.hasAnnotation("Data");
        boolean value = type.hasAnnotation("Value");

        // --- getters ---
        boolean typeGetter = data || value || type.hasAnnotation("Getter");
        for (FieldInfo f : dataFields(type)) {
            if (typeGetter || f.annotations().contains("Getter")) {
                String inducing = f.annotations().contains("Getter") && !typeGetter ? "Getter"
                        : inducingFor(data, value, "Getter");
                addGetter(out, type, f, inducing);
            }
        }

        // --- setters (never for @Value: immutable; never on final fields) ---
        boolean typeSetter = data || type.hasAnnotation("Setter");
        for (FieldInfo f : dataFields(type)) {
            if (f.isFinal()) {
                continue;
            }
            if (typeSetter || f.annotations().contains("Setter")) {
                String inducing = f.annotations().contains("Setter") && !typeSetter ? "Setter"
                        : inducingFor(data, false, "Setter");
                addSetter(out, type, f, inducing);
            }
        }

        // --- constructors ---
        if (type.hasAnnotation("NoArgsConstructor")) {
            addConstructor(out, type, List.of(), "NoArgsConstructor");
        }
        if (type.hasAnnotation("AllArgsConstructor") || value) {
            addConstructor(out, type, fieldTypes(dataFields(type)),
                    value ? "Value" : "AllArgsConstructor");
        }
        if (type.hasAnnotation("RequiredArgsConstructor") || data) {
            List<FieldInfo> required = requiredFields(type);
            addConstructor(out, type, fieldTypes(required),
                    data ? "Data" : "RequiredArgsConstructor");
        }

        // --- equals / hashCode / canEqual ---
        if (data || value || type.hasAnnotation("EqualsAndHashCode")) {
            String inducing = inducingFor(data, value, "EqualsAndHashCode");
            addMethod(out, type, "equals", "boolean", List.of("Object"), Set.of(), inducing, Target.type());
            addMethod(out, type, "hashCode", "int", List.of(), Set.of(), inducing, Target.type());
            addMethod(out, type, "canEqual", "boolean", List.of("Object"), Set.of(), inducing, Target.type());
        }

        // --- toString ---
        if (data || value || type.hasAnnotation("ToString")) {
            addMethod(out, type, "toString", "String", List.of(), Set.of(),
                    inducingFor(data, value, "ToString"), Target.type());
        }

        // --- @Slf4j family: a static log field ---
        for (String ann : type.annotations()) {
            String loggerType = LOGGER_TYPES.get(ann);
            if (loggerType != null && !type.hasField("log")) {
                put(out, SyntheticMember.field("log", loggerType,
                        Set.of(SyntheticMember.Mod.STATIC, SyntheticMember.Mod.FINAL), ann, Target.type()));
            }
        }

        // --- @Builder: nested XBuilder type + static builder() ---
        if (type.hasAnnotation("Builder")) {
            addBuilder(out, type);
        }
        // --- @SuperBuilder: the flat own-fields builder + XBuilderImpl + X(XBuilder) ctor ---
        if (type.hasAnnotation("SuperBuilder")) {
            addSuperBuilder(out, type);
        }

        return new ArrayList<>(out.values());
    }

    // ---- member emitters (each honours conflict-skip / signature de-dup) ----------------------

    private void addGetter(Map<String, SyntheticMember> out, TypeContext type, FieldInfo f, String inducing) {
        String name = getterName(f);
        addMethod(out, type, name, f.type(), List.of(), Set.of(), inducing, Target.field(f.name()));
    }

    private void addSetter(Map<String, SyntheticMember> out, TypeContext type, FieldInfo f, String inducing) {
        String name = "set" + capitalize(f.name());
        addMethod(out, type, name, "void", List.of(f.type()), Set.of(), inducing, Target.field(f.name()));
    }

    private void addMethod(Map<String, SyntheticMember> out, TypeContext type, String name, String returnType,
            List<String> paramTypes, Set<SyntheticMember.Mod> mods, String inducing, Target target) {
        if (type.hasMember(name, paramTypes.size())) {
            return; // hand-written: yield to source
        }
        put(out, SyntheticMember.method(name, returnType, paramTypes, mods, inducing, target));
    }

    private void addConstructor(Map<String, SyntheticMember> out, TypeContext type, List<String> paramTypes,
            String inducing) {
        if (type.hasMember(type.typeName(), paramTypes.size())) {
            return;
        }
        put(out, SyntheticMember.constructor(type.typeName(), paramTypes, inducing, Target.type()));
    }

    private void addBuilder(Map<String, SyntheticMember> out, TypeContext type) {
        String builderName = type.typeName() + "Builder";
        put(out, nestedBuilder(type, builderName, "Builder"));

        // static builder() → the nested builder type
        addMethod(out, type, "builder", builderName, List.of(), Set.of(SyntheticMember.Mod.STATIC),
                "Builder", Target.type());
    }

    /**
     * The flat non-generic nested builder both {@code @Builder} and {@code @SuperBuilder} emit — a
     * fluent setter per own field ({@code field(T) → XBuilder}, anchored on the field) plus {@code
     * build() → X}. Shared so the two entry points stay byte-identical in the builder they mint;
     * {@code inducing} records the annotation that drove it so the agent sees the real lever.
     */
    private SyntheticMember nestedBuilder(TypeContext type, String builderName, String inducing) {
        List<SyntheticMember> nested = new ArrayList<>();
        for (FieldInfo f : dataFields(type)) {
            // fluent setter: field name, takes the field type, returns the builder, anchored on the field
            nested.add(SyntheticMember.method(f.name(), builderName, List.of(f.type()), Set.of(),
                    inducing, Target.field(f.name())));
        }
        nested.add(SyntheticMember.method("build", type.typeName(), List.of(), Set.of(),
                inducing, Target.type()));
        return SyntheticMember.type(builderName, inducing, Target.type(), nested);
    }

    /**
     * {@code @SuperBuilder} (Task 1: own fields only, no inheritance flattening). For a <b>concrete</b>
     * type it emits the same flat plain-{@code @Builder} shape (nested {@code XBuilder} + static {@code
     * builder()}) plus an empty {@code XBuilderImpl} nested type (so a bare {@code XBuilderImpl}
     * type-name reference resolves) and the {@code X(XBuilder)} constructor {@code build()} invokes. An
     * <b>abstract</b> type gets nothing: you call {@code .builder()} only on a concrete leaf, and the
     * flat own-fields model never reaches an abstract type's builder.
     */
    private void addSuperBuilder(Map<String, SyntheticMember> out, TypeContext type) {
        if (type.isAbstract()) {
            return;
        }
        String builderName = type.typeName() + "Builder";
        put(out, nestedBuilder(type, builderName, "SuperBuilder"));

        // static builder() → the nested builder type
        addMethod(out, type, "builder", builderName, List.of(), Set.of(SyntheticMember.Mod.STATIC),
                "SuperBuilder", Target.type());

        // empty XBuilderImpl nested type — only its bare name needs to resolve (member calls on an
        // explicitly-XBuilderImpl-typed value stay safe-degraded; the flat chain resolves on XBuilder)
        put(out, SyntheticMember.type(builderName + "Impl", "SuperBuilder", Target.type(), List.of()));

        // the X(XBuilder) constructor build() invokes (arity-1, param the builder type)
        addConstructor(out, type, List.of(builderName), "SuperBuilder");
    }

    private static void put(Map<String, SyntheticMember> out, SyntheticMember m) {
        out.putIfAbsent(key(m), m);
    }

    private static String key(SyntheticMember m) {
        return switch (m.kind()) {
            case METHOD, CONSTRUCTOR -> m.kind() + ":" + m.name() + "/" + m.arity();
            case FIELD -> "FIELD:" + m.name();
            case TYPE -> "TYPE:" + m.name();
        };
    }

    // ---- field selection ---------------------------------------------------------------------

    /** The instance fields Lombok generates members for (static fields never participate). */
    private static List<FieldInfo> dataFields(TypeContext type) {
        List<FieldInfo> out = new ArrayList<>();
        for (FieldInfo f : type.fields()) {
            if (!f.isStatic()) {
                out.add(f);
            }
        }
        return out;
    }

    /** The {@code @RequiredArgsConstructor} set: {@code final} + {@code @NonNull} instance fields, in order. */
    private static List<FieldInfo> requiredFields(TypeContext type) {
        List<FieldInfo> out = new ArrayList<>();
        for (FieldInfo f : dataFields(type)) {
            if (f.isFinal() || f.annotations().contains("NonNull")) {
                out.add(f);
            }
        }
        return out;
    }

    private static List<String> fieldTypes(List<FieldInfo> fields) {
        List<String> out = new ArrayList<>(fields.size());
        for (FieldInfo f : fields) {
            out.add(f.type());
        }
        return out;
    }

    // ---- naming ------------------------------------------------------------------------------

    /** {@code getX} for a normal field; {@code isX} for a primitive {@code boolean} (boxed {@code Boolean} → {@code getX}). */
    private static String getterName(FieldInfo f) {
        String prefix = f.type().equals("boolean") ? "is" : "get";
        return prefix + capitalize(f.name());
    }

    private static String capitalize(String name) {
        if (name.isEmpty()) {
            return name;
        }
        return Character.toUpperCase(name.charAt(0)) + name.substring(1);
    }

    /** The inducing annotation to record: {@code Data}/{@code Value} when they drive it, else the specific one. */
    private static String inducingFor(boolean data, boolean value, String specific) {
        if (data) {
            return "Data";
        }
        if (value) {
            return "Value";
        }
        return specific;
    }

    // ---- the gate ----------------------------------------------------------------------------

    /** The false-positive guard: the compilation unit must import {@code lombok} (any {@code lombok.*}). */
    private static boolean lombokImported(TypeContext type) {
        for (String imp : type.imports()) {
            if (imp.equals("lombok") || imp.startsWith("lombok.")) {
                return true;
            }
        }
        return false;
    }
}

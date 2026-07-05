package jcma.synth;

import java.util.List;
import java.util.Objects;
import java.util.Set;

/**
 * One member a code generator contributes to a type but never writes to source — the neutral unit a
 * {@link SyntheticMemberProvider} returns. Both halves of jcma consume it generically: the index
 * mints a synthetic {@code Symbol} node from it, and the engine translates it to an injected AST
 * node so the stock symbol solver resolves uses of it natively (plan §Design overview).
 *
 * <p>Types are written as <b>text</b> ({@link #returnType}, {@link #paramTypes}) — exactly as they
 * would appear in source, in the inducing type's own import context — and resolved by JavaParser, so
 * jcma never resolves them itself. A {@link Kind#TYPE} member (a builder) carries its own {@link
 * #members}; every other kind has an empty {@link #members}.
 *
 * @param kind               method / constructor / field / nested type
 * @param name               simple member name ({@code getName}, {@code log}, {@code PersonBuilder});
 *                           for a {@link Kind#CONSTRUCTOR} this is the declaring type's simple name
 * @param returnType         textual return type (a field's type for {@link Kind#FIELD}); {@code null}
 *                           for a {@link Kind#CONSTRUCTOR} and a {@link Kind#TYPE}
 * @param paramTypes         textual parameter types (empty for a field, a getter, or a type)
 * @param modifiers          the subset of {@link Mod} that applies (e.g. {@code STATIC} for {@code log})
 * @param inducingAnnotation the simple name of the annotation that generated this member ({@code Data},
 *                           {@code Builder}, {@code Slf4j}, …) — surfaced so the agent sees the real lever
 * @param target             where the declaration range points (plan §Surfacing)
 * @param members            nested members for a {@link Kind#TYPE}; empty otherwise
 */
public record SyntheticMember(
        Kind kind,
        String name,
        String returnType,
        List<String> paramTypes,
        Set<Mod> modifiers,
        String inducingAnnotation,
        Target target,
        List<SyntheticMember> members) {

    /** The declaration kinds a provider can synthesize. */
    public enum Kind { METHOD, CONSTRUCTOR, FIELD, TYPE }

    /** The modifiers a synthetic member can carry (only those jcma needs to model). */
    public enum Mod { STATIC, FINAL }

    public SyntheticMember {
        Objects.requireNonNull(kind, "synthetic member kind");
        Objects.requireNonNull(name, "synthetic member name");
        Objects.requireNonNull(inducingAnnotation, "inducing annotation");
        Objects.requireNonNull(target, "synthetic member target");
        paramTypes = List.copyOf(paramTypes);
        modifiers = Set.copyOf(modifiers);
        members = List.copyOf(members);
    }

    /** Parameter count — the arity used for conflict-skip and moniker keys. */
    public int arity() {
        return paramTypes.size();
    }

    /** A method member (return type, param types, anchor). */
    public static SyntheticMember method(String name, String returnType, List<String> paramTypes,
            Set<Mod> modifiers, String inducingAnnotation, Target target) {
        return new SyntheticMember(Kind.METHOD, name, returnType, paramTypes, modifiers,
                inducingAnnotation, target, List.of());
    }

    /** A constructor member ({@code name} = the type's simple name; param types in declaration order). */
    public static SyntheticMember constructor(String name, List<String> paramTypes,
            String inducingAnnotation, Target target) {
        return new SyntheticMember(Kind.CONSTRUCTOR, name, null, paramTypes, Set.of(),
                inducingAnnotation, target, List.of());
    }

    /** A field member (its textual type as {@code returnType}). */
    public static SyntheticMember field(String name, String type, Set<Mod> modifiers,
            String inducingAnnotation, Target target) {
        return new SyntheticMember(Kind.FIELD, name, type, List.of(), modifiers,
                inducingAnnotation, target, List.of());
    }

    /** A nested type member (a builder) carrying its own members. */
    public static SyntheticMember type(String name, String inducingAnnotation, Target target,
            List<SyntheticMember> members) {
        return new SyntheticMember(Kind.TYPE, name, null, List.of(), Set.of(),
                inducingAnnotation, target, members);
    }
}

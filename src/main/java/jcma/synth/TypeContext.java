package jcma.synth;

import java.util.List;
import java.util.Objects;

/**
 * The neutral view of a type a {@link SyntheticMemberProvider} reasons over — the whole contract
 * between core and the providers. AST-free and generator-agnostic (it never names Lombok): just the
 * structural facts a generator needs to decide what to contribute. Built identically by the index
 * half (from an {@code Outline}) and the resolve half (from a parsed type's AST), which is what keeps
 * the two synthesis paths in lock-step (the moniker-consistency invariant).
 *
 * @param typeName        the type's simple name (a constructor / nested-builder name derives from it)
 * @param annotations     simple names of annotations on the type
 * @param fields          its declared fields, in source order
 * @param existingMembers signatures of its hand-written methods and constructors (for conflict-skip)
 * @param imports         the compilation unit's imports (e.g. {@code lombok.Data}, {@code lombok.*}) —
 *                        a provider's own gate (Lombok requires a {@code lombok} import) reads this
 * @param isRecord        whether the type is a record — a structural fact (never named "record"
 *                        beyond this flag), the only gate a record-aware provider reads
 * @param components      a record's components in declared order (name + textual type), reusing
 *                        {@link FieldInfo}; empty for a non-record. Distinct from {@link #fields}
 *                        because a record's components are not {@code FieldDeclaration}s
 */
public record TypeContext(
        String typeName,
        List<String> annotations,
        List<FieldInfo> fields,
        List<MemberSig> existingMembers,
        List<String> imports,
        boolean isRecord,
        List<FieldInfo> components) {

    public TypeContext {
        Objects.requireNonNull(typeName, "type name");
        annotations = List.copyOf(annotations);
        fields = List.copyOf(fields);
        existingMembers = List.copyOf(existingMembers);
        imports = List.copyOf(imports);
        components = List.copyOf(components);
    }

    /**
     * A non-record context (the common case) — defaults {@code isRecord=false} and no components, so
     * existing generator call sites are unaffected by the record-awareness widening.
     */
    public TypeContext(String typeName, List<String> annotations, List<FieldInfo> fields,
            List<MemberSig> existingMembers, List<String> imports) {
        this(typeName, annotations, fields, existingMembers, imports, false, List.of());
    }

    /** Whether the type carries an annotation with this simple name. */
    public boolean hasAnnotation(String simpleName) {
        return annotations.contains(simpleName);
    }

    /** Whether a hand-written method/constructor with this name and arity already exists. */
    public boolean hasMember(String name, int arity) {
        return existingMembers.contains(new MemberSig(name, arity));
    }

    /** Whether a field with this name is already declared. */
    public boolean hasField(String name) {
        for (FieldInfo f : fields) {
            if (f.name().equals(name)) {
                return true;
            }
        }
        return false;
    }
}

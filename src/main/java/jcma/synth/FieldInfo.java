package jcma.synth;

import java.util.List;
import java.util.Objects;

/**
 * A field as seen by a {@link SyntheticMemberProvider} — a neutral structural fact, AST-free. The
 * provider reads the {@link #type} (textual, as written in source) to shape a getter/setter return
 * or parameter, and the {@link #isStatic}/{@link #isFinal} flags and {@link #annotations} to decide
 * which fields participate (e.g. {@code @Setter} skips a final field; {@code @RequiredArgsConstructor}
 * takes final / {@code @NonNull} fields).
 *
 * @param name        the field's simple name
 * @param type        its textual type, as written in source (generics erased upstream is fine)
 * @param isStatic    whether it is {@code static} (static fields don't participate in Lombok members)
 * @param isFinal     whether it is {@code final}
 * @param annotations simple names of annotations on the field (for field-level {@code @Getter}, {@code @NonNull}, …)
 */
public record FieldInfo(
        String name,
        String type,
        boolean isStatic,
        boolean isFinal,
        List<String> annotations) {

    public FieldInfo {
        Objects.requireNonNull(name, "field name");
        Objects.requireNonNull(type, "field type");
        annotations = List.copyOf(annotations);
    }
}

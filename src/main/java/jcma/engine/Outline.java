package jcma.engine;

import java.util.List;
import java.util.Objects;

/**
 * One declaration in a file's structural outline — the neutral, AST-free shape the Tier-1
 * {@link StructuralParser} hands across the engine seam (PRD §4: the JavaParser {@code
 * CompilationUnit} must not leak out of this package). A {@code jcma.index} consumer maps an
 * {@code Outline} tree to its own symbol model (monikers, kinds, containment edges).
 *
 * <p>Containment is the {@link #children} tree (a type's methods/fields/nested types). {@link
 * #paramTypes} is the textual parameter-type list for a {@link Kind#METHOD}/{@link Kind#CONSTRUCTOR}
 * (as written in source — Tier-1 does not resolve to FQNs), empty otherwise. {@link #signature} is a
 * human-readable signature or {@code null} when the kind has none; for a {@link Kind#FIELD} it
 * carries the field's <em>textual type</em> (there is no other signature to lose), which the
 * synthetic-member platform reads.
 *
 * <p>{@link #annotations} and {@link #modifiers} are the simple annotation names and modifier
 * keywords on this declaration (a type's or a field's) — generic structural facts the synthetic
 * platform builds on ({@code jcma.synth}), the same way IntelliJ's PSI exposes them. Both empty when
 * the declaration has none.
 */
public record Outline(
        Kind kind,
        String name,
        String signature,
        List<String> paramTypes,
        List<String> annotations,
        List<String> modifiers,
        int startLine,
        int startCol,
        int endLine,
        int endCol,
        List<Outline> children) {

    /** The declaration kinds Tier-1 extracts (a parse-only subset; mapped to {@code SymbolKind}). */
    public enum Kind {
        CLASS, INTERFACE, ENUM, RECORD, ANNOTATION, METHOD, CONSTRUCTOR, FIELD, ENUM_CONSTANT
    }

    public Outline {
        Objects.requireNonNull(kind, "outline kind");
        Objects.requireNonNull(name, "outline name");
        paramTypes = List.copyOf(paramTypes);
        annotations = List.copyOf(annotations);
        modifiers = List.copyOf(modifiers);
        children = List.copyOf(children);
    }
}

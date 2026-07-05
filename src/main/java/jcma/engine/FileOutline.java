package jcma.engine;

import java.util.List;
import java.util.Objects;

/**
 * A whole compilation unit's structural outline (the {@link StructuralParser} result): the package
 * name (empty for the default package), the compilation unit's {@link #imports} (as written, e.g.
 * {@code lombok.Data}, {@code lombok.*}), plus the top-level type declarations, each carrying its
 * members as {@link Outline#children()}. AST-free, so it crosses the engine seam (PRD §4). Imports
 * feed the synthetic-member platform's provider gates ({@code jcma.synth}).
 */
public record FileOutline(String packageName, List<String> imports, List<Outline> types) {

    public FileOutline {
        Objects.requireNonNull(packageName, "packageName (use \"\" for default package)");
        imports = List.copyOf(imports);
        types = List.copyOf(types);
    }
}

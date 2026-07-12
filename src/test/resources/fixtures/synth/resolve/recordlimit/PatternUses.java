package recordlimit;

/**
 * Java 21 switch pattern-binding variables — a record-deconstruction pattern binding ({@code r}) and a
 * type-pattern binding ({@code sq}). JavaParser 3.28.2's symbol solver does not resolve these bindings,
 * so typing a constructor argument that references one throws {@code UnsolvedSymbolException} (mirrors
 * the real {@code new UuidFieldValue((UUID) value, uuidType)} / {@code new CrmEntity.Account(account)}
 * fires). The wrapper records are nested in a plain class (which JavaParser resolves fine), so the throw
 * is isolated to the pattern binding. Pinned by {@link jcma.engine.JavaParserRecordLimitationCanaryTest}.
 */
public class PatternUses {
    sealed interface Shape permits Circle, Square {}

    record Circle(double r) implements Shape {}

    record Square(double s) implements Shape {}

    record FromDeconstruction(double v) {}

    record FromTypePattern(Square sq) {}

    Object handle(Shape shape) {
        return switch (shape) {
            case Circle(double r) -> new FromDeconstruction(r);   // record-deconstruction binding `r`
            case Square sq -> new FromTypePattern(sq);            // type-pattern binding `sq`
        };
    }
}

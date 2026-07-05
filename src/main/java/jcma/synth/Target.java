package jcma.synth;

/**
 * Where a {@link SyntheticMember}'s declaration range points — the compromise that lets go-to-def on
 * a generated member land somewhere real in source (the same one IntelliJ's Lombok plugin makes).
 *
 * <p>A member induced <em>by a field</em> ({@code getX}/{@code setX}, a builder's fluent setter)
 * anchors on that {@link Anchor#FIELD field}; a class-level member ({@code equals}/{@code toString},
 * the {@code log} field, {@code builder()}, the nested builder type) anchors on the {@link
 * Anchor#TYPE type} (its annotation site). The index half maps the anchor to a real source range; a
 * tool response always labels the node synthetic so the agent is not misled (see plan §Surfacing).
 */
public record Target(Anchor anchor, String fieldName) {

    /** What a synthetic member's range points at. */
    public enum Anchor {
        /** The inducing field's declaration. {@link Target#fieldName()} names it. */
        FIELD,
        /** The inducing type's declaration (its annotation site). {@link Target#fieldName()} is {@code null}. */
        TYPE
    }

    public Target {
        if (anchor == null) {
            throw new IllegalArgumentException("target anchor must not be null");
        }
        if (anchor == Anchor.FIELD && fieldName == null) {
            throw new IllegalArgumentException("a FIELD-anchored target must name its field");
        }
    }

    /** A class-level anchor (the type's declaration / annotation site). */
    public static Target type() {
        return new Target(Anchor.TYPE, null);
    }

    /** A field-level anchor — the range points at the inducing field {@code fieldName}. */
    public static Target field(String fieldName) {
        return new Target(Anchor.FIELD, fieldName);
    }
}

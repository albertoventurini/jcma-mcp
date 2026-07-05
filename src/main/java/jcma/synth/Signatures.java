package jcma.synth;

import java.util.ArrayList;
import java.util.List;

/**
 * Neutral textual-type helpers shared across the synthetic-member platform. The generics eraser is
 * the single definition both halves of jcma use to shape a member's moniker key (index side and
 * resolve side), so an erased param type is identical wherever it is computed — the moniker-
 * consistency invariant depends on it.
 */
public final class Signatures {

    private Signatures() {}

    /** Each type with balanced {@code <…>} type arguments dropped (nesting-aware). */
    public static List<String> eraseGenerics(List<String> types) {
        List<String> out = new ArrayList<>(types.size());
        for (String t : types) {
            out.add(eraseGenerics(t));
        }
        return out;
    }

    /** Drop balanced {@code <…>} (type arguments) from a written type string, honouring nesting. */
    public static String eraseGenerics(String type) {
        StringBuilder sb = new StringBuilder(type.length());
        int depth = 0;
        for (int i = 0; i < type.length(); i++) {
            char c = type.charAt(i);
            if (c == '<') {
                depth++;
            } else if (c == '>') {
                if (depth > 0) {
                    depth--;
                }
            } else if (depth == 0) {
                sb.append(c);
            }
        }
        return sb.toString();
    }
}

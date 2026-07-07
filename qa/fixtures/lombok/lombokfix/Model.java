package lombokfix;

import lombok.Builder;
import lombok.Data;

/**
 * A committed Lombok fixture for the QA oracle's synthetic-member partition (Task 3). {@code @Data}
 * generates getters/setters (and equals/hashCode/toString); {@code @Builder} generates a nested
 * {@code ModelBuilder} with fluent setters plus a static {@code builder()}. None of these members
 * exist in this source — the oracle only sees them when it runs Lombok as an annotation processor,
 * and it must label their uses {@code MEMBERREF_SYNTHETIC}, distinct from real-member uses.
 */
@Data
@Builder
public class Model {
    private int value;
    private String name;
}

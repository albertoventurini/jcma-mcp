package recordlimit;

import java.util.List;

/**
 * Cross-file instantiations of records nested through an interface / a record, written with the
 * <b>qualified</b> nested names ({@code new Action.CreateCase.Indicator(...)}) the real code uses — this
 * forces JavaParser to walk {@code Action} (interface) → {@code CreateCase} (record) → {@code Indicator},
 * hitting the missing {@code RecordDeclaration} branch in {@code JavaParserTypeAdapter.solveType}. (An
 * <em>imported</em> simple name would bypass that walk and resolve fine.) The inner {@code Indicator}
 * instantiation is unresolvable, which also sinks the enclosing {@code CreateCase} ctor (its argument
 * cannot be typed). The record-ctor fallback rescues both. See
 * {@link jcma.engine.JavaParserRecordLimitationCanaryTest}.
 */
public class LimitUses {
    Object useNested() {
        return new Action.CreateCase(
                1,
                List.of(new Action.CreateCase.Indicator("x")));
    }
}

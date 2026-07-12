package recordlimit;

import java.util.List;

/**
 * A record nested in an interface, itself containing a further-nested record — mirrors the real
 * {@code Action.CreateCase.Indicator} shape (tiko-trust-rule-engine) that JavaParser 3.28.2 cannot
 * resolve natively: solving a type reached <em>through</em> a record encloser hits the missing
 * {@code RecordDeclaration} branch in {@code JavaParserTypeAdapter.solveType} (javaparser/javaparser#4303
 * family). Pinned by {@link jcma.engine.JavaParserRecordLimitationCanaryTest}.
 */
public interface Action {
    record CreateCase(int priority, List<Indicator> indicators) implements Action {
        record Indicator(String code) {}
    }
}

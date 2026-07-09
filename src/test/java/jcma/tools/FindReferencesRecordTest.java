package jcma.tools;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import jcma.mcp.json.JsonReader;
import jcma.mcp.json.JsonValue;
import jcma.obs.Metrics;
import jcma.query.QueryService;
import jcma.response.BudgetPolicy;
import jcma.response.ToolResult;

import java.nio.file.Path;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/**
 * Task 2 (red-first) — {@code find_java_references} on a Java record's implicit accessor returns the
 * cross-file call sites, with the sacred "Total refs / called from" header. The record's implicit
 * {@code x()} is a synthetic index node (via {@link jcma.synth.RecordProvider}); the resolve fallback
 * binds {@code Uses.usePoint()}'s cross-file {@code p.x()} to it — the tool-surface twin of {@code
 * RecordResolveTest}.
 */
class FindReferencesRecordTest {

    private static final Path RESOLVE = Path.of("src/test/resources/fixtures/synth/resolve");

    private static FindReferencesTool tool(QueryService svc) {
        return new FindReferencesTool(() -> svc, BudgetPolicy.defaultPolicy(Metrics.noop()));
    }

    private static JsonValue args(String obj) {
        return JsonReader.parse(obj);
    }

    @Test
    void recordAccessorReferencesAreListedWithCounts(@TempDir Path indexDir) throws Exception {
        try (QueryService svc = ToolTestSupport.queryService(RESOLVE, indexDir)) {
            ToolResult r = tool(svc).call(args("{\"symbol\":\"Point.x\"}"));
            assertFalse(r.isError(), () -> r.render());
            String out = r.render();
            assertTrue(out.contains("Total refs: 1"), "the sacred count header: " + out);
            assertTrue(out.contains("called from"), "one group per enclosing method: " + out);
            assertTrue(out.contains("Uses.java"), "the cross-file record accessor call site: " + out);
        }
    }
}

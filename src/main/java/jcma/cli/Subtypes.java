package jcma.cli;

import jcma.index.EdgeType;
import jcma.index.MonikerEdge;
import jcma.index.Symbol;
import jcma.obs.Metrics;
import jcma.query.QueryService;
import jcma.query.QueryTimeoutException;
import jcma.workspace.FreshnessSource;
import jcma.workspace.IndexLayout;
import jcma.workspace.Workspace;

import java.io.IOException;
import java.io.PrintStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Set;
import java.util.TreeSet;

/**
 * {@code jcma subtypes [--deadline <ms>]} — the QA subtype-extraction surface. Reads repo type names
 * (one per line) from stdin and, for each, drives the real index-backed reverse-edge walk
 * ({@link QueryService#subtypes} → {@code Hierarchy} in-edges, the {@code find_subtypes} primitive) to
 * print its <b>direct</b> subtypes as {@code SUBTYPE<TAB><superFqn><TAB><subFqn>} TSV rows. Only
 * {@code EXTENDS}/{@code IMPLEMENTS} in-edges belong to this axis; method-overrider ({@code OVERRIDES})
 * in-edges are the override axis's concern and are filtered out. The QA harness feeds the repo's
 * declared type FQNs on stdin and diffs these rows against the oracle's inverted {@code SUPERTYPE} set —
 * validating the actual tool (the reverse walk), not a re-inversion of {@code resolve-file} output.
 */
final class Subtypes {

    private Subtypes() {}

    static int run(Path cwd, String[] args, PrintStream out, PrintStream err) {
        Deadline.Parsed parsed = Deadline.parse(args);
        if (parsed.error() != null) {
            err.println("jcma: " + parsed.error());
            return 2;
        }
        String[] a = parsed.positional();
        if (a.length != 1) {
            err.println("jcma: usage: jcma subtypes [--deadline <ms>]   "
                    + "(reads type names, one per line, from stdin)");
            return 2;
        }
        Path repo = Workspace.projectRoot(cwd);
        Duration deadline = parsed.deadline();
        Path indexDir = IndexLayout.defaultIndexDir(repo);
        if (!Files.isDirectory(indexDir)) {
            err.println("jcma: no index for " + repo + " — run `jcma index` first");
            return 1;
        }
        List<String> names = readStdinNames();
        Workspace workspace = Workspace.discover(repo, indexDir);
        err.println("jcma: loading " + workspace.classpathJars().size() + " dependency jars…");
        try (QuerySessions.Held held = QuerySessions.open(
                indexDir, workspace, FreshnessSource.none(), Metrics.noop(), err)) {
            emit(held.service(), names, deadline, out);
            return 0;
        } catch (QueryTimeoutException te) {
            err.println("jcma: " + te.getMessage());
            return 1;
        } catch (Exception e) {
            err.println("jcma: subtypes failed: " + e.getMessage());
            return 1;
        }
    }

    /**
     * For each type name, resolve its declaration(s) and print one {@code SUBTYPE<TAB>superFqn<TAB>subFqn}
     * row per direct {@code EXTENDS}/{@code IMPLEMENTS} in-edge (the reverse-edge walk). {@code OVERRIDES}
     * in-edges (method overriders) are filtered out — the override axis's concern. A name that resolves to
     * no declaration contributes nothing (a safe-degraded miss). Rows are deduped and sorted for a
     * deterministic TSV, keyed on the super's and sub's display FQNs ({@link QueryService#signatureOf}).
     */
    static void emit(QueryService svc, List<String> names, Duration deadline, PrintStream out)
            throws QueryTimeoutException, IOException {
        Set<String> rows = new TreeSet<>();
        for (String name : names) {
            // resolveTargets (not declarations) so a fully-qualified name from the harness resolves:
            // its last segment is the simple-name lookup, the whole name suffix-anchors the moniker.
            for (Symbol target : svc.resolveTargets(name, deadline)) {
                String superFqn = svc.signatureOf(target.moniker());
                for (MonikerEdge e : svc.subtypes(target, deadline)) {
                    // Only the type-hierarchy in-edges belong to this axis; OVERRIDES in-edges
                    // (method overriders) are the override axis's concern.
                    if (e.type() == EdgeType.EXTENDS || e.type() == EdgeType.IMPLEMENTS) {
                        rows.add("SUBTYPE\t" + superFqn + "\t" + svc.signatureOf(e.src()));
                    }
                }
            }
        }
        rows.forEach(out::println);
    }

    /** Read stdin as newline-delimited type names (trimmed; blank lines dropped). */
    private static List<String> readStdinNames() {
        try {
            String text = new String(System.in.readAllBytes(), StandardCharsets.UTF_8);
            List<String> out = new ArrayList<>();
            for (String line : text.split("\n")) {
                String t = line.strip();
                if (!t.isEmpty()) {
                    out.add(t);
                }
            }
            return out;
        } catch (Exception e) {
            return List.of();
        }
    }
}

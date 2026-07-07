package jcma.cli;

import jcma.engine.JavaParserEngine;
import jcma.engine.MemberDependency;
import jcma.engine.MethodOverride;
import jcma.engine.ParsedUnit;
import jcma.engine.TypeDependency;
import jcma.workspace.IndexLayout;
import jcma.workspace.Workspace;

import java.io.PrintStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Comparator;
import java.util.List;

/**
 * {@code jcma resolve-file <file>... | -} — the QA dependency-extraction surface. Resolves each source
 * file's whole-file dependencies through {@link JavaParserEngine#resolveFileDependencies} (type axis)
 * and {@link JavaParserEngine#resolveFileMemberDependencies} (member/field axis): for every declared
 * type, its direct supertypes, every resolved type/annotation mention, and every resolved
 * call/ctor/method-ref/field use in its body, each attributed to its immediately enclosing type. Prints
 * one line-oriented TSV row per dependency, the exact shape the QA javac oracle emits, so the two are
 * diffable directly.
 *
 * <p><b>Batch by default.</b> Given many files (or {@code -} to read NUL-delimited paths from stdin),
 * it builds the workspace + engine <em>once</em> and reuses that one warm engine across every file —
 * the same sequential reuse the MCP server does, so results are identical to resolving each file in its
 * own process, but the {@code CombinedTypeSolver}'s jar indexes and the source solvers' parsed-AST
 * caches persist across files instead of being rebuilt cold per file. That mirrors the oracle, which
 * compiles all sources in a single javac task, and is what makes a whole-repo QA sweep tractable.
 * Per-file elapsed is emitted to stderr as {@code resolve-file-ms<TAB>ms<TAB>path} so the harness can
 * still report per-file timing; a per-file failure is logged to stderr and skipped (never aborts the
 * batch).
 *
 * <p>No persisted index is needed for resolution (the engine resolves from source + classpath, like
 * {@code jcma resolve}); the classpath + source roots are read from the per-repo
 * {@link IndexLayout index cache}, so a harness sweeping a repo never re-spawns the build tool.
 */
final class ResolveFile {

    private ResolveFile() {}

    static int run(String[] args, PrintStream out, PrintStream err) {
        List<Path> files = filesFrom(args, err);
        if (files == null) {
            return 2; // usage error already reported
        }
        if (files.isEmpty()) {
            err.println("jcma: resolve-file: no input files");
            return 2;
        }
        try {
            // One engine for the whole batch: discover the workspace from the first file (all files
            // share the repo's persisted classpath + source roots), then reuse it across every file so
            // the solver caches warm once instead of per file.
            Path first = files.get(0);
            Path repo = Workspace.projectRoot(first);
            Workspace workspace = Workspace.discover(first, IndexLayout.defaultIndexDir(repo));
            JavaParserEngine engine = new JavaParserEngine(workspace);
            long budgetNanos = perFileBudgetNanos();

            int failed = 0;
            for (Path file : files) {
                long t0 = System.nanoTime();
                long deadline = budgetNanos == Long.MAX_VALUE ? Long.MAX_VALUE : t0 + budgetNanos;
                try {
                    resolveOne(engine, file, out, deadline);
                } catch (Exception e) {
                    // A single bad file must not abort the sweep — log and continue (the harness's
                    // former per-process `|| true` isolation, now internal to the batch).
                    err.println("jcma: resolve-file failed: " + file + ": " + e.getMessage());
                    failed++;
                    continue;
                }
                long ms = (System.nanoTime() - t0) / 1_000_000;
                err.println("resolve-file-ms\t" + ms + "\t" + file);
                if (deadline != Long.MAX_VALUE && System.nanoTime() >= deadline) {
                    // The cooperative budget truncated this file — its tail is a safe-degraded recall
                    // miss. Surface it (not a `resolve-file-ms` line) so the harness can flag it.
                    err.println("jcma: resolve-file budget-truncated (partial result): " + file);
                }
            }
            // Non-zero only if nothing resolved at all (a real setup failure), not on isolated misses.
            return failed == files.size() ? 1 : 0;
        } catch (Exception e) {
            err.println("jcma: resolve-file failed: " + e.getMessage());
            return 1;
        }
    }

    /**
     * Resolve one file with the shared engine and print its type + member/field TSV rows to {@code out},
     * both passes bounded by {@code deadlineNanos} ({@link System#nanoTime} basis; {@link Long#MAX_VALUE}
     * = unbounded) so a pathological file safe-degrades to a partial result instead of stalling the batch.
     */
    private static void resolveOne(JavaParserEngine engine, Path file, PrintStream out, long deadlineNanos)
            throws Exception {
        ParsedUnit unit = engine.parse(file);

        List<TypeDependency> deps = new ArrayList<>(engine.resolveFileDependencies(unit, deadlineNanos));
        deps.sort(Comparator.comparing(TypeDependency::relation)
                .thenComparing(TypeDependency::ownerFqn)
                .thenComparing(TypeDependency::target));
        for (TypeDependency d : deps) {
            // Confirmed supertype/typeref rows use the relation label; a safe-degraded miss is
            // tagged UNRESOLVED (target = the use-site's simple name) for spot-checking — the
            // comparator ignores UNRESOLVED rows when scoring.
            String relation = d.resolved() ? d.relation() : "UNRESOLVED";
            out.println(relation + "\t" + d.ownerFqn() + "\t" + d.target());
        }

        // The member axis (MEMBERREF calls/ctors/method-refs + FIELDREF field/enum-constant uses),
        // printed the same way (RELATION-keyed TSV, UNRESOLVED on a safe-degraded miss). Additive to
        // the type rows above; the oracle emits the same descriptor shape, so the two diff directly.
        List<MemberDependency> members = new ArrayList<>(engine.resolveFileMemberDependencies(unit, deadlineNanos));
        members.sort(Comparator.comparing(MemberDependency::relation)
                .thenComparing(MemberDependency::ownerFqn)
                .thenComparing(MemberDependency::descriptor));
        for (MemberDependency m : members) {
            String relation = m.resolved() ? m.relation() : "UNRESOLVED";
            out.println(relation + "\t" + m.ownerFqn() + "\t" + m.descriptor());
        }

        // The override axis (OVERRIDE subDesc→superDesc: an overriding method → each direct ancestor
        // method it overrides/implements), printed the same way (RELATION-keyed TSV, UNRESOLVED on a
        // safe-degraded miss). A separate extractor from the type/member axes above; the oracle's
        // Elements.overrides scan emits the same descriptor pair, so the two diff directly.
        List<MethodOverride> overrides = new ArrayList<>(engine.resolveFileOverrides(unit, deadlineNanos));
        overrides.sort(Comparator.comparing(MethodOverride::subDescriptor)
                .thenComparing(MethodOverride::superDescriptor));
        for (MethodOverride o : overrides) {
            String relation = o.resolved() ? MethodOverride.OVERRIDE : "UNRESOLVED";
            out.println(relation + "\t" + o.subDescriptor() + "\t" + o.superDescriptor());
        }
    }

    /**
     * The per-file resolution budget in nanos, from {@code JCMA_RESOLVE_FILE_BUDGET_MS} (default 30_000
     * ms; {@code 0} or negative = unbounded → {@link Long#MAX_VALUE}). Normal files resolve in well under
     * a second, so the budget only bites a pathological file whose symbol-solver cost accumulates
     * superlinearly, bounding it instead of stalling the whole batch. A single-file invocation keeps the
     * default too — harmless, since it never triggers on a normal file.
     */
    private static long perFileBudgetNanos() {
        long ms = 30_000L;
        String env = System.getenv("JCMA_RESOLVE_FILE_BUDGET_MS");
        if (env != null && !env.isBlank()) {
            try {
                ms = Long.parseLong(env.trim());
            } catch (NumberFormatException ignored) {
                // keep the default on a malformed value
            }
        }
        return ms <= 0 ? Long.MAX_VALUE : ms * 1_000_000L;
    }

    /**
     * The input files: the positional path args, or — when the sole arg is {@code -} — the
     * NUL-delimited paths read from stdin (so a {@code find -print0 | sort -z} sweep pipes straight in,
     * with no arg-length limit and newline-safe). Returns {@code null} after reporting a usage error.
     */
    private static List<Path> filesFrom(String[] args, PrintStream err) {
        if (args.length == 2 && args[1].equals("-")) {
            return readStdinPaths();
        }
        if (args.length >= 2) {
            return Arrays.stream(args).skip(1)
                    .map(a -> Path.of(a).toAbsolutePath().normalize())
                    .toList();
        }
        err.println("jcma: usage: jcma resolve-file <file>... | -   (- reads NUL-delimited paths from stdin)");
        return null;
    }

    /** Read all of stdin and split on NUL into normalized absolute paths (dropping empty trailers). */
    private static List<Path> readStdinPaths() {
        try {
            byte[] all = System.in.readAllBytes();
            String text = new String(all, StandardCharsets.UTF_8);
            List<Path> out = new ArrayList<>();
            for (String p : text.split("\0")) {
                if (!p.isBlank()) {
                    out.add(Path.of(p.strip()).toAbsolutePath().normalize());
                }
            }
            return out;
        } catch (Exception e) {
            return List.of();
        }
    }
}

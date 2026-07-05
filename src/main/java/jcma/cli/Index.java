package jcma.cli;

import jcma.index.CompactionPolicy;
import jcma.index.Indexer;
import jcma.index.LsmStore;
import jcma.index.SourceRoot;
import jcma.index.SourceSet;
import jcma.obs.Metrics;
import jcma.obs.Timer;
import jcma.workspace.IndexLayout;
import jcma.workspace.IndexLock;
import jcma.workspace.IndexLockedException;
import jcma.workspace.Reconciler;
import jcma.workspace.Workspace;

import java.io.PrintStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;

/**
 * {@code jcma index [<indexDir>]} (task-06 P4) — cold full index of the repo inferred from the
 * working directory: discover source roots, parse-only extract across virtual threads, persist
 * through the LSM store, compact, and report throughput. {@code indexDir} defaults to a per-repo dir
 * under the user cache ({@link IndexLayout#defaultIndexDir}). The same {@code Main.run} dispatch runs
 * under native-image.
 */
final class Index {

    private Index() {}

    /** Write each root's absolute directory to {@code cache}, one per line (best-effort). */
    private static void writeSourceRootsCache(Path cache, List<SourceRoot> roots) {
        try {
            Path parent = cache.getParent();
            if (parent != null) {
                Files.createDirectories(parent);
            }
            StringBuilder sb = new StringBuilder();
            for (SourceRoot root : roots) {
                sb.append(root.dir().toAbsolutePath().normalize()).append('\n');
            }
            Files.writeString(cache, sb.toString());
        } catch (java.io.IOException ignore) {
            // best-effort: the index still built; a consumer just falls back to its own root discovery
        }
    }

    static int run(Path cwd, String[] args, PrintStream out, PrintStream err) {
        if (args.length > 2) {
            err.println("jcma: usage: jcma index [indexDir]");
            return 2;
        }
        Path repo = Workspace.projectRoot(cwd);
        Path indexDir = args.length == 2 ? Path.of(args[1]) : IndexLayout.defaultIndexDir(repo);

        // Tagged source roots (main + test) from the workspace; fall back to the repo itself as MAIN.
        List<SourceRoot> roots = new ArrayList<>();
        for (SourceRoot root : Workspace.discoverSourceSets(repo)) {
            if (Files.isDirectory(root.dir())) {
                roots.add(root);
            }
        }
        if (roots.isEmpty()) {
            roots.add(new SourceRoot(repo, SourceSet.MAIN));
        }

        // Single-writer: indexing mutates the store; fail fast if a live serve/another writer owns it.
        try (IndexLock ignored = IndexLock.acquire(indexDir)) {
            Metrics metrics = Metrics.create();
            // Resolve the build-tool facts here (the slow mvn/gradle subprocess) and persist them to the
            // index dir, so later repl/serve/query sessions read files instead of re-spawning it: the
            // dependency classpath, and the source Java level the engine parses at (yield/records/
            // patterns). A re-index re-resolves and overwrites, tying both to the index lifecycle.
            long cpStart = System.nanoTime();
            Workspace.BuildFacts facts = Workspace.persistBuildFacts(repo, indexDir);
            metrics.timer("index.classpath_resolve").record(System.nanoTime() - cpStart);
            out.printf("classpath: resolved %d jar(s) → %s%n",
                    facts.classpath().size(), IndexLayout.classpathCache(indexDir));
            out.printf("java level: %s → %s%n",
                    facts.javaLevel().isPresent() ? Integer.toString(facts.javaLevel().getAsInt())
                            : "(none declared; engine uses runtime JDK)",
                    IndexLayout.languageLevelCache(indexDir));
            // Persist the exact roots we index (MAIN+TEST) so external consumers — the QA harness's
            // javac oracle + per-file resolve loop — drive the identical file set on Gradle/multi-module
            // layouts, instead of re-deriving root discovery. Best-effort, like the classpath cache.
            writeSourceRootsCache(IndexLayout.sourceRootsCache(indexDir), roots);
            out.printf("source roots: %d → %s%n", roots.size(), IndexLayout.sourceRootsCache(indexDir));
            Reconciler.ReindexStats stats;
            try (LsmStore store = LsmStore.open(indexDir, CompactionPolicy.manual(), metrics)) {
                stats = new Reconciler(new Indexer(metrics), metrics).reindex(repo, roots, store, indexDir);
            }
            out.printf("%d reparsed (%d new, %d changed, %d deleted, %d unchanged), "
                            + "%d symbols, %,d LOC in %.2fs → %s%n",
                    stats.reparsed(), stats.added(), stats.changed(), stats.deleted(), stats.unchanged(),
                    stats.symbols(), stats.loc(), stats.seconds(), indexDir);
            Timer.Snapshot compaction = metrics.timerValues()
                    .getOrDefault("compaction", new Timer.Snapshot(0, 0, 0));
            out.printf("compaction: %.1f ms%n", compaction.totalNanos() / 1e6);
            return 0;
        } catch (IndexLockedException e) {
            err.println("jcma: " + e.getMessage());
            return 1;
        } catch (Exception e) {
            err.println("jcma: index failed: " + e.getMessage());
            return 1;
        }
    }
}

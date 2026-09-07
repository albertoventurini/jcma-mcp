// jcma build — M1 core engine + index.
//
// Locked M1 decisions encoded here:
//  • Java 25 (records, virtual threads, FFM, structured concurrency) — PRD §9.
//  • GraalVM native-image from task 1 onward: every task keeps `nativeCompile` green and runs a
//    native smoke of the `jcma` CLI. M0 Spike C proved the build *order* is load-bearing
//    (agent-trace → bundle metadata → native build); the reachability seed lives as a committed
//    resource under src/main/resources/META-INF/native-image so nativeCompile always sees it.
//  • Engine = JavaParser + JavaSymbolSolver (M0 GO verdict).

plugins {
    application
    id("org.graalvm.buildtools.native") version "1.1.11"
}

group = "jcma"
version = "0.3.2"

repositories {
    mavenCentral()
}

// ---------------------------------------------------------------------------------------------
// Task-02b — embedded JDK-indexer helper (jcma/jdkindex/JdkIndexer).
//
// The native binary cannot reflect an arbitrary host JDK, so on a cache miss it spawns the host
// `java` to byte-index that JDK's own `jrt:/` image into a de-moduled jar (then resolves it via
// JarTypeSolver, the proven native-safe path). That helper ships *embedded* as a resource jar:
//  • compiled standalone at release 17 (conservative — it runs on a range of host JDKs),
//  • excluded from the main compileJava so it has a single source of truth (the jar),
//  • referenced by the native code only by resource path + main-class string, never by type.
val jdkIndexerClasses by tasks.registering(JavaCompile::class) {
    description = "Compile the embedded JDK-indexer helper (runs on the host JVM, not the native image)."
    source("src/main/java/jcma/jdkindex")
    include("**/*.java")
    classpath = files()
    options.release = 17
    javaCompiler = javaToolchains.compilerFor {
        languageVersion = JavaLanguageVersion.of(25)
        vendor = JvmVendorSpec.GRAAL_VM
    }
    destinationDirectory = layout.buildDirectory.dir("jdk-indexer/classes")
}

val jdkIndexerJar by tasks.registering(Jar::class) {
    description = "Package the JDK-indexer helper into jcma-jdk-indexer.jar (embedded as a resource)."
    from(jdkIndexerClasses) {
        exclude("previous-compilation-data.bin") // Gradle incremental metadata, not a class
    }
    destinationDirectory = layout.buildDirectory.dir("jdk-indexer")
    archiveFileName = "jcma-jdk-indexer.jar"
    manifest {
        // Run on the host via `java -jar`, so it needs an executable main-class.
        attributes["Main-Class"] = "jcma.jdkindex.JdkIndexer"
    }
}

// The resolvable configuration that carries the test-only Lombok jar (see the dependency below). A
// dedicated configuration keeps Lombok off jcma's own test classpath — only OracleLombokModeTest,
// via a jar path passed as a system property, ever sees it (in a subprocess).
val lombokJar by configurations.creating {
    isCanBeConsumed = false
    isCanBeResolved = true
}

dependencies {
    implementation("com.github.javaparser:javaparser-symbol-solver-core:3.28.2")
    implementation("org.jline:jline:3.27.1")

    testImplementation(platform("org.junit:junit-bom:5.11.4"))
    testImplementation("org.junit.jupiter:junit-jupiter")
    testRuntimeOnly("org.junit.platform:junit-platform-launcher")

    // The JDK-indexer helper (jcma/jdkindex) is excluded from the main compileJava — its one source
    // of truth is the embedded jar, run via `java -jar` on the host. JdkIndexTest exercises it
    // directly, so put its compiled classes on the test classpath. (Carries the task dependency.)
    testImplementation(files(jdkIndexerClasses))

    // Test-only Lombok, resolved purely to hand the QA oracle-fixture test a jar path: the oracle
    // (OracleLombokModeTest) runs Lombok as an annotation processor in a `java` subprocess over
    // qa/fixtures/lombok. A dedicated configuration — NOT testImplementation — keeps Lombok off
    // jcma's own test compile/runtime classpath, so its processor never activates on jcma's sources.
    lombokJar("org.projectlombok:lombok:1.18.48")
}

java {
    toolchain {
        languageVersion = JavaLanguageVersion.of(25)
        // GraalVM provides native-image; use it for compile+test+native so the toolchain is one
        // thing. (SDKMAN-installed 25.0.2-graalce is auto-detected by Gradle.)
        vendor = JvmVendorSpec.GRAAL_VM
    }
}

application {
    mainClass = "jcma.cli.Main"
}

// The indexer is built standalone (above) and embedded as a resource; the main compile must not
// also compile it (single source of truth — the native code references it by resource + main-class
// string only, never by type).
tasks.compileJava {
    exclude("jcma/jdkindex/**")
}

// Embed the indexer jar at the classpath path HostJdkIndex reads it from.
tasks.processResources {
    dependsOn(jdkIndexerJar)
    from(jdkIndexerJar) {
        into("jcma/jdkindex")
    }
}

tasks.test {
    useJUnitPlatform()
    // The cross-jar engine test (and the -Pagent trace it feeds) resolves against a real fixture
    // jar; build it first. See the crossJarFixtureJar task below.
    dependsOn("crossJarFixtureJar")
    // The opt-in corpus ITs (assumeTrue a local, git-ignored commons-lang corpus is present —
    // EdgeResolverCommonsIT, QueryLatencyTest) resolve a 527-file project through JavaSymbolSolver,
    // whose retained AST set overflows Gradle's default 512 MB test heap into a GC death-spiral.
    // On a normal checkout the corpus is absent and these are skipped; give the JVM room so the
    // corpus-present (local perf/recall) path runs instead of thrashing.
    maxHeapSize = "2g"
    // Hand OracleLombokModeTest the resolved test-only Lombok jar (it launches the QA oracle in a
    // `java` subprocess with Lombok on the processorpath). Set in doFirst so the configuration
    // resolves at execution time, not during script configuration.
    inputs.files(lombokJar)
    doFirst {
        systemProperty("jcma.test.lombok.jar", lombokJar.singleFile.absolutePath)
    }
}

graalvmNative {
    // The native plugin does not inherit `java.toolchain`; without this it resolves native-image
    // from JAVA_HOME (Temurin here) and fails "JDK isn't a GraalVM distribution". Point its
    // launcher at the detected GraalVM (SDKMAN 25.0.2-graalce) explicitly. Don't remove.
    binaries.all {
        javaLauncher = javaToolchains.launcherFor {
            languageVersion = JavaLanguageVersion.of(25)
            vendor = JvmVendorSpec.GRAAL_VM
        }
    }
    binaries {
        named("main") {
            imageName = "jcma"
            mainClass = "jcma.cli.Main"
            // M0 Spike C findings, carried verbatim:
            //  --no-fallback                 : a real native image, never a JVM-fallback launcher.
            //  --enable-native-access        : FFM mmap store (§5.1) uses Arena/MemorySegment.
            //  +UnlockExperimentalVMOptions
            //  +SharedArenaSupport           : Arena.ofShared() across query threads (else
            //                                  UnsupportedFeatureError at runtime).
            buildArgs.add("--no-fallback")
            buildArgs.add("--enable-native-access=ALL-UNNAMED")
            buildArgs.add("-H:+UnlockExperimentalVMOptions")
            buildArgs.add("-H:+SharedArenaSupport")
            //  --enable-url-protocols=jar    : SymbolSolver's JarTypeSolver resolves dependency
            //                                  classes through javassist, which reads them via
            //                                  `jar:…!/…` URLs (JarClassPath.openClassfile). The
            //                                  `jar:` protocol is off by default in native-image, so
            //                                  without this cross-jar resolution fails at runtime
            //                                  with NotFoundException. This — not reflection metadata
            //                                  — is what the M0 "JarTypeSolver under native" question
            //                                  needed (see milestones/M0-RESULTS.md, Task-02 finding).
            buildArgs.add("--enable-url-protocols=jar")
        }
    }
    // `-Pagent` enables the native-image tracing agent on `test`/`run`; `metadataCopy` folds the
    // agent's output into src/main/resources/META-INF/native-image (the committed seed), encoding
    // the agent → bundle → nativeCompile order M0 proved load-bearing.
    agent {
        defaultMode = "standard"
        metadataCopy {
            inputTaskNames.add("test")
            outputDirectories.add("src/main/resources/META-INF/native-image")
            mergeWithExisting = true
        }
    }
}

// ---------------------------------------------------------------------------------------------
// Task-02 cross-jar fixture + native smoke.
//
// Answers the one open M0 question (M0-RESULTS "M1 requirements surfaced by Spike C" #3): Spike C
// proved only the *minimal* native resolve (reflection + source); it never ran the JarTypeSolver
// stretch. Here a tiny callee is compiled into a real jar, and the native `jcma` binary resolves a
// caller against it through JarTypeSolver — i.e. does agent-traced native-image metadata cover the
// jar-resolution surface, or is hand-edited reflection config needed? Nothing binary is committed:
// the jar is built to a known build-output path on demand.

val crossJarFixtureClasses by tasks.registering(JavaCompile::class) {
    description = "Compile the cross-jar fixture callee (crossjar.lib.Greeting)."
    source("src/test/resources/fixtures/engine/crossjar/lib")
    include("**/*.java")
    classpath = files()
    options.release = 25
    javaCompiler = javaToolchains.compilerFor {
        languageVersion = JavaLanguageVersion.of(25)
        vendor = JvmVendorSpec.GRAAL_VM
    }
    destinationDirectory = layout.buildDirectory.dir("fixtures/crossjar-lib-classes")
}

val crossJarFixtureJar by tasks.registering(Jar::class) {
    description = "Package the cross-jar fixture callee into a jar at a known build path."
    from(crossJarFixtureClasses)
    destinationDirectory = layout.buildDirectory.dir("fixtures")
    archiveFileName = "crossjar-lib.jar"
}

tasks.register("crossJarSmoke") {
    group = "verification"
    description = "Native cross-jar resolve smoke — does JarTypeSolver resolve a real Maven dependency under native-image?"
    dependsOn(tasks.named("nativeCompile"), crossJarFixtureJar)
    doLast {
        val binary = layout.buildDirectory.file("native/nativeCompile/jcma").get().asFile
        val jar = layout.buildDirectory.file("fixtures/crossjar-lib.jar").get().asFile
        require(binary.exists()) { "native binary missing (run nativeCompile): $binary" }
        require(jar.exists()) { "fixture jar missing: $jar" }

        // The realistic shape: the callee lives in a third-party jar that the caller declares as a
        // Maven dependency. We install the fixture jar into the local repo as a real artifact, then
        // let jcma resolve the classpath the *production* way — `mvn dependency:build-classpath`,
        // driven by the pom below — so the callee reaches JarTypeSolver exactly as a real dependency
        // would. No cp.txt, no hand-seeded cache: the jar is on the classpath only because Maven put
        // it there. This exercises Workspace.mavenClasspath end-to-end under the native binary.
        fun runMaven(vararg args: String) {
            val proc = try {
                ProcessBuilder(listOf("mvn", "-q", *args))
                    .redirectErrorStream(true).start()
            } catch (e: java.io.IOException) {
                throw GradleException(
                    "crossJarSmoke requires `mvn` on PATH to install + resolve the fixture dependency " +
                        "(this smoke now models a real Maven dependency, not a cp.txt injection): ${e.message}")
            }
            val out = proc.inputStream.bufferedReader().readText()
            if (proc.waitFor() != 0) {
                throw GradleException("mvn ${args.joinToString(" ")} failed:\n$out")
            }
        }

        // 1. Install the fixture jar into the local repo as jcma.fixture:crossjar-lib:0.0.1.
        runMaven("install:install-file", "-Dfile=${jar.absolutePath}",
            "-DgroupId=jcma.fixture", "-DartifactId=crossjar-lib",
            "-Dversion=0.0.1", "-Dpackaging=jar")

        // 2. Stage the caller project: App.java under standard layout + a pom that DECLARES the dep.
        val proj = layout.buildDirectory.dir("fixtures/crossjar-project").get().asFile
        proj.deleteRecursively()
        val appDir = proj.resolve("src/main/java/crossjar/app").apply { mkdirs() }
        val appDst = appDir.resolve("App.java")
        file("src/test/resources/fixtures/engine/crossjar/app/crossjar/app/App.java")
            .copyTo(appDst, overwrite = true)
        proj.resolve("pom.xml").writeText(
            """
            <project xmlns="http://maven.apache.org/POM/4.0.0">
              <modelVersion>4.0.0</modelVersion>
              <groupId>jcma.fixture</groupId>
              <artifactId>crossjar-app</artifactId>
              <version>0.0.1</version>
              <dependencies>
                <dependency>
                  <groupId>jcma.fixture</groupId>
                  <artifactId>crossjar-lib</artifactId>
                  <version>0.0.1</version>
                </dependency>
              </dependencies>
            </project>
            """.trimIndent()
        )

        // 3. Resolve: discover() finds the pom, runs `mvn dependency:build-classpath` (which puts
        //    crossjar-lib.jar on the classpath), and JarTypeSolver resolves `hello` into the jar.
        //    App.java line 12 col 22: `        String s = g.hello("world");` — the `hello` call.
        val proc = ProcessBuilder(binary.absolutePath, "resolve", appDst.absolutePath, "12:22")
            .redirectErrorStream(true).start()
        val output = proc.inputStream.bufferedReader().readText()
        val code = proc.waitFor()
        println(output)
        val expected = "crossjar.lib.Greeting.hello(java.lang.String)"
        if (code != 0 || !output.contains(expected)) {
            throw GradleException(
                "cross-jar smoke FAILED (exit=$code) — expected `$expected` via JarTypeSolver " +
                    "(crossjar-lib resolved as a Maven dependency):\n$output")
        }
        println("cross-jar smoke OK — JarTypeSolver resolves a Maven dependency through the native image")
    }
}

// ---------------------------------------------------------------------------------------------
// Task-02b native JDK-target resolve smoke.
//
// The contract that *fails today*: the native binary resolves a JDK-method call (here jcma's own
// `out.println(...)` in Main.java) to its JDK FQN + signature — proving the host-derived JDK index
// (helper-JVM → `jrt:/` → JarTypeSolver) works under native-image. Run with the *ambient* JAVA_HOME
// (the default jimage-only JDK on this machine — no jmods), so it exercises the real first-run path;
// the helper reads that JDK's own image, which is why jmods-absence is irrelevant.

tasks.register("jdkResolveSmoke") {
    group = "verification"
    description = "Native JDK-target resolve smoke — does the host-derived JDK index resolve a JDK symbol?"
    dependsOn(tasks.named("nativeCompile"))
    doLast {
        val binary = layout.buildDirectory.file("native/nativeCompile/jcma").get().asFile
        require(binary.exists()) { "native binary missing (run nativeCompile): $binary" }
        // A jcma source file with a JDK-typed call — Main.java:51 `out.println("jcma " + VERSION);`,
        // `println` token at column 21 (the dogfood action that originally surfaced the gap).
        val src = file("src/main/java/jcma/cli/Main.java")
        require(src.exists()) { "jcma source file missing: $src" }

        val proc = ProcessBuilder(binary.absolutePath, "resolve", src.absolutePath, "51:21")
            .directory(projectDir)
            .redirectErrorStream(true)
            .start()
        val output = proc.inputStream.bufferedReader().readText()
        val code = proc.waitFor()
        println(output)
        val expected = "java.io.PrintStream.println(java.lang.String)"
        if (code != 0 || !output.contains(expected)) {
            throw GradleException(
                "jdk-resolve smoke FAILED (exit=$code) — expected `$expected` via the host JDK index:\n$output")
        }
        println("jdk-resolve smoke OK — host-derived JDK index resolves a JDK target under native-image")
    }
}

// ---------------------------------------------------------------------------------------------
// docs/native-jdk-resolution-gap.md — variant (b): the native regression guard for the resolution
// gap. The JVM "cheap" repro (NativeJdkResolutionGapTest) did NOT reproduce — the host-JDK jar
// resolves identically to reflection on the JVM — so the cause was native-runtime-specific. This
// staged 2-file repo (`new Service().run()`, no pom/jars) running on the real binary reproduced the
// miss, which exposed the root cause (the source-root JavaParserTypeSolver's own parser ran the
// language-level validators, hitting JavaParser's reflective meta-model → NoSuchFieldError under
// native-image). Fixed by giving that solver a RAW config (JavaParserEngine.sourceSolverConfig);
// this smoke now asserts the fix holds. Mirrors jdkResolveSmoke.
tasks.register("nativeJdkGapSmoke") {
    group = "verification"
    description = "Native repro of the JDK-resolution gap — does `new Service().run()` resolve under the native binary?"
    dependsOn(tasks.named("nativeCompile"))
    doLast {
        val binary = layout.buildDirectory.file("native/nativeCompile/jcma").get().asFile
        require(binary.exists()) { "native binary missing (run nativeCompile): $binary" }

        // Stage the minimal 2-file repo. No pom and no jars: Workspace.discover derives the source
        // root from the `package app;` declaration, so resolution is pure source + JDK ancestry walk.
        val repo = layout.buildDirectory.dir("fixtures/native-jdk-gap").get().asFile
        repo.deleteRecursively()
        val appDir = repo.resolve("app").apply { mkdirs() }
        appDir.resolve("Service.java").writeText(
            "package app;\npublic class Service { public void run() { int x = 1; } }\n")
        val client = appDir.resolve("Client.java")
        client.writeText(
            "package app;\npublic class Client { void go() { new Service().run(); } }\n")

        // Client.java line 2: the `run` token starts at column 49 (`…new Service().run();`).
        val proc = ProcessBuilder(binary.absolutePath, "resolve", client.absolutePath, "2:49")
            .redirectErrorStream(true).start()
        val output = proc.inputStream.bufferedReader().readText()
        val code = proc.waitFor()
        println(output)
        val expected = "app.Service.run()"
        if (code != 0 || !output.contains(expected)) {
            throw GradleException(
                "native JDK-gap repro: `new Service().run()` did NOT resolve under the native binary " +
                    "(exit=$code) — expected `$expected`. This is the documented gap " +
                    "(docs/native-jdk-resolution-gap.md). The JVM path resolves it; native does not:\n$output")
        }
        println("native JDK-gap smoke OK — `new Service().run()` resolves under native (gap closed)")
    }
}

// ---------------------------------------------------------------------------------------------
// docs/whole-file-resolution-degradation.md — the whole-file resolution cliff. A file with a `yield`
// (switch-expression block arm) parsed at LanguageLevel.RAW gets a parse problem, so JavaParser skips
// resolver injection and EVERY type mention safe-degrades to unconfirmed (whole-file zero-confirmed).
// The fix parses the resolving CU at the project's level with the validator stripped: the CU is
// problem-free (resolver attaches), the yield arm survives, and no reflective meta-model is touched
// (native-safe). This smoke runs `resolve-file` on a yield-bearing file under the real native binary
// and asserts type refs resolve — including one referenced only inside the yield arm — with no
// NoSuchFieldError and no whole-file UNRESOLVED. Counterpart to the JVM yield regression test.
tasks.register("nativeYieldResolveSmoke") {
    group = "verification"
    description = "Native repro of the whole-file resolution cliff — does a yield-bearing file resolve under the native binary?"
    dependsOn(tasks.named("nativeCompile"))
    doLast {
        val binary = layout.buildDirectory.file("native/nativeCompile/jcma").get().asFile
        require(binary.exists()) { "native binary missing (run nativeCompile): $binary" }

        // Stage a no-pom/no-jars repo: discover() derives the source root from `package app;`, so
        // resolution is pure source + JDK (java.util.List). No classpath cache → no build subprocess.
        val repo = layout.buildDirectory.dir("fixtures/native-yield").get().asFile
        repo.deleteRecursively()
        val appDir = repo.resolve("app").apply { mkdirs() }
        appDir.resolve("Helper.java").writeText("package app;\npublic class Helper {}\n")
        appDir.resolve("Yielded.java").writeText("package app;\npublic class Yielded {}\n")
        val yielder = appDir.resolve("Yielder.java")
        yielder.writeText(
            """
            package app;
            import java.util.List;
            public class Yielder {
                List<Helper> pick(int n) {
                    return switch (n) {
                        case 0 -> List.of();
                        default -> {
                            Yielded marker = new Yielded(); // only inside the yield arm
                            Helper h = marker == null ? null : new Helper();
                            yield List.of(h);
                        }
                    };
                }
            }
            """.trimIndent() + "\n"
        )

        // JCMA_DEBUG=1 so any swallowed NoSuchFieldError prints (merged into stdout); XDG_CACHE_HOME at
        // a private temp dir keeps this off any live index.
        val cacheHome = layout.buildDirectory.dir("fixtures/native-yield-cache").get().asFile
        cacheHome.deleteRecursively(); cacheHome.mkdirs()
        val pb = ProcessBuilder(binary.absolutePath, "resolve-file", yielder.absolutePath)
            .redirectErrorStream(true)
        pb.environment()["JCMA_DEBUG"] = "1"
        pb.environment()["XDG_CACHE_HOME"] = cacheHome.absolutePath
        val proc = pb.start()
        val output = proc.inputStream.bufferedReader().readText()
        val code = proc.waitFor()
        println(output)
        val resolvedHelper = output.contains("TYPEREF\tapp.Yielder\tapp.Helper")
        val resolvedYielded = output.contains("TYPEREF\tapp.Yielder\tapp.Yielded")
        val resolvedList = output.contains("TYPEREF\tapp.Yielder\tjava.util.List")
        if (code != 0 || output.contains("NoSuchFieldError")
            || !resolvedHelper || !resolvedYielded || !resolvedList) {
            throw GradleException(
                "native yield smoke FAILED (exit=$code) — expected resolved TYPEREF rows for app.Helper, " +
                    "app.Yielded (inside the yield arm) and java.util.List, with no NoSuchFieldError " +
                    "(docs/whole-file-resolution-degradation.md):\n$output")
        }
        println("native yield smoke OK — yield-bearing file resolves under native (cliff closed)")
    }
}

// ---------------------------------------------------------------------------------------------
// Native-safety smoke for the resolver-bearing source solver (Path A — JavaParserEngine.buildParser
// builds the source-root JavaParserTypeSolvers with a resolving config so JavaParser resolves record
// chains natively). Asserts that record-accessor chains resolve under the native binary with no
// NoSuchFieldError — the two record-accessor terminals reached through an Optional chain and a
// `var`/List chain. Counterpart to the JVM engine tests in ResolveFileRecordMemberTest; mirrors
// nativeYieldResolveSmoke/nativeJdkGapSmoke (no-pom repo, resolve-file, temp XDG cache).
tasks.register("nativeRecordChainSmoke") {
    group = "verification"
    description = "Native repro — do record-accessor chains resolve under the native binary (no NoSuchFieldError)?"
    dependsOn(tasks.named("nativeCompile"))
    doLast {
        val binary = layout.buildDirectory.file("native/nativeCompile/jcma").get().asFile
        require(binary.exists()) { "native binary missing (run nativeCompile): $binary" }

        // No-pom/no-jars repo: discover() derives the source root from `package app;`. All records,
        // all implicit accessors. Optional.get()/List.getFirst() resolve through the JDK index.
        val repo = layout.buildDirectory.dir("fixtures/native-recordchain").get().asFile
        repo.deleteRecursively()
        val appDir = repo.resolve("app").apply { mkdirs() }
        appDir.resolve("Coordinates.java").writeText(
            "package app;\npublic record Coordinates(double latitude, double longitude) {}\n")
        appDir.resolve("Business.java").writeText(
            "package app;\npublic record Business(java.util.Optional<Coordinates> coordinates) {}\n")
        appDir.resolve("Event.java").writeText(
            "package app;\npublic record Event(String displayName) {}\n")
        appDir.resolve("Holder.java").writeText(
            "package app;\npublic record Holder(java.util.List<Event> events) {}\n")
        val chainUses = appDir.resolve("ChainUses.java")
        chainUses.writeText(
            """
            package app;
            public class ChainUses {
                double useChained(Business business) {
                    return business.coordinates().get().latitude(); // Optional<Coordinates>.get() -> Coordinates
                }
                String useVar(Holder h) {
                    var first = h.events().getFirst();               // List<Event>.getFirst() -> Event
                    return first.displayName();
                }
            }
            """.trimIndent() + "\n"
        )

        val cacheHome = layout.buildDirectory.dir("fixtures/native-recordchain-cache").get().asFile
        cacheHome.deleteRecursively(); cacheHome.mkdirs()
        val pb = ProcessBuilder(binary.absolutePath, "resolve-file", chainUses.absolutePath)
            .redirectErrorStream(true)
        pb.environment()["JCMA_DEBUG"] = "1"
        pb.environment()["XDG_CACHE_HOME"] = cacheHome.absolutePath
        val proc = pb.start()
        val output = proc.inputStream.bufferedReader().readText()
        val code = proc.waitFor()
        println(output)
        // A resolved member row is `<REL>\t<enclosing>\tapp.Coordinates#latitude()`; an UNRESOLVED
        // one never carries the fully-qualified declType, so the descriptor substring proves resolve.
        val chained = output.contains("app.Coordinates#latitude()")
        val varCase = output.contains("app.Event#displayName()")
        if (code != 0 || output.contains("NoSuchFieldError") || !chained || !varCase) {
            throw GradleException(
                "native record-chain smoke FAILED (exit=$code) — expected resolved MEMBERREF descriptors " +
                    "app.Coordinates#latitude() (Optional chain) and app.Event#displayName() (var/List chain), " +
                    "with no NoSuchFieldError:\n$output")
        }
        println("native record-chain smoke OK — record-accessor chains resolve under native (no NoSuchFieldError)")
    }
}

// ---------------------------------------------------------------------------------------------
// Native-safety smoke for the @SuperBuilder flat own-fields builder (Task 1). Asserts that a
// concrete @SuperBuilder builder chain resolves under the native binary — the fluent setter and
// build() bind to their synthetic nested-builder members. Mirrors nativeRecordChainSmoke
// (no-pom/no-jars repo, resolve-file, temp XDG cache); the only Lombok dependency is the
// @SuperBuilder annotation import, which jcma recognises by simple name without the jar present.
tasks.register("nativeSuperBuilderChainSmoke") {
    group = "verification"
    description = "Native repro — does a @SuperBuilder builder chain resolve under the native binary?"
    dependsOn(tasks.named("nativeCompile"))
    doLast {
        val binary = layout.buildDirectory.file("native/nativeCompile/jcma").get().asFile
        require(binary.exists()) { "native binary missing (run nativeCompile): $binary" }

        // No-pom/no-jars repo: discover() derives the source root from `package app;`. The lombok
        // import is unresolved (no jar) but recognised by simple name, so S's flat builder is synthesized.
        val repo = layout.buildDirectory.dir("fixtures/native-superbuilder").get().asFile
        repo.deleteRecursively()
        val appDir = repo.resolve("app").apply { mkdirs() }
        appDir.resolve("S.java").writeText(
            "package app;\nimport lombok.experimental.SuperBuilder;\n@SuperBuilder\npublic class S {\n    private int value;\n}\n")
        val chainUses = appDir.resolve("T.java")
        chainUses.writeText(
            """
            package app;
            public class T {
                void h() {
                    S.builder().value(3).build();    // S#SBuilder#value(int) -> SBuilder, build() -> S
                }
            }
            """.trimIndent() + "\n"
        )

        val cacheHome = layout.buildDirectory.dir("fixtures/native-superbuilder-cache").get().asFile
        cacheHome.deleteRecursively(); cacheHome.mkdirs()
        val pb = ProcessBuilder(binary.absolutePath, "resolve-file", chainUses.absolutePath)
            .redirectErrorStream(true)
        pb.environment()["JCMA_DEBUG"] = "1"
        pb.environment()["XDG_CACHE_HOME"] = cacheHome.absolutePath
        val proc = pb.start()
        val output = proc.inputStream.bufferedReader().readText()
        val code = proc.waitFor()
        println(output)
        // A resolved member row carries the fully-qualified declType descriptor (nested builder path
        // joined with `.`, as MEMBERREF_SYNTHETIC); the fluent setter and build() prove the synthetic
        // nested builder bound under native.
        val setter = output.contains("app.S.SBuilder#value(int)")
        val build = output.contains("app.S.SBuilder#build()")
        if (code != 0 || output.contains("NoSuchFieldError") || !setter || !build) {
            throw GradleException(
                "native @SuperBuilder-chain smoke FAILED (exit=$code) — expected resolved MEMBERREF " +
                    "descriptors for the fluent value(int) setter and build() on the synthetic SBuilder, " +
                    "with no NoSuchFieldError:\n$output")
        }
        println("native @SuperBuilder-chain smoke OK — the flat builder chain resolves under native")
    }
}

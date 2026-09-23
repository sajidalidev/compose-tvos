package dev.sajidali.compose.tvos

import com.sun.net.httpserver.HttpServer
import dev.sajidali.compose.tvos.fixtures.FixtureNativeTarget
import dev.sajidali.compose.tvos.fixtures.FixtureRepo
import org.gradle.testkit.runner.BuildResult
import org.gradle.testkit.runner.GradleRunner
import org.junit.jupiter.api.BeforeAll
import org.junit.jupiter.api.io.TempDir
import java.io.File
import java.net.InetSocketAddress
import java.util.concurrent.atomic.AtomicInteger
import kotlin.test.Test
import kotlin.test.assertContains
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/**
 * GradleTestKit functional tests for the `dev.sajidali.compose-tvos` settings plugin.
 *
 * Each test generates a consumer Kotlin Multiplatform project in a temp dir, points its
 * `pluginManagement` at the locally published plugin (`build/functional-test-repo`, see
 * build.gradle.kts) and its dependency repositories at a generated `file://` fixture repo
 * ([FixtureRepo]), then asserts on real dependency resolution results printed by a
 * `resolveGraph` task injected into the consumer build.
 *
 * A custom resolution task is used instead of `dependencyInsight` because its output is
 * machine-parseable (stable `RESOLVED>` / `ARTIFACT>` prefixes carrying exact component
 * ids and selected variant names) and it resolves both the graph and the artifacts,
 * failing loudly on unresolved dependencies.
 *
 * Isolation: the plugin resolves its disk caches from `settings.startParameter.gradleUserHomeDir`
 * — the Gradle user home TestKit already isolates via `withTestKitDir` (shared at
 * `build/functional-test/testkit` to amortize the one-time Kotlin plugin/stdlib downloads) —
 * so test runs never touch the real `~/.gradle` caches. Each consumer project additionally
 * sets `systemProp.user.home` to a fake home under `build/functional-test/`, exercised here
 * only to confirm that override still reaches the consumer daemon (some other tooling may
 * rely on it), independent of the plugin's own cache-root resolution.
 */
class ComposeTvosFunctionalTest {

    @Test
    fun `tvOS configuration resolves through the injected variant to the fork platform module`(
        @TempDir projectDir: File
    ) {
        writeConsumerProject(projectDir, dependency = "org.jetbrains.compose.ui:ui:$COMPOSE_VERSION")

        val result = runResolve(projectDir, target = "tvosArm64")

        val resolved = result.resolvedLines()
        val umbrella = resolved.single { it.contains("org.jetbrains.compose.ui:ui:$COMPOSE_VERSION ") }
        assertContains(umbrella, "-injected", message = "umbrella must be selected through an injected variant: $umbrella")
        assertTrue(
            resolved.any { it.contains("dev.sajidali.compose.ui:ui-tvosarm64:$COMPOSE_VERSION") },
            "graph must contain the fork platform module; got:\n${resolved.joinToString("\n")}"
        )
        assertTrue(
            result.artifactLines().any {
                it.contains("dev.sajidali.compose.ui:ui-tvosarm64:$COMPOSE_VERSION") &&
                    it.contains("ui-tvosarm64-$COMPOSE_VERSION.klib")
            },
            "artifacts must come from the fork platform module; got:\n${result.artifactLines().joinToString("\n")}"
        )

        // systemProp.user.home still reaches the consumer's daemon (unrelated consumers may
        // rely on it), but the plugin's disk caches no longer key off it: they resolve their
        // cache root from `settings.startParameter.gradleUserHomeDir`, which TestKit points
        // at `testKitDir` (`withTestKitDir`), not at the fake `user.home`.
        val userHome = result.output.lineSequence().single { it.startsWith("USERHOME> ") }.removePrefix("USERHOME> ")
        assertEquals(fakeHome.absolutePath, userHome, "systemProp.user.home must reach the consumer build")
        // The variant-discovery cache must land under the TestKit Gradle user home ...
        // (it persists across runs on purpose: on a warm rerun the daemon's in-memory
        // discovery cache may legitimately skip re-writing it.)
        val cacheFile = testKitDir.resolve("compose-tvos-redirect-cache-v4/dev_sajidali_compose_ui_ui_1_11_0.cache")
        assertTrue(cacheFile.exists(), "discovery cache expected under the TestKit gradle user home: $cacheFile")
        // ... and never under the fake user.home ...
        assertFalse(
            fakeHome.resolve(".gradle/compose-tvos-redirect-cache-v4").exists(),
            "discovery cache must not land under the fake user.home"
        )
        // Review of task-20-report.md, Finding 4: the equivalent "nor under the real ~/.gradle"
        // assertion was removed here -- it false-fails on any machine whose real ~/.gradle
        // already contains this plugin's cache directory from genuine (non-TestKit) manual
        // usage, which has nothing to do with this test's isolation. Isolation is already
        // proven above: the cache lands under `testKitDir` (TestKit's own, non-`~/.gradle`
        // Gradle user home) and never under `fakeHome` (the `systemProp.user.home` override,
        // confirmed irrelevant to the plugin's own cache-root resolution).
    }

    @Test
    fun `iOS configuration resolves the official platform module with no fork nodes`(
        @TempDir projectDir: File
    ) {
        writeConsumerProject(projectDir, dependency = "org.jetbrains.compose.ui:ui:$COMPOSE_VERSION")

        val result = runResolve(projectDir, target = "iosArm64")

        val resolved = result.resolvedLines()
        val artifacts = result.artifactLines()
        assertTrue(
            resolved.any { it.contains("org.jetbrains.compose.ui:ui-iosarm64:$COMPOSE_VERSION") },
            "iOS graph must contain the official platform module; got:\n${resolved.joinToString("\n")}"
        )
        assertTrue(
            artifacts.any {
                it.contains("org.jetbrains.compose.ui:ui-iosarm64:$COMPOSE_VERSION") &&
                    it.contains("ui-iosarm64-$COMPOSE_VERSION.klib")
            },
            "iOS artifacts must come from the official platform module; got:\n${artifacts.joinToString("\n")}"
        )
        (resolved + artifacts).forEach { line ->
            assertFalse(line.contains("dev.sajidali"), "iOS resolution must not contain fork nodes: $line")
        }
    }

    @Test
    fun `directly requested tvOS-suffixed coordinate is substituted to the fork`(
        @TempDir projectDir: File
    ) {
        writeConsumerProject(projectDir, dependency = "org.jetbrains.compose.ui:ui-tvosarm64:$COMPOSE_VERSION")

        val result = runResolve(projectDir, target = "tvosArm64")

        val resolved = result.resolvedLines()
        assertTrue(
            resolved.any { it.contains("dev.sajidali.compose.ui:ui-tvosarm64:$COMPOSE_VERSION") },
            "direct tvOS dependency must be substituted to the fork; got:\n${resolved.joinToString("\n")}"
        )
        assertFalse(
            resolved.any { it.contains("org.jetbrains.compose.ui:ui-tvosarm64") },
            "the original org.jetbrains coordinate must no longer appear once substituted; got:\n${resolved.joinToString("\n")}"
        )
    }

    @Test
    fun `versionMappings translate the requested version for the injected dependency`(
        @TempDir projectDir: File
    ) {
        writeConsumerProject(
            projectDir,
            dependency = "org.jetbrains.compose.ui:ui:$UNMAPPED_VERSION",
            composeTvosConfig = """
                manifestUrl.set("")
                versionMappings.put("org.jetbrains.compose.ui:9.9.*", "$COMPOSE_VERSION")
            """.trimIndent()
        )

        val result = runResolve(projectDir, target = "tvosArm64")

        val resolved = result.resolvedLines()
        val umbrella = resolved.single { it.contains("org.jetbrains.compose.ui:ui:$UNMAPPED_VERSION ") }
        assertContains(umbrella, "-injected", message = "umbrella at $UNMAPPED_VERSION must receive injected variants: $umbrella")
        assertTrue(
            resolved.any { it.contains("dev.sajidali.compose.ui:ui-tvosarm64:$COMPOSE_VERSION") },
            "injected dependency must use the mapped version $COMPOSE_VERSION; got:\n${resolved.joinToString("\n")}"
        )
        assertFalse(
            resolved.any { it.contains("dev.sajidali") && it.contains(UNMAPPED_VERSION) },
            "no fork node may leak the unmapped version $UNMAPPED_VERSION; got:\n${resolved.joinToString("\n")}"
        )
    }

    @Test
    fun `additionalGroups redirect third-party umbrellas to their fork group`(
        @TempDir projectDir: File
    ) {
        writeConsumerProject(
            projectDir,
            dependency = "com.example.tv:widgets:$COMPOSE_VERSION",
            composeTvosConfig = """
                manifestUrl.set("")
                additionalGroups.put("com.example.tv", "dev.sajidali.example.tv")
            """.trimIndent()
        )

        val result = runResolve(projectDir, target = "tvosArm64")

        val resolved = result.resolvedLines()
        val umbrella = resolved.single { it.contains("com.example.tv:widgets:$COMPOSE_VERSION ") }
        assertContains(umbrella, "-injected", message = "additional-group umbrella must receive injected variants: $umbrella")
        assertTrue(
            resolved.any { it.contains("dev.sajidali.example.tv:widgets-tvosarm64:$COMPOSE_VERSION") },
            "graph must contain the mapped group's platform module; got:\n${resolved.joinToString("\n")}"
        )
    }

    @Test
    fun `a newly-covered ComposeModules group redirects end-to-end`(
        @TempDir projectDir: File
    ) {
        writeConsumerProject(
            projectDir,
            dependency = "org.jetbrains.androidx.lifecycle:lifecycle-runtime:$COMPOSE_VERSION"
        )

        val result = runResolve(projectDir, target = "tvosArm64")

        val resolved = result.resolvedLines()
        val umbrella = resolved.single { it.contains("org.jetbrains.androidx.lifecycle:lifecycle-runtime:$COMPOSE_VERSION ") }
        assertContains(umbrella, "-injected", message = "umbrella must be selected through an injected variant: $umbrella")
        assertTrue(
            resolved.any { it.contains("dev.sajidali.androidx.lifecycle:lifecycle-runtime-tvosarm64:$COMPOSE_VERSION") },
            "graph must contain the fork platform module for the newly-covered androidx.lifecycle group; got:\n${resolved.joinToString("\n")}"
        )
    }

    @Test
    fun `androidx tv-material is redirected to the fork by default with zero consumer config`(
        @TempDir projectDir: File
    ) {
        // Task: default explicit-target group redirect. androidx.tv has no org.jetbrains
        // substring, so it can't be covered by ComposeModules.ALL + mapGroupId's prefix
        // replace -- it's covered instead by ComposeModules.EXPLICIT_GROUP_TARGETS, merged
        // into the default group mappings. No composeTvosConfig block / additionalGroups
        // entry is declared here, proving this works out of the box for consumers.
        writeConsumerProject(
            projectDir,
            dependency = "androidx.tv:tv-material:$COMPOSE_VERSION"
        )

        val result = runResolve(projectDir, target = "tvosArm64")

        val resolved = result.resolvedLines()
        val umbrella = resolved.single { it.contains("androidx.tv:tv-material:$COMPOSE_VERSION ") }
        assertContains(umbrella, "-injected", message = "umbrella must be selected through an injected variant: $umbrella")
        assertTrue(
            resolved.any { it.contains("dev.sajidali.androidx.tv:tv-material-tvosarm64:$COMPOSE_VERSION") },
            "graph must contain the fork platform module for the default androidx.tv redirect; got:\n${resolved.joinToString("\n")}"
        )
    }

    @Test
    fun `io insert-koin koin-core is redirected to the fork by default with zero consumer config`(
        @TempDir projectDir: File
    ) {
        // Default explicit-target group redirect, same shape as androidx.tv: io.insert-koin has
        // no org.jetbrains substring, so it can't be covered by ComposeModules.ALL + mapGroupId's
        // prefix replace -- it's covered instead by ComposeModules.EXPLICIT_GROUP_TARGETS, merged
        // into the default group mappings. No composeTvosConfig block / additionalGroups entry is
        // declared here, proving this works out of the box for consumers.
        writeConsumerProject(
            projectDir,
            dependency = "io.insert-koin:koin-core:$COMPOSE_VERSION"
        )

        val result = runResolve(projectDir, target = "tvosArm64")

        val resolved = result.resolvedLines()
        val umbrella = resolved.single { it.contains("io.insert-koin:koin-core:$COMPOSE_VERSION ") }
        assertContains(umbrella, "-injected", message = "umbrella must be selected through an injected variant: $umbrella")
        assertTrue(
            resolved.any { it.contains("dev.sajidali.koin:koin-core-tvosarm64:$COMPOSE_VERSION") },
            "graph must contain the fork platform module for the default io.insert-koin redirect; got:\n${resolved.joinToString("\n")}"
        )
    }

    @Test
    fun `manifest loaded over HTTP drives version mapping end-to-end`(
        @TempDir projectDir: File
    ) {
        val manifest = """{"schema": 1, "mappings": {"org.jetbrains.compose.ui:9.9.*": "$COMPOSE_VERSION"}}"""
        withManifestServer(manifest) { manifestUrl, hits ->
            writeConsumerProject(
                projectDir,
                dependency = "org.jetbrains.compose.ui:ui:$UNMAPPED_VERSION",
                composeTvosConfig = """manifestUrl.set("$manifestUrl")"""
            )

            val result = runResolve(projectDir, target = "tvosArm64")

            val resolved = result.resolvedLines()
            assertTrue(
                resolved.any { it.contains("dev.sajidali.compose.ui:ui-tvosarm64:$COMPOSE_VERSION") },
                "manifest mapping must translate $UNMAPPED_VERSION -> $COMPOSE_VERSION; got:\n${resolved.joinToString("\n")}"
            )
            assertTrue(hits.get() >= 1, "the consumer build must have fetched the manifest from the local server")
        }
    }

    @Test
    fun `--offline resolves from warm caches`(
        @TempDir projectDir: File
    ) {
        writeConsumerProject(projectDir, dependency = "org.jetbrains.compose.ui:ui:$COMPOSE_VERSION")

        // Warm: an online resolve (idempotent even if another test already warmed the same
        // coordinate on the shared daemon) populates both the plugin's on-disk discovery
        // cache and, on whichever daemon services it, the in-memory one.
        val warm = runResolve(projectDir, target = "tvosArm64")
        assertTrue(
            warm.resolvedLines().any { it.contains("dev.sajidali.compose.ui:ui-tvosarm64:$COMPOSE_VERSION") },
            "warm run must resolve the fork platform module before testing --offline; got:\n${warm.output}"
        )

        // Warm + --offline: same shared daemon/testKitDir as the warm run above, so both the
        // in-memory and on-disk caches are already populated — resolution must still
        // succeed purely from those caches, with no network access.
        val warmOffline = GradleRunner.create()
            .withProjectDir(projectDir)
            .withTestKitDir(testKitDir)
            .withArguments("resolveGraph", "-PresolveTarget=tvosArm64", "--console=plain", "--offline")
            .build()
        assertTrue(
            warmOffline.resolvedLines().any { it.contains("dev.sajidali.compose.ui:ui-tvosarm64:$COMPOSE_VERSION") },
            "warm --offline run must still resolve the fork platform module from caches; got:\n${warmOffline.output}"
        )
    }

    @Test
    fun `--offline fails gracefully when the plugin has never seen the coordinate before`(
        @TempDir warmupProjectDir: File,
        @TempDir projectDir: File
    ) {
        // Warm up Gradle's own tooling classpath (Kotlin Gradle plugin, stdlib, our plugin's
        // marker jars) with the well-established COMPOSE_VERSION coordinate, so this test is
        // independent of JUnit's execution order relative to the other functional tests for
        // the shared testKitDir to already have that classpath cached.
        writeConsumerProject(warmupProjectDir, dependency = "org.jetbrains.compose.ui:ui:$COMPOSE_VERSION")
        runResolve(warmupProjectDir, target = "tvosArm64")

        // COLD_VERSION is published (upstream-only, no fork counterpart) and never requested
        // by any other test in the suite: neither the plugin's on-disk discovery cache nor
        // the shared daemon's in-memory `TvosVariantInjectionRule`/`TvosVariantDiscovery`
        // companion-object cache — nor, it turns out, Gradle's OWN per-target module
        // resolution cache — has ever seen it, so --offline resolution fails cleanly at the
        // base dependency itself (confirmed: an online warm-up resolve of this exact
        // coordinate for a DIFFERENT target, iosArm64, does not make it offline-resolvable
        // for tvosArm64's separate resolvable configuration). That is still exactly the
        // graceful, non-crashing degrade the brief asks for: resolution fails for the tvOS
        // dependency rather than the plugin throwing or silently fabricating a variant.
        writeConsumerProject(projectDir, dependency = "org.jetbrains.compose.ui:ui:$COLD_VERSION")

        val cold = GradleRunner.create()
            .withProjectDir(projectDir)
            .withTestKitDir(testKitDir)
            .withArguments("resolveGraph", "-PresolveTarget=tvosArm64", "--console=plain", "--offline")
            .buildAndFail()

        // No RESOLVED/ARTIFACT line may ever name a fork coordinate: the base org.jetbrains
        // dependency fails to resolve before any graph walking/printing happens (see the
        // UNRESOLVED assertion below), so nothing is ever actually injected or substituted.
        // The build's output DOES legitimately mention "dev.sajidali" once, in the Task 5
        // empty-discovery WARN block (offline discovery for this never-before-seen coordinate
        // correctly comes back empty, and this consumer declares tvOS targets) -- that WARN is
        // the intended new signal for exactly this "would have injected but found nothing"
        // case, not a regression, so it is asserted on explicitly rather than forbidden.
        assertTrue(
            (cold.resolvedLines() + cold.artifactLines()).none { it.contains("dev.sajidali") },
            "cold --offline run must not inject or resolve any fork coordinate; got:\n${cold.output}"
        )
        assertTrue(
            cold.output.contains("[ComposeTvos] WARNING") && cold.output.contains("dev.sajidali.compose.ui:ui:$COLD_VERSION"),
            "cold --offline run must WARN about the empty-discovery module it would have injected; got:\n${cold.output}"
        )
        assertTrue(
            cold.output.contains("Could not resolve"),
            "cold --offline run must fail with a normal, non-crashing Gradle resolution error " +
                "(no network access was available to discover a tvOS variant), not a plugin crash; " +
                "got:\n${cold.output}"
        )
    }

    @Test
    fun `--configuration-cache is reused across runs and still resolves the injected coordinate`(
        @TempDir projectDir: File
    ) {
        writeConsumerProject(projectDir, dependency = "org.jetbrains.compose.ui:ui:$COMPOSE_VERSION")

        fun run(): BuildResult = GradleRunner.create()
            .withProjectDir(projectDir)
            .withTestKitDir(testKitDir)
            .withArguments("resolveGraph", "-PresolveTarget=tvosArm64", "--console=plain", "--configuration-cache")
            .build()

        val first = run()
        assertTrue(
            first.output.contains("Configuration cache entry stored"),
            "first run must store a configuration cache entry; got:\n${first.output}"
        )
        assertTrue(
            first.resolvedLines().any { it.contains("dev.sajidali.compose.ui:ui-tvosarm64:$COMPOSE_VERSION") },
            "first run must resolve the fork platform module; got:\n${first.output}"
        )

        val second = run()
        assertTrue(
            second.output.contains("Reusing configuration cache") ||
                second.output.contains("Configuration cache entry reused"),
            "second run must reuse the stored configuration cache entry; got:\n${second.output}"
        )
        assertTrue(
            second.resolvedLines().any { it.contains("dev.sajidali.compose.ui:ui-tvosarm64:$COMPOSE_VERSION") },
            "second (cache-reused) run must still resolve the fork platform module; got:\n${second.output}"
        )
    }

    // -- Task 5 (defect D1) diagnostics summary / warn / strictMode ----------------------

    @Test
    fun `strictMode fails the build listing every empty-discovery module`(
        @TempDir warmupProjectDir: File,
        @TempDir projectDir: File
    ) {
        // Same warm-up rationale as the pre-existing cold-offline test: prime the shared
        // TestKit daemon's tooling classpath with the well-established coordinate first, so
        // this test does not depend on JUnit's execution order relative to the others.
        writeConsumerProject(warmupProjectDir, dependency = "org.jetbrains.compose.ui:ui:$COMPOSE_VERSION")
        runResolve(warmupProjectDir, target = "tvosArm64")

        writeConsumerProject(
            projectDir,
            dependency = "org.jetbrains.compose.ui:ui:$COLD_VERSION",
            composeTvosConfig = """
                manifestUrl.set("")
                strictMode.set(true)
            """.trimIndent()
        )

        val result = GradleRunner.create()
            .withProjectDir(projectDir)
            .withTestKitDir(testKitDir)
            .withArguments("resolveGraph", "-PresolveTarget=tvosArm64", "--console=plain", "--offline")
            .buildAndFail()

        assertTrue(
            result.output.contains("[ComposeTvos] strictMode"),
            "strictMode must fail the build with its own diagnostic message; got:\n${result.output}"
        )
        assertTrue(
            result.output.contains("org.jetbrains.compose.ui:ui:$COLD_VERSION -> dev.sajidali.compose.ui:ui:$COLD_VERSION"),
            "strictMode failure must list the empty-discovery module and its probed target coordinate; got:\n${result.output}"
        )
    }

    @Test
    fun `successful discovery prints the summary line and never warns`(
        @TempDir projectDir: File
    ) {
        writeConsumerProject(projectDir, dependency = "org.jetbrains.compose.ui:ui:$COMPOSE_VERSION")

        val result = runResolve(projectDir, target = "tvosArm64")

        assertTrue(
            result.output.contains("[ComposeTvos] Injected tvOS variants into 1 module(s) (0 skipped)"),
            "a fully-successful discovery must print the end-of-build summary lifecycle line; got:\n${result.output}"
        )
        assertFalse(
            result.output.contains("[ComposeTvos] WARNING"),
            "a fully-successful discovery must never print the empty-discovery WARN block; got:\n${result.output}"
        )
    }

    @Test
    fun `a consumer with no tvOS Kotlin targets is never warned even when discovery is empty`(
        @TempDir warmupProjectDir: File,
        @TempDir projectDir: File
    ) {
        writeConsumerProject(warmupProjectDir, dependency = "org.jetbrains.compose.ui:ui:$COMPOSE_VERSION")
        runResolve(warmupProjectDir, target = "tvosArm64")

        // COLD_VERSION has no dev.sajidali fork counterpart published at all (see its
        // declaration below) -- exactly the "would have injected but found nothing" shape --
        // but this consumer declares ONLY an iOS target, so the tvOS-target-detection guard
        // (ComposeTvosRedirectPlugin.detectTvosTargets) must never flip its flag, and the
        // WARN must stay suppressed even though the rule still runs (and still records an
        // empty discovery) for the org.jetbrains.compose.ui:ui module in general.
        writeConsumerProject(
            projectDir,
            dependency = "org.jetbrains.compose.ui:ui:$COLD_VERSION",
            kotlinTargets = listOf("iosArm64")
        )

        val result = GradleRunner.create()
            .withProjectDir(projectDir)
            .withTestKitDir(testKitDir)
            .withArguments("resolveGraph", "-PresolveTarget=iosArm64", "--console=plain", "--offline")
            .build()

        assertTrue(
            result.resolvedLines().any { it.contains("org.jetbrains.compose.ui:ui-iosarm64:$COLD_VERSION") },
            "an iOS-only consumer must still resolve the upstream iOS module normally; got:\n${result.output}"
        )
        assertFalse(
            result.output.contains("[ComposeTvos] WARNING"),
            "a consumer declaring no tvOS Kotlin target must never see the empty-discovery WARN, " +
                "even though the module is otherwise redirect-eligible and discovery is genuinely " +
                "empty -- this is the warning-quality guard the WARN block would otherwise spuriously " +
                "fire for every android/iOS-only Compose consumer; got:\n${result.output}"
        )
    }

    // -- Task 10d (Phase 4 closeout): suppress conflict-resolution-loser empty discoveries --

    @Test
    fun `a module requested at two conflicting versions in the same graph resolves cleanly and never warns`(
        @TempDir projectDir: File
    ) {
        // Consumer-visible regression guard for the gate (e) fix (task-10c-report.md): a module
        // requested at an OLD, fork-less version (OLD_LOSER_VERSION) alongside a direct request
        // at COMPOSE_VERSION (which DOES have a working dev.sajidali fork) in the SAME graph.
        // Gradle's own conflict resolution keeps only COMPOSE_VERSION here.
        //
        // NOTE (task-10d): this harness's hand-rolled `resolveGraph` task resolves exactly ONE
        // Gradle configuration, and -- verified empirically while writing this test, both for a
        // second DIRECT dependency and for a transitive one declared via a dedicated third-party
        // umbrella fixture -- Gradle's conflict resolution for two plain STATIC version requests
        // on the same module resolves the winner via version-string comparison alone, without
        // ever fetching metadata for (and therefore without ever firing
        // TvosVariantInjectionRule's ComponentMetadataRule on) the losing candidate, when only
        // ONE configuration is involved. The real gate (e) 11-entry WARN noise came from the
        // full `compileKotlinTvosArm64`/`compileKotlinTvosSimulatorArm64` KGP task graph, which
        // resolves MANY additional Kotlin-Multiplatform-internal configurations beyond the one
        // this harness's custom task queries -- reproducing that exact multi-configuration shape
        // here is not practical (see task-10d-report.md for the full analysis). This test
        // therefore stands as a plain regression guard (correct resolution, no WARN) rather than
        // as evidence the NEW suppression branch itself executed; [DiagnosticsSummaryTest] is
        // the authoritative, red/green TDD evidence for the filter logic itself, and the real
        // demo re-run (also in task-10d-report.md) is the authoritative end-to-end evidence that
        // the fix eliminates the actual reported noise.
        writeConsumerProject(
            projectDir,
            dependency = "org.jetbrains.compose.ui:ui:$COMPOSE_VERSION",
            extraDependencies = listOf("org.jetbrains.compose.ui:ui:$OLD_LOSER_VERSION")
        )

        val result = runResolve(projectDir, target = "tvosArm64")

        val resolved = result.resolvedLines()
        assertTrue(
            resolved.any { it.contains("dev.sajidali.compose.ui:ui-tvosarm64:$COMPOSE_VERSION") },
            "the winning version must still resolve through the fork platform module; got:\n${resolved.joinToString("\n")}"
        )
        assertFalse(
            result.output.contains("[ComposeTvos] WARNING"),
            "a module resolving cleanly at its winning version must never WARN, regardless of " +
                "an older, fork-less version also being requested elsewhere in the graph; " +
                "got:\n${result.output}"
        )
    }

    // -- Task 10b (Phase 4 blocker fix): skip injection for natively-supported targets ---

    @Test
    fun `an official module that already ships tvOS variants resolves without ambiguity and skips fork injection`(
        @TempDir projectDir: File
    ) {
        // Mirrors the confirmed-live defect (task-10-report.md, section 4): an official
        // JetBrains umbrella (here, a fixture shaped like org.jetbrains.compose.runtime, published under a group
        // that UpstreamTvosModules does not list, so the official-first path is exercised)
        // ALREADY ships a real tvosArm64 variant, and the fork ALSO publishes one at the same
        // coordinate/target. Before the Task 10b fix, TvosVariantInjectionRule injected the
        // fork's variant unconditionally, producing an unresolvable Gradle variant-ambiguity
        // error for this exact resolution (captured red in task-10b-report.md: `runResolve`
        // itself failed with `UnexpectedBuildFailure` / "cannot choose between ...
        // tvosArm64ApiElements-published / -published-injected").
        writeConsumerProject(projectDir, dependency = "org.jetbrains.compose.animation:animation-core:$RUNTIME_VERSION")

        // The build succeeding at all (rather than GradleRunner throwing
        // UnexpectedBuildFailure, as it did before the fix) IS the primary assertion here.
        val result = runResolve(projectDir, target = "tvosArm64")

        val resolved = result.resolvedLines()
        val artifacts = result.artifactLines()
        val umbrella = resolved.single { it.contains("org.jetbrains.compose.animation:animation-core:$RUNTIME_VERSION ") }
        assertFalse(
            umbrella.contains("-injected"),
            "the official umbrella must resolve through its own (non-injected) variant now that " +
                "the target native target is already officially supported -- an '-injected' " +
                "variant here would mean TvosVariantInjectionRule added the colliding duplicate " +
                "again; got: $umbrella"
        )
        // Task 10b follow-up (Fix 1, review of task-10b-report.md §5): this is the brief's
        // original, previously-unachievable acceptance criterion, now restored -- resolution
        // must land on the OFFICIAL runtime-tvosarm64 platform module (reached via the
        // umbrella's own available-at edge), with NO dev.sajidali runtime node anywhere in the
        // graph. Before Fix 1, ComposeTvosRedirectPlugin's project-level
        // dependencySubstitution.all unconditionally hijacked that exact edge back to the fork
        // even though the injection-rule fix alone had already made the umbrella resolve
        // correctly.
        assertTrue(
            resolved.any { it.contains("org.jetbrains.compose.animation:animation-core-tvosarm64:$RUNTIME_VERSION") },
            "graph must resolve through the OFFICIAL runtime-tvosarm64 platform module; got:\n${resolved.joinToString("\n")}"
        )
        assertTrue(
            artifacts.any {
                it.contains("org.jetbrains.compose.animation:animation-core-tvosarm64:$RUNTIME_VERSION") &&
                    it.contains("animation-core-tvosarm64-$RUNTIME_VERSION.klib")
            },
            "artifacts must come from the OFFICIAL platform module; got:\n${artifacts.joinToString("\n")}"
        )
        (resolved + artifacts).forEach { line ->
            assertFalse(
                line.contains("dev.sajidali.compose.animation"),
                "no dev.sajidali runtime node may appear once the official artifact already " +
                    "supports this target: $line"
            )
        }
        assertTrue(
            result.output.contains("Skipping 3 tvOS variant(s) already supported by the official artifact") &&
                result.output.contains("org.jetbrains.compose.animation:animation-core:$RUNTIME_VERSION"),
            "verbose output must record the already-supported skip for this module (api/metadata/" +
                "sources variants, all for tvos_arm64); got:\n${result.output}"
        )
        assertFalse(
            result.output.contains("[ComposeTvos] WARNING"),
            "skipping an already-officially-supported target must never WARN; got:\n${result.output}"
        )
    }

    @Test
    fun `a mixed graph skips only the module the official artifact already covers`(
        @TempDir projectDir: File
    ) {
        writeConsumerProject(
            projectDir,
            dependency = "org.jetbrains.compose.animation:animation-core:$RUNTIME_VERSION",
            extraDependencies = listOf("org.jetbrains.compose.ui:ui:$COMPOSE_VERSION")
        )

        val result = runResolve(projectDir, target = "tvosArm64")

        val resolved = result.resolvedLines()
        val runtimeUmbrella = resolved.single { it.contains("org.jetbrains.compose.animation:animation-core:$RUNTIME_VERSION ") }
        assertFalse(
            runtimeUmbrella.contains("-injected"),
            "runtime must not receive an injected variant once already officially covered; got: $runtimeUmbrella"
        )
        val uiUmbrella = resolved.single { it.contains("org.jetbrains.compose.ui:ui:$COMPOSE_VERSION ") }
        assertContains(
            uiUmbrella, "-injected",
            message = "ui must still receive its injected variant (official ui has no tvOS variants " +
                "in this fixture); got: $uiUmbrella"
        )
        // In ONE resolution: ui goes to the fork (official ui has no tvOS variants), runtime
        // stays official (official runtime already ships tvos_arm64) -- the brief's mixed-case
        // acceptance criterion, now restored by Fix 1.
        assertTrue(
            resolved.any { it.contains("dev.sajidali.compose.ui:ui-tvosarm64:$COMPOSE_VERSION") },
            "ui must still resolve through the fork platform module; got:\n${resolved.joinToString("\n")}"
        )
        assertTrue(
            resolved.any { it.contains("org.jetbrains.compose.animation:animation-core-tvosarm64:$RUNTIME_VERSION") },
            "runtime must resolve through the OFFICIAL platform module; got:\n${resolved.joinToString("\n")}"
        )
        assertFalse(
            resolved.any { it.contains("dev.sajidali.compose.animation") },
            "no dev.sajidali runtime node may appear in this mixed graph; got:\n${resolved.joinToString("\n")}"
        )
        assertFalse(
            result.output.contains("[ComposeTvos] WARNING"),
            "a fully-successful mixed resolution must never WARN; got:\n${result.output}"
        )
    }

    @Test
    fun `a direct dependency on an officially-supported tvOS-suffixed coordinate is not substituted`(
        @TempDir projectDir: File
    ) {
        // Task 10b follow-up (Fix 1): exercises the dependencySubstitution branch directly
        // (rather than only via an umbrella's available-at edge) -- a consumer requesting the
        // tvOS-suffixed platform module coordinate outright must still resolve to the OFFICIAL
        // artifact once it's known to already support that target, not be unconditionally
        // hijacked to the fork the way `ui-tvosarm64` legitimately is in the sibling test below.
        writeConsumerProject(projectDir, dependency = "org.jetbrains.compose.animation:animation-core-tvosarm64:$RUNTIME_VERSION")

        val result = runResolve(projectDir, target = "tvosArm64")

        val resolved = result.resolvedLines()
        assertTrue(
            resolved.any { it.contains("org.jetbrains.compose.animation:animation-core-tvosarm64:$RUNTIME_VERSION") },
            "a direct dependency on an officially-supported tvOS-suffixed module must resolve to " +
                "the OFFICIAL coordinate, unsubstituted; got:\n${resolved.joinToString("\n")}"
        )
        assertFalse(
            resolved.any { it.contains("dev.sajidali.compose.animation") },
            "the fork coordinate must never appear once the official artifact already covers " +
                "this target; got:\n${resolved.joinToString("\n")}"
        )
    }

    // -- Task 10e: official-first successes must feed the SAME bookkeeping the WARN block --
    // reads, from BOTH mechanisms (TvosVariantInjectionRule's rule-side empty-fork-discovery
    // pre-check, and ComposeTvosRedirectPlugin's substitution-side isOfficiallySupported skip).

    @Test
    fun `an officially-supported module with NO fork publish at all resolves cleanly and never warns`(
        @TempDir projectDir: File
    ) {
        // Distinct from the RUNTIME_VERSION fixture above (official AND fork BOTH publish
        // tvosArm64 there -- fork discovery is non-empty, so the variant-level skip path is
        // exercised instead): here the fork publishes NOTHING at all for this module@version --
        // the genuine "would have injected but found nothing" shape from task-10d-report.md's
        // residual-19 analysis (e.g. the demo's real lifecycle-common/lifecycle-viewmodel/
        // savedstate-compose modules, which the OFFICIAL artifact already ships tvOS variants
        // for but dev.sajidali never republishes at all).
        //
        // Before the Task 10e fix, TvosVariantInjectionRule's execute() only ran its
        // official-first pre-check AFTER confirming the fork had something to inject, so this
        // exact shape recorded a spurious EmptyDiscoveryRecord (a "genuine gap" WARN) even
        // though nothing is actually wrong -- Gradle's own available-at edge resolves the
        // official platform module fine, with or without this plugin's help. This is the
        // red-first regression case for that fix (confirmed failing against pre-fix code, see
        // task-10e-report.md).
        writeConsumerProject(projectDir, dependency = "org.jetbrains.compose.animation:animation-core:$RUNTIME_NO_FORK_VERSION")

        val result = runResolve(projectDir, target = "tvosArm64")

        val resolved = result.resolvedLines()
        val artifacts = result.artifactLines()
        assertTrue(
            resolved.any { it.contains("org.jetbrains.compose.animation:animation-core-tvosarm64:$RUNTIME_NO_FORK_VERSION") },
            "must resolve through the OFFICIAL runtime-tvosarm64 platform module; got:\n${resolved.joinToString("\n")}"
        )
        assertTrue(
            artifacts.any {
                it.contains("org.jetbrains.compose.animation:animation-core-tvosarm64:$RUNTIME_NO_FORK_VERSION") &&
                    it.contains("animation-core-tvosarm64-$RUNTIME_NO_FORK_VERSION.klib")
            },
            "artifacts must come from the OFFICIAL platform module; got:\n${artifacts.joinToString("\n")}"
        )
        (resolved + artifacts).forEach { line ->
            assertFalse(
                line.contains("dev.sajidali.compose.animation"),
                "no dev.sajidali runtime node may appear -- the fork published nothing here: $line"
            )
        }
        // Rule-side evidence (Task 10e item 1): the empty-fork-discovery branch recorded a
        // skip, not a genuine gap, and said so under verbose.
        assertTrue(
            result.output.contains("Fork discovery found nothing for org.jetbrains.compose.animation:animation-core:$RUNTIME_NO_FORK_VERSION") &&
                result.output.contains("no injection needed"),
            "verbose output must record the rule-side official-first skip for this module; got:\n${result.output}"
        )
        assertFalse(
            result.output.contains("[ComposeTvos] WARNING"),
            "an officially-supported module with zero fork publish must never spuriously WARN just " +
                "because the fork itself published nothing -- Gradle resolved the official variant " +
                "fine on its own; got:\n${result.output}"
        )
    }

    // -- Task 11 (dangling-metadata fix): upstream available-at redirects that don't exist --

    @Test
    fun `an official umbrella whose available-at target modules do not exist resolves via the fork`(
        @TempDir projectDir: File
    ) {
        // Reproduces the confirmed tivitime live defect (task-11-report.md): upstream
        // metadata advertises a tvOS available-at variant whose target platform module was
        // never actually published (dangling), while the fork DOES publish a genuine twin at
        // the same coordinate. Before the Task 11 fix, the official-first mechanism trusted
        // the dangling advertisement at face value and skipped injection, so resolution failed
        // on the phantom org.jetbrains coordinate exactly like the real tivitime failure.
        writeConsumerProject(projectDir, dependency = "org.jetbrains.compose.animation:animation-core:$DANGLING_VERSION")

        val result = runResolve(projectDir, target = "tvosArm64")

        val resolved = result.resolvedLines()
        val artifacts = result.artifactLines()
        val umbrella = resolved.single { it.contains("org.jetbrains.compose.animation:animation-core:$DANGLING_VERSION ") }
        assertContains(
            umbrella, "-injected",
            message = "umbrella must resolve through an injected variant once the official " +
                "advertisement's target is confirmed dangling; got: $umbrella"
        )
        assertTrue(
            resolved.any { it.contains("dev.sajidali.compose.animation:animation-core-tvosarm64:$DANGLING_VERSION") },
            "graph must resolve through the fork platform module once the official target is " +
                "confirmed dangling; got:\n${resolved.joinToString("\n")}"
        )
        assertTrue(
            artifacts.any {
                it.contains("dev.sajidali.compose.animation:animation-core-tvosarm64:$DANGLING_VERSION") &&
                    it.contains("animation-core-tvosarm64-$DANGLING_VERSION.klib")
            },
            "artifacts must come from the fork platform module; got:\n${artifacts.joinToString("\n")}"
        )
        assertFalse(
            (resolved + artifacts).any { it.contains("org.jetbrains.compose.animation:animation-core-tvosarm64") },
            "the dangling official platform module coordinate must never appear in a successful " +
                "resolution; got:\n${(resolved + artifacts).joinToString("\n")}"
        )
        assertTrue(
            result.output.contains("Official metadata advertises") && result.output.contains("but artifact missing"),
            "verbose output must record the dangling-metadata detection; got:\n${result.output}"
        )
    }

    @Test
    fun `a direct dependency on a dangling-metadata tvOS-suffixed coordinate is substituted to the fork`(
        @TempDir projectDir: File
    ) {
        // Substitution-side counterpart of the rule-side test above: a consumer requesting the
        // tvOS-suffixed platform module coordinate directly must be substituted to the fork
        // once its official available-at target is confirmed dangling, mirroring the
        // "officially-supported" test's opposite (non-dangling) case elsewhere in this class.
        writeConsumerProject(projectDir, dependency = "org.jetbrains.compose.animation:animation-core-tvosarm64:$DANGLING_VERSION")

        val result = runResolve(projectDir, target = "tvosArm64")

        val resolved = result.resolvedLines()
        assertTrue(
            resolved.any { it.contains("dev.sajidali.compose.animation:animation-core-tvosarm64:$DANGLING_VERSION") },
            "a direct dependency on a tvOS-suffixed coordinate whose official target is " +
                "confirmed dangling must be substituted to the fork; got:\n${resolved.joinToString("\n")}"
        )
        assertFalse(
            resolved.any { it.contains("org.jetbrains.compose.animation:animation-core-tvosarm64") },
            "the original org.jetbrains coordinate must no longer appear once substituted; got:\n${resolved.joinToString("\n")}"
        )
    }

    @Test
    fun `an official umbrella whose available-at target is dangling and has no fork twin fails on the missing fork module, not a variant ambiguity`(
        @TempDir projectDir: File
    ) {
        // Finding 2 (review of task-20-report.md): poisonDanglingOfficialVariants must only
        // de-tune the official variant's attributes when injection will actually supply a
        // replacement variant for that same native target. DANGLING_NO_FORK_VERSION publishes
        // an official umbrella whose tvosArm64 available-at redirect is dangling (mirroring
        // DANGLING_VERSION above), but -- unlike DANGLING_VERSION -- deliberately publishes NO
        // dev.sajidali twin at all, so fork discovery for this coordinate is genuinely empty.
        //
        // Confirmed red (temporary diagnostic edit to this harness's resolveGraph task, walking
        // UnresolvedDependencyResult.failure's full cause chain, reverted before the final
        // commit) against the pre-fix unconditional-poisoning behavior: the official umbrella's
        // own tvosArm64 variant was de-tuned into unselectability with nothing to replace it, so
        // Gradle could not select ANY variant of the umbrella at all and failed one level higher
        // up, with `VariantSelectionByAttributesException: No matching variant of
        // org.jetbrains.compose.animation:animation-core:... was found` -- never even reaching the
        // available-at edge, so the substitution-side redirect to the fork's tvosArm64 module
        // never fired either. With this fix, the original (unpoisoned) official variant stays
        // selectable, its available-at edge is walked and substituted to the fork coordinate as
        // usual, and resolution instead fails on a plain missing-module 404 for the FORK's
        // `runtime-tvosarm64` coordinate -- recognizable, not ambiguity-shaped.
        writeConsumerProject(projectDir, dependency = "org.jetbrains.compose.animation:animation-core:$DANGLING_NO_FORK_VERSION")

        val result = GradleRunner.create()
            .withProjectDir(projectDir)
            .withTestKitDir(testKitDir)
            .withArguments("resolveGraph", "-PresolveTarget=tvosArm64", "--console=plain")
            .buildAndFail()

        assertTrue(
            result.output.contains("UNRESOLVED: dev.sajidali.compose.animation:animation-core-tvosarm64:$DANGLING_NO_FORK_VERSION"),
            "an unreplaced dangling variant must stay selectable so its available-at edge is " +
                "still substituted and fails on a plain missing-fork-module 404, not an " +
                "unhelpful variant-selection failure one level higher up on the whole umbrella; " +
                "got:\n${result.output}"
        )
        assertFalse(
            result.output.contains("UNRESOLVED: org.jetbrains.compose.animation:animation-core:$DANGLING_NO_FORK_VERSION:"),
            "the umbrella itself must remain resolvable -- poisoning must not make every one of " +
                "its variants unselectable when there is no injected replacement to leave " +
                "behind as the sole candidate; got:\n${result.output}"
        )
        assertTrue(
            result.output.contains("[ComposeTvos] WARNING") &&
                result.output.contains(
                    "org.jetbrains.compose.animation:animation-core:$DANGLING_NO_FORK_VERSION -> " +
                        "dev.sajidali.compose.animation:animation-core:$DANGLING_NO_FORK_VERSION"
                ),
            "diagnostics must still record this as a genuine empty-discovery WARN, exactly as " +
                "before this fix; got:\n${result.output}"
        )
    }

    @Test
    fun `a dangling official umbrella with an injected fork replacement also resolves cleanly through the shared appleMain metadata configuration`(
        @TempDir projectDir: File
    ) {
        // Finding 3 (review of task-20-report.md): every other dangling-metadata test in this
        // class only exercises the native-target-CONSTRAINED compile path
        // (`tvosArm64CompileKlibraries`). Kotlin's default hierarchy template additionally
        // resolves shared/intermediate source sets (here `appleMain`, grouping all three
        // `kotlinTargets` declared by `writeConsumerProject`) through a SEPARATE configuration,
        // `metadataAppleMainCompileClasspath`, requesting `usage=kotlin-metadata`,
        // `platform.type=common` -- deliberately NOT the per-native-target `native.target`
        // attribute `poisonDanglingOfficialVariants` de-tunes. Confirmed by direct inspection
        // (a throwaway probe project outside this repo) that this configuration resolves
        // third-party dependencies against their platform-independent `metadataApiElements`
        // variant, never the `tvosArm64...-published` `available-at` redirects this plugin
        // injects/poisons -- so no ambiguity is expected on this path. This test pins that:
        // reusing DANGLING_VERSION (poisoned original + injected fork replacement both present
        // in the umbrella's metadata) must still resolve cleanly through this independent path.
        writeConsumerProject(projectDir, dependency = "org.jetbrains.compose.animation:animation-core:$DANGLING_VERSION")

        val result = runResolve(projectDir, target = "metadataAppleMainCompileClasspath")

        val resolved = result.resolvedLines()
        assertTrue(
            resolved.any { it.contains("org.jetbrains.compose.animation:animation-core:$DANGLING_VERSION") },
            "the shared appleMain metadata graph must still resolve the umbrella cleanly, with " +
                "no variant ambiguity from the poisoned/injected native-target-specific " +
                "variants; got:\n${resolved.joinToString("\n")}"
        )
    }

    // -- consumer project scaffolding ----------------------------------------------------

    // -- Upstream-tvOS exclusion (UpstreamTvosModules) -------------------------------------

    @Test
    fun `modules JetBrains ships for tvOS stay on org_jetbrains while ui, foundation and navigation-compose are redirected`(
        @TempDir projectDir: File
    ) {
        writeUpstreamTvosConsumer(projectDir, composeTvosConfig = """manifestUrl.set("")""")

        val result = runResolve(projectDir, target = "tvosArm64")

        assertUpstreamTvosGraph(result)
        assertTrue(
            result.output.lineSequence().any {
                it.startsWith("[ComposeTvos] Not redirected, JetBrains publishes tvOS artifacts for it upstream") &&
                    it.contains("org.jetbrains.compose.runtime:runtime") &&
                    it.contains("org.jetbrains.androidx.savedstate:savedstate-compose") &&
                    // window-core's group is outside the default redirect coverage, so it was
                    // never a redirect candidate and is not listed.
                    !it.contains("window-core")
            },
            "the verbose end-of-build summary must say, in one line, why these modules were left alone; got:\n${result.output}"
        )
    }

    @Test
    fun `a wildcard versionMappings key cannot pull an upstream-tvOS module onto the fork`(
        @TempDir projectDir: File
    ) {
        // "org.jetbrains.androidx.*:*" also matches lifecycle and savedstate. Before the
        // exclusion list existed, the fork platform module's edges onto
        // dev.sajidali.androidx.lifecycle / savedstate failed the inverse-mapping check (the
        // mapping sends their version elsewhere), stayed on the fork group, and did not resolve,
        // because the fork publishes no twin of those modules. The exact per-module key for
        // runtime must not win over the exclusion either.
        writeUpstreamTvosConsumer(
            projectDir,
            composeTvosConfig = """
                manifestUrl.set("")
                versionMappings.put("org.jetbrains.androidx.*:*", "$UP_NAV_VERSION")
                versionMappings.put("org.jetbrains.compose.*:*", "$UP_COMPOSE_VERSION")
                versionMappings.put("org.jetbrains.compose.runtime:runtime:*", "$UNMAPPED_VERSION")
            """.trimIndent()
        )

        val result = runResolve(projectDir, target = "tvosArm64")

        assertUpstreamTvosGraph(result)
    }

    @Test
    fun `an additionalArtifacts entry for an upstream-tvOS module is ignored`(
        @TempDir projectDir: File
    ) {
        // The custom target is published with real tvOS variants, so honoring the entry would
        // be visible in the graph. It must not be honored: no exceptions for listed modules.
        writeUpstreamTvosConsumer(
            projectDir,
            composeTvosConfig = """
                manifestUrl.set("")
                additionalArtifacts.put("org.jetbrains.compose.runtime:runtime", "com.example.custom:runtime")
            """.trimIndent()
        )

        val result = runResolve(projectDir, target = "tvosArm64")

        assertUpstreamTvosGraph(result)
        assertFalse(
            result.resolvedLines().any { it.contains("com.example.custom") },
            "the ignored additionalArtifacts target must never enter the graph; got:\n${result.resolvedLines().joinToString("\n")}"
        )
        assertTrue(
            result.output.contains(
                "[ComposeTvosRedirect] Ignoring additionalArtifacts entry org.jetbrains.compose.runtime:runtime: " +
                    "JetBrains publishes tvOS artifacts for it upstream"
            ),
            "one verbose line must say the entry is ignored and why; got:\n${result.output}"
        )
    }

    private fun writeUpstreamTvosConsumer(projectDir: File, composeTvosConfig: String) {
        writeConsumerProject(
            projectDir,
            dependency = "org.jetbrains.compose.ui:ui:$UP_COMPOSE_VERSION",
            composeTvosConfig = composeTvosConfig,
            extraDependencies = listOf(
                "org.jetbrains.compose.foundation:foundation:$UP_COMPOSE_VERSION",
                "org.jetbrains.androidx.navigation:navigation-compose:$UP_NAV_VERSION"
            ) + UPSTREAM_TVOS_COORDINATES
        )
    }

    private fun assertUpstreamTvosGraph(result: BuildResult) {
        val resolved = result.resolvedLines()
        val graph = resolved.joinToString("\n")
        listOf(
            "org.jetbrains.compose.ui:ui:$UP_COMPOSE_VERSION" to "dev.sajidali.compose.ui:ui-tvosarm64:$UP_COMPOSE_VERSION",
            "org.jetbrains.compose.foundation:foundation:$UP_COMPOSE_VERSION" to
                "dev.sajidali.compose.foundation:foundation-tvosarm64:$UP_COMPOSE_VERSION",
            "org.jetbrains.androidx.navigation:navigation-compose:$UP_NAV_VERSION" to
                "dev.sajidali.androidx.navigation:navigation-compose-tvosarm64:$UP_NAV_VERSION"
        ).forEach { (official, forkPlatform) ->
            val umbrella = resolved.single { it.contains("$official ") }
            assertContains(umbrella, "-injected", message = "$official must still be redirected: $umbrella")
            assertTrue(resolved.any { it.contains(forkPlatform) }, "graph must contain $forkPlatform; got:\n$graph")
        }
        UPSTREAM_TVOS_COORDINATES.forEach { coordinate ->
            val (group, module, version) = coordinate.split(":")
            val umbrella = resolved.single { it.contains("$coordinate ") }
            assertFalse(umbrella.contains("-injected"), "$coordinate must not receive an injected variant: $umbrella")
            assertTrue(
                resolved.any { it.contains("$group:$module-tvosarm64:$version") },
                "$coordinate must resolve through its own official tvOS platform module; got:\n$graph"
            )
            val forkGroup = group.replace("org.jetbrains", "dev.sajidali")
            assertFalse(
                resolved.any { it.contains("$forkGroup:$module:") || it.contains("$forkGroup:$module-") },
                "no dev.sajidali node may appear for $coordinate; got:\n$graph"
            )
        }
    }

    private fun writeConsumerProject(
        projectDir: File,
        dependency: String,
        composeTvosConfig: String = """manifestUrl.set("")""",
        kotlinTargets: List<String> = listOf("tvosArm64", "tvosSimulatorArm64", "iosArm64"),
        extraDependencies: List<String> = emptyList()
    ) {
        projectDir.resolve("settings.gradle.kts").writeText(
            """
            pluginManagement {
                repositories {
                    maven { url = uri("${pluginRepo.toURI()}") }
                    gradlePluginPortal()
                    mavenCentral()
                }
            }

            plugins {
                id("dev.sajidali.compose-tvos") version "$pluginVersion"
            }

            composeTvos {
                verbose.set(true)
                ${composeTvosConfig.prependIndent("                ").trimStart()}
            }

            dependencyResolutionManagement {
                repositories {
                    maven {
                        url = uri("${fixtureRepo.url}")
                        metadataSources { gradleMetadata() }
                    }
                    mavenCentral()
                }
            }

            rootProject.name = "consumer"
            """.trimIndent()
        )

        projectDir.resolve("build.gradle.kts").writeText(
            """
            import org.gradle.api.artifacts.result.ResolvedComponentResult
            import org.gradle.api.artifacts.result.ResolvedDependencyResult
            import org.gradle.api.artifacts.result.UnresolvedDependencyResult

            plugins {
                kotlin("multiplatform") version "$KOTLIN_VERSION"
            }

            kotlin {
                ${kotlinTargets.joinToString("\n                ") { "$it()" }}

                sourceSets.commonMain.dependencies {
                    implementation("$dependency")
                    ${extraDependencies.joinToString("\n                    ") { "implementation(\"$it\")" }}
                }
            }

            // Configuration-cache-compatible resolution reporting: the target configuration
            // name and user.home are resolved at CONFIGURATION time (plain local values, not
            // read from `project`/`Task.project` inside `doLast`). The dependency graph itself
            // is captured via `resolutionResult.rootComponent` (a lazy `Provider`) instead of
            // the eager `ResolutionResult.allComponents`/`allDependencies`, and artifacts via
            // the `ArtifactCollection` reference itself (`config.incoming.artifacts`) rather
            // than its already-resolved `Set<ResolvedArtifactResult>` -- capturing either the
            // raw `Configuration` or a realized `Set<ResolvedArtifactResult>` in the task fails
            // configuration cache storage (`DefaultUnlockedConfiguration` /
            // `DefaultResolvedArtifactResult ... not supported`). The graph is walked manually
            // from the root to reproduce the previous `allComponents`/`allDependencies` semantics.
            tasks.register("resolveGraph") {
                val targetName = providers.gradleProperty("resolveTarget").get()
                // Finding 3 (review of task-20-report.md): a `resolveTarget` already naming a
                // full configuration (e.g. `metadataAppleMainCompileClasspath`, the shared
                // hierarchical source-set metadata path) is used as-is; every other native
                // target name keeps appending `CompileKlibraries` as before.
                val configName = if (targetName.startsWith("metadata")) targetName else "${'$'}{targetName}CompileKlibraries"
                val config = configurations.getByName(configName)
                val rootComponent = config.incoming.resolutionResult.rootComponent
                val artifactCollection = config.incoming.artifacts
                val userHome = System.getProperty("user.home")
                doLast {
                    println("USERHOME> ${'$'}userHome")

                    val allComponents = linkedSetOf<ResolvedComponentResult>()
                    fun walk(component: ResolvedComponentResult) {
                        if (!allComponents.add(component)) return
                        component.dependencies.forEach { d ->
                            if (d is UnresolvedDependencyResult) {
                                throw GradleException("UNRESOLVED: ${'$'}{d.attempted.displayName}: ${'$'}{d.failure}")
                            }
                            if (d is ResolvedDependencyResult) walk(d.selected)
                        }
                    }
                    walk(rootComponent.get())

                    allComponents.forEach { c ->
                        println("RESOLVED> ${'$'}{c.id.displayName} :: ${'$'}{c.variants.joinToString(",") { it.displayName }}")
                    }
                    artifactCollection.forEach { a ->
                        println("ARTIFACT> ${'$'}{a.id.componentIdentifier.displayName} :: ${'$'}{a.file.name}")
                    }
                }
            }
            """.trimIndent()
        )

        projectDir.resolve("gradle.properties").writeText(
            """
            systemProp.user.home=${fakeHome.absolutePath}
            org.gradle.jvmargs=-Xmx1g
            """.trimIndent()
        )
    }

    private fun runResolve(projectDir: File, target: String): BuildResult =
        GradleRunner.create()
            .withProjectDir(projectDir)
            .withTestKitDir(testKitDir)
            .withArguments("resolveGraph", "-PresolveTarget=$target", "--console=plain")
            .build()

    private fun BuildResult.resolvedLines(): List<String> =
        output.lineSequence().filter { it.startsWith("RESOLVED> ") }.toList()

    private fun BuildResult.artifactLines(): List<String> =
        output.lineSequence().filter { it.startsWith("ARTIFACT> ") }.toList()

    companion object {
        private const val KOTLIN_VERSION = "2.0.21"
        private const val COMPOSE_VERSION = "1.11.0"

        // Upstream-tvOS exclusion scenario. Synthetic versions (above every
        // UpstreamTvosModules floor) so the plugin's coordinate-keyed disk caches never mix
        // these fixtures with the real Central artifacts other test classes resolve.
        private const val UP_COMPOSE_VERSION = "1.12.1-uptvos"
        private const val UP_NAV_VERSION = "2.10.0-uptvos"
        private const val UP_LIFECYCLE_VERSION = "2.11.0-uptvos"
        private const val UP_SAVEDSTATE_VERSION = "1.4.0-uptvos"
        private const val UP_WINDOW_VERSION = "1.5.1-uptvos"

        /** Official modules with real tvOS leaves and, per the rule, no fork twin. */
        private val UPSTREAM_TVOS_COORDINATES = listOf(
            "org.jetbrains.compose.runtime:runtime:$UP_COMPOSE_VERSION",
            "org.jetbrains.compose.runtime:runtime-saveable:$UP_COMPOSE_VERSION",
            "org.jetbrains.androidx.navigation:navigation-common:$UP_NAV_VERSION",
            "org.jetbrains.androidx.navigation:navigation-runtime:$UP_NAV_VERSION",
            "org.jetbrains.androidx.lifecycle:lifecycle-viewmodel:$UP_LIFECYCLE_VERSION",
            "org.jetbrains.androidx.savedstate:savedstate:$UP_SAVEDSTATE_VERSION",
            "org.jetbrains.androidx.savedstate:savedstate-compose:$UP_SAVEDSTATE_VERSION",
            "org.jetbrains.androidx.window:window-core:$UP_WINDOW_VERSION"
        )

        /** A version with no fixture fork published at it — only reachable via mapping. */
        private const val UNMAPPED_VERSION = "9.9.9"

        /**
         * A version with only an upstream (iOS-only) umbrella published, never requested by
         * any other test — used to exercise a genuinely cold plugin discovery cache (both
         * on-disk and the shared daemon's in-memory `TvosVariantInjectionRule`/
         * `TvosVariantDiscovery` companion-object cache) under `--offline`.
         */
        private const val COLD_VERSION = "1.11.0-cold-offline"

        /**
         * Task 10b (Phase 4 blocker fix): a version at which the OFFICIAL umbrella already
         * ships a genuine tvosArm64 variant (mirroring the confirmed-live
         * `org.jetbrains.compose.animation:animation-core:1.12.0-beta01` shape) -- distinct from
         * [COMPOSE_VERSION] so it can't be confused with the "official has no tvOS" fixtures
         * the other 71 tests pin.
         */
        private const val RUNTIME_VERSION = "1.12.0-beta01"

        /**
         * Task 10e: a version at which the OFFICIAL umbrella already ships a genuine tvosArm64
         * variant, like [RUNTIME_VERSION] -- but, unlike [RUNTIME_VERSION], the fork publishes
         * NOTHING at all here (no `dev.sajidali.compose.animation:animation-core` counterpart is
         * published at this version below), reproducing the real "genuine fork gap, but the
         * official artifact already covers it" shape from task-10d-report.md's residual-19
         * analysis -- distinct from [RUNTIME_VERSION]'s "fork ALSO publishes it" shape, which
         * exercises the older (Task 10b) variant-level skip path instead of this fork-discovery-
         * EMPTY path.
         */
        private const val RUNTIME_NO_FORK_VERSION = "1.13.0-beta01"

        /**
         * Task 11 (dangling-metadata fix): a version at which the OFFICIAL umbrella advertises
         * a tvOS variant via `available-at`, but the target platform module that redirect
         * points at is NEVER ACTUALLY PUBLISHED anywhere in the fixture repo -- reproducing the
         * confirmed tivitime live defect (task-11-report.md): JetBrains' real
         * `lifecycle-viewmodel-compose:2.11.0-beta01` umbrella on Maven Central advertises
         * `tvosArm64`/`tvosSimulatorArm64` variants whose `available-at` target 404s on both
         * Central and the JetBrains dev repo. The fork DOES publish a genuine, working twin at
         * this same version (see [publishUmbrellaWithDanglingPlatforms] usage below) -- the
         * whole point of the fix is that resolution must fall through to it instead of failing
         * on the phantom org.jetbrains coordinate. Distinct from [RUNTIME_VERSION] (official
         * target genuinely exists) and [RUNTIME_NO_FORK_VERSION] (official has no available-at
         * redirect at all for the fork-less case) -- this is the third, previously-unhandled
         * shape: official ADVERTISES a redirect, but it points nowhere.
         */
        private const val DANGLING_VERSION = "2.11.0-beta01-dangling-test"

        /**
         * Finding 2 (review of task-20-report.md): like [DANGLING_VERSION] -- the official
         * umbrella's tvosArm64 `available-at` redirect is dangling -- but, unlike
         * [DANGLING_VERSION], deliberately publishes NO `dev.sajidali.compose.animation:animation-core`
         * twin at all, mirroring [RUNTIME_NO_FORK_VERSION]'s "fork publishes nothing" shape for
         * the dangling case instead of the genuinely-supported one. Pins that a dangling target
         * with no fork replacement is never poisoned into an unhelpful ambiguity-shaped failure.
         */
        private const val DANGLING_NO_FORK_VERSION = "2.11.0-beta02-dangling-no-fork-test"

        /**
         * Task 10d (Phase 4 closeout): an OLD, upstream-only (no dev.sajidali fork counterpart)
         * version of `org.jetbrains.compose.ui:ui`, numerically lower than [COMPOSE_VERSION] so
         * Gradle's own conflict resolution reliably picks [COMPOSE_VERSION] as the winner when
         * both are requested in the same graph -- the "conflict-resolution loser" shape gate (e)
         * of task-10c-report.md observed on the real demo build.
         */
        private const val OLD_LOSER_VERSION = "1.10.0"

        private val pluginRepo = File(requireNotNull(System.getProperty("functionalTest.pluginRepo")))
        private val pluginVersion = requireNotNull(System.getProperty("functionalTest.pluginVersion"))
        private val testKitDir = File(requireNotNull(System.getProperty("functionalTest.testKitDir")))

        /** Working area next to the shared TestKit home: build/functional-test/. */
        private val workRoot = testKitDir.parentFile

        private val fakeHome = workRoot.resolve("fake-home")
        private lateinit var fixtureRepo: FixtureRepo

        @JvmStatic
        @BeforeAll
        fun setUpSharedFixtures() {
            // The fake home deliberately persists across runs: a warm TestKit daemon may keep
            // the plugin's static in-memory discovery cache alive, in which case the disk
            // cache is legitimately not re-written. Wiping it here would flake the isolation
            // assertion. If FixtureRepo variant generation changes, run `./gradlew clean` (or
            // delete build/functional-test/fake-home) to drop stale discovery caches.
            fakeHome.mkdirs()

            // The fixture repo IS regenerated from scratch every run: deterministic content.
            val fixtureDir = workRoot.resolve("fixture-repo")
            fixtureDir.deleteRecursively()
            fixtureDir.mkdirs()

            fixtureRepo = FixtureRepo(fixtureDir).apply {
                // Upstream umbrella: iOS only, like the official artifact.
                publishUmbrellaWithPlatforms(
                    "org.jetbrains.compose.ui", "ui", COMPOSE_VERSION,
                    listOf(FixtureNativeTarget.IOS_ARM64)
                )
                // Fork umbrella + platform modules discovered by the plugin.
                publishUmbrellaWithPlatforms(
                    "dev.sajidali.compose.ui", "ui", COMPOSE_VERSION,
                    listOf(FixtureNativeTarget.TVOS_ARM64, FixtureNativeTarget.TVOS_SIMULATOR_ARM64)
                )
                // Umbrella at the unmapped version for the version-mapping scenarios; the
                // metadata rule fires on the requested module@version, so it must exist.
                publishUmbrellaWithPlatforms(
                    "org.jetbrains.compose.ui", "ui", UNMAPPED_VERSION,
                    listOf(FixtureNativeTarget.IOS_ARM64)
                )
                // Third-party pair for the additionalGroups scenario.
                publishUmbrellaWithPlatforms(
                    "com.example.tv", "widgets", COMPOSE_VERSION,
                    listOf(FixtureNativeTarget.IOS_ARM64)
                )
                publishUmbrellaWithPlatforms(
                    "dev.sajidali.example.tv", "widgets", COMPOSE_VERSION,
                    listOf(FixtureNativeTarget.TVOS_ARM64, FixtureNativeTarget.TVOS_SIMULATOR_ARM64)
                )
                // D14 redirect-coverage expansion: org.jetbrains.androidx.lifecycle is now a
                // default ComposeModules.ALL group. Upstream umbrella: iOS only.
                publishUmbrellaWithPlatforms(
                    "org.jetbrains.androidx.lifecycle", "lifecycle-runtime", COMPOSE_VERSION,
                    listOf(FixtureNativeTarget.IOS_ARM64)
                )
                // Fork umbrella + platform modules discovered by the plugin.
                publishUmbrellaWithPlatforms(
                    "dev.sajidali.androidx.lifecycle", "lifecycle-runtime", COMPOSE_VERSION,
                    listOf(FixtureNativeTarget.TVOS_ARM64, FixtureNativeTarget.TVOS_SIMULATOR_ARM64)
                )
                // Default explicit-target group redirect: androidx.tv -> dev.sajidali.androidx.tv,
                // covered by ComposeModules.EXPLICIT_GROUP_TARGETS (not ALL + mapGroupId, since
                // androidx.tv has no org.jetbrains substring). Upstream umbrella: iOS only.
                publishUmbrellaWithPlatforms(
                    "androidx.tv", "tv-material", COMPOSE_VERSION,
                    listOf(FixtureNativeTarget.IOS_ARM64)
                )
                // Fork umbrella + platform modules discovered by the plugin.
                publishUmbrellaWithPlatforms(
                    "dev.sajidali.androidx.tv", "tv-material", COMPOSE_VERSION,
                    listOf(FixtureNativeTarget.TVOS_ARM64, FixtureNativeTarget.TVOS_SIMULATOR_ARM64)
                )
                // Default explicit-target group redirect: io.insert-koin -> dev.sajidali.koin,
                // covered by ComposeModules.EXPLICIT_GROUP_TARGETS (not ALL + mapGroupId, since
                // io.insert-koin has no org.jetbrains substring). Upstream umbrella: iOS only.
                publishUmbrellaWithPlatforms(
                    "io.insert-koin", "koin-core", COMPOSE_VERSION,
                    listOf(FixtureNativeTarget.IOS_ARM64)
                )
                // Fork umbrella + platform modules discovered by the plugin.
                publishUmbrellaWithPlatforms(
                    "dev.sajidali.koin", "koin-core", COMPOSE_VERSION,
                    listOf(FixtureNativeTarget.TVOS_ARM64, FixtureNativeTarget.TVOS_SIMULATOR_ARM64)
                )
                // Cold-offline scenario: upstream-only (iOS-only), deliberately no fork
                // counterpart published — --offline discovery must never reach the network
                // to find out either way, so its absence is irrelevant to what's being tested.
                publishUmbrellaWithPlatforms(
                    "org.jetbrains.compose.ui", "ui", COLD_VERSION,
                    listOf(FixtureNativeTarget.IOS_ARM64)
                )
                // Task 10d: an old, upstream-only (no fork) version of ui, used purely as a
                // losing conflict-resolution candidate alongside COMPOSE_VERSION in the same
                // graph -- never resolved/injected itself, only ever seen by the metadata rule.
                publishUmbrellaWithPlatforms(
                    "org.jetbrains.compose.ui", "ui", OLD_LOSER_VERSION,
                    listOf(FixtureNativeTarget.IOS_ARM64)
                )
                // Task 10b: official umbrella that ALREADY ships a real tvosArm64 variant
                // (mirrors the confirmed-live org.jetbrains.compose.animation:animation-core shape) --
                // the pre-fix ambiguity reproduction. Its own `runtime-tvosarm64` platform
                // module is published by this same call (available-at target).
                publishUmbrellaWithPlatforms(
                    "org.jetbrains.compose.animation", "animation-core", RUNTIME_VERSION,
                    listOf(FixtureNativeTarget.TVOS_ARM64)
                )
                // Fork umbrella + platform module ALSO published at the same target -- the
                // exact collision TvosVariantInjectionRule must now skip rather than inject.
                publishUmbrellaWithPlatforms(
                    "dev.sajidali.compose.animation", "animation-core", RUNTIME_VERSION,
                    listOf(FixtureNativeTarget.TVOS_ARM64)
                )
                // Task 10e: official umbrella that ALSO already ships a real tvosArm64 variant
                // -- but, deliberately, NO "dev.sajidali.compose.animation:animation-core" counterpart is
                // published at RUNTIME_NO_FORK_VERSION at all (contrast with RUNTIME_VERSION
                // just above, which publishes both). Reproduces the empty-fork-discovery,
                // official-already-covers-it shape.
                publishUmbrellaWithPlatforms(
                    "org.jetbrains.compose.animation", "animation-core", RUNTIME_NO_FORK_VERSION,
                    listOf(FixtureNativeTarget.TVOS_ARM64)
                )
                // Task 11: official umbrella that ADVERTISES a tvosArm64 available-at variant,
                // but the target platform module it redirects to is never actually published
                // anywhere -- dangling metadata. Deliberately uses publishUmbrellaWithDanglingPlatforms
                // (not publishUmbrellaWithPlatforms) so no "animation-core-tvosarm64" module exists at
                // DANGLING_VERSION under org.jetbrains.compose.animation.
                publishUmbrellaWithDanglingPlatforms(
                    "org.jetbrains.compose.animation", "animation-core", DANGLING_VERSION,
                    listOf(FixtureNativeTarget.TVOS_ARM64)
                )
                // Fork twin: a genuine, fully-working umbrella + platform module at the same
                // version -- this is what resolution must fall through to once the official
                // advertisement above is confirmed dangling.
                publishUmbrellaWithPlatforms(
                    "dev.sajidali.compose.animation", "animation-core", DANGLING_VERSION,
                    listOf(FixtureNativeTarget.TVOS_ARM64)
                )
                // Upstream-tvOS exclusion scenario: official modules with real tvOS leaves and
                // NO fork twin, plus iOS-only official ui/foundation/navigation-compose whose fork
                // twins' platform modules depend on fork umbrellas of the excluded modules.
                val allTargets = listOf(
                    FixtureNativeTarget.TVOS_ARM64, FixtureNativeTarget.TVOS_SIMULATOR_ARM64, FixtureNativeTarget.IOS_ARM64
                )
                UPSTREAM_TVOS_COORDINATES.forEach { coordinate ->
                    val (g, m, v) = coordinate.split(":")
                    publishUmbrellaWithPlatforms(g, m, v, allTargets)
                }
                val forkTvos = listOf(FixtureNativeTarget.TVOS_ARM64, FixtureNativeTarget.TVOS_SIMULATOR_ARM64)
                // Target of the ignored additionalArtifacts entry: real tvOS variants, so a
                // (wrongly) honored entry would show up in the graph.
                publishUmbrellaWithPlatforms("com.example.custom", "runtime", UP_COMPOSE_VERSION, forkTvos)
                listOf(
                    "org.jetbrains.compose.ui:ui:$UP_COMPOSE_VERSION",
                    "org.jetbrains.compose.foundation:foundation:$UP_COMPOSE_VERSION",
                    "org.jetbrains.androidx.navigation:navigation-compose:$UP_NAV_VERSION"
                ).forEach { coordinate ->
                    val (g, m, v) = coordinate.split(":")
                    publishUmbrellaWithPlatforms(g, m, v, listOf(FixtureNativeTarget.IOS_ARM64))
                }
                publishUmbrellaWithPlatforms(
                    "dev.sajidali.compose.ui", "ui", UP_COMPOSE_VERSION, forkTvos,
                    platformDependencies = listOf(
                        "dev.sajidali.compose.runtime:runtime:$UP_COMPOSE_VERSION",
                        "dev.sajidali.compose.runtime:runtime-saveable:$UP_COMPOSE_VERSION"
                    )
                )
                publishUmbrellaWithPlatforms(
                    "dev.sajidali.compose.foundation", "foundation", UP_COMPOSE_VERSION, forkTvos,
                    platformDependencies = listOf(
                        "dev.sajidali.compose.ui:ui:$UP_COMPOSE_VERSION",
                        "dev.sajidali.androidx.window:window-core:$UP_WINDOW_VERSION"
                    )
                )
                publishUmbrellaWithPlatforms(
                    "dev.sajidali.androidx.navigation", "navigation-compose", UP_NAV_VERSION, forkTvos,
                    platformDependencies = listOf(
                        "dev.sajidali.androidx.navigation:navigation-runtime:$UP_NAV_VERSION",
                        "dev.sajidali.androidx.lifecycle:lifecycle-viewmodel:$UP_LIFECYCLE_VERSION",
                        "dev.sajidali.androidx.savedstate:savedstate-compose:$UP_SAVEDSTATE_VERSION",
                        "dev.sajidali.compose.foundation:foundation:$UP_COMPOSE_VERSION"
                    )
                )
                // Finding 2 (review of task-20-report.md): dangling official advertisement,
                // like DANGLING_VERSION above, but deliberately NO fork twin published at all --
                // fork discovery for this coordinate must come back genuinely empty.
                publishUmbrellaWithDanglingPlatforms(
                    "org.jetbrains.compose.animation", "animation-core", DANGLING_NO_FORK_VERSION,
                    listOf(FixtureNativeTarget.TVOS_ARM64)
                )
            }
        }
    }
}

/**
 * Task 9b (defect D13) functional tests: `org.jetbrains.compose` plugin-marker interception.
 *
 * Most of these assert at RESOLUTION level rather than successful plugin application: the
 * consumer project's build script requests `id("org.jetbrains.compose") version "<distinctive
 * version>"` and the build is asserted to `buildAndFail()` with the FAILURE MESSAGE naming
 * the expected `dev.sajidali.compose:compose-gradle-plugin:<version>` coordinate -- proof
 * that `useModule` fired with exactly the right substituted coordinate and version, entirely
 * without needing a real, compiled `Plugin<Project>` class published at that coordinate (see
 * task-9b-report.md for why building a fake jar with a real compiled plugin class was
 * rejected as needlessly heavy for this).
 *
 * The last test in this class goes one step further with a REAL (but deliberately
 * non-functional, no compiled class) jar published at the exact substituted coordinate, to
 * additionally prove that Gradle's plugin resolution machinery actually FETCHES the
 * substituted artifact (not just that the coordinate string was constructed correctly).
 */
class ComposePluginInterceptionFunctionalTest {

    @Test
    fun `org_jetbrains_compose plugin request is substituted to the tvOS fork by default`(
        @TempDir projectDir: File
    ) {
        writeComposePluginConsumer(projectDir, requestedVersion = "9.9.9")

        val result = GradleRunner.create()
            .withProjectDir(projectDir)
            .withTestKitDir(testKitDir)
            .withArguments("help", "--console=plain")
            .buildAndFail()

        assertTrue(
            result.output.contains("dev.sajidali.compose:compose-gradle-plugin:9.9.9"),
            "default interception must substitute org.jetbrains.compose to the fork coordinate " +
                "at the requested version; got:\n${result.output}"
        )
    }

    @Test
    fun `interceptComposeGradlePlugin false leaves org_jetbrains_compose resolving normally`(
        @TempDir projectDir: File
    ) {
        writeComposePluginConsumer(
            projectDir,
            requestedVersion = "9.9.9",
            composeTvosConfig = """
                manifestUrl.set("")
                interceptComposeGradlePlugin.set(false)
            """.trimIndent()
        )

        val result = GradleRunner.create()
            .withProjectDir(projectDir)
            .withTestKitDir(testKitDir)
            .withArguments("help", "--console=plain")
            .buildAndFail()

        assertFalse(
            result.output.contains("dev.sajidali.compose"),
            "opt-out must never mention the fork coordinate; the failure must be against " +
                "normal (portal/Central) org.jetbrains.compose resolution instead; got:\n${result.output}"
        )
    }

    @Test
    fun `composeGradlePluginVersion extension override wins over the requested version`(
        @TempDir projectDir: File
    ) {
        writeComposePluginConsumer(
            projectDir,
            requestedVersion = "9.9.9",
            composeTvosConfig = """
                manifestUrl.set("")
                composeGradlePluginVersion.set("8.8.8")
            """.trimIndent()
        )

        val result = GradleRunner.create()
            .withProjectDir(projectDir)
            .withTestKitDir(testKitDir)
            .withArguments("help", "--console=plain")
            .buildAndFail()

        assertTrue(
            result.output.contains("dev.sajidali.compose:compose-gradle-plugin:8.8.8"),
            "extension override must win over the requested plugin version (9.9.9); got:\n${result.output}"
        )
    }

    @Test
    fun `manifest gradlePlugin field wins over the requested version when no extension override is set`(
        @TempDir projectDir: File
    ) {
        val manifest = """{"schema": 2, "mappings": {}, "gradlePlugin": "7.7.7"}"""
        withManifestServer(manifest) { manifestUrl, hits ->
            writeComposePluginConsumer(
                projectDir,
                requestedVersion = "9.9.9",
                composeTvosConfig = """manifestUrl.set("$manifestUrl")"""
            )

            val result = GradleRunner.create()
                .withProjectDir(projectDir)
                .withTestKitDir(testKitDir)
                .withArguments("help", "--console=plain")
                .buildAndFail()

            assertTrue(
                result.output.contains("dev.sajidali.compose:compose-gradle-plugin:7.7.7"),
                "manifest gradlePlugin field must win over the requested version (9.9.9) when " +
                    "no extension override is set; got:\n${result.output}"
            )
            assertTrue(hits.get() >= 1, "the consumer build must have fetched the manifest from the local server")
        }
    }

    @Test
    fun `a real artifact published at the substituted coordinate is actually fetched by Gradle`(
        @TempDir projectDir: File,
        @TempDir fakeRepoDir: File
    ) {
        // A REAL (but deliberately non-functional) jar at the exact substituted coordinate:
        // Gradle's plugin resolution reads META-INF/gradle-plugins/org.jetbrains.compose.properties
        // out of whatever jar useModule pointed it at, then tries to load the class named
        // there. Pointing it at a class that doesn't exist means the build still fails --
        // but at CLASS LOADING, strictly later than artifact/module resolution, proving the
        // real jar bytes were actually fetched over a real (file://) repository lookup rather
        // than merely asserting on the constructed coordinate string.
        val fakeVersion = "9.9.9-fake"
        writeFakeGradlePluginArtifact(
            repoDir = fakeRepoDir,
            group = "dev.sajidali.compose",
            artifact = "compose-gradle-plugin",
            version = fakeVersion,
            markerPluginId = "org.jetbrains.compose",
            implementationClass = "does.not.Exist"
        )
        writeComposePluginConsumer(
            projectDir,
            requestedVersion = fakeVersion,
            extraPluginRepositoryUrl = fakeRepoDir.toURI().toString()
        )

        val result = GradleRunner.create()
            .withProjectDir(projectDir)
            .withTestKitDir(testKitDir)
            .withArguments("help", "--console=plain")
            .buildAndFail()

        assertFalse(
            result.output.contains("Could not find dev.sajidali.compose:compose-gradle-plugin"),
            "a REAL artifact published at the substituted coordinate must resolve -- the " +
                "failure must move past artifact/module resolution; got:\n${result.output}"
        )
        assertTrue(
            result.output.contains("does.not.Exist"),
            "must fail while loading the (deliberately missing) implementation class named in " +
                "the real jar's marker properties file, proving that file was actually read " +
                "from a genuinely-fetched artifact; got:\n${result.output}"
        )
    }

    // -- consumer project scaffolding ----------------------------------------------------

    private fun writeComposePluginConsumer(
        projectDir: File,
        requestedVersion: String,
        composeTvosConfig: String = """manifestUrl.set("")""",
        extraPluginRepositoryUrl: String? = null
    ) {
        projectDir.resolve("settings.gradle.kts").writeText(
            """
            pluginManagement {
                repositories {
                    maven { url = uri("${pluginRepo.toURI()}") }
                    ${if (extraPluginRepositoryUrl != null) """maven { url = uri("$extraPluginRepositoryUrl") }""" else ""}
                    gradlePluginPortal()
                    mavenCentral()
                }
            }

            plugins {
                id("dev.sajidali.compose-tvos") version "$pluginVersion"
            }

            composeTvos {
                verbose.set(true)
                ${composeTvosConfig.prependIndent("                ").trimStart()}
            }

            rootProject.name = "compose-plugin-consumer"
            """.trimIndent()
        )

        projectDir.resolve("build.gradle.kts").writeText(
            """
            plugins {
                id("org.jetbrains.compose") version "$requestedVersion"
            }
            """.trimIndent()
        )

        projectDir.resolve("gradle.properties").writeText("org.gradle.jvmargs=-Xmx1g")
    }

    /**
     * Writes a REAL (resolvable) but deliberately non-functional Gradle plugin jar: a POM
     * plus a jar containing only `META-INF/gradle-plugins/<markerPluginId>.properties`
     * (pointing at a class that doesn't exist) -- no compiled `Plugin<Project>` class. See
     * this class's KDoc for why a fully-functional fake plugin isn't needed.
     */
    private fun writeFakeGradlePluginArtifact(
        repoDir: File,
        group: String,
        artifact: String,
        version: String,
        markerPluginId: String,
        implementationClass: String
    ) {
        val moduleDir = File(repoDir, "${group.replace('.', '/')}/$artifact/$version").apply { mkdirs() }
        moduleDir.resolve("$artifact-$version.pom").writeText(
            """
            <?xml version="1.0" encoding="UTF-8"?>
            <project xmlns="http://maven.apache.org/POM/4.0.0">
                <modelVersion>4.0.0</modelVersion>
                <groupId>$group</groupId>
                <artifactId>$artifact</artifactId>
                <version>$version</version>
                <packaging>jar</packaging>
            </project>
            """.trimIndent()
        )
        val jarFile = moduleDir.resolve("$artifact-$version.jar")
        java.util.zip.ZipOutputStream(jarFile.outputStream()).use { zos ->
            zos.putNextEntry(java.util.zip.ZipEntry("META-INF/gradle-plugins/$markerPluginId.properties"))
            zos.write("implementation-class=$implementationClass\n".toByteArray())
            zos.closeEntry()
        }
    }

    companion object {
        private val pluginRepo = File(requireNotNull(System.getProperty("functionalTest.pluginRepo")))
        private val pluginVersion = requireNotNull(System.getProperty("functionalTest.pluginVersion"))
        private val testKitDir = File(requireNotNull(System.getProperty("functionalTest.testKitDir")))
    }
}

/**
 * Task 9b review fix: `pluginManagement.repositories` gradlePluginPortal() fallback preservation.
 *
 * What this proves: Gradle's own plugin resolution machinery only falls back to
 * `gradlePluginPortal()` when `settings.pluginManagement.repositories` is still EMPTY at the
 * point a plugin needs resolving. Before this fix, the settings plugin's `apply()`
 * unconditionally appended `mavenCentral()`/`mavenLocal()` to that handler -- turning an
 * initially-empty handler non-empty and silently disabling the portal fallback for every
 * OTHER, unrelated plugin the consumer's build later requests.
 *
 * Reproducing the exact README scenario (a bare `plugins { id("dev.sajidali.compose-tvos")
 * version "x.x.x" }` with NO `pluginManagement.repositories` block at all) is not directly
 * possible in this harness: our own plugin-under-test is only published to the local
 * `functionalTestRepo` (never the real Gradle Plugin Portal), and `GradleRunner.
 * withPluginClasspath()` does not inject into settings scripts (see the functional-test
 * wiring comment in build.gradle.kts) -- so declaring `pluginManagement.repositories` with at
 * least our own plugin's coordinate is otherwise unavoidable, which makes the handler
 * non-empty before our `apply()` ever runs and would mask this exact defect again.
 *
 * Instead, the consumer's `pluginManagement` block resolves our plugin-under-test via
 * `includeBuild(...)` against a tiny generated included build (below) that depends on the
 * already-published `functionalTestRepo` artifact and re-exposes it as a Gradle plugin --
 * `includeBuild` participates in plugin resolution WITHOUT ever touching
 * `pluginManagement.repositories`, so that handler is genuinely, verifiably empty the moment
 * our settings plugin's `apply()` runs, exactly matching the real README scenario's observable
 * state at that point, even though the resolution mechanism differs (`includeBuild` vs. the
 * real Gradle Plugin Portal). The consumer's build script then requests a second, unrelated,
 * nonexistent plugin id that can only ever be found (if at all) via the portal; the assertion
 * is on the FAILURE MESSAGE of that second request naming "Gradle Central Plugin Repository"
 * among the searched sources -- proof the portal fallback is still wired up after our own
 * repositories were appended.
 */
class PluginPortalFallbackFunctionalTest {

    @Test
    fun `an unrelated portal-hosted plugin request still consults the Gradle Plugin Portal when the consumer declared no pluginManagement repositories`(
        @TempDir projectDir: File,
        @TempDir includeBuildDir: File
    ) {
        writeIncludeBuildPluginProject(includeBuildDir)
        writeEmptyRepositoriesConsumer(projectDir, includeBuildDir)

        val result = GradleRunner.create()
            .withProjectDir(projectDir)
            .withTestKitDir(testKitDir)
            .withArguments("help", "--console=plain")
            .buildAndFail()

        assertTrue(
            result.output.contains(UNRESOLVABLE_PLUGIN_ID),
            "the build must fail while trying to resolve the unrelated, nonexistent plugin " +
                "request; got:\n${result.output}"
        )
        assertTrue(
            result.output.contains("Gradle Central Plugin Repository"),
            "with pluginManagement.repositories empty at our apply() time, the Gradle Plugin " +
                "Portal fallback must still be consulted for this later, unrelated plugin " +
                "request -- before the fix, our unconditional mavenCentral()/mavenLocal() " +
                "append made the handler non-empty and silently dropped the portal from the " +
                "search, so this failure would only ever mention MavenRepo/MavenLocal; " +
                "got:\n${result.output}"
        )
    }

    // -- consumer / included-build plugin-under-test scaffolding -------------------------

    private fun writeIncludeBuildPluginProject(dir: File) {
        dir.resolve("settings.gradle.kts").writeText(
            """
            rootProject.name = "compose-tvos-plugin-includebuild"
            """.trimIndent()
        )
        // `java-gradle-plugin`'s jar validation requires the implementation class to be
        // physically present INSIDE the produced jar -- a plain `dependencies { implementation
        // ... }` reference to the already-published functionalTestRepo artifact is NOT enough:
        // Gradle instead falls back to trying to resolve that dependency coordinate itself as a
        // *plugin marker* through the ordinary pluginManagement.repositories/portal route,
        // defeating the whole point of this included build. So the plugin's already-compiled
        // classes are unpacked straight out of the already-published jar into
        // `src/main/resources`, which `java-gradle-plugin` bundles as-is, no recompilation
        // needed; only its two real runtime dependencies (kotlin-stdlib, kotlinx-serialization-
        // json) are declared normally, resolved from mavenCentral() -- this project's OWN
        // top-level `repositories {}` block, entirely unrelated to the consuming settings
        // script's `pluginManagement.repositories`.
        val resourcesDir = File(dir, "src/main/resources").apply { mkdirs() }
        val pluginJar = File(pluginRepo, "dev/sajidali/compose-tvos/$pluginVersion/compose-tvos-$pluginVersion.jar")
        java.util.zip.ZipFile(pluginJar).use { zip ->
            zip.entries().asSequence()
                .filterNot { it.isDirectory || it.name.startsWith("META-INF/gradle-plugins/") }
                .forEach { entry ->
                    val outFile = File(resourcesDir, entry.name)
                    outFile.parentFile.mkdirs()
                    zip.getInputStream(entry).use { input -> outFile.outputStream().use { input.copyTo(it) } }
                }
        }

        dir.resolve("build.gradle.kts").writeText(
            """
            plugins {
                `java-gradle-plugin`
            }

            repositories {
                mavenCentral()
            }

            dependencies {
                implementation("org.jetbrains.kotlin:kotlin-stdlib:$KOTLIN_VERSION")
                implementation("org.jetbrains.kotlinx:kotlinx-serialization-json:$KOTLINX_SERIALIZATION_VERSION")
            }

            gradlePlugin {
                plugins {
                    create("composeTvosSettings") {
                        id = "dev.sajidali.compose-tvos"
                        implementationClass = "dev.sajidali.compose.tvos.ComposeTvosRedirectSettingsPlugin"
                    }
                }
            }
            """.trimIndent()
        )
    }

    private fun writeEmptyRepositoriesConsumer(projectDir: File, includeBuildDir: File) {
        // Deliberately no `repositories {}` block anywhere inside `pluginManagement`: this is
        // the README scenario, and `settings.pluginManagement.repositories` is genuinely empty
        // right up until our settings plugin's `apply()` runs.
        projectDir.resolve("settings.gradle.kts").writeText(
            """
            pluginManagement {
                includeBuild("${includeBuildDir.absolutePath}")
            }

            plugins {
                id("dev.sajidali.compose-tvos")
            }

            composeTvos {
                manifestUrl.set("")
            }

            rootProject.name = "empty-plugin-management-repositories-consumer"
            """.trimIndent()
        )

        // A second, unrelated plugin request that exists nowhere -- neither the included
        // build nor any real repository -- so its failure is purely about which SOURCES got
        // searched, never about our own substituted org.jetbrains.compose coordinate.
        projectDir.resolve("build.gradle.kts").writeText(
            """
            plugins {
                id("$UNRESOLVABLE_PLUGIN_ID") version "0.0.1-does-not-exist"
            }
            """.trimIndent()
        )

        projectDir.resolve("gradle.properties").writeText("org.gradle.jvmargs=-Xmx1g")
    }

    companion object {
        private const val UNRESOLVABLE_PLUGIN_ID = "dev.sajidali.compose.tvos.test.portal.fallback.nonexistent"
        private const val KOTLIN_VERSION = "2.0.21"
        private const val KOTLINX_SERIALIZATION_VERSION = "1.7.3"

        private val pluginRepo = File(requireNotNull(System.getProperty("functionalTest.pluginRepo")))
        private val pluginVersion = requireNotNull(System.getProperty("functionalTest.pluginVersion"))
        private val testKitDir = File(requireNotNull(System.getProperty("functionalTest.testKitDir")))
    }
}

/**
 * Direct tests for [VersionManifestLoader.load] against a local JDK [HttpServer]:
 * fetch, TTL caching, forced refresh, stale-cache fallback and the no-cache failure path.
 *
 * Kept in this file (same package gives access to the internal loader); the loader is a
 * self-contained unit with an explicit `cacheDir`, so no TestKit build is needed here.
 */
class VersionManifestLoaderHttpTest {

    private val manifestBody =
        """{"schema": 1, "mappings": {"org.jetbrains.compose.material3:1.10.*": "1.10.0-alpha05"}}"""

    private val expectedMappings =
        mapOf("org.jetbrains.compose.material3:1.10.*" to "1.10.0-alpha05")

    @Test
    fun `fresh fetch parses the manifest and writes the disk cache`(@TempDir cacheDir: File) {
        withManifestServer(manifestBody) { url, hits ->
            val mappings = VersionManifestLoader.load(url, cacheDir, refreshDependencies = false)

            assertEquals(expectedMappings, mappings)
            assertEquals(1, hits.get())
            assertEquals(1, manifestCacheFiles(cacheDir).size, "one cache file expected")
        }
    }

    @Test
    fun `fresh cache is served without a second HTTP request`(@TempDir cacheDir: File) {
        withManifestServer(manifestBody) { url, hits ->
            VersionManifestLoader.load(url, cacheDir, refreshDependencies = false)
            val second = VersionManifestLoader.load(url, cacheDir, refreshDependencies = false)

            assertEquals(expectedMappings, second)
            assertEquals(1, hits.get(), "TTL-fresh cache must prevent a second fetch")
        }
    }

    @Test
    fun `refreshDependencies forces a refetch despite a fresh cache`(@TempDir cacheDir: File) {
        withManifestServer(manifestBody) { url, hits ->
            VersionManifestLoader.load(url, cacheDir, refreshDependencies = false)
            val second = VersionManifestLoader.load(url, cacheDir, refreshDependencies = true)

            assertEquals(expectedMappings, second)
            assertEquals(2, hits.get(), "--refresh-dependencies must bypass the fresh cache")
        }
    }

    @Test
    fun `stale cache is used when the server is unreachable`(@TempDir cacheDir: File) {
        var url = ""
        withManifestServer(manifestBody) { serverUrl, _ ->
            url = serverUrl
            VersionManifestLoader.load(serverUrl, cacheDir, refreshDependencies = false)
        } // server stopped here

        val cacheFile = manifestCacheFiles(cacheDir).single()
        val twentyFiveHoursAgo = System.currentTimeMillis() - 25L * 60 * 60 * 1000
        assertTrue(cacheFile.setLastModified(twentyFiveHoursAgo), "failed to age cache file")

        val mappings = VersionManifestLoader.load(url, cacheDir, refreshDependencies = false)
        assertEquals(expectedMappings, mappings, "stale cache must be served when the network is down")
    }

    @Test
    fun `unreachable server with no cache yields empty mappings`(@TempDir cacheDir: File) {
        var url = ""
        withManifestServer(manifestBody) { serverUrl, _ -> url = serverUrl } // stopped, never fetched

        val mappings = VersionManifestLoader.load(url, cacheDir, refreshDependencies = false)
        assertTrue(mappings.isEmpty(), "no cache + no network must degrade to an empty map")
    }

    @Test
    fun `offline with a fresh cache returns cached mappings without a network request`(@TempDir cacheDir: File) {
        withManifestServer(manifestBody) { url, hits ->
            VersionManifestLoader.load(url, cacheDir, refreshDependencies = false)
            val hitsAfterWarm = hits.get()

            val mappings = VersionManifestLoader.load(url, cacheDir, refreshDependencies = false, offline = true)

            assertEquals(expectedMappings, mappings, "offline load must serve the fresh disk cache")
            assertEquals(hitsAfterWarm, hits.get(), "offline load must not perform a network request")
        }
    }

    @Test
    fun `offline with a stale cache still serves the stale mappings without a network request`(@TempDir cacheDir: File) {
        withManifestServer(manifestBody) { url, hits ->
            VersionManifestLoader.load(url, cacheDir, refreshDependencies = false)
            val cacheFile = manifestCacheFiles(cacheDir).single()
            val twentyFiveHoursAgo = System.currentTimeMillis() - 25L * 60 * 60 * 1000
            assertTrue(cacheFile.setLastModified(twentyFiveHoursAgo), "failed to age cache file")

            val hitsBeforeOffline = hits.get()
            val mappings = VersionManifestLoader.load(url, cacheDir, refreshDependencies = false, offline = true)

            assertEquals(
                expectedMappings, mappings,
                "offline load must serve whatever cache exists, stale or not -- offline never fetches"
            )
            assertEquals(
                hitsBeforeOffline, hits.get(),
                "offline load must not perform a network request even with a stale cache"
            )
        }
    }

    @Test
    fun `offline with no cache degrades to empty mappings without a network request`(@TempDir cacheDir: File) {
        withManifestServer(manifestBody) { url, hits ->
            val mappings = VersionManifestLoader.load(url, cacheDir, refreshDependencies = false, offline = true)

            assertTrue(mappings.isEmpty(), "no cache + offline must degrade to the same-version convention (empty mappings)")
            assertEquals(0, hits.get(), "offline load must never contact the server")
        }
    }

    private fun manifestCacheFiles(cacheDir: File): List<File> =
        cacheDir.resolve("compose-tvos-redirect-cache-v4/version-manifest")
            .listFiles()?.toList().orEmpty()
}

/**
 * Serves [body] at `/manifest.json` on an ephemeral localhost port, counting requests.
 * The server is always stopped afterwards, so URLs captured inside the block can be
 * reused to exercise "server down" paths.
 */
private fun withManifestServer(body: String, block: (url: String, hits: AtomicInteger) -> Unit) {
    val server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
    val hits = AtomicInteger()
    server.createContext("/manifest.json") { exchange ->
        hits.incrementAndGet()
        val bytes = body.toByteArray()
        exchange.sendResponseHeaders(200, bytes.size.toLong())
        exchange.responseBody.use { it.write(bytes) }
    }
    server.start()
    try {
        block("http://127.0.0.1:${server.address.port}/manifest.json", hits)
    } finally {
        server.stop(0)
    }
}

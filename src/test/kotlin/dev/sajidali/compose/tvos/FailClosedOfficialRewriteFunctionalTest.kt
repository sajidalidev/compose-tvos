package dev.sajidali.compose.tvos

import org.gradle.testkit.runner.BuildResult
import org.gradle.testkit.runner.GradleRunner
import org.junit.jupiter.api.Assumptions
import org.junit.jupiter.api.io.TempDir
import java.io.File
import java.net.InetSocketAddress
import java.net.Socket
import kotlin.test.Test
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/**
 * D7 (1.4.2) regression tests for [TvosVariantInjectionRule.mapForkDependenciesToOfficial]
 * failing CLOSED: a fork tvOS platform module's dependency edge onto a fork umbrella is rewritten
 * to the official umbrella only on a repository-CONFIRMED existence verdict, never on an
 * inconclusive one.
 *
 * Like [GranularMetadataVisibilityFunctionalTest], these tests need the REAL published
 * coordinates (Maven Central), not the synthetic fixture repo: the bug reproduces on the genuine
 * `dev.sajidali.compose.ui:ui-tvosarm64:1.12.0` metadata, whose dependency on
 * `dev.sajidali.androidx.navigationevent:navigationevent-compose:1.1.1` has NO official twin
 * (JetBrains never published `navigationevent-compose:1.1.1`). They only resolve a dependency
 * graph (the `resolveGraph` task, same shape as [ComposeTvosFunctionalTest]'s), never compile,
 * so no Kotlin/Native distribution is needed. Each test is skipped (JUnit assumption) when Maven
 * Central is not reachable.
 *
 * Cache isolation: the plugin's disk caches live under the Gradle user home, which TestKit
 * points at the shared `build/functional-test/testkit` directory. Existence verdicts are keyed
 * by repository-list fingerprint (D7), and each unreachable-repository test uses a UNIQUE
 * unreachable URL (`http://127.0.0.1:1/m2-<nonce>`), so it never sees a verdict, an in-memory
 * edge decision, or a Gradle-cached `@CacheableRule` result produced by any earlier run;
 * `Unknown` verdicts are never cached at all. On top of that, `.exists` cache files are wiped
 * before each such run so the assertion is not accidentally satisfied by a stale cache.
 */
class FailClosedOfficialRewriteFunctionalTest {

    @Test
    fun `an unreachable repository leaves the fork edge unmapped instead of rewriting to an unpublished official coordinate`(
        @TempDir projectDir: File
    ) {
        assumeMavenCentralReachable()
        clearExistenceCache()
        writeConsumerProject(projectDir, repositoryUrl = unreachableRepositoryUrl())

        val result = runResolve(projectDir)

        assertFailClosed(result)
    }

    @Test
    fun `--offline with no cached existence verdict leaves the fork edge unmapped and names it`(
        @TempDir projectDir: File
    ) {
        assumeMavenCentralReachable()
        clearExistenceCache()
        writeConsumerProject(projectDir, repositoryUrl = unreachableRepositoryUrl())

        // Warm run: Gradle's own module cache must hold every coordinate the offline run needs
        // (the fork edge included); the plugin never caches the inconclusive verdict, so the
        // offline run below starts with nothing cached for the unpublished official twin.
        assertFailClosed(runResolve(projectDir))

        val offline = runResolve(projectDir, "--offline")

        assertFailClosed(offline)
        assertTrue(
            offline.output.contains("offline and no cached existence verdict"),
            "the offline diagnostic must say why the edge was left as is; got:\n${offline.output}"
        )
    }

    @Test
    fun `with reachable repositories a fork edge whose official twin exists is still rewritten to the official umbrella`(
        @TempDir projectDir: File
    ) {
        assumeMavenCentralReachable()
        writeConsumerProject(projectDir, repositoryUrl = null)

        val result = runResolve(projectDir)
        val resolved = result.resolvedLines()

        assertTrue(
            resolved.any { it.contains("org.jetbrains.compose.ui:ui-backhandler:$COMPOSE_VERSION") },
            "the 1.4.0 rewrite must still map ui-backhandler back to its official umbrella; got:\n${resolved.joinToString("\n")}"
        )
        assertFalse(
            resolved.any { it.contains("dev.sajidali.compose.ui:ui-backhandler:$COMPOSE_VERSION ") },
            "the fork umbrella must not remain in the graph once rewritten; got:\n${resolved.joinToString("\n")}"
        )
        assertTrue(
            resolved.any { it.contains("dev.sajidali.compose.ui:ui-backhandler-tvosarm64:$COMPOSE_VERSION") },
            "the official umbrella must resolve through its injected variant to the fork platform module; got:\n${resolved.joinToString("\n")}"
        )
        assertFalse(
            resolved.any { it.contains(UNPUBLISHED_OFFICIAL) },
            "a confirmed-absent official coordinate must never enter the graph; got:\n${resolved.joinToString("\n")}"
        )
        assertFalse(
            result.output.contains(UNMAPPED_WARN_MARKER),
            "a confirmed absence is silent, not an inconclusive-edge WARN; got:\n${result.output}"
        )
    }

    @Test
    fun `modules JetBrains ships for tvOS stay on org_jetbrains in a real Compose 1_12 graph`(
        @TempDir projectDir: File
    ) {
        assumeMavenCentralReachable()
        writeConsumerProject(
            projectDir,
            repositoryUrl = null,
            extraDependencies = listOf(
                "org.jetbrains.compose.runtime:runtime:1.12.1",
                "org.jetbrains.androidx.navigation:navigation-compose:2.10.0-alpha02",
                "org.jetbrains.androidx.lifecycle:lifecycle-viewmodel-compose:2.11.0"
            )
        )

        val resolved = runResolve(projectDir).resolvedLines()
        val graph = resolved.joinToString("\n")

        listOf(
            "dev.sajidali.compose.runtime", "dev.sajidali.androidx.lifecycle", "dev.sajidali.androidx.savedstate",
            "dev.sajidali.androidx.navigation:navigation-common", "dev.sajidali.androidx.navigation:navigation-runtime"
        ).forEach { fork ->
            assertFalse(resolved.any { it.contains(fork) }, "no $fork node may appear; got:\n$graph")
        }
        listOf(
            "org.jetbrains.compose.runtime:runtime-tvosarm64:1.12.1",
            "org.jetbrains.androidx.lifecycle:lifecycle-viewmodel-compose-tvosarm64:2.11.0",
            "org.jetbrains.androidx.navigation:navigation-runtime-tvosarm64:2.10.0-alpha02",
            "dev.sajidali.compose.ui:ui-tvosarm64:$COMPOSE_VERSION",
            "dev.sajidali.androidx.navigation:navigation-compose-tvosarm64:2.10.0-alpha02"
        ).forEach { node ->
            assertTrue(resolved.any { it.contains(node) }, "graph must contain $node; got:\n$graph")
        }
    }

    private fun assertFailClosed(result: BuildResult) {
        val resolved = result.resolvedLines()
        assertTrue(
            resolved.any { it.contains(FORK_EDGE) },
            "the fork edge must be kept as is when the official twin cannot be confirmed; got:\n${resolved.joinToString("\n")}"
        )
        assertFalse(
            resolved.any { it.contains(UNPUBLISHED_OFFICIAL) },
            "an unconfirmed official coordinate must never be rewritten to; got:\n${resolved.joinToString("\n")}"
        )
        assertTrue(
            result.output.contains(UNMAPPED_WARN_MARKER) && result.output.contains(FORK_EDGE),
            "the end-of-build summary must name the unmapped fork coordinate; got:\n${result.output}"
        )
        // Edges whose official twin IS confirmed on the reachable repositories must still be
        // rewritten: failing closed is per edge, not a wholesale fallback.
        assertTrue(
            resolved.any { it.contains("org.jetbrains.compose.ui:ui-backhandler:$COMPOSE_VERSION") },
            "confirmed edges must still be rewritten; got:\n${resolved.joinToString("\n")}"
        )
    }

    private fun runResolve(projectDir: File, vararg extraArguments: String): BuildResult =
        GradleRunner.create()
            .withProjectDir(projectDir)
            .withTestKitDir(testKitDir)
            .withGradleVersion(GRADLE_VERSION)
            .withArguments("resolveGraph", "-PresolveTarget=tvosArm64", "--console=plain", *extraArguments)
            .build()

    private fun BuildResult.resolvedLines(): List<String> =
        output.lineSequence().filter { it.startsWith("RESOLVED> ") }.toList()

    private fun writeConsumerProject(
        projectDir: File,
        repositoryUrl: String?,
        extraDependencies: List<String> = emptyList()
    ) {
        val repositoryUrlLine = repositoryUrl?.let { "repositoryUrl.set(\"$it\")" }.orEmpty()
        projectDir.resolve("settings.gradle.kts").writeText(
            """
            pluginManagement {
                repositories {
                    maven { url = uri("${pluginRepo.toURI()}") }
                    gradlePluginPortal()
                    google()
                    mavenCentral()
                }
            }

            plugins {
                id("dev.sajidali.compose-tvos") version "$pluginVersion"
            }

            composeTvos {
                verbose.set(true)
                manifestUrl.set("")
                $repositoryUrlLine
            }

            dependencyResolutionManagement {
                repositories {
                    google()
                    mavenCentral()
                }
            }

            rootProject.name = "fail-closed-consumer"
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
                tvosArm64()

                sourceSets.commonMain.dependencies {
                    implementation("org.jetbrains.compose.ui:ui:$COMPOSE_VERSION")
                    ${extraDependencies.joinToString("\n                    ") { "implementation(\"$it\")" }}
                }
            }

            tasks.register("resolveGraph") {
                val targetName = providers.gradleProperty("resolveTarget").get()
                val config = configurations.getByName("${'$'}{targetName}CompileKlibraries")
                val rootComponent = config.incoming.resolutionResult.rootComponent
                doLast {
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
                }
            }
            """.trimIndent()
        )

        projectDir.resolve("gradle.properties").writeText("org.gradle.jvmargs=-Xmx2g\n")
    }

    private fun clearExistenceCache() {
        testKitDir.resolve("compose-tvos-redirect-cache-v4").listFiles().orEmpty()
            .filter { it.name.endsWith(".exists") }
            .forEach { it.delete() }
    }

    /** Port 1 on loopback is never listening: every probe is refused immediately (Unknown, never a 404). */
    private fun unreachableRepositoryUrl(): String = "http://127.0.0.1:1/m2-${System.nanoTime()}"

    private fun assumeMavenCentralReachable() {
        val reachable = try {
            Socket().use { it.connect(InetSocketAddress("repo.maven.apache.org", 443), 3_000) }
            true
        } catch (_: Exception) {
            false
        }
        Assumptions.assumeTrue(reachable, "Maven Central is not reachable; skipping network-dependent test")
    }

    companion object {
        // Compose Multiplatform 1.12.0 was built with Kotlin 2.3.20; do not move this to 2.4.x.
        private const val KOTLIN_VERSION = "2.3.20"
        private const val COMPOSE_VERSION = "1.12.0"
        private const val GRADLE_VERSION = "8.14.4"

        private const val FORK_EDGE = "dev.sajidali.androidx.navigationevent:navigationevent-compose:1.1.1"
        private const val UNPUBLISHED_OFFICIAL = "org.jetbrains.androidx.navigationevent:navigationevent-compose:1.1.1"
        private const val UNMAPPED_WARN_MARKER = "left pointing at the fork umbrella because the official counterpart could not be confirmed"

        private val pluginRepo = File(requireNotNull(System.getProperty("functionalTest.pluginRepo")))
        private val pluginVersion = requireNotNull(System.getProperty("functionalTest.pluginVersion"))
        private val testKitDir = File(requireNotNull(System.getProperty("functionalTest.testKitDir")))
    }
}

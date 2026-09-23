package dev.sajidali.compose.tvos

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * [UpstreamTvosModules]: modules JetBrains already publishes for tvOS are never redirected,
 * whatever the group coverage or version mappings say.
 */
class UpstreamTvosModulesTest {

    @Test
    fun `every verified upstream-tvOS module is covered at the versions in play`() {
        listOf(
            "org.jetbrains.compose.runtime:runtime:1.12.0",
            "org.jetbrains.compose.runtime:runtime:1.12.1",
            "org.jetbrains.compose.runtime:runtime-saveable:1.12.0",
            "org.jetbrains.compose.runtime:runtime-saveable:1.12.1",
            "org.jetbrains.compose.annotation-internal:annotation:1.10.0",
            "org.jetbrains.compose.collection-internal:collection:1.10.0",
            "org.jetbrains.androidx.lifecycle:lifecycle-common:2.11.0",
            "org.jetbrains.androidx.lifecycle:lifecycle-runtime:2.11.0",
            "org.jetbrains.androidx.lifecycle:lifecycle-runtime-compose:2.9.6",
            "org.jetbrains.androidx.lifecycle:lifecycle-runtime-compose:2.11.0",
            "org.jetbrains.androidx.lifecycle:lifecycle-viewmodel:2.11.0",
            "org.jetbrains.androidx.lifecycle:lifecycle-viewmodel-savedstate:2.11.0",
            "org.jetbrains.androidx.lifecycle:lifecycle-viewmodel-compose:2.11.0",
            "org.jetbrains.androidx.lifecycle:lifecycle-viewmodel-navigation3:2.11.0",
            "org.jetbrains.androidx.savedstate:savedstate:1.4.0",
            "org.jetbrains.androidx.savedstate:savedstate-compose:1.4.0",
            "org.jetbrains.androidx.navigation:navigation-common:2.10.0-alpha02",
            "org.jetbrains.androidx.navigation:navigation-common:2.10.0-beta01",
            "org.jetbrains.androidx.navigation:navigation-runtime:2.10.0-alpha02",
            "org.jetbrains.androidx.navigation:navigation-runtime:2.10.0-beta01",
            "org.jetbrains.androidx.window:window-core:1.5.1"
        ).forEach { coordinate ->
            val (group, module, version) = coordinate.split(":")
            assertTrue(UpstreamTvosModules.covers(group, module, version), "$coordinate must be left on org.jetbrains")
            assertTrue(
                UpstreamTvosModules.covers(group, "$module-tvosarm64", version),
                "the tvOS platform module of $coordinate must be left on org.jetbrains too"
            )
        }
    }

    @Test
    fun `modules without real upstream tvOS leaves stay redirect-eligible`() {
        listOf(
            "org.jetbrains.compose.ui:ui:1.12.1",
            "org.jetbrains.compose.foundation:foundation:1.12.1",
            "org.jetbrains.compose.animation:animation:1.12.1",
            "org.jetbrains.compose.material3:material3:1.12.0-alpha03",
            "org.jetbrains.compose.material3.adaptive:adaptive:1.3.0",
            "org.jetbrains.compose.runtime:runtime-annotation:1.9.0-alpha03",
            "org.jetbrains.androidx.navigation:navigation-compose:2.10.0-alpha02",
            "org.jetbrains.androidx.navigation3:navigation3-ui:1.2.0-alpha02",
            "org.jetbrains.androidx.navigationevent:navigationevent-compose:1.1.0",
            "androidx.tv:tv-material:1.0.0"
        ).forEach { coordinate ->
            val (group, module, version) = coordinate.split(":")
            assertFalse(UpstreamTvosModules.covers(group, module, version), "$coordinate must still be redirected")
        }
    }

    @Test
    fun `versions below the verified floor keep the regular redirect path`() {
        // Root .module advertises tvOS but the leaves 404 up to 2.11.0-beta02.
        val g = "org.jetbrains.androidx.lifecycle"
        assertFalse(UpstreamTvosModules.covers(g, "lifecycle-viewmodel-compose", "2.9.6"))
        assertFalse(UpstreamTvosModules.covers(g, "lifecycle-viewmodel-compose", "2.10.0"))
        assertFalse(UpstreamTvosModules.covers(g, "lifecycle-viewmodel-compose", "2.11.0-beta02"))
        assertTrue(UpstreamTvosModules.covers(g, "lifecycle-viewmodel-compose", "2.11.0-rc01"))
        assertFalse(UpstreamTvosModules.covers(g, "lifecycle-viewmodel-navigation3", "2.11.0-beta01"))
        assertFalse(UpstreamTvosModules.covers("org.jetbrains.compose.runtime", "runtime", "1.9.4"))
        assertFalse(UpstreamTvosModules.covers("org.jetbrains.compose.runtime", "runtime", ""))
    }

    @Test
    fun `only an explicit additionalArtifacts entry for the same module opts back in`() {
        val runtime = "org.jetbrains.compose.runtime:runtime"
        assertFalse(UpstreamTvosModules.covers("org.jetbrains.compose.runtime", "runtime", "1.12.1", setOf(runtime)))
        assertFalse(UpstreamTvosModules.covers("org.jetbrains.compose.runtime", "runtime-tvosarm64", "1.12.1", setOf(runtime)))
        assertTrue(
            UpstreamTvosModules.covers("org.jetbrains.compose.runtime", "runtime-saveable", "1.12.1", setOf(runtime)),
            "an override for runtime must not leak onto runtime-saveable"
        )
    }

    @Test
    fun `fork umbrella coordinates map back to their official module`() {
        assertEquals(
            "org.jetbrains.compose.runtime" to "runtime",
            UpstreamTvosModules.officialFor("dev.sajidali.compose.runtime", "runtime")
        )
        assertEquals(
            "org.jetbrains.androidx.window" to "window-core",
            UpstreamTvosModules.officialFor("dev.sajidali.androidx.window", "window-core")
        )
        assertNull(UpstreamTvosModules.officialFor("dev.sajidali.compose.ui", "ui"))
        assertNull(UpstreamTvosModules.officialFor("dev.sajidali.androidx.navigationevent", "navigationevent-compose"))
    }

    @Test
    fun `the exclusion does not depend on version mappings, wildcard or exact`() {
        // Version mappings only choose a fork version; covers() takes the REQUESTED version and
        // no mapping input at all, so a wildcard such as org.jetbrains.compose.*:1.12.* cannot
        // pull runtime back onto the fork. Guard the resolveVersion side too: the mapping still
        // applies to ui, which remains redirected.
        val mappings = ComposeVersions.normalizeMappings(
            mapOf("org.jetbrains.compose.*:1.12.*" to "1.12.0", "org.jetbrains.compose.runtime:runtime:*" to "9.9.9")
        )
        assertEquals("1.12.0", ComposeVersions.resolveVersion("org.jetbrains.compose.ui", "ui", "1.12.1", mappings, null))
        assertTrue(UpstreamTvosModules.covers("org.jetbrains.compose.runtime", "runtime", "1.12.1"))
        assertFalse(UpstreamTvosModules.covers("org.jetbrains.compose.ui", "ui", "1.12.1"))
    }
}

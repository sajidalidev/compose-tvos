package dev.sajidali.compose.tvos

import org.gradle.api.Plugin
import org.gradle.api.Project
import org.gradle.api.artifacts.component.ModuleComponentSelector
import org.gradle.api.logging.Logger
import java.io.File

/**
 * Project plugin that handles dependency substitution for tvOS artifacts.
 *
 * This plugin is auto-applied by ComposeTvosRedirectSettingsPlugin to each project.
 * It should not be applied directly - use the settings plugin instead:
 *
 * ```kotlin
 * // settings.gradle.kts
 * plugins {
 *     id("dev.sajidali.compose-tvos") version "x.x.x"
 * }
 * ```
 */
class ComposeTvosRedirectPlugin : Plugin<Project> {

    override fun apply(project: Project) {
        val sharedConfig = try {
            project.extensions.extraProperties.get(ComposeTvosRedirectSettingsPlugin.SHARED_CONFIG_KEY)
                as? PluginConfiguration
        } catch (_: Exception) {
            null
        }

        if (sharedConfig == null) {
            project.logger.warn(
                "[ComposeTvosRedirect] Plugin applied directly to project. " +
                "Please apply the settings plugin in settings.gradle.kts instead."
            )
            return
        }

        project.afterEvaluate {
            detectTvosTargets(project)
            configureDependencySubstitution(project, sharedConfig)
        }
    }

    /**
     * Task 5 warning-quality guard: [TvosVariantInjectionRule] only ever sees resolved
     * component coordinates -- never which Kotlin targets a project itself declares -- so it
     * cannot distinguish a genuine tvOS consumer from an android/iOS-only Compose project
     * whose umbrella modules resolve through the exact same group/artifact mapping and would
     * therefore ALSO show up as "empty discovery" once no fork artifacts exist for their
     * versions (warning about that would be spurious noise, worse than the silent no-op this
     * task is fixing). This plugin, applied to every project, CAN see the project's `kotlin`
     * extension, so it detects tvOS targets here and sets [tvosTargetsDetected]; the settings
     * plugin's end-of-build summary only warns/strict-fails when this flag is set.
     *
     * No hard dependency on Kotlin Gradle Plugin classes (not on this plugin's compile
     * classpath): `kotlin { }`'s `KotlinProjectExtension`/`KotlinMultiplatformExtension` are
     * looked up purely by name/reflection, defensively -- any failure (extension absent,
     * shape unexpected, method missing) just leaves the flag unset, which only suppresses a
     * warning rather than crashing configuration.
     *
     * Limitation: on a configuration-cache-REUSED build this `afterEvaluate` does not re-run
     * (the whole configuration phase is skipped), so the flag defaults to false for that build
     * and the warning/strictMode-failure is suppressed -- an accepted config-cache-reuse gap,
     * matching the same limitation on the bookkeeping side (see
     * `TvosVariantInjectionRule.resetDiagnostics`).
     */
    private fun detectTvosTargets(project: Project) {
        try {
            val kotlinExtension = project.extensions.findByName("kotlin") ?: return
            val getTargets = kotlinExtension.javaClass.methods
                .firstOrNull { it.name == "getTargets" && it.parameterCount == 0 } ?: return
            val targets = getTargets.invoke(kotlinExtension) as? Iterable<*> ?: return

            val hasTvosTarget = targets.any { target ->
                val getName = target?.javaClass?.methods
                    ?.firstOrNull { it.name == "getName" && it.parameterCount == 0 }
                (getName?.invoke(target) as? String)?.startsWith("tvos", ignoreCase = true) == true
            }
            if (hasTvosTarget) {
                tvosTargetsDetected = true
            }
        } catch (_: Exception) {
            // Reflection is best-effort/defensive: any failure here must not crash
            // configuration for an unrelated reason -- it just leaves the flag unset,
            // which fails toward silence (no spurious warning), not toward a crash.
        }
    }

    private fun configureDependencySubstitution(project: Project, config: PluginConfiguration) {
        val verbose = config.verbose
        val logger = project.logger

        val allGroupMappings = mutableMapOf<String, String>()
        ComposeModules.ALL.forEach { composeGroup ->
            allGroupMappings[composeGroup] = TvosArtifactMapping.mapGroupId(composeGroup)
        }
        allGroupMappings.putAll(config.additionalGroups)

        val artifactMappings = mutableMapOf<String, Pair<String, String>>()
        ComposeArtifacts.ALL.forEach { sourceCoordinate ->
            val parts = sourceCoordinate.split(":")
            if (parts.size == 2) {
                val targetMapping = ComposeArtifacts.getTargetMapping(parts[0], parts[1])
                if (targetMapping != null) {
                    artifactMappings[sourceCoordinate] = targetMapping
                }
            }
        }
        config.additionalArtifacts.forEach { (source, target) ->
            val sourceParts = source.split(":")
            val targetParts = target.split(":")
            if (sourceParts.size == 2 && targetParts.size == 2) {
                artifactMappings[source] = Pair(targetParts[0], targetParts[1])
            }
        }

        // User mappings overwrite manifest mappings on key collision (later putAll wins).
        val allVersionMappings = mutableMapOf<String, String>()
        allVersionMappings.putAll(ComposeVersions.normalizeMappings(config.manifestMappings))
        allVersionMappings.putAll(ComposeVersions.normalizeMappings(config.versionMappings))

        project.configurations.all { configuration ->
            configuration.resolutionStrategy.dependencySubstitution { substitutions ->
                substitutions.all { dependency ->
                    val requested = dependency.requested as? ModuleComponentSelector ?: return@all

                    val groupId = requested.group
                    val moduleName = requested.module
                    val originalVersion = requested.version
                    val artifactKey = "$groupId:$moduleName"

                    // Upstream-tvOS exclusion (see UpstreamTvosModules): never substitute a
                    // module JetBrains already publishes for tvOS, whatever the group coverage or
                    // versionMappings or additionalArtifacts say.
                    if (TvosArtifactMapping.isTvosArtifact(moduleName) &&
                        (TvosArtifactMapping.isComposeGroup(groupId) || config.additionalGroups.containsKey(groupId) ||
                            artifactMappings.containsKey(artifactKey)) &&
                        UpstreamTvosModules.covers(groupId, moduleName, originalVersion)
                    ) {
                        val baseModule = moduleName.removeSuffix(TvosTargets.extractTvosSuffix(moduleName).orEmpty())
                        TvosDiagnosticsBookkeeping.recordUpstreamTvos("$groupId:$baseModule:$originalVersion")
                        if (verbose) {
                            logger.lifecycle(
                                "[ComposeTvosRedirect] Not redirecting $groupId:$moduleName:$originalVersion: " +
                                    UpstreamTvosModules.REASON
                            )
                        }
                        return@all
                    }

                    // Check artifact-level mapping first
                    val artifactMapping = artifactMappings[artifactKey]
                    if (artifactMapping != null && TvosArtifactMapping.isTvosArtifact(moduleName)) {
                        if (isOfficiallySupported(groupId, moduleName, originalVersion, config, logger)) {
                            if (verbose) {
                                logger.lifecycle(
                                    "[ComposeTvosRedirect] Skipping substitution: $groupId:$moduleName:$originalVersion " +
                                        "is already officially supported by the requested artifact"
                                )
                            }
                            return@all
                        }
                        val (targetGroup, targetArtifact) = artifactMapping
                        val targetVersion = ComposeVersions.resolveVersion(
                            groupId, moduleName, originalVersion, allVersionMappings, config.targetVersion
                        )
                        val suffix = TvosTargets.extractTvosSuffix(moduleName)
                        val targetModuleName = if (suffix != null) "$targetArtifact$suffix" else targetArtifact
                        val targetCoordinate = "$targetGroup:$targetModuleName:$targetVersion"

                        if (verbose) {
                            logger.lifecycle("[ComposeTvosRedirect] Redirecting: $groupId:$moduleName:$originalVersion -> $targetCoordinate")
                        }
                        dependency.useTarget(targetCoordinate)
                        return@all
                    }

                    // Check group-level mapping
                    val isComposeGroup = TvosArtifactMapping.isComposeGroup(groupId)
                    val isAdditionalGroup = config.additionalGroups.containsKey(groupId)

                    if ((isComposeGroup || isAdditionalGroup) && TvosArtifactMapping.isTvosArtifact(moduleName)) {
                        if (isOfficiallySupported(groupId, moduleName, originalVersion, config, logger)) {
                            if (verbose) {
                                logger.lifecycle(
                                    "[ComposeTvosRedirect] Skipping substitution: $groupId:$moduleName:$originalVersion " +
                                        "is already officially supported by the requested artifact"
                                )
                            }
                            return@all
                        }
                        val targetGroup = allGroupMappings[groupId] ?: TvosArtifactMapping.mapGroupId(groupId)
                        val targetVersion = ComposeVersions.resolveVersion(
                            groupId, moduleName, originalVersion, allVersionMappings, config.targetVersion
                        )
                        val targetCoordinate = "$targetGroup:$moduleName:$targetVersion"

                        if (verbose) {
                            logger.lifecycle("[ComposeTvosRedirect] Redirecting: $groupId:$moduleName:$originalVersion -> $targetCoordinate")
                        }
                        dependency.useTarget(targetCoordinate)
                    }
                }
            }
        }

        if (verbose) {
            logger.lifecycle("[ComposeTvosRedirect] Dependency substitution configured")
        }
    }

    /**
     * Task 10b follow-up (Fix 1, review of task-10b-report.md §5): before substituting a
     * tvOS-suffixed coordinate to the fork, checks whether the OFFICIAL umbrella module (this
     * request's own `group:baseModule:version`, recovering the base module name via
     * [TvosTargets.extractTvosSuffix] -- NOT the redirect target) already publishes a native
     * variant for the exact tvOS suffix being requested (e.g. `runtime-tvosarm64` -> `runtime`
     * @ `tvos_arm64`).
     *
     * This mirrors the official-first pre-check [TvosVariantInjectionRule] already performs
     * before injecting (Task 10b) -- without it, the umbrella correctly resolves its own
     * official `available-at` edge to e.g. `runtime-tvosarm64`, but THIS mechanism (a separate,
     * project-level `dependencySubstitution.all`, with no visibility into which tvOS-suffixed
     * artifacts are genuinely official vs. fork-only) unconditionally hijacks that exact edge
     * back to `dev.sajidali` anyway, silently serving the fork instead of the artifact Gradle
     * had already correctly resolved.
     *
     * HOT-PATH note: `dependencySubstitution.all` fires per dependency edge per configuration.
     * [TvosVariantDiscovery.discoverVariants] already memoizes by `group:artifact:version` in
     * its own companion-object `ConcurrentHashMap` (memory) plus a disk cache -- shared, daemon-
     * lifetime caches used by every caller, [TvosVariantInjectionRule] included -- so after the
     * first lookup for a given official coordinate, every subsequent call here is a map hit, not
     * a re-fetch; no additional caching layer is added in this class.
     *
     * Task 10e: when this returns `true`, the skip is now also recorded into
     * [TvosDiagnosticsBookkeeping]'s `skippedAlreadySupported` bookkeeping -- previously this
     * mechanism's successes were recorded NOWHERE, so `DiagnosticsSummary.filterConflictLosers`
     * (Task 10d) had no visibility into them and could not suppress a same-module
     * conflict-resolution-loser `EmptyDiscoveryRecord` produced by [TvosVariantInjectionRule]
     * elsewhere in the same build. The recorded `sourceModule` key
     * (`groupId:baseModuleName:version`) intentionally matches the exact format
     * [TvosVariantInjectionRule.execute] uses for the same umbrella module, so the two
     * mechanisms' bookkeeping entries for the same coordinate line up under one key. Visibility
     * is `internal` (not `private`) so this can be exercised directly by a unit test without a
     * full GradleTestKit build (see `ComposeTvosRedirectPluginTest.kt`).
     *
     * This is the exemplar "official-first" success path referenced by [TvosDiagnosticsBookkeeping]'s
     * class KDoc guard-rail -- any future one must record here too.
     *
     * Task 11 (dangling-metadata fix): `supported` is now decided against the
     * existence-VERIFIED target set ([TvosVariantDiscovery.verifyOfficialSupport]), not the raw
     * `alreadySupportedNativeTargets` extraction -- an official variant whose `available-at`
     * redirect target is confirmed missing on every configured repository no longer counts as
     * officially supported here, so a direct dependency on that tvOS-suffixed coordinate is
     * substituted to the fork instead of resolving (and failing) against the phantom coordinate.
     */
    internal fun isOfficiallySupported(
        groupId: String,
        moduleName: String,
        version: String,
        config: PluginConfiguration,
        logger: Logger
    ): Boolean {
        val suffix = TvosTargets.extractTvosSuffix(moduleName) ?: return false
        val baseModuleName = moduleName.removeSuffix(suffix)
        val officialVariants = TvosVariantDiscovery.discoverVariants(
            repositoryUrls = config.repositoryUrls,
            groupId = groupId,
            artifactId = baseModuleName,
            version = version,
            cacheDir = File(config.cacheDirPath),
            logger = if (config.verbose) logger else null,
            offline = config.offline
        )
        val alreadySupportedTargets = TvosVariantDiscovery.verifyOfficialSupport(
            officialVariants, config.repositoryUrls, File(config.cacheDirPath),
            if (config.verbose) logger else null, config.offline
        ).supportedNativeTargets
        val supported = TvosVariantDiscovery.isNativeTargetInSet(alreadySupportedTargets, suffix)
        if (supported) {
            val sourceModule = "$groupId:$baseModuleName:$version"
            TvosDiagnosticsBookkeeping.recordSkippedAlreadySupported(
                SkippedAlreadySupportedRecord(sourceModule, "$groupId:$moduleName:$version", alreadySupportedTargets.toList())
            )
        }
        return supported
    }

    companion object {
        // Task 5 warning-quality guard flag; see `detectTvosTargets` KDoc above. `@Volatile`
        // because it is written from per-project `afterEvaluate` callbacks (potentially
        // several projects in a multi-project build) and read later from
        // `TvosDiagnosticsService.close()`.
        @Volatile
        internal var tvosTargetsDetected: Boolean = false

        /** Clears the flag; called once per build (alongside `TvosVariantInjectionRule.resetDiagnostics`). */
        fun resetTvosTargetDetection() {
            tvosTargetsDetected = false
        }
    }
}

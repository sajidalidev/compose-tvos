package dev.sajidali.compose.tvos

import kotlinx.serialization.Serializable
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.gradle.api.logging.Logger
import java.io.File
import java.net.HttpURLConnection
import java.net.URL
import java.security.MessageDigest
import java.util.concurrent.ConcurrentHashMap

/**
 * Represents a discovered tvOS variant from module metadata.
 *
 * @param attributes Full Gradle attribute map (org.gradle.category, org.gradle.usage,
 * org.gradle.jvm.environment, org.gradle.libraryelements, org.gradle.docstype,
 * org.jetbrains.kotlin.platform.type, org.jetbrains.kotlin.native.target, etc.) parsed
 * from the source variant. Mirrored onto the injected variant so Kotlin's metadata
 * transformer can match it for all source-set compile paths (api, metadata, runtime,
 * sources) — not just the api request. Empty map means the cache pre-dates this field
 * and a degraded-but-functional default set is used at injection time.
 * @param availableAtGroup Task 11 (dangling-metadata fix): the `available-at` object's own
 * `group` field, when this variant is a redirect rather than an inline variant the umbrella
 * carries itself. `null` for an inline variant (no `available-at` at all) -- deliberately
 * NOT assumed to equal the umbrella's own group, even though that happens to hold for the
 * confirmed real-world dangling case; captured verbatim from whatever the metadata says.
 * `null` also for cache entries predating this field.
 * @param availableAtVersion The `available-at` object's own `version` field, same caveats as
 * [availableAtGroup]. Together with [availableAtGroup] and [artifactId] (which already carries
 * the `available-at` `module` field when present), this is enough to probe whether the
 * advertised redirect target genuinely exists -- see [TvosVariantDiscovery.verifyOfficialSupport].
 */
@Serializable
data class TvosVariant(
    val variantName: String,
    val nativeTarget: String,
    val artifactId: String,
    val attributes: Map<String, String> = emptyMap(),
    val availableAtGroup: String? = null,
    val availableAtVersion: String? = null
)

/**
 * Pattern-based tvOS artifact detection.
 */
object TvosTargets {
    private val TVOS_SUFFIX_PATTERN = Regex("-(tvos[A-Za-z0-9_]+)$", RegexOption.IGNORE_CASE)

    fun matchesTvosSuffix(moduleName: String): Boolean =
        TVOS_SUFFIX_PATTERN.containsMatchIn(moduleName)

    fun extractTvosSuffix(moduleName: String): String? {
        val match = TVOS_SUFFIX_PATTERN.find(moduleName) ?: return null
        return "-${match.groupValues[1]}"
    }
}

/**
 * Discovers tvOS variants from target module's Gradle Module Metadata.
 */
object TvosVariantDiscovery {
    private val variantCache = ConcurrentHashMap<String, List<TvosVariant>>()

    // Task 11 (dangling-metadata fix): memoizes targetModuleExists's per-coordinate answer,
    // exactly parallel to variantCache above -- a distinct map since an existence probe answers
    // a different question (does the .module file exist at all?) than a parsed variant list.
    private val existenceCache = ConcurrentHashMap<String, ModuleExistence>()
    // v3: cache entries are now serialized as JSON (List<TvosVariant> via kotlinx-serialization)
    // instead of the bespoke pipe/comma-delimited format. Old v1/v2 caches are ignored
    // rather than migrated — a single cold network fetch repopulates v3.
    // v4 (review of task-20-report.md, Finding 1): TvosVariant gained the nullable
    // availableAtGroup/availableAtVersion fields (Task 11, dangling-metadata fix). A v3 cache
    // file written by a pre-Task-11 (1.1.0) plugin decodes those two fields as null (thanks to
    // Json { ignoreUnknownKeys = true }, deserialization doesn't fail) — which
    // verifyOfficialSupport then reads as "no available-at redirect", i.e. an inline variant
    // "supported by definition", silently skipping the existence check the Task 11 fix exists
    // to run. Bumping the cache directory ensures a warm 1.1.0 cache is never read by this
    // version — old v3 (and earlier) caches are ignored rather than migrated, exactly like the
    // v1/v2 -> v3 bump above; a single cold network fetch repopulates v4.
    private const val CACHE_DIR_NAME = "compose-tvos-redirect-cache-v4"

    private val json = Json { ignoreUnknownKeys = true }

    /**
     * Fetching here is done via plain `HttpURLConnection`/`File` reads rather than Gradle's
     * injected `RepositoryResourceAccessor`. `RepositoryResourceAccessor` binds resource
     * fetching to the single repository that declared the component-metadata rule requesting
     * it, which fits same-repo lookups (e.g. fetching a sibling POM from the repo that's
     * already resolving the component). Here the rule fires on `org.jetbrains` components but
     * must probe a configurable list of *independent* repository URLs for the unrelated
     * `dev.sajidali` TARGET coordinate's module metadata — a cross-repository, multi-URL
     * search `RepositoryResourceAccessor` isn't built for — so a direct, offline-aware,
     * redirect-bounded `HttpURLConnection`/file path is used instead.
     *
     * @param offline When true, only the in-memory/disk caches are consulted — no network
     * connection is ever opened. A SNAPSHOT version (which never populates the disk cache,
     * see below) with no in-memory entry therefore resolves to an empty list while offline,
     * mirroring `--offline`'s "do not touch the network" contract; the miss is logged at
     * info level rather than failing the build (same degrade-gracefully convention as the
     * network-failure path below).
     */
    fun discoverVariants(
        repositoryUrls: List<String>,
        groupId: String,
        artifactId: String,
        version: String,
        cacheDir: File?,
        logger: Logger? = null,
        offline: Boolean = false
    ): List<TvosVariant> {
        val cacheKey = "$groupId:$artifactId:$version"

        variantCache[cacheKey]?.let { return it }

        if (!version.contains("SNAPSHOT") && cacheDir != null) {
            readFromFileCache(cacheDir, cacheKey)?.let {
                variantCache[cacheKey] = it
                return it
            }
        }

        if (offline) {
            logger?.info("[ComposeTvosRedirect] Offline: no cached tvOS variants for $cacheKey; skipping network fetch")
            return emptyList()
        }

        // Task 10b follow-up (Fix 2, review of task-10b-report.md): a repository returning and
        // parsing a .module successfully -- even with ZERO tvOS variants inside it, the majority
        // case for an official JetBrains artifact -- is a genuine, cacheable answer, distinct
        // from a fetch FAILURE (network error, 404 on every repository, or a parse exception on
        // malformed content), which must remain retryable on a later call/build rather than
        // silently freezing a transient failure into "permanently empty". `fetchAndParseMetadata`
        // therefore returns a `FetchOutcome` rather than a bare (ambiguous) `List<TvosVariant>`.
        // The loop stops at the first SUCCESSFUL parse (whether empty or not): once one
        // repository has genuinely answered for this coordinate, trying further mirror
        // repositories for the identical group:artifact:version cannot change that answer, and
        // this also means the common "official artifact has no tvOS variants" case now costs a
        // single repository round-trip instead of one per configured repository.
        for (repoUrl in repositoryUrls) {
            val outcome = fetchAndParseMetadata(repoUrl, groupId, artifactId, version, logger)
            if (outcome is FetchOutcome.Success) {
                variantCache[cacheKey] = outcome.variants
                if (!version.contains("SNAPSHOT") && cacheDir != null) {
                    writeToFileCache(cacheDir, cacheKey, outcome.variants)
                }
                return outcome.variants
            }
        }

        return emptyList()
    }

    /**
     * The outcome of attempting to fetch and parse a single repository's `.module` file for one
     * `group:artifact:version` coordinate. [Success] (with a possibly-empty [Success.variants])
     * is cacheable -- a repository was actually reached and its content actually parsed.
     * [Failure] covers everything that should be retried later instead of memoized: the
     * coordinate not existing on this repository (404 / missing file), a network/IO error, or a
     * parse exception on content that was fetched but could not be understood as valid module
     * metadata.
     */
    private sealed class FetchOutcome {
        data class Success(val variants: List<TvosVariant>) : FetchOutcome()
        data object Failure : FetchOutcome()
    }

    private fun fetchAndParseMetadata(
        repositoryUrl: String,
        groupId: String,
        artifactId: String,
        version: String,
        logger: Logger?
    ): FetchOutcome {
        val baseUrl = repositoryUrl.trimEnd('/')
        val groupPath = groupId.replace('.', '/')
        val modulePath = "$groupPath/$artifactId/$version/$artifactId-$version.module"

        return try {
            if (baseUrl.startsWith("file:")) {
                fetchFromFileUrl(baseUrl, modulePath, artifactId, logger)
            } else {
                fetchFromHttpUrl("$baseUrl/$modulePath", artifactId, logger)
            }
        } catch (e: Exception) {
            logger?.info("[ComposeTvosRedirect] Failed to fetch metadata: ${e.message}")
            FetchOutcome.Failure
        }
    }

    private fun fetchFromFileUrl(baseUrl: String, modulePath: String, artifactId: String, logger: Logger?): FetchOutcome {
        val basePath = baseUrl.removePrefix("file:").trimStart('/')
        val absolutePath = if (baseUrl.startsWith("file:///") || baseUrl.startsWith("file:/") && !baseUrl.startsWith("file://")) {
            "/$basePath"
        } else {
            basePath
        }
        val moduleFile = File(absolutePath, modulePath)

        return if (moduleFile.exists() && moduleFile.isFile) {
            parseModuleMetadataOutcome(moduleFile.readText(), logger, artifactId)
        } else {
            FetchOutcome.Failure
        }
    }

    // Redirects are followed manually (rather than relying on
    // HttpURLConnection.instanceFollowRedirects, which is already true by default) because
    // the JDK deliberately refuses to auto-follow a redirect that changes protocol
    // (http <-> https) — a real scenario for repositories migrating to https. JVM/system
    // http(s).proxyHost/proxyPort properties are honored automatically by
    // HttpURLConnection; no extra wiring is required for that.
    private const val MAX_REDIRECTS = 3

    private fun fetchFromHttpUrl(moduleUrl: String, artifactId: String, logger: Logger?): FetchOutcome {
        var currentUrl = moduleUrl
        var hops = 0
        while (true) {
            val connection = URL(currentUrl).openConnection() as HttpURLConnection
            connection.connectTimeout = 5_000
            connection.readTimeout = 5_000
            connection.requestMethod = "GET"
            connection.instanceFollowRedirects = false

            val responseCode = connection.responseCode
            if (responseCode == HttpURLConnection.HTTP_OK) {
                return parseModuleMetadataOutcome(connection.inputStream.bufferedReader().readText(), logger, artifactId)
            }

            val isRedirect = responseCode == HttpURLConnection.HTTP_MOVED_PERM ||
                responseCode == HttpURLConnection.HTTP_MOVED_TEMP ||
                responseCode == HttpURLConnection.HTTP_SEE_OTHER ||
                responseCode == 307 || responseCode == 308
            if (!isRedirect || hops >= MAX_REDIRECTS) {
                // Any other non-200 terminal status (404, 5xx, or a redirect with no more
                // hops left) is treated as a miss, same as before.
                return FetchOutcome.Failure
            }

            val location = connection.getHeaderField("Location") ?: return FetchOutcome.Failure
            currentUrl = URL(URL(currentUrl), location).toString()
            hops++
        }
    }

    /**
     * Public, always-succeeds entry point (never throws, degrades to `emptyList()`) — used
     * directly by unit tests and by [parseModuleMetadataOutcome] below, which additionally
     * distinguishes a genuine parse exception (returned as [FetchOutcome.Failure], so the
     * caller in [discoverVariants] does not cache it) from a clean parse that simply found no
     * (or zero tvOS) variants (returned as [FetchOutcome.Success], which IS cached — see Fix 2,
     * task-10b-report.md).
     */
    internal fun parseModuleMetadata(moduleJson: String, logger: Logger? = null, baseArtifactId: String? = null): List<TvosVariant> =
        try {
            parseVariantsOrThrow(moduleJson, logger, baseArtifactId)
        } catch (e: Exception) {
            logger?.info("[ComposeTvosRedirect] Failed to parse module metadata: ${e.message}")
            emptyList()
        }

    private fun parseModuleMetadataOutcome(moduleJson: String, logger: Logger?, baseArtifactId: String?): FetchOutcome =
        try {
            FetchOutcome.Success(parseVariantsOrThrow(moduleJson, logger, baseArtifactId))
        } catch (e: Exception) {
            logger?.info("[ComposeTvosRedirect] Failed to parse module metadata: ${e.message}")
            FetchOutcome.Failure
        }

    /**
     * Does the actual JSON-to-[TvosVariant] parsing, letting a genuine top-level parse failure
     * (malformed JSON, or a `variants`/`attributes` shape that isn't the expected JSON type)
     * propagate as an exception to the caller -- [parseModuleMetadata] and
     * [parseModuleMetadataOutcome] each decide separately how to degrade that. A single
     * malformed VARIANT entry inside an otherwise well-formed document is still handled here,
     * per-entry, exactly as before: it is skipped rather than failing the whole document.
     */
    private fun parseVariantsOrThrow(moduleJson: String, logger: Logger?, baseArtifactId: String?): List<TvosVariant> {
        val root = Json.parseToJsonElement(moduleJson).jsonObject
        val variantsArray = root["variants"]?.jsonArray ?: return emptyList()

        val variants = mutableListOf<TvosVariant>()
        for (variantElement in variantsArray) {
            // Each variant is parsed independently: a single malformed entry (e.g. a
            // non-object array element, or an attribute value that isn't a JSON primitive)
            // must only drop that variant, not the whole document — mirroring the
            // per-section degradation the old regex-based parser had.
            try {
                val variantObject = variantElement.jsonObject
                val attributesObject = variantObject["attributes"]?.jsonObject ?: continue

                val nativeTarget = attributesObject["org.jetbrains.kotlin.native.target"]
                    ?.jsonPrimitive?.content
                    ?: continue
                if (!nativeTarget.startsWith("tvos_")) continue

                val variantName = variantObject["name"]?.jsonPrimitive?.content ?: continue

                // Capture the full attribute map for this variant. The earlier "Api-only"
                // filter and distinctBy(nativeTarget) produced a single injected variant with
                // four attributes, which covered kotlin-api requests but silently failed for
                // consumers whose source-set resolution needed kotlin-metadata / kotlin-runtime
                // / sources variants (e.g. `appleMain` compileMainKotlinMetadata).
                // We now mirror every tvOS variant from the fork with its exact attribute set.
                // Non-string JSON primitives (booleans/numbers) are stringified to their
                // literal form via JsonPrimitive.content, matching Gradle's own attribute
                // model where attribute values are always compared/stored as strings here.
                val attributes = attributesObject.mapValues { (_, value) -> value.jsonPrimitive.content }

                val availableAtObject = variantObject["available-at"]?.jsonObject
                val moduleArtifactId = availableAtObject?.get("module")?.jsonPrimitive?.content
                // Task 11: capture the available-at redirect's own group/version verbatim --
                // both null when this is an inline variant (no available-at at all).
                val availableAtGroup = availableAtObject?.get("group")?.jsonPrimitive?.content
                val availableAtVersion = availableAtObject?.get("version")?.jsonPrimitive?.content
                val targetSuffix = nativeTarget.replace("_", "")
                val artifactId = moduleArtifactId
                    ?: baseArtifactId?.let { "$it-$targetSuffix" }
                    ?: targetSuffix

                variants.add(
                    TvosVariant(variantName, nativeTarget, artifactId, attributes, availableAtGroup, availableAtVersion)
                )
            } catch (e: Exception) {
                logger?.info("[ComposeTvosRedirect] Skipping malformed variant entry: ${e.message}")
            }
        }

        // Keep every (name, target) pair — api / sources / metadata / runtime all needed.
        return variants.distinctBy { it.variantName }
    }

    // Cache format (v3): the on-disk cache is a JSON array of TvosVariant, written via
    // kotlinx-serialization. A malformed/corrupt file (or one from an older bespoke
    // pipe/comma-delimited v1/v2 format) is simply ignored and the variants are
    // re-fetched from the network.
    private fun readFromFileCache(cacheDir: File, cacheKey: String): List<TvosVariant>? {
        val cacheFile = getCacheFile(cacheDir, cacheKey)
        if (!cacheFile.exists()) return null

        return try {
            // Fix 2 (task-10b-report.md review): an existing file that decodes to an EMPTY list
            // is a valid, successfully-cached "officially has no tvOS variants" result, not a
            // miss -- only a decode exception (corrupt/unreadable file) falls through to `null`
            // (a miss, triggering re-fetch). The previous `takeIf { it.isNotEmpty() }` guard
            // treated a legitimately-cached empty result the same as a corrupt file, defeating
            // the whole point of caching the (majority) empty-official-artifact case.
            json.decodeFromString<List<TvosVariant>>(cacheFile.readText())
        } catch (e: Exception) {
            null
        }
    }

    private fun writeToFileCache(cacheDir: File, cacheKey: String, variants: List<TvosVariant>) {
        val cacheFile = getCacheFile(cacheDir, cacheKey)
        try {
            cacheFile.parentFile?.mkdirs()
            cacheFile.writeText(json.encodeToString<List<TvosVariant>>(variants))
        } catch (_: Exception) { }
    }

    private fun getCacheFile(cacheDir: File, cacheKey: String): File {
        val safeKey = cacheKey.replace(":", "_").replace(".", "_")
        return File(cacheDir, "$CACHE_DIR_NAME/$safeKey.cache")
    }

    fun clearCache() {
        variantCache.clear()
        existenceCache.clear()
    }

    /**
     * Extracts the set of `org.jetbrains.kotlin.native.target` values present in [variants] --
     * used by [dev.sajidali.compose.tvos.TvosVariantInjectionRule] (Task 10b, Phase 4 blocker
     * fix) to determine which tvOS native targets an OFFICIAL module already ships upstream
     * (e.g. `org.jetbrains.compose.runtime` already publishes a real `tvosArm64` variant), so
     * injection can skip re-adding a colliding variant for those targets rather than producing
     * an unresolvable Gradle variant-ambiguity error. [variants] is expected to come from the
     * same [discoverVariants]/[parseModuleMetadata] path used everywhere else -- already
     * filtered to tvOS-only variants -- so no further filtering is needed here.
     */
    fun alreadySupportedNativeTargets(variants: List<TvosVariant>): Set<String> =
        variants.map { it.nativeTarget }.toSet()

    /**
     * Task 10b follow-up (§5 second-defect, review of task-10b-report.md): true if [variants]
     * (assumed already tvOS-filtered, discovered against the OFFICIAL `group:baseModule:version`
     * coordinate) already ships a native variant for the exact tvOS platform-module suffix
     * [tvosSuffix] names (e.g. `-tvosarm64`, as returned by [TvosTargets.extractTvosSuffix]).
     * Comparison mirrors [parseVariantsOrThrow]'s own `nativeTarget.replace("_", "")` module-name
     * derivation (`tvos_arm64` -> `tvosarm64`), case-insensitively, so it stays symmetric with
     * how a real platform-module suffix is derived from a native target elsewhere in this file.
     *
     * Used by [dev.sajidali.compose.tvos.ComposeTvosRedirectPlugin]'s project-level dependency
     * substitution to skip substituting a tvOS-suffixed coordinate to the fork when the official
     * umbrella already provides that exact native target itself -- the same official-first
     * pre-check [TvosVariantInjectionRule] performs before injecting (Task 10b), applied to the
     * separate `dependencySubstitution.all` mechanism that has its own, independent blind spot.
     */
    fun isNativeTargetOfficiallySupported(variants: List<TvosVariant>, tvosSuffix: String): Boolean =
        isNativeTargetInSet(alreadySupportedNativeTargets(variants), tvosSuffix)

    /**
     * Task 11: the same suffix-vs-native-target comparison [isNativeTargetOfficiallySupported]
     * does, but against an already-computed set of native targets (e.g. the existence-verified
     * set [verifyOfficialSupport] returns) rather than re-deriving an unverified one from a raw
     * variant list. Factored out so callers that already ran the existence check don't have to
     * re-derive [alreadySupportedNativeTargets] (which would silently drop the verification).
     */
    fun isNativeTargetInSet(nativeTargets: Set<String>, tvosSuffix: String): Boolean {
        val normalizedSuffix = tvosSuffix.removePrefix("-").lowercase()
        return nativeTargets.any { it.replace("_", "").lowercase() == normalizedSuffix }
    }

    /**
     * Task 11 (dangling-metadata fix) result: which native targets among an OFFICIAL umbrella's
     * discovered tvOS [TvosVariant]s are genuinely officially supported once their advertised
     * `available-at` redirect target has been existence-verified, and which advertise a target
     * module confirmed NOT to exist anywhere ("dangling metadata" -- see [targetModuleExists]).
     */
    data class OfficialSupportResult(
        val supportedNativeTargets: Set<String>,
        val danglingNativeTargets: Set<String>
    )

    /**
     * Task 11 (dangling-metadata fix): like [alreadySupportedNativeTargets], but does not
     * simply trust that an OFFICIAL umbrella's advertised `available-at` variant is real. For
     * every variant that redirects to a target module (as opposed to an INLINE variant the
     * umbrella carries itself, i.e. no `available-at` at all), the target module's existence is
     * verified via [targetModuleExists] before its native target counts as officially supported.
     *
     * This exists precisely because upstream JetBrains metadata can genuinely dangle: the
     * confirmed real-world case (task-11-report.md) is
     * `org.jetbrains.androidx.lifecycle:lifecycle-viewmodel-compose:2.11.0-beta01`'s umbrella
     * `.module` on Maven Central, which advertises `tvosArm64`/`tvosSimulatorArm64` variants
     * whose `available-at` target (e.g. `lifecycle-viewmodel-compose-tvosarm64`) 404s on every
     * configured repository. Trusting that advertisement at face value made the pre-1.1.1
     * official-first mechanism skip injection/substitution for a target the official artifact
     * does not actually ship, so consumer resolution failed outright on the phantom coordinate
     * instead of falling through to the fork, which genuinely publishes it.
     *
     * An inline variant (no `available-at`) counts as supported by definition -- there is no
     * separate target module whose existence could even be probed; the umbrella itself already
     * carries the real artifact.
     *
     * Fallback semantics -- deliberately ASYMMETRIC with [TvosVariantInjectionRule]'s own
     * empty-fork-discovery fallback (which injects EVERYTHING discovered when the OFFICIAL
     * fetch itself failed/came back empty):
     *  - An existence probe FAILURE (network error, distinct from a confirmed 404/absent --
     *    see [targetModuleExists]'s `Unknown` outcome) treats the target as SUPPORTED. This
     *    preserves pre-1.1.1 behavior: a transient network outage must not flip an otherwise
     *    healthy official resolution over to the fork.
     *  - Only a confirmed 404/absent on EVERY configured repository flips a target to NOT
     *    supported, so injection/substitution proceeds for it.
     * The two fallbacks point in opposite directions because they guard against opposite failure
     * modes. The empty-fork-discovery fallback exists to avoid silently leaving a genuine tvOS
     * gap unfilled -- a wrongly-SKIPPED injection breaks tvOS builds outright there, since
     * nothing else will ever provide that variant. Here, the opposite mistake is the one to
     * avoid: a wrongly-added injection/substitution would override an official resolution Gradle
     * would otherwise already have handled correctly, merely because a repository hiccuped
     * during the one extra probe this fix adds -- comparatively low-stakes, since the official
     * artifact was never actually confirmed broken.
     */
    fun verifyOfficialSupport(
        variants: List<TvosVariant>,
        repositoryUrls: List<String>,
        cacheDir: File?,
        logger: Logger? = null,
        offline: Boolean = false
    ): OfficialSupportResult {
        val supported = mutableSetOf<String>()
        val dangling = mutableSetOf<String>()
        for (variant in variants) {
            val availableAtGroup = variant.availableAtGroup
            val availableAtVersion = variant.availableAtVersion
            if (availableAtGroup == null || availableAtVersion == null) {
                supported.add(variant.nativeTarget)
                continue
            }
            val exists = targetModuleExists(
                repositoryUrls, availableAtGroup, variant.artifactId, availableAtVersion, cacheDir, logger, offline
            )
            if (exists) {
                supported.add(variant.nativeTarget)
            } else {
                dangling.add(variant.nativeTarget)
                logger?.lifecycle(
                    "[ComposeTvosRedirect] Official metadata advertises " +
                        "$availableAtGroup:${variant.artifactId}:$availableAtVersion but artifact missing -- " +
                        "treating as unsupported, fork will serve"
                )
            }
        }
        return OfficialSupportResult(supported, dangling)
    }

    /**
     * Tri-state existence verdict for a module's `.module` file across the configured
     * repositories -- see [probeTargetModuleExistence]. [Exists] and [Absent] are confirmed,
     * repository-backed answers (and are cached); [Unknown] means no confirmed answer could be
     * obtained (offline with nothing cached, or at least one repository failed to answer with a
     * definitive 200/404 while none confirmed existence) and is never cached, so a transient
     * outage stays retryable.
     */
    enum class ModuleExistence { Exists, Absent, Unknown }

    /**
     * Task 11 / D7: does `groupId:artifactId:version`'s `.module` file actually exist on any
     * configured repository? Shares the exact repository-URL list, memory+disk caching (SNAPSHOT
     * versions excluded from the disk cache, same as [discoverVariants]), and offline semantics
     * as the rest of this object: a confirmed existence result is exactly as cacheable as a
     * parsed variant list, since it is likewise a genuine, repository-confirmed answer -- not a
     * guess.
     *
     * Aggregation across repositories: ANY confirmed 200 ends the search as
     * [ModuleExistence.Exists]; a confirmed 404 on one repository does not end it (another mirror
     * might still have it); the verdict is [ModuleExistence.Absent] only when EVERY configured
     * repository answered 404; and it is [ModuleExistence.Unknown] when at least one repository
     * failed to give a definitive answer (network error, timeout, 5xx, 401/403, exhausted
     * redirect -- see [ProbeOutcome.Unknown]) while none confirmed existence, when offline
     * with nothing cached, or when [repositoryUrls] is empty (nothing was probed at all, so
     * "every repository answered 404" would be vacuously true).
     *
     * D7 (fail-closed official rewrite): the cache key, in memory AND on disk, includes a
     * fingerprint of [repositoryUrls]: a verdict is only meaningful relative to the repository
     * list it was probed against, and both a warm daemon and the shared `~/.gradle` cache
     * directory are routinely shared by builds with different repository lists. Callers decide
     * what [ModuleExistence.Unknown] means for them: [targetModuleExists] (used by
     * [verifyOfficialSupport]) reads it leniently as "exists", whereas
     * `TvosVariantInjectionRule`'s fork-edge rewrite reads it as "do not rewrite".
     */
    fun probeTargetModuleExistence(
        repositoryUrls: List<String>,
        groupId: String,
        artifactId: String,
        version: String,
        cacheDir: File?,
        logger: Logger? = null,
        offline: Boolean = false
    ): ModuleExistence {
        val coordinate = "$groupId:$artifactId:$version"
        val fingerprint = repositoryFingerprint(repositoryUrls)
        val memoryKey = "$fingerprint|$coordinate"

        existenceCache[memoryKey]?.let { return it }

        if (!version.contains("SNAPSHOT") && cacheDir != null) {
            readExistenceFromFileCache(cacheDir, coordinate, fingerprint)?.let {
                existenceCache[memoryKey] = it
                return it
            }
        }

        if (offline) {
            logger?.info("[ComposeTvosRedirect] Offline: no cached existence probe for $coordinate; existence unknown")
            return ModuleExistence.Unknown
        }

        if (repositoryUrls.isEmpty()) {
            // Nothing was probed, so "every repository answered 404" would be a vacuous truth:
            // report (and never cache) Unknown instead of a fabricated confirmed-absent verdict.
            logger?.info("[ComposeTvosRedirect] No repositories configured to probe $coordinate; existence unknown")
            return ModuleExistence.Unknown
        }

        // Mirrors discoverVariants's own repository-list looping, but existence needs a
        // different aggregation: a confirmed 404 on one repository does not end the search
        // (another mirror might still have it), whereas ANY confirmed existence ends it
        // immediately, and any inconclusive (network-error) probe must not be allowed to freeze
        // a false "confirmed absent" verdict into the cache.
        var sawUnknown = false
        for (repoUrl in repositoryUrls) {
            when (probeModuleExists(repoUrl, groupId, artifactId, version, logger)) {
                ProbeOutcome.Exists -> {
                    cacheExistence(cacheDir, coordinate, fingerprint, ModuleExistence.Exists, version)
                    return ModuleExistence.Exists
                }
                ProbeOutcome.ConfirmedAbsent -> { /* keep checking remaining repositories */ }
                ProbeOutcome.Unknown -> sawUnknown = true
            }
        }

        if (sawUnknown) {
            // At least one repository could not give a definitive answer: never cache this
            // (mirrors FetchOutcome.Failure never being cached) so a transient outage remains
            // retryable and can never freeze a wrong verdict into the cache.
            return ModuleExistence.Unknown
        }

        // Every configured repository gave a confirmed 404/absent answer.
        cacheExistence(cacheDir, coordinate, fingerprint, ModuleExistence.Absent, version)
        return ModuleExistence.Absent
    }

    /**
     * Lenient boolean view of [probeTargetModuleExistence] for callers whose safe direction is
     * "assume it exists" -- see [verifyOfficialSupport]'s KDoc for why that is the right
     * fallback THERE. Returns `false` ONLY on a confirmed [ModuleExistence.Absent];
     * [ModuleExistence.Unknown] (inconclusive probe, or offline with nothing cached) reads as
     * `true`. Callers for which a wrong "exists" is the dangerous direction (D7: rewriting a fork
     * dependency edge to an official coordinate that was never published) must call
     * [probeTargetModuleExistence] directly and act only on a confirmed [ModuleExistence.Exists].
     */
    fun targetModuleExists(
        repositoryUrls: List<String>,
        groupId: String,
        artifactId: String,
        version: String,
        cacheDir: File?,
        logger: Logger? = null,
        offline: Boolean = false
    ): Boolean =
        probeTargetModuleExistence(repositoryUrls, groupId, artifactId, version, cacheDir, logger, offline) !=
            ModuleExistence.Absent

    private fun cacheExistence(
        cacheDir: File?,
        coordinate: String,
        fingerprint: String,
        existence: ModuleExistence,
        version: String
    ) {
        existenceCache["$fingerprint|$coordinate"] = existence
        if (!version.contains("SNAPSHOT") && cacheDir != null) {
            writeExistenceToFileCache(cacheDir, coordinate, fingerprint, existence)
        }
    }

    /**
     * Stable, filename-safe digest of a repository-URL list (order-sensitive, since probe order
     * is), used to partition existence verdicts by the repository list they were obtained
     * against. Mirrors the role `paramsFingerprint` plays for `TvosVariantInjectionRule`'s
     * in-memory decision cache.
     */
    internal fun repositoryFingerprint(repositoryUrls: List<String>): String {
        val digest = MessageDigest.getInstance("SHA-256").digest(repositoryUrls.joinToString("\n").toByteArray())
        return digest.joinToString("") { "%02x".format(it) }.take(16)
    }

    /**
     * Per-repository existence-probe outcome. Distinct from [FetchOutcome]: existence only
     * needs the HTTP/file-presence answer, not a successful variant parse, and specifically
     * distinguishes a confirmed 404/missing-file ([ConfirmedAbsent]) from every other failure
     * mode ([Unknown]: network error, timeout, exhausted redirect, or any other non-200/404
     * status) -- a distinction [FetchOutcome.Failure] deliberately does not make, since nothing
     * upstream of this fix ever needed it.
     */
    private sealed class ProbeOutcome {
        data object Exists : ProbeOutcome()
        data object ConfirmedAbsent : ProbeOutcome()
        data object Unknown : ProbeOutcome()
    }

    private fun probeModuleExists(
        repositoryUrl: String,
        groupId: String,
        artifactId: String,
        version: String,
        logger: Logger?
    ): ProbeOutcome {
        val baseUrl = repositoryUrl.trimEnd('/')
        val groupPath = groupId.replace('.', '/')
        val modulePath = "$groupPath/$artifactId/$version/$artifactId-$version.module"

        return try {
            if (baseUrl.startsWith("file:")) {
                probeFileUrl(baseUrl, modulePath)
            } else {
                probeHttpUrl("$baseUrl/$modulePath")
            }
        } catch (e: Exception) {
            logger?.info("[ComposeTvosRedirect] Existence probe failed for $groupId:$artifactId:$version: ${e.message}")
            ProbeOutcome.Unknown
        }
    }

    private fun probeFileUrl(baseUrl: String, modulePath: String): ProbeOutcome {
        val basePath = baseUrl.removePrefix("file:").trimStart('/')
        val absolutePath = if (baseUrl.startsWith("file:///") || baseUrl.startsWith("file:/") && !baseUrl.startsWith("file://")) {
            "/$basePath"
        } else {
            basePath
        }
        val moduleFile = File(absolutePath, modulePath)
        return if (moduleFile.exists() && moduleFile.isFile) ProbeOutcome.Exists else ProbeOutcome.ConfirmedAbsent
    }

    private fun probeHttpUrl(moduleUrl: String): ProbeOutcome {
        var currentUrl = moduleUrl
        var hops = 0
        while (true) {
            val connection = URL(currentUrl).openConnection() as HttpURLConnection
            connection.connectTimeout = 5_000
            connection.readTimeout = 5_000
            connection.requestMethod = "GET"
            connection.instanceFollowRedirects = false

            val responseCode = connection.responseCode
            if (responseCode == HttpURLConnection.HTTP_OK) {
                connection.inputStream.close()
                return ProbeOutcome.Exists
            }
            if (responseCode == HttpURLConnection.HTTP_NOT_FOUND) {
                return ProbeOutcome.ConfirmedAbsent
            }

            val isRedirect = responseCode == HttpURLConnection.HTTP_MOVED_PERM ||
                responseCode == HttpURLConnection.HTTP_MOVED_TEMP ||
                responseCode == HttpURLConnection.HTTP_SEE_OTHER ||
                responseCode == 307 || responseCode == 308
            if (!isRedirect || hops >= MAX_REDIRECTS) {
                // Any other non-200/404 terminal status (5xx, or a redirect with no more hops
                // left) is ambiguous, not a confirmed absence.
                return ProbeOutcome.Unknown
            }

            val location = connection.getHeaderField("Location") ?: return ProbeOutcome.Unknown
            currentUrl = URL(URL(currentUrl), location).toString()
            hops++
        }
    }

    private fun readExistenceFromFileCache(cacheDir: File, coordinate: String, fingerprint: String): ModuleExistence? {
        val cacheFile = getExistenceCacheFile(cacheDir, coordinate, fingerprint)
        if (!cacheFile.exists()) return null

        return try {
            when (cacheFile.readText().trim()) {
                "true" -> ModuleExistence.Exists
                "false" -> ModuleExistence.Absent
                else -> null
            }
        } catch (e: Exception) {
            null
        }
    }

    private fun writeExistenceToFileCache(cacheDir: File, coordinate: String, fingerprint: String, existence: ModuleExistence) {
        val cacheFile = getExistenceCacheFile(cacheDir, coordinate, fingerprint)
        try {
            cacheFile.parentFile?.mkdirs()
            cacheFile.writeText((existence == ModuleExistence.Exists).toString())
        } catch (_: Exception) { }
    }

    /**
     * D7: the on-disk existence verdict is keyed by coordinate AND repository-list fingerprint
     * (`<coordinate>.<fingerprint>.exists`), never by coordinate alone -- a verdict probed against
     * one repository list must not be served to a build configured with a different one.
     */
    internal fun getExistenceCacheFile(cacheDir: File, coordinate: String, fingerprint: String): File {
        val safeKey = coordinate.replace(":", "_").replace(".", "_")
        return File(cacheDir, "$CACHE_DIR_NAME/$safeKey.$fingerprint.exists")
    }
}

/**
 * Compose Multiplatform group IDs that should be redirected for tvOS.
 */
object ComposeModules {
    val ALL = setOf(
        "org.jetbrains.compose.ui",
        "org.jetbrains.compose.foundation",
        "org.jetbrains.compose.runtime",
        "org.jetbrains.compose.material",
        "org.jetbrains.compose.material3",
        "org.jetbrains.compose.animation",
        "org.jetbrains.compose.components",
        "org.jetbrains.androidx.navigation",
        "org.jetbrains.androidx.lifecycle",
        "org.jetbrains.androidx.savedstate",
        "org.jetbrains.androidx.navigationevent",
        "org.jetbrains.androidx.navigation3",
        "org.jetbrains.compose.annotation-internal",
        "org.jetbrains.compose.collection-internal",
        "org.jetbrains.compose.material3.adaptive"
    )

    /**
     * Default group redirects whose target is NOT derived via [TvosArtifactMapping.mapGroupId]'s
     * `org.jetbrains` -> `dev.sajidali` prefix replace, because the source group isn't rooted at
     * `org.jetbrains` in the first place. `androidx.tv` is a Google coordinate, so its fork
     * target is a prepend (`androidx.tv` -> `dev.sajidali.androidx.tv`), not a replace -- these
     * entries are merged into the final group-mapping table as explicit, literal targets.
     *
     * `io.insert-koin` (Koin) and `io.coil-kt.coil3` (Coil) are third-party coordinates with the
     * same shape: neither is rooted at `org.jetbrains`, so each gets its own explicit, literal
     * fork target (`io.insert-koin` -> `dev.sajidali.koin`, `io.coil-kt.coil3` -> `dev.sajidali.coil3`).
     */
    val EXPLICIT_GROUP_TARGETS = mapOf(
        "androidx.tv" to "dev.sajidali.androidx.tv",
        "io.insert-koin" to "dev.sajidali.koin",
        "io.coil-kt.coil3" to "dev.sajidali.coil3"
    )
}

/**
 * Modules JetBrains already publishes for tvOS on Maven Central, with real `tvosArm64` and
 * `tvosSimulatorArm64` leaf artifacts (`<module>-tvosarm64` / `<module>-tvossimulatorarm64`
 * `.module` and `.klib` both present). These are out of scope for the fork: no
 * `dev.sajidali` twin is published for them and a consumer must resolve the plain
 * `org.jetbrains` coordinate. Every entry maps `group:module` to the FIRST version from which
 * every later version on Central was verified to carry both tvOS leaves (checked 2026-09-23,
 * against every published version at or above the floor). Below the floor the regular
 * redirect path (official-first check included) still applies, because some older lines
 * advertise tvOS in the root `.module` while the leaves 404 (e.g.
 * `lifecycle-viewmodel-compose` up to `2.11.0-beta02`).
 *
 * Precedence: an entry here wins over the built-in group and artifact coverage
 * ([ComposeModules], [ComposeArtifacts]), over `composeTvos.additionalGroups`, and over every
 * `composeTvos.versionMappings` key, wildcard or exact (a version mapping only chooses the
 * fork version to redirect to, and there is no fork artifact to redirect to). The only
 * override is an explicit per-module `composeTvos.additionalArtifacts` entry for the same
 * `group:module`, which is a deliberate opt-in to a custom target.
 *
 * Deliberately NOT listed: `org.jetbrains.androidx.navigationevent:navigationevent-compose`
 * (root `.module` advertises tvOS, leaves 404 through 1.1.0), `navigation-compose`,
 * `navigation3-ui`, and every compose ui/foundation/animation/material/material3/adaptive
 * module (no upstream tvOS at all). `org.jetbrains.compose.runtime:runtime-annotation` is not
 * listed either: its last published version (1.9.0-alpha03) has dangling tvOS leaves.
 */
object UpstreamTvosModules {
    val FIRST_VERSION_WITH_TVOS: Map<String, String> = mapOf(
        "org.jetbrains.compose.runtime:runtime" to "1.10.0-alpha01",
        "org.jetbrains.compose.runtime:runtime-saveable" to "1.10.0-alpha01",
        "org.jetbrains.compose.annotation-internal:annotation" to "1.10.0-alpha01",
        "org.jetbrains.compose.collection-internal:collection" to "1.10.0-alpha01",
        "org.jetbrains.androidx.lifecycle:lifecycle-common" to "2.9.0",
        "org.jetbrains.androidx.lifecycle:lifecycle-runtime" to "2.9.0",
        "org.jetbrains.androidx.lifecycle:lifecycle-runtime-compose" to "2.9.0",
        "org.jetbrains.androidx.lifecycle:lifecycle-viewmodel" to "2.9.0",
        "org.jetbrains.androidx.lifecycle:lifecycle-viewmodel-savedstate" to "2.9.0",
        "org.jetbrains.androidx.lifecycle:lifecycle-viewmodel-compose" to "2.11.0-rc01",
        "org.jetbrains.androidx.lifecycle:lifecycle-viewmodel-navigation3" to "2.11.0-rc01",
        "org.jetbrains.androidx.savedstate:savedstate" to "1.3.0",
        "org.jetbrains.androidx.savedstate:savedstate-compose" to "1.3.0",
        "org.jetbrains.androidx.navigation:navigation-common" to "2.9.0",
        "org.jetbrains.androidx.navigation:navigation-runtime" to "2.9.0",
        "org.jetbrains.androidx.window:window-core" to "1.4.0"
    )

    private val OFFICIAL_BY_FORK: Map<String, Pair<String, String>> =
        FIRST_VERSION_WITH_TVOS.keys.associate { key ->
            val (group, module) = key.split(":")
            "${TvosArtifactMapping.mapGroupId(group)}:$module" to (group to module)
        }

    /**
     * The official `group to module` a fork umbrella coordinate (`dev.sajidali.compose.runtime`,
     * `runtime`) stands in for, when it is a module listed here; `null` otherwise.
     */
    fun officialFor(forkGroup: String, forkModule: String): Pair<String, String>? =
        OFFICIAL_BY_FORK["$forkGroup:$forkModule"]

    /** One-line reason used by verbose logs and the end-of-build summary. */
    const val REASON = "JetBrains publishes tvOS artifacts for it upstream"

    /**
     * True when `group:module@version` must be left on the official coordinate. [module] may be
     * an umbrella (`runtime`) or a tvOS platform module (`runtime-tvosarm64`); the tvOS suffix
     * is stripped before lookup. [userArtifactOverrides] holds the `group:module` keys of the
     * consumer's own `additionalArtifacts`, the one opt-out (see class KDoc).
     */
    fun covers(
        group: String,
        module: String,
        version: String,
        userArtifactOverrides: Set<String> = emptySet()
    ): Boolean {
        val baseModule = TvosTargets.extractTvosSuffix(module)?.let { module.removeSuffix(it) } ?: module
        val key = "$group:$baseModule"
        if (key in userArtifactOverrides) return false
        val floor = FIRST_VERSION_WITH_TVOS[key] ?: return false
        if (version.isEmpty()) return false
        return ComposeVersions.compareVersions(version, floor) >= 0
    }
}

/**
 * Specific artifact mappings for non-standard module names.
 *
 * Every group referenced by an entry below (`androidx.navigation`, `androidx.lifecycle`,
 * `androidx.navigation3`, `androidx.savedstate`) is now also covered by a [ComposeModules.ALL]
 * group rule, so these per-artifact mappings are functionally redundant with the group rules
 * for redirect purposes. They are kept as-is (not removed): the settings plugin's group-rule
 * registration skips any artifact key already present in the artifact-mapping table
 * (`artifactMappings.containsKey(artifactKey)` guard in `ComposeTvosRedirectSettingsPlugin`),
 * so there's no double-handling, and artifact mappings drive the cheaper `withModule` rule
 * instead of the broader `all` rule the group mappings use.
 */
object ComposeArtifacts {
    private const val JETBRAINS_PREFIX = "org.jetbrains"
    private const val TARGET_PREFIX = "dev.sajidali"

    val ALL = setOf(
        "org.jetbrains.androidx.navigation:navigation-compose",
        "org.jetbrains.androidx.lifecycle:lifecycle-viewmodel-compose",
        "org.jetbrains.androidx.lifecycle:lifecycle-viewmodel-navigation3",
        "org.jetbrains.androidx.navigation3:navigation3-ui",
        "org.jetbrains.androidx.savedstate:savedstate-compose"
    )

    fun getTargetMapping(groupId: String, artifactId: String): Pair<String, String>? {
        val source = "$groupId:$artifactId"
        if (source !in ALL) return null
        val target = source.replace(JETBRAINS_PREFIX, TARGET_PREFIX)
        val parts = target.split(":")
        return if (parts.size == 2) Pair(parts[0], parts[1]) else null
    }
}

/**
 * Version pattern matching and mapping.
 *
 * Resolution falls through to the original requested version when no entry matches —
 * that's the same-version convention. Override exceptions live in the remote manifest
 * loaded by [VersionManifestLoader], not in code.
 */
object ComposeVersions {

    /**
     * Resolves the redirect target version for `groupId:artifactId@originalVersion`.
     *
     * Mapping keys are matched in six priority tiers, most specific tier first:
     *  1. Exact artifact match (`group:artifact:versionPattern`)
     *  2. Exact group match (`group:versionPattern`)
     *  3. Group pattern match (`group.*:versionPattern`)
     *  4. Global pattern (`*:versionPattern`)
     *  5. [targetVersionOverride], if set
     *  6. [originalVersion] itself (same-version convention)
     *
     * Within a single tier, more than one entry can match the same (groupId, originalVersion)
     * pair — e.g. two overlapping wildcard version patterns, or (in tier 3) two group patterns
     * that both cover groupId. Ties are broken deterministically by VERSION PATTERN specificity,
     * independent of the `versionMappings` map's iteration/insertion order:
     *  1. An exact version pattern (`versionPattern == originalVersion`, no wildcard) always
     *     beats a wildcard version pattern.
     *  2. Among wildcard version patterns (`X.*`), the longest literal prefix wins
     *     (e.g. `1.10.2.*` beats `1.10.*` beats `1.*`).
     *  3. `*` (match-anything) is the least specific version pattern.
     *  4. Any remaining tie (identical version-pattern specificity, e.g. two overlapping group
     *     patterns paired with the same version pattern text in tier 3) is broken by ascending
     *     lexicographic order of the raw map key. This ordering is arbitrary but stable, so
     *     resolution never depends on `Map` implementation or insertion order.
     */
    fun resolveVersion(
        groupId: String,
        artifactId: String,
        originalVersion: String,
        versionMappings: Map<String, String>,
        targetVersionOverride: String?
    ): String {
        // Priority 1: Exact artifact match (group:artifact:version)
        bestMatch(versionMappings) { parts ->
            parts.size == 3 &&
                parts[0] == groupId && parts[1] == artifactId &&
                matchesVersionPattern(originalVersion, parts[2])
        }?.let { return it }

        // Priority 2: Exact group match (group:version)
        bestMatch(versionMappings) { parts ->
            parts.size == 2 &&
                !parts[0].endsWith(".*") && parts[0] != "*" && parts[0] == groupId &&
                matchesVersionPattern(originalVersion, parts[1])
        }?.let { return it }

        // Priority 3: Group pattern match (group.*:version)
        bestMatch(versionMappings) { parts ->
            parts.size == 2 &&
                parts[0].endsWith(".*") && matchesGroupPattern(groupId, parts[0]) &&
                matchesVersionPattern(originalVersion, parts[1])
        }?.let { return it }

        // Priority 4: Global pattern (*:version)
        bestMatch(versionMappings) { parts ->
            parts.size == 2 && parts[0] == "*" && matchesVersionPattern(originalVersion, parts[1])
        }?.let { return it }

        // Priority 5: Override
        targetVersionOverride?.let { return it }

        // Priority 6: Original
        return originalVersion
    }

    /**
     * Scans [versionMappings] for every entry whose split key satisfies [matches] and returns
     * the target version of the most specific one, per the version-pattern specificity/lexicographic
     * tie-break rules documented on [resolveVersion]. Returns `null` when no entry matches.
     */
    private inline fun bestMatch(
        versionMappings: Map<String, String>,
        matches: (parts: List<String>) -> Boolean
    ): String? {
        var bestKey: String? = null
        var bestVersion: String? = null
        var bestSpecificity = Int.MIN_VALUE
        for ((key, targetVersion) in versionMappings) {
            val parts = key.split(":")
            if (!matches(parts)) continue
            val specificity = versionPatternSpecificity(parts.last())
            val currentBestKey = bestKey
            val isBetter = currentBestKey == null ||
                specificity > bestSpecificity ||
                (specificity == bestSpecificity && key < currentBestKey)
            if (isBetter) {
                bestKey = key
                bestVersion = targetVersion
                bestSpecificity = specificity
            }
        }
        return bestVersion
    }

    /**
     * Higher is more specific. Only meaningful for patterns that already satisfied
     * [matchesVersionPattern]: an exact literal (no wildcard) is maximally specific, `X.*`
     * wildcards rank by prefix length, and `*` is least specific.
     */
    private fun versionPatternSpecificity(pattern: String): Int = when {
        pattern == "*" -> -1
        pattern.endsWith(".*") -> pattern.length - 2
        else -> Int.MAX_VALUE
    }

    private fun matchesVersionPattern(version: String, pattern: String): Boolean {
        if (pattern == "*" || pattern == version) return true
        if (pattern.endsWith(".*")) {
            return version.startsWith("${pattern.dropLast(2)}.")
        }
        return false
    }

    private fun matchesGroupPattern(groupId: String, pattern: String): Boolean {
        if (pattern == "*" || pattern == groupId) return true
        if (pattern.endsWith(".*")) {
            return groupId.startsWith("${pattern.dropLast(2)}.")
        }
        return false
    }

    fun normalizeMappings(mappings: Map<String, String>): Map<String, String> =
        mappings.mapKeys { (key, _) -> if (!key.contains(":")) "*:$key" else key }

    /**
     * Inverse of [resolveVersion], used by [dev.sajidali.compose.tvos.TvosVariantInjectionRule]
     * when it maps a fork platform module's dependency on a fork umbrella
     * (`dev.sajidali.G:M:forkVersion`) back to the official umbrella it stands in for: the
     * OFFICIAL versions that [resolveVersion] could have redirected to [forkVersion] for
     * `groupId:artifactId`.
     *
     * The result always starts with [forkVersion] itself (the same-version convention, which
     * is what holds for almost every fork artifact), followed by the exact-version mapping keys
     * applicable to this module whose target is [forkVersion], highest version first. Wildcard
     * keys (`1.10.*`) describe a whole family of official versions and are not invertible, so
     * they contribute nothing here. Callers confirm each candidate by running [resolveVersion]
     * forward again and by probing that the official coordinate actually exists, so this list
     * is deliberately a superset of what will be accepted.
     */
    fun officialVersionCandidates(
        groupId: String,
        artifactId: String,
        forkVersion: String,
        versionMappings: Map<String, String>
    ): List<String> {
        val fromMappings = versionMappings.entries.asSequence()
            .filter { (_, target) -> target == forkVersion }
            .mapNotNull { (key, _) ->
                val parts = key.split(":")
                val pattern = parts.last()
                val scopeMatches = when (parts.size) {
                    3 -> parts[0] == groupId && parts[1] == artifactId
                    2 -> parts[0] == "*" || parts[0] == groupId || matchesGroupPattern(groupId, parts[0])
                    else -> false
                }
                pattern.takeIf { scopeMatches && it != "*" && !it.endsWith(".*") && it != forkVersion }
            }
            .distinct()
            .sortedWith { a, b -> compareVersions(b, a) }
            .toList()
        return listOf(forkVersion) + fromMappings
    }

    /**
     * Minimal version ordering for [officialVersionCandidates]: dot/dash-separated tokens are
     * compared numerically when both are numbers and lexicographically otherwise; a version
     * that ends where the other continues with a non-numeric token (`1.12.0` vs
     * `1.12.0-alpha03`) is the higher one, mirroring how a release outranks its pre-releases.
     */
    internal fun compareVersions(a: String, b: String): Int {
        val ta = a.split('.', '-')
        val tb = b.split('.', '-')
        for (i in 0 until maxOf(ta.size, tb.size)) {
            val x = ta.getOrNull(i)
            val y = tb.getOrNull(i)
            if (x == null) return if (y!!.toIntOrNull() == null) 1 else -1
            if (y == null) return if (x.toIntOrNull() == null) -1 else 1
            val nx = x.toIntOrNull()
            val ny = y.toIntOrNull()
            val cmp = when {
                nx != null && ny != null -> nx.compareTo(ny)
                nx != null -> 1
                ny != null -> -1
                else -> x.compareTo(y)
            }
            if (cmp != 0) return cmp
        }
        return 0
    }
}

/**
 * Utility functions for tvOS artifact detection and mapping.
 */
object TvosArtifactMapping {
    private const val SOURCE_PREFIX = "org.jetbrains"
    private const val TARGET_PREFIX = "dev.sajidali"

    fun isTvosArtifact(moduleName: String): Boolean =
        TvosTargets.matchesTvosSuffix(moduleName)

    fun isUmbrellaModule(moduleName: String): Boolean {
        val platformPatterns = listOf(
            Regex("-(ios|tvos|macos|watchos|linux|mingw|android|jvm|js|wasm)[A-Za-z0-9_]*$", RegexOption.IGNORE_CASE),
            Regex("-(desktop|native)$", RegexOption.IGNORE_CASE)
        )
        return platformPatterns.none { it.containsMatchIn(moduleName) }
    }

    fun isComposeGroup(groupId: String): Boolean = groupId in ComposeModules.ALL

    // Verified against the fork's coordinateRoot rewrite (JetBrainsPublication.mavenGroupFor,
    // see .superpowers/sdd/task-8a-report.md): the fork parameterizes only the ROOT segment
    // ("org.jetbrains" -> coordinateRoot="dev.sajidali") of both JETBRAINS_COMPOSE_GROUP_PREFIX
    // ("$coordinateRoot.compose.") and JETBRAINS_FORK_GROUP_PREFIX ("$coordinateRoot.androidx.");
    // everything after the root is untouched. A prefix-only string replace therefore reproduces
    // the fork's rewrite exactly for every group in ComposeModules.ALL, including the new
    // D14 groups, e.g. "org.jetbrains.androidx.lifecycle" -> "dev.sajidali.androidx.lifecycle"
    // and "org.jetbrains.compose.annotation-internal" -> "dev.sajidali.compose.annotation-internal".
    fun mapGroupId(sourceGroupId: String): String =
        sourceGroupId.replace(SOURCE_PREFIX, TARGET_PREFIX)
}

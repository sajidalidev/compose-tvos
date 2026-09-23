# Changelog

All notable changes to this project are documented in this file.

## [Unreleased]

## [1.5.0] - 2026-09-23

### Changed
- **Modules JetBrains already ships for tvOS are never redirected.** `runtime`,
  `runtime-saveable`, `annotation-internal:annotation`, `collection-internal:collection`, all
  `org.jetbrains.androidx.lifecycle` modules, `savedstate`, `savedstate-compose`,
  `navigation-common`, `navigation-runtime` and `window-core` have real `tvosArm64` and
  `tvosSimulatorArm64` artifacts on Maven Central, so the fork publishes no twin for them and the
  plugin keeps them on `org.jetbrains`. This wins over the built-in group coverage,
  `additionalGroups`, `additionalArtifacts` and every `versionMappings` key (wildcard or exact),
  with no exceptions; an `additionalArtifacts` entry naming one of them is ignored (logged once
  with `verbose = true`). Each entry carries the first
  version verified to ship tvOS leaves (`lifecycle-viewmodel-compose` and
  `lifecycle-viewmodel-navigation3` from `2.11.0-rc01`; earlier versions advertise tvOS but 404).
- A fork platform module's dependency on the fork umbrella of one of these modules
  (`dev.sajidali.compose.runtime:runtime`, `dev.sajidali.androidx.window:window-core`, ...) is
  now always rewritten to the official coordinate at the same version, without an existence
  probe. Before, a wildcard `versionMappings` key could reject the rewrite and leave the edge on a
  fork coordinate that is no longer published.
- With `verbose = true`, the end-of-build summary adds one line naming the modules left on
  `org.jetbrains` and why.

## [1.4.2] - 2026-09-04

### Fixed
- **The 1.4.0 fork-edge rewrite now fails closed (D7).** A fork tvOS platform module's dependency
  on a fork umbrella (`dev.sajidali.G:M:V`) is rewritten to the official umbrella
  (`org.jetbrains.G:M:V`) only when a configured repository *confirmed* that coordinate exists
  and its tvOS coverage is confirmed too (the fork publishes tvOS variants at the same
  `G:M:V`, or the official artifact's own tvOS variants and their `available-at` leaves are
  real). Previously an inconclusive existence probe (timeout, 5xx, 401/403, DNS failure) and
  `--offline` with nothing cached both counted as "exists", so one flaky repository was enough to
  rewrite `dev.sajidali.androidx.navigationevent:navigationevent-compose:1.1.1` to an
  `org.jetbrains.androidx.navigationevent:navigationevent-compose:1.1.1` that JetBrains never
  published (`Could not find ... required by dev.sajidali.compose.ui:ui-tvosarm64:1.12.0`), and
  the cacheable rule then froze that rewrite. Inconclusive edges are now left pointing at the
  fork umbrella (the pre-1.4.0 shape), reported at end of build as a WARN naming the exact
  coordinate, and turned into a build failure by `composeTvos.strictMode`.
- Existence verdicts cached under `~/.gradle/compose-tvos-redirect-cache-v4/` are now keyed by
  coordinate *and* a fingerprint of the configured repository list, so a verdict probed against
  one repository list is never served to a build configured with a different one.

## [1.4.1] - 2026-09-03

### Changed
- **The version manifest carries no mappings.** The fork now publishes JetBrains' exact versions
  for every module on the Compose 1.12 line (`material3:1.12.0-alpha03`,
  `navigation:2.10.0-alpha02`, `navigation3:1.2.0-alpha02`, alongside `compose:1.12.0`), so the
  same-version convention covers everything and all 12 previous mapping entries are gone.
- **No cross-version substitution, by policy.** A request for `1.12` resolves to `1.12`; a version
  the fork has not published now fails loudly naming the coordinate instead of resolving to a
  different version. Three of the removed entries served a *stable* request with an *alpha* build,
  which meant the tvOS graph compiled against a different API surface than every other target.
- **Compose Multiplatform 1.12.0 is the supported floor.** Older Compose lines are not
  back-published. Consumers on 1.9/1.10/1.11 must upgrade.
- `gradlePlugin` remains in the manifest. It is not a version mapping: it pins which
  `compose-gradle-plugin` the `org.jetbrains.compose` marker interception substitutes.


## [1.4.0]

### Fixed
- Shared source sets spanning tvOS and another platform (e.g. `commonMain` in an iosArm64 +
  tvosArm64 project, or `appleMain`) now compile cleanly even when they only reach a Compose
  module *transitively* (e.g. depending on `foundation`, which pulls in `ui`, which declares
  `androidx.compose.ui.Modifier`). Previously `compileCommonMainKotlinMetadata` could fail with
  hundreds of "Unresolved reference" errors for exactly this shape, even though the equivalent
  single-target `compileKotlinTvosArm64` compiled fine. Root cause: Kotlin Gradle Plugin's
  granular metadata transformation gates a shared source set's visibility into a dependency on
  every participating platform compilation resolving the SAME `group:module` identity for it;
  the fork's tvOS platform modules depended on other fork umbrellas
  (`dev.sajidali.compose.ui:ui-graphics`) while every other platform resolved the official ones
  (`org.jetbrains.compose.ui:ui-graphics`), so the gate dropped the dependency (and everything
  reachable only through it) from the shared source set's classpath entirely. Fix: the same
  component metadata rule now also rewrites a fork tvOS platform module's dependencies on other
  fork umbrellas back to the official umbrella each one mirrors, so every platform ends up
  resolving the identical `org.jetbrains.*` node. See `docs/how-it-works.md`'s "Shared source
  sets and the visibility identity gate" section for the full mechanism.

## [1.3.0] - 2026-07-10

### Added
- `io.insert-koin` and `io.coil-kt.coil3` are now default redirect groups with zero consumer
  config, following the same explicit-group-target pattern added for `androidx.tv` in 1.2.0:
  `io.insert-koin` -> `dev.sajidali.koin` and `io.coil-kt.coil3` -> `dev.sajidali.coil3`, merged
  into the default group mappings ahead of a consumer's own `additionalGroups` (which can still
  override either). Pairs with the fork's `dev.sajidali.koin` (Koin, `4.2.0`, tvOS-only modules)
  and `dev.sajidali.coil3` (Coil, `3.5.0`) artifacts, both following the same-version convention
  so no manifest change is needed.

## [1.2.0] - 2026-07-08

### Added
- `androidx.tv:tv-material` is now a default redirect group with zero consumer config: it's
  covered by a new explicit group target (`androidx.tv` -> `dev.sajidali.androidx.tv`) merged
  into the default group mappings, distinct from the `org.jetbrains`-only `ComposeModules.ALL` /
  `mapGroupId` path since `androidx.tv` is a Google coordinate whose fork target is a prepend,
  not a prefix replace. A consumer's own `additionalGroups` can still override it.

## [1.1.1] - 2026-07-07

### Added
- Ecosystem: the `dev.sajidali` fork now publishes `compose.material3.adaptive` (`adaptive`,
  `adaptive-layout`, `adaptive-navigation`, `adaptive-navigation3`, `1.3.0-beta02`),
  `material3-adaptive-navigation-suite` (`1.5.0-alpha22`), and `androidx.window:window-core`
  (`1.6.0-alpha02`, now built with a real tvOS Kotlin/Native target). No plugin code change was
  needed — the same-version convention covers `adaptive`, and `window-core` is picked up
  transitively via the fork's own module metadata.

### Fixed
- Official-first now verifies advertised platform artifacts exist; dangling upstream metadata
  (e.g. `org.jetbrains.androidx.lifecycle:lifecycle-viewmodel-compose:2.11.0-beta01`'s tvOS
  variants on Maven Central, whose advertised platform module 404s on every repository) no
  longer breaks resolution — the fork serves those targets instead. Previously, both
  official-first mechanisms (the metadata-rule variant injection and the project-level
  dependency substitution) trusted an official umbrella's advertised `available-at` tvOS
  variant at face value; if the target module it pointed at didn't actually exist, injection and
  substitution were both skipped and resolution failed on the phantom coordinate instead of
  falling through to the fork.
- The variant-discovery and version-manifest disk caches now live under a new
  `compose-tvos-redirect-cache-v4` directory (bumped from `v3`; old caches are ignored
  harmlessly, exactly like the earlier v1/v2 → v3 bump). A cache file written by a 1.1.0 plugin
  predates the `available-at` group/version fields above and would otherwise silently decode
  them as `null`, defeating the dangling-metadata existence check just fixed for anyone with a
  warm 1.1.0 cache.
- The dangling-metadata fix no longer de-tunes an official umbrella's advertised variant when
  the fork has no replacement to offer for that same native target: doing so previously turned a
  recognizable "target module not found" resolution failure into an unhelpful "no matching
  variant" one, with nothing gained in exchange.

## [1.1.0] - 2026-07-06

### Added
- GradleTestKit functional test suite covering end-to-end plugin behavior.
- Offline support for the remote version-mapping manifest.
- End-of-build diagnostics summary.
- WARN-level logging when tvOS artifacts are missing (only surfaced for projects that declare tvOS targets).
- `strictMode` option.
- Deterministic tie-breaking for version-mapping resolution.
- Redirect coverage expanded from 8 to 15 groups: lifecycle, savedstate, navigationevent, navigation3, annotation-internal, collection-internal, material3.adaptive.
- `org.jetbrains.compose` plugin-marker interception: `plugins { id("org.jetbrains.compose") }` in consumer project build scripts is now transparently substituted (via `pluginManagement.resolutionStrategy.eachPlugin`) to the tvOS-patched `dev.sajidali.compose:compose-gradle-plugin` fork, giving tvOS resource packaging support with no consumer-side plugin-id change. Version resolution: `composeGradlePluginVersion` extension property -> manifest `gradlePlugin` field -> requested version (same-version convention). Opt out with `interceptComposeGradlePlugin.set(false)`. When a consumer declares no `pluginManagement.repositories` of their own, Gradle Plugin Portal is added first so the interception never silently disables portal fallback for the consumer's other plugins.
- "Official-first" tvOS resolution: both the metadata-rule variant injection and the project-level dependency substitution now check whether the requested official JetBrains artifact already ships a genuine tvOS `klib` before ever introducing a `dev.sajidali` coordinate — needed as JetBrains itself starts shipping real tvOS variants for some artifacts (e.g. `org.jetbrains.compose.runtime`); without it, unconditional injection produced a duplicate, identically-attributed Gradle variant and an unresolvable ambiguity error.

### Changed
- Gradle Module Metadata is now parsed with a real JSON parser.
- The variant disk cache is now JSON-based (cache directory v3; old caches are ignored harmlessly).
- All metadata rules are consolidated into a single cacheable, class-based rule (configuration-cache friendly).
- Caches now respect `GRADLE_USER_HOME`.
- HTTP fetches follow redirects and honor `--offline`.
- Empty tvOS variant discovery (an artifact confirmed, via a successful fetch, to have no tvOS variant at a given version) is now cached as a genuine success outcome distinct from a transient fetch failure, so a build no longer re-issues a network request every time for an artifact already known to lack tvOS support.
- The end-of-build diagnostics summary now shares one bookkeeping model between the metadata-rule injection path and the dependency-substitution path, so both official-first mechanisms are reflected in the same summary/WARN block instead of only one of them.
- The diagnostics WARN block (and `strictMode` failure message) no longer lists conflict-resolution-loser candidate versions — module versions a metadata rule was asked about while Gradle explored the dependency graph, but that were never the version conflict resolution actually kept — as if they were real gaps; a module with no working version anywhere still warns.

### Removed
- The standalone `dev.sajidali.compose-tvos-project` plugin id is no longer published. It was a no-op without the settings plugin. The 1.0.0 marker remains on the Gradle Plugin Portal but is deprecated — apply only `dev.sajidali.compose-tvos` in `settings.gradle.kts`.

## [1.0.0]

- Initial release.

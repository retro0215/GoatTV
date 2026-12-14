# Brand features: one configuration for four brands

GoatTV, AllAccess, 5Star Ultra and Supreme TV are built from the same source. They get the same approved core functionality.

- GoatTV (`goat`) is the **primary brand**: features are developed and physically tested there first.
- That does **not** make approved features GoatTV-exclusive.

This page describes how that is enforced. The project is FOUR-BRAND-FEATURE-PARITY, phase BP2, set up 13 Dec 2026.

## Where features are declared

[`app/brand-features.json`](../app/brand-features.json) is the only place a customer feature flag is declared.

- `app/build.gradle.kts` generates every feature `BuildConfig` boolean from it:
  - defaults in `defaultConfig`;
  - per-brand values through `brandFeatureFlags("<brand>")` in each flavor;
  - build-type overrides through `brandFeatureBuildTypeFlags("<type>")`.
- **Never add `buildConfigField("boolean", …)` for a feature by hand.** The build and the tests reject it.

Each feature has a status:

| Status | Meaning | Required fields | Allowed in a release |
|---|---|---|---|
| `shared` | One value for all four brands. This is the normal state of every approved feature. | `value`, `summary`, `approval` | yes |
| `experimental` | Temporarily on for the primary brand only, while it is validated. Off for the other brands. | `brands: {"goat": true}`, `summary`, `owner`, `reviewBy` (YYYY-MM-DD), `promotion` | **no**: promote it to `shared` (or switch it off) first |
| `exception` | An intentional, documented brand difference. | `default`, `brands`, `summary`, `reason`, `approval`; optional `releaseBlocking`, `reviewBy`, `resolution` | yes, unless `releaseBlocking` is true or `reviewBy` has passed |

Optional `buildTypes` (for example `{"tutorialTest": true}`) overrides the value for one build type in every brand. AGP gives a build type precedence over a flavor. The isolated GoatTV Test APK uses it.

## Lifecycle of a new feature

1. **Develop.** Add the flag as `experimental`, with `brands: {"goat": true}`, an owner, a review date and a promotion plan. GoatTV debug and test builds have it; the other brands compile it off.
2. **Validate** on GoatTV devices.
3. **Approve and promote.** Change it to `shared` with `value: true` and record the approval. All four brands get it in the same commit.
4. **Release.** Release-gated builds (`-Powntv.releaseGate=true`) refuse while any feature is still `experimental`. Nobody has to remember to enable the other brands; the release cannot be built until it is done.

A feature that should really stay different for some brand becomes an `exception`. It needs a written reason and an approval, and it must be listed in the exception table below.

## Automated checks

| Check | Where | Fails when |
|---|---|---|
| Configuration validation | `app/build.gradle.kts`, every Gradle run | malformed file; a shared feature with per-brand values; an experimental feature on for a non-primary brand or missing owner/reviewBy/promotion; an exception with no difference, reason or approval; a flag that is both feature and infrastructure |
| `verifyBrandFeatures<Variant>` | before every variant build (`pre<Variant>Build`) | the variant's compiled BuildConfig booleans differ from the file (for example a flag set by hand in a flavor), or a BuildConfig boolean is not declared |
| Release gate | `-Powntv.releaseGate=true` or `OWNTV_RELEASE_GATE=true`: tag builds and signed RCs in `android.yml`, every build in `release-four-brands.yml` (BP3, see [brand-release-workflow.md](brand-release-workflow.md)) | any `experimental` feature; any `exception` with `releaseBlocking: true`; any `reviewBy` in the past |
| `BrandFeatureManifestTest` | unit tests of every brand (and GoatTV Test) | this brand's BuildConfig differs from the file; an undeclared BuildConfig field; a hand-written feature flag in the build script; an undocumented exception or identity field |

Feature tests assert through the test helper `core/brand/BrandFeatureManifest.kt`, never through text in `build.gradle.kts`.

## Current feature exceptions

| Flag | Brands | Reason | Status |
|---|---|---|---|
| _(none)_ | | | |

There are no feature exceptions. The four Sports device-layer switches (`SPORTS_FEED_OVERLAY`, `SPORTS_FEED_HYBRID`, `SPORTS_ESPN_NETWORK`, `SPORTS_FEED_CHANNEL_MATCH`) became `shared` (true) for all four brands on 13 Dec 2026 (owner: "Sports parity; ESPN activation per brand stays server-side"). `SportsFeedFlags` no longer checks `SPORTS_CHANNEL_BRAND == "goat"`; it only needs a valid backend brand id, which every brand has.

Shared but tutorialTest-only: `SPORTS_FEED_FIXTURES` (off in every customer build). Off everywhere: `SPORTS_FEED_PERSIST`.

### Operational, server-side (not a build difference): the Sports device-feed grant

All four APKs contain the same Sports code. Whether a brand's devices actually **run** the device layer (live device scores, device-discovered games, device ESPN scoreboard requests, the channel match for discovered games) is decided by the Sports backend, per brand, at runtime:

- `SPORTS_DEVICE_FEED=on|off` (default off) and `SPORTS_DEVICE_FEED_BRANDS` (comma list; **default `goat`**).
- Every `/sports/home` and `/sports/events` answer carries `deviceFeed`; it is a grant only when the switch is on **and** the request's `?brand=` is in the list. Every other answer is `{enabled:false}`.
- The app fails closed: no grant, `{enabled:false}`, an expired grant (2-minute lifetime, counted on the device's monotonic clock), an unreachable backend or an invalid answer all mean OFF, with zero ESPN requests (`SportsFeedFlags.network()`, re-checked inside `OkHttpEspnTransport` before every call).
- Adding a brand to `SPORTS_DEVICE_FEED_BRANDS` is an owner decision (ESPN authorization for that brand) and is reversible without an app release. It is the owner's operational control, not a brand-features.json entry.

## Intentional identity differences (not features)

These differ per brand on purpose and are declared under `identity` in the JSON file:

| BuildConfig field | Purpose |
|---|---|
| `RELEASE_TAG_PREFIX` | Updater tag prefix: `v`, `allaccess-v`, `5star-v`, `supreme-v` |
| `REPO_PATH` | Updater release repository (`retro0215/GoatTV` for all four) |
| `UPDATE_APK_PREFIX` | Updater APK asset name prefix |
| `BRAND_UA` | Brand name in the HTTP user agent |
| `SPORTS_CHANNEL_BRAND` | Backend brand id sent to the Sports API |
| `PUSHWOOSH_APP_ID` | The brand's Pushwoosh application |
| `FCM_SENDER_ID` | The brand's Firebase sender |
| `DEFAULT_ACCENT` | Default theme accent (Supreme TV: RED) |

These also differ per brand on purpose:
- package name (`applicationId`) and signing key;
- launcher icons, splash, wordmark, TV banner, app name and About text (`src/<brand>/res`);
- the Pushwoosh token, notification channel and banner (`src/<brand>/java`, `src/<brand>/AndroidManifest.xml`);
- `google-services.json`;
- backend content scoped by brand id (Rooms, promotions, events, tutorials, channel catalog).

Infrastructure booleans (`DEBUG`, `ISOLATED_TEST_BUILD`, `PUSHWOOSH_ENABLED`, `DIAGNOSTIC_BUILD`, `DEV_TOOLS`) are build plumbing. They are not customer features and are the same for every brand of a given build type.

## History

- 4.6.2–4.6.3: seven features stayed GoatTV-only as "GoatTV first" and were never promoted: `NAV_FAVORITES_SEARCH_TABS`, `AUDIO_STEREO_RECOVERY`, `VOD_AUDIO_SELECTION_CARRY`, `VOD_MAIN_AUDIO_GUARD`, `LIVE_MAIN_AUDIO_GUARD`, `AUDIO_OUTPUT_RECOVERY`, `VIDEO_ONLY_DECODER_ORDER`. Root cause: FOUR-BRAND-PARITY-AUDIT, 13 Dec 2026.
- BP1 (13 Dec 2026, owner-approved): all seven became `shared` for all four brands.
- Sports parity (13 Dec 2026, owner-approved): the four Sports device-layer switches became `shared`; per-brand activation moved entirely to the server-side grant above.

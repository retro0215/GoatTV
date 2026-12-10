import java.io.ByteArrayOutputStream
import java.util.Base64
import java.util.Properties
import javax.inject.Inject
import org.gradle.process.ExecOperations

// Packaged locale qualifiers are read from tools/i18n/locales.json entries where packaged = true.
// The build consumes the ``resourceQualifier`` field specifically (NOT languageTag, NOT weblateCode): a
// runtime BCP-47 tag fed straight into localeFilters is the bug this schema exists to prevent.
// Parsing uses groovy.json.JsonSlurper, available on every Gradle build script classpath.
val localesCatalogueFile = rootProject.file("tools/i18n/locales.json")
@Suppress("UNCHECKED_CAST")
val packagedLocaleQualifiers: Set<String> = run {
    if (!localesCatalogueFile.isFile) return@run emptySet()
    val raw = groovy.json.JsonSlurper().parseText(localesCatalogueFile.readText()) as List<Map<String, Any>>
    raw.mapNotNull { entry ->
        if ((entry["packaged"] as? Boolean) == true) entry["resourceQualifier"] as? String else null
    }.toSet()
}

// Load local.properties for the Pushwoosh Device API Token (not committed).
val localProperties = Properties().apply {
    val f = rootProject.file("local.properties")
    if (f.isFile) f.inputStream().use { load(it) }
}
val pushwooshToken = providers.environmentVariable("PUSHWOOSH_DEVICE_API_TOKEN").orNull
    ?: localProperties.getProperty("PUSHWOOSH_DEVICE_API_TOKEN")
    ?: ""
val goatPushwooshToken = providers.environmentVariable("PUSHWOOSH_GOAT_DEVICE_API_TOKEN").orNull
    ?: localProperties.getProperty("PUSHWOOSH_GOAT_DEVICE_API_TOKEN")
    ?: ""
val fivestarPushwooshToken = providers.environmentVariable("PUSHWOOSH_5STAR_DEVICE_API_TOKEN").orNull
    ?: localProperties.getProperty("PUSHWOOSH_5STAR_DEVICE_API_TOKEN")
    ?: ""
val supremePushwooshToken = providers.environmentVariable("PUSHWOOSH_SUPREME_DEVICE_API_TOKEN").orNull
    ?: localProperties.getProperty("PUSHWOOSH_SUPREME_DEVICE_API_TOKEN")
    ?: ""

/** Fail builds if a required Device API Token is missing from local.properties. */
abstract class VerifyPushwooshToken : DefaultTask() {
    @get:Input
    abstract val token: Property<String>

    @get:Input
    abstract val brand: Property<String>

    @TaskAction
    fun verify() {
        if (token.get().isBlank()) {
            val key = when (brand.get().lowercase()) {
                "allaccess" -> "PUSHWOOSH_DEVICE_API_TOKEN"
                "goat" -> "PUSHWOOSH_GOAT_DEVICE_API_TOKEN"
                "fivestar" -> "PUSHWOOSH_5STAR_DEVICE_API_TOKEN"
                "supreme" -> "PUSHWOOSH_SUPREME_DEVICE_API_TOKEN"
                else -> "PUSHWOOSH_${brand.get().uppercase()}_DEVICE_API_TOKEN"
            }
            throw GradleException(
                "\n\n  ERROR: $key is missing or blank.\n" +
                "  This is required for ${brand.get()} builds to avoid 401 Unauthorized errors.\n" +
                "  - LOCAL: Add $key=<token> to local.properties\n" +
                "  - CI: Set $key environment variable or GitHub Secret\n"
            )
        }
    }
}

plugins {
    alias(libs.plugins.android.application)
    alias(libs.plugins.kotlin.serialization)
    // Kotlin is provided by AGP 9's built-in Kotlin support. KSP 2.3.6+ is compatible with it.
    alias(libs.plugins.compose.compiler)
    alias(libs.plugins.ksp)
    // Consumes :baselineprofile's output and packages it as baseline.prof (audit ST1).
    alias(libs.plugins.baselineprofile)
}

android {
    namespace = "tv.own.owntv"
    // 4.6.5: libmpv 1.1.0's AAR metadata requires compileSdk >= 37. Compile-time only: targetSdk and
    // minSdk (runtime behaviour, supported devices) are unchanged.
    compileSdk {
        version = release(37)
    }

    // Signing credentials AND local-only build switches, kept in a standalone properties file OUTSIDE
    // the repo. Gradle only reads gradle.properties from GRADLE_USER_HOME or the project dir, so this
    // one is loaded by hand. Declared here because defaultConfig below already needs it.
    val localSigningProps = Properties().apply {
        val f = File("E:/MEGA/CODE/OwnTV_Gradle/owntv-signing.properties")
        if (f.isFile) f.inputStream().use { load(it) }
    }

    // Video Tutorials staging catalog (DEBUG builds only, see VideoTutorialsEndpoints). Resolved inside
    // defaultConfig (next to the production Supabase values it is checked against) and applied only to
    // the debug build type below; release variants always get empty strings.
    var tutorialsStagingUrl = ""
    var tutorialsStagingKey = ""

    defaultConfig {
        minSdk = 24
        targetSdk = 36
        // CI injects these from the git tag (see .github/workflows/android.yml) so releases never
        // need a manual edit here. The fallbacks are only used for local/debug builds ÃƒÆ’Ã‚Â¢ÃƒÂ¢Ã¢â‚¬Å¡Ã‚Â¬ÃƒÂ¢Ã¢â€šÂ¬Ã‚Â pinned HIGH
        // (99999, mirroring versionName 99.99.99) so a local/debug APK is always "newer" than any
        // published release and installs straight over it (no INSTALL_FAILED_VERSION_DOWNGRADE).
        versionCode = (System.getenv("VERSION_CODE") ?: "99999").toInt()
        // CI injects VERSION_NAME from the git tag for releases. The fallback is only ever used by
        // LOCAL builds (i.e. debug), so we pin it to 99.99.99 ÃƒÆ’Ã‚Â¢ÃƒÂ¢Ã¢â‚¬Å¡Ã‚Â¬ÃƒÂ¢Ã¢â€šÂ¬Ã‚Â that way a dev build is always "newer"
        // than any published release and the in-app updater never offers an "update" while developing.
        versionName = System.getenv("VERSION_NAME") ?: "99.99.99"
        // UPD-005: every CI build (tag, release candidate or branch) is held to the versionCode scheme
        // MAJOR*10000 + MINOR*100 + PATCH, unique only while MINOR and PATCH stay within 0..99. Before, only the
        // release-candidate path checked it: a tag like v4.100.0 built 50000, colliding with 5.0.0.
        checkReleaseVersionScheme(System.getenv("VERSION_NAME"), System.getenv("VERSION_CODE"))

        // Opt-in local diagnostic APKs keep the rolling playback trace enabled even when they are
        // release-signed (so they can update an installed production build without changing its data).
        buildConfigField(
            "boolean",
            "DIAGNOSTIC_BUILD",
            (providers.gradleProperty("diagnosticBuild").orNull == "true").toString(),
        )

        // Maintainer-only tools (today: the "Rebuild Now Trending" button in Home settings, which
        // bypasses the multi-day Trending fetch timer so a reported problem can be reproduced on the
        // spot). Off unless `owntv.devTools=true` is set as a Gradle property or in the out-of-repo
        // properties file, so CI and every published APK compile it out ÃƒÆ’Ã‚Â¢ÃƒÂ¢Ã¢â‚¬Å¡Ã‚Â¬ÃƒÂ¢Ã¢â€šÂ¬Ã‚Â R8 drops the dead branch.
        buildConfigField(
            "boolean",
            "DEV_TOOLS",
            (
                (
                    providers.gradleProperty("owntv.devTools").orNull
                        ?: localSigningProps.getProperty("owntv.devTools")
                    ) == "true"
                ).toString(),
        )

        // Shared secret the default metadata Worker's edge rule requires (`x-owntv-key`). NEVER in the
        // repo: env var (how CI injects the GitHub secret) > Gradle property > the out-of-repo properties
        // file, exactly like the signing values below. Fork CI and fresh clones resolve "" and keep
        // working ÃƒÆ’Ã‚Â¢ÃƒÂ¢Ã¢â‚¬Å¡Ã‚Â¬ÃƒÂ¢Ã¢â€šÂ¬Ã‚Â a blank key makes the app fall back to the unprotected workers.dev base URL.
        val edgeKey = System.getenv("OWNTV_EDGE_KEY")
            ?: providers.gradleProperty("owntv.edgeKey").orNull
            ?: localSigningProps.getProperty("owntv.edgeKey")
            ?: ""
        buildConfigField("String", "TMDB_EDGE_KEY", "\"${edgeKey.replace("\\", "\\\\").replace("\"", "\\\"")}\"")

        val supabaseUrl = System.getenv("SUPABASE_URL")
            ?: providers.gradleProperty("supabaseUrl").orNull
            ?: localSigningProps.getProperty("supabaseUrl")
            ?: localProperties.getProperty("SUPABASE_URL")
            ?: localProperties.getProperty("supabaseUrl")
            ?: ""
        buildConfigField("String", "SUPABASE_URL", "\"${supabaseUrl.replace("\\", "\\\\").replace("\"", "\\\"")}\"")

        val supabaseAnonKey = System.getenv("SUPABASE_ANON_KEY")
            ?: providers.gradleProperty("supabaseAnonKey").orNull
            ?: localSigningProps.getProperty("supabaseAnonKey")
            ?: localProperties.getProperty("SUPABASE_ANON_KEY")
            ?: localProperties.getProperty("supabaseAnonKey")
            ?: ""
        buildConfigField("String", "SUPABASE_ANON_KEY", "\"${supabaseAnonKey.replace("\\", "\\\\").replace("\"", "\\\"")}\"")

        // Never in the repo: Gradle property > the out-of-repo properties file > local.properties. Blank =
        // no staging; a debug build then reads production exactly like a release build.
        tutorialsStagingUrl = (
            providers.gradleProperty("owntv.tutorialsStagingUrl").orNull
                ?: localSigningProps.getProperty("owntv.tutorialsStagingUrl")
                ?: localProperties.getProperty("TUTORIALS_STAGING_URL")
                ?: ""
            ).trim().trimEnd('/')
        tutorialsStagingKey = (
            providers.gradleProperty("owntv.tutorialsStagingAnonKey").orNull
                ?: localSigningProps.getProperty("owntv.tutorialsStagingAnonKey")
                ?: localProperties.getProperty("TUTORIALS_STAGING_ANON_KEY")
                ?: ""
            ).trim()
        if (tutorialsStagingUrl.isNotEmpty() || tutorialsStagingKey.isNotEmpty()) {
            val refPattern = Regex("^https://([a-z0-9]{20})[.]supabase[.]co$")
            val stagingRef = refPattern.matchEntire(tutorialsStagingUrl)?.groupValues?.get(1)
                ?: throw GradleException("Video Tutorials staging URL must be https://<project-ref>.supabase.co")
            if (stagingRef == refPattern.matchEntire(supabaseUrl.trim().trimEnd('/'))?.groupValues?.get(1)) {
                throw GradleException("Video Tutorials staging URL is the PRODUCTION Supabase project; refusing.")
            }
            if (tutorialsStagingKey.isEmpty() || tutorialsStagingKey.startsWith("sb_secret_")) {
                throw GradleException("Video Tutorials staging key must be the staging anon/publishable key, never a secret key.")
            }
            if (tutorialsStagingKey.startsWith("eyJ")) {
                val payload: String = runCatching {
                    String(Base64.getUrlDecoder().decode(tutorialsStagingKey.split(".")[1]))
                }.getOrDefault("")
                if (!Regex("\"role\"[ ]*:[ ]*\"anon\"").containsMatchIn(payload)) {
                    throw GradleException("Video Tutorials staging key is not an anon key (service_role keys are refused).")
                }
            }
        }
        buildConfigField("String", "TUTORIALS_STAGING_URL", "\"\"")
        buildConfigField("String", "TUTORIALS_STAGING_ANON_KEY", "\"\"")
        // True only in the `tutorialTest` build type below (isolated side-by-side test APK).
        buildConfigField("boolean", "ISOLATED_TEST_BUILD", "false")

        if (supabaseUrl.isBlank() || supabaseAnonKey.isBlank()) {
            throw GradleException(
                "\n\n  ERROR: SUPABASE_URL or SUPABASE_ANON_KEY is missing or blank.\n" +
                "  Add them to local.properties in the project root:\n" +
                "  SUPABASE_URL=<real project URL>\n" +
                "  SUPABASE_ANON_KEY=<real anon/publishable key>\n"
            )
        }

        buildConfigField("boolean", "PUSHWOOSH_ENABLED", "false")
        buildConfigField("String", "PUSHWOOSH_APP_ID", "\"\"")
        // Player "No sound? Switch to stereo" action. Off by default; enabled per brand below while it is
        // validated (GoatTV first), so the other brands ship no behaviour change from the shared code.
        buildConfigField("boolean", "AUDIO_STEREO_RECOVERY", "false")
        // Movies & Series: keep the customer's audio-track pick across mpv/ExoPlayer switches and reset it for
        // every new item. Off by default; enabled per brand below while it is validated (GoatTV first).
        buildConfigField("boolean", "VOD_AUDIO_SELECTION_CARRY", "false")
        // Movies & Series: if the engine starts on a track identified as commentary/audio description, move
        // to the normal soundtrack once. Off by default; enabled per brand below (GoatTV first).
        buildConfigField("boolean", "VOD_MAIN_AUDIO_GUARD", "false")
        // Live TV & Multiscreen (AUDIO-010): the same guard for live playback. Off by default; GoatTV first.
        buildConfigField("boolean", "LIVE_MAIN_AUDIO_GUARD", "false")
        // Live TV (AUDIO-002): rebuild after a dead-object audio error drops the output to PCM-only. Off by default.
        buildConfigField("boolean", "AUDIO_OUTPUT_RECOVERY", "false")
        // AUDIO-005: "Hardware decoding" reorders video decoders only, not audio ones. Off by default.
        buildConfigField("boolean", "VIDEO_ONLY_DECODER_ORDER", "false")
        // Series: remember the audio language a customer picks in a series (per profile, playlist and series) and
        // prefer it on every later episode. Off by default; enabled per brand below (all four, approved together).
        buildConfigField("boolean", "SERIES_AUDIO_MEMORY", "false")
        // Navigation: Favorites first in the rail, the football Sports icon, and (later phases) the tabbed
        // Favorites and Search screens. Off by default; enabled per brand below (GoatTV first).
        buildConfigField("boolean", "NAV_FAVORITES_SEARCH_TABS", "false")
        buildConfigField("String", "FCM_SENDER_ID", "\"\"")
        buildConfigField("String", "DEFAULT_ACCENT", "\"TEAL\"")
        // Sports event channels (Phase C2): the brand sent as ?brand= to the Sports API. Empty = this
        // build never requests channel data (only flavors with a curated channel index set it).
        buildConfigField("String", "SPORTS_CHANNEL_BRAND", "\"\"")
        // Device-side Sports layer (features/sports/live/SportsFeedFlags.kt), GoatTV brand only. All off here, so
        // 5Star, AllAccess and Supreme TV never enable it; the goat flavor turns on overlay, hybrid, ESPN networking
        // and SB-069 Option C channel match (4.6.3 customer activation) and the tutorialTest build type (GoatTV
        // Test) turns them on for testing. Live requests still need the backend's remote grant.
        buildConfigField("boolean", "SPORTS_FEED_OVERLAY", "false")
        buildConfigField("boolean", "SPORTS_FEED_HYBRID", "false")
        buildConfigField("boolean", "SPORTS_ESPN_NETWORK", "false")
        buildConfigField("boolean", "SPORTS_FEED_CHANNEL_MATCH", "false")
        // Sports fixture mode (saved ESPN scoreboards + mocked Option C answers, src/tutorialTest only): false in
        // every build type except tutorialTest, where it is still OFF until switched on over adb.
        buildConfigField("boolean", "SPORTS_FEED_FIXTURES", "false")
        // Persistent device score cache (SportsScoreCache): false in EVERY build, GoatTV Test included, until written
        // ESPN caching authorization is confirmed. Even where true it also needs the grant's `config.cacheEnabled` and
        // a valid grant before anything is stored or shown. No adb or test override exists.
        buildConfigField("boolean", "SPORTS_FEED_PERSIST", "false")
        // Diagnostic Center speed test: the ONE place the public test-file host is set (no credentials —
        // the objects are public). Production Cloudflare R2 custom domain; ping.bin and speedtest.bin are
        // derived from it (SpeedTestEndpoint). Never shown to customers or included in reports.
        buildConfigField("String", "SPEED_TEST_BASE_URL", "\"https://goattv-speed.net\"")

        testInstrumentationRunner = "androidx.test.runner.AndroidJUnitRunner"
    }

    // Release signing helpers and configs. Defined here so flavors can reference them below.
    fun signingValue(env: String, property: String): String? =
        providers.environmentVariable(env).orNull?.takeIf { it.isNotBlank() }
            ?: providers.gradleProperty(property).orNull?.takeIf { it.isNotBlank() }
            ?: localSigningProps.getProperty(property)?.takeIf { it.isNotBlank() }
            ?: localProperties.getProperty(env)?.takeIf { it.isNotBlank() }
            ?: localProperties.getProperty(property)?.takeIf { it.isNotBlank() }

    signingConfigs {
        val goatFile = signingValue("KEYSTORE_FILE", "owntv.keystoreFile")
        if (goatFile != null) {
            create("goat") {
                storeFile = rootProject.file(goatFile)
                storePassword = signingValue("KEYSTORE_PASSWORD", "owntv.keystorePassword")
                keyAlias = signingValue("KEY_ALIAS", "owntv.keyAlias")
                keyPassword = signingValue("KEY_PASSWORD", "owntv.keyPassword")
            }
        }
        val fivestarFile = signingValue("FIVESTAR_KEYSTORE_FILE", "fivestar.keystoreFile")
        if (fivestarFile != null) {
            create("fivestar") {
                storeFile = rootProject.file(fivestarFile)
                storePassword = signingValue("FIVESTAR_KEYSTORE_PASSWORD", "fivestar.keystorePassword")
                keyAlias = signingValue("FIVESTAR_KEY_ALIAS", "fivestar.keyAlias")
                keyPassword = signingValue("FIVESTAR_KEY_PASSWORD", "fivestar.keyPassword")
            }
        }
        val allaccessFile = signingValue("ALLACCESS_KEYSTORE_FILE", "allaccess.keystoreFile")
        if (allaccessFile != null) {
            create("allaccess") {
                storeFile = rootProject.file(allaccessFile)
                storePassword = signingValue("ALLACCESS_KEYSTORE_PASSWORD", "allaccess.keystorePassword")
                keyAlias = signingValue("ALLACCESS_KEY_ALIAS", "allaccess.keyAlias")
                keyPassword = signingValue("ALLACCESS_KEY_PASSWORD", "allaccess.keyPassword")
            }
        }
        val supremeFile = signingValue("SUPREME_KEYSTORE_FILE", "supreme.keystoreFile")
        if (supremeFile != null) {
            create("supreme") {
                storeFile = rootProject.file(supremeFile)
                storePassword = signingValue("SUPREME_KEYSTORE_PASSWORD", "supreme.keystorePassword")
                keyAlias = signingValue("SUPREME_KEY_ALIAS", "supreme.keyAlias")
                keyPassword = signingValue("SUPREME_KEY_PASSWORD", "supreme.keyPassword")
            }
        }
    }

    // ABI and Brand dimensions
    flavorDimensions += listOf("abi", "brand")
    productFlavors {
        // ABI flavors
        create("standard") {
            dimension = "abi"
            ndk { abiFilters += listOf("arm64-v8a", "armeabi-v7a") }
        }
        create("x86_64") {
            dimension = "abi"
            ndk { abiFilters += listOf("x86_64") }
        }

        // Brand flavors
        create("goat") {
            dimension = "brand"
            // Verified production identity for GoatTV.
            applicationId = "tv.own.owntv"
            buildConfigField("String", "RELEASE_TAG_PREFIX", "\"v\"")
            buildConfigField("String", "REPO_PATH", "\"retro0215/GoatTV\"")
            buildConfigField("String", "BRAND_UA", "\"GoatTV\"")
            buildConfigField("String", "SPORTS_CHANNEL_BRAND", "\"goat\"")
            // Customer Sports activation (owner-approved: customer-use authorization + privacy notice). GoatTV only;
            // SportsFeedFlags also requires SPORTS_CHANNEL_BRAND == "goat". SPORTS_FEED_FIXTURES stays false here.
            // Live device traffic still needs the backend SPORTS_DEVICE_FEED grant (fails closed; off = rollback).
            buildConfigField("boolean", "SPORTS_FEED_OVERLAY", "true")
            buildConfigField("boolean", "SPORTS_FEED_HYBRID", "true")
            buildConfigField("boolean", "SPORTS_ESPN_NETWORK", "true")
            buildConfigField("boolean", "SPORTS_FEED_CHANNEL_MATCH", "true")
            buildConfigField("boolean", "SERIES_AUDIO_MEMORY", "true")
            buildConfigField("String", "UPDATE_APK_PREFIX", "\"GoatTV\"")
            buildConfigField("boolean", "PUSHWOOSH_ENABLED", "true")
            buildConfigField("boolean", "AUDIO_STEREO_RECOVERY", "true")
            buildConfigField("boolean", "VOD_AUDIO_SELECTION_CARRY", "true")
            buildConfigField("boolean", "VOD_MAIN_AUDIO_GUARD", "true")
            buildConfigField("boolean", "LIVE_MAIN_AUDIO_GUARD", "true")
            buildConfigField("boolean", "AUDIO_OUTPUT_RECOVERY", "true")
            buildConfigField("boolean", "VIDEO_ONLY_DECODER_ORDER", "true")
            buildConfigField("boolean", "NAV_FAVORITES_SEARCH_TABS", "true")
            buildConfigField("String", "PUSHWOOSH_APP_ID", "\"63340-520FF\"")
            buildConfigField("String", "FCM_SENDER_ID", "\"17825531376\"")
            signingConfig = signingConfigs.findByName("goat")
            manifestPlaceholders["pushwooshDeviceApiToken"] = goatPushwooshToken
        }
        create("fivestar") {
            dimension = "brand"
            // Verified production identity for 5Star Ultra.
            applicationId = "tv.fivestar.ultra"
            buildConfigField("String", "RELEASE_TAG_PREFIX", "\"5star-v\"")
            buildConfigField("String", "REPO_PATH", "\"retro0215/GoatTV\"")
            buildConfigField("String", "BRAND_UA", "\"5Star Ultra\"")
            buildConfigField("String", "SPORTS_CHANNEL_BRAND", "\"fivestar\"")
            buildConfigField("boolean", "SERIES_AUDIO_MEMORY", "true")
            buildConfigField("String", "UPDATE_APK_PREFIX", "\"5Star-Ultra\"")
            buildConfigField("boolean", "PUSHWOOSH_ENABLED", "true")
            buildConfigField("String", "PUSHWOOSH_APP_ID", "\"60105-2EE07\"")
            buildConfigField("String", "FCM_SENDER_ID", "\"1079894272618\"")
            signingConfig = signingConfigs.findByName("fivestar")
            manifestPlaceholders["pushwooshDeviceApiToken"] = fivestarPushwooshToken
        }
        create("supreme") {
            dimension = "brand"
            // Verified production identity for Supreme TV.
            applicationId = "tv.supreme.app"
            buildConfigField("String", "RELEASE_TAG_PREFIX", "\"supreme-v\"")
            buildConfigField("String", "REPO_PATH", "\"retro0215/GoatTV\"")
            buildConfigField("String", "BRAND_UA", "\"Supreme TV\"")
            buildConfigField("String", "SPORTS_CHANNEL_BRAND", "\"supreme\"")
            buildConfigField("boolean", "SERIES_AUDIO_MEMORY", "true")
            buildConfigField("String", "UPDATE_APK_PREFIX", "\"Supreme-TV\"")
            buildConfigField("boolean", "PUSHWOOSH_ENABLED", "true")
            buildConfigField("String", "PUSHWOOSH_APP_ID", "\"C0AC0-30F51\"")
            buildConfigField("String", "FCM_SENDER_ID", "\"349697010982\"")
            buildConfigField("String", "DEFAULT_ACCENT", "\"RED\"")
            signingConfig = signingConfigs.findByName("supreme")
            manifestPlaceholders["pushwooshDeviceApiToken"] = supremePushwooshToken
        }
        create("allaccess") {
            dimension = "brand"
            // Verified production identity for AllAccess.
            applicationId = "tv.allaccess.app"
            buildConfigField("String", "RELEASE_TAG_PREFIX", "\"allaccess-v\"")
            buildConfigField("String", "REPO_PATH", "\"retro0215/GoatTV\"")
            buildConfigField("String", "BRAND_UA", "\"AllAccess\"")
            buildConfigField("String", "SPORTS_CHANNEL_BRAND", "\"allaccess\"")
            buildConfigField("boolean", "SERIES_AUDIO_MEMORY", "true")
            buildConfigField("String", "UPDATE_APK_PREFIX", "\"AllAccess\"")
            buildConfigField("boolean", "PUSHWOOSH_ENABLED", "true")
            buildConfigField("String", "PUSHWOOSH_APP_ID", "\"2E521-83F80\"")
            buildConfigField("String", "FCM_SENDER_ID", "\"224309092606\"")
            signingConfig = signingConfigs.findByName("allaccess")
            manifestPlaceholders["pushwooshDeviceApiToken"] = pushwooshToken
        }
    }

    // Release signing: env vars first (that is how CI injects the GitHub secrets), then Gradle
    // properties as a local fallback. Put the local ones in the USER-WIDE file ÃƒÆ’Ã‚Â¢ÃƒÂ¢Ã¢â‚¬Å¡Ã‚Â¬ÃƒÂ¢Ã¢â€šÂ¬Ã‚Â never in the repo:
    //
    //   C:\Users\<you>\.gradle\gradle.properties
    //     owntv.keystoreFile=E:\\MEGA\\CODE\\Github_Keystore\\owntv.keystore
    //     owntv.keystorePassword=...
    //     owntv.keyAlias=...
    //     owntv.keyPassword=...
    //
    // With those set, `./gradlew :app:assembleStandardRelease` produces a release-signed APK in any
    // terminal with no env-var dance, so a local dev build installs straight over a published
    // release (`adb install -r`) and upgrade/migration testing works with real data.
    // When neither source is configured ÃƒÆ’Ã‚Â¢ÃƒÂ¢Ã¢â‚¬Å¡Ã‚Â¬ÃƒÂ¢Ã¢â€šÂ¬Ã‚Â fork CI, or a fresh clone ÃƒÆ’Ã‚Â¢ÃƒÂ¢Ã¢â‚¬Å¡Ã‚Â¬ÃƒÂ¢Ã¢â€šÂ¬Ã‚Â nothing here applies and
    // builds still succeed, just unsigned.
    // Third source: the standalone out-of-repo properties file, loaded above defaultConfig.
    testOptions {
        // JVM unit tests hit android.util.Log / SystemClock in the code under test (StalkerAuthManager
        // etc.); return defaults (no-op log, 0 clock) instead of "not mocked" crashes.
        unitTests.isReturnDefaultValues = true
    }

    buildTypes {
        debug {
            // Pseudolocales (en-XA / ar-XB) are generated for the debug BuildType, NOT androidResources.
            // They are the Phase 3g QA sweep instrument; localeFilters below would otherwise strip them,
            // so the debug-only qualifiers are added back via the per-variant API in the androidComponents
            // block at the bottom of this file (see docs/internationalization.md 0b, "Pseudolocales must
            // survive the filter").
            isPseudoLocalesEnabled = true
            // Video Tutorials staging catalog: debug only, and only used after the adb switch in the
            // debug source set turns it on (VideoTutorialsStagingActivity).
            buildConfigField("String", "TUTORIALS_STAGING_URL", "\"${tutorialsStagingUrl.replace("\\", "\\\\").replace("\"", "\\\"")}\"")
            buildConfigField("String", "TUTORIALS_STAGING_ANON_KEY", "\"${tutorialsStagingKey.replace("\\", "\\\\").replace("\"", "\\\"")}\"")
        }
        // Isolated test APK (`assembleStandard<Brand>TutorialTest`): installs NEXT TO the customer app
        // (own application id, debug signature, own data) and cannot reach production Supabase at all —
        // its SUPABASE_URL / SUPABASE_ANON_KEY are the staging values, or a host that never resolves
        // when no staging values were supplied, so the production project settings are not in the APK.
        // Pushwoosh/Firebase are left out of its runtime classpath (configurations block below), its
        // google-services task is disabled, and src/tutorialTest/AndroidManifest.xml drops the owntv://
        // deep links, push metadata, TV-provider and package-install permissions. Code paths that write
        // (catalog upload, pairing, Rooms, anonymous sign-in, launcher rows, updater) check
        // BuildConfig.ISOLATED_TEST_BUILD as well (core/isolation/IsolatedTestBuild.kt).
        create("tutorialTest") {
            initWith(getByName("debug"))
            applicationIdSuffix = ".tutorialtest"
            versionNameSuffix = "-tutorialtest"
            matchingFallbacks += listOf("debug")
            signingConfig = signingConfigs.getByName("debug")
            isPseudoLocalesEnabled = false
            val isolatedUrl = tutorialsStagingUrl.ifEmpty { "https://isolated-test-build.invalid" }
            val isolatedKey = tutorialsStagingKey.ifEmpty { "isolated-test-build" }
            buildConfigField("boolean", "ISOLATED_TEST_BUILD", "true")
            // GoatTV Test: device-side Sports layer wired (GoatTV brand only). Live ESPN requests and real Option C
            // channel match are BUILT IN here only, and still OFF at runtime until the backend grants them
            // (SPORTS_DEVICE_FEED=on -> `deviceFeed` on /sports/home + /sports/events; fail closed, 2-min grant).
            buildConfigField("boolean", "SPORTS_FEED_OVERLAY", "true")
            buildConfigField("boolean", "SPORTS_FEED_HYBRID", "true")
            buildConfigField("boolean", "SPORTS_ESPN_NETWORK", "true")
            buildConfigField("boolean", "SPORTS_FEED_CHANNEL_MATCH", "true")
            // Fixture mode code and assets exist only in src/tutorialTest; default OFF (adb switch).
            buildConfigField("boolean", "SPORTS_FEED_FIXTURES", "true")
            buildConfigField("boolean", "PUSHWOOSH_ENABLED", "false")
            buildConfigField("String", "SUPABASE_URL", "\"${isolatedUrl.replace("\\", "\\\\").replace("\"", "\\\"")}\"")
            buildConfigField("String", "SUPABASE_ANON_KEY", "\"${isolatedKey.replace("\\", "\\\\").replace("\"", "\\\"")}\"")
            buildConfigField("String", "TUTORIALS_STAGING_URL", "\"${tutorialsStagingUrl.replace("\\", "\\\\").replace("\"", "\\\"")}\"")
            buildConfigField("String", "TUTORIALS_STAGING_ANON_KEY", "\"${tutorialsStagingKey.replace("\\", "\\\\").replace("\"", "\\\"")}\"")
            // The Pushwoosh device API token must not be embedded in the test APK.
            manifestPlaceholders["pushwooshDeviceApiToken"] = ""
            // 4.6.0: `-Powntv.isolatedTestOptimized=true` builds this same isolated APK the way release is
            // built (not debuggable, R8 code and resource shrinking, release keep rules), so performance can
            // be measured without a customer build. Same build type, so every isolation measure above
            // (application id, debug signature, staging/unreachable Supabase, no push, test manifest) still
            // applies. Profileable, so the onn can still be profiled. Off by default.
            if (providers.gradleProperty("owntv.isolatedTestOptimized").orNull == "true") {
                versionNameSuffix = "-tutorialtest-optimized"
                isDebuggable = false
                isProfileable = true
                isMinifyEnabled = true
                isShrinkResources = true
                // As release: PNGs crunched (this build type inherits debug's "off" otherwise).
                isCrunchPngs = true
                proguardFiles(
                    getDefaultProguardFile("proguard-android-optimize.txt"),
                    "proguard-rules.pro",
                    "proguard-isolated-test.pro",
                )
            }
        }
        release {
            // Customer builds never carry the staging catalog settings.
            buildConfigField("String", "TUTORIALS_STAGING_URL", "\"\"")
            buildConfigField("String", "TUTORIALS_STAGING_ANON_KEY", "\"\"")

            // Stable AGP release optimization API. Keep both code and resource shrinking enabled;
            // the optimized default rules are extended by OwnTV's project-specific keep rules.
            isMinifyEnabled = true
            isShrinkResources = true
            proguardFiles(
                getDefaultProguardFile("proguard-android-optimize.txt"),
                "proguard-rules.pro",
            )
        }

    }

    buildFeatures {
        compose = true
        buildConfig = true
        // Only the isolated test APK defines a resValue (its "<Brand> Test" launcher label).
        resValues = true
    }

    androidResources {
        // Packages only the catalogue entries marked packaged = true. Strips library locale folders
        // that the app does not officially support: appcompat 1.7.1 alone contributes ~85 locale folders
        // to the APK today, and without this filter they all ship. Standalone filters cannot strip
        // locales once packaged (shrinkResources removes unreferenced resources, never locales). The
        // debug-only pseudolocale qualifiers (`en-rXA`, `ar-rXB`) are added back for debug variants via
        // the androidComponents variant API below; release deliberately ships neither.
        // Equivalent to `localeFilters += ...` but avoids confusion with the SetProperty variant form.
        localeFilters.addAll(packagedLocaleQualifiers)
    }

    lint {
        // CI gates on this (see .github/workflows/android.yml), so an error must mean something.
        abortOnError = true
        warningsAsErrors = false
        // A counted sentence must use Android plural resources; keep this invariant fatal so a new
        // extraction cannot reintroduce English-only quantity wording.
        fatal += "PluralsCandidate"
        checkDependencies = false
        // Media3's player API surface is almost entirely @UnstableApi; this app is built on it, so
        // the check fires ~90 times across the player, Home and Live code and carries no signal.
        // Opting in file-by-file would only move the same acknowledgement into ~12 annotations.
        disable += "UnsafeOptInUsageError"
        // local.properties is developer-local and never committed (its Windows SDK path can't be
        // escaped without breaking the local tooling that writes it). CI has no such file at all.
        disable += "PropertyEscape"
        // en-rGB is an intentional partial regional override of the canonical en-US source; its
        // omitted keys fall back to values/ and must not make every default string a lint error.
        disable += "MissingTranslation"
        // Reports are what a failed CI run is inspected from. Since AGP 9.3 the HTML/XML/text
        // reports are always generated, so there is nothing left to switch on here.
    }

    packaging {
        jniLibs {
            // Every .so we package is a prebuilt from a dependency (libmpv/FFmpeg, libc++_shared,
            // androidx graphics-path and datastore) and all of them are already stripped at the
            // source ÃƒÆ’Ã‚Â¢ÃƒÂ¢Ã¢â‚¬Å¡Ã‚Â¬ÃƒÂ¢Ã¢â€šÂ¬Ã‚Â none carries a .debug_info or .symtab section. AGP's strip step therefore has
            // nothing to remove, and on a machine without an NDK it can't run at all, which is where
            // the "Unable to strip the following libraries, packaging them as they are" line on every
            // release task came from. Skipping it packages byte-identical libraries without the noise.
            keepDebugSymbols += "**/*.so"
            // 4.6.0: libmpv's JNI bridge is rebuilt from source (third_party/mpv-bridge) so it no longer
            // prints every mpv log message, stream URLs and credentials included, to logcat. The rebuilt
            // copy in src/main/jniLibs and the AAR's copy share a path; the project's own copy is merged
            // first, and verifyMpvBridge (below) fails the build if the packaged one is not ours.
            pickFirsts += "lib/*/libplayer.so"
        }
    }

    sourceSets["androidTest"].assets.directories.add("$projectDir/schemas")

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
        isCoreLibraryDesugaringEnabled = true
    }
}

// Re-add the debug-only pseudolocale qualifiers that the shared `localeFilters` set above would
// otherwise strip. This is the per-variant SetProperty form of localeFilters (the androidResources
// block sets the MutableSet extension form, which applies to all variants equally and so cannot keep
// pseudolocales out of release). Release variants ship neither pseudolocale. Verified syntax against
// the AGP 9.2.1 variant API (ApplicationAndroidComponentsExtension.onVariants +
// ApplicationAndroidResources.localeFilters: SetProperty<String>); re-verify before deviating.
androidComponents {
    onVariants(selector().withBuildType("debug")) { variant ->
        variant.androidResources.localeFilters.addAll("en-rXA", "ar-rXB")
    }

    // Unit tests also run against the isolated test APK's build config (core/isolation tests assert it).
    beforeVariants(selector().withBuildType("tutorialTest")) { variantBuilder ->
        variantBuilder.hostTests[com.android.build.api.variant.HostTestBuilder.UNIT_TEST_TYPE]?.enable = true
    }

    // Isolated test APK: a launcher label that cannot be mistaken for the customer app ("GoatTV Test").
    onVariants(selector().withBuildType("tutorialTest")) { variant ->
        val brand = variant.productFlavors.find { it.first == "brand" }?.second ?: ""
        val label = when (brand) {
            "goat" -> "GoatTV"
            "allaccess" -> "AllAccess"
            "fivestar" -> "5Star Ultra"
            "supreme" -> "Supreme TV"
            else -> "OwnTV"
        }
        variant.resValues.put(
            variant.makeResValueKey("string", "isolated_test_app_name"),
            com.android.build.api.variant.ResValue("$label Test", "Launcher label of the isolated test APK"),
        )
    }

    // Disable google-services tasks for variants without Pushwoosh to prevent "missing JSON" errors.
    // The isolated test build type never has push (no Firebase config, no Pushwoosh token check).
    onVariants { variant ->
        val brand = variant.productFlavors.find { it.first == "brand" }?.second ?: ""
        val isPushEnabled = variant.buildType != "tutorialTest" &&
            (brand == "allaccess" || brand == "goat" || brand == "fivestar" || brand == "supreme")
        val variantName = variant.name.replaceFirstChar { it.uppercase() }

        if (!isPushEnabled) {
            tasks.matching { it.name == "process${variantName}GoogleServices" }.configureEach {
                enabled = false
            }
        } else {
            // Fail builds if the required Device API Token is missing from local.properties.
            val token = when (brand) {
                "allaccess" -> pushwooshToken
                "goat" -> goatPushwooshToken
                "fivestar" -> fivestarPushwooshToken
                "supreme" -> supremePushwooshToken
                else -> ""
            }
            val verifyTask = tasks.register<VerifyPushwooshToken>("verifyPushwooshTokenFor$variantName") {
                this.token.set(token)
                this.brand.set(brand)
            }
            tasks.matching {
                it.name.contains(variantName) && it.name.startsWith("process") && it.name.endsWith("Manifest")
            }.configureEach { dependsOn(verifyTask) }
        }
    }
}

// Isolated test APK: Pushwoosh and Firebase stay on the COMPILE classpath (the brand source sets'
// PushNotifications compile against them) but are left out of the runtime classpath, so the APK holds
// none of their code, init providers, boot receivers or messaging services. PushNotifications.init is
// never called in that build (OwnTVApp + PUSHWOOSH_ENABLED=false), so nothing references them at runtime.
configurations.configureEach {
    if (name.endsWith("TutorialTestRuntimeClasspath")) {
        exclude(group = "com.pushwoosh")
        exclude(group = "com.google.firebase")
        exclude(group = "com.google.android.datatransport")
    }
}

// The profile is a list of code paths, not machine code, so one recording serves every ABI flavor.
// mergeIntoMain writes it to `src/main/generated/baselineProfiles/` instead of the recording flavor's
// own source set ÃƒÆ’Ã‚Â¢ÃƒÂ¢Ã¢â‚¬Å¡Ã‚Â¬ÃƒÂ¢Ã¢â€šÂ¬Ã‚Â required here because it has to be recorded on an x86_64 emulator (baseline
// profile collection needs API 33+, and the arm TV boxes this app targets are older) yet shipped in
// the `standard` arm APK.
baselineProfile {
    mergeIntoMain = true
}

ksp {
    arg("room.schemaLocation", "$projectDir/schemas")
}

// --- hardcoded-literal gate ----------------------------------------------------------------
//
// The same check CI runs, moved onto the developer's own machine. CI is still the enforcing gate ÃƒÆ’Ã‚Â¢ÃƒÂ¢Ã¢â‚¬Å¡Ã‚Â¬ÃƒÂ¢Ã¢â€šÂ¬Ã‚Â
// this only makes the failure arrive seconds after writing the string instead of minutes after
// pushing it, which matters most for work done here on main, where a hardcoded string used to reach
// a release build with nothing objecting.
//
// Deliberately NOT offered: any flag that records the literal and turns the build green. A red build
// means the string moves to strings_*.xml or is declared technical ÃƒÆ’Ã‚Â¢ÃƒÂ¢Ã¢â‚¬Å¡Ã‚Â¬ÃƒÂ¢Ã¢â€šÂ¬Ã‚Â those are the only two exits.
abstract class VerifyI18nLiterals : DefaultTask() {
    @get:InputFiles
    @get:PathSensitive(PathSensitivity.RELATIVE)
    abstract val kotlinSources: ConfigurableFileCollection

    /** The checker and its two reviewed manifests: edit any of them and the verdict may change. */
    @get:InputFiles
    @get:PathSensitive(PathSensitivity.RELATIVE)
    abstract val toolInputs: ConfigurableFileCollection

    @get:Internal
    abstract val repoRoot: DirectoryProperty

    @get:OutputFile
    abstract val stamp: RegularFileProperty

    @get:Inject
    abstract val execOps: ExecOperations

    private fun interpreter(): String? = listOf("python", "python3").firstOrNull { candidate ->
        runCatching {
            execOps.exec {
                commandLine(candidate, "--version")
                isIgnoreExitValue = true
                standardOutput = ByteArrayOutputStream()
                errorOutput = ByteArrayOutputStream()
            }.exitValue == 0
        }.getOrDefault(false)
    }

    @TaskAction
    fun verify() {
        val python = interpreter()
        if (python == null) {
            // Failing here would block anyone without Python from building at all. Warn loudly
            // instead ÃƒÆ’Ã‚Â¢ÃƒÂ¢Ã¢â‚¬Å¡Ã‚Â¬ÃƒÂ¢Ã¢â€šÂ¬Ã‚Â CI still enforces it, so the worst case is a late failure, not a missed one.
            logger.warn(
                "\n  WARNING: Python was not found, so the hardcoded-text check did not run." +
                    "\n  Install Python 3 to catch untranslatable text before pushing; CI will still catch it.\n",
            )
            stamp.get().asFile.writeText("skipped: no python interpreter\n")
            return
        }
        val output = ByteArrayOutputStream()
        val result = execOps.exec {
            workingDir = repoRoot.get().asFile
            commandLine(python, "tools/i18n/check_hardcoded_strings.py", "verify", "--bootstrap")
            environment("PYTHONIOENCODING", "utf-8")
            isIgnoreExitValue = true
            standardOutput = output
            errorOutput = output
        }
        if (result.exitValue != 0) {
            logger.error(output.toString(Charsets.UTF_8))
            throw GradleException("Hardcoded text check failed ÃƒÆ’Ã‚Â¢ÃƒÂ¢Ã¢â‚¬Å¡Ã‚Â¬ÃƒÂ¢Ã¢â€šÂ¬Ã‚Â see the report above.")
        }
        stamp.get().asFile.writeText("ok\n")
    }
}

val verifyI18nLiterals = tasks.register<VerifyI18nLiterals>("verifyI18nLiterals") {
    group = "verification"
    description = "Fails the build on user-visible text left hardcoded in Kotlin."
    kotlinSources.from(fileTree("src/main/java") { include("**/*.kt") })
    toolInputs.from(
        rootProject.file("tools/i18n/check_hardcoded_strings.py"),
        rootProject.file("tools/i18n/hardcoded_baseline.txt"),
        rootProject.file("tools/i18n/safe_literals.txt"),
    )
    repoRoot.set(rootProject.layout.projectDirectory)
    stamp.set(layout.buildDirectory.file("i18n/literal-inventory.txt"))
}

// preBuild fronts every variant, so debug compile checks and release assembles are both covered.
// Inputs are declared above, so an unchanged source tree makes this UP-TO-DATE and free.
tasks.named("preBuild") { dependsOn(verifyI18nLiterals) }

// verifyMpvBridge: every packaged lib/<abi>/libplayer.so must be the rebuilt bridge from src/main/jniLibs
// (third_party/mpv-bridge/README.md), never the AAR's copy that prints mpv's log, credentials included.
tasks.matching {
    it.name.startsWith("merge") && it.name.endsWith("NativeLibs") && !it.name.contains("AndroidTest")
}.configureEach {
    // A local File (not a script property), so the configuration cache can store the action.
    val bridgeDir: File = project.layout.projectDirectory.dir("src/main/jniLibs").asFile
    doLast {
        val merged = outputs.files.asFileTree.matching { include("**/libplayer.so") }.files
        for (f in merged) {
            val ours = File(bridgeDir, "${f.parentFile.name}/libplayer.so")
            if (!ours.isFile || !ours.readBytes().contentEquals(f.readBytes())) {
                throw GradleException(
                    "verifyMpvBridge: ${f.parentFile.name}/libplayer.so is not the rebuilt mpv bridge " +
                        "(see third_party/mpv-bridge/README.md)",
                )
            }
        }
    }
}

apply(plugin = "com.google.gms.google-services")

dependencies {
    // Core
    implementation(libs.androidx.core.ktx)
    coreLibraryDesugaring("com.android.tools:desugar_jdk_libs:2.1.4")
    implementation(libs.androidx.activity.compose)
    implementation(libs.kotlinx.coroutines.android)

    // Supabase
    implementation(platform(libs.supabase.bom))
    implementation(libs.supabase.auth)
    implementation(libs.supabase.postgrest)
    implementation(libs.supabase.realtime)
    implementation(libs.ktor.client.okhttp)
    implementation(libs.kotlinx.serialization.json)

    // Compose (BOM-managed)
    implementation(platform(libs.androidx.compose.bom))
    implementation(libs.androidx.compose.ui)
    implementation(libs.androidx.compose.ui.graphics)
    implementation(libs.androidx.compose.ui.tooling.preview)
    implementation(libs.androidx.compose.foundation)
    implementation(libs.androidx.compose.material.icons.core)

    // Compose for TV
    implementation(libs.androidx.tv.material)
    implementation(libs.androidx.tvprovider)

    // Lifecycle / Navigation
    implementation(libs.androidx.lifecycle.runtime.compose)
    implementation(libs.androidx.lifecycle.viewmodel.compose)
    implementation(libs.androidx.navigation.compose)

    // Preferences
    implementation(libs.androidx.datastore.preferences)

    // WorkManager (durable background sync)
    implementation(libs.androidx.work.runtime)

    // Baseline profiles: installs the merged library profiles (Compose, Media3, Room, ...) into
    // ART on first launch. OwnTV is sideloaded, so without this the bundled profiles never apply.
    implementation(libs.androidx.profileinstaller)

    // Compat splash screen (audit ST3) ÃƒÆ’Ã‚Â¢ÃƒÂ¢Ã¢â‚¬Å¡Ã‚Â¬ÃƒÂ¢Ã¢â€šÂ¬Ã‚Â branded cold start instead of a blank window.
    implementation(libs.androidx.core.splashscreen)

    // The recorded startup journey (audit ST1). Regenerate with
    // `./gradlew :app:generateBaselineProfile` whenever the startup path changes. `mergeIntoMain`
    // collapses the per-variant tasks into that single one; it records against :app's x86_64 flavor
    // (see baselineprofile/build.gradle.kts) because collection needs an API 33+ device.
    baselineProfile(project(":baselineprofile"))

    // Database (Room, via KSP) + Paging
    implementation(libs.androidx.room.runtime)
    implementation(libs.androidx.room.ktx)
    implementation(libs.androidx.room.paging)
    ksp(libs.androidx.room.compiler)
    implementation(libs.androidx.paging.runtime)
    implementation(libs.androidx.paging.compose)

    // Networking
    implementation(libs.okhttp)
    implementation(libs.okhttpSse)
    implementation(libs.zxing.core) // QR generation for the Remote (companion) add-source flow
    implementation(libs.juniversalchardet) // local subtitle charset detection (subtitle plan ÃƒÆ’Ã¢â‚¬Å¡Ãƒâ€šÃ‚Â§7.2)

    // Media playback ÃƒÆ’Ã‚Â¢ÃƒÂ¢Ã¢â‚¬Å¡Ã‚Â¬ÃƒÂ¢Ã¢â€šÂ¬Ã‚Â libmpv (FFmpeg) engine
    implementation(libs.libmpv)
    // Media3 / ExoPlayer ÃƒÆ’Ã‚Â¢ÃƒÂ¢Ã¢â‚¬Å¡Ã‚Â¬ÃƒÂ¢Ã¢â€šÂ¬Ã‚Â used ONLY for the VOD + image-subtitle (PGS/VOBSUB/DVB) handoff, where it
    // keeps video zero-copy AND renders bitmap subs on its own layer (mpv's direct path can't). Not a
    // sidecar: mpv is stopped first, so the provider only ever sees one connection.
    implementation(libs.androidx.media3.exoplayer)
    implementation(libs.androidx.media3.exoplayer.hls) // HLS (.m3u8) support for the Live preview engine
    // DASH (.mpd) ÃƒÆ’Ã‚Â¢ÃƒÂ¢Ã¢â‚¬Å¡Ã‚Â¬ÃƒÂ¢Ã¢â€šÂ¬Ã‚Â the container protected channels use (#115). DefaultMediaSourceFactory only
    // builds a DASH source when this is on the classpath; without it a .mpd fails as "unsupported".
    implementation(libs.androidx.media3.exoplayer.dash)
    implementation(libs.androidx.media3.ui)
    implementation(libs.androidx.media3.datasource.okhttp)

    // In-app YouTube trailer playback (plan ÃƒÆ’Ã¢â‚¬Å¡Ãƒâ€šÃ‚Â§7.3) ÃƒÆ’Ã‚Â¢ÃƒÂ¢Ã¢â‚¬Å¡Ã‚Â¬ÃƒÂ¢Ã¢â€šÂ¬Ã‚Â WebView-backed IFrame player; the only ToS-clean
    // way to play YouTube trailers inside the app. Falls back to an "Open in YouTube" intent.
    implementation(libs.youtube.player)

    // Image loading
    implementation(libs.coil.compose)
    implementation(libs.coil.network.okhttp)

    // Dependency injection
    implementation(platform(libs.koin.bom))
    implementation(libs.koin.android)
    implementation(libs.koin.androidx.compose)

    // Pushwoosh & Firebase (Flavor-specific)
    "allaccessImplementation"(platform("com.google.firebase:firebase-bom:33.2.0"))
    "allaccessImplementation"("com.google.firebase:firebase-messaging")
    "allaccessImplementation"("com.pushwoosh:pushwoosh:6.11.1")
    "allaccessImplementation"("com.pushwoosh:pushwoosh-firebase:6.11.1")

    "fivestarImplementation"(platform("com.google.firebase:firebase-bom:33.2.0"))
    "fivestarImplementation"("com.google.firebase:firebase-messaging")
    "fivestarImplementation"("com.pushwoosh:pushwoosh:6.11.1")
    "fivestarImplementation"("com.pushwoosh:pushwoosh-firebase:6.11.1")

    "supremeImplementation"(platform("com.google.firebase:firebase-bom:33.2.0"))
    "supremeImplementation"("com.google.firebase:firebase-messaging")
    "supremeImplementation"("com.pushwoosh:pushwoosh:6.11.1")
    "supremeImplementation"("com.pushwoosh:pushwoosh-firebase:6.11.1")

    "goatImplementation"(platform("com.google.firebase:firebase-bom:33.2.0"))
    "goatImplementation"("com.google.firebase:firebase-messaging")
    "goatImplementation"("com.pushwoosh:pushwoosh:6.11.1")
    "goatImplementation"("com.pushwoosh:pushwoosh-firebase:6.11.1")

    // Debug tooling
    debugImplementation(libs.androidx.compose.ui.tooling)
    debugImplementation(libs.androidx.compose.ui.test.manifest)

    // Test
    testImplementation(libs.junit)
    // Test-only, never packaged: android.jar's org.json is a stub, and isReturnDefaultValues turns
    // every JSONObject call into a silent null/0. Backup/restore is all JSON, so the unit tests need
    // the real implementation to mean anything.
    testImplementation(libs.org.json)
    // Test-only, never packaged: backs the src/test android.util.JsonReader/JsonToken shims (Gson's
    // streaming reader is the code android.util.JsonReader was taken from), so the Xtream parsers run
    // on the JVM instead of android.jar's no-op stubs.
    testImplementation(libs.gson)
    // Test-only, never packaged: kXML2 is the pull parser android.util.Xml returns on devices. It backs the
    // src/test android.util.Xml shim so XmltvParser's guide parsing runs for real on the JVM.
    testImplementation("net.sf.kxml:kxml2:2.3.0")
    testImplementation("io.mockk:mockk:1.13.13")
    // Test-only, never packaged: virtual time for the guide details panel's update timing tests.
    testImplementation(libs.kotlinx.coroutines.test)
    // Test-only, never packaged: a real SQLite on the JVM (the build already uses it, for Room's query
    // checks), so the TV Guide's channel-matching SQL is tested as written (GuideChannelQuerySqlTest).
    testImplementation("org.xerial:sqlite-jdbc:3.41.2.2")
    androidTestImplementation(libs.androidx.junit)
    androidTestImplementation(libs.androidx.espresso.core)
    androidTestImplementation(libs.androidx.room.testing)
}

/**
 * UPD-005: the same rule as the workflow's release-candidate check and the app's VersionScheme
 * (core/update/ReleaseDiscovery.kt). Local builds (no CI version variables) are not checked.
 */
fun checkReleaseVersionScheme(name: String?, code: String?) {
    if (name == null || code == null) return
    val match = Regex("""(0|[1-9][0-9]*)\.([0-9]|[1-9][0-9])\.([0-9]|[1-9][0-9])""").matchEntire(name)
        ?: throw GradleException("VERSION_NAME '$name' must be X.Y.Z with Y and Z in 0..99 (UPD-005).")
    val (major, minor, patch) = match.destructured
    val expected = major.toInt() * 10_000 + minor.toInt() * 100 + patch.toInt()
    if (code.toIntOrNull() != expected) {
        throw GradleException("VERSION_CODE '$code' does not match VERSION_NAME $name (expected $expected) (UPD-005).")
    }
}

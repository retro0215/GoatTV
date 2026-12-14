package tv.own.owntv.core.brand

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test
import tv.own.owntv.BuildConfig
import java.io.File
import java.lang.reflect.Modifier

/**
 * FOUR-BRAND-FEATURE-PARITY (BP1/BP2). Runs in every brand's unit tests (and GoatTV Test's), so each brand checks
 * its own compiled BuildConfig against app/brand-features.json. Together with the configuration-time validation and
 * the per-variant verifyBrandFeatures<Variant> task in app/build.gradle.kts, an unapproved brand difference fails.
 */
class BrandFeatureManifestTest {
    private val brand = BuildConfig.FLAVOR_brand
    private val buildType = BuildConfig.BUILD_TYPE

    @Test fun `this build's feature flags are exactly what brand-features json says`() {
        assertTrue("unknown brand $brand", brand in BrandFeatureManifest.brands)
        for (f in BrandFeatureManifest.features) {
            assertEquals("${f.flag} for $brand/$buildType", f.valueFor(brand, buildType), BrandFeatureManifest.buildConfigBoolean(f.flag))
        }
    }

    @Test fun `every BuildConfig field is declared - feature, infrastructure, identity or shared configuration`() {
        val fields = BuildConfig::class.java.declaredFields.filter { Modifier.isStatic(it.modifiers) && Modifier.isPublic(it.modifiers) }
        val features = BrandFeatureManifest.features.map { it.flag }.toSet()
        val undeclared = fields.filter { field ->
            if (field.type == java.lang.Boolean.TYPE) field.name !in features && field.name !in BrandFeatureManifest.infrastructure
            else field.name !in BrandFeatureManifest.identityFields && field.name !in BrandFeatureManifest.sharedConfigFields
        }.map { it.name }
        assertEquals("declare these in app/brand-features.json", emptyList<String>(), undeclared)
    }

    @Test fun `the four brands and the primary brand`() {
        assertEquals(setOf("goat", "allaccess", "fivestar", "supreme"), BrandFeatureManifest.brands.toSet())
        assertEquals("goat", BrandFeatureManifest.primaryBrand)
    }

    @Test fun `BP1 - the seven formerly GoatTV-only features are shared by all four brands`() {
        BrandFeatureManifest.assertSharedOn(
            "NAV_FAVORITES_SEARCH_TABS",
            "AUDIO_STEREO_RECOVERY",
            "VOD_AUDIO_SELECTION_CARRY",
            "VOD_MAIN_AUDIO_GUARD",
            "LIVE_MAIN_AUDIO_GUARD",
            "AUDIO_OUTPUT_RECOVERY",
            "VIDEO_ONLY_DECODER_ORDER",
            "SERIES_AUDIO_MEMORY",
        )
    }

    @Test fun `shared features have one value, experimental ones are primary-brand-only, exceptions are documented`() {
        for (f in BrandFeatureManifest.features) {
            when (f.status) {
                "shared" -> assertTrue("${f.flag}: shared features have no per-brand values", f.brands.isEmpty())
                "experimental" -> {
                    assertEquals("${f.flag}: experimental only on the primary brand", mapOf(BrandFeatureManifest.primaryBrand to true), f.brands)
                    for (key in listOf("owner", "reviewBy", "promotion")) assertTrue("${f.flag}: $key", f.raw.optString(key).isNotBlank())
                }
                "exception" -> {
                    assertTrue("${f.flag}: an exception differs for some brand", f.brands.any { it.value != f.default })
                    for (key in listOf("reason", "approval")) assertTrue("${f.flag}: $key", f.raw.optString(key).isNotBlank())
                }
                else -> error("${f.flag}: unknown status ${f.status}")
            }
            // Customer feature flags are generated from the manifest, never written by hand in the build script.
            BrandFeatureManifest.assertNotHandWritten(f.flag)
        }
    }

    @Test fun `no feature exceptions are left and nothing blocks the release gate`() {
        // Sports parity (owner, 13 Dec 2026): the four Sports device switches are shared by all four brands. Which
        // brand actually runs the device layer is an operational, server-side grant (SPORTS_DEVICE_FEED_BRANDS),
        // not a build difference.
        assertEquals(emptyList<String>(), BrandFeatureManifest.features.filter { it.status == "exception" }.map { it.flag })
        assertEquals(emptyList<String>(), BrandFeatureManifest.features.filter { it.status == "experimental" }.map { it.flag })
        assertEquals(emptyList<String>(), BrandFeatureManifest.features.filter { it.releaseBlocking }.map { it.flag })
        val today = java.time.LocalDate.now(java.time.ZoneOffset.UTC).toString()
        assertEquals(emptyList<String>(), BrandFeatureManifest.features.filter { it.raw.optString("reviewBy").let { r -> r.isNotBlank() && r < today } }.map { it.flag })
        assertTrue(BrandFeatureManifest.assertSharedOn("SPORTS_FEED_OVERLAY", "SPORTS_FEED_HYBRID", "SPORTS_ESPN_NETWORK", "SPORTS_FEED_CHANNEL_MATCH"))
    }

    @Test fun `every documented exception is listed in docs brand-features md`() {
        val doc = (File("../docs/brand-features.md").takeIf { it.isFile } ?: File("docs/brand-features.md"))
        assertTrue("docs/brand-features.md exists", doc.isFile)
        val text = doc.readText()
        for (f in BrandFeatureManifest.features.filter { it.status != "shared" }) assertTrue("${f.flag} documented", text.contains(f.flag))
        for (field in BrandFeatureManifest.identityFields) assertTrue("$field documented", text.contains(field))
        assertNotNull(text)
    }
}

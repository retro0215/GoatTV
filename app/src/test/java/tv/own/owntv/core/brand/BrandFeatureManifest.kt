package tv.own.owntv.core.brand

import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import java.io.File

/**
 * Test-side reader of app/brand-features.json, the central brand feature configuration (FOUR-BRAND-FEATURE-PARITY,
 * BP2). The build generates every feature BuildConfig flag from that file; tests assert against it instead of
 * against hand-written lines in build.gradle.kts.
 */
object BrandFeatureManifest {
    data class Feature(
        val flag: String,
        val status: String,
        val default: Boolean,
        val brands: Map<String, Boolean>,
        val buildTypes: Map<String, Boolean>,
        val releaseBlocking: Boolean,
        val raw: JSONObject,
    ) {
        fun valueFor(brand: String, buildType: String): Boolean = buildTypes[buildType] ?: brands[brand] ?: default
    }

    /** Unit tests run with the module directory as working directory; IDE runs may use the repository root. */
    val file: File = File("brand-features.json").takeIf { it.isFile } ?: File("app/brand-features.json")

    val root: JSONObject by lazy { JSONObject(file.readText()) }

    val brands: List<String> by lazy { root.getJSONArray("brands").let { a -> List(a.length()) { a.getString(it) } } }

    val primaryBrand: String by lazy { root.getString("primaryBrand") }

    val features: List<Feature> by lazy {
        val a = root.getJSONArray("features")
        List(a.length()) { i ->
            val o = a.getJSONObject(i)
            Feature(
                flag = o.getString("flag"),
                status = o.getString("status"),
                default = when (o.getString("status")) {
                    "shared" -> o.getBoolean("value")
                    "exception" -> o.getBoolean("default")
                    else -> false
                },
                brands = o.optJSONObject("brands").toBooleans(),
                buildTypes = o.optJSONObject("buildTypes").toBooleans(),
                releaseBlocking = o.optBoolean("releaseBlocking", false),
                raw = o,
            )
        }
    }

    fun feature(flag: String): Feature = features.single { it.flag == flag }

    val infrastructure: Set<String> by lazy { root.getJSONObject("infrastructure").getJSONObject("flags").keyNames() }

    /** BuildConfig fields that legitimately differ per brand (identity) or are the same plumbing everywhere. */
    val identityFields: Set<String> by lazy { root.getJSONObject("identity").getJSONObject("buildConfig").keyNames() }
    val sharedConfigFields: Set<String> by lazy { root.getJSONObject("identity").getJSONObject("sharedBuildConfig").keyNames() }

    /**
     * Asserts each flag is an approved shared feature that is on for all four brands, and that this build has it
     * on. Returns true so feature tests can keep exercising "the real feature with this brand's settings".
     */
    fun assertSharedOn(vararg flags: String): Boolean {
        for (flag in flags) {
            val f = feature(flag)
            assertEquals("$flag is a shared feature", "shared", f.status)
            assertTrue("$flag is on for every brand", f.default)
            assertTrue("$flag is on in this build", buildConfigBoolean(flag))
        }
        return true
    }

    /** The build script must not set [flag] by hand: it is generated from brand-features.json. */
    fun assertNotHandWritten(flag: String) {
        val gradle = (File("build.gradle.kts").takeIf { it.isFile } ?: File("app/build.gradle.kts")).readText()
        assertFalse("$flag must come from brand-features.json, not a hand-written buildConfigField", Regex("""buildConfigField\(\s*"boolean",\s*"$flag"""").containsMatchIn(gradle))
    }

    fun buildConfigBoolean(flag: String): Boolean = tv.own.owntv.BuildConfig::class.java.getField(flag).getBoolean(null)

    private fun JSONObject?.toBooleans(): Map<String, Boolean> =
        this?.keyNames()?.associateWith { getBoolean(it) }.orEmpty()
}

/** Key names of a JSON object (android.jar's org.json, which the compile classpath sees, has no keySet()). */
private fun JSONObject.keyNames(): Set<String> = keys().asSequence().toSet()

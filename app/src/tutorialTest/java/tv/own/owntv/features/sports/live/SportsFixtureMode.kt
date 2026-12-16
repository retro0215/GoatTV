package tv.own.owntv.features.sports.live

import android.app.Activity
import android.content.ContentProvider
import android.content.ContentValues
import android.content.Context
import android.database.Cursor
import android.net.Uri
import android.os.Bundle
import android.os.Process
import tv.own.owntv.core.diagnostics.SafeLog

/**
 * GoatTV Test ONLY (src/tutorialTest; absent from every other APK). Sports fixture mode switch:
 *
 *   adb shell am start -n tv.own.owntv.tutorialtest/tv.own.owntv.features.sports.live.SportsFixturesActivity --ez enabled true
 *   adb shell am start -n tv.own.owntv.tutorialtest/tv.own.owntv.features.sports.live.SportsFixturesActivity --ez enabled false
 *   adb shell am start -n …/SportsFixturesActivity --es match 404      (ok | 404 | 400 | 429 | 503 | timeout | malformed | count)
 *
 * Turning fixture mode on or off ends the app process, so no fixture game, score or link can survive into a
 * normal Sports session (and every activation restarts the script from its own epoch). Default OFF.
 * Only the on/off flag, its epoch and the failure selector are stored (private preferences); no fixture data.
 */
internal object SportsFixturePrefs {
    private const val FILE = "sports_feed_fixtures"
    private const val KEY_ENABLED = "enabled"
    private const val KEY_EPOCH = "epoch_ms"
    private const val KEY_MATCH = "match_failure"

    fun enabled(c: Context): Boolean = prefs(c).getBoolean(KEY_ENABLED, false)
    fun epoch(c: Context): Long = prefs(c).getLong(KEY_EPOCH, 0L)
    fun failure(c: Context): SportsFixtureChannelMatch.Failure = SportsFixtureChannelMatch.Failure.of(prefs(c).getString(KEY_MATCH, null))

    fun setEnabled(c: Context, on: Boolean, nowMs: Long) {
        prefs(c).edit().putBoolean(KEY_ENABLED, on).putLong(KEY_EPOCH, if (on) nowMs else 0L)
            .also { if (!on) it.remove(KEY_MATCH) }.commit()
    }

    fun setFailure(c: Context, key: String) {
        prefs(c).edit().putString(KEY_MATCH, SportsFixtureChannelMatch.Failure.of(key).key).commit()
    }

    private fun prefs(c: Context) = c.getSharedPreferences(FILE, Context.MODE_PRIVATE)
}

/** adb switch (no UI). */
class SportsFixturesActivity : Activity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val i = intent
        i?.getStringExtra("match")?.let {
            SportsFixturePrefs.setFailure(this, it)
            SafeLog.i(TAG, "fixture channel-match failure=" + SportsFixturePrefs.failure(this).key)
        }
        if (i?.hasExtra("enabled") == true) {
            val on = i.getBooleanExtra("enabled", false)
            SportsFixturePrefs.setEnabled(this, on, System.currentTimeMillis())
            SafeLog.i(TAG, "fixture mode " + (if (on) "ON" else "OFF") + "; ending the process so the next launch starts clean")
            finish()
            Process.killProcess(Process.myPid())
            return
        }
        finish()
    }

    private companion object {
        const val TAG = "SportsFixture"
    }
}

/** Real fixtures: assets of the tutorialTest source set, one instance per activation epoch. */
internal class TutorialSportsFixtures(private val app: Context, epochMs: Long) : SportsFeedFixtures {
    private val script = SportsFixtureScript(
        boards = mapOf(
            "ncaab" to asset("scoreboard_ncaab_2026-02-14.json"),
            "nfl" to asset("scoreboard_nfl_scheduled.json"),
            "mlb" to asset("scoreboard_mlb_final.json"),
        ).filterValues { it.isNotEmpty() },
        epochMs = epochMs,
    )
    private val match = SportsFixtureChannelMatch(script, { SportsFixturePrefs.failure(app) }, { SafeLog.i(TAG, it) })

    override val label: String = "TEST FIXTURE"

    override fun transport(backend: () -> List<SportsEvent>): EspnTransport = EspnTransport { url ->
        val body = script.body(url, System.currentTimeMillis(), backend())
        SafeLog.i(TAG, "fixture scoreboard league=" + SportsFixtureScript.leagueOf(url) + " bytes=" + body.length)
        EspnHttpResponse(200, null, body)
    }

    override suspend fun channelMatch(q: String, backend: List<SportsEvent>): SportsApiResult<List<SportsChannelMatch.Answer>> =
        match.answer(q, backend)

    private fun asset(name: String): String =
        runCatching { app.assets.open("sports-fixtures/$name").bufferedReader().use { it.readText() } }.getOrDefault("")

    private companion object {
        const val TAG = "SportsFixture"
    }
}

/**
 * GoatTV Test ONLY: withholds the backend's device-feed grant on THIS TV, as if the production switch were off,
 * without touching the switch customers share (remote disable / reactivation test). Works in the optimized
 * (non-debuggable) Test build; it can only take the grant away. Takes effect at the next backend answer.
 *
 *   adb shell am start -n tv.own.owntv.tutorialtest/tv.own.owntv.features.sports.live.SportsGrantTestActivity --ez withhold true
 *   adb shell am start -n tv.own.owntv.tutorialtest/tv.own.owntv.features.sports.live.SportsGrantTestActivity --ez withhold false
 *   ... --ez backendDown true|false   (every Sports refresh request fails as unreachable: fail-closed test)
 */
internal object SportsGrantTestPrefs {
    private const val FILE = "sports_feed_grant_test"
    private const val KEY_WITHHOLD = "withhold"
    private const val KEY_BACKEND_DOWN = "backend_down"

    fun withhold(c: Context): Boolean = c.getSharedPreferences(FILE, Context.MODE_PRIVATE).getBoolean(KEY_WITHHOLD, false)
    fun setWithhold(c: Context, on: Boolean) {
        c.getSharedPreferences(FILE, Context.MODE_PRIVATE).edit().putBoolean(KEY_WITHHOLD, on).commit()
    }

    fun backendDown(c: Context): Boolean = c.getSharedPreferences(FILE, Context.MODE_PRIVATE).getBoolean(KEY_BACKEND_DOWN, false)
    fun setBackendDown(c: Context, on: Boolean) {
        c.getSharedPreferences(FILE, Context.MODE_PRIVATE).edit().putBoolean(KEY_BACKEND_DOWN, on).commit()
    }
}

/** adb switch (no UI) for [SportsGrantTestPrefs]. */
class SportsGrantTestActivity : Activity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        if (intent?.hasExtra("withhold") == true) {
            val on = intent.getBooleanExtra("withhold", false)
            SportsGrantTestPrefs.setWithhold(this, on)
            SafeLog.i(TAG, "grant withhold=" + on + " (takes effect at the next backend answer)")
        }
        if (intent?.hasExtra("backendDown") == true) {
            val down = intent.getBooleanExtra("backendDown", false)
            SportsGrantTestPrefs.setBackendDown(this, down)
            SafeLog.i(TAG, "backend down=" + down + " (Sports refresh requests fail as unreachable)")
        }
        finish()
    }

    private companion object {
        const val TAG = "SportsFeed"
    }
}

/** Installs the fixture hook at process start (tutorialTest manifest only). */
class SportsFixtureInstaller : ContentProvider() {
    override fun onCreate(): Boolean {
        val app = context?.applicationContext ?: return false
        SportsDeviceFeedRemote.testWithhold = { SportsGrantTestPrefs.withhold(app) }
        SportsDeviceFeedRemote.testBackendDown = { SportsGrantTestPrefs.backendDown(app) }
        var cached: TutorialSportsFixtures? = null
        var cachedEpoch = 0L
        SportsFeedFixtureMode.installed = {
            if (!SportsFixturePrefs.enabled(app)) {
                cached = null
                null
            } else {
                val epoch = SportsFixturePrefs.epoch(app)
                cached?.takeIf { cachedEpoch == epoch } ?: TutorialSportsFixtures(app, epoch).also { cached = it; cachedEpoch = epoch }
            }
        }
        return true
    }

    override fun query(uri: Uri, projection: Array<out String>?, selection: String?, selectionArgs: Array<out String>?, sortOrder: String?): Cursor? = null
    override fun getType(uri: Uri): String? = null
    override fun insert(uri: Uri, values: ContentValues?): Uri? = null
    override fun delete(uri: Uri, selection: String?, selectionArgs: Array<out String>?): Int = 0
    override fun update(uri: Uri, values: ContentValues?, selection: String?, selectionArgs: Array<out String>?): Int = 0
}

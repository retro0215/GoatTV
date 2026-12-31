package tv.own.owntv.features.askai

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.distinctUntilChanged

/**
 * Whether this customer sees Ask AI at all. In a customer app it is closed until the service has verified the app and
 * says this subscription is allowed, and it closes again when the service says no, the playlist changes or the answer
 * can no longer be confirmed. Nothing is shown, asked or explained to a customer who is not allowed.
 *
 * While Ask AI is switched off for the brand, a check is one small request naming only the brand (no key, no account
 * check, no device id): the service refuses it at the first step. It never runs during the first moments after start.
 */
class AskAiAccess(
    /** GoatTV Test: always shown (simulated or staging assistant). */
    private val always: Boolean,
    private val engine: () -> AskAiEngine?,
    /** The profile and playlist in use: a change closes Ask AI until the new one is confirmed. */
    private val subscription: Flow<Any?>,
    private val now: () -> Long = { android.os.SystemClock.elapsedRealtime() },
) {
    private val _open = MutableStateFlow(always)
    val open: StateFlow<Boolean> = _open.asStateFlow()

    private var last: Any? = NONE
    private var checkedAt: Long? = null
    private var quickLeft = 0
    /** The quick rechecks for "no answer" were given once since the last answer. */
    private var quickGiven = false

    /** Runs while the app is in the foreground. */
    suspend fun watch() {
        if (always) return
        val service = engine() ?: return
        subscription.distinctUntilChanged().collectLatest { current ->
            if (last !== NONE && last != current) {
                _open.value = false
                checkedAt = null
                quickLeft = 0
                quickGiven = false
                service.forgetSubscription()
            }
            last = current
            delay(START_DELAY_MS)
            while (true) {
                val wait = checkedAt?.let { it + pause() - now() } ?: 0
                if (wait > 0) delay(wait)
                val was = _open.value
                var silent = false
                _open.value = try {
                    service.capabilities().isNotEmpty()
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Exception) {
                    silent = true
                    false
                }
                silent = silent || service.unanswered
                checkedAt = now()
                // Wi-Fi that comes up after the TV must not hide Ask AI for an hour; a refusal is not asked again early.
                val soon = was || (silent && !quickGiven)
                quickLeft = if (_open.value) 0 else if (soon) QUICK_RECHECKS else maxOf(0, quickLeft - 1)
                quickGiven = silent && !_open.value && (quickGiven || soon)
            }
        }
    }

    /** Just closed or not answered (a short network break, a playlist renewal): asked again soon a few times, then once an hour. */
    private fun pause(): Long = if (_open.value) OPEN_RECHECK_MS else if (quickLeft > 0) QUICK_RECHECK_MS else CLOSED_RECHECK_MS

    companion object {
        private val NONE = Any()
        const val START_DELAY_MS = 20_000L
        const val OPEN_RECHECK_MS = 5 * 60_000L + 5_000L // just past the engine's 5-minute memory of the last answer
        const val CLOSED_RECHECK_MS = 60 * 60_000L
        const val QUICK_RECHECK_MS = 2 * 60_000L
        const val QUICK_RECHECKS = 3

        /** The app's one instance (set by the DI module), for code outside Compose. */
        @Volatile
        var current: AskAiAccess? = null
    }
}

package tv.own.owntv.core.profiles

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.job
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicInteger

/**
 * Phase 10N: the one place the app learns that the active profile is changing, whatever changes it ("Who's watching?",
 * deleting the active profile, a backup restore, finishing setup).
 *
 * The contract:
 *  - [epoch] goes up before the new profile is stored and again after it. Anything that takes time to start (a
 *    permission check, a portal link) notes it first and compares it right before starting. Comparing profile ids is
 *    not enough: after going away and back the id is the same again.
 *  - Each [onChange] listener first saves what the outgoing profile was watching, then every listener stops and forgets
 *    what belonged to it. This happens before the new id is stored, and again after it, in case something started in
 *    between.
 *  - [watch] is the safety net: an id that changed without [changing] has the same effect as soon as it is seen.
 *
 * Lists do not depend on this class: they show only what was loaded for the profile in use (see [currentOnly]).
 * Nothing here deletes or changes stored data.
 */
class ProfileTransitions {
    private class Listener(val save: () -> Unit, val clear: () -> Unit)

    private val listeners = CopyOnWriteArrayList<Listener>()
    private val changes = AtomicInteger()

    /** The last profile id whose change was handled; null before any is known. */
    @Volatile private var handled: Long? = null

    /** Goes up on every profile change. Something that began under another value must not start. */
    val epoch: Int get() = changes.get()

    /** Stores the new id with [write]. Choosing the profile that is already active is not a change. */
    suspend fun changing(from: Long, to: Long, write: suspend () -> Unit) {
        if (from == to) return write()
        var stored = false
        try {
            endCurrent()
            handled = to
            write()
            stored = true
        } finally {
            if (!stored) handled = from
            withContext(NonCancellable) { endCurrent() }
        }
    }

    /**
     * Ends everything the active profile started. Also called on its own before that profile is deleted, because its
     * row goes before another profile becomes active.
     */
    suspend fun endCurrent() {
        changes.incrementAndGet()
        if (listeners.isNotEmpty()) withContext(Dispatchers.Main.immediate) { notifyListeners() }
    }

    /** Follows the stored profile id, for the app's lifetime. The first id seen is not a change. */
    fun watch(activeProfileId: Flow<Long>, scope: CoroutineScope): Job = scope.launch {
        activeProfileId.collect { id ->
            val before = handled
            handled = id
            if (before != null && before != id) endCurrent()
        }
    }

    /**
     * Until [scope] ends (null: for the app's lifetime): on every change, [save] (what was being watched, while its position can still be read), and
     * after every listener has saved, [clear]. Both run on the main thread and must not wait for anything.
     */
    fun onChange(scope: CoroutineScope?, save: () -> Unit = {}, clear: () -> Unit) {
        val listener = Listener(save, clear)
        listeners += listener
        scope?.coroutineContext?.job?.invokeOnCompletion { listeners -= listener }
    }

    private fun notifyListeners() {
        listeners.forEach { runStep(it.save) }
        listeners.forEach { runStep(it.clear) }
    }

    /** One listener's failure must not keep the others from stopping. */
    private fun runStep(step: () -> Unit) {
        runCatching(step).onFailure { tv.own.owntv.core.diagnostics.SafeLog.w(TAG, "profile change step failed", it) }
    }

    private companion object {
        const val TAG = "ProfileTransitions"
    }
}

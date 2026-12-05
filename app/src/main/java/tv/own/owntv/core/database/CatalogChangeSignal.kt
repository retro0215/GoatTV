package tv.own.owntv.core.database

import androidx.room.InvalidationTracker
import java.util.concurrent.atomic.AtomicLong

/**
 * PERF-008: tells a cache of catalogue-derived results whether the catalogue changed since it was computed.
 *
 * [version] returns a number that moves whenever a table the result was built from is written, or null
 * while a sync's bulk write is running (the catalogue is changing: nothing computed now may be kept).
 */
interface CatalogChangeSignal {
    /** The current version, or null while a sync is writing the catalogue. Call from a worker thread. */
    fun version(): Long?
}

/**
 * The app's [CatalogChangeSignal]: Room's own invalidation tracker — the mechanism every Room Flow and
 * PagingSource in the app already relies on — watching [TABLES], plus the sync gate ([CatalogWriteGate]),
 * which marks a sync's bulk write synchronously from its start to its end (completed, failed or cancelled).
 *
 * Every write through Room's connections counts, whichever path made it: a sync, a playlist deleted,
 * replaced or restored from a backup, a rating filled in by metadata, a title watched (the history feeds
 * the ranking), or a category renamed or reclassified.
 */
class RoomCatalogChangeSignal(
    private val tracker: () -> InvalidationTracker,
    private val gate: CatalogWriteGate = CatalogWriteGate.shared,
) : CatalogChangeSignal {
    private val changes = AtomicLong()
    @Volatile private var observing = false

    private val observer = object : InvalidationTracker.Observer(TABLES) {
        override fun onInvalidated(tables: Set<String>) {
            changes.incrementAndGet()
        }
    }

    override fun version(): Long? {
        if (!observing) {
            synchronized(this) {
                if (!observing) {
                    tracker().addObserver(observer) // @WorkerThread: registers before the first version is read
                    observing = true
                }
            }
        }
        if (gate.writing) return null
        // Both counters only grow, so a write seen by either one moves the sum.
        return changes.get() + gate.completedWrites
    }

    companion object {
        /** What the Home Top-10 is built from: the titles, their categories and the watch history. */
        val TABLES = arrayOf("movies", "series", "categories", "watch_history")
    }
}

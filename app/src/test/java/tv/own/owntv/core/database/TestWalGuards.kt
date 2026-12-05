package tv.own.owntv.core.database

import java.sql.Connection

/** Test guards for [WalGuard]: one that never stops a run, and one on a real SQLite connection (JDBC). */
object TestWalGuards {

    /** For tests whose subject is not storage: unlimited space, no checkpoint information. */
    fun unlimited(): WalGuard = WalGuard(object : WalGuard.Wal {
        override fun checkpointPassive(): WalGuard.Checkpoint? = null
        override fun pageSize(): Long = 4096L
        override fun freeBytes(): Long = Long.MAX_VALUE
    })

    /** The statements [tv.own.owntv.core.repository.EpgRepository] runs, on [conn]; [free] stands in for the volume. */
    class JdbcWal(private val conn: Connection, var free: Long = Long.MAX_VALUE) : WalGuard.Wal {
        var checkpoints = 0
            private set

        override fun checkpointPassive(): WalGuard.Checkpoint? {
            checkpoints++
            return conn.createStatement().use { st ->
                st.executeQuery("PRAGMA wal_checkpoint(PASSIVE)").use { r ->
                    if (r.next()) WalGuard.Checkpoint(r.getInt(1) != 0, r.getLong(2), r.getLong(3)) else null
                }
            }
        }

        override fun pageSize(): Long = conn.createStatement().use { st -> st.executeQuery("PRAGMA page_size").use { r -> r.next(); r.getLong(1) } }

        override fun freeBytes(): Long = free
    }
}

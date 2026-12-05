package tv.own.owntv.core.database

/**
 * [WalGuard.Wal] on the app database: a PASSIVE checkpoint, the page size, and the free space of the volume
 * that holds the database. Shared by the guide import (Phase 10O) and the catalogue position pass.
 */
class RoomWal(
    private val db: OwnTVDatabase,
    private val context: android.content.Context,
) : WalGuard.Wal {
    override fun checkpointPassive(): WalGuard.Checkpoint? =
        db.openHelper.writableDatabase.query("PRAGMA wal_checkpoint(PASSIVE)").use { c ->
            if (c.moveToFirst()) WalGuard.Checkpoint(c.getInt(0) != 0, c.getLong(1), c.getLong(2)) else null
        }

    override fun pageSize(): Long =
        db.openHelper.writableDatabase.query("PRAGMA page_size").use { c -> if (c.moveToFirst()) c.getLong(0) else 4096L }

    override fun freeBytes(): Long =
        context.getDatabasePath(OwnTVDatabase.NAME).parentFile?.usableSpace ?: Long.MAX_VALUE
}

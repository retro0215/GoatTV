package tv.own.owntv.core.database

import androidx.paging.PagingSource.LoadParams
import org.junit.Assert.assertEquals
import org.junit.Test
import java.io.File

/**
 * PERF-012 upgrade guard (Phase 10K). [DirectCountPagingSource] copies Room's LimitOffsetPagingSource (room-paging
 * 2.8.4) except for the count, and [CatalogSearchPaging] calls `InvalidationTracker.refresh(...)`, which Room marks for
 * its own library group (used with a narrow `@SuppressLint("RestrictedApi")`).
 *
 * A Room upgrade must therefore be a deliberate, reviewed change:
 *  1. compare room-paging's `CommonLimitOffsetImpl` / `RoomPagingUtil` with [DirectCountPagingSource] (load order,
 *     key arithmetic, the post-append refresh check, invalidation) and port any change;
 *  2. confirm `InvalidationTracker.refresh(vararg tables)` still exists with the same meaning (true = a pending change
 *     was found and reported), or replace it with Room's public equivalent if one has appeared;
 *  3. re-run CatalogSearchEquivalenceTest and DirectCountPagingSourceTest, then update the pinned version below.
 *
 * BEHAVIOURAL parity with Room's own key arithmetic, plus the version pin.
 */
class RoomPagingCompatibilityTest {

    @Test fun `the pinned Room version is the one DirectCountPagingSource was copied from`() {
        val toml = (File("gradle/libs.versions.toml").takeIf(File::exists) ?: File("../gradle/libs.versions.toml")).readText()
        val room = Regex("""(?m)^room\s*=\s*"([^"]+)"""").find(toml)?.groupValues?.get(1)
        assertEquals(
            "Room changed: review DirectCountPagingSource and CatalogSearchPaging against the new room-paging (see this class's doc) before updating this pin",
            "2.8.4", room,
        )
    }

    @Test fun `limit and offset match Room's own RoomPagingUtil for every load type`() {
        for (count in listOf(0, 1, 59, 60, 61, 89, 90, 91, 200, 1_000)) {
            for (key in listOf(0, 1, 30, 59, 60, 61, 90, 150, 199, 200, 999, 1_500)) {
                for (size in listOf(60, 90)) {
                    for (params in listOf<LoadParams<Int>>(
                        LoadParams.Refresh(key, size, true), LoadParams.Append(key, size, true), LoadParams.Prepend(key, size, true),
                    )) {
                        val label = "${params::class.simpleName} key=$key size=$size count=$count"
                        @Suppress("RestrictedApi")
                        assertEquals(label, androidx.room.paging.util.getLimit(params, key), DirectCountPagingSource.limitFor(params, key))
                        @Suppress("RestrictedApi")
                        assertEquals(label, androidx.room.paging.util.getOffset(params, key, count), DirectCountPagingSource.offsetFor(params, key, count))
                    }
                }
            }
        }
    }
}

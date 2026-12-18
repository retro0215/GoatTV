package tv.own.owntv.features.askai

import io.mockk.coVerify
import io.mockk.mockk
import kotlinx.coroutines.delay
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Test
import tv.own.owntv.core.database.dao.SourceDao
import tv.own.owntv.core.database.entity.SourceEntity
import tv.own.owntv.core.model.SourceType
import tv.own.owntv.core.parser.XtreamClient

class AskAiSubscriptionTest {
    private val now = 1_800_000_000_000L
    private val stored = now + 5 * 86_400_000L
    private val lastSync = now - 3_600_000L
    private val sourceDao = mockk<SourceDao>(relaxed = true)

    private fun source(type: SourceType, expiry: Long? = stored) = SourceEntity(
        id = 4, name = "My TV", type = type, url = "http://example.invalid", expiryMs = expiry, lastSyncAt = lastSync,
    )

    private fun reader(check: AccountCheck, timeoutMs: Long = 8_000) = RoomAskAiSubscriptionReader(
        settings = mockk(relaxed = true), profileDao = mockk(relaxed = true), sourceDao = sourceDao,
        accountCheck = check, now = { now }, timeoutMs = timeoutMs,
    )

    @Test
    fun anXtreamAccountIsCheckedWithTheProviderNow_andTheHomeWarningFollows() = runTest {
        val fresh = now + 30 * 86_400_000L
        val s = reader({ XtreamClient.XtAccountDetails(expiryMs = fresh, maxConnections = 2, authenticated = true, status = "Active") })
            .statusFor(source(SourceType.XTREAM), online = true)
        assertEquals(SubscriptionStatus.Verified("My TV", fresh, 2, now), s)
        coVerify { sourceDao.updateExpiry(4, fresh, null) }
    }

    @Test
    fun aProviderThatDoesNotAnswer_showsTheLastConfirmedDateMarkedNotRefreshed() = runTest {
        val s = reader({ null }).statusFor(source(SourceType.XTREAM), online = true)
        assertEquals(SubscriptionStatus.NotRefreshed("My TV", stored, lastSync, SubscriptionStatus.NotRefreshed.Reason.UNREACHABLE), s)
    }

    @Test
    fun aSlowProviderTimesOutIntoNotRefreshed() = runTest {
        val s = reader({ delay(60_000); null }, timeoutMs = 1_000).statusFor(source(SourceType.XTREAM), online = true)
        assertEquals(SubscriptionStatus.NotRefreshed.Reason.UNREACHABLE, (s as SubscriptionStatus.NotRefreshed).reason)
    }

    @Test
    fun offline_theProviderIsNotAsked() = runTest {
        var asked = false
        val s = reader({ asked = true; null }).statusFor(source(SourceType.XTREAM), online = false)
        assertEquals(SubscriptionStatus.NotRefreshed("My TV", stored, lastSync, SubscriptionStatus.NotRefreshed.Reason.OFFLINE), s)
        assertEquals(false, asked)
    }

    @Test
    fun anExpiredAccountIsSaidPlainly() = runTest {
        val s = reader({ XtreamClient.XtAccountDetails(expiryMs = now - 1, authenticated = false, status = "Expired") })
            .statusFor(source(SourceType.XTREAM), online = true)
        assertEquals(SubscriptionStatus.Expired("My TV", now - 1), s)
    }

    @Test
    fun aRefusedLoginThatIsNotExpiryIsNotPresentedAsVerified() = runTest {
        val s = reader({ XtreamClient.XtAccountDetails(expiryMs = stored + 1, authenticated = false, status = "Banned") })
            .statusFor(source(SourceType.XTREAM), online = true)
        assertEquals(SubscriptionStatus.NotRefreshed.Reason.UNREACHABLE, (s as SubscriptionStatus.NotRefreshed).reason)
    }

    @Test
    fun otherPlaylistTypes() = runTest {
        val r = reader({ error("must not be asked") })
        assertEquals(SubscriptionStatus.NoAccountInfo("My TV"), r.statusFor(source(SourceType.M3U, expiry = null), true))
        assertEquals(
            SubscriptionStatus.NotRefreshed("My TV", stored, lastSync, SubscriptionStatus.NotRefreshed.Reason.NOT_SUPPORTED),
            r.statusFor(source(SourceType.STALKER), true),
        )
    }

    @Test
    fun daysLeftCountsWholeDays() {
        assertEquals(0L, daysLeft(now + 3_600_000L, now))
        assertEquals(16L, daysLeft(now + 16 * 86_400_000L + 1, now))
        assertEquals(-1L, daysLeft(now - 1, now))
    }
}

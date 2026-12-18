package tv.own.owntv.features.askai

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.withTimeoutOrNull
import tv.own.owntv.core.database.dao.ProfileDao
import tv.own.owntv.core.database.dao.SourceDao
import tv.own.owntv.core.database.dao.existingProfileIdOrNull
import tv.own.owntv.core.database.entity.SourceEntity
import tv.own.owntv.core.diagnostics.SafeLog
import tv.own.owntv.core.model.SourceType
import tv.own.owntv.core.parser.XtreamClient
import tv.own.owntv.features.settings.data.SettingsRepository

/**
 * Subscription answers (plan §9.2), entirely on the device and read-only:
 *
 * - the account is the customer's own playlist login, so only its holder's device can ask;
 * - for an Xtream login the provider is asked again now, and the answer is marked [SubscriptionStatus.Verified];
 * - when that is not possible (offline, provider unreachable, a playlist type that cannot be asked), the last value
 *   the app confirmed is shown as [SubscriptionStatus.NotRefreshed], with when it was confirmed;
 * - nothing is renewed, charged or changed, and nothing goes to the assistant.
 */
interface AskAiSubscriptionReader {
    suspend fun read(online: Boolean): SubscriptionStatus
}

/** The provider's live account check; separated so it can be faked in tests. */
fun interface AccountCheck {
    /** Null when the provider could not be asked or did not answer. */
    suspend fun check(source: SourceEntity): XtreamClient.XtAccountDetails?
}

class RoomAskAiSubscriptionReader(
    private val settings: SettingsRepository,
    private val profileDao: ProfileDao,
    private val sourceDao: SourceDao,
    private val accountCheck: AccountCheck,
    private val now: () -> Long = System::currentTimeMillis,
    private val timeoutMs: Long = 8_000,
) : AskAiSubscriptionReader {

    /** The playlist in use: the top-bar choice when one is set, else the profile's soonest-expiring playlist. */
    private suspend fun currentSource(): SourceEntity? {
        val pid = profileDao.existingProfileIdOrNull(settings.activeProfileId.first()) ?: return null
        val all = sourceDao.observeForProfile(pid).first().filter { it.type != SourceType.LOCAL_BACKUP }
        val defaultId = settings.defaultSourceId.first()
        return all.firstOrNull { it.id == defaultId }
            ?: all.filter { it.expiryMs != null }.minByOrNull { it.expiryMs!! }
            ?: all.firstOrNull()
    }

    override suspend fun read(online: Boolean): SubscriptionStatus {
        val source = currentSource() ?: return SubscriptionStatus.NoPlaylist
        return statusFor(source, online)
    }

    /** The playlist in use with its status: the Ask AI session's subscription report is built from both. */
    suspend fun readWithSource(online: Boolean): Pair<SourceEntity?, SubscriptionStatus> {
        val source = currentSource() ?: return null to SubscriptionStatus.NoPlaylist
        return source to statusFor(source, online)
    }

    internal suspend fun statusFor(source: SourceEntity, online: Boolean): SubscriptionStatus {
        val name = source.name
        return when (source.type) {
            SourceType.M3U, SourceType.LOCAL_BACKUP ->
                if (source.expiryMs == null) SubscriptionStatus.NoAccountInfo(name)
                else SubscriptionStatus.NotRefreshed(name, source.expiryMs, source.lastSyncAt, SubscriptionStatus.NotRefreshed.Reason.NOT_SUPPORTED)
            // Stalker portals answer only through a full handshake; the value from the last sync is shown.
            SourceType.STALKER ->
                if (source.expiryMs == null && source.expiryDate.isNullOrBlank()) SubscriptionStatus.NoAccountInfo(name)
                else SubscriptionStatus.NotRefreshed(name, source.expiryMs, source.lastSyncAt, SubscriptionStatus.NotRefreshed.Reason.NOT_SUPPORTED)
            SourceType.XTREAM -> {
                if (!online) {
                    return SubscriptionStatus.NotRefreshed(name, source.expiryMs, source.lastSyncAt, SubscriptionStatus.NotRefreshed.Reason.OFFLINE)
                }
                val details = try {
                    withTimeoutOrNull(timeoutMs) { accountCheck.check(source) }
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Exception) {
                    SafeLog.w(TAG, "account check failed for source ${source.id}", e)
                    null
                }
                when {
                    details == null ->
                        SubscriptionStatus.NotRefreshed(name, source.expiryMs, source.lastSyncAt, SubscriptionStatus.NotRefreshed.Reason.UNREACHABLE)
                    details.refusedAsExpired(now()) -> SubscriptionStatus.Expired(name, details.expiryMs ?: source.expiryMs)
                    // The panel answered but refused the login for another reason: nothing verified to show.
                    details.authenticated == false ->
                        SubscriptionStatus.NotRefreshed(name, source.expiryMs, source.lastSyncAt, SubscriptionStatus.NotRefreshed.Reason.UNREACHABLE)
                    else -> {
                        // Keep the Home expiry warning in step with what the customer was just told.
                        if (details.expiryMs != source.expiryMs) runCatching { sourceDao.updateExpiry(source.id, details.expiryMs, null) }
                        SubscriptionStatus.Verified(name, details.expiryMs, details.maxConnections, now())
                    }
                }
            }
        }
    }

    private companion object {
        const val TAG = "AskAi"
    }
}

/** Whole days left until [expiryMs] (0 on the last day, negative once it has passed). */
fun daysLeft(expiryMs: Long, nowMs: Long): Long = Math.floorDiv(expiryMs - nowMs, 86_400_000L)

package tv.own.owntv.core.history

/**
 * WP-D (OwnTV 5.2.3 audit, from OwnTV Core 437df4b8): profiles whose "Save watch history" switch is off. Off stops
 * new History entries for that profile (Live channels, films, episodes and series it plays), so they no longer feed
 * History, the recent rows, the TV launcher's Watch Next channels or Ask AI's picks. Resume points (playback_progress)
 * are separate and kept; what is already in History stays until the customer clears it. Kept in step with the
 * setting by the app at start ([tv.own.owntv.OwnTVApp]); until the first read it records, as before.
 */
object WatchHistoryPolicy {
    @Volatile var historyOff: Set<Long> = emptySet()

    fun records(profileId: Long): Boolean = profileId !in historyOff
}

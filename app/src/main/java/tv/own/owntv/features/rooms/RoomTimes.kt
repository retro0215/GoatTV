package tv.own.owntv.features.rooms

import android.content.Context
import tv.own.owntv.ui.format.formatBestDateTime
import tv.own.owntv.ui.format.formatSystemTime

/**
 * ROOMS-007: a room's opening time as the app shows times elsewhere: in the app's language, with that language's
 * order and separators, the device's 12- or 24-hour clock, and the device's time zone (as before). Display only:
 * whether a room is open is still decided from its timestamps ([tv.own.owntv.rooms.RoomAccessPolicy]).
 */
internal object RoomTimes {
    /** Weekday and time, for the list of rooms. */
    fun listStart(context: Context, startsAtMs: Long): String = formatBestDateTime(context, "EEE", startsAtMs)

    /** Time of day only, for the notice on a locked room. */
    fun opensAt(context: Context, startsAtMs: Long): String = formatSystemTime(context, startsAtMs)

    /** Weekday, date and time, for the page of a room that has not opened. */
    fun fullStart(context: Context, startsAtMs: Long): String = formatBestDateTime(context, "EEEMMMd", startsAtMs)
}

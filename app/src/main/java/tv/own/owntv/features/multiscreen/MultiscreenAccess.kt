package tv.own.owntv.features.multiscreen

/**
 * Which live channels the active profile may see and play in Multiscreen (BUG-001): Live TV's rules, now
 * shared with Sports and Rooms as [tv.own.owntv.core.content.LiveChannelAccess].
 */
internal typealias MultiscreenAccess = tv.own.owntv.core.content.LiveChannelAccess

/** What happened to a request to put a channel in Multiscreen. */
/** CONNECTION_LIMIT (BUG-019): the channel's playlist already uses every connection its account allows. */
enum class MultiscreenAddResult { ADDED, FULL, NOT_ALLOWED, CONNECTION_LIMIT }

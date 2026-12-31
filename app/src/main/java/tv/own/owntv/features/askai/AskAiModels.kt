package tv.own.owntv.features.askai

/**
 * Ask AI (all four brands, one name). The device side of the contract in goattv-admin
 * `ask-ai-service/docs/API-CONTRACT.md`:
 *
 * - the assistant (simulated for now, the Ask AI service later) only turns a question into an [AskAiIntent] and
 *   ranks candidates the device sent it;
 * - everything a customer can see or play comes from this device's own catalog, filtered by the active profile's
 *   rules ([AskAiCatalog]). A title the catalog does not have is never shown, so availability is never invented;
 * - nothing here is stored: the conversation lives in memory and ends with the profile or the app (D6).
 */

enum class AskAiMediaType { MOVIE, SERIES, LIVE }

/** A title the assistant proposes. The device decides whether this customer has it. */
data class SuggestedTitle(val title: String, val year: Int? = null)

enum class RecentWindow(val days: Int) { TODAY(1), WEEK(7), MONTH(30) }

/**
 * Subscription questions answered on the device. EXPIRY, DAYS_LEFT and CONNECTIONS come from the customer's own provider
 * (checked live); RENEW, UPGRADE and CONTACT also need the authorized support contact, which only the Ask AI service
 * decides (Reseller Intelligence stage 5: after verifying who sold this subscription; otherwise a neutral message).
 */
enum class SubscriptionTopic {
    EXPIRY, DAYS_LEFT, RENEW, CONNECTIONS, UPGRADE, CONTACT;

    /** Whether the answer carries the authorized support contact (and so asks the service for it). */
    val needsContact: Boolean get() = this == RENEW || this == UPGRADE || this == CONTACT
}

enum class SupportArea { BUFFERING, FREEZING, AUDIO, LOGIN, CONNECTIVITY, SPORTS, GUIDE, APP_UPDATE, OTHER }

enum class UnsupportedReason { OFF_TOPIC, UNSAFE, UNCLEAR }

/** The server's intent union (contract §5), one Kotlin type per kind. */
sealed interface AskAiIntent {
    /** [year]: a release year the viewer gave ("DeLorean 1981 documentary"), which picks among same-name titles. */
    data class TitleLookup(val query: String, val mediaTypes: Set<AskAiMediaType> = emptySet(), val year: Int? = null) : AskAiIntent
    data class Discover(
        val suggestedTitles: List<SuggestedTitle>,
        val mediaTypes: Set<AskAiMediaType> = emptySet(),
        val genres: List<String> = emptyList(),
        /** Release years the customer asked for ("movies from the 90s", "2026 movies"). */
        val yearFrom: Int? = null,
        val yearTo: Int? = null,
    ) : AskAiIntent
    data class MoreLikeThis(val seed: AskAiCard, val suggestedTitles: List<SuggestedTitle>) : AskAiIntent
    data class RecentlyAdded(val window: RecentWindow, val mediaTypes: Set<AskAiMediaType> = emptySet()) : AskAiIntent
    data class LiveNow(val query: String?) : AskAiIntent
    data class Sports(val team: String?, val league: String?) : AskAiIntent
    data class Channel(val name: String) : AskAiIntent
    data class Subscription(val topic: SubscriptionTopic) : AskAiIntent
    data class Support(val area: SupportArea) : AskAiIntent
    data class Unsupported(val reason: UnsupportedReason) : AskAiIntent
    /** Ask AI 2.0: something the app should do ([available] false: the brand has app control switched off). */
    data class Action(val action: AskAiAction, val available: Boolean = true) : AskAiIntent

    /** Kinds that need the second (rank) call. The others are answered on the device. */
    val needsRank: Boolean get() = this is Discover || this is MoreLikeThis
}

/**
 * One verified title or channel on this device. [key] is the stable `type:sourceId:remoteId` key (Room ids change on
 * every re-sync); [id] is the row id at the time of the answer and is re-checked by the existing play/open paths.
 */
data class AskAiCard(
    val key: String,
    val type: AskAiMediaType,
    val id: Long,
    val title: String,
    val year: Int? = null,
    val rating: Double? = null,
    val posterUrl: String? = null,
    /** Catalog-addition time (provider `added`), kept apart from [year] (release). */
    val addedAt: Long? = null,
    /** Series only: [addedAt] may be the provider's last-modified time, so the screen says "updated". */
    val addedIsUpdate: Boolean = false,
    /** Short reason from the ranking step, shown on the card. */
    val reason: String? = null,
    /** Which version Watch now highlights when the title has several (the question asked for 4K / Dolby Vision). */
    val wish: VersionWish = VersionWish.STANDARD,
    /** Live channels: the provider's channel number (as the channel list shows it), when there is one. */
    val number: Int? = null,
    /** Live channels: where the provider places it (see [AskAiChannelRegion]), when it says. */
    val region: String? = null,
    /** Live channels: the quality the provider advertises (4K, FHD, HD, SD), when it says. */
    val quality: String? = null,
    /** Movies and series picked on the device: why, said on the card instead of an assistant-written reason. */
    val why: AskAiWhy? = null,
) {
    /** The title as picks are remembered (letters and digits, no provider tag): the same for every copy. */
    val pickSignature: String get() = AskAiTitles.signature(AskAiTitles.withoutPrefix(title))
}

/** The customer's verdict on a pick, from its card. */
enum class AskAiFeedback { SEEN, NOT_FOR_ME }

/** The version a customer asked for: the standard 1080p one unless they said 4K or Dolby Vision. */
enum class VersionWish { STANDARD, UHD, DOLBY_VISION }

/** What the device found for an intent, before ranking. Refs are `c01`… in the order sent. */
data class AskAiCandidates(val cards: List<AskAiCard>) {
    fun ref(index: Int): String = "c" + (index + 1).toString().padStart(2, '0')
    val byRef: Map<String, AskAiCard> get() = cards.mapIndexed { i, c -> ref(i) to c }.toMap()
}

data class AskAiPick(val ref: String, val reason: String)

data class AskAiRanking(val message: String?, val picks: List<AskAiPick>)

/**
 * The verified subscription of the account in use. Built on the device from the customer's own login; never sent to
 * the assistant.
 */
sealed interface SubscriptionStatus {
    val playlistName: String

    /** The provider answered just now. [expiryMs] null = the provider reports no end date. */
    data class Verified(
        override val playlistName: String,
        val expiryMs: Long?,
        val maxConnections: Int,
        val checkedAtMs: Long,
    ) : SubscriptionStatus

    /** The provider could not be reached (or this playlist type cannot be asked): the last confirmed values. */
    data class NotRefreshed(
        override val playlistName: String,
        val expiryMs: Long?,
        val lastConfirmedMs: Long?,
        val reason: Reason,
    ) : SubscriptionStatus {
        enum class Reason { UNREACHABLE, NOT_SUPPORTED, OFFLINE }
    }

    /** The provider refused the login as expired. */
    data class Expired(override val playlistName: String, val expiryMs: Long?) : SubscriptionStatus

    /** M3U and other playlists that report no account at all. */
    data class NoAccountInfo(override val playlistName: String) : SubscriptionStatus

    data object NoPlaylist : SubscriptionStatus {
        override val playlistName: String = ""
    }
}

/** Device-composed answers. The screen turns them into localized text; the assistant's own words are [Text]. */
sealed interface AskAiAnswer {
    data class Picks(val message: String?, override val cards: List<AskAiCard>) : AskAiAnswer
    data class TitleMatches(val query: String, override val cards: List<AskAiCard>) : AskAiAnswer
    data class RecentlyAdded(val window: RecentWindow, override val cards: List<AskAiCard>) : AskAiAnswer
    data class Channels(override val cards: List<AskAiCard>) : AskAiAnswer
    data class Subscription(val topic: SubscriptionTopic, val status: SubscriptionStatus) : AskAiAnswer
    /**
     * Who to contact, how to renew or upgrade (RI stage 5). [contact] is the authorized contact the service verified for
     * this subscription, or null: then the neutral "contact the provider you purchased from" message. [status] is the
     * provider-checked subscription shown with a renewal answer (null for the other topics).
     */
    data class ContactInfo(val topic: SubscriptionTopic, val contact: SupportContact?, val status: SubscriptionStatus? = null) : AskAiAnswer
    data class Sports(val team: String?) : AskAiAnswer
    /** "What's on now": the TV Guide answers it from the local EPG. */
    data object LiveGuide : AskAiAnswer
    /**
     * Troubleshooting. [steps] come from the brand's published help articles (server-filtered), or are null when no
     * article fits; [contact] is the authorized contact the service verified for this subscription (stage 5: never a
     * brand-wide contact), and [neutralContact] means the service had none to give, so the neutral message is shown.
     */
    data class Support(
        val area: SupportArea,
        val steps: String? = null,
        val contact: SupportContact? = null,
        /** False: this provider has no help answers in Ask AI (switched off, or a build without the service). */
        val available: Boolean = true,
        val neutralContact: Boolean = false,
        /** The neutral message is about technical help (false: about the subscription or its renewal). */
        val technicalContact: Boolean = true,
    ) : AskAiAnswer
    data class NothingFound(val forRecent: RecentWindow? = null) : AskAiAnswer
    data class Unsupported(val reason: UnsupportedReason) : AskAiAnswer
    /** Ask AI 2.0 app control: the action and what happened to it (the screen hands READY ones to the app). */
    data class Action(val action: AskAiAction, val outcome: AskAiActionOutcome) : AskAiAnswer

    /** The device check (Smart Device Diagnostics): measured and shown on this device only, never sent to the assistant. */
    data class DeviceCheckResult(
        val check: tv.own.owntv.core.diagnostics.DeviceCheck,
        val findings: List<tv.own.owntv.core.diagnostics.CheckFinding>,
        /** The steps the customer may press now, from the closed list ([tv.own.owntv.core.diagnostics.DeviceFix]). */
        val offers: List<tv.own.owntv.core.diagnostics.DeviceFix> = emptyList(),
        val contactSupport: Boolean = false,
        /** Waiting for the customer's OK for this step. */
        val confirming: tv.own.owntv.core.diagnostics.DeviceFix? = null,
        /** Running this step, then measuring again. */
        val running: tv.own.owntv.core.diagnostics.DeviceFix? = null,
        /** What the new measurements said about the last step. */
        val report: tv.own.owntv.core.diagnostics.FixReport? = null,
    ) : AskAiAnswer

    /** The latest brand announcement, word for word (null: there is none). Never part of what the assistant is sent. */
    data class Announcement(val item: AskAiAnnouncement?) : AskAiAnswer

    /** The verified cards of this answer (none for device-composed text answers). */
    val cards: List<AskAiCard> get() = emptyList()
}

/**
 * An authorized support contact, as the owner entered it in the Reseller Intelligence dashboard: a display name, only
 * the methods configured (phone also means SMS) and optional renewal instructions. Nothing is built into the APK: the
 * service decides it for each answer after verifying who sold this subscription, so a change takes effect at once.
 */
data class SupportContact(
    val label: String,
    val phone: String? = null,
    val whatsapp: String? = null,
    val email: String? = null,
    val telegram: String? = null,
    val website: String? = null,
    /** How to renew, in the owner's (or reseller's) own words. */
    val renewal: String? = null,
) {
    enum class Method { PHONE, WHATSAPP, EMAIL, TELEGRAM, WEBSITE }

    /** The configured methods in display order; never empty for a contact the service sent. */
    val methods: List<Pair<Method, String>>
        get() = listOfNotNull(
            phone?.let { Method.PHONE to it },
            whatsapp?.let { Method.WHATSAPP to it },
            email?.let { Method.EMAIL to it },
            telegram?.let { Method.TELEGRAM to it },
            website?.let { Method.WEBSITE to it },
        )
}

/**
 * The support service's reply: [steps] null means no help article fits (escalate). [neutralContact]: the answer needed
 * a contact but ownership could not be verified (show the neutral message, never a guess).
 */
data class AskAiSupportReply(val steps: String?, val contact: SupportContact?, val neutralContact: Boolean = false, val technicalContact: Boolean = true)

/** RI stage 5: the authorized contact for an ownership question answered on the device; null = neutral message. */
data class AskAiContactReply(val contact: SupportContact?)

/**
 * Non-identifying facts sent with a support question (contract §4.6): versions and category codes only, never URLs,
 * hosts, logs, channel names or account data.
 */
data class AskAiDeviceFacts(val appVersion: String, val androidSdk: Int, val network: String = "unknown")

enum class AskAiRole { USER, ASSISTANT }

/** One line of the in-memory conversation. */
data class AskAiTurn(
    val role: AskAiRole,
    val text: String? = null,
    val answer: AskAiAnswer? = null,
    /** A "More like this" request: the seed title, shown as "More like <title>". */
    val moreLike: String? = null,
)

/** Why the assistant cannot answer right now (no card or text from it is shown). */
enum class AskAiProblem { OFFLINE, NO_PLAYLIST, SUBSCRIPTION_INACTIVE, SERVICE_UNAVAILABLE, BUSY, DAILY_LIMIT, TIMEOUT, FAILED }

sealed interface AskAiStatus {
    /** Nothing asked yet: the welcome and example questions. */
    data object Ready : AskAiStatus
    data object Thinking : AskAiStatus
    data class Answered(val answer: AskAiAnswer) : AskAiStatus
    /** Ask AI cannot be used at all at the moment (offline, no playlist, switched off). */
    data class Unavailable(val problem: AskAiProblem) : AskAiStatus
    /** This question failed; [retryable] shows Try again. */
    data class Failed(val problem: AskAiProblem, val retryable: Boolean) : AskAiStatus
}

data class AskAiUiState(
    val status: AskAiStatus = AskAiStatus.Ready,
    val conversation: List<AskAiTurn> = emptyList(),
    /** The cards on the right; kept while a follow-up question is thinking. */
    val cards: List<AskAiCard> = emptyList(),
    val lastQuestion: String? = null,
    /** Set while the last request was "More like this", so Try again repeats that. */
    val lastSeed: AskAiCard? = null,
    /** The card last opened from Ask AI; focus returns to it when the customer comes back. */
    val openedKey: String? = null,
    /** Spoken replies: the brand switch and this device's choices (Ask AI 2.0 Phase 2). */
    val voice: AskAiVoiceUi = AskAiVoiceUi(),
    /** Counts finished questions, so each reply is spoken once. */
    val answerSeq: Long = 0,
    /** The active profile's Ask AI settings (channel region, personal picks); null until read. */
    val prefs: AskAiProfileSettings? = null,
)

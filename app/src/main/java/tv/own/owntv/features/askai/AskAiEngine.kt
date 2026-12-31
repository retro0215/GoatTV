package tv.own.owntv.features.askai

/**
 * The assistant: the two model calls of the contract. Implemented by [SimulatedAskAiEngine] for this milestone; the
 * Ask AI service client (enrollment token, `/v1/interpret`, `/v1/rank`) replaces it once the service is approved.
 * Neither call ever sees catalog data the device did not choose to send, nor any account data.
 */
interface AskAiEngine {
    /** Call 1: a customer's question (≤ [MAX_QUESTION_CHARS]) to an intent. */
    suspend fun interpret(question: String, kidsProfile: Boolean): AskAiIntent

    /**
     * The customer pressed Try again: the next question, if it is the one that just failed (same words, same context),
     * repeats that request (same requestId) instead of asking anew, so the service answers it once and counts and
     * charges it once (within 9 minutes). Asking again any other way is a new question. Engines without a service ignore it.
     */
    fun repeatLastFailed() = Unit

    /**
     * RI stage 5: the customer switched to another playlist (another subscription, maybe sold by someone else). The
     * service session and anything remembered about the previous subscription are dropped, so the next request opens a
     * session for the new one. Engines without a service ignore it.
     */
    fun forgetSubscription() = Unit

    /** The last [capabilities] got no answer (offline, busy), which is not the same as the service saying no. */
    val unanswered: Boolean get() = false

    /** Call 1 with the last turns of the conversation, so follow-ups ("the second one", "in Spanish") are understood. */
    suspend fun interpret(question: String, kidsProfile: Boolean, context: List<AskAiContextTurn>): AskAiIntent =
        interpret(question, kidsProfile)

    /**
     * The Ask AI 2.0 capabilities this brand has switched on (service grant, e.g. "appControl"). Empty when unknown:
     * a capability nobody confirmed stays off.
     */
    suspend fun capabilities(): Set<String> = emptySet()

    /** Call 2: picks among [candidates] only (≤ [MAX_CANDIDATES]); unknown refs are dropped by the caller too. */
    suspend fun rank(intent: AskAiIntent, candidates: AskAiCandidates, kidsProfile: Boolean): AskAiRanking

    /**
     * Call 2 for a support question: steps from the brand's help articles. An assistant without a knowledge base
     * answers with nothing, and the screen shows the general help message.
     */
    suspend fun support(question: String, area: SupportArea, facts: AskAiDeviceFacts): AskAiSupportReply = AskAiSupportReply(null, null)

    /**
     * RI stage 5: the authorized support contact for "who do I contact", renewal and upgrade questions, decided by the
     * service after a fresh ownership check (no AI question used). Without a service, or when anything cannot be
     * verified, the contact is null and the screen shows the neutral message: never a remembered or brand-wide contact.
     */
    suspend fun supportContact(topic: SubscriptionTopic): AskAiContactReply = AskAiContactReply(null)

    companion object {
        const val MAX_QUESTION_CHARS = 300
        const val MAX_CANDIDATES = 40
        const val MAX_PICKS = 6
    }
}

/** What a service-backed assistant needs from the app (built in the DI module; holds no account data itself). */
class AskAiRemoteDeps(
    val context: android.content.Context,
    val http: okhttp3.OkHttpClient,
    /** The playlist in use and its subscription status, checked with the provider when [online]. */
    val subscription: suspend (online: Boolean) -> Pair<tv.own.owntv.core.database.entity.SourceEntity?, SubscriptionStatus>,
)

/** A failed assistant call, mapped from the contract's error codes. Never carries the question or a response body. */
class AskAiEngineException(val problem: AskAiProblem, val retryable: Boolean) : Exception(problem.name)

/**
 * Which assistant this build uses. The offline simulated assistant exists only in the `tutorialTest` source set
 * (GoatTV Test APK), which installs it at process start; customer APKs contain no simulation code. With no assistant
 * installed (or the [tv.own.owntv.BuildConfig.ASK_AI] gate off) every question answers "unavailable".
 */
object AskAiEngines {
    /** Set by the tutorialTest installer at process start; never set in any other build. */
    @Volatile
    var installed: (() -> AskAiEngine)? = null

    /**
     * Set only by the tutorialTest installer: the Ask AI service client for a staging test, returned when that build
     * has been pointed at a staging service (otherwise null and [installed] answers). Never set in customer builds.
     */
    @Volatile
    var remote: ((AskAiRemoteDeps) -> AskAiEngine?)? = null

    @Volatile
    private var customer: AskAiEngine? = null

    /**
     * The customer apps' client of the production service (flag ASK_AI_CLIENT): one per process, so there is one
     * session. Null without a service address, and always in GoatTV Test.
     */
    @Synchronized
    fun customerClient(
        deps: AskAiRemoteDeps,
        enabled: Boolean = tv.own.owntv.BuildConfig.ASK_AI_CLIENT && !tv.own.owntv.BuildConfig.ISOLATED_TEST_BUILD,
        url: String = tv.own.owntv.BuildConfig.ASK_AI_SERVICE_URL,
    ): AskAiEngine? {
        if (!enabled || !url.startsWith("https://")) return null
        return customer ?: tv.own.owntv.features.askai.auth.askAiServiceEngine(deps, url).also { customer = it }
    }

    @Volatile
    private var remoteActive = false

    fun current(gate: Boolean = tv.own.owntv.BuildConfig.ASK_AI, deps: AskAiRemoteDeps? = null): AskAiEngine {
        if (!gate) return deps?.let { customerClient(it) } ?: Unavailable
        val service = deps?.let { d -> remote?.invoke(d) }
        remoteActive = service != null
        return service ?: installed?.invoke() ?: Unavailable
    }

    /** True while the simulated (test) assistant answers: the screen shows a marker. */
    val simulated: Boolean get() = tv.own.owntv.BuildConfig.ASK_AI && installed != null && !remoteActive

    private object Unavailable : AskAiEngine {
        override suspend fun interpret(question: String, kidsProfile: Boolean): AskAiIntent =
            throw AskAiEngineException(AskAiProblem.SERVICE_UNAVAILABLE, retryable = false)

        override suspend fun rank(intent: AskAiIntent, candidates: AskAiCandidates, kidsProfile: Boolean): AskAiRanking =
            throw AskAiEngineException(AskAiProblem.SERVICE_UNAVAILABLE, retryable = false)
    }
}

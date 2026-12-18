package tv.own.owntv.features.askai

import java.util.Locale

/**
 * Questions the device answers without the assistant (owner rule, 18 Dec 2026: local subscription lookups never use an
 * AI question). Plain English phrasings are recognised here; anything else still goes to the assistant, and the
 * service gives a subscription intent's question back, so the customer is never charged for one either way.
 */
object AskAiLocalRouter {
    private val connections = Regex("""\b(how many (screens|devices|connections)|max(imum)? (screens|connections)|connections? (do|does|can) i)\b""")
    private val daysLeft = Regex("""\b(how many days|days (are |do i have |have i got )?left|days remaining)\b""")
    private val renew = Regex("""\b(renew|renewal|extend|top ?up)\b.*\b(subscription|account|plan|service)\b""")
    private val expiry = Regex(
        """\b(when (does|will|is) my (subscription|account|plan|service)|(subscription|account|plan|service) (end|ends|expire|expires|expiry|expiration)|my (subscription|account|plan) (status|date)|expir(e|es|y|ation) date)\b""",
    )
    private val ownAccount = Regex("""\b(my|our|i|me)\b""")

    fun subscriptionTopic(question: String): SubscriptionTopic? {
        val q = question.lowercase(Locale.ROOT).replace(Regex("""\s+"""), " ").trim()
        if (q.length < 6 || !ownAccount.containsMatchIn(q) && !q.contains("subscription")) return null
        return when {
            connections.containsMatchIn(q) -> SubscriptionTopic.CONNECTIONS
            daysLeft.containsMatchIn(q) -> SubscriptionTopic.DAYS_LEFT
            renew.containsMatchIn(q) -> SubscriptionTopic.RENEW
            expiry.containsMatchIn(q) -> SubscriptionTopic.EXPIRY
            else -> null
        }
    }
}

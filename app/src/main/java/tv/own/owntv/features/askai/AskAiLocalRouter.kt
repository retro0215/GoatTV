package tv.own.owntv.features.askai

import java.util.Locale

/**
 * Questions the device answers without the assistant (owner rule, 18 Dec 2026: local subscription lookups never use an
 * AI question). Plain English phrasings are recognised here; anything else still goes to the assistant, and the
 * service gives a subscription intent's question back, so the customer is never charged for one either way.
 *
 * RI stage 5: "who do I contact", renewal and upgrade questions are answered here too, with the authorized support
 * contact from the service (no AI question). A question that also describes a problem ("I can't log in, who can
 * help?") is left to the assistant, which answers with help steps and, when needed, the same verified contact.
 */
object AskAiLocalRouter {
    private val connections = Regex("""\b(how many (screens|devices|connections)|max(imum)? (screens|connections)|connections? (do|does|can) i)\b""")
    private val daysLeft = Regex("""\b(how many days|days (are |do i have |have i got )?left|days remaining)\b""")
    private val renew = Regex("""\b(renew|renewal|extend|top ?up)\b.*\b(subscription|account|plan|service)\b""")
    private val expiry = Regex(
        """\b(when (does|will|is) my (subscription|account|plan|service)|(subscription|account|plan|service) (end|ends|expire|expires|expiry|expiration)|my (subscription|account|plan) (status|date)|expir(e|es|y|ation) date)\b""",
    )
    private val upgrade = Regex(
        """\b(upgrade|more (screens|devices|connections)|add(ing)? (a |an |another |more )?(screens?|devices?|connections?)|change (my )?(plan|package|subscription)|bigger (plan|package))\b""",
    )
    private val contact = Regex(
        """\b(who (do|should|can|could) i (contact|call|message|text|email|talk to|speak to|reach)|who can help( me)?|contact (support|customer (service|support)|my (provider|reseller|seller))|(support|customer service) (number|contact|phone|email|whatsapp|details)|(customer|technical) (service|support))\b""",
    )
    /** A described problem goes to the assistant (help steps first), even when it also asks who can help. */
    private val problem = Regex("""\b(trouble|problem|issue|not working|doesn'?t work|won'?t|can'?t|cannot|unable|error|buffer\w*|freez\w*|log ?in|logging in|sign ?in|password|crash\w*)\b""")
    private val ownAccount = Regex("""\b(my|our|i|me)\b""")

    fun subscriptionTopic(question: String): SubscriptionTopic? {
        val q = question.lowercase(Locale.ROOT).replace('\u2019', '\'').replace(Regex("""\s+"""), " ").trim()
        if (q.length < 6 || !ownAccount.containsMatchIn(q) && !q.contains("subscription") && !contact.containsMatchIn(q)) return null
        return when {
            upgrade.containsMatchIn(q) && !problem.containsMatchIn(q) -> SubscriptionTopic.UPGRADE
            connections.containsMatchIn(q) -> SubscriptionTopic.CONNECTIONS
            daysLeft.containsMatchIn(q) -> SubscriptionTopic.DAYS_LEFT
            renew.containsMatchIn(q) -> SubscriptionTopic.RENEW
            expiry.containsMatchIn(q) -> SubscriptionTopic.EXPIRY
            contact.containsMatchIn(q) && !problem.containsMatchIn(q) -> SubscriptionTopic.CONTACT
            else -> null
        }
    }
}

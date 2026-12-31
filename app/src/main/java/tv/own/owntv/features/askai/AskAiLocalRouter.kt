package tv.own.owntv.features.askai

import java.text.Normalizer
import java.util.Locale

/**
 * Questions the device answers without the assistant (owner rule, 18 Dec 2026: local subscription lookups never use an
 * AI question). Plain English phrasings are recognised here; anything else still goes to the assistant, and the
 * service gives a subscription intent's question back, so the customer is never charged for one either way.
 *
 * RI stage 5: "who do I contact", renewal and upgrade questions are answered here too, with the authorized support
 * contact from the service (no AI question). A question that also describes a problem ("I can't log in, who can
 * help?") is left to the assistant, which answers with help steps and, when needed, the same verified contact.
 *
 * RI stage 6: common Spanish and French phrasings too (matched without accents), so those customers' subscription
 * questions make no paid assistant request either. Anything unusual still goes to the assistant, as before.
 */
object AskAiLocalRouter {
    private val connections = Regex(
        """\b(how many (screens|devices|connections)|max(imum)? (screens|connections)|connections? (do|does|can) i""" +
            """|cuant(a|o)s (pantallas|dispositivos|conexiones|equipos)|maximo de (pantallas|dispositivos|conexiones)""" +
            """|combien (d'|de )(ecrans|appareils|connexions))\b""",
    )
    private val daysLeft = Regex(
        """\b(how many days|days (are |do i have |have i got )?left|days remaining""" +
            """|cuantos dias|dias (me )?quedan|dias restantes|combien de jours|jours restants)\b""",
    )
    private val renew = Regex(
        """\b(renew|renewal|extend|top ?up|renovar|renuevo|renovacion|renouveler|renouvelle|renouvellement|prolonger)\b.*""" +
            """\b(subscription|account|plan|service|suscripcion|cuenta|servicio|abonnement|compte|forfait)\b""",
    )
    private val expiry = Regex(
        """\b(when (does|will|is) my (subscription|account|plan|service)|(subscription|account|plan|service) (end|ends|expire|expires|expiry|expiration)|my (subscription|account|plan) (status|date)|expir(e|es|y|ation) date""" +
            """|cuando (vence|termina|caduca|expira|se vence) mi (suscripcion|cuenta|plan|servicio)|fecha de (vencimiento|caducidad|expiracion)""" +
            """|quand (expire|se termine|finit|prend fin) mon (abonnement|compte|forfait)|date d'(expiration|echeance))\b""",
    )
    private val upgrade = Regex(
        """\b(upgrade (my |the |our )?(subscription|plan|account|package|service)|more (screens|devices|connections)|add(ing)? (a |an |another |more )?(screens?|devices?|connections?)|change (my )?(plan|package|subscription)|bigger (plan|package)""" +
            """|mas (pantallas|dispositivos|conexiones)|(agregar|anadir) (una |un |otra |otro |mas )?(pantallas?|dispositivos?|conexion(es)?)|cambiar (de |mi )?(plan|paquete)|mejorar (mi )?plan""" +
            """|plus d'(ecrans|appareils|connexions)|ajouter (un |une |des |d'autres )?(ecrans?|appareils?|connexions?)|changer (de |mon )?(forfait|abonnement|offre))\b""",
    )
    private val contact = Regex(
        """\b(who (do|should|can|could) i (contact|call|message|text|email|talk to|speak to|reach)|who can help( me)?|contact (support|customer (service|support)|my (provider|reseller|seller))|(support|customer service) (number|contact|phone|email|whatsapp|details)|(customer|technical) (service|support)""" +
            """|(a|con) quien (contacto|llamo|escribo|le escribo|hablo|me comunico|debo contactar|puedo contactar)|quien (me )?puede ayudar|contactar (a |al |con )?(soporte|mi proveedor|mi vendedor|mi revendedor)|(numero|contacto|telefono|correo|whatsapp) de soporte|(servicio|atencion) al cliente""" +
            """|qui (dois-je|puis-je|je dois|je peux|faut-il) (contacter|appeler|joindre)|a qui (dois-je|puis-je|je dois|je peux) (m'adresser|ecrire|parler)|qui peut m'aider|contacter (le |mon )?(support|service client|fournisseur|revendeur|vendeur)|service client|(numero|contact|telephone|courriel|e-mail|whatsapp) du support)\b""",
    )
    /** A described problem goes to the assistant (help steps first), even when it also asks who can help. */
    private val problem = Regex(
        """\b(trouble|problem|issue|not working|doesn'?t work|won'?t|can'?t|cannot|unable|error|buffer\w*|freez\w*|log ?in|logging in|sign ?in|password|crash\w*""" +
            """|problemas?|no funciona|no puedo|no me deja|falla\w*|congel\w*|se traba|iniciar sesion|contrasena""" +
            """|probleme|ne (fonctionne|marche)|je ne peux|impossible|erreur|bloqu\w*|gel\w*|mot de passe|(me|se) connecter|n'arrive pas|identifiant)\b""",
    )
    /** Review finding 6: "I want to watch Upgrade", "who can help me find a movie" are entertainment questions. */
    private val entertainment = Regex(
        """\b(watch|watching|movies?|films?|shows?|series|episodes?|channels?|actor|actress|peliculas?|ver|serie|regarder|chaines?|emissions?)\b""",
    )
    private val ownAccount = Regex("""\b(my|our|i|me|mi|mis|yo|puedo|tengo|quiero|mon|ma|mes|je|j|moi)\b""")
    private val marks = Regex("""\p{Mn}+""")

    fun subscriptionTopic(question: String): SubscriptionTopic? {
        val q = marks.replace(Normalizer.normalize(question.lowercase(Locale.ROOT), Normalizer.Form.NFD), "")
            .replace('\u2019', '\'').replace(Regex("""\s+"""), " ").trim()
        if (q.length < 6 || !ownAccount.containsMatchIn(q) && !q.contains("subscription") && !contact.containsMatchIn(q)) return null
        // only the topics that start a contact look-up (and a panel check) are kept away from titles
        val title = entertainment.containsMatchIn(q) && !q.contains("subscription") && !q.contains("suscripcion") && !q.contains("abonnement")
        return when {
            upgrade.containsMatchIn(q) && !problem.containsMatchIn(q) && !title -> SubscriptionTopic.UPGRADE
            connections.containsMatchIn(q) -> SubscriptionTopic.CONNECTIONS
            daysLeft.containsMatchIn(q) -> SubscriptionTopic.DAYS_LEFT
            renew.containsMatchIn(q) -> SubscriptionTopic.RENEW
            expiry.containsMatchIn(q) -> SubscriptionTopic.EXPIRY
            contact.containsMatchIn(q) && !problem.containsMatchIn(q) && !title -> SubscriptionTopic.CONTACT
            else -> null
        }
    }
}

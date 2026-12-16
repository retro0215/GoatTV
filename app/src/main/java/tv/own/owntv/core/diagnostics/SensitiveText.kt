package tv.own.owntv.core.diagnostics

import java.io.PrintWriter
import java.io.StringWriter

/**
 * Removes stream credentials from text before it reaches logcat, a diagnostic file or an exported report:
 * Xtream path credentials (`/live/<user>/<pass>/`, `/timeshift/<user>/<pass>/`, the short `/<user>/<pass>/<id>`
 * form), `user:pass@` userinfo, credential and token query parameters, Authorization/Cookie header values,
 * bearer tokens and MAC addresses (Stalker's device identity). Since 4.6.6 also opaque session tokens wherever
 * they sit in a URL: after a provider redirect the stream address is often a CDN URL whose credential is a long
 * path segment (`https://cdn/ab12/cd34/<650-char token>/<timestamp-hash>`) or a signed query (CloudFront
 * Policy/Signature/Key-Pair-Id, Akamai hdnts/hdnea, `token=`, `st=`/`e=`, `exp=`/`hmac=`, AWS X-Amz-*, Wowza and
 * Flussonic tokens), which none of the credential rules matched. Long or high-entropy path segments and query
 * values are now masked under any key name, and a long opaque run outside a URL is masked too. Everything else
 * (hosts, short stream ids like `108050.ts`, file extensions, HTTP codes, timings) is kept, so playback
 * diagnostics stay useful.
 *
 * Over-masking is acceptable here; leaking is not. Applied on every player diagnostic path, including the
 * mpv log observer (the native bridge no longer prints mpv's messages itself, see third_party/mpv-bridge).
 */
object SensitiveText {
    const val MASK = "•••"

    /**
     * What [redact] returns when the redaction rules could not be compiled on this device: the text is withheld
     * rather than passed through, and nothing throws, so logging can never break networking or playback.
     */
    const val WITHHELD = "[diagnostic text withheld: redaction unavailable]"

    // Android's regex engine is ICU, not the JVM's. ICU reads a character class that starts with `[:` as a
    // POSIX property (`[:alpha:]`) whenever a `:]` follows anywhere later in the pattern, and rejects the
    // pattern if the text in between is not a property name. Never start a class with `:`: write `[\-:]`, not
    // `[:\-]`. SensitiveTextIcuSyntaxTest guards this on the JVM; SensitiveTextAndroidTest compiles on ICU.
    private const val STOP = """[^/\s?#&"'<>]"""

    /** Outside a URL, a run of opaque characters this long (with both letters and digits) is masked. */
    internal const val OPAQUE_RUN_MIN = 32

    /** Each rule's source, in the order [redact] applies them. Named so a compile failure can be reported. */
    internal val PATTERNS: List<Pair<String, String>> = listOf(
        // `Authorization: ...`, `Cookie: ...` and similar header values, as mpv or OkHttp print them.
        "HEADERS" to
            """(?i)\b(authorization|proxy-authorization|cookie|set-cookie|x-auth-token|x-api-key|apikey|x-owntv-client)(\s*[=:]\s*)[^\r\n]+""",
        "BEARER" to """(?i)\b(bearer|basic)\s+[A-Za-z0-9._~+/=\-]{6,}""",
        // SEC-004: a JSON Web Token anywhere (Supabase access and anon keys, Firebase installation tokens).
        "JWT" to """\beyJ[A-Za-z0-9_\-]{4,}\.[A-Za-z0-9_\-]{4,}\.[A-Za-z0-9_\-]{4,}""",
        // `scheme://user[:pass]@host`.
        "USERINFO" to """(?i)([a-z][a-z0-9+.\-]*://)[^/\s@]+@""",
        // `://host/live/<user>/<pass>/...` and the archive (`timeshift`), VOD and series forms.
        "XTREAM_TYPED" to """(?i)(://[^/\s]+/(?:live|movie|movies|series|vod|timeshift)/)$STOP+/$STOP+/""",
        // The short Xtream live form `://host/<user>/<pass>/<stream id>[.ext]`.
        "XTREAM_SHORT" to """(?i)(://[^/\s]+/)$STOP+/$STOP+/(\d+(?:\.[a-z0-9]{2,5})?)(?=$|[\s?#&"'<>)\],;])""",
        // Credential, token and device-identity parameters, in a query string or a `key=value` log field.
        "PARAMS" to
            """(?i)(?<![A-Za-z0-9_])(username|user|login|password|passwd|pass|pwd|token|access_token|auth_token|""" +
            """play_token|refresh_token|id_token|auth|key|api_key|apikey|signature|sig|hash|session|sessionid|""" +
            """jwt|mac|sn|serial|device_id|data|""" +
            // SEC-004: phone pairing and Supabase identifiers.
            """pairing_code|pairingcode|qr_token|qrtoken|user_id|userid|session_id|tv_session_id|p_tv_session_id|""" +
            """installation_id|client_id|clientid)=([^&\s"'#<>]+)""",
        // Signed-URL and CDN token parameters (4.6.6): CloudFront, Akamai, AWS, GCS, Azure SAS, Wowza, Flussonic,
        // nginx secure_link. Short values too: an expiry next to a signature is part of the credential.
        "SIGNED_PARAMS" to
            """(?i)(?<![A-Za-z0-9_\-])(policy|signature|key-pair-id|hdnts|hdnea|hdntl|__token__|st|e|exp|expires|""" +
            """hmac|sign|signed|secure|securetoken|auth_key|authkey|tokenhash|token_hash|md5|wmsauthsign|""" +
            """wowzatoken[a-z]*|nimblesessionid|flussonic[a-z_]*|x-amz-[a-z\-]+|x-goog-[a-z\-]+|skoid|sktid|""" +
            """tk|pltoken|playtoken|stoken|vtoken|utoken|dtoken)=([^&\s"'#<>]+)""",
        // Any URL: its long or high-entropy path segments and query values are masked by [UrlTokens].
        "URL" to """(?i)\b[a-z][a-z0-9+.\-]*://[^\s"'<>\\]+""",
        // A long opaque run (letters and digits, base64/url-safe/percent-encoded) anywhere else in the text.
        "OPAQUE_RUN" to
            """(?<![A-Za-z0-9_\-+%~=])(?=[A-Za-z0-9_\-+%~=]*[0-9])(?=[A-Za-z0-9_\-+%~=]*[A-Za-z])""" +
            """[A-Za-z0-9_\-+%~=]{$OPAQUE_RUN_MIN,}""",
        // Stalker's device identity.
        "MAC_ADDRESS" to """(?i)(?<![0-9a-f:])(?:[0-9a-f]{2}[\-:]){5}[0-9a-f]{2}(?![0-9a-f:])""",
    )

    private val redactor = Redactor(PATTERNS)

    /** The rule that failed to compile on this device, or null when redaction works. Logged once at startup. */
    val unavailableRule: String? get() = redactor.unavailableRule

    /** True when the rules compiled and [redact] masks credentials (false: it returns [WITHHELD]). */
    val available: Boolean get() = redactor.available

    /** [text] with every credential-shaped part replaced by [MASK]; [WITHHELD] if that can't be guaranteed. */
    fun redact(text: String): String = redactor.redact(text)

    /** Null-safe [redact]. */
    fun redactOrNull(text: String?): String? = text?.let(::redact)

    /** A throwable's stack trace, every message in its cause chain redacted (frames carry no credentials). */
    fun stackTrace(t: Throwable): String = redactor.stackTrace(t)

    /** `ClassName: message` for each throwable in the cause chain (at most [depth]), redacted. */
    fun describe(t: Throwable, depth: Int = 4): String = redactor.describe(t, depth)
}

/**
 * [SensitiveText]'s implementation, separate so tests can build one from a broken rule list.
 *
 * Rules are compiled in the constructor and a failure is caught there: it must never make [SensitiveText]
 * unloadable (ExceptionInInitializerError, then NoClassDefFoundError on every call, which stopped every
 * HttpClient request in 83c72047 on Android). If any rule fails, nothing is partially redacted: every call
 * returns [SensitiveText.WITHHELD] (traces keep exception class names only) and nothing throws.
 */
internal class Redactor(patterns: List<Pair<String, String>>) {
    var unavailableRule: String? = null
        private set

    private val rules: Map<String, Regex>? = run {
        val compiled = LinkedHashMap<String, Regex>()
        for ((name, pattern) in patterns) {
            val r = try { Regex(pattern) } catch (t: Throwable) { null }
            if (r == null) { unavailableRule = name; return@run null }
            compiled[name] = r
        }
        compiled
    }

    val available: Boolean get() = rules != null

    fun redact(text: String): String {
        if (text.isEmpty()) return text
        val r = rules ?: return SensitiveText.WITHHELD
        val mask = SensitiveText.MASK
        return try {
            var s = text
            s = r.getValue("HEADERS").replace(s) { "${it.groupValues[1]}${it.groupValues[2]}$mask" }
            s = r.getValue("BEARER").replace(s) { "${it.groupValues[1]} $mask" }
            s = r.getValue("JWT").replace(s, mask)
            s = r.getValue("USERINFO").replace(s) { "${it.groupValues[1]}$mask@" }
            s = r.getValue("XTREAM_TYPED").replace(s) { "${it.groupValues[1]}$mask/$mask/" }
            s = r.getValue("XTREAM_SHORT").replace(s) { "${it.groupValues[1]}$mask/$mask/${it.groupValues[2]}" }
            s = r.getValue("PARAMS").replace(s) { "${it.groupValues[1]}=$mask" }
            s = r.getValue("SIGNED_PARAMS").replace(s) { "${it.groupValues[1]}=$mask" }
            s = r.getValue("URL").replace(s) { UrlTokens.mask(it.value) }
            s = r.getValue("OPAQUE_RUN").replace(s, mask)
            r.getValue("MAC_ADDRESS").replace(s, mask)
        } catch (t: Throwable) {
            SensitiveText.WITHHELD // e.g. StackOverflowError on pathological input: withhold, never the raw text
        }
    }

    fun stackTrace(t: Throwable): String {
        if (rules == null) return classChain(t)
        return try {
            val w = StringWriter()
            PrintWriter(w).use { t.printStackTrace(it) }
            redact(w.toString())
        } catch (e: Throwable) {
            classChain(t)
        }
    }

    fun describe(t: Throwable, depth: Int): String {
        if (rules == null) return classChain(t, depth)
        val parts = ArrayList<String>()
        var cur: Throwable? = t
        while (cur != null && parts.size < depth) {
            parts += "${cur.javaClass.simpleName}: ${cur.message.orEmpty()}"
            cur = cur.cause.takeIf { it !== cur }
        }
        return redact(parts.joinToString(" <- "))
    }

    /** Exception class names only (messages can carry URLs): still says what failed when redaction can't run. */
    private fun classChain(t: Throwable, depth: Int = 8): String {
        val names = ArrayList<String>()
        var cur: Throwable? = t
        while (cur != null && names.size < depth) {
            names += cur.javaClass.name
            cur = cur.cause.takeIf { it !== cur }
        }
        return names.joinToString(" <- ") + " " + SensitiveText.WITHHELD
    }
}

/**
 * Masks the opaque parts of one URL (4.6.6): every path segment, query value and fragment part that is long
 * (24+ characters: a session token, a signature, a timestamp-hash id) or short but high-entropy (16+ hex
 * characters with letters and digits, or 16+ characters mixing upper case, lower case and digits). Scheme, host,
 * port, short segments (`hls`, `ab12`), short stream ids (`108050.ts`) and file extensions are kept. Plain code
 * with no regex, so it adds nothing to the ICU syntax rules.
 */
internal object UrlTokens {
    const val LONG = 24
    const val MIXED = 16
    private const val TRAILING = ".,;:!)]}"
    private val EXTENSION = Regex("""^(.+?)(\.[A-Za-z0-9]{1,5})$""")

    fun mask(url: String): String {
        var end = url.length
        while (end > 0 && url[end - 1] in TRAILING) end--
        val core = url.substring(0, end)
        val trailing = url.substring(end)
        val schemeEnd = core.indexOf("://")
        if (schemeEnd < 0) return url
        val authorityStart = schemeEnd + 3
        val pathStart = core.indexOfAny(charArrayOf('/', '?', '#'), authorityStart).let { if (it < 0) core.length else it }
        val out = StringBuilder(core.length).append(core, 0, pathStart)
        val hashAt = core.indexOf('#', pathStart).let { if (it < 0) core.length else it }
        val queryAt = core.indexOf('?', pathStart).let { if (it < 0 || it > hashAt) hashAt else it }
        core.substring(pathStart, queryAt).split('/').forEachIndexed { i, seg ->
            if (i > 0) out.append('/')
            out.append(segment(seg))
        }
        if (queryAt < hashAt) out.append('?').append(query(core.substring(queryAt + 1, hashAt)))
        if (hashAt < core.length) out.append('#').append(query(core.substring(hashAt + 1)))
        return out.append(trailing).toString()
    }

    private fun segment(seg: String): String {
        if (seg.isEmpty() || seg.contains(SensitiveText.MASK)) return seg
        val ext = EXTENSION.find(seg)
        if (ext != null && (opaque(ext.groupValues[1]) || opaque(seg))) return SensitiveText.MASK + ext.groupValues[2]
        return if (opaque(seg)) SensitiveText.MASK else seg
    }

    private fun query(q: String): String = q.split('&').joinToString("&") { part ->
        val eq = part.indexOf('=')
        when {
            part.contains(SensitiveText.MASK) -> part
            eq < 0 -> if (opaque(part)) SensitiveText.MASK else part
            opaque(part.substring(eq + 1)) -> part.substring(0, eq + 1) + SensitiveText.MASK
            opaque(part.substring(0, eq)) -> SensitiveText.MASK + "=" + SensitiveText.MASK
            else -> part
        }
    }

    /** True for a token-shaped value: long, or shorter but with the character mix of random material. */
    fun opaque(s: String): Boolean {
        if (s.length >= LONG) return true
        if (s.length < MIXED) return false
        var upper = false; var lower = false; var digit = false; var hex = true
        for (c in s) {
            when (c) {
                in 'A'..'Z' -> upper = true
                in 'a'..'z' -> lower = true
                in '0'..'9' -> digit = true
            }
            if (c !in '0'..'9' && c !in 'a'..'f' && c !in 'A'..'F') hex = false
        }
        return (upper && lower && digit) || (hex && digit && (upper || lower))
    }
}

/**
 * android.util.Log with the message and any throwable redacted first. Drop-in for `Log.x(tag, msg[, t])` (same
 * Int result), and the only way app code logs text built at run time: ReleaseLogPrivacyTest fails on a raw
 * `Log.x` call whose message is not a plain literal or that passes a throwable (4.6.6).
 */
object SafeLog {
    fun v(tag: String, message: String, t: Throwable? = null): Int = android.util.Log.v(tag, withTrace(message, t))
    fun d(tag: String, message: String, t: Throwable? = null): Int = android.util.Log.d(tag, withTrace(message, t))
    fun i(tag: String, message: String, t: Throwable? = null): Int = android.util.Log.i(tag, withTrace(message, t))
    fun w(tag: String, message: String, t: Throwable? = null): Int = android.util.Log.w(tag, withTrace(message, t))
    fun w(tag: String, t: Throwable): Int = android.util.Log.w(tag, SensitiveText.stackTrace(t))
    fun e(tag: String, message: String, t: Throwable? = null): Int = android.util.Log.e(tag, withTrace(message, t))

    internal fun withTrace(message: String, t: Throwable?): String =
        if (t == null) SensitiveText.redact(message) else SensitiveText.redact(message) + "\n" + SensitiveText.stackTrace(t)
}

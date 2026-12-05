package tv.own.owntv.core.backup

import org.json.JSONArray
import org.json.JSONObject
import tv.own.owntv.core.database.entity.SourceEntity
import tv.own.owntv.core.diagnostics.SensitiveText

/**
 * SEC-001: what a backup WITHOUT a passphrase may not contain beyond the secret fields it already left out.
 *
 * IPTV links carry the provider login inside them — `get.php?username=…&password=…`, `xmltv.php?…`,
 * `/live/<user>/<pass>/…`, `user:pass@host`, `?token=…`. A value counts as carrying credentials whenever
 * [SensitiveText] (the redactor every diagnostic export already uses) would mask any part of it; when that
 * redactor is unavailable on the device, every link counts (fail closed). Such values are left out of a
 * passwordless backup entirely — never written half-masked — and restore keeps the device's own copy.
 *
 * With a passphrase the whole container is encrypted (see [BackupContainer]), so nothing here applies.
 */
internal object BackupSecrets {

    /** True when [value] carries a login, or when that cannot be ruled out. */
    fun carriesCredentials(value: String?): Boolean {
        if (value.isNullOrBlank()) return false
        if (!SensitiveText.available) return true
        return SensitiveText.redact(value) != value
    }

    /**
     * A login-free fingerprint of [url] (the link with every credential masked), used only to find the same
     * playlist on the device at restore. Null when it cannot be made safely.
     */
    fun urlHint(url: String?): String? {
        if (url.isNullOrBlank() || !SensitiveText.available) return null
        return SensitiveText.redact(url).trim().takeIf { it.isNotEmpty() && it != SensitiveText.WITHHELD }
    }

    /**
     * The standalone guide feeds (EpgSourceStore JSON) for a passwordless backup: feeds whose link carries a
     * login are left out, and the last sync error — which can quote the link — is masked.
     */
    fun sanitizeEpgSources(raw: String): String {
        val list = runCatching { JSONArray(raw) }.getOrNull() ?: return "[]"
        val out = JSONArray()
        for (i in 0 until list.length()) {
            val feed = list.optJSONObject(i) ?: continue
            if (carriesCredentials(feed.optString("url", ""))) continue
            if (feed.has(EPG_ERROR_KEY)) {
                val err = feed.optString(EPG_ERROR_KEY, "")
                if (SensitiveText.available) feed.put(EPG_ERROR_KEY, SensitiveText.redact(err)) else feed.remove(EPG_ERROR_KEY)
            }
            out.put(feed)
        }
        return out.toString()
    }

    /** The settings block for a passwordless backup: any link-shaped value that carries a login is left out. */
    fun sanitizeSettings(settings: JSONObject): JSONObject {
        val drop = settings.keys().asSequence().filter { key ->
            val value = settings.opt(key) as? String ?: return@filter false
            LINK_MARKER in value && carriesCredentials(value)
        }.toList()
        drop.forEach(settings::remove)
        return settings
    }

    private const val EPG_ERROR_KEY = "err"
    private const val LINK_MARKER = "://"
}

/**
 * The device playlist a passwordless backup's playlist — whose link was left out ([BackupSecrets]) — merges
 * onto, or null when it cannot be told apart safely. Same type and username first, then the login-free
 * [urlHint] when exactly one device playlist has it, then the name when exactly one has it. Ambiguity never
 * guesses: two accounts on the same provider look alike once their logins are masked.
 */
internal fun matchOmittedSourceForRestore(candidates: List<SourceEntity>, incoming: SourceEntity, urlHint: String?): SourceEntity? {
    val sameAccount = candidates.filter { it.type == incoming.type && it.username.orEmpty() == incoming.username.orEmpty() }
    if (urlHint != null) {
        val byHint = sameAccount.filter { BackupSecrets.urlHint(it.url) == urlHint }
        if (byHint.size == 1) return byHint.single()
        if (byHint.size > 1) return byHint.filter { it.name.trim().equals(incoming.name.trim(), ignoreCase = true) }.singleOrNull()
    }
    return sameAccount.filter { it.name.trim().equals(incoming.name.trim(), ignoreCase = true) }.singleOrNull()
}

/** The keys a passwordless backup adds to a playlist whose link was left out. */
internal object OmittedLinkKeys {
    const val URL_OMITTED = "urlOmitted"
    const val URL_HINT = "urlHint"
    const val EPG_URL_OMITTED = "epgUrlOmitted"
}

/** Writes a playlist's links into [o]: as-is when [sealed] (encrypted backup), else without any login. */
internal fun putSourceLinks(o: JSONObject, s: SourceEntity, sealed: Boolean) {
    val omitUrl = !sealed && BackupSecrets.carriesCredentials(s.url)
    o.put("url", if (omitUrl) "" else s.url)
    if (omitUrl) {
        o.put(OmittedLinkKeys.URL_OMITTED, true)
        BackupSecrets.urlHint(s.url)?.let { o.put(OmittedLinkKeys.URL_HINT, it) }
    }
    val omitEpg = !sealed && BackupSecrets.carriesCredentials(s.epgUrl)
    o.put("epgUrl", if (omitEpg || s.epgUrl == null) JSONObject.NULL else s.epgUrl)
    if (omitEpg) o.put(OmittedLinkKeys.EPG_URL_OMITTED, true)
}

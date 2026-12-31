package tv.own.owntv.core.network

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.launchIn
import kotlinx.coroutines.flow.onEach
import okhttp3.Dns
import okhttp3.OkHttpClient
import okhttp3.Request
import org.json.JSONObject
import java.net.DatagramPacket
import java.net.DatagramSocket
import java.net.Inet4Address
import java.net.Inet6Address
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.SocketTimeoutException
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.concurrent.TimeUnit
import tv.own.owntv.core.diagnostics.SafeLog

/**
 * Immutable snapshot of the global custom DNS config — a sibling to the global proxy.
 * Two modes: a plain DNS-over-UDP IP (host + port), or a DNS-over-HTTPS (DoH) URL.
 *
 * DNS resolution happens BEFORE a request is sent, so this is a per-OkHttpClient setting,
 * not a per-request one. The DNS is resolved by the singleton client, which reads the
 * live snapshot from [DnsConfigHolder.current] on every lookup.
 */
data class DnsConfig(
    val enabled: Boolean = false,
    val host: String = "",
    val port: Int = DNS_DEFAULT_PORT,
    val dohUrl: String = "",
) {
    /** Host:port mode enabled with a sane host/port. */
    val plainUsable: Boolean get() = enabled && host.isNotBlank() && port in 1..65535

    /** DoH mode enabled with a URL. */
    val dohUsable: Boolean get() = enabled && dohUrl.isNotBlank()

    companion object {
        const val DNS_DEFAULT_PORT = 53
    }
}

/**
 * Well-known DNS-over-HTTPS endpoints — offered as one-tap presets in the settings UI.
 */
object DohPresets {
    val GOOGLE = "https://dns.google/dns-query"
    val CLOUDFLARE = "https://cloudflare-dns.com/dns-query"
    val QUAD9 = "https://dns.quad9.net/dns-query"

    val all = listOf(
        "Google" to GOOGLE,
        "Cloudflare" to CLOUDFLARE,
        "Quad9" to QUAD9,
    )
}

/**
 * Live holder for the custom DNS config — same pattern as [ProxyConfigHolder].
 * Provides an OkHttp [Dns] that reads the live snapshot so DNS can be toggled at
 * runtime without rebuilding the singleton [OkHttpClient].
 *
 * DNS-over-HTTPS bootstraps itself: the DoH requests go through a separate bootstrap
 * OkHttpClient that uses system DNS so there is no infinite loop.
 */
class DnsConfigHolder(
    configFlow: Flow<DnsConfig>,
    initialConfig: DnsConfig = DnsConfig(),
    private val fallbackToSystem: Boolean = true,
) {

    @Volatile
    private var current: DnsConfig = initialConfig

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    /** Bootstrap client for DoH requests — always uses system DNS, never our custom DNS. */
    private val bootstrapClient by lazy {
        OkHttpClient.Builder()
            .dns(Dns.SYSTEM)
            .connectTimeout(10, TimeUnit.SECONDS)
            .readTimeout(10, TimeUnit.SECONDS)
            .build()
    }

    init {
        configFlow.onEach { current = it }.launchIn(scope)
    }

    fun snapshot(): DnsConfig = current

    /** NET-004: answers from the custom resolver, briefly, so every new connection does not cost another
     *  round of DNS questions. Only custom answers are kept — never a system-DNS fallback. */
    private val answers = DnsAnswerCache()

    /**
     * The [Dns] implementation fed to OkHttpClient.Builder. On every lookup it reads
     * the live [current] snapshot and routes to the appropriate backend, falling back
     * to system DNS when custom DNS is disabled or errors occur.
     */
    val dns: Dns = object : Dns {
        override fun lookup(hostname: String): List<InetAddress> {
            val cfg = current
            return when {
                cfg.dohUsable -> answers.get("doh|${cfg.dohUrl}|$hostname") ?: resolveViaDoH(hostname, cfg.dohUrl)
                cfg.plainUsable -> answers.get("udp|${cfg.host}:${cfg.port}|$hostname") ?: resolveViaUdp(hostname, cfg.host, cfg.port)
                else -> Dns.SYSTEM.lookup(hostname)
            }
        }
    }

    // --- DNS-over-HTTPS (RFC 8484) via manual HTTP requests ---

    private fun resolveViaDoH(hostname: String, dohUrl: String): List<InetAddress> {
        return try {
            // NET-004: A and AAAA are separate questions with separate outcomes. They shared one try block,
            // so a server that refuses AAAA (or times out on it) threw away the A answers it had already
            // given and the lookup went to the system DNS — silently defeating custom DNS. Only when both
            // questions fail is the lookup a failure.
            val a = runCatching { dohLookup(hostname, dohUrl, "A") }
            val aaaa = runCatching { dohLookup(hostname, dohUrl, "AAAA") }
            if (a.isFailure && aaaa.isFailure) throw a.exceptionOrNull()!!
            val answer = DnsAnswer.merge(a.getOrNull(), aaaa.getOrNull())
            val results = answer.addresses
            if (results.isNotEmpty()) {
                SafeLog.d(TAG, "DoH lookup $hostname → ${results.map { it.hostAddress }} (server=$dohUrl)")
                answers.put("doh|$dohUrl|$hostname", results, answer.minTtlSecs)
                results
            } else {
                if (!fallbackToSystem) return emptyList()
                SafeLog.w(TAG, "DoH lookup returned no addresses for $hostname, falling back to system DNS")
                Dns.SYSTEM.lookup(hostname)
            }
        } catch (e: Exception) {
            if (!fallbackToSystem) throw e
            SafeLog.w(TAG, "DoH lookup failed for $hostname, falling back to system DNS", e)
            Dns.SYSTEM.lookup(hostname)
        }
    }

    /**
     * The standard binary query first (RFC 8484 `?dns=`); a server that does not answer it with a DNS
     * message gets the JSON form. The JSON form alone worked on Cloudflare only: Google and Quad9 answer
     * it with HTTP 400 on `/dns-query` (upstream OwnTV_Core e6282f29).
     */
    private fun dohLookup(hostname: String, dohUrl: String, type: String): DnsAnswer {
        val qtype = if (type == "AAAA") DNS_TYPE_AAAA else DNS_TYPE_A
        val wire = Request.Builder().url(dohWireUrl(dohUrl, hostname, qtype))
            .header("Accept", DNS_MESSAGE)
            .build()
        bootstrapClient.newCall(wire).execute().use { resp ->
            if (resp.isSuccessful && resp.body.contentType()?.toString()?.startsWith(DNS_MESSAGE) == true) {
                return parseDnsAnswer(resp.body.bytes(), expectedId = 0)
            }
        }
        val request = Request.Builder().url("${dohUrl.trimEnd('/')}?name=$hostname&type=$type")
            .header("Accept", "application/dns-json")
            .build()
        return bootstrapClient.newCall(request).execute().use { resp ->
            if (!resp.isSuccessful) throw java.io.IOException("DoH HTTP ${resp.code}")
            parseDohJsonAnswer(resp.body.string())
        }
    }

    // --- Plain DNS-over-UDP resolver ---

    private fun resolveViaUdp(hostname: String, server: String, port: Int): List<InetAddress> {
        try {
            // Both families, like the DoH path: asking only for A left an AAAA-only host unresolvable
            // whenever custom plain DNS was in use. A failure of the AAAA half never costs the A answers.
            val answer = DnsAnswer.merge(
                askUdp(hostname, DNS_TYPE_A, server, port),
                runCatching { askUdp(hostname, DNS_TYPE_AAAA, server, port) }.getOrNull(),
            )
            val result = answer.addresses
            SafeLog.d(TAG, "UDP DNS lookup $hostname → ${result.map { it.hostAddress }} (server=$server:$port)")
            answers.put("udp|$server:$port|$hostname", result, answer.minTtlSecs)
            return if (result.isNotEmpty() || !fallbackToSystem) result else Dns.SYSTEM.lookup(hostname)
        } catch (e: SocketTimeoutException) {
            if (!fallbackToSystem) throw e
            SafeLog.w(TAG, "UDP DNS timeout for $hostname via $server:$port, falling back to system DNS")
            return Dns.SYSTEM.lookup(hostname)
        } catch (e: Exception) {
            if (!fallbackToSystem) throw e
            SafeLog.w(TAG, "UDP DNS lookup failed for $hostname via $server:$port, falling back to system DNS", e)
            return Dns.SYSTEM.lookup(hostname)
        }
    }

    /** One question of [qtype], with its own random ID checked against the answer. */
    @Throws(Exception::class)
    private fun askUdp(hostname: String, qtype: Int, server: String, port: Int): DnsAnswer {
        val id = randomQueryId()
        val response = sendUdpQuery(buildDnsQuery(hostname, qtype, id), server, port)
        return parseDnsAnswer(response, id)
    }

    @Throws(Exception::class)
    private fun sendUdpQuery(query: ByteArray, server: String, port: Int): ByteArray {
        val sock = DatagramSocket()
        sock.soTimeout = REQUEST_TIMEOUT_MS
        try {
            val addr = InetSocketAddress(server, port)
            val req = DatagramPacket(query, query.size, addr)
            sock.send(req)
            val buf = ByteArray(RESPONSE_BUFFER_SIZE)
            val resp = DatagramPacket(buf, buf.size)
            sock.receive(resp)
            return resp.data.copyOf(resp.length)
        } finally {
            sock.close()
        }
    }

    companion object {
        private const val TAG = "DnsConfig"
        private const val REQUEST_TIMEOUT_MS = 5_000
        private const val RESPONSE_BUFFER_SIZE = 1024

        // DNS header offsets (12 bytes)
        private const val DNS_HEADER_LEN = 12
        private const val DNS_FLAG_QR_MASK = 0x8000
        private const val DNS_FLAG_OPCODE_MASK = 0x7800
        private const val DNS_FLAG_RCODE_MASK = 0x000F
        private const val DNS_TYPE_A = 1
        private const val DNS_TYPE_AAAA = 28
        private const val DNS_CLASS_IN = 1
        private const val DNS_MESSAGE = "application/dns-message"
        private val IPV4_LITERAL = Regex("""\d{1,3}(\.\d{1,3}){3}""")

        /**
         * RFC 8484 GET: the query with ID 0, as the RFC asks, in base64url without padding. okio's
         * encoder rather than java.util.Base64, which needs API 26 (minSdk is 24).
         */
        fun dohWireUrl(dohUrl: String, hostname: String, qtype: Int): String {
            val query = okio.ByteString.of(*buildDnsQuery(hostname, qtype, id = 0)).base64Url().trimEnd('=')
            val base = dohUrl.trimEnd('/')
            return "$base${if ('?' in base) '&' else '?'}dns=$query"
        }

        /**
         * The JSON form's addresses. Only A (1) and AAAA (28) answers that are IP literals count: a
         * CNAME's `data` is a host name, and handing that to [InetAddress.getByName] resolved it through
         * the *system* DNS — the very thing custom DNS is there to avoid.
         */
        fun parseDohJson(json: String): List<InetAddress> = parseDohJsonAnswer(json).addresses

        /** [parseDohJson] with the smallest TTL of the address records kept (Phase 9B: the cache honours it). */
        fun parseDohJsonAnswer(json: String): DnsAnswer {
            val answers = JSONObject(json).optJSONArray("Answer") ?: return DnsAnswer(emptyList(), null)
            val results = mutableListOf<InetAddress>()
            var minTtl: Long? = null
            for (i in 0 until answers.length()) {
                val a = answers.optJSONObject(i) ?: continue
                val data = a.optString("data", "")
                val literal = when (a.optInt("type")) {
                    DNS_TYPE_A -> IPV4_LITERAL.matches(data)
                    DNS_TYPE_AAAA -> ':' in data &&
                        data.all { it == ':' || it == '.' || it.isDigit() || it.lowercaseChar() in 'a'..'f' }
                    else -> false
                }
                if (literal) runCatching { InetAddress.getByName(data) }.getOrNull()?.let {
                    results.add(it)
                    val ttl = a.optLong("TTL", -1L)
                    if (ttl >= 0) minTtl = minOf(minTtl ?: ttl, ttl)
                }
            }
            return DnsAnswer(results, minTtl)
        }

        /**
         * One DNS question for [hostname].
         *
         * [qtype] is [DNS_TYPE_A] or [DNS_TYPE_AAAA] — the UDP resolver asks for both, because DoH always
         * did and a host that publishes only AAAA was unreachable through the plain-DNS path alone.
         *
         * [id] is random per query and checked on the way back. It used to be the constant 1, which makes
         * an off-path forged answer trivial to accept: anything arriving on the socket in time matched.
         */
        fun buildDnsQuery(hostname: String, qtype: Int = DNS_TYPE_A, id: Int = randomQueryId()): ByteArray {
            val labels = hostname.split('.')
            // Header (12) + labels + null terminator + QTYPE (2) + QCLASS (2)
            var size = DNS_HEADER_LEN + 1 + 4 // minimum
            for (label in labels) size += label.length + 1
            val buf = ByteBuffer.allocate(size).order(ByteOrder.BIG_ENDIAN)
            // Header
            buf.putShort(id.toShort()) // ID — random, verified in parseDnsResponse
            buf.putShort(0x0100) // Flags: standard query, recursion desired
            buf.putShort(0x0001) // QDCOUNT = 1
            buf.putShort(0x0000) // ANCOUNT = 0
            buf.putShort(0x0000) // NSCOUNT = 0
            buf.putShort(0x0000) // ARCOUNT = 0
            // Question — QNAME
            for (label in labels) {
                buf.put(label.length.toByte())
                buf.put(label.encodeToByteArray())
            }
            buf.put(0x00.toByte()) // null terminator
            buf.putShort(qtype.toShort())
            buf.putShort(DNS_CLASS_IN.toShort())
            return buf.array()
        }

        /** A query ID in 1..65535 from a cryptographically strong source. */
        fun randomQueryId(): Int = java.security.SecureRandom().nextInt(0xFFFF) + 1

        fun parseDnsResponse(data: ByteArray, expectedId: Int? = null): List<InetAddress> =
            parseDnsAnswer(data, expectedId).addresses

        /** [parseDnsResponse] with the smallest TTL of the address records kept (Phase 9B: the cache honours it). */
        fun parseDnsAnswer(data: ByteArray, expectedId: Int? = null): DnsAnswer {
            val none = DnsAnswer(emptyList(), null)
            if (data.size < DNS_HEADER_LEN) return none
            val buf = ByteBuffer.wrap(data).order(ByteOrder.BIG_ENDIAN)
            val id = buf.getShort()
            val flags = buf.getShort()
            if (expectedId != null && id != expectedId.toShort()) return none
            // Check QR (response), no error, standard query
            val qr = (flags.toInt() and DNS_FLAG_QR_MASK) != 0
            val rcode = flags.toInt() and DNS_FLAG_RCODE_MASK
            val opcode = (flags.toInt() and DNS_FLAG_OPCODE_MASK) ushr 11
            if (!qr || rcode != 0 || opcode != 0) return none
            val qdCount = buf.getShort().toInt() and 0xFFFF
            val anCount = buf.getShort().toInt() and 0xFFFF

            // Skip question section. It starts after the whole 12-byte header: NSCOUNT and ARCOUNT are not
            // read above, and starting at the read position (byte 8) misread every answer as nothing — so
            // custom plain DNS silently fell back to the system resolver on every lookup.
            var pos = DNS_HEADER_LEN
            for (q in 0 until qdCount) {
                pos = skipDnsName(data, pos)
                if (pos < 0) return none
                pos += 4 // QTYPE + QCLASS
            }

            // Parse answer records
            val results = mutableListOf<InetAddress>()
            var minTtl: Long? = null
            for (a in 0 until anCount) {
                pos = skipDnsName(data, pos)
                if (pos < 0) break
                if (pos + 10 > data.size) break
                val atype = ((data[pos].toInt() and 0xFF) shl 8) or (data[pos + 1].toInt() and 0xFF)
                val ttl = ((data[pos + 4].toLong() and 0xFF) shl 24) or ((data[pos + 5].toLong() and 0xFF) shl 16) or
                    ((data[pos + 6].toLong() and 0xFF) shl 8) or (data[pos + 7].toLong() and 0xFF)
                val rdLen = ((data[pos + 8].toInt() and 0xFF) shl 8) or (data[pos + 9].toInt() and 0xFF)
                val rdPos = pos + 10
                if (rdPos + rdLen > data.size) break
                when (atype) {
                    DNS_TYPE_A -> {
                        if (rdLen == 4 && rdPos + 4 <= data.size) {
                            results.add(Inet4Address.getByAddress(data.copyOfRange(rdPos, rdPos + 4)))
                            minTtl = minOf(minTtl ?: ttl, ttl)
                        }
                    }
                    DNS_TYPE_AAAA -> {
                        if (rdLen == 16 && rdPos + 16 <= data.size) {
                            results.add(Inet6Address.getByAddress(null, data.copyOfRange(rdPos, rdPos + 16)))
                            minTtl = minOf(minTtl ?: ttl, ttl)
                        }
                    }
                }
                pos = rdPos + rdLen
            }
            return DnsAnswer(results, minTtl)
        }

        private fun skipDnsName(data: ByteArray, start: Int): Int {
            if (start >= data.size) return -1
            var pos = start
            while (pos < data.size) {
                val len = data[pos].toInt() and 0xFF
                if (len == 0) return pos + 1 // null terminator
                if (len and 0xC0 == 0xC0) return pos + 2 // pointer (2-byte)
                pos += 1 + len
            }
            return -1
        }
    }
}

/**
 * NET-004: a small positive cache of custom-DNS answers.
 *
 * Without it every new connection — each poster host, each channel change to a new edge — asked the custom
 * server again (two questions, and with DoH up to four HTTPS requests) before a single byte of content.
 * Answers are kept for [ttlMs], the same 30 s the JVM's own resolver cache uses by default, so an address
 * change still reaches the app within half a minute. Empty answers and failures are never cached, the key
 * includes the server, so changing the DNS setting starts afresh, and the cache is bounded.
 */
internal class DnsAnswerCache(
    private val ttlMs: Long = TTL_MS,
    private val maxEntries: Int = MAX_ENTRIES,
    private val nowMs: () -> Long = { System.nanoTime() / 1_000_000 },
) {
    private val entries = object : LinkedHashMap<String, Pair<Long, List<InetAddress>>>(16, 0.75f, true) {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<String, Pair<Long, List<InetAddress>>>?) =
            size > maxEntries
    }

    @Synchronized
    fun get(key: String): List<InetAddress>? {
        val (expiresAt, value) = entries[key] ?: return null
        if (nowMs() >= expiresAt) {
            entries.remove(key)
            return null
        }
        return value
    }

    /**
     * Keeps [value] for [ttlMs], or for the answer's own record TTL when that is shorter (Phase 9B: a record
     * published with a 5 s TTL was kept for 30 s). A TTL of 0 means "do not cache", and nothing is kept.
     */
    @Synchronized
    fun put(key: String, value: List<InetAddress>, recordTtlSecs: Long? = null) {
        if (value.isEmpty()) return
        val lifetime = recordTtlSecs?.let { minOf(ttlMs, it * 1_000) } ?: ttlMs
        if (lifetime <= 0) {
            entries.remove(key)
            return
        }
        entries[key] = (nowMs() + lifetime) to value
    }

    companion object {
        const val TTL_MS = 30_000L
        const val MAX_ENTRIES = 256
    }
}

/** One DNS question's address records and the smallest TTL among them (null when the answer carried none). */
data class DnsAnswer(val addresses: List<InetAddress>, val minTtlSecs: Long?) {
    companion object {
        /** The A and AAAA halves together: every address, and the shortest TTL of either half. */
        fun merge(a: DnsAnswer?, b: DnsAnswer?): DnsAnswer {
            val parts = listOfNotNull(a, b)
            val ttls = parts.filter { it.addresses.isNotEmpty() }.mapNotNull { it.minTtlSecs }
            return DnsAnswer(parts.flatMap { it.addresses }, ttls.minOrNull())
        }
    }
}

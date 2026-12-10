package tv.own.owntv.player

/**
 * Why an mpv open failed or timed out, for diagnostics (support logs, the rolling live diagnostics file).
 * Classification only: nothing here changes what the player does.
 *
 * - [PLAYER_INIT]: mpv never started the file (no START_FILE), so the core, not the network, is stuck.
 * - [TLS_CA_BUNDLE]: Mbed TLS could not load the app's CA file (an app-side problem, see [MpvCaBundle]).
 * - [TLS_CERTIFICATE]: the server's certificate did not verify.
 * - [TLS_HANDSHAKE]: TLS failed before any HTTP (peer closed, alert, version mismatch, a stalled handshake).
 * - [HTTP_STATUS]: the server answered with an HTTP error.
 * - [NETWORK]: DNS, connect, reset or socket timeout.
 * - [NO_RESPONSE]: started, nothing loaded, nothing logged: a silent server or a stalled connection.
 * - [NO_MEDIA]: the file loaded but playback never started (decoder/data).
 */
internal enum class MpvFailureKind { PLAYER_INIT, TLS_CA_BUNDLE, TLS_CERTIFICATE, TLS_HANDSHAKE, HTTP_STATUS, NETWORK, NO_RESPONSE, NO_MEDIA }

internal object MpvFailureDiagnosis {
    private val HTTP_RX = Regex("""\bhttp(?: error)? \d{3}\b|\bserver returned \d{3}\b|\b[45]\d\d (?:bad request|unauthorized|forbidden|not found)\b""")

    /**
     * @param startFileSeen mpv reported START_FILE for this load.
     * @param fileLoaded mpv reported FILE_LOADED for this load.
     * @param mediaStarted playback actually started (see OwnTVPlayer.mediaStarted).
     * @param errorLines this load's kept mpv warn/error lines, already redacted, oldest first.
     */
    fun classify(startFileSeen: Boolean, fileLoaded: Boolean, mediaStarted: Boolean, errorLines: List<String>): MpvFailureKind {
        val l = errorLines.joinToString("\n").lowercase()
        return when {
            "x509_crt_parse_file for ca cert" in l -> MpvFailureKind.TLS_CA_BUNDLE
            "certificate verification failed" in l || "mbedtls_ssl_get_verify_result" in l ||
                "not correctly signed by the trusted ca" in l || "certificate verify failed" in l -> MpvFailureKind.TLS_CERTIFICATE
            "mbedtls_ssl_handshake" in l || "tls handshake" in l || "aborted by peer" in l ||
                "protocol version mismatch" in l || "fatal alert message" in l || "no ca chain is set" in l ||
                "mbedtls_ctr_drbg_seed" in l -> MpvFailureKind.TLS_HANDSHAKE
            HTTP_RX.containsMatchIn(l) -> MpvFailureKind.HTTP_STATUS
            "failed to resolve" in l || "connection refused" in l || "connection reset" in l || "timed out" in l ||
                "network is unreachable" in l || "no route to host" in l || "connection timed out" in l -> MpvFailureKind.NETWORK
            !startFileSeen -> MpvFailureKind.PLAYER_INIT
            fileLoaded && !mediaStarted -> MpvFailureKind.NO_MEDIA
            else -> MpvFailureKind.NO_RESPONSE
        }
    }

    /** One diagnostics line: kind plus mpv's END_FILE reason/error when known. No URL, no stream text. */
    fun describe(kind: MpvFailureKind, endFileReason: Int?, endFileError: Int?): String =
        buildString {
            append("kind=").append(kind.name)
            if (endFileReason != null) append(" end_reason=").append(endFileReason)
            if (endFileError != null && endFileError != 0) append(" end_error=").append(endFileError)
        }
}

package tv.own.owntv.features.askai.auth

import android.os.Build
import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import java.security.KeyPairGenerator
import java.security.KeyStore
import java.security.PrivateKey
import java.security.Signature
import java.security.spec.ECGenParameterSpec

/** A session signing key: its attestation chain (leaf first; empty when the device cannot attest) and its public key. */
interface AskAiSessionKey {
    /** DER certificates, leaf first. Empty when this device produced no attestation. */
    val chain: List<ByteArray>

    /** X.509 SubjectPublicKeyInfo (DER) of the key. */
    val publicKeySpki: ByteArray

    /** ECDSA P-256 / SHA-256 signature (DER) over [data]. */
    fun sign(data: ByteArray): ByteArray
}

fun interface AskAiKeyFactory {
    /** A new P-256 signing key whose attestation carries [challenge] (the service's one-time challenge). */
    fun create(challenge: ByteArray): AskAiSessionKey
}

/**
 * Keys in the Android Keystore (never exportable). StrongBox when the device has it, otherwise the TEE; devices whose
 * Keystore cannot attest (some older boxes) still get a Keystore key without a chain, which the service treats as
 * Limited. Each new session replaces the previous key.
 */
class KeystoreAskAiKeyFactory(
    private val alias: String = ALIAS,
    /** False only for staging tests that act as a device without attestation support (sends the public key only). */
    private val attest: Boolean = true,
) : AskAiKeyFactory {

    override fun create(challenge: ByteArray): AskAiSessionKey {
        val store = KeyStore.getInstance(ANDROID_KEYSTORE).apply { load(null) }
        if (store.containsAlias(alias)) store.deleteEntry(alias)
        // StrongBox first where the API exists (it throws when the device has none), then the TEE, then — on boxes whose
        // Keystore cannot attest — an ordinary Keystore key without a chain.
        val hasStrongBoxApi = Build.VERSION.SDK_INT >= Build.VERSION_CODES.P
        val attested = attest && ((hasStrongBoxApi && tryGenerate(challenge, strongBox = true)) || tryGenerate(challenge, strongBox = false))
        if (!attested) generate(null, strongBox = false)
        val chain = store.getCertificateChain(alias)?.map { it.encoded }.orEmpty()
        val cert = store.getCertificate(alias) ?: error("no key")
        val privateKey = store.getKey(alias, null) as PrivateKey
        return KeystoreSessionKey(
            chain = if (attested && chain.size >= 2) chain else emptyList(),
            publicKeySpki = cert.publicKey.encoded,
            privateKey = privateKey,
        )
    }

    @Suppress("TooGenericExceptionCaught") // Keystore implementations throw a wide range of provider exceptions
    private fun tryGenerate(challenge: ByteArray, strongBox: Boolean): Boolean = try {
        generate(challenge, strongBox)
        true
    } catch (e: Exception) {
        false
    }

    private fun generate(challenge: ByteArray?, strongBox: Boolean) {
        val spec = KeyGenParameterSpec.Builder(alias, KeyProperties.PURPOSE_SIGN)
            .setAlgorithmParameterSpec(ECGenParameterSpec(CURVE))
            .setDigests(KeyProperties.DIGEST_SHA256)
            .apply {
                if (challenge != null) setAttestationChallenge(challenge)
                if (strongBox && Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) setIsStrongBoxBacked(true)
            }
            .build()
        KeyPairGenerator.getInstance(KeyProperties.KEY_ALGORITHM_EC, ANDROID_KEYSTORE).apply { initialize(spec) }.generateKeyPair()
    }

    private class KeystoreSessionKey(
        override val chain: List<ByteArray>,
        override val publicKeySpki: ByteArray,
        private val privateKey: PrivateKey,
    ) : AskAiSessionKey {
        override fun sign(data: ByteArray): ByteArray =
            Signature.getInstance(SIGNATURE_ALGORITHM).run { initSign(privateKey); update(data); sign() }
    }

    companion object {
        const val ALIAS = "askai_session_key"
        private const val ANDROID_KEYSTORE = "AndroidKeyStore"
        private const val CURVE = "secp256r1"
        const val SIGNATURE_ALGORITHM = "SHA256withECDSA"
    }
}

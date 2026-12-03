package io.nekohasekai.sagernet.simple.telemetry

import org.bouncycastle.math.ec.rfc8032.Ed25519

/**
 * The signature of an Удалённое изменение (design D7; crown-telemetry `contract/vectors/README.md`, "Signed form" and
 * "Client check" step 1): pure Ed25519 (RFC 8032) over `"crown-remote-change/v1\n"` + the payload bytes, with the key of
 * the build named by `kid`. The platform has Ed25519 only from API 33; this is BouncyCastle's lightweight RFC 8032 code
 * (pure Java, no provider), which refuses a non-canonical `S` (`S ≥ L`) and a non-canonical `R`.
 */
object RemoteSignature {

    /** The 23 ASCII bytes before the payload in the signed message. */
    private val PREFIX = "crown-remote-change/v1\n".toByteArray(Charsets.US_ASCII)

    const val SIGNATURE_BYTES = 64
    const val KEY_BYTES = 32

    /**
     * The payload bytes of [change] when its `kid` is a key of [keys], its `payload` is standard base64 with padding,
     * its `sig` base64url without padding of exactly 64 bytes, and the signature verifies; null otherwise
     * (`bad_signature`: nothing may be parsed, applied or stored).
     */
    @JvmStatic
    fun verifiedPayload(change: TelemetryProtocol.SignedChange, keys: List<TelemetryKey>): ByteArray? {
        val key = keys.firstOrNull { it.kid == change.kid } ?: return null
        if (key.key.size != KEY_BYTES) return null
        val payload = RemoteBase64.standard(change.payload) ?: return null
        val sig = RemoteBase64.urlNoPadding(change.sig) ?: return null
        if (sig.size != SIGNATURE_BYTES) return null
        return if (verify(key.key, payload, sig)) payload else null
    }

    /** Strict Ed25519 verification of [sig] over the prefix and [payload]; never throws. */
    @JvmStatic
    fun verify(publicKey: ByteArray, payload: ByteArray, sig: ByteArray): Boolean {
        if (publicKey.size != KEY_BYTES || sig.size != SIGNATURE_BYTES) return false
        val message = ByteArray(PREFIX.size + payload.size)
        System.arraycopy(PREFIX, 0, message, 0, PREFIX.size)
        System.arraycopy(payload, 0, message, PREFIX.size, payload.size)
        return try {
            Ed25519.verify(sig, 0, publicKey, 0, message, 0, message.size)
        } catch (e: RuntimeException) {
            false
        }
    }
}

/**
 * The two base64 forms of the wrapper, each strict (README "Signed form": a decoder that also accepts the other form
 * must not be used): no other alphabet, no whitespace, padding only where the form has it, and the unused low bits of
 * the last character zero (the one canonical text of the bytes).
 */
object RemoteBase64 {

    private const val STANDARD = "ABCDEFGHIJKLMNOPQRSTUVWXYZabcdefghijklmnopqrstuvwxyz0123456789+/"
    private const val URL_SAFE = "ABCDEFGHIJKLMNOPQRSTUVWXYZabcdefghijklmnopqrstuvwxyz0123456789-_"

    /** RFC 4648 §4 with `=` padding (length a multiple of 4). */
    @JvmStatic
    fun standard(text: String): ByteArray? {
        if (text.length % 4 != 0) return null
        val pad = when {
            text.endsWith("==") -> 2
            text.endsWith("=") -> 1
            else -> 0
        }
        return decode(text.substring(0, text.length - pad), STANDARD, expectedPad = pad)
    }

    /** RFC 4648 §5 without padding. */
    @JvmStatic
    fun urlNoPadding(text: String): ByteArray? {
        if (text.length % 4 == 1) return null
        return decode(text, URL_SAFE, expectedPad = (4 - text.length % 4) % 4)
    }

    private fun decode(body: String, alphabet: String, expectedPad: Int): ByteArray? {
        // The characters left after the full quads: 0, 2 (1 byte, 2 pad) or 3 (2 bytes, 1 pad).
        val rest = body.length % 4
        if (rest == 1) return null
        if (rest != 0 && (4 - rest) != expectedPad) return null
        if (rest == 0 && expectedPad != 0) return null
        val out = ByteArray(body.length / 4 * 3 + if (rest == 0) 0 else rest - 1)
        var buffer = 0
        var bits = 0
        var o = 0
        for (ch in body) {
            val value = alphabet.indexOf(ch)
            if (value < 0) return null
            buffer = (buffer shl 6) or value
            bits += 6
            if (bits >= 8) {
                bits -= 8
                out[o++] = (buffer shr bits).toByte()
                buffer = buffer and ((1 shl bits) - 1)
            }
        }
        // The low bits of the last character carry no data: canonical text has them zero.
        if (buffer != 0) return null
        return out
    }
}

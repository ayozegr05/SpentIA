package com.spentia.app.data.repository

import com.google.gson.JsonObject
import com.google.gson.JsonParser
import java.security.SecureRandom
import java.util.Base64
import javax.crypto.Cipher
import javax.crypto.SecretKeyFactory
import javax.crypto.spec.GCMParameterSpec
import javax.crypto.spec.PBEKeySpec
import javax.crypto.spec.SecretKeySpec

/**
 * BAK-02c-ENC — optional passphrase-encrypted backups.
 *
 * Envelope format (JSON, versioned — plaintext backups keep their
 * numeric `version` field and are never confused with this):
 *
 * ```json
 * {
 *   "format": "spentia-backup-encrypted",
 *   "encVersion": 1,
 *   "kdf":    { "algo": "PBKDF2-HmacSHA256", "iterations": 600000, "salt": "<b64>" },
 *   "cipher": { "algo": "AES-256-GCM", "nonce": "<b64>" },
 *   "ciphertext": "<b64>"
 * }
 * ```
 *
 * Design decisions:
 * - PBKDF2-HmacSHA256 @ 600k iterations (OWASP 2024 minimum), 16-byte
 *   random salt per export — `javax.crypto` on minSdk 26, no new
 *   dependency, no device-bound key material: recovery on another
 *   phone needs only the file and the passphrase.
 * - AES-256-GCM, 12-byte random nonce per export, 128-bit tag. The
 *   whole envelope's public parameters (format, version, KDF algo,
 *   iterations, salt, cipher algo, nonce) are bound as AAD — tampering
 *   with any of them fails authentication instead of changing how the
 *   ciphertext is processed.
 * - Every parameter is validated BEFORE any KDF/crypto work: a
 *   hostile file can never pick a weaker or absurdly costly KDF, and
 *   oversized inputs are rejected before allocation.
 * - Wrong password vs corrupted file are cryptographically
 *   indistinguishable (single GCM auth failure) — the UI reports
 *   them as one case. An envelope that names our format but is
 *   malformed is NEVER degraded into the plaintext import path.
 * - Hygiene: keys and password holders are cleared after use; the
 *   plaintext exists only in memory (JVM strings cannot be reliably
 *   wiped — documented limitation), never in temp files, and nothing
 *   sensitive is ever logged.
 */
object BackupCrypto {

    const val FORMAT = "spentia-backup-encrypted"
    const val ENC_VERSION = 1

    /** Envelope-declared algorithm names. */
    const val KDF_ALGO = "PBKDF2-HmacSHA256"
    const val CIPHER_ALGO = "AES-256-GCM"

    /** OWASP-recommended floor for PBKDF2-HmacSHA256. */
    const val KDF_ITERATIONS = 600_000

    /** Minimum passphrase length accepted by the export dialog. */
    const val MIN_PASSWORD_CHARS = 8

    /** JCE names — Conscrypt (API 26+) and SunJCE both provide them. */
    private const val JCE_KDF = "PBKDF2WithHmacSHA256"
    private const val JCE_CIPHER = "AES/GCM/NoPadding"

    internal const val KEY_BITS = 256
    internal const val TAG_BITS = 128
    internal const val SALT_BYTES = 16
    internal const val NONCE_BYTES = 12

    /** Anti-DoS bounds checked BEFORE deriving keys or decoding. */
    internal const val MIN_KDF_ITERATIONS = 100_000
    internal const val MAX_KDF_ITERATIONS = 2_000_000
    internal const val MIN_SALT_BYTES = 8
    internal const val MAX_SALT_BYTES = 64
    internal const val TAG_BYTES = TAG_BITS / 8

    /** Binary ciphertext bound (GCM tag included). The ONLY size
     * constant every other limit derives from — shared by encrypt and
     * decrypt so a writable copy is always re-importable. Injectable
     * like the RestoreRecovery seams so tests exercise the real
     * boundary cheaply; production code never overrides it. */
    internal var maxCiphertextBytes = 64L * 1024 * 1024

    /** Largest serialized envelope accepted. Any valid envelope is
     * pure ASCII (base64 + JSON syntax), so its char count equals its
     * byte count — the importer applies this bound to the STREAM
     * before decoding, never trusting the SAF-declared size. */
    val maxEnvelopeChars get() = maxCiphertextBytes * 4 / 3 + 8192

    /** Plaintext bound shared by [encrypt] and plaintext imports: the
     * ciphertext is exactly the plaintext plus [TAG_BYTES], so a
     * plaintext at this bound always fits. */
    val maxPlaintextBytes get() = maxCiphertextBytes - TAG_BYTES

    /** Largest backup file the importer will stream at all — the
     * envelope bound is always the bigger of the two. */
    val maxImportFileBytes get() = maxOf(maxEnvelopeChars, maxPlaintextBytes)

    // ---------- detection ----------

    enum class Kind {
        /** Numeric `version` field — the historical plaintext format. */
        PLAIN,

        /** `format == FORMAT` — the encrypted envelope. */
        ENCRYPTED,

        /** Anything else — the plaintext validator reports the error. */
        UNKNOWN
    }

    /**
     * Routes an imported file: encrypted envelopes go through
     * [decrypt], everything else keeps the legacy path. A plaintext
     * backup can never masquerade as encrypted (its parsed `format`
     * field, if any, is not our marker — raw text content cannot be
     * mistaken because the check happens on the root object).
     */
    fun detect(text: String): Kind {
        val root = runCatching { JsonParser.parseString(text) }
            .getOrNull() ?: return Kind.UNKNOWN
        if (!root.isJsonObject) return Kind.UNKNOWN
        val obj = root.asJsonObject
        val fmt = obj.get("format")
        if (fmt != null && fmt.isJsonPrimitive && fmt.asJsonPrimitive.isString &&
            fmt.asString == FORMAT
        ) {
            return Kind.ENCRYPTED
        }
        val v = obj.get("version")
        if (v != null && v.isJsonPrimitive && v.asJsonPrimitive.isNumber) {
            return Kind.PLAIN
        }
        return Kind.UNKNOWN
    }

    // ---------- import routing ----------

    enum class ImportRoute {
        /** Envelope — the decrypt dialog owns it next. */
        ENCRYPTED,

        /** Plaintext within [maxPlaintextBytes] — validator next. */
        PLAIN,

        /** Non-encrypted file over the plaintext bound. */
        TOO_LARGE
    }

    /**
     * Full routing decision for an already-read import file —
     * detection AND the per-kind size policy in one place so the UI
     * thread never sees the JSON work. Encrypted envelopes carry the
     * bigger envelope bound (the stream read already capped it);
     * anything else must fit the tighter [maxPlaintextBytes]. CPU-bound:
     * call it off the main thread.
     */
    fun classify(text: String, sizeBytes: Long): ImportRoute = when {
        detect(text) == Kind.ENCRYPTED -> ImportRoute.ENCRYPTED
        sizeBytes > maxPlaintextBytes -> ImportRoute.TOO_LARGE
        else -> ImportRoute.PLAIN
    }

    /** Triage result for a SAF import file. */
    sealed interface ImportRead {
        /** Plaintext backup within bounds — restore confirm next. */
        data class Plain(val text: String) : ImportRead

        /** Encrypted envelope — the unlock dialog owns it next. */
        data class Encrypted(val text: String) : ImportRead

        /** Stream over the bound for its kind. */
        data object TooLarge : ImportRead

        /** Stream could not be opened or read at all. */
        data object Unreadable : ImportRead
    }

    /**
     * Bounded read + routing of an import stream — call it off the
     * main thread. CancellationException is NEVER folded into
     * [ImportRead.Unreadable]: it propagates so a cancelled import
     * reports nothing and writes nothing. Ordinary I/O failures map
     * to [ImportRead.Unreadable]; the stream is closed either way.
     */
    fun readImport(input: java.io.InputStream?): ImportRead {
        if (input == null) return ImportRead.Unreadable
        val bytes = try {
            input.use { readBounded(it, maxImportFileBytes) }
        } catch (e: kotlinx.coroutines.CancellationException) {
            throw e
        } catch (e: Exception) {
            return ImportRead.Unreadable
        }
        if (bytes == null) return ImportRead.TooLarge
        val text = String(bytes, Charsets.UTF_8)
        return when (classify(text, bytes.size.toLong())) {
            ImportRoute.ENCRYPTED -> ImportRead.Encrypted(text)
            ImportRoute.PLAIN -> ImportRead.Plain(text)
            ImportRoute.TOO_LARGE -> ImportRead.TooLarge
        }
    }

    /**
     * Writes an export payload to a SAF stream — call it off the main
     * thread. CancellationException propagates (a cancelled write is
     * never reported as an export error); ordinary failures map to
     * false. The stream is closed either way.
     */
    fun writeExport(output: java.io.OutputStream?, bytes: ByteArray): Boolean {
        if (output == null) return false
        return try {
            output.use { it.write(bytes) }
            true
        } catch (e: kotlinx.coroutines.CancellationException) {
            throw e
        } catch (e: Exception) {
            false
        }
    }

    // ---------- encrypt ----------

    sealed interface EncryptResult {
        /** Envelope guaranteed to be accepted back by [decrypt]. */
        data class Ok(val envelope: String) : EncryptResult

        /** The plaintext exceeds [maxPlaintextBytes] — writing it
         * would produce a copy decrypt() itself rejects. Never
         * degraded to a plaintext export: the caller decides. */
        data object TooLarge : EncryptResult
    }

    /**
     * Encrypts [plaintext] under a fresh random salt + nonce.
     * [password] is consumed read-only — the caller zeroes its holder.
     * The size check measures REAL UTF-8 bytes (not chars) against the
     * same bound decrypt() enforces on the ciphertext + GCM tag.
     */
    fun encrypt(plaintext: String, password: CharArray): EncryptResult {
        val plainBytes = plaintext.toByteArray(Charsets.UTF_8)
        if (plainBytes.size > maxPlaintextBytes) {
            plainBytes.fill(0)
            return EncryptResult.TooLarge
        }
        val random = SecureRandom()
        val salt = ByteArray(SALT_BYTES).also(random::nextBytes)
        val nonce = ByteArray(NONCE_BYTES).also(random::nextBytes)
        val saltB64 = b64(salt)
        val nonceB64 = b64(nonce)

        return try {
            val cipher = Cipher.getInstance(JCE_CIPHER)
            cipher.init(
                Cipher.ENCRYPT_MODE,
                deriveKey(password, salt, KDF_ITERATIONS),
                GCMParameterSpec(TAG_BITS, nonce)
            )
            cipher.updateAAD(aad(KDF_ITERATIONS.toLong(), saltB64, nonceB64))
            val ciphertext = cipher.doFinal(plainBytes)

            JsonObject().apply {
                addProperty("format", FORMAT)
                addProperty("encVersion", ENC_VERSION)
                add("kdf", JsonObject().apply {
                    addProperty("algo", KDF_ALGO)
                    addProperty("iterations", KDF_ITERATIONS)
                    addProperty("salt", saltB64)
                })
                add("cipher", JsonObject().apply {
                    addProperty("algo", CIPHER_ALGO)
                    addProperty("nonce", nonceB64)
                })
                addProperty("ciphertext", b64(ciphertext))
            }.toString().let { EncryptResult.Ok(it) }
        } finally {
            plainBytes.fill(0)
        }
    }

    // ---------- decrypt ----------

    sealed interface DecryptResult {
        /** Authenticated plaintext — feed it to the normal validator. */
        data class Ok(val plaintext: String) : DecryptResult

        /** Envelope rejected BEFORE any crypto: shape, version,
         * algorithm names or parameter bounds violated. */
        data class Malformed(val reason: String) : DecryptResult

        /** Wrong passphrase or tampered content — indistinguishable
         * by design (single GCM authentication failure). */
        data object AuthFailed : DecryptResult
    }

    /**
     * Validates the envelope and decrypts it. Everything structural is
     * checked before touching the KDF: hostile KDF parameters and
     * oversized payloads are refused for free.
     */
    fun decrypt(envelope: String, password: CharArray): DecryptResult {
        if (envelope.length > maxEnvelopeChars) {
            return DecryptResult.Malformed("envelope too large")
        }
        val root = runCatching { JsonParser.parseString(envelope) }
            .getOrNull() ?: return DecryptResult.Malformed("not valid JSON")
        if (!root.isJsonObject) return DecryptResult.Malformed("not a JSON object")
        val obj = root.asJsonObject

        if (str(obj, "format") != FORMAT) {
            return DecryptResult.Malformed("not an encrypted backup")
        }
        if (num(obj, "encVersion") != ENC_VERSION.toLong()) {
            return DecryptResult.Malformed("unsupported envelope version")
        }

        val kdf = obj.get("kdf")?.takeIf { it.isJsonObject }?.asJsonObject
            ?: return DecryptResult.Malformed("missing kdf object")
        if (str(kdf, "algo") != KDF_ALGO) {
            return DecryptResult.Malformed("unsupported kdf algorithm")
        }
        val iterations = num(kdf, "iterations")
            ?: return DecryptResult.Malformed("missing kdf iterations")
        if (iterations !in MIN_KDF_ITERATIONS..MAX_KDF_ITERATIONS) {
            return DecryptResult.Malformed("kdf iterations out of bounds")
        }
        val saltB64 = str(kdf, "salt")
            ?: return DecryptResult.Malformed("missing kdf salt")
        val salt = unb64(saltB64)
            ?: return DecryptResult.Malformed("salt is not base64")
        if (salt.size !in MIN_SALT_BYTES..MAX_SALT_BYTES) {
            return DecryptResult.Malformed("salt size out of bounds")
        }

        val cipherSpec = obj.get("cipher")?.takeIf { it.isJsonObject }?.asJsonObject
            ?: return DecryptResult.Malformed("missing cipher object")
        if (str(cipherSpec, "algo") != CIPHER_ALGO) {
            return DecryptResult.Malformed("unsupported cipher algorithm")
        }
        val nonceB64 = str(cipherSpec, "nonce")
            ?: return DecryptResult.Malformed("missing cipher nonce")
        val nonce = unb64(nonceB64)
            ?: return DecryptResult.Malformed("nonce is not base64")
        if (nonce.size != NONCE_BYTES) {
            return DecryptResult.Malformed("nonce size out of bounds")
        }

        val ctB64 = str(obj, "ciphertext")
            ?: return DecryptResult.Malformed("missing ciphertext")
        // Base64 encodes 3 bytes per 4 chars — bound the STRING length
        // so an oversized payload is rejected before decoding.
        if (ctB64.isEmpty() || ctB64.length > maxCiphertextBytes * 4 / 3 + 4) {
            return DecryptResult.Malformed("ciphertext size out of bounds")
        }
        val ciphertext = unb64(ctB64)
            ?: return DecryptResult.Malformed("ciphertext is not base64")
        if (ciphertext.size <= TAG_BYTES || ciphertext.size > maxCiphertextBytes) {
            return DecryptResult.Malformed("ciphertext size out of bounds")
        }

        val decBytes = try {
            val cipher = Cipher.getInstance(JCE_CIPHER)
            cipher.init(
                Cipher.DECRYPT_MODE,
                deriveKey(password, salt, iterations.toInt()),
                GCMParameterSpec(TAG_BITS, nonce)
            )
            cipher.updateAAD(aad(iterations, saltB64, nonceB64))
            cipher.doFinal(ciphertext)
        } catch (e: Exception) {
            return DecryptResult.AuthFailed
        }
        return try {
            DecryptResult.Ok(String(decBytes, Charsets.UTF_8))
        } finally {
            decBytes.fill(0)
        }
    }

    // ---------- internals ----------

    /** AAD binds every public envelope parameter: tampering with KDF
     * or cipher metadata fails authentication, not just validation. */
    private fun aad(iterations: Long, saltB64: String, nonceB64: String): ByteArray =
        "$FORMAT|$ENC_VERSION|$KDF_ALGO|$iterations|$saltB64|$CIPHER_ALGO|$nonceB64"
            .toByteArray(Charsets.UTF_8)

    private fun deriveKey(password: CharArray, salt: ByteArray, iterations: Int):
        javax.crypto.SecretKey {
        val spec = PBEKeySpec(password, salt, iterations, KEY_BITS)
        try {
            val encoded = SecretKeyFactory.getInstance(JCE_KDF)
                .generateSecret(spec).encoded
            return try {
                SecretKeySpec(encoded, "AES")
            } finally {
                encoded.fill(0)
            }
        } finally {
            spec.clearPassword()
        }
    }

    /**
     * Reads at most [maxBytes] + 1 from [input] WITHOUT draining the
     * stream: returns the bytes when they fit, or null the moment a
     * single byte beyond the limit appears — an oversized or endless
     * provider is rejected without ever holding its full payload in
     * memory. The caller owns closing the stream; I/O failures
     * propagate so they are reported, never confused with oversize.
     */
    internal fun readBounded(input: java.io.InputStream, maxBytes: Long): ByteArray? {
        val out = java.io.ByteArrayOutputStream(minOf(maxBytes, 8192).toInt())
        val buf = ByteArray(8192)
        var total = 0L
        while (true) {
            // At most one byte past the limit is ever consumed.
            val want = minOf(buf.size.toLong(), maxBytes + 1 - total).toInt()
            val n = input.read(buf, 0, want)
            if (n < 0) break
            if (n == 0) continue
            total += n
            if (total > maxBytes) return null
            out.write(buf, 0, n)
        }
        return out.toByteArray()
    }

    private fun b64(bytes: ByteArray): String =
        Base64.getEncoder().encodeToString(bytes)

    private fun unb64(text: String): ByteArray? =
        runCatching { Base64.getDecoder().decode(text) }.getOrNull()

    private fun str(obj: JsonObject, key: String): String? =
        obj.get(key)?.takeIf { it.isJsonPrimitive && it.asJsonPrimitive.isString }
            ?.asString

    private fun num(obj: JsonObject, key: String): Long? =
        obj.get(key)?.takeIf { it.isJsonPrimitive && it.asJsonPrimitive.isNumber }
            ?.asJsonPrimitive?.asString?.toLongOrNull()
}

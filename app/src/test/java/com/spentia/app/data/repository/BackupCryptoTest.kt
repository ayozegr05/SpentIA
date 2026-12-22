package com.spentia.app.data.repository

import com.google.gson.JsonObject
import com.google.gson.JsonParser
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.ByteArrayInputStream
import java.io.InputStream
import java.util.Base64

/**
 * BAK-02c-ENC — encrypted backup envelope regression tests.
 * Pure JVM: javax.crypto + Gson need no Android runtime. Fully
 * synthetic fixtures.
 */
class BackupCryptoTest {

    private val pw = "frase de prueba 123".toCharArray()
    private val wrongPw = "otra frase distinta".toCharArray()

    /** Minimal but structurally valid v4 plaintext payload. */
    private val plain = """{"version":4,"exportedAt":1700000000000,""" +
        """"categories":[{"id":1,"name":"Comida","icon":"r","colorHex":"#FF0000"}],""" +
        """"rules":[],"expenses":[],"trips":[],"installments":[],"fxRates":[]}"""

    private fun envelope(plaintext: String = plain, password: CharArray = pw): JsonObject =
        JsonParser.parseString(
            (BackupCrypto.encrypt(plaintext, password)
                as BackupCrypto.EncryptResult.Ok).envelope
        ).asJsonObject

    /** Runs [block] under a small ciphertext bound so boundary tests
     *  exercise real enforcement without megabyte payloads. */
    private fun <T> withBound(limit: Long, block: () -> T): T {
        val saved = BackupCrypto.maxCiphertextBytes
        BackupCrypto.maxCiphertextBytes = limit
        try {
            return block()
        } finally {
            BackupCrypto.maxCiphertextBytes = saved
        }
    }

    @After
    fun resetBounds() {
        BackupCrypto.maxCiphertextBytes = 64L * 1024 * 1024
    }

    private fun decrypt(obj: JsonObject, password: CharArray = pw) =
        BackupCrypto.decrypt(obj.toString(), password)

    // ---------- happy path ----------

    @Test
    fun `roundtrip restores the exact plaintext`() {
        val env = envelope()
        assertEquals(BackupCrypto.Kind.ENCRYPTED, BackupCrypto.detect(env.toString()))
        val r = decrypt(env)
        assertTrue(r is BackupCrypto.DecryptResult.Ok)
        assertEquals(plain, (r as BackupCrypto.DecryptResult.Ok).plaintext)
    }

    @Test
    fun `envelope carries the declared format and parameters`() {
        val env = envelope()
        assertEquals("spentia-backup-encrypted", env["format"].asString)
        assertEquals(1, env["encVersion"].asInt)
        assertEquals("PBKDF2-HmacSHA256", env["kdf"].asJsonObject["algo"].asString)
        assertEquals(600_000, env["kdf"].asJsonObject["iterations"].asInt)
        assertEquals("AES-256-GCM", env["cipher"].asJsonObject["algo"].asString)
        assertEquals(
            BackupCrypto.SALT_BYTES,
            Base64.getDecoder().decode(env["kdf"].asJsonObject["salt"].asString).size
        )
        assertEquals(
            BackupCrypto.NONCE_BYTES,
            Base64.getDecoder().decode(env["cipher"].asJsonObject["nonce"].asString).size
        )
    }

    @Test
    fun `every export produces fresh salt nonce and ciphertext`() {
        val a = envelope()
        val b = envelope()
        assertNotEquals(a["kdf"].asJsonObject["salt"].asString, b["kdf"].asJsonObject["salt"].asString)
        assertNotEquals(
            a["cipher"].asJsonObject["nonce"].asString,
            b["cipher"].asJsonObject["nonce"].asString
        )
        assertNotEquals(a["ciphertext"].asString, b["ciphertext"].asString)
    }

    @Test
    fun `envelope never embeds plaintext markers`() {
        val env = (BackupCrypto.encrypt(plain, pw)
            as BackupCrypto.EncryptResult.Ok).envelope
        assertFalse(env.contains("Comida"))
        assertFalse(env.contains("categories"))
    }

    // ---------- authentication failures ----------

    @Test
    fun `wrong password fails authentication`() {
        assertEquals(
            BackupCrypto.DecryptResult.AuthFailed,
            decrypt(envelope(), wrongPw)
        )
    }

    @Test
    fun `tampered ciphertext fails authentication`() {
        val env = envelope()
        val raw = Base64.getDecoder().decode(env["ciphertext"].asString)
        raw[raw.size - 1] = (raw[raw.size - 1] + 1).toByte()
        env.addProperty("ciphertext", Base64.getEncoder().encodeToString(raw))
        assertEquals(BackupCrypto.DecryptResult.AuthFailed, decrypt(env))
    }

    @Test
    fun `tampered nonce fails authentication`() {
        val env = envelope()
        val nonce = Base64.getDecoder().decode(env["cipher"].asJsonObject["nonce"].asString)
        nonce[0] = (nonce[0] + 1).toByte()
        env["cipher"].asJsonObject.addProperty(
            "nonce", Base64.getEncoder().encodeToString(nonce)
        )
        assertEquals(BackupCrypto.DecryptResult.AuthFailed, decrypt(env))
    }

    @Test
    fun `tampered salt fails authentication`() {
        val env = envelope()
        val salt = Base64.getDecoder().decode(env["kdf"].asJsonObject["salt"].asString)
        salt[0] = (salt[0] + 1).toByte()
        env["kdf"].asJsonObject.addProperty(
            "salt", Base64.getEncoder().encodeToString(salt)
        )
        assertEquals(BackupCrypto.DecryptResult.AuthFailed, decrypt(env))
    }

    @Test
    fun `tampered kdf iterations fail authentication via AAD`() {
        val env = envelope()
        // Still inside the accepted bounds — the failure must come
        // from the AEAD tag, not from parameter validation.
        env["kdf"].asJsonObject.addProperty(
            "iterations", BackupCrypto.KDF_ITERATIONS + 1
        )
        assertEquals(BackupCrypto.DecryptResult.AuthFailed, decrypt(env))
    }

    // ---------- malformed envelopes ----------

    private fun assertMalformed(env: JsonObject) {
        assertTrue(
            "expected Malformed, got ${decrypt(env)}",
            decrypt(env) is BackupCrypto.DecryptResult.Malformed
        )
    }

    @Test
    fun `non-json input is malformed`() {
        assertTrue(
            BackupCrypto.decrypt("this is not json", pw)
                is BackupCrypto.DecryptResult.Malformed
        )
    }

    @Test
    fun `truncated envelope is malformed`() {
        val env = (BackupCrypto.encrypt(plain, pw)
            as BackupCrypto.EncryptResult.Ok).envelope
        assertTrue(
            BackupCrypto.decrypt(env.substring(0, env.length / 2), pw)
                is BackupCrypto.DecryptResult.Malformed
        )
    }

    @Test
    fun `plaintext backup fed to decrypt is rejected not degraded`() {
        assertTrue(
            BackupCrypto.decrypt(plain, pw)
                is BackupCrypto.DecryptResult.Malformed
        )
    }

    @Test
    fun `wrong or missing format marker is malformed`() {
        val a = envelope(); a.addProperty("format", "other-format")
        assertMalformed(a)
        val b = envelope(); b.remove("format")
        assertMalformed(b)
    }

    @Test
    fun `unsupported envelope version is malformed`() {
        val env = envelope(); env.addProperty("encVersion", 2)
        assertMalformed(env)
        env.addProperty("encVersion", "1")
        assertMalformed(env)
    }

    @Test
    fun `unknown kdf or cipher algorithms are malformed`() {
        val a = envelope()
        a["kdf"].asJsonObject.addProperty("algo", "scrypt")
        assertMalformed(a)
        val b = envelope()
        b["cipher"].asJsonObject.addProperty("algo", "AES-256-CBC")
        assertMalformed(b)
    }

    @Test
    fun `kdf iterations outside bounds are malformed`() {
        for (bad in listOf(0L, -1L, 99_999L, 2_000_001L, Long.MAX_VALUE)) {
            val env = envelope()
            env["kdf"].asJsonObject.addProperty("iterations", bad)
            assertMalformed(env)
        }
    }

    @Test
    fun `salt outside size bounds is malformed`() {
        for (size in listOf(0, 4, 7, 65, 128)) {
            val env = envelope()
            env["kdf"].asJsonObject.addProperty(
                "salt", Base64.getEncoder().encodeToString(ByteArray(size))
            )
            assertMalformed(env)
        }
    }

    @Test
    fun `nonce outside size bounds is malformed`() {
        for (size in listOf(0, 8, 11, 13, 16)) {
            val env = envelope()
            env["cipher"].asJsonObject.addProperty(
                "nonce", Base64.getEncoder().encodeToString(ByteArray(size))
            )
            assertMalformed(env)
        }
    }

    @Test
    fun `ciphertext that is not base64 or too small is malformed`() {
        val a = envelope()
        a.addProperty("ciphertext", "!!!not-base64!!!")
        assertMalformed(a)
        val b = envelope()
        // <= GCM tag size carries no payload at all.
        b.addProperty(
            "ciphertext",
            Base64.getEncoder().encodeToString(ByteArray(BackupCrypto.TAG_BYTES))
        )
        assertMalformed(b)
    }

    // ---------- detection ----------

    @Test
    fun `detect routes plaintext encrypted and unknown files`() {
        for (v in 1..BackupManager.VERSION) {
            assertEquals(
                BackupCrypto.Kind.PLAIN,
                BackupCrypto.detect("""{"version":$v,"categories":[]}""")
            )
        }
        assertEquals(BackupCrypto.Kind.ENCRYPTED, BackupCrypto.detect(envelope().toString()))
        assertEquals(BackupCrypto.Kind.UNKNOWN, BackupCrypto.detect("not json"))
        assertEquals(BackupCrypto.Kind.UNKNOWN, BackupCrypto.detect("[1,2,3]"))
        assertEquals(BackupCrypto.Kind.UNKNOWN, BackupCrypto.detect("""{"foo":"bar"}"""))
        // A plaintext file whose content mentions the marker string is
        // still routed by the real `format` field, never by content.
        assertEquals(
            BackupCrypto.Kind.PLAIN,
            BackupCrypto.detect(
                """{"version":4,"note":"spentia-backup-encrypted"}"""
            )
        )
    }

    @Test
    fun `password policy requires a minimum length`() {
        assertTrue(BackupCrypto.MIN_PASSWORD_CHARS >= 8)
    }

    // ---------- size limits (shared encrypt/decrypt) ----------

    @Test
    fun `plaintext at the exact byte limit encrypts and decrypts`() =
        withBound(2048L) {
            // maxPlaintextBytes = 2048 - 16 = 2032 real UTF-8 bytes.
            val maxPlain = "a".repeat(BackupCrypto.maxPlaintextBytes.toInt())
            val r = BackupCrypto.encrypt(maxPlain, pw)
            assertTrue(r is BackupCrypto.EncryptResult.Ok)
            val env = (r as BackupCrypto.EncryptResult.Ok).envelope
            // The serialized envelope itself stays inside the
            // importer bound — a copy we write is always re-importable.
            assertTrue(env.length <= BackupCrypto.maxEnvelopeChars)
            assertEquals(
                maxPlain,
                (decrypt(JsonParser.parseString(env).asJsonObject)
                    as BackupCrypto.DecryptResult.Ok).plaintext
            )
        }

    @Test
    fun `one byte over the limit aborts the export`() = withBound(2048L) {
        val tooBig = "a".repeat(BackupCrypto.maxPlaintextBytes.toInt() + 1)
        assertEquals(
            BackupCrypto.EncryptResult.TooLarge,
            BackupCrypto.encrypt(tooBig, pw)
        )
    }

    @Test
    fun `the limit measures real bytes not characters`() = withBound(2048L) {
        // '€' is 3 UTF-8 bytes: char count fits, byte count doesn't.
        val tricky = "a".repeat(BackupCrypto.maxPlaintextBytes.toInt() - 2) + "€"
        assertEquals(
            BackupCrypto.EncryptResult.TooLarge,
            BackupCrypto.encrypt(tricky, pw)
        )
    }

    @Test
    fun `decrypt rejects an envelope above the serialized bound`() = withBound(8192L) {
        // ~10.9 KB serialized envelope produced under a fitting bound…
        val env = (BackupCrypto.encrypt("x".repeat(8100), pw)
            as BackupCrypto.EncryptResult.Ok).envelope
        // …then rejected when the bound no longer admits it.
        BackupCrypto.maxCiphertextBytes = 256L // maxEnvChars = 8533
        assertTrue(env.length > BackupCrypto.maxEnvelopeChars)
        assertTrue(
            BackupCrypto.decrypt(env, pw) is BackupCrypto.DecryptResult.Malformed
        )
    }

    // ---------- bounded stream reads ----------

    /** Endless provider: reports data forever — the bounded read must
     *  bail out at limit+1 without draining it. */
    private class InfiniteStream : InputStream() {
        var consumed = 0L
        override fun read(): Int { consumed++; return 'x'.code }
        override fun read(b: ByteArray, off: Int, len: Int): Int {
            consumed += len
            return len
        }
    }

    @Test
    fun `oversized stream is rejected without being fully read`() {
        val ins = InfiniteStream()
        val r = BackupCrypto.readBounded(ins, 4096L)
        assertEquals(null, r)
        // It consumed just past the bound — never the endless tail.
        assertTrue("consumed ${ins.consumed}", ins.consumed <= 4096 + 8192)
    }

    @Test
    fun `stream at and below the limit reads fine`() {
        val exact = ByteArray(4096) { 'a'.code.toByte() }
        assertEquals(
            4096,
            BackupCrypto.readBounded(ByteArrayInputStream(exact), 4096L)?.size
        )
        val small = ByteArray(10) { 'b'.code.toByte() }
        assertEquals(
            10,
            BackupCrypto.readBounded(ByteArrayInputStream(small), 4096L)?.size
        )
        // One past the bound is where the cut happens.
        assertEquals(
            null,
            BackupCrypto.readBounded(ByteArrayInputStream(ByteArray(4097)), 4096L)
        )
    }

    @Test
    fun `limit coherence keeps ciphertext tag inside the bound`() {
        withBound(2048L) {
            assertEquals(
                BackupCrypto.maxCiphertextBytes - BackupCrypto.TAG_BYTES,
                BackupCrypto.maxPlaintextBytes
            )
            assertEquals(
                BackupCrypto.maxEnvelopeChars,
                BackupCrypto.maxImportFileBytes
            )
        }
    }

    // ---------- import routing (classify) ----------

    @Test
    fun `classify routes encrypted plaintext and oversize files`() =
        withBound(2048L) {
            val env = envelope().toString()
            assertEquals(
                BackupCrypto.ImportRoute.ENCRYPTED,
                BackupCrypto.classify(env, env.toByteArray().size.toLong())
            )
            // An envelope stays on the encrypted route even above the
            // plaintext bound — its own envelope bound already applied.
            val over = BackupCrypto.maxPlaintextBytes + 100
            assertEquals(
                BackupCrypto.ImportRoute.ENCRYPTED,
                BackupCrypto.classify(env, over)
            )
            assertEquals(
                BackupCrypto.ImportRoute.PLAIN,
                BackupCrypto.classify(plain, plain.toByteArray().size.toLong())
            )
            assertEquals(
                BackupCrypto.ImportRoute.TOO_LARGE,
                BackupCrypto.classify(plain, BackupCrypto.maxPlaintextBytes + 1)
            )
        }

    @Test
    fun `classify sends corrupt files to the plaintext validator path`() {
        // Corrupt JSON is not rejected here nor confused with the
        // encrypted route: BackupValidator reports the real error at
        // restore time. A malformed envelope keeps the encrypted
        // route — never degraded to plaintext.
        assertEquals(
            BackupCrypto.ImportRoute.PLAIN,
            BackupCrypto.classify("this is not json", 16)
        )
        assertEquals(
            BackupCrypto.ImportRoute.PLAIN,
            BackupCrypto.classify("""{"unexpected":true}""", 20)
        )
        val broken = """{"format":"spentia-backup-encrypted","ciphertext":"x"}"""
        assertEquals(
            BackupCrypto.ImportRoute.ENCRYPTED,
            BackupCrypto.classify(broken, broken.toByteArray().size.toLong())
        )
    }

    @Test
    fun `classify measures bytes not characters`() = withBound(2048L) {
        // Multibyte content: a text whose char count would fit but
        // whose real byte size exceeds the plaintext bound is oversize.
        val size = BackupCrypto.maxPlaintextBytes + 1
        assertEquals(
            BackupCrypto.ImportRoute.TOO_LARGE,
            BackupCrypto.classify(plain, size)
        )
        assertEquals(
            BackupCrypto.ImportRoute.PLAIN,
            BackupCrypto.classify(plain, BackupCrypto.maxPlaintextBytes)
        )
    }

    // ---------- readImport / writeExport ----------

    /** Stream whose every read throws the given failure. */
    private class ThrowingStream(private val t: Throwable) : InputStream() {
        override fun read(): Int = throw t
        override fun read(b: ByteArray, off: Int, len: Int): Int = throw t
    }

    @Test
    fun `readImport propagates cancellation instead of reporting unreadable`() {
        try {
            BackupCrypto.readImport(
                ThrowingStream(
                    kotlinx.coroutines.CancellationException("cancelled")
                )
            )
            error("expected CancellationException")
        } catch (e: kotlinx.coroutines.CancellationException) {
            assertEquals("cancelled", e.message)
        }
    }

    @Test
    fun `readImport maps ordinary failures and kinds`() = withBound(2048L) {
        assertEquals(
            BackupCrypto.ImportRead.Unreadable,
            BackupCrypto.readImport(ThrowingStream(java.io.IOException("io")))
        )
        assertEquals(
            BackupCrypto.ImportRead.Unreadable,
            BackupCrypto.readImport(null)
        )
        val env = envelope().toString()
        assertTrue(
            BackupCrypto.readImport(ByteArrayInputStream(env.toByteArray()))
                is BackupCrypto.ImportRead.Encrypted
        )
        assertTrue(
            BackupCrypto.readImport(ByteArrayInputStream(plain.toByteArray()))
                is BackupCrypto.ImportRead.Plain
        )
        // Plaintext past its bound is oversize; an oversized stream is
        // rejected without draining it.
        val big = ByteArray(BackupCrypto.maxPlaintextBytes.toInt() + 1)
        assertEquals(
            BackupCrypto.ImportRead.TooLarge,
            BackupCrypto.readImport(ByteArrayInputStream(big))
        )
        val endless = InfiniteStream()
        assertEquals(
            BackupCrypto.ImportRead.TooLarge,
            BackupCrypto.readImport(endless)
        )
        assertTrue(
            "consumed ${endless.consumed}",
            endless.consumed <= BackupCrypto.maxImportFileBytes + 8192
        )
    }

    private class ThrowingSink(private val t: Throwable) : java.io.OutputStream() {
        override fun write(b: Int) = throw t
    }

    @Test
    fun `writeExport propagates cancellation and maps ordinary failures`() {
        try {
            BackupCrypto.writeExport(
                ThrowingSink(
                    kotlinx.coroutines.CancellationException("cancelled")
                ),
                byteArrayOf(1)
            )
            error("expected CancellationException")
        } catch (e: kotlinx.coroutines.CancellationException) {
            assertEquals("cancelled", e.message)
        }
        assertEquals(
            false,
            BackupCrypto.writeExport(
                ThrowingSink(java.io.IOException("io")), byteArrayOf(1)
            )
        )
        assertEquals(false, BackupCrypto.writeExport(null, byteArrayOf(1)))
        assertEquals(
            true,
            BackupCrypto.writeExport(java.io.ByteArrayOutputStream(), byteArrayOf(1))
        )
    }
}

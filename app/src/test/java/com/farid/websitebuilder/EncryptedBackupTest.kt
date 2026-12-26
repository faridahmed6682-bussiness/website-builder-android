package com.farid.websitebuilder

import com.farid.websitebuilder.features.EncryptedBackup
import com.farid.websitebuilder.features.EncryptedBackup.BackupPayload
import com.farid.websitebuilder.features.EncryptedBackup.DecryptResult
import com.farid.websitebuilder.features.EncryptedBackup.FailureReason
import java.util.Calendar
import java.util.TimeZone
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test

/**
 * Passphrase-encrypted backup: AES-256-GCM + PBKDF2-HMAC-SHA256.
 * Secrets must never enter a backup; a wrong passphrase or tampered
 * bytes must fail cleanly with no plaintext.
 */
class EncryptedBackupTest {

    private val passphrase = "আমার-গোপন-পাসফ্রেজ-১২৩".toCharArray()

    // Legal minimum keeps the suite fast; production default is higher.
    private val iterations = EncryptedBackup.MIN_ITERATIONS

    private fun samplePayload(): BackupPayload = BackupPayload(
        mapOf(
            "notes" to mapOf(
                "note-1" to "দোকানের হিসাব: আজ ৫ ডজন গার্ড বিক্রি হয়েছে।",
                "note-2" to "লাইন এক\nলাইন দুই\tট্যাবসহ \\ ব্যাকস্ল্যাশ",
            ),
            "chats" to mapOf(
                "chat-1" to "আসসালামু আলাইকুম, ওয়েবসাইটটা বানিয়ে দাও।",
            ),
            "settings" to mapOf(
                "theme" to "dark",
                "authorName" to "Mehedi Hasan",
                "keyboardLayout" to "bn",
            ),
        ),
    )

    private fun decryptOk(encoded: String, pass: CharArray = passphrase): BackupPayload =
        when (val result = EncryptedBackup.decrypt(encoded, pass)) {
            is DecryptResult.Success -> result.payload
            is DecryptResult.Failure -> throw AssertionError("Expected success, got ${result.reason}")
        }

    @Test
    fun roundTripPreservesBengaliAndEscapes() {
        val payload = samplePayload()
        val encoded = EncryptedBackup.encrypt(payload, passphrase, iterations)
        assertEquals(payload, decryptOk(encoded))
    }

    @Test
    fun emptyPayloadRoundTrips() {
        val encoded = EncryptedBackup.encrypt(BackupPayload.EMPTY, passphrase, iterations)
        assertEquals(BackupPayload.EMPTY, decryptOk(encoded))
    }

    @Test
    fun wrongPassphraseFailsCleanly() {
        val encoded = EncryptedBackup.encrypt(samplePayload(), passphrase, iterations)
        val result = EncryptedBackup.decrypt(encoded, "ভুল-পাসফ্রেজ".toCharArray())
        assertEquals(
            DecryptResult.Failure(FailureReason.WRONG_PASSPHRASE_OR_TAMPERED),
            result,
        )
    }

    @Test
    fun tamperedCiphertextIsDetected() {
        val encoded = EncryptedBackup.encrypt(samplePayload(), passphrase, iterations)
        // Flip a character well inside the ciphertext region (not padding).
        val flat = encoded.replace("\n", "")
        val pos = flat.length - 12
        val replacement = if (flat[pos] == 'A') 'B' else 'A'
        val tampered = flat.substring(0, pos) + replacement + flat.substring(pos + 1)
        val result = EncryptedBackup.decrypt(tampered, passphrase)
        assertEquals(
            DecryptResult.Failure(FailureReason.WRONG_PASSPHRASE_OR_TAMPERED),
            result,
        )
    }

    @Test
    fun tamperedHeaderIsDetected() {
        // Header is GCM additional authenticated data: changing the stored
        // iteration count must fail, not silently derive a different key.
        val encoded = EncryptedBackup.encrypt(samplePayload(), passphrase, iterations)
        val flat = encoded.replace("\n", "")
        // Base64 chars 8..13 cover the iteration-count bytes; flip one.
        val pos = 10
        val replacement = if (flat[pos] == 'A') 'B' else 'A'
        val tampered = flat.substring(0, pos) + replacement + flat.substring(pos + 1)
        val result = EncryptedBackup.decrypt(tampered, passphrase)
        assertTrue(result is DecryptResult.Failure)
    }

    @Test
    fun secretsAreStrippedFromEntriesAndSections() {
        val payload = BackupPayload(
            mapOf(
                "settings" to mapOf(
                    "theme" to "dark",
                    "apiKey" to "sk-should-never-appear",
                    "api_key" to "sk-also-secret",
                    "authToken" to "tok-secret",
                    "password" to "hunter2",
                    "cookie" to "session=abc",
                    "client_secret" to "shh",
                    "Authorization" to "Bearer xyz",
                    "authorName" to "Mehedi Hasan",
                ),
                "apiKeys" to mapOf("gemini" to "sk-section-secret"),
                "notes" to mapOf("note-1" to "সাধারণ নোট"),
            ),
        )
        val cleaned = EncryptedBackup.sanitize(payload)
        assertEquals(setOf("settings", "notes"), cleaned.sections.keys)
        assertEquals(
            mapOf("theme" to "dark", "authorName" to "Mehedi Hasan"),
            cleaned.sections["settings"],
        )
        assertEquals(mapOf("note-1" to "সাধারণ নোট"), cleaned.sections["notes"])

        // And encrypt() applies the same stripping: the restored backup
        // contains none of the secret values.
        val restored = decryptOk(EncryptedBackup.encrypt(payload, passphrase, iterations))
        assertEquals(cleaned, restored)
        val allValues = restored.sections.values.flatMap { it.values }
        assertFalse(allValues.any { it.contains("secret") || it.contains("sk-") })
    }

    @Test
    fun secretNameDetection() {
        assertTrue(EncryptedBackup.isSecretName("apiKey"))
        assertTrue(EncryptedBackup.isSecretName("API_KEY"))
        assertTrue(EncryptedBackup.isSecretName("refresh-token"))
        assertTrue(EncryptedBackup.isSecretName("sessionCookie"))
        assertTrue(EncryptedBackup.isSecretName("userPassword"))
        assertFalse(EncryptedBackup.isSecretName("authorName"))
        assertFalse(EncryptedBackup.isSecretName("theme"))
        assertFalse(EncryptedBackup.isSecretName("keyboardLayout"))
        assertFalse(EncryptedBackup.isSecretName("noteTitle"))
    }

    @Test
    fun malformedInputFailsCleanly() {
        assertEquals(
            DecryptResult.Failure(FailureReason.MALFORMED),
            EncryptedBackup.decrypt("not a backup!!!", passphrase),
        )
        assertEquals(
            DecryptResult.Failure(FailureReason.MALFORMED),
            EncryptedBackup.decrypt("", passphrase),
        )
        // Valid Base64, but not our magic header.
        assertEquals(
            DecryptResult.Failure(FailureReason.MALFORMED),
            EncryptedBackup.decrypt("aGVsbG8gd29ybGQ=", passphrase),
        )
    }

    @Test
    fun eachEncryptionUsesFreshSaltAndIv() {
        val payload = samplePayload()
        val first = EncryptedBackup.encrypt(payload, passphrase, iterations)
        val second = EncryptedBackup.encrypt(payload, passphrase, iterations)
        assertFalse(first == second)
        assertEquals(payload, decryptOk(first))
        assertEquals(payload, decryptOk(second))
    }

    @Test
    fun weakParametersAreRejected() {
        try {
            EncryptedBackup.encrypt(samplePayload(), passphrase, iterations = 1_000)
            fail("Expected IllegalArgumentException for low iterations")
        } catch (expected: IllegalArgumentException) {
            // expected
        }
        try {
            EncryptedBackup.encrypt(samplePayload(), CharArray(0), iterations)
            fail("Expected IllegalArgumentException for empty passphrase")
        } catch (expected: IllegalArgumentException) {
            // expected
        }
        // Passphrases shorter than the minimum are rejected on encrypt.
        try {
            EncryptedBackup.encrypt(
                samplePayload(),
                "1234567".toCharArray(),
                iterations,
            )
            fail("Expected IllegalArgumentException for short passphrase")
        } catch (expected: IllegalArgumentException) {
            // expected
        }
        // Iteration counts above the cap are rejected on encrypt.
        try {
            EncryptedBackup.encrypt(
                samplePayload(),
                passphrase,
                EncryptedBackup.MAX_ITERATIONS + 1,
            )
            fail("Expected IllegalArgumentException for excessive iterations")
        } catch (expected: IllegalArgumentException) {
            // expected
        }
        assertEquals(600_000, EncryptedBackup.DEFAULT_ITERATIONS)
        assertEquals(8, EncryptedBackup.MIN_PASSPHRASE_LENGTH)
    }

    @Test
    fun secretNameBypassesAreStripped() {
        val bypassNames = listOf(
            "passphrase", "userPassphrase", "pinCode", "otpCode",
            "privateNote", "myPrivate", "jwtValue", "seedPhrase",
            "mnemonicWords", "signingInfo", "signatureValue",
            "userPass", "passCode", "apiEndpoint", "api",
        )
        for (name in bypassNames) {
            assertTrue(name, EncryptedBackup.isSecretName(name))
        }
        // Word matching still keeps innocent names that merely contain
        // a secret word as a substring.
        assertFalse(EncryptedBackup.isSecretName("capitalCity"))
        assertFalse(EncryptedBackup.isSecretName("passageTitle"))
        assertFalse(EncryptedBackup.isSecretName("authorName"))
    }

    @Test
    fun secretShapedValuesAreStrippedFromInnocentKeys() {
        val payload = BackupPayload(
            mapOf(
                "notes" to mapOf(
                    "note-sk" to "config here sk-fakefakefake1234567890 end",
                    "note-google" to "key AIzaFakeFakeFakeFake1234 inside",
                    "note-github" to "token ghp_fakefakefakefake1234 inside",
                    "note-bearer" to "header Bearer fakefakefake1234567890",
                    "note-assignment" to "settings blob apiKey=fakefakefake1234 done",
                    "note-hex" to "data=" + "a1b2c3d4".repeat(8),
                    "note-base64" to "blob=QUJDREVGR0hJSktMTU5PUFFSU1RVVldYWVphYmNkZWZnaGlq",
                    "note-jwt" to "jwt eyJfakefakefake.fakefakefake.fakefakefake end",
                    "note-keep-1" to "সাধারণ নোট, কোনো গোপন কিছু নেই।",
                    "note-keep-2" to "apiKey rotation policy discussed today",
                    "note-keep-3" to "id=abc123",
                ),
            ),
        )
        val cleaned = EncryptedBackup.sanitize(payload)
        assertEquals(
            setOf("note-keep-1", "note-keep-2", "note-keep-3"),
            cleaned.sections["notes"]?.keys,
        )
        // encrypt() applies the same value stripping.
        val restored = decryptOk(EncryptedBackup.encrypt(payload, passphrase, iterations))
        assertEquals(cleaned, restored)
    }

    @Test
    fun oversizedInputsAreRejected() {
        // Decrypt: over the encoded-size cap is malformed, not parsed.
        assertEquals(
            DecryptResult.Failure(FailureReason.MALFORMED),
            EncryptedBackup.decrypt(
                "A".repeat(EncryptedBackup.MAX_ENCODED_CHARS + 1),
                passphrase,
            ),
        )
        // Encrypt: total payload over the cap is rejected up front.
        try {
            EncryptedBackup.encrypt(
                BackupPayload(
                    mapOf(
                        "notes" to mapOf(
                            "big" to "x".repeat(EncryptedBackup.MAX_PAYLOAD_CHARS + 1),
                        ),
                    ),
                ),
                passphrase,
                iterations,
            )
            fail("Expected IllegalArgumentException for oversized payload")
        } catch (expected: IllegalArgumentException) {
            // expected
        }
    }

    @Test
    fun weakOrReshapedHeaderIsRejectedAsMalformed() {
        val encoded = EncryptedBackup.encrypt(samplePayload(), passphrase, iterations)
        val decoder = java.util.Base64.getMimeDecoder()
        val encoder = java.util.Base64.getEncoder()

        // Iterations below the minimum: malformed, not even attempted.
        val lowIterations = decoder.decode(encoded)
        lowIterations[5] = 0
        lowIterations[6] = 0
        lowIterations[7] = 0x03
        lowIterations[8] = 0xE8.toByte() // 1000 iterations
        assertEquals(
            DecryptResult.Failure(FailureReason.MALFORMED),
            EncryptedBackup.decrypt(encoder.encodeToString(lowIterations), passphrase),
        )

        // Salt length is pinned to 16 and IV length to 12.
        val badSalt = decoder.decode(encoded)
        badSalt[9] = 15
        assertEquals(
            DecryptResult.Failure(FailureReason.MALFORMED),
            EncryptedBackup.decrypt(encoder.encodeToString(badSalt), passphrase),
        )
        val badIv = decoder.decode(encoded)
        badIv[26] = 11
        assertEquals(
            DecryptResult.Failure(FailureReason.MALFORMED),
            EncryptedBackup.decrypt(encoder.encodeToString(badIv), passphrase),
        )
    }

    @Test
    fun exportFileNameHasDate() {
        val calendar = Calendar.getInstance(TimeZone.getTimeZone("UTC"))
        calendar.set(2026, Calendar.DECEMBER, 26, 12, 0, 0)
        assertEquals(
            "website-builder-backup-2026-12-26.wbk",
            EncryptedBackup.exportFileName(calendar.time, TimeZone.getTimeZone("UTC")),
        )
    }
}

package com.farid.websitebuilder

import com.farid.websitebuilder.browser.WebViewProfiles
import com.farid.websitebuilder.ui.PrivacyPinCodec
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class PrivacyAndProfileStatsTest {

    @Test
    fun pinValidationAllowsOnlyFourToSixDigits() {
        assertTrue(PrivacyPinCodec.isValidPin("1234"))
        assertTrue(PrivacyPinCodec.isValidPin("00429"))
        assertTrue(PrivacyPinCodec.isValidPin("987654"))
        assertFalse(PrivacyPinCodec.isValidPin(""))
        assertFalse(PrivacyPinCodec.isValidPin("123"))
        assertFalse(PrivacyPinCodec.isValidPin("1234567"))
        assertFalse(PrivacyPinCodec.isValidPin("12ab"))
        assertFalse(PrivacyPinCodec.isValidPin("12 34"))
    }

    @Test
    fun saltedHashVerifiesMatchingPinAndRejectsWrongPin() {
        val salt1 = PrivacyPinCodec.generateSalt()
        val salt2 = PrivacyPinCodec.generateSalt()
        val hash1 = PrivacyPinCodec.hashPin("4829", salt1)
        val hash2 = PrivacyPinCodec.hashPin("4829", salt2)

        assertFalse(hash1.contentEquals(hash2))
        assertTrue(PrivacyPinCodec.verifyPin("4829", salt1, hash1))
        assertFalse(PrivacyPinCodec.verifyPin("4828", salt1, hash1))
        assertFalse(PrivacyPinCodec.verifyPin("4829", salt2, hash1))
        assertFalse(PrivacyPinCodec.verifyPin("12", salt1, hash1))
    }

    @Test
    fun base64RoundTripMatchesBytes() {
        val salt = PrivacyPinCodec.generateSalt()
        val encoded = PrivacyPinCodec.encodeBase64(salt)
        val decoded = PrivacyPinCodec.decodeBase64(encoded)
        assertArrayEquals(salt, decoded)
        assertNotEquals("", encoded)
    }

    @Test
    fun formatBytesProducesHumanReadableUnits() {
        assertTrue(WebViewProfiles.formatBytes(-10L) == "0 B")
        assertTrue(WebViewProfiles.formatBytes(0L) == "0 B")
        assertTrue(WebViewProfiles.formatBytes(512L) == "512 B")
        assertTrue(WebViewProfiles.formatBytes(1_536L) == "1.5 KB")
        assertTrue(WebViewProfiles.formatBytes(2L * 1_024L * 1_024L) == "2.0 MB")
        assertTrue(WebViewProfiles.formatBytes(1_342_177_280L) == "1.25 GB")
    }
}

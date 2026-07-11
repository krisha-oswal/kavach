package `in`.kavach.app.detection

import `in`.kavach.app.domain.ScamStation
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class FingerprintDetectorTest {
    private val detector = FingerprintDetector()

    @Test
    fun ignoresOrdinaryConversation() {
        assertNull(detector.analyze("Hello beta, khana khaya?"))
    }

    @Test
    fun detectsIsolationLanguageCaseInsensitively() {
        val signal = detector.analyze("Sir, this is CBI. DO NOT DISCONNECT the call.")

        assertEquals(ScamStation.ISOLATION, signal?.station)
        assertEquals("digital_arrest", signal?.script)
        assertTrue(signal?.quote?.contains("DO NOT DISCONNECT") == true)
    }

    @Test
    fun multipleKeywordsIncreaseConfidence() {
        val signal = detector.analyze("Do not disconnect and do not tell anyone.")

        assertTrue((signal?.confidence ?: 0.0) > 0.50)
    }
}


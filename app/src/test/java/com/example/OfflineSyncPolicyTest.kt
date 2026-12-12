package com.example

import com.example.data.OfflineSyncPolicy
import com.example.data.ReadingValuePrecision
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class OfflineSyncPolicyTest {
    @Test
    fun `reading values preserve entered precision from zero to two decimals`() {
        assertEquals("128", ReadingValuePrecision.normalizeForSync(128.0, "128"))
        assertEquals("128.0", ReadingValuePrecision.normalizeForSync(128.0, "128.0"))
        assertEquals("128.5", ReadingValuePrecision.normalizeForSync(128.5, "128.5"))
        assertEquals("128.50", ReadingValuePrecision.normalizeForSync(128.5, "128.50"))
        assertEquals("128.52", ReadingValuePrecision.normalizeForSync(128.52, "128.52"))
    }

    @Test
    fun `reading formatter rejects more than two decimals and invalid numbers`() {
        assertEquals(null, ReadingValuePrecision.normalizeForSync(128.123, "128.123"))
        assertEquals(null, ReadingValuePrecision.normalizeForSync(128.0, "128.123"))
        assertEquals(null, ReadingValuePrecision.normalizeForSync(-1.0, "-1"))
        assertEquals(null, ReadingValuePrecision.normalizeForSync(Double.NaN, "NaN"))
        assertEquals("128", ReadingValuePrecision.normalizeForSync(128.0))
        assertEquals("128.52", ReadingValuePrecision.normalizeForSync(128.52))
    }

    @Test
    fun `auth failures abort entire upload batch rather than damaging reading status`() {
        assertTrue(OfflineSyncPolicy.mustAbortBatchAndQuarantine(401))
        assertTrue(OfflineSyncPolicy.mustAbortBatchAndQuarantine(403))
        for (code in listOf(400, 404, 409, 422, 429, 500, 503)) {
            assertFalse("non-auth status $code must not revoke cached scope",
                OfflineSyncPolicy.mustAbortBatchAndQuarantine(code))
        }
    }

    @Test
    fun `network failure remains retryable`() {
        assertEquals("retryable", OfflineSyncPolicy.forNetworkFailure().status)
    }

    @Test
    fun `authentication failure requires technician review`() {
        assertEquals("needs_review", OfflineSyncPolicy.forHttpStatus(401).status)
    }

    @Test
    fun `validation conflict requires technician review`() {
        assertEquals("needs_review", OfflineSyncPolicy.forHttpStatus(409).status)
    }

    @Test
    fun `server duplicate in cycle requires review and retains server code`() {
        val issue = OfflineSyncPolicy.forHttpStatus(409, "READING_ALREADY_EXISTS_IN_CYCLE")
        assertEquals("needs_review", issue.status)
        assertEquals("READING_ALREADY_EXISTS_IN_CYCLE", issue.errorCode)
        assertEquals(true, issue.message.contains("دورة القراءة الحالية"))
    }

    @Test
    fun `only known persisted reading responses confirm sync`() {
        for (status in listOf("draft", "pending_review", "approved", "rejected")) {
            assertTrue(OfflineSyncPolicy.isConfirmedReading(601, status))
        }
        for (status in listOf(null, "", "unknown", "retryable", "success")) {
            assertFalse(OfflineSyncPolicy.isConfirmedReading(601, status))
        }
        assertFalse(OfflineSyncPolicy.isConfirmedReading(0, "pending_review"))
    }

    @Test
    fun `unconfirmed write stays retryable with original diagnostic code`() {
        val issue = OfflineSyncPolicy.forHttpStatus(503, "READING_OUTCOME_UNCONFIRMED")
        assertEquals("retryable", issue.status)
        assertEquals("READING_OUTCOME_UNCONFIRMED", issue.errorCode)
        assertFalse(OfflineSyncPolicy.mustAbortBatchAndQuarantine(503))
    }

    @Test
    fun `server failure remains retryable`() {
        assertEquals("retryable", OfflineSyncPolicy.forHttpStatus(503).status)
    }
}

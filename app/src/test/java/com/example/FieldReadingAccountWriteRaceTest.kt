package com.example

import android.content.Context
import android.util.Base64
import androidx.room.Room
import androidx.test.core.app.ApplicationProvider
import com.example.data.CycleDateRange
import com.example.data.FieldReadingDatabase
import com.example.data.PendingReadingEntity
import com.example.data.SubscriberEntity
import com.example.data.ReadingCycleType
import com.example.data.api.MobileSessionResponse
import com.example.data.api.MobileSessionStore
import com.example.data.api.MobileUser
import com.example.data.repository.FieldReadingRepository
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.async
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.sync.Mutex
import org.junit.After
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner

/**
 * Pure Robolectric / Room regression: queued writes must recheck identity AFTER
 * waiting for the same lock used by login, logout and Delta refresh.
 * No HTTP, production data or Android device is involved.
 */
@RunWith(RobolectricTestRunner::class)
class FieldReadingAccountWriteRaceTest {
    private val context = ApplicationProvider.getApplicationContext<Context>()
    private val db = Room.inMemoryDatabaseBuilder(context, FieldReadingDatabase::class.java)
        .allowMainThreadQueries().build()
    private val store = MobileSessionStore(context)
    private val prefs = context.getSharedPreferences("field_reading_prefs", Context.MODE_PRIVATE)
    private val scope = "1:2:7"

    // Existing private process-wide mutex: reflection is confined to this regression test.
    // Never replace it with a test-only mutex; that would not test the production lock.
    private fun accountMutex(): Mutex {
        val field = FieldReadingRepository::class.java.declaredFields
            .single { it.name == "accountScopeMutex" }
        field.isAccessible = true
        return field.get(null) as Mutex
    }

    private fun authorize(subscriptionEndsAt: String = "2099-01-01T00:00:00Z") {
        store.clear()
        prefs.edit().clear().commit()
        val payload = """{"tenantId":1,"sessionId":99,"sub":"2"}"""
        val encoded = Base64.encodeToString(payload.toByteArray(), Base64.URL_SAFE or Base64.NO_WRAP or Base64.NO_PADDING)
        val token = "test.$encoded.signature"
        store.save(MobileSessionResponse(
            accessToken = token,
            refreshToken = "test-refresh",
            expiresIn = 3600,
            user = MobileUser(2, "Tester", "field", 1, listOf(7),
                subscriptionEndsAt)
        ))
        prefs.edit().putLong("profile_user_id", 2).putLong("profile_tenant_id", 1)
            .putLong("active_branch_id", 7).putString("subscriber_cache_scope", scope)
            .commit()
    }

    @After fun close() {
        store.clear()
        prefs.edit().clear().commit()
        db.close()
    }

    @Test fun pendingPaymentCannotBeInsertedAfterSessionRevokedWhileWaitingForAccountLock() = runBlocking {
        authorize()
        val repo = FieldReadingRepository(context, db.dao(), store)
        // Keep all non-session preconditions valid: a missing subscriber
        // would otherwise make this regression pass even without rechecking.
        db.dao().insertSubscribers(listOf(SubscriberEntity(
            id = "15", refNumber = "S15", name = "Local", phone = "", address = "",
            branchId = "7", lastReading = 5.0, lastReadingDate = "", balance = 0.0
        )))
        val lock = accountMutex()
        lock.lock()
        try {
            val attempted = async(start = CoroutineStart.UNDISPATCHED) {
                repo.savePayment("15", 21.5, "CASH", "offline")
            }
            assertFalse(attempted.isCompleted)
            store.clear() // Simulates credential revocation/account rotation while queued.
            lock.unlock()
            assertFalse(attempted.await())
            assertEquals(0, db.dao().getPendingPaymentsWithStatus("pending").size)
        } finally {
            if (lock.isLocked) lock.unlock()
        }
        // Positive control: the identical intent is valid with a valid session.
        authorize()
        assertTrue(repo.savePayment("15", 21.5, "CASH", "offline"))
        assertEquals(1, db.dao().getPendingPaymentsWithStatus("pending").size)
    }

    @Test fun localPaymentRequiresFinitePositiveAmountAndCachedSubscriberInCurrentBranch() = runBlocking {
        authorize()
        val repo = FieldReadingRepository(context, db.dao(), store)
        val row = SubscriberEntity(
            id = "15", refNumber = "S15", name = "Local", phone = "", address = "",
            branchId = "7", lastReading = 5.0, lastReadingDate = "", balance = 0.0
        )
        assertFalse(repo.savePayment("15", 21.5, "CASH", "offline"))
        db.dao().insertSubscribers(listOf(row.copy(branchId = "8")))
        assertFalse(repo.savePayment("15", 21.5, "CASH", "offline"))
        db.dao().insertSubscribers(listOf(row))
        for (amount in listOf(0.0, -1.0, Double.NaN, Double.POSITIVE_INFINITY, Double.NEGATIVE_INFINITY)) {
            assertFalse(repo.savePayment("15", amount, "CASH", "offline"))
        }
        assertEquals(0, db.dao().getPendingPaymentsWithStatus("pending").size)
        assertTrue(repo.savePayment("15", 21.5, "CASH", "offline"))
        assertEquals(1, db.dao().getPendingPaymentsWithStatus("pending").size)
    }

    @Test fun expiredSubscriptionDoesNotCreateNewPaymentAndPreservesExistingIntent() = runBlocking {
        authorize()
        val repo = FieldReadingRepository(context, db.dao(), store)
        db.dao().insertSubscribers(listOf(SubscriberEntity(
            id = "15", refNumber = "S15", name = "Local", phone = "", address = "",
            branchId = "7", lastReading = 5.0, lastReadingDate = "", balance = 0.0
        )))
        val firstKey = java.util.UUID.randomUUID().toString()
        val nextKey = java.util.UUID.randomUUID().toString()
        assertTrue(repo.savePayment("15", 21.5, "CASH", "receipt", firstKey))
        val original = db.dao().paymentsForReference(firstKey).single()
        authorize("2000-01-01T00:00:00Z")
        assertFalse(repo.isSubscriptionValidOffline())
        assertFalse(repo.savePayment("15", 35.0, "BANK", "next", nextKey))
        assertEquals(original, db.dao().paymentsForReference(firstKey).single())
        assertTrue(db.dao().paymentsForReference(nextKey).isEmpty())
        assertEquals(1, db.dao().anyPaymentCount())
        authorize()
        assertTrue(repo.isSubscriptionValidOffline())
        assertTrue(repo.savePayment("15", 21.5, "CASH", "receipt", firstKey))
        assertEquals(original, db.dao().paymentsForReference(firstKey).single())
        assertTrue(repo.savePayment("15", 35.0, "BANK", "next", nextKey))
        assertEquals(2, db.dao().anyPaymentCount())
    }

    @Test fun identicalPaymentIntentReplaysLocallyWithoutDuplicatingOrChangingPayload() = runBlocking {
        authorize()
        val repo = FieldReadingRepository(context, db.dao(), store)
        val row = SubscriberEntity(
            id = "15", refNumber = "S15", name = "Local", phone = "", address = "",
            branchId = "7", lastReading = 5.0, lastReadingDate = "", balance = 0.0
        )
        db.dao().insertSubscribers(listOf(row, row.copy(id = "16", refNumber = "S16")))
        val key = java.util.UUID.randomUUID().toString()
        val first = async { repo.savePayment("15", 21.5, "CASH", "receipt", key) }
        val second = async { repo.savePayment("15", 21.5, "CASH", "receipt", key) }
        assertTrue(first.await())
        assertTrue(second.await())
        assertFalse(repo.savePayment("15", 22.0, "CASH", "receipt", key))
        assertFalse(repo.savePayment("15", 21.5, "BANK", "receipt", key))
        assertFalse(repo.savePayment("15", 21.5, "CASH", "changed", key))
        assertFalse(repo.savePayment("16", 21.5, "CASH", "receipt", key))
        assertFalse(repo.savePayment("15", 21.5, "OTHER", "receipt"))
        val original = db.dao().paymentsForReference(key).single()
        assertEquals("pending", original.status)
        assertEquals(21.5, original.amount, 0.0)
        assertEquals("CASH", original.paymentMethod)
        assertEquals("receipt", original.notes)
        assertEquals(1, db.dao().anyPaymentCount())
        assertTrue(repo.savePayment("15", 21.5, "CASH", "receipt"))
        assertEquals(2, db.dao().anyPaymentCount())
    }

    @Test fun staleSubscriberCycleAndStaleScreenRangeCannotCreateReading() = runBlocking {
        authorize()
        val repo = FieldReadingRepository(context, db.dao(), store)
        val now = System.currentTimeMillis()
        val start = now - 86_400_000L
        val end = now + 86_400_000L
        val current = CycleDateRange(ReadingCycleType.MONTHLY, start, end, "test", "test", cycleKey = "cycle-current")
        prefs.edit().putString("server_cycle_key", "cycle-current")
            .putLong("server_cycle_start", start).putLong("server_cycle_end", end)
            .putString("reading_cycle_type", "MONTHLY").commit()
        val row = SubscriberEntity(
            id = "15", refNumber = "S15", name = "Local", phone = "", address = "",
            branchId = "7", lastReading = 5.0, lastReadingDate = "", balance = 0.0,
            currentCycleKey = "cycle-old"
        )
        db.dao().insertSubscribers(listOf(row))
        suspend fun save(range: CycleDateRange) = repo.saveReading(
            "15", 9.0, "", 0.0, 0.0, null, false, range
        )
        assertTrue(save(current).isFailure)
        assertEquals(0, db.dao().anyReadingCount())
        db.dao().insertSubscribers(listOf(row.copy(currentCycleKey = "cycle-current", branchId = "8")))
        assertTrue(save(current).isFailure)
        assertEquals(0, db.dao().anyReadingCount())
        db.dao().insertSubscribers(listOf(row.copy(currentCycleKey = "cycle-current")))
        assertTrue(save(current.copy(cycleKey = "cycle-old")).isFailure)
        assertTrue(save(current.copy(endMillis = end + 60_000L)).isFailure)
        assertEquals(0, db.dao().anyReadingCount())
        // Even if the summary flag is false, the existing latest reading
        // within the authoritative cycle is already shown as read in the UI.
        val existingDate = com.example.data.ReadingCycleCalculator.formatReadingMinute(now, current.timeZoneId)
        db.dao().insertSubscribers(listOf(row.copy(currentCycleKey = "cycle-current", lastReadingDate = existingDate)))
        assertTrue(save(current).isFailure)
        assertEquals(0, db.dao().anyReadingCount())
        db.dao().insertSubscribers(listOf(row.copy(currentCycleKey = "cycle-current", hasReadingInCurrentCycle = true)))
        assertTrue(save(current).isFailure)
        assertEquals(0, db.dao().anyReadingCount())
        db.dao().insertSubscribers(listOf(row.copy(currentCycleKey = "cycle-current")))
        assertTrue(save(current).isSuccess)
        assertEquals("cycle-current", db.dao().getPendingReadingsWithStatus("pending").single().readingCycleKey)
        assertTrue(save(current).isFailure)
        assertEquals(1, db.dao().anyReadingCount())
    }

    @Test fun priorCycleReadingDoesNotBlockNewCycleAndDuplicatesStaySubscriberScoped() = runBlocking {
        authorize()
        val repo = FieldReadingRepository(context, db.dao(), store)
        val now = System.currentTimeMillis()
        val start = now - 86_400_000L
        val end = now + 86_400_000L
        val current = CycleDateRange(ReadingCycleType.MONTHLY, start, end, "test", "test", cycleKey = "cycle-current")
        prefs.edit().putString("server_cycle_key", "cycle-current")
            .putLong("server_cycle_start", start).putLong("server_cycle_end", end)
            .putString("reading_cycle_type", "MONTHLY").commit()
        val row = SubscriberEntity(
            id = "15", refNumber = "S15", name = "First", phone = "", address = "",
            branchId = "7", lastReading = 5.0, lastReadingDate = "", balance = 0.0,
            currentCycleKey = "cycle-current"
        )
        db.dao().insertSubscribers(listOf(row, row.copy(id = "16", refNumber = "S16", name = "Second")))
        val priorDate = com.example.data.ReadingCycleCalculator.formatReadingMinute(
            start - 86_400_000L, current.timeZoneId
        )
        db.dao().insertPendingReading(PendingReadingEntity(
            subscriberId = "15", currentReading = 5.0, readingDate = priorDate,
            notes = "", latitude = 0.0, longitude = 0.0, photoPath = null,
            status = "retryable", clientReferenceId = "prior-cycle-reference",
            readingCycleKey = "cycle-previous"
        ))
        suspend fun save(id: String, value: Double = 9.0, reset: Boolean = false) =
            repo.saveReading(id, value, "", 0.0, 0.0, null, reset, current)
        assertTrue(save("15", 4.0).isFailure)
        assertEquals(1, db.dao().anyReadingCount())
        assertTrue(save("15").isSuccess)
        assertTrue(save("15", 10.0).isFailure)
        assertTrue(save("16", 2.0, true).isSuccess)
        assertTrue(save("16", 3.0, true).isFailure)
        val pending = db.dao().getPendingReadingsWithStatus("pending")
        assertEquals(2, pending.size)
        assertEquals(setOf("15", "16"), pending.map { it.subscriberId }.toSet())
        assertTrue(pending.all { it.readingCycleKey == "cycle-current" })
        assertEquals("prior-cycle-reference", db.dao().getPendingReadingsWithStatus("retryable").single().clientReferenceId)
        assertEquals(3, db.dao().anyReadingCount())
    }

    @Test fun pendingReadingCannotBeInsertedAfterSessionRevokedWhileWaitingForAccountLock() = runBlocking {
        authorize()
        val repo = FieldReadingRepository(context, db.dao(), store)
        val now = System.currentTimeMillis()
        val start = now - 86_400_000L
        val end = now + 86_400_000L
        val current = CycleDateRange(ReadingCycleType.MONTHLY, start, end, "test", "test", cycleKey = "cycle-test")
        fun configureCycle() {
            prefs.edit().putString("server_cycle_key", "cycle-test")
                .putLong("server_cycle_start", start).putLong("server_cycle_end", end)
                .putString("reading_cycle_type", "MONTHLY").commit()
        }
        configureCycle()
        db.dao().insertSubscribers(listOf(SubscriberEntity(
            id = "16", refNumber = "S16", name = "Local", phone = "", address = "",
            branchId = "7", lastReading = 5.0, lastReadingDate = "", balance = 0.0,
            currentCycleKey = "cycle-test"
        )))
        val originalKey = "original-outbox-reference"
        db.dao().insertPendingReading(PendingReadingEntity(
            subscriberId = "15", currentReading = 5.0, readingDate = "2026-11-01 12:00",
            notes = "", latitude = 0.0, longitude = 0.0, photoPath = null,
            status = "retryable", clientReferenceId = originalKey
        ))
        val lock = accountMutex()
        lock.lock()
        try {
            val attempted = async(start = CoroutineStart.UNDISPATCHED) {
                repo.saveReading(
                    subscriberId = "16", currentReading = 9.0, notes = "",
                    latitude = 0.0, longitude = 0.0, photoPath = null,
                    isReadingReset = false,
                    cycleRange = current
                )
            }
            assertFalse(attempted.isCompleted)
            store.clear()
            lock.unlock()
            assertTrue(attempted.await().isFailure)
            val existing = db.dao().getPendingReadingsWithStatus("retryable")
            assertEquals(1, existing.size)
            assertEquals(originalKey, existing.single().clientReferenceId)
            assertEquals(0, db.dao().getPendingReadingsWithStatus("pending").size)
        } finally {
            if (lock.isLocked) lock.unlock()
        }
        authorize()
        configureCycle()
        assertTrue(repo.saveReading("16", 9.0, "", 0.0, 0.0, null, false, current).isSuccess)
        assertEquals("cycle-test", db.dao().getPendingReadingsWithStatus("pending").single().readingCycleKey)
        assertEquals(originalKey, db.dao().getPendingReadingsWithStatus("retryable").single().clientReferenceId)
    }
}

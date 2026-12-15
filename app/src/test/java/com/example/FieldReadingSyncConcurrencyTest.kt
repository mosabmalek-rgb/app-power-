package com.example

import android.content.Context
import android.util.Base64
import androidx.room.Room
import androidx.test.core.app.ApplicationProvider
import com.example.data.FieldReadingDatabase
import com.example.data.SubscriberCacheTrust
import com.example.data.SubscriberEntity
import com.example.data.PendingPaymentEntity
import com.example.data.PendingReadingEntity
import com.example.data.api.FieldReadingApi
import com.example.data.api.MobileSubscribersResponse
import com.example.data.api.MobileMeResponse
import com.example.data.api.MobileReadingCycleBoundsDto
import com.example.data.api.MobileReadingCycleConfigDto
import com.example.data.api.MobileReadingCycleResponse
import com.example.data.api.MobileReadingRequest
import com.example.data.api.MobileReadingResponse
import com.example.data.api.MobileSessionResponse
import com.example.data.api.MobileSessionStore
import com.example.data.api.MobileSubscriberDeltaResponse
import com.example.data.api.MobileSubscriberDto
import com.example.data.api.MobileSyncEventResponse
import com.example.data.api.MobileSyncEventRequest
import com.example.data.api.MobileUser
import com.example.data.repository.FieldReadingRepository
import java.lang.reflect.Proxy
import java.util.concurrent.atomic.AtomicInteger
import java.util.TimeZone
import kotlin.coroutines.Continuation
import kotlin.coroutines.intrinsics.COROUTINE_SUSPENDED
import kotlin.coroutines.startCoroutine
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.async
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.withTimeout
import org.junit.After
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import retrofit2.HttpException
import retrofit2.Response
import okhttp3.ResponseBody.Companion.toResponseBody

/**
 * Local-only integration against the REAL repository + Room, with a synthetic
 * suspend Retrofit interface. Two repository instances simulate UI and Worker.
 * No emulator, hosted HTTP, SMS or payments are invoked.
 */
@RunWith(RobolectricTestRunner::class)
class FieldReadingSyncConcurrencyTest {
    private val context = ApplicationProvider.getApplicationContext<Context>()
    private val db = Room.inMemoryDatabaseBuilder(context, FieldReadingDatabase::class.java)
        .allowMainThreadQueries().build()
    private val prefs = context.getSharedPreferences("field_reading_prefs", Context.MODE_PRIVATE)
    private val store = MobileSessionStore(context)
    private val user = MobileUser(
        2L, "Synthetic technician", "field", 1L, listOf(7L),
        "2099-01-01T00:00:00Z"
    )
    private val operationKey = "stable-reading-operation-key"
    private val calls = AtomicInteger(0)
    private val deltaCalls = AtomicInteger(0)
    private val seenUpload = CompletableDeferred<MobileReadingRequest>()
    private val heldAck = CompletableDeferred<MobileReadingResponse>()
    private val seenCycleRequest = CompletableDeferred<Unit>()
    private val releaseCycleResponse = CompletableDeferred<Unit>()
    @Volatile private var holdCycleResponse = false
    @Volatile private var replyImmediatelyAfterFirst = false
    @Volatile private var scriptedReadingReply: ((MobileReadingRequest) -> MobileReadingResponse)? = null
    @Volatile private var failDelta = false
    @Volatile private var confirmSyncEvent = true
    @Volatile private var revokeSyncEvent = false
    private val postedSyncEvents = java.util.Collections.synchronizedList(mutableListOf<MobileSyncEventRequest>())
    @Volatile private var legacyOnlyServer = false
    @Volatile private var legacyBreakSecondPage = false
    @Volatile private var legacyDuplicateId = false
    private val legacyCalls = AtomicInteger(0)
    @Volatile private var revokeDelta = false
    @Volatile private var profileNoBranches = false
    @Volatile private var profileForeignIdentity = false
    @Volatile private var profileMovedBranch = false
    private val postedKeys = java.util.Collections.synchronizedList(mutableListOf<String>())
    private val postedReadingAt = java.util.Collections.synchronizedList(mutableListOf<String>())

    private fun authenticate() {
        store.clear()
        prefs.edit().clear().commit()
        val json = """{"tenantId":1,"sessionId":99,"sub":"2"}"""
        val payload = Base64.encodeToString(
            json.toByteArray(), Base64.URL_SAFE or Base64.NO_WRAP or Base64.NO_PADDING
        )
        store.save(MobileSessionResponse("fake.$payload.signature", "fake-refresh", 3600L, user))
        prefs.edit().putLong("profile_user_id", 2L).putLong("profile_tenant_id", 1L)
            .putLong("active_branch_id", 7L)
            .putString("subscriber_cache_scope", "1:2:7").commit()
    }

    private fun fakeApi(): FieldReadingApi = Proxy.newProxyInstance(
        FieldReadingApi::class.java.classLoader,
        arrayOf(FieldReadingApi::class.java)
    ) { proxy, method, args ->
        when (method.name) {
            "createReading" -> {
                val request = args!![0] as MobileReadingRequest
                postedKeys += request.clientOperationId
                postedReadingAt += request.readingAt
                val attempt = calls.incrementAndGet()
                seenUpload.complete(request)
                val scripted = scriptedReadingReply
                if (scripted != null) {
                    scripted(request)
                } else if (attempt == 1) {
                    // Suspend without blocking an Android/Coroutine thread.
                    // This continuation belongs to the original Retrofit suspend call.
                    @Suppress("UNCHECKED_CAST")
                    val continuation = args.last() as Continuation<MobileReadingResponse>
                    val waitForAck: suspend () -> MobileReadingResponse = { heldAck.await() }
                    waitForAck.startCoroutine(continuation)
                    COROUTINE_SUSPENDED
                } else {
                    check(replyImmediatelyAfterFirst) { "Duplicate concurrent reading upload" }
                    MobileReadingResponse(100L, "pending_review", null, true)
                }
            }
            "getProfile" -> MobileMeResponse(
                when {
                    profileForeignIdentity -> user.copy(tenantId = 99L)
                    profileNoBranches -> user.copy(branchIds = emptyList())
                    profileMovedBranch -> user.copy(branchIds = listOf(8L))
                    else -> user
                }
            )
            "getReadingCycle" -> {
                val response = MobileReadingCycleResponse(
                    MobileReadingCycleConfigDto("MONTHLY", 1, 1, "Asia/Gaza"),
                    MobileReadingCycleBoundsDto(
                        "cycle-1", "2026-11-01T00:00:00Z",
                        "2026-12-01T00:00:00Z", "November"
                    )
                )
                if (holdCycleResponse) {
                    @Suppress("UNCHECKED_CAST")
                    val continuation = args!!.last() as Continuation<MobileReadingCycleResponse>
                    val waitForCycle: suspend () -> MobileReadingCycleResponse = {
                        seenCycleRequest.complete(Unit)
                        releaseCycleResponse.await()
                        response
                    }
                    waitForCycle.startCoroutine(continuation)
                    COROUTINE_SUSPENDED
                } else response
            }
            "getSubscribersDelta" -> {
                if (legacyOnlyServer) {
                    throw HttpException(Response.error<Any>(
                        404, """{"error":{"code":"NOT_FOUND"}}""".toResponseBody()
                    ))
                }
                if (revokeDelta) {
                    throw HttpException(Response.error<Any>(
                        403, """{"error":{"code":"BRANCH_ACCESS_DENIED"}}""".toResponseBody()
                    ))
                }
                if (failDelta) throw java.io.IOException("synthetic Delta outage")
                val number = deltaCalls.incrementAndGet()
                val bootstrap = args!![3] == "true"
                MobileSubscriberDeltaResponse(
                    tenantId = 1L, userId = 2L, branchId = 7L,
                    mode = if (bootstrap) "bootstrap" else "delta",
                    scopeVersion = "a".repeat(64),
                    currentCycle = MobileReadingCycleBoundsDto(
                        "cycle-1", "2026-11-01T00:00:00Z",
                        "2026-12-01T00:00:00Z", "November"
                    ),
                    upserts = if (bootstrap) listOf(
                        MobileSubscriberDto(15L, "S15", "Synthetic subscriber", "", null,
                            7L, "5", null)
                    ) else emptyList(),
                    deletes = emptyList(), nextCursor = "cursor-$number",
                    hasMore = false, requiresBootstrap = false,
                    serverTime = "2026-11-23T00:00:00Z",
                    transferredCount = if (bootstrap) 1 else 0
                )
            }
            "getSubscribers" -> {
                val n = legacyCalls.incrementAndGet()
                if (legacyBreakSecondPage && n == 2) {
                    throw java.io.IOException("Synthetic legacy page failure")
                }
                val subId = if (legacyDuplicateId) 15L else 14L + n
                MobileSubscribersResponse(
                    items = listOf(MobileSubscriberDto(
                        subId, "S" + subId, "Legacy " + n, "", null, 7L, "5", null
                    )),
                    nextCursor = if (n == 1) "legacy-next" else null
                )
            }
            "createSyncEvent" -> {
                postedSyncEvents += args!![0] as MobileSyncEventRequest
                if (revokeSyncEvent) throw HttpException(Response.error<Any>(
                    403, """{"error":{"code":"BRANCH_ACCESS_DENIED"}}""".toResponseBody()
                ))
                MobileSyncEventResponse(if (confirmSyncEvent) 501L else 0L, confirmSyncEvent)
            }
            "logout" -> Unit
            "toString" -> "Synthetic mobile API"
            "hashCode" -> System.identityHashCode(proxy)
            "equals" -> proxy === args?.firstOrNull()
            else -> error("Unexpected API call: ${method.name}")
        }
    } as FieldReadingApi

    private fun repository(api: FieldReadingApi): FieldReadingRepository {
        val repo = FieldReadingRepository(context, db.dao(), store)
        val field = FieldReadingRepository::class.java.getDeclaredField("api")
        field.isAccessible = true
        field.set(repo, api)
        return repo
    }

    private suspend fun seedPendingReading() {
        db.dao().insertPendingReading(PendingReadingEntity(
            subscriberId = "15", currentReading = 5.0,
            readingDate = "2026-11-23 12:00", notes = "",
            latitude = 0.0, longitude = 0.0, photoPath = null,
            status = "pending", clientReferenceId = operationKey,
            readingValueText = "5.0", readingCycleKey = "cycle-1"
        ))
    }

    @Test fun finalSyncEventAuthorizationDenialQuarantinesCacheAndPreservesOutbox() = runBlocking {
        authenticate()
        revokeSyncEvent = true
        val repo = repository(fakeApi())
        val result = withTimeout(15000) { repo.syncAllData { _, _ -> } }
        assertTrue(result.isFailure)
        assertTrue(SubscriberCacheTrust(prefs).isQuarantined())
        assertTrue(repo.subscribersFlow.first().isEmpty())
        assertEquals(postedSyncEvents.single().eventKey, db.dao().getPendingSyncEvents().single().eventKey)
        assertEquals(0, calls.get())
    }

    @Test fun ambiguousSyncEventAcknowledgementKeepsOriginalEventForReplay() = runBlocking {
        authenticate()
        confirmSyncEvent = false
        val repo = repository(fakeApi())
        withTimeout(15000) { repo.syncAllData { _, _ -> } }.getOrThrow()
        val pending = db.dao().getPendingSyncEvents().single()
        assertEquals(pending.eventKey, postedSyncEvents.single().eventKey)
        confirmSyncEvent = true
        withTimeout(15000) { repo.syncAllData { _, _ -> } }.getOrThrow()
        assertEquals(0, db.dao().getPendingSyncEvents().size)
        assertEquals(postedSyncEvents[0], postedSyncEvents[1])
        assertEquals(0, calls.get())
    }

    @Test fun pendingDiagnosticFailureDoesNotBlockReadingUpload() = runBlocking {
        authenticate()
        confirmSyncEvent = false
        val repo = repository(fakeApi())
        withTimeout(15000) { repo.syncAllData { _, _ -> } }.getOrThrow()
        val originalEvent = db.dao().getPendingSyncEvents().single()
        seedPendingReading()
        scriptedReadingReply = { MobileReadingResponse(100L, "pending_review", null, true) }
        val summary = withTimeout(15000) { repo.syncAllData { _, _ -> } }.getOrThrow()
        assertEquals(1, summary.synced)
        assertEquals(1, calls.get())
        assertEquals(listOf(operationKey), postedKeys.toList())
        assertTrue(db.dao().getPendingSyncEvents().any { it.eventKey == originalEvent.eventKey })
        assertTrue(postedSyncEvents.filter { it.eventKey == originalEvent.eventKey }.all { it == postedSyncEvents.first() })
        confirmSyncEvent = true
        withTimeout(15000) { repo.syncAllData { _, _ -> } }.getOrThrow()
        assertTrue(db.dao().getPendingSyncEvents().isEmpty())
        assertEquals(1, calls.get())
    }

    @Test fun readingSyncReportsOutstandingPaymentsWithoutChangingTheirStatus() = runBlocking {
        authenticate()
        val pending = PendingPaymentEntity(
            subscriberId = "15", amount = 21.5, paymentMethod = "CASH",
            notes = "local payment", status = "pending", clientReferenceId = "pending-payment-reference"
        )
        db.dao().insertPendingPayment(pending)
        db.dao().insertPendingPayment(pending.copy(status = "failed", clientReferenceId = "failed-payment-reference"))
        db.dao().insertPendingPayment(pending.copy(status = "synced", clientReferenceId = "synced-payment-reference"))
        val result = withTimeout(15000) { repository(fakeApi()).syncAllData { _, _ -> } }
        val summary = result.getOrThrow()
        assertEquals(0, summary.synced)
        assertEquals(2, summary.outstandingPayments)
        assertTrue(summary.message().contains("2"))
        assertTrue(summary.message().contains("للمراجعة الإدارية فقط"))
        assertEquals(3, db.dao().anyPaymentCount())
        assertEquals("pending-payment-reference", db.dao().getPendingPaymentsWithStatus("pending").single().clientReferenceId)
        assertEquals("failed-payment-reference", db.dao().getPendingPaymentsWithStatus("failed").single().clientReferenceId)
        assertEquals("synced-payment-reference", db.dao().getPendingPaymentsWithStatus("synced").single().clientReferenceId)
        assertEquals(0, calls.get())
    }

    // Exercise the production Room query and @Transaction, not a mock DAO.
    @Test fun legacyFinalMinuteBlocksDuplicateInRoom() = runBlocking {
        val dao = db.dao()
        val cycle = com.example.data.ReadingCycleCalculator.fromServerBounds(
            com.example.data.ReadingCycleType.MONTHLY, "cycle-test",
            "2026-12-07T08:09:00Z", "2026-12-07T08:10:30.000001Z", "test", "UTC"
        )!!
        val (start, end) = com.example.data.ReadingCycleCalculator.legacyDuplicateSearchBounds(cycle)
        assertEquals("2026-12-07 08:09", start)
        assertEquals("2026-12-07 08:11", end)
        fun reading(subscriber: String, date: String, key: String?, status: String = "pending") =
            PendingReadingEntity(subscriberId = subscriber, currentReading = 5.0,
                readingDate = date, notes = "", latitude = 0.0, longitude = 0.0,
                photoPath = null, status = status, readingCycleKey = key)
        // Existing local readings must block regardless of sync status.
        for (status in listOf("pending", "syncing", "retryable", "needs_review", "synced")) {
            val id = "legacy-$status"
            val original = reading(id, "2026-12-07 08:10", null, status)
            dao.insertPendingReading(original)
            assertFalse(status, dao.insertPendingReadingIfNoReadingInCycle(
                reading(id, "2026-12-07 08:09", "cycle-test"), "cycle-test", start, end))
            val remaining = dao.getReadingsForSubscriber(id)
            assertEquals(1, remaining.size)
            assertEquals(original.clientReferenceId, remaining.single().clientReferenceId)
            assertEquals(status, remaining.single().status)
        }
        // Adjacent cycle or another subscriber does not block a valid insert.
        dao.insertPendingReading(reading("adjacent", "2026-12-07 08:11", null))
        dao.insertPendingReading(reading("adjacent", "2026-12-07 08:10", "other-cycle"))
        assertTrue(dao.insertPendingReadingIfNoReadingInCycle(
            reading("adjacent", "2026-12-07 08:10", "cycle-test"), "cycle-test", start, end))
        assertEquals(3, dao.getReadingsForSubscriber("adjacent").size)
        assertTrue(dao.insertPendingReadingIfNoReadingInCycle(
            reading("unrelated", "2026-12-07 08:10", "cycle-test"), "cycle-test", start, end))
    }

    @Test fun competingRoomTransactionsAllowOnlyOneReadingPerCycle() = runBlocking {
        val dao = db.dao()
        val first = PendingReadingEntity(subscriberId = "race", currentReading = 5.0,
            readingDate = "2026-12-07 08:10", notes = "", latitude = 0.0, longitude = 0.0,
            photoPath = null, status = "pending", readingCycleKey = "cycle-test")
        val second = first.copy(currentReading = 6.0, clientReferenceId = "second-operation")
        val start = "2026-12-07 08:09"
        val end = "2026-12-07 08:11"
        val gate = CompletableDeferred<Unit>()
        val a = async(kotlinx.coroutines.Dispatchers.Default) {
            gate.await()
            dao.insertPendingReadingIfNoReadingInCycle(first, "cycle-test", start, end)
        }
        val b = async(kotlinx.coroutines.Dispatchers.Default) {
            gate.await()
            dao.insertPendingReadingIfNoReadingInCycle(second, "cycle-test", start, end)
        }
        gate.complete(Unit)
        val results = withTimeout(15000) { listOf(a.await(), b.await()) }
        assertEquals(1, results.count { it })
        val saved = dao.getReadingsForSubscriber("race").single()
        assertEquals(if (results[0]) first.clientReferenceId else second.clientReferenceId, saved.clientReferenceId)
    }

    @After fun close() {
        heldAck.complete(MobileReadingResponse(100L, "pending_review", null, false))
        store.clear()
        prefs.edit().clear().commit()
        db.close()
    }

    @Test fun uiAndWorkerUploadsAreSerializedAndOnlyOneReadingIsPosted() = runBlocking {
        authenticate()
        seedPendingReading()
        val api = fakeApi()
        val ui = repository(api)
        val worker = repository(api)

        val manual = async { ui.syncAllData { _, _ -> } }
        withTimeout(10000) { seenUpload.await() }
        assertEquals("syncing", db.dao().getPendingReadingsWithStatus("syncing").single().status)
        val periodic = async(start = CoroutineStart.UNDISPATCHED) {
            worker.syncAllData { _, _ -> }
        }
        assertFalse("worker must wait behind manual upload", periodic.isCompleted)
        assertEquals(1, calls.get())

        heldAck.complete(MobileReadingResponse(100L, "pending_review", null, false))
        assertTrue(withTimeout(15000) { manual.await() }.isSuccess)
        val result = withTimeout(15000) { periodic.await() }
        assertTrue(result.isSuccess)
        assertEquals("no duplicate HTTP posts", 1, calls.get())
        assertEquals(listOf(operationKey), postedKeys.toList())
        assertEquals(0, db.dao().anyReadingCount())
        assertEquals("Worker still polls Delta with an empty outbox", 2, deltaCalls.get())
    }

    @Test fun mixedReadingBatchRetriesOnlyTransientFailureAndKeepsReviewBacklogVisible() = runBlocking {
        authenticate()
        val dao = db.dao()
        val accepted = "mixed-accepted"
        val retry = "mixed-retry"
        val conflict = "mixed-conflict"
        val prior = "mixed-prior-review"
        val instant = "2026-11-23T10:00:00.000Z"
        for ((index, key) in listOf(accepted, retry, conflict, prior).withIndex()) {
            dao.insertPendingReading(PendingReadingEntity(
                subscriberId = (15 + index).toString(), currentReading = 5.0,
                readingDate = "2026-11-23 12:00", notes = "", latitude = 0.0, longitude = 0.0,
                photoPath = null, status = if (key == prior) "needs_review" else "pending",
                clientReferenceId = key, readingValueText = "5.0", readingCycleKey = "cycle-1",
                readingAtUtc = instant
            ))
        }
        scriptedReadingReply = { request ->
            when (request.clientOperationId) {
                accepted -> MobileReadingResponse(100L, "pending_review", null, false)
                retry -> throw java.io.IOException("synthetic temporary outage")
                conflict -> throw HttpException(Response.error<Any>(
                    409, """{"error":{"code":"READING_ALREADY_EXISTS_IN_CYCLE","message":"Synthetic duplicate"}}""".toResponseBody()))
                else -> error("Unexpected reading")
            }
        }
        val repo = repository(fakeApi())
        val first = withTimeout(15000) { repo.syncAllData { _, _ -> } }.getOrThrow()
        assertEquals(listOf(1, 1, 1, 2), listOf(first.synced, first.retryable, first.needsReview, first.remainingReview))
        assertEquals(1, first.remainingUploads)
        assertEquals(setOf(accepted, retry, conflict), postedKeys.toSet())
        assertEquals(3, calls.get())
        val retryRow = dao.getPendingReadingsWithStatus("retryable").single()
        assertEquals(retry, retryRow.clientReferenceId)
        assertEquals(instant, retryRow.readingAtUtc)
        val held = dao.getPendingReadingsWithStatus("needs_review").associateBy { it.clientReferenceId }
        assertEquals(setOf(conflict, prior), held.keys)
        assertEquals(3, dao.anyReadingCount())

        scriptedReadingReply = { request ->
            check(request.clientOperationId == retry && request.readingAt == instant)
            MobileReadingResponse(101L, "pending_review", null, true)
        }
        val recovered = withTimeout(15000) { repo.syncAllData { _, _ -> } }.getOrThrow()
        assertEquals(listOf(1, 0, 0, 2), listOf(recovered.synced, recovered.retryable, recovered.needsReview, recovered.remainingReview))
        assertEquals(0, recovered.remainingUploads)
        assertEquals(4, calls.get())
        assertEquals(retry, postedKeys.last())
        assertEquals(held, dao.getPendingReadingsWithStatus("needs_review").associateBy { it.clientReferenceId })
        val emptyUpload = withTimeout(15000) { repo.syncAllData { _, _ -> } }.getOrThrow()
        assertEquals(0, emptyUpload.synced)
        assertEquals(2, emptyUpload.remainingReview)
        assertTrue(emptyUpload.message().contains("2 قراءة تحتاج مراجعة"))
        assertEquals(4, calls.get())
        assertEquals(2, dao.anyReadingCount())
        assertEquals(3, deltaCalls.get())
        // Report unresolved local reviews even when this attempt posts no
        // new review failures. Preserve per-attempt counters for auditing.
        val cycles = postedSyncEvents.filter { it.eventType == "sync_cycle" }
        assertEquals(listOf("needs_review", "needs_review", "needs_review"), cycles.map { it.status })
        assertEquals(listOf(1, 0, 0), cycles.map { it.needsReviewCount })
    }

    @Test fun ambiguousReadingAckPreservesOperationUntilConfirmedReplay() = runBlocking {
        authenticate()
        seedPendingReading()
        val repo = repository(fakeApi())
        scriptedReadingReply = { MobileReadingResponse(100L, "accepted", null, false) }
        val first = withTimeout(15000) { repo.syncAllData { _, _ -> } }.getOrThrow()
        assertEquals(0, first.synced)
        assertEquals(1, first.retryable)
        val held = db.dao().getPendingReadingsWithStatus("retryable").single()
        assertEquals(operationKey, held.clientReferenceId)
        assertEquals(postedReadingAt.single(), held.readingAtUtc)
        scriptedReadingReply = { MobileReadingResponse(100L, "pending_review", null, true) }
        val recovered = withTimeout(15000) { repo.syncAllData { _, _ -> } }.getOrThrow()
        assertEquals(1, recovered.synced)
        assertEquals(0, db.dao().anyReadingCount())
        assertEquals(listOf(operationKey, operationKey), postedKeys.toList())
        assertEquals(postedReadingAt[0], postedReadingAt[1])
    }

    @Test fun ambiguousPhotoAckRetainsOriginalEvidenceUntilConfirmedReplay() = runBlocking {
        authenticate()
        val file = java.io.File.createTempFile("reading-evidence-", ".png", context.cacheDir)
        try {
            val bytes = byteArrayOf(1, 2, 3, 4, 5, 6)
            file.writeBytes(bytes)
            db.dao().insertPendingReading(PendingReadingEntity(
                subscriberId = "15", currentReading = 5.0,
                readingDate = "2026-11-23 12:00", notes = "",
                latitude = 0.0, longitude = 0.0, photoPath = file.absolutePath,
                status = "pending", clientReferenceId = operationKey,
                readingValueText = "5.0", readingCycleKey = "cycle-1"
            ))
            val requests = mutableListOf<MobileReadingRequest>()
            scriptedReadingReply = { request ->
                requests += request
                MobileReadingResponse(100L, "accepted", null, false)
            }
            val repo = repository(fakeApi())
            val first = withTimeout(15000) { repo.syncAllData { _, _ -> } }.getOrThrow()
            assertEquals(0, first.synced)
            assertEquals(1, first.retryable)
            val held = db.dao().getPendingReadingsWithStatus("retryable").single()
            assertEquals(file.absolutePath, held.photoPath)
            assertArrayEquals(bytes, file.readBytes())
            assertEquals("photo", requests.single().captureMethod)
            assertEquals("image/png", requests.single().imageMime)
            assertEquals(Base64.encodeToString(bytes, Base64.NO_WRAP), requests.single().imageData)
            scriptedReadingReply = { request ->
                requests += request
                MobileReadingResponse(100L, "pending_review", null, true)
            }
            val recovered = withTimeout(15000) { repo.syncAllData { _, _ -> } }.getOrThrow()
            assertEquals(1, recovered.synced)
            assertEquals(2, requests.size)
            assertEquals(requests[0], requests[1])
            assertEquals(0, db.dao().anyReadingCount())
        } finally {
            file.delete()
        }
    }

    @Test fun cancelledInFlightReadingKeepsKeyAndCanBeSafelyReplayed() = runBlocking {
        val originalZone = TimeZone.getDefault()
        TimeZone.setDefault(TimeZone.getTimeZone("Asia/Gaza"))
        try {
        authenticate()
        seedPendingReading()
        val api = fakeApi()
        val repo = repository(api)

        val interrupted = async { repo.syncAllData { _, _ -> } }
        withTimeout(10000) { seenUpload.await() }
        interrupted.cancelAndJoin()
        val retriable = db.dao().getPendingReadingsWithStatus("retryable").single()
        assertEquals(operationKey, retriable.clientReferenceId)
        assertEquals(postedReadingAt.single(), retriable.readingAtUtc)
        assertEquals(1, calls.get())

        TimeZone.setDefault(TimeZone.getTimeZone("UTC"))
        replyImmediatelyAfterFirst = true
        val recovered = withTimeout(15000) { repo.syncAllData { _, _ -> } }
        assertTrue(recovered.isSuccess)
        assertEquals(2, calls.get())
        assertEquals(listOf(operationKey, operationKey), postedKeys.toList())
        assertEquals("timezone change must not alter a pinned retry", postedReadingAt[0], postedReadingAt[1])
        assertEquals(0, db.dao().anyReadingCount())
        } finally {
            TimeZone.setDefault(originalZone)
        }
    }

    @Test fun previouslyAttemptedLegacyReadingIsHeldForReconciliation() = runBlocking {
        authenticate()
        db.dao().insertPendingReading(PendingReadingEntity(
            subscriberId = "15", currentReading = 5.0,
            readingDate = "2026-11-23 12:00", notes = "",
            latitude = 0.0, longitude = 0.0, photoPath = null,
            status = "retryable", retryCount = 1, clientReferenceId = operationKey,
            readingValueText = "5.0", readingCycleKey = "cycle-1"
        ))
        val result = repository(fakeApi()).syncAllData { _, _ -> }
        assertTrue(result.isSuccess)
        assertEquals("ambiguous legacy operation must not be resent", 0, calls.get())
        val held = db.dao().getPendingReadingsWithStatus("needs_review").single()
        assertEquals(operationKey, held.clientReferenceId)
        assertNull(held.readingAtUtc)
    }

    @Test fun invalidUnattemptedLegacyDatesAreHeldWithoutUploadOrInventedInstant() = runBlocking {
        authenticate()
        val invalidDates = listOf("2026-11-31 12:00", "2026-11-23 12:00 extra", "invalid")
        invalidDates.forEachIndexed { index, value ->
            db.dao().insertPendingReading(PendingReadingEntity(
                subscriberId = "15", currentReading = 5.0,
                readingDate = value, notes = "",
                latitude = 0.0, longitude = 0.0, photoPath = null,
                status = "pending", clientReferenceId = "$operationKey-invalid-$index",
                readingValueText = "5.0", readingCycleKey = "cycle-1"
            ))
        }
        val result = withTimeout(15000) { repository(fakeApi()).syncAllData { _, _ -> } }
        assertTrue(result.exceptionOrNull()?.message.orEmpty(), result.isSuccess)
        assertEquals(0, calls.get())
        val held = db.dao().getPendingReadingsWithStatus("needs_review")
        assertEquals(invalidDates.toSet(), held.map { it.readingDate }.toSet())
        assertTrue(held.all { it.readingAtUtc == null })
        assertEquals(invalidDates.indices.map { "$operationKey-invalid-$it" }.toSet(),
            held.map { it.clientReferenceId }.toSet())
    }

    @Test fun logoutWaitsForActiveUploadAndPreservesUnsentOfflineOutbox() = runBlocking {
        authenticate()
        seedPendingReading()
        db.dao().insertPendingReading(PendingReadingEntity(
            subscriberId = "16", currentReading = 6.0, readingDate = "2026-11-23 12:01",
            notes = "review", latitude = 0.0, longitude = 0.0, photoPath = null,
            status = "needs_review", clientReferenceId = "needs-review-original"
        ))
        db.dao().insertPendingPayment(PendingPaymentEntity(
            subscriberId = "15", amount = 21.0, paymentMethod = "CASH",
            notes = "offline", status = "pending", clientReferenceId = "payment-original"
        ))
        val api = fakeApi()
        val repo = repository(api)
        val upload = async { repo.syncAllData { _, _ -> } }
        withTimeout(10000) { seenUpload.await() }
        val logout = async(start = CoroutineStart.UNDISPATCHED) { repo.logout() }
        assertFalse("logout must wait until upload settles", logout.isCompleted)
        assertTrue(store.isLoggedIn())

        heldAck.complete(MobileReadingResponse(100L, "pending_review", null, false))
        assertTrue(withTimeout(15000) { upload.await() }.isSuccess)
        withTimeout(15000) { logout.await() }
        assertFalse(store.isLoggedIn())
        assertEquals("needs-review-original",
            db.dao().getPendingReadingsWithStatus("needs_review").single().clientReferenceId)
        assertEquals("payment-original",
            db.dao().getPendingPaymentsWithStatus("pending").single().clientReferenceId)
        assertEquals(1, calls.get())
    }
    @Test fun cancelledWorkerWaitingForUploadMutexDoesNotDuplicateReading() = runBlocking {
        authenticate()
        seedPendingReading()
        val api = fakeApi()
        val manualRepo = repository(api)
        val workerRepo = repository(api)
        val manual = async { manualRepo.syncAllData { _, _ -> } }
        withTimeout(10000) { seenUpload.await() }
        val waitingWorker = async(start = CoroutineStart.UNDISPATCHED) {
            workerRepo.syncAllData { _, _ -> }
        }
        assertFalse(waitingWorker.isCompleted)
        waitingWorker.cancelAndJoin()
        assertTrue(waitingWorker.isCancelled)
        assertEquals(1, calls.get())

        heldAck.complete(MobileReadingResponse(100L, "pending_review", null, false))
        assertTrue(withTimeout(15000) { manual.await() }.isSuccess)
        assertEquals(0, db.dao().anyReadingCount())
        val nextWorker = withTimeout(15000) {
            workerRepo.syncAllData { _, _ -> }
        }
        assertTrue(nextWorker.isSuccess)
        assertEquals(1, calls.get())
        assertEquals(listOf(operationKey), postedKeys.toList())
    }

    @Test fun uploadSnapshotAndBacklogSeparateReviewAndAcknowledgedRows() = runBlocking {
        val dao = db.dao()
        val statuses = listOf("syncing", "needs_review", "synced", "retryable", "pending")
        for ((index, status) in statuses.withIndex()) {
            dao.insertPendingReading(PendingReadingEntity(
                subscriberId = (100 + index).toString(), currentReading = 6.0,
                readingDate = "2026-11-23 12:01", notes = "",
                latitude = 0.0, longitude = 0.0, photoPath = null,
                status = status, clientReferenceId = "snapshot-$status",
                readingValueText = "6.0", readingCycleKey = "cycle-1"
            ))
        }
        dao.insertPendingPayment(PendingPaymentEntity(
            subscriberId = "15", amount = 12.0, paymentMethod = "CASH",
            notes = "", status = "pending", clientReferenceId = "snapshot-legacy-payment"
        ))
        val candidates = dao.readingUploadSnapshot()
        assertEquals(listOf("pending", "retryable", "syncing"), candidates.map { it.status })
        assertEquals(3, candidates.map { it.localId }.distinct().size)
        val backlog = dao.syncBacklogCounts()
        assertEquals(3, backlog.remainingUploads)
        assertEquals(1, backlog.remainingReview)
        assertEquals(1, backlog.outstandingPayments)
        dao.updateReadingStatus(candidates.first().localId, "synced")
        val nextBacklog = dao.syncBacklogCounts()
        assertEquals(2, nextBacklog.remainingUploads)
        assertEquals(1, nextBacklog.remainingReview)
        assertEquals(1, nextBacklog.outstandingPayments)
        assertEquals(listOf("retryable", "syncing"), dao.readingUploadSnapshot().map { it.status })
        // Requeue transfers exactly one outstanding reading between buckets.
        // It must not disappear, duplicate or change the immutable operation key.
        val review = dao.getPendingReadingsWithStatus("needs_review").single()
        dao.requeueReadingForReview(review.localId)
        val requeued = dao.syncBacklogCounts()
        assertEquals(3, requeued.remainingUploads)
        assertEquals(0, requeued.remainingReview)
        assertEquals(1, requeued.outstandingPayments)
        assertEquals(nextBacklog.remainingUploads + nextBacklog.remainingReview,
            requeued.remainingUploads + requeued.remainingReview)
        val after = dao.readingUploadSnapshot()
        assertEquals(listOf("pending", "retryable", "syncing"), after.map { it.status })
        assertEquals(review.localId, after.first().localId)
        assertEquals(review.clientReferenceId, after.first().clientReferenceId)
        assertEquals(5, dao.anyReadingCount())
    }

    @Test fun readingAddedDuringUploadRemainsVisibleInCycleSummary() = runBlocking {
        authenticate()
        seedPendingReading()
        val repo = repository(fakeApi())
        val upload = async { repo.syncAllData { _, _ -> } }
        withTimeout(10000) { seenUpload.await() }
        db.dao().insertPendingReading(PendingReadingEntity(
            subscriberId = "16", currentReading = 6.0,
            readingDate = "2026-11-23 12:01", notes = "",
            latitude = 0.0, longitude = 0.0, photoPath = null,
            status = "pending", clientReferenceId = "second-reading-operation-key",
            readingValueText = "6.0", readingCycleKey = "cycle-1"
        ))
        heldAck.complete(MobileReadingResponse(100L, "pending_review", null, false))
        val summary = withTimeout(15000) { upload.await() }.getOrThrow()
        assertEquals(1, summary.synced)
        assertEquals(0, summary.retryable)
        assertEquals(1, summary.remainingUploads)
        assertEquals("partial", summary.cycleStatus())
        assertEquals("partial", postedSyncEvents.last { it.eventType == "sync_cycle" }.status)
        assertEquals("second-reading-operation-key", db.dao().getPendingReadingsWithStatus("pending").single().clientReferenceId)
        assertEquals(1, calls.get())
        replyImmediatelyAfterFirst = true
        val recovered = withTimeout(15000) { repo.syncAllData { _, _ -> } }.getOrThrow()
        assertEquals(0, recovered.remainingUploads)
        assertEquals("success", recovered.cycleStatus())
        assertEquals(listOf(operationKey, "second-reading-operation-key"), postedKeys.toList())
    }

    @Test fun deltaFailureNeverReportsCompleteOrDeletesAcknowledgedReading() = runBlocking {
        authenticate()
        seedPendingReading()
        val repo = repository(fakeApi())
        failDelta = true
        val progress = mutableListOf<Int>()
        val upload = async { repo.syncAllData { percent, _ -> progress.add(percent) } }
        withTimeout(10000) { seenUpload.await() }
        heldAck.complete(MobileReadingResponse(100L, "pending_review", null, false))
        val result = withTimeout(15000) { upload.await() }
        assertTrue(result.isFailure)
        assertFalse("no 100% before successful Delta", progress.contains(100))
        val confirmed = db.dao().getPendingReadingsWithStatus("synced").single()
        assertEquals(operationKey, confirmed.clientReferenceId)
        assertEquals(1, calls.get())

        failDelta = false
        val recovered = withTimeout(15000) { repo.syncAllData { _, _ -> } }
        assertTrue(recovered.exceptionOrNull()?.message.orEmpty(), recovered.isSuccess)
        assertEquals("previously acknowledged reading must not be posted again", 1, calls.get())
        assertEquals("successful recovery compacts acknowledged rows", 0, db.dao().anyReadingCount())
    }

    @Test fun manualRefreshWaitsForWorkerUploadAndCannotPublishMidFlight() = runBlocking {
        authenticate()
        seedPendingReading()
        val api = fakeApi()
        val worker = repository(api)
        val screen = repository(api)
        val runningUpload = async { worker.syncAllData { _, _ -> } }
        withTimeout(10000) { seenUpload.await() }
        val manualRefresh = async(start = CoroutineStart.UNDISPATCHED) {
            screen.refreshSubscribers()
        }
        assertFalse("manual Delta must wait for in-flight upload", manualRefresh.isCompleted)
        assertEquals(0, deltaCalls.get())

        heldAck.complete(MobileReadingResponse(100L, "pending_review", null, false))
        assertTrue(withTimeout(15000) { runningUpload.await() }.isSuccess)
        assertTrue(withTimeout(15000) { manualRefresh.await() }.isSuccess)
        assertEquals(1, calls.get())
        assertEquals("upload and then manual refresh", 2, deltaCalls.get())
        assertEquals(0, db.dao().anyReadingCount())
    }

    @Test fun revokedBranchDuringManualDeltaQuarantinesCacheButPreservesOfflineWork() = runBlocking {
        authenticate()
        val subscriber = SubscriberEntity(
            id = "15", refNumber = "S15", name = "Local", phone = "",
            address = "", branchId = "7", lastReading = 5.0,
            lastReadingDate = "", balance = 0.0
        )
        db.dao().insertSubscribers(listOf(subscriber))
        seedPendingReading()
        db.dao().insertPendingPayment(PendingPaymentEntity(
            subscriberId = "15", amount = 12.0, paymentMethod = "CASH",
            notes = "", status = "pending", clientReferenceId = "payment-stable"
        ))
        revokeDelta = true
        val repo = repository(fakeApi())
        val result = withTimeout(15000) { repo.refreshSubscribers() }
        assertTrue(result.isFailure)
        val trust = SubscriberCacheTrust(prefs)
        assertTrue("quarantine must survive repository recreation", trust.isQuarantined())
        assertTrue("UI subscriber data must be invisible", repo.subscribersFlow.first().isEmpty())
        assertTrue(repo.pendingReadingsFlow.first().isEmpty())
        assertTrue(repo.pendingPaymentsFlow.first().isEmpty())
        assertEquals(operationKey,
            db.dao().getPendingReadingsWithStatus("pending").single().clientReferenceId)
        assertEquals("payment-stable",
            db.dao().getPendingPaymentsWithStatus("pending").single().clientReferenceId)
        assertEquals("Local", db.dao().getSubscriberById("15")?.name)
        val afterRestart = repository(fakeApi())
        assertTrue(afterRestart.subscribersFlow.first().isEmpty())
    }

    @Test fun cancelledManualRefreshWaitingOnUploadNeverRunsDelta() = runBlocking {
        authenticate()
        seedPendingReading()
        val api = fakeApi()
        val worker = repository(api)
        val manual = repository(api)
        val runningUpload = async { worker.syncAllData { _, _ -> } }
        withTimeout(10000) { seenUpload.await() }
        val pendingManual = async(start = CoroutineStart.UNDISPATCHED) {
            manual.refreshSubscribers()
        }
        assertFalse(pendingManual.isCompleted)
        pendingManual.cancelAndJoin()
        assertTrue(pendingManual.isCancelled)
        assertEquals(0, deltaCalls.get())

        heldAck.complete(MobileReadingResponse(100L, "pending_review", null, false))
        assertTrue(withTimeout(15000) { runningUpload.await() }.isSuccess)
        assertEquals("only uploader Delta reached API", 1, deltaCalls.get())
        assertEquals(1, calls.get())
    }

    @Test fun workerQuarantineImmediatelyHidesAlreadyObservedUiFlows() = runBlocking {
        authenticate()
        seedPendingReading()
        db.dao().insertSubscribers(listOf(SubscriberEntity(
            id = "15", refNumber = "S15", name = "Cached subscriber",
            phone = "", address = "", branchId = "7", lastReading = 5.0,
            lastReadingDate = "", balance = 0.0
        )))
        db.dao().insertPendingPayment(PendingPaymentEntity(
            subscriberId = "15", amount = 12.0, paymentMethod = "CASH",
            notes = "", status = "pending", clientReferenceId = "payment-stable"
        ))
        val ui = repository(fakeApi())
        val worker = repository(fakeApi())
        assertEquals(1, withTimeout(10000) { ui.subscribersFlow.first { it.isNotEmpty() } }.size)
        assertEquals(1, withTimeout(10000) { ui.pendingReadingsFlow.first { it.isNotEmpty() } }.size)
        assertEquals(1, withTimeout(10000) { ui.pendingPaymentsFlow.first { it.isNotEmpty() } }.size)

        // Start collecting *before* the worker denies the account. Independent
        // UI cacheVisibility must not remain true after another repository's 403.
        val hiddenSubscribers = async(start = CoroutineStart.UNDISPATCHED) {
            ui.subscribersFlow.first { it.isEmpty() }
        }
        val hiddenReadings = async(start = CoroutineStart.UNDISPATCHED) {
            ui.pendingReadingsFlow.first { it.isEmpty() }
        }
        val hiddenPayments = async(start = CoroutineStart.UNDISPATCHED) {
            ui.pendingPaymentsFlow.first { it.isEmpty() }
        }
        revokeDelta = true
        assertTrue(withTimeout(15000) { worker.refreshSubscribers() }.isFailure)
        withTimeout(10000) {
            hiddenSubscribers.await()
            hiddenReadings.await()
            hiddenPayments.await()
        }
        assertTrue(SubscriberCacheTrust(prefs).isQuarantined())
        assertEquals("Cached subscriber", db.dao().getSubscriberById("15")?.name)
        assertEquals(operationKey,
            db.dao().getPendingReadingsWithStatus("pending").single().clientReferenceId)
        assertEquals("payment-stable",
            db.dao().getPendingPaymentsWithStatus("pending").single().clientReferenceId)
        assertTrue(repository(fakeApi()).subscribersFlow.first().isEmpty())
    }

    @Test fun logoutFromAnotherRepositoryImmediatelyHidesActiveUiFlowsAndKeepsOutbox() = runBlocking {
        authenticate()
        seedPendingReading()
        db.dao().insertSubscribers(listOf(SubscriberEntity(
            id = "15", refNumber = "S15", name = "Cached subscriber",
            phone = "", address = "", branchId = "7", lastReading = 5.0,
            lastReadingDate = "", balance = 0.0
        )))
        db.dao().insertPendingPayment(PendingPaymentEntity(
            subscriberId = "15", amount = 12.0, paymentMethod = "CASH",
            notes = "", status = "pending", clientReferenceId = "logout-payment"
        ))
        val ui = repository(fakeApi())
        val other = repository(fakeApi())
        withTimeout(10000) {
            assertEquals(1, ui.subscribersFlow.first { it.isNotEmpty() }.size)
            assertEquals(1, ui.pendingReadingsFlow.first { it.isNotEmpty() }.size)
            assertEquals(1, ui.pendingPaymentsFlow.first { it.isNotEmpty() }.size)
            assertNotNull(ui.getSubscriberFlow("15").first { it != null })
        }
        val hiddenSubscribers = async(start = CoroutineStart.UNDISPATCHED) {
            ui.subscribersFlow.first { it.isEmpty() }
        }
        val hiddenReadings = async(start = CoroutineStart.UNDISPATCHED) {
            ui.pendingReadingsFlow.first { it.isEmpty() }
        }
        val hiddenPayments = async(start = CoroutineStart.UNDISPATCHED) {
            ui.pendingPaymentsFlow.first { it.isEmpty() }
        }
        val hiddenDetails = async(start = CoroutineStart.UNDISPATCHED) {
            ui.getSubscriberFlow("15").first { it == null }
        }
        withTimeout(15000) { other.logout() }
        withTimeout(10000) {
            hiddenSubscribers.await()
            hiddenReadings.await()
            hiddenPayments.await()
            hiddenDetails.await()
        }
        assertFalse(store.isLoggedIn())
        assertFalse(SubscriberCacheTrust(prefs).isQuarantined())
        assertEquals("Cached subscriber", db.dao().getSubscriberById("15")?.name)
        assertEquals(operationKey,
            db.dao().getPendingReadingsWithStatus("pending").single().clientReferenceId)
        assertEquals("logout-payment",
            db.dao().getPendingPaymentsWithStatus("pending").single().clientReferenceId)
        assertEquals(0, calls.get())
    }

    @Test fun serverSessionRevocationHidesActiveCacheButStaleRevocationPreservesIt() = runBlocking {
        authenticate()
        seedPendingReading()
        db.dao().insertSubscribers(listOf(SubscriberEntity(
            id = "15", refNumber = "S15", name = "Cached subscriber",
            phone = "", address = "", branchId = "7", lastReading = 5.0,
            lastReadingDate = "", balance = 0.0
        )))
        val ui = repository(fakeApi())
        assertEquals(1, withTimeout(10000) { ui.subscribersFlow.first { it.isNotEmpty() } }.size)
        val hidden = async(start = CoroutineStart.UNDISPATCHED) {
            ui.subscribersFlow.first { it.isEmpty() }
        }
        val hiddenReadings = async(start = CoroutineStart.UNDISPATCHED) {
            ui.pendingReadingsFlow.first { it.isEmpty() }
        }
        val hiddenDetails = async(start = CoroutineStart.UNDISPATCHED) {
            ui.getSubscriberFlow("15").first { it == null }
        }
        // Separate store simulates the HTTP authenticator, not a UI logout.
        val authenticatorStore = MobileSessionStore(context)
        assertFalse(authenticatorStore.markSessionRevoked("stale-refresh-token"))
        assertTrue(store.isLoggedIn())
        assertEquals(1, ui.subscribersFlow.first().size)
        assertFalse(hidden.isCompleted)
        assertTrue(authenticatorStore.markSessionRevoked("fake-refresh"))
        withTimeout(10000) {
            hidden.await()
            hiddenReadings.await()
            hiddenDetails.await()
        }
        assertFalse(store.isLoggedIn())
        assertEquals("Cached subscriber", db.dao().getSubscriberById("15")?.name)
        assertEquals(operationKey,
            db.dao().getPendingReadingsWithStatus("pending").single().clientReferenceId)
        assertEquals(0, calls.get())
    }

    @Test fun savedCycleRequiresAuthenticatedScopeAndCanonicalServerType() = runBlocking {
        authenticate()
        val repo = repository(fakeApi())
        // An older application could leave a cycle without an identity binding.
        prefs.edit().putString("server_cycle_key", "legacy")
            .putLong("server_cycle_start", 100L).putLong("server_cycle_end", 200L)
            .putString("server_cycle_timezone", "Asia/Gaza").commit()
        assertNull(repo.getSavedCycleRange())
        assertTrue(repo.refreshReadingCycleConfiguration().isSuccess)
        assertEquals("1:2:7", prefs.getString("server_cycle_scope", null))
        val cycle = requireNotNull(repo.getSavedCycleRange())
        repo.setReadingCycleType(com.example.data.ReadingCycleType.WEEKLY)
        assertEquals(cycle, repo.getSavedCycleRange())
        prefs.edit().putLong("active_branch_id", 8L).commit()
        assertNull(repo.getSavedCycleRange())
        prefs.edit().putLong("active_branch_id", 7L).commit()
        assertEquals(cycle, repo.getSavedCycleRange())
        assertTrue(MobileSessionStore(context).markSessionRevoked("fake-refresh"))
        assertNull(repo.getSavedCycleRange())
    }

    @Test fun revokedSessionCannotPersistDelayedReadingCycleResponse() = runBlocking {
        authenticate()
        seedPendingReading()
        holdCycleResponse = true
        val repo = repository(fakeApi())
        val pending = async(start = CoroutineStart.UNDISPATCHED) { repo.refreshReadingCycleConfiguration() }
        withTimeout(10000) { seenCycleRequest.await() }
        assertTrue(MobileSessionStore(context).markSessionRevoked("fake-refresh"))
        releaseCycleResponse.complete(Unit)
        assertTrue(withTimeout(10000) { pending.await() }.isFailure)
        assertNull(prefs.getString("server_cycle_key", null))
        assertEquals(operationKey, db.dao().getPendingReadingsWithStatus("pending").single().clientReferenceId)
    }

    @Test fun legacyOnlyServerCompletesAtomicSnapshotAndPreservesOfflineOutbox() = runBlocking {
        authenticate()
        seedPendingReading()
        db.dao().insertSubscribers(listOf(SubscriberEntity(
            "50","S50","Previous snapshot","","","7",0.0,"",0.0
        )))
        legacyOnlyServer = true
        val result = withTimeout(15000) { repository(fakeApi()).refreshSubscribers() }
        assertTrue(result.exceptionOrNull()?.message.orEmpty(), result.isSuccess)
        assertEquals(2, legacyCalls.get())
        assertNull(db.dao().getSubscriberById("50"))
        assertEquals("Legacy 1", db.dao().getSubscriberById("15")?.name)
        assertEquals("Legacy 2", db.dao().getSubscriberById("16")?.name)
        assertNull(db.dao().readDeltaState())
        assertEquals(operationKey,
            db.dao().getPendingReadingsWithStatus("pending").single().clientReferenceId)
    }

    @Test fun interruptedLegacyPageKeepsPublishedSnapshotAndDeltaCursor() = runBlocking {
        authenticate()
        seedPendingReading()
        db.dao().commitDeltaPage(
            "1:2:7", null, "bootstrap", "a".repeat(64), "cycle-1",
            listOf(SubscriberEntity(
                "50","S50","Previous snapshot","","","7",0.0,"",0.0
            )), emptyList(), "existing-cursor", false
        )
        legacyOnlyServer = true
        legacyBreakSecondPage = true
        val result = withTimeout(15000) { repository(fakeApi()).refreshSubscribers() }
        assertTrue(result.isFailure)
        assertEquals("Previous snapshot", db.dao().getSubscriberById("50")?.name)
        assertNull(db.dao().getSubscriberById("15"))
        assertEquals("existing-cursor", db.dao().readDeltaState()?.cursor)
        assertEquals(operationKey,
            db.dao().getPendingReadingsWithStatus("pending").single().clientReferenceId)
    }

    @Test fun legacyDuplicateIdFailsWithoutPublishingPartialSnapshot() = runBlocking {
        authenticate()
        seedPendingReading()
        db.dao().insertSubscribers(listOf(SubscriberEntity(
            "50","S50","Existing","","","7",0.0,"",0.0
        )))
        legacyOnlyServer = true
        legacyDuplicateId = true
        val result = withTimeout(15000) { repository(fakeApi()).refreshSubscribers() }
        assertTrue(result.isFailure)
        assertEquals("Existing", db.dao().getSubscriberById("50")?.name)
        assertNull(db.dao().getSubscriberById("15"))
        assertEquals(operationKey,
            db.dao().getPendingReadingsWithStatus("pending").single().clientReferenceId)
    }

    @Test fun successfulProfileWithNoBranchesQuarantinesWithoutDeletingOutbox() = runBlocking {
        authenticate()
        seedPendingReading()
        profileNoBranches = true
        val repo = repository(fakeApi())
        val outcome = withTimeout(15000) { repo.refreshSubscribers() }
        assertTrue(outcome.isFailure)
        assertTrue(SubscriberCacheTrust(prefs).isQuarantined())
        assertTrue(repo.pendingReadingsFlow.first().isEmpty())
        assertEquals(operationKey,
            db.dao().getPendingReadingsWithStatus("pending").single().clientReferenceId)
        assertEquals(0, deltaCalls.get())
        assertTrue(repository(fakeApi()).subscribersFlow.first().isEmpty())
    }

    @Test fun foreignProfileIdentityIsDeniedBeforeCacheMutationOrDelta() = runBlocking {
        authenticate()
        seedPendingReading()
        db.dao().insertSubscribers(listOf(SubscriberEntity(
            id = "15", refNumber = "S15", name = "Keep local", phone = "",
            address = "", branchId = "7", lastReading = 5.0, lastReadingDate = "",
            balance = 0.0
        )))
        profileForeignIdentity = true
        val repo = repository(fakeApi())
        val outcome = withTimeout(15000) { repo.refreshSubscribers() }
        assertTrue(outcome.isFailure)
        assertTrue(SubscriberCacheTrust(prefs).isQuarantined())
        assertEquals("1:2:7", prefs.getString("subscriber_cache_scope", null))
        assertEquals("Keep local", db.dao().getSubscriberById("15")?.name)
        assertEquals(operationKey,
            db.dao().getPendingReadingsWithStatus("pending").single().clientReferenceId)
        assertEquals(0, deltaCalls.get())
    }

    @Test fun branchRemovedAndReassignedFailsClosedWhileOfflineOutboxExists() = runBlocking {
        authenticate()
        seedPendingReading()
        profileMovedBranch = true
        val repo = repository(fakeApi())
        val outcome = withTimeout(15000) { repo.refreshSubscribers() }
        assertTrue(outcome.isFailure)
        assertTrue(SubscriberCacheTrust(prefs).isQuarantined())
        assertEquals("1:2:7", prefs.getString("subscriber_cache_scope", null))
        assertEquals(7L, prefs.getLong("active_branch_id", -1))
        assertEquals(operationKey,
            db.dao().getPendingReadingsWithStatus("pending").single().clientReferenceId)
        assertEquals(0, deltaCalls.get())
    }

}

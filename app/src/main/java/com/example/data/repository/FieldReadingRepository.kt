package com.example.data.repository

import android.content.Context
import android.os.Build
import android.util.Base64
import com.example.BuildConfig
import com.example.data.FieldReadingDao
import com.example.data.OfflineSyncPolicy
import com.example.data.ReadingValuePrecision
import com.example.data.PendingPaymentEntity
import com.example.data.PendingReadingEntity
import com.example.data.PendingSyncEventEntity
import com.example.data.ReadingCycleType
import com.example.data.SubscriberCacheTrust
import com.example.data.SubscriberDeltaCoordinator
import com.example.data.SubscriberEntity
import com.example.data.asEntity
import com.example.data.api.FieldReadingApi
import com.example.data.api.MobileApiClient
import com.example.data.api.MobileChangePasswordRequest
import com.example.data.api.MobileLoginRequest
import com.example.data.api.MobileReadingRequest
import com.example.data.api.MobileSessionStore
import com.example.data.api.MobileSyncEventRequest
import com.example.data.api.RemoteConfigRepository
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.withContext
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.MutableStateFlow
import retrofit2.HttpException
import org.json.JSONObject
import java.io.File
import java.io.IOException
import java.text.ParsePosition
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.TimeZone

data class SyncSummary(
    val synced: Int,
    val retryable: Int,
    val needsReview: Int,
    val outstandingPayments: Int = 0,
    val remainingReview: Int = needsReview,
    val remainingUploads: Int = retryable
) {
    // The cycle status describes the outstanding review backlog; event counts
    // continue to describe new outcomes of this attempt for audit accuracy.
    fun cycleStatus(): String = when {
        needsReview > 0 || remainingReview > 0 -> "needs_review"
        retryable > 0 || remainingUploads > 0 -> "partial"
        else -> "success"
    }

    fun message(): String {
        val readings = "تمت مزامنة $synced قراءة. بقيت $remainingUploads قراءة ستُزامن تلقائياً، و$remainingReview قراءة تحتاج مراجعة الفني."
        return if (outstandingPayments > 0) "$readings توجد $outstandingPayments دفعة قديمة محفوظة محلياً للمراجعة الإدارية فقط." else readings
    }
}

class FieldReadingRepository(
    private val context: Context,
    private val dao: FieldReadingDao,
    private val sessionStore: MobileSessionStore = MobileSessionStore(context)
) {
    private companion object {
        // Shared by UI and WorkManager repositories. Login and Delta commit must
        // not change the authenticated identity during each other's operation.
        val accountScopeMutex = Mutex()
        // UI and WorkManager must not upload the same pending operation concurrently.
        val uploadSyncMutex = Mutex()
    }

    private fun requireSubscriptionForOffline() { if (!sessionStore.subscriptionAllowsOfflineNow()) throw IllegalStateException("انتهت صلاحية اشتراك PowerHub. يلزم تجديد الاشتراك والاتصال بالإنترنت.") }

    private val remoteConfig = RemoteConfigRepository(context)
    private var api: FieldReadingApi = MobileApiClient.create(sessionStore, remoteConfig.activeApiUrl())
    private val prefs = context.getSharedPreferences("field_reading_prefs", Context.MODE_PRIVATE)
    private val subscriberCacheTrust = SubscriberCacheTrust(prefs)
    private val profilePrefs = context.getSharedPreferences("field_profile_prefs", Context.MODE_PRIVATE)
    private val subscriberDelta = SubscriberDeltaCoordinator(dao) { api }
    private fun localScope(userId: Long, tenantId: Long, branchId: Long): String =
        "$tenantId:$userId:$branchId"

    /**
     * A pre-v9 snapshot can be adopted only by the same still-authenticated
     * user, tenant and branch; otherwise do not guess its original owner.
     * The server verifies the access token on the following profile request.
     */
    private fun currentMobileSessionKey(): String? {
        val access = sessionStore.accessToken() ?: return null
        val encoded = access.split('.').getOrNull(1) ?: return null
        val decoded = runCatching {
            val bytes = android.util.Base64.decode(encoded,
                android.util.Base64.URL_SAFE or android.util.Base64.NO_WRAP or android.util.Base64.NO_PADDING)
            JSONObject(String(bytes, Charsets.UTF_8))
        }.getOrNull() ?: return null
        val tenant = decoded.optLong("tenantId", -1L)
        val session = decoded.optLong("sessionId", -1L)
        val user = decoded.optString("sub").toLongOrNull() ?: -1L
        if (tenant <= 0 || session <= 0 || user <= 0) return null
        return "$tenant:$user:$session"
    }

    private fun isSameLegacySession(userId: Long, tenantId: Long, branchId: Long): Boolean {
        if (!sessionStore.isLoggedIn() ||
            prefs.getLong("profile_user_id", -1L) != userId ||
            prefs.getLong("active_branch_id", -1L) != branchId) return false
        val payload = sessionStore.accessToken()?.split('.')?.getOrNull(1) ?: return false
        val parsed = runCatching {
            val bytes = android.util.Base64.decode(payload,
                android.util.Base64.URL_SAFE or android.util.Base64.NO_WRAP or android.util.Base64.NO_PADDING)
            JSONObject(String(bytes, Charsets.UTF_8))
        }.getOrNull() ?: return false
        return parsed.optString("sub").toLongOrNull() == userId &&
            parsed.optLong("tenantId", -1L) == tenantId
    }

    private fun currentCacheScope(): String? {
        val id = prefs.getLong("profile_user_id", -1)
        val tenant = prefs.getLong("profile_tenant_id", -1)
        val branch = prefs.getLong("active_branch_id", -1)
        if (!sessionStore.isLoggedIn() || id <= 0 || tenant <= 0 || branch <= 0) return null
        // Unverified local preferences alone may never authorize viewing cached tenant data.
        // The bearer payload is read only as local identity consistency evidence;
        // server authorization is still enforced on the real HTTP calls.
        val tokenIdentity = currentMobileSessionKey() ?: return null
        val tokenParts = tokenIdentity.split(':')
        if (tokenParts.size != 3 ||
            tokenParts[0].toLongOrNull() != tenant ||
            tokenParts[1].toLongOrNull() != id) return null
        return localScope(id, tenant, branch)
    }

    private val cacheVisibility = MutableStateFlow(
        !subscriberCacheTrust.isQuarantined() &&
            prefs.getString("subscriber_cache_scope", null) == currentCacheScope() &&
            currentCacheScope() != null
    )
    private fun refreshCacheVisibility() {
        cacheVisibility.value = !subscriberCacheTrust.isQuarantined() &&
            currentCacheScope()?.let {
                it == prefs.getString("subscriber_cache_scope", null)
            } == true
    }

    private fun requireVerifiedCacheScope() {
        val current = currentCacheScope()
        check(!subscriberCacheTrust.isQuarantined() &&
            current != null && current == prefs.getString("subscriber_cache_scope", null)) {
            "Offline data is not bound to the authenticated account, tenant and branch"
        }
    }

    private suspend fun bindSubscriberScope(scope: String) {
        val previous = prefs.getString("subscriber_cache_scope", null)
        if (previous == scope) return
        // Never display rows from the old scope while a new account or branch
        // is being verified and its cache is being cleared.
        cacheVisibility.value = false
        // Only adopt pre-v9 local rows when their existing signed-session identity
        // agrees with the server-confirmed profile; never discard its outbox.
        val components = scope.split(':').mapNotNull(String::toLongOrNull)
        if (previous == null && components.size == 3 &&
            isSameLegacySession(components[1], components[0], components[2])) {
            check(prefs.edit().putString("subscriber_cache_scope", scope).commit())
            refreshCacheVisibility()
            return
        }
        // Unknown or changed identity: do not permit foreign offline work.
        dao.clearSubscriberCacheForIdentityChange()
        check(prefs.edit().putString("subscriber_cache_scope", scope).commit()) {
            "Cannot persist subscriber scope identity"
        }
        refreshCacheVisibility()
    }

    private fun currentProfileUserId(): Long? {
        prefs.getLong("profile_user_id", -1L).takeIf { it > 0L }?.let { return it }

        // Existing installs may still have a valid access token but predate the
        // local profile_user_id preference. The server's signed JWT carries the
        // authenticated numeric user id in "sub"; use it only to key local UI data.
        val encodedPayload = sessionStore.accessToken()?.split('.')?.getOrNull(1)
            ?.takeIf { it.isNotBlank() } ?: return null
        val payload = runCatching {
            val bytes = android.util.Base64.decode(
                encodedPayload,
                android.util.Base64.URL_SAFE or android.util.Base64.NO_WRAP or android.util.Base64.NO_PADDING
            )
            JSONObject(String(bytes, Charsets.UTF_8)).optString("sub").toLongOrNull()
        }.getOrNull()
        return payload?.takeIf { it > 0L }
    }

    fun getProfileImagePath(): String? {
        val userId = currentProfileUserId() ?: return null
        return profilePrefs.getString("profile_image_path_$userId", null)?.takeIf { java.io.File(it).isFile }
    }

    fun setProfileImagePath(path: String) {
        val userId = currentProfileUserId()
            ?: throw IllegalStateException("تعذر تحديد حساب المستخدم لحفظ صورة الملف. تحقق من تسجيل الدخول ثم أعد المحاولة.")
        profilePrefs.edit().putString("profile_image_path_$userId", path).apply()
    }

    val sessionRevokedEvents = sessionStore.sessionRevokedEvents

    fun isLoggedIn(): Boolean = sessionStore.isLoggedIn()
    fun mustChangePassword(): Boolean = prefs.getBoolean("must_change_password", false)
    fun isSubscriptionValidOffline(): Boolean = sessionStore.subscriptionAllowsOfflineNow()

    fun hasLocalPin(): Boolean = sessionStore.hasLocalPin()
    fun setLocalPin(pin: String) = sessionStore.setLocalPin(pin)
    fun verifyLocalPin(pin: String): Boolean = sessionStore.verifyLocalPin(pin)
    fun getUserName(): String = prefs.getString("user_name", "") ?: ""
    fun getUserRole(): String = prefs.getString("user_role", "") ?: ""
    fun getCompanyName(): String = prefs.getString("company_name", "PowerHub") ?: "PowerHub"
    fun getSavedUsername(): String = prefs.getString("saved_username", "") ?: ""
    private fun activeBranchId(): Long = prefs.getLong("active_branch_id", -1L)

    fun getReadingCycleType(): ReadingCycleType {
        val typeName = prefs.getString("reading_cycle_type", ReadingCycleType.MONTHLY.name) ?: ReadingCycleType.MONTHLY.name
        return try {
            ReadingCycleType.valueOf(typeName)
        } catch (e: Exception) {
            ReadingCycleType.MONTHLY
        }
    }

    fun setReadingCycleType(type: ReadingCycleType) {
        prefs.edit().putString("reading_cycle_type", type.name).apply()
    }

    fun getWeeklyCycleStartDay(): Int {
        return prefs.getInt("reading_cycle_weekly_day", java.util.Calendar.SATURDAY)
    }

    fun setWeeklyCycleStartDay(day: Int) {
        prefs.edit().putInt("reading_cycle_weekly_day", day).apply()
    }

    fun getSavedCycleRange(): com.example.data.CycleDateRange? {
        val scope = currentCacheScope() ?: return null
        if (subscriberCacheTrust.isQuarantined()) return null
        // Read a single preference snapshot. Older unbound cycle ranges are
        // not proof of the current account/branch and must be refreshed.
        val snapshot = prefs.all
        if (snapshot["server_cycle_scope"] != scope) return null
        val key = snapshot["server_cycle_key"] as? String ?: return null
        val start = snapshot["server_cycle_start"] as? Long ?: return null
        val end = snapshot["server_cycle_end"] as? Long ?: return null
        val label = snapshot["server_cycle_label"] as? String ?: key
        val zone = snapshot["server_cycle_timezone"] as? String ?: return null
        val typeName = snapshot["server_cycle_type"] as? String ?: return null
        val type = runCatching { ReadingCycleType.valueOf(typeName) }.getOrNull() ?: return null
        if (key.isBlank() || key != key.trim() || start < 0L || end <= start) return null
        val validatedZone = com.example.data.ReadingCycleCalculator.canonicalTimeZone(zone) ?: return null
        if (currentCacheScope() != scope || subscriberCacheTrust.isQuarantined()) return null
        return com.example.data.CycleDateRange(type, start, end, label, label, validatedZone.id, key)
    }

    suspend fun refreshReadingCycleConfiguration(): Result<com.example.data.CycleDateRange> =
        accountScopeMutex.withLock { refreshReadingCycleWithinAccountLock() }

    // The subscriber refresh already holds accountScopeMutex. Never reacquire it.
    private suspend fun refreshReadingCycleWithinAccountLock(): Result<com.example.data.CycleDateRange> = runCatching {
        val originalScope = requireNotNull(currentCacheScope()) { "Missing authenticated reading scope" }
        val originalSession = requireNotNull(currentMobileSessionKey()) { "Missing mobile session" }
        ensureActiveAccessToken()
        check(currentCacheScope() == originalScope && currentMobileSessionKey() == originalSession) {
            "Session changed before reading-cycle request"
        }
        val branchId = activeBranchId()
        if (branchId <= 0L) throw IllegalStateException("لا يوجد فرع ميداني محدد.")
        val response = api.getReadingCycle(branchId)
        check(currentCacheScope() == originalScope && currentMobileSessionKey() == originalSession) {
            "Session changed during reading-cycle request"
        }
        val type = runCatching { ReadingCycleType.valueOf(response.cycle.cycleType.uppercase(Locale.US)) }
            .getOrElse { throw IllegalStateException("نوع دورة القراءة الوارد من المنصة غير معروف.") }
        val bounds = response.currentCycle
        val range = com.example.data.ReadingCycleCalculator.fromServerBounds(type, bounds.key, bounds.startAt, bounds.endAt, bounds.label, response.cycle.timezone)
            ?: throw IllegalStateException("حدود دورة القراءة الواردة من المنصة غير صالحة.")
        prefs.edit().apply {
            putString("reading_cycle_type", type.name)
            putInt("reading_cycle_weekly_day", response.cycle.weeklyStartDay)
            putString("server_cycle_scope", originalScope)
            putString("server_cycle_type", type.name)
            putString("server_cycle_key", bounds.key)
            putLong("server_cycle_start", range.startMillis)
            putLong("server_cycle_end", range.endMillis)
            putString("server_cycle_label", bounds.label)
            putString("server_cycle_timezone", response.cycle.timezone)
            apply()
        }
        range
    }.onFailure { if (it is CancellationException) throw it }

    suspend fun getCycleSyncedReadingCount(fromMillis: Long, toMillisInclusive: Long): Result<Int> =
        accountScopeMutex.withLock { runCatching {
        val originalScope = requireNotNull(currentCacheScope()) { "Missing authenticated reading scope" }
        val originalSession = requireNotNull(currentMobileSessionKey()) { "Missing mobile session" }
        ensureActiveAccessToken()
        check(currentCacheScope() == originalScope && currentMobileSessionKey() == originalSession) {
            "Session changed before reading-count request"
        }
        val branchId = activeBranchId()
        if (branchId <= 0L) throw IllegalStateException("لا يوجد فرع ميداني محدد.")
        fun iso(millis: Long): String = java.time.Instant.ofEpochMilli(millis).toString()
        // CycleDateRange.endMillis is inclusive; the API window is [from, to).
        val exclusiveEnd = Math.addExact(toMillisInclusive, 1L)
        val count = api.getCycleSyncStats(branchId, iso(fromMillis), iso(exclusiveEnd)).syncedReadingCount
        check(currentCacheScope() == originalScope && currentMobileSessionKey() == originalSession) {
            "Session changed during reading-count request"
        }
        count
    }.onFailure { if (it is CancellationException) throw it } }

    private suspend fun ensureActiveAccessToken() {
        refreshApiBaseUrl()
        if (!sessionStore.needsAccessRefresh()) return
        val refreshToken = sessionStore.refreshToken() ?: throw IllegalStateException("انتهت جلسة الموبايل. سجّل الدخول مجدداً.")
        val response = api.refresh(com.example.data.api.MobileRefreshRequest(refreshToken))
        // Do not let a delayed refresh resurrect a logged-out session, or
        // replace tokens rotated by the HTTP authenticator or a newer login.
        if (!sessionStore.saveRefreshResponseIfCurrent(refreshToken, response)) {
            check(sessionStore.isLoggedIn()) { "Mobile session changed during token refresh" }
        }
    }

    private suspend fun refreshApiBaseUrl() {
        if (remoteConfig.refreshIfNeeded().getOrDefault(false)) {
            api = MobileApiClient.create(sessionStore, remoteConfig.activeApiUrl())
        }
    }

    private data class ServerApiError(val code: String?, val message: String?, val details: String?)

    private fun parseServerApiError(e: HttpException): ServerApiError? {
        val body = runCatching { e.response()?.errorBody()?.string() }.getOrNull()
            ?.takeIf { it.isNotBlank() } ?: return null
        return runCatching {
            val root = JSONObject(body)
            val error = root.optJSONObject("error") ?: root
            val code = error.optString("code").takeIf { it.isNotBlank() && it != "null" }
            val message = error.optString("message").takeIf { it.isNotBlank() && it != "null" }
            val details = error.optJSONObject("details")?.let { data ->
                val issues = data.optJSONArray("issues")
                if (issues != null && issues.length() > 0) {
                    (0 until issues.length()).mapNotNull { index ->
                        val issue = issues.optJSONObject(index) ?: return@mapNotNull null
                        val path = issue.optString("path").takeIf { it.isNotBlank() }
                        val issueMessage = issue.optString("message").takeIf { it.isNotBlank() }
                        listOfNotNull(path, issueMessage).joinToString(": ").takeIf { it.isNotBlank() }
                    }.joinToString("; ").takeIf { it.isNotBlank() }
                } else null
            }
            ServerApiError(code, message, details)
        }.getOrNull()
    }

    private fun extractErrorMessage(e: HttpException): String {
        val serverError = parseServerApiError(e)
        if (!serverError?.message.isNullOrBlank()) return serverError?.message.orEmpty()
        return when (e.code()) {
            401 -> "بيانات الدخول غير صحيحة. يرجى التحقق من البريد وكلمة المرور."
            403 -> "غير مصرح بالدخول (الحساب ليس لديه صلاحية محصل ميداني، أو اشتراك المنصة منتهي، أو الحساب غير مرتبط بفرع)."
            404 -> "نقطة تسجيل الدخول غير متوفرة على الخادم."
            else -> "حدث خطأ أثناء الاتصال بالخادم (${e.code()})."
        }
    }

    // Lock order is ALWAYS uploadSync -> accountScope. A login cannot rotate
    // credentials while a pending reading is in-flight or a Delta refresh runs.
    suspend fun login(email: String, password: String, remember: Boolean): Result<Unit> =
        uploadSyncMutex.withLock {
            accountScopeMutex.withLock { runCatching {
        refreshApiBaseUrl()
        val session = try {
            api.login(MobileLoginRequest(email = email.trim().lowercase(), password = password, deviceLabel = "Android Field Reader"))
        } catch (e: HttpException) {
            throw Exception(extractErrorMessage(e))
        } catch (e: IOException) {
            throw Exception("تعذر الاتصال بالخادم. يرجى التحقق من اتصال الإنترنت.")
        }
        val newScope = localScope(
            session.user.id, session.user.tenantId,
            session.user.branchIds.firstOrNull() ?: -1L
        )
        val previousScope = currentCacheScope()
        val pinnedScope = prefs.getString("subscriber_cache_scope", null)
        val sameLegacy = pinnedScope == null && session.user.branchIds.firstOrNull() != null &&
            isSameLegacySession(session.user.id, session.user.tenantId,
                session.user.branchIds.first())
        if (pinnedScope == null && !sameLegacy ||
            pinnedScope != null && pinnedScope != newScope ||
            previousScope != null && previousScope != newScope) {
            // No token or cache identity changes until Room verifies that no
            // unsent or historical work would be reassigned to another user.
            dao.clearSubscriberCacheForIdentityChange()
        }
        if (sameLegacy) {
            check(prefs.edit().putString("subscriber_cache_scope", newScope).commit())
        }
        sessionStore.save(session)
        prefs.edit().apply {
            putString("user_name", session.user.name ?: email.substringBefore("@"))
            putLong("profile_tenant_id", session.user.tenantId)
            putLong("profile_user_id", session.user.id)
            putString("user_role", session.user.role)
            putString("company_name", "PowerHub")
            putLong("active_branch_id", session.user.branchIds.firstOrNull() ?: -1L)
            putBoolean("must_change_password", session.user.mustChangePassword)
            if (remember) putString("saved_username", email.trim().lowercase()) else remove("saved_username")
            apply()
        }
        refreshCacheVisibility()
        subscriberCacheTrust.notifySessionChanged()
    }.onFailure { if (it is CancellationException) throw it } }
        }

    suspend fun changeTemporaryPassword(newPassword: String): Result<Unit> = runCatching {
        ensureActiveAccessToken()
        api.changePassword(MobileChangePasswordRequest(newPassword))
        prefs.edit().putBoolean("must_change_password", false).apply()
    }

    private fun clearSession() {
        sessionStore.clear()
        // Keep scope and offline work metadata for secure local reconciliation,
        // but do not reveal cached subscribers while logged out.
        cacheVisibility.value = false
        prefs.edit().remove("profile_user_id").remove("profile_tenant_id")
            .remove("active_branch_id").apply()
        subscriberCacheTrust.notifySessionChanged()
    }

    private fun canShowCachedData(visible: Boolean): Boolean =
        visible && !subscriberCacheTrust.isQuarantined() &&
            currentCacheScope()?.let {
                it == prefs.getString("subscriber_cache_scope", null)
            } == true

    // A different repository (Worker) can quarantine the cache without
    // changing the UI repository's own StateFlow. The shared revision signals
    // all active collectors to re-check the durable denial flag.
    val subscribersFlow: Flow<List<SubscriberEntity>> =
        combine(dao.getAllSubscribersFlow(), cacheVisibility, subscriberCacheTrust.changes) { rows, visible, _ ->
            if (canShowCachedData(visible)) rows else emptyList()
        }
    val pendingReadingsFlow: Flow<List<PendingReadingEntity>> =
        combine(dao.getAllPendingReadingsFlow(), cacheVisibility, subscriberCacheTrust.changes) { rows, visible, _ ->
            if (canShowCachedData(visible)) rows else emptyList()
        }
    val pendingPaymentsFlow: Flow<List<PendingPaymentEntity>> =
        combine(dao.getAllPendingPaymentsFlow(), cacheVisibility, subscriberCacheTrust.changes) { rows, visible, _ ->
            if (canShowCachedData(visible)) rows else emptyList()
        }
    fun getSubscriberFlow(id: String): Flow<SubscriberEntity?> =
        combine(dao.getSubscriberByIdFlow(id), cacheVisibility, subscriberCacheTrust.changes) { value, visible, _ ->
            if (canShowCachedData(visible)) value else null
        }

    // Coordinate ALL local outbox writes with login/logout and Delta scope changes.
    // Never authorize before waiting for the mutex: credentials can rotate while queued.
    suspend fun saveReading(subscriberId: String, currentReading: Double, notes: String, latitude: Double, longitude: Double, photoPath: String?, isReadingReset: Boolean, cycleRange: com.example.data.CycleDateRange, fieldVerified: Boolean = true, readingValueText: String? = null): Result<Unit> = accountScopeMutex.withLock {
        runCatching {
            requireSubscriptionForOffline()
            requireVerifiedCacheScope()
        }.exceptionOrNull()?.let { return@withLock Result.failure(it) }
        val subscriber = dao.getSubscriberById(subscriberId) ?: return@withLock Result.failure(Exception("لم يتم العثور على بيانات هذا المشترك على الجهاز."))
        if (subscriber.branchId != activeBranchId().toString()) return@withLock Result.failure(Exception("بيانات المشترك لا تتبع الفرع الحالي. حدّث القائمة قبل تسجيل القراءة."))
        val savedCycle = getSavedCycleRange()
        // Configuration can advance before Delta publishes the matching snapshot.
        // Do not use a stale UI range or a subscriber from an older cycle.
        if (cycleRange.cycleKey.isNullOrBlank() || savedCycle == null ||
            savedCycle.cycleKey != cycleRange.cycleKey ||
            savedCycle.startMillis != cycleRange.startMillis ||
            savedCycle.endMillis != cycleRange.endMillis ||
            savedCycle.timeZoneId != cycleRange.timeZoneId ||
            savedCycle.cycleType != cycleRange.cycleType ||
            subscriber.currentCycleKey != cycleRange.cycleKey) {
            return@withLock Result.failure(Exception("بيانات دورة القراءة غير متطابقة مع قائمة المشتركين. حدّث القائمة قبل تسجيل القراءة."))
        }
        val normalizedReadingText = ReadingValuePrecision.normalizeForSync(currentReading, readingValueText)
            ?: return@withLock Result.failure(Exception("القراءة يجب أن تكون رقماً صحيحاً أو تحتوي على منزلة أو منزلتين عشريتين كحد أقصى."))
        if (!isReadingReset && currentReading < subscriber.lastReading) return@withLock Result.failure(Exception("القراءة الحالية يجب أن تكون أكبر من أو تساوي القراءة السابقة."))
        // Use the same known-reading classification as the subscriber list.
        // A legacy latest-reading date within this cycle must not be ignored
        // when the explicit summary flag is absent or temporarily inconsistent.
        if (com.example.data.ReadingCycleCalculator.isSubscriberReadInCycle(subscriber, emptyList(), cycleRange)) {
            return@withLock Result.failure(Exception("تم تسجيل قراءة لهذا المشترك في دورة القراءة الحالية. حدّث القائمة ولا تسجل قراءة أخرى."))
        }
        val capturedAt = System.currentTimeMillis()
        val uploadAt = com.example.data.ReadingCycleCalculator.captureReadingInstant(cycleRange, capturedAt)
            ?: return@withLock Result.failure(Exception("انتهت صلاحية نسخة دورة القراءة المحفوظة أو لم تتطابق مع وقت القراءة. اتصل بالإنترنت لتحديث الدورة."))
        val cycleKey = cycleRange.cycleKey ?: return@withLock Result.failure(Exception("تعذر التحقق من هوية دورة القراءة الحالية. اتصل بالإنترنت وحدّث بيانات الدورة قبل تسجيل القراءة."))
        val (startText, endExclusiveText) =
            com.example.data.ReadingCycleCalculator.legacyDuplicateSearchBounds(cycleRange)
        val reading = PendingReadingEntity(subscriberId = subscriberId, currentReading = currentReading,
            readingDate = com.example.data.ReadingCycleCalculator.formatReadingMinute(capturedAt, savedCycle.timeZoneId), readingAtUtc = epochToUtc(uploadAt),
            createdAt = capturedAt, notes = notes, latitude = latitude, longitude = longitude,
            photoPath = photoPath, status = "pending", isReadingReset = isReadingReset,
            fieldVerified = fieldVerified, readingValueText = normalizedReadingText, readingCycleKey = cycleKey)
        if (!dao.insertPendingReadingIfNoReadingInCycle(reading, cycleKey, startText, endExclusiveText)) {
            return@withLock Result.failure(Exception("توجد قراءة محفوظة لهذا المشترك في دورة القراءة الحالية، محلية أو على الخادم."))
        }
        return@withLock Result.success(Unit)
    }

    // Public/manual refresh shares the upload gate with WorkManager. Otherwise a
    // concurrent branch/permission change can publish Delta during an HTTP upload.
    // Lock order stays uploadSyncMutex -> accountScopeMutex (login/logout too).
    suspend fun refreshSubscribers(): Result<Unit> =
        uploadSyncMutex.withLock { refreshSubscribersWithinUploadLock() }

    // Called only by a holder of uploadSyncMutex; never reacquire that mutex.
    private suspend fun refreshSubscribersWithinUploadLock(): Result<Unit> =
        accountScopeMutex.withLock { runCatching {
        ensureActiveAccessToken()
        val profile = api.getProfile().user
        val authenticatedSessionKey = currentMobileSessionKey()
        val sessionParts = authenticatedSessionKey?.split(':')
        // Do not accept even a 200 profile for another tenant/user. Verify BEFORE
        // clearing or binding Room, so forged/stale profile data cannot migrate the cache.
        if (sessionParts?.size != 3 ||
            sessionParts[0].toLongOrNull() != profile.tenantId ||
            sessionParts[1].toLongOrNull() != profile.id) {
            cacheVisibility.value = false
            subscriberCacheTrust.quarantine()
            error("Server profile does not match the current mobile session")
        }
        val selectedBranch = activeBranchId()
        if (selectedBranch > 0 && selectedBranch !in profile.branchIds) {
            // A 200 response can remove a branch without returning HTTP 403.
            // Persist the denial before attempting to rebind: pending offline
            // work can block a branch change and must never be deleted.
            cacheVisibility.value = false
            subscriberCacheTrust.quarantine()
        }
        val branchId = selectedBranch.takeIf { it in profile.branchIds }
            ?: profile.branchIds.firstOrNull()
            ?: run {
                cacheVisibility.value = false
                subscriberCacheTrust.quarantine()
                error("No authorized mobile branches remain for this account")
            }
        val scope = localScope(profile.id, profile.tenantId, branchId)
        bindSubscriberScope(scope)
        prefs.edit().putLong("profile_user_id", profile.id)
            .putLong("profile_tenant_id", profile.tenantId)
            .putLong("active_branch_id", branchId).apply()
        refreshCacheVisibility()
        val currentCycle = refreshReadingCycleWithinAccountLock().getOrThrow()
        val assertScopedSession = {
            check(sessionStore.isLoggedIn() &&
                currentCacheScope() == scope &&
                currentMobileSessionKey() == authenticatedSessionKey &&
                prefs.getString("subscriber_cache_scope", null) == scope) {
                "Local account or branch changed during subscriber sync"
            }
        }
        try {
            subscriberDelta.refresh(
                tenantId = profile.tenantId,
                userId = profile.id,
                branchId = branchId,
                expectedScope = scope,
                assertActiveScope = assertScopedSession,
                onCacheInvalidated = {
                    cacheVisibility.value = false
                    subscriberCacheTrust.quarantine()
                }
            )
        } catch (error: HttpException) {
            // Until platform PR #359 is merged, main exposes the old paginated
            // endpoint but not /subscribers/delta. Only its HTTP 404 enables
            // compatibility; 401/403/409 and validation failures fail closed.
            if (error.code() != 404) throw error
            val cycleKey = requireNotNull(currentCycle.cycleKey) {
                "Legacy subscriber snapshot is missing an authoritative cycle key"
            }
            val snapshot = mutableListOf<SubscriberEntity>()
            val seenIds = mutableSetOf<String>()
            val seenCursors = mutableSetOf<String>()
            var cursor: String? = null
            var pages = 0
            do {
                assertScopedSession()
                check(++pages <= 10_000) { "Legacy subscriber pagination exceeded limit" }
                val page = api.getSubscribers(branchId, 100, cursor)
                assertScopedSession()
                check(page.items.size <= 100 && page.items.all { it.id > 0 && it.branchId == branchId }) {
                    "Legacy subscriber page contains invalid or foreign branch rows"
                }
                page.items.map { it.asEntity(cycleKey) }.forEach { row ->
                    check(seenIds.add(row.id)) { "Legacy subscriber snapshot contains duplicate IDs" }
                    snapshot += row
                }
                val next = page.nextCursor?.takeIf { it.isNotBlank() }
                if (next != null) {
                    check(next.length <= 2048 && seenCursors.add(next)) {
                        "Legacy subscriber pagination cursor does not advance"
                    }
                }
                cursor = next
            } while (cursor != null)
            // No clearing on partial downloads or scope changes. The entire
            // legacy snapshot and Delta cursor reset share one Room transaction.
            assertScopedSession()
            dao.publishLegacySnapshot(snapshot)
        }
        // A failed/partial bootstrap NEVER clears persistent permission quarantine.
        subscriberCacheTrust.releaseAfterVerifiedRefresh()
        refreshCacheVisibility()
    }.onFailure {
        if (it is HttpException && it.code() in setOf(401, 403)) {
            // Authentication can be revoked before the Delta endpoint is reached
            // (for example on the mobile profile or reading-cycle request).
            cacheVisibility.value = false
            subscriberCacheTrust.quarantine()
        }
        if (it is CancellationException) throw it
    } }

    suspend fun syncAllData(onProgress: (Int, String) -> Unit): Result<SyncSummary> =
        uploadSyncMutex.withLock {
        val preflight = runCatching {
            requireSubscriptionForOffline()
            requireVerifiedCacheScope()
        }.exceptionOrNull()
        if (preflight != null) return@withLock Result.failure(preflight)
        val originalScope = currentCacheScope()
        val originalSession = currentMobileSessionKey()
        if (originalScope == null || originalSession == null) {
            return@withLock Result.failure(
                IllegalStateException("Authenticated sync scope is unavailable")
            )
        }
        val outcome = runCatching {
            ensureActiveAccessToken()
            check(currentCacheScope() == originalScope &&
                currentMobileSessionKey() == originalSession) {
                "Session changed before sync upload"
            }
            val branchId = activeBranchId()
            if (branchId <= 0) throw IllegalStateException("حدّث قائمة المشتركين أولاً لتحديد الفرع المسموح.")
            // Diagnostic delivery is independently replayable. A transient
            // failure must not block the field reader's primary reading upload.
            flushPendingSyncEventsBestEffort()
            // A process can die after status becomes "syncing", before the server ack.
            // Always replay with the SAME clientReferenceId: server idempotency resolves
            // both accepted-but-unacknowledged and not-yet-accepted operations.
            val readings = dao.readingUploadSnapshot()
            if (readings.isEmpty()) {
                // Subscription, branch and session are rechecked by refreshSubscribers().
                // WorkManager must still poll for remote changes when no readings were created.
                refreshSubscribersWithinUploadLock().getOrThrow()
                val backlog = dao.syncBacklogCounts()
                val summary = SyncSummary(0, 0, 0, backlog.outstandingPayments,
                    remainingReview = backlog.remainingReview,
                    remainingUploads = backlog.remainingUploads)
                queueSyncEvent(branchId, "sync_cycle", summary.cycleStatus(), summary)
                // A previous upload may have been acknowledged before its Delta
                // refresh failed. Compact those rows only after a verified refresh
                // and persisted sync event, without posting them again.
                dao.clearSyncedReadings()
                return@runCatching summary
            }
            var synced = 0
            var retryable = 0
            var needsReview = 0
            readings.forEachIndexed { index, reading ->
                onProgress(((index * 100) / readings.size).coerceAtLeast(5), "جارٍ إرسال قراءة ${index + 1} من ${readings.size}…")
                try {
                    requireVerifiedCacheScope()
                    check(currentCacheScope() == originalScope &&
                        currentMobileSessionKey() == originalSession) {
                        "Authenticated scope changed before reading upload"
                    }
                    if (reading.readingAtUtc == null &&
                        (reading.retryCount > 0 || reading.lastAttemptAt != null || reading.status != "pending")) {
                        // A pre-v10 attempt might already have reached the server. Its
                        // original device timezone was not stored, so a retry could
                        // silently change the immutable request timestamp.
                        throw PermanentSyncException("تحتاج هذه القراءة القديمة إلى مطابقة مع الخادم قبل إعادة إرسالها.")
                    }
                    // Pin before recording the attempt: a process stop between the
                    // two writes must not turn an untouched legacy row into an
                    // ambiguous, unpinned in-flight operation.
                    val readingAtUtc = dao.getOrPinReadingAtUtc(reading.localId,
                        reading.readingAtUtc ?: localDateToUtc(reading.readingDate))
                    dao.updateReadingSyncState(reading.localId, "syncing", reading.retryCount, null, System.currentTimeMillis())
                    val image = reading.photoPath?.let { loadImagePayload(it) ?: throw PermanentSyncException("تعذر العثور على صورة القراءة أو تجاوزت 5 ميغابايت.") }
                    val response = api.createReading(MobileReadingRequest(reading.clientReferenceId, branchId, reading.subscriberId.toLong(), ReadingValuePrecision.normalizeForSync(reading.currentReading, reading.readingValueText)
                        ?: throw PermanentSyncException("القراءة يجب أن تكون رقماً صحيحاً أو تحتوي على منزلة أو منزلتين عشريتين كحد أقصى."), readingAtUtc, if (image == null) "manual" else "photo", reading.isReadingReset, reading.fieldVerified, reading.latitude.takeIf { it != 0.0 }, reading.longitude.takeIf { it != 0.0 }, image?.first, image?.second, reading.notes.ifBlank { null }))
                    requireVerifiedCacheScope()
                    check(currentCacheScope() == originalScope &&
                        currentMobileSessionKey() == originalSession) {
                        "Authenticated scope changed during reading upload"
                    }
                    if (OfflineSyncPolicy.isConfirmedReading(response.id, response.status)) { dao.updateReadingSyncState(reading.localId, "synced", reading.retryCount, null, System.currentTimeMillis()); synced++ }
                    else {
                        val message = "رفض الخادم تأكيد القراءة؛ ستُعاد المحاولة تلقائياً."
                        dao.updateReadingSyncState(reading.localId, "retryable", reading.retryCount + 1, message, System.currentTimeMillis())
                        queueSyncEvent(branchId, "sync_error", "retryable", SyncSummary(0, 1, 0), "READING_SYNC_UNCONFIRMED", message)
                        retryable++
                    }
                } catch (cancelled: CancellationException) {
                    // Roll back the local in-flight status even in a cancelled coroutine.
                    // On a process crash, the next cycle also accepts leftover "syncing".
                    runCatching {
                        withContext(NonCancellable) {
                            dao.updateReadingSyncState(
                                reading.localId, "retryable", reading.retryCount + 1,
                                "توقفت المزامنة، ستتم إعادة المحاولة بأمان.", System.currentTimeMillis()
                            )
                        }
                    }
                    throw cancelled
                } catch (error: Exception) {
                    // Authorization revocation is a whole-batch failure, not a
                    // bad reading. Conceal cached tenant data, keep the original
                    // in-flight operation/key and NEVER upload the next reading.
                    if (error is HttpException &&
                        OfflineSyncPolicy.mustAbortBatchAndQuarantine(error.code())) {
                        cacheVisibility.value = false
                        subscriberCacheTrust.quarantine()
                        throw error
                    }
                    // A changed account/session is not a per-reading network failure.
                    // Leave the original outbox untouched for recovery by its owner.
                    if (currentCacheScope() != originalScope ||
                        currentMobileSessionKey() != originalSession ||
                        subscriberCacheTrust.isQuarantined()) throw error
                    val issue = classifySyncFailure(error)
                    dao.updateReadingSyncState(reading.localId, issue.status, reading.retryCount + 1, issue.message, System.currentTimeMillis())
                    val diagnosticCode = issue.errorCode
                        ?: if (issue.status == "needs_review") "READING_SYNC_REVIEW" else "READING_SYNC_RETRY"
                    queueSyncEvent(branchId, "sync_error", issue.status, SyncSummary(0, if (issue.status == "needs_review") 0 else 1, if (issue.status == "needs_review") 1 else 0), diagnosticCode, issue.message)
                    if (issue.status == "needs_review") needsReview++ else retryable++
                }
            }
            // Keep acknowledged local reading records until the full Delta download
            // succeeds. An interrupted download must NOT prematurely clear evidence
            // for the just-uploaded operations.
            // The download is part of this sync attempt. If it fails, return an
            // explicit retryable failure; do not falsely claim complete synchronization.
            // All posted readings remain idempotent by clientOperationId.
            refreshSubscribersWithinUploadLock().getOrThrow()
            // Report the complete local review backlog separately from the
            // new outcomes in this attempt. Sync-event counts remain per attempt.
            val backlog = dao.syncBacklogCounts()
            val summary = SyncSummary(synced, retryable, needsReview, backlog.outstandingPayments,
                remainingReview = backlog.remainingReview,
                remainingUploads = backlog.remainingUploads)
            queueSyncEvent(branchId, "sync_cycle", summary.cycleStatus(), summary)
            // Compact only after verified Delta and persisted sync event. Do not
            // announce 100% if the final local cleanup fails.
            dao.clearSyncedReadings()
            onProgress(100, summary.message())
            summary
        }
        outcome.exceptionOrNull()?.let { failure ->
            if (failure is CancellationException) throw failure
            // Authentication may also be rejected before the first reading upload
            // by token refresh or sync-event delivery. Persist cache quarantine
            // regardless of which step raised the 401/403.
            if (failure is HttpException &&
                OfflineSyncPolicy.mustAbortBatchAndQuarantine(failure.code())) {
                cacheVisibility.value = false
                subscriberCacheTrust.quarantine()
            }
        }
        if (outcome.isFailure &&
            currentCacheScope() == originalScope &&
            currentMobileSessionKey() == originalSession &&
            !subscriberCacheTrust.isQuarantined()) {
            activeBranchId().takeIf { it > 0 }?.let { branchId ->
                queueSyncEvent(branchId, "sync_error", "retryable",
                    SyncSummary(0, 0, 0), "SYNC_CYCLE_ERROR",
                    outcome.exceptionOrNull()?.message)
            }
        }
        outcome
    }

    suspend fun requeueReadingForReview(localId: Int) = accountScopeMutex.withLock {
        requireVerifiedCacheScope()
        dao.requeueReadingForReview(localId)
    }

    private suspend fun queueSyncEvent(branchId: Long, eventType: String, status: String, summary: SyncSummary, errorCode: String? = null, errorMessage: String? = null) {
        dao.insertPendingSyncEvent(PendingSyncEventEntity(branchId = branchId, eventType = eventType, status = status, syncedCount = summary.synced, retryableCount = summary.retryable, needsReviewCount = summary.needsReview, errorCode = errorCode, errorMessage = errorMessage?.take(1500)))
        flushPendingSyncEventsBestEffort()
    }

    private suspend fun flushPendingSyncEventsBestEffort() {
        try {
            flushPendingSyncEvents()
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (failure: Exception) {
            // Authorization changes must reach the whole-batch quarantine path,
            // even when the event is the last upload in this sync cycle.
            if (failure is HttpException &&
                OfflineSyncPolicy.mustAbortBatchAndQuarantine(failure.code())) throw failure
            // The durable local event remains available for a later replay.
        }
    }

    private suspend fun flushPendingSyncEvents() {
        dao.getPendingSyncEvents().forEach { event ->
            val response = api.createSyncEvent(MobileSyncEventRequest(event.eventKey, event.branchId, event.eventType, event.status, event.syncedCount, event.retryableCount, event.needsReviewCount, event.errorCode, event.errorMessage, BuildConfig.VERSION_NAME, deviceLabel(), epochToUtc(event.createdAt)))
            // A transport success without a persisted event identity is not
            // an acknowledgement. Retain the original event key and payload.
            check(response.id > 0) { "لم يتأكد حفظ سجل المزامنة؛ ستعاد المحاولة بنفس معرف الحدث." }
            dao.deletePendingSyncEvent(event.localId)
        }
    }


    private fun loadImagePayload(path: String): Pair<String, String>? {
        val file = File(path)
        if (!file.exists() || !file.isFile || file.length() <= 0 || file.length() > 5 * 1024 * 1024) return null
        val mime = when (file.extension.lowercase(Locale.US)) {
            "png" -> "image/png"
            "webp" -> "image/webp"
            else -> "image/jpeg"
        }
        return Base64.encodeToString(file.readBytes(), Base64.NO_WRAP) to mime
    }

    private fun localDateToUtc(value: String): String {
        val formatter = SimpleDateFormat("yyyy-MM-dd HH:mm", Locale.US).apply { isLenient = false }
        val position = ParsePosition(0)
        val parsed = formatter.parse(value, position)
        // Do not normalize impossible dates, accept trailing text, or invent
        // an instant for an invalid legacy record. Preserve it for review.
        if (parsed == null || position.index != value.length || formatter.format(parsed) != value) {
            throw PermanentSyncException("تاريخ القراءة المحلية غير صالح، تحتاج القراءة إلى مراجعة الفني.")
        }
        return epochToUtc(parsed.time)
    }

    private fun epochToUtc(value: Long): String = SimpleDateFormat("yyyy-MM-dd'T'HH:mm:ss.SSS'Z'", Locale.US).apply { timeZone = TimeZone.getTimeZone("UTC") }.format(Date(value))

    private fun deviceLabel(): String = "${Build.MANUFACTURER} ${Build.MODEL}".trim().take(160).ifBlank { "Android Field Reader" }


    private class PermanentSyncException(message: String) : IllegalStateException(message)

    private suspend fun logoutRemote() {
        try {
            if (sessionStore.isLoggedIn()) {
                ensureActiveAccessToken()
                api.logout()
            }
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (_: Exception) {
            // Offline logout still clears local credentials; never wipe the outbox.
        }
    }

    suspend fun logout() = uploadSyncMutex.withLock {
        // No authentication mutation is allowed while an upload is in flight.
        // Lock ordering matches login, avoiding deadlocks with Delta refresh.
        accountScopeMutex.withLock {
            logoutRemote()
            clearSession()
        }
    }

    private fun classifySyncFailure(error: Exception) = when (error) {
        is PermanentSyncException -> com.example.data.OfflineSyncIssue("needs_review", error.message ?: "تحتاج القراءة إلى مراجعة الفني.")
        is IOException -> OfflineSyncPolicy.forNetworkFailure()
        is HttpException -> {
            val serverError = parseServerApiError(error)
            val fallback = OfflineSyncPolicy.forHttpStatus(error.code(), serverError?.code)
            val code = serverError?.code ?: "HTTP_${error.code()}"
            val message = serverError?.message?.takeIf { it.isNotBlank() } ?: fallback.message
            val details = serverError?.details?.takeIf { it.isNotBlank() }
            val diagnosticMessage = buildString {
                append(message)
                if (!details.isNullOrBlank()) append(" — ").append(details)
                append(" [").append(code).append("]")
            }.take(700)
            com.example.data.OfflineSyncIssue(fallback.status, diagnosticMessage, code)
        }
        else -> com.example.data.OfflineSyncIssue("retryable", error.message?.take(300) ?: "تعذر إرسال القراءة؛ ستُعاد المحاولة تلقائياً.")
    }
}

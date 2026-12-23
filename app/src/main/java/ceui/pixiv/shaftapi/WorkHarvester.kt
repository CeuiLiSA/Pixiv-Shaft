package ceui.pixiv.shaftapi

import android.os.SystemClock
import ceui.loxia.Novel
import ceui.loxia.User
import ceui.pixiv.api.Client
import ceui.pixiv.api.model.Illust
import ceui.pixiv.config.RemoteAppConfig
import ceui.pixiv.session.SessionManager
import com.google.gson.Gson
import com.google.gson.JsonArray
import com.google.gson.JsonObject
import com.tencent.mmkv.MMKV
import java.io.ByteArrayOutputStream
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.security.MessageDigest
import java.util.concurrent.atomic.AtomicBoolean
import java.util.zip.GZIPOutputStream
import javax.inject.Inject
import javax.inject.Singleton
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineExceptionHandler
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.RequestBody.Companion.toRequestBody
import retrofit2.Response
import timber.log.Timber

/**
 * Two-stage crowd-sourced Pixiv metadata harvester (`POST /v1/works/harvest/{probe,ingest}`).
 *
 * Covers four entity kinds so `nanami` receives a complete, deduplicated stream for downstream
 * PROD databases:
 * - `illust` (covers illust, manga, and ugoira via Pixiv's `type` field)
 * - `novel`
 * - `user` (public user summary from user lists, comments, and work authors)
 * - `user_detail` (full public artist profile: `user` + `profile` + `workspace` + `profile_publicity`)
 *
 * Design invariants:
 * 1. **Zero UI / Pixiv API latency.** `observe*()` methods perform cheap volatile enabled checks
 *    and push immutable snapshots into a bounded IO queue.
 * 2. **Fail-closed & remotely tunable.** Inactive until `/v1/config` explicitly advertises
 *    `workHarvest.enabled = true`, and obeys server-supplied thresholds & sampling rate.
 *    Both GitHub and Google/Lite channels participate.
 * 3. **Minimal server load & maximum throughput.** Local bounded FIFO cache (persisted compactly
 *    in MMKV) suppresses repeats before probing; Stage 1 probes only IDs (~1.5 KiB for 150 IDs);
 *    Stage 2 deduplicates redundant bare authors already embedded in wanted works, packs chunks
 *    under both item-count and uncompressed byte caps (preventing HTTP 413 on large multi-page
 *    manga), gzip-compresses, and strips all viewer-specific/private fields.
 * 4. **Never throws or piles up memory.** Strictly bounded queue, single-flight bounded drain loop,
 *    exponential backoff on 429/5xx/backpressure, and safe failure semantics (failed Stage-2
 *    ingests never poison the local seen cache for wanted items).
 */
@Singleton
class WorkHarvester internal constructor(
    private val configProvider: () -> WorkHarvestConfig,
    private val onServerDisabled: () -> Unit,
    private val transport: WorkHarvestTransport,
    private val seenStore: WorkHarvestSeenStore,
    private val hmacConfigured: () -> Boolean,
    private val hmacSigner: (String) -> String,
    private val elapsedRealtimeMs: () -> Long,
    private val gsonProvider: () -> Gson,
    private val maxChunkUncompressedBytes: Int = MAX_CHUNK_UNCOMPRESSED_BYTES,
    private val loggedInUidProvider: () -> Long = { 0L },
) {

    @Inject
    constructor(
        remoteAppConfig: RemoteAppConfig,
        sessionManager: SessionManager,
    ) : this(
        configProvider = { remoteAppConfig.workHarvestConfig },
        onServerDisabled = { remoteAppConfig.markWorkHarvestDisabled() },
        transport = DefaultWorkHarvestTransport,
        seenStore = MmkvWorkHarvestSeenStore(),
        hmacConfigured = { ShaftHmac.isConfigured },
        hmacSigner = { ShaftHmac.signHex(it) },
        elapsedRealtimeMs = { SystemClock.elapsedRealtime() },
        gsonProvider = { defaultGson },
        loggedInUidProvider = {
            try {
                sessionManager.loggedInUid
            } catch (_: Throwable) {
                0L
            }
        },
    )

    companion object {
        private val defaultGson: Gson by lazy { Gson() }
        internal const val TAG = "WorkHarvester"
        internal const val KIND_ILLUST = "illust"
        internal const val KIND_NOVEL = "novel"
        internal const val KIND_USER = "user"
        internal const val KIND_USER_DETAIL = "user_detail"
        internal const val MAX_PENDING = 1200
        internal const val FLUSH_INTERVAL_MS = 15_000L
        internal const val MAX_ITEM_BYTES = 120_000
        internal const val MAX_CHUNK_UNCOMPRESSED_BYTES = 1_500_000
        private const val MAX_DRAIN_BATCHES_FOREGROUND = 4
        private const val MAX_DRAIN_BATCHES_BACKGROUND = 6
        private const val BASE_BACKOFF_MS = 30_000L
        private const val BACKPRESSURE_BACKOFF_MS = 60_000L
        private const val MAX_BACKOFF_MS = 10 * 60_000L
        private const val DISABLED_PAUSE_MS = 30 * 60_000L
        private const val DISK_PAUSED_BACKOFF_MS = 10 * 60_000L
        private val JSON_MEDIA_TYPE = "application/json; charset=utf-8".toMediaType()
        private val PLACEHOLDER_URL_REGEX = Regex("/common/images/(?:limit_|no_profile)", RegexOption.IGNORE_CASE)
        private val VIEWER_TOP_KEYS = setOf(
            "is_bookmarked",
            "is_muted",
            "is_followed",
            "isRelated",
            "trendingScore",
            "isWebCaptionEmpty",
            "isLocalSaved",
            "viewable",
            "contentOrder",
            "display_text",
        )
        private val VIEWER_USER_KEYS = setOf(
            "is_followed",
            "is_muted",
            "is_access_blocking_user",
            "mail_address",
            "password",
            "is_login",
            "lastTokenTime",
            "is_mail_authorized",
            "require_policy_agreement",
            "gender",
            "user_id",
            "x_restrict",
            "pixiv_id",
        )

        /** Packs `(kind, id)` into a single 64-bit key (bits 60..61 encode the 4 kinds). */
        internal fun packKey(kind: String, id: Long): Long {
            val kindBits = when (kind) {
                KIND_NOVEL -> 1L
                KIND_USER -> 2L
                KIND_USER_DETAIL -> 3L
                else -> 0L
            }
            return (kindBits shl 60) or (id and 0x0FFF_FFFF_FFFF_FFFFL)
        }

        /**
         * Deterministic population sampling bucket in `0 until 10_000`.
         *
         * Using a deterministic hash of `(kind, id)` instead of per-device randomness ensures
         * that a fractional sample rate samples that fraction of distinct low-bookmark works
         * globally rather than letting 100 devices roll 100 independent dice on the same work.
         */
        internal fun sampleBucket(kind: String, id: Long): Int {
            var z = packKey(kind, id) + -7046029254386353131L // 0x9e3779b97f4a7c15
            z = (z xor (z ushr 30)) * -4658895280553007687L // 0xbf58476d1ce4e5b9
            z = (z xor (z ushr 27)) * -7723592293110705685L // 0x94d049bb133111eb
            z = z xor (z ushr 31)
            return ((z and Long.MAX_VALUE) % 10_000L).toInt()
        }

        internal fun passesQualityGate(
            kind: String,
            id: Long,
            bookmarks: Int,
            config: WorkHarvestConfig,
        ): Boolean {
            val minBookmarks = if (kind == KIND_NOVEL) {
                config.minNovelBookmarks.coerceAtLeast(0)
            } else {
                config.minIllustBookmarks.coerceAtLeast(0)
            }
            if (bookmarks >= minBookmarks) return true
            val rate = config.lowSampleRate.coerceIn(0.0, 1.0)
            if (rate <= 0.0) return false
            if (rate >= 1.0) return true
            val threshold = (rate * 10_000.0).toInt().coerceIn(0, 10_000)
            return sampleBucket(kind, id) < threshold
        }

        internal fun isEligibleIllust(illust: Illust): Boolean {
            if (illust.id <= 0L) return false
            if (illust.visible == false) return false
            if ((illust.restrict ?: 0) != 0) return false
            val uid = illust.user?.id ?: 0L
            if (uid <= 0L) return false
            if (illust.title == null) return false
            val img = illust.image_urls ?: return false
            val sampleUrl = img.square_medium ?: img.medium ?: img.large ?: return false
            if (!sampleUrl.startsWith("https://")) return false
            if (PLACEHOLDER_URL_REGEX.containsMatchIn(sampleUrl)) return false
            return true
        }

        internal fun isEligibleNovel(novel: Novel): Boolean {
            if (novel.id <= 0L) return false
            if (novel.visible == false) return false
            if ((novel.restrict ?: 0) != 0 || novel.is_mypixiv_only == true) return false
            val uid = novel.user?.id ?: 0L
            if (uid <= 0L) return false
            if (novel.title == null) return false
            val sampleUrl = novel.image_urls?.let { it.square_medium ?: it.medium ?: it.large }
            if (sampleUrl != null && PLACEHOLDER_URL_REGEX.containsMatchIn(sampleUrl)) return false
            return true
        }

        internal fun isEligibleUser(user: User): Boolean {
            if (user.id <= 0L) return false
            return !user.name.isNullOrBlank() || !user.account.isNullOrBlank()
        }

        internal fun isEligibleUserDetail(snapshot: UserDetailSnapshot): Boolean {
            if (snapshot.id <= 0L || snapshot.profile == null) return false
            return isEligibleUser(snapshot.user) && snapshot.user.id == snapshot.id
        }

        internal fun sanitizeToJsonObject(gson: Gson, kind: String, payload: Any): JsonObject? {
            val element = runCatching { gson.toJsonTree(payload) }.getOrNull() ?: return null
            if (!element.isJsonObject) return null
            val obj = element.asJsonObject
            if (kind == KIND_USER) {
                for (key in VIEWER_USER_KEYS) {
                    obj.remove(key)
                }
                return obj
            }
            for (key in VIEWER_TOP_KEYS) {
                obj.remove(key)
            }
            val userElem = obj.get("user")
            if (userElem != null && userElem.isJsonObject) {
                val userObj = userElem.asJsonObject
                for (key in VIEWER_USER_KEYS) {
                    userObj.remove(key)
                }
            }
            if (kind == KIND_USER_DETAIL) {
                sanitizeProfileByPublicity(obj)
            }
            return obj
        }

        private val PUBLICITY_DEMOGRAPHIC_KEYS = setOf(
            "gender",
            "region",
            "job",
            "birth_year",
            "birth_day",
        )
        private val NUMERIC_CODE_REGEX = Regex("^\\d+$")

        private fun sanitizeProfileByPublicity(detailObj: JsonObject) {
            val profileElem = detailObj.get("profile")
            if (profileElem == null || !profileElem.isJsonObject) return
            val profile = profileElem.asJsonObject
            val pub = detailObj.get("profile_publicity")?.takeIf { it.isJsonObject }?.asJsonObject
            fun isPublic(field: String): Boolean {
                val v = pub?.get(field) ?: return false
                return v.isJsonPrimitive && v.asJsonPrimitive.isString && v.asString == "public"
            }
            if (!isPublic("gender")) {
                profile.remove("gender")
            }
            if (!isPublic("region")) {
                profile.remove("region")
                profile.remove("address_id")
                profile.remove("country_code")
            }
            if (!isPublic("job")) {
                profile.remove("job")
                profile.remove("job_id")
            }
            val birthYearPublic = isPublic("birth_year")
            val birthDayPublic = isPublic("birth_day")
            if (!birthYearPublic) profile.remove("birth_year")
            if (!birthDayPublic) profile.remove("birth_day")
            if (!birthYearPublic || !birthDayPublic) profile.remove("birth")
            val pawooElem = pub?.get("pawoo")
            if (pawooElem != null && pawooElem.isJsonPrimitive && pawooElem.asJsonPrimitive.isBoolean && !pawooElem.asBoolean) {
                profile.remove("pawoo_url")
            }
            // Pixiv /v2/user/detail only returns numeric publicity codes ("0"/"1"/"2") for the
            // logged-in user's own profile settings; strip them so personal privacy toggles are
            // never uploaded even if a self-profile response slips through.
            if (pub != null) {
                for (key in PUBLICITY_DEMOGRAPHIC_KEYS) {
                    val elem = pub.get(key) ?: continue
                    val raw = if (elem.isJsonPrimitive) elem.asJsonPrimitive.asString.trim() else ""
                    if (NUMERIC_CODE_REGEX.matches(raw)) {
                        pub.remove(key)
                    }
                }
            }
        }

        internal fun gzipBytes(raw: ByteArray): ByteArray {
            val out = ByteArrayOutputStream(raw.size / 3 + 64)
            GZIPOutputStream(out).use { it.write(raw) }
            return out.toByteArray()
        }

        internal fun sha256Hex(bytes: ByteArray): String {
            val digest = MessageDigest.getInstance("SHA-256").digest(bytes)
            val hex = StringBuilder(digest.size * 2)
            for (b in digest) {
                hex.append(String.format("%02x", b))
            }
            return hex.toString()
        }
    }

    /** Immutable snapshot of a public Pixiv `user/detail` response (`UserResponse` / `UserDetailResponse`). */
    data class UserDetailSnapshot(
        val id: Long,
        val user: User,
        val profile: Any?,
        val profile_publicity: Any? = null,
        val workspace: Any? = null,
        val disabled_links: List<String>? = null,
    )

    internal data class Candidate(
        val kind: String,
        val id: Long,
        val payload: Any,
        val embeddedUserId: Long = 0L,
    )

    private data class SerializedItem(
        val key: Long,
        val embeddedUserId: Long,
        val wrapper: JsonObject,
        val byteSize: Int,
    )

    private val initialized = AtomicBoolean(false)
    private val flushing = AtomicBoolean(false)
    private val backgroundFlushRequested = AtomicBoolean(false)
    private val mutex = Mutex()
    private val pending = LinkedHashMap<Long, Candidate>()

    @Volatile
    private var nextAllowedAtMs: Long = 0L

    @Volatile
    private var consecutiveFailures: Int = 0

    private val scope = CoroutineScope(
        SupervisorJob() + Dispatchers.IO +
            CoroutineExceptionHandler { _, e -> Timber.tag(TAG).e(e, "uncaught in work harvester scope") },
    )

    /**
     * Idempotent. Called from [ceui.lisa.activities.Shaft.onCreate] right after
     * [RemoteAppConfig.start] so cold-start home feeds are observed immediately with zero
     * main-thread IO (MMKV warm-up runs asynchronously on [Dispatchers.IO]).
     */
    fun start() {
        if (!initialized.compareAndSet(false, true)) return
        scope.launch {
            runCatching { seenStore.warmUp() }
                .onFailure { Timber.tag(TAG).w(it, "failed to load persisted seen cache") }
            while (isActive) {
                try {
                    delay(FLUSH_INTERVAL_MS)
                    flushInternal(reason = "tick")
                } catch (ce: CancellationException) {
                    throw ce
                } catch (t: Throwable) {
                    Timber.tag(TAG).w(t, "work harvest tick failed; continuing")
                }
            }
        }
    }

    /** Fast non-blocking hook called when any Pixiv API illust/manga response is decoded. */
    fun observeIllusts(illusts: List<Illust>?) {
        if (illusts.isNullOrEmpty() || !canAcceptNow()) return
        val cfg = configProvider()
        if (!cfg.enabled) return
        val accepted = ArrayList<Candidate>(illusts.size)
        val copiedAuthors = HashMap<Long, User>()
        for (item in illusts) {
            if (!isEligibleIllust(item)) continue
            val copiedAuthor = item.user?.let { author ->
                copiedAuthors.getOrPut(author.id) { author.copy() }
            }
            if (!passesQualityGate(KIND_ILLUST, item.id, item.total_bookmarks ?: 0, cfg)) continue
            // Snapshot mutable nested `User` so UI follow-state toggles cannot race with background
            // Gson serialization.
            val snapshot = if (copiedAuthor != null) item.copy(user = copiedAuthor) else item
            accepted.add(
                Candidate(
                    kind = KIND_ILLUST,
                    id = item.id,
                    payload = snapshot,
                    embeddedUserId = copiedAuthor?.id ?: 0L,
                ),
            )
        }
        for (author in copiedAuthors.values) {
            if (isEligibleUser(author)) {
                accepted.add(Candidate(KIND_USER, author.id, author))
            }
        }
        if (accepted.isEmpty()) return
        enqueueCandidates(accepted, cfg)
    }

    /** Fast non-blocking hook called when any Pixiv API novel response is decoded. */
    fun observeNovels(novels: List<Novel>?) {
        if (novels.isNullOrEmpty() || !canAcceptNow()) return
        val cfg = configProvider()
        if (!cfg.enabled) return
        val accepted = ArrayList<Candidate>(novels.size)
        val copiedAuthors = HashMap<Long, User>()
        for (item in novels) {
            if (!isEligibleNovel(item)) continue
            val copiedAuthor = item.user?.let { author ->
                copiedAuthors.getOrPut(author.id) { author.copy() }
            }
            if (!passesQualityGate(KIND_NOVEL, item.id, item.total_bookmarks ?: 0, cfg)) continue
            // Novel and its nested User have mutable var fields; snapshot once before leaving decode thread.
            val snapshot = item.copy(user = copiedAuthor)
            accepted.add(
                Candidate(
                    kind = KIND_NOVEL,
                    id = item.id,
                    payload = snapshot,
                    embeddedUserId = copiedAuthor?.id ?: 0L,
                ),
            )
        }
        for (author in copiedAuthors.values) {
            if (isEligibleUser(author)) {
                accepted.add(Candidate(KIND_USER, author.id, author))
            }
        }
        if (accepted.isEmpty()) return
        enqueueCandidates(accepted, cfg)
    }

    /** Fast non-blocking hook called when public Pixiv user lists/comments are decoded. */
    fun observeUsers(users: List<User>?) {
        if (users.isNullOrEmpty() || !canAcceptNow()) return
        val cfg = configProvider()
        if (!cfg.enabled) return
        val accepted = ArrayList<Candidate>(users.size)
        val seenIds = HashSet<Long>()
        for (user in users) {
            if (!isEligibleUser(user) || !seenIds.add(user.id)) continue
            // User has mutable var fields (is_followed, etc.); copy once before leaving decode thread.
            accepted.add(Candidate(KIND_USER, user.id, user.copy()))
        }
        if (accepted.isEmpty()) return
        enqueueCandidates(accepted, cfg)
    }

    /** Fast non-blocking hook called when a full public Pixiv `user/detail` response is decoded. */
    fun observeUserDetail(snapshot: UserDetailSnapshot?) {
        if (snapshot == null || !canAcceptNow()) return
        val selfUid = loggedInUidProvider()
        if (selfUid > 0L && snapshot.id == selfUid) return
        val cfg = configProvider()
        if (!cfg.enabled) return
        if (!isEligibleUserDetail(snapshot)) return
        enqueueCandidates(
            listOf(Candidate(KIND_USER_DETAIL, snapshot.id, snapshot, embeddedUserId = snapshot.id)),
            cfg,
        )
    }

    /**
     * Best-effort manual flush (e.g. app backgrounding or tests).
     * When [forcePersist] is true, drains buffered batches (up to [MAX_DRAIN_BATCHES_BACKGROUND])
     * and forces dirty seen-cache entries to MMKV even if the periodic interval has not elapsed.
     */
    @JvmOverloads
    fun flushNow(forcePersist: Boolean = false) {
        if (!initialized.get()) return
        scope.launch {
            flushInternal(
                reason = if (forcePersist) "background" else "manual",
                forcePersist = forcePersist,
            )
        }
    }

    private fun canAcceptNow(): Boolean {
        if (!initialized.get()) return false
        if (!hmacConfigured()) return false
        return elapsedRealtimeMs() >= nextAllowedAtMs
    }

    private fun enqueueCandidates(items: List<Candidate>, cfg: WorkHarvestConfig) {
        scope.launch {
            val triggerFlush = enqueueCandidatesInternal(items, cfg)
            if (triggerFlush) flushInternal(reason = "threshold")
        }
    }

    internal suspend fun enqueueCandidatesInternal(
        items: List<Candidate>,
        cfg: WorkHarvestConfig = configProvider(),
    ): Boolean {
        // Ensure persisted seen IDs are loaded before the first lookup even if a cold-start
        // response arrives before start()'s coroutine executes warmUp().
        runCatching { seenStore.warmUp() }
            .onFailure { Timber.tag(TAG).w(it, "failed to warm up seen cache") }
        val probeBatch = cfg.probeBatchSize.coerceIn(10, 300)
        return mutex.withLock {
            for (item in items) {
                val key = packKey(item.kind, item.id)
                if (seenStore.contains(key)) continue
                if (pending.containsKey(key)) continue
                if (pending.size >= MAX_PENDING) {
                    val eldestKey = pending.keys.firstOrNull()
                    if (eldestKey != null) pending.remove(eldestKey)
                }
                pending[key] = item
            }
            pending.size >= probeBatch
        }
    }

    internal suspend fun flushInternal(reason: String, forcePersist: Boolean = false) {
        if (forcePersist) backgroundFlushRequested.set(true)
        if (!hmacConfigured()) return
        val cfg = configProvider()
        if (!cfg.enabled) return
        if (elapsedRealtimeMs() < nextAllowedAtMs) {
            if (backgroundFlushRequested.getAndSet(false) || forcePersist) {
                runCatching { seenStore.persistIfDirty(force = true) }
            }
            return
        }
        if (!flushing.compareAndSet(false, true)) return

        var forceMode = forcePersist
        try {
            var batchIdx = 0
            while (true) {
                if (backgroundFlushRequested.get()) forceMode = true
                val maxBatches = if (forceMode) MAX_DRAIN_BATCHES_BACKGROUND else MAX_DRAIN_BATCHES_FOREGROUND
                if (batchIdx >= maxBatches) break
                val liveCfg = configProvider()
                if (!liveCfg.enabled) break
                if (elapsedRealtimeMs() < nextAllowedAtMs) break
                val probeBatchSize = liveCfg.probeBatchSize.coerceIn(10, 300)
                val batch = mutex.withLock {
                    if (pending.isEmpty()) {
                        emptyList()
                    } else if (batchIdx > 0 && !forceMode && pending.size < probeBatchSize) {
                        // In foreground, only continue draining while another full batch is queued;
                        // partial remainders wait for the next 15s tick or background flush.
                        emptyList()
                    } else {
                        val taken = ArrayList<Candidate>(minOf(pending.size, probeBatchSize))
                        val iter = pending.entries.iterator()
                        while (iter.hasNext() && taken.size < probeBatchSize) {
                            val next = iter.next().value
                            iter.remove()
                            // Skip items learned during an earlier batch in this drain loop.
                            if (!seenStore.contains(packKey(next.kind, next.id))) {
                                taken.add(next)
                            }
                        }
                        taken
                    }
                }
                batchIdx++
                if (batch.isEmpty()) {
                    val hasMore = mutex.withLock {
                        if (forceMode) pending.isNotEmpty() else pending.size >= probeBatchSize
                    }
                    if (!hasMore) break
                    continue
                }
                val ok = flushSingleBatch(batch, liveCfg, reason)
                if (!ok) break
            }
        } finally {
            val shouldForcePersist = backgroundFlushRequested.getAndSet(false) || forceMode
            runCatching { seenStore.persistIfDirty(force = shouldForcePersist) }
            flushing.set(false)
            // Catch a background flush signal that arrived just before releasing `flushing`.
            if (backgroundFlushRequested.getAndSet(false)) {
                runCatching { seenStore.persistIfDirty(force = true) }
            }
        }
    }

    private suspend fun flushSingleBatch(
        batch: List<Candidate>,
        cfg: WorkHarvestConfig,
        reason: String,
    ): Boolean {
        val illustIds = ArrayList<Long>()
        val novelIds = ArrayList<Long>()
        val userIds = ArrayList<Long>()
        val userDetailIds = ArrayList<Long>()
        val byKey = HashMap<Long, Candidate>(batch.size * 2)
        for (c in batch) {
            byKey[packKey(c.kind, c.id)] = c
            when (c.kind) {
                KIND_NOVEL -> novelIds.add(c.id)
                KIND_USER -> userIds.add(c.id)
                KIND_USER_DETAIL -> userDetailIds.add(c.id)
                else -> illustIds.add(c.id)
            }
        }

        val probeResp = try {
            transport.probe(
                WorkHarvestProbeReq(
                    illust = illustIds,
                    novel = novelIds,
                    user = userIds,
                    user_detail = userDetailIds,
                ),
            )
        } catch (ce: CancellationException) {
            throw ce
        } catch (t: Throwable) {
            recordFailureBackoff("probe_error", t)
            return false
        }

        if (!probeResp.isSuccessful) {
            handleHttpFailure("probe", probeResp)
            return false
        }

        val body = probeResp.body()
        if (body == null || !body.ok) {
            recordFailureBackoff("probe_bad_body", null)
            return false
        }
        if (!body.paused.isNullOrEmpty()) {
            nextAllowedAtMs = elapsedRealtimeMs() + pauseBackoffMs(body.paused)
            Timber.tag(TAG).i("probe paused by server: %s", body.paused)
            return false
        }

        val wantedKeys = HashSet<Long>()
        val wantedRich = ArrayList<Candidate>()
        val wantedUsers = ArrayList<Candidate>()

        // Collect rich records (illust/novel/user_detail) first so we can skip redundant bare
        // `user` uploads whose author is already embedded inside a wanted record in this flush.
        fun collectRich(kind: String, ids: List<Long>?) {
            ids?.forEach { id ->
                val key = packKey(kind, id)
                byKey[key]?.let {
                    if (wantedKeys.add(key)) wantedRich.add(it)
                }
            }
        }
        collectRich(KIND_ILLUST, body.want?.illust)
        collectRich(KIND_NOVEL, body.want?.novel)
        collectRich(KIND_USER_DETAIL, body.want?.user_detail)

        val embeddedAuthorUids = HashSet<Long>(wantedRich.size * 2)
        for (c in wantedRich) {
            if (c.embeddedUserId > 0L) embeddedAuthorUids.add(c.embeddedUserId)
        }
        body.want?.user?.forEach { uid ->
            val key = packKey(KIND_USER, uid)
            val candidate = byKey[key] ?: return@forEach
            if (wantedKeys.add(key) && uid !in embeddedAuthorUids) {
                wantedUsers.add(candidate)
            }
        }

        // Only mark items the server confirmed it ALREADY has. Wanted items (and embedded author
        // keys) are marked per-chunk AFTER Stage-2 ingest succeeds so transient ingest failures
        // never permanently poison the local seen cache.
        val alreadyKnownKeys = byKey.keys.filter { it !in wantedKeys }
        if (alreadyKnownKeys.isNotEmpty()) {
            seenStore.markAll(alreadyKnownKeys)
        }

        val wanted = ArrayList<Candidate>(wantedRich.size + wantedUsers.size)
        wanted.addAll(wantedRich)
        wanted.addAll(wantedUsers)
        if (wanted.isEmpty()) {
            consecutiveFailures = 0
            Timber.tag(TAG).v("flush(%s): probed=%d wanted=0", reason, batch.size)
            return true
        }

        val ingestBatchSize = cfg.ingestBatchSize.coerceIn(5, 80)
        val gson = gsonProvider()
        val unuploadableKeys = ArrayList<Long>()
        val serialized = ArrayList<SerializedItem>(wanted.size)
        for (c in wanted) {
            val key = packKey(c.kind, c.id)
            val workObj = sanitizeToJsonObject(gson, c.kind, c.payload)
            if (workObj == null) {
                unuploadableKeys.add(key)
                continue
            }
            val itemBytes = workObj.toString().toByteArray(Charsets.UTF_8).size
            if (itemBytes > MAX_ITEM_BYTES) {
                unuploadableKeys.add(key)
                continue
            }
            val wrapper = JsonObject()
            wrapper.addProperty("kind", c.kind)
            wrapper.add("work", workObj)
            serialized.add(
                SerializedItem(
                    key = key,
                    embeddedUserId = c.embeddedUserId,
                    wrapper = wrapper,
                    byteSize = itemBytes + 32,
                ),
            )
        }
        if (unuploadableKeys.isNotEmpty()) {
            seenStore.markAll(unuploadableKeys)
        }
        if (serialized.isEmpty()) {
            consecutiveFailures = 0
            return true
        }

        // Pack chunks respecting BOTH item count AND uncompressed byte budget so multi-page manga
        // batches never exceed the server's 2 MiB gunzip limit (HTTP 413).
        val chunks = ArrayList<List<SerializedItem>>()
        var currentChunk = ArrayList<SerializedItem>(minOf(serialized.size, ingestBatchSize))
        var currentBytes = 64
        for (item in serialized) {
            if (currentChunk.isNotEmpty() &&
                (currentChunk.size >= ingestBatchSize || currentBytes + item.byteSize > maxChunkUncompressedBytes)
            ) {
                chunks.add(currentChunk)
                currentChunk = ArrayList(minOf(serialized.size, ingestBatchSize))
                currentBytes = 64
            }
            currentChunk.add(item)
            currentBytes += item.byteSize
        }
        if (currentChunk.isNotEmpty()) chunks.add(currentChunk)

        var uploaded = 0
        for (chunk in chunks) {
            val itemsArray = JsonArray()
            val chunkKeys = ArrayList<Long>(chunk.size * 2)
            for (item in chunk) {
                itemsArray.add(item.wrapper)
                chunkKeys.add(item.key)
                if (item.embeddedUserId > 0L) {
                    chunkKeys.add(packKey(KIND_USER, item.embeddedUserId))
                }
            }

            val envelope = JsonObject()
            envelope.addProperty("source", "list")
            envelope.add("items", itemsArray)
            val gz = gzipBytes(envelope.toString().toByteArray(Charsets.UTF_8))
            val sha = sha256Hex(gz)
            val sig = hmacSigner("harvest-gzip:$sha")
            if (sig.isEmpty()) return false

            val ingestResp = try {
                transport.ingest(
                    contentEncoding = "gzip",
                    bodySha256 = sha,
                    signature = sig,
                    body = gz.toRequestBody(JSON_MEDIA_TYPE),
                )
            } catch (ce: CancellationException) {
                throw ce
            } catch (t: Throwable) {
                recordFailureBackoff("ingest_error", t)
                return false
            }

            if (!ingestResp.isSuccessful) {
                val code = ingestResp.code()
                handleHttpFailure("ingest", ingestResp)
                if (code == 400 || code == 413 || code == 415 || code == 422) {
                    // Permanent client-side payload rejection (e.g. 400/413/415/422): mark only the
                    // directly rejected keys so this device does not loop on the same payload.
                    seenStore.markAll(chunk.map { it.key })
                }
                return false
            }
            val ingestBody = ingestResp.body()
            if (ingestBody == null || !ingestBody.ok) {
                recordFailureBackoff("ingest_bad_body", null)
                return false
            }
            if (!ingestBody.paused.isNullOrEmpty()) {
                nextAllowedAtMs = elapsedRealtimeMs() + pauseBackoffMs(ingestBody.paused)
                Timber.tag(TAG).w("ingest paused by server: %s", ingestBody.paused)
                return false
            }
            seenStore.markAll(chunkKeys)
            uploaded += ingestBody.accepted
        }

        consecutiveFailures = 0
        Timber.tag(TAG).d(
            "flush(%s): probed=%d wanted=%d chunks=%d accepted=%d",
            reason,
            batch.size,
            wanted.size,
            chunks.size,
            uploaded,
        )
        return true
    }

    private fun pauseBackoffMs(paused: String?): Long =
        if (paused == "backpressure") BACKPRESSURE_BACKOFF_MS else DISK_PAUSED_BACKOFF_MS

    private fun handleHttpFailure(stage: String, response: Response<*>) {
        val code = response.code()
        val now = elapsedRealtimeMs()
        when (code) {
            429 -> {
                val retryAfterSec = response.headers()["Retry-After"]?.toLongOrNull() ?: 60L
                val waitMs = (retryAfterSec * 1000L).coerceIn(60_000L, MAX_BACKOFF_MS)
                nextAllowedAtMs = now + waitMs
                Timber.tag(TAG).w("%s rate limited (429), backing off %dms", stage, waitMs)
            }
            404, 503 -> {
                val errBody = runCatching { response.errorBody()?.string() }.getOrNull().orEmpty()
                if (code == 404 || errBody.contains("harvest_disabled")) {
                    onServerDisabled()
                    nextAllowedAtMs = now + DISABLED_PAUSE_MS
                    Timber.tag(TAG).i("%s disabled by server (%d), pausing %dms", stage, code, DISABLED_PAUSE_MS)
                } else {
                    recordFailureBackoff("${stage}_http_$code", null)
                }
            }
            in 500..599 -> recordFailureBackoff("${stage}_http_$code", null)
            400, 413, 415, 422 -> {
                if (stage == "ingest") {
                    Timber.tag(TAG).w("%s payload rejected with HTTP %d; dropping chunk", stage, code)
                } else {
                    recordFailureBackoff("${stage}_http_$code", null)
                }
            }
            else -> recordFailureBackoff("${stage}_http_$code", null)
        }
    }

    private fun recordFailureBackoff(stage: String, cause: Throwable?) {
        val failures = (++consecutiveFailures).coerceAtMost(6)
        val waitMs = (BASE_BACKOFF_MS shl (failures - 1)).coerceAtMost(MAX_BACKOFF_MS)
        nextAllowedAtMs = elapsedRealtimeMs() + waitMs
        Timber.tag(TAG).w(cause, "%s failed (#%d), backing off %dms", stage, failures, waitMs)
    }
}

internal interface WorkHarvestTransport {
    suspend fun probe(request: WorkHarvestProbeReq): Response<WorkHarvestProbeResp>
    suspend fun ingest(
        contentEncoding: String,
        bodySha256: String,
        signature: String,
        body: okhttp3.RequestBody,
    ): Response<WorkHarvestIngestResp>
}

private object DefaultWorkHarvestTransport : WorkHarvestTransport {
    override suspend fun probe(request: WorkHarvestProbeReq): Response<WorkHarvestProbeResp> =
        Client.pixshaft.workHarvestProbe(request)

    override suspend fun ingest(
        contentEncoding: String,
        bodySha256: String,
        signature: String,
        body: okhttp3.RequestBody,
    ): Response<WorkHarvestIngestResp> =
        Client.pixshaft.workHarvestIngest(contentEncoding, bodySha256, signature, body)
}

internal interface WorkHarvestSeenStore {
    fun warmUp()
    fun contains(packedKey: Long): Boolean
    fun markAll(packedKeys: Collection<Long>)
    fun persistIfDirty(force: Boolean = false)
}

/**
 * Bounded FIFO cache of recently probed `(kind, id)` keys persisted as a compact
 * packed-Long byte array in a dedicated MMKV instance (max 20,000 entries = 160 KiB on disk).
 */
internal class MmkvWorkHarvestSeenStore(
    private val maxInMemory: Int = 50_000,
    private val maxPersisted: Int = 20_000,
    private val persistIntervalMs: Long = 60_000L,
    private val elapsedRealtimeMs: () -> Long = { SystemClock.elapsedRealtime() },
) : WorkHarvestSeenStore {
    private val lock = Any()
    private val seen = LinkedHashSet<Long>()
    private var dirty = false
    private var lastPersistAtMs = 0L

    @Volatile
    private var warmedUp = false

    private val mmkv: MMKV? by lazy { runCatching { MMKV.mmkvWithID(MMKV_ID) }.getOrNull() }

    override fun warmUp() {
        if (warmedUp) return
        synchronized(lock) {
            if (warmedUp) return
            warmedUp = true
            val raw = mmkv?.decodeBytes(KEY_PACKED_IDS) ?: return
            if (raw.size < 8 || raw.size % 8 != 0) return
            val buf = ByteBuffer.wrap(raw).order(ByteOrder.LITTLE_ENDIAN)
            val count = minOf(raw.size / 8, maxInMemory)
            repeat(count) {
                seen.add(buf.long)
            }
            trimLocked()
        }
    }

    override fun contains(packedKey: Long): Boolean = synchronized(lock) {
        seen.contains(packedKey)
    }

    override fun markAll(packedKeys: Collection<Long>) {
        if (packedKeys.isEmpty()) return
        synchronized(lock) {
            var changed = false
            for (k in packedKeys) {
                if (seen.add(k)) changed = true
            }
            if (changed) {
                trimLocked()
                dirty = true
            }
        }
    }

    override fun persistIfDirty(force: Boolean) {
        val now = elapsedRealtimeMs()
        val snapshot: LongArray = synchronized(lock) {
            if (!dirty || (!force && now - lastPersistAtMs < persistIntervalMs)) return
            dirty = false
            lastPersistAtMs = now
            val drop = (seen.size - maxPersisted).coerceAtLeast(0)
            val out = LongArray(minOf(seen.size, maxPersisted))
            var idx = 0
            var skipped = 0
            for (k in seen) {
                if (skipped < drop) {
                    skipped++
                    continue
                }
                if (idx < out.size) out[idx++] = k
            }
            out
        }
        val buf = ByteBuffer.allocate(snapshot.size * 8).order(ByteOrder.LITTLE_ENDIAN)
        for (k in snapshot) buf.putLong(k)
        runCatching { mmkv?.encode(KEY_PACKED_IDS, buf.array()) }
    }

    private fun trimLocked() {
        val iter = seen.iterator()
        while (seen.size > maxInMemory && iter.hasNext()) {
            iter.next()
            iter.remove()
        }
    }

    private companion object {
        const val MMKV_ID = "work-harvest-seen-v1"
        const val KEY_PACKED_IDS = "packed_ids_v2"
    }
}

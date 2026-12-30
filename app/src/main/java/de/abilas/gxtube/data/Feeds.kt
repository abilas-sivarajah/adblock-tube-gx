package de.abilas.gxtube.data

import android.content.Context
import android.util.Log
import de.abilas.gxtube.util.isOffline
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.sync.withPermit
import kotlinx.serialization.decodeFromString
import kotlinx.serialization.Serializable
import java.io.File

/** Neueste Videos aller abonnierten Kanäle (RSS, parallel geladen, auf dem Handy zwischengespeichert). */
object SubscriptionFeed {
    private const val TAG = "SubscriptionFeed"
    private const val MAX_AGE_MS = 15 * 60 * 1000L
    /**
     * Fallen die RSS-Feeds aus (YouTube schaltet sie zeitweise ab), je Aktualisierung höchstens so viele
     * Kanäle über ihren Videos-Tab – nicht alle Abos auf einmal (das löst Bot-Sperren aus).
     */
    private const val FALLBACK_PER_REFRESH = 25
    /** Nach mehreren RSS-Fehlern hintereinander: eine Stunde lang gleich den Ersatz nehmen. */
    @Volatile private var rssOffUntil = 0L
    private val rssFailures = java.util.concurrent.atomic.AtomicInteger(0)

    @Serializable
    private data class Cache(
        val updatedAt: Long = 0,
        val items: List<VideoItem> = emptyList(),
        /** Für welche Abos (Kanal-Schlüssel) der Feed geladen wurde */
        val subs: Set<String> = emptySet(),
    )

    data class State(
        val items: List<VideoItem> = emptyList(),
        val loading: Boolean = false,
        val done: Int = 0,
        val total: Int = 0,
        val failed: Int = 0,
        val updatedAt: Long = 0,
    )

    private val _state = MutableStateFlow(State())
    val state: StateFlow<State> = _state.asStateFlow()
    private val mutex = Mutex()
    private var cacheFile: File? = null
    /** Abos, aus denen der aktuelle Feed stammt – ändern sie sich, wird neu geladen. */
    @Volatile private var builtFor: Set<String> = emptySet()
    /** Während eines Ladevorgangs angefordert: danach noch einmal prüfen. */
    @Volatile private var pending = false

    fun init(context: Context) {
        val f = File(context.cacheDir, "subscription_feed.json")
        cacheFile = f
        if (f.exists()) {
            runCatching { Library.json.decodeFromString<Cache>(f.readText()) }
                .onSuccess {
                    _state.value = State(items = it.items, updatedAt = it.updatedAt)
                    builtFor = it.subs
                }
        }
    }

    suspend fun refresh(force: Boolean = false) {
        var forceNow = force
        while (true) {
            if (!mutex.tryLock()) {
                // Läuft schon: danach noch einmal prüfen (z. B. wenn währenddessen abonniert wurde)
                pending = true
                return
            }
            pending = false
            try {
                refreshLocked(forceNow)
            } finally {
                mutex.unlock()
            }
            if (!pending) return
            forceNow = false
        }
    }

    /**
     * Neueste Videos eines Kanals: über RSS, sonst (Kontingent [budget]) über den Videos-Tab des Kanals.
     * null, wenn beides nicht ging.
     */
    private suspend fun loadChannel(url: String, name: String, budget: java.util.concurrent.atomic.AtomicInteger): List<VideoItem>? {
        if (System.currentTimeMillis() > rssOffUntil) {
            var offline = false
            val rss = runCatching { YouTubeRepo.feed(url) }
                .onFailure {
                    Log.w(TAG, "Feed von $name fehlgeschlagen: $it")
                    offline = isOffline(it)
                }
                .getOrNull()
            if (rss != null) {
                rssFailures.set(0)
                return rss
            }
            // Ohne Netz gehen alle Feeds nicht – das heißt nicht, dass YouTube sie abgeschaltet hat
            if (!offline && rssFailures.incrementAndGet() >= 3) rssOffUntil = System.currentTimeMillis() + 60 * 60 * 1000L
        }
        if (budget.getAndDecrement() <= 0) return null
        return runCatching { YouTubeRepo.channelVideos(url) }
            .onFailure { Log.w(TAG, "Ersatz für $name fehlgeschlagen: $it") }
            .getOrNull()
    }

    private suspend fun refreshLocked(force: Boolean) {
        try {
            val current = _state.value
            val subs = Library.data.value.subscriptions
            if (subs.isEmpty()) {
                _state.value = State()
                builtFor = emptySet()
                return
            }
            val keys = subs.map { channelKey(it.url) }.toSet()
            // Neu abonniert oder abbestellt: nicht 15 Minuten auf den alten Feed warten
            if (!force && keys == builtFor && current.items.isNotEmpty() &&
                System.currentTimeMillis() - current.updatedAt < MAX_AGE_MS
            ) return

            _state.update { it.copy(loading = true, done = 0, total = subs.size, failed = 0) }
            val semaphore = Semaphore(6)
            val fallbackBudget = java.util.concurrent.atomic.AtomicInteger(FALLBACK_PER_REFRESH)
            // Bisherige Videos je Kanal: falls weder RSS noch Ersatz gehen, bleiben sie stehen
            val previous = current.items.groupBy { channelKey(it.channelUrl) }
            val loaded = java.util.concurrent.atomic.AtomicInteger(0)
            val results = coroutineScope {
                subs.map { sub ->
                    async {
                        semaphore.withPermit {
                            val r = loadChannel(sub.url, sub.name, fallbackBudget)
                                ?.map { v ->
                                    v.copy(
                                        channelName = v.channelName.ifBlank { sub.name },
                                        channelUrl = v.channelUrl ?: sub.url,
                                        channelAvatar = v.channelAvatar ?: sub.avatar,
                                    )
                                }
                            _state.update { s -> s.copy(done = s.done + 1, failed = s.failed + if (r == null) 1 else 0) }
                            if (r != null) loaded.incrementAndGet()
                            r ?: previous[channelKey(sub.url)]
                        }
                    }
                }.awaitAll()
            }
            val items = results.filterNotNull().flatten()
                .distinctBy { it.id }
                .sortedByDescending { it.uploadedAt ?: 0L }
                .take(800)
            if (loaded.get() == 0) {
                // Kein einziger Kanal ging (kein Netz): Das ist kein neuer Stand – beim nächsten Mal gleich wieder versuchen
                _state.update { it.copy(items = items, loading = false) }
                return
            }
            val now = System.currentTimeMillis()
            _state.update { it.copy(items = items, loading = false, updatedAt = now) }
            builtFor = keys
            cacheFile?.let { f ->
                runCatching { f.writeText(Library.json.encodeToString(Cache.serializer(), Cache(now, items, keys))) }
            }
        } finally {
            _state.update { it.copy(loading = false) }
        }
    }

    /** Fehlende Kanalbilder (z. B. nach dem Takeout-Import) im Hintergrund nachladen. */
    suspend fun fillMissingAvatars(limit: Int = 40) {
        val missing = Library.data.value.subscriptions.filter { it.avatar == null }.take(limit)
        if (missing.isEmpty()) return
        val semaphore = Semaphore(4)
        coroutineScope {
            missing.map { sub ->
                async {
                    semaphore.withPermit {
                        runCatching { YouTubeRepo.channelAvatar(sub.url) }.getOrNull()
                            ?.let { Library.setSubscriptionAvatar(sub.url, it) }
                    }
                }
            }.awaitAll()
        }
    }
}

/**
 * Startseite "Alle": Mischung aus Videos ähnlich zu dem, was du geschaut hast,
 * neuen Videos deiner Abos und den aktuellen Trends (Gaming, Musik).
 */
object HomeFeed {

    suspend fun mixed(): Paged<VideoItem> = coroutineScope {
        val lib = Library.data.value
        val watched = lib.history.map { it.video.id }.toSet()
        val skip = watched + lib.hidden

        val gaming = async { runCatching { YouTubeRepo.kiosk(Kiosk.GAMING) } }
        val music = async { runCatching { YouTubeRepo.kiosk(Kiosk.MUSIC) } }

        val weekAgo = System.currentTimeMillis() - 7L * 86_400_000
        val fromSubs = SubscriptionFeed.state.value.items
            .filter { it.id !in skip && (it.uploadedAt ?: 0L) > weekAgo }
            .take(40)
            .shuffled()
        val related = lib.recommendations
            // Livestreams von damals sind vorbei (gemerkt wurden sie bis zu dieser Version mit)
            .filter { it.id !in skip && !it.isShort && !it.isLive && !it.isUpcoming }
            .take(150)
            .shuffled()
            .take(60)

        val gamingResult = gaming.await()
        val musicResult = music.await()
        val g = gamingResult.getOrNull()
        val m = musicResult.getOrNull()
        val trending = interleave(listOf(g?.items.orEmpty(), m?.items.orEmpty()))
            .filter { it.id !in skip }

        val items = interleave(listOf(related, fromSubs, trending), weights = listOf(2, 1, 1))
            .filterNot { it.isShort }
            .distinctBy { it.id }

        // Gar nichts und beide Trends gescheitert: den Grund zeigen (z. B. kein Netz) statt einer leeren Seite
        if (items.isEmpty() && g == null && m == null) (gamingResult.exceptionOrNull() ?: musicResult.exceptionOrNull())?.let { throw it }

        Paged(items, moreTrending(g, m, skip + items.map { it.id }))
    }

    private fun moreTrending(a: Paged<VideoItem>?, b: Paged<VideoItem>?, skip: Set<String>): (suspend () -> Paged<VideoItem>)? {
        val la = a?.loadMore
        val lb = b?.loadMore
        if (la == null && lb == null) return null
        return suspend {
            coroutineScope {
                val na = async { la?.let { runCatching { it() } } }
                val nb = async { lb?.let { runCatching { it() } } }
                val ra = na.await()
                val rb = nb.await()
                val pa = ra?.getOrNull()
                val pb = rb?.getOrNull()
                // Beide gescheitert: die Liste versucht es später noch einmal
                if (pa == null && pb == null) (ra?.exceptionOrNull() ?: rb?.exceptionOrNull())?.let { throw it }
                val items = interleave(listOf(pa?.items.orEmpty(), pb?.items.orEmpty()))
                    .filter { it.id !in skip && !it.isShort }
                    .distinctBy { it.id }
                // Eine gescheitert: deren Seite beim nächsten Mal noch einmal holen
                Paged(items, moreTrending(if (ra?.isFailure == true) a else pa, if (rb?.isFailure == true) b else pb, skip + items.map { it.id }))
            }
        }
    }

    fun <T> interleave(lists: List<List<T>>, weights: List<Int> = lists.map { 1 }): List<T> {
        val iters = lists.map { it.iterator() }
        val out = ArrayList<T>(lists.sumOf { it.size })
        var any = true
        while (any) {
            any = false
            iters.forEachIndexed { i, it ->
                repeat(weights.getOrElse(i) { 1 }) { _ ->
                    if (it.hasNext()) {
                        out += it.next()
                        any = true
                    }
                }
            }
        }
        return out
    }
}

/** Shorts aus deinen Abos, ähnlichen Shorts und Shorts-Suchen. */
object ShortsFeed {
    private val queries = listOf(
        "#shorts", "#shorts deutsch", "#shorts lustig", "#shorts gaming", "#shorts fußball",
        "#shorts tiere", "#shorts musik", "#shorts essen", "#shorts lifehacks", "#shorts satisfying",
        "#shorts comedy", "#shorts autos",
    )

    private val _items = MutableStateFlow<List<VideoItem>>(emptyList())
    val items: StateFlow<List<VideoItem>> = _items.asStateFlow()
    private val mutex = Mutex()

    suspend fun ensureLoaded() {
        if (_items.value.isEmpty()) loadMore()
    }

    suspend fun loadMore() = mutex.withLock {
        val known = _items.value.map { it.id }.toSet()
        val batch = batch(known)
        _items.update { (it + batch).distinctBy { v -> v.id } }
    }

    suspend fun refresh() = mutex.withLock {
        // Nichts bekommen (kein Netz): die alten behalten
        batch(emptySet()).takeIf { it.isNotEmpty() }?.let { _items.value = it }
        Unit
    }

    private suspend fun batch(exclude: Set<String>): List<VideoItem> = coroutineScope {
        val lib = Library.data.value
        val skip = exclude + lib.hidden
        val subs = lib.subscriptions.shuffled().take(3)
        val fromSubs = subs.map { sub ->
            async { runCatching { YouTubeRepo.channelShorts(sub.url).take(6) }.getOrDefault(emptyList()) }
        }
        val fromSearch = queries.shuffled().take(2).map { q ->
            async {
                runCatching {
                    YouTubeRepo.search(q, SearchFilter.VIDEOS).second.items
                        .mapNotNull { (it as? ListEntry.Video)?.video }
                        .filter { it.isShort || it.durationSec in 1..180 }
                        .map { it.copy(isShort = true) }
                }.getOrDefault(emptyList())
            }
        }
        val related = lib.recommendations.filter { it.isShort }.shuffled().take(10)
        (related + (fromSubs + fromSearch).awaitAll().flatten())
            .filter { it.id !in skip && !it.isLive }
            .distinctBy { it.id }
            .shuffled()
    }
}

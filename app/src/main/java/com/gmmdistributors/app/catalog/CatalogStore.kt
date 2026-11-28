package com.gmmdistributors.app.catalog

import android.content.Context
import com.gmmdistributors.app.BuildConfig
import com.gmmdistributors.app.LocalDb
import com.gmmdistributors.app.api.CatalogPayload
import com.gmmdistributors.app.api.SiteConfig
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.json.JSONObject
import java.io.ByteArrayOutputStream
import java.io.IOException
import java.net.HttpURLConnection
import java.net.URL

/**
 * The phone's catalogue engine. Products can come from four places; the one with the highest
 * catalogue sequence number (`seq`, Unix seconds of the last catalogue change) wins:
 *
 *   1. Django API `catalog/`         live, while the backend is up (seq from the server; old servers: fetch time)
 *   2. Static catalog feed (CSV pack) CDN / GitHub Pages / Django media: works while Django is DOWN
 *   3. SQLite snapshot                the last good catalogue on this phone (offline)
 *   4. Pack bundled in the APK        first launch with no internet, or an app update with newer prices
 *
 * Two lanes are kept apart on purpose:
 *  - catalogue lane  (categories, products, packs, prices, photos): any of the four sources
 *  - live lane       (payment details, PIN codes, banners, tips, min version): server, else last known, else bundled JSON
 *
 * Every swap is all-or-nothing: a pack is parsed and validated completely before it replaces anything,
 * and the snapshot is written in one SQLite transaction. The server stays the authority for the final
 * price at checkout (`quote/`), so a slightly stale phone can never sell at a wrong price.
 */
class CatalogStore(context: Context) {
    private val ctx = context.applicationContext
    private val db = LocalDb.get(ctx)

    data class Meta(
        val seq: Long,
        /** "server", "feed", "bundled" or "seed" — where the products on screen came from. */
        val source: String,
        /** Content hash of the last full server reply; sent back so an unchanged catalogue costs ~60 bytes. */
        val serverVersion: String,
    ) {
        fun toJson(): JSONObject = JSONObject().put("seq", seq).put("source", source).put("server_version", serverVersion)

        companion object {
            fun from(j: JSONObject) = Meta(j.optLong("seq"), j.optString("source"), j.optString("server_version"))
        }
    }

    data class Snapshot(val payload: CatalogPayload, val meta: Meta)

    sealed class FeedResult {
        data class Newer(val pack: CatalogPack.Parsed, val base: String) : FeedResult()
        object UpToDate : FeedResult()
        object NotConfigured : FeedResult()
        data class Unreachable(val reason: String) : FeedResult()
        data class Rejected(val seq: Long, val problems: List<String>) : FeedResult()
    }

    // ---------- what the phone has ----------

    /** Last good catalogue on the phone, or one built from what ships inside the APK. Never touches the network. */
    suspend fun current(): Snapshot? = withContext(Dispatchers.IO) {
        val stored = storedSnapshot()
        val bundled = bundledPack(ctx)
        when {
            stored != null && (bundled == null || stored.meta.seq >= bundled.manifest.seq) -> stored
            // App update shipped a newer pack than the phone's snapshot (or first launch): use it, keep live data.
            bundled != null -> {
                val live = stored?.payload ?: seedPayload()
                Snapshot(withLane(live, bundled), Meta(bundled.manifest.seq, "bundled", stored?.meta?.serverVersion.orEmpty()))
            }
            else -> seedPayload()?.let { Snapshot(it, Meta(0L, "seed", "")) }
        }
    }

    private fun storedSnapshot(): Snapshot? {
        val body = db.getCache(KEY_CATALOG) ?: return null
        val payload = runCatching { CatalogPayload.from(JSONObject(body)) }.getOrNull() ?: return null
        val meta = db.getCache(KEY_META)?.let { runCatching { Meta.from(JSONObject(it)) }.getOrNull() }
            // Snapshot written by an older app version (server only): its age is the best seq we have.
            ?: Meta((db.cacheTime(KEY_CATALOG) ?: 0L) / 1000L, "server", payload.version)
        return Snapshot(payload, meta)
    }

    /** Old JSON seed in assets (still used for the live lane on first launch, and as the last-resort catalogue). */
    private fun seedPayload(): CatalogPayload? = runCatching {
        ctx.assets.open("catalog_seed.json").bufferedReader(Charsets.UTF_8).use { CatalogPayload.from(JSONObject(it.readText())) }
    }.getOrNull()

    suspend fun save(s: Snapshot) = withContext(Dispatchers.IO) {
        db.putCacheAll(mapOf(KEY_CATALOG to s.payload.toJson().toString(), KEY_META to s.meta.toJson().toString()))
    }

    fun markChecked() = db.putCache(KEY_CHECKED, "1")

    // ---------- merging ----------

    /** Products/categories from [pack], everything else (payments, PINs, banners, tips) from [live]. */
    fun withLane(live: CatalogPayload?, pack: CatalogPack.Parsed): CatalogPayload = CatalogPayload(
        config = live?.config ?: SiteConfig.from(null),
        categories = pack.categories,
        products = pack.products,
        pins = live?.pins.orEmpty(),
        version = live?.version.orEmpty(),
        banners = live?.banners.orEmpty(),
        tips = live?.tips.orEmpty(),
    )

    // ---------- static feed (no backend needed) ----------

    /**
     * Reads `manifest.json` (a few hundred bytes) from each configured feed in order; downloads the CSV files
     * only when the feed's seq is newer than [haveSeq], verifies every checksum, parses and validates.
     */
    suspend fun fetchFeed(haveSeq: Long): FeedResult = withContext(Dispatchers.IO) {
        val feeds = feedUrls()
        if (feeds.isEmpty()) return@withContext FeedResult.NotConfigured
        val rejectedSeq = db.getCache(KEY_REJECTED)?.toLongOrNull() ?: -1L
        var last: FeedResult = FeedResult.Unreachable("no feed answered")
        for (base in feeds) {
            val manifestBytes = get(base + "manifest.json", 64_000)
            if (manifestBytes == null) { last = FeedResult.Unreachable(base); continue }
            val manifest = runCatching { CatalogPack.Manifest.parse(String(manifestBytes, Charsets.UTF_8)) }.getOrNull()
            if (manifest == null) { last = FeedResult.Unreachable("$base: bad manifest"); continue }
            if (manifest.seq <= haveSeq) return@withContext FeedResult.UpToDate
            if (manifest.seq == rejectedSeq) return@withContext FeedResult.Rejected(manifest.seq, listOf("already rejected"))
            val files = HashMap<String, ByteArray>()
            var complete = true
            for (name in CatalogPack.FILES_REQUIRED + CatalogPack.FILES_OPTIONAL) {
                if (name !in manifest.files) continue
                val bytes = get(base + name, CatalogPack.MAX_FILE_BYTES + 1)
                if (bytes == null) { complete = false; break }
                files[name] = bytes
            }
            if (!complete) { last = FeedResult.Unreachable("$base: download interrupted"); continue }
            return@withContext try {
                FeedResult.Newer(CatalogPack.parse(manifest, files, BuildConfig.VERSION_CODE) { base + it }, base)
            } catch (e: CatalogPack.PackError) {
                if (e.integrity) { last = FeedResult.Unreachable("$base: files still uploading"); continue }
                // Remember it, so a broken sheet is not downloaded again on every app open. A fixed pack gets a new seq.
                db.putCache(KEY_REJECTED, manifest.seq.toString())
                db.putCache(KEY_REJECT_WHY, e.problems.take(20).joinToString("\n"))
                FeedResult.Rejected(manifest.seq, e.problems)
            }
        }
        last
    }

    /** Last reason a published pack was refused (for the developer screen / problem reports). */
    fun lastRejection(): String? = db.getCache(KEY_REJECT_WHY)

    private fun feedUrls(): List<String> =
        BuildConfig.CATALOG_FEEDS.split(',', ' ', '\n').map { it.trim() }.filter { it.startsWith("https://") || (BuildConfig.DEBUG && it.startsWith("http://")) }
            .map { if (it.endsWith("/")) it else "$it/" }

    /** Plain GET with a size cap. Short timeouts: this runs in the background next to the API call. */
    private fun get(url: String, maxBytes: Int): ByteArray? {
        try {
            val conn = URL(url).openConnection() as HttpURLConnection
            try {
                conn.connectTimeout = 8_000
                conn.readTimeout = 15_000
                conn.instanceFollowRedirects = true
                conn.setRequestProperty("User-Agent", "GMM-Android/${BuildConfig.VERSION_NAME}")
                conn.setRequestProperty("Cache-Control", "no-cache")  // CDNs: always revalidate the manifest
                if (conn.responseCode !in 200..299) return null
                conn.inputStream.use { input ->
                    val out = ByteArrayOutputStream()
                    val buf = ByteArray(16 * 1024)
                    var total = 0
                    while (true) {
                        val n = input.read(buf)
                        if (n < 0) break
                        total += n
                        if (total > maxBytes) return null
                        out.write(buf, 0, n)
                    }
                    return out.toByteArray()
                }
            } finally {
                conn.disconnect()
            }
        } catch (e: IOException) {
            return null
        } catch (e: IllegalArgumentException) {
            return null
        } catch (e: ClassCastException) {
            return null  // not an http(s) URL
        }
    }

    companion object {
        const val KEY_CATALOG = "catalog"
        const val KEY_META = "catalog_meta"
        const val KEY_CHECKED = "catalog_checked"
        private const val KEY_REJECTED = "catalog_feed_rejected_seq"
        private const val KEY_REJECT_WHY = "catalog_feed_rejected_why"
        const val ASSET_DIR = "catalog"

        @Volatile private var bundledCache: CatalogPack.Parsed? = null
        @Volatile private var bundledTried = false

        /** The pack inside the APK, parsed once per process. Null only if the build forgot to include it. */
        fun bundledPack(context: Context): CatalogPack.Parsed? {
            if (bundledTried) return bundledCache
            synchronized(this) {
                if (bundledTried) return bundledCache
                bundledCache = runCatching {
                    val am = context.assets
                    val manifest = CatalogPack.Manifest.parse(am.open("$ASSET_DIR/manifest.json").use { String(it.readBytes(), Charsets.UTF_8) })
                    val files = HashMap<String, ByteArray>()
                    for (name in CatalogPack.FILES_REQUIRED + CatalogPack.FILES_OPTIONAL) {
                        if (name in manifest.files) files[name] = am.open("$ASSET_DIR/$name").use { it.readBytes() }
                    }
                    CatalogPack.parse(manifest, files, BuildConfig.VERSION_CODE) { "asset://$ASSET_DIR/$it" }
                }.onFailure { android.util.Log.e("GMM", "Bundled catalog pack is invalid", it) }.getOrNull()
                bundledTried = true
                return bundledCache
            }
        }
    }
}

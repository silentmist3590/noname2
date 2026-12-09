package com.lagradost

import android.annotation.SuppressLint
import android.content.Context
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.view.MotionEvent
import android.view.View
import android.view.ViewGroup
import android.webkit.ConsoleMessage
import android.webkit.CookieManager
import android.webkit.WebChromeClient
import android.webkit.WebResourceRequest
import android.webkit.WebResourceResponse
import android.webkit.WebSettings
import android.webkit.WebView
import android.webkit.WebViewClient
import com.lagradost.cloudstream3.*
import com.lagradost.cloudstream3.utils.ExtractorLink
import com.lagradost.cloudstream3.utils.ExtractorLinkType
import com.lagradost.cloudstream3.utils.M3u8Helper
import com.lagradost.cloudstream3.utils.Qualities
import com.lagradost.cloudstream3.utils.newExtractorLink
import okhttp3.OkHttpClient
import okhttp3.Request
import org.json.JSONArray
import org.json.JSONObject
import java.net.URI
import java.net.URLDecoder
import java.net.URLEncoder
import java.util.Base64
import java.util.TreeMap
import java.util.concurrent.Callable
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors
import java.util.concurrent.Future
import java.util.concurrent.TimeUnit
import kotlin.coroutines.resume
import kotlin.coroutines.suspendCoroutine

// =====================================================================================
// 1. CẤU HÌNH API VÀ REGEX
// =====================================================================================
private const val TMDB_BASE_URL = "https://tmdb-proxy.silentmist3590.workers.dev/3"
private const val TMDB_API_KEY = "c3d997893bf55c01f39f821b53781547"
private const val TRAKT_CLIENT_ID = "gMysuKTAakLkXGoR9aMnwJLcffCwNWvKLM8MNNBs9m0"
private const val TRAKT_ACCESS_TOKEN = ""

private val ID_REGEX = Regex("""(movie|tv):(\d+)(?::(\d+):(\d+))?""")

private class Ref(val type: String, val id: Int, val season: Int?, val episode: Int?)

private fun parseRef(s: String): Ref? {
    val m = ID_REGEX.find(s) ?: return null
    val id = m.groupValues[2].toIntOrNull() ?: return null
    return Ref(m.groupValues[1], id, m.groupValues[3].toIntOrNull(), m.groupValues[4].toIntOrNull())
}

// =====================================================================================
// 2. DỊCH VỤ HỖ TRỢ (Trakt Scrobble)
// =====================================================================================
object ApiServices {
    suspend fun sendTraktScrobble(
        action: String,
        type: String,
        tmdbId: Int,
        progress: Float,
        season: Int? = null,
        episode: Int? = null
    ) {
        if (TRAKT_ACCESS_TOKEN.isEmpty()) return
        val url = "https://api.trakt.tv/scrobble/$action"
        val headers = mapOf(
            "Content-Type" to "application/json",
            "trakt-api-version" to "2",
            "trakt-api-key" to TRAKT_CLIENT_ID,
            "Authorization" to "Bearer $TRAKT_ACCESS_TOKEN"
        )
        val body = JSONObject()
        body.put("progress", progress)
        if (type == "movie") {
            val movie = JSONObject()
            val ids = JSONObject()
            ids.put("tmdb", tmdbId)
            movie.put("ids", ids)
            body.put("movie", movie)
        } else {
            val episodeObj = JSONObject()
            episodeObj.put("season", season ?: 1)
            episodeObj.put("number", episode ?: 1)
            body.put("episode", episodeObj)
        }
        try {
            app.post(url, headers = headers, json = body).text
        } catch (e: Exception) {
            ClipboardLogger.logAndCopy("Trakt Scrobble Error", e.message ?: "Unknown")
        }
    }
}

// =====================================================================================
// 3. PROVIDER CHÍNH: VIDLINK
// =====================================================================================
class VidlinkProvider : MainAPI() {
    override var mainUrl = "https://vidlink.pro"
    override var name = "VidLink"
    override var lang = "en"
    override val hasMainPage = true
    override val supportedTypes = setOf(TvType.Movie, TvType.TvSeries)

    override val mainPage = mainPageOf(
        "/trending/all/day" to "Trending Today",
        "/movie/popular" to "Popular Movies",
        "/tv/popular" to "Popular TV Shows"
    )

    private data class CachedMeta(
        val imdbId: String?,
        val title: String,
        val year: Int?,
        val isSeries: Boolean
    )

    private val metaCache = ConcurrentHashMap<Int, CachedMeta>()

    private val fastHttpClient: OkHttpClient by lazy {
        app.baseClient.newBuilder()
            .connectTimeout(7, TimeUnit.SECONDS)
            .readTimeout(10, TimeUnit.SECONDS)
            .callTimeout(12, TimeUnit.SECONDS)
            .followRedirects(true)
            .build()
    }

    private fun img(path: String?, size: String = "w500") =
        path?.takeIf { it.isNotEmpty() && it != "null" }?.let { "https://wsrv.nl/?url=image.tmdb.org/t/p/$size$it" }

    private fun poster(path: String?) = img(path, "w500")

    private val tmdbHosts = listOf(TMDB_BASE_URL, "https://api.tmdb.org/3", "https://api.themoviedb.org/3")

    private suspend fun tmdbGet(path: String): String {
        var last: Exception? = null
        val sep = if (path.contains("?")) "&" else "?"
        for (host in tmdbHosts) {
            try {
                val r = app.get("$host$path${sep}api_key=$TMDB_API_KEY")
                if (r.code == 200 && r.text.trimStart().startsWith("{")) return r.text
                last = Exception("HTTP ${r.code} @ $host")
            } catch (e: Exception) {
                if (e is java.util.concurrent.CancellationException) throw e
                last = e
            }
        }
        throw last ?: Exception("TMDB failed")
    }

    private fun tmdbGetSync(path: String): String? {
        val sep = if (path.contains("?")) "&" else "?"
        for (host in tmdbHosts) {
            val txt = runCatching {
                val req = Request.Builder()
                    .url("$host$path${sep}api_key=$TMDB_API_KEY")
                    .header("Accept", "application/json")
                    .build()
                fastHttpClient.newCall(req).execute().use { resp ->
                    if (!resp.isSuccessful) return@use null
                    val body = resp.body?.string().orEmpty()
                    if (body.trimStart().startsWith("{")) body else null
                }
            }.getOrNull()
            if (txt != null) return txt
        }
        return null
    }

    override suspend fun getMainPage(page: Int, request: MainPageRequest): HomePageResponse {
        val response = tmdbGet("${request.data}?page=$page")
        val json = JSONObject(response)
        val results = json.optJSONArray("results") ?: throw Exception(json.optString("status_message", "TMDB error"))
        val home = mutableListOf<SearchResponse>()
        for (i in 0 until results.length()) {
            val item = results.getJSONObject(i)
            val mediaType = item.optString("media_type", if (request.name.contains("TV")) "tv" else "movie")
            if (mediaType != "movie" && mediaType != "tv") continue
            val id = item.optInt("id", 0)
            if (id == 0) continue
            val title = item.optString("title", item.optString("name"))
            home.add(newMovieSearchResponse(title, "vidlink:$mediaType:$id", if (mediaType == "tv") TvType.TvSeries else TvType.Movie) {
                this.posterUrl = poster(item.optString("poster_path"))
            })
        }
        return newHomePageResponse(request.name, home)
    }

    override suspend fun search(query: String): List<SearchResponse> {
        val encoded = URLEncoder.encode(query, "UTF-8")
        val response = tmdbGet("/search/multi?query=$encoded")
        val json = JSONObject(response)
        val results = json.optJSONArray("results") ?: return emptyList()
        val list = mutableListOf<SearchResponse>()
        for (i in 0 until results.length()) {
            val item = results.getJSONObject(i)
            val mediaType = item.optString("media_type")
            if (mediaType != "movie" && mediaType != "tv") continue
            val id = item.optInt("id", 0)
            if (id == 0) continue
            val title = item.optString("title", item.optString("name"))
            list.add(newMovieSearchResponse(title, "vidlink:$mediaType:$id", if (mediaType == "tv") TvType.TvSeries else TvType.Movie) {
                this.posterUrl = poster(item.optString("poster_path"))
            })
        }
        return list
    }

    override suspend fun load(url: String): LoadResponse {
        val ref = parseRef(url) ?: throw Exception("URL không hợp lệ: $url")
        val isMovie = ref.type == "movie"
        val tmdbPath = if (isMovie) "/movie/${ref.id}?append_to_response=external_ids" else "/tv/${ref.id}?append_to_response=external_ids"
        val detailJson = JSONObject(tmdbGet(tmdbPath))
        val title = detailJson.optString("title", detailJson.optString("name"))
        val plot = detailJson.optString("overview")
        val posterUrl = poster(detailJson.optString("poster_path"))
        val backdropUrl = img(detailJson.optString("backdrop_path"), "original")
        val releaseDate = detailJson.optString("release_date", detailJson.optString("first_air_date"))
        val year = releaseDate.take(4).toIntOrNull()
        val imdbId = detailJson.optString("imdb_id")
            .ifBlank { detailJson.optJSONObject("external_ids")?.optString("imdb_id").orEmpty() }
            .takeIf { it.startsWith("tt") }

        metaCache[ref.id] = CachedMeta(
            imdbId = imdbId,
            title = title,
            year = year,
            isSeries = !isMovie
        )

        val genres = mutableListOf<String>()
        val genresArr = detailJson.optJSONArray("genres")
        if (genresArr != null) {
            for (i in 0 until genresArr.length()) {
                genres.add(genresArr.getJSONObject(i).optString("name"))
            }
        }

        if (isMovie) {
            ApiServices.sendTraktScrobble("start", "movie", ref.id, 0.0f)
            return newMovieLoadResponse(title, url, TvType.Movie, "vidlink:movie:${ref.id}") {
                this.posterUrl = posterUrl
                this.backgroundPosterUrl = backdropUrl
                this.plot = plot
                this.year = year
                this.tags = genres
            }
        } else {
            ApiServices.sendTraktScrobble("start", "show", ref.id, 0.0f, 1, 1)
            val seasonNums = mutableListOf<Int>()
            val seasonsArr = detailJson.optJSONArray("seasons")
            if (seasonsArr != null) {
                for (s in 0 until seasonsArr.length()) {
                    val seasonNum = seasonsArr.getJSONObject(s).optInt("season_number", 0)
                    if (seasonNum > 0) seasonNums.add(seasonNum)
                }
            }

            val episodes = mutableListOf<Episode>()
            if (seasonNums.isNotEmpty()) {
                val pool: ExecutorService = Executors.newFixedThreadPool(minOf(seasonNums.size, 4))
                try {
                    val futures = seasonNums.map { sNum ->
                        sNum to pool.submit(Callable<List<Episode>> {
                            val txt = tmdbGetSync("/tv/${ref.id}/season/$sNum") ?: return@Callable emptyList()
                            val sDetail = runCatching { JSONObject(txt) }.getOrNull() ?: return@Callable emptyList()
                            val epArr = sDetail.optJSONArray("episodes") ?: return@Callable emptyList()
                            val list = ArrayList<Episode>(epArr.length())
                            for (e in 0 until epArr.length()) {
                                val epObj = epArr.getJSONObject(e)
                                val epNum = epObj.optInt("episode_number", 0)
                                val epName = epObj.optString("name")
                                val epData = "vidlink:tv:${ref.id}:$sNum:$epNum"
                                list.add(newEpisode(epData) {
                                    this.name = epName
                                    this.season = sNum
                                    this.episode = epNum
                                    this.posterUrl = img(epObj.optString("still_path"), "w300")
                                    this.description = epObj.optString("overview")
                                })
                            }
                            list
                        })
                    }
                    for ((_, f) in futures) {
                        val part = runCatching { f.get(12_000L, TimeUnit.MILLISECONDS) }.getOrNull()
                        if (!part.isNullOrEmpty()) episodes.addAll(part)
                    }
                } finally {
                    pool.shutdownNow()
                }
            }

            return newTvSeriesLoadResponse(title, url, TvType.TvSeries, episodes) {
                this.posterUrl = posterUrl
                this.backgroundPosterUrl = backdropUrl
                this.plot = plot
                this.year = year
                this.tags = genres
            }
        }
    }

    // =====================================================================================
    // 4. CẤU TRÚC KẾT QUẢ VÀ HÀM TẠO SURGE PROXY URL (HLS / MP4 / DASH + ALTERNATES)
    // =====================================================================================
    enum class StreamKind { DASH, HLS, MP4 }

    data class StreamVariant(
        val url: String,
        val kind: StreamKind,
        val quality: Int,
        val label: String,
        val headers: Map<String, String> = emptyMap()
    )

    data class StreamResult(
        val variants: List<StreamVariant>,
        val subtitles: List<Pair<String, String>> = emptyList()
    )

    private fun jsonObjToHeaderMap(obj: JSONObject?): Map<String, String> {
        if (obj == null) return emptyMap()
        val map = LinkedHashMap<String, String>()
        val keys = obj.keys()
        while (keys.hasNext()) {
            val k = keys.next()
            val v = obj.optString(k)
            if (k.isNotBlank() && v.isNotBlank() && v != "null") {
                map[k] = v
            }
        }
        return map
    }

    private fun findHeaderIgnoreCase(headers: Map<String, String>, key: String): String? =
        headers.entries.firstOrNull { it.key.equals(key, ignoreCase = true) }?.value

    private fun sortedHeadersJson(headers: Map<String, String>): String {
        val sorted = TreeMap<String, String>()
        headers.forEach { (k, v) -> if (k.isNotBlank()) sorted[k] = v }
        val entries = sorted.entries.joinToString(",") { (k, v) ->
            "${JSONObject.quote(k)}:${JSONObject.quote(v)}"
        }
        return "{$entries}"
    }

    private fun buildSurgeProxyUrl(
        rawUrl: String,
        kind: StreamKind,
        headers: Map<String, String>,
        requiresProxy: Boolean
    ): String {
        if (rawUrl.isBlank() || rawUrl.startsWith("https://surge.flooderrr.store/")) return rawUrl
        return try {
            val uri = URI(rawUrl)
            val scheme = uri.scheme ?: "https"
            val hostPart = uri.rawAuthority ?: uri.host ?: return rawUrl
            val origin = "$scheme://$hostPart"
            val pathname = uri.rawPath.ifEmpty { "/" }
            val queryPairs = uri.rawQuery
                ?.split("&")
                ?.filter { it.isNotBlank() }
                ?.mapNotNull { pair ->
                    val idx = pair.indexOf('=')
                    val rawKey = if (idx >= 0) pair.substring(0, idx) else pair
                    val decodedKey = runCatching { URLDecoder.decode(rawKey, "UTF-8") }.getOrDefault(rawKey)
                    decodedKey to pair
                } ?: emptyList()

            when (kind) {
                StreamKind.DASH -> {
                    val cookie = findHeaderIgnoreCase(headers, "cookie")
                    if (!requiresProxy && cookie.isNullOrEmpty()) return rawUrl
                    val params = ArrayList<String>()
                    for ((k, rawPair) in queryPairs) {
                        val kl = k.lowercase()
                        if (kl != "headers" && kl != "host" && kl != "sc") params.add(rawPair)
                    }
                    params.add("host=${URLEncoder.encode(origin, "UTF-8")}")
                    if (!cookie.isNullOrEmpty()) {
                        val sc = Base64.getUrlEncoder().withoutPadding().encodeToString(cookie.toByteArray(Charsets.UTF_8))
                        params.add("sc=$sc")
                    }
                    "https://surge.flooderrr.store/sacdn$pathname?${params.joinToString("&")}"
                }

                StreamKind.HLS -> {
                    if (!requiresProxy) return rawUrl
                    val params = ArrayList<String>()
                    for ((k, rawPair) in queryPairs) {
                        val kl = k.lowercase()
                        if (kl != "headers" && kl != "host") params.add(rawPair)
                    }
                    if (headers.isNotEmpty()) {
                        params.add("headers=${URLEncoder.encode(sortedHeadersJson(headers), "UTF-8")}")
                    }
                    params.add("host=${URLEncoder.encode(origin, "UTF-8")}")
                    "https://surge.flooderrr.store/proxy$pathname?${params.joinToString("&")}"
                }

                StreamKind.MP4 -> {
                    if (!requiresProxy) return rawUrl
                    val allowedKeys = setOf("auth", "expires", "hash", "key", "sign", "t", "token")
                    val params = ArrayList<String>()
                    for ((k, rawPair) in queryPairs) {
                        if (k.lowercase() in allowedKeys) params.add(rawPair)
                    }
                    if (headers.isNotEmpty()) {
                        params.add("headers=${URLEncoder.encode(sortedHeadersJson(headers), "UTF-8")}")
                    }
                    params.add("host=${URLEncoder.encode(origin, "UTF-8")}")
                    "https://surge.flooderrr.store/mp$pathname?${params.joinToString("&")}"
                }
            }
        } catch (_: Exception) {
            rawUrl
        }
    }

    private fun parseQualityInt(label: String, url: String = "", fallback: Int = Qualities.P1080.value): Int {
        val combined = "$label $url".lowercase()
        return when {
            combined.contains("2160") || combined.contains("4k") || combined.contains("uhd") -> Qualities.P2160.value
            combined.contains("1440") || combined.contains("2k") -> Qualities.P1440.value
            combined.contains("1080") || combined.contains("fhd") || combined.contains("full hd") -> Qualities.P1080.value
            combined.contains("720") || combined.contains("hd") -> Qualities.P720.value
            combined.contains("480") || combined.contains("sd") -> Qualities.P480.value
            combined.contains("360") -> Qualities.P360.value
            combined.contains("240") -> Qualities.P240.value
            else -> fallback
        }
    }

    private fun normalizeQualityLabel(rawKey: String, quality: Int): String {
        val clean = rawKey.trim()
        return when (quality) {
            Qualities.P2160.value -> "4K (2160p)"
            Qualities.P1440.value -> "2K (1440p)"
            Qualities.P1080.value -> "1080p"
            Qualities.P720.value -> "720p"
            Qualities.P480.value -> "480p"
            Qualities.P360.value -> "360p"
            Qualities.P240.value -> "240p"
            else -> clean.ifBlank { "HD" }
        }
    }

    private fun detectStreamKind(typeStr: String, url: String): StreamKind {
        val t = typeStr.lowercase()
        return when {
            t == "dash" || url.contains(".mpd", ignoreCase = true) -> StreamKind.DASH
            t == "mp4" || t == "file" || url.contains(".mp4", ignoreCase = true) -> StreamKind.MP4
            else -> StreamKind.HLS
        }
    }

    private fun parseStreamJson(jsonStr: String): StreamResult? {
        return try {
            val root = JSONObject(jsonStr)
            val stream = root.optJSONObject("stream") ?: return null
            val variants = mutableListOf<StreamVariant>()
            val seenUrls = HashSet<String>()

            val rootHeaders = jsonObjToHeaderMap(stream.optJSONObject("playlistHeaders"))
            val rootRequiresProxy = stream.optBoolean("requiresProxy", false)

            // 1. Playlist chính (HLS hoặc DASH)
            val playlist = stream.optString("playlist").trim()
            if (playlist.isNotEmpty() && !playlist.equals("null", ignoreCase = true)) {
                val deliveryType = stream.optString("deliveryType").ifBlank { stream.optString("type") }
                val kind = detectStreamKind(deliveryType, playlist)
                val finalUrl = buildSurgeProxyUrl(playlist, kind, rootHeaders, rootRequiresProxy)
                if (seenUrls.add(finalUrl)) {
                    val qVal = parseQualityInt(stream.optString("quality"), playlist, Qualities.P1080.value)
                    val lbl = when (kind) {
                        StreamKind.DASH -> "DASH (Surge)"
                        StreamKind.MP4 -> normalizeQualityLabel("", qVal)
                        StreamKind.HLS -> "Chính (HLS)"
                    }
                    variants.add(StreamVariant(finalUrl, kind, qVal, lbl, rootHeaders))
                }
            }

            // 2. Danh sách đa chất lượng MP4/HLS từ stream.qualities (4K, 1080p, 720p, 480p, 360p...)
            val qualitiesObj = stream.optJSONObject("qualities")
            if (qualitiesObj != null) {
                val qKeys = qualitiesObj.keys()
                while (qKeys.hasNext()) {
                    val qKey = qKeys.next()
                    val qObj = qualitiesObj.optJSONObject(qKey) ?: continue
                    val qUrl = qObj.optString("url").ifBlank { qObj.optString("playlist") }.trim()
                    if (qUrl.isEmpty() || qUrl.equals("null", ignoreCase = true)) continue
                    val qType = qObj.optString("type", "mp4")
                    val qKind = detectStreamKind(qType, qUrl)
                    val qHeaders = jsonObjToHeaderMap(
                        qObj.optJSONObject("headers") ?: qObj.optJSONObject("playlistHeaders")
                    ).ifEmpty { rootHeaders }
                    val qProxy = if (qObj.has("requiresProxy")) qObj.optBoolean("requiresProxy") else rootRequiresProxy
                    val finalUrl = buildSurgeProxyUrl(qUrl, qKind, qHeaders, qProxy)
                    if (seenUrls.add(finalUrl)) {
                        val qVal = parseQualityInt(qKey, qUrl, Qualities.P720.value)
                        val lbl = normalizeQualityLabel(qKey, qVal)
                        variants.add(StreamVariant(finalUrl, qKind, qVal, lbl, qHeaders))
                    }
                }
            }

            // 3. Các nguồn dự phòng stream.alternates (nếu có)
            fun addAlternate(altKey: String, aObj: JSONObject) {
                val aUrl = aObj.optString("playlist").ifBlank { aObj.optString("url") }.trim()
                if (aUrl.isEmpty() || aUrl.equals("null", ignoreCase = true)) return
                val aType = aObj.optString("type").ifBlank { aObj.optString("deliveryType") }
                val aKind = detectStreamKind(aType, aUrl)
                val aHeaders = jsonObjToHeaderMap(
                    aObj.optJSONObject("playlistHeaders") ?: aObj.optJSONObject("headers")
                ).ifEmpty { rootHeaders }
                val aProxy = if (aObj.has("requiresProxy")) aObj.optBoolean("requiresProxy") else false
                val finalUrl = buildSurgeProxyUrl(aUrl, aKind, aHeaders, aProxy)
                if (seenUrls.add(finalUrl)) {
                    val qVal = parseQualityInt(altKey, aUrl, Qualities.P1080.value)
                    val cleanKey = altKey.trim().replaceFirstChar { it.uppercase() }
                    variants.add(StreamVariant(finalUrl, aKind, qVal, "Dự phòng $cleanKey", aHeaders))
                }
            }

            val altObj = stream.optJSONObject("alternates")
            if (altObj != null) {
                val aKeys = altObj.keys()
                while (aKeys.hasNext()) {
                    val k = aKeys.next()
                    altObj.optJSONObject(k)?.let { addAlternate(k, it) }
                }
            } else {
                val altArr = stream.optJSONArray("alternates")
                if (altArr != null) {
                    for (i in 0 until altArr.length()) {
                        altArr.optJSONObject(i)?.let { addAlternate("#${i + 1}", it) }
                    }
                }
            }

            if (variants.isEmpty()) return null

            // 4. Phụ đề đi kèm từ API VidLink (captions)
            val subs = mutableListOf<Pair<String, String>>()
            val seenSubs = HashSet<String>()
            val captions = stream.optJSONArray("captions")
            if (captions != null) {
                for (i in 0 until captions.length()) {
                    val c = captions.optJSONObject(i) ?: continue
                    val u = c.optString("url").ifBlank { c.optString("file") }.trim()
                    if (u.startsWith("http") && seenSubs.add(u)) {
                        val rawLang = c.optString("language")
                            .ifBlank { c.optString("label") }
                            .ifBlank { c.optString("lang") }
                            .ifBlank { "Subtitle" }
                        subs.add(formatVidLinkSubLabel(rawLang, u) to u)
                    }
                }
            }

            StreamResult(variants, subs)
        } catch (_: Exception) {
            null
        }
    }

    private fun formatVidLinkSubLabel(rawLang: String, url: String): String {
        val clean = rawLang.trim()
        return when {
            SubtitleFetcher.isVietnameseLabel(clean) ||
                Regex("""(^|[._/-])(vi|vie|viet)([._/-]|$)""", RegexOption.IGNORE_CASE).containsMatchIn(url.substringBefore("?")) ->
                "Tiếng Việt [VidLink]"
            SubtitleFetcher.isEnglishLabel(clean) -> "English [VidLink]"
            clean.isNotBlank() && !clean.equals("Subtitle", true) -> "$clean [VidLink]"
            else -> "VidLink Subtitle"
        }
    }

    // =====================================================================================
    // 5. SNIFFING NÂNG CAO TRONG WEBVIEW (HOOK FETCH/XHR + INTERCEPT + SUBTITLES)
    // =====================================================================================
    @SuppressLint("SetJavaScriptEnabled")
    private suspend fun sniffStream(pageUrl: String, ua: String, seen: MutableList<String>): StreamResult? {
        return suspendCoroutine { cont ->
            val handler = Handler(Looper.getMainLooper())
            handler.post {
                val ctx: Context? = CommonActivity.activity
                if (ctx == null) {
                    ClipboardLogger.logAndCopy("VidLink", "Không có Context để khởi tạo WebView")
                    cont.resume(null)
                    return@post
                }

                try {
                    val w = 1080
                    val h = 1920
                    val wv = WebView(ctx)
                    var finished = false
                    var fallbackScheduled = false

                    val interceptedVariants = mutableListOf<StreamVariant>()
                    val interceptedSubUrls = linkedMapOf<String, String>()
                    val seenInterceptUrls = HashSet<String>()

                    fun buildFallbackResult(): StreamResult? {
                        val vars = synchronized(interceptedVariants) { interceptedVariants.toList() }
                        if (vars.isEmpty()) return null
                        val subs = synchronized(interceptedSubUrls) {
                            interceptedSubUrls.entries.map { (u, lbl) -> lbl to u }
                        }
                        return StreamResult(vars, subs)
                    }

                    fun mergeWithIntercepted(apiResult: StreamResult): StreamResult {
                        val mergedVars = ArrayList<StreamVariant>(apiResult.variants)
                        val seenVarUrls = mergedVars.mapTo(HashSet()) { it.url }
                        synchronized(interceptedVariants) {
                            for (iv in interceptedVariants) {
                                if (seenVarUrls.add(iv.url)) mergedVars.add(iv)
                            }
                        }
                        val mergedSubs = ArrayList<Pair<String, String>>(apiResult.subtitles)
                        val seenSubUrls = mergedSubs.mapTo(HashSet()) { it.second }
                        synchronized(interceptedSubUrls) {
                            for ((u, lbl) in interceptedSubUrls) {
                                if (seenSubUrls.add(u)) mergedSubs.add(lbl to u)
                            }
                        }
                        return StreamResult(mergedVars, mergedSubs)
                    }

                    fun finish(res: StreamResult?) {
                        if (finished) return
                        finished = true
                        handler.removeCallbacksAndMessages(null)
                        try {
                            wv.stopLoading()
                            (wv.parent as? ViewGroup)?.removeView(wv)
                            wv.destroy()
                        } catch (_: Exception) {}
                        cont.resume(res)
                    }

                    handler.postDelayed({
                        if (!finished) {
                            val fb = buildFallbackResult()
                            if (fb != null) {
                                finish(fb)
                            } else {
                                ClipboardLogger.logAndCopy("VidLink Timeout", "Seen requests:\n" + seen.takeLast(12).joinToString("\n"))
                                finish(null)
                            }
                        }
                    }, 25_000)

                    val streamRegex = Regex("""\.mpd(\?|$)|\.m3u8(\?|$)|\.mp4(\?|$)""", RegexOption.IGNORE_CASE)
                    val subRegex = Regex("""\.(vtt|srt)(\?|$)""", RegexOption.IGNORE_CASE)
                    val junkRegex = Regex("""\.(css|png|jpe?g|gif|svg|ico|woff2?|ttf)(\?|$)""", RegexOption.IGNORE_CASE)

                    wv.settings.apply {
                        javaScriptEnabled = true
                        domStorageEnabled = true
                        databaseEnabled = true
                        mediaPlaybackRequiresUserGesture = false
                        javaScriptCanOpenWindowsAutomatically = false
                        setSupportMultipleWindows(false)
                        userAgentString = ua
                        mixedContentMode = WebSettings.MIXED_CONTENT_ALWAYS_ALLOW
                    }

                    val hookScript = """
                        (function() {
                            if (window.__vhooked) return;
                            window.__vhooked = true;
                            var origFetch = window.fetch;
                            if (origFetch) {
                                window.fetch = async function() {
                                    var args = arguments;
                                    var r = await origFetch.apply(this, args);
                                    try {
                                        var u = typeof args[0] === 'string' ? args[0] : (args[0] && args[0].url ? args[0].url : '');
                                        if (u && u.indexOf('/api/b/') !== -1) {
                                            var c = r.clone();
                                            c.text().then(function(t) {
                                                console.log('VIDLINK_API_JSON:' + t);
                                            }).catch(function(){});
                                        }
                                    } catch(e) {}
                                    return r;
                                };
                            }
                            var origOpen = XMLHttpRequest.prototype.open;
                            var origSend = XMLHttpRequest.prototype.send;
                            XMLHttpRequest.prototype.open = function(m, url) {
                                this.__vUrl = url || '';
                                return origOpen.apply(this, arguments);
                            };
                            XMLHttpRequest.prototype.send = function() {
                                this.addEventListener('load', function() {
                                    try {
                                        if (this.__vUrl && this.__vUrl.indexOf('/api/b/') !== -1 && this.responseText) {
                                            console.log('VIDLINK_API_JSON:' + this.responseText);
                                        }
                                    } catch(e) {}
                                });
                                return origSend.apply(this, arguments);
                            };
                        })();
                    """.trimIndent()

                    wv.webChromeClient = object : WebChromeClient() {
                        override fun onCreateWindow(view: WebView?, isDialog: Boolean, isUserGesture: Boolean, resultMsg: android.os.Message?): Boolean = false

                        override fun onConsoleMessage(consoleMessage: ConsoleMessage?): Boolean {
                            val msg = consoleMessage?.message() ?: return super.onConsoleMessage(consoleMessage)
                            if (msg.startsWith("VIDLINK_API_JSON:")) {
                                val json = msg.removePrefix("VIDLINK_API_JSON:")
                                val parsed = parseStreamJson(json)
                                if (parsed != null) {
                                    handler.postDelayed({
                                        if (!finished) finish(mergeWithIntercepted(parsed))
                                    }, 250)
                                    return true
                                }
                            }
                            return super.onConsoleMessage(consoleMessage)
                        }
                    }

                    val clickJs = """
                        (function() {
                            function fire(sel) {
                                var els = document.querySelectorAll(sel);
                                for (var i = 0; i < els.length; i++) {
                                    try { els[i].click(); } catch(e) {}
                                }
                            }
                            fire('#bigPlay');
                            fire('.jw-display-icon-container, .jw-icon-display, .jw-bigplay');
                            fire('media-player, media-play-button, [data-media-button], .vds-play-button, button[aria-label="Play"]');
                            var v = document.querySelector('video');
                            if (v) {
                                v.muted = true;
                                var p = v.play();
                                if (p && p.catch) p.catch(function(){});
                            }
                        })();
                    """.trimIndent()

                    var taps = 0
                    fun tap() {
                        if (finished) return
                        taps++
                        try {
                            wv.evaluateJavascript(hookScript, null)
                            wv.evaluateJavascript(clickJs, null)
                            val t = SystemClock.uptimeMillis()
                            val d = MotionEvent.obtain(t, t, MotionEvent.ACTION_DOWN, w / 2f, h / 2f, 0)
                            val u = MotionEvent.obtain(t, t + 50, MotionEvent.ACTION_UP, w / 2f, h / 2f, 0)
                            wv.dispatchTouchEvent(d)
                            wv.dispatchTouchEvent(u)
                            d.recycle(); u.recycle()
                        } catch (_: Exception) {}

                        if (taps < 20 && !finished) {
                            handler.postDelayed({ tap() }, 1200)
                        }
                    }

                    wv.webViewClient = object : WebViewClient() {
                        override fun shouldInterceptRequest(view: WebView?, request: WebResourceRequest?): WebResourceResponse? {
                            val u = request?.url?.toString() ?: return null
                            if (!junkRegex.containsMatchIn(u) && seen.size < 60) {
                                seen.add(u.take(200))
                            }

                            if (subRegex.containsMatchIn(u) &&
                                !u.contains("sprite", true) &&
                                !u.contains("thumb", true) &&
                                !u.contains("preview", true) &&
                                !u.contains("trickplay", true)
                            ) {
                                synchronized(interceptedSubUrls) {
                                    if (!interceptedSubUrls.containsKey(u)) {
                                        interceptedSubUrls[u] = formatVidLinkSubLabel("", u)
                                    }
                                }
                            }

                            if (streamRegex.containsMatchIn(u)) {
                                val reqHeaders = LinkedHashMap<String, String>()
                                request.requestHeaders?.forEach { (k, v) ->
                                    if (!k.equals("Host", true) && v.isNotBlank()) reqHeaders[k] = v
                                }
                                val cookie = runCatching { CookieManager.getInstance().getCookie(u) }.getOrNull()
                                if (!cookie.isNullOrBlank() && reqHeaders.keys.none { it.equals("Cookie", true) }) {
                                    reqHeaders["Cookie"] = cookie
                                }

                                val kind = when {
                                    u.contains(".mpd", true) -> StreamKind.DASH
                                    u.contains(".mp4", true) -> StreamKind.MP4
                                    else -> StreamKind.HLS
                                }
                                val label = when (kind) {
                                    StreamKind.DASH -> "DASH (WebView)"
                                    StreamKind.MP4 -> normalizeQualityLabel("", parseQualityInt("", u, Qualities.P1080.value))
                                    StreamKind.HLS -> "HLS (WebView)"
                                }
                                val qVal = parseQualityInt("", u, Qualities.P1080.value)

                                synchronized(interceptedVariants) {
                                    if (seenInterceptUrls.add(u)) {
                                        interceptedVariants.add(StreamVariant(u, kind, qVal, label, reqHeaders))
                                    }
                                }

                                if (!fallbackScheduled) {
                                    fallbackScheduled = true
                                    handler.postDelayed({
                                        if (!finished) {
                                            buildFallbackResult()?.let { finish(it) }
                                        }
                                    }, 1_800)
                                }
                            }
                            return null
                        }

                        override fun shouldOverrideUrlLoading(view: WebView?, request: WebResourceRequest?): Boolean {
                            val u = request?.url?.toString() ?: return false
                            val ok = u.startsWith("https://vidlink.pro") || u.contains("surge.flooderrr.store")
                            return !ok
                        }

                        override fun onPageStarted(view: WebView?, url: String?, favicon: android.graphics.Bitmap?) {
                            wv.evaluateJavascript(hookScript, null)
                        }

                        override fun onPageFinished(view: WebView?, url: String?) {
                            wv.evaluateJavascript(hookScript, null)
                            handler.postDelayed({ tap() }, 600)
                        }
                    }

                    wv.measure(View.MeasureSpec.makeMeasureSpec(w, View.MeasureSpec.EXACTLY), View.MeasureSpec.makeMeasureSpec(h, View.MeasureSpec.EXACTLY))
                    wv.layout(0, 0, w, h)
                    wv.translationX = -4000f
                    CommonActivity.activity?.addContentView(wv, ViewGroup.LayoutParams(w, h))

                    val headers = mapOf(
                        "Referer" to "https://vidlink.pro/",
                        "Origin" to "https://vidlink.pro"
                    )
                    wv.loadUrl(pageUrl, headers)
                } catch (e: Exception) {
                    ClipboardLogger.logAndCopy("VidLink Init Error", e.message ?: "Unknown")
                    cont.resume(null)
                }
            }
        }
    }

    private fun buildStreamHeaders(v: StreamVariant, ua: String): Pair<String, Map<String, String>> {
        val headers = LinkedHashMap<String, String>()
        if (v.url.startsWith("https://surge.flooderrr.store/")) {
            headers["User-Agent"] = ua
            headers["Origin"] = "https://vidlink.pro"
            headers["Referer"] = "https://vidlink.pro/"
            headers["Accept"] = "*/*"
            return "https://vidlink.pro/" to headers
        }

        v.headers.forEach { (k, value) ->
            if (!k.equals("Host", true) && !k.equals("Content-Length", true) && value.isNotBlank()) {
                headers[k] = value
            }
        }
        if (headers.keys.none { it.equals("User-Agent", true) }) headers["User-Agent"] = ua
        if (headers.keys.none { it.equals("Referer", true) }) headers["Referer"] = "https://vidlink.pro/"
        if (headers.keys.none { it.equals("Origin", true) }) headers["Origin"] = "https://vidlink.pro"
        if (headers.keys.none { it.equals("Accept", true) }) headers["Accept"] = "*/*"
        val ref = findHeaderIgnoreCase(headers, "Referer") ?: "https://vidlink.pro/"
        return ref to headers
    }

    override suspend fun loadLinks(
        data: String,
        isCasting: Boolean,
        subtitleCallback: (SubtitleFile) -> Unit,
        callback: (ExtractorLink) -> Unit
    ): Boolean {
        val ref = parseRef(data) ?: return false
        val isSeries = ref.type == "tv"
        val pageUrl = if (!isSeries) {
            "https://vidlink.pro/movie/${ref.id}?autoplay=true&player=jw"
        } else {
            val s = ref.season ?: 1
            val e = ref.episode ?: 1
            "https://vidlink.pro/tv/${ref.id}/$s/$e?autoplay=true&player=jw"
        }

        val ua = "Mozilla/5.0 (Linux; Android 13; Pixel 7 Pro) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/124.0.0.0 Mobile Safari/537.36"
        val seen = mutableListOf<String>()

        // Chạy tìm phụ đề OpenSubtitles + SubDL song song trong khi WebView sniff stream
        val cached = metaCache[ref.id]
        val subPool: ExecutorService = Executors.newSingleThreadExecutor()
        val subFuture: Future<List<SubtitleFetcher.SubEntry>> = subPool.submit(
            Callable {
                SubtitleFetcher.fetch(
                    SubtitleFetcher.Query(
                        imdbId = cached?.imdbId,
                        tmdbId = ref.id.toString(),
                        title = cached?.title ?: "",
                        year = cached?.year,
                        season = if (isSeries) (ref.season ?: 1) else null,
                        episode = if (isSeries) (ref.episode ?: 1) else null,
                        isSeries = isSeries
                    )
                )
            }
        )

        return try {
            ClipboardLogger.logAndCopy("VidLink Start", "Target: $pageUrl")
            val result = sniffStream(pageUrl, ua, seen)
            val seenStreamUrls = HashSet<String>()
            var emittedLinks = 0

            if (result != null && result.variants.isNotEmpty()) {
                val sortedVariants = result.variants.sortedWith(
                    compareBy<StreamVariant> {
                        when (it.kind) {
                            StreamKind.MP4 -> 0
                            StreamKind.HLS -> 1
                            StreamKind.DASH -> 2
                        }
                    }.thenByDescending { it.quality }
                )

                for (v in sortedVariants) {
                    val (refHeader, outHeaders) = buildStreamHeaders(v, ua)
                    when (v.kind) {
                        StreamKind.HLS -> {
                            val m3u8Links = try {
                                M3u8Helper.generateM3u8(
                                    source = name,
                                    streamUrl = v.url,
                                    referer = refHeader,
                                    headers = outHeaders
                                )
                            } catch (_: Exception) {
                                emptyList()
                            }

                            if (m3u8Links.size > 1 || (m3u8Links.size == 1 && m3u8Links[0].quality != Qualities.Unknown.value)) {
                                for (link in m3u8Links) {
                                    if (seenStreamUrls.add(link.url)) {
                                        callback.invoke(link)
                                        emittedLinks++
                                    }
                                }
                            } else if (seenStreamUrls.add(v.url)) {
                                callback.invoke(
                                    newExtractorLink(
                                        source = name,
                                        name = "$name · ${v.label}",
                                        url = v.url,
                                        type = ExtractorLinkType.M3U8
                                    ) {
                                        this.referer = refHeader
                                        this.headers = outHeaders
                                        this.quality = v.quality
                                    }
                                )
                                emittedLinks++
                            }
                        }

                        StreamKind.MP4 -> {
                            if (seenStreamUrls.add(v.url)) {
                                callback.invoke(
                                    newExtractorLink(
                                        source = name,
                                        name = "$name · ${v.label} (MP4)",
                                        url = v.url,
                                        type = ExtractorLinkType.VIDEO
                                    ) {
                                        this.referer = refHeader
                                        this.headers = outHeaders
                                        this.quality = v.quality
                                    }
                                )
                                emittedLinks++
                            }
                        }

                        StreamKind.DASH -> {
                            if (seenStreamUrls.add(v.url)) {
                                callback.invoke(
                                    newExtractorLink(
                                        source = name,
                                        name = "$name · ${v.label}",
                                        url = v.url,
                                        type = ExtractorLinkType.DASH
                                    ) {
                                        this.referer = refHeader
                                        this.headers = outHeaders
                                        this.quality = v.quality
                                    }
                                )
                                emittedLinks++
                            }
                        }
                    }
                }
            }

            // Gom phụ đề: Tiếng Việt (OpenSubs/SubDL -> VidLink) -> English (OpenSubs/SubDL -> VidLink) -> Ngôn ngữ khác
            val extSubs: List<SubtitleFetcher.SubEntry> =
                runCatching { subFuture.get(4_500L, TimeUnit.MILLISECONDS) }.getOrNull() ?: emptyList()
            val webSubs = result?.subtitles ?: emptyList()
            val seenSubUrls = HashSet<String>()
            var subCount = 0

            for (sub in extSubs.filter { it.langCode == "vi" }) {
                if (seenSubUrls.add(sub.url)) {
                    subtitleCallback.invoke(SubtitleFile(sub.label, sub.url))
                    subCount++
                }
            }
            for ((lbl, url) in webSubs.filter { SubtitleFetcher.isVietnameseLabel(it.first) }) {
                if (seenSubUrls.add(url)) {
                    subtitleCallback.invoke(SubtitleFile(lbl, url))
                    subCount++
                }
            }

            for (sub in extSubs.filter { it.langCode == "en" }) {
                if (seenSubUrls.add(sub.url)) {
                    subtitleCallback.invoke(SubtitleFile(sub.label, sub.url))
                    subCount++
                }
            }
            for ((lbl, url) in webSubs.filter { SubtitleFetcher.isEnglishLabel(it.first) }.take(2)) {
                if (seenSubUrls.add(url)) {
                    subtitleCallback.invoke(SubtitleFile(lbl, url))
                    subCount++
                }
            }

            val langCounts = HashMap<String, Int>()
            for ((lbl, url) in webSubs.filter {
                !SubtitleFetcher.isVietnameseLabel(it.first) && !SubtitleFetcher.isEnglishLabel(it.first)
            }) {
                if (subCount >= 22) break
                if (!seenSubUrls.add(url)) continue
                val normLang = lbl.lowercase().replace(Regex("""[\d\s\-_().:]+"""), "").take(12)
                val cnt = langCounts[normLang] ?: 0
                if (cnt >= 3) continue
                langCounts[normLang] = cnt + 1
                subtitleCallback.invoke(SubtitleFile(lbl, url))
                subCount++
            }

            if (emittedLinks > 0) {
                ClipboardLogger.logAndCopy(
                    "VidLink Success",
                    "Streams: $emittedLinks | Subs: $subCount\nFirst: ${seenStreamUrls.firstOrNull()}"
                )
                return true
            }

            ClipboardLogger.logAndCopy(
                "VidLink Error",
                "Không bắt được link stream từ VidLink\nSeen:\n" + seen.takeLast(10).joinToString("\n")
            )
            false
        } finally {
            subPool.shutdownNow()
        }
    }
}

// Hỗ trợ tương thích ngược cho VidLinkPlugin.kt
typealias VidLinkProvider = VidlinkProvider

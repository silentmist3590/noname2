package com.lagradost

import android.annotation.SuppressLint
import android.content.Context
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.view.MotionEvent
import android.view.View
import android.view.ViewGroup
import android.webkit.WebChromeClient
import android.webkit.WebResourceRequest
import android.webkit.WebResourceResponse
import android.webkit.WebSettings
import android.webkit.WebView
import android.webkit.WebViewClient
import com.fasterxml.jackson.annotation.JsonProperty
import com.fasterxml.jackson.module.kotlin.jacksonObjectMapper
import com.fasterxml.jackson.module.kotlin.readValue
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
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.InputStream
import java.net.InetAddress
import java.net.ServerSocket
import java.net.Socket
import java.net.URLEncoder
import java.nio.ByteBuffer
import java.nio.charset.Charset
import java.nio.charset.CodingErrorAction
import java.util.concurrent.Callable
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors
import java.util.concurrent.Future
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import java.util.zip.GZIPInputStream
import java.util.zip.ZipInputStream
import kotlin.coroutines.resume
import kotlin.coroutines.suspendCoroutine

private const val NBG_TMDB_PROXY = "https://tmdb-proxy.silentmist3590.workers.dev/3"
private const val NBG_TMDB_API_KEY = "8476a7ab80ad76f0936744df0430e67c"
private const val NBG_BROWSER_UA =
    "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/137.0.0.0 Safari/537.36"

/**
 * Server HTTP nội bộ 127.0.0.1 (LRU 16 mục) giải nén .zip (SubDL) & .gz (OpenSubtitles) về UTF-8 thuần cho ExoPlayer.
 */
private object NontonGoSubServer {
    private const val MAX_CACHE_ITEMS = 16
    private val lock = Any()
    private val counter = AtomicInteger(0)
    private val cache = object : LinkedHashMap<String, Pair<String, ByteArray>>(20, 0.75f, true) {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<String, Pair<String, ByteArray>>?): Boolean =
            size > MAX_CACHE_ITEMS
    }

    @Volatile
    private var boundPort: Int = -1

    private fun ensureStarted(): Int {
        if (boundPort > 0) return boundPort
        synchronized(lock) {
            if (boundPort > 0) return boundPort
            val server = ServerSocket(0, 16, InetAddress.getByName("127.0.0.1"))
            boundPort = server.localPort
            val worker = Thread {
                while (true) {
                    val sock = try { server.accept() } catch (_: Throwable) { break }
                    handleSocket(sock)
                }
            }
            worker.name = "NontonGo-SubServer"
            worker.isDaemon = true
            worker.start()
            return boundPort
        }
    }

    private fun handleSocket(sock: Socket) {
        try {
            sock.soTimeout = 3000
            val reader = sock.getInputStream().bufferedReader(Charsets.UTF_8)
            val reqLine = reader.readLine() ?: return
            var headerLines = 0
            while (headerLines < 32) {
                val h = reader.readLine() ?: break
                if (h.isEmpty()) break
                headerLines++
            }
            val parts = reqLine.split(' ')
            val method = parts.getOrNull(0)?.uppercase() ?: "GET"
            val path = parts.getOrNull(1)?.substringBefore('?') ?: ""
            val key = path.substringAfterLast('/')
            val entry = synchronized(lock) { cache[key] }

            val out = sock.getOutputStream()
            if (entry == null) {
                out.write("HTTP/1.1 404 Not Found\r\nContent-Length: 0\r\nConnection: close\r\n\r\n".toByteArray(Charsets.US_ASCII))
            } else {
                val (mime, bytes) = entry
                val hdr = "HTTP/1.1 200 OK\r\nContent-Type: $mime\r\nContent-Length: ${bytes.size}\r\nAccess-Control-Allow-Origin: *\r\nConnection: close\r\n\r\n"
                out.write(hdr.toByteArray(Charsets.US_ASCII))
                if (method != "HEAD") out.write(bytes)
            }
            out.flush()
        } catch (_: Throwable) {
        } finally {
            try { sock.close() } catch (_: Throwable) {}
        }
    }

    fun hostSubtitle(ext: String, utf8Bytes: ByteArray): String? {
        return try {
            val port = ensureStarted()
            val cleanExt = ext.lowercase().let { if (it in listOf("srt", "vtt", "ass", "ssa")) it else "srt" }
            val mime = when (cleanExt) {
                "vtt" -> "text/vtt; charset=utf-8"
                "ass", "ssa" -> "text/x-ssa; charset=utf-8"
                else -> "application/x-subrip; charset=utf-8"
            }
            val key = "sub_${counter.incrementAndGet()}.$cleanExt"
            synchronized(lock) { cache[key] = mime to utf8Bytes }
            "http://127.0.0.1:$port/sub/$key"
        } catch (_: Throwable) {
            null
        }
    }
}

/**
 * Bộ tìm & giải nén phụ đề song song cho NontonGo (OpenSubtitles + SubDL):
 * - 02 Tiếng Việt + 01 Tiếng Anh từ OpenSubtitles (rest.opensubtitles.org + Stremio v3 fallback).
 * - 02 Tiếng Việt + 01 Tiếng Anh từ SubDL (API + keyless qua subdl.com + giải nén ZIP).
 * - Tự giải nén .zip / .gz, bỏ qua .rar / .7z để thử bản khác, chuẩn hóa UTF-8 / Windows-1258.
 */
private object NontonGoSubtitles {
    private const val SUBDL_API_KEY = "xHeOWlCfS9o4EKmK7OwbeOBIhfbIHr2Y"
    private const val MAX_ARCHIVE_BYTES = 2_097_152
    private const val TARGET_OS_VI = 2
    private const val TARGET_OS_EN = 1
    private const val TARGET_SD_VI = 2
    private const val TARGET_SD_EN = 1

    private val tmdbHosts = listOf(
        NBG_TMDB_PROXY,
        "https://api.tmdb.org/3",
        "https://api.themoviedb.org/3"
    )

    data class SubCandidate(
        val langCode: String,
        val label: String,
        val url: String,
        val source: String,
        val score: Int
    )

    data class ResolvedMeta(
        val imdbId: String?,
        val tmdbId: String?,
        val title: String?,
        val year: Int?
    )

    fun isVietnameseLabel(raw: String): Boolean {
        val s = raw.trim().lowercase()
        return s == "vi" || s == "vie" || s.contains("viet") || s.contains("tiếng việt") || s.contains("tieng viet")
    }

    fun isEnglishLabel(raw: String): Boolean {
        val s = raw.trim().lowercase()
        return s == "en" || s == "eng" || s.startsWith("english")
    }

    fun normalizeLang(raw: String): String {
        val s = raw.trim().lowercase()
        return when {
            s == "vi" || s == "vie" || s.contains("viet") || s.contains("tiếng việt") || s.contains("tieng viet") -> "vi"
            s == "en" || s == "eng" || s.contains("english") -> "en"
            else -> s
        }
    }

    fun submitAll(
        pool: ExecutorService,
        client: OkHttpClient,
        imdbId: String?,
        tmdbId: Int?,
        title: String?,
        year: Int?,
        season: Int?,
        episode: Int?,
        isTv: Boolean
    ): Future<List<SubCandidate>> {
        ClipboardLogger.log(
            "SUBS",
            "Tìm song song 2 VI + 1 EN (OpenSubs & SubDL) | imdb=${imdbId ?: "-"} tmdb=${tmdbId ?: "-"} title=${title ?: "-"}"
        )
        return pool.submit(Callable<List<SubCandidate>> {
            val resolved = resolveMeta(client, imdbId, tmdbId, title, year, isTv)
            val effImdb = resolved.imdbId
            val effTmdb = resolved.tmdbId
            val effTitle = resolved.title
            val effYear = resolved.year

            val futures = listOf(
                pool.submit(Callable<List<SubCandidate>> {
                    fromOpenSubtitlesQuota(client, effImdb, effTitle, season, episode, "vie", TARGET_OS_VI)
                }),
                pool.submit(Callable<List<SubCandidate>> {
                    fromOpenSubtitlesQuota(client, effImdb, effTitle, season, episode, "eng", TARGET_OS_EN)
                }),
                pool.submit(Callable<List<SubCandidate>> {
                    fromSubDLQuota(client, effImdb, effTmdb, effTitle, effYear, season, episode, isTv)
                })
            )

            val merged = ArrayList<SubCandidate>(8)
            val deadline = System.currentTimeMillis() + 9_000L
            for (f in futures) {
                val rem = (deadline - System.currentTimeMillis()).coerceAtLeast(350L)
                val list = runCatching { f.get(rem, TimeUnit.MILLISECONDS) }.getOrNull() ?: emptyList()
                merged.addAll(list)
            }
            merged
                .distinctBy { it.url }
                .sortedWith(compareBy<SubCandidate> { if (it.langCode == "vi") 0 else 1 }.thenByDescending { it.score })
        })
    }

    fun awaitResults(future: Future<List<SubCandidate>>?, timeoutMs: Long = 9_500L): List<SubCandidate> {
        if (future == null) return emptyList()
        return runCatching { future.get(timeoutMs, TimeUnit.MILLISECONDS) }.getOrNull() ?: emptyList()
    }

    private fun httpGetBytes(client: OkHttpClient, url: String, headers: Map<String, String> = emptyMap()): ByteArray? {
        return runCatching {
            val rb = Request.Builder().url(url).header("User-Agent", NBG_BROWSER_UA)
            headers.forEach { (k, v) -> rb.header(k, v) }
            client.newCall(rb.build()).execute().use { resp ->
                if (!resp.isSuccessful) return@use null
                val body = resp.body ?: return@use null
                readBoundedBytes(body.byteStream(), MAX_ARCHIVE_BYTES)
            }
        }.getOrNull()?.takeIf { it.isNotEmpty() }
    }

    private fun httpGetText(client: OkHttpClient, url: String, headers: Map<String, String> = emptyMap()): String? =
        httpGetBytes(client, url, headers)?.toString(Charsets.UTF_8)

    private fun readBoundedBytes(stream: InputStream, limit: Int): ByteArray {
        val buf = ByteArray(8192)
        val out = ByteArrayOutputStream()
        var total = 0
        while (total < limit) {
            val n = stream.read(buf, 0, minOf(buf.size, limit - total))
            if (n <= 0) break
            out.write(buf, 0, n)
            total += n
        }
        return out.toByteArray()
    }

    private fun decodeTextBytes(bytes: ByteArray): String {
        if (bytes.size >= 3 && bytes[0] == 0xEF.toByte() && bytes[1] == 0xBB.toByte() && bytes[2] == 0xBF.toByte()) {
            return String(bytes, 3, bytes.size - 3, Charsets.UTF_8)
        }
        if (bytes.size >= 2 && bytes[0] == 0xFF.toByte() && bytes[1] == 0xFE.toByte()) {
            return String(bytes, 2, bytes.size - 2, Charsets.UTF_16LE)
        }
        if (bytes.size >= 2 && bytes[0] == 0xFE.toByte() && bytes[1] == 0xFF.toByte()) {
            return String(bytes, 2, bytes.size - 2, Charsets.UTF_16BE)
        }
        return try {
            val dec = Charsets.UTF_8.newDecoder()
                .onMalformedInput(CodingErrorAction.REPORT)
                .onUnmappableCharacter(CodingErrorAction.REPORT)
            dec.decode(ByteBuffer.wrap(bytes)).toString()
        } catch (_: Throwable) {
            runCatching { String(bytes, Charset.forName("windows-1258")) }.getOrElse { String(bytes, Charsets.UTF_8) }
        }
    }

    private fun looksLikeSubtitle(text: String): Boolean {
        val sample = text.trimStart().take(4096)
        if (sample.length < 16) return false
        val low = sample.lowercase()
        if (low.startsWith("<!doctype") || low.startsWith("<html")) return false
        return sample.contains("-->") || low.startsWith("webvtt") || low.contains("[events]") || low.contains("dialogue:")
    }

    private fun detectExt(text: String, fileName: String = ""): String {
        val lower = fileName.lowercase()
        val head = text.trimStart()
        return when {
            head.startsWith("WEBVTT", true) || lower.endsWith(".vtt") -> "vtt"
            head.contains("[Script Info]", true) || lower.endsWith(".ass") -> "ass"
            lower.endsWith(".ssa") -> "ssa"
            else -> "srt"
        }
    }

    private fun extractAndHostSubtitle(
        client: OkHttpClient,
        url: String,
        headers: Map<String, String>,
        season: Int?,
        episode: Int?,
        sourceTag: String
    ): String? {
        val raw = httpGetBytes(client, url, headers) ?: return null
        if (raw.size < 16) return null

        // 1. Giải nén ZIP (SubDL)
        if (raw.size >= 4 && raw[0] == 0x50.toByte() && raw[1] == 0x4B.toByte()) {
            var bestScore = -1
            var bestExt = "srt"
            var bestText: String? = null
            try {
                ZipInputStream(ByteArrayInputStream(raw)).use { zis ->
                    while (true) {
                        val entry = zis.nextEntry ?: break
                        if (entry.isDirectory) continue
                        val name = entry.name.lowercase()
                        if (name.contains("__macosx") || name.contains("sample")) continue
                        if (!name.endsWith(".srt") && !name.endsWith(".vtt") && !name.endsWith(".ass") && !name.endsWith(".ssa")) continue
                        val entryBytes = readBoundedBytes(zis, MAX_ARCHIVE_BYTES)
                        val text = decodeTextBytes(entryBytes)
                        if (!looksLikeSubtitle(text)) continue
                        var score = when {
                            name.endsWith(".srt") -> 40
                            name.endsWith(".vtt") -> 35
                            else -> 25
                        }
                        if (episode != null) {
                            val sNum = season ?: 1
                            if (Regex("""(s0?$sNum.?e0?$episode\b|\b${sNum}x0?$episode\b|\be0?$episode\b)""").containsMatchIn(name)) {
                                score += 200
                            }
                        }
                        score += minOf(entryBytes.size / 1024, 150)
                        if (score > bestScore) {
                            bestScore = score
                            bestExt = detectExt(text, name)
                            bestText = text
                        }
                    }
                }
            } catch (_: Throwable) {
                return null
            }
            val finalSub = bestText ?: return null
            return NontonGoSubServer.hostSubtitle(bestExt, finalSub.toByteArray(Charsets.UTF_8))
        }

        // 2. Giải nén GZIP (OpenSubtitles .gz)
        if (raw.size >= 2 && raw[0] == 0x1F.toByte() && raw[1] == 0x8B.toByte()) {
            return try {
                val unzipped = GZIPInputStream(ByteArrayInputStream(raw)).use { readBoundedBytes(it, MAX_ARCHIVE_BYTES) }
                val text = decodeTextBytes(unzipped)
                if (!looksLikeSubtitle(text)) return null
                NontonGoSubServer.hostSubtitle(detectExt(text), text.toByteArray(Charsets.UTF_8))
            } catch (_: Throwable) {
                null
            }
        }

        // 3. Bỏ qua file nén RAR / 7z để thử bản khác
        val isRar = raw.size >= 4 && raw[0] == 0x52.toByte() && raw[1] == 0x61.toByte() && raw[2] == 0x72.toByte() && raw[3] == 0x21.toByte()
        val is7z = raw.size >= 6 && raw[0] == 0x37.toByte() && raw[1] == 0x7A.toByte() && raw[2] == 0xBC.toByte() && raw[3] == 0xAF.toByte()
        if (isRar || is7z) {
            ClipboardLogger.log("SUBS", "$sourceTag bỏ qua file nén ${if (isRar) "RAR" else "7z"}, tìm bản khác")
            return null
        }

        // 4. Văn bản phụ đề thuần
        val text = decodeTextBytes(raw)
        if (!looksLikeSubtitle(text)) return null
        return NontonGoSubServer.hostSubtitle(detectExt(text), text.toByteArray(Charsets.UTF_8))
    }

    private fun resolveMeta(
        client: OkHttpClient,
        imdbId: String?,
        tmdbId: Int?,
        title: String?,
        year: Int?,
        isTv: Boolean
    ): ResolvedMeta {
        var effImdb = imdbId?.trim()?.takeIf { it.startsWith("tt") }
        var effTmdb = tmdbId?.takeIf { it > 0 }?.toString()
        var effTitle = title?.takeIf { it.isNotBlank() }
        var effYear = year

        if (effTmdb != null && (effImdb == null || effTitle == null || effYear == null)) {
            val kind = if (isTv) "tv" else "movie"
            for (host in tmdbHosts) {
                val txt = httpGetText(
                    client,
                    "$host/$kind/$effTmdb?api_key=$NBG_TMDB_API_KEY&append_to_response=external_ids",
                    mapOf("Accept" to "application/json")
                ) ?: continue
                val obj = runCatching { JSONObject(txt) }.getOrNull() ?: continue
                if (obj.has("status_code")) continue
                if (effImdb == null) {
                    effImdb = obj.optString("imdb_id")
                        .ifBlank { obj.optJSONObject("external_ids")?.optString("imdb_id").orEmpty() }
                        .takeIf { it.startsWith("tt") }
                }
                if (effTitle == null) {
                    effTitle = obj.optString("title").ifBlank { obj.optString("name") }.takeIf { it.isNotBlank() }
                }
                if (effYear == null) {
                    effYear = obj.optString("release_date").ifBlank { obj.optString("first_air_date") }.take(4).toIntOrNull()
                }
                break
            }
        } else if (effImdb != null && (effTmdb == null || effTitle == null || effYear == null)) {
            for (host in tmdbHosts) {
                val txt = httpGetText(
                    client,
                    "$host/find/$effImdb?api_key=$NBG_TMDB_API_KEY&external_source=imdb_id",
                    mapOf("Accept" to "application/json")
                ) ?: continue
                val obj = runCatching { JSONObject(txt) }.getOrNull() ?: continue
                val arrKey = if (isTv) "tv_results" else "movie_results"
                val first = obj.optJSONArray(arrKey)?.optJSONObject(0)
                    ?: obj.optJSONArray("movie_results")?.optJSONObject(0)
                    ?: obj.optJSONArray("tv_results")?.optJSONObject(0)
                    ?: continue
                if (effTmdb == null) effTmdb = first.optInt("id", 0).takeIf { it > 0 }?.toString()
                if (effTitle == null) {
                    effTitle = first.optString("title").ifBlank { first.optString("name") }.takeIf { it.isNotBlank() }
                }
                if (effYear == null) {
                    effYear = first.optString("release_date").ifBlank { first.optString("first_air_date") }.take(4).toIntOrNull()
                }
                break
            }
        }

        return ResolvedMeta(effImdb, effTmdb, effTitle, effYear)
    }

    private fun fromOpenSubtitlesQuota(
        client: OkHttpClient,
        imdbId: String?,
        title: String?,
        season: Int?,
        episode: Int?,
        osLang: String,
        quota: Int
    ): List<SubCandidate> {
        val norm = if (osLang == "vie") "vi" else "en"
        val labelBase = if (norm == "vi") "Tiếng Việt" else "English"
        val out = ArrayList<SubCandidate>(quota)

        val imdbDigits = imdbId?.removePrefix("tt")?.trim()?.takeIf { it.isNotEmpty() && it.all { ch -> ch.isDigit() } }
        val restUrls = ArrayList<String>(3)
        if (!imdbDigits.isNullOrBlank()) {
            val cleanDigits = imdbDigits.trimStart('0').ifEmpty { imdbDigits }
            if (season != null && episode != null) {
                restUrls.add("https://rest.opensubtitles.org/search/episode-$episode/imdbid-$cleanDigits/season-$season/sublanguageid-$osLang")
                restUrls.add("https://rest.opensubtitles.org/search/imdbid-$cleanDigits/sublanguageid-$osLang")
            } else {
                restUrls.add("https://rest.opensubtitles.org/search/imdbid-$cleanDigits/sublanguageid-$osLang")
            }
        } else if (!title.isNullOrBlank()) {
            val q = URLEncoder.encode(title, "UTF-8").replace("+", "%20")
            if (season != null && episode != null) {
                restUrls.add("https://rest.opensubtitles.org/search/episode-$episode/query-$q/season-$season/sublanguageid-$osLang")
            }
            restUrls.add("https://rest.opensubtitles.org/search/query-$q/sublanguageid-$osLang")
        }

        for (restUrl in restUrls) {
            if (out.size >= quota) break
            val jsonText = httpGetText(client, restUrl, mapOf("User-Agent" to "TemporaryUserAgent", "X-User-Agent" to "TemporaryUserAgent"))
                ?: continue
            if (!jsonText.trimStart().startsWith("[")) continue
            val arr = runCatching { JSONArray(jsonText) }.getOrNull() ?: continue
            val items = (0 until arr.length()).mapNotNull { arr.optJSONObject(it) }
                .sortedWith(
                    compareBy<JSONObject> {
                        when (it.optString("SubFormat", "").lowercase()) {
                            "srt", "vtt" -> 0
                            else -> 1
                        }
                    }.thenByDescending { it.optString("SubDownloadsCnt").toIntOrNull() ?: 0 }
                )
            for (item in items) {
                if (out.size >= quota) break
                val fmt = item.optString("SubFormat").lowercase()
                if (fmt.isNotBlank() && fmt !in listOf("srt", "vtt", "ass", "ssa")) continue
                val idFile = item.optString("IDSubtitleFile")
                val gzLink = item.optString("SubDownloadLink")
                val stremioUtf8 = if (idFile.isNotBlank()) {
                    "https://subs5.strem.io/en/download/subencoding-stremio-utf8/src-api/file/$idFile"
                } else ""
                val hosted = (if (stremioUtf8.isNotBlank()) extractAndHostSubtitle(client, stremioUtf8, emptyMap(), season, episode, "OpenSubs") else null)
                    ?: (if (gzLink.startsWith("http")) extractAndHostSubtitle(client, gzLink, emptyMap(), season, episode, "OpenSubs") else null)
                    ?: continue
                val idx = out.size + 1
                out.add(SubCandidate(norm, "$labelBase #$idx [OpenSubs]", hosted, "OpenSubs", 150 - idx))
            }
        }

        if (out.size < quota && !imdbId.isNullOrBlank()) {
            val mediaKey = if (season != null && episode != null) "series/$imdbId:$season:$episode" else "movie/$imdbId"
            val jsonText = httpGetText(client, "https://opensubtitles-v3.strem.io/subtitles/$mediaKey.json")
            if (!jsonText.isNullOrBlank()) {
                val arr = runCatching { JSONObject(jsonText).optJSONArray("subtitles") }.getOrNull()
                if (arr != null) {
                    for (i in 0 until arr.length()) {
                        if (out.size >= quota) break
                        val o = arr.optJSONObject(i) ?: continue
                        val code = normalizeLang(o.optString("lang"))
                        if (code != norm) continue
                        val url = o.optString("url")
                        if (!url.startsWith("http")) continue
                        val hosted = extractAndHostSubtitle(client, url, emptyMap(), season, episode, "OpenSubs-v3") ?: continue
                        val idx = out.size + 1
                        out.add(SubCandidate(norm, "$labelBase #$idx [OpenSubs]", hosted, "OpenSubs", 130 - idx))
                    }
                }
            }
        }

        return out
    }

    private fun fromSubDLQuota(
        client: OkHttpClient,
        imdbId: String?,
        tmdbId: String?,
        title: String?,
        year: Int?,
        season: Int?,
        episode: Int?,
        isTv: Boolean
    ): List<SubCandidate> {
        val out = ArrayList<SubCandidate>(TARGET_SD_VI + TARGET_SD_EN)

        if (SUBDL_API_KEY.isNotBlank()) {
            val params = ArrayList<String>()
            params.add("api_key=${URLEncoder.encode(SUBDL_API_KEY, "UTF-8")}")
            when {
                !imdbId.isNullOrBlank() -> params.add("imdb_id=$imdbId")
                !tmdbId.isNullOrBlank() && tmdbId.all { it.isDigit() } -> params.add("tmdb_id=$tmdbId")
                !title.isNullOrBlank() -> params.add("film_name=${URLEncoder.encode(title, "UTF-8")}")
            }
            if (isTv) {
                params.add("type=tv")
                if (season != null) params.add("season_number=$season")
                if (episode != null) params.add("episode_number=$episode")
            } else {
                params.add("type=movie")
            }
            params.add("languages=VI,EN")
            params.add("subs_per_page=20")
            val jsonText = httpGetText(client, "https://api.subdl.com/api/v1/subtitles?${params.joinToString("&")}")
            if (!jsonText.isNullOrBlank()) {
                val arr = runCatching { JSONObject(jsonText).optJSONArray("subtitles") }.getOrNull()
                if (arr != null) {
                    var viCount = 0
                    var enCount = 0
                    for (i in 0 until arr.length()) {
                        if (viCount >= TARGET_SD_VI && enCount >= TARGET_SD_EN) break
                        val o = arr.optJSONObject(i) ?: continue
                        val code = normalizeLang(o.optString("lang").ifBlank { o.optString("language") })
                        if (code == "vi" && viCount >= TARGET_SD_VI) continue
                        if (code == "en" && enCount >= TARGET_SD_EN) continue
                        if (code != "vi" && code != "en") continue
                        val rawUrl = o.optString("url").ifBlank { o.optString("download_url") }
                        if (rawUrl.isBlank()) continue
                        val full = when {
                            rawUrl.startsWith("http") -> rawUrl
                            rawUrl.startsWith("/") -> "https://dl.subdl.com$rawUrl"
                            else -> "https://dl.subdl.com/$rawUrl"
                        }
                        val hosted = extractAndHostSubtitle(client, full, mapOf("Referer" to "https://subdl.com/"), season, episode, "SubDL") ?: continue
                        if (code == "vi") {
                            viCount++
                            out.add(SubCandidate("vi", "Tiếng Việt #$viCount [SubDL]", hosted, "SubDL", 145 - viCount))
                        } else {
                            enCount++
                            out.add(SubCandidate("en", "English #$enCount [SubDL]", hosted, "SubDL", 95 - enCount))
                        }
                    }
                    if (out.isNotEmpty()) return out
                }
            }
        }

        val pageBase = resolveSubDLPageUrl(client, imdbId, title, year, isTv) ?: return out
        val cleanBase = pageBase.trimEnd('/')
        var viCount = 0
        for (dl in scrapeSubDLLangLinks(client, "$cleanBase/vietnamese", episode)) {
            if (viCount >= TARGET_SD_VI) break
            val hosted = extractAndHostSubtitle(client, dl, mapOf("Referer" to "$cleanBase/vietnamese"), season, episode, "SubDL") ?: continue
            viCount++
            out.add(SubCandidate("vi", "Tiếng Việt #$viCount [SubDL]", hosted, "SubDL", 140 - viCount))
        }
        var enCount = 0
        for (dl in scrapeSubDLLangLinks(client, "$cleanBase/english", episode)) {
            if (enCount >= TARGET_SD_EN) break
            val hosted = extractAndHostSubtitle(client, dl, mapOf("Referer" to "$cleanBase/english"), season, episode, "SubDL") ?: continue
            enCount++
            out.add(SubCandidate("en", "English #$enCount [SubDL]", hosted, "SubDL", 90 - enCount))
        }
        return out
    }

    private fun resolveSubDLPageUrl(
        client: OkHttpClient,
        imdbId: String?,
        title: String?,
        year: Int?,
        isTv: Boolean
    ): String? {
        val queries = ArrayList<String>(3)
        if (!imdbId.isNullOrBlank()) queries.add(imdbId)
        if (!title.isNullOrBlank()) {
            val clean = title.replace(Regex("""\s*\((?:19|20)\d{2}\)\s*$"""), "").trim()
            if (year != null && year > 1900) queries.add("$clean $year")
            queries.add(clean)
        }
        val kindPath = if (isTv) "tv" else "movie"
        for (q in queries.distinct()) {
            val encoded = URLEncoder.encode(q, "UTF-8")
            val html = httpGetText(client, "https://subdl.com/search/$encoded") ?: continue
            val candidates = Regex("""href="(https://subdl\.com/subtitle/sd[^"'\s]+|/subtitle/sd[^"'\s]+)"""")
                .findAll(html)
                .map { m ->
                    val u = m.groupValues[1]
                    if (u.startsWith("http")) u else "https://subdl.com$u"
                }
                .distinct()
                .toList()
            if (candidates.isEmpty()) continue
            return candidates.firstOrNull { isTv && it.contains("/tv/") }
                ?: candidates.firstOrNull { !isTv && !it.contains("/tv/") }
                ?: candidates.firstOrNull { it.contains("/$kindPath/") }
                ?: candidates.first()
        }
        return null
    }

    private fun scrapeSubDLLangLinks(client: OkHttpClient, pageUrl: String, episode: Int?): List<String> {
        val html = httpGetText(client, pageUrl) ?: return emptyList()
        val matches = Regex("""href="(https://dl\.subdl\.com/subtitle/[^"'\s]+)"""")
            .findAll(html).toList()
        val scored = ArrayList<Pair<Int, String>>(matches.size)
        val epTag = episode?.let { "e" + it.toString().padStart(2, '0') }
        for (m in matches) {
            val dl = m.groupValues[1]
            val ctx = html.substring((m.range.first - 500).coerceAtLeast(0), m.range.first).lowercase()
            var score = 10
            if (epTag != null && (ctx.contains(epTag) || ctx.contains("complete"))) score += 50
            if (ctx.contains("hearing impaired") || ctx.contains("sdh")) score -= 5
            scored.add(score to dl)
        }
        return scored.sortedByDescending { it.first }.map { it.second }
    }
}

class NontonGoProvider : MainAPI() {
    override var mainUrl = "https://www.nontongo.win"
    override var name = "NontonGo"
    override val hasMainPage = true
    override var lang = "en"
    override val hasDownloadSupport = true
    override val supportedTypes = setOf(TvType.Movie, TvType.TvSeries)

    private val userAgent =
        "Mozilla/5.0 (Linux; Android 13; Pixel 7 Pro) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/126.0.0.0 Mobile Safari/537.36"

    private val mapper = jacksonObjectMapper()

    // TMDB Hosts chống DNS ::1
    private val tmdbBase = "https://api.tmdb.org/3"
    private val tmdbApiKey = NBG_TMDB_API_KEY

    private data class CachedMeta(val imdbId: String, val title: String, val year: Int?)
    private val metaCache = ConcurrentHashMap<Int, CachedMeta>()

    private val subHttpClient: OkHttpClient by lazy {
        app.baseClient.newBuilder()
            .connectTimeout(8, TimeUnit.SECONDS)
            .readTimeout(12, TimeUnit.SECONDS)
            .callTimeout(15, TimeUnit.SECONDS)
            .followRedirects(true)
            .build()
    }

    data class EpisodeData(
        @JsonProperty("imdbId") val imdbId: String,
        @JsonProperty("tmdbId") val tmdbId: Int? = null,
        @JsonProperty("type") val type: String, // "movie" hoặc "tv"
        @JsonProperty("season") val season: Int? = null,
        @JsonProperty("episode") val episode: Int? = null,
        @JsonProperty("title") val title: String? = null,
        @JsonProperty("showTitle") val showTitle: String? = null,
        @JsonProperty("year") val year: Int? = null
    )

    // ==========================================
    // KHỐI BẮT LINK NontonGo API v5 (HLS Sanitizer Proxy fix 2000/2001 + Lọc clip ngắn <60s)
    // ==========================================
    private data class SniffedStream(
        val url: String,
        val referer: String,
        val origin: String,
        val userAgent: String = "",
        val cookie: String = "",
        val linkType: ExtractorLinkType? = null,
        val label: String = ""
    )

    private data class HlsProxyEntry(
        val url: String,
        val headers: Map<String, String>
    )

    /**
     * Proxy nội bộ 127.0.0.1 chỉ lọc playlist M3U8 (segment MPEG-TS vẫn tải trực tiếp từ CDN):
     * - Gỡ #EXT-X-I-FRAME-STREAM-INF (tránh lỗi 2001)
     * - Gỡ #EXT-X-MAP khi trỏ nhầm vào segment MPEG-TS (0x47 / trùng segment đầu) và hạ VERSION:6 -> 3 (tránh lỗi 2000)
     */
    private inner class NontonGoHlsProxy {
        @Volatile
        private var port: Int = 0
        private val lock = Any()
        private val entries = object : LinkedHashMap<String, HlsProxyEntry>(32, 0.75f, true) {
            override fun removeEldestEntry(eldest: MutableMap.MutableEntry<String, HlsProxyEntry>?): Boolean =
                size > 40
        }
        private val idByUrl = HashMap<String, String>()
        private val httpClient: OkHttpClient by lazy {
            subHttpClient.newBuilder()
                .connectTimeout(6, java.util.concurrent.TimeUnit.SECONDS)
                .readTimeout(10, java.util.concurrent.TimeUnit.SECONDS)
                .followRedirects(true)
                .build()
        }

        private fun ensureStarted(): Int {
            if (port > 0) return port
            synchronized(lock) {
                if (port > 0) return port
                val ss = java.net.ServerSocket(0, 16, java.net.InetAddress.getByName("127.0.0.1"))
                port = ss.localPort
                val t = Thread {
                    while (!ss.isClosed) {
                        try {
                            val s = ss.accept()
                            Thread { handleClient(s) }.apply { isDaemon = true; start() }
                        } catch (_: Exception) {
                        }
                    }
                }
                t.isDaemon = true
                t.name = "NontonGoHlsProxy"
                t.start()
                return port
            }
        }

        fun wrapUrl(url: String, headers: Map<String, String>): String {
            return try {
                val p = ensureStarted()
                val key = "$url|${headers["Referer"].orEmpty()}"
                val id = synchronized(entries) {
                    idByUrl[key] ?: java.util.UUID.randomUUID().toString().replace("-", "").take(16).also {
                        idByUrl[key] = it
                        entries[it] = HlsProxyEntry(url, headers)
                    }
                }
                "http://127.0.0.1:$p/hls?id=$id"
            } catch (_: Exception) {
                url
            }
        }

        private fun handleClient(sock: java.net.Socket) {
            sock.use {
                try {
                    it.soTimeout = 12_000
                    val reader = it.getInputStream().bufferedReader(Charsets.ISO_8859_1)
                    val reqLine = reader.readLine() ?: return
                    while (true) {
                        val h = reader.readLine() ?: break
                        if (h.isEmpty()) break
                    }
                    val path = reqLine.split(" ").getOrNull(1).orEmpty()
                    val id = path.substringAfter("id=", "").substringBefore("&").trim()
                    val entry = synchronized(entries) { entries[id] }
                    val out = it.getOutputStream()
                    if (entry == null) {
                        out.write("HTTP/1.1 404 Not Found\r\nContent-Length: 0\r\nConnection: close\r\n\r\n".toByteArray())
                        out.flush()
                        return
                    }

                    val rb = Request.Builder().url(entry.url).get()
                    entry.headers.forEach { (k, v) -> if (v.isNotBlank()) rb.header(k, v) }
                    val bodyBytes = httpClient.newCall(rb.build()).execute().use { resp ->
                        if (resp.code !in 200..206) {
                            out.write("HTTP/1.1 502 Bad Gateway\r\nContent-Length: 0\r\nConnection: close\r\n\r\n".toByteArray())
                            out.flush()
                            return
                        }
                        val rawText = resp.body?.string().orEmpty()
                        sanitizePlaylist(entry.url, rawText, entry.headers).toByteArray(Charsets.UTF_8)
                    }

                    val hdr = "HTTP/1.1 200 OK\r\n" +
                        "Content-Type: application/vnd.apple.mpegurl; charset=utf-8\r\n" +
                        "Content-Length: ${bodyBytes.size}\r\n" +
                        "Cache-Control: no-store\r\n" +
                        "Connection: close\r\n\r\n"
                    out.write(hdr.toByteArray(Charsets.ISO_8859_1))
                    out.write(bodyBytes)
                    out.flush()
                } catch (_: Exception) {
                }
            }
        }

        private fun isMpegTsMap(mapUrl: String, headers: Map<String, String>): Boolean {
            return try {
                val rb = Request.Builder().url(mapUrl).get().header("Range", "bytes=0-3")
                headers.forEach { (k, v) -> if (v.isNotBlank() && !k.equals("Range", true)) rb.header(k, v) }
                httpClient.newCall(rb.build()).execute().use { r ->
                    val b = ByteArray(4)
                    val n = r.body?.byteStream()?.read(b) ?: 0
                    n > 0 && b[0] == 0x47.toByte()
                }
            } catch (_: Exception) {
                false
            }
        }

        private fun sanitizePlaylist(baseUrl: String, raw: String, headers: Map<String, String>): String {
            val lines = raw.lineSequence().toList()
            val mapRegex = Regex("""URI="([^"]+)"""")
            var mapUri: String? = null
            var firstSegUri: String? = null
            var expectSeg = false
            for (l in lines) {
                val t = l.trim()
                if (t.startsWith("#EXT-X-MAP:", true)) {
                    mapUri = mapRegex.find(t)?.groupValues?.get(1)?.let { resolveRelativeUrl(baseUrl, it) }
                } else if (t.startsWith("#EXTINF:", true)) {
                    expectSeg = true
                } else if (expectSeg && t.isNotEmpty() && !t.startsWith("#")) {
                    firstSegUri = resolveRelativeUrl(baseUrl, t)
                    break
                }
            }

            val stripMap = mapUri != null && (
                mapUri == firstSegUri ||
                    mapUri.lowercase().contains(".ts") ||
                    isMpegTsMap(mapUri, headers)
                )

            val sb = StringBuilder(raw.length + 128)
            var nextIsChildPlaylist = false
            for (l in lines) {
                val t = l.trim()
                if (t.startsWith("#EXT-X-I-FRAME-STREAM-INF:", true)) continue
                if (stripMap && t.startsWith("#EXT-X-MAP:", true)) continue
                if (stripMap && t.startsWith("#EXT-X-VERSION:", true)) {
                    sb.append("#EXT-X-VERSION:3\n")
                    continue
                }
                if (t.startsWith("#EXT-X-STREAM-INF:", true)) {
                    nextIsChildPlaylist = true
                    sb.append(t).append('\n')
                    continue
                }
                if (t.startsWith("#EXT-X-MEDIA:", true) && t.contains("URI=\"")) {
                    val rewritten = mapRegex.replace(t) { m ->
                        val resolved = resolveRelativeUrl(baseUrl, m.groupValues[1])
                        "URI=\"${wrapUrl(resolved, headers)}\""
                    }
                    sb.append(rewritten).append('\n')
                    continue
                }
                if (t.isNotEmpty() && !t.startsWith("#")) {
                    val resolved = resolveRelativeUrl(baseUrl, t)
                    if (nextIsChildPlaylist) {
                        sb.append(wrapUrl(resolved, headers)).append('\n')
                        nextIsChildPlaylist = false
                    } else {
                        // Giữ nguyên URL segment để ExoPlayer tải trực tiếp từ CDN ở tốc độ tối đa
                        sb.append(resolved).append('\n')
                    }
                    continue
                }
                sb.append(l).append('\n')
            }
            return sb.toString()
        }
    }

    private val hlsProxy by lazy { NontonGoHlsProxy() }

    private fun extractOrigin(url: String): String {
        return try {
            val u = java.net.URI(url)
            if (u.scheme != null && u.host != null) "${u.scheme}://${u.host}" else ""
        } catch (_: Exception) {
            ""
        }
    }

    private fun resolveRelativeUrl(baseUrl: String, target: String): String {
        val t = target.trim()
        if (t.startsWith("http://", true) || t.startsWith("https://", true)) return t
        return try {
            java.net.URI(baseUrl).resolve(t).toString()
        } catch (_: Exception) {
            t
        }
    }

    private fun unescapeHtmlUrl(raw: String): String =
        raw.replace("&amp;", "&").replace("&#038;", "&").replace("\\/", "/").trim()

    private fun readBounded(stream: InputStream, maxBytes: Int): ByteArray {
        val out = ByteArrayOutputStream()
        val buf = ByteArray(4096)
        var total = 0
        while (total < maxBytes) {
            val n = stream.read(buf, 0, minOf(buf.size, maxBytes - total))
            if (n <= 0) break
            out.write(buf, 0, n)
            total += n
        }
        return out.toByteArray()
    }

    private fun probeStreamType(
        client: OkHttpClient,
        streamUrl: String,
        fragmentHint: String,
        referer: String,
        origin: String,
        ua: String
    ): ExtractorLinkType? {
        return try {
            val isLikelyPlaylist = fragmentHint.contains("m3u8", true) ||
                streamUrl.contains(".m3u8", true) ||
                streamUrl.contains("master.txt", true) ||
                streamUrl.contains("/cdn/", true)
            val rb = Request.Builder()
                .url(streamUrl)
                .get()
                .header("User-Agent", ua)
                .header("Referer", referer)
            if (!isLikelyPlaylist) rb.header("Range", "bytes=0-127")
            if (origin.isNotBlank()) rb.header("Origin", origin)

            client.newCall(rb.build()).execute().use { resp ->
                if (resp.code !in 200..206) {
                    ClipboardLogger.log("NontonGo Probe", "Bỏ qua HTTP ${resp.code}: ${streamUrl.take(80)}")
                    return@use null
                }
                val ctype = resp.header("Content-Type").orEmpty().lowercase()
                if (ctype.contains("text/html") || ctype.contains("application/json")) {
                    ClipboardLogger.log("NontonGo Probe", "Bỏ qua $ctype: ${streamUrl.take(80)}")
                    return@use null
                }
                val bodyStream = resp.body?.byteStream() ?: return@use null
                val bytes = readBounded(bodyStream, if (isLikelyPlaylist || ctype.contains("mpegurl")) 32_768 else 128)
                if (bytes.isEmpty()) return@use null

                val head = String(bytes, 0, minOf(bytes.size, 256), Charsets.ISO_8859_1).trimStart()
                if (head.startsWith("<!doctype", true) || head.startsWith("<html", true) || head.startsWith("{")) {
                    return@use null
                }

                // Kiểm tra clip giả/quá ngắn trên HLS VOD (ví dụ gorkypark 15.021s)
                if (head.startsWith("#EXTM3U")) {
                    val fullText = String(bytes, Charsets.UTF_8)
                    val isMaster = fullText.contains("#EXT-X-STREAM-INF:", true)
                    if (!isMaster && fullText.contains("#EXTINF:", true) && fullText.contains("#EXT-X-ENDLIST", true)) {
                        val totalSec = Regex("""#EXTINF:([\d.]+)""").findAll(fullText)
                            .sumOf { it.groupValues[1].toDoubleOrNull() ?: 0.0 }
                        if (totalSec < 60.0) {
                            ClipboardLogger.log("NontonGo Probe", "Bỏ qua clip ngắn ${totalSec.toInt()}s: ${streamUrl.take(80)}")
                            return@use null
                        }
                    }
                    return@use ExtractorLinkType.M3U8
                }

                if (head.contains("<MPD", true) || ctype.contains("dash") || streamUrl.lowercase().contains(".mpd")) {
                    return@use ExtractorLinkType.DASH
                }

                if (ctype.contains("video/") || head.contains("ftyp")) {
                    val totalSize = resp.header("Content-Range")?.substringAfter("/")?.toLongOrNull()
                        ?: resp.header("Content-Length")?.toLongOrNull()
                        ?: -1L
                    if (totalSize in 1L..5_000_000L) {
                        ClipboardLogger.log("NontonGo Probe", "Bỏ qua MP4 nhỏ (${totalSize / 1024}KB): ${streamUrl.take(80)}")
                        return@use null
                    }
                    return@use ExtractorLinkType.VIDEO
                }

                val fragLower = fragmentHint.lowercase()
                val urlLower = streamUrl.lowercase()
                when {
                    fragLower.endsWith(".mp4") || urlLower.contains(".mp4") -> ExtractorLinkType.VIDEO
                    fragLower.endsWith(".m3u8") || urlLower.contains(".m3u8") || urlLower.contains("master.txt") -> ExtractorLinkType.M3U8
                    else -> null
                }
            }
        } catch (e: Exception) {
            ClipboardLogger.log("NontonGo Probe", "Lỗi probe: ${e.message}")
            null
        }
    }

    private fun isNestedPlayerUrl(url: String): Boolean {
        val l = url.lowercase()
        return l.contains("player-backup.php") ||
            l.contains("player.php") ||
            l.contains("load.php") ||
            l.contains("view1.php") ||
            l.contains("viewtv.php") ||
            (l.contains("nontongo.win") && l.contains("/embed/"))
    }

    private fun discoverWatchTargets(
        embedUrls: List<String>,
        client: OkHttpClient,
        ua: String
    ): Pair<List<String>, List<String>> {
        val directPages = LinkedHashSet<String>()
        val webViewTargets = LinkedHashSet<String>()
        val serverRegex = Regex(""""name"\s*:\s*"([^"]+)"\s*,\s*"url"\s*:\s*"(https?://[^"]+/watch/[^"]+)"""")
        val iframeRegex = Regex("""<iframe[^>]+src=["']([^"']+)["']""", RegexOption.IGNORE_CASE)

        for (embedUrl in embedUrls.distinct()) {
            try {
                val html = client.newCall(
                    Request.Builder().url(embedUrl)
                        .header("User-Agent", ua)
                        .header("Referer", "https://nontongo.win/")
                        .build()
                ).execute().use { if (it.isSuccessful) it.body?.string().orEmpty() else "" }
                if (html.isBlank()) continue

                val watchPairs = serverRegex.findAll(html).map {
                    it.groupValues[1] to unescapeHtmlUrl(it.groupValues[2])
                }.toList()

                for ((srvName, watchUrl) in watchPairs) {
                    try {
                        val wHtml = client.newCall(
                            Request.Builder().url(watchUrl)
                                .header("User-Agent", ua)
                                .header("Referer", embedUrl)
                                .build()
                        ).execute().use { if (it.isSuccessful) it.body?.string().orEmpty() else "" }

                        val iframes = iframeRegex.findAll(wHtml)
                            .map { unescapeHtmlUrl(it.groupValues[1]) }
                            .filter { it.startsWith("http") && !it.contains("youtube", true) && !it.contains("youtu.be", true) }
                            .toList()

                        for (ifr in iframes) {
                            ClipboardLogger.log("NontonGo Server", "$srvName -> ${ifr.take(120)}")
                            if (ifr.contains("01aus/load.php") || ifr.contains("01aus/player.php") || ifr.contains("player-backup.php")) {
                                directPages.add(ifr)
                            }
                            if (ifr.contains("usa.nontongo.win/embed/") || ifr.contains("viewtv.php") || ifr.contains("view1.php")) {
                                webViewTargets.add(ifr)
                            }
                        }
                    } catch (_: Exception) {
                    }
                }
            } catch (_: Exception) {
            }
        }
        return directPages.toList() to webViewTargets.toList()
    }

    @SuppressLint("SetJavaScriptEnabled")
    private suspend fun sniffStream(
        pageUrl: String,
        referer: String,
        ua: String,
        probeClient: OkHttpClient,
        seen: MutableList<String>,
        timeoutMs: Long = 28_000L
    ): SniffedStream? {
        val handler = android.os.Handler(android.os.Looper.getMainLooper())
        return kotlinx.coroutines.suspendCancellableCoroutine { cont ->
            val act = ClipboardLogger.currentActivity()
            val appCtx = ClipboardLogger.appContext()
            handler.post {
                val ctx = act ?: appCtx
                if (ctx == null) {
                    ClipboardLogger.logAndCopy("Sniff", "Không có Context để tạo WebView")
                    if (cont.isActive) cont.resumeWith(Result.success(null))
                    return@post
                }
                val probePool = Executors.newFixedThreadPool(2)
                val checkingUrls = java.util.Collections.synchronizedSet(HashSet<String>())
                val rejectedUrls = java.util.Collections.synchronizedSet(HashSet<String>())
                try {
                    val w = 1080
                    val h = 1920
                    val wv = WebView(ctx)
                    var finished = false
                    fun finish(res: SniffedStream?) {
                        if (finished) return
                        finished = true
                        handler.removeCallbacksAndMessages(null)
                        try { probePool.shutdownNow() } catch (_: Exception) {}
                        try {
                            wv.stopLoading()
                            (wv.parent as? ViewGroup)?.removeView(wv)
                            wv.destroy()
                        } catch (_: Exception) {
                        }
                        if (cont.isActive) cont.resumeWith(Result.success(res))
                    }

                    val streamRegex = Regex(
                        """\.m3u8|\.mpd|master\.txt|index[^/]*\.txt|/hls\d*/|/bl/|/cdn/|/manifest|/playlist|svsoapp\.nontongo\.win|southlong\.nontongo\.win|\.mp4(\?|$)""",
                        RegexOption.IGNORE_CASE
                    )
                    val adDomainsRegex = Regex(
                        """ay267\.com|pyppo\.com|dtscout\.com|llvpn\.com|accountut\.com|histats\.com|whomeetstare\.com|popads\.net|acscdn\.com|disable-devtool""",
                        RegexOption.IGNORE_CASE
                    )
                    val ytNoiseRegex = Regex(
                        """youtube\.com|youtu\.be|youtube-nocookie\.com|googlevideo\.com|ytimg\.com""",
                        RegexOption.IGNORE_CASE
                    )
                    val logIgnoreRegex = Regex(
                        """api\.themoviedb\.org|sub\.vdrk\.site|sub\.wyzie\.io|cdn-cgi/rum""",
                        RegexOption.IGNORE_CASE
                    )
                    val junkRegex = Regex("""\.(css|png|jpe?g|gif|svg|ico|woff2?|ttf|vtt|srt)(\?|$)""", RegexOption.IGNORE_CASE)

                    wv.settings.apply {
                        javaScriptEnabled = true
                        domStorageEnabled = true
                        mediaPlaybackRequiresUserGesture = false
                        javaScriptCanOpenWindowsAutomatically = false
                        setSupportMultipleWindows(false)
                        userAgentString = ua
                        mixedContentMode = WebSettings.MIXED_CONTENT_ALWAYS_ALLOW
                    }
                    android.webkit.CookieManager.getInstance().setAcceptCookie(true)
                    android.webkit.CookieManager.getInstance().setAcceptThirdPartyCookies(wv, true)

                    wv.webChromeClient = object : WebChromeClient() {
                        override fun onCreateWindow(
                            view: WebView?, isDialog: Boolean, isUserGesture: Boolean, resultMsg: android.os.Message?
                        ): Boolean = false
                    }

                    val fakePopup = "try{window.open=function(){return {closed:false,focus:function(){},close:function(){},blur:function(){}}};}catch(e){}"
                    val playJs = "(function(){" +
                        "try{document.querySelectorAll('iframe[src*=\"youtube\"],div[style*=\"z-index: 999999\"],div[style*=\"z-index: 2147483647\"]').forEach(function(e){e.remove();});}catch(e){}" +
                        "function fire(el){if(!el)return;try{el.click();}catch(e){}}" +
                        "fire(document.getElementById('playBtn'));" +
                        "fire(document.querySelector('.play-btn,.video-play-button,#playBtn'));" +
                        "var v=document.querySelector('video');if(v){v.muted=true;var p=v.play();if(p&&p.catch)p.catch(function(){});}" +
                        "})();"

                    var taps = 0
                    var tapStarted = false
                    fun tap() {
                        if (finished) return
                        taps++
                        try {
                            wv.evaluateJavascript(fakePopup + playJs, null)
                            if (taps <= 3) {
                                val t = SystemClock.uptimeMillis()
                                val d = MotionEvent.obtain(t, t, MotionEvent.ACTION_DOWN, w / 2f, h / 2f, 0)
                                val u = MotionEvent.obtain(t, t + 60, MotionEvent.ACTION_UP, w / 2f, h / 2f, 0)
                                wv.dispatchTouchEvent(d)
                                wv.dispatchTouchEvent(u)
                                d.recycle(); u.recycle()
                            }
                        } catch (_: Exception) {
                        }
                        if (taps < 15) handler.postDelayed({ tap() }, 1800)
                    }

                    wv.webViewClient = object : WebViewClient() {
                        override fun shouldInterceptRequest(view: WebView?, request: WebResourceRequest?): WebResourceResponse? {
                            val u = request?.url?.toString() ?: return null
                            if (adDomainsRegex.containsMatchIn(u) || ytNoiseRegex.containsMatchIn(u)) {
                                return WebResourceResponse("text/plain", "UTF-8", ByteArrayInputStream(ByteArray(0)))
                            }
                            if (logIgnoreRegex.containsMatchIn(u)) return null
                            if (!junkRegex.containsMatchIn(u)) {
                                synchronized(seen) {
                                    if (seen.size < 80) seen.add(u.take(220))
                                }
                            }

                            val lower = u.lowercase()
                            val isRealStream = streamRegex.containsMatchIn(u) &&
                                !lower.contains("/embed/iframe_player/") &&
                                !lower.contains("view1.php") &&
                                !lower.contains("viewtv.php") &&
                                !lower.contains("iframes-") &&
                                !lower.contains("promox.vidnest.fun") &&
                                !lower.contains("cdn.jsdelivr.net") &&
                                !lower.contains("cdnjs.cloudflare.com") &&
                                !lower.contains("cdn.tailwindcss.com") &&
                                !lower.contains(".vtt") &&
                                !lower.contains(".srt") &&
                                !lower.contains("favicon") &&
                                !lower.contains("analytics")

                            if (isRealStream && !finished && u !in rejectedUrls && checkingUrls.add(u)) {
                                val reqHeaders = request.requestHeaders ?: emptyMap()
                                val realRef = reqHeaders.entries
                                    .firstOrNull { it.key.equals("Referer", ignoreCase = true) }
                                    ?.value?.takeIf { it.isNotBlank() }
                                    ?: referer
                                val realOrigin = reqHeaders.entries
                                    .firstOrNull { it.key.equals("Origin", ignoreCase = true) }
                                    ?.value?.takeIf { it.isNotBlank() }
                                    ?: extractOrigin(realRef)
                                val realUa = reqHeaders.entries
                                    .firstOrNull { it.key.equals("User-Agent", ignoreCase = true) }
                                    ?.value?.takeIf { it.isNotBlank() }
                                    ?: ua
                                val cookie = try {
                                    android.webkit.CookieManager.getInstance()?.getCookie(u).orEmpty()
                                } catch (_: Exception) {
                                    ""
                                }
                                // Kiểm tra độ dài/MIME ở luồng nền để loại bỏ clip giả 15s (như gorkypark)
                                try {
                                    probePool.execute {
                                        if (finished) return@execute
                                        val clean = u.substringBefore("#")
                                        val frag = if (u.contains("#")) u.substringAfter("#") else ""
                                        val probed = probeStreamType(probeClient, clean, frag, realRef, realOrigin, realUa)
                                        if (probed != null) {
                                            handler.post {
                                                finish(SniffedStream(clean, realRef, realOrigin, realUa, cookie, probed, "WebView"))
                                            }
                                        } else {
                                            rejectedUrls.add(u)
                                        }
                                    }
                                } catch (_: Exception) {
                                }
                            }
                            return null
                        }

                        override fun shouldOverrideUrlLoading(view: WebView?, request: WebResourceRequest?): Boolean {
                            val u = request?.url?.toString() ?: return false
                            if (adDomainsRegex.containsMatchIn(u) || ytNoiseRegex.containsMatchIn(u) || u.startsWith("intent://")) {
                                return true
                            }
                            if (!request.isForMainFrame) return false
                            return !(u.contains("nontongo.win") || u.contains("svsoapp") || u.contains("vidnest.fun"))
                        }

                        override fun onPageFinished(view: WebView?, url: String?) {
                            if (!tapStarted) {
                                tapStarted = true
                                handler.postDelayed({ tap() }, 1000)
                            }
                        }
                    }

                    wv.measure(
                        View.MeasureSpec.makeMeasureSpec(w, View.MeasureSpec.EXACTLY),
                        View.MeasureSpec.makeMeasureSpec(h, View.MeasureSpec.EXACTLY)
                    )
                    wv.layout(0, 0, w, h)
                    wv.translationX = -4000f
                    try {
                        act?.addContentView(wv, ViewGroup.LayoutParams(w, h))
                    } catch (_: Exception) {
                    }
                    handler.postDelayed({ finish(null) }, timeoutMs)
                    cont.invokeOnCancellation { handler.post { finish(null) } }
                    wv.loadUrl(pageUrl, mapOf("Referer" to referer))
                } catch (e: Exception) {
                    try { probePool.shutdownNow() } catch (_: Exception) {}
                    ClipboardLogger.logAndCopy("Sniff Exception", e.stackTraceToString().take(800))
                    if (cont.isActive) cont.resumeWith(Result.success(null))
                }
            }
        }
    }

    // ==========================================
    // TRÍCH XUẤT STREAM & PHỤ ĐỀ (loadLinks - Strictly NontonGo-only)
    // ==========================================
    override suspend fun loadLinks(
        data: String,
        isCasting: Boolean,
        subtitleCallback: (SubtitleFile) -> Unit,
        callback: (ExtractorLink) -> Unit
    ): Boolean {
        var imdbId = ""
        var tmdbId = 0
        var isTv = false
        var season = 1
        var episode = 1
        var showTitle: String? = null
        var year: Int? = null

        if (data.startsWith("http://") || data.startsWith("https://")) {
            if (data.contains("/tv/")) {
                isTv = true
                val parts = data.substringAfter("/tv/").split("/")
                imdbId = parts.getOrNull(0) ?: ""
                season = parts.getOrNull(1)?.toIntOrNull() ?: 1
                episode = parts.getOrNull(2)?.toIntOrNull() ?: 1
            } else {
                imdbId = data.substringAfter("/movie/").substringBefore("?").trim('/')
            }
        } else {
            try {
                val ep = mapper.readValue<EpisodeData>(data)
                imdbId = ep.imdbId
                tmdbId = ep.tmdbId ?: 0
                isTv = ep.type == "tv"
                season = ep.season ?: 1
                episode = ep.episode ?: 1
                showTitle = ep.showTitle?.takeIf { it.isNotBlank() }
                    ?: if (!isTv) ep.title?.takeIf { it.isNotBlank() } else null
                year = ep.year
            } catch (_: Exception) {
                imdbId = data.trim()
            }
        }

        if (tmdbId == 0 && imdbId.isNotEmpty() && imdbId.all { it.isDigit() }) {
            tmdbId = imdbId.toIntOrNull() ?: 0
        }

        val cachedMeta = if (tmdbId > 0) metaCache[tmdbId] else null
        if (cachedMeta != null) {
            if (imdbId.isBlank() && cachedMeta.imdbId.isNotBlank()) imdbId = cachedMeta.imdbId
            if (showTitle.isNullOrBlank()) showTitle = cachedMeta.title
            if (year == null) year = cachedMeta.year
        }

        val subImdbId = when {
            cachedMeta != null -> cachedMeta.imdbId.takeIf { it.startsWith("tt") }
            tmdbId > 0 && imdbId == "tt$tmdbId" -> null
            else -> imdbId.takeIf { it.startsWith("tt") }
        }

        ClipboardLogger.logAndCopy("NontonGo Load", "Bắt đầu lấy stream: ID=$imdbId, TMDB=$tmdbId, TV=$isTv (S$season E$episode)")

        val probeClient = subHttpClient.newBuilder()
            .connectTimeout(5, java.util.concurrent.TimeUnit.SECONDS)
            .readTimeout(8, java.util.concurrent.TimeUnit.SECONDS)
            .followRedirects(true)
            .build()

        val subPool = Executors.newFixedThreadPool(4)
        val nontonSubs = mutableListOf<Pair<String, String>>()
        val seenSubUrls = HashSet<String>()
        val seenStreamUrls = HashSet<String>()
        var streamCount = 0
        var subCount = 0

        try {
            // 1. Khởi chạy song song OpenSubtitles (2 VI + 1 EN) & SubDL (2 VI + 1 EN)
            val extSubFuture = NontonGoSubtitles.submitAll(
                pool = subPool,
                client = subHttpClient,
                imdbId = subImdbId,
                tmdbId = tmdbId.takeIf { it > 0 },
                title = showTitle,
                year = year,
                season = if (isTv) season else null,
                episode = if (isTv) episode else null,
                isTv = isTv
            )

            // 2. Tạo danh sách ID chuẩn theo tài liệu nontongo.win
            val ids = LinkedHashSet<String>()
            if (tmdbId > 0) ids.add(tmdbId.toString())
            if (imdbId.isNotBlank()) ids.add(imdbId)

            val embedUrls = ArrayList<String>()
            val playerQueue = ArrayDeque<Pair<String, Int>>()
            val visitedPages = HashSet<String>()

            for (id in ids) {
                if (isTv) {
                    embedUrls.add("https://nontongo.win/embed/tv/$id/$season/$episode")
                    embedUrls.add("https://nontongo.win/embed/tv/?id=$id&s=$season&e=$episode")
                    playerQueue.add("https://nontongo.win/01aus/player.php?id=$id&type=tv&season=$season&episode=$episode&autoplay=true" to 0)
                    playerQueue.add("https://usa.nontongo.win/01baltic/player-backup.php?id=$id&type=tv&season=$season&episode=$episode" to 0)
                } else {
                    embedUrls.add("https://nontongo.win/embed/movie/$id")
                    playerQueue.add("https://nontongo.win/01aus/player.php?id=$id&type=movie&autoplay=true" to 0)
                    playerQueue.add("https://usa.nontongo.win/01baltic/player-backup.php?id=$id&type=movie" to 0)
                }
            }

            // 3. Khám phá 3 server (/watch/ -> NontonGo MIX / HD / VIP)
            val (discoveredDirect, discoveredWebView) = discoverWatchTargets(embedUrls.take(2), probeClient, userAgent)
            for (d in discoveredDirect) {
                playerQueue.addFirst(d to 0)
            }

            // 4. BƯỚC 1: Gom tối đa 4 link sống từ 01aus/player.php và 01baltic/player-backup.php
            val dataUrlRegex = Regex("""data-url=["']([^"']+)["']""", RegexOption.IGNORE_CASE)
            while (playerQueue.isNotEmpty() && streamCount < 4) {
                val (pageUrl, depth) = playerQueue.removeFirst()
                if (!visitedPages.add(pageUrl)) continue
                try {
                    val pageRef = if (pageUrl.contains("usa.nontongo.win")) "https://usa.nontongo.win/" else "https://nontongo.win/"
                    val pageOrigin = extractOrigin(pageUrl).ifBlank { "https://nontongo.win" }
                    val playerHtml = app.get(
                        pageUrl,
                        referer = pageRef,
                        headers = mapOf("User-Agent" to userAgent)
                    ).text

                    extractSubtitlesFromHtml(playerHtml, nontonSubs)

                    val rawMatches = dataUrlRegex.findAll(playerHtml).map { unescapeHtmlUrl(it.groupValues[1]) }.toList()
                    var serverIdx = 0
                    for (raw in rawMatches) {
                        if (streamCount >= 4) break
                        if (!raw.startsWith("http")) continue
                        val cleanUrl = raw.substringBefore("#").trim()
                        val fragHint = if (raw.contains("#")) raw.substringAfter("#") else ""

                        if (isNestedPlayerUrl(cleanUrl)) {
                            if (depth < 2 && cleanUrl !in visitedPages) {
                                playerQueue.addLast(cleanUrl to (depth + 1))
                                ClipboardLogger.log("NontonGo Backup", "Mở tiếp: ${cleanUrl.take(100)}")
                            }
                            continue
                        }

                        if (!seenStreamUrls.add(cleanUrl)) continue
                        val detectedType = probeStreamType(probeClient, cleanUrl, fragHint, pageUrl, pageOrigin, userAgent)
                            ?: continue

                        serverIdx++
                        streamCount++
                        val tag = if (pageUrl.contains("player-backup")) "VIP" else "HD"
                        emitStream(
                            SniffedStream(
                                url = cleanUrl,
                                referer = pageRef,
                                origin = pageOrigin,
                                userAgent = userAgent,
                                linkType = detectedType,
                                label = "$tag #$serverIdx"
                            ),
                            callback
                        )
                    }
                } catch (e: Exception) {
                    if (e is java.util.concurrent.CancellationException) throw e
                    ClipboardLogger.log("NontonGo Direct Error", "${e.message}")
                }
            }
            if (streamCount > 0) {
                ClipboardLogger.logAndCopy("NontonGo Success", "Đã lấy $streamCount link hợp lệ (HLS đã qua proxy fix 2000/2001)")
            }

            // 5. BƯỚC 2: Fallback WebView qua VIP (usa.nontongo.win) -> MIX (viewtv/view1) -> embed gốc
            val seen = java.util.Collections.synchronizedList(mutableListOf<String>())
            if (streamCount == 0) {
                val targets = LinkedHashSet<String>()
                for (t in discoveredWebView) {
                    if (t.contains("usa.nontongo.win")) targets.add(t)
                }
                for (t in discoveredWebView) targets.add(t)
                embedUrls.firstOrNull()?.let { targets.add(it) }

                for (targetUrl in targets.take(3)) {
                    val targetRef = if (targetUrl.contains("usa.nontongo.win")) "https://usa.nontongo.win/" else "https://nontongo.win/"
                    val sniffed = sniffStream(targetUrl, targetRef, userAgent, probeClient, seen, timeoutMs = 28_000L)
                    if (sniffed != null) {
                        emitStream(sniffed, callback)
                        ClipboardLogger.logAndCopy(
                            "NontonGo Sniff Success",
                            "Target: $targetUrl\nStream: ${sniffed.url}\nType: ${sniffed.linkType ?: "auto"}\nReferer: ${sniffed.referer}\nOrigin: ${sniffed.origin}"
                        )
                        streamCount++
                        break
                    }
                }
            }

            // 6. Gom & trả phụ đề theo thứ tự ưu tiên: Tiếng Việt (OpenSubs/SubDL + NontonGo) -> English -> ngôn ngữ khác
            val extSubs = NontonGoSubtitles.awaitResults(extSubFuture)
            for (sub in extSubs.filter { it.langCode == "vi" }) {
                if (seenSubUrls.add(sub.url)) {
                    subtitleCallback.invoke(SubtitleFile(sub.label, sub.url))
                    subCount++
                }
            }
            for ((lbl, url) in nontonSubs.filter { NontonGoSubtitles.isVietnameseLabel(it.first) }) {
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
            for ((lbl, url) in nontonSubs.filter { NontonGoSubtitles.isEnglishLabel(it.first) }.take(2)) {
                if (seenSubUrls.add(url)) {
                    subtitleCallback.invoke(SubtitleFile(lbl, url))
                    subCount++
                }
            }
            val langCounts = HashMap<String, Int>()
            for ((lbl, url) in nontonSubs.filter { !NontonGoSubtitles.isVietnameseLabel(it.first) && !NontonGoSubtitles.isEnglishLabel(it.first) }) {
                if (!seenSubUrls.add(url)) continue
                val normLang = lbl.lowercase().replace(Regex("""[\d\s\-_().:]+"""), "").take(10)
                val cnt = langCounts[normLang] ?: 0
                if (cnt >= 5) continue
                langCounts[normLang] = cnt + 1
                subtitleCallback.invoke(SubtitleFile(lbl, url))
                subCount++
            }
            if (subCount > 0) {
                ClipboardLogger.log("NontonGo Subs", "Đã nạp $subCount phụ đề (OpenSubs/SubDL + NontonGo)")
            }

            if (streamCount == 0) {
                val snap = synchronized(seen) {
                    "Seen URLs (${seen.size}):\n" + seen.takeLast(12).joinToString("\n")
                }
                ClipboardLogger.logAndCopy("NontonGo Failed", "Không lấy được stream hợp lệ.\n$snap")
            }
        } finally {
            subPool.shutdownNow()
        }

        return streamCount > 0
    }

    private suspend fun emitStream(streamUrl: String, referer: String, callback: (ExtractorLink) -> Unit) {
        val ref = referer.ifBlank { "https://nontongo.win/" }
        emitStream(
            SniffedStream(url = streamUrl, referer = ref, origin = extractOrigin(ref), userAgent = userAgent),
            callback
        )
    }

    private suspend fun emitStream(stream: SniffedStream, callback: (ExtractorLink) -> Unit) {
        val ref = stream.referer.ifBlank { "https://nontongo.win/" }
        val origin = stream.origin.ifBlank { extractOrigin(ref) }
        val ua = stream.userAgent.ifBlank { userAgent }
        val headers = LinkedHashMap<String, String>()
        headers["Referer"] = ref
        headers["User-Agent"] = ua
        if (origin.isNotBlank()) headers["Origin"] = origin
        if (stream.cookie.isNotBlank()) headers["Cookie"] = stream.cookie

        val lower = stream.url.lowercase()
        val linkType = stream.linkType ?: when {
            lower.contains(".mpd") -> ExtractorLinkType.DASH
            lower.contains(".m3u8") || lower.contains("master.txt") || lower.contains("/bl/") || lower.contains("svsoapp") ->
                ExtractorLinkType.M3U8
            else -> ExtractorLinkType.VIDEO
        }

        // Bọc HLS qua proxy nội bộ 127.0.0.1 để gỡ #EXT-X-MAP lỗi (fix 2000) & #EXT-X-I-FRAME-STREAM-INF (fix 2001)
        val finalUrl = if (linkType == ExtractorLinkType.M3U8) {
            hlsProxy.wrapUrl(stream.url, headers)
        } else {
            stream.url
        }

        val tag = if (stream.label.isNotBlank()) " [${stream.label}]" else ""
        val displayName = when (linkType) {
            ExtractorLinkType.M3U8 -> "$name$tag HLS"
            ExtractorLinkType.DASH -> "$name$tag DASH"
            else -> "$name$tag MP4"
        }

        callback.invoke(
            newExtractorLink(
                source = name,
                name = displayName,
                url = finalUrl,
                type = linkType
            ) {
                this.referer = ref
                this.headers = headers
                this.quality = Qualities.P1080.value
            }
        )
    }

    private fun extractSubtitlesFromHtml(html: String, collected: MutableList<Pair<String, String>>) {
        val found = mutableSetOf<String>()

        // Bắt data-src="..." label="..."
        val subRegex = Regex("""data-src=["']([^"']+\.(?:vtt|srt)[^"']*)["']\s+label=["']([^"']+)["']""", RegexOption.IGNORE_CASE)
        subRegex.findAll(html).forEach { match ->
            val url = match.groupValues[1]
            val label = match.groupValues[2]
            if (found.add(url)) {
                collected.add(label to url)
                ClipboardLogger.log("NontonGo Sub", "$label -> $url")
            }
        }

        // Bắt { "file": "...", "label": "..." }
        val jsonSubRegex = Regex("""\{[^{}]*?"file"\s*:\s*"([^"]+\.(?:vtt|srt)[^"]*)"[^{}]*?"label"\s*:\s*"([^"]+)"[^{}]*?\}""", RegexOption.IGNORE_CASE)
        jsonSubRegex.findAll(html).forEach { match ->
            val url = match.groupValues[1]
            val label = match.groupValues[2]
            if (found.add(url)) {
                collected.add(label to url)
                ClipboardLogger.log("NontonGo Sub", "$label -> $url")
            }
        }
    }

    // ==========================================
    // TRANG CHỦ & TÌM KIẾM TMDB
    // ==========================================
    override suspend fun getMainPage(page: Int, request: MainPageRequest): HomePageResponse {
        val url = "$tmdbBase/trending/all/day?api_key=$tmdbApiKey&page=$page"
        val response = app.get(url).text
        val results = mapper.readTree(response).get("results")

        val list = mutableListOf<SearchResponse>()
        results?.forEach { item ->
            val mediaType = item.get("media_type")?.asText() ?: "movie"
            val title = item.get("title")?.asText() ?: item.get("name")?.asText() ?: return@forEach
            val id = item.get("id")?.asInt() ?: return@forEach
            val poster = item.get("poster_path")?.asText()?.let { "https://image.tmdb.org/t/p/w500$it" }

            if (mediaType == "tv") {
                list.add(newTvSeriesSearchResponse(title, "$tmdbBase/tv/$id?api_key=$tmdbApiKey", TvType.TvSeries) {
                    this.posterUrl = poster
                })
            } else {
                list.add(newMovieSearchResponse(title, "$tmdbBase/movie/$id?api_key=$tmdbApiKey", TvType.Movie) {
                    this.posterUrl = poster
                })
            }
        }

        return newHomePageResponse(
            list = HomePageList(name = "NontonGo Trending", list = list),
            hasNext = list.isNotEmpty()
        )
    }

    override suspend fun search(query: String): List<SearchResponse> {
        if (query.startsWith("tt")) {
            return listOf(
                newMovieSearchResponse("IMDb $query", "https://www.nontongo.win/embed/movie/$query", TvType.Movie)
            )
        }

        val encoded = URLEncoder.encode(query, "UTF-8")
        val url = "$tmdbBase/search/multi?api_key=$tmdbApiKey&query=$encoded"
        val response = app.get(url).text
        val results = mapper.readTree(response).get("results")
        val list = mutableListOf<SearchResponse>()

        results?.forEach { item ->
            val mediaType = item.get("media_type")?.asText() ?: return@forEach
            val title = item.get("title")?.asText() ?: item.get("name")?.asText() ?: return@forEach
            val id = item.get("id")?.asInt() ?: return@forEach
            val poster = item.get("poster_path")?.asText()?.let { "https://image.tmdb.org/t/p/w500$it" }

            if (mediaType == "tv") {
                list.add(newTvSeriesSearchResponse(title, "$tmdbBase/tv/$id?api_key=$tmdbApiKey", TvType.TvSeries) {
                    this.posterUrl = poster
                })
            } else if (mediaType == "movie") {
                list.add(newMovieSearchResponse(title, "$tmdbBase/movie/$id?api_key=$tmdbApiKey", TvType.Movie) {
                    this.posterUrl = poster
                })
            }
        }
        return list
    }

    override suspend fun load(url: String): LoadResponse {
        if (url.contains("nontongo.win/embed/movie/")) {
            val imdbId = url.substringAfter("nontongo.win/embed/movie/").substringBefore("?").trim('/')
            return newMovieLoadResponse(imdbId, url, TvType.Movie, url)
        }

        val isTv = url.contains("/tv/")
        val json = app.get(url).text
        val tree = mapper.readTree(json)
        val tmdbId = tree.get("id")?.asInt() ?: 0
        val title = tree.get("title")?.asText() ?: tree.get("name")?.asText() ?: "Unknown"
        val poster = tree.get("poster_path")?.asText()?.let { "https://image.tmdb.org/t/p/w500$it" }
        val plot = tree.get("overview")?.asText()
        val dateStr = (tree.get("release_date")?.asText() ?: tree.get("first_air_date")?.asText()).orEmpty()
        val year = dateStr.take(4).toIntOrNull()

        // Lấy IMDB ID thông qua external_ids
        val extUrl = "$tmdbBase/${if (isTv) "tv" else "movie"}/$tmdbId/external_ids?api_key=$tmdbApiKey"
        val realImdb = runCatching {
            val extJson = app.get(extUrl).text
            mapper.readTree(extJson).get("imdb_id")?.asText()?.takeIf { it.startsWith("tt") }.orEmpty()
        }.getOrDefault("")
        val imdbId = realImdb.ifBlank { "tt$tmdbId" }

        if (tmdbId > 0) {
            metaCache[tmdbId] = CachedMeta(imdbId = realImdb, title = title, year = year)
        }

        if (isTv) {
            val seasonsCount = tree.get("number_of_seasons")?.asInt() ?: 1
            val episodes = mutableListOf<Episode>()

            for (s in 1..seasonsCount) {
                val sUrl = "$tmdbBase/tv/$tmdbId/season/$s?api_key=$tmdbApiKey"
                try {
                    val sJson = app.get(sUrl).text
                    val epList = mapper.readTree(sJson).get("episodes")
                    epList?.forEach { epNode ->
                        val epNum = epNode.get("episode_number")?.asInt() ?: 1
                        val epName = epNode.get("name")?.asText() ?: "Tập $epNum"
                        val dataObj = EpisodeData(
                            imdbId = realImdb.ifBlank { imdbId },
                            tmdbId = tmdbId,
                            type = "tv",
                            season = s,
                            episode = epNum,
                            title = epName,
                            showTitle = title,
                            year = year
                        )
                        episodes.add(
                            newEpisode(mapper.writeValueAsString(dataObj)) {
                                this.name = epName
                                this.season = s
                                this.episode = epNum
                            }
                        )
                    }
                } catch (_: Exception) {
                }
            }

            return newTvSeriesLoadResponse(title, url, TvType.TvSeries, episodes) {
                this.posterUrl = poster
                this.plot = plot
                this.year = year
            }
        } else {
            val dataObj = EpisodeData(
                imdbId = realImdb.ifBlank { imdbId },
                tmdbId = tmdbId,
                type = "movie",
                title = title,
                showTitle = title,
                year = year
            )
            return newMovieLoadResponse(title, url, TvType.Movie, mapper.writeValueAsString(dataObj)) {
                this.posterUrl = poster
                this.plot = plot
                this.year = year
            }
        }
    }
}

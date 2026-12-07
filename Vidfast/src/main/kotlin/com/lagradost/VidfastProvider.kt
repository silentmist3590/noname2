package com.lagradost

import android.annotation.SuppressLint
import android.os.Handler
import android.os.Looper
import android.view.View
import android.view.ViewGroup
import android.webkit.JsPromptResult
import android.webkit.JsResult
import android.webkit.WebChromeClient
import android.webkit.WebResourceError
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
import okhttp3.Dns
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Request
import org.json.JSONArray
import org.json.JSONObject
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.InputStream
import java.net.Inet4Address
import java.net.InetAddress
import java.net.ServerSocket
import java.net.Socket
import java.net.URLDecoder
import java.net.URLEncoder
import java.net.UnknownHostException
import java.nio.ByteBuffer
import java.nio.charset.Charset
import java.nio.charset.CodingErrorAction
import java.security.SecureRandom
import java.security.cert.X509Certificate
import java.util.Collections
import java.util.concurrent.Callable
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors
import java.util.concurrent.Future
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.zip.GZIPInputStream
import java.util.zip.ZipInputStream
import javax.net.ssl.HostnameVerifier
import javax.net.ssl.SSLContext
import javax.net.ssl.TrustManager
import javax.net.ssl.X509TrustManager
import kotlin.coroutines.resume
import kotlin.coroutines.suspendCoroutine

// =====================================================================================
// 1. CẤU HÌNH API KEY VÀ PROXY
// =====================================================================================
private const val TMDB_BASE_URL = "https://tmdb-proxy.silentmist3590.workers.dev/3"
private const val TMDB_API_KEY = "c3d997893bf55c01f39f821b53781547"
private const val OMDB_API_KEY = "a116862a"
private const val IMG_PROXY = "https://wsrv.nl/?url="
private const val TRAKT_CLIENT_ID = "gMysuKTAakLkXGoR9aMnwJLcffCwNWvKLM8MNNBs9m0"
private const val TRAKT_ACCESS_TOKEN = ""

// Định danh nội bộ: "vidfast:movie:<id>" / "vidfast:tv:<id>" / "vidfast:tv:<id>:<s>:<e>".
// CloudStream có thể tự thêm mainUrl vào trước chuỗi này (fixUrl) nên LUÔN phân tích bằng regex.
private val ID_REGEX = Regex("""(movie|tv):(\d+)(?::(\d+):(\d+))?""")

private class Ref(val type: String, val id: Int, val season: Int?, val episode: Int?)

private data class MediaMeta(
    val imdbId: String?,
    val title: String?,
    val year: Int?
)

private data class NativeSubTrack(
    val url: String,
    val label: String,
    val langCode: String
)

private fun parseRef(s: String): Ref? {
    val m = ID_REGEX.find(s) ?: return null
    val id = m.groupValues[2].toIntOrNull() ?: return null
    return Ref(m.groupValues[1], id, m.groupValues[3].toIntOrNull(), m.groupValues[4].toIntOrNull())
}

// =====================================================================================
// 2. DNS IPv4 + DoH (1.1.1.1 & 8.8.8.8) CHO ANDROID 7 / MẠNG VN
// =====================================================================================
private object VidfastDns {
    private val cache = ConcurrentHashMap<String, Pair<Long, List<InetAddress>>>()
    private const val TTL_MS = 300_000L

    private val dohClient: OkHttpClient by lazy {
        OkHttpClient.Builder()
            .connectTimeout(4, TimeUnit.SECONDS)
            .readTimeout(4, TimeUnit.SECONDS)
            .callTimeout(5, TimeUnit.SECONDS)
            .build()
    }

    val ipv4SystemFirst: Dns = Dns { hostname -> lookup(hostname, preferDohFirst = false) }
    val dohFirst: Dns = Dns { hostname -> lookup(hostname, preferDohFirst = true) }

    private fun isIpLiteral(host: String): Boolean =
        host.all { it.isDigit() || it == '.' } || host.contains(':')

    private fun isUsableIpv4(addr: InetAddress): Boolean =
        addr is Inet4Address && !addr.isLoopbackAddress && !addr.isAnyLocalAddress

    private fun lookup(hostname: String, preferDohFirst: Boolean): List<InetAddress> {
        if (isIpLiteral(hostname)) return Dns.SYSTEM.lookup(hostname)
        val now = System.currentTimeMillis()
        if (!preferDohFirst) {
            cache[hostname]?.let { (ts, list) ->
                if (now - ts < TTL_MS && list.isNotEmpty()) return list
            }
        }
        if (preferDohFirst) {
            val doh = queryDoh(hostname)
            if (doh.isNotEmpty()) {
                cache[hostname] = now to doh
                return doh
            }
        }
        val sysAll = runCatching { Dns.SYSTEM.lookup(hostname) }.getOrNull().orEmpty()
        val sysV4 = sysAll.filter { isUsableIpv4(it) }
        if (sysV4.isNotEmpty() && !preferDohFirst) {
            cache[hostname] = now to sysV4
            return sysV4
        }
        if (!preferDohFirst) {
            val doh = queryDoh(hostname)
            if (doh.isNotEmpty()) {
                cache[hostname] = now to doh
                return doh
            }
        }
        if (sysV4.isNotEmpty()) return sysV4
        if (sysAll.isNotEmpty()) return sysAll
        throw UnknownHostException("DNS failed: $hostname")
    }

    private fun queryDoh(hostname: String): List<InetAddress> {
        val encoded = URLEncoder.encode(hostname, "UTF-8")
        val endpoints = listOf(
            "https://1.1.1.1/dns-query?name=$encoded&type=A",
            "https://8.8.8.8/resolve?name=$encoded&type=A"
        )
        for (ep in endpoints) {
            val addrs = runCatching {
                val req = Request.Builder().url(ep).header("Accept", "application/dns-json").build()
                dohClient.newCall(req).execute().use { resp ->
                    if (!resp.isSuccessful) return@use emptyList<InetAddress>()
                    val json = JSONObject(resp.body?.string().orEmpty())
                    val ans = json.optJSONArray("Answer") ?: return@use emptyList<InetAddress>()
                    val out = ArrayList<InetAddress>(ans.length())
                    for (i in 0 until ans.length()) {
                        val item = ans.optJSONObject(i) ?: continue
                        if (item.optInt("type", 0) != 1) continue
                        val ip = item.optString("data").trim()
                        if (ip.isEmpty()) continue
                        val addr = InetAddress.getByName(ip)
                        if (isUsableIpv4(addr)) out.add(addr)
                    }
                    out
                }
            }.getOrNull().orEmpty()
            if (addrs.isNotEmpty()) return addrs
        }
        return emptyList()
    }
}

// =====================================================================================
// 3. SERVER HTTP NỘI BỘ 127.0.0.1 (LRU 16 MỤC ~2MB) PHỤC VỤ PHỤ ĐỀ UTF-8 CHO EXOPLAYER
// =====================================================================================
private object VidfastSubServer {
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
            worker.name = "Vidfast-SubServer"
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

// =====================================================================================
// 4. BỘ TÌM & GIẢI NÉN PHỤ ĐỀ SONG SONG (THUẦN OKHTTP + EXECUTORS, KHÔNG KOTLINX)
//    - 02 Tiếng Việt + 01 Tiếng Anh từ OpenSubtitles (rest + Stremio v3 fallback)
//    - 02 Tiếng Việt + 01 Tiếng Anh từ SubDL (API nếu có key + keyless subdl.com + ZIP)
//    - Dự phòng Wyzie Subs (sub.wyzie.ru - hỗ trợ trực tiếp TMDB/IMDb, keyless)
//    - Tự giải nén .zip / .gz, bỏ qua .rar / .7z, chuẩn hóa UTF-8 / Windows-1258
// =====================================================================================
private object VidfastSubtitles {
    private const val SUBDL_API_KEY = "xHeOWlCfS9o4EKmK7OwbeOBIhfbIHr2Y"
    private const val MAX_ARCHIVE_BYTES = 2_097_152
    private const val TARGET_OS_VI = 2
    private const val TARGET_OS_EN = 1
    private const val TARGET_SD_VI = 2
    private const val TARGET_SD_EN = 1
    private const val TARGET_WYZIE_VI = 2
    private const val TARGET_WYZIE_EN = 1
    private const val BROWSER_UA =
        "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/131.0.0.0 Safari/537.36"

    private val resolvedMetaCache = ConcurrentHashMap<String, MediaMeta>()
    private val metaLock = Any()

    data class SubCandidate(
        val langCode: String,
        val label: String,
        val url: String,
        val source: String,
        val score: Int
    )

    fun isVietnameseLabel(raw: String): Boolean {
        val s = raw.trim().lowercase()
        return s == "vi" || s == "vie" || s == "vn" ||
            s.contains("viet") || s.contains("tiếng việt") || s.contains("tieng viet")
    }

    fun isEnglishLabel(raw: String): Boolean {
        val s = raw.trim().lowercase()
        return s == "en" || s == "eng" || s.startsWith("english") || s == "en-us" || s == "en-gb"
    }

    fun normalizeLang(raw: String): String {
        val s = raw.trim().lowercase()
        return when {
            isVietnameseLabel(s) -> "vi"
            isEnglishLabel(s) -> "en"
            else -> s
        }
    }

    fun guessLangFromUrlOrLabel(url: String, label: String): Pair<String, String> {
        val cleanLabel = label.trim()
        if (cleanLabel.isNotEmpty()) {
            val norm = normalizeLang(cleanLabel)
            if (norm == "vi") return "vi" to "Tiếng Việt [VidFast]"
            if (norm == "en") return "en" to "English [VidFast]"
            return norm to "$cleanLabel [VidFast]"
        }
        val decoded = runCatching { URLDecoder.decode(url, "UTF-8") }.getOrDefault(url).lowercase()
        val filePart = decoded.substringBefore('?').substringAfterLast('/')
        return when {
            Regex("""(^|[._\-/])(vi|vie|viet|vietnamese)([._\-/]|$)""").containsMatchIn(filePart) ||
                decoded.contains("lang=vi") || decoded.contains("language=vi") || decoded.contains("vietnamese") ->
                "vi" to "Tiếng Việt [VidFast]"
            Regex("""(^|[._\-/])(en|eng|english)([._\-/]|$)""").containsMatchIn(filePart) ||
                decoded.contains("lang=en") || decoded.contains("language=en") || decoded.contains("english") ->
                "en" to "English [VidFast]"
            else -> {
                val base = filePart.substringBeforeLast('.').replace('_', ' ').replace('-', ' ').trim()
                val tag = if (base.length in 2..20) base.replaceFirstChar { it.uppercase() } else "Sub"
                "other" to "$tag [VidFast]"
            }
        }
    }

    fun resolveMetaFromTmdb(
        clients: List<OkHttpClient>,
        tmdbId: Int,
        cached: MediaMeta?,
        isTv: Boolean
    ): MediaMeta {
        if (cached != null && !cached.imdbId.isNullOrBlank() && !cached.title.isNullOrBlank()) {
            return cached
        }
        val kind = if (isTv) "tv" else "movie"
        val key = "$kind:$tmdbId"
        resolvedMetaCache[key]?.let { hit ->
            if (!hit.imdbId.isNullOrBlank() || !hit.title.isNullOrBlank()) {
                return MediaMeta(
                    imdbId = cached?.imdbId ?: hit.imdbId,
                    title = cached?.title ?: hit.title,
                    year = cached?.year ?: hit.year
                )
            }
        }
        synchronized(metaLock) {
            resolvedMetaCache[key]?.let { hit ->
                return MediaMeta(
                    imdbId = cached?.imdbId ?: hit.imdbId,
                    title = cached?.title ?: hit.title,
                    year = cached?.year ?: hit.year
                )
            }
            val hosts = listOf(TMDB_BASE_URL, "https://api.tmdb.org/3", "https://api.themoviedb.org/3")
            for (host in hosts) {
                val u = "$host/$kind/$tmdbId?api_key=$TMDB_API_KEY&append_to_response=external_ids"
                val txt = httpGetText(clients, u, mapOf("Accept" to "application/json")) ?: continue
                val obj = runCatching { JSONObject(txt) }.getOrNull() ?: continue
                val imdb = obj.optString("imdb_id")
                    .ifBlank { obj.optJSONObject("external_ids")?.optString("imdb_id").orEmpty() }
                    .takeIf { it.startsWith("tt") }
                val title = obj.optString("title").ifBlank { obj.optString("name") }.takeIf { it.isNotBlank() }
                val year = obj.optString("release_date").ifBlank { obj.optString("first_air_date") }.take(4).toIntOrNull()
                if (imdb != null || title != null) {
                    val merged = MediaMeta(
                        imdbId = cached?.imdbId ?: imdb,
                        title = cached?.title ?: title,
                        year = cached?.year ?: year
                    )
                    resolvedMetaCache[key] = merged
                    return merged
                }
            }
            return cached ?: MediaMeta(null, null, null)
        }
    }

    fun submitAll(
        pool: ExecutorService,
        clients: List<OkHttpClient>,
        tmdbId: Int,
        cachedMeta: MediaMeta?,
        season: Int?,
        episode: Int?,
        isTv: Boolean
    ): List<Future<List<SubCandidate>>> {
        ClipboardLogger.logAndCopy(
            "SUBS",
            "Tìm song song 2 VI + 1 EN (OpenSubs, SubDL & Wyzie) | tmdb=$tmdbId imdb=${cachedMeta?.imdbId ?: "-"} title=${cachedMeta?.title ?: "-"}"
        )
        return listOf(
            pool.submit(Callable<List<SubCandidate>> {
                val meta = resolveMetaFromTmdb(clients, tmdbId, cachedMeta, isTv)
                fromOpenSubtitlesQuota(clients, meta.imdbId, season, episode, "vie", TARGET_OS_VI)
            }),
            pool.submit(Callable<List<SubCandidate>> {
                val meta = resolveMetaFromTmdb(clients, tmdbId, cachedMeta, isTv)
                fromOpenSubtitlesQuota(clients, meta.imdbId, season, episode, "eng", TARGET_OS_EN)
            }),
            pool.submit(Callable<List<SubCandidate>> {
                val meta = resolveMetaFromTmdb(clients, tmdbId, cachedMeta, isTv)
                fromSubDLQuota(clients, meta.imdbId, tmdbId.toString(), meta.title, meta.year, season, episode, isTv)
            }),
            pool.submit(Callable<List<SubCandidate>> {
                val meta = resolveMetaFromTmdb(clients, tmdbId, cachedMeta, isTv)
                fromWyzieQuota(clients, meta.imdbId, tmdbId.toString(), season, episode, isTv)
            })
        )
    }

    fun collectAndSort(futures: List<Future<List<SubCandidate>>>): List<SubCandidate> {
        val merged = ArrayList<SubCandidate>(12)
        val deadline = System.currentTimeMillis() + 9_000L
        for (f in futures) {
            val rem = (deadline - System.currentTimeMillis()).coerceAtLeast(350L)
            val list = runCatching { f.get(rem, TimeUnit.MILLISECONDS) }.getOrNull() ?: emptyList()
            merged.addAll(list)
        }
        val unique = merged.distinctBy { it.url }
        val primaryVi = unique.filter { it.langCode == "vi" && it.source != "Wyzie" }
        val wyzieVi = unique.filter { it.langCode == "vi" && it.source == "Wyzie" }
        val primaryEn = unique.filter { it.langCode == "en" && it.source != "Wyzie" }
        val wyzieEn = unique.filter { it.langCode == "en" && it.source == "Wyzie" }

        val finalVi = (primaryVi + if (primaryVi.size < 2) wyzieVi.take(2 - primaryVi.size) else wyzieVi.take(1))
            .sortedByDescending { it.score }
        val finalEn = (primaryEn + if (primaryEn.isEmpty()) wyzieEn.take(1) else emptyList())
            .sortedByDescending { it.score }
        return finalVi + finalEn
    }

    fun hostExternalOrKeep(
        clients: List<OkHttpClient>,
        url: String,
        headers: Map<String, String>,
        season: Int?,
        episode: Int?,
        sourceTag: String
    ): String {
        return extractAndHostSubtitle(clients, url, headers, season, episode, sourceTag) ?: url
    }

    private fun httpGetBytes(clients: List<OkHttpClient>, url: String, headers: Map<String, String> = emptyMap()): ByteArray? {
        for (client in clients) {
            val res = runCatching {
                val rb = Request.Builder().url(url).header("User-Agent", BROWSER_UA)
                headers.forEach { (k, v) -> rb.header(k, v) }
                client.newCall(rb.build()).execute().use { resp ->
                    if (!resp.isSuccessful) return@use null
                    val body = resp.body ?: return@use null
                    readBoundedBytes(body.byteStream(), MAX_ARCHIVE_BYTES)
                }
            }.getOrNull()
            if (res != null && res.isNotEmpty()) return res
        }
        return null
    }

    private fun httpGetText(clients: List<OkHttpClient>, url: String, headers: Map<String, String> = emptyMap()): String? =
        httpGetBytes(clients, url, headers)?.toString(Charsets.UTF_8)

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
        clients: List<OkHttpClient>,
        url: String,
        headers: Map<String, String>,
        season: Int?,
        episode: Int?,
        sourceTag: String
    ): String? {
        val raw = httpGetBytes(clients, url, headers) ?: return null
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
                            val ep2 = episode.toString().padStart(2, '0')
                            val s2 = (season ?: 1).toString().padStart(2, '0')
                            if (Regex("""(s0?$s2.?e0?$ep2|\b${season ?: 1}x0?$ep2\b|\be$ep2\b)""").containsMatchIn(name)) {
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
            return VidfastSubServer.hostSubtitle(bestExt, finalSub.toByteArray(Charsets.UTF_8))
        }

        // 2. Giải nén GZIP (OpenSubtitles .gz)
        if (raw.size >= 2 && raw[0] == 0x1F.toByte() && raw[1] == 0x8B.toByte()) {
            return try {
                val unzipped = GZIPInputStream(ByteArrayInputStream(raw)).use { readBoundedBytes(it, MAX_ARCHIVE_BYTES) }
                val text = decodeTextBytes(unzipped)
                if (!looksLikeSubtitle(text)) return null
                VidfastSubServer.hostSubtitle(detectExt(text), text.toByteArray(Charsets.UTF_8))
            } catch (_: Throwable) {
                null
            }
        }

        // 3. Bỏ qua file nén RAR / 7z để thử bản khác
        val isRar = raw.size >= 4 && raw[0] == 0x52.toByte() && raw[1] == 0x61.toByte() && raw[2] == 0x72.toByte() && raw[3] == 0x21.toByte()
        val is7z = raw.size >= 6 && raw[0] == 0x37.toByte() && raw[1] == 0x7A.toByte() && raw[2] == 0xBC.toByte() && raw[3] == 0xAF.toByte()
        if (isRar || is7z) {
            ClipboardLogger.logAndCopy("SUBS", "$sourceTag bỏ qua file nén ${if (isRar) "RAR" else "7z"}, tìm bản khác")
            return null
        }

        // 4. Văn bản phụ đề thuần (.srt/.vtt/.ass/.ssa)
        val text = decodeTextBytes(raw)
        if (!looksLikeSubtitle(text)) return null
        return VidfastSubServer.hostSubtitle(detectExt(text), text.toByteArray(Charsets.UTF_8))
    }

    private fun fromOpenSubtitlesQuota(
        clients: List<OkHttpClient>,
        imdbId: String?,
        season: Int?,
        episode: Int?,
        osLang: String,
        quota: Int
    ): List<SubCandidate> {
        val norm = if (osLang == "vie") "vi" else "en"
        val labelBase = if (norm == "vi") "Tiếng Việt" else "English"
        val out = ArrayList<SubCandidate>(quota)

        val imdbDigits = imdbId?.removePrefix("tt")?.trim()?.takeIf { it.all { ch -> ch.isDigit() } }
        if (!imdbDigits.isNullOrBlank()) {
            val restUrls = if (season != null && episode != null) {
                listOf(
                    "https://rest.opensubtitles.org/search/episode-$episode/imdbid-$imdbDigits/season-$season/sublanguageid-$osLang",
                    "https://rest.opensubtitles.org/search/imdbid-$imdbDigits/sublanguageid-$osLang"
                )
            } else {
                listOf("https://rest.opensubtitles.org/search/imdbid-$imdbDigits/sublanguageid-$osLang")
            }
            for (restUrl in restUrls) {
                if (out.size >= quota) break
                val jsonText = httpGetText(clients, restUrl, mapOf("User-Agent" to "TemporaryUserAgent", "X-User-Agent" to "TemporaryUserAgent"))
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
                    val hosted = (if (stremioUtf8.isNotBlank()) extractAndHostSubtitle(clients, stremioUtf8, emptyMap(), season, episode, "OpenSubs") else null)
                        ?: (if (gzLink.startsWith("http")) extractAndHostSubtitle(clients, gzLink, emptyMap(), season, episode, "OpenSubs") else null)
                        ?: continue
                    val idx = out.size + 1
                    out.add(SubCandidate(norm, "$labelBase #$idx [OpenSubs]", hosted, "OpenSubs", 150 - idx))
                }
            }
        }

        if (out.size < quota && !imdbId.isNullOrBlank()) {
            val mediaKey = if (season != null && episode != null) "series/$imdbId:$season:$episode" else "movie/$imdbId"
            val jsonText = httpGetText(clients, "https://opensubtitles-v3.strem.io/subtitles/$mediaKey.json")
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
                        val hosted = extractAndHostSubtitle(clients, url, emptyMap(), season, episode, "OpenSubs-v3") ?: continue
                        val idx = out.size + 1
                        out.add(SubCandidate(norm, "$labelBase #$idx [OpenSubs]", hosted, "OpenSubs", 130 - idx))
                    }
                }
            }
        }

        return out
    }

    private fun fromSubDLQuota(
        clients: List<OkHttpClient>,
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
            val jsonText = httpGetText(clients, "https://api.subdl.com/api/v1/subtitles?${params.joinToString("&")}")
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
                        val hosted = extractAndHostSubtitle(clients, full, mapOf("Referer" to "https://subdl.com/"), season, episode, "SubDL") ?: continue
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

        val pageBase = resolveSubDLPageUrl(clients, imdbId, title, year, isTv) ?: return out
        val cleanBase = pageBase.trimEnd('/')
        var viCount = 0
        for (dl in scrapeSubDLLangLinks(clients, "$cleanBase/vietnamese", episode)) {
            if (viCount >= TARGET_SD_VI) break
            val hosted = extractAndHostSubtitle(clients, dl, mapOf("Referer" to "$cleanBase/vietnamese"), season, episode, "SubDL") ?: continue
            viCount++
            out.add(SubCandidate("vi", "Tiếng Việt #$viCount [SubDL]", hosted, "SubDL", 140 - viCount))
        }
        var enCount = 0
        for (dl in scrapeSubDLLangLinks(clients, "$cleanBase/english", episode)) {
            if (enCount >= TARGET_SD_EN) break
            val hosted = extractAndHostSubtitle(clients, dl, mapOf("Referer" to "$cleanBase/english"), season, episode, "SubDL") ?: continue
            enCount++
            out.add(SubCandidate("en", "English #$enCount [SubDL]", hosted, "SubDL", 90 - enCount))
        }
        return out
    }

    private fun fromWyzieQuota(
        clients: List<OkHttpClient>,
        imdbId: String?,
        tmdbId: String?,
        season: Int?,
        episode: Int?,
        isTv: Boolean
    ): List<SubCandidate> {
        val lookupId = imdbId?.takeIf { it.startsWith("tt") } ?: tmdbId?.takeIf { it.isNotBlank() } ?: return emptyList()
        val epQuery = if (isTv && season != null && episode != null) "&season=$season&episode=$episode" else ""
        val out = ArrayList<SubCandidate>(TARGET_WYZIE_VI + TARGET_WYZIE_EN)
        val targets = listOf(Triple("vi", "Tiếng Việt", TARGET_WYZIE_VI), Triple("en", "English", TARGET_WYZIE_EN))
        for ((langCode, labelBase, quota) in targets) {
            val apiUrl = "https://sub.wyzie.ru/search?id=${URLEncoder.encode(lookupId, "UTF-8")}$epQuery&language=$langCode"
            val jsonText = httpGetText(clients, apiUrl, mapOf("Accept" to "application/json")) ?: continue
            if (!jsonText.trimStart().startsWith("[")) continue
            val arr = runCatching { JSONArray(jsonText) }.getOrNull() ?: continue
            var count = 0
            for (i in 0 until arr.length()) {
                if (count >= quota) break
                val item = arr.optJSONObject(i) ?: continue
                val subUrl = item.optString("url")
                if (!subUrl.startsWith("http")) continue
                val hosted = extractAndHostSubtitle(clients, subUrl, emptyMap(), season, episode, "Wyzie") ?: continue
                count++
                val baseScore = if (langCode == "vi") 120 else 80
                out.add(SubCandidate(langCode, "$labelBase #$count [Wyzie]", hosted, "Wyzie", baseScore - count))
            }
        }
        return out
    }

    private fun resolveSubDLPageUrl(
        clients: List<OkHttpClient>,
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
            val html = httpGetText(clients, "https://subdl.com/search/$encoded") ?: continue
            val candidates = Regex("""href=["'](https://subdl\.com/subtitle/sd[^"'\s]+|/subtitle/sd[^"'\s]+)["']""")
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

    private fun scrapeSubDLLangLinks(clients: List<OkHttpClient>, pageUrl: String, episode: Int?): List<String> {
        val html = httpGetText(clients, pageUrl) ?: return emptyList()
        val matches = Regex("""href=["'](https://dl\.subdl\.com/subtitle/[^"'\s]+)["']""")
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

// =====================================================================================
// 5. CÁC HÀM GỌI API HỖ TRỢ
// =====================================================================================
private object VidfastApiServices {
    suspend fun getOmdbData(imdbId: String): String? {
        if (OMDB_API_KEY.startsWith("YOUR_")) return null
        return try {
            val res = app.get("https://www.omdbapi.com/?apikey=$OMDB_API_KEY&i=$imdbId").text
            val json = JSONObject(res)
            val rating = json.optString("imdbRating")
            if (rating.isNotEmpty() && rating != "N/A") rating else null
        } catch (e: Exception) {
            ClipboardLogger.logAndCopy("OMDb Error", e.message ?: "Unknown")
            null
        }
    }

    suspend fun sendTraktScrobble(action: String, type: String, tmdbId: Int, progress: Float, season: Int? = null, episode: Int? = null) {
        if (TRAKT_ACCESS_TOKEN.isEmpty()) return
        val url = "https://api.trakt.tv/scrobble/$action"
        val headers = mapOf(
            "Content-Type" to "application/json", "trakt-api-version" to "2",
            "trakt-api-key" to TRAKT_CLIENT_ID, "Authorization" to "Bearer $TRAKT_ACCESS_TOKEN"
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
// 6. LỚP PROVIDER CHÍNH
// =====================================================================================
class VidfastProvider : MainAPI() {
    // mainUrl KHÔNG được là địa chỉ proxy TMDB: CloudStream ghép mainUrl vào trước mọi url không bắt đầu bằng http
    // (vd "vidfast:tv:1" -> "<proxy>/3/vidfast:tv:1") làm load() phân tích sai và báo "This provider does not exist".
    override var mainUrl = "https://vidfast.vc"
    override var name = "VidFast"
    override var lang = "en"
    override val hasMainPage = true
    override val supportedTypes = setOf(TvType.Movie, TvType.TvSeries)

    override val mainPage = mainPageOf(
        "/trending/all/day" to "Trending Today",
        "/movie/popular" to "Popular Movies",
        "/tv/popular" to "Popular TV Shows"
    )

    private val mediaMetaCache = ConcurrentHashMap<String, MediaMeta>()

    private val httpClients: List<OkHttpClient> by lazy {
        val primary = app.baseClient.newBuilder()
            .dns(VidfastDns.ipv4SystemFirst)
            .connectTimeout(8, TimeUnit.SECONDS)
            .readTimeout(15, TimeUnit.SECONDS)
            .callTimeout(20, TimeUnit.SECONDS)
            .followRedirects(true)
            .build()
        val fallback = app.baseClient.newBuilder()
            .dns(VidfastDns.dohFirst)
            .protocols(listOf(Protocol.HTTP_1_1))
            .connectTimeout(8, TimeUnit.SECONDS)
            .readTimeout(15, TimeUnit.SECONDS)
            .callTimeout(20, TimeUnit.SECONDS)
            .followRedirects(true)
            .apply {
                runCatching {
                    val tm = object : X509TrustManager {
                        override fun checkClientTrusted(chain: Array<X509Certificate>, authType: String) {}
                        override fun checkServerTrusted(chain: Array<X509Certificate>, authType: String) {}
                        override fun getAcceptedIssuers(): Array<X509Certificate> = emptyArray()
                    }
                    val sc = SSLContext.getInstance("TLS")
                    sc.init(null, arrayOf<TrustManager>(tm), SecureRandom())
                    sslSocketFactory(sc.socketFactory, tm)
                    hostnameVerifier(HostnameVerifier { _, _ -> true })
                }
            }
            .build()
        listOf(primary, fallback)
    }

    // Ảnh TMDB qua wsrv.nl (CDN Cloudflare) vì image.tmdb.org hay bị chặn/chập chờn ở Việt Nam
    private fun img(path: String?, size: String = "w500") =
        path?.takeIf { it.isNotEmpty() && it != "null" }?.let { "${IMG_PROXY}image.tmdb.org/t/p/$size$it" }

    private fun poster(path: String?) = img(path, "w500")

    // TMDB: thử proxy Cloudflare trước, rồi tới các host chính thức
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
            ClipboardLogger.logAndCopy("TMDB fallback", "${last?.message} (path=$path)")
        }
        throw last ?: Exception("TMDB failed")
    }

    override suspend fun getMainPage(page: Int, request: MainPageRequest): HomePageResponse {
        return try {
            val response = tmdbGet("${request.data}?page=$page")
            val json = JSONObject(response)
            val results = json.optJSONArray("results") ?: throw Exception(json.optString("status_message", "TMDB không trả results"))
            val home = mutableListOf<SearchResponse>()
            for (i in 0 until results.length()) {
                val item = results.getJSONObject(i)
                val mediaType = item.optString("media_type", if (request.name.contains("TV")) "tv" else "movie")
                if (mediaType != "movie" && mediaType != "tv") continue
                val id = item.optInt("id", 0)
                if (id == 0) continue
                val title = item.optString("title", item.optString("name"))
                home.add(newMovieSearchResponse(title, "vidfast:$mediaType:$id", if (mediaType == "tv") TvType.TvSeries else TvType.Movie) {
                    this.posterUrl = poster(item.optString("poster_path"))
                })
            }
            ClipboardLogger.logAndCopy("MainPage ${request.name}", "items=${home.size}")
            newHomePageResponse(request.name, home, hasNext = page < json.optInt("total_pages", 1))
        } catch (e: Exception) {
            if (e is java.util.concurrent.CancellationException) throw e
            ClipboardLogger.logAndCopy("getMainPage Error", e.message ?: "Unknown")
            newHomePageResponse(request.name, emptyList(), hasNext = false)
        }
    }

    override suspend fun search(query: String): List<SearchResponse> {
        return try {
            val q = URLEncoder.encode(query, "UTF-8")
            val json = JSONObject(tmdbGet("/search/multi?query=$q"))
            val results = json.optJSONArray("results") ?: return emptyList()
            val out = mutableListOf<SearchResponse>()
            for (i in 0 until results.length()) {
                val item = results.getJSONObject(i)
                val mediaType = item.optString("media_type")
                if (mediaType != "movie" && mediaType != "tv") continue
                val id = item.optInt("id", 0)
                if (id == 0) continue
                val title = item.optString("title", item.optString("name"))
                out.add(newMovieSearchResponse(title, "vidfast:$mediaType:$id", if (mediaType == "tv") TvType.TvSeries else TvType.Movie) {
                    this.posterUrl = poster(item.optString("poster_path"))
                })
            }
            out
        } catch (e: Exception) {
            if (e is java.util.concurrent.CancellationException) throw e
            ClipboardLogger.logAndCopy("Search Error", e.message ?: "Unknown")
            emptyList()
        }
    }

    override suspend fun load(url: String): LoadResponse? {
        val ref = parseRef(url)
        if (ref == null) {
            ClipboardLogger.logAndCopy("load Error", "Không đọc được id từ url: $url")
            return null
        }
        val mediaType = ref.type
        val tmdbIdInt = ref.id
        try {
            val response = tmdbGet("/$mediaType/$tmdbIdInt?append_to_response=external_ids")
            val json = JSONObject(response)
            if (json.has("status_code")) throw Exception("TMDB: ${json.optString("status_message")}")
            val title = json.optString("title", json.optString("name"))
            val description = json.optString("overview")
            val poster = poster(json.optString("poster_path"))
            val year = json.optString("release_date", json.optString("first_air_date")).take(4).toIntOrNull()
            val imdbId = json.optString("imdb_id")
                .ifBlank { json.optJSONObject("external_ids")?.optString("imdb_id").orEmpty() }
                .takeIf { it.startsWith("tt") }

            mediaMetaCache["$mediaType:$tmdbIdInt"] = MediaMeta(imdbId, title.takeIf { it.isNotBlank() }, year)

            val canonical = "vidfast:$mediaType:$tmdbIdInt"
            if (mediaType == "tv") {
                val episodes = mutableListOf<Episode>()
                val seasonsCount = json.optInt("number_of_seasons", 1)
                for (s in 1..seasonsCount) {
                    try {
                        val seasonJson = JSONObject(tmdbGet("/tv/$tmdbIdInt/season/$s"))
                        val eps = seasonJson.optJSONArray("episodes") ?: continue
                        for (e in 0 until eps.length()) {
                            val ep = eps.getJSONObject(e)
                            val sn = ep.optInt("season_number", s)
                            val en = ep.optInt("episode_number", e + 1)
                            episodes.add(newEpisode("vidfast:tv:$tmdbIdInt:$sn:$en") {
                                this.name = ep.optString("name")
                                this.episode = en
                                this.season = sn
                                this.description = ep.optString("overview")
                                this.posterUrl = img(ep.optString("still_path"), "w300")
                            })
                        }
                    } catch (e: Exception) {
                        if (e is java.util.concurrent.CancellationException) throw e
                        ClipboardLogger.logAndCopy("Season Load Error", "Season $s: ${e.message}")
                    }
                }
                return newTvSeriesLoadResponse(title, canonical, TvType.TvSeries, episodes) {
                    this.posterUrl = poster; this.plot = description; this.year = year
                }
            } else {
                return newMovieLoadResponse(title, canonical, TvType.Movie, canonical) {
                    this.posterUrl = poster; this.plot = description; this.year = year
                }
            }
        } catch (e: Exception) {
            if (e is java.util.concurrent.CancellationException) throw e
            ClipboardLogger.logAndCopy("load Error", "$url -> ${e.message}")
            return null
        }
    }

    // =====================================================================================
    // VIDFAST WEBVIEW (tối ưu TV Android 7 RAM 1GB + tự bắt track phụ đề .vtt/.srt/.ass)
    // =====================================================================================
    @SuppressLint("SetJavaScriptEnabled")
    private suspend fun sniffStream(
        pageUrl: String,
        userAgent: String,
        seen: MutableList<String>,
        capturedSubs: MutableList<NativeSubTrack>
    ): String? {
        val activity = CommonActivity.activity
        if (activity == null) {
            ClipboardLogger.logAndCopy("VidFast WebView", "CommonActivity chưa sẵn sàng")
            return null
        }

        return suspendCoroutine { cont ->
            val handler = Handler(Looper.getMainLooper())
            handler.post {
                val completed = AtomicBoolean(false)
                val seenSubUrls = Collections.synchronizedSet(HashSet<String>())
                val webView = WebView(activity)

                fun recordNativeSub(rawUrl: String, rawLabel: String = "") {
                    val u = rawUrl.trim()
                    if (!u.startsWith("http")) return
                    val low = u.lowercase()
                    if (low.contains("thumb") || low.contains("sprite") || low.contains("storyboard") ||
                        low.contains("preview") || low.contains("trickplay") || low.contains(".bif")
                    ) return
                    if (!seenSubUrls.add(u)) return
                    val (code, label) = VidfastSubtitles.guessLangFromUrlOrLabel(u, rawLabel)
                    capturedSubs.add(NativeSubTrack(url = u, label = label, langCode = code))
                    ClipboardLogger.logAndCopy("VidFast Sub", "Bắt được track WebView: $label")
                }

                fun finish(result: String?) {
                    if (!completed.compareAndSet(false, true)) return
                    handler.removeCallbacksAndMessages(null)
                    try {
                        webView.stopLoading()
                        webView.loadUrl("about:blank")
                        webView.removeAllViews()
                        (webView.parent as? ViewGroup)?.removeView(webView)
                        webView.destroy()
                    } catch (_: Exception) {
                    }
                    cont.resume(result)
                }

                fun inspectDomTracksAndFinish(manifestUrl: String) {
                    try {
                        webView.evaluateJavascript(
                            """(function(){
                                try{
                                    var out=[];
                                    var ts=document.querySelectorAll('track[src]');
                                    for(var i=0;i<ts.length;i++){
                                        var k=(ts[i].kind||'').toLowerCase();
                                        if(k==='thumbnails'||k==='chapters'||k==='metadata') continue;
                                        out.push((ts[i].label||ts[i].srclang||'')+'|'+ts[i].src);
                                    }
                                    return JSON.stringify(out);
                                }catch(e){return '[]';}
                            })();"""
                        ) { raw ->
                            runCatching {
                                val cleaned = raw?.trim()?.removeSurrounding("\"")
                                    ?.replace("\\\"", "\"")
                                    ?.replace("\\\\", "\\")
                                    ?: "[]"
                                val arr = JSONArray(cleaned)
                                for (i in 0 until arr.length()) {
                                    val pair = arr.optString(i)
                                    val sep = pair.indexOf('|')
                                    if (sep >= 0) {
                                        recordNativeSub(pair.substring(sep + 1), pair.substring(0, sep))
                                    }
                                }
                            }
                            finish(manifestUrl)
                        }
                        handler.postDelayed({ finish(manifestUrl) }, 600L)
                    } catch (_: Throwable) {
                        finish(manifestUrl)
                    }
                }

                try {
                    val width = 640
                    val height = 360
                    val manifestRegex = Regex("""(?i)\.m3u8$""")
                    val subRegex = Regex("""(?i)\.(vtt|srt|ass|ssa)$""")
                    val heavyAssetRegex = Regex("""(?i)\.(png|jpe?g|webp|gif|svg|ico|woff2?|ttf|otf|eot)$""")

                    webView.settings.apply {
                        javaScriptEnabled = true
                        domStorageEnabled = true
                        mediaPlaybackRequiresUserGesture = false
                        javaScriptCanOpenWindowsAutomatically = false
                        setSupportMultipleWindows(false)
                        blockNetworkImage = true
                        cacheMode = WebSettings.LOAD_NO_CACHE
                        userAgentString = userAgent
                        mixedContentMode = WebSettings.MIXED_CONTENT_NEVER_ALLOW
                    }

                    // Không mở popup/cửa sổ quảng cáo & chặn JS dialog treo WebView ẩn.
                    webView.webChromeClient = object : WebChromeClient() {
                        override fun onCreateWindow(
                            view: WebView?,
                            isDialog: Boolean,
                            isUserGesture: Boolean,
                            resultMsg: android.os.Message?
                        ): Boolean = false

                        override fun onJsAlert(view: WebView?, url: String?, message: String?, result: JsResult?): Boolean {
                            result?.cancel()
                            return true
                        }

                        override fun onJsConfirm(view: WebView?, url: String?, message: String?, result: JsResult?): Boolean {
                            result?.cancel()
                            return true
                        }

                        override fun onJsPrompt(
                            view: WebView?,
                            url: String?,
                            message: String?,
                            defaultValue: String?,
                            result: JsPromptResult?
                        ): Boolean {
                            result?.cancel()
                            return true
                        }
                    }

                    webView.webViewClient = object : WebViewClient() {
                        override fun shouldInterceptRequest(
                            view: WebView?,
                            request: WebResourceRequest?
                        ): WebResourceResponse? {
                            val uri = request?.url ?: return null
                            val host = uri.host.orEmpty()
                            val path = uri.encodedPath.orEmpty()

                            // Ghi nhận host + path, không ghi query token vào ClipboardLogger.
                            if (seen.size < 80 && host.isNotEmpty()) {
                                val item = "${uri.scheme}://$host$path"
                                synchronized(seen) {
                                    if (seen.lastOrNull() != item) seen.add(item)
                                }
                            }

                            if (subRegex.containsMatchIn(path)) {
                                recordNativeSub(uri.toString())
                                return null
                            }

                            if (manifestRegex.containsMatchIn(path)) {
                                val manifestUrl = uri.toString()
                                handler.post { inspectDomTracksAndFinish(manifestUrl) }
                                return null
                            }

                            if (heavyAssetRegex.containsMatchIn(path)) {
                                return WebResourceResponse("text/plain", "utf-8", ByteArrayInputStream(ByteArray(0)))
                            }
                            return null
                        }

                        override fun onReceivedError(
                            view: WebView?,
                            request: WebResourceRequest?,
                            error: WebResourceError?
                        ) {
                            if (request?.isForMainFrame == true) {
                                ClipboardLogger.logAndCopy(
                                    "VidFast page error",
                                    "${request.url.host}: ${error?.errorCode} ${error?.description}"
                                )
                            }
                        }

                        override fun onReceivedHttpError(
                            view: WebView?,
                            request: WebResourceRequest?,
                            errorResponse: WebResourceResponse?
                        ) {
                            if (request?.isForMainFrame == true) {
                                ClipboardLogger.logAndCopy(
                                    "VidFast HTTP error",
                                    "${request.url.host}: HTTP ${errorResponse?.statusCode}"
                                )
                            }
                        }

                        override fun onPageFinished(view: WebView?, url: String?) {
                            super.onPageFinished(view, url)
                            // Yêu cầu player bắt đầu phát theo cơ chế thông thường của trang.
                            view?.evaluateJavascript(
                                """(function(){
                                    var v=document.querySelector('video');
                                    if(v){var p=v.play();if(p&&p.catch)p.catch(function(){});}
                                    var b=document.querySelector('[aria-label*=Play],.jw-display-icon-container,.vjs-big-play-button');
                                    if(b){try{b.click();}catch(e){}}
                                })();""",
                                null
                            )
                        }
                    }

                    // WebView 640x360 gắn ngoài vùng hiển thị để tiết kiệm RAM trên TV 1GB.
                    webView.measure(
                        View.MeasureSpec.makeMeasureSpec(width, View.MeasureSpec.EXACTLY),
                        View.MeasureSpec.makeMeasureSpec(height, View.MeasureSpec.EXACTLY)
                    )
                    webView.layout(0, 0, width, height)
                    webView.translationX = -(width * 2f)
                    activity.addContentView(webView, ViewGroup.LayoutParams(width, height))

                    handler.postDelayed({ finish(null) }, 60_000L)
                    webView.loadUrl(pageUrl, mapOf("Referer" to "https://vidfast.vc/"))
                } catch (e: Exception) {
                    ClipboardLogger.logAndCopy("VidFast WebView exception", e.stackTraceToString().take(800))
                    finish(null)
                }
            }
        }
    }

    private fun playlistHasSeparateAudio(url: String, headers: Map<String, String>): Boolean {
        for (client in httpClients) {
            val head = runCatching {
                val rb = Request.Builder().url(url)
                headers.forEach { (k, v) -> rb.header(k, v) }
                client.newCall(rb.build()).execute().use { resp ->
                    if (!resp.isSuccessful) return@use null
                    resp.peekBody(65_536).string()
                }
            }.getOrNull()
            if (!head.isNullOrBlank()) {
                return head.contains("#EXT-X-MEDIA:TYPE=AUDIO", ignoreCase = true)
            }
        }
        return false
    }

    // =====================================================================================
    // LOAD LINKS - VidFast player page + Phụ đề song song (OpenSubs, SubDL, Wyzie & WebView)
    // Movies: https://vidfast.vc/movie/{tmdbId}
    // TV:     https://vidfast.vc/tv/{tmdbId}/{season}/{episode}
    // =====================================================================================
    override suspend fun loadLinks(
        data: String,
        isCasting: Boolean,
        subtitleCallback: (SubtitleFile) -> Unit,
        callback: (ExtractorLink) -> Unit
    ): Boolean {
        ClipboardLogger.reset("VidFast LoadLinks: $data")

        val ref = parseRef(data) ?: run {
            ClipboardLogger.logAndCopy("VidFast error", "Không phân tích được media id")
            ClipboardLogger.flushNow()
            return false
        }
        if (ref.type == "tv" && (ref.season == null || ref.episode == null)) {
            ClipboardLogger.logAndCopy("VidFast error", "Thiếu season/episode")
            ClipboardLogger.flushNow()
            return false
        }

        val isTv = ref.type == "tv"
        val pageUrl = if (!isTv) {
            "https://vidfast.vc/movie/${ref.id}"
        } else {
            "https://vidfast.vc/tv/${ref.id}/${ref.season}/${ref.episode}"
        }
        val origin = "https://vidfast.vc"
        val userAgent = "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/131.0.0.0 Safari/537.36"

        val subPool = Executors.newFixedThreadPool(3)
        val capturedSubs = Collections.synchronizedList(ArrayList<NativeSubTrack>())

        return try {
            // 1. Chạy tìm phụ đề song song NGAY TỪ ĐẦU trong lúc WebView tải player
            val cachedMeta = mediaMetaCache["${ref.type}:${ref.id}"]
            val extSubFutures = VidfastSubtitles.submitAll(
                pool = subPool,
                clients = httpClients,
                tmdbId = ref.id,
                cachedMeta = cachedMeta,
                season = ref.season,
                episode = ref.episode,
                isTv = isTv
            )

            // 2. Quan sát playlist HLS & track phụ đề gốc trên trang VidFast
            var streamUrl: String? = null
            repeat(2) { attempt ->
                if (streamUrl != null) return@repeat
                val seen = Collections.synchronizedList(mutableListOf<String>())
                ClipboardLogger.logAndCopy("VidFast attempt ${attempt + 1}", "Load player: $pageUrl")
                streamUrl = try {
                    sniffStream(pageUrl, userAgent, seen, capturedSubs)
                } catch (e: Exception) {
                    if (e is java.util.concurrent.CancellationException) throw e
                    ClipboardLogger.error("VidFast attempt", "Lần ${attempt + 1}", e)
                    null
                }
                if (streamUrl == null) {
                    val sample = synchronized(seen) { seen.take(40).joinToString("\n") }
                    ClipboardLogger.logAndCopy(
                        "VidFast no manifest",
                        "Lần ${attempt + 1}: không quan sát được playlist HLS. Requests:\n$sample"
                    )
                }
            }

            // 3. Gom & trả phụ đề theo đúng thứ tự ưu tiên: Tiếng Việt -> English -> Khác
            val extSubs = VidfastSubtitles.collectAndSort(extSubFutures)
            val nativeSnapshot = synchronized(capturedSubs) { capturedSubs.distinctBy { it.url } }
            val subHeaders = mapOf("Origin" to origin, "Referer" to "$origin/", "User-Agent" to userAgent)
            val emittedSubUrls = HashSet<String>()
            var subCount = 0

            fun emitSub(label: String, url: String) {
                if (emittedSubUrls.add(url)) {
                    subtitleCallback.invoke(SubtitleFile(label, url))
                    subCount++
                }
            }

            for (s in extSubs.filter { it.langCode == "vi" }) {
                emitSub(s.label, s.url)
            }
            for (n in nativeSnapshot.filter { it.langCode == "vi" }) {
                val hosted = VidfastSubtitles.hostExternalOrKeep(httpClients, n.url, subHeaders, ref.season, ref.episode, "VidFast")
                emitSub(n.label, hosted)
            }
            for (s in extSubs.filter { it.langCode == "en" }) {
                emitSub(s.label, s.url)
            }
            for (n in nativeSnapshot.filter { it.langCode == "en" }.take(2)) {
                val hosted = VidfastSubtitles.hostExternalOrKeep(httpClients, n.url, subHeaders, ref.season, ref.episode, "VidFast")
                emitSub(n.label, hosted)
            }
            for (n in nativeSnapshot.filter { it.langCode != "vi" && it.langCode != "en" }.take(4)) {
                val hosted = VidfastSubtitles.hostExternalOrKeep(httpClients, n.url, subHeaders, ref.season, ref.episode, "VidFast")
                emitSub(n.label, hosted)
            }

            ClipboardLogger.logAndCopy(
                "SUBS/DONE",
                "Đã nạp $subCount phụ đề (ext=${extSubs.size}, webview=${nativeSnapshot.size}, ưu tiên VI -> EN)"
            )

            // 4. Phát luồng HLS (tách đa chất lượng bằng M3u8Helper nếu không có audio tách rời)
            val manifest = streamUrl
            if (manifest.isNullOrBlank()) {
                ClipboardLogger.logAndCopy("VidFast result", "Không tìm thấy playlist HLS sau 2 lần thử")
                return false
            }

            val streamHeaders = mapOf(
                "Origin" to origin,
                "Referer" to "$origin/",
                "User-Agent" to userAgent
            )
            var linkCount = 0
            val hasDemuxedAudio = playlistHasSeparateAudio(manifest, streamHeaders)
            if (!hasDemuxedAudio) {
                val variants = runCatching {
                    M3u8Helper.generateM3u8(
                        source = this.name,
                        streamUrl = manifest,
                        referer = "$origin/",
                        headers = streamHeaders
                    )
                }.getOrDefault(emptyList())
                for (v in variants.take(6)) {
                    callback.invoke(v)
                    linkCount++
                }
            }
            if (linkCount == 0) {
                callback.invoke(
                    newExtractorLink(this.name, "VidFast HLS", manifest, ExtractorLinkType.M3U8) {
                        this.referer = "$origin/"
                        this.quality = Qualities.Unknown.value
                        this.headers = streamHeaders
                    }
                )
                linkCount++
            }
            ClipboardLogger.logAndCopy("VidFast result", "Đã nạp $linkCount luồng HLS & $subCount phụ đề")
            true
        } finally {
            subPool.shutdownNow()
            ClipboardLogger.flushNow()
        }
    }
}

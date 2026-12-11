package com.lagradost

import android.annotation.SuppressLint
import android.content.Context
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.view.View
import android.view.ViewGroup
import android.webkit.ConsoleMessage
import android.webkit.CookieManager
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
import com.lagradost.cloudstream3.utils.Qualities
import com.lagradost.cloudstream3.utils.newExtractorLink
import okhttp3.ConnectionSpec
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Request
import org.json.JSONArray
import org.json.JSONObject
import java.io.BufferedReader
import java.io.ByteArrayInputStream
import java.io.InputStreamReader
import java.net.InetAddress
import java.net.ServerSocket
import java.net.Socket
import java.net.URI
import java.net.URLDecoder
import java.net.URLEncoder
import java.util.Collections
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import kotlin.coroutines.resume
import kotlin.coroutines.suspendCoroutine

private const val VA_TMDB_BASE_URL = "https://tmdb-proxy.silentmist3590.workers.dev/3"
private const val VA_TMDB_API_KEY = "c3d997893bf55c01f39f821b53781547"
private const val VA_DEFAULT_PLAYER_ORIGIN = "https://stellarconductornexus.com"
private const val VA_STREAMDATA_API = "https://streamdata.vaplayer.ru/api.php"

private data class VaMediaRef(
    val type: String,
    val id: Int,
    val season: Int? = null,
    val episode: Int? = null
)

private val VA_REF_REGEX =
    Regex("""^vidapi:(movie|tv):(\d+)(?::(\d+):(\d+))?$""")

private val VA_EMBED_PATH_REGEX =
    Regex("""^/(?:embed/)?(movie|tv)/(\d+)(?:/(\d+)/(\d+))?/?$""")

private val VA_LEGACY_PATH_REGEX =
    Regex("""^/vidapi:(movie|tv):(\d+)(?::(\d+):(\d+))?/?$""")

private val VA_STATIC_PL_REGEX =
    Regex("""/pl/([A-Za-z0-9_-]{30,})(?:/master\.m3u8)?/?(?:$|\?|#)""", RegexOption.IGNORE_CASE)

private val VA_ANY_PL_REGEX =
    Regex("""/pl(?:[cia]|ac|ai|p)?/[A-Za-z0-9_-]{30,}(?:/master\.m3u8|/[0-9a-f]{32})?/?(?:$|\?|#)""", RegexOption.IGNORE_CASE)

private val VA_PLP_CHILD_REGEX =
    Regex("""^(https?://[^/]+/plp/[A-Za-z0-9_-]{30,})/[0-9a-f]{32}/?(?:$|\?|#)""", RegexOption.IGNORE_CASE)

private val VA_STATICP_SEGMENT_REGEX =
    Regex("""/staticp/([0-9a-f]{32})/[0-9a-f]{32}/[A-Za-z0-9_-]{22}-([0-9a-f]{1,10})\.jpg(?:$|\?|#)""", RegexOption.IGNORE_CASE)

private fun rethrowIfCancellationVa(t: Throwable) {
    var cur: Throwable? = t
    while (cur != null) {
        if (cur.javaClass.name.endsWith("CancellationException")) {
            throw t
        }
        cur = cur.cause
    }
}

private fun parseVidapiRef(value: String): VaMediaRef? {
    val input = value.trim()
    val path = try {
        URI(input).path ?: input
    } catch (_: Exception) {
        input
    }

    val match = VA_REF_REGEX.matchEntire(input)
        ?: VA_EMBED_PATH_REGEX.matchEntire(path)
        ?: VA_LEGACY_PATH_REGEX.matchEntire(path)
        ?: return null

    return VaMediaRef(
        type = match.groupValues[1],
        id = match.groupValues[2].toIntOrNull() ?: return null,
        season = match.groupValues[3].takeIf { it.isNotBlank() }?.toIntOrNull(),
        episode = match.groupValues[4].takeIf { it.isNotBlank() }?.toIntOrNull()
    )
}

private fun vidapiDetailUrl(type: String, id: Int): String {
    return if (type == "movie") {
        "https://vidapi.ru/embed/movie/$id"
    } else {
        "https://vidapi.ru/embed/tv/$id/1/1"
    }
}

private fun vaResolveHttpUrl(baseUrl: String, raw: String?): String? {
    val value = raw
        ?.trim()
        ?.replace("&amp;", "&")
        ?.replace("\\u0026", "&")
        ?.replace("\\/", "/")
        ?.takeIf { it.isNotBlank() }
        ?: return null

    if (value.startsWith("javascript:", ignoreCase = true) ||
        value.startsWith("data:", ignoreCase = true) ||
        value.startsWith("blob:", ignoreCase = true)
    ) return null

    return try {
        val resolved = URI(baseUrl).resolve(value).toString()
        resolved.takeIf { it.startsWith("http://") || it.startsWith("https://") }
    } catch (_: Exception) {
        null
    }
}

private fun vaOriginOfUrl(rawUrl: String): String {
    return try {
        val u = URI(rawUrl)
        if (u.scheme != null && u.host != null) {
            val portPart = if (u.port > 0) ":${u.port}" else ""
            "${u.scheme}://${u.host}$portPart"
        } else {
            ""
        }
    } catch (_: Exception) {
        ""
    }
}

private fun vaExtractQueryParam(url: String, key: String): String? {
    val qIdx = url.indexOf('?')
    if (qIdx < 0) return null
    val query = url.substring(qIdx + 1).substringBefore('#')
    for (part in query.split('&')) {
        val eq = part.indexOf('=')
        if (eq > 0 && part.substring(0, eq) == key) {
            return runCatching { URLDecoder.decode(part.substring(eq + 1), "UTF-8") }
                .getOrElse { part.substring(eq + 1) }
        }
    }
    return null
}

private fun vaAppendTokenParam(url: String, tokenParamName: String, tokenValue: String): String {
    if (tokenValue.isBlank()) return url
    if (url.contains("__TOKEN__")) {
        return url.replace("__TOKEN__", tokenValue)
    }
    if (Regex("""[?&]${Regex.escape(tokenParamName)}=""").containsMatchIn(url)) {
        return url
    }
    val hashIdx = url.indexOf('#')
    val base = if (hashIdx >= 0) url.substring(0, hashIdx) else url
    val hash = if (hashIdx >= 0) url.substring(hashIdx) else ""
    val sep = if (base.contains('?')) "&" else "?"
    return "$base$sep$tokenParamName=${URLEncoder.encode(tokenValue, "UTF-8")}$hash"
}

private fun vaCalcStaticpPhotoBytes(url: String): Int {
    val m = VA_STATICP_SEGMENT_REGEX.find(url) ?: return 0
    val ck = m.groupValues[1]
    val hex = m.groupValues[2]
    val b = runCatching {
        hex.toLong(16) - ck.substring(0, 7).toLong(16)
    }.getOrDefault(0L)
    return if (b in 1L until 50_000_000L) b.toInt() else 0
}

private fun canonicalVaStreamKey(url: String): String {
    return url.substringBefore('?').substringBefore('#').trimEnd('/')
}

private fun vaParentPlpKey(url: String): String? {
    val clean = url.substringBefore('?').substringBefore('#')
    return VA_PLP_CHILD_REGEX.find(clean)?.groupValues?.getOrNull(1)?.trimEnd('/')
}

private fun vaQualityInfoFromResolution(width: Int?, height: Int?): Pair<String, Int> {
    val w = width ?: 0
    val h = height ?: 0
    return when {
        w >= 3800 || h >= 2100 -> "4K" to Qualities.P2160.value
        w >= 2500 || h >= 1400 -> "1440p" to Qualities.P1440.value
        w >= 1900 || h >= 1000 -> "1080p" to Qualities.P1080.value
        w >= 1200 || h >= 700 -> "720p" to Qualities.P720.value
        w >= 800 || h >= 460 -> "480p" to Qualities.P480.value
        w >= 600 || h >= 340 -> "360p" to Qualities.P360.value
        h > 0 -> "${h}p" to Qualities.Unknown.value
        else -> "HD" to Qualities.Unknown.value
    }
}

/**
 * OkHttp-backed loopback proxy (127.0.0.1) for VidAPI HLS streams:
 * 1) Rewrites M3U8 master/variant playlists & segment URIs while stamping `?token=`/`?cast_token=`
 *    for `/pl/`, `/pla/`, and `/plp/` static origins.
 * 2) Strips JPEG-prepended photo headers from `/plp/` `/staticp/<ck>/<Q>/<code>-<hex>.jpg`
 *    segments (with JPEG EOI + MPEG-TS `0x47` sync fallback) so ExoPlayer receives clean MPEG-TS.
 * 3) Retries upstream CDN requests across header modes & HTTP/1.1 TLS fallback to prevent
 *    HTTP 403 / ExoPlayer 2001 & 2004 errors.
 */
private object VaHlsTokenLoopbackProxy {
    private const val MAX_STREAM_IN_MEMORY = 2_621_440L
    private const val PLAYLIST_CACHE_TTL_MS = 20_000L
    private const val VOD_PLAYLIST_CACHE_TTL_MS = 300_000L
    private const val MAX_PLAYLIST_CACHE_SIZE = 40

    @Volatile
    private var serverSocket: ServerSocket? = null
    @Volatile
    private var pool: ExecutorService? = null
    @Volatile
    private var clients: List<OkHttpClient> = emptyList()
    @Volatile
    var userAgent: String = ""
    @Volatile
    var defaultReferer: String = "$VA_DEFAULT_PLAYER_ORIGIN/"

    private data class CachedPlaylist(
        val ts: Long,
        val ttlMs: Long,
        val finalUrl: String,
        val bytes: ByteArray
    )

    private val playlistCache = object : LinkedHashMap<String, CachedPlaylist>(48, 0.75f, true) {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<String, CachedPlaylist>?): Boolean =
            size > MAX_PLAYLIST_CACHE_SIZE
    }

    private val hostWinningMode = ConcurrentHashMap<String, Int>()
    private val loggedErrKeys = Collections.synchronizedSet(LinkedHashSet<String>())

    fun clearRuntimeState() {
        loggedErrKeys.clear()
        hostWinningMode.clear()
    }

    fun ensureClients(primary: OkHttpClient) {
        if (clients.isNotEmpty()) return
        val streamingMain = primary.newBuilder()
            .connectTimeout(10, TimeUnit.SECONDS)
            .readTimeout(25, TimeUnit.SECONDS)
            .callTimeout(30, TimeUnit.SECONDS)
            .followRedirects(true)
            .followSslRedirects(true)
            .build()
        val http11Fallback = primary.newBuilder()
            .protocols(listOf(Protocol.HTTP_1_1))
            .connectionSpecs(listOf(ConnectionSpec.MODERN_TLS, ConnectionSpec.COMPATIBLE_TLS, ConnectionSpec.CLEARTEXT))
            .connectTimeout(10, TimeUnit.SECONDS)
            .readTimeout(25, TimeUnit.SECONDS)
            .callTimeout(30, TimeUnit.SECONDS)
            .followRedirects(true)
            .followSslRedirects(true)
            .build()
        clients = listOf(streamingMain, http11Fallback)
    }

    private fun stripBomAndLeading(s: String): String =
        s.removePrefix("\uFEFF").trimStart()

    fun seedPlaylist(requestUrl: String, finalUrl: String, bytes: ByteArray) {
        if (bytes.isEmpty() || bytes.size > 2_097_152) return
        val txt = stripBomAndLeading(String(bytes, Charsets.UTF_8))
        if (!txt.startsWith("#EXTM3U")) return
        val isStaticOrVod = txt.contains("#EXT-X-STREAM-INF", true) ||
            txt.contains("#EXT-X-ENDLIST", true)
        val ttl = if (isStaticOrVod) VOD_PLAYLIST_CACHE_TTL_MS else PLAYLIST_CACHE_TTL_MS
        val cleanReq = requestUrl.substringBefore('#')
        val cleanFin = finalUrl.substringBefore('#').ifBlank { cleanReq }
        val entry = CachedPlaylist(System.currentTimeMillis(), ttl, cleanFin, bytes)
        synchronized(playlistCache) {
            playlistCache[cleanReq] = entry
            if (cleanFin != cleanReq) {
                playlistCache[cleanFin] = entry
            }
        }
    }

    private fun logProxyFail(tag: String, code: Int, url: String, detail: String = "") {
        val key = "$tag:$code:${url.take(96)}"
        if (loggedErrKeys.size < 8 && loggedErrKeys.add(key)) {
            val extra = if (detail.isNotBlank()) " ($detail)" else ""
            ClipboardLogger.logAndCopy("ProxyErr", "$tag HTTP $code$extra -> ${url.take(120)}")
        }
    }

    @Synchronized
    fun ensureStarted(): Int {
        serverSocket?.let { if (!it.isClosed) return it.localPort }
        return runCatching {
            val ss = ServerSocket(0, 32, InetAddress.getByName("127.0.0.1"))
            val exec = Executors.newFixedThreadPool(8) { r ->
                Thread(r, "Vidapi-LocalProxy").apply { isDaemon = true }
            }
            serverSocket = ss
            pool = exec
            Thread {
                while (!ss.isClosed) {
                    try {
                        val client = ss.accept()
                        exec.execute { handleClient(client) }
                    } catch (_: Throwable) {
                        if (ss.isClosed) break
                    }
                }
            }.apply {
                name = "Vidapi-ProxyAccept"
                isDaemon = true
                start()
            }
            ss.localPort
        }.getOrDefault(-1)
    }

    private fun enc(s: String): String = URLEncoder.encode(s, "UTF-8")

    private fun isPlaylistUrl(u: String): Boolean {
        val lower = u.substringBefore('?').substringBefore('#').lowercase()
        return lower.endsWith(".m3u8") ||
            lower.endsWith("master.txt") ||
            lower.endsWith("playlist.txt") ||
            lower.contains("chunklist") ||
            VA_ANY_PL_REGEX.containsMatchIn(u)
    }

    fun wrap(
        url: String,
        origin: String,
        tokenName: String,
        tokenValue: String,
        referer: String,
        playlist: Boolean = isPlaylistUrl(url),
        raw: Boolean = false
    ): String {
        val p = ensureStarted()
        if (p <= 0) return url
        val cleanUrl = url.substringBefore('#')
        val lower = cleanUrl.substringBefore('?').lowercase()
        val route = when {
            playlist -> "p.m3u8"
            raw || lower.endsWith(".m4s") || lower.endsWith(".mp4") || lower.endsWith(".cmf") || lower.contains("/sa/") -> "seg"
            else -> "seg.ts"
        }
        val sb = StringBuilder("http://127.0.0.1:").append(p).append('/').append(route)
            .append("?u=").append(enc(cleanUrl))
            .append("&r=").append(enc(referer))
        if (origin.isNotBlank()) sb.append("&o=").append(enc(origin))
        if (tokenValue.isNotBlank()) {
            sb.append("&tn=").append(enc(tokenName))
            sb.append("&tk=").append(enc(tokenValue))
        }
        if (raw) sb.append("&raw=1")
        return sb.toString()
    }

    private fun params(raw: String): Map<String, String> =
        raw.substringAfter('?', "").split('&').filter { it.contains('=') }.associate {
            it.substringBefore('=') to runCatching { URLDecoder.decode(it.substringAfter('='), "UTF-8") }.getOrDefault("")
        }

    private fun hostOf(url: String): String =
        runCatching { URI(url).host?.lowercase().orEmpty() }.getOrDefault("")

    private fun isMp4Box(b: ByteArray): Boolean {
        if (b.size < 8) return false
        val box = String(b, 4, 4, Charsets.ISO_8859_1)
        return box == "ftyp" || box == "moof" || box == "styp" || box == "sidx" || box == "free"
    }

    private fun findJpegEoiOffset(b: ByteArray): Int {
        if (b.size < 4 || b[0] != 0xFF.toByte() || b[1] != 0xD8.toByte()) return -1
        val lim = minOf(b.size - 2, 524_288)
        for (i in 2 until lim) {
            if (b[i] == 0xFF.toByte() && b[i + 1] == 0xD9.toByte()) {
                return i + 2
            }
        }
        return -1
    }

    private fun tsOffset(b: ByteArray): Int {
        if (b.size < 188 || isMp4Box(b)) return -1
        if (b[0] == 0x47.toByte() && (b.size % 188 == 0 || (b.size > 188 && b[188] == 0x47.toByte()))) return 0
        if (b.size < 377) return -1
        val isPng = b.size >= 4 && b[0] == 0x89.toByte() && b[1] == 0x50.toByte() && b[2] == 0x4E.toByte() && b[3] == 0x47.toByte()
        val jpegAfterEoi = findJpegEoiOffset(b)
        val start = when {
            jpegAfterEoi > 0 -> jpegAfterEoi
            isPng -> 8
            else -> 0
        }
        if (start > 0 && start + 188 < b.size && b[start] == 0x47.toByte() && b[start + 188] == 0x47.toByte()) {
            return start
        }
        val lim = minOf(b.size - 376, maxOf(start + 16_384, 262_144))
        for (i in start until lim) {
            if (b[i] == 0x47.toByte() && b[i + 188] == 0x47.toByte() && b[i + 376] == 0x47.toByte()) return i
        }
        return -1
    }

    private fun parseRangeHeader(header: String?): Pair<Long, Long?>? {
        val h = header?.trim() ?: return null
        if (!h.startsWith("bytes=", ignoreCase = true)) return null
        val spec = h.substring(6).substringBefore(',').trim()
        val dash = spec.indexOf('-')
        if (dash < 0) return null
        val start = spec.substring(0, dash).trim().toLongOrNull() ?: return null
        val end = spec.substring(dash + 1).trim().takeIf { it.isNotEmpty() }?.toLongOrNull()
        return start to end
    }

    private fun executeUpstream(
        url: String,
        ref: String,
        method: String,
        rangeHeader: String?
    ): okhttp3.Response? {
        val activeClients = clients.ifEmpty { listOf(app.baseClient) }
        val urlHost = hostOf(url)
        val effUa = userAgent.ifBlank {
            "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/137.0.0.0 Safari/537.36"
        }
        val effRef = ref.takeIf { it.startsWith("http") }
        val refOrigin = effRef?.let { vaOriginOfUrl(it) }?.takeIf { it.isNotBlank() }
        val targetOrigin = vaOriginOfUrl(url).takeIf { it.isNotBlank() }

        fun withRange(m: LinkedHashMap<String, String>): LinkedHashMap<String, String> {
            if (!rangeHeader.isNullOrBlank() && !rangeHeader.equals("bytes=0-", ignoreCase = true)) {
                m["Range"] = rangeHeader
            }
            return m
        }

        val rawModes = ArrayList<Pair<Int, Map<String, String>>>(4)
        if (effRef != null) {
            rawModes.add(0 to withRange(LinkedHashMap<String, String>().apply {
                put("User-Agent", effUa)
                put("Accept", "*/*")
                put("Referer", effRef)
                if (refOrigin != null) put("Origin", refOrigin)
            }))
        }
        if (refOrigin != null) {
            rawModes.add(1 to withRange(LinkedHashMap<String, String>().apply {
                put("User-Agent", effUa)
                put("Accept", "*/*")
                put("Referer", "$refOrigin/")
                put("Origin", refOrigin)
            }))
        }
        rawModes.add(2 to withRange(LinkedHashMap<String, String>().apply {
            put("User-Agent", effUa)
            put("Accept", "*/*")
        }))
        if (targetOrigin != null) {
            rawModes.add(3 to withRange(LinkedHashMap<String, String>().apply {
                put("User-Agent", effUa)
                put("Accept", "*/*")
                put("Referer", "$targetOrigin/")
            }))
        }

        val preferredMode = if (urlHost.isNotBlank()) hostWinningMode[urlHost] else null
        val orderedModes = if (preferredMode != null) {
            rawModes.sortedBy { if (it.first == preferredMode) 0 else 1 }
        } else {
            rawModes
        }

        var lastResp: okhttp3.Response? = null
        var lastErr = ""
        val retryableCodes = setOf(400, 401, 403, 406, 412, 429)
        val seenHdrMaps = HashSet<Map<String, String>>()

        for ((modeId, hdrSet) in orderedModes) {
            if (!seenHdrMaps.add(hdrSet)) continue
            for (client in activeClients) {
                lastResp?.close()
                lastResp = null
                val callRes = runCatching {
                    val rb = Request.Builder().url(url)
                    if (method == "HEAD") rb.head() else rb.get()
                    hdrSet.forEach { (k, v) -> if (v.isNotBlank()) rb.header(k, v) }
                    client.newCall(rb.build()).execute()
                }
                val resp = callRes.getOrNull()
                if (resp != null) {
                    if (resp.code in 200..399) {
                        if (urlHost.isNotBlank()) hostWinningMode[urlHost] = modeId
                        return resp
                    }
                    lastResp = resp
                    if (resp.code !in retryableCodes) break
                } else {
                    lastErr = callRes.exceptionOrNull()?.let { "${it.javaClass.simpleName}:${it.message}" }.orEmpty()
                }
            }
            if (lastResp != null && lastResp.code !in retryableCodes) break
        }
        if (lastResp == null && lastErr.isNotBlank()) {
            logProxyFail("NET", 0, url, lastErr.take(80))
        }
        return lastResp
    }

    private fun handleClient(socket: Socket) {
        var upstream: okhttp3.Response? = null
        try {
            socket.soTimeout = 30_000
            val reader = BufferedReader(InputStreamReader(socket.getInputStream(), Charsets.UTF_8))
            val reqLine = reader.readLine() ?: return
            var reqRange: String? = null
            var hLines = 0
            while (hLines < 64) {
                val line = reader.readLine() ?: break
                if (line.isEmpty()) break
                if (line.startsWith("Range:", ignoreCase = true)) {
                    reqRange = line.substringAfter(':').trim().takeIf { it.isNotBlank() }
                }
                hLines++
            }

            val parts = reqLine.split(" ")
            val method = parts.getOrNull(0)?.uppercase() ?: "GET"
            val raw = parts.getOrNull(1) ?: return
            val out = socket.getOutputStream()

            val p = params(raw)
            val target = p["u"]?.takeIf { it.startsWith("http") } ?: run {
                out.write("HTTP/1.1 404 Not Found\r\nContent-Length: 0\r\nConnection: close\r\n\r\n".toByteArray(Charsets.US_ASCII))
                out.flush()
                return
            }
            val ref = p["r"]?.takeIf { it.startsWith("http") } ?: defaultReferer
            val origin = p["o"]?.takeIf { it.startsWith("http") } ?: vaOriginOfUrl(target)
            val tokenName = p["tn"]?.ifBlank { "token" } ?: "token"
            val tokenValue = p["tk"].orEmpty()
            val isRawBin = p["raw"] == "1"
            val isLikelyM3u8 = raw.startsWith("/p.m3u8")

            if (isLikelyM3u8) {
                val cached = synchronized(playlistCache) { playlistCache[target] }
                if (cached != null && System.currentTimeMillis() - cached.ts < cached.ttlMs) {
                    val txt = String(cached.bytes, Charsets.UTF_8)
                    val rewritten = rewriteM3u8(txt, cached.finalUrl, origin, tokenName, tokenValue, ref)
                    val bytes = rewritten.toByteArray(Charsets.UTF_8)
                    val header = "HTTP/1.1 200 OK\r\n" +
                        "Content-Type: application/vnd.apple.mpegurl; charset=utf-8\r\n" +
                        "Content-Length: ${bytes.size}\r\n" +
                        "Access-Control-Allow-Origin: *\r\n" +
                        "Cache-Control: no-store\r\n" +
                        "Connection: close\r\n\r\n"
                    out.write(header.toByteArray(Charsets.US_ASCII))
                    if (method != "HEAD") out.write(bytes)
                    out.flush()
                    return
                }
            }

            val photoCut = if (isRawBin || isLikelyM3u8) 0 else vaCalcStaticpPhotoBytes(target)
            val parsedRange = if (photoCut > 0) parseRangeHeader(reqRange) else null
            val effMethod = if (method == "HEAD" && !isLikelyM3u8 && photoCut == 0) "HEAD" else "GET"
            val effRange = when {
                isLikelyM3u8 -> null
                photoCut > 0 && parsedRange != null -> {
                    val adjStart = parsedRange.first + photoCut.toLong()
                    val adjEnd = parsedRange.second?.let { it + photoCut.toLong() }
                    if (adjEnd != null) "bytes=$adjStart-$adjEnd" else "bytes=$adjStart-"
                }
                photoCut > 0 -> null
                else -> reqRange
            }

            upstream = executeUpstream(target, ref, effMethod, effRange)
            if (upstream == null) {
                out.write("HTTP/1.1 502 Bad Gateway\r\nContent-Length: 0\r\nConnection: close\r\n\r\n".toByteArray(Charsets.US_ASCII))
                out.flush()
                return
            }

            val rCode = upstream.code
            val rCt = upstream.header("Content-Type") ?: "application/octet-stream"
            val rFinalUrl = upstream.request.url.toString()
            val rContentLen = upstream.header("Content-Length")?.toLongOrNull() ?: -1L
            val rContentRange = upstream.header("Content-Range")
            val rAcceptRanges = upstream.header("Accept-Ranges")

            if (rCode >= 400) {
                logProxyFail("UPSTREAM", rCode, rFinalUrl)
                out.write("HTTP/1.1 $rCode Error\r\nContent-Length: 0\r\nConnection: close\r\n\r\n".toByteArray(Charsets.US_ASCII))
                out.flush()
                return
            }

            val isTextOrManifestCt = rCt.contains("mpegurl", true) || rCt.contains("text/", true)

            if (photoCut > 0 && !isTextOrManifestCt) {
                val rawBytes = upstream.body?.bytes() ?: ByteArray(0)
                if (rawBytes.isEmpty()) {
                    logProxyFail("EMPTY_SEG", 502, rFinalUrl)
                    out.write("HTTP/1.1 502 Empty Body\r\nContent-Length: 0\r\nConnection: close\r\n\r\n".toByteArray(Charsets.US_ASCII))
                    out.flush()
                    return
                }

                val data: ByteArray
                var respStatus = "HTTP/1.1 200 OK"
                var extraRangeHdr = ""

                if (parsedRange != null && rCode == 206) {
                    data = rawBytes
                    val crMatch = Regex("""bytes\s+(\d+)-(\d+)/(\d+|\*)""", RegexOption.IGNORE_CASE)
                        .find(rContentRange.orEmpty())
                    if (crMatch != null) {
                        val s = (crMatch.groupValues[1].toLong() - photoCut).coerceAtLeast(0L)
                        val e = (crMatch.groupValues[2].toLong() - photoCut).coerceAtLeast(s)
                        val totStr = crMatch.groupValues[3]
                        val adjTot = totStr.toLongOrNull()?.let { (it - photoCut).coerceAtLeast(e + 1).toString() } ?: "*"
                        respStatus = "HTTP/1.1 206 Partial Content"
                        extraRangeHdr = "Content-Range: bytes $s-$e/$adjTot\r\n"
                    }
                } else if (parsedRange != null) {
                    val startIdx = (photoCut + parsedRange.first.toInt()).coerceIn(0, rawBytes.size)
                    val endIdx = parsedRange.second?.let { (photoCut + it.toInt() + 1).coerceIn(startIdx, rawBytes.size) } ?: rawBytes.size
                    val strippedTotal = (rawBytes.size - photoCut).coerceAtLeast(0)
                    data = rawBytes.copyOfRange(startIdx, endIdx)
                    if (data.isNotEmpty()) {
                        respStatus = "HTTP/1.1 206 Partial Content"
                        val e = parsedRange.first + data.size - 1
                        extraRangeHdr = "Content-Range: bytes ${parsedRange.first}-$e/$strippedTotal\r\n"
                    }
                } else {
                    data = if (rawBytes.size > photoCut) {
                        rawBytes.copyOfRange(photoCut, rawBytes.size)
                    } else {
                        val off = tsOffset(rawBytes)
                        if (off > 0) rawBytes.copyOfRange(off, rawBytes.size) else rawBytes
                    }
                }

                val hdr = StringBuilder()
                    .append(respStatus).append("\r\n")
                    .append("Content-Type: video/mp2t\r\n")
                    .append("Access-Control-Allow-Origin: *\r\n")
                    .append(extraRangeHdr)
                    .append("Content-Length: ").append(data.size).append("\r\n")
                    .append("Connection: close\r\n\r\n")
                out.write(hdr.toString().toByteArray(Charsets.US_ASCII))
                if (method != "HEAD") out.write(data)
                out.flush()
                return
            }

            val shouldStreamDirect = !isLikelyM3u8 && !isTextOrManifestCt &&
                (rCode == 206 || rContentLen > MAX_STREAM_IN_MEMORY || method == "HEAD" || isRawBin)
            if (shouldStreamDirect) {
                val statusLine = if (rCode == 206) "HTTP/1.1 206 Partial Content" else "HTTP/1.1 200 OK"
                val hdr = StringBuilder()
                hdr.append(statusLine).append("\r\n")
                hdr.append("Content-Type: ").append(rCt).append("\r\n")
                hdr.append("Access-Control-Allow-Origin: *\r\n")
                if (!rAcceptRanges.isNullOrBlank()) hdr.append("Accept-Ranges: ").append(rAcceptRanges).append("\r\n")
                if (!rContentRange.isNullOrBlank()) hdr.append("Content-Range: ").append(rContentRange).append("\r\n")
                if (rContentLen >= 0) hdr.append("Content-Length: ").append(rContentLen).append("\r\n")
                hdr.append("Connection: close\r\n\r\n")
                out.write(hdr.toString().toByteArray(Charsets.US_ASCII))
                if (method != "HEAD") {
                    upstream.body?.byteStream()?.use { bs ->
                        val buf = ByteArray(16_384)
                        while (true) {
                            val n = bs.read(buf)
                            if (n <= 0) break
                            out.write(buf, 0, n)
                        }
                    }
                }
                out.flush()
                return
            }

            val bytes = upstream.body?.bytes() ?: ByteArray(0)
            if (bytes.isEmpty()) {
                logProxyFail("EMPTY", 502, rFinalUrl)
                out.write("HTTP/1.1 502 Empty Body\r\nContent-Length: 0\r\nConnection: close\r\n\r\n".toByteArray(Charsets.US_ASCII))
                out.flush()
                return
            }

            val textHead = stripBomAndLeading(String(bytes, 0, minOf(bytes.size, 256), Charsets.UTF_8))
            val isM3u8Payload = !isRawBin && textHead.startsWith("#EXTM3U")
            if (isM3u8Payload) {
                val txt = String(bytes, Charsets.UTF_8)
                seedPlaylist(target, rFinalUrl, bytes)
                val body = rewriteM3u8(txt, rFinalUrl, origin, tokenName, tokenValue, ref).toByteArray(Charsets.UTF_8)
                val hdr = "HTTP/1.1 200 OK\r\n" +
                    "Content-Type: application/vnd.apple.mpegurl; charset=utf-8\r\n" +
                    "Access-Control-Allow-Origin: *\r\n" +
                    "Cache-Control: no-store\r\n" +
                    "Content-Length: ${body.size}\r\n" +
                    "Connection: close\r\n\r\n"
                out.write(hdr.toByteArray(Charsets.US_ASCII))
                if (method != "HEAD") out.write(body)
                out.flush()
                return
            }

            val off = if (isRawBin) -1 else tsOffset(bytes)
            val data = if (off > 0) bytes.copyOfRange(off, bytes.size) else bytes
            val type = if (off >= 0 && !isMp4Box(bytes)) "video/mp2t" else rCt
            out.write(
                ("HTTP/1.1 200 OK\r\nContent-Type: $type\r\nAccess-Control-Allow-Origin: *\r\nContent-Length: ${data.size}\r\nConnection: close\r\n\r\n")
                    .toByteArray(Charsets.US_ASCII)
            )
            if (method != "HEAD") out.write(data)
            out.flush()
        } catch (_: Throwable) {
        } finally {
            try { upstream?.close() } catch (_: Throwable) { }
            try { socket.close() } catch (_: Throwable) { }
        }
    }

    private fun rewriteChildUrl(
        resolvedUrl: String,
        origin: String,
        tokenName: String,
        tokenValue: String,
        referer: String,
        forcePlaylistRoute: Boolean,
        isRawBin: Boolean = false
    ): String {
        val withTok = if (tokenValue.isNotBlank() && (origin.isBlank() || vaOriginOfUrl(resolvedUrl) == origin)) {
            vaAppendTokenParam(resolvedUrl, tokenName, tokenValue)
        } else {
            resolvedUrl
        }
        val isSubPlaylist = if (isRawBin) false else (forcePlaylistRoute || isPlaylistUrl(resolvedUrl))
        return wrap(
            url = withTok,
            origin = origin,
            tokenName = tokenName,
            tokenValue = tokenValue,
            referer = referer,
            playlist = isSubPlaylist,
            raw = isRawBin
        )
    }

    private fun rewriteM3u8(
        body: String,
        baseUrl: String,
        origin: String,
        tokenName: String,
        tokenValue: String,
        referer: String
    ): String {
        val out = StringBuilder(body.length + 1024)
        val uriAttrRegex = Regex("""URI=["']([^"']+)["']""")
        var nextIsStreamVariant = false
        var nextIsSegment = false

        val lines = body.removePrefix("\uFEFF").replace("\r\n", "\n").split('\n')
        for ((idx, rawLine) in lines.withIndex()) {
            val line = rawLine.trim()
            if (line.isEmpty()) {
                if (idx < lines.lastIndex) out.append('\n')
                continue
            }

            if (line.startsWith("#")) {
                val rewrittenTag = if (line.contains("URI=", ignoreCase = true)) {
                    val isPlaylistTag = line.startsWith("#EXT-X-MEDIA", ignoreCase = true) ||
                        line.startsWith("#EXT-X-I-FRAME-STREAM-INF", ignoreCase = true)
                    val isRawBin = line.startsWith("#EXT-X-KEY", ignoreCase = true) ||
                        line.startsWith("#EXT-X-MAP", ignoreCase = true)
                    uriAttrRegex.replace(line) { m ->
                        val resolved = vaResolveHttpUrl(baseUrl, m.groupValues[1])
                        if (resolved != null) {
                            "URI=\"${rewriteChildUrl(resolved, origin, tokenName, tokenValue, referer, isPlaylistTag, isRawBin)}\""
                        } else {
                            m.value
                        }
                    }
                } else {
                    line
                }
                out.append(rewrittenTag)
                if (line.startsWith("#EXT-X-STREAM-INF", ignoreCase = true)) {
                    nextIsStreamVariant = true
                    nextIsSegment = false
                } else if (line.startsWith("#EXTINF", ignoreCase = true)) {
                    nextIsSegment = true
                    nextIsStreamVariant = false
                }
            } else {
                val resolved = vaResolveHttpUrl(baseUrl, line)
                if (resolved != null) {
                    val isSubPl = if (nextIsSegment) isPlaylistUrl(resolved) else (nextIsStreamVariant || isPlaylistUrl(resolved))
                    out.append(rewriteChildUrl(resolved, origin, tokenName, tokenValue, referer, isSubPl, false))
                } else {
                    out.append(line)
                }
                nextIsStreamVariant = false
                nextIsSegment = false
            }

            if (idx < lines.lastIndex) out.append('\n')
        }
        return out.toString()
    }
}

class VidapiProvider : MainAPI() {
    override var mainUrl = "https://vidapi.ru"
    override var name = "Vidapi"
    override var lang = "en"
    override val hasMainPage = true
    override val hasDownloadSupport = true
    override val supportedTypes = setOf(TvType.Movie, TvType.TvSeries)

    override val mainPage = mainPageOf(
        "/trending/all/day" to "Trending Today",
        "/movie/popular" to "Popular Movies",
        "/movie/now_playing" to "Now Playing",
        "/tv/popular" to "Popular TV Shows",
        "/tv/top_rated" to "Top Rated TV Shows"
    )

    private val tmdbHosts = listOf(
        VA_TMDB_BASE_URL,
        "https://api.tmdb.org/3",
        "https://api.themoviedb.org/3"
    )

    private val userAgent =
        "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 " +
            "(KHTML, like Gecko) Chrome/137.0.0.0 Safari/537.36"

    private val imdbCache = ConcurrentHashMap<Int, String>()

    private val httpClient: OkHttpClient by lazy {
        app.baseClient.newBuilder()
            .connectTimeout(10, TimeUnit.SECONDS)
            .readTimeout(15, TimeUnit.SECONDS)
            .callTimeout(20, TimeUnit.SECONDS)
            .followRedirects(true)
            .followSslRedirects(true)
            .build()
    }

    // Chặn toàn bộ tracker / popunder / anti-devtools để WebView load player sạch và không bị redirect
    private val blockedWebViewDomains = listOf(
        "disable-devtool",
        "histats.com",
        "static.cloudflareinsights.com",
        "vinnyvower.cfd",
        "cyaninrepastspepla.cfd",
        "7zew4rv5fvpp4f.cfd",
        "lameterabraum.click",
        "mks98.com",
        "s8ey.com",
        "rtmark.net",
        "dtscout.com",
        "tynt.com",
        "crwdcntrl.net",
        "onaudience.com",
        "mrktmtrcs.net",
        "steamstatic.com",
        "acscdn.com",
        "rapidadexchange.com",
        "usrpubtrck.com",
        "googletagmanager.com",
        "google-analytics.com",
        "doubleclick.net",
        "googlesyndication.com",
        "googleadservices.com",
        "popads.net",
        "onclickads.net",
        "propellerads.com",
        "popcash.net",
        "adsterra.com",
        "adcash.com",
        "effectivecpmnetwork.com"
    )

    private val allowedNavHosts = listOf(
        "vidapi.ru",
        "vaplayer.ru",
        "stellarconductornexus.com",
        "challenges.cloudflare.com"
    )

    private fun imageUrl(path: String?, size: String = "w500"): String? {
        if (path.isNullOrBlank() || path == "null") return null
        return "https://wsrv.nl/?url=image.tmdb.org/t/p/$size$path"
    }

    private suspend fun tmdbGet(path: String): JSONObject {
        var lastError: Exception? = null
        val separator = if (path.contains("?")) "&" else "?"

        for (host in tmdbHosts) {
            try {
                val response = app.get(
                    "$host$path${separator}api_key=$VA_TMDB_API_KEY",
                    headers = mapOf("User-Agent" to userAgent),
                    timeout = 10L
                )

                if (response.code == 200) {
                    val body = response.text
                    if (body.trimStart().startsWith("{")) return JSONObject(body)
                }

                lastError = IllegalStateException("TMDB HTTP ${response.code}: $host")
            } catch (e: Exception) {
                rethrowIfCancellationVa(e)
                lastError = e
            }
        }

        throw lastError ?: IllegalStateException("TMDB request failed")
    }

    private fun searchResponse(
        item: JSONObject,
        forcedType: String? = null
    ): SearchResponse? {
        val type = forcedType ?: item.optString("media_type")
        if (type != "movie" && type != "tv") return null

        val id = item.optInt("id", 0)
        if (id <= 0) return null

        val title = if (type == "movie") {
            item.optString("title", item.optString("original_title"))
        } else {
            item.optString("name", item.optString("original_name"))
        }.trim()

        if (title.isBlank()) return null

        return newMovieSearchResponse(
            title,
            vidapiDetailUrl(type, id),
            if (type == "tv") TvType.TvSeries else TvType.Movie
        ) {
            posterUrl = imageUrl(item.optString("poster_path"))
        }
    }

    override suspend fun getMainPage(
        page: Int,
        request: MainPageRequest
    ): HomePageResponse {
        return try {
            val json = tmdbGet("${request.data}?page=$page")
            val results = json.optJSONArray("results")
                ?: return newHomePageResponse(request.name, emptyList(), hasNext = false)

            val fallbackType = when {
                request.data.startsWith("/movie") -> "movie"
                request.data.startsWith("/tv") -> "tv"
                else -> null
            }

            val items = ArrayList<SearchResponse>()
            for (i in 0 until results.length()) {
                val item = results.optJSONObject(i) ?: continue
                searchResponse(item, fallbackType)?.let(items::add)
            }

            newHomePageResponse(
                request.name,
                items.distinctBy { it.url },
                hasNext = page < json.optInt("total_pages", 1)
            )
        } catch (e: Exception) {
            rethrowIfCancellationVa(e)
            ClipboardLogger.logAndCopy("getMainPage", e.stackTraceToString())
            newHomePageResponse(request.name, emptyList(), hasNext = false)
        }
    }

    override suspend fun search(query: String): List<SearchResponse> {
        return try {
            val encoded = URLEncoder.encode(query, "UTF-8")
            val json = tmdbGet("/search/multi?query=$encoded")
            val results = json.optJSONArray("results") ?: return emptyList()

            val output = ArrayList<SearchResponse>()
            for (i in 0 until results.length()) {
                val item = results.optJSONObject(i) ?: continue
                searchResponse(item)?.let(output::add)
            }

            output.distinctBy { it.url }
        } catch (e: Exception) {
            rethrowIfCancellationVa(e)
            ClipboardLogger.logAndCopy("search", e.stackTraceToString())
            emptyList()
        }
    }

    override suspend fun load(url: String): LoadResponse? {
        val ref = parseVidapiRef(url) ?: run {
            ClipboardLogger.logAndCopy("load", "Invalid provider URL/data: $url")
            return null
        }

        return try {
            val json = tmdbGet("/${ref.type}/${ref.id}?append_to_response=external_ids")
            if (json.has("status_code")) {
                throw IllegalStateException(json.optString("status_message"))
            }

            val imdbId = json.optString("imdb_id", "").ifBlank {
                json.optJSONObject("external_ids")?.optString("imdb_id", "") ?: ""
            }
            if (imdbId.startsWith("tt")) {
                imdbCache[ref.id] = imdbId
            }

            val title = if (ref.type == "movie") {
                json.optString("title", json.optString("original_title"))
            } else {
                json.optString("name", json.optString("original_name"))
            }.ifBlank { "Unknown title" }

            val overview = json.optString("overview").takeIf { it.isNotBlank() }
            val poster = imageUrl(json.optString("poster_path"))
            val date = if (ref.type == "movie") {
                json.optString("release_date")
            } else {
                json.optString("first_air_date")
            }
            val year = date.take(4).toIntOrNull()
            val canonicalUrl = vidapiDetailUrl(ref.type, ref.id)

            if (ref.type == "movie") {
                newMovieLoadResponse(
                    title,
                    canonicalUrl,
                    TvType.Movie,
                    "vidapi:movie:${ref.id}"
                ) {
                    posterUrl = poster
                    plot = overview
                    this.year = year
                }
            } else {
                val episodes = ArrayList<Episode>()
                val seasonCount = json.optInt("number_of_seasons", 0)

                for (seasonNumber in 1..seasonCount) {
                    try {
                        val seasonJson = tmdbGet("/tv/${ref.id}/season/$seasonNumber")
                        val episodeArray = seasonJson.optJSONArray("episodes") ?: continue

                        for (i in 0 until episodeArray.length()) {
                            val episodeJson = episodeArray.optJSONObject(i) ?: continue
                            val season = episodeJson.optInt("season_number", seasonNumber)
                            val episode = episodeJson.optInt("episode_number", i + 1)
                            val episodeName = episodeJson.optString("name")
                                .ifBlank { "Episode $episode" }

                            episodes.add(
                                newEpisode("vidapi:tv:${ref.id}:$season:$episode") {
                                    name = episodeName
                                    this.season = season
                                    this.episode = episode
                                    description = episodeJson.optString("overview")
                                        .takeIf { it.isNotBlank() }
                                    posterUrl = imageUrl(
                                        episodeJson.optString("still_path"),
                                        "w500"
                                    )
                                }
                            )
                        }
                    } catch (e: Exception) {
                        rethrowIfCancellationVa(e)
                        ClipboardLogger.logAndCopy(
                            "Season $seasonNumber",
                            e.message ?: "Unable to load season"
                        )
                    }
                }

                newTvSeriesLoadResponse(
                    title,
                    canonicalUrl,
                    TvType.TvSeries,
                    episodes
                ) {
                    posterUrl = poster
                    plot = overview
                    this.year = year
                }
            }
        } catch (e: Exception) {
            rethrowIfCancellationVa(e)
            ClipboardLogger.logAndCopy("load detail", e.stackTraceToString())
            null
        }
    }

    // =========================================================================
    // Subtitles (Vidapi default_subs + OpenSubtitles REST & Stremio V3)
    // =========================================================================

    private fun appendSubExtFragment(url: String, formatHint: String = "srt"): String {
        val lower = url.lowercase()
        if (lower.contains(".srt") || lower.contains(".vtt") || lower.contains(".ass")) {
            return url
        }
        val cleanExt = if (formatHint.equals("vtt", ignoreCase = true) || formatHint.equals("webvtt", ignoreCase = true)) {
            "vtt"
        } else {
            "srt"
        }
        return "$url#file.$cleanExt"
    }

    private suspend fun loadOpenSubtitles(
        ref: VaMediaRef,
        imdbId: String,
        subtitleCallback: (SubtitleFile) -> Unit,
        seenSubs: HashSet<String>
    ): Int {
        if (imdbId.isBlank()) return 0
        var added = 0
        val cleanId = imdbId.removePrefix("tt").trimStart('0').ifEmpty { imdbId.removePrefix("tt") }
        val osHeaders = mapOf(
            "User-Agent" to "trailers.to-UA",
            "X-User-Agent" to "trailers.to-UA"
        )

        val candidates = mutableListOf<Triple<String, String, String>>() // langLabel, release, url

        for ((langCode, langLabel) in listOf("vie" to "Vietnamese", "eng" to "English")) {
            runCatching {
                val url = if (ref.type == "tv" && ref.season != null && ref.episode != null) {
                    "https://rest.opensubtitles.org/search/episode-${ref.episode}/imdbid-$cleanId/season-${ref.season}/sublanguageid-$langCode"
                } else {
                    "https://rest.opensubtitles.org/search/imdbid-$cleanId/sublanguageid-$langCode"
                }
                val res = app.get(url, headers = osHeaders, timeout = 8L).text.trim()
                if (!res.startsWith("[")) return@runCatching
                val arr = JSONArray(res)
                val items = (0 until arr.length()).mapNotNull { arr.optJSONObject(it) }
                    .sortedBy { obj ->
                        when (obj.optString("SubFormat", "").lowercase()) {
                            "srt", "vtt" -> 0
                            else -> 1
                        }
                    }
                for (item in items.take(5)) {
                    val rawLink = item.optString("SubDownloadLink", "").trim()
                    if (!rawLink.startsWith("http")) continue
                    val direct = rawLink
                        .replace("/filead/", "/subencoding-utf8/filead/")
                        .replace("/file/", "/subencoding-utf8/file/")
                        .removeSuffix(".gz")
                    val fmt = item.optString("SubFormat", "srt")
                    val rel = item.optString("MovieReleaseName", "").trim().take(28)
                    val lName = item.optString("LanguageName", langLabel).trim()
                    candidates.add(Triple(lName, rel, appendSubExtFragment(direct, fmt)))
                }
            }.onFailure { rethrowIfCancellationVa(it) }
        }

        runCatching {
            val stremioUrl = if (ref.type == "tv" && ref.season != null && ref.episode != null) {
                "https://opensubtitles-v3.strem.io/subtitles/series/$imdbId:${ref.season}:${ref.episode}.json"
            } else {
                "https://opensubtitles-v3.strem.io/subtitles/movie/$imdbId.json"
            }
            val body = app.get(stremioUrl, headers = mapOf("User-Agent" to userAgent), timeout = 8L).text.trim()
            if (!body.startsWith("{")) return@runCatching
            val arr = JSONObject(body).optJSONArray("subtitles") ?: return@runCatching
            var viCount = 0
            var enCount = 0
            for (i in 0 until arr.length()) {
                val o = arr.optJSONObject(i) ?: continue
                val subUrl = o.optString("url", "").trim()
                if (!subUrl.startsWith("http")) continue
                val l = o.optString("lang", "").lowercase()
                val rel = o.optString("releaseGroup", "").trim().take(28)
                when {
                    (l == "vie" || l == "vi") && viCount < 4 -> {
                        candidates.add(Triple("Vietnamese", rel, appendSubExtFragment(subUrl, "srt")))
                        viCount++
                    }
                    (l == "eng" || l == "en") && enCount < 4 -> {
                        candidates.add(Triple("English", rel, appendSubExtFragment(subUrl, "srt")))
                        enCount++
                    }
                }
            }
        }.onFailure { rethrowIfCancellationVa(it) }

        for ((langLbl, rel, url) in candidates) {
            if (!seenSubs.add(url)) continue
            val label = if (rel.isNotBlank()) "$langLbl (OpenSubtitles: $rel)" else "$langLbl (OpenSubtitles)"
            subtitleCallback.invoke(SubtitleFile(label, url))
            added++
        }
        return added
    }

    // =========================================================================
    // Attached Off-Screen WebView Sniffer for VidAPI / VAPlayer / embed_player_va
    // =========================================================================

    private data class VaSniffResult(
        val capturedStreams: List<String>,
        val apiStreamUrls: List<String>,
        val apiToken: String,
        val playerPageUrl: String,
        val capturedSubs: List<String>,
        val observedRequests: List<String>,
        val networkErrors: List<String>
    )

    @SuppressLint("SetJavaScriptEnabled")
    private suspend fun sniffVidapiPlayer(
        embedPageUrl: String,
        initialReferer: String,
        timeoutMs: Long = 38_000L
    ): VaSniffResult {
        return suspendCoroutine { continuation ->
            val activity = try {
                CommonActivity.activity
            } catch (_: Throwable) {
                null
            }
            val appCtx = activity?.applicationContext ?: activity ?: runCatching {
                val at = Class.forName("android.app.ActivityThread")
                at.getMethod("currentApplication").invoke(null) as? Context
            }.getOrNull()

            if (appCtx == null) {
                ClipboardLogger.logAndCopy("WebView Sniff", "Skipped: Context is null")
                continuation.resume(
                    VaSniffResult(emptyList(), emptyList(), "", "", emptyList(), emptyList(), emptyList())
                )
                return@suspendCoroutine
            }

            val mainHandler = Handler(Looper.getMainLooper())
            mainHandler.post {
                val webView = try {
                    WebView(appCtx)
                } catch (e: Exception) {
                    ClipboardLogger.logAndCopy("WebView Sniff", "Creation failed: ${e.message}")
                    continuation.resume(
                        VaSniffResult(emptyList(), emptyList(), "", "", emptyList(), emptyList(), emptyList())
                    )
                    return@post
                }

                var finished = false
                var graceScheduled = false
                val w = 1080
                val h = 1920

                val capturedStreams = linkedSetOf<String>()
                val capturedSubs = linkedSetOf<String>()
                val observedRequests = linkedSetOf<String>()
                val networkErrors = linkedSetOf<String>()
                var interceptedApiToken = ""
                var interceptedPlayerUrl = ""

                val directStreamRegex = Regex(
                    """(?i)(/pl(?:[cia]|ac|ai|p)?/[A-Za-z0-9_-]{30,}(?:/master\.m3u8|/[0-9a-f]{32})?(?:$|[?#])|\.m3u8(?:$|[?#])|\.mpd(?:$|[?#])|\.mp4(?:$|[?#])|\.mkv(?:$|[?#])|\.webm(?:$|[?#])|master\.txt|playManifest)"""
                )
                val assetIgnoreRegex = Regex(
                    """(?i)(\.(?:css|js|png|jpe?g|gif|svg|ico|woff2?|ttf|wasm|ts|m4s)(?:$|[?#])|/generate\.php|/generate_cast\.php|/api\.php|/wasm\.php|/at_beacon\.php|/verify\.php|/cdn-cgi/)"""
                )
                val subRegex = Regex("""(?i)\.(?:vtt|srt)(?:$|[?#])""")

                var timeoutTask: Runnable? = null
                var graceTask: Runnable? = null
                var pollTask: Runnable? = null

                fun readHookState(onReady: (List<String>, String, List<String>) -> Unit) {
                    val js = """
                        (function(){
                            try{
                                var d = window.__vaCapture || {};
                                var cfg = window.CONFIG || {};
                                var v = document.querySelector('video');
                                var srcs = [];
                                if (v) {
                                    if (v.src && /^https?:/i.test(v.src)) srcs.push(v.src);
                                    if (v.currentSrc && /^https?:/i.test(v.currentSrc)) srcs.push(v.currentSrc);
                                    Array.prototype.slice.call(v.querySelectorAll('source')).forEach(function(s){
                                        if (s.src && /^https?:/i.test(s.src)) srcs.push(s.src);
                                    });
                                }
                                return JSON.stringify({
                                    streams: d.streams || [],
                                    token: (cfg.apiToken || d.token || ''),
                                    domSrcs: srcs
                                });
                            }catch(e){
                                return '{"streams":[],"token":"","domSrcs":[]}';
                            }
                        })();
                    """.trimIndent()
                    try {
                        webView.evaluateJavascript(js) { raw ->
                            val decoded = runCatching {
                                val str = org.json.JSONTokener(raw ?: "\"{}\"").nextValue() as? String ?: "{}"
                                JSONObject(str)
                            }.getOrNull()
                            val streams = mutableListOf<String>()
                            val domSrcs = mutableListOf<String>()
                            var tok = ""
                            if (decoded != null) {
                                tok = decoded.optString("token", "").trim()
                                val arr = decoded.optJSONArray("streams")
                                if (arr != null) {
                                    for (i in 0 until arr.length()) {
                                        arr.optString(i, "").trim().takeIf { it.startsWith("http") }?.let(streams::add)
                                    }
                                }
                                val dArr = decoded.optJSONArray("domSrcs")
                                if (dArr != null) {
                                    for (i in 0 until dArr.length()) {
                                        dArr.optString(i, "").trim().takeIf { it.startsWith("http") }?.let(domSrcs::add)
                                    }
                                }
                            }
                            onReady(streams, tok, domSrcs)
                        }
                    } catch (_: Exception) {
                        onReady(emptyList(), "", emptyList())
                    }
                }

                fun completeWithState(apiStreams: List<String>, jsApiToken: String, domSrcs: List<String>) {
                    if (finished) return
                    finished = true
                    timeoutTask?.let(mainHandler::removeCallbacks)
                    graceTask?.let(mainHandler::removeCallbacks)
                    pollTask?.let(mainHandler::removeCallbacks)

                    val streamList = synchronized(capturedStreams) {
                        val combined = linkedSetOf<String>()
                        combined.addAll(capturedStreams)
                        combined.addAll(domSrcs)
                        combined.toList()
                    }
                    val subList = synchronized(capturedSubs) { capturedSubs.toList() }
                    val reqList = synchronized(observedRequests) { observedRequests.toList() }
                    val errList = synchronized(networkErrors) { networkErrors.toList() }
                    val bestApiToken = interceptedApiToken.ifBlank { jsApiToken }

                    try {
                        webView.stopLoading()
                        (webView.parent as? ViewGroup)?.removeView(webView)
                        webView.destroy()
                    } catch (_: Exception) { }

                    continuation.resume(
                        VaSniffResult(
                            capturedStreams = streamList,
                            apiStreamUrls = apiStreams,
                            apiToken = bestApiToken,
                            playerPageUrl = interceptedPlayerUrl,
                            capturedSubs = subList,
                            observedRequests = reqList,
                            networkErrors = errList
                        )
                    )
                }

                fun finishSoon() {
                    if (finished) return
                    readHookState { apiStreams, apiToken, domSrcs ->
                        completeWithState(apiStreams, apiToken, domSrcs)
                    }
                }

                fun scheduleGraceFinish(delayMs: Long = 1600L) {
                    if (finished || graceScheduled) return
                    graceScheduled = true
                    graceTask = Runnable { finishSoon() }
                    mainHandler.postDelayed(graceTask!!, delayMs)
                }

                val hookScript = """
                    (function(){
                        try { window.open = function(){ return {closed:false,focus:function(){},close:function(){},blur:function(){}}; }; } catch(e) {}
                        if (!window.__vaCapture) {
                            window.__vaCapture = { streams: [], token: '' };
                        }
                        function pushStream(u) {
                            if (typeof u === 'string' && /^https?:/i.test(u) && window.__vaCapture.streams.indexOf(u) === -1) {
                                window.__vaCapture.streams.push(u);
                            }
                        }
                        function wrapVaFetch(orig) {
                            if (typeof orig !== 'function' || orig.__vaWrapped) return orig;
                            var w = function(url, opts) {
                                return orig.apply(this, arguments).then(function(res){
                                    try {
                                        if (res && res.data && Array.isArray(res.data.stream_urls)) {
                                            res.data.stream_urls.forEach(pushStream);
                                        }
                                        if (window.CONFIG && window.CONFIG.apiToken) {
                                            window.__vaCapture.token = window.CONFIG.apiToken;
                                        }
                                    } catch(e) {}
                                    return res;
                                });
                            };
                            w.__vaWrapped = true;
                            return w;
                        }
                        if (!window.__vaHooked) {
                            window.__vaHooked = true;
                            if (typeof window.vaFetchJSON === 'function') {
                                window.vaFetchJSON = wrapVaFetch(window.vaFetchJSON);
                            } else {
                                try {
                                    var _vaFn = undefined;
                                    Object.defineProperty(window, 'vaFetchJSON', {
                                        configurable: true,
                                        get: function() { return _vaFn; },
                                        set: function(fn) { _vaFn = wrapVaFetch(fn); }
                                    });
                                } catch(e) {}
                            }
                            if (typeof window.fetch === 'function' && !window.fetch.__vaFetchWrapped) {
                                var origFetch = window.fetch;
                                var wrappedFetch = function(input, init) {
                                    try {
                                        var reqUrl = (typeof input === 'string') ? input : (input && input.url ? input.url : '');
                                        if (/\/pl(?:[cia]|ac|ai|p)?\/[A-Za-z0-9_-]{30,}/i.test(reqUrl)) {
                                            pushStream(reqUrl);
                                        }
                                    } catch(e) {}
                                    return origFetch.apply(this, arguments);
                                };
                                wrappedFetch.__vaFetchWrapped = true;
                                window.fetch = wrappedFetch;
                            }
                        } else if (typeof window.vaFetchJSON === 'function' && !window.vaFetchJSON.__vaWrapped) {
                            window.vaFetchJSON = wrapVaFetch(window.vaFetchJSON);
                        }
                    })();
                """.trimIndent()

                pollTask = object : Runnable {
                    override fun run() {
                        if (finished) return
                        try {
                            webView.evaluateJavascript(hookScript, null)
                        } catch (_: Exception) { }
                        readHookState { apiStreams, _, domSrcs ->
                            if (!finished) {
                                val hasAny = synchronized(capturedStreams) { capturedStreams.isNotEmpty() } ||
                                    apiStreams.isNotEmpty() || domSrcs.isNotEmpty()
                                if (hasAny) {
                                    scheduleGraceFinish(1800L)
                                } else {
                                    mainHandler.postDelayed(this, 800L)
                                }
                            }
                        }
                    }
                }

                timeoutTask = Runnable { finishSoon() }

                try {
                    CookieManager.getInstance().setAcceptCookie(true)
                    CookieManager.getInstance().setAcceptThirdPartyCookies(webView, true)

                    webView.settings.apply {
                        javaScriptEnabled = true
                        domStorageEnabled = true
                        databaseEnabled = true
                        mediaPlaybackRequiresUserGesture = false
                        javaScriptCanOpenWindowsAutomatically = false
                        setSupportMultipleWindows(false)
                        userAgentString = userAgent
                        mixedContentMode = WebSettings.MIXED_CONTENT_ALWAYS_ALLOW
                    }

                    webView.webChromeClient = object : WebChromeClient() {
                        override fun onCreateWindow(
                            view: WebView?,
                            isDialog: Boolean,
                            isUserGesture: Boolean,
                            resultMsg: android.os.Message?
                        ): Boolean = false

                        override fun onConsoleMessage(cm: ConsoleMessage?): Boolean = true
                    }

                    webView.webViewClient = object : WebViewClient() {
                        override fun shouldOverrideUrlLoading(
                            view: WebView?,
                            request: WebResourceRequest?
                        ): Boolean {
                            val u = request?.url?.toString() ?: return false
                            val host = runCatching { URI(u).host?.lowercase().orEmpty() }.getOrDefault("")
                            if (request.isForMainFrame && host.isNotBlank() &&
                                allowedNavHosts.none { host == it || host.endsWith(".$it") }
                            ) {
                                return true
                            }
                            return false
                        }

                        override fun shouldInterceptRequest(
                            view: WebView?,
                            request: WebResourceRequest?
                        ): WebResourceResponse? {
                            val u = request?.url?.toString() ?: return null
                            if (!u.startsWith("http://") && !u.startsWith("https://")) return null

                            if (blockedWebViewDomains.any { u.contains(it, ignoreCase = true) }) {
                                return WebResourceResponse("text/plain", "utf-8", ByteArrayInputStream(ByteArray(0)))
                            }

                            if (u.contains("/embed_player", ignoreCase = true) && !u.contains("/assets/", ignoreCase = true)) {
                                if (interceptedPlayerUrl.isBlank()) {
                                    interceptedPlayerUrl = u
                                }
                            }

                            if (u.contains("api_token=", ignoreCase = true)) {
                                val tok = vaExtractQueryParam(u, "api_token")
                                if (!tok.isNullOrBlank()) {
                                    interceptedApiToken = tok
                                }
                            }

                            val isMedia = !assetIgnoreRegex.containsMatchIn(u) && directStreamRegex.containsMatchIn(u)
                            if (isMedia || (!u.endsWith(".ts", ignoreCase = true) && !u.contains("/staticp/", ignoreCase = true) && !u.endsWith(".m4s", ignoreCase = true))) {
                                synchronized(observedRequests) {
                                    if (observedRequests.size < 100) {
                                        observedRequests.add("${request?.method ?: "GET"} ${u.take(200)}")
                                    }
                                }
                            }

                            if (subRegex.containsMatchIn(u) &&
                                !u.contains("thumbnails.vtt", ignoreCase = true) &&
                                !u.contains("/thumbs", ignoreCase = true)
                            ) {
                                synchronized(capturedSubs) {
                                    if (capturedSubs.size < 20) capturedSubs.add(u)
                                }
                            }

                            if (isMedia) {
                                synchronized(capturedStreams) {
                                    if (capturedStreams.size < 20) capturedStreams.add(u)
                                }
                                mainHandler.post { scheduleGraceFinish(1600L) }
                            }
                            return null
                        }

                        override fun onPageStarted(view: WebView?, url: String?, favicon: android.graphics.Bitmap?) {
                            super.onPageStarted(view, url, favicon)
                            try {
                                webView.evaluateJavascript(hookScript, null)
                            } catch (_: Exception) { }
                        }

                        override fun onPageFinished(view: WebView?, url: String?) {
                            super.onPageFinished(view, url)
                            try {
                                webView.evaluateJavascript(hookScript, null)
                            } catch (_: Exception) { }
                            pollTask?.let { mainHandler.postDelayed(it, 600L) }
                        }

                        override fun onReceivedHttpError(
                            view: WebView?,
                            request: WebResourceRequest?,
                            errorResponse: WebResourceResponse?
                        ) {
                            if (request != null && errorResponse != null) {
                                synchronized(networkErrors) {
                                    if (networkErrors.size < 40) {
                                        networkErrors.add("HTTP ${errorResponse.statusCode} ${request.url.toString().take(180)}")
                                    }
                                }
                            }
                        }

                        override fun onReceivedError(
                            view: WebView?,
                            request: WebResourceRequest?,
                            error: WebResourceError?
                        ) {
                            if (request != null && error != null) {
                                synchronized(networkErrors) {
                                    if (networkErrors.size < 40) {
                                        networkErrors.add("Err ${error.errorCode}: ${error.description} ${request.url.toString().take(150)}")
                                    }
                                }
                            }
                        }
                    }

                    // Attach off-screen with 1080x1920 dimensions so embed + player.min.js run cleanly
                    webView.measure(
                        View.MeasureSpec.makeMeasureSpec(w, View.MeasureSpec.EXACTLY),
                        View.MeasureSpec.makeMeasureSpec(h, View.MeasureSpec.EXACTLY)
                    )
                    webView.layout(0, 0, w, h)
                    webView.translationX = -4000f
                    try {
                        activity?.addContentView(webView, ViewGroup.LayoutParams(w, h))
                    } catch (_: Exception) { }

                    timeoutTask?.let { mainHandler.postDelayed(it, timeoutMs) }
                    webView.loadUrl(
                        embedPageUrl,
                        mapOf(
                            "User-Agent" to userAgent,
                            "Referer" to initialReferer
                        )
                    )
                } catch (e: Exception) {
                    ClipboardLogger.logAndCopy("WebView Err", e.stackTraceToString().take(600))
                    try {
                        (webView.parent as? ViewGroup)?.removeView(webView)
                        webView.destroy()
                    } catch (_: Exception) { }
                    continuation.resume(
                        VaSniffResult(emptyList(), emptyList(), "", "", emptyList(), emptyList(), emptyList())
                    )
                }
            }
        }
    }

    // =========================================================================
    // Stream Token Generation, /pli/ Conversion & ExoPlayer Loopback Proxy
    // =========================================================================

    private fun parseTokenResponse(rawText: String): String {
        val t = rawText.trim()
        if (t.isBlank()) return ""
        if (t.startsWith("{") || t.startsWith("[")) {
            val parsed = runCatching {
                if (t.startsWith("{")) {
                    val j = JSONObject(t)
                    j.optString("token")
                        .ifBlank { j.optString("data") }
                        .ifBlank { j.optString("string") }
                        .ifBlank { j.optString("result") }
                } else {
                    ""
                }
            }.getOrNull()
            if (!parsed.isNullOrBlank()) return parsed.trim()
        }
        return if (t.startsWith("<") || (t.contains("error", ignoreCase = true) && t.length > 180)) "" else t
    }

    private suspend fun fetchHostToken(
        origin: String,
        apiToken: String,
        playerReferer: String,
        tokenCache: MutableMap<String, String>
    ): String {
        if (origin.isBlank()) return ""
        tokenCache[origin]?.let { return it }

        val genUrl = if (apiToken.isNotBlank()) {
            "$origin/generate.php?api_token=${URLEncoder.encode(apiToken, "UTF-8")}"
        } else {
            "$origin/generate.php"
        }

        val resp = runCatching {
            app.get(
                genUrl,
                headers = mapOf(
                    "User-Agent" to userAgent,
                    "Referer" to playerReferer,
                    "Origin" to vaOriginOfUrl(playerReferer),
                    "Accept" to "*/*"
                ),
                timeout = 8L
            )
        }.onFailure { rethrowIfCancellationVa(it) }.getOrNull() ?: return ""

        if (resp.code !in 200..299) return ""
        val tk = parseTokenResponse(resp.text)
        if (tk.isNotBlank()) {
            tokenCache[origin] = tk
        }
        return tk
    }

    private suspend fun probeAndEmitVaStream(
        rawUrl: String,
        serverIndex: Int,
        playerPage: String,
        isCasting: Boolean,
        emittedUrls: HashSet<String>,
        callback: (ExtractorLink) -> Unit
    ): Int {
        val playerOrigin = vaOriginOfUrl(playerPage).ifBlank { VA_DEFAULT_PLAYER_ORIGIN }
        val reqHeaders = mutableMapOf(
            "User-Agent" to userAgent,
            "Accept" to "*/*",
            "Referer" to playerPage,
            "Origin" to playerOrigin
        )
        val cleanHeaders = mapOf(
            "User-Agent" to userAgent,
            "Accept" to "*/*"
        )

        val isMp4 = Regex("""\.(mp4|mkv|webm)(?:$|[?#])""", RegexOption.IGNORE_CASE).containsMatchIn(rawUrl)
        if (isMp4) {
            val probeResp = runCatching {
                app.get(rawUrl, headers = reqHeaders + ("Range" to "bytes=0-1023"), timeout = 10L)
            }.onFailure { rethrowIfCancellationVa(it) }.getOrNull()

            if (probeResp != null && probeResp.code in 200..299) {
                val head = probeResp.text.take(200).trimStart()
                if (!head.startsWith("<!doctype", ignoreCase = true) && !head.startsWith("<html", ignoreCase = true)) {
                    if (emittedUrls.add(rawUrl)) {
                        callback.invoke(
                            newExtractorLink(
                                source = name,
                                name = "Vidapi • Server $serverIndex (MP4)",
                                url = rawUrl,
                                type = ExtractorLinkType.VIDEO
                            ) {
                                this.referer = playerPage
                                this.quality = Qualities.P1080.value
                                this.headers = reqHeaders
                            }
                        )
                        ClipboardLogger.logAndCopy("Live (Server $serverIndex)", "MP4 HTTP ${probeResp.code} -> ${rawUrl.take(150)}")
                        return 1
                    }
                }
            }
            return 0
        }

        // 1. For static /pl/<P>, try native /pli/<P> (carries tokens inside child playlists)
        var targetPlaylistUrl = rawUrl
        val plMatch = VA_STATIC_PL_REGEX.find(rawUrl)
        if (plMatch != null && !rawUrl.contains("/pli/", ignoreCase = true) && !rawUrl.contains("/plc/", ignoreCase = true)) {
            val pliUrl = rawUrl.replaceFirst("/pl/", "/pli/", ignoreCase = true)
            val pliResp = runCatching {
                app.get(pliUrl, headers = reqHeaders, timeout = 10L)
            }.onFailure { rethrowIfCancellationVa(it) }.getOrNull()

            if (pliResp != null && pliResp.code in 200..299 && pliResp.text.contains("#EXTM3U")) {
                val childHasToken = pliResp.text.contains("token=") || pliResp.text.contains("cast_token=")
                if (childHasToken) {
                    if (isCasting) {
                        val outUrl = if (pliUrl.contains(".m3u8", ignoreCase = true)) pliUrl else "$pliUrl#file.m3u8"
                        if (emittedUrls.add(outUrl)) {
                            callback.invoke(
                                newExtractorLink(
                                    source = name,
                                    name = "Vidapi • Server $serverIndex (HLS)",
                                    url = outUrl,
                                    type = ExtractorLinkType.M3U8
                                ) {
                                    this.referer = playerPage
                                    this.quality = Qualities.P1080.value
                                    this.headers = reqHeaders
                                }
                            )
                            ClipboardLogger.logAndCopy("Live (Server $serverIndex /pli/)", "HLS HTTP ${pliResp.code} -> ${outUrl.take(150)}")
                            return 1
                        }
                    } else {
                        targetPlaylistUrl = pliUrl
                    }
                }
            }
        }

        // 2. Fetch playlist (retry with clean headers matching fetch credentials:'omit')
        var usedReferer = playerPage
        var resp = runCatching {
            app.get(targetPlaylistUrl, headers = reqHeaders, timeout = 10L)
        }.onFailure { rethrowIfCancellationVa(it) }.getOrNull()

        if (resp == null || resp.code !in 200..299) {
            val retryResp = runCatching {
                app.get(targetPlaylistUrl, headers = cleanHeaders, timeout = 10L)
            }.onFailure { rethrowIfCancellationVa(it) }.getOrNull()
            if (retryResp != null && retryResp.code in 200..299) {
                resp = retryResp
                usedReferer = ""
            }
        }

        if (resp == null) {
            ClipboardLogger.logAndCopy("Dead (Server $serverIndex)", "Request failed -> ${targetPlaylistUrl.take(150)}")
            return 0
        }

        if (resp.code !in 200..299) {
            ClipboardLogger.logAndCopy("Dead (Server $serverIndex)", "HTTP ${resp.code} -> ${targetPlaylistUrl.take(150)}")
            return 0
        }

        val finalUrl = resp.url.toString().ifBlank { targetPlaylistUrl }
        val body = resp.text
        if (body.contains("<MPD", ignoreCase = true) || targetPlaylistUrl.contains(".mpd", ignoreCase = true)) {
            val outUrl = if (targetPlaylistUrl.contains(".mpd", ignoreCase = true)) targetPlaylistUrl else "$targetPlaylistUrl#file.mpd"
            if (emittedUrls.add(outUrl)) {
                callback.invoke(
                    newExtractorLink(
                        source = name,
                        name = "Vidapi • Server $serverIndex (DASH)",
                        url = outUrl,
                        type = ExtractorLinkType.DASH
                    ) {
                        this.referer = playerPage
                        this.quality = Qualities.P1080.value
                        this.headers = reqHeaders
                    }
                )
                ClipboardLogger.logAndCopy("Live (Server $serverIndex)", "DASH HTTP ${resp.code} -> ${outUrl.take(150)}")
                return 1
            }
            return 0
        }

        if (!body.contains("#EXTM3U")) {
            ClipboardLogger.logAndCopy("Dead (Server $serverIndex)", "Non-M3U8 HTTP ${resp.code} -> ${targetPlaylistUrl.take(150)}")
            return 0
        }

        val tok = vaExtractQueryParam(finalUrl, "token") ?: vaExtractQueryParam(targetPlaylistUrl, "token")
        val castTok = vaExtractQueryParam(finalUrl, "cast_token") ?: vaExtractQueryParam(targetPlaylistUrl, "cast_token")
        val tokenName = if (!castTok.isNullOrBlank()) "cast_token" else "token"
        val tokenValue = castTok?.takeIf { it.isNotBlank() } ?: tok.orEmpty()
        val streamOrigin = vaOriginOfUrl(finalUrl).ifBlank { vaOriginOfUrl(targetPlaylistUrl) }
        val isPlp = targetPlaylistUrl.contains("/plp/", ignoreCase = true) ||
            finalUrl.contains("/plp/", ignoreCase = true) ||
            body.contains("/staticp/", ignoreCase = true)

        VaHlsTokenLoopbackProxy.ensureClients(httpClient)
        VaHlsTokenLoopbackProxy.userAgent = userAgent
        VaHlsTokenLoopbackProxy.defaultReferer = playerPage
        val proxyPort = if (!isCasting) VaHlsTokenLoopbackProxy.ensureStarted() else -1

        var localEmitted = 0
        val cleanKey = canonicalVaStreamKey(targetPlaylistUrl)

        if (proxyPort > 0) {
            VaHlsTokenLoopbackProxy.seedPlaylist(targetPlaylistUrl, finalUrl, body.toByteArray(Charsets.UTF_8))

            val hasVariants = body.contains("#EXT-X-STREAM-INF", ignoreCase = true)
            val hasAudioTrack = body.contains("#EXT-X-MEDIA:TYPE=AUDIO", ignoreCase = true)

            if (!hasAudioTrack && hasVariants) {
                val lines = body.replace("\r\n", "\n").lines()
                val variants = ArrayList<Triple<Int?, Int?, String>>(6)
                val seenVarUrls = HashSet<String>()
                for (i in lines.indices) {
                    if (variants.size >= 6) break
                    if (!lines[i].startsWith("#EXT-X-STREAM-INF", ignoreCase = true)) continue
                    val rawUri = lines.drop(i + 1).firstOrNull { it.isNotBlank() && !it.startsWith("#") }?.trim() ?: continue
                    val resolvedVar = vaResolveHttpUrl(finalUrl, rawUri) ?: continue
                    val varWithTok = if (tokenValue.isNotBlank() && vaOriginOfUrl(resolvedVar) == streamOrigin) {
                        vaAppendTokenParam(resolvedVar, tokenName, tokenValue)
                    } else {
                        resolvedVar
                    }
                    if (!seenVarUrls.add(varWithTok)) continue
                    val resMatch = Regex("""RESOLUTION=(\d+)x(\d+)""", RegexOption.IGNORE_CASE).find(lines[i])
                    val w = resMatch?.groupValues?.getOrNull(1)?.toIntOrNull()
                    val h = resMatch?.groupValues?.getOrNull(2)?.toIntOrNull()
                    variants.add(Triple(w, h, varWithTok))
                }

                for ((w, h, varUrl) in variants.sortedByDescending { (it.first ?: 0) * 10_000 + (it.second ?: 0) }) {
                    val (qLabel, qVal) = vaQualityInfoFromResolution(w, h)
                    val proxiedVar = VaHlsTokenLoopbackProxy.wrap(
                        url = varUrl,
                        origin = streamOrigin,
                        tokenName = tokenName,
                        tokenValue = tokenValue,
                        referer = usedReferer,
                        playlist = true
                    )
                    if (emittedUrls.add("$cleanKey#$qLabel") && emittedUrls.add(proxiedVar)) {
                        callback.invoke(
                            newExtractorLink(
                                source = name,
                                name = "Vidapi • Server $serverIndex • $qLabel",
                                url = proxiedVar,
                                type = ExtractorLinkType.M3U8
                            ) {
                                this.referer = ""
                                this.quality = qVal
                                this.headers = emptyMap()
                            }
                        )
                        localEmitted++
                    }
                }
            }

            val proxiedMaster = VaHlsTokenLoopbackProxy.wrap(
                url = targetPlaylistUrl,
                origin = streamOrigin,
                tokenName = tokenName,
                tokenValue = tokenValue,
                referer = usedReferer,
                playlist = true
            )
            if (emittedUrls.add(proxiedMaster)) {
                val masterLabel = if (hasVariants) {
                    "Vidapi • Server $serverIndex • Auto"
                } else {
                    "Vidapi • Server $serverIndex (HLS)"
                }
                callback.invoke(
                    newExtractorLink(
                        source = name,
                        name = masterLabel,
                        url = proxiedMaster,
                        type = ExtractorLinkType.M3U8
                    ) {
                        this.referer = ""
                        this.quality = Qualities.P1080.value
                        this.headers = emptyMap()
                    }
                )
                localEmitted++
            }

            if (localEmitted > 0) {
                val modeTag = if (isPlp) "HLS-PLP-Proxy" else "HLS-Proxy"
                ClipboardLogger.logAndCopy(
                    "Live (Server $serverIndex)",
                    "$modeTag HTTP ${resp.code} (x$localEmitted) -> ${targetPlaylistUrl.take(150)}"
                )
            }
            return localEmitted
        }

        val fallbackUrl = if (targetPlaylistUrl.contains(".m3u8", ignoreCase = true)) {
            targetPlaylistUrl
        } else {
            "$targetPlaylistUrl#file.m3u8"
        }
        if (emittedUrls.add(fallbackUrl)) {
            callback.invoke(
                newExtractorLink(
                    source = name,
                    name = "Vidapi • Server $serverIndex (HLS)",
                    url = fallbackUrl,
                    type = ExtractorLinkType.M3U8
                ) {
                    this.referer = playerPage
                    this.quality = Qualities.P1080.value
                    this.headers = reqHeaders
                }
            )
            ClipboardLogger.logAndCopy("Live (Server $serverIndex)", "HLS HTTP ${resp.code} -> ${fallbackUrl.take(150)}")
            return 1
        }
        return 0
    }

    // =========================================================================
    // loadLinks: Step 1 Metadata/Subtitles API + Step 2 WebView Sniff + Proxy
    // =========================================================================

    override suspend fun loadLinks(
        data: String,
        isCasting: Boolean,
        subtitleCallback: (SubtitleFile) -> Unit,
        callback: (ExtractorLink) -> Unit
    ): Boolean {
        val startMs = SystemClock.elapsedRealtime()
        ClipboardLogger.reset()
        ClipboardLogger.logAndCopy("LoadLinks", "Data: $data (casting=$isCasting)")

        val ref = parseVidapiRef(data) ?: run {
            ClipboardLogger.logAndCopy("Error", "Dữ liệu không hợp lệ: $data")
            return false
        }

        if (ref.type == "tv" && (ref.season == null || ref.episode == null)) {
            ClipboardLogger.logAndCopy("Error", "TV series cần season và episode: $data")
            return false
        }

        var imdbId = imdbCache[ref.id] ?: ""
        if (imdbId.isBlank()) {
            runCatching {
                val json = tmdbGet("/${ref.type}/${ref.id}?append_to_response=external_ids")
                imdbId = json.optString("imdb_id", "").ifBlank {
                    json.optJSONObject("external_ids")?.optString("imdb_id", "") ?: ""
                }
                if (imdbId.startsWith("tt")) {
                    imdbCache[ref.id] = imdbId
                }
            }.onFailure { rethrowIfCancellationVa(it) }
        }

        val seenSubs = HashSet<String>()
        var subCount = 0
        val directApiStreams = ArrayList<String>()

        // Step 1: streamdata.vaplayer.ru/api.php (metadata, imdb_id, default_subs)
        val step1Url = if (ref.type == "tv") {
            "$VA_STREAMDATA_API?tmdb=${ref.id}&type=tv&season=${ref.season}&episode=${ref.episode}"
        } else {
            "$VA_STREAMDATA_API?tmdb=${ref.id}&type=movie"
        }

        runCatching {
            val s1Resp = app.get(
                step1Url,
                headers = mapOf(
                    "User-Agent" to userAgent,
                    "Accept" to "application/json, text/plain, */*",
                    "Referer" to "$VA_DEFAULT_PLAYER_ORIGIN/",
                    "Origin" to VA_DEFAULT_PLAYER_ORIGIN
                ),
                timeout = 10L
            )
            val s1Body = s1Resp.text.trim()
            ClipboardLogger.logAndCopy("Step 1 API", "url=$step1Url\nHTTP ${s1Resp.code}\n${s1Body.take(500)}")
            if (s1Resp.code in 200..299 && s1Body.startsWith("{")) {
                val j = JSONObject(s1Body)
                val dObj = j.optJSONObject("data")
                val metaImdb = dObj?.optString("imdb_id", "").orEmpty()
                if (imdbId.isBlank() && metaImdb.startsWith("tt")) {
                    imdbId = metaImdb
                    imdbCache[ref.id] = imdbId
                }
                val defSubs = j.optJSONArray("default_subs") ?: dObj?.optJSONArray("default_subs")
                if (defSubs != null) {
                    for (i in 0 until defSubs.length()) {
                        val sObj = defSubs.optJSONObject(i) ?: continue
                        val sUrl = vaResolveHttpUrl(step1Url, sObj.optString("url").ifBlank { sObj.optString("file") })
                            ?: continue
                        val sLbl = sObj.optString("label").ifBlank { sObj.optString("lang", "Subtitle") }
                        val normSub = appendSubExtFragment(sUrl, "vtt")
                        if (seenSubs.add(normSub)) {
                            subtitleCallback.invoke(SubtitleFile("Vidapi • $sLbl", normSub))
                            subCount++
                        }
                    }
                }
                val sUrls = dObj?.optJSONArray("stream_urls")
                if (sUrls != null) {
                    for (i in 0 until sUrls.length()) {
                        sUrls.optString(i, "").trim().takeIf { it.startsWith("http") }?.let(directApiStreams::add)
                    }
                }
            }
        }.onFailure {
            rethrowIfCancellationVa(it)
            ClipboardLogger.logAndCopy("Step 1 Err", "${it.javaClass.simpleName}: ${it.message}")
        }

        subCount += loadOpenSubtitles(ref, imdbId, subtitleCallback, seenSubs)
        if (subCount > 0) {
            ClipboardLogger.logAndCopy("Subtitles", "Đã nạp $subCount phụ đề (Vidapi/OpenSubtitles)")
        }

        val embedUrl = if (ref.type == "movie") {
            "$mainUrl/embed/movie/${ref.id}"
        } else {
            "$mainUrl/embed/tv/${ref.id}/${ref.season}/${ref.episode}"
        }

        var emitted = 0
        var totalLinks = 0
        val emittedUrls = HashSet<String>()

        try {
            if (directApiStreams.isNotEmpty()) {
                VaHlsTokenLoopbackProxy.clearRuntimeState()
                var srvIdx = 1
                for (rawUrl in directApiStreams) {
                    if (emitted >= 3) break
                    val added = probeAndEmitVaStream(rawUrl, srvIdx, "$VA_DEFAULT_PLAYER_ORIGIN/", isCasting, emittedUrls, callback)
                    if (added > 0) {
                        emitted++
                        totalLinks += added
                        srvIdx++
                    }
                }
                if (emitted > 0) {
                    ClipboardLogger.logAndCopy("Done", "Đã nạp $emitted server ($totalLinks link) trực tiếp từ Step 1 & $subCount phụ đề.")
                    return true
                }
            }

            // Step 2: Sniff in off-screen attached WebView
            val remWaitMs = (90_000L - (SystemClock.elapsedRealtime() - startMs)).coerceIn(20_000L, 42_000L)
            ClipboardLogger.logAndCopy("Step 2", "Mở WebView (${remWaitMs / 1000}s): $embedUrl")

            val sniff = sniffVidapiPlayer(
                embedPageUrl = embedUrl,
                initialReferer = "$mainUrl/",
                timeoutMs = remWaitMs
            )

            val effectivePlayerReferer = sniff.playerPageUrl.ifBlank { "$VA_DEFAULT_PLAYER_ORIGIN/" }

            for (subUrl in sniff.capturedSubs) {
                val normSub = appendSubExtFragment(subUrl, "vtt")
                if (seenSubs.add(normSub)) {
                    subtitleCallback.invoke(SubtitleFile("Vidapi • WebVTT", normSub))
                    subCount++
                }
            }

            // Deduplicate by canonical path, preferring tokenized URLs when both exist
            val bestByBaseKey = LinkedHashMap<String, String>()
            val tokenCache = HashMap<String, String>()

            fun registerCandidate(u: String) {
                val key = canonicalVaStreamKey(u)
                val existing = bestByBaseKey[key]
                val hasTok = u.contains("token=") || u.contains("cast_token=")
                if (existing == null || (hasTok && !existing.contains("token="))) {
                    bestByBaseKey[key] = u
                }
                if (hasTok) {
                    val orig = vaOriginOfUrl(u)
                    val tk = vaExtractQueryParam(u, "token") ?: vaExtractQueryParam(u, "cast_token")
                    if (orig.isNotBlank() && !tk.isNullOrBlank()) {
                        tokenCache[orig] = tk
                    }
                }
            }

            sniff.capturedStreams.forEach(::registerCandidate)
            sniff.apiStreamUrls.forEach(::registerCandidate)

            // Order master /plp/ before child /plp/<id>/<hash>
            val orderedRaw = bestByBaseKey.values.sortedBy { if (vaParentPlpKey(it) != null) 1 else 0 }

            if (orderedRaw.isEmpty()) {
                ClipboardLogger.logAndCopy(
                    "WebView Miss",
                    "Không bắt được luồng (${sniff.observedRequests.size} reqs, ${sniff.networkErrors.size} errs)\n" +
                        sniff.observedRequests.take(35).joinToString("\n") +
                        if (sniff.networkErrors.isNotEmpty()) "\n--- ERRORS ---\n${sniff.networkErrors.take(15).joinToString("\n")}" else ""
                )
            } else {
                VaHlsTokenLoopbackProxy.clearRuntimeState()
                val succeededParents = HashSet<String>()
                var srvIdx = 1

                for (candUrl in orderedRaw) {
                    if (emitted >= 3) break
                    val parentKey = vaParentPlpKey(candUrl)
                    if (parentKey != null && succeededParents.contains(parentKey)) continue

                    val hasTok = candUrl.contains("token=") || candUrl.contains("cast_token=")
                    var addedLinks = 0

                    if (!hasTok) {
                        val streamOrigin = vaOriginOfUrl(candUrl)
                        val tk = fetchHostToken(streamOrigin, sniff.apiToken, effectivePlayerReferer, tokenCache)
                        if (tk.isNotBlank()) {
                            val tokenizedUrl = vaAppendTokenParam(candUrl, "token", tk)
                            addedLinks = probeAndEmitVaStream(
                                tokenizedUrl,
                                srvIdx,
                                effectivePlayerReferer,
                                isCasting,
                                emittedUrls,
                                callback
                            )
                        }
                    }

                    if (addedLinks == 0) {
                        addedLinks = probeAndEmitVaStream(
                            candUrl,
                            srvIdx,
                            effectivePlayerReferer,
                            isCasting,
                            emittedUrls,
                            callback
                        )
                    }

                    if (addedLinks > 0) {
                        succeededParents.add(canonicalVaStreamKey(candUrl))
                        emitted++
                        totalLinks += addedLinks
                        srvIdx++
                    }
                }
            }
        } catch (e: Exception) {
            rethrowIfCancellationVa(e)
            ClipboardLogger.logAndCopy("Exception", "${e.javaClass.simpleName}: ${e.message}")
        }

        ClipboardLogger.logAndCopy(
            if (emitted > 0) "Done" else "Failed",
            "Đã nạp $emitted server ($totalLinks link) & $subCount phụ đề từ Vidapi."
        )
        return emitted > 0
    }
}

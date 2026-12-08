package com.lagradost

import android.annotation.SuppressLint
import android.content.Context
import android.os.Handler
import android.os.Looper
import android.os.Message
import android.os.SystemClock
import android.util.Base64
import android.view.MotionEvent
import android.view.View
import android.view.ViewGroup
import android.webkit.CookieManager
import android.webkit.JsPromptResult
import android.webkit.JsResult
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
import okhttp3.Dns
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Request
import okhttp3.Response
import org.json.JSONArray
import org.json.JSONObject
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.InputStream
import java.io.OutputStream
import java.net.Inet4Address
import java.net.InetAddress
import java.net.ServerSocket
import java.net.Socket
import java.net.URI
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
// 1. CẤU HÌNH API KEY VÀ PROXY (CloudStream 4.5.2 / Android 7 API 24 / TV Box 1GB RAM)
// =====================================================================================
private const val TMDB_BASE_URL = "https://tmdb-proxy.silentmist3590.workers.dev/3"
private const val TMDB_API_KEY = "c3d997893bf55c01f39f821b53781547"
private const val OMDB_API_KEY = "a116862a"
private const val TRAKT_CLIENT_ID = "gMysuKTAakLkXGoR9aMnwJLcffCwNWvKLM8MNNBs9m0"
private const val TRAKT_ACCESS_TOKEN = ""
private const val BROWSER_UA =
    "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/131.0.0.0 Safari/537.36"

private val TMDB_HOSTS = listOf(
    TMDB_BASE_URL,
    "https://api.tmdb.org/3",
    "https://api.themoviedb.org/3"
)

// Định danh nội bộ: "vidscmov:movie:<id>" / "vidscmov:tv:<id>" / "vidscmov:tv:<id>:<s>:<e>".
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

private data class SniffResult(
    val url: String,
    val requestHeaders: Map<String, String>,
    val cookie: String,
    val subFrameOrigins: List<String>,
    val tokenParam: Pair<String, String>?,
    val tokenHost: String?
)

private fun parseRef(s: String): Ref? {
    val m = ID_REGEX.find(s) ?: return null
    val id = m.groupValues[2].toIntOrNull() ?: return null
    return Ref(m.groupValues[1], id, m.groupValues[3].toIntOrNull(), m.groupValues[4].toIntOrNull())
}

// =====================================================================================
// 2. DNS IPv4 + DoH (1.1.1.1 & 8.8.8.8) CHO ANDROID 7 / MẠNG VN
// =====================================================================================
private object VidscmovDns {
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
private object VidscmovSubServer {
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
            worker.name = "Vidscmov-SubServer"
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
// 3B. PROXY STREAM NỘI BỘ 127.0.0.1 CHỐNG LỖI EXOPLAYER 2004 (HTTP 403 FORBIDDEN)
//     - Thử Dns.SYSTEM trước để giữ đúng IPv4/IPv6 khớp token IP-bound của WebView
//     - Cascade nhiều profile Referer/Origin (captured WebView -> iframe multi.html -> none)
//     - Pre-seed manifest 1 lần duy nhất (tránh tải lặp 3-4 lần / hết hạn token)
//     - Tự gắn lại ?token= / ?cast_token= cho playlist /pl/ & /pla/
//     - Cắt đúng byte ảnh giả /plp/ -> /staticp/<ck>/<hash>/<id>-<hex>.jpg (và fallback TS)
//     - Stream segment theo buffer 16KB + hỗ trợ Range/206 cho TV Box Android 7 RAM 1GB
// =====================================================================================
private object VidscmovLocalProxy {
    private const val MAX_SESSIONS = 8
    private const val MAX_MANIFEST_CACHE = 16
    private const val MAX_MANIFEST_BYTES = 2 * 1024 * 1024
    private const val COPY_BUF_SIZE = 16 * 1024

    private val STATIC_PHOTO_RE = Regex(
        """/staticp/([0-9a-f]{32})/[0-9a-f]{32}/[A-Za-z0-9_-]{22}-([0-9a-f]{1,10})\.jpg(?:$|\?|#)""",
        RegexOption.IGNORE_CASE
    )
    private val TOKEN_PATH_RE = Regex("""/(?:pl|pla|plp|sa|staticp)/""", RegexOption.IGNORE_CASE)
    private val URI_ATTR_RE = Regex("URI=\"([^\"]+)\"")
    private val MPD_OPEN_RE = Regex("""<MPD\b[^>]*>""", RegexOption.IGNORE_CASE)
    private val MPD_BASE_RE = Regex("""<BaseURL>([^<]+)</BaseURL>""", RegexOption.IGNORE_CASE)
    private val ORIGIN_RE = Regex("""^(https?://[^/]+)""", RegexOption.IGNORE_CASE)

    data class HeaderProfile(
        val name: String,
        val headers: Map<String, String>
    )

    data class ProxySession(
        val id: String,
        val pageOrigin: String,
        val userAgent: String,
        val cookie: String,
        val capturedReferer: String,
        val capturedOrigin: String,
        val subFrameOrigins: List<String>,
        val tokenParam: Pair<String, String>?,
        val tokenHost: String?,
        @Volatile var isEncrypted: Boolean = false
    )

    data class PreseedResult(
        val ok: Boolean,
        val httpCode: Int,
        val profileName: String,
        val clientName: String,
        val rawSize: Int,
        val isMaster: Boolean,
        val hasSeparateAudio: Boolean,
        val isDash: Boolean,
        val winningHeaders: Map<String, String>,
        val winningReferer: String,
        val proxyUrl: String
    )

    private data class CachedManifest(
        val contentType: String,
        val body: ByteArray
    )

    private data class NamedClient(
        val name: String,
        val client: OkHttpClient
    )

    private val lock = Any()
    private val sessionSeq = AtomicInteger(0)
    private val sessions = object : LinkedHashMap<String, ProxySession>(12, 0.75f, true) {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<String, ProxySession>?): Boolean =
            size > MAX_SESSIONS
    }
    private val manifestCache = object : LinkedHashMap<String, CachedManifest>(20, 0.75f, true) {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<String, CachedManifest>?): Boolean =
            size > MAX_MANIFEST_CACHE
    }
    private val winningCombo = ConcurrentHashMap<String, Pair<Int, Int>>()

    @Volatile
    private var boundPort: Int = -1

    private val workers: ExecutorService by lazy {
        Executors.newFixedThreadPool(4) { r ->
            Thread(r, "Vidscmov-Proxy").apply { isDaemon = true }
        }
    }

    private fun applyPermissiveTls(builder: OkHttpClient.Builder) {
        runCatching {
            val tm = object : X509TrustManager {
                override fun checkClientTrusted(chain: Array<out X509Certificate>?, authType: String?) {}
                override fun checkServerTrusted(chain: Array<out X509Certificate>?, authType: String?) {}
                override fun getAcceptedIssuers(): Array<X509Certificate> = emptyArray()
            }
            val sc = SSLContext.getInstance("TLS")
            sc.init(null, arrayOf<TrustManager>(tm), SecureRandom())
            builder.sslSocketFactory(sc.socketFactory, tm)
            builder.hostnameVerifier(HostnameVerifier { _, _ -> true })
        }
    }

    private val clients: List<NamedClient> by lazy {
        val sysDefault = OkHttpClient.Builder()
            .dns(Dns.SYSTEM)
            .connectTimeout(10, TimeUnit.SECONDS)
            .readTimeout(25, TimeUnit.SECONDS)
            .followRedirects(true)
            .followSslRedirects(true)
            .build()

        val sysCompat = OkHttpClient.Builder()
            .dns(Dns.SYSTEM)
            .protocols(listOf(Protocol.HTTP_1_1))
            .connectTimeout(10, TimeUnit.SECONDS)
            .readTimeout(25, TimeUnit.SECONDS)
            .followRedirects(true)
            .followSslRedirects(true)
            .also { applyPermissiveTls(it) }
            .build()

        val ipv4Compat = OkHttpClient.Builder()
            .dns(VidscmovDns.ipv4SystemFirst)
            .protocols(listOf(Protocol.HTTP_1_1))
            .connectTimeout(10, TimeUnit.SECONDS)
            .readTimeout(25, TimeUnit.SECONDS)
            .followRedirects(true)
            .followSslRedirects(true)
            .also { applyPermissiveTls(it) }
            .build()

        val dohCompat = OkHttpClient.Builder()
            .dns(VidscmovDns.dohFirst)
            .protocols(listOf(Protocol.HTTP_1_1))
            .connectTimeout(10, TimeUnit.SECONDS)
            .readTimeout(25, TimeUnit.SECONDS)
            .followRedirects(true)
            .followSslRedirects(true)
            .also { applyPermissiveTls(it) }
            .build()

        listOf(
            NamedClient("sys-h2", sysDefault),
            NamedClient("sys-tls", sysCompat),
            NamedClient("ipv4-tls", ipv4Compat),
            NamedClient("doh-tls", dohCompat)
        )
    }

    private fun ensureStarted(): Int {
        if (boundPort > 0) return boundPort
        synchronized(lock) {
            if (boundPort > 0) return boundPort
            val server = ServerSocket(0, 32, InetAddress.getByName("127.0.0.1"))
            boundPort = server.localPort
            val acceptor = Thread {
                while (true) {
                    val sock = try { server.accept() } catch (_: Throwable) { break }
                    try {
                        workers.execute { handleSocket(sock) }
                    } catch (_: Throwable) {
                        try { sock.close() } catch (_: Throwable) {}
                    }
                }
            }
            acceptor.name = "Vidscmov-ProxyAccept"
            acceptor.isDaemon = true
            acceptor.start()
            return boundPort
        }
    }

    private fun extractOrigin(url: String): String =
        ORIGIN_RE.find(url.trim())?.groupValues?.get(1)?.trimEnd('/') ?: ""

    private fun extractHost(url: String): String =
        runCatching { URI(url).host?.lowercase().orEmpty() }.getOrDefault("")

    private fun b64EncodeUrl(url: String): String =
        Base64.encodeToString(
            url.toByteArray(Charsets.UTF_8),
            Base64.URL_SAFE or Base64.NO_WRAP or Base64.NO_PADDING
        )

    private fun b64DecodeUrl(token: String): String? = runCatching {
        String(Base64.decode(token, Base64.URL_SAFE or Base64.NO_WRAP or Base64.NO_PADDING), Charsets.UTF_8)
    }.getOrNull()?.takeIf { it.startsWith("http://") || it.startsWith("https://") }

    fun buildProxyUrl(sessionId: String, targetUrl: String): String {
        val port = ensureStarted()
        return "http://127.0.0.1:$port/s/$sessionId/${b64EncodeUrl(targetUrl)}"
    }

    fun createSession(sniff: SniffResult, pageOrigin: String): ProxySession {
        val id = "v${sessionSeq.incrementAndGet()}"
        val cleanPageOrigin = extractOrigin(pageOrigin).ifEmpty { "https://stellarconductornexus.com" }
        var capRef = ""
        var capOrig = ""
        var capUa = ""
        var capCookie = sniff.cookie.trim()
        for ((k, v) in sniff.requestHeaders) {
            val kl = k.lowercase()
            val vt = v.trim()
            if (vt.isEmpty()) continue
            when (kl) {
                "referer" -> capRef = vt
                "origin" -> capOrig = vt.trimEnd('/')
                "user-agent" -> capUa = vt
                "cookie" -> if (capCookie.isEmpty()) capCookie = vt
            }
        }
        val session = ProxySession(
            id = id,
            pageOrigin = cleanPageOrigin,
            userAgent = capUa.ifEmpty { BROWSER_UA },
            cookie = capCookie,
            capturedReferer = capRef,
            capturedOrigin = capOrig,
            subFrameOrigins = sniff.subFrameOrigins.distinct().take(10),
            tokenParam = sniff.tokenParam,
            tokenHost = sniff.tokenHost?.lowercase()
        )
        synchronized(lock) { sessions[id] = session }
        return session
    }

    private fun buildHeaderProfiles(session: ProxySession, targetUrl: String): List<HeaderProfile> {
        val out = ArrayList<HeaderProfile>(18)
        val dedup = HashSet<String>()

        fun addProfile(name: String, ref: String?, orig: String?, secFetch: Boolean, includeCookie: Boolean = true) {
            val r = ref?.trim().orEmpty()
            val o = orig?.trim()?.trimEnd('/').orEmpty()
            val key = "$r|$o|$secFetch|$includeCookie"
            if (!dedup.add(key)) return
            val map = LinkedHashMap<String, String>(8)
            map["User-Agent"] = session.userAgent
            map["Accept"] = "*/*"
            map["Accept-Language"] = "en-US,en;q=0.9,vi;q=0.8"
            if (r.isNotEmpty()) map["Referer"] = r
            if (o.isNotEmpty()) map["Origin"] = o
            if (secFetch && o.isNotEmpty()) {
                map["Sec-Fetch-Mode"] = "cors"
                map["Sec-Fetch-Site"] = "cross-site"
                map["Sec-Fetch-Dest"] = "empty"
            }
            if (includeCookie && session.cookie.isNotEmpty()) {
                map["Cookie"] = session.cookie
            }
            out.add(HeaderProfile(name, map))
        }

        val capRef = session.capturedReferer
        val capOrig = session.capturedOrigin
        val derivedFromRef = if (capRef.isNotEmpty()) extractOrigin(capRef) else ""

        // 1. Chính xác headers WebView đã gửi khi tải .m3u8
        if (capRef.isNotEmpty() || capOrig.isNotEmpty()) {
            addProfile("cap-full", capRef, capOrig.ifEmpty { null }, secFetch = capOrig.isNotEmpty())
            val origToUse = capOrig.ifEmpty { derivedFromRef }
            if (origToUse.isNotEmpty()) {
                addProfile("cap-ref+orig", capRef.ifEmpty { "$origToUse/" }, origToUse, secFetch = true)
                addProfile("cap-root+orig", "$origToUse/", origToUse, secFetch = false)
            }
            if (capRef.isNotEmpty()) {
                addProfile("cap-ref-only", capRef, null, secFetch = false)
            }
            if (derivedFromRef.isNotEmpty()) {
                addProfile("cap-root-ref", "$derivedFromRef/", null, secFetch = false)
            }
        }

        // 2. Các origin iframe con quan sát được (multi.html -> player host)
        for (subOrig in session.subFrameOrigins) {
            val clean = extractOrigin(subOrig)
            if (clean.isEmpty()) continue
            val hostTag = extractHost(clean).take(22)
            addProfile("sub($hostTag)+orig", "$clean/", clean, secFetch = true, includeCookie = false)
            addProfile("sub($hostTag)-ref", "$clean/", null, secFetch = false, includeCookie = false)
        }

        // 3. Không gửi Referer/Origin (nhiều CDN openresty cho phép valid_referers none)
        addProfile("no-ref", null, null, secFetch = false, includeCookie = false)

        // 4. Same-origin với host stream
        val targetOrigin = extractOrigin(targetUrl)
        if (targetOrigin.isNotEmpty()) {
            addProfile("self+orig", "$targetOrigin/", targetOrigin, secFetch = false, includeCookie = false)
        }

        // 5. Origin trang player gốc (stellarconductornexus.com)
        addProfile("page+orig", "${session.pageOrigin}/", session.pageOrigin, secFetch = true)
        addProfile("page-ref", "${session.pageOrigin}/", null, secFetch = false)

        return out
    }

    private fun applyTokenIfNeeded(session: ProxySession, rawUrl: String): String {
        val tp = session.tokenParam ?: return rawUrl
        val low = rawUrl.lowercase()
        if (low.contains("token=") || low.contains("cast_token=")) return rawUrl
        val host = extractHost(rawUrl)
        val sameHost = !session.tokenHost.isNullOrEmpty() && host == session.tokenHost
        if (!sameHost && !TOKEN_PATH_RE.containsMatchIn(rawUrl)) return rawUrl
        val hashIdx = rawUrl.indexOf('#')
        val base = if (hashIdx >= 0) rawUrl.substring(0, hashIdx) else rawUrl
        val frag = if (hashIdx >= 0) rawUrl.substring(hashIdx) else ""
        val sep = if (base.contains('?')) '&' else '?'
        return "$base$sep${tp.first}=${tp.second}$frag"
    }

    private fun resolveRelativeUrl(baseUrl: String, ref: String): String {
        val t = ref.trim()
        if (t.isEmpty()) return t
        if (t.startsWith("http://", true) || t.startsWith("https://", true)) return t
        if (t.startsWith("//")) return "https:$t"
        return runCatching { URI(baseUrl).resolve(t).toString() }.getOrElse {
            val orig = extractOrigin(baseUrl)
            if (orig.isEmpty()) t else if (t.startsWith("/")) "$orig$t" else "$orig/$t"
        }
    }

    private fun executeSingle(
        client: OkHttpClient,
        url: String,
        headers: Map<String, String>,
        rangeHeader: String?
    ): Response? {
        val rb = Request.Builder().url(url).get()
        for ((k, v) in headers) rb.header(k, v)
        if (!rangeHeader.isNullOrBlank()) rb.header("Range", rangeHeader)
        return try {
            client.newCall(rb.build()).execute()
        } catch (_: Throwable) {
            null
        }
    }

    private data class UpstreamAttempt(
        val response: Response?,
        val httpCode: Int,
        val clientIdx: Int,
        val profileIdx: Int,
        val profile: HeaderProfile?
    )

    private fun fetchWithCascade(
        session: ProxySession,
        rawUrl: String,
        rangeHeader: String?,
        allowFullCascade: Boolean
    ): UpstreamAttempt {
        val url = applyTokenIfNeeded(session, rawUrl)
        val profiles = buildHeaderProfiles(session, url)
        val comboKey = "${session.id}:${extractHost(url)}"
        val cached = winningCombo[comboKey]

        // Thử cặp (client, profile) đã thắng trước đó ngay lập tức (0 lãng phí request)
        if (cached != null) {
            val (ci, pi) = cached
            val nc = clients.getOrNull(ci)
            val prof = profiles.getOrNull(pi)
            if (nc != null && prof != null) {
                val resp = executeSingle(nc.client, url, prof.headers, rangeHeader)
                if (resp != null) {
                    if (resp.isSuccessful || resp.code == 206) {
                        return UpstreamAttempt(resp, resp.code, ci, pi, prof)
                    }
                    val code = resp.code
                    resp.close()
                    if (code !in listOf(401, 403) && !allowFullCascade) {
                        return UpstreamAttempt(null, code, ci, pi, prof)
                    }
                }
            }
        }

        var lastCode = 0
        var lastCi = 0
        var lastPi = 0
        var lastProf: HeaderProfile? = profiles.firstOrNull()

        // Bước 1: tìm client đầu tiên kết nối được (ưu tiên Dns.SYSTEM để khớp IP WebView!)
        var primaryClientIdx = -1
        for (ci in clients.indices) {
            val prof = profiles[0]
            val resp = executeSingle(clients[ci].client, url, prof.headers, rangeHeader)
            if (resp == null) continue
            primaryClientIdx = ci
            lastCi = ci
            lastPi = 0
            lastProf = prof
            lastCode = resp.code
            if (resp.isSuccessful || resp.code == 206) {
                winningCombo[comboKey] = ci to 0
                return UpstreamAttempt(resp, resp.code, ci, 0, prof)
            }
            resp.close()
            if (lastCode !in listOf(401, 403)) {
                return UpstreamAttempt(null, lastCode, ci, 0, prof)
            }
            break
        }

        if (primaryClientIdx < 0) {
            return UpstreamAttempt(null, 0, 0, 0, lastProf)
        }

        // Bước 2: cascade toàn bộ header profiles trên client đang giữ đúng IP stack
        val maxProf = if (allowFullCascade) profiles.size else minOf(profiles.size, 8)
        for (pi in 1 until maxProf) {
            val prof = profiles[pi]
            val resp = executeSingle(clients[primaryClientIdx].client, url, prof.headers, rangeHeader) ?: continue
            lastCi = primaryClientIdx
            lastPi = pi
            lastProf = prof
            lastCode = resp.code
            if (resp.isSuccessful || resp.code == 206) {
                winningCombo[comboKey] = primaryClientIdx to pi
                return UpstreamAttempt(resp, resp.code, primaryClientIdx, pi, prof)
            }
            resp.close()
            if (lastCode !in listOf(401, 403)) {
                return UpstreamAttempt(null, lastCode, primaryClientIdx, pi, prof)
            }
        }

        // Bước 3: nếu vẫn 403/401, thử chuyển IPv4 (trường hợp WebView đi IPv4 còn Dns.SYSTEM chọn IPv6)
        if (allowFullCascade && lastCode in listOf(401, 403)) {
            val altClients = listOf(2, 1, 3).filter { it != primaryClientIdx && it in clients.indices }
            for (ci in altClients) {
                val limit = if (ci == 2) minOf(profiles.size, 10) else minOf(profiles.size, 4)
                for (pi in 0 until limit) {
                    val prof = profiles[pi]
                    val resp = executeSingle(clients[ci].client, url, prof.headers, rangeHeader) ?: break
                    lastCi = ci
                    lastPi = pi
                    lastProf = prof
                    lastCode = resp.code
                    if (resp.isSuccessful || resp.code == 206) {
                        winningCombo[comboKey] = ci to pi
                        return UpstreamAttempt(resp, resp.code, ci, pi, prof)
                    }
                    resp.close()
                    if (lastCode !in listOf(401, 403)) break
                }
            }
        }

        return UpstreamAttempt(null, lastCode, lastCi, lastPi, lastProf)
    }

    private fun rewriteHlsManifest(session: ProxySession, finalUrl: String, text: String): String {
        val sb = StringBuilder(text.length + 512)
        val lines = text.split('\n')
        for (i in lines.indices) {
            val rawLine = lines[i].trimEnd('\r')
            val trimmed = rawLine.trim()
            val outLine = when {
                trimmed.isEmpty() -> rawLine
                trimmed.startsWith("#") -> {
                    if (trimmed.startsWith("#EXT-X-KEY", true) && trimmed.contains("METHOD=AES", true)) {
                        session.isEncrypted = true
                    }
                    if (trimmed.contains("URI=\"")) {
                        URI_ATTR_RE.replace(rawLine) { m ->
                            val origUri = m.groupValues[1]
                            if (origUri.startsWith("data:", true) || origUri.startsWith("skd:", true)) {
                                m.value
                            } else {
                                val abs = applyTokenIfNeeded(session, resolveRelativeUrl(finalUrl, origUri))
                                "URI=\"${buildProxyUrl(session.id, abs)}\""
                            }
                        }
                    } else {
                        rawLine
                    }
                }
                else -> {
                    val abs = applyTokenIfNeeded(session, resolveRelativeUrl(finalUrl, trimmed))
                    buildProxyUrl(session.id, abs)
                }
            }
            sb.append(outLine)
            if (i < lines.lastIndex) sb.append('\n')
        }
        return sb.toString()
    }

    private fun rewriteDashManifest(session: ProxySession, finalUrl: String, xml: String): String {
        val hasBase = MPD_BASE_RE.containsMatchIn(xml)
        if (hasBase) {
            return MPD_BASE_RE.replace(xml) { m ->
                val origBase = m.groupValues[1].trim()
                val abs = applyTokenIfNeeded(session, resolveRelativeUrl(finalUrl, origBase))
                val suffix = if (abs.substringBefore('?').endsWith("/")) "/" else ""
                "<BaseURL>${buildProxyUrl(session.id, abs)}$suffix</BaseURL>"
            }
        }
        val m = MPD_OPEN_RE.find(xml) ?: return xml
        val baseDir = finalUrl.substringBefore('?').substringBeforeLast('/') + "/"
        val proxiedBase = buildProxyUrl(session.id, baseDir) + "/"
        return xml.replaceRange(m.range, "${m.value}<BaseURL>$proxiedBase</BaseURL>")
    }

    private fun looksLikeHls(url: String, contentType: String, bodySample: String): Boolean {
        val lowCt = contentType.lowercase()
        val lowUrl = url.substringBefore('?').lowercase()
        return bodySample.trimStart().startsWith("#EXTM3U") ||
            lowCt.contains("mpegurl") ||
            lowUrl.endsWith(".m3u8") ||
            lowUrl.contains("/pl/") ||
            lowUrl.contains("/pla/") ||
            lowUrl.contains("/plp/")
    }

    private fun looksLikeDash(url: String, contentType: String, bodySample: String): Boolean {
        val lowCt = contentType.lowercase()
        val lowUrl = url.substringBefore('?').lowercase()
        return lowUrl.endsWith(".mpd") ||
            lowCt.contains("dash+xml") ||
            bodySample.contains("<MPD", ignoreCase = true)
    }

    private fun computeStaticPhotoStripBytes(url: String): Long {
        val m = STATIC_PHOTO_RE.find(url) ?: return 0L
        val ck = m.groupValues[1]
        val hex = m.groupValues[2]
        val full = hex.toLongOrNull(16) ?: return 0L
        val mask = ck.substring(0, 7).toLongOrNull(16) ?: return 0L
        val b = full - mask
        return if (b in 1L until 50_000_000L) b else 0L
    }

    private fun isDisguisedImageHeader(buf: ByteArray, len: Int): Boolean {
        if (len < 12) return false
        val b0 = buf[0].toInt() and 0xFF
        val b1 = buf[1].toInt() and 0xFF
        val b2 = buf[2].toInt() and 0xFF
        val b3 = buf[3].toInt() and 0xFF
        if (b0 == 0x89 && b1 == 0x50 && b2 == 0x4E && b3 == 0x47) return true // PNG
        if (b0 == 0xFF && b1 == 0xD8 && b2 == 0xFF) return true // JPEG
        if (b0 == 0x47 && b1 == 0x49 && b2 == 0x46 && b3 == 0x38) return true // GIF
        if (b0 == 0x42 && b1 == 0x4D) return true // BMP
        if (b0 == 0x52 && b1 == 0x49 && b2 == 0x46 && b3 == 0x46 &&
            (buf[8].toInt() and 0xFF) == 0x57 && (buf[9].toInt() and 0xFF) == 0x45
        ) return true // WEBP
        return false
    }

    private fun findTsSyncOffset(buf: ByteArray, len: Int): Int {
        if (!isDisguisedImageHeader(buf, len)) return 0
        val maxK = minOf(len - 189, 1024)
        for (k in 1..maxK) {
            if ((buf[k].toInt() and 0xFF) == 0x47 && (buf[k + 188].toInt() and 0xFF) == 0x47) {
                if (k + 376 >= len || (buf[k + 376].toInt() and 0xFF) == 0x47) {
                    return k
                }
            }
        }
        return 0
    }

    private fun readLimitedBytes(stream: InputStream, maxBytes: Int): ByteArray {
        val baos = ByteArrayOutputStream(minOf(maxBytes, 32 * 1024))
        val buf = ByteArray(8192)
        var total = 0
        while (total < maxBytes) {
            val n = stream.read(buf, 0, minOf(buf.size, maxBytes - total))
            if (n <= 0) break
            baos.write(buf, 0, n)
            total += n
        }
        return baos.toByteArray()
    }

    private fun skipExact(stream: InputStream, toSkip: Long): Long {
        var remaining = toSkip
        val buf = ByteArray(COPY_BUF_SIZE)
        while (remaining > 0L) {
            val n = stream.read(buf, 0, minOf(buf.size.toLong(), remaining).toInt())
            if (n <= 0) break
            remaining -= n
        }
        return toSkip - remaining
    }

    private fun copyStream(stream: InputStream, out: OutputStream) {
        val buf = ByteArray(COPY_BUF_SIZE)
        while (true) {
            val n = stream.read(buf)
            if (n <= 0) break
            out.write(buf, 0, n)
        }
    }

    fun preseedManifest(session: ProxySession, streamUrl: String): PreseedResult {
        val proxyUrl = buildProxyUrl(session.id, streamUrl)
        val fallbackHeaders = buildHeaderProfiles(session, streamUrl).firstOrNull()?.headers
            ?: mapOf("User-Agent" to session.userAgent)
        val fallbackRef = fallbackHeaders["Referer"].orEmpty()

        val attempt = fetchWithCascade(session, streamUrl, rangeHeader = null, allowFullCascade = true)
        val resp = attempt.response
        val clientName = clients.getOrNull(attempt.clientIdx)?.name ?: "none"
        val profileName = attempt.profile?.name ?: "none"
        val winHeaders = attempt.profile?.headers ?: fallbackHeaders
        val winRef = winHeaders["Referer"].orEmpty()

        if (resp == null) {
            return PreseedResult(
                ok = false,
                httpCode = attempt.httpCode,
                profileName = profileName,
                clientName = clientName,
                rawSize = 0,
                isMaster = false,
                hasSeparateAudio = false,
                isDash = streamUrl.contains(".mpd", true),
                winningHeaders = winHeaders,
                winningReferer = winRef.ifEmpty { fallbackRef },
                proxyUrl = proxyUrl
            )
        }

        return resp.use { r ->
            val ct = r.header("Content-Type").orEmpty()
            val finalUrl = r.request.url.toString()
            val rawBytes = r.body?.byteStream()?.use { readLimitedBytes(it, MAX_MANIFEST_BYTES) } ?: ByteArray(0)
            val text = String(rawBytes, Charsets.UTF_8)
            val isDash = looksLikeDash(finalUrl, ct, text.take(512))
            val isHls = !isDash && looksLikeHls(finalUrl, ct, text.take(512))
            val rewritten = when {
                isHls -> rewriteHlsManifest(session, finalUrl, text).toByteArray(Charsets.UTF_8)
                isDash -> rewriteDashManifest(session, finalUrl, text).toByteArray(Charsets.UTF_8)
                else -> rawBytes
            }
            val outCt = when {
                isHls -> "application/vnd.apple.mpegurl; charset=utf-8"
                isDash -> "application/dash+xml; charset=utf-8"
                ct.isNotBlank() -> ct
                else -> "application/octet-stream"
            }
            val cacheKey = "${session.id}:$streamUrl"
            synchronized(lock) {
                manifestCache[cacheKey] = CachedManifest(outCt, rewritten)
            }
            val isMaster = isHls && text.contains("#EXT-X-STREAM-INF", ignoreCase = true)
            val hasSepAudio = isHls && text.contains("#EXT-X-MEDIA:TYPE=AUDIO", ignoreCase = true)
            PreseedResult(
                ok = rawBytes.isNotEmpty() && (isHls || isDash || r.isSuccessful),
                httpCode = r.code,
                profileName = profileName,
                clientName = clientName,
                rawSize = rawBytes.size,
                isMaster = isMaster,
                hasSeparateAudio = hasSepAudio,
                isDash = isDash,
                winningHeaders = winHeaders,
                winningReferer = winRef,
                proxyUrl = proxyUrl
            )
        }
    }

    private fun writeStatus(out: OutputStream, code: Int, reason: String) {
        val hdr = "HTTP/1.1 $code $reason\r\nContent-Length: 0\r\nAccess-Control-Allow-Origin: *\r\nConnection: close\r\n\r\n"
        out.write(hdr.toByteArray(Charsets.US_ASCII))
        out.flush()
    }

    private fun handleSocket(sock: Socket) {
        try {
            sock.soTimeout = 15_000
            val reader = sock.getInputStream().bufferedReader(Charsets.UTF_8)
            val reqLine = reader.readLine() ?: return
            var rangeHeader: String? = null
            var headerLines = 0
            while (headerLines < 48) {
                val h = reader.readLine() ?: break
                if (h.isEmpty()) break
                if (h.startsWith("Range:", ignoreCase = true)) {
                    rangeHeader = h.substringAfter(':').trim()
                }
                headerLines++
            }
            val parts = reqLine.split(' ')
            val method = parts.getOrNull(0)?.uppercase() ?: "GET"
            val rawPath = parts.getOrNull(1) ?: ""
            val pathOnly = rawPath.substringBefore('?')
            val out = sock.getOutputStream()

            if (!pathOnly.startsWith("/s/")) {
                writeStatus(out, 404, "Not Found")
                return
            }
            val rest = pathOnly.removePrefix("/s/")
            val slash = rest.indexOf('/')
            if (slash <= 0 || slash >= rest.lastIndex) {
                writeStatus(out, 400, "Bad Request")
                return
            }
            val sid = rest.substring(0, slash)
            val encodedTarget = rest.substring(slash + 1).substringBefore('/')
            val trailingSuffix = rest.substring(slash + 1).substringAfter('/', "")
            val session = synchronized(lock) { sessions[sid] }
            if (session == null) {
                writeStatus(out, 410, "Gone")
                return
            }
            var targetUrl = b64DecodeUrl(encodedTarget)
            if (targetUrl == null) {
                writeStatus(out, 400, "Bad Request")
                return
            }
            if (trailingSuffix.isNotEmpty()) {
                val baseDir = if (targetUrl.endsWith("/")) targetUrl else "$targetUrl/"
                val qs = rawPath.substringAfter('?', "")
                targetUrl = baseDir + trailingSuffix + if (qs.isNotEmpty()) "?$qs" else ""
            }

            // Phục vụ ngay manifest đã pre-seed (tránh fetch lại tốn token!)
            if (rangeHeader == null) {
                val cached = synchronized(lock) { manifestCache["$sid:$targetUrl"] }
                if (cached != null) {
                    val hdr = "HTTP/1.1 200 OK\r\n" +
                        "Content-Type: ${cached.contentType}\r\n" +
                        "Content-Length: ${cached.body.size}\r\n" +
                        "Accept-Ranges: bytes\r\n" +
                        "Access-Control-Allow-Origin: *\r\n" +
                        "Connection: close\r\n\r\n"
                    out.write(hdr.toByteArray(Charsets.US_ASCII))
                    if (method != "HEAD") out.write(cached.body)
                    out.flush()
                    return
                }
            }

            val isManifestPath = targetUrl.substringBefore('?').lowercase().let {
                it.endsWith(".m3u8") || it.endsWith(".mpd") || it.contains("/pl/") || it.contains("/pla/") || it.contains("/plp/")
            }
            val attempt = fetchWithCascade(session, targetUrl, rangeHeader, allowFullCascade = isManifestPath)
            val resp = attempt.response
            if (resp == null) {
                val errCode = if (attempt.httpCode in 400..599) attempt.httpCode else 502
                ClipboardLogger.logAndCopy(
                    "Proxy ERR",
                    "HTTP $errCode @ ${extractHost(targetUrl)} | ${targetUrl.substringAfterLast('/').take(60)}"
                )
                writeStatus(out, errCode, "Upstream Error")
                return
            }

            resp.use { r ->
                val finalUrl = r.request.url.toString()
                val ct = r.header("Content-Type").orEmpty().ifBlank { "application/octet-stream" }
                val body = r.body
                if (body == null) {
                    writeStatus(out, 502, "Empty Body")
                    return
                }

                if (isManifestPath || ct.contains("mpegurl", true) || ct.contains("dash+xml", true)) {
                    val raw = body.byteStream().use { readLimitedBytes(it, MAX_MANIFEST_BYTES) }
                    val text = String(raw, Charsets.UTF_8)
                    val isDash = looksLikeDash(finalUrl, ct, text.take(512))
                    val isHls = !isDash && looksLikeHls(finalUrl, ct, text.take(512))
                    val payload = when {
                        isHls -> rewriteHlsManifest(session, finalUrl, text).toByteArray(Charsets.UTF_8)
                        isDash -> rewriteDashManifest(session, finalUrl, text).toByteArray(Charsets.UTF_8)
                        else -> raw
                    }
                    val outCt = when {
                        isHls -> "application/vnd.apple.mpegurl; charset=utf-8"
                        isDash -> "application/dash+xml; charset=utf-8"
                        else -> ct
                    }
                    val hdr = "HTTP/1.1 200 OK\r\n" +
                        "Content-Type: $outCt\r\n" +
                        "Content-Length: ${payload.size}\r\n" +
                        "Access-Control-Allow-Origin: *\r\n" +
                        "Connection: close\r\n\r\n"
                    out.write(hdr.toByteArray(Charsets.US_ASCII))
                    if (method != "HEAD") out.write(payload)
                    out.flush()
                    return
                }

                val isStartRange = rangeHeader == null || rangeHeader.startsWith("bytes=0-", true)
                val staticStrip = if (isStartRange) computeStaticPhotoStripBytes(finalUrl) else 0L
                val statusCode = r.code
                val statusText = if (statusCode == 206) "Partial Content" else "OK"
                val contentRange = r.header("Content-Range")
                val upstreamLen = body.contentLength()

                if (staticStrip > 0L) {
                    val stream = body.byteStream()
                    val skipped = skipExact(stream, staticStrip)
                    val adjLen = if (upstreamLen > skipped) upstreamLen - skipped else -1L
                    val sb = StringBuilder()
                    sb.append("HTTP/1.1 200 OK\r\n")
                    sb.append("Content-Type: video/mp2t\r\n")
                    if (adjLen >= 0L) sb.append("Content-Length: $adjLen\r\n")
                    sb.append("Access-Control-Allow-Origin: *\r\n")
                    sb.append("Connection: close\r\n\r\n")
                    out.write(sb.toString().toByteArray(Charsets.US_ASCII))
                    if (method != "HEAD") copyStream(stream, out)
                    out.flush()
                    return
                }

                val stream = body.byteStream()
                val maybeDisguised = isStartRange && !session.isEncrypted && statusCode == 200 &&
                    (ct.startsWith("image/", true) || finalUrl.substringBefore('?').lowercase().let {
                        it.endsWith(".jpg") || it.endsWith(".jpeg") || it.endsWith(".png") || it.endsWith(".webp") || it.endsWith(".gif")
                    })

                if (maybeDisguised) {
                    val probe = ByteArray(2048)
                    var probeLen = 0
                    while (probeLen < probe.size) {
                        val n = stream.read(probe, probeLen, probe.size - probeLen)
                        if (n <= 0) break
                        probeLen += n
                    }
                    val offset = findTsSyncOffset(probe, probeLen)
                    val adjLen = if (upstreamLen >= offset && upstreamLen > 0L) upstreamLen - offset else -1L
                    val outCt = if (offset > 0) "video/mp2t" else ct
                    val sb = StringBuilder()
                    sb.append("HTTP/1.1 200 OK\r\n")
                    sb.append("Content-Type: $outCt\r\n")
                    if (adjLen >= 0L) sb.append("Content-Length: $adjLen\r\n")
                    sb.append("Access-Control-Allow-Origin: *\r\n")
                    sb.append("Connection: close\r\n\r\n")
                    out.write(sb.toString().toByteArray(Charsets.US_ASCII))
                    if (method != "HEAD") {
                        if (probeLen > offset) out.write(probe, offset, probeLen - offset)
                        copyStream(stream, out)
                    }
                    out.flush()
                    return
                }

                val sb = StringBuilder()
                sb.append("HTTP/1.1 $statusCode $statusText\r\n")
                sb.append("Content-Type: $ct\r\n")
                if (upstreamLen >= 0L) sb.append("Content-Length: $upstreamLen\r\n")
                if (!contentRange.isNullOrBlank()) sb.append("Content-Range: $contentRange\r\n")
                sb.append("Accept-Ranges: bytes\r\n")
                sb.append("Access-Control-Allow-Origin: *\r\n")
                sb.append("Connection: close\r\n\r\n")
                out.write(sb.toString().toByteArray(Charsets.US_ASCII))
                if (method != "HEAD") copyStream(stream, out)
                out.flush()
            }
        } catch (_: Throwable) {
        } finally {
            try { sock.close() } catch (_: Throwable) {}
        }
    }
}

// =====================================================================================
// 4. BỘ TÌM & GIẢI NÉN PHỤ ĐỀ SONG SONG (THUẦN OKHTTP + EXECUTORS, KHÔNG KOTLINX)
//    - 02 Tiếng Việt + 01 Tiếng Anh từ OpenSubtitles (rest + Stremio v3 fallback)
//    - 02 Tiếng Việt + 01 Tiếng Anh từ SubDL (API key tùy chọn + keyless subdl.com + ZIP)
//    - Dự phòng Wyzie Subs (sub.wyzie.ru - hỗ trợ trực tiếp TMDB/IMDb, keyless)
//    - Tự giải nén .zip / .gz, bỏ qua .rar / .7z, chuẩn hóa UTF-8 / UTF-16 / Windows-1258
// =====================================================================================
private object VidscmovSubtitles {
    private const val SUBDL_API_KEY = "xHeOWlCfS9o4EKmK7OwbeOBIhfbIHr2Y"
    private const val MAX_ARCHIVE_BYTES = 2_097_152
    private const val TARGET_OS_VI = 2
    private const val TARGET_OS_EN = 1
    private const val TARGET_SD_VI = 2
    private const val TARGET_SD_EN = 1
    private const val TARGET_WYZIE_VI = 2
    private const val TARGET_WYZIE_EN = 1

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
            if (norm == "vi") return "vi" to "Tiếng Việt [Vidscmov]"
            if (norm == "en") return "en" to "English [Vidscmov]"
            return norm to "$cleanLabel [Vidscmov]"
        }
        val decoded = runCatching { URLDecoder.decode(url, "UTF-8") }.getOrDefault(url).lowercase()
        val filePart = decoded.substringBefore('?').substringAfterLast('/')
        return when {
            Regex("""(^|[._\-/])(vi|vie|viet|vietnamese)([._\-/]|$)""").containsMatchIn(filePart) ||
                decoded.contains("lang=vi") || decoded.contains("language=vi") || decoded.contains("vietnamese") ->
                "vi" to "Tiếng Việt [Vidscmov]"
            Regex("""(^|[._\-/])(en|eng|english)([._\-/]|$)""").containsMatchIn(filePart) ||
                decoded.contains("lang=en") || decoded.contains("language=en") || decoded.contains("english") ->
                "en" to "English [Vidscmov]"
            else -> {
                val base = filePart.substringBeforeLast('.').replace('_', ' ').replace('-', ' ').trim()
                val tag = if (base.length in 2..20) base.replaceFirstChar { it.uppercase() } else "Sub"
                "other" to "$tag [Vidscmov]"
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
            for (host in TMDB_HOSTS) {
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
            return VidscmovSubServer.hostSubtitle(bestExt, finalSub.toByteArray(Charsets.UTF_8))
        }

        // 2. Giải nén GZIP (OpenSubtitles .gz)
        if (raw.size >= 2 && raw[0] == 0x1F.toByte() && raw[1] == 0x8B.toByte()) {
            return try {
                val unzipped = GZIPInputStream(ByteArrayInputStream(raw)).use { readBoundedBytes(it, MAX_ARCHIVE_BYTES) }
                val text = decodeTextBytes(unzipped)
                if (!looksLikeSubtitle(text)) return null
                VidscmovSubServer.hostSubtitle(detectExt(text), text.toByteArray(Charsets.UTF_8))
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
        return VidscmovSubServer.hostSubtitle(detectExt(text), text.toByteArray(Charsets.UTF_8))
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
                val jsonText = httpGetText(
                    clients,
                    restUrl,
                    mapOf("User-Agent" to "TemporaryUserAgent", "X-User-Agent" to "TemporaryUserAgent")
                ) ?: continue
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
// 5. CÁC HÀM GỌI API HỖ TRỢ (OMDb & Trakt)
// =====================================================================================
private object VidscmovApiServices {
    suspend fun getOmdbData(imdbId: String): String? {
        if (OMDB_API_KEY.isBlank() || OMDB_API_KEY.startsWith("YOUR_")) return null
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
// 6. LỚP PROVIDER CHÍNH VIDSCMOV (vidsrc.mov)
// =====================================================================================
class VidscmovProvider : MainAPI() {
    // mainUrl KHÔNG được là địa chỉ proxy TMDB: CloudStream ghép mainUrl vào trước mọi url không bắt đầu bằng http
    // (vd "vidscmov:tv:1" -> "<proxy>/3/vidscmov:tv:1") làm load() phân tích sai và báo "This provider does not exist".
    override var mainUrl = "https://vidsrc.mov"
    override var name = "Vidscmov"
    override var lang = "en"
    override val hasMainPage = true
    override val supportedTypes = setOf(TvType.Movie, TvType.TvSeries)

    override val mainPage = mainPageOf(
        "/trending/all/day" to "Trending Today",
        "/movie/popular" to "Popular Movies",
        "/tv/popular" to "Popular TV Shows"
    )

    private val mediaMetaCache = ConcurrentHashMap<String, MediaMeta>()

    private val subClients: List<OkHttpClient> by lazy {
        val primary = OkHttpClient.Builder()
            .dns(VidscmovDns.ipv4SystemFirst)
            .protocols(listOf(Protocol.HTTP_1_1))
            .connectTimeout(7, TimeUnit.SECONDS)
            .readTimeout(10, TimeUnit.SECONDS)
            .callTimeout(14, TimeUnit.SECONDS)
            .followRedirects(true)
            .build()

        val dohBuilder = OkHttpClient.Builder()
            .dns(VidscmovDns.dohFirst)
            .protocols(listOf(Protocol.HTTP_1_1))
            .connectTimeout(7, TimeUnit.SECONDS)
            .readTimeout(10, TimeUnit.SECONDS)
            .callTimeout(14, TimeUnit.SECONDS)
            .followRedirects(true)

        runCatching {
            val tm = object : X509TrustManager {
                override fun checkClientTrusted(chain: Array<out X509Certificate>?, authType: String?) {}
                override fun checkServerTrusted(chain: Array<out X509Certificate>?, authType: String?) {}
                override fun getAcceptedIssuers(): Array<X509Certificate> = emptyArray()
            }
            val sc = SSLContext.getInstance("TLS")
            sc.init(null, arrayOf<TrustManager>(tm), SecureRandom())
            dohBuilder.sslSocketFactory(sc.socketFactory, tm)
            dohBuilder.hostnameVerifier(HostnameVerifier { _, _ -> true })
        }

        listOf(primary, dohBuilder.build())
    }

    // Ảnh TMDB qua wsrv.nl (CDN Cloudflare) vì image.tmdb.org hay bị chặn/chập chờn ở Việt Nam
    private fun img(path: String?, size: String = "w500") =
        path?.takeIf { it.isNotEmpty() && it != "null" }?.let { "https://wsrv.nl/?url=image.tmdb.org/t/p/$size$it" }

    private fun poster(path: String?) = img(path, "w500")

    private suspend fun tmdbGet(path: String): String {
        var last: Exception? = null
        val sep = if (path.contains("?")) "&" else "?"
        for (host in TMDB_HOSTS) {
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
            val results = json.optJSONArray("results")
                ?: throw Exception(json.optString("status_message", "TMDB không trả results"))
            val home = mutableListOf<SearchResponse>()
            for (i in 0 until results.length()) {
                val item = results.getJSONObject(i)
                val mediaType = item.optString("media_type", if (request.name.contains("TV")) "tv" else "movie")
                if (mediaType != "movie" && mediaType != "tv") continue
                val id = item.optInt("id", 0)
                if (id == 0) continue
                val title = item.optString("title").ifBlank { item.optString("name") }
                home.add(
                    newMovieSearchResponse(
                        title,
                        "vidscmov:$mediaType:$id",
                        if (mediaType == "tv") TvType.TvSeries else TvType.Movie
                    ) {
                        this.posterUrl = poster(item.optString("poster_path"))
                    }
                )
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
                val title = item.optString("title").ifBlank { item.optString("name") }
                out.add(
                    newMovieSearchResponse(
                        title,
                        "vidscmov:$mediaType:$id",
                        if (mediaType == "tv") TvType.TvSeries else TvType.Movie
                    ) {
                        this.posterUrl = poster(item.optString("poster_path"))
                    }
                )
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
            val title = json.optString("title").ifBlank { json.optString("name") }
            val description = json.optString("overview")
            val poster = poster(json.optString("poster_path"))
            val year = json.optString("release_date").ifBlank { json.optString("first_air_date") }.take(4).toIntOrNull()
            val imdbId = json.optString("imdb_id")
                .ifBlank { json.optJSONObject("external_ids")?.optString("imdb_id").orEmpty() }
                .takeIf { it.startsWith("tt") }

            mediaMetaCache["$mediaType:$tmdbIdInt"] = MediaMeta(
                imdbId = imdbId,
                title = title.takeIf { it.isNotBlank() },
                year = year
            )

            val canonical = "vidscmov:$mediaType:$tmdbIdInt"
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
                            episodes.add(
                                newEpisode("vidscmov:tv:$tmdbIdInt:$sn:$en") {
                                    this.name = ep.optString("name")
                                    this.episode = en
                                    this.season = sn
                                    this.description = ep.optString("overview")
                                    this.posterUrl = img(ep.optString("still_path"), "w300")
                                }
                            )
                        }
                    } catch (e: Exception) {
                        if (e is java.util.concurrent.CancellationException) throw e
                        ClipboardLogger.logAndCopy("Season Load Error", "Season $s: ${e.message}")
                    }
                }
                return newTvSeriesLoadResponse(title, canonical, TvType.TvSeries, episodes) {
                    this.posterUrl = poster
                    this.plot = description
                    this.year = year
                }
            } else {
                return newMovieLoadResponse(title, canonical, TvType.Movie, canonical) {
                    this.posterUrl = poster
                    this.plot = description
                    this.year = year
                }
            }
        } catch (e: Exception) {
            if (e is java.util.concurrent.CancellationException) throw e
            ClipboardLogger.logAndCopy("load Error", "$url -> ${e.message}")
            return null
        }
    }

    // =====================================================================================
    // CÁC HÀM GIẢI MÃ (DECRYPTORS) TỪ VIDSRC — DÙNG android.util.Base64 (AN TOÀN ANDROID 7 API 24)
    // =====================================================================================
    private fun b64Decode(input: String): String {
        val normalized = input.trim().replace("-", "+").replace("_", "/")
        val pad = (4 - normalized.length % 4) % 4
        val padded = if (pad == 0) normalized else normalized + "=".repeat(pad)
        return String(Base64.decode(padded, Base64.DEFAULT), Charsets.UTF_8)
    }

    private fun decodeUrl(encType: String, url: String): String? {
        return when (encType) {
            "NdonQLf1Tzyx7bMG" -> bMGyx71TzQLfdonN(url)
            "sXnL9MQIry" -> Iry9MQXnLs(url)
            "IhWrImMIGL" -> IGLImMhWrI(url)
            "xTyBxQyGTA" -> GTAxQyTyBx(url)
            "ux8qjPHC66" -> C66jPHx8qu(url)
            "eSfH1IRMyL" -> MyL1IRSfHe(url)
            "KJHidj7det" -> detdj7JHiK(url)
            "o2VSUnjnZl" -> nZlUnj2VSo(url)
            "Oi3v1dAlaM" -> laM1dAi3vO(url)
            "TsA2KGDGux" -> GuxKGDsA2T(url)
            "JoAHUMCLXV" -> LXVUMCoAHJ(url)
            else -> null
        }
    }

    private fun bMGyx71TzQLfdonN(a: String): String {
        val b = 3
        val c = mutableListOf<String>()
        var d = 0
        while (d < a.length) {
            c.add(a.substring(d, minOf(d + b, a.length)))
            d += b
        }
        return c.reversed().joinToString("")
    }

    private fun Iry9MQXnLs(a: String): String {
        val b = "pWB9V)[*4I`nJpp?ozyB~dbr9yt!_n4u"
        val d = a.chunked(2).map { Char(it.toInt(16)) }.joinToString("")
        var c = ""
        for (e in d.indices) { c += Char(d[e].code xor b[e % b.length].code) }
        var e = ""
        for (ch in c) { e += Char(ch.code - 3) }
        return b64Decode(e)
    }

    private fun IGLImMhWrI(a: String): String {
        val b = a.reversed()
        val c = b.map {
            when (it) {
                in 'a'..'m', in 'A'..'M' -> it + 13
                in 'n'..'z', in 'N'..'Z' -> it - 13
                else -> it
            }
        }.joinToString("")
        val d = c.reversed()
        return b64Decode(d)
    }

    private fun GTAxQyTyBx(a: String): String {
        val b = a.reversed()
        val c = b.filterIndexed { index, _ -> index % 2 == 0 }
        return b64Decode(c)
    }

    private fun C66jPHx8qu(a: String): String {
        val b = a.reversed()
        val c = "X9a(O;FMV2-7VO5x;Ao:dN1NoFs?j,"
        val d = b.chunked(2).map { Char(it.toInt(16)) }.joinToString("")
        var e = ""
        for (i in d.indices) { e += Char(d[i].code xor c[i % c.length].code) }
        return e
    }

    private fun MyL1IRSfHe(a: String): String {
        val b = a.reversed()
        val c = b.map { Char(it.code - 1) }.joinToString("")
        return c.chunked(2).map { Char(it.toInt(16)) }.joinToString("")
    }

    private fun detdj7JHiK(a: String): String {
        val b = a.substring(10, a.length - 16)
        val c = "3SAY~#%Y(V%>5d/Yg\"\$G[Lh1rK4a;7ok"
        val d = b64Decode(b)
        val e = c.repeat((d.length + c.length - 1) / c.length).substring(0, d.length)
        var f = ""
        for (i in d.indices) { f += Char(d[i].code xor e[i].code) }
        return f
    }

    private fun nZlUnj2VSo(a: String): String {
        val b = mapOf(
            'x' to 'a', 'y' to 'b', 'z' to 'c', 'a' to 'd', 'b' to 'e', 'c' to 'f', 'd' to 'g',
            'e' to 'h', 'f' to 'i', 'g' to 'j', 'h' to 'k', 'i' to 'l', 'j' to 'm', 'k' to 'n',
            'l' to 'o', 'm' to 'p', 'n' to 'q', 'o' to 'r', 'p' to 's', 'q' to 't', 'r' to 'u',
            's' to 'v', 't' to 'w', 'u' to 'x', 'v' to 'y', 'w' to 'z',
            'X' to 'A', 'Y' to 'B', 'Z' to 'C', 'A' to 'D', 'B' to 'E', 'C' to 'F', 'D' to 'G',
            'E' to 'H', 'F' to 'I', 'G' to 'J', 'H' to 'K', 'I' to 'L', 'J' to 'M', 'K' to 'N',
            'L' to 'O', 'M' to 'P', 'N' to 'Q', 'O' to 'R', 'P' to 'S', 'Q' to 'T', 'R' to 'U',
            'S' to 'V', 'T' to 'W', 'U' to 'X', 'V' to 'Y', 'W' to 'Z'
        )
        return a.map { b[it] ?: it }.joinToString("")
    }

    private fun laM1dAi3vO(a: String): String {
        val d = b64Decode(a.reversed())
        var e = ""
        for (ch in d) { e += Char(ch.code - 5) }
        return e
    }

    private fun GuxKGDsA2T(a: String): String {
        val d = b64Decode(a.reversed())
        var e = ""
        for (ch in d) { e += Char(ch.code - 7) }
        return e
    }

    private fun LXVUMCoAHJ(a: String): String {
        val d = b64Decode(a.reversed())
        var e = ""
        for (ch in d) { e += Char(ch.code - 3) }
        return e
    }

    // =====================================================================================
    // 7. WEBVIEW SNIFFER TỐI ƯU TV BOX ANDROID 7 RAM 1GB + BẮT HEADERS, IFRAME & PHỤ ĐỀ GỐC
    // =====================================================================================
    @SuppressLint("SetJavaScriptEnabled")
    private suspend fun sniffStream(
        pageUrl: String,
        referer: String,
        ua: String,
        seen: MutableList<String>,
        capturedSubs: MutableList<NativeSubTrack>
    ): SniffResult? {
        return suspendCoroutine { cont ->
            val handler = Handler(Looper.getMainLooper())
            handler.post {
                val appCtx: Context? = ClipboardLogger.appContext()
                val act = CommonActivity.activity
                val ctx: Context? = act ?: appCtx
                if (ctx == null) {
                    ClipboardLogger.logAndCopy("Sniff", "Không có Context để tạo WebView")
                    cont.resume(null)
                    return@post
                }

                try {
                    val w = 640
                    val h = 360
                    val wv = WebView(ctx)
                    val finished = AtomicBoolean(false)
                    val inspecting = AtomicBoolean(false)
                    val seenSubUrls = Collections.synchronizedSet(HashSet<String>())
                    val subFrameOrigins = Collections.synchronizedList(ArrayList<String>(12))
                    val originRegex = Regex("""^(https?://[^/]+)""", RegexOption.IGNORE_CASE)
                    val tokenParamRegex = Regex("""[?&](cast_token|token)=([^&#]+)""")
                    val targetHost = Regex("""^https?://([^/]+)""").find(pageUrl)?.groupValues?.get(1).orEmpty()
                    var observedToken: Pair<String, String>? = null
                    var observedTokenHost: String? = null

                    fun recordOrigin(rawUrl: String?) {
                        val u = rawUrl?.trim().orEmpty()
                        val orig = originRegex.find(u)?.groupValues?.get(1)?.trimEnd('/') ?: return
                        val low = orig.lowercase()
                        if (low.contains("google") || low.contains("gstatic") || low.contains("cloudflare") ||
                            low.contains("jsdelivr") || low.contains("unpkg") || low.contains("cdnjs") ||
                            low.contains("doubleclick") || low.contains("analytics") || low.contains("fonts.")
                        ) return
                        synchronized(subFrameOrigins) {
                            subFrameOrigins.remove(orig)
                            subFrameOrigins.add(0, orig)
                            if (subFrameOrigins.size > 12) subFrameOrigins.removeAt(subFrameOrigins.lastIndex)
                        }
                    }

                    fun recordToken(rawUrl: String) {
                        val m = tokenParamRegex.find(rawUrl) ?: return
                        val key = m.groupValues[1]
                        val valStr = m.groupValues[2]
                        if (valStr.length < 16) return
                        val host = Regex("""^https?://([^/:]+)""", RegexOption.IGNORE_CASE)
                            .find(rawUrl)?.groupValues?.get(1)?.lowercase()
                        synchronized(subFrameOrigins) {
                            observedToken = key to valStr
                            observedTokenHost = host
                        }
                    }

                    fun recordNativeSub(rawUrl: String, rawLabel: String = "") {
                        val u = rawUrl.trim()
                        if (!u.startsWith("http://") && !u.startsWith("https://")) return
                        val low = u.lowercase()
                        if (low.contains("thumb") || low.contains("sprite") || low.contains("storyboard") ||
                            low.contains("preview") || low.contains("trickplay") || low.endsWith(".bif")
                        ) return
                        if (!seenSubUrls.add(u)) return
                        val (langCode, displayLabel) = VidscmovSubtitles.guessLangFromUrlOrLabel(u, rawLabel)
                        synchronized(capturedSubs) {
                            if (capturedSubs.size < 20) {
                                capturedSubs.add(NativeSubTrack(u, displayLabel, langCode))
                            }
                        }
                        ClipboardLogger.logAndCopy("WebView Sub", "$displayLabel -> ${u.take(120)}")
                    }

                    fun finish(res: SniffResult?) {
                        if (!finished.compareAndSet(false, true)) return
                        handler.removeCallbacksAndMessages(null)
                        try {
                            wv.stopLoading()
                            wv.loadUrl("about:blank")
                            wv.removeAllViews()
                            (wv.parent as? ViewGroup)?.removeView(wv)
                            wv.destroy()
                        } catch (_: Throwable) {}
                        cont.resume(res)
                    }

                    fun inspectDomTracksAndFinish(
                        streamUrl: String,
                        reqHeaders: Map<String, String>,
                        cookieStr: String
                    ) {
                        if (!inspecting.compareAndSet(false, true)) return
                        fun buildResult(): SniffResult {
                            val (subSnap, tokSnap, tokHostSnap) = synchronized(subFrameOrigins) {
                                Triple(subFrameOrigins.toList(), observedToken, observedTokenHost)
                            }
                            return SniffResult(
                                url = streamUrl,
                                requestHeaders = reqHeaders,
                                cookie = cookieStr,
                                subFrameOrigins = subSnap,
                                tokenParam = tokSnap,
                                tokenHost = tokHostSnap
                            )
                        }
                        try {
                            wv.evaluateJavascript(
                                """(function(){
                                    try{
                                        var out={tracks:[],iframes:[]};
                                        var ts=document.querySelectorAll('track[src]');
                                        for(var i=0;i<ts.length;i++){
                                            var k=(ts[i].kind||'').toLowerCase();
                                            if(k==='thumbnails'||k==='chapters'||k==='metadata') continue;
                                            out.tracks.push((ts[i].label||ts[i].srclang||'')+'|'+ts[i].src);
                                        }
                                        var ifs=document.querySelectorAll('iframe[src]');
                                        for(var j=0;j<ifs.length;j++){
                                            if(ifs[j].src) out.iframes.push(ifs[j].src);
                                        }
                                        return JSON.stringify(out);
                                    }catch(e){return '{"tracks":[],"iframes":[]}';}
                                })();"""
                            ) { raw ->
                                runCatching {
                                    val cleaned = raw?.trim()?.removeSurrounding("\"")
                                        ?.replace("\\\"", "\"")
                                        ?.replace("\\\\", "\\")
                                        ?: "{}"
                                    val obj = JSONObject(cleaned)
                                    val arr = obj.optJSONArray("tracks")
                                    if (arr != null) {
                                        for (i in 0 until arr.length()) {
                                            val pair = arr.optString(i)
                                            val sep = pair.indexOf('|')
                                            if (sep >= 0) {
                                                recordNativeSub(pair.substring(sep + 1), pair.substring(0, sep))
                                            }
                                        }
                                    }
                                    val ifs = obj.optJSONArray("iframes")
                                    if (ifs != null) {
                                        for (j in 0 until ifs.length()) {
                                            recordOrigin(ifs.optString(j))
                                        }
                                    }
                                }
                                finish(buildResult())
                            }
                            handler.postDelayed({ finish(buildResult()) }, 600L)
                        } catch (_: Throwable) {
                            finish(buildResult())
                        }
                    }

                    val streamRegex = Regex(
                        """\.m3u8|\.mpd|master\.txt|/plp?/[A-Za-z0-9_-]{32,}|/pla/[A-Za-z0-9_-]{32,}""",
                        RegexOption.IGNORE_CASE
                    )
                    val subRegex = Regex("""\.(vtt|srt|ass|ssa)(\?|$)""", RegexOption.IGNORE_CASE)
                    val heavyAssetRegex = Regex("""\.(png|jpe?g|webp|gif|svg|ico|woff2?|ttf|otf|eot)(\?|$)""", RegexOption.IGNORE_CASE)
                    val antiWvRegex = Regex(
                        """(?:disable-devtool|wvdetect|wv_beacon\.php|aclib\.js|adcheck\.js)""",
                        RegexOption.IGNORE_CASE
                    )
                    val subFrameHintRegex = Regex(
                        """/(?:embed|player|movie|tv|watch|e|v|iframe)/""",
                        RegexOption.IGNORE_CASE
                    )
                    val junkRegex = Regex("""\.(css|png|jpe?g|webp|gif|svg|ico|woff2?|ttf|otf|eot)(\?|$)""", RegexOption.IGNORE_CASE)
                    val emptyResp = { WebResourceResponse("text/plain", "utf-8", ByteArrayInputStream(ByteArray(0))) }
                    val emptyJsResp = { WebResourceResponse("application/javascript", "utf-8", ByteArrayInputStream(ByteArray(0))) }

                    wv.settings.apply {
                        javaScriptEnabled = true
                        domStorageEnabled = true
                        mediaPlaybackRequiresUserGesture = false
                        blockNetworkImage = true
                        loadsImagesAutomatically = false
                        cacheMode = WebSettings.LOAD_NO_CACHE
                        javaScriptCanOpenWindowsAutomatically = false
                        setSupportMultipleWindows(false)
                        userAgentString = ua
                        mixedContentMode = WebSettings.MIXED_CONTENT_ALWAYS_ALLOW
                    }
                    runCatching {
                        val cm = CookieManager.getInstance()
                        cm.setAcceptCookie(true)
                        cm.setAcceptThirdPartyCookies(wv, true)
                    }

                    // Chặn popup quảng cáo & mọi hộp thoại JS
                    wv.webChromeClient = object : WebChromeClient() {
                        override fun onCreateWindow(
                            view: WebView?,
                            isDialog: Boolean,
                            isUserGesture: Boolean,
                            resultMsg: Message?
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

                    val fakePopup = "try{window.open=function(){return {closed:false,focus:function(){},close:function(){},blur:function(){}}};}catch(e){}"
                    val clickJs = "(function(){function fire(el){if(!el)return;try{el.click();}catch(e){}}" +
                        "fire(document.getElementById('bigPlay'));" +
                        "fire(document.querySelector('.jw-icon-display,.jw-display-icon-container,.jw-bigplay,[aria-label=Play],.vjs-big-play-button,.play-btn'));" +
                        "var v=document.querySelector('video');if(v){v.muted=true;var p=v.play();if(p&&p.catch)p.catch(function(){});}})();"

                    var taps = 0
                    fun tap() {
                        if (finished.get() || inspecting.get()) return
                        taps++
                        try {
                            wv.evaluateJavascript(fakePopup + clickJs, null)
                            val t = SystemClock.uptimeMillis()
                            val d = MotionEvent.obtain(t, t, MotionEvent.ACTION_DOWN, w / 2f, h / 2f, 0)
                            val u = MotionEvent.obtain(t, t + 60, MotionEvent.ACTION_UP, w / 2f, h / 2f, 0)
                            wv.dispatchTouchEvent(d)
                            wv.dispatchTouchEvent(u)
                            d.recycle()
                            u.recycle()
                        } catch (_: Throwable) {}
                        if (taps < 25) handler.postDelayed({ tap() }, 1500L)
                    }

                    wv.webViewClient = object : WebViewClient() {
                        override fun shouldInterceptRequest(view: WebView?, request: WebResourceRequest?): WebResourceResponse? {
                            if (finished.get()) return emptyResp()
                            val u = request?.url?.toString() ?: return null
                            if (!u.startsWith("http://") && !u.startsWith("https://")) return null

                            // Chặn script chống WebView / anti-devtool / quảng cáo nhẹ
                            if (antiWvRegex.containsMatchIn(u)) {
                                return emptyJsResp()
                            }

                            val hdrs = runCatching { request.requestHeaders?.toMap().orEmpty() }.getOrDefault(emptyMap())
                            for ((k, v) in hdrs) {
                                if (k.equals("Referer", true) || k.equals("Origin", true)) {
                                    if (!v.contains("stellarconductornexus.com", true)) {
                                        recordOrigin(v)
                                    }
                                }
                            }
                            if (subFrameHintRegex.containsMatchIn(u) && !u.contains("stellarconductornexus.com", true)) {
                                recordOrigin(u)
                            }
                            if (u.contains("token=")) {
                                recordToken(u)
                            }

                            if (subRegex.containsMatchIn(u)) {
                                recordNativeSub(u)
                                return null
                            }

                            // KHÔNG chặn /staticp/*.jpg (segment HLS ngụy trang ảnh của /plp/)
                            if (heavyAssetRegex.containsMatchIn(u) &&
                                !u.contains("/staticp/", ignoreCase = true) &&
                                !streamRegex.containsMatchIn(u)
                            ) {
                                return emptyResp()
                            }

                            if (!junkRegex.containsMatchIn(u)) {
                                synchronized(seen) {
                                    if (seen.size < 80) seen.add(u.take(220))
                                }
                            }

                            if (streamRegex.containsMatchIn(u) && !u.contains("/embed/iframe_player/")) {
                                recordToken(u)
                                val ck = runCatching { CookieManager.getInstance().getCookie(u).orEmpty() }.getOrDefault("")
                                handler.post { inspectDomTracksAndFinish(u, hdrs, ck) }
                            }
                            return null
                        }

                        // Chặn mọi chuyển hướng sang trang quảng cáo
                        override fun shouldOverrideUrlLoading(view: WebView?, request: WebResourceRequest?): Boolean {
                            val u = request?.url?.toString() ?: return false
                            val ok = u.startsWith(pageUrl.substringBefore("?")) ||
                                u.contains("stellarconductornexus.com") ||
                                (targetHost.isNotEmpty() && u.contains(targetHost))
                            if (!ok) {
                                synchronized(seen) {
                                    if (seen.size < 80) seen.add("BLOCKED NAV: " + u.take(160))
                                }
                            }
                            return !ok
                        }

                        override fun onPageFinished(view: WebView?, url: String?) {
                            if (!finished.get()) {
                                handler.postDelayed({ tap() }, 800L)
                            }
                        }
                    }

                    // Gắn ngoài màn hình (640x360) để WebView nhận chạm thật nhưng tiết kiệm RAM 1GB
                    wv.measure(
                        View.MeasureSpec.makeMeasureSpec(w, View.MeasureSpec.EXACTLY),
                        View.MeasureSpec.makeMeasureSpec(h, View.MeasureSpec.EXACTLY)
                    )
                    wv.layout(0, 0, w, h)
                    wv.translationX = -4000f
                    try {
                        act?.addContentView(wv, ViewGroup.LayoutParams(w, h))
                    } catch (_: Throwable) {}

                    handler.postDelayed({ finish(null) }, 45_000L)
                    wv.loadUrl(pageUrl, mapOf("Referer" to referer))
                } catch (e: Throwable) {
                    ClipboardLogger.error("Sniff Exception", "WebView lỗi", e)
                    cont.resume(null)
                }
            }
        }
    }

    // =====================================================================================
    // 8. HÀM CHÍNH: LOAD LINKS
    //    vidsrc.mov -> vidsrc.sh -> stellarconductornexus.com (embed) -> player (WebView)
    //    -> pre-seed & phát qua VidscmovLocalProxy (127.0.0.1) chống lỗi ExoPlayer 2004 (403)
    //    + tải song song phụ đề 2 VI + 1 EN (OpenSubs, SubDL, Wyzie) + track WebView
    // =====================================================================================
    private fun cleanJsUrl(s: String) = s.replace("\\u0026", "&").replace("\\/", "/").replace("&amp;", "&")

    private fun absUrl(base: String, u: String): String {
        if (u.startsWith("http")) return u
        if (u.startsWith("//")) return "https:$u"
        val host = Regex("""^(https?://[^/]+)""").find(base)?.groupValues?.get(1) ?: return u
        return if (u.startsWith("/")) host + u else "$host/$u"
    }

    override suspend fun loadLinks(
        data: String,
        isCasting: Boolean,
        subtitleCallback: (SubtitleFile) -> Unit,
        callback: (ExtractorLink) -> Unit
    ): Boolean {
        ClipboardLogger.reset("=== Vidscmov loadLinks: $data ===")
        val ref = parseRef(data)
        if (ref == null) {
            ClipboardLogger.logAndCopy("Error", "Invalid data format: $data")
            return false
        }
        val type = ref.type
        val tmdbId = ref.id
        val season = ref.season
        val episode = ref.episode
        val isTv = type == "tv"
        if (isTv && (season == null || episode == null)) {
            ClipboardLogger.logAndCopy("Error", "Thiếu season/episode: $data")
            return false
        }

        VidscmovApiServices.sendTraktScrobble("start", type, tmdbId, 0f, season, episode)

        val cachedMeta = mediaMetaCache["$type:$tmdbId"]
        val subPool = Executors.newFixedThreadPool(3)
        val subFutures = VidscmovSubtitles.submitAll(
            pool = subPool,
            clients = subClients,
            tmdbId = tmdbId,
            cachedMeta = cachedMeta,
            season = season,
            episode = episode,
            isTv = isTv
        )

        val shEmbed = if (!isTv) {
            "https://vidsrc.sh/embed/movie/$tmdbId/"
        } else {
            "https://vidsrc.sh/embed/tv/$tmdbId/$season/$episode/"
        }
        val srcApi = if (!isTv) {
            "https://vidsrc.sh/vs_src.php?type=movie&id=$tmdbId"
        } else {
            "https://vidsrc.sh/vs_src.php?type=tv&id=$tmdbId&season=$season&episode=$episode"
        }

        val capturedSubs = mutableListOf<NativeSubTrack>()
        var bestSniff: SniffResult? = null
        var bestPreseed: VidscmovLocalProxy.PreseedResult? = null
        var refererForWv = "https://stellarconductornexus.com/"

        try {
            // Token vs/stream hết hạn nhanh hoặc dính 403 -> thử tối đa 2 lần, mỗi lần lấy token mới
            for (attempt in 1..2) {
                try {
                    val r2 = app.get(
                        srcApi,
                        headers = mapOf(
                            "User-Agent" to BROWSER_UA,
                            "Accept" to "application/json",
                            "Referer" to shEmbed,
                            "Origin" to "https://vidsrc.sh"
                        )
                    )
                    val if2 = Regex("""["']src["']\s*:\s*["']([^"']+)["']""").find(r2.text)?.groupValues?.get(1)?.let { cleanJsUrl(it) }
                    if (if2 == null) {
                        ClipboardLogger.logAndCopy("Error", "Lần $attempt: vs_src.php HTTP ${r2.code}: ${r2.text.take(200)}")
                        continue
                    }
                    val r3 = app.get(if2, headers = mapOf("User-Agent" to BROWSER_UA, "Referer" to "https://vidsrc.sh/"))
                    val pu = Regex("""["']playerUrl["']\s*:\s*["']([^"']+)["']""").find(r3.text)?.groupValues?.get(1)
                    val target = pu?.let { absUrl(if2, cleanJsUrl(it)) } ?: if2
                    refererForWv = if2
                    val pageOrigin = Regex("""^(https?://[^/]+)""").find(refererForWv)?.groupValues?.get(1)
                        ?: "https://stellarconductornexus.com"
                    ClipboardLogger.logAndCopy("Lần $attempt", "Mở WebView: ${target.take(120)}")
                    val seen = mutableListOf<String>()
                    val sniff = sniffStream(target, refererForWv, BROWSER_UA, seen, capturedSubs)
                    val seenSize = synchronized(seen) { seen.size }
                    if (sniff == null) {
                        ClipboardLogger.logAndCopy("Lần $attempt kết quả", "url=null | requests=$seenSize")
                        val sample = synchronized(seen) { seen.take(30).joinToString("\n") }
                        ClipboardLogger.logAndCopy("Error", "Lần $attempt không bắt được stream. Requests:\n$sample")
                        continue
                    }

                    val capRef = sniff.requestHeaders.entries.firstOrNull { it.key.equals("Referer", true) }?.value.orEmpty()
                    val capOrig = sniff.requestHeaders.entries.firstOrNull { it.key.equals("Origin", true) }?.value.orEmpty()
                    ClipboardLogger.logAndCopy(
                        "Lần $attempt kết quả",
                        "url=${sniff.url} | ref=${capRef.ifEmpty { "-" }} | orig=${capOrig.ifEmpty { "-" }} | subFrames=${sniff.subFrameOrigins.take(4)} | tok=${sniff.tokenParam?.first ?: "-"} | requests=$seenSize"
                    )

                    val session = VidscmovLocalProxy.createSession(sniff, pageOrigin)
                    val preseed = VidscmovLocalProxy.preseedManifest(session, sniff.url)
                    ClipboardLogger.logAndCopy(
                        "Proxy Lần $attempt",
                        "ok=${preseed.ok} http=${preseed.httpCode} profile=${preseed.profileName} client=${preseed.clientName} bytes=${preseed.rawSize} master=${preseed.isMaster} sepAudio=${preseed.hasSeparateAudio}"
                    )

                    if (bestSniff == null || preseed.ok) {
                        bestSniff = sniff
                        bestPreseed = preseed
                    }
                    if (preseed.ok) break
                    if (attempt == 1 && preseed.httpCode in listOf(401, 403, 404, 410)) {
                        ClipboardLogger.logAndCopy("Proxy Retry", "HTTP ${preseed.httpCode} — thử lần 2 lấy token/server mới")
                    }
                } catch (e: Exception) {
                    if (e is java.util.concurrent.CancellationException) throw e
                    ClipboardLogger.error("Attempt $attempt", "Lỗi bắt stream", e)
                }
            }

            val origin = Regex("""^(https?://[^/]+)""").find(refererForWv)?.groupValues?.get(1)
                ?: "https://stellarconductornexus.com"
            val subHeaders = bestPreseed?.winningHeaders?.takeIf { it.isNotEmpty() } ?: mapOf(
                "User-Agent" to BROWSER_UA,
                "Referer" to "$origin/",
                "Origin" to origin
            )

            // Thu gom & phát phụ đề theo thứ tự ưu tiên: VI ngoài -> VI WebView -> EN ngoài -> EN WebView -> khác
            val extSubs = VidscmovSubtitles.collectAndSort(subFutures)
            val nativeSnapshot = synchronized(capturedSubs) { capturedSubs.toList() }
            val emittedUrls = HashSet<String>()
            var subCount = 0
            fun emitSub(label: String, url: String) {
                if (url.isBlank() || !emittedUrls.add(url)) return
                subtitleCallback.invoke(SubtitleFile(label, url))
                subCount++
            }

            for (s in extSubs.filter { it.langCode == "vi" }) {
                emitSub(s.label, s.url)
            }
            for (n in nativeSnapshot.filter { it.langCode == "vi" }) {
                val hosted = VidscmovSubtitles.hostExternalOrKeep(subClients, n.url, subHeaders, season, episode, "WebView-VI")
                emitSub(n.label, hosted)
            }
            for (s in extSubs.filter { it.langCode == "en" }) {
                emitSub(s.label, s.url)
            }
            for (n in nativeSnapshot.filter { it.langCode == "en" }.take(2)) {
                val hosted = VidscmovSubtitles.hostExternalOrKeep(subClients, n.url, subHeaders, season, episode, "WebView-EN")
                emitSub(n.label, hosted)
            }
            for (n in nativeSnapshot.filter { it.langCode != "vi" && it.langCode != "en" }.take(4)) {
                val hosted = VidscmovSubtitles.hostExternalOrKeep(subClients, n.url, subHeaders, season, episode, "WebView-Sub")
                emitSub(n.label, hosted)
            }

            ClipboardLogger.logAndCopy(
                "SUBS Done",
                "Đã nạp $subCount phụ đề (ext=${extSubs.size}, webview=${nativeSnapshot.size}, ưu tiên VI -> EN)"
            )

            val sniff = bestSniff
            val preseed = bestPreseed
            if (sniff == null || preseed == null) {
                ClipboardLogger.logAndCopy("Error", "Không lấy được link stream sau 2 lần thử.")
                return false
            }

            VidscmovApiServices.sendTraktScrobble("stop", type, tmdbId, 100f, season, episode)

            val directHeaders = preseed.winningHeaders
            val directRef = preseed.winningReferer
            val isDash = preseed.isDash || sniff.url.contains(".mpd", ignoreCase = true)

            if (isDash) {
                if (preseed.ok) {
                    callback.invoke(
                        newExtractorLink(
                            source = this.name,
                            name = "Vidscmov Proxy (DASH)",
                            url = preseed.proxyUrl,
                            type = ExtractorLinkType.DASH
                        ) {
                            this.referer = ""
                            this.quality = Qualities.Unknown.value
                            this.headers = emptyMap()
                        }
                    )
                }
                callback.invoke(
                    newExtractorLink(
                        source = this.name,
                        name = "Vidscmov Direct (DASH)",
                        url = sniff.url,
                        type = ExtractorLinkType.DASH
                    ) {
                        this.referer = directRef
                        this.quality = Qualities.Unknown.value
                        this.headers = directHeaders
                    }
                )
                return true
            }

            suspend fun emitDirectHls() {
                callback.invoke(
                    newExtractorLink(
                        source = this.name,
                        name = "Vidscmov Direct",
                        url = sniff.url,
                        type = ExtractorLinkType.M3U8
                    ) {
                        this.referer = directRef
                        this.quality = Qualities.Unknown.value
                        this.headers = directHeaders
                    }
                )
            }

            if (!preseed.ok) {
                // Nếu proxy chưa lấy được 200 (vd token kén TLS fingerprint), ưu tiên Direct trước rồi tới Proxy
                emitDirectHls()
                callback.invoke(
                    newExtractorLink(
                        source = this.name,
                        name = "Vidscmov Proxy",
                        url = preseed.proxyUrl,
                        type = ExtractorLinkType.M3U8
                    ) {
                        this.referer = ""
                        this.quality = Qualities.Unknown.value
                        this.headers = emptyMap()
                    }
                )
                return true
            }

            var emittedHls = 0
            if (preseed.isMaster && !preseed.hasSeparateAudio) {
                runCatching {
                    M3u8Helper.generateM3u8(
                        source = this.name,
                        streamUrl = preseed.proxyUrl,
                        referer = "",
                        headers = emptyMap()
                    ).forEach { link ->
                        callback.invoke(link)
                        emittedHls++
                    }
                }
            }

            if (emittedHls == 0) {
                callback.invoke(
                    newExtractorLink(
                        source = this.name,
                        name = "Vidscmov Proxy",
                        url = preseed.proxyUrl,
                        type = ExtractorLinkType.M3U8
                    ) {
                        this.referer = ""
                        this.quality = Qualities.Unknown.value
                        this.headers = emptyMap()
                    }
                )
            }

            // Luôn kèm thêm 1 nguồn dự phòng Direct với đúng cặp Referer/Origin đã thắng 200
            emitDirectHls()
            return true
        } finally {
            subPool.shutdownNow()
            ClipboardLogger.flushNow()
        }
    }
}

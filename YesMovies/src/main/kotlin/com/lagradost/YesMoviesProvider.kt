package com.lagradost

import android.annotation.SuppressLint
import android.content.Context
import android.graphics.Bitmap
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.view.MotionEvent
import android.view.View
import android.view.ViewGroup
import android.webkit.CookieManager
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
import com.lagradost.cloudstream3.CommonActivity
import com.lagradost.cloudstream3.SubtitleFile
import com.lagradost.cloudstream3.utils.ExtractorLink
import com.lagradost.cloudstream3.utils.ExtractorLinkType
import com.lagradost.cloudstream3.utils.M3u8Helper
import com.lagradost.cloudstream3.utils.Qualities
import com.lagradost.cloudstream3.utils.newExtractorLink
import okhttp3.OkHttpClient
import okhttp3.Request
import org.jsoup.Jsoup
import org.jsoup.nodes.Document
import org.jsoup.nodes.Element
import java.io.ByteArrayInputStream
import java.net.URLEncoder
import java.util.Collections
import java.util.concurrent.Callable
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors
import java.util.concurrent.Future
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.coroutines.resume
import kotlin.coroutines.suspendCoroutine

class YesMoviesProvider : MainAPI() {
    override var mainUrl = "https://yesmovies.press"
    override var name = "YesMovies"
    override val hasMainPage = true
    override var lang = "en"
    override val hasDownloadSupport = true
    override val supportedTypes = setOf(TvType.Movie, TvType.TvSeries)

    private val userAgent =
        "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/137.0.0.0 Safari/537.36"

    private val mapper = jacksonObjectMapper()

    // TMDB Hosts dự phòng chống chặn DNS
    private val tmdbHosts = listOf(
        "https://tmdb-proxy.silentmist3590.workers.dev/3",
        "https://api.tmdb.org/3"
    )
    private val tmdbApiKey = "8476a7ab80ad76f0936744df0430e67c"

    private val metaCache = ConcurrentHashMap<Int, CachedMeta>()

    @Volatile
    private var cfBlockedUntilMs: Long = 0L

    private val cfProbing = AtomicBoolean(false)

    private val fastClient: OkHttpClient by lazy {
        app.baseClient.newBuilder()
            .connectTimeout(3, TimeUnit.SECONDS)
            .readTimeout(4, TimeUnit.SECONDS)
            .callTimeout(5, TimeUnit.SECONDS)
            .followRedirects(true)
            .build()
    }

    private val probeClient: OkHttpClient by lazy {
        app.baseClient.newBuilder()
            .connectTimeout(6, TimeUnit.SECONDS)
            .readTimeout(10, TimeUnit.SECONDS)
            .callTimeout(12, TimeUnit.SECONDS)
            .followRedirects(true)
            .build()
    }

    override val mainPage = mainPageOf(
        "featured-movies" to "Featured Movies",
        "popular-movies" to "Popular Movies",
        "top-rated-movies" to "Top Rated Movies",
        "upcoming-movies" to "Upcoming Movies",
        "popular-tv-shows" to "Popular TV Shows",
        "airing-today" to "Airing Today",
        "top-rated" to "Top Rated TV Series"
    )

    data class PlayData(
        @JsonProperty("playUrl") val playUrl: String,
        @JsonProperty("tmdbId") val tmdbId: Int? = null,
        @JsonProperty("imdbId") val imdbId: String? = null,
        @JsonProperty("type") val type: String, // "movie" hoặc "tv"
        @JsonProperty("season") val season: Int? = null,
        @JsonProperty("episode") val episode: Int? = null,
        @JsonProperty("title") val title: String? = null,
        @JsonProperty("showTitle") val showTitle: String? = null,
        @JsonProperty("year") val year: Int? = null
    )

    private data class CachedMeta(
        val imdbId: String?,
        val title: String?,
        val year: Int?
    )

    private data class StaticSource(
        val url: String,
        val label: String,
        val referer: String,
        val qualityHint: Int,
        val forceM3u8: Boolean = false
    )

    private data class StreamCandidate(
        val url: String,
        val referer: String,
        val label: String,
        val qualityHint: Int,
        val isM3u8Hint: Boolean,
        val isMp4Hint: Boolean
    )

    private data class ProbedStream(
        val candidate: StreamCandidate,
        val isAlive: Boolean,
        val isHls: Boolean,
        val isMasterPlaylist: Boolean
    )

    private data class SniffResult(
        val url: String,
        val referer: String,
        val origin: String,
        val ua: String,
        val cookie: String,
        val subs: List<Pair<String, String>> = emptyList()
    )

    private val adHosts = listOf(
        "talcoseliukiu.com", "createlouisville.org", "ay267.com", "pyppo.com",
        "dtscout.com", "histats.com", "llvpn.com", "popads.net",
        "doubleclick.net", "googlesyndication.com", "googleadservices.com",
        "onclickads.net", "propellerads.com", "popcash.net",
        "adsterra.com", "adcash.com", "rapidadexchange.com", "youradexchange.com",
        "adexchangerapid.com", "googletagmanager.com", "googletagservices.com",
        "bufingarribes.com", "meatusbyway.cfd", "churromisos.com"
    )

    // ==========================================
    // KHỐI BẮT LINK SNIFFSTREAM VỚI WEBVIEW ẨN (ĐA CHẤT LƯỢNG + FULL HEADERS + SUBS)
    // ==========================================
    @SuppressLint("SetJavaScriptEnabled")
    private suspend fun sniffStream(
        pageUrl: String,
        initialReferer: String,
        ua: String,
        seen: MutableList<String>
    ): List<SniffResult> {
        return suspendCoroutine { cont ->
            val handler = Handler(Looper.getMainLooper())
            handler.post {
                val appCtx: Context? = ClipboardLogger.appContext()
                val act = CommonActivity.activity
                val ctx: Context? = act ?: appCtx
                if (ctx == null) {
                    ClipboardLogger.logAndCopy("Sniff", "Không có Context để tạo WebView")
                    cont.resume(emptyList())
                    return@post
                }
                try {
                    val w = 1080
                    val h = 1920
                    val wv = WebView(ctx)
                    var finished = false
                    var lastPlayerUrl = initialReferer
                    var finishScheduled = false

                    val capturedStreams = Collections.synchronizedList(mutableListOf<SniffResult>())
                    val seenStreamUrls = Collections.synchronizedSet(mutableSetOf<String>())
                    val foundSubs = Collections.synchronizedList(mutableListOf<Pair<String, String>>())
                    val seenSubUrls = Collections.synchronizedSet(mutableSetOf<String>())

                    try {
                        val cm = CookieManager.getInstance()
                        cm.setAcceptCookie(true)
                        cm.setAcceptThirdPartyCookies(wv, true)
                    } catch (_: Throwable) {
                    }

                    fun finishNow() {
                        if (finished) return
                        finished = true
                        handler.removeCallbacksAndMessages(null)
                        val out = synchronized(capturedStreams) {
                            val subsSnap = synchronized(foundSubs) { foundSubs.toList() }
                            capturedStreams.map { it.copy(subs = subsSnap) }
                        }
                        try {
                            wv.stopLoading()
                            (wv.parent as? ViewGroup)?.removeView(wv)
                            wv.destroy()
                        } catch (_: Exception) {
                        }
                        cont.resume(out)
                    }

                    val streamRegex = Regex(
                        """\.m3u8|\.mpd|master\.txt|\.mp4(\?|$|#)|svsoapp\.nontongo\.win|/bl/|/hls2/|/cdn/""",
                        RegexOption.IGNORE_CASE
                    )
                    val subUrlRegex = Regex("""\.(vtt|srt)(\?|$|#)""", RegexOption.IGNORE_CASE)
                    val junkRegex = Regex("""\.(css|png|jpe?g|gif|svg|ico|woff2?|ttf)(\?|$)""", RegexOption.IGNORE_CASE)

                    wv.settings.apply {
                        javaScriptEnabled = true
                        domStorageEnabled = true
                        mediaPlaybackRequiresUserGesture = false
                        javaScriptCanOpenWindowsAutomatically = false
                        setSupportMultipleWindows(false)
                        userAgentString = ua
                        mixedContentMode = WebSettings.MIXED_CONTENT_ALWAYS_ALLOW
                    }

                    wv.webChromeClient = object : WebChromeClient() {
                        override fun onCreateWindow(
                            view: WebView?,
                            isDialog: Boolean,
                            isUserGesture: Boolean,
                            resultMsg: android.os.Message?
                        ): Boolean = false
                    }

                    val fakePopup =
                        "try{window.open=function(){return {closed:false,focus:function(){},close:function(){},blur:function(){}}};}catch(e){}"
                    val clickJs = "(function(){" +
                        "try{document.querySelectorAll('iframe:not(#my-video):not(#playerFrame),div[style*=\"z-index: 999999\"]').forEach(function(e){e.remove();});}catch(e){}" +
                        "function fire(el){if(!el)return;try{el.click();}catch(e){}}" +
                        "fire(document.getElementById('bigPlay'));" +
                        "fire(document.querySelector('.jw-icon-display,.jw-display-icon-container,.jw-bigplay,[aria-label=Play],button[aria-label=Play],.vjs-big-play-button,.play-btn,#playBtn'));" +
                        "fire(document.getElementById('my-video'));" +
                        "var v=document.querySelector('video');if(v){v.muted=true;var p=v.play();if(p&&p.catch)p.catch(function(){});}" +
                        "})();"

                    var taps = 0
                    fun tap() {
                        if (finished) return
                        taps++
                        try {
                            wv.evaluateJavascript(fakePopup + clickJs, null)
                            val t = SystemClock.uptimeMillis()
                            val d = MotionEvent.obtain(t, t, MotionEvent.ACTION_DOWN, w / 2f, h / 2f, 0)
                            val u = MotionEvent.obtain(t, t + 60, MotionEvent.ACTION_UP, w / 2f, h / 2f, 0)
                            wv.dispatchTouchEvent(d)
                            wv.dispatchTouchEvent(u)
                            d.recycle(); u.recycle()
                        } catch (_: Exception) {
                        }
                        if (taps < 22) handler.postDelayed({ tap() }, 1500)
                    }

                    wv.webViewClient = object : WebViewClient() {
                        override fun onPageStarted(view: WebView?, url: String?, favicon: Bitmap?) {
                            if (url != null && adHosts.none { url.contains(it, ignoreCase = true) }) {
                                lastPlayerUrl = url
                            }
                        }

                        override fun shouldInterceptRequest(view: WebView?, request: WebResourceRequest?): WebResourceResponse? {
                            val u = request?.url?.toString() ?: return null
                            if (adHosts.any { u.contains(it, ignoreCase = true) }) {
                                return WebResourceResponse("text/plain", "UTF-8", ByteArrayInputStream(ByteArray(0)))
                            }

                            val reqHeaders = request.requestHeaders ?: emptyMap()
                            if (!junkRegex.containsMatchIn(u) && seen.size < 100) {
                                val refLog = reqHeaders["Referer"] ?: reqHeaders["referer"] ?: ""
                                seen.add("${u.take(200)} | Ref=${refLog.take(60)}")
                            }

                            if (subUrlRegex.containsMatchIn(u) && !u.contains("loading.", ignoreCase = true)) {
                                if (seenSubUrls.add(u)) {
                                    foundSubs.add(guessWebSubLabel(u) to u)
                                }
                            }

                            if (streamRegex.containsMatchIn(u) &&
                                !u.contains("loading.gif", ignoreCase = true) &&
                                !u.contains("/embed/iframe_player/", ignoreCase = true)
                            ) {
                                if (seenStreamUrls.add(u)) {
                                    val ref = reqHeaders["Referer"] ?: reqHeaders["referer"]
                                        ?: lastPlayerUrl.ifBlank { initialReferer }
                                    val origin = reqHeaders["Origin"] ?: reqHeaders["origin"]
                                        ?: extractOrigin(ref)
                                    val reqUa = reqHeaders["User-Agent"] ?: reqHeaders["user-agent"] ?: ua
                                    val cookie = (reqHeaders["Cookie"] ?: reqHeaders["cookie"]).orEmpty().ifBlank {
                                        try {
                                            val cm = CookieManager.getInstance()
                                            cm.getCookie(u).orEmpty().ifBlank { cm.getCookie(ref).orEmpty() }
                                        } catch (_: Throwable) {
                                            ""
                                        }
                                    }
                                    capturedStreams.add(SniffResult(u, ref, origin, reqUa, cookie))
                                    ClipboardLogger.log(
                                        "Sniff HIT",
                                        "URL: ${u.take(220)} | Ref: $ref | Origin: $origin | CookieLen: ${cookie.length}"
                                    )
                                    val isMaster = u.contains("master.", ignoreCase = true) || u.contains("playlist.m3u8", ignoreCase = true)
                                    if (isMaster) {
                                        handler.post { finishNow() }
                                    } else if (!finishScheduled) {
                                        finishScheduled = true
                                        // Chờ thêm 1.2s để gom các chất lượng khác hoặc master.m3u8 nếu có
                                        handler.postDelayed({ finishNow() }, 1200L)
                                    }
                                }
                            }
                            return null
                        }

                        override fun shouldOverrideUrlLoading(view: WebView?, request: WebResourceRequest?): Boolean {
                            val u = request?.url?.toString() ?: return false
                            val isAd = adHosts.any { u.contains(it, ignoreCase = true) } ||
                                u.startsWith("intent://") ||
                                u.startsWith("market://") ||
                                u.contains("/register")
                            if (isAd) {
                                seen.add("BLOCKED AD: ${u.take(160)}")
                                return true
                            }
                            seen.add("NAV: ${u.take(160)}")
                            return false
                        }

                        override fun onPageFinished(view: WebView?, url: String?) {
                            handler.postDelayed({ tap() }, 800)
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
                    handler.postDelayed({ finishNow() }, 35_000L)
                    wv.loadUrl(pageUrl, mapOf("Referer" to initialReferer))
                } catch (e: Exception) {
                    ClipboardLogger.logAndCopy("Sniff Exception", e.stackTraceToString().take(800))
                    cont.resume(emptyList())
                }
            }
        }
    }

    // ==========================================
    // HỖ TRỢ TẢI TRANG NHANH & TMDB FALLBACK
    // ==========================================
    private fun isCloudflareChallenge(html: String): Boolean {
        return html.contains("Just a moment", ignoreCase = true) ||
            html.contains("cf-chl-", ignoreCase = true) ||
            html.contains("Performing security verification", ignoreCase = true)
    }

    private fun tmdbPoster(path: String?): String? {
        if (path.isNullOrBlank() || path == "null") return null
        val orig = "https://image.tmdb.org/t/p/w500$path"
        return "https://wsrv.nl/?url=${URLEncoder.encode(orig, "UTF-8")}"
    }

    private fun parseTmdbPseudoUrl(url: String): Pair<String, Int>? {
        val m = Regex("""(?:/tmdb/|yesmovies-tmdb:)(movie|tv)[/:](\d+)""", RegexOption.IGNORE_CASE).find(url)
            ?: return null
        val mediaType = m.groupValues[1].lowercase()
        val id = m.groupValues[2].toIntOrNull() ?: return null
        return mediaType to id
    }

    private fun fetchDocFast(url: String): Pair<Document, String>? {
        if (System.currentTimeMillis() < cfBlockedUntilMs) return null
        if (!cfProbing.compareAndSet(false, true)) return null

        return try {
            val req = Request.Builder()
                .url(url)
                .header("User-Agent", userAgent)
                .header("Accept", "text/html,application/xhtml+xml")
                .build()
            fastClient.newCall(req).execute().use { resp ->
                if (!resp.isSuccessful) {
                    // Đánh dấu Cloudflare/403 chặn 10 phút để các tab và trang sau tải tức thì qua TMDB
                    cfBlockedUntilMs = System.currentTimeMillis() + 600_000L
                    return null
                }
                val body = resp.body?.string().orEmpty()
                if (body.isBlank() || isCloudflareChallenge(body)) {
                    cfBlockedUntilMs = System.currentTimeMillis() + 600_000L
                    return null
                }
                Jsoup.parse(body, url) to body
            }
        } catch (_: Throwable) {
            cfBlockedUntilMs = System.currentTimeMillis() + 180_000L
            null
        } finally {
            cfProbing.set(false)
        }
    }

    // ==========================================
    // TRANG CHỦ & PHÂN TRANG (getMainPage)
    // ==========================================
    override suspend fun getMainPage(page: Int, request: MainPageRequest): HomePageResponse {
        val url = if (page <= 1) "$mainUrl/${request.data}/" else "$mainUrl/${request.data}/page/$page/"
        val fetched = fetchDocFast(url)
        if (fetched != null) {
            val doc = fetched.first
            val items = doc.select("li.TPostMv, div.TPost, article.TPost, div.ml-item, div.flw-item")
                .mapNotNull { it.toSearchResult() }
                .distinctBy { it.url }
            if (items.isNotEmpty()) {
                return newHomePageResponse(
                    list = HomePageList(name = request.name, list = items),
                    hasNext = true
                )
            }
        }

        // Fallback tự động qua TMDB khi YesMovies bị Cloudflare chặn
        return getMainPageTmdb(page, request)
    }

    private suspend fun getMainPageTmdb(page: Int, request: MainPageRequest): HomePageResponse {
        val (tmdbPath, defaultMediaType) = when (request.data) {
            "featured-movies" -> "/trending/movie/week" to "movie"
            "popular-movies" -> "/movie/popular" to "movie"
            "top-rated-movies" -> "/movie/top_rated" to "movie"
            "upcoming-movies" -> "/movie/upcoming" to "movie"
            "popular-tv-shows" -> "/tv/popular" to "tv"
            "airing-today" -> "/tv/on_the_air" to "tv"
            "top-rated" -> "/tv/top_rated" to "tv"
            else -> "/trending/all/day" to "movie"
        }

        return try {
            val tree = fetchTmdbJson("$tmdbPath?api_key=$tmdbApiKey&page=$page")
                ?: return newHomePageResponse(request.name, emptyList(), hasNext = false)
            val results = tree.get("results") ?: return newHomePageResponse(request.name, emptyList(), hasNext = false)
            val totalPages = tree.get("total_pages")?.asInt() ?: 1
            val items = mutableListOf<SearchResponse>()

            for (node in results) {
                val id = node.get("id")?.asInt() ?: 0
                if (id <= 0) continue
                val mediaType = node.get("media_type")?.asText()?.takeIf { it == "movie" || it == "tv" } ?: defaultMediaType
                val title = node.get("title")?.asText()?.takeIf { it.isNotBlank() }
                    ?: node.get("name")?.asText()?.takeIf { it.isNotBlank() }
                    ?: continue
                val poster = tmdbPoster(node.get("poster_path")?.asText())
                val itemUrl = "$mainUrl/tmdb/$mediaType/$id"

                if (mediaType == "tv") {
                    items.add(newTvSeriesSearchResponse(title, itemUrl, TvType.TvSeries) {
                        this.posterUrl = poster
                    })
                } else {
                    items.add(newMovieSearchResponse(title, itemUrl, TvType.Movie) {
                        this.posterUrl = poster
                    })
                }
            }

            ClipboardLogger.log("getMainPage TMDB", "${request.name} p=$page -> ${items.size} mục")
            newHomePageResponse(
                list = HomePageList(name = request.name, list = items),
                hasNext = page < totalPages && items.isNotEmpty()
            )
        } catch (e: Exception) {
            if (e is java.util.concurrent.CancellationException) throw e
            ClipboardLogger.logAndCopy("getMainPage Error", "${request.name} p=$page: ${e.message}")
            newHomePageResponse(request.name, emptyList(), hasNext = false)
        }
    }

    private fun Element.toSearchResult(): SearchResponse? {
        val aTag = this.selectFirst("a") ?: return null
        val href = fixUrlNull(aTag.attr("href")) ?: return null
        val title = this.selectFirst("h2.Title, .Title, a.Title, h2.film-name, .film-name a")?.text()?.trim()
            ?.takeIf { it.isNotBlank() }
            ?: aTag.attr("title").ifEmpty { null }
            ?: return null
        val poster = fixUrlNull(this.selectFirst("img")?.let { img ->
            img.attr("data-src").ifEmpty { img.attr("data-original").ifEmpty { img.attr("src") } }
        })
        val isTv = href.contains("/serie/") || href.contains("/tv/")
        val type = if (isTv) TvType.TvSeries else TvType.Movie

        return if (isTv) {
            newTvSeriesSearchResponse(title, href, type) {
                this.posterUrl = poster
            }
        } else {
            newMovieSearchResponse(title, href, type) {
                this.posterUrl = poster
            }
        }
    }

    // ==========================================
    // TÌM KIẾM (search)
    // ==========================================
    override suspend fun search(query: String): List<SearchResponse> {
        val encoded = URLEncoder.encode(query, "UTF-8")
        val url = "$mainUrl/?s=$encoded"
        val fetched = fetchDocFast(url)
        if (fetched != null) {
            val items = fetched.first
                .select("li.TPostMv, div.TPost, article.TPost, div.ml-item, div.flw-item")
                .mapNotNull { it.toSearchResult() }
                .distinctBy { it.url }
            if (items.isNotEmpty()) return items
        }

        // Fallback tìm kiếm qua TMDB khi YesMovies bị chặn Cloudflare
        return searchTmdb(query)
    }

    private suspend fun searchTmdb(query: String): List<SearchResponse> {
        return try {
            val encoded = URLEncoder.encode(query, "UTF-8")
            val tree = fetchTmdbJson("/search/multi?api_key=$tmdbApiKey&query=$encoded") ?: return emptyList()
            val results = tree.get("results") ?: return emptyList()
            val items = mutableListOf<SearchResponse>()

            for (node in results) {
                val mediaType = node.get("media_type")?.asText() ?: continue
                if (mediaType != "movie" && mediaType != "tv") continue
                val id = node.get("id")?.asInt() ?: 0
                if (id <= 0) continue
                val title = node.get("title")?.asText()?.takeIf { it.isNotBlank() }
                    ?: node.get("name")?.asText()?.takeIf { it.isNotBlank() }
                    ?: continue
                val poster = tmdbPoster(node.get("poster_path")?.asText())
                val itemUrl = "$mainUrl/tmdb/$mediaType/$id"

                if (mediaType == "tv") {
                    items.add(newTvSeriesSearchResponse(title, itemUrl, TvType.TvSeries) {
                        this.posterUrl = poster
                    })
                } else {
                    items.add(newMovieSearchResponse(title, itemUrl, TvType.Movie) {
                        this.posterUrl = poster
                    })
                }
            }
            items
        } catch (e: Exception) {
            if (e is java.util.concurrent.CancellationException) throw e
            ClipboardLogger.log("Search Error", e.message ?: "Unknown")
            emptyList()
        }
    }

    // ==========================================
    // TẢI CHI TIẾT PHIM & TẬP PHIM (load)
    // ==========================================
    override suspend fun load(url: String): LoadResponse {
        val tmdbPseudo = parseTmdbPseudoUrl(url)
        val isTmdbPseudoUrl = tmdbPseudo != null
        var doc: Document? = null
        var html = ""

        if (!isTmdbPseudoUrl) {
            val fetched = fetchDocFast(url)
            if (fetched != null) {
                doc = fetched.first
                html = fetched.second
            }
        }

        val isTv = if (tmdbPseudo != null) {
            tmdbPseudo.first == "tv"
        } else {
            url.contains("/serie/") || url.contains("/tv/")
        }

        val rawTitle = doc?.selectFirst("h1.Title, h1 a")?.text()?.trim()?.takeIf { it.isNotBlank() }
            ?: doc?.selectFirst("meta[property=og:title]")?.attr("content")?.trim()?.takeIf { it.isNotBlank() }
            ?: if (isTmdbPseudoUrl) "" else guessTitleFromUrl(url)
        var cleanTitle = if (rawTitle.isNotBlank()) cleanMovieTitle(rawTitle) else "Unknown"

        var year: Int? = Regex("""\b((?:19|20)\d{2})\b""").find(rawTitle)?.groupValues?.get(1)?.toIntOrNull()
            ?: doc?.selectFirst("span.Date, .Info .Date, a[href*='/release-year/']")?.text()?.let { txt ->
                Regex("""\b((?:19|20)\d{2})\b""").find(txt)?.groupValues?.get(1)?.toIntOrNull()
            }

        var poster = fixUrlNull(doc?.selectFirst("meta[property=og:image], div.Image img")?.let {
            it.attr("content").ifEmpty { it.attr("data-src").ifEmpty { it.attr("src") } }
        })
        var plot = doc?.selectFirst("div.Description p")?.text()?.trim()?.takeIf { it.isNotBlank() }
            ?: doc?.selectFirst("meta[property=og:description]")?.attr("content")?.trim()

        val tmdbId = when {
            tmdbPseudo != null -> tmdbPseudo.second
            isTv -> Regex("""/serie/(\d+)""").find(url)?.groupValues?.get(1)?.toIntOrNull()
            else -> Regex("""-W(\d+)Zx""").find(url)?.groupValues?.get(1)?.toIntOrNull()
        } ?: Regex("""data-tmdb=["'](\d+)["']""").find(html)?.groupValues?.get(1)?.toIntOrNull()

        var imdbId: String? = Regex("""imdb\.com/title/(tt\d+)""").find(html)?.groupValues?.get(1)

        if (tmdbId != null && tmdbId > 0) {
            val kind = if (isTv) "tv" else "movie"
            val tmdbTree = fetchTmdbJson("/$kind/$tmdbId?api_key=$tmdbApiKey&append_to_response=external_ids")
            if (tmdbTree != null) {
                val tmdbTitle = tmdbTree.get("title")?.asText()?.takeIf { it.isNotBlank() }
                    ?: tmdbTree.get("name")?.asText()?.takeIf { it.isNotBlank() }
                if (!tmdbTitle.isNullOrBlank()) cleanTitle = tmdbTitle
                if (year == null) {
                    val dateStr = tmdbTree.get("release_date")?.asText()
                        ?: tmdbTree.get("first_air_date")?.asText()
                        ?: ""
                    year = dateStr.take(4).toIntOrNull()
                }
                if (poster.isNullOrBlank()) {
                    poster = tmdbPoster(tmdbTree.get("poster_path")?.asText())
                }
                if (plot.isNullOrBlank()) {
                    plot = tmdbTree.get("overview")?.asText()?.takeIf { it.isNotBlank() }
                }
                if (imdbId.isNullOrBlank()) {
                    imdbId = tmdbTree.get("imdb_id")?.asText()?.takeIf { it.startsWith("tt") }
                        ?: tmdbTree.get("external_ids")?.get("imdb_id")?.asText()?.takeIf { it.startsWith("tt") }
                }
                metaCache[tmdbId] = CachedMeta(imdbId, cleanTitle, year)

                if (isTv) {
                    val episodes = mutableListOf<Episode>()
                    val seasonCount = (tmdbTree.get("number_of_seasons")?.asInt() ?: 1).coerceIn(1, 50)
                    val basePlayUrl = if (isTmdbPseudoUrl) "" else "${url.trimEnd('/')}/play/#video-player"

                    val seasonPool: ExecutorService = Executors.newFixedThreadPool(minOf(seasonCount, 5))
                    val seasonTrees: List<Pair<Int, com.fasterxml.jackson.databind.JsonNode?>> = try {
                        val futures = (1..seasonCount).map { s ->
                            s to seasonPool.submit(Callable {
                                fetchTmdbJsonSync("/tv/$tmdbId/season/$s?api_key=$tmdbApiKey")
                            })
                        }
                        futures.map { (s, f) ->
                            s to runCatching { f.get(7_000L, TimeUnit.MILLISECONDS) }.getOrNull()
                        }
                    } finally {
                        seasonPool.shutdownNow()
                    }

                    for ((s, sTree) in seasonTrees) {
                        val epList = sTree?.get("episodes") ?: continue
                        epList.forEach { epNode ->
                            val epNum = epNode.get("episode_number")?.asInt() ?: 1
                            val epName = epNode.get("name")?.asText() ?: "Tập $epNum"
                            val pData = PlayData(
                                playUrl = basePlayUrl,
                                tmdbId = tmdbId,
                                imdbId = imdbId,
                                type = "tv",
                                season = s,
                                episode = epNum,
                                title = epName,
                                showTitle = cleanTitle,
                                year = year
                            )

                            episodes.add(
                                newEpisode(mapper.writeValueAsString(pData)) {
                                    this.name = epName
                                    this.season = s
                                    this.episode = epNum
                                }
                            )
                        }
                    }

                    if (episodes.isEmpty()) {
                        val fallbackData = PlayData(
                            playUrl = basePlayUrl,
                            tmdbId = tmdbId,
                            imdbId = imdbId,
                            type = "tv",
                            season = 1,
                            episode = 1,
                            title = "Tập 1",
                            showTitle = cleanTitle,
                            year = year
                        )
                        episodes.add(
                            newEpisode(mapper.writeValueAsString(fallbackData)) {
                                this.name = "Tập 1"
                                this.season = 1
                                this.episode = 1
                            }
                        )
                    }

                    return newTvSeriesLoadResponse(cleanTitle, url, TvType.TvSeries, episodes) {
                        this.posterUrl = poster
                        this.plot = plot
                        this.year = year
                    }
                }
            }
        }

        val fallbackBasePlay = when {
            isTmdbPseudoUrl -> ""
            url.endsWith("/play/") -> url
            else -> "${url.trimEnd('/')}/play/#video-player"
        }
        if (isTv) {
            val fallbackData = PlayData(
                playUrl = fallbackBasePlay,
                tmdbId = tmdbId,
                imdbId = imdbId,
                type = "tv",
                season = 1,
                episode = 1,
                title = "Tập 1",
                showTitle = cleanTitle,
                year = year
            )
            val fallbackEpisodes = listOf(
                newEpisode(mapper.writeValueAsString(fallbackData)) {
                    this.name = "Tập 1"
                    this.season = 1
                    this.episode = 1
                }
            )
            return newTvSeriesLoadResponse(cleanTitle, url, TvType.TvSeries, fallbackEpisodes) {
                this.posterUrl = poster
                this.plot = plot
                this.year = year
            }
        }

        val pData = PlayData(
            playUrl = fallbackBasePlay,
            tmdbId = tmdbId,
            imdbId = imdbId,
            type = "movie",
            title = cleanTitle,
            showTitle = cleanTitle,
            year = year
        )

        return newMovieLoadResponse(cleanTitle, url, TvType.Movie, mapper.writeValueAsString(pData)) {
            this.posterUrl = poster
            this.plot = plot
            this.year = year
        }
    }

    private fun fetchTmdbJsonSync(pathWithQuery: String): com.fasterxml.jackson.databind.JsonNode? {
        for (host in tmdbHosts) {
            try {
                val req = Request.Builder()
                    .url("$host$pathWithQuery")
                    .header("User-Agent", userAgent)
                    .header("Accept", "application/json")
                    .build()
                fastClient.newCall(req).execute().use { resp ->
                    if (!resp.isSuccessful) continue
                    val txt = resp.body?.string().orEmpty()
                    if (txt.isBlank()) continue
                    val node = mapper.readTree(txt)
                    if (!node.has("status_code")) return node
                }
            } catch (_: Exception) {
            }
        }
        return null
    }

    private suspend fun fetchTmdbJson(pathWithQuery: String): com.fasterxml.jackson.databind.JsonNode? {
        return fetchTmdbJsonSync(pathWithQuery)
    }

    // ==========================================
    // TRÍCH XUẤT NGUỒN PHÁT & PHỤ ĐỀ (loadLinks)
    // ==========================================
    override suspend fun loadLinks(
        data: String,
        isCasting: Boolean,
        subtitleCallback: (SubtitleFile) -> Unit,
        callback: (ExtractorLink) -> Unit
    ): Boolean {
        var playUrl = ""
        var tmdbId: Int? = null
        var imdbId: String? = null
        var isTv = false
        var season = 1
        var episode = 1
        var showTitle = ""
        var year: Int? = null

        if (data.startsWith("http://") || data.startsWith("https://")) {
            playUrl = data
        } else {
            try {
                val p = mapper.readValue<PlayData>(data)
                playUrl = p.playUrl
                tmdbId = p.tmdbId
                imdbId = p.imdbId
                isTv = p.type == "tv"
                season = p.season ?: 1
                episode = p.episode ?: 1
                showTitle = p.showTitle?.takeIf { it.isNotBlank() }
                    ?: if (!isTv) p.title?.takeIf { it.isNotBlank() }.orEmpty() else ""
                year = p.year
            } catch (_: Exception) {
                playUrl = data
            }
        }

        val cached = tmdbId?.let { metaCache[it] }
        parseTmdbPseudoUrl(playUrl)?.let { (pseudoType, pseudoId) ->
            if (tmdbId == null || tmdbId <= 0) tmdbId = pseudoId
            isTv = (pseudoType == "tv")
            playUrl = ""
        }
        if (imdbId.isNullOrBlank()) imdbId = cached?.imdbId
        if (showTitle.isBlank()) showTitle = cached?.title.orEmpty()
        if (year == null) year = cached?.year
        if (showTitle.isBlank()) {
            showTitle = guessTitleFromUrl(playUrl)
        }

        ClipboardLogger.logAndCopy(
            "YesMovies Load",
            "Bắt đầu trích xuất: $playUrl (TMDB=$tmdbId, IMDb=$imdbId, TV=$isTv, S$season E$episode, Title=$showTitle)"
        )

        val subPool: ExecutorService = Executors.newSingleThreadExecutor()
        val subFuture: Future<List<SubtitleFetcher.SubEntry>> = subPool.submit(Callable<List<SubtitleFetcher.SubEntry>> {
            SubtitleFetcher.fetch(
                SubtitleFetcher.Query(
                    imdbId = imdbId,
                    tmdbId = tmdbId?.takeIf { it > 0 }?.toString(),
                    title = showTitle,
                    year = year,
                    season = if (isTv) season else null,
                    episode = if (isTv) episode else null,
                    isSeries = isTv
                )
            )
        })

        val webSubs = Collections.synchronizedList(mutableListOf<Pair<String, String>>())
        val seenStreamUrls = Collections.synchronizedSet(HashSet<String>())
        val embedTargets = LinkedHashSet<String>()
        var foundStream = false

        try {
            // ----------------------------------------------------
            // BƯỚC 1: TRÍCH XUẤT TĨNH TỪ YESMOVIES PLAY PAGE + EMBED IFRAMES
            // ----------------------------------------------------
            val cleanPlayPageUrl = playUrl.substringBefore("#")
            if (cleanPlayPageUrl.startsWith("http") &&
                parseTmdbPseudoUrl(cleanPlayPageUrl) == null &&
                System.currentTimeMillis() >= cfBlockedUntilMs
            ) {
                try {
                    val req = Request.Builder()
                        .url(cleanPlayPageUrl)
                        .header("User-Agent", userAgent)
                        .header("Referer", "$mainUrl/")
                        .build()
                    val playHtml = fastClient.newCall(req).execute().use { resp ->
                        if (resp.isSuccessful) resp.body?.string().orEmpty() else ""
                    }
                    if (playHtml.isNotBlank() && !isCloudflareChallenge(playHtml)) {
                        extractSubtitlesFromHtml(cleanPlayPageUrl, playHtml, webSubs)

                        val staticSources = collectStaticVideoSources(cleanPlayPageUrl, playHtml)
                        for (s in staticSources) {
                            if (emitStream(
                                    streamUrl = s.url,
                                    referer = s.referer,
                                    callback = callback,
                                    seenStreamUrls = seenStreamUrls,
                                    labelHint = s.label,
                                    qualityHint = s.qualityHint,
                                    forceM3u8 = s.forceM3u8
                                )
                            ) {
                                foundStream = true
                            }
                        }

                        collectEmbedTargets(cleanPlayPageUrl, playHtml, embedTargets)
                        for (embedUrl in embedTargets.take(2)) {
                            try {
                                val embedHtml = app.get(
                                    embedUrl,
                                    headers = mapOf("User-Agent" to userAgent, "Referer" to cleanPlayPageUrl)
                                ).text
                                extractSubtitlesFromHtml(embedUrl, embedHtml, webSubs)
                                for (s in collectStaticVideoSources(embedUrl, embedHtml)) {
                                    if (emitStream(
                                            streamUrl = s.url,
                                            referer = s.referer,
                                            callback = callback,
                                            seenStreamUrls = seenStreamUrls,
                                            labelHint = s.label,
                                            qualityHint = s.qualityHint,
                                            forceM3u8 = s.forceM3u8
                                        )
                                    ) {
                                        foundStream = true
                                    }
                                }
                            } catch (_: Exception) {
                            }
                        }
                    }
                } catch (e: Exception) {
                    if (e is java.util.concurrent.CancellationException) throw e
                    ClipboardLogger.log("YesMovies Static Error", "${e.message}")
                }
            }

            // ----------------------------------------------------
            // BƯỚC 2: TRÍCH XUẤT ĐA SERVER & ĐA CHẤT LƯỢNG TỪ PLAYER NỘI BỘ (TMDB ID)
            // ----------------------------------------------------
            if (tmdbId != null && tmdbId > 0) {
                val directUrls = mutableListOf<String>()
                if (isTv) {
                    directUrls.add("https://nontongo.win/01aus/player.php?id=$tmdbId&type=tv&season=$season&episode=$episode&autoplay=true")
                } else {
                    directUrls.add("https://nontongo.win/01aus/player.php?id=$tmdbId&type=movie&autoplay=true")
                }

                val step2Candidates = ArrayList<StreamCandidate>()
                val seenBackupPages = HashSet<String>()

                for (directUrl in directUrls) {
                    try {
                        val pReq = Request.Builder()
                            .url(directUrl)
                            .header("User-Agent", userAgent)
                            .header("Referer", "https://nontongo.win/")
                            .header("Accept", "text/html,application/xhtml+xml")
                            .build()
                        val pResponse = probeClient.newCall(pReq).execute().use { resp ->
                            if (resp.isSuccessful) resp.body?.string().orEmpty() else ""
                        }
                        if (pResponse.isBlank()) continue
                        extractSubtitlesFromHtml(directUrl, pResponse, webSubs)

                        val btnCandidates = extractPlayerButtons(pResponse, directUrl)
                        for ((rawBtnUrl, btnLabel) in btnCandidates) {
                            val unescaped = rawBtnUrl.replace("&amp;", "&").trim()
                            val cleanBtnUrl = unescaped.substringBefore("#").trim()
                            if (!cleanBtnUrl.startsWith("http")) continue

                            val isPlayerPage = cleanBtnUrl.contains("player-backup.php", true) ||
                                (cleanBtnUrl.contains(".php", true) && !unescaped.contains(".m3u8", true) && !unescaped.contains(".mp4", true))

                            if (isPlayerPage) {
                                if (seenBackupPages.size < 2 && seenBackupPages.add(cleanBtnUrl)) {
                                    try {
                                        val bReq = Request.Builder()
                                            .url(cleanBtnUrl)
                                            .header("User-Agent", userAgent)
                                            .header("Referer", directUrl)
                                            .header("Accept", "text/html,application/xhtml+xml")
                                            .build()
                                        val backupHtml = probeClient.newCall(bReq).execute().use { resp ->
                                            if (resp.isSuccessful) resp.body?.string().orEmpty() else ""
                                        }
                                        if (backupHtml.isBlank()) continue
                                        extractSubtitlesFromHtml(cleanBtnUrl, backupHtml, webSubs)
                                        for ((bRawUrl, bLabel) in extractPlayerButtons(backupHtml, cleanBtnUrl)) {
                                            val bUnesc = bRawUrl.replace("&amp;", "&").trim()
                                            val bClean = bUnesc.substringBefore("#").trim()
                                            if (!bClean.startsWith("http")) continue
                                            val isM3u8 = bUnesc.contains(".m3u8", true) || bClean.contains("/bl/", true) || bClean.contains("/cdn/", true)
                                            val isMp4 = bUnesc.contains(".mp4", true)
                                            step2Candidates.add(
                                                StreamCandidate(
                                                    url = bClean,
                                                    referer = cleanBtnUrl,
                                                    label = bLabel,
                                                    qualityHint = parseQualityFromText(bLabel, bClean, Qualities.P1080.value),
                                                    isM3u8Hint = isM3u8,
                                                    isMp4Hint = isMp4
                                                )
                                            )
                                        }
                                    } catch (_: Exception) {
                                    }
                                }
                            } else {
                                val isM3u8 = unescaped.contains(".m3u8", true) ||
                                    cleanBtnUrl.contains("svsoapp", true) ||
                                    cleanBtnUrl.contains("/bl/", true) ||
                                    cleanBtnUrl.contains("/cdn/", true)
                                val isMp4 = unescaped.contains(".mp4", true)
                                step2Candidates.add(
                                    StreamCandidate(
                                        url = cleanBtnUrl,
                                        referer = directUrl,
                                        label = btnLabel,
                                        qualityHint = parseQualityFromText(btnLabel, cleanBtnUrl, Qualities.P1080.value),
                                        isM3u8Hint = isM3u8,
                                        isMp4Hint = isMp4
                                    )
                                )
                            }
                        }
                    } catch (e: Exception) {
                        if (e is java.util.concurrent.CancellationException) throw e
                    }
                }

                if (step2Candidates.isNotEmpty()) {
                    val probed = probeStreamCandidates(step2Candidates)
                    for (item in probed.filter { it.isAlive }) {
                        val c = item.candidate
                        val emitted = if (item.isHls) {
                            emitStream(
                                streamUrl = c.url,
                                referer = c.referer,
                                callback = callback,
                                seenStreamUrls = seenStreamUrls,
                                labelHint = c.label,
                                qualityHint = c.qualityHint,
                                forceM3u8 = true,
                                allowSingleVariantLabel = !item.isMasterPlaylist
                            )
                        } else {
                            emitDirectVideo(
                                streamUrl = c.url,
                                referer = c.referer,
                                callback = callback,
                                seenStreamUrls = seenStreamUrls,
                                labelHint = "${c.label} (MP4)",
                                qualityHint = c.qualityHint
                            )
                        }
                        if (emitted) foundStream = true
                    }
                }
            }

            // ----------------------------------------------------
            // BƯỚC 3: DÙNG SNIFFSTREAM WEBVIEW NẾU CHƯA CÓ STREAM
            // ----------------------------------------------------
            if (!foundStream) {
                val targetsToSniff = ArrayList<String>()
                embedTargets.firstOrNull()?.let { targetsToSniff.add(it) }
                if (tmdbId != null && tmdbId > 0) {
                    val nontongoSniff = if (isTv) {
                        "https://nontongo.win/01aus/player.php?id=$tmdbId&type=tv&season=$season&episode=$episode&autoplay=true"
                    } else {
                        "https://nontongo.win/01aus/player.php?id=$tmdbId&type=movie&autoplay=true"
                    }
                    targetsToSniff.add(nontongoSniff)
                }
                if (cleanPlayPageUrl.isNotBlank() &&
                    parseTmdbPseudoUrl(cleanPlayPageUrl) == null &&
                    System.currentTimeMillis() >= cfBlockedUntilMs &&
                    !targetsToSniff.contains(cleanPlayPageUrl)
                ) {
                    targetsToSniff.add(cleanPlayPageUrl)
                }

                for (target in targetsToSniff) {
                    val ref = when {
                        target.contains("nontongo.win", true) -> "https://nontongo.win/"
                        target == cleanPlayPageUrl -> "$mainUrl/"
                        else -> cleanPlayPageUrl.ifBlank { "$mainUrl/" }
                    }
                    val seen = mutableListOf<String>()
                    val sniffResults = sniffStream(target, ref, userAgent, seen)
                    if (sniffResults.isNotEmpty()) {
                        for (sr in sniffResults) {
                            webSubs.addAll(sr.subs)
                            val clean = sr.url.substringBefore("#")
                            val extraHeaders = LinkedHashMap<String, String>()
                            extraHeaders["User-Agent"] = sr.ua
                            if (sr.referer.isNotBlank()) extraHeaders["Referer"] = sr.referer
                            if (sr.origin.isNotBlank()) extraHeaders["Origin"] = sr.origin
                            if (sr.cookie.isNotBlank()) extraHeaders["Cookie"] = sr.cookie

                            val isM3u8Stream = sr.url.contains(".m3u8", true) ||
                                clean.contains("master.txt", true) ||
                                clean.contains("/cdn/", true) ||
                                clean.contains("/bl/", true) ||
                                clean.contains("/hls2/", true) ||
                                clean.contains("svsoapp", true)

                            val ok = emitStream(
                                streamUrl = clean,
                                referer = sr.referer.ifBlank { ref },
                                callback = callback,
                                seenStreamUrls = seenStreamUrls,
                                labelHint = if (isM3u8Stream) "WebView" else if (clean.contains(".mp4", true)) "WebView MP4" else "WebView",
                                qualityHint = parseQualityFromText("", clean, Qualities.P1080.value),
                                forceM3u8 = isM3u8Stream,
                                extraHeaders = extraHeaders
                            )
                            if (ok) foundStream = true
                        }
                        if (foundStream) {
                            ClipboardLogger.logAndCopy(
                                "YesMovies Sniff Success",
                                "Bắt được ${sniffResults.size} stream qua WebView:\n${sniffResults.joinToString("\n") { it.url.take(180) }}"
                            )
                            break
                        }
                    } else {
                        ClipboardLogger.logAndCopy(
                            "YesMovies Failed",
                            "Không bắt được stream tại $target.\nSeen URLs (${seen.size}):\n" + seen.takeLast(10).joinToString("\n")
                        )
                    }
                }
            }

            // ----------------------------------------------------
            // BƯỚC 4: GOM & TRẢ PHỤ ĐỀ (OpenSubtitles + SubDL + Web)
            // ----------------------------------------------------
            val extSubs: List<SubtitleFetcher.SubEntry> =
                runCatching { subFuture.get(4_500L, TimeUnit.MILLISECONDS) }.getOrNull() ?: emptyList()

            val seenSubUrls = HashSet<String>()
            var subCount = 0

            // 1. Ưu tiên Tiếng Việt (OpenSubtitles / SubDL -> Web)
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

            // 2. Tiếng Anh (OpenSubtitles / SubDL -> Web tối đa 2)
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

            // 3. Các phụ đề khác trực tiếp từ web player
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

            if (subCount > 0) {
                ClipboardLogger.log("YesMovies Subs", "Đã nạp $subCount phụ đề (OpenSubtitles + SubDL + Web)")
            }

            return foundStream
        } catch (e: Exception) {
            if (e is java.util.concurrent.CancellationException) throw e
            ClipboardLogger.logAndCopy("YesMovies Error", "${e.message}\n${e.stackTraceToString().take(800)}")
            return foundStream
        } finally {
            subFuture.cancel(true)
            subPool.shutdownNow()
        }
    }

    private fun probeStreamCandidates(candidates: List<StreamCandidate>): List<ProbedStream> {
        val unique = candidates.distinctBy { it.url }
        val pool: ExecutorService = Executors.newFixedThreadPool(minOf(unique.size.coerceAtLeast(1), 6))
        return try {
            val futures = unique.map { cand ->
                pool.submit(Callable<ProbedStream> {
                    try {
                        val reqBuilder = Request.Builder()
                            .url(cand.url)
                            .header("User-Agent", userAgent)
                            .header("Referer", cand.referer)
                            .header("Accept", "*/*")
                        val origin = extractOrigin(cand.referer)
                        if (origin.isNotBlank()) reqBuilder.header("Origin", origin)

                        probeClient.newCall(reqBuilder.build()).execute().use { resp ->
                            if (!resp.isSuccessful) {
                                return@Callable ProbedStream(cand, isAlive = false, isHls = false, isMasterPlaylist = false)
                            }
                            val ct = resp.header("Content-Type")?.lowercase().orEmpty()
                            if (ct.contains("text/html")) {
                                return@Callable ProbedStream(cand, isAlive = false, isHls = false, isMasterPlaylist = false)
                            }
                            val sample = runCatching { resp.peekBody(4_096).string() }.getOrNull().orEmpty()
                            val trimmed = sample.trimStart()
                            if (trimmed.startsWith("<!DOCTYPE", true) || trimmed.startsWith("<html", true)) {
                                return@Callable ProbedStream(cand, isAlive = false, isHls = false, isMasterPlaylist = false)
                            }
                            val looksHls = trimmed.startsWith("#EXTM3U") || cand.isM3u8Hint ||
                                ct.contains("mpegurl") || ct.contains("x-mpegurl")
                            val isMaster = sample.contains("#EXT-X-STREAM-INF")
                            ProbedStream(cand, isAlive = true, isHls = looksHls, isMasterPlaylist = isMaster)
                        }
                    } catch (_: Throwable) {
                        ProbedStream(cand, isAlive = false, isHls = cand.isM3u8Hint, isMasterPlaylist = false)
                    }
                })
            }
            futures.mapNotNull { f ->
                runCatching { f.get(12_500L, TimeUnit.MILLISECONDS) }.getOrNull()
            }
        } finally {
            pool.shutdownNow()
        }
    }

    /**
     * Khắc phục lỗi ExoPlayer 3003 khi playlist HLS khai báo `#EXT-X-MAP` nhưng segment thực chất là MPEG-TS (`0x47`),
     * đồng thời tự nhận diện `#EXTM3U` cho các URL không có đuôi `.m3u8` (vd: `/cdn/...`).
     */
    private fun inspectAndSanitizeHls(
        streamUrl: String,
        headers: Map<String, String>
    ): Pair<Boolean, String> {
        return try {
            val reqB = Request.Builder().url(streamUrl)
            headers.forEach { (k, v) -> reqB.header(k, v) }
            probeClient.newCall(reqB.build()).execute().use { resp ->
                if (!resp.isSuccessful) return false to streamUrl
                val ct = resp.header("Content-Type")?.lowercase().orEmpty()
                val peek = runCatching { resp.peekBody(4_096).string() }.getOrNull().orEmpty().trimStart()
                val looksHls = peek.startsWith("#EXTM3U") || ct.contains("mpegurl") || ct.contains("x-mpegurl")
                if (!looksHls) return false to streamUrl

                val fullBody = if (peek.contains("#EXT-X-MAP:", ignoreCase = true) &&
                    !peek.contains("#EXT-X-STREAM-INF", ignoreCase = true)
                ) {
                    resp.body?.string().orEmpty()
                } else {
                    return true to streamUrl
                }

                if (fullBody.isBlank()) return true to streamUrl

                val mapMatch = Regex("""#EXT-X-MAP:[^\r\n]*\bURI=["']([^"']+)["']""", RegexOption.IGNORE_CASE).find(fullBody)
                    ?: return true to streamUrl
                val mapUrl = absUrl(streamUrl, mapMatch.groupValues[1])

                val mapReqB = Request.Builder().url(mapUrl)
                headers.forEach { (k, v) -> mapReqB.header(k, v) }
                val isMpegTs = probeClient.newCall(mapReqB.build()).execute().use { mResp ->
                    if (!mResp.isSuccessful) false
                    else {
                        val bytes = runCatching { mResp.peekBody(32).bytes() }.getOrNull() ?: ByteArray(0)
                        val asAscii = String(bytes, Charsets.ISO_8859_1)
                        bytes.isNotEmpty() && bytes[0] == 0x47.toByte() &&
                            !asAscii.contains("ftyp") && !asAscii.contains("moov")
                    }
                }

                if (!isMpegTs) return true to streamUrl

                val cleanedLines = fullBody.lineSequence().mapNotNull { rawLine ->
                    val line = rawLine.trimEnd('\r')
                    val trimmed = line.trim()
                    if (trimmed.startsWith("#EXT-X-MAP:", ignoreCase = true)) {
                        null
                    } else if (trimmed.isNotEmpty() && !trimmed.startsWith("#") && !trimmed.startsWith("http")) {
                        absUrl(streamUrl, trimmed)
                    } else {
                        line
                    }
                }.joinToString("\n")

                val localUrl = LocalSubServer.publish(
                    "hls_${System.nanoTime()}.m3u8",
                    cleanedLines.toByteArray(Charsets.UTF_8)
                )
                ClipboardLogger.log("YesMovies HLS", "Đã gỡ #EXT-X-MAP MPEG-TS -> $localUrl")
                true to localUrl
            }
        } catch (_: Throwable) {
            false to streamUrl
        }
    }

    private suspend fun emitStream(
        streamUrl: String,
        referer: String,
        callback: (ExtractorLink) -> Unit,
        seenStreamUrls: MutableSet<String>,
        labelHint: String = "HD",
        qualityHint: Int = Qualities.P1080.value,
        forceM3u8: Boolean = false,
        allowSingleVariantLabel: Boolean = false,
        extraHeaders: Map<String, String> = emptyMap()
    ): Boolean {
        val cleanUrl = streamUrl.trim()
        if (!cleanUrl.startsWith("http")) return false
        if (!seenStreamUrls.add(cleanUrl)) return false

        val headers = LinkedHashMap<String, String>()
        headers["User-Agent"] = userAgent
        if (referer.isNotBlank()) headers["Referer"] = referer
        val origin = extractOrigin(referer)
        if (origin.isNotBlank()) headers["Origin"] = origin
        headers["Accept"] = "*/*"
        headers.putAll(extraHeaders)

        var isHls = forceM3u8 ||
            cleanUrl.contains(".m3u8", ignoreCase = true) ||
            cleanUrl.contains("master.txt", ignoreCase = true)

        var playableUrl = cleanUrl
        if (isHls || !cleanUrl.contains(".mp4", ignoreCase = true)) {
            val (detectedHls, sanitizedUrl) = inspectAndSanitizeHls(cleanUrl, headers)
            if (detectedHls) {
                isHls = true
                playableUrl = sanitizedUrl
            }
        }

        if (isHls) {
            val m3u8Links = if (!allowSingleVariantLabel && playableUrl == cleanUrl) {
                try {
                    M3u8Helper.generateM3u8(
                        source = name,
                        streamUrl = playableUrl,
                        referer = referer,
                        headers = headers
                    )
                } catch (_: Exception) {
                    emptyList()
                }
            } else {
                emptyList()
            }

            if (m3u8Links.size > 1) {
                ClipboardLogger.log("YesMovies Quality", "Phát hiện ${m3u8Links.size} chất lượng HLS từ $cleanUrl")
                m3u8Links.forEach(callback)
                return true
            } else if (m3u8Links.size == 1 && m3u8Links[0].quality != Qualities.Unknown.value && labelHint == "HD") {
                callback.invoke(m3u8Links[0])
                return true
            } else {
                val displayLabel = if (labelHint.isNotBlank()) "$name · $labelHint" else "$name HLS"
                callback.invoke(
                    newExtractorLink(
                        source = name,
                        name = displayLabel,
                        url = playableUrl,
                        type = ExtractorLinkType.M3U8
                    ) {
                        this.referer = referer
                        this.headers = headers
                        this.quality = qualityHint
                    }
                )
                return true
            }
        } else {
            val displayLabel = if (labelHint.isNotBlank()) "$name · $labelHint" else "$name Video"
            callback.invoke(
                newExtractorLink(
                    source = name,
                    name = displayLabel,
                    url = cleanUrl,
                    type = ExtractorLinkType.VIDEO
                ) {
                    this.referer = referer
                    this.headers = headers
                    this.quality = qualityHint
                }
            )
            return true
        }
    }

    private suspend fun emitDirectVideo(
        streamUrl: String,
        referer: String,
        callback: (ExtractorLink) -> Unit,
        seenStreamUrls: MutableSet<String>,
        labelHint: String,
        qualityHint: Int
    ): Boolean {
        return emitStream(
            streamUrl = streamUrl,
            referer = referer,
            callback = callback,
            seenStreamUrls = seenStreamUrls,
            labelHint = labelHint,
            qualityHint = qualityHint,
            forceM3u8 = false
        )
    }

    private fun collectStaticVideoSources(pageUrl: String, html: String): List<StaticSource> {
        val out = ArrayList<StaticSource>()
        val seen = HashSet<String>()

        // 1. Thẻ <source ...> bất kể thứ tự thuộc tính src / label / size / res / title
        val sourceTagRegex = Regex("""<source\b([^>]+)>""", RegexOption.IGNORE_CASE)
        sourceTagRegex.findAll(html).forEach { m ->
            val attrs = m.groupValues[1]
            val rawSrc = extractAttr(attrs, "src") ?: extractAttr(attrs, "data-src") ?: return@forEach
            val src = absUrl(pageUrl, cleanJsUrl(rawSrc))
            if (!src.startsWith("http") || src.contains("raw.githubusercontent.com")) return@forEach
            if (!seen.add(src)) return@forEach
            val lbl = extractAttr(attrs, "label")
                ?: extractAttr(attrs, "size")
                ?: extractAttr(attrs, "res")
                ?: extractAttr(attrs, "title")
                ?: "HD"
            val q = parseQualityFromText(lbl, src, Qualities.P720.value)
            val typeAttr = extractAttr(attrs, "type")?.lowercase().orEmpty()
            val isM3u8 = src.contains(".m3u8", true) || typeAttr.contains("mpegurl")
            out.add(StaticSource(src, lbl, pageUrl, q, forceM3u8 = isM3u8))
        }

        // 2. JSON sources [{ file/src: "...", label/size/res: "..." }]
        val jsonObjRegex = Regex("""\{[^{}]*?"(?:file|src)"\s*:\s*"([^"]+)"[^{}]*?\}""", RegexOption.IGNORE_CASE)
        jsonObjRegex.findAll(html).forEach { m ->
            val block = m.value
            val rawSrc = cleanJsUrl(m.groupValues[1])
            if (rawSrc.contains(".vtt", true) || rawSrc.contains(".srt", true) ||
                rawSrc.contains(".jpg", true) || rawSrc.contains(".png", true)
            ) return@forEach
            if (!rawSrc.contains(".m3u8", true) && !rawSrc.contains(".mp4", true) && !rawSrc.contains("master.txt", true)) return@forEach
            val src = absUrl(pageUrl, rawSrc)
            if (!src.startsWith("http") || !seen.add(src)) return@forEach
            val lbl = Regex(""""(?:label|res|quality|size)"\s*:\s*"?([^",}]+)"?""", RegexOption.IGNORE_CASE)
                .find(block)?.groupValues?.get(1)?.trim().orEmpty().ifBlank { "HD" }
            val q = parseQualityFromText(lbl, src, Qualities.P1080.value)
            out.add(StaticSource(src, lbl, pageUrl, q, forceM3u8 = src.contains(".m3u8", true)))
        }

        return out
    }

    private fun collectEmbedTargets(pageUrl: String, html: String, out: MutableSet<String>) {
        val attrRegex = Regex(
            """<(?:iframe|a|button|li|div)\b[^>]*?\b(?:src|data-embed|data-src|data-video|data-url|data-link)=["']([^"']+)["']""",
            RegexOption.IGNORE_CASE
        )
        attrRegex.findAll(html).forEach { m ->
            val raw = cleanJsUrl(m.groupValues[1]).trim()
            if (raw.isBlank() || raw.startsWith("javascript:") || raw.startsWith("#")) return@forEach
            val abs = absUrl(pageUrl, raw)
            if (!abs.startsWith("http")) return@forEach
            if (adHosts.any { abs.contains(it, true) }) return@forEach
            if (abs.contains("challenges.cloudflare", true) ||
                abs.contains("recaptcha", true) ||
                abs.contains("youtube.com/embed", true) ||
                abs.contains(".jpg", true) ||
                abs.contains(".png", true) ||
                abs.contains(".css", true) ||
                abs.contains(".js", true) ||
                abs.contains(".vtt", true) ||
                abs.contains(".srt", true)
            ) return@forEach
            if (abs != pageUrl) out.add(abs)
        }
    }

    private fun extractPlayerButtons(html: String, baseUrl: String): List<Pair<String, String>> {
        val out = ArrayList<Pair<String, String>>()
        val seen = HashSet<String>()

        val btnRegex = Regex(
            """<button\b([^>]*\bdata-url=["'][^"']+["'][^>]*)>([\s\S]*?)</button>""",
            RegexOption.IGNORE_CASE
        )
        btnRegex.findAll(html).forEach { m ->
            val attrs = m.groupValues[1]
            val rawUrl = extractAttr(attrs, "data-url")?.trim() ?: return@forEach
            val url = absUrl(baseUrl, rawUrl.replace("&amp;", "&"))
            val text = m.groupValues[2].replace(Regex("<[^>]+>"), " ").replace(Regex("\\s+"), " ").trim()
                .ifBlank { "Server ${out.size + 1}" }
            if (seen.add(url)) out.add(url to text)
        }

        // Fallback nếu trang dùng attribute data-url trên thẻ không phải button
        if (out.isEmpty()) {
            Regex("""data-url=["']([^"']+)["']""", RegexOption.IGNORE_CASE).findAll(html).forEach { m ->
                val url = absUrl(baseUrl, m.groupValues[1].replace("&amp;", "&").trim())
                if (seen.add(url)) out.add(url to "Server ${out.size + 1}")
            }
        }
        return out
    }

    private fun extractSubtitlesFromHtml(
        baseUrl: String,
        html: String,
        collected: MutableList<Pair<String, String>>
    ) {
        val found = synchronized(collected) { collected.map { it.second }.toHashSet() }

        // 1. Thẻ <track ...> bất kể thứ tự thuộc tính (data-src / src / label / srclang)
        val trackRegex = Regex("""<track\b([^>]+)>""", RegexOption.IGNORE_CASE)
        trackRegex.findAll(html).forEach { m ->
            val attrs = m.groupValues[1]
            val rawSrc = extractAttr(attrs, "data-src") ?: extractAttr(attrs, "src") ?: return@forEach
            val url = absUrl(baseUrl, cleanJsUrl(rawSrc.trim()))
            if (!url.startsWith("http")) return@forEach
            val label = extractAttr(attrs, "label")
                ?: extractAttr(attrs, "srclang")
                ?: guessWebSubLabel(url)
            if (found.add(url)) {
                collected.add(label to url)
            }
        }

        // 2. JSON { "file": "...vtt/srt...", "label": "..." }
        val jsonRegex = Regex(
            """\{[^{}]*?"(?:file|src|url)"\s*:\s*"([^"]+\.(?:vtt|srt)[^"]*)"[^{}]*?"label"\s*:\s*"([^"]+)"[^{}]*?\}""",
            RegexOption.IGNORE_CASE
        )
        jsonRegex.findAll(html).forEach { m ->
            val url = absUrl(baseUrl, cleanJsUrl(m.groupValues[1].trim()))
            val label = m.groupValues[2].trim().ifBlank { guessWebSubLabel(url) }
            if (url.startsWith("http") && found.add(url)) {
                collected.add(label to url)
            }
        }
    }

    private fun extractAttr(attrs: String, name: String): String? {
        val r = Regex("""\b$name\s*=\s*(?:"([^"]*)"|'([^']*)')""", RegexOption.IGNORE_CASE)
        val m = r.find(attrs) ?: return null
        return (m.groupValues[1].ifEmpty { m.groupValues[2] }).trim().takeIf { it.isNotEmpty() }
    }

    private fun parseQualityFromText(label: String, url: String, defaultQ: Int): Int {
        val combined = "$label $url".lowercase()
        return when {
            combined.contains("2160") || combined.contains("4k") -> Qualities.P2160.value
            combined.contains("1440") || combined.contains("2k") -> Qualities.P1440.value
            combined.contains("1080") || combined.contains("fhd") || combined.contains("full hd") || combined.contains("hq") -> Qualities.P1080.value
            combined.contains("720") || combined.contains("hd") -> Qualities.P720.value
            combined.contains("480") || combined.contains("sd") -> Qualities.P480.value
            combined.contains("360") -> Qualities.P360.value
            combined.contains("240") -> Qualities.P240.value
            else -> defaultQ
        }
    }

    private fun cleanMovieTitle(raw: String): String {
        return raw
            .replace(Regex("""^\s*Watch\s+""", RegexOption.IGNORE_CASE), "")
            .replace(Regex("""\s*(?:Online\s*Free|Free\s*Online|Full\s*Movie)?\s*[-|–]\s*YesMovies.*$""", RegexOption.IGNORE_CASE), "")
            .replace(Regex("""\s*\((?:19|20)\d{2}\)\s*$"""), "")
            .trim()
            .ifBlank { raw }
    }

    private fun guessTitleFromUrl(url: String): String {
        val slug = Regex("""/(?:movie|serie(?:/\d+)?)/([^/]+)""").find(url)?.groupValues?.get(1) ?: return ""
        return slug
            .replace(Regex("""-W\d+Zx$""", RegexOption.IGNORE_CASE), "")
            .replace(Regex("""-(?:19|20)\d{2}$"""), "")
            .replace("-", " ")
            .trim()
    }

    private fun cleanJsUrl(s: String): String =
        s.replace("\\u0026", "&").replace("\\/", "/").replace("&amp;", "&")

    private fun absUrl(base: String, u: String): String {
        if (u.startsWith("http")) return u
        if (u.startsWith("//")) return "https:$u"
        val host = extractOrigin(base)
        if (host.isBlank()) return u
        return if (u.startsWith("/")) host + u else "$host/$u"
    }

    private fun extractOrigin(url: String): String =
        Regex("""^(https?://[^/]+)""").find(url)?.groupValues?.get(1) ?: ""

    private fun guessWebSubLabel(url: String): String {
        val low = url.substringBefore("?").substringBefore("#").lowercase()
        val file = low.substringAfterLast('/')
        return when {
            file.contains("vie") || file.contains("viet") || Regex("""(^|[._-])vi([._-]|$)""").containsMatchIn(file) -> "Tiếng Việt [Web]"
            file.contains("eng") || Regex("""(^|[._-])en([._-]|$)""").containsMatchIn(file) -> "English [Web]"
            else -> "Web Subtitle"
        }
    }
}

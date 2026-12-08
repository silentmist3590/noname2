package com.lagradost

import com.lagradost.cloudstream3.*
import com.lagradost.cloudstream3.utils.ExtractorLink
import com.lagradost.cloudstream3.utils.newExtractorLink
import com.lagradost.cloudstream3.utils.ExtractorLinkType
import com.lagradost.cloudstream3.utils.Qualities
import android.annotation.SuppressLint
import android.content.Context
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
import kotlin.coroutines.resume
import kotlin.coroutines.suspendCoroutine
import org.json.JSONObject
import java.net.URLEncoder
import java.util.Collections
import java.util.concurrent.Callable
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors
import java.util.concurrent.Future
import java.util.concurrent.TimeUnit

// =====================================================================================
// 1. CẤU HÌNH API KEY VÀ PROXY
// =====================================================================================
private const val TMDB_BASE_URL = "https://tmdb-proxy.silentmist3590.workers.dev/3"
private const val TMDB_API_KEY = "c3d997893bf55c01f39f821b53781547"
private const val OMDB_API_KEY = "a116862a"
private const val TRAKT_CLIENT_ID = "gMysuKTAakLkXGoR9aMnwJLcffCwNWvKLM8MNNBs9m0"
private const val TRAKT_ACCESS_TOKEN = ""

private const val IMG_PROXY = "https://wsrv.nl/?url="
private const val VIDSRC_SH = "https://vidsrc.sh"
private const val SRC_API = "https://vidsrc.sh/vs_src.php"

private val AD_HOSTS = listOf(
    "doubleclick.net", "googlesyndication.com", "googleadservices.com",
    "popads.net", "onclickads.net", "propellerads.com", "popcash.net",
    "adsterra.com", "adcash.com", "rapidadexchange.com", "youradexchange.com",
    "adexchangerapid.com", "googletagmanager.com", "googletagservices.com",
    "bufingarribes.com", "meatusbyway.cfd"
)

private val ID_REGEX = Regex("""(movie|tv):(\d+)(?::(\d+):(\d+))?""")

private class Ref(val type: String, val id: Int, val season: Int?, val episode: Int?)

private fun parseRef(s: String): Ref? {
    val m = ID_REGEX.find(s) ?: return null
    val id = m.groupValues[2].toIntOrNull() ?: return null
    return Ref(m.groupValues[1], id, m.groupValues[3].toIntOrNull(), m.groupValues[4].toIntOrNull())
}

private data class SniffResult(
    val url: String,
    val referer: String,
    val origin: String,
    val ua: String,
    val cookie: String,
    val subs: List<Pair<String, String>> = emptyList()
)

private data class CachedMeta(
    val imdbId: String?,
    val title: String?,
    val year: Int?
)

// =====================================================================================
// 2. CÁC HÀM GỌI API HỖ TRỢ
// =====================================================================================
object ApiServices {
    suspend fun getOmdbData(imdbId: String): String? {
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
// 3. LỚP PROVIDER CHÍNH
// =====================================================================================
class VidsrcmeProvider : MainAPI() {
    override var mainUrl = "https://vidsrc.me"
    override var name = "Vidsrcme"
    override var lang = "en"
    override val hasMainPage = true
    override val supportedTypes = setOf(TvType.Movie, TvType.TvSeries)

    private val metaCache = ConcurrentHashMap<Int, CachedMeta>()

    override val mainPage = mainPageOf(
        "$TMDB_BASE_URL/trending/all/day?api_key=$TMDB_API_KEY" to "Trending Today",
        "$TMDB_BASE_URL/movie/popular?api_key=$TMDB_API_KEY" to "Popular Movies",
        "$TMDB_BASE_URL/tv/popular?api_key=$TMDB_API_KEY" to "Popular TV Shows"
    )

    private fun poster(path: String?, size: String = "w500"): String? {
        if (path.isNullOrEmpty() || path == "null") return null
        val originalUrl = "https://image.tmdb.org/t/p/$size$path"
        return "$IMG_PROXY${URLEncoder.encode(originalUrl, "UTF-8")}"
    }

    override suspend fun getMainPage(page: Int, request: MainPageRequest): HomePageResponse {
        return try {
            val response = app.get("${request.data}&page=$page").text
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
                home.add(newMovieSearchResponse(title, "vidsrcme:$mediaType:$id", if (mediaType == "tv") TvType.TvSeries else TvType.Movie) {
                    this.posterUrl = poster(item.optString("poster_path"))
                })
            }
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
            val json = JSONObject(app.get("$TMDB_BASE_URL/search/multi?api_key=$TMDB_API_KEY&query=$q").text)
            val results = json.optJSONArray("results") ?: return emptyList()
            val out = mutableListOf<SearchResponse>()
            for (i in 0 until results.length()) {
                val item = results.getJSONObject(i)
                val mediaType = item.optString("media_type")
                if (mediaType != "movie" && mediaType != "tv") continue
                val id = item.optInt("id", 0)
                if (id == 0) continue
                val title = item.optString("title", item.optString("name"))
                out.add(newMovieSearchResponse(title, "vidsrcme:$mediaType:$id", if (mediaType == "tv") TvType.TvSeries else TvType.Movie) {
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
            val response = app.get("$TMDB_BASE_URL/$mediaType/$tmdbIdInt?api_key=$TMDB_API_KEY&append_to_response=external_ids").text
            val json = JSONObject(response)
            if (json.has("status_code")) throw Exception("TMDB: ${json.optString("status_message")}")
            val title = json.optString("title", json.optString("name"))
            val description = json.optString("overview")
            val posterUrl = poster(json.optString("poster_path"))
            val year = json.optString("release_date", json.optString("first_air_date")).take(4).toIntOrNull()
            val imdbId = json.optString("imdb_id")
                .ifBlank { json.optJSONObject("external_ids")?.optString("imdb_id").orEmpty() }
                .takeIf { it.startsWith("tt") }

            metaCache[tmdbIdInt] = CachedMeta(imdbId, title.takeIf { it.isNotBlank() }, year)

            val canonical = "vidsrcme:$mediaType:$tmdbIdInt"
            if (mediaType == "tv") {
                val episodes = mutableListOf<Episode>()
                val seasonsCount = json.optInt("number_of_seasons", 1)
                for (s in 1..seasonsCount) {
                    try {
                        val seasonJson = JSONObject(app.get("$TMDB_BASE_URL/tv/$tmdbIdInt/season/$s?api_key=$TMDB_API_KEY").text)
                        val eps = seasonJson.optJSONArray("episodes") ?: continue
                        for (e in 0 until eps.length()) {
                            val ep = eps.getJSONObject(e)
                            val sn = ep.optInt("season_number", s)
                            val en = ep.optInt("episode_number", e + 1)
                            episodes.add(newEpisode("vidsrcme:tv:$tmdbIdInt:$sn:$en") {
                                this.name = ep.optString("name")
                                this.episode = en
                                this.season = sn
                                this.description = ep.optString("overview")
                                this.posterUrl = poster(ep.optString("still_path"), "w300")
                            })
                        }
                    } catch (e: Exception) {
                        if (e is java.util.concurrent.CancellationException) throw e
                        ClipboardLogger.logAndCopy("Season Load Error", "Season $s: ${e.message}")
                    }
                }
                return newTvSeriesLoadResponse(title, canonical, TvType.TvSeries, episodes) {
                    this.posterUrl = posterUrl; this.plot = description; this.year = year
                }
            } else {
                return newMovieLoadResponse(title, canonical, TvType.Movie, canonical) {
                    this.posterUrl = posterUrl; this.plot = description; this.year = year
                }
            }
        } catch (e: Exception) {
            if (e is java.util.concurrent.CancellationException) throw e
            ClipboardLogger.logAndCopy("load Error", "$url -> ${e.message}")
            return null
        }
    }

    // =====================================================================================
    // HÀM WEBVIEW: BẮT STREAM + ĐỌC ĐÚNG REFERER / ORIGIN / COOKIE / UA + PHỤ ĐỀ WEB
    // =====================================================================================
    @SuppressLint("SetJavaScriptEnabled")
    private suspend fun sniffStream(
        pageUrl: String,
        initialReferer: String,
        ua: String,
        seen: MutableList<String>
    ): SniffResult? {
        return suspendCoroutine { cont ->
            val handler = Handler(Looper.getMainLooper())
            handler.post {
                val ctx: Context? = CommonActivity.activity
                if (ctx == null) {
                    ClipboardLogger.logAndCopy("Sniff", "Không có Context để tạo WebView")
                    cont.resume(null)
                    return@post
                }

                try {
                    val w = 1080
                    val h = 1920
                    val wv = WebView(ctx)
                    var finished = false
                    var lastPlayerUrl: String = initialReferer
                    val foundSubs = Collections.synchronizedList(mutableListOf<Pair<String, String>>())
                    val seenSubUrls = Collections.synchronizedSet(mutableSetOf<String>())

                    try {
                        val cm = CookieManager.getInstance()
                        cm.setAcceptCookie(true)
                        cm.setAcceptThirdPartyCookies(wv, true)
                    } catch (_: Throwable) {}

                    fun finish(res: SniffResult?) {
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

                    val streamRegex = Regex("""\.m3u8|\.mpd|master\.txt""", RegexOption.IGNORE_CASE)
                    val subUrlRegex = Regex("""\.(vtt|srt)(\?|$)""", RegexOption.IGNORE_CASE)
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
                        override fun onCreateWindow(view: WebView?, isDialog: Boolean, isUserGesture: Boolean, resultMsg: android.os.Message?): Boolean = false
                    }
                    val fakePopup = "try{window.open=function(){return {closed:false,focus:function(){},close:function(){},blur:function(){}}};}catch(e){}"
                    val clickJs = "(function(){function fire(el){if(!el)return;try{el.click();}catch(e){}}" +
                        "fire(document.getElementById('bigPlay'));" +
                        "fire(document.querySelector('.jw-icon-display,.jw-display-icon-container,.jw-bigplay,[aria-label=Play],button[aria-label=Play],.vjs-big-play-button,.play-btn'));" +
                        "fire(document.querySelector('[class*=skip],[aria-label*=Skip],[aria-label*=skip]'));" +
                        "var v=document.querySelector('video');if(v){v.muted=true;var p=v.play();if(p&&p.catch)p.catch(function(){});}})();"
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
                        } catch (_: Exception) {}
                        if (taps < 30) handler.postDelayed({ tap() }, 1500)
                    }
                    wv.webViewClient = object : WebViewClient() {
                        override fun onPageStarted(view: WebView?, url: String?, favicon: android.graphics.Bitmap?) {
                            if (url != null && !AD_HOSTS.any { url.contains(it, true) }) {
                                lastPlayerUrl = url
                            }
                        }

                        override fun shouldInterceptRequest(view: WebView?, request: WebResourceRequest?): WebResourceResponse? {
                            val u = request?.url?.toString() ?: return null
                            val reqHeaders = request.requestHeaders ?: emptyMap()

                            if (!junkRegex.containsMatchIn(u) && seen.size < 150) {
                                val refLog = reqHeaders["Referer"] ?: reqHeaders["referer"] ?: ""
                                val orgLog = reqHeaders["Origin"] ?: reqHeaders["origin"] ?: ""
                                seen.add("${u.take(200)} | Ref=${refLog.take(60)} | Org=${orgLog.take(50)}")
                            }

                            if (!AD_HOSTS.any { u.contains(it, ignoreCase = true) } && subUrlRegex.containsMatchIn(u)) {
                                if (seenSubUrls.add(u)) {
                                    foundSubs.add(guessWebSubLabel(u) to u)
                                }
                            }

                            if (streamRegex.containsMatchIn(u) && !u.contains("/embed/iframe_player/")) {
                                val ref = reqHeaders["Referer"] ?: reqHeaders["referer"]
                                    ?: lastPlayerUrl.ifEmpty { initialReferer }
                                val origin = reqHeaders["Origin"] ?: reqHeaders["origin"]
                                    ?: Regex("""^(https?://[^/]+)""").find(ref)?.groupValues?.get(1)
                                    ?: ""
                                val reqUa = reqHeaders["User-Agent"] ?: reqHeaders["user-agent"] ?: ua
                                val cookie = (reqHeaders["Cookie"] ?: reqHeaders["cookie"]).orEmpty().ifBlank {
                                    try {
                                        val cm = CookieManager.getInstance()
                                        cm.getCookie(u).orEmpty().ifBlank { cm.getCookie(ref).orEmpty() }
                                    } catch (_: Throwable) {
                                        ""
                                    }
                                }
                                val subsSnapshot = synchronized(foundSubs) { foundSubs.toList() }
                                val hit = SniffResult(u, ref, origin, reqUa, cookie, subsSnapshot)
                                ClipboardLogger.logAndCopy(
                                    "Sniff HIT",
                                    "URL: ${u.take(250)}\nRef: $ref\nOrigin: $origin\nCookieLen: ${cookie.length}"
                                )
                                handler.post { finish(hit) }
                            }
                            return null
                        }

                        override fun shouldOverrideUrlLoading(view: WebView?, request: WebResourceRequest?): Boolean {
                            val u = request?.url?.toString() ?: return false
                            val isAd = AD_HOSTS.any { u.contains(it, ignoreCase = true) }
                            if (isAd) {
                                seen.add("BLOCKED AD: ${u.take(180)}")
                                return true
                            }
                            seen.add("NAV: ${u.take(180)}")
                            return false
                        }

                        override fun onPageFinished(view: WebView?, url: String?) {
                            handler.postDelayed({ tap() }, 800)
                        }
                    }
                    wv.measure(View.MeasureSpec.makeMeasureSpec(w, View.MeasureSpec.EXACTLY), View.MeasureSpec.makeMeasureSpec(h, View.MeasureSpec.EXACTLY))
                    wv.layout(0, 0, w, h)
                    wv.translationX = -4000f
                    try {
                        CommonActivity.activity?.addContentView(wv, ViewGroup.LayoutParams(w, h))
                    } catch (_: Exception) {}
                    handler.postDelayed({ finish(null) }, 180_000L)
                    wv.loadUrl(pageUrl, mapOf("Referer" to initialReferer))
                } catch (e: Exception) {
                    ClipboardLogger.logAndCopy("Sniff Exception", e.stackTraceToString().take(800))
                    cont.resume(null)
                }
            }
        }
    }

    // =====================================================================================
    // HÀM CHÍNH: LOAD LINKS
    // =====================================================================================
    private fun cleanJsUrl(s: String) = s.replace("\\u0026", "&").replace("\\/", "/").replace("&amp;", "&")

    private fun absUrl(base: String, u: String): String {
        if (u.startsWith("http")) return u
        if (u.startsWith("//")) return "https:$u"
        val host = Regex("""^(https?://[^/]+)""").find(base)?.groupValues?.get(1) ?: return u
        return if (u.startsWith("/")) host + u else "$host/$u"
    }

    private fun guessWebSubLabel(url: String): String {
        val low = url.substringBefore("?").lowercase()
        val file = low.substringAfterLast('/')
        return when {
            file.contains("vie") || file.contains("viet") || Regex("""(^|[._-])vi([._-]|$)""").containsMatchIn(file) -> "Tiếng Việt [Web]"
            file.contains("eng") || Regex("""(^|[._-])en([._-]|$)""").containsMatchIn(file) -> "English [Web]"
            else -> "Web Subtitle"
        }
    }

    private fun collectWebSubsFromText(baseUrl: String, text: String, out: MutableList<Pair<String, String>>) {
        val seen = out.map { it.second }.toHashSet()
        val jsonTrackRegex = Regex(
            """\{[^{}]*?"(?:file|url|src)"\s*:\s*"([^"]+\.(?:vtt|srt)[^"]*)"[^{}]*?(?:"(?:label|lang|language)"\s*:\s*"([^"]+)")?[^{}]*?\}""",
            RegexOption.IGNORE_CASE
        )
        jsonTrackRegex.findAll(text).forEach { m ->
            val rawUrl = cleanJsUrl(m.groupValues[1])
            val full = absUrl(baseUrl, rawUrl)
            if (full.startsWith("http") && seen.add(full)) {
                val lbl = m.groupValues.getOrNull(2)?.takeIf { it.isNotBlank() } ?: guessWebSubLabel(full)
                out.add(lbl to full)
            }
        }
    }

    override suspend fun loadLinks(
        data: String,
        isCasting: Boolean,
        subtitleCallback: (SubtitleFile) -> Unit,
        callback: (ExtractorLink) -> Unit
    ): Boolean {
        ClipboardLogger.reset()
        ClipboardLogger.logAndCopy("LoadLinks Start", "Data: $data")
        val ref = parseRef(data)
        if (ref == null) {
            ClipboardLogger.logAndCopy("Error", "Invalid data format: $data")
            return false
        }
        val type = ref.type
        val tmdbId = ref.id
        val season = ref.season
        val episode = ref.episode

        if (type == "tv" && (season == null || episode == null)) {
            ClipboardLogger.logAndCopy("Error", "Thiếu season/episode: $data")
            return false
        }

        val cachedMeta = metaCache[tmdbId]
        val subPool: ExecutorService = Executors.newSingleThreadExecutor()
        val subFuture: Future<List<SubtitleFetcher.SubEntry>> = subPool.submit(
            Callable<List<SubtitleFetcher.SubEntry>> {
                SubtitleFetcher.fetch(
                    SubtitleFetcher.Query(
                        imdbId = cachedMeta?.imdbId,
                        tmdbId = tmdbId.toString(),
                        title = cachedMeta?.title.orEmpty(),
                        year = cachedMeta?.year,
                        season = if (type == "tv") season else null,
                        episode = if (type == "tv") episode else null,
                        isSeries = (type == "tv")
                    )
                )
            }
        )

        ApiServices.sendTraktScrobble("start", type, tmdbId, 0f, season, episode)

        val ua = "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/150.0.0.0 Safari/537.36"
        val webSubs = mutableListOf<Pair<String, String>>()

        try {
            val shEmbed = if (type == "movie") "$VIDSRC_SH/embed/movie/$tmdbId/" else "$VIDSRC_SH/embed/tv/$tmdbId/$season/$episode/"
            val srcApi = if (type == "movie") "$SRC_API?type=movie&id=$tmdbId"
            else "$SRC_API?type=tv&id=$tmdbId&season=$season&episode=$episode"

            ClipboardLogger.logAndCopy("Step1 vs_src", "URL: $srcApi")
            val r2 = app.get(srcApi, headers = mapOf(
                "User-Agent" to ua,
                "Accept" to "application/json",
                "Referer" to shEmbed,
                "Origin" to VIDSRC_SH
            ))
            ClipboardLogger.logAndCopy("Step1 resp", "HTTP ${r2.code}\n${r2.text.take(500)}")
            collectWebSubsFromText(srcApi, r2.text, webSubs)

            val srcUrl = Regex("""\"src\"\s*:\s*\"([^\"]+)\"""")
                .find(r2.text)?.groupValues?.get(1)?.let { cleanJsUrl(it) }
            ClipboardLogger.logAndCopy("Step1 src", "$srcUrl")

            var target: String? = null
            var wvReferer = "$VIDSRC_SH/"

            if (srcUrl != null) {
                try {
                    val r3 = app.get(srcUrl, headers = mapOf("User-Agent" to ua, "Referer" to "$VIDSRC_SH/"))
                    ClipboardLogger.logAndCopy("Step2 landing", "HTTP ${r3.code}, ${r3.text.length} bytes")
                    collectWebSubsFromText(srcUrl, r3.text, webSubs)
                    val playerUrl = Regex("""\"playerUrl\"\s*:\s*\"([^\"]+)\"""")
                        .find(r3.text)?.groupValues?.get(1)?.let { cleanJsUrl(it) }
                    ClipboardLogger.logAndCopy("Step2 playerUrl", "$playerUrl")
                    if (playerUrl != null) {
                        target = absUrl(srcUrl, playerUrl)
                        wvReferer = srcUrl
                    } else {
                        target = srcUrl
                        wvReferer = "$VIDSRC_SH/"
                    }
                } catch (e: Exception) {
                    if (e is java.util.concurrent.CancellationException) throw e
                    ClipboardLogger.logAndCopy("Step2 Fail", e.message ?: "")
                    target = srcUrl
                }
            }

            if (target == null) {
                target = shEmbed
                wvReferer = "$VIDSRC_SH/"
            }

            ClipboardLogger.logAndCopy("Step3 WebView", "Target: $target\nReferer: $wvReferer")
            val seen = mutableListOf<String>()
            val result = sniffStream(target!!, wvReferer, ua, seen)
            ClipboardLogger.logAndCopy("Seen (${seen.size})", seen.joinToString("\n").take(4500))

            if (result == null) {
                ClipboardLogger.logAndCopy("Error", "WebView không bắt được m3u8")
                return false
            }

            webSubs.addAll(result.subs)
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

            // 2. Tiếng Anh (OpenSubtitles / SubDL -> Web)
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

            // 3. Các phụ đề khác trực tiếp từ web player (nếu có)
            for ((lbl, url) in webSubs.filter {
                !SubtitleFetcher.isVietnameseLabel(it.first) && !SubtitleFetcher.isEnglishLabel(it.first)
            }.take(5)) {
                if (seenSubUrls.add(url)) {
                    subtitleCallback.invoke(SubtitleFile(lbl, url))
                    subCount++
                }
            }

            val finalUrl = cleanJsUrl(result.url)
            ApiServices.sendTraktScrobble("stop", type, tmdbId, 100f, season, episode)

            val linkHeaders = LinkedHashMap<String, String>()
            linkHeaders["User-Agent"] = result.ua
            if (result.referer.isNotBlank()) linkHeaders["Referer"] = result.referer
            if (result.origin.isNotBlank()) linkHeaders["Origin"] = result.origin
            linkHeaders["Accept"] = "*/*"
            linkHeaders["Accept-Language"] = "vi-VN,vi;q=0.9,en;q=0.8"
            if (result.cookie.isNotBlank()) linkHeaders["Cookie"] = result.cookie

            ClipboardLogger.logAndCopy(
                "Success",
                "URL: ${finalUrl.take(300)}\nReferer: ${result.referer}\nOrigin: ${result.origin}\nCookie: ${result.cookie.take(120)}\nSubs: $subCount"
            )

            callback.invoke(
                newExtractorLink(this.name, "Vidsrcme", finalUrl, ExtractorLinkType.M3U8) {
                    this.referer = result.referer
                    this.quality = Qualities.P1080.value
                    this.headers = linkHeaders
                }
            )
            return true
        } catch (e: Exception) {
            if (e is java.util.concurrent.CancellationException) throw e
            ClipboardLogger.logAndCopy("Exception", "Error: ${e.message}\nStackTrace: ${e.stackTraceToString().take(1500)}")
            return false
        } finally {
            subFuture.cancel(true)
            subPool.shutdownNow()
        }
    }
}

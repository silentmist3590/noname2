// Vidsrcto/build.gradle.kts

cloudstream {
    description = "Vidsrc.to provider with TMDB Proxy, OMDb, Trakt, OpenSubtitles & SubDL subtitles"
    authors = listOf("silentmist3590")
    version = 10
    status = 1
    tvTypes = listOf("Movie", "TvSeries")
    requiresResources = false
    language = "en"
}

android {
    namespace = "com.lagradost"
}

dependencies {
    // Các thư viện cơ bản (OkHttp, Gson, Jsoup) đã có sẵn trong Cloudstream SDK.
}

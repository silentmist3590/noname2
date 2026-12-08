// Vidsrcme/build.gradle.kts

cloudstream {
    description = "Vidsrcme provider with TMDB Proxy, OMDb, Trakt, OpenSubtitles & SubDL subtitles"
    authors = listOf("silentmist3590")
    status = 1
    version = 4
    tvTypes = listOf("Movie", "TvSeries")
    requiresResources = false
    language = "en"
}

android {
    namespace = "com.lagradost"
}

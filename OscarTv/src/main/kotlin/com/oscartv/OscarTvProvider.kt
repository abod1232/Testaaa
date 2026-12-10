package com.oscartv

import com.lagradost.cloudstream3.*
import com.lagradost.cloudstream3.utils.AppUtils.parseJson
import com.lagradost.cloudstream3.utils.ExtractorLink
import com.lagradost.cloudstream3.utils.ExtractorLinkType
import com.lagradost.cloudstream3.utils.Qualities
import com.lagradost.cloudstream3.utils.newExtractorLink
import com.fasterxml.jackson.annotation.JsonProperty
import java.net.URLDecoder
import java.net.URLEncoder
import java.security.MessageDigest
import java.util.UUID

class OscarTvProvider : MainAPI() {

    override var name = "Oscar TV"
    override var mainUrl = "https://brightpebblenorthfield.shop"
    override var lang = "ar"
    override val hasMainPage = true
    override val hasDownloadSupport = true
    override val supportedTypes = setOf(TvType.Movie, TvType.TvSeries, TvType.Anime)

    companion object {
        private const val PLAY_UA = "TDMuaHLS990"
        private const val DEFAULT_COOKIE = "ot=itpud5t.OUQB-Kb-taxmpyChVBpTjE94NpU"
    }

    private val attestationHash = "6e2fcda8631eb49ebcba4ca8ef4c597abe84654c7d3e8096db32bdd21ecf763f"
    private val pkgName = "com.drama.mp4"
    private val authToken = "196886a6e022e0c8fa5f592e441f6cb6ecb166ef0ec997c490fc00b6f24f1351"
    private val deviceId = "754c79c3-957a-301a-908d-d856eb7a9578"

    private fun xorBytes(data: ByteArray, key: ByteArray): ByteArray {
        val out = ByteArray(data.size)
        for (i in data.indices) {
            out[i] = (data[i].toInt() xor key[i % key.size].toInt()).toByte()
        }
        return out
    }

    private fun generateSignature(path: String, ts: String, nonce: String): String {
        val part1 = "$attestationHash|$pkgName".toByteArray(Charsets.UTF_8)
        val xor1 = xorBytes(part1, "OscarTV".toByteArray(Charsets.UTF_8))
        val rev1 = xor1.reversedArray()
        val xor2 = xorBytes(rev1, "IronGuard".toByteArray(Charsets.UTF_8))

        var h = MessageDigest.getInstance("SHA-256").digest(xor2)
        h = MessageDigest.getInstance("SHA-256").digest(h)
        h = MessageDigest.getInstance("SHA-256").digest(h)

        val payload = "$path|$ts|$nonce".toByteArray(Charsets.UTF_8)

        val ipad = ByteArray(64) { 0x36 }
        val opad = ByteArray(64) { 0x5c }
        for (i in h.indices) {
            ipad[i] = (h[i].toInt() xor 0x36).toByte()
            opad[i] = (h[i].toInt() xor 0x5c).toByte()
        }

        val inner = MessageDigest.getInstance("SHA-256").digest(ipad + payload)
        val finalHash = MessageDigest.getInstance("SHA-256").digest(opad + inner)

        // FIX #1: mask byte to unsigned BEFORE hex formatting.
        // In JVM, String.format("%02x", Byte) sign-extends negatives
        // (e.g. 0x80 = -128 → "ffffff80" = 8 chars instead of 2).
        return finalHash.joinToString("") { "%02x".format(it.toInt() and 0xFF) }
    }

    private fun enc(s: String): String = URLEncoder.encode(s, "UTF-8")

    private suspend fun appGet(path: String, queryParams: Map<String, String>? = null): String {
        val ts = (System.currentTimeMillis() / 1000).toString()
        val nonce = UUID.randomUUID().toString().replace("-", "").take(8)

        // FIX #2: sign ONLY the path (without query string), matching Python
        // where the query is passed via `params=` and never part of the signature.
        val basePath = path.substringBefore("?")
        val signPath = if (basePath.startsWith("/")) basePath else "/$basePath"
        val sig = generateSignature(signPath, ts, nonce)

        // Build final query string: existing part + new params (URL-encoded like Python's requests)
        val existingQuery = path.substringAfter("?", "").takeIf { it.isNotBlank() }
        val queryParts = mutableListOf<String>()
        existingQuery?.let { queryParts.add(it) }
        queryParams?.forEach { (k, v) -> queryParts.add("${enc(k)}=${enc(v)}") }
        val queryString = if (queryParts.isEmpty()) "" else "?" + queryParts.joinToString("&")

        val url = if (path.startsWith("http")) path else "$mainUrl$signPath$queryString"

        // FIX #4: do NOT set "accept-encoding" manually. OkHttp only auto-decompresses
        // gzip when the caller has NOT provided an Accept-Encoding header. Setting it
        // manually disables transparent decompression and `.text` returns raw gzip bytes.
        val headers = mapOf(
            "authorization" to "Bearer $authToken",
            "x-device-id" to deviceId,
            "x-iron-sig" to sig,
            "x-iron-ts" to ts,
            "x-iron-nonce" to nonce,
            "user-agent" to "okhttp/4.12.0"
        )
        return app.get(url, headers = headers).text
    }

    // FIX #3: authenticated GET on a full URL (used by load() and loadLinks()).
    // The original code called plain `app.get(url)` with no auth headers,
    // causing 401/403 on detail endpoints.
    private suspend fun appGetUrl(fullUrl: String): String {
        if (!fullUrl.startsWith(mainUrl)) {
            return app.get(fullUrl).text
        }
        val rel = fullUrl.removePrefix(mainUrl)
        val path = rel.substringBefore("?")
        val queryPart = rel.substringAfter("?", "").takeIf { it.isNotBlank() }
        val params = queryPart
            ?.split("&")
            ?.filter { it.isNotBlank() }
            ?.associate {
                val k = it.substringBefore("=")
                val v = it.substringAfter("=", "")
                k to URLDecoder.decode(v, "UTF-8")
            }
        return appGet(path, params)
    }

    override val mainPage = mainPageOf(
        "/api/v2/home.php" to "الرئيسية",
        "/api/movies/?page=" to "الأفلام",
        "/api/series/?page=" to "المسلسلات",
        "/api/anime/?page=" to "الأنمي"
    )

    override suspend fun getMainPage(page: Int, request: MainPageRequest): HomePageResponse {
        val path = request.data
        val results = mutableListOf<SearchResponse>()

        try {
            if (path == "/api/v2/home.php") {
                val responseString = appGet(path, mapOf("app_version" to "19"))
                val parsed = parseJson<HomeRoot>(responseString)

                parsed.data?.sections?.forEach { section ->
                    section.items?.forEach { item ->
                        val id = item.id ?: item.itemId ?: return@forEach
                        val title = item.titleAr ?: item.titleEn ?: item.seriesTitle ?: "مجهول"
                        val poster = fixUrlNull(item.poster ?: item.seriesPoster ?: item.banner)
                        val type = when (item.itemType) {
                            "movie" -> TvType.Movie
                            "anime" -> TvType.Anime
                            else -> TvType.TvSeries
                        }
                        val detailUrl = when (type) {
                            TvType.Movie -> "$mainUrl/api/movies/show.php?id=$id"
                            TvType.Anime -> "$mainUrl/api/anime/show.php?id=$id"
                            else -> "$mainUrl/api/series/show.php?id=$id"
                        }
                        results.add(
                            newTvSeriesSearchResponse(title, detailUrl, type) {
                                this.posterUrl = poster
                            }
                        )
                    }
                }
            } else {
                val fullPath = "$path$page&limit=20"
                val responseString = appGet(fullPath)
                val parsed = parseJson<GenericListRoot>(responseString)

                val type = when {
                    path.contains("movies") -> TvType.Movie
                    path.contains("anime") -> TvType.Anime
                    else -> TvType.TvSeries
                }

                parsed.data?.forEach { item ->
                    val id = item.id ?: return@forEach
                    val title = item.titleAr ?: item.titleEn ?: "مجهول"
                    val poster = fixUrlNull(item.poster)
                    val detailUrl = when (type) {
                        TvType.Movie -> "$mainUrl/api/movies/show.php?id=$id"
                        TvType.Anime -> "$mainUrl/api/anime/show.php?id=$id"
                        else -> "$mainUrl/api/series/show.php?id=$id"
                    }
                    results.add(
                        newTvSeriesSearchResponse(title, detailUrl, type) {
                            this.posterUrl = poster
                        }
                    )
                }
            }
        } catch (_: Exception) {}

        return newHomePageResponse(request.name, results)
    }

    override suspend fun search(query: String): List<SearchResponse> {
        val responseString = try {
            appGet(
                "/api/search/all.php",
                mapOf("q" to query, "limit" to "10", "app_version" to "19")
            )
        } catch (e: Exception) {
            return emptyList()
        }

        val parsed = try {
            parseJson<SearchRoot>(responseString)
        } catch (e: Exception) {
            return emptyList()
        }

        val dataObj = parsed.data ?: return emptyList()
        val results = mutableListOf<SearchResponse>()

        dataObj.series?.data?.forEach { item ->
            val id = item.id ?: return@forEach
            val title = item.titleAr ?: item.titleEn ?: "مجهول"
            results.add(
                newTvSeriesSearchResponse(title, "$mainUrl/api/series/show.php?id=$id", TvType.TvSeries) {
                    this.posterUrl = fixUrlNull(item.poster)
                }
            )
        }

        dataObj.movies?.data?.forEach { item ->
            val id = item.id ?: return@forEach
            val title = item.titleAr ?: item.titleEn ?: "مجهول"
            results.add(
                newMovieSearchResponse(title, "$mainUrl/api/movies/show.php?id=$id", TvType.Movie) {
                    this.posterUrl = fixUrlNull(item.poster)
                }
            )
        }

        dataObj.anime?.data?.forEach { item ->
            val id = item.id ?: return@forEach
            val title = item.titleAr ?: item.titleEn ?: "مجهول"
            results.add(
                newAnimeSearchResponse(title, "$mainUrl/api/anime/show.php?id=$id", TvType.Anime) {
                    this.posterUrl = fixUrlNull(item.poster)
                }
            )
        }

        return results
    }

    override suspend fun load(url: String): LoadResponse {
        // FIX #3: was `app.get(url).text` (no auth headers)
        val responseString = appGetUrl(url)
        val parsed = parseJson<DetailRoot>(responseString)
        val data = parsed.data ?: throw ErrorLoadingException("Invalid Data")

        val title = data.titleAr ?: data.titleEn ?: "مجهول"
        val poster = fixUrlNull(data.poster)
        val description = data.story
        val isAnime = url.contains("anime")
        val isMovie = url.contains("movies")

        if (isMovie) {
            return newMovieLoadResponse(title, url, TvType.Movie, url) {
                this.posterUrl = poster
                this.plot = description
            }
        }

        val episodes = mutableListOf<Episode>()

        if (isAnime) {
            val seasons: List<SeasonItem> = data.seasons ?: emptyList()
            for (season in seasons) {
                val seasonId = season.id ?: continue
                val epsResponse = appGet("/api/anime/episodes/", mapOf("season_id" to seasonId.toString()))
                val epsParsed = parseJson<EpisodesRoot>(epsResponse)

                val epsList: List<EpisodeItem> = epsParsed.data ?: emptyList()
                for (ep in epsList) {
                    val epId = ep.id ?: continue
                    val epNum = ep.episodeNumber ?: 1
                    episodes.add(
                        newEpisode("$mainUrl/api/anime/episodes/show.php?id=$epId") {
                            this.name = "الحلقة $epNum"
                            this.episode = epNum
                        }
                    )
                }
            }
        } else {
            val seriesId = data.id ?: 0
            val seasonsResp = appGet("/api/seasons/", mapOf("series_id" to seriesId.toString()))
            val seasonsParsed = parseJson<SeasonsRoot>(seasonsResp)

            val seasons: List<SeasonItem> = seasonsParsed.data ?: emptyList()
            for (season in seasons) {
                val seasonId = season.id ?: continue
                val epsResp = appGet("/api/episodes/", mapOf("season_id" to seasonId.toString()))
                val epsParsed = parseJson<EpisodesRoot>(epsResp)

                val epsList: List<EpisodeItem> = epsParsed.data ?: emptyList()
                for (ep in epsList) {
                    val epId = ep.id ?: continue
                    val epNum = ep.episodeNumber ?: 1
                    episodes.add(
                        newEpisode("$mainUrl/api/episodes/show.php?id=$epId") {
                            this.name = "الحلقة $epNum"
                            this.episode = epNum
                        }
                    )
                }
            }
        }

        val tvType = if (isAnime) TvType.Anime else TvType.TvSeries

        return newTvSeriesLoadResponse(title, url, tvType, episodes) {
            this.posterUrl = poster
            this.plot = description
        }
    }

    override suspend fun loadLinks(
        data: String,
        isCasting: Boolean,
        subtitleCallback: (SubtitleFile) -> Unit,
        callback: (ExtractorLink) -> Unit
    ): Boolean {
        // FIX #3: was `app.get(data).text` (no auth headers)
        val resp = appGetUrl(data)
        val parsed = parseJson<EpisodeDetailRoot>(resp)
        val watchLinks: List<WatchLink> = parsed.data?.watchLinks ?: return false

        for (link in watchLinks) {
            val u = link.url ?: continue
            val label = link.serverName ?: "Server"
            val qualityStr = link.quality ?: ""

            val extractedCookie = link.deepLink?.substringAfter("cookies=", "")
                ?.takeIf { it.isNotBlank() }
                ?.substringBefore("&")
                ?.let {
                    try { URLDecoder.decode(it, "UTF-8") } catch (_: Exception) { null }
                }

            val finalCookie = if (!extractedCookie.isNullOrBlank()) extractedCookie else DEFAULT_COOKIE
            val linkType = if (u.contains(".mp4")) ExtractorLinkType.VIDEO else ExtractorLinkType.M3U8

            val linkHeaders = mapOf(
                "User-Agent" to PLAY_UA,
                "Cookie" to finalCookie,
                "Connection" to "Keep-Alive",
                "Accept-Encoding" to "gzip"
            )

            val extractor = newExtractorLink(
                source = this.name,
                name = listOfNotNull(label, qualityStr.takeIf { it.isNotBlank() && it != "متعدد" }).joinToString(" "),
                url = u,
                type = linkType
            ) {
                this.headers = linkHeaders
                this.quality = qualityStr.replace("p", "").toIntOrNull()
                    ?.let { q -> Qualities.entries.firstOrNull { it.value == q }?.value } ?: Qualities.Unknown.value
            }

            callback(extractor)
        }
        return true
    }

    // ====== Data classes (كما هي بدون تغيير) ======
    data class HomeRoot(@JsonProperty("data") val data: HomeData?)
    data class HomeData(@JsonProperty("sections") val sections: List<HomeSection>?)
    data class HomeSection(
        @JsonProperty("title_ar") val titleAr: String?,
        @JsonProperty("items") val items: List<HomeItem>?
    )
    data class HomeItem(
        @JsonProperty("id") val id: Int?,
        @JsonProperty("item_id") val itemId: Int?,
        @JsonProperty("title_ar") val titleAr: String?,
        @JsonProperty("title_en") val titleEn: String?,
        @JsonProperty("series_title") val seriesTitle: String?,
        @JsonProperty("item_type") val itemType: String?,
        @JsonProperty("poster") val poster: String?,
        @JsonProperty("series_poster") val seriesPoster: String?,
        @JsonProperty("banner") val banner: String?
    )
    data class GenericListRoot(@JsonProperty("data") val data: List<MediaItem>?)

    data class SearchRoot(@JsonProperty("data") val data: SearchData?)
    data class SearchData(
        @JsonProperty("series") val series: ItemContainer?,
        @JsonProperty("movies") val movies: ItemContainer?,
        @JsonProperty("anime") val anime: ItemContainer?
    )
    data class ItemContainer(@JsonProperty("data") val data: List<MediaItem>?)
    data class MediaItem(
        @JsonProperty("id") val id: Int?,
        @JsonProperty("title_ar") val titleAr: String?,
        @JsonProperty("title_en") val titleEn: String?,
        @JsonProperty("poster") val poster: String?
    )

    data class DetailRoot(@JsonProperty("data") val data: MediaDetail?)
    data class MediaDetail(
        @JsonProperty("id") val id: Int?,
        @JsonProperty("title_ar") val titleAr: String?,
        @JsonProperty("title_en") val titleEn: String?,
        @JsonProperty("story") val story: String?,
        @JsonProperty("poster") val poster: String?,
        @JsonProperty("seasons") val seasons: List<SeasonItem>?
    )
    data class SeasonItem(
        @JsonProperty("id") val id: Int?,
        @JsonProperty("season_number") val seasonNumber: Int?
    )

    data class SeasonsRoot(@JsonProperty("data") val data: List<SeasonItem>?)
    data class EpisodesRoot(@JsonProperty("data") val data: List<EpisodeItem>?)
    data class EpisodeItem(
        @JsonProperty("id") val id: Int?,
        @JsonProperty("episode_number") val episodeNumber: Int?
    )

    data class EpisodeDetailRoot(@JsonProperty("data") val data: EpisodeDetailData?)
    data class EpisodeDetailData(@JsonProperty("watch_links") val watchLinks: List<WatchLink>?)
    data class WatchLink(
        @JsonProperty("server_name") val serverName: String?,
        @JsonProperty("url") val url: String?,
        @JsonProperty("quality") val quality: String?,
        @JsonProperty("deep_link") val deepLink: String?
    )
}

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

    // ==================== Helpers ====================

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
        return finalHash.joinToString("") { "%02x".format(it.toInt() and 0xFF) }
    }

    private fun enc(s: String): String = URLEncoder.encode(s, "UTF-8")

    /** "7.5" → 75 (range 0-100 as CloudStream requires) */
    private fun ratingToInt(s: String?): Int? =
        s?.toDoubleOrNull()?.let { (it * 10).toInt().coerceIn(0, 100) }

    /** أول قيمة غير فارغة من المرشحين، مع fixUrlNull */
    private fun pickPoster(vararg candidates: String?): String? =
        candidates.firstOrNull { !it.isNullOrBlank() }?.let { fixUrlNull(it) }

    /** بناء URL كامل لصورة من مسار نسبي */
    private fun imgUrl(path: String?): String? {
        if (path.isNullOrBlank()) return null
        val p = if (path.startsWith("http")) path else "$mainUrl$path"
        return fixUrlNull(p)
    }

    // ==================== HTTP ====================

    private suspend fun appGet(path: String, queryParams: Map<String, String>? = null): String {
        val ts = (System.currentTimeMillis() / 1000).toString()
        val nonce = UUID.randomUUID().toString().replace("-", "").take(8)
        val basePath = path.substringBefore("?")
        val signPath = if (basePath.startsWith("/")) basePath else "/$basePath"
        val sig = generateSignature(signPath, ts, nonce)
        val existingQuery = path.substringAfter("?", "").takeIf { it.isNotBlank() }
        val queryParts = mutableListOf<String>()
        existingQuery?.let { queryParts.add(it) }
        queryParams?.forEach { (k, v) -> queryParts.add("${enc(k)}=${enc(v)}") }
        val queryString = if (queryParts.isEmpty()) "" else "?" + queryParts.joinToString("&")

        val url = if (path.startsWith("http")) path else "$mainUrl$signPath$queryString"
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

    // ==================== Main Page ====================

    override val mainPage = mainPageOf(
        "/api/v2/home.php" to "الرئيسية",
        "/api/movies/?page=" to "الأفلام",
        "/api/series/?page=" to "المسلسلات",
        "/api/anime/?page=" to "الأنمي"
    )

    override suspend fun getMainPage(page: Int, request: MainPageRequest): HomePageResponse {
        val path = request.data
        val results = mutableListOf<SearchResponse>()
        val seenIds = mutableSetOf<String>()

        fun addItem(item: MediaItem, forcedType: TvType?) {
            val id = item.itemId ?: item.id ?: return
            val type = forcedType ?: when (item.itemType) {
                "movie" -> TvType.Movie
                "anime" -> TvType.Anime
                else -> TvType.TvSeries
            }
            val key = "$type:$id"
            if (!seenIds.add(key)) return
            val title = item.titleAr ?: item.titleEn ?: item.seriesTitle ?: "مجهول"
            val poster = pickPoster(item.poster, item.seriesPoster, item.thumbnail, item.banner, item.seriesBanner)
            val detailUrl = when (type) {
                TvType.Movie -> "$mainUrl/api/movies/show.php?id=$id"
                TvType.Anime -> "$mainUrl/api/anime/show.php?id=$id"
                else -> "$mainUrl/api/series/show.php?id=$id"
            }
            results.add(
                newTvSeriesSearchResponse(title, detailUrl, type) {
                    this.posterUrl = poster
                    this.year = item.releaseYear?.toIntOrNull()
                    this.plot = item.story
                }
            )
        }

        try {
            if (path == "/api/v2/home.php") {
                val responseString = appGet(path, mapOf("app_version" to "19"))

                // 1) محاولة القراءة كـ { data: { sections: [{items:[...]}] } }
                val asSections = try { parseJson<HomeRoot>(responseString) } catch (_: Exception) { null }
                if (asSections?.data?.sections != null) {
                    asSections.data.sections.forEach { section ->
                        section.items?.forEach { addItem(it, null) }
                    }
                } else if (asSections?.data?.items != null) {
                    asSections.data.items.forEach { addItem(it, null) }
                } else {
                    // 2) محاولة القراءة كـ { data: [...] } مباشرة
                    val asList = try { parseJson<GenericListRoot>(responseString) } catch (_: Exception) { null }
                    asList?.data?.forEach { addItem(it, null) }
                }
            } else {
                val fullPath = "$path$page&limit=20"
                val responseString = appGet(fullPath)
                val parsed = parseJson<GenericListRoot>(responseString)

                val forcedType = when {
                    path.contains("movies") -> TvType.Movie
                    path.contains("anime") -> TvType.Anime
                    else -> TvType.TvSeries
                }

                parsed.data?.forEach { addItem(it, forcedType) }
            }
        } catch (_: Exception) {}

        return newHomePageResponse(request.name, results)
    }

    // ==================== Search (infinite scroll) ====================

    override suspend fun search(query: String): List<SearchResponse>? {
        return search(query, 1)?.items
    }

    override suspend fun search(query: String, page: Int): SearchResponseList? {
        val allResults = mutableListOf<SearchResponse>()
        var anyHasMore = false
        val sections = listOf(
            Triple("/api/movies/", TvType.Movie, "movies"),
            Triple("/api/series/", TvType.TvSeries, "series"),
            Triple("/api/anime/", TvType.Anime, "anime")
        )

        for ((path, type, _) in sections) {
            val (items, hasMore) = searchSection(path, query, page, type)
            allResults.addAll(items)
            if (hasMore) anyHasMore = true
        }

        return newSearchResponseList(allResults, anyHasMore)
    }

    private suspend fun searchSection(
        path: String,
        query: String,
        page: Int,
        type: TvType
    ): Pair<List<SearchResponse>, Boolean> {
        val responseString = try {
            appGet(
                path,
                mapOf(
                    "search" to query,
                    "page" to page.toString(),
                    "limit" to "20"
                )
            )
        } catch (e: Exception) {
            return Pair(emptyList(), false)
        }

        val parsed = try {
            parseJson<SectionListRoot>(responseString)
        } catch (e: Exception) {
            return Pair(emptyList(), false)
        }

        val data = parsed.data ?: return Pair(emptyList(), false)
        val results = mutableListOf<SearchResponse>()

        for (item in data) {
            val id = item.id ?: continue
            val title = item.titleAr ?: item.titleEn ?: "مجهول"
            val poster = pickPoster(item.poster, item.seriesPoster, item.thumbnail, item.banner)
            val detailUrl = when (type) {
                TvType.Movie -> "$mainUrl/api/movies/show.php?id=$id"
                TvType.Anime -> "$mainUrl/api/anime/show.php?id=$id"
                else -> "$mainUrl/api/series/show.php?id=$id"
            }
            val searchResponse = when (type) {
                TvType.Movie -> newMovieSearchResponse(title, detailUrl, TvType.Movie) {
                    this.posterUrl = poster
                    this.year = item.releaseYear?.toIntOrNull()
                    this.plot = item.story
                }
                TvType.Anime -> newAnimeSearchResponse(title, detailUrl, TvType.Anime) {
                    this.posterUrl = poster
                    this.year = item.releaseYear?.toIntOrNull()
                    this.plot = item.story
                }
                else -> newTvSeriesSearchResponse(title, detailUrl, TvType.TvSeries) {
                    this.posterUrl = poster
                    this.year = item.releaseYear?.toIntOrNull()
                    this.plot = item.story
                }
            }
            results.add(searchResponse)
        }

        val totalPages = parsed.pagination?.totalPages
        val hasMore = when {
            totalPages != null -> page < totalPages
            else -> data.size >= 20
        }

        return Pair(results, hasMore)
    }

    // ==================== Load (detail + episodes) ====================

    override suspend fun load(url: String): LoadResponse {
        val responseString = appGetUrl(url)
        val parsed = parseJson<DetailRoot>(responseString)
        val data = parsed.data ?: throw ErrorLoadingException("Invalid Data")

        val title = data.titleAr ?: data.titleEn ?: "مجهول"
        val poster = pickPoster(data.poster, data.banner)
        val description = data.story
        val isAnime = url.contains("anime")
        val isMovie = url.contains("movies")
        val rating = ratingToInt(data.rating)

        // الوسوم: genres + year + age + country
        val tags = mutableListOf<String>()
        data.genres?.forEach { if (it.isNotBlank()) tags.add(it) }
        data.releaseYear?.let { tags.add(it) }
        data.ageRating?.let { tags.add(it) }
        data.countryName?.let { tags.add(it) }

        val actors = data.actors?.mapNotNull { a ->
            a.name?.let { newActor(it, imgUrl(a.photo), a.roleName) }
        }

        if (isMovie) {
            return newMovieLoadResponse(title, url, TvType.Movie, url) {
                this.posterUrl = poster
                this.plot = description
                this.year = data.releaseYear?.toIntOrNull()
                this.tags = tags
                this.rating = rating
                this.actors = actors
            }
        }

        val episodes = mutableListOf<Episode>()

        if (isAnime) {
            val seasons: List<SeasonItem> = data.seasons ?: emptyList()
            for (season in seasons) {
                val seasonId = season.id ?: continue
                val epsResponse = appGet(
                    "/api/anime/episodes/",
                    mapOf(
                        "season_id" to seasonId.toString(),
                        "per_page" to "1000",
                        "sort" to "desc"
                    )
                )
                val epsParsed = parseJson<EpisodesRoot>(epsResponse)
                val epsList: List<EpisodeItem> = epsParsed.data ?: emptyList()
                val seasonFallbackPoster = imgUrl(season.poster) ?: poster

                for (ep in epsList) {
                    val epId = ep.id ?: continue
                    val epNum = ep.episodeNumber ?: 1
                    val epPoster = imgUrl(ep.thumbnail)
                        ?: imgUrl(ep.seriesPoster)
                        ?: seasonFallbackPoster
                    episodes.add(
                        newEpisode("$mainUrl/api/anime/episodes/show.php?id=$epId") {
                            this.name = ep.title?.takeIf { it.isNotBlank() } ?: "الحلقة $epNum"
                            this.episode = epNum
                            this.posterUrl = epPoster
                            this.description = ep.description
                            this.duration = ep.duration?.div(60)
                            this.rating = ratingToInt(ep.imdbRating)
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
                val epsResp = appGet(
                    "/api/episodes/",
                    mapOf(
                        "season_id" to seasonId.toString(),
                        "per_page" to "1000"
                    )
                )
                val epsParsed = parseJson<EpisodesRoot>(epsResp)
                val epsList: List<EpisodeItem> = epsParsed.data ?: emptyList()
                val seasonFallbackPoster = imgUrl(season.poster) ?: poster

                for (ep in epsList) {
                    val epId = ep.id ?: continue
                    val epNum = ep.episodeNumber ?: 1
                    val epPoster = imgUrl(ep.thumbnail)
                        ?: imgUrl(ep.seriesPoster)
                        ?: seasonFallbackPoster
                    episodes.add(
                        newEpisode("$mainUrl/api/episodes/show.php?id=$epId") {
                            this.name = ep.title?.takeIf { it.isNotBlank() } ?: "الحلقة $epNum"
                            this.episode = epNum
                            this.posterUrl = epPoster
                            this.description = ep.description
                            this.duration = ep.duration?.div(60)
                            this.rating = ratingToInt(ep.imdbRating)
                        }
                    )
                }
            }
        }

        val tvType = if (isAnime) TvType.Anime else TvType.TvSeries

        return newTvSeriesLoadResponse(title, url, tvType, episodes) {
            this.posterUrl = poster
            this.plot = description
            this.year = data.releaseYear?.toIntOrNull()
            this.tags = tags
            this.rating = rating
            this.actors = actors
        }
    }

    // ==================== Load Links ====================

    override suspend fun loadLinks(
        data: String,
        isCasting: Boolean,
        subtitleCallback: (SubtitleFile) -> Unit,
        callback: (ExtractorLink) -> Unit
    ): Boolean {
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
                name = listOfNotNull(label, qualityStr.takeIf { it.isNotBlank() && it != "متعدد" })
                    .joinToString(" "),
                url = u,
                type = linkType
            ) {
                this.headers = linkHeaders
                this.quality = qualityStr.replace("p", "").toIntOrNull()
                    ?.let { q -> Qualities.entries.firstOrNull { it.value == q }?.value }
                    ?: Qualities.Unknown.value
            }

            callback(extractor)
        }
        return true
    }

    // ==================== Data Classes ====================

    data class HomeRoot(@JsonProperty("data") val data: HomeData?)

    data class HomeData(
        @JsonProperty("sections") val sections: List<HomeSection>?,
        @JsonProperty("data") val items: List<MediaItem>?
    )

    data class HomeSection(
        @JsonProperty("title_ar") val titleAr: String?,
        @JsonProperty("items") val items: List<MediaItem>?
    )

    data class GenericListRoot(
        @JsonProperty("data") val data: List<MediaItem>?,
        @JsonProperty("pagination") val pagination: PaginationRoot?
    )

    data class SectionListRoot(
        @JsonProperty("data") val data: List<MediaItem>?,
        @JsonProperty("pagination") val pagination: PaginationRoot?
    )

    data class SearchRoot(@JsonProperty("data") val data: SearchData?)
    data class SearchData(
        @JsonProperty("series") val series: ItemContainer?,
        @JsonProperty("movies") val movies: ItemContainer?,
        @JsonProperty("anime") val anime: ItemContainer?,
        @JsonProperty("pagination") val pagination: PaginationRoot?
    )
    data class ItemContainer(@JsonProperty("data") val data: List<MediaItem>?)

    data class PaginationRoot(
        @JsonProperty("total_pages") val totalPages: Int?,
        @JsonProperty("current_page") val currentPage: Int?,
        @JsonProperty("total") val total: Int?,
        @JsonProperty("has_more") val hasMore: Boolean?
    )

    /** يغطي: عناصر الرئيسية + القوائم + نتائج البحث + الحلقات */
    data class MediaItem(
        @JsonProperty("id") val id: Int?,
        @JsonProperty("item_type") val itemType: String?,
        @JsonProperty("item_id") val itemId: Int?,
        @JsonProperty("series_id") val seriesId: Int?,
        @JsonProperty("title_ar") val titleAr: String?,
        @JsonProperty("title_en") val titleEn: String?,
        @JsonProperty("series_title") val seriesTitle: String?,
        @JsonProperty("story") val story: String?,
        @JsonProperty("poster") val poster: String?,
        @JsonProperty("series_poster") val seriesPoster: String?,
        @JsonProperty("banner") val banner: String?,
        @JsonProperty("series_banner") val seriesBanner: String?,
        @JsonProperty("thumbnail") val thumbnail: String?,
        @JsonProperty("trailer_url") val trailerUrl: String?,
        @JsonProperty("rating") val rating: String?,
        @JsonProperty("rating_count") val ratingCount: Int?,
        @JsonProperty("views_count") val viewsCount: Int?,
        @JsonProperty("release_year") val releaseYear: String?,
        @JsonProperty("release_date") val releaseDate: String?,
        @JsonProperty("status") val status: String?,
        @JsonProperty("language") val language: String?,
        @JsonProperty("country") val country: String?,
        @JsonProperty("age_rating") val ageRating: String?,
        @JsonProperty("content_type") val contentType: String?,
        @JsonProperty("episode_count") val episodeCount: Int?,
        @JsonProperty("duration") val duration: Int?,
        @JsonProperty("genres") val genres: List<String>?,
        @JsonProperty("qualities") val qualities: String?
    )

    data class DetailRoot(@JsonProperty("data") val data: MediaDetail?)

    data class MediaDetail(
        @JsonProperty("id") val id: Int?,
        @JsonProperty("title_ar") val titleAr: String?,
        @JsonProperty("title_en") val titleEn: String?,
        @JsonProperty("story") val story: String?,
        @JsonProperty("poster") val poster: String?,
        @JsonProperty("banner") val banner: String?,
        @JsonProperty("rating") val rating: String?,
        @JsonProperty("rating_count") val ratingCount: Int?,
        @JsonProperty("views_count") val viewsCount: Int?,
        @JsonProperty("release_date") val releaseDate: String?,
        @JsonProperty("release_year") val releaseYear: String?,
        @JsonProperty("language") val language: String?,
        @JsonProperty("country") val country: String?,
        @JsonProperty("country_name") val countryName: String?,
        @JsonProperty("status") val status: String?,
        @JsonProperty("age_rating") val ageRating: String?,
        @JsonProperty("content_type") val contentType: String?,
        @JsonProperty("duration") val duration: Int?,
        @JsonProperty("genres") val genres: List<String>?,
        @JsonProperty("actors") val actors: List<Actor>?,
        @JsonProperty("crew") val crew: List<Actor>?,
        @JsonProperty("seasons") val seasons: List<SeasonItem>?
    )

    data class Actor(
        @JsonProperty("id") val id: Int?,
        @JsonProperty("name") val name: String?,
        @JsonProperty("photo") val photo: String?,
        @JsonProperty("role_name") val roleName: String?
    )

    data class SeasonItem(
        @JsonProperty("id") val id: Int?,
        @JsonProperty("season_number") val seasonNumber: Int?,
        @JsonProperty("title") val title: String?,
        @JsonProperty("poster") val poster: String?,
        @JsonProperty("release_year") val releaseYear: String?,
        @JsonProperty("release_date") val releaseDate: String?,
        @JsonProperty("episodes_count") val episodesCount: Int?
    )

    data class SeasonsRoot(@JsonProperty("data") val data: List<SeasonItem>?)

    data class EpisodesRoot(@JsonProperty("data") val data: List<EpisodeItem>?)

    data class EpisodeItem(
        @JsonProperty("id") val id: Int?,
        @JsonProperty("season_id") val seasonId: Int?,
        @JsonProperty("episode_number") val episodeNumber: Int?,
        @JsonProperty("title") val title: String?,
        @JsonProperty("description") val description: String?,
        @JsonProperty("thumbnail") val thumbnail: String?,
        @JsonProperty("duration") val duration: Int?,
        @JsonProperty("air_date") val airDate: String?,
        @JsonProperty("series_poster") val seriesPoster: String?,
        @JsonProperty("series_banner") val seriesBanner: String?,
        @JsonProperty("qualities") val qualities: String?,
        @JsonProperty("watch_links_count") val watchLinksCount: Int?,
        @JsonProperty("download_links_count") val downloadLinksCount: Int?,
        @JsonProperty("imdb_rating") val imdbRating: String?,
        @JsonProperty("imdb_votes") val imdbVotes: Int?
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

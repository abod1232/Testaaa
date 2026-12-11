package com.oscartv

import com.lagradost.cloudstream3.*
import com.lagradost.cloudstream3.utils.AppUtils.parseJson
import com.lagradost.cloudstream3.utils.ExtractorLink
import com.lagradost.cloudstream3.utils.ExtractorLinkType
import com.lagradost.cloudstream3.utils.Qualities
import com.lagradost.cloudstream3.utils.newExtractorLink
import com.fasterxml.jackson.annotation.JsonProperty
import com.fasterxml.jackson.annotation.JsonIgnoreProperties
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

    /** تحويل التقييم بأمان وبناء كائن Score المتوافق مع كلاودستريم */
    private fun ratingToScore(s: Any?): Score? {
        val ratingFloat = s?.toString()?.toFloatOrNull() ?: return null
        return if (ratingFloat > 0f) Score.from10(ratingFloat) else null
    }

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

    // ==================== Main Page Tabs ====================

    override val mainPage = mainPageOf(
        "/api/v2/home.php" to "الرئيسية",
        "/api/movies/?page=" to "الأفلام",
        "/api/series/?page=" to "المسلسلات",
        "/api/anime/?page=" to "الأنمي"
    )

    override suspend fun getMainPage(page: Int, request: MainPageRequest): HomePageResponse {
        val path = request.data

        // ================= 1. قسم الصفحة الرئيسية المتعدد =================
        if (path == "/api/v2/home.php") {
            if (page > 1) return newHomePageResponse(emptyList(), hasNext = false)

            val homePageLists = mutableListOf<HomePageList>()
            val responseString = appGet(path, mapOf("app_version" to "19"))
            val homeRoot = try { parseJson<HomeRoot>(responseString) } catch (_: Exception) { null }

            // أ) البانر العلوي المتحرك (المميز)
            val banners = homeRoot?.data?.banners?.mapNotNull { b ->
                val id = b.itemId ?: b.id ?: return@mapNotNull null
                val type = if (b.itemType == "movie") TvType.Movie else TvType.TvSeries
                val title = b.titleAr ?: b.titleEn ?: "مجهول"
                val poster = pickPoster(b.banner, b.poster)
                val detailUrl = if (type == TvType.Movie) "$mainUrl/api/movies/show.php?id=$id" else "$mainUrl/api/series/show.php?id=$id"

                newTvSeriesSearchResponse(title, detailUrl, type) {
                    this.posterUrl = poster
                    this.year = b.releaseYear?.toString()?.toIntOrNull()
                    this.score = ratingToScore(b.rating)
                }
            } ?: emptyList()

            if (banners.isNotEmpty()) {
                homePageLists.add(HomePageList("المميز", banners, isHorizontalImages = true))
            }

            // ب) جميع أقسام وفئات الصفحة الرئيسية
            homeRoot?.data?.sections?.forEach { section ->
                val sectionTitle = section.titleAr?.takeIf { it.isNotBlank() } ?: section.titleEn ?: return@forEach
                val secType = section.sectionType ?: ""

                // تخطي الأقسام الدعائية والمباريات الرياضية
                if (secType == "today_matches" || secType == "promo_banner_section" || secType == "promo_cards_row") {
                    return@forEach
                }

                val sectionItems = section.items?.mapNotNull { item ->
                    if (item.itemType == "content_list") return@mapNotNull null

                    val id = item.itemId ?: item.id ?: return@mapNotNull null
                    val isEpisode = secType == "latest_episodes" || item.episodeNumber != null

                    if (isEpisode) {
                        val epNum = item.episodeNumber ?: 1
                        val sNum = item.seasonNumber ?: 1
                        val sTitle = item.seriesTitle ?: "حلقة"
                        val title = "$sTitle - م$sNum ح$epNum"
                        val poster = pickPoster(item.thumbnail, item.seriesPoster, item.poster, item.seriesBanner)
                        val detailUrl = "$mainUrl/api/episodes/show.php?id=$id"

                        newMovieSearchResponse(title, detailUrl, TvType.TvSeries) {
                            this.posterUrl = poster
                            this.score = ratingToScore(item.rating)
                        }
                    } else {
                        val isMovie = secType.contains("movies") || item.itemType == "movie" || secType.contains("wrestling")
                        val isAnime = secType.contains("anime") || item.itemType == "anime"
                        val type = when {
                            isMovie -> TvType.Movie
                            isAnime -> TvType.Anime
                            else -> TvType.TvSeries
                        }
                        val title = item.titleAr ?: item.titleEn ?: item.seriesTitle ?: "مجهول"
                        val poster = pickPoster(item.poster, item.seriesPoster, item.thumbnail, item.bgImage, item.banner)
                        val detailUrl = when (type) {
                            TvType.Movie -> "$mainUrl/api/movies/show.php?id=$id"
                            TvType.Anime -> "$mainUrl/api/anime/show.php?id=$id"
                            else -> "$mainUrl/api/series/show.php?id=$id"
                        }

                        when (type) {
                            TvType.Movie -> newMovieSearchResponse(title, detailUrl, TvType.Movie) {
                                this.posterUrl = poster
                                this.year = item.releaseYear?.toString()?.toIntOrNull()
                                this.score = ratingToScore(item.rating)
                            }
                            TvType.Anime -> newAnimeSearchResponse(title, detailUrl, TvType.Anime) {
                                this.posterUrl = poster
                                this.year = item.releaseYear?.toString()?.toIntOrNull()
                                this.score = ratingToScore(item.rating)
                            }
                            else -> newTvSeriesSearchResponse(title, detailUrl, TvType.TvSeries) {
                                this.posterUrl = poster
                                this.year = item.releaseYear?.toString()?.toIntOrNull()
                                this.score = ratingToScore(item.rating)
                            }
                        }
                    }
                } ?: emptyList()

                if (sectionItems.isNotEmpty()) {
                    val isHorizontal = secType == "latest_episodes" || secType.contains("spotlight")
                    homePageLists.add(HomePageList(sectionTitle, sectionItems, isHorizontalImages = isHorizontal))
                }
            }

            return newHomePageResponse(homePageLists, hasNext = false)
        }

        // ================= 2. بقية التبويبات (الأفلام، المسلسلات، الأنمي) =================
        val fullPath = "$path$page&limit=20"
        val responseString = appGet(fullPath)
        val parsed = parseJson<GenericListRoot>(responseString)

        val forcedType = when {
            path.contains("movies") -> TvType.Movie
            path.contains("anime") -> TvType.Anime
            else -> TvType.TvSeries
        }

        val results = parsed.data?.mapNotNull { item ->
            val id = item.itemId ?: item.id ?: return@mapNotNull null
            val title = item.titleAr ?: item.titleEn ?: item.seriesTitle ?: "مجهول"
            val poster = pickPoster(item.poster, item.seriesPoster, item.thumbnail, item.banner, item.seriesBanner)
            val detailUrl = when (forcedType) {
                TvType.Movie -> "$mainUrl/api/movies/show.php?id=$id"
                TvType.Anime -> "$mainUrl/api/anime/show.php?id=$id"
                else -> "$mainUrl/api/series/show.php?id=$id"
            }
            when (forcedType) {
                TvType.Movie -> newMovieSearchResponse(title, detailUrl, TvType.Movie) {
                    this.posterUrl = poster
                    this.year = item.releaseYear?.toString()?.toIntOrNull()
                    this.score = ratingToScore(item.rating)
                }
                TvType.Anime -> newAnimeSearchResponse(title, detailUrl, TvType.Anime) {
                    this.posterUrl = poster
                    this.year = item.releaseYear?.toString()?.toIntOrNull()
                    this.score = ratingToScore(item.rating)
                }
                else -> newTvSeriesSearchResponse(title, detailUrl, TvType.TvSeries) {
                    this.posterUrl = poster
                    this.year = item.releaseYear?.toString()?.toIntOrNull()
                    this.score = ratingToScore(item.rating)
                }
            }
        } ?: emptyList()

        val hasMore = (parsed.pagination?.totalPages?.let { page < it }) ?: (results.size >= 20)
        return newHomePageResponse(request.name, results, hasNext = hasMore)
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
            val scoreObj = ratingToScore(item.rating)

            val searchResponse = when (type) {
                TvType.Movie -> newMovieSearchResponse(title, detailUrl, TvType.Movie) {
                    this.posterUrl = poster
                    this.year = item.releaseYear?.toString()?.toIntOrNull()
                    this.score = scoreObj
                }
                TvType.Anime -> newAnimeSearchResponse(title, detailUrl, TvType.Anime) {
                    this.posterUrl = poster
                    this.year = item.releaseYear?.toString()?.toIntOrNull()
                    this.score = scoreObj
                }
                else -> newTvSeriesSearchResponse(title, detailUrl, TvType.TvSeries) {
                    this.posterUrl = poster
                    this.year = item.releaseYear?.toString()?.toIntOrNull()
                    this.score = scoreObj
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
        // إذا كان الرابط لحلقة مباشرة تم النقر عليها من الصفحة الرئيسية
        if (url.contains("/api/episodes/show.php") || url.contains("/api/anime/episodes/show.php")) {
            val resp = appGetUrl(url)
            val epDetail = try { parseJson<EpisodeDetailRoot>(resp) } catch (_: Exception) { null }
            val title = epDetail?.data?.title?.takeIf { it.isNotBlank() } ?: "الحلقة"
            val poster = imgUrl(epDetail?.data?.thumbnail) ?: imgUrl(epDetail?.data?.seriesPoster)
            return newMovieLoadResponse(title, url, TvType.TvSeries, url) {
                this.posterUrl = poster
                this.plot = epDetail?.data?.description
            }
        }

        val responseString = appGetUrl(url)
        val parsed = parseJson<DetailRoot>(responseString)
        val data = parsed.data ?: throw ErrorLoadingException("Invalid Data")

        val title = data.titleAr ?: data.titleEn ?: "مجهول"
        val poster = pickPoster(data.poster, data.banner)
        val description = data.story
        val isAnime = url.contains("anime")
        val isMovie = url.contains("movies")
        val ratingScore = ratingToScore(data.rating)

        // الوسوم
        val tags = mutableListOf<String>()
        fun addGenre(item: Any?) {
            when (item) {
                is String -> {
                    item.split(",").forEach { g ->
                        val clean = g.trim()
                        if (clean.isNotBlank() && !tags.contains(clean)) tags.add(clean)
                    }
                }
                is Map<*, *> -> {
                    val name = (item["name"] ?: item["title"] ?: item["name_ar"] ?: item["name_en"])?.toString()?.trim()
                    if (!name.isNullOrBlank() && !tags.contains(name)) tags.add(name)
                }
                is List<*> -> {
                    item.forEach { addGenre(it) }
                }
            }
        }
        addGenre(data.genres)
        addGenre(data.genreList)

        data.releaseYear?.toString()?.let { if (it.isNotBlank() && !tags.contains(it)) tags.add(it) }
        data.ageRating?.let { if (it.isNotBlank() && !tags.contains(it)) tags.add(it) }
        data.countryName?.let { if (it.isNotBlank() && !tags.contains(it)) tags.add(it) }

        // الممثلون
        val actors: List<ActorData>? = data.actors?.mapNotNull { a ->
            val n = a.name?.trim()?.takeIf { it.isNotEmpty() } ?: return@mapNotNull null
            val img = imgUrl(a.photo) ?: "defaultImages/not_available.jpg"
            ActorData(
                Actor(name = n, image = img),
                roleString = a.roleName
            )
        }

        val yearInt = data.releaseYear?.toString()?.toIntOrNull()

        if (isMovie) {
            return newMovieLoadResponse(title, url, TvType.Movie, url) {
                this.posterUrl = poster
                this.plot = description
                this.year = yearInt
                this.tags = tags
                this.score = ratingScore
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
                        }
                    )
                }
            }
        }

        val tvType = if (isAnime) TvType.Anime else TvType.TvSeries

        return newTvSeriesLoadResponse(title, url, tvType, episodes) {
            this.posterUrl = poster
            this.plot = description
            this.year = yearInt
            this.tags = tags
            this.score = ratingScore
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

    @JsonIgnoreProperties(ignoreUnknown = true)
    data class HomeRoot(
        @JsonProperty("status") val status: String? = null,
        @JsonProperty("data") val data: HomeData? = null
    )

    @JsonIgnoreProperties(ignoreUnknown = true)
    data class HomeData(
        @JsonProperty("banners") val banners: List<HomeBannerItem>? = null,
        @JsonProperty("sections") val sections: List<HomeSectionItem>? = null
    )

    @JsonIgnoreProperties(ignoreUnknown = true)
    data class HomeBannerItem(
        @JsonProperty("id") val id: Any? = null,
        @JsonProperty("item_type") val itemType: String? = null,
        @JsonProperty("item_id") val itemId: Any? = null,
        @JsonProperty("title_ar") val titleAr: String? = null,
        @JsonProperty("title_en") val titleEn: String? = null,
        @JsonProperty("poster") val poster: String? = null,
        @JsonProperty("banner") val banner: String? = null,
        @JsonProperty("rating") val rating: Any? = null,
        @JsonProperty("release_year") val releaseYear: Any? = null
    )

    @JsonIgnoreProperties(ignoreUnknown = true)
    data class HomeSectionItem(
        @JsonProperty("id") val id: Any? = null,
        @JsonProperty("section_type") val sectionType: String? = null,
        @JsonProperty("title_ar") val titleAr: String? = null,
        @JsonProperty("title_en") val titleEn: String? = null,
        @JsonProperty("items") val items: List<HomeMediaItem>? = null
    )

    @JsonIgnoreProperties(ignoreUnknown = true)
    data class HomeMediaItem(
        @JsonProperty("id") val id: Any? = null,
        @JsonProperty("item_id") val itemId: Any? = null,
        @JsonProperty("item_type") val itemType: String? = null,
        @JsonProperty("title_ar") val titleAr: String? = null,
        @JsonProperty("title_en") val titleEn: String? = null,
        @JsonProperty("series_title") val seriesTitle: String? = null,
        @JsonProperty("poster") val poster: String? = null,
        @JsonProperty("series_poster") val seriesPoster: String? = null,
        @JsonProperty("thumbnail") val thumbnail: String? = null,
        @JsonProperty("banner") val banner: String? = null,
        @JsonProperty("series_banner") val seriesBanner: String? = null,
        @JsonProperty("bg_image") val bgImage: String? = null,
        @JsonProperty("rating") val rating: Any? = null,
        @JsonProperty("release_year") val releaseYear: Any? = null,
        @JsonProperty("season_number") val seasonNumber: Int? = null,
        @JsonProperty("episode_number") val episodeNumber: Int? = null
    )

    @JsonIgnoreProperties(ignoreUnknown = true)
    data class GenericListRoot(
        @JsonProperty("data") val data: List<MediaItem>?,
        @JsonProperty("pagination") val pagination: PaginationRoot?
    )

    @JsonIgnoreProperties(ignoreUnknown = true)
    data class SectionListRoot(
        @JsonProperty("data") val data: List<MediaItem>?,
        @JsonProperty("pagination") val pagination: PaginationRoot?
    )

    @JsonIgnoreProperties(ignoreUnknown = true)
    data class SearchRoot(@JsonProperty("data") val data: SearchData?)

    @JsonIgnoreProperties(ignoreUnknown = true)
    data class SearchData(
        @JsonProperty("series") val series: ItemContainer?,
        @JsonProperty("movies") val movies: ItemContainer?,
        @JsonProperty("anime") val anime: ItemContainer?,
        @JsonProperty("pagination") val pagination: PaginationRoot?
    )

    @JsonIgnoreProperties(ignoreUnknown = true)
    data class ItemContainer(@JsonProperty("data") val data: List<MediaItem>?)

    @JsonIgnoreProperties(ignoreUnknown = true)
    data class PaginationRoot(
        @JsonProperty("total_pages") val totalPages: Int?
    )

    @JsonIgnoreProperties(ignoreUnknown = true)
    data class MediaItem(
        @JsonProperty("id") val id: Any?,
        @JsonProperty("item_id") val itemId: Any?,
        @JsonProperty("item_type") val itemType: String?,
        @JsonProperty("title_ar") val titleAr: String?,
        @JsonProperty("title_en") val titleEn: String?,
        @JsonProperty("series_title") val seriesTitle: String?,
        @JsonProperty("poster") val poster: String?,
        @JsonProperty("series_poster") val seriesPoster: String?,
        @JsonProperty("thumbnail") val thumbnail: String?,
        @JsonProperty("banner") val banner: String?,
        @JsonProperty("series_banner") val seriesBanner: String?,
        @JsonProperty("release_year") val releaseYear: Any?,
        @JsonProperty("rating") val rating: Any?
    )

    @JsonIgnoreProperties(ignoreUnknown = true)
    data class DetailRoot(
        @JsonProperty("data") val data: MediaDetail?
    )

    @JsonIgnoreProperties(ignoreUnknown = true)
    data class MediaDetail(
        @JsonProperty("id") val id: Any?,
        @JsonProperty("title_ar") val titleAr: String?,
        @JsonProperty("title_en") val titleEn: String?,
        @JsonProperty("story") val story: String?,
        @JsonProperty("poster") val poster: String?,
        @JsonProperty("banner") val banner: String?,
        @JsonProperty("rating") val rating: Any?,
        @JsonProperty("release_year") val releaseYear: Any?,
        @JsonProperty("age_rating") val ageRating: String?,
        @JsonProperty("country_name") val countryName: String?,
        @JsonProperty("genres") val genres: Any?,
        @JsonProperty("genre_list") val genreList: Any?,
        @JsonProperty("actors") val actors: List<ActorItem>?,
        @JsonProperty("seasons") val seasons: List<SeasonItem>?
    )

    @JsonIgnoreProperties(ignoreUnknown = true)
    data class ActorItem(
        @JsonProperty("name") val name: String?,
        @JsonProperty("photo") val photo: String?,
        @JsonProperty("role_name") val roleName: String?
    )

    @JsonIgnoreProperties(ignoreUnknown = true)
    data class SeasonsRoot(
        @JsonProperty("data") val data: List<SeasonItem>?
    )

    @JsonIgnoreProperties(ignoreUnknown = true)
    data class SeasonItem(
        @JsonProperty("id") val id: Any?,
        @JsonProperty("poster") val poster: String?
    )

    @JsonIgnoreProperties(ignoreUnknown = true)
    data class EpisodesRoot(
        @JsonProperty("data") val data: List<EpisodeItem>?
    )

    @JsonIgnoreProperties(ignoreUnknown = true)
    data class EpisodeItem(
        @JsonProperty("id") val id: Any?,
        @JsonProperty("episode_number") val episodeNumber: Int?,
        @JsonProperty("title") val title: String?,
        @JsonProperty("thumbnail") val thumbnail: String?,
        @JsonProperty("series_poster") val seriesPoster: String?,
        @JsonProperty("description") val description: String?
    )

    @JsonIgnoreProperties(ignoreUnknown = true)
    data class EpisodeDetailRoot(
        @JsonProperty("data") val data: EpisodeDetailData?
    )

    @JsonIgnoreProperties(ignoreUnknown = true)
    data class EpisodeDetailData(
        @JsonProperty("title") val title: String? = null,
        @JsonProperty("description") val description: String? = null,
        @JsonProperty("thumbnail") val thumbnail: String? = null,
        @JsonProperty("series_poster") val seriesPoster: String? = null,
        @JsonProperty("watch_links") val watchLinks: List<WatchLink>? = null
    )

    @JsonIgnoreProperties(ignoreUnknown = true)
    data class WatchLink(
        @JsonProperty("url") val url: String?,
        @JsonProperty("server_name") val serverName: String?,
        @JsonProperty("quality") val quality: String?,
        @JsonProperty("deep_link") val deepLink: String?
    )
}

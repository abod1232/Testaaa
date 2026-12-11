package com.oscartv

import android.content.Context
import android.util.Log
import androidx.preference.PreferenceManager
import com.lagradost.cloudstream3.*
import com.lagradost.cloudstream3.utils.AppUtils.parseJson
import com.lagradost.cloudstream3.utils.ExtractorLink
import com.lagradost.cloudstream3.utils.ExtractorLinkType
import com.lagradost.cloudstream3.utils.Qualities
import com.lagradost.cloudstream3.utils.newExtractorLink
import com.lagradost.cloudstream3.utils.Coroutines.ioSafe
import com.fasterxml.jackson.annotation.JsonProperty
import com.fasterxml.jackson.annotation.JsonIgnoreProperties
import java.net.URLDecoder
import java.net.URLEncoder
import java.security.MessageDigest
import java.util.UUID

class OscarTvProvider(val context: Context) : MainAPI() {

    override var name = "Oscar TV"
    override var mainUrl = "https://brightpebblenorthfield.shop"
    override var lang = "ar"
    override val hasMainPage = true
    override val hasDownloadSupport = true
    override val supportedTypes = setOf(TvType.Movie, TvType.TvSeries, TvType.Anime)

    companion object {
        private const val PLAY_UA = "TDMuaHLS990"
        private const val DEFAULT_COOKIE = "ot=itpud5t.OUQB-Kb-taxmpyChVBpTjE94NpU"
        private val dynamicUrlCache = mutableMapOf<String, String>()
    }

    private val attestationHash = "6e2fcda8631eb49ebcba4ca8ef4c597abe84654c7d3e8096db32bdd21ecf763f"
    private val pkgName = "com.drama.mp4"
    private val authToken = "196886a6e022e0c8fa5f592e441f6cb6ecb166ef0ec997c490fc00b6f24f1351"
    private val deviceId = "754c79c3-957a-301a-908d-d856eb7a9578"

    private var cachedMainPage: List<MainPageData>? = null

    init {
        try {
            PreferenceManager.getDefaultSharedPreferences(context)
                .registerOnSharedPreferenceChangeListener { _, _ ->
                    Log.d(name, "⚙️ Settings changed! Refreshing mainPage cache.")
                    cachedMainPage = null
                }
        } catch (_: Exception) {}
    }

    // ==================== Dynamic Cache & Memory Logic ====================

    private fun isCalledFromSearch(): Boolean {
        return Thread.currentThread().stackTrace.any {
            it.className.contains("SearchViewModel") ||
            it.className.contains("SearchFragment") ||
            it.className.contains("SearchHelper")
        }
    }

    private fun saveCachedGroups(groups: List<Pair<String, String>>) {
        try {
            val prefs = PreferenceManager.getDefaultSharedPreferences(context)
            val serialized = groups.joinToString(",,,") { "${it.first}|||${it.second}" }
            prefs.edit().putString("oscar_cached_groups_v1", serialized).apply()
        } catch (_: Exception) {}
    }

    private fun getSavedGroups(): List<Pair<String, String>> {
        return try {
            val prefs = PreferenceManager.getDefaultSharedPreferences(context)
            val raw = prefs.getString("oscar_cached_groups_v1", "") ?: ""
            if (raw.isBlank()) return emptyList()
            raw.split(",,,").mapNotNull {
                val parts = it.split("|||")
                if (parts.size == 2) parts[0] to parts[1] else null
            }
        } catch (e: Exception) {
            emptyList()
        }
    }

    private fun injectUrlToHomePageList(hp: HomePageList, url: String, title: String) {
        val candidateFieldNames = listOf("data", "requestData", "request", "pageUrl", "url", "extra", "nextPage", "params", "metadata")
        for (fName in candidateFieldNames) {
            try {
                val f = hp.javaClass.getDeclaredField(fName)
                f.isAccessible = true
                f.set(hp, url)
                return
            } catch (_: Exception) {}
        }
    }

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

    private fun ratingToScore(s: Any?): Score? {
        val ratingFloat = s?.toString()?.toFloatOrNull() ?: return null
        return if (ratingFloat > 0f) Score.from10(ratingFloat) else null
    }

    private fun pickPoster(vararg candidates: String?): String? =
        candidates.firstOrNull { !it.isNullOrBlank() }?.let { fixUrlNull(it) }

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

    // ==================== Main Page Tabs Builder ====================

    override val mainPage: List<MainPageData>
        get() {
            cachedMainPage?.let { return it }

            val prefs = PreferenceManager.getDefaultSharedPreferences(context)
            val generatedPages = mutableListOf<MainPageData>()

            // 1. البانر
            if (prefs.getBoolean("oscar_banner", true)) {
                generatedPages.add(mainPageOf("OSCAR_BANNER" to "المميز").first())
            }

            // 2. الفئات الديناميكية (تُقرأ من الذاكرة وتتحدث في الخلفية)
            if (prefs.getBoolean("oscar_dynamic_home", true)) {
                val savedGroups = getSavedGroups()
                if (savedGroups.isNotEmpty()) {
                    savedGroups.forEach { (title, url) ->
                        generatedPages.add(mainPageOf(url to title).first())
                        dynamicUrlCache[title] = url
                    }
                } else {
                    generatedPages.add(mainPageOf("/api/v2/home.php" to "الصفحة الرئيسية").first())
                }

                // فحص التحديثات في الخلفية وتحديث الكاش للمرات القادمة
                if (!isCalledFromSearch()) {
                    ioSafe {
                        try {
                            val resp = appGet("/api/v2/home.php", mapOf("app_version" to "19"))
                            val homeRoot = parseJson<HomeRoot>(resp)
                            val newGroups = mutableListOf<Pair<String, String>>()

                            homeRoot.data?.sections?.forEach { sec ->
                                val title = sec.titleAr?.takeIf { it.isNotBlank() } ?: sec.titleEn ?: return@forEach
                                val secType = sec.sectionType ?: ""
                                if (secType == "today_matches" || secType == "promo_banner_section" || secType == "promo_cards_row") return@forEach

                                val catId = sec.contentCategoryFilter ?: (sec.contentFilters?.get("category_id")?.toString()?.toIntOrNull())
                                val paginationUrl = when {
                                    secType == "latest_episodes" -> if (catId != null) "/api/episodes/?category_id=$catId&page=" else "/api/episodes/?page="
                                    secType == "movies" || secType == "movies_top" -> if (catId != null) "/api/movies/?category_id=$catId&page=" else "/api/movies/?page="
                                    secType == "ongoing_series" -> if (catId != null) "/api/series/?category_id=$catId&status=ongoing&page=" else "/api/series/?status=ongoing&page="
                                    secType == "latest_additions" -> if (catId != null) "/api/series/?category_id=$catId&page=" else "/api/series/?page="
                                    secType == "most_viewed" -> "/api/series/?sort=views_desc&page="
                                    secType == "latest_wrestling" -> "/api/wrestling/?page="
                                    else -> "/api/series/?page="
                                }
                                newGroups.add(title to paginationUrl)
                            }

                            if (newGroups.isNotEmpty() && newGroups != savedGroups) {
                                Log.d(name, "🔄 Dynamic categories changed! Updating memory cache.")
                                saveCachedGroups(newGroups)
                                cachedMainPage = null
                            }
                        } catch (_: Exception) {}
                    }
                }
            }

            // 3. الفئات الثابتة الأساسية فقط (الأفلام، المسلسلات، الأنمي، المصارعة)
            if (prefs.getBoolean("oscar_tab_movies", true)) {
                generatedPages.add(mainPageOf("/api/movies/?page=" to "الأفلام").first())
            }
            if (prefs.getBoolean("oscar_tab_series", true)) {
                generatedPages.add(mainPageOf("/api/series/?page=" to "المسلسلات").first())
            }
            if (prefs.getBoolean("oscar_tab_anime", true)) {
                generatedPages.add(mainPageOf("/api/anime/?page=" to "الأنمي").first())
            }
            if (prefs.getBoolean("oscar_tab_wrestling", true)) {
                generatedPages.add(mainPageOf("/api/wrestling/?page=" to "المصارعة").first())
            }

            if (!isCalledFromSearch()) {
                cachedMainPage = generatedPages
            }
            return generatedPages
        }

    // ==================== Get MainPage ====================

    override suspend fun getMainPage(page: Int, request: MainPageRequest): HomePageResponse {
        val requestData = request.data ?: ""
        val requestName = request.name ?: "القسم"
        val homePageLists = mutableListOf<HomePageList>()

        // أ) البانر المستقل
        if (requestData == "OSCAR_BANNER") {
            if (page == 1) {
                val resp = appGet("/api/v2/home.php", mapOf("app_version" to "19"))
                val homeRoot = try { parseJson<HomeRoot>(resp) } catch (_: Exception) { null }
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
                    homePageLists.add(HomePageList(requestName, banners, isHorizontalImages = true))
                }
            }
            return newHomePageResponse(homePageLists, hasNext = false)
        }

        // ب) تشغيل أول مرة قبل بناء الكاش
        if (requestData == "/api/v2/home.php" && page == 1) {
            val resp = appGet(requestData, mapOf("app_version" to "19"))
            val homeRoot = try { parseJson<HomeRoot>(resp) } catch (_: Exception) { null }
            val newGroups = mutableListOf<Pair<String, String>>()

            homeRoot?.data?.sections?.forEach { sec ->
                val title = sec.titleAr?.takeIf { it.isNotBlank() } ?: sec.titleEn ?: return@forEach
                val secType = sec.sectionType ?: ""
                if (secType == "today_matches" || secType == "promo_banner_section" || secType == "promo_cards_row") return@forEach

                val catId = sec.contentCategoryFilter ?: (sec.contentFilters?.get("category_id")?.toString()?.toIntOrNull())
                val paginationUrl = when {
                    secType == "latest_episodes" -> if (catId != null) "/api/episodes/?category_id=$catId&page=" else "/api/episodes/?page="
                    secType == "movies" || secType == "movies_top" -> if (catId != null) "/api/movies/?category_id=$catId&page=" else "/api/movies/?page="
                    secType == "ongoing_series" -> if (catId != null) "/api/series/?category_id=$catId&status=ongoing&page=" else "/api/series/?status=ongoing&page="
                    secType == "latest_additions" -> if (catId != null) "/api/series/?category_id=$catId&page=" else "/api/series/?page="
                    secType == "most_viewed" -> "/api/series/?sort=views_desc&page="
                    secType == "latest_wrestling" -> "/api/wrestling/?page="
                    else -> "/api/series/?page="
                }
                newGroups.add(title to paginationUrl)
                dynamicUrlCache[title] = paginationUrl

                val parsedItems = sec.items?.mapNotNull { item ->
                    mapMediaItemToSearchResponse(item, secType)
                } ?: emptyList()

                if (parsedItems.isNotEmpty()) {
                    val hpList = HomePageList(title, parsedItems, isHorizontalImages = secType == "latest_episodes")
                    injectUrlToHomePageList(hpList, paginationUrl, title)
                    homePageLists.add(hpList)
                }
            }
            if (newGroups.isNotEmpty()) saveCachedGroups(newGroups)
            return newHomePageResponse(homePageLists, hasNext = false)
        }

        // ج) التمرير والصفحات لجميع الفئات (الثابتة 4 + الديناميكية المخزنة بالذاكرة)
        var actualUrl = requestData
        if (dynamicUrlCache.containsKey(requestName)) {
            actualUrl = dynamicUrlCache[requestName] ?: requestData
        }

        val fullUrl = if (actualUrl.contains("page=")) "$actualUrl$page&limit=20" else "$actualUrl$page"
        val responseString = try { appGet(fullUrl) } catch (_: Exception) { return newHomePageResponse(emptyList(), hasNext = false) }
        val parsed = try { parseJson<GenericListRoot>(responseString) } catch (_: Exception) { null }

        val forcedType = when {
            actualUrl.contains("wrestling") || actualUrl.contains("movies") -> TvType.Movie
            actualUrl.contains("anime") -> TvType.Anime
            else -> TvType.TvSeries
        }

        val results = parsed?.data?.mapNotNull { item ->
            val id = item.itemId ?: item.id ?: return@mapNotNull null
            val isWrestling = actualUrl.contains("wrestling")
            val isEpisode = actualUrl.contains("episodes") || item.episodeNumber != null

            if (isEpisode) {
                val epNum = item.episodeNumber ?: 1
                val sTitle = item.seriesTitle ?: "حلقة"
                val title = "$sTitle - ح$epNum"
                val poster = pickPoster(item.thumbnail, item.seriesPoster, item.poster, item.seriesBanner)
                newMovieSearchResponse(title, "$mainUrl/api/episodes/show.php?id=$id", TvType.TvSeries) {
                    this.posterUrl = poster
                    this.score = ratingToScore(item.rating)
                }
            } else {
                val title = item.titleAr ?: item.titleEn ?: item.seriesTitle ?: "مجهول"
                val poster = pickPoster(item.poster, item.seriesPoster, item.thumbnail, item.banner, item.seriesBanner)
                val detailUrl = when {
                    isWrestling -> "$mainUrl/api/wrestling/show.php?id=$id"
                    forcedType == TvType.Movie -> "$mainUrl/api/movies/show.php?id=$id"
                    forcedType == TvType.Anime -> "$mainUrl/api/anime/show.php?id=$id"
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
            }
        } ?: emptyList()

        if (results.isNotEmpty()) {
            val hpList = HomePageList(requestName, results, isHorizontalImages = actualUrl.contains("episodes"))
            injectUrlToHomePageList(hpList, actualUrl, requestName)
            homePageLists.add(hpList)
        }

        val hasMore = (parsed?.pagination?.totalPages?.let { page < it }) ?: (results.size >= 20)
        return newHomePageResponse(homePageLists, hasNext = hasMore)
    }

    private fun mapMediaItemToSearchResponse(item: HomeMediaItem, secType: String): SearchResponse? {
        if (item.itemType == "content_list") return null
        val id = item.itemId ?: item.id ?: return null
        val isEpisode = secType == "latest_episodes" || item.episodeNumber != null
        val isWrestling = secType.contains("wrestling") || item.itemType == "wrestling"

        return if (isEpisode) {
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
        } else if (isWrestling) {
            val title = item.titleAr ?: item.titleEn ?: "عرض مصارعة"
            val poster = pickPoster(item.poster, item.thumbnail, item.banner)
            val detailUrl = "$mainUrl/api/wrestling/show.php?id=$id"

            newMovieSearchResponse(title, detailUrl, TvType.Movie) {
                this.posterUrl = poster
                this.year = item.releaseYear?.toString()?.toIntOrNull()
                this.score = ratingToScore(item.rating)
            }
        } else {
            val isMovie = secType.contains("movies") || item.itemType == "movie"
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
    }

    // ==================== Search ====================

    override suspend fun search(query: String): List<SearchResponse>? {
        return search(query, 1)?.items
    }

    override suspend fun search(query: String, page: Int): SearchResponseList? {
        val allResults = mutableListOf<SearchResponse>()
        var anyHasMore = false
        val sections = listOf(
            Triple("/api/movies/", TvType.Movie, "movies"),
            Triple("/api/series/", TvType.TvSeries, "series"),
            Triple("/api/anime/", TvType.Anime, "anime"),
            Triple("/api/wrestling/", TvType.Movie, "wrestling")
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
            appGet(path, mapOf("search" to query, "page" to page.toString(), "limit" to "20"))
        } catch (e: Exception) {
            return Pair(emptyList(), false)
        }

        val parsed = try { parseJson<SectionListRoot>(responseString) } catch (e: Exception) { return Pair(emptyList(), false) }
        val data = parsed.data ?: return Pair(emptyList(), false)
        val results = mutableListOf<SearchResponse>()

        for (item in data) {
            val id = item.id ?: continue
            val title = item.titleAr ?: item.titleEn ?: "مجهول"
            val poster = pickPoster(item.poster, item.seriesPoster, item.thumbnail, item.banner)
            val detailUrl = when {
                path.contains("wrestling") -> "$mainUrl/api/wrestling/show.php?id=$id"
                type == TvType.Movie -> "$mainUrl/api/movies/show.php?id=$id"
                type == TvType.Anime -> "$mainUrl/api/anime/show.php?id=$id"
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

    // ==================== Load ====================

    override suspend fun load(url: String): LoadResponse {
        // 1. المصارعة
        if (url.contains("/api/wrestling/show.php")) {
            val resp = appGetUrl(url)
            val parsed = parseJson<WrestlingDetailRoot>(resp)
            val data = parsed.data ?: throw ErrorLoadingException("Invalid Wrestling Data")

            val title = data.titleAr ?: data.titleEn ?: "عرض مصارعة"
            val poster = pickPoster(data.poster, data.banner)
            val desc = data.description
            val ratingScore = ratingToScore(data.rating)

            val tags = mutableListOf<String>()
            data.category?.name?.let { tags.add(it) }
            data.releaseYear?.toString()?.let { tags.add(it) }
            data.contentType?.let { tags.add(it) }

            val superstars: List<ActorData>? = data.superstars?.mapNotNull { s ->
                val name = s.nameAr ?: s.nameEn ?: return@mapNotNull null
                val img = imgUrl(s.photo) ?: "defaultImages/not_available.jpg"
                ActorData(Actor(name = name, image = img), roleString = "مصارع")
            }

            return newMovieLoadResponse(title, url, TvType.Movie, url) {
                this.posterUrl = poster
                this.plot = desc
                this.year = data.releaseYear?.toString()?.toIntOrNull()
                this.tags = tags
                this.score = ratingScore
                this.actors = superstars
            }
        }

        // 2. الحلقات الفردية المفتوحة من الصفحة الرئيسية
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

        // 3. الأفلام والمسلسلات والأنمي
        val responseString = appGetUrl(url)
        val parsed = parseJson<DetailRoot>(responseString)
        val data = parsed.data ?: throw ErrorLoadingException("Invalid Data")

        val title = data.titleAr ?: data.titleEn ?: "مجهول"
        val poster = pickPoster(data.poster, data.banner)
        val description = data.story
        val isAnime = url.contains("anime")
        val isMovie = url.contains("movies")
        val ratingScore = ratingToScore(data.rating)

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

        val actors: List<ActorData>? = data.actors?.mapNotNull { a ->
            val n = a.name?.trim()?.takeIf { it.isNotEmpty() } ?: return@mapNotNull null
            val img = imgUrl(a.photo) ?: "defaultImages/not_available.jpg"
            ActorData(Actor(name = n, image = img), roleString = a.roleName)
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
                val epsResponse = appGet("/api/anime/episodes/", mapOf("season_id" to seasonId.toString(), "per_page" to "1000", "sort" to "desc"))
                val epsParsed = parseJson<EpisodesRoot>(epsResponse)
                val epsList: List<EpisodeItem> = epsParsed.data ?: emptyList()
                val seasonFallbackPoster = imgUrl(season.poster) ?: poster

                for (ep in epsList) {
                    val epId = ep.id ?: continue
                    val epNum = ep.episodeNumber ?: 1
                    val epPoster = imgUrl(ep.thumbnail) ?: imgUrl(ep.seriesPoster) ?: seasonFallbackPoster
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
                val epsResp = appGet("/api/episodes/", mapOf("season_id" to seasonId.toString(), "per_page" to "1000"))
                val epsParsed = parseJson<EpisodesRoot>(epsResp)
                val epsList: List<EpisodeItem> = epsParsed.data ?: emptyList()
                val seasonFallbackPoster = imgUrl(season.poster) ?: poster

                for (ep in epsList) {
                    val epId = ep.id ?: continue
                    val epNum = ep.episodeNumber ?: 1
                    val epPoster = imgUrl(ep.thumbnail) ?: imgUrl(ep.seriesPoster) ?: seasonFallbackPoster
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
                ?.let { try { URLDecoder.decode(it, "UTF-8") } catch (_: Exception) { null } }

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
        @JsonProperty("content_category_filter") val contentCategoryFilter: Int? = null,
        @JsonProperty("content_filters") val contentFilters: Map<String, Any>? = null,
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
        @JsonProperty("rating") val rating: Any?,
        @JsonProperty("episode_number") val episodeNumber: Int? = null
    )

    @JsonIgnoreProperties(ignoreUnknown = true)
    data class WrestlingDetailRoot(
        @JsonProperty("data") val data: WrestlingDetailData? = null
    )

    @JsonIgnoreProperties(ignoreUnknown = true)
    data class WrestlingDetailData(
        @JsonProperty("id") val id: Any? = null,
        @JsonProperty("title_ar") val titleAr: String? = null,
        @JsonProperty("title_en") val titleEn: String? = null,
        @JsonProperty("description") val description: String? = null,
        @JsonProperty("poster") val poster: String? = null,
        @JsonProperty("banner") val banner: String? = null,
        @JsonProperty("rating") val rating: Any? = null,
        @JsonProperty("release_year") val releaseYear: Any? = null,
        @JsonProperty("content_type") val contentType: String? = null,
        @JsonProperty("category") val category: WrestlingCategory? = null,
        @JsonProperty("superstars") val superstars: List<WrestlingSuperstar>? = null,
        @JsonProperty("watch_links") val watchLinks: List<WatchLink>? = null
    )

    @JsonIgnoreProperties(ignoreUnknown = true)
    data class WrestlingCategory(
        @JsonProperty("id") val id: Any? = null,
        @JsonProperty("name") val name: String? = null,
        @JsonProperty("logo") val logo: String? = null
    )

    @JsonIgnoreProperties(ignoreUnknown = true)
    data class WrestlingSuperstar(
        @JsonProperty("id") val id: Any? = null,
        @JsonProperty("name_ar") val nameAr: String? = null,
        @JsonProperty("name_en") val nameEn: String? = null,
        @JsonProperty("photo") val photo: String? = null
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

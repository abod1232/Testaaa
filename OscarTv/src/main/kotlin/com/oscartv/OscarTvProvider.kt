package com.oscartv

import com.lagradost.cloudstream3.*
import com.lagradost.cloudstream3.utils.ExtractorLink
import com.lagradost.cloudstream3.utils.ExtractorLinkType
import com.lagradost.cloudstream3.utils.Qualities
import com.lagradost.cloudstream3.utils.newExtractorLink
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.contentOrNull
import java.security.MessageDigest
import kotlin.random.Random

class OscarTvProvider : MainAPI() {

    override var name = "Oscar TV"
    override var mainUrl = "https://brightpebblenorthfield.shop"
    override var lang = "ar"
    override val hasMainPage = true
    override val hasDownloadSupport = true
    override val supportedTypes = setOf(TvType.Movie, TvType.TvSeries, TvType.Anime, TvType.Live)

    companion object {
        private const val PLAY_UA = "TDMuaHLS99"
        private const val ATTESTATION_HASH = "6e2fcda8631eb49ebcba4ca8ef4c597abe84654c7d3e8096db32bdd21ecf763f"
        private const val PKG = "com.drama.mp4"
        private const val DEVICE_ID = "c2742c00-5463-32cc-b48f-f108c99884dc"
        private val json = Json { ignoreUnknownKeys = true }
    }

    // ==================== خوارزمية التوقيع ====================

    private fun xorBytes(data: ByteArray, key: ByteArray): ByteArray {
        return ByteArray(data.size) { i ->
            (data[i].toInt() xor key[i % key.size].toInt()).toByte()
        }
    }

    private fun sha256(input: ByteArray): ByteArray {
        return MessageDigest.getInstance("SHA-256").digest(input)
    }

    private fun generateSignature(path: String, ts: String, nonce: String): String {
        val part1 = "$ATTESTATION_HASH|$PKG".toByteArray(Charsets.UTF_8)
        val xor1 = xorBytes(part1, "OscarTV".toByteArray(Charsets.UTF_8))
        val rev1 = xor1.reversedArray()
        val xor2 = xorBytes(rev1, "IronGuard".toByteArray(Charsets.UTF_8))

        var h = sha256(xor2)
        h = sha256(h)
        h = sha256(h)

        val payload = "$path|$ts|$nonce".toByteArray(Charsets.UTF_8)

        val ipad = ByteArray(64) { 0x36 }
        val opad = ByteArray(64) { 0x5c }
        for (i in h.indices) {
            ipad[i] = (h[i].toInt() xor 0x36).toByte()
            opad[i] = (h[i].toInt() xor 0x5c).toByte()
        }

        val inner = sha256(ipad + payload)
        val finalHash = sha256(opad + inner)

        return finalHash.joinToString("") { "%02x".format(it) }
    }

    private fun getSecurityHeaders(pathWithSlash: String): Map<String, String> {
        val ts = (System.currentTimeMillis() / 1000).toString()
        val nonce = Random.nextBytes(4).joinToString("") { "%02x".format(it) }
        val sig = generateSignature(pathWithSlash, ts, nonce)

        return mapOf(
            "x-device-id" to DEVICE_ID,
            "x-iron-ts" to ts,
            "x-iron-nonce" to nonce,
            "x-iron-sig" to sig,
            "User-Agent" to "okhttp/4.12.0",
            "Accept-Encoding" to "gzip"
        )
    }

    // ==================== دوال المساعدة ====================

    private suspend fun call(path: String): JsonObject? = try {
        val cleanPath = if (path.startsWith("/")) path else "/$path"
        val url = "$mainUrl$cleanPath"
        val headers = getSecurityHeaders(cleanPath)

        val res = app.get(url, headers = headers).text
        res.jsonObjectSafe()
    } catch (_: Exception) { null }

    private fun JsonObject.str(vararg keys: String): String? {
        for (k in keys) {
            val v = this[k]?.let { try { it.jsonPrim() } catch (_: Exception) { null } }
            if (!v.isNullOrBlank() && v != "null") return v
        }
        return null
    }

    private fun Any?.jsonPrim(): String? = try {
        (this as? kotlinx.serialization.json.JsonPrimitive)?.contentOrNull
    } catch (_: Exception) { null }

    private fun JsonObject.int(key: String): Int? = str(key)?.toDoubleOrNull()?.toInt()

    private fun JsonObject.playCookie(): String? = try {
        str("deep_link")?.substringAfter("cookies=", "")?.takeIf { it.isNotBlank() }
            ?.substringBefore("&")?.let { java.net.URLDecoder.decode(it, "UTF-8") }
    } catch (_: Exception) { null }

    private fun JsonObject.arr(key: String): List<JsonObject> =
        ((this[key] as? JsonArray)?.mapNotNull { it as? JsonObject }) ?: emptyList()

    private fun String.jsonObjectSafe(): JsonObject? = try {
        json.parseToJsonElement(this) as? JsonObject
    } catch (_: Exception) { null }

    private fun JsonObject.data(): JsonObject? = this["data"] as? JsonObject

    // تصحيح قراءة المصفوفات أينما كانت (سواء كانت data مصفوفة مباشرة أو كائن يحتوي على items)
    private fun JsonObject.dataArr(): List<JsonObject> {
        val d = this["data"]
        return when (d) {
            is JsonArray -> d.mapNotNull { it as? JsonObject }
            is JsonObject -> {
                (d["items"] as? JsonArray)?.mapNotNull { it as? JsonObject }
                    ?: (d["movies"] as? JsonArray)?.mapNotNull { it as? JsonObject }
                    ?: (d["series"] as? JsonArray)?.mapNotNull { it as? JsonObject }
                    ?: emptyList()
            }
            else -> emptyList()
        }
    }

    private fun JsonObject.toSearch(tvType: TvType): SearchResponse? {
        val id = int("item_id") ?: int("id") ?: return null
        val title = str("title_ar", "title_en", "name", "title") ?: return null
        val rawPoster = str("poster", "banner", "image", "logo")
        val poster = rawPoster?.let { if (it.startsWith("http")) it else "$mainUrl$it" }

        return if (tvType == TvType.Movie) {
            newMovieSearchResponse(title, "oscar://movie/$id", TvType.Movie) { this.posterUrl = poster }
        } else {
            val kind = if (tvType == TvType.Anime) "anime" else "serie"
            newTvSeriesSearchResponse(title, "oscar://$kind/$id", tvType) { this.posterUrl = poster }
        }
    }

    private suspend fun list(path: String, tvType: TvType): List<SearchResponse> =
        call(path)?.dataArr()?.mapNotNull { it.toSearch(tvType) } ?: emptyList()

    private suspend fun searchOne(pathPrefix: String, query: String, tvType: TvType): List<SearchResponse> =
        call("$pathPrefix/?page=1&limit=20&search=${java.net.URLEncoder.encode(query, "UTF-8")}")
            ?.dataArr()?.mapNotNull { it.toSearch(tvType) } ?: emptyList()

    // ==================== الصفحة الرئيسية والأقسام ====================

    override val mainPage = mainPageOf(
        "banners" to "البانرات المميزة",
        "movies_top" to "رائج اليوم",
        "latest_episodes" to "أحدث الحلقات",
        "armovies" to "أحدث الأفلام العربية",
        "foreign_movies" to "أحدث الأفلام الأجنبية",
        "arseries" to "أحدث الإضافات العربية",
        "foreign_series" to "أحدث الإضافات الأجنبية",
        "oscar://movies/" to "جميع الأفلام",
        "oscar://series/" to "جميع المسلسلات",
        "oscar://anime/" to "قسم الأنمي",
        "oscar://channels/" to "قنوات مباشرة",
    )

    override suspend fun getMainPage(page: Int, request: MainPageRequest): HomePageResponse {
        val data = request.data
        val items: List<SearchResponse> = when {
            data == "banners" -> {
                if (page > 1) emptyList() else {
                    val home = call("api/v2/home.php?app_version=19") ?: return newHomePageResponse(request.name, emptyList())
                    val banners = (home["data"] as? JsonObject)?.arr("banners") ?: emptyList()
                    banners.mapNotNull { o ->
                        val id = o.int("item_id") ?: o.int("id") ?: return@mapNotNull null
                        val title = o.str("title_ar", "title_en") ?: return@mapNotNull null
                        val poster = o.str("poster", "banner")?.let { if (it.startsWith("http")) it else "$mainUrl$it" }
                        val itemType = o.str("item_type") ?: "movie"

                        if (itemType == "movie") {
                            newMovieSearchResponse(title, "oscar://movie/$id", TvType.Movie) { this.posterUrl = poster }
                        } else {
                            newTvSeriesSearchResponse(title, "oscar://serie/$id", TvType.TvSeries) { this.posterUrl = poster }
                        }
                    }
                }
            }
            data in setOf("movies_top", "latest_episodes", "armovies", "foreign_movies", "arseries", "foreign_series") -> {
                if (page > 1) emptyList() else {
                    val home = call("api/v2/home.php?app_version=19") ?: return newHomePageResponse(request.name, emptyList())
                    val sections = (home["data"] as? JsonObject)?.arr("sections") ?: emptyList()

                    val sec = when (data) {
                        "armovies" -> sections.firstOrNull { it.str("title_ar")?.contains("الأفلام العربية") == true }
                        "foreign_movies" -> sections.firstOrNull { it.str("title_ar")?.contains("الأفلام الأجنبيه") == true }
                        "arseries" -> sections.firstOrNull { it.str("title_ar")?.contains("الإضافات العربية") == true }
                        "foreign_series" -> sections.firstOrNull { it.str("title_ar")?.contains("الإضافات الأجنبية") == true }
                        else -> sections.firstOrNull { it.str("section_type") == data }
                    } ?: return newHomePageResponse(request.name, emptyList())

                    sec.arr("items").mapNotNull { o ->
                        if (o.containsKey("home_team")) return@mapNotNull null
                        val id = o.int("item_id") ?: o.int("id") ?: return@mapNotNull null
                        val sTitle = o.str("series_title")
                        if (sTitle != null && o.containsKey("season_id")) {
                            val sn = o.int("season_number") ?: 1
                            val ep = o.int("episode_number") ?: 0
                            val epPoster = o.str("series_poster", "series_banner", "thumbnail")?.let { if (it.startsWith("http")) it else "$mainUrl$it" }
                            return@mapNotNull newMovieSearchResponse(
                                if (sn > 1) "$sTitle — م$sn:ح$ep" else "$sTitle — حلقة $ep",
                                "oscar://ep/$id", TvType.Movie
                            ) { this.posterUrl = epPoster }
                        }
                        val itemType = o.str("item_type") ?: if (o.containsKey("episode_count")) "serie" else "movie"
                        val title = o.str("title_ar", "title_en", "name") ?: return@mapNotNull null
                        val poster = o.str("poster", "banner", "image")?.let { if (it.startsWith("http")) it else "$mainUrl$it" }

                        when (itemType) {
                            "movie" -> newMovieSearchResponse(title, "oscar://movie/$id", TvType.Movie) { this.posterUrl = poster }
                            "anime" -> newTvSeriesSearchResponse(title, "oscar://anime/$id", TvType.Anime) { this.posterUrl = poster }
                            else -> newTvSeriesSearchResponse(title, "oscar://serie/$id", TvType.TvSeries) { this.posterUrl = poster }
                        }
                    }
                }
            }
            data.startsWith("oscar://movies/") -> list("api/movies/?page=$page&limit=20", TvType.Movie)
            data.startsWith("oscar://series/") -> list("api/series/?page=$page&limit=20", TvType.TvSeries)
            data.startsWith("oscar://anime/") -> list("api/anime/?page=$page&limit=20&anime_type=tv,ova,ona,special,movie", TvType.Anime)
            data.startsWith("oscar://channels/") ->
                call("api/channels/?page=$page&limit=20")?.dataArr()?.mapNotNull { o ->
                    val id = o.int("id") ?: return@mapNotNull null
                    val chName = o.str("name") ?: return@mapNotNull null
                    val logo = o.str("logo")?.let { if (it.startsWith("http")) it else "$mainUrl$it" }
                    newTvSeriesSearchResponse(chName, "oscar://channel/$id", TvType.Live) { this.posterUrl = logo }
                } ?: emptyList()
            else -> emptyList()
        }
        return newHomePageResponse(request.name, items)
    }

    override suspend fun search(query: String): List<SearchResponse> {
        val q = java.net.URLEncoder.encode(query.trim(), "UTF-8")
        if (q.isBlank()) return emptyList()
        return coroutineScope {
            listOf(
                async { searchOne("api/movies", query, TvType.Movie) },
                async { searchOne("api/series", query, TvType.TvSeries) },
                async { searchOne("api/anime", query, TvType.Anime) },
            ).awaitAll().flatten()
        }.distinctBy { it.url }
    }

    private fun JsonObject.poster2(): String? = str("poster", "banner")?.let { if (it.startsWith("http")) it else "$mainUrl$it" }

    override suspend fun load(url: String): LoadResponse? {
        if (!url.contains("oscar://")) return null
        val parts = url.substringAfter("oscar://").split("/")
        val kind = parts.firstOrNull() ?: return null
        val id = parts.getOrNull(1) ?: return null

        return when {
            kind == "channel" -> {
                val ch = call("api/channels/show.php?id=$id")?.data() ?: return null
                val name = ch.str("name") ?: "Channel $id"
                val streams = ch.arr("streams")
                if (streams.isEmpty()) return null
                val packed = streams.mapNotNull { st ->
                    val u = st.str("stream_url")?.substringBefore("#") ?: return@mapNotNull null
                    val q = st.str("quality") ?: ""
                    "$u::$q"
                }.joinToString("||")
                newMovieLoadResponse(name, url, TvType.Live, "oscar://ch/$packed") {
                    this.posterUrl = ch.str("logo")?.let { if (it.startsWith("http")) it else "$mainUrl$it" }
                }
            }
            kind == "movie" -> {
                val d = call("api/movies/show.php?id=$id")?.data() ?: return null
                val title = d.str("title_ar", "title_en", "original_title") ?: return null
                val tags = d.arr("genres").mapNotNull { it.str("name") }
                newMovieLoadResponse(title, url, TvType.Movie, "oscar://player/movies/$id") {
                    this.posterUrl = d.poster2()
                    this.plot = d.str("story")
                    this.year = d.int("release_year") ?: d.str("release_date")?.take(4)?.toIntOrNull()
                    this.tags = tags
                }
            }
            kind == "ep" -> {
                var d = call("api/episodes/show.php?id=$id")?.data()
                var anime = false
                if (d == null) {
                    d = call("api/anime/episodes/show.php?id=$id")?.data()
                    anime = true
                }
                if (d == null) return null
                val sTitle = d.str("series_title") ?: d.str("title_ar", "title_en") ?: return null
                val sn = d.int("season_number") ?: 1
                val ep = d.int("episode_number") ?: 0
                newMovieLoadResponse(
                    if (sn > 1) "$sTitle — م$sn حلقة $ep" else "$sTitle — حلقة $ep",
                    url, TvType.Movie, "oscar://ep/$anime/$id"
                ) {
                    this.posterUrl = d.str("series_poster", "series_banner", "thumbnail")?.let { if (it.startsWith("http")) it else "$mainUrl$it" }
                    this.plot = d.str("description")
                }
            }
            kind == "serie" || kind == "anime" || kind == "tv" || kind == "TvSeries" || kind == "Anime" -> {
                val isAnime = kind == "anime" || kind == "Anime"
                val apiBase = if (isAnime) "api/anime" else "api/series"
                var d = call("$apiBase/show.php?id=$id")?.data()
                if (d == null && !isAnime) {
                    val m = call("api/movies/show.php?id=$id")?.data()
                    if (m != null) {
                        return newMovieLoadResponse(
                            m.str("title_ar", "title_en") ?: return null, url, TvType.Movie, "oscar://player/movies/$id"
                        ) {
                            this.posterUrl = m.poster2()
                            this.plot = m.str("story")
                            this.year = m.int("release_year") ?: m.str("release_date")?.take(4)?.toIntOrNull()
                            this.tags = m.arr("genres").mapNotNull { it.str("name") }
                        }
                    }
                }
                if (d == null) return null
                val title = d.str("title_ar", "title_en", "name") ?: return null
                val seasons = d.arr("seasons")
                val episodes = coroutineScope {
                    seasons.chunked(6).flatMap { batch ->
                        batch.map { s ->
                            async {
                                val sid = s.int("season_id") ?: s.int("id") ?: return@async emptyList<Episode>()
                                val sn = s.int("season_number") ?: 1
                                val epPath = if (isAnime) "api/anime/episodes/?season_id=$sid" else "api/episodes/?season_id=$sid"
                                call(epPath)?.dataArr()?.mapIndexedNotNull { i, e ->
                                    val epId = e.int("id") ?: return@mapIndexedNotNull null
                                    val epNum = e.int("episode_number") ?: (i + 1)
                                    newEpisode(
                                        url = "oscar://ep/$isAnime/$epId",
                                        initializer = {
                                            this.name = "الحلقة $epNum"
                                            this.season = sn
                                            this.episode = epNum
                                            this.posterUrl = e.str("thumbnail")?.let { if (it.startsWith("http")) it else "$mainUrl$it" }
                                        },
                                        fix = false,
                                    )
                                } ?: emptyList()
                            }
                        }.awaitAll()
                    }.flatten()
                }
                if (episodes.isEmpty()) return null
                newTvSeriesLoadResponse(title, url, if (isAnime) TvType.Anime else TvType.TvSeries, episodes) {
                    this.posterUrl = d.poster2()
                    this.plot = d.str("story")
                    this.year = d.str("release_year")?.toIntOrNull() ?: d.int("release_year")
                    this.tags = d.arr("genres").mapNotNull { it.str("name") }
                }
            }
            else -> null
        }
    }

    override suspend fun loadLinks(
        data: String,
        isCasting: Boolean,
        subtitleCallback: (SubtitleFile) -> Unit,
        callback: (ExtractorLink) -> Unit,
    ): Boolean {
        var got = false
        val seen = HashSet<String>()

        suspend fun emit(u0: String, label: String, quality: String?, cookie: String? = null) {
            if (!u0.startsWith("http")) return
            var u = u0
            if (u.contains("newcdn.seriesmp4.com")) {
                u = try {
                    val body = app.get(u0, headers = mapOf("User-Agent" to PLAY_UA)).text
                    Regex("src=\"(https://downloader\\.disk\\.yandex\\.ru[^\"]+)\"")
                        .find(body)?.groupValues?.get(1)?.replace("&" + "amp;", "&") ?: return
                } catch (_: Exception) { return }
            }
            if (!seen.add(u)) return
            callback(
                newExtractorLink(
                    name,
                    listOfNotNull(label, quality?.takeIf { it.isNotBlank() && it != "متعدد" }).joinToString(" "),
                    u,
                    if (u.contains(".mp4")) ExtractorLinkType.VIDEO else ExtractorLinkType.M3U8,
                ) {
                    this.headers = if (cookie.isNullOrBlank()) mapOf("User-Agent" to PLAY_UA)
                    else mapOf("User-Agent" to PLAY_UA, "Cookie" to cookie)
                    this.quality = quality?.replace("p", "")?.toIntOrNull()
                        ?.let { q -> Qualities.entries.firstOrNull { it.value == q }?.value } ?: Qualities.Unknown.value
                }
            )
            got = true
        }

        when {
            data.startsWith("oscar://direct/") -> {
                emit(data.substringAfter("oscar://direct/"), "Oscar TV", "")
            }

            data.startsWith("oscar://ch/") -> {
                data.substringAfter("oscar://ch/").split("||").forEach { entry ->
                    val (u, q) = entry.split("::", limit = 2).let { it.getOrNull(0) to it.getOrNull(1) }
                    if (u != null) emit(u, "Oscar TV", q)
                }
            }

            data.startsWith("oscar://player/movies/") -> {
                val id = data.substringAfter("oscar://player/movies/", "")
                val d = call("api/movies/show.php?id=$id")?.data() ?: return false
                d.arr("watch_links").forEach { emit(it.str("url") ?: return@forEach, it.str("server_name") ?: "Oscar", it.str("quality"), it.playCookie()) }
                d.arr("download_links").forEach { emit(it.str("url") ?: return@forEach, "${it.str("server_name") ?: "DL"}", it.str("quality"), it.playCookie()) }
            }

            data.startsWith("oscar://ep/") -> {
                val rest = data.substringAfter("oscar://ep/", "")
                val isAnime = rest.substringBefore("/") == "true"
                val id = rest.substringAfter("/")
                val apiBase = if (isAnime) "api/anime/episodes" else "api/episodes"
                val d = call("$apiBase/show.php?id=$id")?.data() ?: return false
                d.arr("watch_links").forEach { emit(it.str("url") ?: return@forEach, it.str("server_name") ?: "Oscar", it.str("quality"), it.playCookie()) }
                d.arr("download_links").forEach { emit(it.str("url") ?: return@forEach, "${it.str("server_name") ?: "DL"}", it.str("quality"), it.playCookie()) }
            }
        }
        return got
    }
}

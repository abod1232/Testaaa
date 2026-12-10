package com.oscartv

import com.lagradost.cloudstream3.*
import com.lagradost.cloudstream3.utils.ExtractorLink
import com.lagradost.cloudstream3.utils.Qualities
import com.lagradost.cloudstream3.utils.loadExtractor
import okhttp3.MediaType.Companion.toMediaTypeOrNull
import okhttp3.RequestBody.Companion.toRequestBody
import java.security.MessageDigest
import javax.crypto.Mac
import javax.crypto.spec.SecretKeySpec
import java.util.UUID

class OscarTvProvider : MainAPI() {

    override var name = "Oscar TV"
    override var mainUrl = "https://brightpebblenorthfield.shop"
    override var lang = "ar"
    override val hasMainPage = true
    override val hasDownloadSupport = true
    override val supportedTypes = setOf(TvType.Movie, TvType.TvSeries, TvType.Anime, TvType.Live)

    private val attestationHash = "6e2fcda8631eb49ebcba4ca8ef4c597abe84654c7d3e8096db32bdd21ecf763f"
    private val pkgName = "com.drama.mp4"
    private val authToken = "196886a6e022e0c8fa5f592e441f6cb6ecb166ef0ec997c490fc00b6f24f1351"
    private val deviceId = "754c79c3-957a-301a-908d-d856eb7a9578"

    // توليد التوقيع (IronGuard Signature)
    private fun generateSignature(path: String, ts: String, nonce: String): String {
        val part1 = "$attestationHash|$pkgName".toByteArray(Charsets.UTF_8)
        val xor1 = part1.map { (it.toInt() xor "OscarTV"[it % 7].toInt()).toByte() }.toByteArray()
        val rev1 = xor1.reversedArray()
        val xor2 = rev1.map { (it.toInt() xor "IronGuard"[it % 9].toInt()).toByte() }.toByteArray()

        var h = MessageDigest.getInstance("SHA-256").digest(xor2)
        h = MessageDigest.getInstance("SHA-256").digest(h)
        h = MessageDigest.getInstance("SHA-256").digest(h)

        val payload = "$path|$ts|$nonce".toByteArray(Charsets.UTF_8)
        val ipad = ByteArray(64) { 0x36 }.apply { for (i in h.indices) this[i] = (h[i].toInt() xor 0x36).toByte() }
        val opad = ByteArray(64) { 0x5c }.apply { for (i in h.indices) this[i] = (h[i].toInt() xor 0x5c).toByte() }

        val inner = MessageDigest.getInstance("SHA-256").digest(ipad + payload)
        val finalHash = MessageDigest.getInstance("SHA-256").digest(opad + inner)

        return finalHash.joinToString("") { "%02x".format(it) }
    }

    private suspend fun appGet(path: String, queryParams: Map<String, String>? = null): String {
        val ts = (System.currentTimeMillis() / 1000).toString()
        val nonce = UUID.randomUUID().toString().replace("-", "").take(8)
        val sig = generateSignature(path, ts, nonce)

        val headers = mapOf(
            "authorization" to "Bearer $authToken",
            "x-device-id" to deviceId,
            "x-iron-sig" to sig,
            "x-iron-ts" to ts,
            "x-iron-nonce" to nonce,
            "user-agent" to "okhttp/4.12.0"
        )

        val url = if (queryParams.isNullOrEmpty()) {
            "$mainUrl$path"
        } else {
            "$mainUrl$path?" + queryParams.entries.joinToString("&") { "${it.key}=${it.value}" }
        }

        return app.get(url, headers = headers).text
    }

    override suspend fun search(query: String): List<SearchResponse> {
        val responseString = appGet("/api/search/all.php", mapOf("q" to query, "limit" to "10", "app_version" to "19"))
        val json = App.parseJson<JsonObject>(responseString)
        val dataObj = json["data"]?.jsonObject ?: return emptyList()

        val results = mutableListOf<SearchResponse>()

        // معالجة المسلسلات
        val seriesArr = dataObj["series"]?.jsonObject?.get("data"]?.jsonArray
        seriesArr?.forEach { element ->
            val item = element.jsonObject
            val id = item["id"]?.intOrNull ?: return@forEach
            val title = item["title_ar"]?.contentOrNull ?: item["title_en"]?.contentOrNull ?: "مجهول"
            val poster = mainUrl + (item["poster"]?.contentOrNull ?: "")
            results.add(TvSeriesSearchResponse(title, "$mainUrl/api/series/show.php?id=$id", this.name, TvType.TvSeries, poster, null, null))
        }

        // معالجة الأنمي
        val animeArr = dataObj["anime"]?.jsonObject?.get("data"]?.jsonArray
        animeArr?.forEach { element ->
            val item = element.jsonObject
            val id = item["id"]?.intOrNull ?: return@forEach
            val title = item["title_ar"]?.contentOrNull ?: item["title_en"]?.contentOrNull ?: "مجهول"
            val poster = mainUrl + (item["poster"]?.contentOrNull ?: "")
            results.add(AnimeSearchResponse(title, "$mainUrl/api/anime/show.php?id=$id", this.name, TvType.Anime, poster, null, null))
        }

        return results
    }

    override suspend fun load(url: String): LoadResponse {
        val responseString = app.get(url).text
        val json = App.parseJson<JsonObject>(responseString)
        val data = json["data"]?.jsonObject ?: throw ErrorLoadingException("Invalid Data")

        val title = data["title_ar"]?.contentOrNull ?: data["title_en"]?.contentOrNull ?: "مجهول"
        val poster = mainUrl + (data["poster"]?.contentOrNull ?: "")
        val description = data["story"]?.contentOrNull
        val type = if (url.contains("anime")) TvType.Anime else TvType.TvSeries

        val episodes = mutableListOf<Episode>()

        if (type == TvType.Anime) {
            val animeId = data["id"]?.intOrNull ?: 0
            val seasons = data["seasons"]?.jsonArray
            seasons?.forEach { seasonElem ->
                val seasonId = seasonElem.jsonObject["id"]?.intOrNull ?: return@forEach
                val epsResponse = appGet("/api/anime/episodes/", mapOf("season_id" to seasonId.toString()))
                val epsJson = App.parseJson<JsonObject>(epsResponse)
                val epsArr = epsJson["data"]?.jsonArray

                epsArr?.forEach { epElem ->
                    val epObj = epElem.jsonObject
                    val epId = epObj["id"]?.intOrNull ?: return@forEach
                    val epNum = epObj["episode_number"]?.intOrNull ?: 1
                    episodes.add(Episode("$mainUrl/api/anime/episodes/show.php?id=$epId", name = "الحلقة $epNum", episode = epNum))
                }
            }
        } else {
            val seriesId = data["id"]?.intOrNull ?: 0
            val seasonsResp = appGet("/api/seasons/", mapOf("series_id" to seriesId.toString()))
            val seasonsJson = App.parseJson<JsonObject>(seasonsResp)
            val seasonsArr = seasonsJson["data"]?.jsonArray

            seasonsArr?.forEach { sElem ->
                val seasonId = sElem.jsonObject["id"]?.intOrNull ?: return@forEach
                val epsResp = appGet("/api/episodes/", mapOf("season_id" to seasonId.toString()))
                val epsJson = App.parseJson<JsonObject>(epsResp)
                val epsArr = epsJson["data"]?.jsonArray

                epsArr?.forEach { epElem ->
                    val epObj = epElem.jsonObject
                    val epId = epObj["id"]?.intOrNull ?: return@forEach
                    val epNum = epObj["episode_number"]?.intOrNull ?: 1
                    episodes.add(Episode("$mainUrl/api/episodes/show.php?id=$epId", name = "الحلقة $epNum", episode = epNum))
                }
            }
        }

        return cuandoLoadResponse(title, type, episodes, poster, description)
    }

    private fun cuandoLoadResponse(title: String, type: TvType, episodes: List<Episode>, poster: String, description: String?): LoadResponse {
        return if (type == TvType.Anime) {
            AnimeLoadResponse(title, url = "", this.name, type, episodes, poster, description = description)
        } else {
            TvSeriesLoadResponse(title, url = "", this.name, type, episodes, poster, description = description)
        }
    }

    override suspend fun loadLinks(data: String, isCasting: Boolean, subtitleCallback: (SubtitleFile) -> Unit, callback: (ExtractorLink) -> Unit): Boolean {
        val resp = app.get(data).text
        val json = App.parseJson<JsonObject>(resp)
        val watchLinks = json["data"]?.jsonObject?.get("watch_links")?.jsonArray ?: return false

        watchLinks.forEach { linkElem ->
            val linkObj = linkElem.jsonObject
            val name = linkObj["server_name"]?.contentOrNull ?: "Server"
            val url = linkObj["url"]?.contentOrNull ?: return@forEach
            val qualityStr = linkObj["quality"]?.contentOrNull ?: ""

            val quality = when {
                qualityStr.contains("1080") -> Qualities.P1080.value
                qualityStr.contains("720") -> Qualities.P720.value
                qualityStr.contains("480") -> Qualities.P480.value
                else -> Qualities.Unknown.value
            }

            callback(
                ExtractorLink(
                    this.name,
                    name,
                    url,
                    referer = "$mainUrl/",
                    quality = quality,
                    isM3u8 = true,
                    headers = mapOf(
                        "User-Agent" to "TDMuaHLS990",
                        "Cookie" to "ot=itpud5t.OUQB-Kb-taxmpyChVBpTjE94NpU",
                        "Connection" to "Keep-Alive"
                    )
                )
            )
        }
        return true
    }
}

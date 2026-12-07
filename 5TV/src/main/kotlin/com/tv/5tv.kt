package com.tv

import com.lagradost.cloudstream3.*
import com.lagradost.cloudstream3.utils.ExtractorLink
import com.lagradost.cloudstream3.utils.newExtractorLink
import com.lagradost.cloudstream3.utils.loadExtractor
import com.lagradost.cloudstream3.utils.Qualities
import com.lagradost.cloudstream3.AcActivity
import com.lagradost.nicehttp.NiceResponse
import org.json.JSONObject
import org.jsoup.Jsoup
import org.jsoup.nodes.Element
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import java.net.URL

class FiveTVProvider : MainAPI() {
    override var mainUrl = "https://5tv.rest"
    override var name = "5TV"
    override var lang = "ar"
    override val hasMainPage = true
    override val supportedTypes = setOf(
        TvType.Movie,
        TvType.TvSeries,
        TvType.AsianDrama,
        TvType.Anime
    )

    private val userAgentString = "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/122.0.0.0 Safari/537.36"

    private val browserHeaders: Map<String, String>
        get() = mapOf(
            "User-Agent" to userAgentString,
            "Referer" to "$mainUrl/"
        )

    // تخزين الكوكيز النشطة لاستخدامها مع جميع الطلبات
    private val activeCookies = mutableMapOf<String, String>()
    private val solveMutex = Mutex()

    /**
     * دالة فحص ما إذا كانت الصفحة المرجعة هي صفحة فحص المتصفح/الحماية
     */
    private fun isChallengePage(res: NiceResponse): Boolean {
        if (res.code in listOf(403, 503)) return true
        val text = res.text
        return text.contains("wsidchk") ||
               text.contains("لحظة واحدة من فضلك") ||
               text.contains("يُرجى الانتظار بينما يتم التحقُّق") ||
               text.contains("cf_clearance")
    }

    /**
     * تحويل سلسلة نصية للكوكيز من الصيغة "key=val; key2=val2" إلى Map
     */
    private fun parseCookieString(rawCookie: String): Map<String, String> {
        val result = mutableMapOf<String, String>()
        rawCookie.split(";").forEach { pair ->
            val parts = pair.split("=", limit = 2)
            if (parts.size == 2) {
                val key = parts[0].trim()
                val value = parts[1].trim()
                if (key.isNotEmpty() && value.isNotEmpty()) {
                    result[key] = value
                }
            }
        }
        return result
    }

    /**
     * استدعاء WebView Solver عند اكتشاف صفحة الفحص وتحديث الكوكيز
     */
    private suspend fun resolveCookies(url: String): Boolean {
        return solveMutex.withLock {
            try {
                val activity = AcActivity.context
                val res = FiveTVCookieSolver.solve(activity, url, userAgentString)
                val rawCookies = res?.cookies
                if (!rawCookies.isNullOrEmpty()) {
                    val parsed = parseCookieString(rawCookies)
                    activeCookies.putAll(parsed)
                    true
                } else {
                    false
                }
            } catch (_: Exception) {
                false
            }
        }
    }

    /**
     * طلب آمن يفحص النتيجة ويعيد المحاولة مع الـ Solver عند وجود تحدي فحص
     */
    private suspend fun safeGet(url: String, headers: Map<String, String> = browserHeaders): NiceResponse {
        var res = app.get(url, headers = headers, cookies = activeCookies)
        if (isChallengePage(res)) {
            val solved = resolveCookies(url)
            if (solved) {
                res = app.get(url, headers = headers, cookies = activeCookies)
            }
        }
        return res
    }

    override val mainPage = mainPageOf(
        mainUrl to "الرئيسية"
    )

    override suspend fun getMainPage(page: Int, request: MainPageRequest): HomePageResponse {
        val document = safeGet(mainUrl).document
        val homeSections = mutableListOf<HomePageList>()

        document.select("section.ftv-home-section").forEach { section ->
            val sectionTitle = section.selectFirst("h2")?.text()?.trim() ?: return@forEach
            val items = mutableListOf<SearchResponse>()

            section.select("article.ftv-home-poster-card").forEach { card ->
                parseCard(card)?.let { items.add(it) }
            }

            section.select("article.ftv-home-episode-card").forEach { card ->
                parseEpisodeCard(card)?.let { items.add(it) }
            }

            section.select("article.ftv-status-row__card").forEach { card ->
                parseStatusCard(card)?.let { items.add(it) }
            }

            if (items.isNotEmpty()) {
                homeSections.add(HomePageList(sectionTitle, items))
            }
        }

        return newHomePageResponse(homeSections)
    }

    private fun parseCard(element: Element): SearchResponse? {
        val title = element.selectFirst(".ftv-home-poster-card__title")?.text()?.trim() ?: return null
        val url = element.selectFirst(".ftv-home-poster-card__image")?.attr("href") ?: return null
        val poster = element.selectFirst("img")?.let {
            it.attr("src").ifEmpty { it.attr("data-src") }
        }

        val isMovie = element.hasClass("ftv-home-poster-card--movie") || url.contains("/movie/")

        return if (isMovie) {
            newMovieSearchResponse(title, url, TvType.Movie) {
                this.posterUrl = poster
            }
        } else {
            newTvSeriesSearchResponse(title, url, TvType.TvSeries) {
                this.posterUrl = poster
            }
        }
    }

    private fun parseEpisodeCard(element: Element): SearchResponse? {
        val titleEl = element.selectFirst(".ftv-home-episode-card__title") ?: return null
        val title = titleEl.text().trim()
        val url = titleEl.attr("href") ?: return null
        val poster = element.selectFirst("img")?.let {
            it.attr("src").ifEmpty { it.attr("data-src") }
        }
        val meta = element.selectFirst(".ftv-home-episode-card__meta")?.text()?.replace("\n", " ")?.trim()
        val fullTitle = if (!meta.isNullOrEmpty()) "$title ($meta)" else title

        return newTvSeriesSearchResponse(fullTitle, url, TvType.TvSeries) {
            this.posterUrl = poster
        }
    }

    private fun parseStatusCard(element: Element): SearchResponse? {
        val link = element.selectFirst("a.ftv-status-row__link") ?: return null
        val url = link.attr("href") ?: return null
        val title = element.selectFirst("h3")?.text()?.trim() ?: return null
        val poster = element.selectFirst("img")?.attr("src")

        return newTvSeriesSearchResponse(title, url, TvType.TvSeries) {
            this.posterUrl = poster
        }
    }

    override suspend fun search(query: String): List<SearchResponse> {
        val searchUrl = "$mainUrl/search/?q=$query"
        val document = safeGet(searchUrl).document

        return document.select(".ftv-search-grid article").mapNotNull { element ->
            parseCard(element)
        }
    }

    override suspend fun load(url: String): LoadResponse? {
        var finalUrl = url
        if (url.contains("/episode/")) {
            try {
                val epDoc = safeGet(url).document
                val backLink = epDoc.selectFirst("a.ftv-episode-poster-back")?.attr("href")
                if (!backLink.isNullOrEmpty()) {
                    finalUrl = backLink
                }
            } catch (_: Exception) {}
        }

        val document = safeGet(finalUrl).document

        val title = document.selectFirst("h1.ftv-content-hero__title")?.text()?.trim() ?: return null
        val poster = document.selectFirst(".ftv-content-hero__poster img")?.attr("src")
        val description = document.selectFirst(".ftv-content-hero__description p")?.text()?.trim()
        val year = document.selectFirst(".ftv-content-hero__year a")?.text()?.trim()?.toIntOrNull()
        val genres = document.select(".ftv-content-hero__genres a").map { it.text().trim() }

        val isMovie = finalUrl.contains("/movie/")

        return if (isMovie) {
            newMovieLoadResponse(title, finalUrl, TvType.Movie, finalUrl) {
                this.posterUrl = poster
                this.plot = description
                this.year = year
                this.tags = genres
            }
        } else {
            val episodes = mutableListOf<Episode>()
            val episodeElements = document.select(".ftv-series-episodes-grid .ftv-episode-completion-item, .ftv-episodes-grid .ftv-episode-completion-item")

            episodeElements.forEach { el ->
                val epHref = el.selectFirst("a.ftv-series-episode-card, a.ftv-episode-card")?.attr("href") ?: return@forEach
                val epTitle = el.selectFirst(".ftv-series-episode-card__body strong, .ftv-episode-card__text strong")?.text()?.trim() ?: "حلقة"
                val epNum = Regex("""\d+""").find(epTitle)?.value?.toIntOrNull()

                episodes.add(
                    newEpisode(epHref) {
                        this.name = epTitle
                        this.episode = epNum
                        this.posterUrl = poster
                    }
                )
            }
            episodes.sortBy { it.episode }

            newTvSeriesLoadResponse(title, finalUrl, TvType.TvSeries, episodes) {
                this.posterUrl = poster
                this.plot = description
                this.year = year
                this.tags = genres
            }
        }
    }

    private fun unescapeHtml(text: String): String {
        return text
            .replace("&amp;", "&")
            .replace("&quot;", "\"")
            .replace("&#039;", "'")
            .replace("&apos;", "'")
            .replace("&lt;", "<")
            .replace("&gt;", ">")
            .replace("\\\"", "\"")
            .replace("\\'", "'")
    }

    private fun unpackDeanEdwards(scriptText: String): String {
        try {
            var splitIdx = scriptText.lastIndexOf(".split('|')")
            if (splitIdx == -1) {
                splitIdx = scriptText.lastIndexOf(".split(\"|\")")
            }
            if (splitIdx == -1) return ""

            val sub = scriptText.substring(0, splitIdx)
            val paramsRegex = Regex(""",\s*(\d+)\s*,\s*(\d+)\s*,\s*['"]""")
            val matches = paramsRegex.findAll(sub).toList()
            if (matches.isEmpty()) return ""

            val lastMatch = matches.last()
            val a = lastMatch.groupValues[1].toIntOrNull() ?: return ""
            val c = lastMatch.groupValues[2].toIntOrNull() ?: return ""

            val kStr = sub.substring(lastMatch.range.last + 1)
            val k = kStr.split("|")

            val lastBrace = sub.lastIndexOf('}', lastMatch.range.first)
            if (lastBrace == -1) return ""

            var pStart = sub.indexOf('\'', lastBrace)
            if (pStart == -1 || pStart > lastMatch.range.first) {
                pStart = sub.indexOf('"', lastBrace)
            }
            if (pStart == -1) return ""

            val p = sub.substring(pStart + 1, lastMatch.range.first).trimEnd('\'', '"')

            fun getBaseNString(num: Int, base: Int): String {
                val chars = "0123456789abcdefghijklmnopqrstuvwxyzABCDEFGHIJKLMNOPQRSTUVWXYZ"
                if (num == 0) return "0"
                var n = num
                var res = ""
                while (n > 0) {
                    res = chars[n % base] + res
                    n /= base
                }
                return if (res.isEmpty()) "0" else res
            }

            val lookup = mutableMapOf<String, String>()
            for (i in 0 until c) {
                val key = getBaseNString(i, a)
                val value = if (i < k.size && k[i].isNotEmpty()) k[i] else key
                lookup[key] = value
            }

            val wordRegex = Regex("""\b\w+\b""")
            return wordRegex.replace(p) { matchResult ->
                val word = matchResult.value
                lookup[word] ?: word
            }
        } catch (_: Exception) {
            return ""
        }
    }

    private fun cleanUrl(rawUrl: String): String {
        var clean = rawUrl.replace("\\/", "/")
        clean = unescapeHtml(clean)
        clean = clean.split("\"")[0].split("'")[0]
        clean = clean.split("<")[0].split(">")[0]
        clean = clean.split(",")[0].split("\\")[0]
        return clean.trim()
    }

    private suspend fun verifyAndGetHeaders(videoUrl: String, domain: String): Map<String, String>? {
        val headersWithReferer = mapOf(
            "User-Agent" to userAgentString,
            "Referer" to domain,
            "Origin" to domain.removeSuffix("/"),
            "Range" to "bytes=0-1"
        )

        val headersWithoutReferer = mapOf(
            "User-Agent" to userAgentString,
            "Range" to "bytes=0-1"
        )

        try {
            val resNoRef = app.get(videoUrl, headers = headersWithoutReferer, timeout = 6)
            if (resNoRef.code in 200..299) {
                return emptyMap()
            }
        } catch (_: Exception) {}

        try {
            val resWithRef = app.get(videoUrl, headers = headersWithReferer, timeout = 6)
            if (resWithRef.code in 200..299) {
                return mapOf("Referer" to domain, "Origin" to domain.removeSuffix("/"))
            }
        } catch (_: Exception) {}

        if (videoUrl.contains(".m3u8")) {
            try {
                val resM3u8WithRef = app.get(videoUrl, headers = mapOf("Referer" to domain), timeout = 6)
                if (resM3u8WithRef.code in 200..299) return mapOf("Referer" to domain)
            } catch (_: Exception) {}

            try {
                val resM3u8NoRef = app.get(videoUrl, headers = emptyMap(), timeout = 6)
                if (resM3u8NoRef.code in 200..299) return emptyMap()
            } catch (_: Exception) {}
        }

        return null
    }

    data class ServerTarget(
        val name: String,
        val url: String,
        val isDownload: Boolean,
        val serverId: String = ""
    )

    override suspend fun loadLinks(
        data: String,
        isCasting: Boolean,
        subtitleCallback: (SubtitleFile) -> Unit,
        callback: (ExtractorLink) -> Unit
    ): Boolean {
        val pageRes = try {
            safeGet(data)
        } catch (_: Exception) {
            return false
        }

        val document = pageRes.document
        val combinedCookies = activeCookies + pageRes.cookies

        val pageUri = URL(data)
        val baseUrl = "${pageUri.protocol}://${pageUri.host}"

        val mediaSection = document.selectFirst("section.ftv-media-servers")
        val objectId = mediaSection?.attr("data-history-object-id")?.trim().orEmpty()
        val ajaxPath = mediaSection?.attr("data-history-ajax")?.trim().orEmpty()
            .ifEmpty { "/wp-admin/admin-ajax.php" }
        val ajaxUrl = if (ajaxPath.startsWith("http")) {
            ajaxPath
        } else {
            "$baseUrl${if (ajaxPath.startsWith("/")) "" else "/"}$ajaxPath"
        }

        val targets = mutableListOf<ServerTarget>()
        val seenKeys = mutableSetOf<String>()

        val iframeSrc = document.selectFirst(".ftv-player-iframe")?.attr("src")?.trim() ?: ""
        if (iframeSrc.isNotEmpty() && iframeSrc != "about:blank" && seenKeys.add(iframeSrc)) {
            targets.add(ServerTarget("Direct Player", iframeSrc, false))
        }

        document.select(".ftv-watch-tabs button.ftv-watch-tab").forEach { tab ->
            val u = tab.attr("data-server-url").trim()
            val serverId = tab.attr("data-server-id").trim()
            val name = tab.selectFirst("strong")?.text()?.trim() ?: "Stream"
            val key = serverId.ifEmpty { u }
            if ((u.isNotEmpty() || serverId.isNotEmpty()) && seenKeys.add(key)) {
                targets.add(ServerTarget(name, u, false, serverId))
            }
        }

        document.select(".ftv-download-list article.ftv-download-server a").forEach { link ->
            val u = link.attr("href").trim()
            val parentArticle = link.parents().firstOrNull { it.hasClass("ftv-download-server") }
            val name = parentArticle?.selectFirst("strong")?.text()?.trim() ?: "Download"
            if (u.isNotEmpty() && seenKeys.add(u)) {
                targets.add(ServerTarget(name, u, true))
            }
        }

        coroutineScope {
            targets.map { target ->
                async {
                    var serverUrl = target.url

                    if (!target.isDownload && objectId.isNotEmpty() && target.serverId.isNotEmpty()) {
                        try {
                            val ajaxRes = app.post(
                                url = ajaxUrl,
                                headers = mapOf(
                                    "User-Agent" to userAgentString,
                                    "Origin" to baseUrl,
                                    "Referer" to data,
                                    "Accept" to "*/*"
                                ),
                                data = mapOf(
                                    "action" to "ftv_71_access_url",
                                    "object_id" to objectId,
                                    "server_id" to target.serverId,
                                    "server_type" to "watch"
                                ),
                                cookies = combinedCookies,
                                timeout = 10
                            )
                            val json = JSONObject(ajaxRes.text)
                            if (json.optBoolean("success")) {
                                val signedUrl = json.optJSONObject("data")?.optString("url")?.trim().orEmpty()
                                if (signedUrl.isNotEmpty()) {
                                    serverUrl = signedUrl
                                }
                            }
                        } catch (_: Exception) {}
                    }

                    if (serverUrl.isEmpty()) return@async

                    if (serverUrl.contains("dsvplay.com")) {
                        serverUrl = serverUrl.replace("dsvplay.com", "playmogo.com")
                    }

                    try {
                        loadExtractor(serverUrl, data, subtitleCallback, callback)

                        val uri = URL(serverUrl)
                        val domain = "${uri.protocol}://${uri.host}/"

                        val res = app.get(
                            serverUrl,
                            headers = mapOf(
                                "Referer" to data,
                                "User-Agent" to userAgentString
                            ),
                            timeout = 10
                        )

                        if (res.code == 200) {
                            var content = unescapeHtml(res.text)

                            if (content.contains("eval(function(p,a,c,k")) {
                                val unpacked = unpackDeanEdwards(content)
                                if (unpacked.isNotEmpty()) {
                                    content += "\n" + unescapeHtml(unpacked)
                                }
                            }

                            val matchedUrls = mutableSetOf<String>()

                            val m3u8Regex = Regex("""(https?:[\\/]+[^\s"'<>]+\.m3u8[^\s"'<>]*)""", RegexOption.IGNORE_CASE)
                            m3u8Regex.findAll(content).forEach { m ->
                                matchedUrls.add(cleanUrl(m.groupValues[1]))
                            }

                            val r2Regex = Regex("""(https?:[\\/]+[^\s"'<>]+cloudflarestorage[^\s"'<>]*)""", RegexOption.IGNORE_CASE)
                            r2Regex.findAll(content).forEach { m ->
                                matchedUrls.add(cleanUrl(m.groupValues[1]))
                            }

                            val mediaRegex = Regex("""(https?:[\\/]+[^\s"'<>]+\.(?:mp4|mkv)[^\s"'<>]*)""", RegexOption.IGNORE_CASE)
                            mediaRegex.findAll(content).forEach { m ->
                                matchedUrls.add(cleanUrl(m.groupValues[1]))
                            }

                            val fileRegex = Regex("""["']?file["']?\s*:\s*["']([^"']+)["']""", RegexOption.IGNORE_CASE)
                            fileRegex.findAll(content).forEach { m ->
                                val f = m.groupValues[1]
                                if (f.startsWith("http")) {
                                    matchedUrls.add(cleanUrl(f))
                                }
                            }

                            if (target.isDownload) {
                                val doc = Jsoup.parse(res.text)
                                doc.select("a[href]").forEach { a ->
                                    val href = a.attr("href")
                                    if (href.contains(".mp4") || href.contains(".mkv") || href.contains(".m3u8")) {
                                        matchedUrls.add(cleanUrl(href))
                                    }
                                }
                            }

                            matchedUrls.forEach { videoUrl ->
                                if (videoUrl.length > 20 && videoUrl != serverUrl) {
                                    val workingHeaders = verifyAndGetHeaders(videoUrl, domain)

                                    if (workingHeaders != null) {
                                        callback(
                                            newExtractorLink(
                                                source = name,
                                                name = "[5TV] ${target.name}",
                                                url = videoUrl,
                                            ) {
                                                this.referer = workingHeaders["Referer"] ?: ""
                                                this.quality = Qualities.P1080.value
                                                this.headers = workingHeaders
                                            }
                                        )
                                    }
                                }
                            }
                        }
                    } catch (_: Exception) {}
                }
            }.awaitAll()
        }

        return true
    }
}

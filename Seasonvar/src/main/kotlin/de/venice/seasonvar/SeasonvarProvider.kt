package de.venice.seasonvar

import com.lagradost.cloudstream3.*
import com.lagradost.cloudstream3.utils.ExtractorLink
import com.lagradost.cloudstream3.utils.ExtractorLinkType
import com.lagradost.cloudstream3.utils.Qualities
import com.lagradost.cloudstream3.utils.newExtractorLink
import org.json.JSONArray
import org.json.JSONObject
import org.jsoup.nodes.Document
import org.jsoup.nodes.Element
import java.util.Base64

class SeasonvarProvider : MainAPI() {
    override var mainUrl = "https://seasonvar.ru"
    override var name = "Seasonvar"
    override val hasMainPage = true
    override val hasDownloadSupport = false
    override val supportedTypes = setOf(TvType.TvSeries)

    companion object {
        private const val MOBILE_UA =
            "Mozilla/5.0 (Linux; Android 13; Pixel 7) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/120.0.0.0 Mobile Safari/537.36"
        private val headers = mapOf("User-Agent" to MOBILE_UA)

        private val KNOWN_MARKERS = listOf("ololo", "grid")
            .map { "//" + Base64.getEncoder().encodeToString(it.toByteArray()) }
        private val GENERIC_MARKER = Regex("//[A-Za-z0-9+]{2,40}?={1,2}")

        private val SEASON_URL_REGEX = Regex("/serial-[^\"']*?-(\\d+)-+se[az]son\\.html")
    }

    // ── 首页 ────────────────────────────────────────────────
    override suspend fun getMainPage(page: Int, request: MainPageRequest): HomePageResponse? {
        val doc = app.get("$mainUrl/", headers = headers).document
        val items = parseSerialLinks(doc)
        return newHomePageResponse(request.name, items)
    }

    private fun parseSerialLinks(doc: Document): List<SearchResponse> {
        return doc.select("a[href*=/serial-]")
            .mapNotNull { a ->
                val href = a.attr("href").let { if (it.startsWith("//")) "https:$it" else it }
                val match = Regex("/serial-(\\d+)-").find(href) ?: return@mapNotNull null

                val title = a.attr("title").trim().ifBlank {
                    a.selectFirst("img")?.attr("alt")?.trim().orEmpty()
                }.ifBlank {
                    a.text().trim()
                }.ifBlank {
                    a.parent()?.text()?.trim().orEmpty()
                }.ifBlank {
                    "Serie ${match.groupValues[1]}"
                }

                val poster = extractPoster(a)

                newTvSeriesSearchResponse(title, href, TvType.TvSeries) {
                    if (poster != null) this.posterUrl = poster
                }
            }
            .distinctBy { it.url }
    }

    private fun extractPoster(a: Element): String? {
        // 1. 检查 img 的各种属性
        val img = a.selectFirst("img")
        if (img != null) {
            val candidates = listOf(
                img.attr("data-src"),
                img.attr("data-original"),
                img.attr("data-lazy-src"),
                img.attr("src"),
                img.attr("srcset").substringBefore(" ")
            )
            for (c in candidates) {
                if (c.isNotBlank() && !c.startsWith("data:")) {
                    return if (c.startsWith("//")) "https:$c" else c
                }
            }
        }

        // 2. 检查 a 或内部 div 的 background-image 样式
        val styleElements = listOfNotNull(a, a.selectFirst("div"))
        for (el in styleElements) {
            val style = el.attr("style")
            if (style.contains("background-image")) {
                val urlMatch = Regex("url\\(['\"]?(.*?)['\"]?\\)").find(style)
                val url = urlMatch?.groupValues?.getOrNull(1)?.trim()
                if (!url.isNullOrBlank() && !url.startsWith("data:")) {
                    return if (url.startsWith("//")) "https:$url" else url
                }
            }
        }

        return null
    }

    // ── 搜索 ────────────────────────────────────────────────
    override suspend fun search(query: String): List<SearchResponse>? {
        val doc = app.get(
            "$mainUrl/search?q=${java.net.URLEncoder.encode(query, "UTF-8")}",
            headers = headers
        ).document
        return parseSerialLinks(doc).ifEmpty { null }
    }

    // ── 详情页（核心修复）────────────────────────────────────
    override suspend fun load(url: String): LoadResponse? {
        // 1. 从当前 URL 反推出系列主页 URL（去掉 -0008-sezon 这类后缀）
        val seriesBaseUrl = extractSeriesBaseUrl(url)

        // 2. 请求系列主页，获取统一标题、海报、简介以及所有季链接
        val seriesDoc = try {
            app.get(seriesBaseUrl, headers = headers).document
        } catch (e: Exception) {
            return null
        }

        val title = seriesDoc.selectFirst("h1.pgs-sinfo-title")?.text()?.trim()
            ?: seriesDoc.selectFirst("meta[property=og:title]")?.attr("content")?.trim()
            ?: return null

        val poster = seriesDoc.selectFirst("meta[property=og:image]")?.attr("content")
            ?.let { if (it.startsWith("//")) "https:$it" else it }

        val plot = seriesDoc.selectFirst("div.pgs-sinfo-info p")?.text()?.trim()

        val year = seriesDoc.selectFirst("span:contains(Вышел)")?.text()?.trim()
            ?.let { Regex("\\d{4}").find(it)?.value?.toIntOrNull() }

        // 3. 从系列主页提取所有季的链接
        val seasonLinks = extractSeasonLinks(seriesDoc, seriesBaseUrl)

        // 4. 遍历每个季，解析剧集并合并
        val allEpisodes = mutableListOf<Episode>()
        val seasonNames = mutableListOf<SeasonData>()

        for ((seasonNum, seasonUrl) in seasonLinks) {
            seasonNames.add(SeasonData(seasonNum, "Staffel $seasonNum"))
            val seasonEpisodes = parseEpisodesForSeason(seasonUrl, seasonNum)
            allEpisodes.addAll(seasonEpisodes)
        }

        // 如果没能提取到任何季链接（比如只有当前页），至少把当前页的剧集加进去
        if (allEpisodes.isEmpty()) {
            val currentSeason = extractSeasonFromUrl(url)
            val fallbackEpisodes = parseEpisodesForSeason(url, currentSeason)
            allEpisodes.addAll(fallbackEpisodes)
            seasonNames.add(SeasonData(currentSeason, "Staffel $currentSeason"))
        }

        // 按季、集排序
        allEpisodes.sortWith(compareBy({ it.season ?: 0 }, { it.episode ?: 0 }))
        seasonNames.sortBy { it.season }

        return newTvSeriesLoadResponse(title, seriesBaseUrl, TvType.TvSeries, allEpisodes) {
            this.posterUrl = poster
            this.plot = plot
            this.year = year
            this.seasonNames = seasonNames.ifEmpty { null }
        }
    }

    private fun extractSeriesBaseUrl(url: String): String {
        // 把 .../serial-7216-dekster_pslvqje-0008-sezon.html 变成 .../serial-7216-dekster_pslvqje.html
        return url.replace(Regex("-\\d+-+se[az]son\\.html$"), ".html")
    }

    private fun extractSeasonFromUrl(url: String): Int {
        return SEASON_URL_REGEX.find(url)?.groupValues?.get(1)?.toIntOrNull()?.takeIf { it > 0 } ?: 1
    }

    private fun extractSeasonLinks(doc: Document, baseUrl: String): Map<Int, String> {
        val map = linkedMapOf<Int, String>()

        doc.select("a[href*=-season.html], a[href*=-sezon.html]").forEach { a ->
            val href = a.attr("href")
            val match = SEASON_URL_REGEX.find(href) ?: return@forEach
            val num = match.groupValues[1].toIntOrNull() ?: return@forEach
            if (num > 0 && !map.containsKey(num)) {
                val fullUrl = if (href.startsWith("http")) href
                else "$mainUrl${if (href.startsWith("/")) "" else "/"}$href"
                map[num] = fullUrl
            }
        }

        // 如果页面上没有季链接，至少用 baseUrl 作为第 1 季
        if (map.isEmpty()) {
            map[1] = baseUrl
        }

        return map
    }

    // ── 解析单个季的剧集 ──────────────────────────────────
    private suspend fun parseEpisodesForSeason(seasonUrl: String, seasonNum: Int): List<Episode> {
        val doc = try {
            app.get(seasonUrl, headers = headers).document
        } catch (e: Exception) {
            return emptyList()
        }

        val plMap = extractPlMap(doc)
        val transNames = extractTransNames(doc)
        val multipleTrans = plMap.size > 1
        val result = mutableListOf<Episode>()

        for ((transId, plPath) in plMap) {
            val plistUrl = if (plPath.startsWith("http")) plPath
            else "$mainUrl${if (plPath.startsWith("/")) "" else "/"}$plPath"

            val playlistText = try {
                app.get(plistUrl, headers = headers, referer = seasonUrl).text
            } catch (e: Exception) {
                continue
            }

            val arr = try {
                JSONArray(playlistText)
            } catch (e: Exception) {
                continue
            }

            val transName = transNames[transId]
                ?: if (transId == "0") "Стандартный" else "Перевод $transId"

            collectEpisodes(arr, seasonUrl, seasonNum, transName, multipleTrans, result)
        }

        // Fallback: 页面上的 <video> 标签
        if (result.isEmpty()) {
            doc.selectFirst("video source, video[src]")?.attr("src")
                ?.takeIf { it.isNotBlank() }
                ?.let { videoUrl ->
                    val data = JSONObject().apply {
                        put("pageUrl", seasonUrl)
                        put("token", videoUrl)
                    }.toString()
                    result.add(newEpisode(data) {
                        this.name = "Folge 1"
                        this.episode = 1
                        this.season = seasonNum
                    })
                }
        }

        return result
    }

    private fun collectEpisodes(
        arr: JSONArray,
        pageUrl: String,
        season: Int,
        transName: String,
        multipleTrans: Boolean,
        out: MutableList<Episode>
    ) {
        for (i in 0 until arr.length()) {
            val obj = arr.optJSONObject(i) ?: continue

            val folder = obj.optJSONArray("folder")
            if (folder != null) {
                collectEpisodes(folder, pageUrl, season, transName, multipleTrans, out)
                continue
            }

            val token = obj.optString("file")
            if (token.isBlank()) continue

            val rawTitle = obj.optString("title").ifBlank { "Episode ${obj.optString("id")}" }
            val epNum = obj.optString("id").toIntOrNull() ?: (out.size + 1)
            val name = if (multipleTrans && transName.isNotBlank()) "$transName: $rawTitle" else rawTitle

            val data = JSONObject().apply {
                put("pageUrl", pageUrl)
                put("token", token)
            }.toString()

            out.add(newEpisode(data) {
                this.name = name
                this.episode = epNum
                this.season = season
            })
        }
    }

    // ── 流解析 ──────────────────────────────────────────────
    override suspend fun loadLinks(
        data: String,
        isCasting: Boolean,
        subtitleCallback: (SubtitleFile) -> Unit,
        callback: (ExtractorLink) -> Unit
    ): Boolean {
        val obj = try {
            JSONObject(data)
        } catch (e: Exception) {
            return false
        }

        val pageUrl = obj.optString("pageUrl")
        val token = obj.optString("token")
        if (token.isBlank()) return false

        val directUrl = decodeToken(token) ?: return false

        callback(newExtractorLink(name, name, directUrl, ExtractorLinkType.VIDEO) {
            this.referer = pageUrl
            this.quality = Qualities.Unknown.value
            this.headers = mapOf("User-Agent" to MOBILE_UA)
        })
        return true
    }

    private fun decodeToken(token: String): String? {
        if (!token.startsWith("#2")) return token.takeIf { it.startsWith("http") }

        var cleaned = token.substring(2)

        var changed = true
        while (changed) {
            changed = false
            for (marker in KNOWN_MARKERS) {
                if (cleaned.contains(marker)) {
                    cleaned = cleaned.replace(marker, "")
                    changed = true
                }
            }
        }

        var decoded = tryDecodeBase64(cleaned)
        if (decoded == null) {
            val generic = cleaned.replace(GENERIC_MARKER, "")
            decoded = tryDecodeBase64(generic)
        }

        return decoded?.let { if (it.startsWith("//")) "https:$it" else it }
    }

    private fun tryDecodeBase64(value: String): String? {
        val noPad = value.trimEnd('=')
        val padded = noPad + "=".repeat((4 - noPad.length % 4) % 4)
        return try {
            String(Base64.getDecoder().decode(padded))
        } catch (e: Exception) {
            null
        }
    }

    // ── 辅助函数 ────────────────────────────────────────────
    private fun extractPlMap(doc: Document): Map<String, String> {
        val html = doc.html()
        val map = linkedMapOf<String, String>()

        val baseRegex = Regex("var\\s+pl\\s*=\\s*\\{\\s*['\"]?0['\"]?\\s*:\\s*['\"]([^'\"]+)['\"]")
        baseRegex.find(html)?.let {
            map["0"] = it.groupValues[1].replace("&amp;", "&")
        }

        val extraRegex1 = Regex("pl\\[(\\d+)\\]\\s*=\\s*['\"]([^'\"]+)['\"]")
        extraRegex1.findAll(html).forEach {
            map[it.groupValues[1]] = it.groupValues[2].replace("&amp;", "&")
        }

        val extraRegex2 = Regex("pl\\['(\\d+)'\\]\\s*=\\s*['\"]([^'\"]+)['\"]")
        extraRegex2.findAll(html).forEach {
            map[it.groupValues[1]] = it.groupValues[2].replace("&amp;", "&")
        }

        return map
    }

    private fun extractTransNames(doc: Document): Map<String, String> {
        val map = linkedMapOf<String, String>()
        doc.select("ul.pgs-trans li[data-translate]").forEach { li ->
            val id = li.attr("data-translate")
            val name = li.text().trim()
            if (id.isNotBlank() && name.isNotBlank()) map[id] = name
        }
        return map
    }
}

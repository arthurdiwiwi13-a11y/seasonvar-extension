package de.venice.seasonvar

import com.lagradost.cloudstream3.*
import com.lagradost.cloudstream3.utils.ExtractorLink
import com.lagradost.cloudstream3.utils.ExtractorLinkType
import com.lagradost.cloudstream3.utils.newExtractorLink
import com.lagradost.cloudstream3.utils.Qualities
import org.jsoup.nodes.Document
import org.jsoup.nodes.Element
import org.json.JSONArray
import org.json.JSONObject
import java.util.Base64

class SeasonvarProvider : MainAPI() {
    override var mainUrl = "https://seasonvar.ru"
    override var name = "Seasonvar"
    override var lang = "ru"
    override val hasMainPage = true
    override val hasDownloadSupport = false
    override val supportedTypes = setOf(TvType.TvSeries)

    companion object {
        private const val MOBILE_UA =
            "Mozilla/5.0 (Linux; Android 13; Pixel 7) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/120.0.0.0 Mobile Safari/537.36"
        private val headers = mapOf("User-Agent" to MOBILE_UA)
    }

    // ── Startseite ──────────────────────────────────────────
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
                val title = a.text().trim().ifBlank {
                    a.selectFirst("img")?.attr("alt")?.trim().orEmpty()
                }.ifBlank { "Serie ${match.groupValues[1]}" }
                newTvSeriesSearchResponse(title, href)
            }
            .distinctBy { it.url }
    }

    // ── Suche ───────────────────────────────────────────────
    override suspend fun search(query: String): List<SearchResponse>? {
        val doc = app.get(
            "$mainUrl/search?q=${java.net.URLEncoder.encode(query, "UTF-8")}",
            headers = headers
        ).document
        return parseSerialLinks(doc).ifEmpty { null }
    }

    // ── Detailseite ─────────────────────────────────────────
    override suspend fun load(url: String): LoadResponse? {
        val doc = app.get(url, headers = headers).document

        val title = doc.selectFirst("h1.pgs-sinfo-title")?.text()?.trim()
            ?: doc.selectFirst("meta[property=og:title]")?.attr("content")?.trim()
            ?: return null

        val poster = doc.selectFirst("meta[property=og:image]")?.attr("content")
            ?.let { if (it.startsWith("//")) "https:$it" else it }

        val plot = doc.selectFirst("div.pgs-sinfo-info p")?.text()?.trim()

        val year = doc.selectFirst("span:contains(Вышел)")?.text()?.trim()
            ?.replace(Regex("[^0-9]"), "")?.toIntOrNull()

        // Folgen aus arEpisodes auslesen
        val episodes = parseEpisodes(doc, url)

        return newTvSeriesLoadResponse(title, url, TvType.TvSeries, episodes) {
            this.posterUrl = poster
            this.plot = plot
            this.year = year
            this.lang = "ru"
        }
    }

    private fun parseEpisodes(doc: Document, pageUrl: String): List<Episode> {
        val scriptText = doc.select("script").map { it.data() }.firstOrNull {
            it.contains("arEpisodes")
        } ?: return emptyList()

        val arEpisodesJson = extractJsonObject(scriptText, "arEpisodes") ?: return emptyList()
        val plJson = extractPlMap(scriptText)
        val data4play = extractJsonObject(scriptText, "data4play")

        val secureMark = data4play?.optString("secureMark").orEmpty()
        val time = data4play?.optString("time").orEmpty()
        val serialIdMatch = Regex("/serial-(\\d+)-").find(pageUrl)

        val result = mutableListOf<Episode>()

        for (transKey in arEpisodesJson.keys()) {
            val transObj = arEpisodesJson.optJSONObject(transKey) ?: continue
            val transName = transKey
            val plPath = plJson[transKey] ?: plJson["0"]

            val epKeys = transObj.keys()
            while (epKeys.hasNext()) {
                val epKey = epKeys.next()
                val epData = transObj.optJSONObject(epKey) ?: continue
                val epTitle = epData.optString("title").ifBlank { epKey }
                val epNumber = Regex("^(\\d+)").find(epKey)?.groupValues?.get(1)?.toIntOrNull() ?: 0
                val seasonMatch = Regex("(\\d+)-season").find(pageUrl)
                val season = seasonMatch?.groupValues?.get(1)?.toIntOrNull() ?: 1

                val dataString = buildString {
                    append(pageUrl).append("|")
                    append(transKey).append("|")
                    append(epKey).append("|")
                    append(plPath.orEmpty())
                }

                result.add(newEpisode(dataString) {
                    this.name = epTitle
                    this.episode = epNumber
                    this.season = season
                })
            }
        }

        return result.ifEmpty {
            // Fallback: video src auf der Seite
            doc.selectFirst("video source, video[src]")?.attr("src")?.takeIf { it.isNotBlank() }?.let { videoUrl ->
                listOf(newEpisode("$pageUrl|fallback|1|$videoUrl") {
                    this.name = "Folge 1"
                    this.episode = 1
                    this.season = 1
                })
            } ?: emptyList()
        }
    }

    // ── Stream-Auflösung ────────────────────────────────────
    override suspend fun loadLinks(
        data: String,
        isCasting: Boolean,
        subtitleCallback: (SubtitleFile) -> Unit,
        callback: (ExtractorLink) -> Unit
    ): Boolean {
        val parts = data.split("|")
        if (parts.size < 4) return false

        val pageUrl = parts[0]
        val transKey = parts[1]
        val epKey = parts[2]
        val plPathRaw = parts[3]

        val referer = pageUrl

        // Fallback: direkte Video-URL
        if (transKey == "fallback") {
            val videoUrl = plPathRaw.let { if (it.startsWith("//")) "https:$it" else it }
            if (videoUrl.startsWith("http")) {
                callback(newExtractorLink(name, name, videoUrl, ExtractorLinkType.VIDEO) {
                    this.referer = referer
                    this.quality = Qualities.Unknown.value
                })
                return true
            }
            return false
        }

        if (plPathRaw.isBlank()) return false

        val plistUrl = if (plPathRaw.startsWith("http")) plPathRaw
        else "$mainUrl${if (plPathRaw.startsWith("/")) "" else "/"}$plPathRaw"

        val playlistDoc = app.get(plistUrl, headers = headers, referer = referer).text
        val jsonArray = try {
            JSONArray(playlistDoc)
        } catch (e: Exception) {
            return false
        }

        var found = false
        for (i in 0 until jsonArray.length()) {
            val obj = jsonArray.optJSONObject(i) ?: continue
            val id = obj.optString("id")
            val title = obj.optString("title")
            val file = obj.optString("file")

            // Passende Folge über id oder Titel-Index matchen
            if (id == epKey || title.contains(epKey) || epKey.contains(id)) {
                val directUrl = decodeFileUrl(file)
                if (directUrl != null) {
                    callback(newExtractorLink(name, name, directUrl, ExtractorLinkType.VIDEO) {
                        this.referer = referer
                        this.quality = Qualities.Unknown.value
                        this.headers = mapOf("User-Agent" to MOBILE_UA)
                    })
                    found = true
                }
            }
        }

        return found
    }

    private fun decodeFileUrl(file: String): String? {
        if (!file.startsWith("#2")) return file.takeIf { it.startsWith("http") }
        val b64 = file.substring(2).trim()
        return try {
            val decoded = String(Base64.getDecoder().decode(b64))
            if (decoded.startsWith("//")) "https:$decoded" else decoded
        } catch (e: Exception) {
            null
        }
    }

    // ── Hilfsfunktionen ─────────────────────────────────────
    private fun extractJsonObject(script: String, varName: String): JSONObject? {
        val regex = Regex("$varName\\s*=\\s*(\\{.*?\\})\\s*;", RegexOption.DOT_MATCHES_ALL)
        val match = regex.find(script) ?: return null
        return try {
            JSONObject(match.groupValues[1])
        } catch (e: Exception) {
            null
        }
    }

    private fun extractPlMap(script: String): Map<String, String> {
        val map = mutableMapOf<String, String>()
        val baseRegex = Regex("var\\s+pl\\s*=\\s*\\{\\s*['\"]0['\"]\\s*:\\s*['\"]([^'\"]+)['\"]")
        baseRegex.find(script)?.let { map["0"] = it.groupValues[1] }

        val extraRegex = Regex("pl\\[(\\d+)\\]\\s*=\\s*['\"]([^'\"]+)['\"]")
        extraRegex.findAll(script).forEach { map[it.groupValues[1]] = it.groupValues[2] }

        return map
    }
}

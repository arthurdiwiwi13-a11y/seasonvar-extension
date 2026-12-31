package de.venice.seasonvar

import com.lagradost.cloudstream3.*
import com.lagradost.cloudstream3.network.ProxyInterceptor
import com.lagradost.cloudstream3.utils.ExtractorLink
import com.lagradost.cloudstream3.utils.ExtractorLinkType
import com.lagradost.cloudstream3.utils.Qualities
import com.lagradost.cloudstream3.utils.newExtractorLink
import org.json.JSONArray
import org.json.JSONObject
import org.jsoup.nodes.Document
import org.jsoup.nodes.Element
import java.net.URLEncoder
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

        // ── PROXY-KONFIGURATION ─────────────────────────────────
        // Setze USE_PROXY = false, um den Proxy zu deaktivieren.
        private const val USE_PROXY = true

        // Format: "host:port" – hier einen der oben genannten Proxys eintragen.
        private const val PROXY_HOST = "95.66.138.21"
        private const val PROXY_PORT = 8880

        private val proxyInterceptor: ProxyInterceptor? by lazy {
            if (USE_PROXY) ProxyInterceptor(PROXY_HOST, PROXY_PORT) else null
        }
        // ────────────────────────────────────────────────────────

        private val headers = mapOf("User-Agent" to MOBILE_UA)

        private val KNOWN_MARKERS = listOf("ololo", "grid")
            .map { "//" + Base64.getEncoder().encodeToString(it.toByteArray()) }
        private val GENERIC_MARKER = Regex("//[A-Za-z0-9+]{2,40}?={1,2}")

        private val SEASON_URL_REGEX = Regex("/serial-[^\"']*?-(\\d+)-+se[az]son\\.html")
        private val SERIAL_ID_REGEX = Regex("/serial-(\\d+)-")
    }

    // ── Startseite ──────────────────────────────────────────
    override suspend fun getMainPage(page: Int, request: MainPageRequest): HomePageResponse? {
        val doc = app.get("$mainUrl/", headers = headers, interceptor = proxyInterceptor).document
        val items = parseSerialLinks(doc)
        return newHomePageResponse(request.name, items)
    }

    // ── Suche über die JSON-API von Seasonvar ────────────────
    override suspend fun search(query: String): List<SearchResponse>? {
        val encoded = URLEncoder.encode(query, "UTF-8")
        val apiUrl = "$mainUrl/autocomplete.php?query=$encoded"

        val jsonText = try {
            app.get(apiUrl, headers = headers, interceptor = proxyInterceptor).text
        } catch (e: Exception) {
            return null
        }

        val root = try {
            JSONObject(jsonText)
        } catch (e: Exception) {
            return null
        }

        val suggestions = root.optJSONObject("suggestions") ?: return null
        val titles = suggestions.optJSONArray("valu") ?: return null
        val data = root.optJSONArray("data") ?: return null

        val results = mutableListOf<SearchResponse>()
        val count = minOf(titles.length(), data.length())

        for (i in 0 until count) {
            val title = titles.optString(i).trim()
            val urlPath = data.optString(i).trim()
            if (title.isBlank() || urlPath.isBlank()) continue

            val fullUrl = if (urlPath.startsWith("http")) urlPath
            else "$mainUrl/${urlPath.trimStart('/')}"

            val poster = buildPosterFromUrl(fullUrl)

            results.add(
                newTvSeriesSearchResponse(title, fullUrl, TvType.TvSeries) {
                    if (poster != null) this.posterUrl = poster
                }
            )
        }

        return results.distinctBy { it.url }.ifEmpty { null }
    }

    // ── Detailseite: Jede Staffel ist eine eigene Serie ──────
    override suspend fun load(url: String): LoadResponse? {
        val doc = try {
            app.get(url, headers = headers, interceptor = proxyInterceptor).document
        } catch (e: Exception) {
            return null
        }

        val rawTitle = doc.selectFirst("h1.pgs-sinfo-title")?.text()?.trim()
            ?: doc.selectFirst("meta[property=og:title]")?.attr("content")?.trim()
            ?: return null

        val seasonNumber = extractSeasonNumber(url, rawTitle)
        val title = if (seasonNumber > 0) "$rawTitle – Staffel $seasonNumber" else rawTitle

        val poster = doc.selectFirst("meta[property=og:image]")?.attr("content")
            ?.let { if (it.startsWith("//")) "https:$it" else it }
            ?: buildPosterFromUrl(url)

        val plot = doc.selectFirst("div.pgs-sinfo-info p")?.text()?.trim()

        val year = doc.selectFirst("span:contains(Вышел)")?.text()?.trim()
            ?.let { Regex("\\d{4}").find(it)?.value?.toIntOrNull() }

        val episodes = parseEpisodesForSeason(doc, url, if (seasonNumber > 0) seasonNumber else 1)

        return newTvSeriesLoadResponse(title, url, TvType.TvSeries, episodes) {
            this.posterUrl = poster
            this.plot = plot
            this.year = year
        }
    }

    private fun buildPosterFromUrl(url: String): String? {
        val id = SERIAL_ID_REGEX.find(url)?.groupValues?.get(1) ?: return null
        return "https://cdn.svstat.net/oblojka/$id.jpg"
    }

    private fun extractSeasonNumber(url: String, titleText: String): Int {
        SEASON_URL_REGEX.find(url)?.groupValues?.get(1)?.toIntOrNull()?.takeIf { it > 0 }?.let { return it }
        Regex("(\\d+)\\s*сезон").find(titleText)?.groupValues?.get(1)?.toIntOrNull()?.takeIf { it > 0 }?.let { return it }
        return 0
    }

    // ── Episoden einer Staffel parsen ───────────────────────
    private suspend fun parseEpisodesForSeason(doc: Document, pageUrl: String, seasonNum: Int): List<Episode> {
        val plMap = extractPlMap(doc)
        val transNames = extractTransNames(doc)
        val multipleTrans = plMap.size > 1
        val result = mutableListOf<Episode>()

        for ((transId, plPath) in plMap) {
            val plistUrl = if (plPath.startsWith("http")) plPath
            else "$mainUrl${if (plPath.startsWith("/")) "" else "/"}$plPath"

            val playlistText = try {
                app.get(plistUrl, headers = headers, referer = pageUrl, interceptor = proxyInterceptor).text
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

            collectEpisodes(arr, pageUrl, seasonNum, transName, multipleTrans, result)
        }

        if (result.isEmpty()) {
            doc.selectFirst("video source, video[src]")?.attr("src")
                ?.takeIf { it.isNotBlank() }
                ?.let { videoUrl ->
                    val data = JSONObject().apply {
                        put("pageUrl", pageUrl)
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

    // ── Stream-Auflösung ────────────────────────────────────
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

    // ── Hilfsfunktionen ─────────────────────────────────────
    private fun parseSerialLinks(doc: Document): List<SearchResponse> {
        return doc.select("a[href*=/serial-]")
            .mapNotNull { a ->
                val href = a.attr("href").let { if (it.startsWith("//")) "https:$it" else it }
                val match = SERIAL_ID_REGEX.find(href) ?: return@mapNotNull null

                val title = a.attr("title").trim().ifBlank {
                    a.selectFirst("img")?.attr("alt")?.trim().orEmpty()
                }.ifBlank {
                    a.text().trim()
                }.ifBlank {
                    a.parent()?.text()?.trim().orEmpty()
                }.ifBlank {
                    "Serie ${match.groupValues[1]}"
                }

                val poster = buildPosterFromUrl(href)

                newTvSeriesSearchResponse(title, href, TvType.TvSeries) {
                    if (poster != null) this.posterUrl = poster
                }
            }
            .distinctBy { it.url }
    }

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

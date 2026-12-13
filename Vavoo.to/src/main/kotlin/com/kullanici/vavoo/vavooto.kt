package com.kullanici.vavoo

import android.content.Context
import com.fasterxml.jackson.annotation.JsonIgnoreProperties
import com.fasterxml.jackson.annotation.JsonProperty
import com.fasterxml.jackson.databind.DeserializationFeature
import com.fasterxml.jackson.module.kotlin.jacksonObjectMapper
import com.fasterxml.jackson.module.kotlin.readValue
import com.lagradost.cloudstream3.HomePageResponse
import com.lagradost.cloudstream3.LoadResponse
import com.lagradost.cloudstream3.MainAPI
import com.lagradost.cloudstream3.MainPageRequest
import com.lagradost.cloudstream3.SearchResponse
import com.lagradost.cloudstream3.SubtitleFile
import com.lagradost.cloudstream3.TvType
import com.lagradost.cloudstream3.app
import com.lagradost.cloudstream3.fixUrlNull
import com.lagradost.cloudstream3.mainPageOf
import com.lagradost.cloudstream3.mvvm.logError
import com.lagradost.cloudstream3.newHomePageResponse
import com.lagradost.cloudstream3.newLiveSearchResponse
import com.lagradost.cloudstream3.newLiveStreamLoadResponse
import com.lagradost.cloudstream3.plugins.CloudstreamPlugin
import com.lagradost.cloudstream3.plugins.Plugin
import com.lagradost.cloudstream3.utils.ExtractorLink
import com.lagradost.cloudstream3.utils.ExtractorLinkType
import com.lagradost.cloudstream3.utils.Qualities
import com.lagradost.cloudstream3.utils.loadExtractor
import com.lagradost.cloudstream3.utils.newExtractorLink
import java.text.Normalizer
import java.util.Locale
import kotlin.coroutines.cancellation.CancellationException

class VavooTo : MainAPI() {
    override var mainUrl = "https://vavoo.to"
    override var name = "Vavoo.to"
    override var lang = "tr"

    override val hasMainPage = true
    override val hasDownloadSupport = false
    override val supportedTypes = setOf(TvType.Live)

    private val indexUrl = "https://www2.vavoo.to/live2/index?output=json"
    private val pageSize = 80

    private val mapper = jacksonObjectMapper()
        .configure(DeserializationFeature.FAIL_ON_UNKNOWN_PROPERTIES, false)

    @Volatile
    private var channelCache: List<VavooChannel>? = null

    override val mainPage = mainPageOf(
        "ALL" to "Tüm Kanallar",
        "Germany" to "Germany",
        "SPORTS_NAME_FILTER" to "Spor"
    )

    override suspend fun getMainPage(page: Int, request: MainPageRequest): HomePageResponse {
        val channels = getChannels()
            .filterForTab(request.data)
            .sortedWith(compareBy<VavooChannel> { it.group }.thenBy { it.cleanTitle() })

        val safePage = page.coerceAtLeast(1)
        val start = (safePage - 1) * pageSize
        val items = channels
            .drop(start)
            .take(pageSize)
            .mapNotNull { it.toSearchResult() }

        val hasNext = channels.size > start + pageSize

        return newHomePageResponse(
            request.name,
            items,
            hasNext = hasNext
        )
    }

    override suspend fun search(query: String): List<SearchResponse> {
        val foldedQuery = query.foldForSearch()
        if (foldedQuery.isBlank()) return emptyList()

        return getChannels()
            .asSequence()
            .filter { channel ->
                channel.cleanTitle().foldForSearch().contains(foldedQuery) ||
                    channel.group.foldForSearch().contains(foldedQuery) ||
                    channel.tvgId.foldForSearch().contains(foldedQuery)
            }
            .take(120)
            .mapNotNull { it.toSearchResult() }
            .toList()
    }

    override suspend fun load(url: String): LoadResponse? {
        val streamUrl = url.trim().takeIf { it.startsWith("http", ignoreCase = true) } ?: return null
        val channel = getChannels().firstOrNull { it.url == streamUrl }

        val title = channel?.cleanTitle()
            ?: streamUrl.substringAfterLast("/")
                .substringBefore(".m3u8")
                .takeIf { it.isNotBlank() }
            ?: "Vavoo Live"

        val poster = channel?.logoUrl()
        val group = channel?.group?.takeIf { it.isNotBlank() }

        return newLiveStreamLoadResponse(title, streamUrl, streamUrl) {
            this.posterUrl = poster
            this.plot = buildString {
                append("Canlı yayın")
                if (group != null) append(" • ").append(group)
                append("\n\n")
                append("⚠️ DOĞRULANMADI: Bu kaynak vavoo.to JSON listesinden alınan doğrudan M3U8 URL’dir. ")
                append("Oynatma header/token gereksinimi yerelde test edilmelidir.")
            }
        }
    }

    override suspend fun loadLinks(
        data: String,
        isCasting: Boolean,
        subtitleCallback: (SubtitleFile) -> Unit,
        callback: (ExtractorLink) -> Unit
    ): Boolean {
        val target = data.trim().replace("\\/", "/")
        if (target.isBlank()) return false

        var found = false

        try {
            when {
                target.contains(".m3u8", ignoreCase = true) -> {
                    emitDirectStream(
                        url = target,
                        label = "Vavoo M3U8",
                        type = ExtractorLinkType.M3U8,
                        referer = mainUrl,
                        callback = callback
                    )
                    found = true
                }

                target.contains(".mp4", ignoreCase = true) -> {
                    // ⚠️ DOĞRULANMADI: Public vavoo JSON’da MP4 görmedim; bu dal genel fallback içindir.
                    emitDirectStream(
                        url = target,
                        label = "Vavoo MP4",
                        type = ExtractorLinkType.VIDEO,
                        referer = mainUrl,
                        callback = callback
                    )
                    found = true
                }

                else -> {
                    if (loadExtractor(target, mainUrl, subtitleCallback, callback)) {
                        found = true
                    }
                }
            }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            logError(e)
        }

        if (!found && target.startsWith("http", ignoreCase = true)) {
            found = scanPageForStreams(
                pageUrl = target,
                subtitleCallback = subtitleCallback,
                callback = callback
            )
        }

        return found
    }

    private suspend fun getChannels(refresh: Boolean = false): List<VavooChannel> {
        val cached = channelCache
        if (!refresh && cached != null) return cached

        return try {
            val body = app.get(
                indexUrl,
                referer = mainUrl
            ).text

            val parsed = mapper.readValue<List<VavooChannel>>(body)
                .filter { it.name.isNotBlank() && it.url.startsWith("http", ignoreCase = true) }
                .distinctBy { it.url }

            channelCache = parsed
            parsed
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            logError(e)
            channelCache.orEmpty()
        }
    }

    private fun List<VavooChannel>.filterForTab(tab: String): List<VavooChannel> {
        return when (tab) {
            "ALL" -> this

            "Germany" -> filter {
                it.group.equals("Germany", ignoreCase = true)
            }

            "SPORTS_NAME_FILTER" -> filter {
                val title = it.cleanTitle().foldForSearch()
                title.contains("sport") ||
                    title.contains("dazn") ||
                    title.contains("eurosport") ||
                    title.contains("dyn ") ||
                    title.contains("fussball") ||
                    title.contains("magenta")
            }

            else -> filter {
                it.group.equals(tab, ignoreCase = true)
            }
        }
    }

    private fun VavooChannel.toSearchResult(): SearchResponse? {
        val streamUrl = url.takeIf { it.startsWith("http", ignoreCase = true) } ?: return null
        val title = cleanTitle().takeIf { it.isNotBlank() } ?: return null

        return newLiveSearchResponse(title, streamUrl, TvType.Live) {
            this.posterUrl = logoUrl()
        }
    }

    private suspend fun scanPageForStreams(
        pageUrl: String,
        subtitleCallback: (SubtitleFile) -> Unit,
        callback: (ExtractorLink) -> Unit
    ): Boolean {
        return try {
            val doc = app.get(pageUrl, referer = mainUrl).document
            val html = doc.html().replace("\\/", "/")
            var found = false

            val directStreams = Regex(
                """https?://[^\s"'<>\\]+?\.(?:m3u8|mp4)(?:\?[^\s"'<>\\]*)?""",
                RegexOption.IGNORE_CASE
            ).findAll(html)
                .map { it.value }
                .distinct()
                .toList()

            for (stream in directStreams) {
                try {
                    val type = if (stream.contains(".m3u8", ignoreCase = true)) {
                        ExtractorLinkType.M3U8
                    } else {
                        ExtractorLinkType.VIDEO
                    }

                    emitDirectStream(
                        url = stream,
                        label = if (type == ExtractorLinkType.M3U8) "Vavoo M3U8" else "Vavoo MP4",
                        type = type,
                        referer = pageUrl,
                        callback = callback
                    )
                    found = true
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Exception) {
                    logError(e)
                }
            }

            val embeds = doc.select("iframe[src], iframe[data-src], source[src], video[src]")
                .mapNotNull { element ->
                    val raw = element.attr("src").ifBlank { element.attr("data-src") }
                    fixUrlNull(raw)
                }
                .distinct()

            for (embed in embeds) {
                try {
                    if (loadExtractor(embed, pageUrl, subtitleCallback, callback)) {
                        found = true
                    }
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Exception) {
                    logError(e)
                }
            }

            found
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            logError(e)
            false
        }
    }

    private suspend fun emitDirectStream(
        url: String,
        label: String,
        type: ExtractorLinkType,
        referer: String,
        callback: (ExtractorLink) -> Unit
    ) {
        callback(
            newExtractorLink(
                this.name,
                label,
                url,
                type
            ) {
                this.referer = referer
                this.quality = Qualities.Unknown.value
            }
        )
    }

    private fun VavooChannel.cleanTitle(): String {
        return name
            .replace(Regex("""\s*\(\d+\)\s*$"""), "")
            .trim()
    }

    private fun VavooChannel.logoUrl(): String? {
        val raw = logo.trim().takeIf { it.isNotBlank() } ?: return null

        return when {
            raw.startsWith("http://", ignoreCase = true) ||
                raw.startsWith("https://", ignoreCase = true) -> raw

            raw.startsWith("//") -> "https:$raw"

            raw.startsWith("/") -> "$mainUrl$raw"

            else -> null
        }
    }

    private fun String.foldForSearch(): String {
        val withoutTurkishDot = this
            .replace('İ', 'i')
            .replace('I', 'i')
            .replace('ı', 'i')

        return Normalizer.normalize(withoutTurkishDot, Normalizer.Form.NFD)
            .replace(Regex("""\p{Mn}+"""), "")
            .lowercase(Locale.ROOT)
            .trim()
    }

    @JsonIgnoreProperties(ignoreUnknown = true)
    private data class VavooChannel(
        val group: String = "",
        val logo: String = "",
        val name: String = "",
        @JsonProperty("tvg_id")
        val tvgId: String = "",
        val url: String = ""
    )
}

@CloudstreamPlugin
class VavooToPlugin : Plugin() {
    override fun load(context: Context) {
        registerMainAPI(VavooTo())
    }
}

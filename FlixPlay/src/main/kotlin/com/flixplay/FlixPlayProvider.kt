package com.flixplay

import com.lagradost.cloudstream3.HomePageResponse
import com.lagradost.cloudstream3.LoadResponse
import com.lagradost.cloudstream3.MainAPI
import com.lagradost.cloudstream3.MainPageRequest
import com.lagradost.cloudstream3.SearchResponse
import com.lagradost.cloudstream3.Score
import com.lagradost.cloudstream3.ShowStatus
import com.lagradost.cloudstream3.SubtitleFile
import com.lagradost.cloudstream3.TvType
import com.lagradost.cloudstream3.Episode
import com.lagradost.cloudstream3.app
import com.lagradost.cloudstream3.newHomePageResponse
import com.lagradost.cloudstream3.newMovieLoadResponse
import com.lagradost.cloudstream3.newMovieSearchResponse
import com.lagradost.cloudstream3.newTvSeriesLoadResponse
import com.lagradost.cloudstream3.newTvSeriesSearchResponse
import com.lagradost.cloudstream3.mainPageOf
import com.lagradost.cloudstream3.utils.AppUtils.parseJson
import com.lagradost.cloudstream3.utils.AppUtils.toJson
import com.lagradost.cloudstream3.TrailerData
import com.lagradost.cloudstream3.newEpisode
import com.lagradost.cloudstream3.utils.ExtractorLink
import com.lagradost.cloudstream3.utils.Qualities
import com.lagradost.cloudstream3.utils.newExtractorLink
import java.net.URLEncoder
import javax.crypto.Cipher
import javax.crypto.spec.IvParameterSpec
import javax.crypto.spec.SecretKeySpec
import kotlin.math.roundToInt

class FlixPlay : MainAPI() {
    override var mainUrl = "https://flixplay.site.je"
    override var name = "FlixPlay"
    override var lang = "en"
    override val hasMainPage = true
    override val hasQuickSearch = true
    override val supportedTypes = setOf(TvType.Movie, TvType.TvSeries)

    private val imageBase = "https://image.tmdb.org/t/p/w500"
    private val backdropBase = "https://image.tmdb.org/t/p/w1280"

    private var authCookie: String? = null
    private var authCookieAt: Long = 0L

    override val mainPage = mainPageOf(
        "movie" to "Popular Movies",
        "tv" to "Popular Series",
    )

    override suspend fun getMainPage(page: Int, request: MainPageRequest): HomePageResponse {
        val body = api("action=discover&page=$page&type=${request.data}") ?: return newHomePageResponse(request.name, emptyList())
        val data = runCatching { parseJson<DiscoverResponse>(body) }.getOrNull()
        val items = data?.results.orEmpty().mapNotNull { it.toSearchResponse(request.data) }
        return newHomePageResponse(request.name, items)
    }

    override suspend fun quickSearch(query: String): List<SearchResponse>? = search(query)

    override suspend fun search(query: String): List<SearchResponse>? {
        if (query.isBlank()) return emptyList()
        val encoded = URLEncoder.encode(query, "UTF-8")
        val body = api("action=search&page=1&type=movie&query=$encoded") ?: return emptyList()
        val data = runCatching { parseJson<DiscoverResponse>(body) }.getOrNull()
        return data?.results.orEmpty()
            .mapNotNull { it.toSearchResponse() }
            .distinctBy { it.url }
    }

    private fun MediaItem.toSearchResponse(defaultType: String? = null): SearchResponse? {
        val mediaType = media_type ?: defaultType ?: if (title != null) "movie" else "tv"
        val displayName = title ?: name ?: return null
        val mediaId = id ?: return null
        val poster = poster_path?.let { imageBase + it }
        val year = (release_date ?: first_air_date)?.take(4)?.toIntOrNull()

        return if (mediaType == "tv") {
            newTvSeriesSearchResponse(displayName, "$mediaId|tv", TvType.TvSeries, false) {
                this.posterUrl = poster
                this.year = year
            }
        } else {
            newMovieSearchResponse(displayName, "$mediaId|movie", TvType.Movie, false) {
                this.posterUrl = poster
                this.year = year
            }
        }
    }

    override suspend fun load(url: String): LoadResponse {
        val mediaId = url.substringBefore("|")
        val apiType = url.substringAfter("|", "movie")
        val isSeries = apiType == "tv"

        val body = api("action=details&id=$mediaId&type=$apiType") ?: error("Unable to load details")
        val data = parseJson<DetailsResponse>(body)

        val title = data.title ?: data.name ?: "Unknown"
        val year = (data.release_date ?: data.first_air_date)?.take(4)?.toIntOrNull()
        val poster = data.poster_path?.let { imageBase + it }
        val backdrop = data.backdrop_path?.let { backdropBase + it }
        val score = data.vote_average?.let { Score.from(it, 10) }
        val tags = data.genres?.mapNotNull { it.name }?.takeIf { it.isNotEmpty() }
        val recs = data.recommendations?.results.orEmpty()
            .mapNotNull { it.toSearchResponse(if (isSeries) "tv" else "movie") }
        val trailerUrls = data.videos?.results.orEmpty()
            .filter { it.site == "YouTube" && it.key != null }
            .map { "https://www.youtube.com/watch?v=${it.key}" }

        return if (isSeries) {
            val episodes = loadEpisodes(mediaId, data.seasons)
            newTvSeriesLoadResponse(title, url, TvType.TvSeries, episodes) {
                this.posterUrl = poster
                this.backgroundPosterUrl = backdrop
                this.year = year
                this.plot = data.overview
                this.score = score
                this.tags = tags
                this.duration = data.episode_run_time?.firstOrNull()
                this.showStatus = showStatusOf(data.status)
                this.recommendations = recs
                this.trailers = trailerUrls.map { TrailerData(it, null, false) }.toMutableList()
            }
        } else {
            newMovieLoadResponse(
                title,
                url,
                TvType.Movie,
                LoadData(data.id ?: mediaId.toIntOrNull(), null, null, false).toJson()
            ) {
                this.posterUrl = poster
                this.backgroundPosterUrl = backdrop
                this.year = year
                this.plot = data.overview
                this.score = score
                this.tags = tags
                this.duration = data.runtime
                this.recommendations = recs
                this.trailers = trailerUrls.map { TrailerData(it, null, false) }.toMutableList()
            }
        }
    }

    private suspend fun loadEpisodes(mediaId: String, seasons: List<Season>?): List<Episode> {
        val episodes = mutableListOf<Episode>()
        for (season in seasons.orEmpty()) {
            val seasonNumber = season.season_number ?: continue
            if (seasonNumber < 1) continue
            val body = runCatching { api("action=season_details&id=$mediaId&s=$seasonNumber") }.getOrNull() ?: continue
            val data = runCatching { parseJson<SeasonDetailsResponse>(body) }.getOrNull() ?: continue
            for (ep in data.episodes.orEmpty()) {
                val number = ep.episode_number ?: continue
                episodes.add(
                    newEpisode(LoadData(mediaId.toIntOrNull(), seasonNumber, number, true)) {
                        this.name = ep.name ?: "Episode $number"
                        this.season = seasonNumber
                        this.episode = number
                        this.posterUrl = ep.still_path?.let { imageBase + it }
                        this.description = ep.overview
                    }
                )
            }
        }
        return episodes
    }

    override suspend fun loadLinks(
        data: String,
        isCasting: Boolean,
        subtitleCallback: (SubtitleFile) -> Unit,
        callback: (ExtractorLink) -> Unit
    ): Boolean {
        val load = runCatching { parseJson<LoadData>(data) }.getOrNull() ?: return false
        val mediaId = load.id ?: return false
        val isSeries = load.isSeries == true
        val type = if (isSeries) "tv" else "movie"
        val season = load.season ?: 1
        val episode = load.episode ?: 1

        val body = api("action=stream_sources&id=$mediaId&type=$type&s=$season&e=$episode") ?: return false
        val sources = runCatching { parseJson<StreamSourcesResponse>(body) }.getOrNull() ?: return false

        val seen = mutableSetOf<String>()
        for (server in sources.servers.orEmpty()) {
            val embed = decodeServerUrl(server.data) ?: continue
            runCatching {
                when {
                    embed.contains("vidly.pro") || embed.contains("filmu") ->
                        addVidly(embed, seen, callback)

                    embed.contains("vidsrc") || embed.contains("vsembed") ->
                        addVidsrc(embed, seen, callback)

                    else -> addGeneric(embed, server.label ?: "Server", seen, callback)
                }
            }
        }
        return seen.isNotEmpty()
    }

    private suspend fun addVidly(
        embedUrl: String,
        seen: MutableSet<String>,
        callback: (ExtractorLink) -> Unit
    ) {
        val res = app.get(embedUrl, referer = "$mainUrl/")
        val stream = Regex("""https?://[^"'\\\s]+?\.m3u8[^"'\\\s]*""").find(res.text)?.value ?: return
        if (!seen.add(stream)) return
        callback(
            newExtractorLink("FlixPlay", "Vidly", stream) {
                this.referer = "https://vidly.pro/"
                this.quality = Qualities.Unknown.value
            }
        )
    }

    /**
     * Resolver for the vidsrc.sh / vsembed family.
     * Embed page -> vs_src.php gate -> nested player -> stream_urls API.
     */
    private suspend fun addVidsrc(
        embedUrl: String,
        seen: MutableSet<String>,
        callback: (ExtractorLink) -> Unit
    ) {
        val embed = app.get(embedUrl, referer = "$mainUrl/")
        val embedHtml = embed.text

        val dataApi = Regex("""data-api=["']([^"']+)["']""").find(embedHtml)?.groupValues?.get(1) ?: return
        val embedBase = baseOf(embed.url)
        val gateUrl = if (dataApi.startsWith("http")) dataApi else embedBase + dataApi

        val gateHtml = app.get(gateUrl, referer = embed.url).text
        val innerUrl = Regex(""""src"\s*:\s*"([^"]+)"""").find(gateHtml)?.groupValues?.get(1) ?: return
        val inner = app.get(innerUrl, referer = embed.url)
        val innerHtml = inner.text

        val playerPath = Regex(""""playerUrl"\s*:\s*"([^"]+)"""")
            .find(innerHtml)?.groupValues?.get(1)?.replace("\\u0026", "&") ?: return
        val playerUrl = if (playerPath.startsWith("http")) playerPath else baseOf(inner.url) + playerPath

        val playerHtml = app.get(playerUrl, referer = inner.url).text
        val streamApi = Regex(""""api"\s*:\s*"([^"]+)"""")
            .find(playerHtml)?.groupValues?.get(1)?.replace("\\u0026", "&") ?: return
        val token = Regex(""""apiToken"\s*:\s*"([^"]+)"""")
            .find(playerHtml)?.groupValues?.get(1) ?: return

        val apiUrl = streamApi + (if (streamApi.contains("?")) "&" else "?") +
                "api_token=" + URLEncoder.encode(token, "UTF-8")
        val json = app.get(apiUrl, referer = playerUrl).text.replace("\\/", "/")

        Regex("""https?://[^"\s]+?\.m3u8[^"\s]*""")
            .findAll(json)
            .map { it.value }
            .forEach { link -> addLink(link, "Vidsrc", playerUrl, seen, callback) }
    }

    private suspend fun addGeneric(
        embedUrl: String,
        label: String,
        seen: MutableSet<String>,
        callback: (ExtractorLink) -> Unit,
        depth: Int = 0
    ) {
        val res = app.get(embedUrl, referer = "$mainUrl/")
        val html = res.text

        val direct = Regex("""https?://[^"'\\\s]+?\.(?:m3u8|mp4)[^"'\\\s]*""")
            .findAll(html).map { it.value }.toList()
        if (direct.isNotEmpty()) {
            direct.forEach { addLink(it, label, res.url, seen, callback) }
            return
        }

        if (depth >= 1) return
        val frame = Regex("""<iframe[^>]+src=["']([^"']+)["']""").find(html)?.groupValues?.get(1) ?: return
        val frameUrl = if (frame.startsWith("http")) frame else baseOf(res.url) + frame
        addGeneric(frameUrl, label, seen, callback, depth + 1)
    }

    private suspend fun addLink(
        url: String,
        label: String,
        referer: String,
        seen: MutableSet<String>,
        callback: (ExtractorLink) -> Unit
    ) {
        if (!seen.add(url)) return
        callback(
            newExtractorLink(label, label, url) {
                this.referer = referer
                this.quality = Qualities.Unknown.value
            }
        )
    }

    private fun decodeServerUrl(data: String?): String? {
        if (data.isNullOrBlank()) return null
        return runCatching {
            android.util.Base64.decode(data, android.util.Base64.DEFAULT)
                .toString(Charsets.UTF_8)
                .trim()
                .takeIf { it.startsWith("http") }
        }.getOrNull()
    }

    private fun baseOf(url: String): String {
        return runCatching {
            val uri = java.net.URI(url)
            "${uri.scheme}://${uri.host}"
        }.getOrDefault(mainUrl)
    }

    private fun showStatusOf(status: String?): ShowStatus = when (status) {
        "Ended", "Canceled" -> ShowStatus.Completed
        "Returning Series", "In Production", "Planned", "Pilot" -> ShowStatus.Ongoing
        else -> ShowStatus.Completed
    }

    // ---------------------------------------------------------------------
    // API + rotating anti-bot cookie (aes.js __test cookie)
    // ---------------------------------------------------------------------

    private suspend fun api(path: String): String? {
        repeat(2) { attempt ->
            val cookie = cookie(force = attempt > 0) ?: return null
            val res = app.get(
                "$mainUrl/DualEngineAPI.php?$path",
                referer = "$mainUrl/?app=true",
                headers = mapOf(
                    "Cookie" to cookie,
                    "Accept" to "application/json",
                )
            )
            val text = res.text.trim()
            if (text.startsWith("{") || text.startsWith("[")) return text
        }
        return null
    }

    private suspend fun cookie(force: Boolean = false): String? {
        val now = System.currentTimeMillis()
        val cached = authCookie
        if (!force && cached != null && now - authCookieAt < 3 * 60 * 1000L) return cached

        val html = app.get("$mainUrl/?app=true").text
        val match = Regex(
            """a=toNumbers\("([0-9a-fA-F]+)"\),b=toNumbers\("([0-9a-fA-F]+)"\),c=toNumbers\("([0-9a-fA-F]+)"\)"""
        ).find(html) ?: return cached

        return runCatching {
            val key = match.groupValues[1].hexToBytes()
            val iv = match.groupValues[2].hexToBytes()
            val encrypted = match.groupValues[3].hexToBytes()
            val cipher = Cipher.getInstance("AES/CBC/NoPadding")
            cipher.init(Cipher.DECRYPT_MODE, SecretKeySpec(key, "AES"), IvParameterSpec(iv))
            val decrypted = cipher.doFinal(encrypted)
            val value = decrypted.joinToString("") {
                (it.toInt() and 0xFF).toString(16).padStart(2, '0')
            }
            authCookie = "__test=$value"
            authCookieAt = now
            authCookie
        }.getOrNull() ?: cached
    }

    private fun String.hexToBytes(): ByteArray =
        chunked(2).map { it.toInt(16).toByte() }.toByteArray()

    // ---------------------------------------------------------------------
    // API models
    // ---------------------------------------------------------------------

    data class LoadData(
        val id: Int? = null,
        val season: Int? = null,
        val episode: Int? = null,
        val isSeries: Boolean? = null,
    )

    data class DiscoverResponse(
        val page: Int? = null,
        val results: List<MediaItem>? = null,
    )

    data class MediaItem(
        val id: Int? = null,
        val title: String? = null,
        val name: String? = null,
        val media_type: String? = null,
        val poster_path: String? = null,
        val backdrop_path: String? = null,
        val overview: String? = null,
        val release_date: String? = null,
        val first_air_date: String? = null,
        val vote_average: Double? = null,
    )

    data class DetailsResponse(
        val id: Int? = null,
        val title: String? = null,
        val name: String? = null,
        val overview: String? = null,
        val poster_path: String? = null,
        val backdrop_path: String? = null,
        val release_date: String? = null,
        val first_air_date: String? = null,
        val vote_average: Double? = null,
        val runtime: Int? = null,
        val episode_run_time: List<Int>? = null,
        val status: String? = null,
        val seasons: List<Season>? = null,
        val genres: List<Genre>? = null,
        val videos: Videos? = null,
        val recommendations: Recommendations? = null,
    )

    data class Season(
        val season_number: Int? = null,
        val episode_count: Int? = null,
        val name: String? = null,
        val poster_path: String? = null,
    )

    data class Genre(val name: String? = null)

    data class Videos(val results: List<VideoItem>? = null)

    data class VideoItem(
        val key: String? = null,
        val site: String? = null,
        val type: String? = null,
    )

    data class Recommendations(val results: List<MediaItem>? = null)

    data class SeasonDetailsResponse(
        val episodes: List<EpisodeItem>? = null,
    )

    data class EpisodeItem(
        val episode_number: Int? = null,
        val name: String? = null,
        val overview: String? = null,
        val still_path: String? = null,
        val vote_average: Double? = null,
    )

    data class StreamSourcesResponse(
        val servers: List<Server>? = null,
    )

    data class Server(
        val label: String? = null,
        val icon: String? = null,
        val category: String? = null,
        val data: String? = null,
    )
}

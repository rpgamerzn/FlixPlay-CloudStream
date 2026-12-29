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
import com.lagradost.cloudstream3.utils.ExtractorLinkType
import com.lagradost.cloudstream3.utils.Qualities
import com.lagradost.cloudstream3.utils.newExtractorLink
import java.net.URLEncoder
import javax.crypto.Cipher
import javax.crypto.spec.GCMParameterSpec
import javax.crypto.spec.IvParameterSpec
import javax.crypto.spec.SecretKeySpec
import kotlin.math.roundToInt
import okhttp3.Interceptor
import okhttp3.MediaType.Companion.toMediaTypeOrNull
import okhttp3.RequestBody.Companion.toRequestBody
import okhttp3.ResponseBody.Companion.toResponseBody

class FlixPlay : MainAPI() {
    override var mainUrl = "https://flixplay.site.je"
    override var name = "FlixPlay"
    override var lang = "en"
    override val hasMainPage = true
    override val hasQuickSearch = true
    override val supportedTypes = setOf(TvType.Movie, TvType.TvSeries)

    private val imageBase = "https://image.tmdb.org/t/p/w500"
    private val backdropBase = "https://image.tmdb.org/t/p/w1280"
    private val VIDLY_KEY = "vY7#qL2!mZ9@wK4$".toByteArray(Charsets.UTF_8)
    private val VIDLY_HEADERS = mapOf(
        "Referer" to "https://vidly.pro/",
        "Origin" to "https://vidly.pro",
    )
    private val VIDROCK_KEY: ByteArray =
        "7f3e9c2a8b5d1f4e6a9c3b7d2e5f8a1c4b6d9e2f5a8c1b4d7e9f2a5c8b1d4e7f"
            .chunked(2).map { it.toInt(16).toByte() }.toByteArray()

    private val WATCHOUT_RAW = "https://raw.githubusercontent.com/Watchout2025/api/refs/heads/main"
    private val VIDOUT_REFERER = "https://vidout.pages.dev/"
    private val VIDOUT_HEADERS = mapOf(
        "Referer" to VIDOUT_REFERER,
        "Origin" to "https://vidout.pages.dev",
    )
    private val VIDRIFT_REFERER = "https://embed.vidrift.net/"
    private val VIDRIFT_HEADERS = mapOf(
        "Referer" to VIDRIFT_REFERER,
        "Origin" to "https://embed.vidrift.net",
    )
    private val EV_DOMAIN_FALLBACK = "https://2zo6sb3myz7fapc.pixelstreama.biz"
    private val ANDROID_UA = "Mozilla/5.0 (Linux; Android 13; Pixel 7) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/131.0.0.0 Mobile Safari/537.36"
    private val DIRECT_VIDEO_REGEX = Regex(
        """\.(mp4|webm|ogg|ogv|mov|mkv|avi|flv|m4v|ts|mts|m2ts)(\?|$)""",
        RegexOption.IGNORE_CASE
    )

    private var authCookie: String? = null
    private var authCookieAt: Long = 0L
    private var cachedEvDomain: String? = null
    private var cachedEvDomainAt: Long = 0L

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
        // CloudStream may pass us the raw "id|type" key or a fixed-up URL such as
        // "https://flixplay.site.je/12345|movie". Extract the numeric id and type
        // from either form so details never silently fall back to "Unknown".
        val decodedUrl = runCatching { java.net.URLDecoder.decode(url, "UTF-8") }.getOrDefault(url)
        val mediaId = Regex("""\d{1,9}""").find(decodedUrl)?.value
            ?: error("Unable to parse media id from $url")
        val apiType = if (
            decodedUrl.contains("|tv", true) ||
            decodedUrl.contains("/tv/", true) ||
            decodedUrl.contains("/series/", true)
        ) "tv" else "movie"
        val isSeries = apiType == "tv"
        val canonicalUrl = "$mediaId|$apiType"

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
            newTvSeriesLoadResponse(title, canonicalUrl, TvType.TvSeries, episodes) {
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
                canonicalUrl,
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
        var falconTried = false
        for (server in sources.servers.orEmpty()) {
            val embed = decodeServerUrl(server.data) ?: continue
            runCatching {
                when {
                    embed.contains("vidly.pro") || embed.contains("filmu") ->
                        addVidly(
                            embed,
                            mediaId,
                            isSeries,
                            season,
                            episode,
                            seen,
                            subtitleCallback,
                            callback
                        )

                    embed.contains("modiplay.xyz") ->
                        addCineverse(embed, seen, callback)

                    embed.contains("iqsmartgames") || embed.contains("theneozen") ->
                        addGdMirror(
                            embed,
                            isSeries,
                            season,
                            episode,
                            seen,
                            subtitleCallback,
                            callback
                        )

                    embed.contains("vidout.pages.dev") -> if (!falconTried) {
                        falconTried = true
                        addFalcon(mediaId, isSeries, season, episode, seen, callback)
                    }

                    embed.contains("vidrift.net") ->
                        addVidrift(
                            mediaId,
                            isSeries,
                            season,
                            episode,
                            "Vidrift",
                            mutableSetOf(),
                            seen,
                            callback,
                            stopAfterFirst = false
                        )

                    embed.contains("vidbolt") ->
                        addVidbolt(mediaId, isSeries, season, episode, seen, callback)

                    embed.contains("vidrock") ->
                        addVidrock(mediaId, isSeries, season, episode, seen, callback)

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
        mediaId: Int,
        isSeries: Boolean,
        season: Int,
        episode: Int,
        seen: MutableSet<String>,
        subtitleCallback: (SubtitleFile) -> Unit,
        callback: (ExtractorLink) -> Unit
    ) {
        val kind = if (isSeries) "tv" else "movie"
        val pageUrl = if (isSeries) {
            "https://vidly.pro/tv/$mediaId/$season/$episode"
        } else {
            "https://vidly.pro/movie/$mediaId"
        }

        val embedRes = runCatching { app.get(embedUrl, referer = "$mainUrl/") }.getOrNull()
        var html = embedRes?.text.orEmpty()

        // The Filmu embed renders the RSC payload with the short-lived token
        // used by vidly.pro/api/sources. The vidly page itself carries it too.
        var token = extractVidlyToken(html)
        if (token == null) {
            val vidlyHtml = runCatching { app.get(pageUrl, referer = embedUrl).text }.getOrNull()
            if (vidlyHtml != null) {
                token = extractVidlyToken(vidlyHtml)
                html += "\n" + vidlyHtml
            }
        }

        var added = false
        val subSeen = mutableSetOf<String>()

        suspend fun fetchProvider(provider: String): VidlySealed? {
            val activeToken = token
            if (activeToken.isNullOrBlank()) return null
            val query = buildString {
                append("kind=$kind&tmdb=$mediaId")
                if (isSeries) append("&s=$season&e=$episode")
                append("&provider=").append(URLEncoder.encode(provider, "UTF-8"))
                append("&t=").append(URLEncoder.encode(activeToken, "UTF-8"))
            }
            val raw = runCatching {
                app.get(
                    "https://vidly.pro/api/sources?$query",
                    headers = VIDLY_HEADERS,
                    referer = pageUrl,
                    timeout = 20
                ).text.trim()
            }.getOrNull() ?: return null
            return runCatching { decodeVidlySealed(raw) }.getOrNull()
        }

        if (!token.isNullOrBlank()) {
            val first = fetchProvider("")
            val serverNames = mutableMapOf<String, String>()
            first?.provider?.let { p ->
                val pid = p.id.orEmpty()
                if (pid.isNotBlank()) serverNames[pid] = p.label ?: pid
            }
            first?.servers.orEmpty().forEach { srv ->
                val id = srv.id ?: return@forEach
                serverNames[id] = srv.label ?: id
            }

            val entries = mutableListOf<Pair<String, VidlyStream>>()
            val firstProviderId = first?.provider?.id
            first?.streams.orEmpty().forEach { stream ->
                entries.add((firstProviderId?.let { serverNames[it] } ?: "Edge") to stream)
            }
            val providersToQuery = serverNames.keys.filter {
                !(first?.streams.orEmpty().isNotEmpty() && it == firstProviderId)
            }
            for (providerId in providersToQuery) {
                val data = fetchProvider(providerId) ?: continue
                val label = serverNames[providerId] ?: data.provider?.label ?: providerId
                data.streams.orEmpty().forEach { stream -> entries.add(label to stream) }
            }

            for ((providerLabel, stream) in entries) {
                val url = stream.url?.trim()?.takeIf { isPlayableUrl(it) } ?: continue
                val isHls = stream.type?.equals("hls", true) == true ||
                        url.contains(".m3u8", true)
                val qualityTexts = listOfNotNull(stream.quality) + stream.qualities.orEmpty()
                val qualityHint = (qualityTexts.map { qualityHeight(it) } + qualityHeightFromUrl(url))
                    .maxOrNull() ?: 0
                val noRef = stream.noReferrer == true
                val headers: Map<String, String> = if (noRef) emptyMap() else VIDLY_HEADERS
                val ref = if (noRef) "" else "https://vidly.pro/"

                val streamLabel = listOfNotNull(
                    "Filmu",
                    providerLabel,
                    stream.label ?: stream.quality
                ).distinct().joinToString(" · ")

                if (isHls) {
                    val probe = fetchHls(url, headers, ref, 20) ?: continue
                    if (!isHdHls(probe, qualityHint)) continue
                    if (!seen.add(url)) continue
                    val height = if (probe.maxHeight > 0) probe.maxHeight else qualityHint
                    callback(
                        newExtractorLink("FlixPlay", streamLabel, url, ExtractorLinkType.M3U8) {
                            this.referer = ref
                            this.headers = headers
                            this.quality = qualityForHeight(height)
                        }
                    )
                    added = true
                } else {
                    if (qualityHint < 720) continue
                    if (!seen.add(url)) continue
                    callback(
                        newExtractorLink("FlixPlay", streamLabel, url, ExtractorLinkType.VIDEO) {
                            this.referer = ref
                            this.headers = headers
                            this.quality = qualityForHeight(qualityHint)
                        }
                    )
                    added = true
                }

                stream.subtitles.orEmpty().forEach { sub ->
                    val subUrl = sub.url ?: return@forEach
                    if (subSeen.add(subUrl)) {
                        subtitleCallback(SubtitleFile(sub.label ?: sub.lang ?: "English", subUrl))
                    }
                }
            }
        }

        // Fallback for older Vidly pages that embed a sealed payload or raw m3u8.
        if (!added) {
            val sealed = Regex("""v1\.[A-Za-z0-9_=-]+""").find(html)?.value
            val sources = sealed?.let { runCatching { decodeVidlySealed(it) }.getOrNull() }
            for (stream in sources?.streams.orEmpty()) {
                val url = stream.url ?: continue
                val qualityTexts = listOfNotNull(stream.quality) + stream.qualities.orEmpty()
                val height = qualityTexts.maxOfOrNull { qualityHeight(it) } ?: 0
                if (height in 1..719) continue
                if (!seen.add(url)) continue
                val isHls = stream.type?.equals("hls", true) == true ||
                        url.contains(".m3u8", true)
                callback(
                    newExtractorLink(
                        "FlixPlay",
                        stream.label ?: "Vidly",
                        url,
                        if (isHls) ExtractorLinkType.M3U8 else ExtractorLinkType.VIDEO
                    ) {
                        this.referer = "https://vidly.pro/"
                        this.headers = VIDLY_HEADERS
                        this.quality = qualityForHeight(height)
                    }
                )
            }
            if (sources?.streams.isNullOrEmpty()) {
                val direct = Regex("""https?://[^"'\\\s]+?\.m3u8[^"'\\\s]*""").find(html)?.value
                if (direct != null) {
                    val probe = fetchHls(direct, VIDLY_HEADERS, "https://vidly.pro/", 20)
                    if (probe != null && isHdHls(probe, 0) && seen.add(direct)) {
                        callback(
                            newExtractorLink("FlixPlay", "Vidly", direct, ExtractorLinkType.M3U8) {
                                this.referer = "https://vidly.pro/"
                                this.headers = VIDLY_HEADERS
                                this.quality = qualityForHeight(probe.maxHeight)
                            }
                        )
                    }
                }
            }
        }
    }

    private fun extractVidlyToken(html: String): String? =
        Regex("""\\?"token\\?"\s*:\s*\\?"([^"\\]+)""").find(html)?.groupValues?.get(1)

    private fun qualityOf(quality: String?): Int = qualityForHeight(qualityHeight(quality).takeIf { it > 0 } ?: 0)

    private fun qualityHeight(label: String?): Int {
        val text = label?.trim()?.lowercase() ?: return 0
        if (text.contains("4k") || text.contains("2160") || text.contains("uhd")) return 2160
        val height = Regex("""(\d{3,4})""").find(text)
            ?.groupValues?.get(1)?.toIntOrNull() ?: return 0
        return if (height in 144..4320) height else 0
    }

    private fun qualityHeightFromUrl(url: String): Int {
        val height = Regex("""/(\d{3,4})/""").find(url)
            ?.groupValues?.get(1)?.toIntOrNull() ?: return 0
        return if (height in 144..4320) height else 0
    }

    private fun qualityForHeight(height: Int): Int = when {
        height >= 2160 -> Qualities.P2160.value
        height >= 1080 -> Qualities.P1080.value
        height >= 720 -> Qualities.P720.value
        height >= 480 -> Qualities.P480.value
        height >= 360 -> Qualities.P360.value
        else -> Qualities.Unknown.value
    }

    private data class HlsProbe(
        val maxHeight: Int,
        val hasVariants: Boolean,
        val variants: List<Pair<Int, String>> = emptyList()
    )

    private suspend fun fetchHls(
        url: String,
        headers: Map<String, String>,
        referer: String,
        timeout: Long = 15
    ): HlsProbe? {
        val res = runCatching {
            app.get(url, headers = headers, referer = referer, timeout = timeout)
        }.getOrNull() ?: return null
        if (res.okhttpResponse.code >= 400) return null
        val text = runCatching { res.text }.getOrNull() ?: return null
        if (!text.trimStart().startsWith("#EXTM3U")) return null
        val hasVariants = text.contains("#EXT-X-STREAM-INF", true)
        val variants = parseVariants(text, url)
        val heights = variants.map { it.first }.filter { it > 0 }
        return HlsProbe(heights.maxOrNull() ?: 0, hasVariants, variants)
    }

    private fun parseVariants(text: String, baseUrl: String): List<Pair<Int, String>> {
        val variants = mutableListOf<Pair<Int, String>>()
        val lines = text.lines()
        for (i in lines.indices) {
            val line = lines[i]
            if (!line.trimStart().startsWith("#EXT-X-STREAM-INF")) continue
            var height = 0
            val resolution = Regex("""RESOLUTION=(\d+)x(\d+)""").find(line)
            if (resolution != null) {
                height = resolution.groupValues[2].toIntOrNull() ?: 0
            } else {
                val name = Regex("""NAME=\x22([^\x22]+)\x22""").find(line)?.groupValues?.get(1)
                height = qualityHeight(name)
            }
            var j = i + 1
            while (j < lines.size && lines[j].isBlank()) j++
            val variantUrl = lines.getOrNull(j)?.trim()
                ?.takeIf { it.isNotBlank() && !it.startsWith("#") }
                ?: continue
            variants.add(height to resolveUrl(baseUrl, variantUrl))
        }
        return variants
    }

    private fun isHdHls(probe: HlsProbe, qualityHint: Int = 0): Boolean =
        if (probe.hasVariants) probe.maxHeight >= 720 else qualityHint >= 720

    /**
     * Cineverse (rozgarlelo.modiplay.xyz) wraps a vsembed proxy page that
     * exposes the real HLS master in `var src="..."`. The CDN requires the
     * embed origin as Referer for both playlists and segments.
     */
    private suspend fun addCineverse(
        embedUrl: String,
        seen: MutableSet<String>,
        callback: (ExtractorLink) -> Unit
    ) {
        val embed = runCatching { app.get(embedUrl, referer = "$mainUrl/") }.getOrNull() ?: return
        val embedBase = baseOf(embed.url).ifBlank { baseOf(embedUrl) }
        val embedHeaders = mapOf(
            "Referer" to "$embedBase/",
            "Origin" to embedBase,
        )
        val frame = Regex("""<iframe[^>]+src=["']([^"']+)["']""", RegexOption.IGNORE_CASE)
            .findAll(embed.text)
            .map { it.groupValues[1].replace("&amp;", "&") }
            .firstOrNull { it.contains("proxy.php") || it.contains("vsembed") }
            ?: Regex("""<iframe[^>]+src=["']([^"']+)["']""", RegexOption.IGNORE_CASE)
                .find(embed.text)?.groupValues?.get(1)?.replace("&amp;", "&")
            ?: return
        val proxyUrl = resolveUrl(embed.url, frame)
        val proxy = runCatching { app.get(proxyUrl, referer = "$embedBase/") }.getOrNull() ?: return
        val html = proxy.text.replace("\\/", "/")

        val candidates = mutableListOf<String>()
        Regex("""(?:var\s+)?(?:direct)?src\s*=\s*["']([^"']+)["']""")
            .findAll(html)
            .map { it.groupValues[1].replace("\\/", "/").replace("\\u0026", "&") }
            .filter { it.startsWith("http") && (it.contains(".txt") || it.contains(".m3u8")) }
            .forEach { candidates.add(it) }
        Regex("""https?://[^"'\s\\]+?\.(?:txt|m3u8)[^"'\s\\]*""")
            .findAll(html)
            .map { it.value.replace("\\/", "/").replace("\\u0026", "&") }
            .filter { !it.contains("cdnjs") && !it.contains("jsdelivr") }
            .forEach { candidates.add(it) }

        for (candidate in candidates.distinct()) {
            if (!isPlayableUrl(candidate) || seen.contains(candidate)) continue
            val probe = fetchHls(candidate, embedHeaders, "$embedBase/", 20) ?: continue
            if (!isHdHls(probe, 0)) continue
            if (!seen.add(candidate)) continue
            callback(
                newExtractorLink("FlixPlay", "Cineverse", candidate, ExtractorLinkType.M3U8) {
                    this.referer = "$embedBase/"
                    this.headers = embedHeaders
                    this.quality = qualityForHeight(probe.maxHeight)
                }
            )
        }
    }

    /**
     * GD Mirror (streams.iqsmartgames.com) wraps several third-party hosts.
     * Its helper endpoint returns short codes for Vidara (HLS) and StreamHG
     * (packed JW Player config). Both are resolved to real HLS masters here.
     */
    private suspend fun addGdMirror(
        embedUrl: String,
        isSeries: Boolean,
        season: Int,
        episode: Int,
        seen: MutableSet<String>,
        subtitleCallback: (SubtitleFile) -> Unit,
        callback: (ExtractorLink) -> Unit
    ) {
        val page = app.get(embedUrl, referer = "$mainUrl/")
        val html = page.text

        fun config(name: String): String? =
            Regex("""$name\s*=\s*\x22([^\x22]+)\x22""").find(html)?.groupValues?.get(1)

        val id = config("FinalID") ?: return
        val idType = config("idType") ?: "tmdbid"
        val key = config("myKey") ?: return
        val apiBase = config("api_url") ?: "https://streams.theneozen.com"
        val playerBase = config("player_base") ?: "https://pro.theneozen.com"

        val apiUrl = if (isSeries) {
            "$apiBase/myseriesapi?$idType=$id&season=$season&epname=$episode&key=$key"
        } else {
            "$apiBase/mymovieapi?$idType=$id&key=$key"
        }
        val files = runCatching {
            parseJson<GdMirrorApi>(app.get(apiUrl, referer = embedUrl).text)
        }.getOrNull()?.data.orEmpty()

        for (file in files.take(2)) {
            val slug = file.fileslug ?: continue
            val release = releaseTag(file.filename)
            val evid = app.get("$playerBase/evid/$slug", referer = "$playerBase/")
            val sid = Regex("""const sid\s*=\s*\x22([^\x22]+)\x22""")
                .find(evid.text)?.groupValues?.get(1) ?: continue
            val helper = runCatching {
                val form = "sid=" + URLEncoder.encode(sid, "UTF-8") +
                        "&UserFavSite=" +
                        "&currentDomain=" +
                        URLEncoder.encode("[\"pro.theneozen.com\"]", "UTF-8")
                parseJson<GdMirrorHelper>(
                    app.post(
                        "$playerBase/embedhelper2.php",
                        headers = mapOf(
                            "Referer" to evid.url,
                            "Origin" to playerBase,
                        ),
                        referer = evid.url,
                        requestBody = form.toRequestBody(
                            "application/x-www-form-urlencoded".toMediaTypeOrNull()
                        ),
                    ).text
                )
            }.getOrNull() ?: continue
            val codes = runCatching {
                parseJson<Map<String, String>>(
                    String(
                        android.util.Base64.decode(helper.mresult ?: "", android.util.Base64.DEFAULT),
                        Charsets.UTF_8
                    )
                )
            }.getOrNull().orEmpty()

            for ((codeKey, code) in codes) {
                val source = helper.sources?.get(codeKey)
                val friendly = source?.friendlyName ?: codeKey
                when {
                    friendly.contains("vidara", true) || codeKey == "vdr" ->
                        addVidara(code, release, seen, subtitleCallback, callback)

                    friendly.contains("streamhg", true) || codeKey == "smwh" ->
                        addStreamHg(source?.siteUrl, code, release, seen, callback)
                }
            }
        }
    }

    private suspend fun addVidara(
        code: String,
        release: String?,
        seen: MutableSet<String>,
        subtitleCallback: (SubtitleFile) -> Unit,
        callback: (ExtractorLink) -> Unit
    ) {
        val embed = "https://vidara.to/e/$code"
        val headers = mapOf(
            "Referer" to embed,
            "Origin" to "https://vidara.to",
        )
        val payload = "{\"filecode\":\"$code\",\"device\":\"web\",\"codecs\":[\"h265\"]}"
        val data = runCatching {
            parseJson<VidaraStream>(
                app.post(
                    "https://vidara.to/api/stream",
                    headers = headers,
                    referer = embed,
                    requestBody = payload.toRequestBody("application/json".toMediaTypeOrNull()),
                ).text
            )
        }.getOrNull() ?: return
        val url = data.streaming_url ?: return
        if (!isPlayableUrl(url)) return
        data.subtitles.orEmpty().forEach { sub ->
            val subUrl = sub.file_path ?: return@forEach
            subtitleCallback(SubtitleFile(sub.language ?: "English", subUrl))
        }
        if (!seen.add(url)) return
        val label = listOfNotNull("GD Mirror", "vidara", release).joinToString(" · ")
        callback(
            newExtractorLink("FlixPlay", label, url, ExtractorLinkType.M3U8) {
                this.referer = "https://vidara.to/"
                this.headers = mapOf("Referer" to "https://vidara.to/")
                this.quality = qualityOf(release)
            }
        )
    }

    private suspend fun addStreamHg(
        siteUrl: String?,
        code: String,
        release: String?,
        seen: MutableSet<String>,
        callback: (ExtractorLink) -> Unit
    ) {
        val embed = (siteUrl ?: "https://hanerix.com/e/").trimEnd('/') + "/" + code
        val html = app.get(embed, referer = "https://pro.theneozen.com/").text
        val unpacked = runCatching { unpackPacker(html) }.getOrNull() ?: html
        val raw = Regex("""\x22hls\d*\x22\s*:\s*\x22([^\x22]+)\x22""")
            .findAll(unpacked)
            .map { it.groupValues[1].replace("\\/", "/") }
            .firstOrNull { it.isNotBlank() }
            ?: Regex("""https?://[^"'\\\s]+?\.m3u8[^"'\\\s]*""").find(unpacked)?.value
            ?: return
        val url = if (raw.startsWith("http")) raw else baseOf(embed) + raw
        if (!isPlayableUrl(url) || !seen.add(url)) return
        val label = listOfNotNull("GD Mirror", "streamhg", release).joinToString(" · ")
        callback(
            newExtractorLink("FlixPlay", label, url, ExtractorLinkType.M3U8) {
                this.referer = embed
                this.headers = mapOf("Referer" to embed)
                this.quality = qualityOf(release)
            }
        )
    }

    /** Extracts the video title's quality/edition, e.g. "1080p BluRay". */
    private fun releaseTag(filename: String?): String? {
        if (filename.isNullOrBlank()) return null
        val quality = Regex("""\b(2160p|1440p|1080p|720p|480p|360p|4k)\b""", RegexOption.IGNORE_CASE)
            .find(filename)?.value
        val edition = listOf("BluRay", "Bluray", "WEB-DL", "WEBRip", "HDTC", "HDCam", "HEVC")
            .firstOrNull { filename.contains(it, true) }
        return listOfNotNull(quality, edition).joinToString(" ").ifBlank { null }
    }

    /**
     * Undoes the classic P.A.C.K.E.R. eval wrapper used by StreamHG. The
     * decoded script contains the real HLS URLs that never appear in the raw
     * (still packed) page.
     */
    private fun unpackPacker(html: String): String? {
        val match = Regex(
            """eval\(function\(p,a,c,k,e,d\)[\s\S]*?return p\}\('([\s\S]*?)',(\d+),(\d+),'([\s\S]*?)'\.split\('\|'\)\)\)"""
        ).find(html) ?: return null
        var payload = match.groupValues[1]
        val base = match.groupValues[2].toIntOrNull() ?: return null
        var count = match.groupValues[3].toIntOrNull() ?: return null
        val words = match.groupValues[4].split('|')
        while (count-- > 0) {
            val word = words.getOrNull(count)
            if (!word.isNullOrEmpty()) {
                payload = payload.replace(
                    Regex("""\b${count.toString(base)}\b"""),
                    Regex.escapeReplacement(word)
                )
            }
        }
        return payload
    }

    /**
     * Falcon (vidout.pages.dev) publishes its stream links in the public
     * Watchout2025/api GitHub repo. The vidout player does not just play the
     * first link: /hls3/ links have their dead CDN host swapped for the current
     * EVDomain, non-playable placeholders are rejected, and missing/dead
     * sources fall back to Orion, BigBang, KissKH and finally VidRift.
     * Mirrors that chain so Falcon works for movies, series and anime.
     */
    private suspend fun addFalcon(
        mediaId: Int,
        isSeries: Boolean,
        season: Int,
        episode: Int,
        seen: MutableSet<String>,
        callback: (ExtractorLink) -> Unit
    ) {
        val localSeen = mutableSetOf<String>()
        val primaryPath = if (isSeries) {
            "hls/tv/$mediaId/S$season.json"
        } else {
            "hls/movie/$mediaId"
        }
        val primary = fetchWatchoutStream(primaryPath, isSeries, episode)
        if (addFalconStream(primary, "Falcon", localSeen, seen, callback)) return

        val extraSources = listOf(
            "orion" to "Falcon · Orion",
            "bigbang" to "Falcon · BigBang",
            "kisskh" to "Falcon · KissKH",
        )
        for ((key, label) in extraSources) {
            val path = if (isSeries) {
                "$key/tv/$mediaId/S$season.json"
            } else {
                "$key/movie/$mediaId"
            }
            val candidate = fetchWatchoutStream(path, isSeries, episode)
            if (addFalconStream(candidate, label, localSeen, seen, callback)) return
        }

        addVidriftFallback(mediaId, isSeries, season, episode, localSeen, seen, callback)
    }

    private suspend fun fetchWatchoutStream(
        path: String,
        isSeries: Boolean,
        episode: Int
    ): String? {
        val text = runCatching {
            app.get("$WATCHOUT_RAW/$path", referer = VIDOUT_REFERER).text.trim()
        }.getOrNull() ?: return null
        if (text.isBlank()) return null
        if (!isSeries) return text.takeIf { it.startsWith("http") }
        if (!text.startsWith("{")) return null
        return runCatching {
            parseJson<Map<String, String>>(text)[episode.toString()]?.trim()
        }.getOrNull()?.takeIf { it.startsWith("http") }
    }

    private suspend fun addFalconStream(
        rawUrl: String?,
        label: String,
        localSeen: MutableSet<String>,
        seen: MutableSet<String>,
        callback: (ExtractorLink) -> Unit
    ): Boolean {
        if (rawUrl.isNullOrBlank()) return false
        val cleaned = rawUrl.trim()
        if (cleaned.contains("#")) {
            val frame = cleaned.substringBefore("#").trim()
            if (!frame.startsWith("http")) return false
            val before = seen.size
            runCatching { addGeneric(frame, label, seen, callback) }
            return seen.size > before
        }

        val url = applyEvDomain(cleaned)
        // The vidout player treats non-/hls3//play .txt URLs as dead pointers
        // (for example old cf-master.txt hosts) and tries the fallback chain.
        val lower = url.substringBefore('?').lowercase()
        if (lower.endsWith(".txt") &&
            !lower.contains("/hls3/") &&
            !lower.contains("/hls/") &&
            !lower.contains("/play/")
        ) return false
        if (!isPlayableUrl(url) || !localSeen.add(url) || seen.contains(url)) return false

        // gzip.rousav.tech rejects the vidout referer on child playlists and
        // only serves them with the VidRift embed origin.
        val isGzip = runCatching { java.net.URI(url).host }.getOrNull() == "gzip.rousav.tech"
        val linkReferer = if (isGzip) VIDRIFT_REFERER else VIDOUT_REFERER
        val linkHeaders = if (isGzip) VIDRIFT_HEADERS else VIDOUT_HEADERS
        val height = probeFalconStream(url, linkReferer, linkHeaders) ?: return false

        val isDirect = DIRECT_VIDEO_REGEX.containsMatchIn(url)
        val linkType = if (isDirect) ExtractorLinkType.VIDEO else ExtractorLinkType.M3U8
        seen.add(url)
        callback(
            newExtractorLink("FlixPlay", label, url, linkType) {
                this.referer = linkReferer
                this.headers = linkHeaders
                this.quality = if (height > 0) qualityForHeight(height) else Qualities.Unknown.value
            }
        )
        return true
    }

    private suspend fun probeFalconStream(
        url: String,
        referer: String,
        linkHeaders: Map<String, String>
    ): Int? {
        val isDirect = DIRECT_VIDEO_REGEX.containsMatchIn(url)
        if (isDirect) {
            val headers = linkHeaders + mapOf("Range" to "bytes=0-1")
            val res = runCatching {
                app.get(url, headers = headers, referer = referer, timeout = 15)
            }.getOrNull() ?: return null
            val code = res.okhttpResponse.code
            return if (code < 400 || code == 416) 0 else null
        }
        val probe = fetchHls(url, linkHeaders, referer, 15) ?: return null
        if (!isHdHls(probe, qualityHeightFromUrl(url))) return null
        return probe.maxHeight
    }

    private suspend fun applyEvDomain(url: String): String {
        if (!url.contains("/hls3/")) return url
        val domain = getEvDomain() ?: return url
        val origin = Regex("""^https?://[^/]+""").find(url)?.value ?: return url
        return domain.trimEnd('/') + url.removePrefix(origin)
    }

    private suspend fun getEvDomain(): String? {
        val now = System.currentTimeMillis()
        cachedEvDomain?.let { cached ->
            if (now - cachedEvDomainAt < 5 * 60 * 1000L) return cached
        }
        val fresh = runCatching {
            app.get("$WATCHOUT_RAW/evdomain.txt", referer = VIDOUT_REFERER).text.trim()
        }.getOrNull()?.takeIf {
            it.startsWith("https://") && !it.contains(" ") && it.length < 200
        }
        if (fresh != null) {
            cachedEvDomain = fresh
            cachedEvDomainAt = now
            return fresh
        }
        return cachedEvDomain ?: EV_DOMAIN_FALLBACK
    }

    private suspend fun addVidriftFallback(
        mediaId: Int,
        isSeries: Boolean,
        season: Int,
        episode: Int,
        localSeen: MutableSet<String>,
        seen: MutableSet<String>,
        callback: (ExtractorLink) -> Unit
    ): Boolean = addVidrift(
        mediaId,
        isSeries,
        season,
        episode,
        "Falcon · VidRift",
        localSeen,
        seen,
        callback,
        stopAfterFirst = true
    )

    private suspend fun addVidrift(
        mediaId: Int,
        isSeries: Boolean,
        season: Int,
        episode: Int,
        label: String,
        localSeen: MutableSet<String>,
        seen: MutableSet<String>,
        callback: (ExtractorLink) -> Unit,
        stopAfterFirst: Boolean
    ): Boolean {
        val embedUrl = if (isSeries) {
            "https://embed.vidrift.net/embed/tv/$mediaId/$season/$episode?autoplay=true&exit=1"
        } else {
            "https://embed.vidrift.net/embed/movie/$mediaId?autoplay=true&exit=1"
        }
        val html = runCatching {
            app.get(
                embedUrl,
                headers = VIDOUT_HEADERS + mapOf("User-Agent" to ANDROID_UA),
                referer = VIDOUT_REFERER
            ).text
        }.getOrNull() ?: return false

        val meta = Regex("""var\s+embedMeta\s*=\s*(\{.*?\});""", RegexOption.DOT_MATCHES_ALL)
            .find(html)?.groupValues?.get(1) ?: html
        val candidates = mutableListOf<String>()
        Regex("""\x22(?:bigbangUrl|bigbangFallback|bigbangLast)\x22\s*:\s*\x22([^\x22]+)\x22""")
            .findAll(meta)
            .forEach { match -> candidates.add(unescapeJsonUrl(match.groupValues[1])) }
        Regex("""\x22(?:url|proxyUrl)\x22\s*:\s*\x22(/api/[^\x22]+\.m3u8[^\x22]*)\x22""")
            .findAll(meta)
            .forEach { match ->
                candidates.add("https://embed.vidrift.net" + unescapeJsonUrl(match.groupValues[1]))
            }
        Regex("""https?://[^"\\\s]+?\.m3u8[^"\\\s]*""")
            .findAll(meta)
            .forEach { match -> candidates.add(match.value) }

        var addedAny = false
        val addedBases = mutableSetOf<String>()
        for (candidate in candidates.distinct()) {
            val url = unescapeJsonUrl(candidate.trim())
            if (!isPlayableUrl(url) || !localSeen.add(url)) continue
            val base = url.substringBefore('?')
            if (addedBases.contains(base)) continue
            val probe = fetchHls(url, VIDRIFT_HEADERS, VIDRIFT_REFERER, 15) ?: continue
            if (!isHdHls(probe, qualityHeightFromUrl(url))) continue
            if (seen.contains(url)) {
                addedBases.add(base)
                if (stopAfterFirst) return true
                continue
            }
            seen.add(url)
            addedBases.add(base)
            callback(
                newExtractorLink("FlixPlay", label, url, ExtractorLinkType.M3U8) {
                    this.referer = VIDRIFT_REFERER
                    this.headers = VIDRIFT_HEADERS
                    this.quality = qualityForHeight(probe.maxHeight)
                }
            )
            addedAny = true
            if (stopAfterFirst) return true
        }
        return addedAny
    }

    private fun unescapeJsonUrl(value: String): String =
        value.replace("\\/", "/")
            .replace("\\u0026", "&")
            .replace("\\u003d", "=")

    /**
     * Vidbolt exposes its stream list via /api/resolve, guarded by a per-page
     * token and by generic fetch-metadata headers that Cloudflare checks.
     */
    private suspend fun addVidbolt(
        mediaId: Int,
        isSeries: Boolean,
        season: Int,
        episode: Int,
        seen: MutableSet<String>,
        callback: (ExtractorLink) -> Unit
    ) {
        val embedUrl = if (isSeries) {
            "https://vidbolt.xyz/embed/tv/$mediaId/$season/$episode"
        } else {
            "https://vidbolt.xyz/embed/movie/$mediaId"
        }
        val page = app.get(embedUrl, referer = "$mainUrl/")
        val token = Regex("""window\.__vbTok=\x22([^\x22]+)\x22""")
            .find(page.text)?.groupValues?.get(1) ?: return
        val query = if (isSeries) {
            "type=tv&id=$mediaId&season=$season&episode=$episode&hevc=0"
        } else {
            "type=movie&id=$mediaId&hevc=0"
        }
        val headers = mapOf(
            "x-vb-token" to token,
            "sec-fetch-site" to "same-origin",
            "sec-fetch-mode" to "cors",
            "sec-fetch-dest" to "empty",
            "accept" to "*/*",
            "Referer" to embedUrl,
        )
        val text = app.get(
            "https://vidbolt.xyz/api/resolve?$query",
            headers = headers,
            referer = embedUrl
        ).text
        val data = runCatching { parseJson<VidboltResponse>(text) }.getOrNull() ?: return
        for (source in data.stream?.sources.orEmpty()) {
            val url = source.url ?: continue
            if (!isPlayableUrl(url)) continue
            val language = source.language?.takeIf { it.isNotBlank() }
            val quality = source.quality?.takeIf { it.isNotBlank() }
            val label = listOfNotNull("Vidbolt", language, quality).joinToString(" · ")
            val isHls = source.kind.equals("hls", true) || url.contains(".m3u8", true)
            val hint = qualityHeight(quality)
            val height = if (isHls) {
                val probe = fetchHls(url, mapOf("Referer" to "https://vidbolt.xyz/"), "https://vidbolt.xyz/", 15)
                    ?: continue
                if (!isHdHls(probe, hint)) continue
                if (probe.maxHeight > 0) probe.maxHeight else hint
            } else {
                if (hint in 1..719) continue
                hint
            }
            if (!seen.add(url)) continue
            callback(
                newExtractorLink(
                    "FlixPlay",
                    label,
                    url,
                    if (isHls) ExtractorLinkType.M3U8 else ExtractorLinkType.VIDEO
                ) {
                    this.referer = "https://vidbolt.xyz/"
                    this.headers = mapOf("Referer" to "https://vidbolt.xyz/")
                    this.quality = qualityForHeight(height)
                }
            )
        }
    }

    /**
     * Vidrock returns per-server AES-GCM encrypted HLS URLs from its JSON API.
     */
    private suspend fun addVidrock(
        mediaId: Int,
        isSeries: Boolean,
        season: Int,
        episode: Int,
        seen: MutableSet<String>,
        callback: (ExtractorLink) -> Unit
    ) {
        val path = if (isSeries) "tv/$mediaId/$season/$episode" else "movie/$mediaId"
        val referer = if (isSeries) {
            "https://vidrock.to/tv/$mediaId/$season/$episode"
        } else {
            "https://vidrock.to/movie/$mediaId"
        }
        val text = app.get("https://vidrock.net/api/$path", referer = referer).text
        val sources = runCatching { parseJson<Map<String, VidrockSource>>(text) }.getOrNull() ?: return
        for ((name, source) in sources) {
            val encrypted = source.url?.takeIf { it.isNotBlank() } ?: continue
            val url = runCatching { decodeVidrockUrl(encrypted) }.getOrNull() ?: continue
            // Several Vidrock mirrors are frequently dead (Atlas' cdn2.ngcloud.app
            // currently answers 502) and some only serve sub-720p variants.
            val headers = mapOf(
                "Referer" to "https://vidrock.to/",
                "Origin" to "https://vidrock.to",
            )
            val probe = fetchHls(url, headers, "https://vidrock.to/", 15) ?: continue
            val hint = qualityHeightFromUrl(url)
            if (!isHdHls(probe, hint)) continue
            if (!seen.add(url)) continue
            val language = source.language?.takeIf { it.isNotBlank() }
            val label = listOfNotNull("Vidrock $name", language).joinToString(" · ")
            val height = if (probe.maxHeight > 0) probe.maxHeight else hint
            callback(
                newExtractorLink("FlixPlay", label, url, ExtractorLinkType.M3U8) {
                    this.referer = "https://vidrock.to/"
                    this.headers = headers
                    this.quality = qualityForHeight(height)
                }
            )
        }
    }

    private fun decodeVidrockUrl(encoded: String): String {
        val raw = android.util.Base64.decode(
            encoded,
            android.util.Base64.URL_SAFE or
                    android.util.Base64.NO_PADDING or
                    android.util.Base64.NO_WRAP
        )
        if (raw.size <= 12) error("Invalid Vidrock payload")
        val cipher = Cipher.getInstance("AES/GCM/NoPadding")
        cipher.init(
            Cipher.DECRYPT_MODE,
            SecretKeySpec(VIDROCK_KEY, "AES"),
            GCMParameterSpec(128, raw, 0, 12)
        )
        return String(cipher.doFinal(raw, 12, raw.size - 12), Charsets.UTF_8)
    }

    /**
     * Decodes Vidly's "v1." sealed player payload into the JSON model.
     * Port of the web player's custom 32-bit cipher (FNV-style key schedule
     * followed by a per-byte XOR with a rolling value).
     */
    private fun decodeVidlySealed(sealed: String): VidlySealed? {
        if (!sealed.startsWith("v1.")) return null
        val raw = runCatching {
            android.util.Base64.decode(
                sealed.substring(3),
                android.util.Base64.URL_SAFE or
                        android.util.Base64.NO_PADDING or
                        android.util.Base64.NO_WRAP
            )
        }.getOrNull() ?: return null
        if (raw.size <= 12) return null

        val nonce = raw.copyOfRange(0, 12)
        val data = raw.copyOfRange(12, raw.size)

        val schedule = IntArray(4)
        for (i in 0 until 4) {
            var h = 0x811c9dc5.toInt() xor (0x9e3779b9.toInt() * i)
            for (c in VIDLY_KEY) h = (h xor (c.toInt() and 0xFF)) * 0x1000193
            for (b in nonce) h = (h xor (b.toInt() and 0xFF)) * 0x1000193
            schedule[i] = h
        }

        var n = schedule[0]
        var s = schedule[1]
        var l = schedule[2]
        var a = schedule[3]
        var r = 0
        for (i in data.indices) {
            if ((i and 3) == 0) {
                val oldS = s
                var e = n + oldS
                n = oldS xor (oldS ushr 9)
                s = l + (l shl 3)
                l = (l shl 21) or (l ushr 11)
                a += 1
                e += a
                l += e
                r = e
            }
            val shift = (i and 3) * 8
            data[i] = ((data[i].toInt() xor (r ushr shift)) and 0xFF).toByte()
        }

        return runCatching {
            parseJson<VidlySealed>(String(data, Charsets.UTF_8))
        }.getOrNull()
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
        var page = app.get(embedUrl, referer = "$mainUrl/")
        var html = page.text

        // vidsrc.to wraps the actual player in an iframe (vidsrc.sh).
        if (!html.contains("data-api")) {
            val frame = Regex("""<iframe[^>]+src=["']([^"']+)["']""", RegexOption.IGNORE_CASE)
                .find(html)?.groupValues?.get(1)
            if (frame != null) {
                val frameUrl = resolveUrl(page.url, unescapeJsonUrl(frame).replace("&amp;", "&"))
                page = app.get(frameUrl, referer = embedUrl)
                html = page.text
            }
        }

        val dataApi = Regex("""data-api=["']([^"']+)["']""")
            .find(html)?.groupValues?.get(1) ?: return
        val gateUrl = resolveUrl(page.url, unescapeJsonUrl(dataApi).replace("&amp;", "&"))

        val gateHtml = app.get(gateUrl, referer = page.url).text
        val innerRaw = Regex("""\x22src\x22\s*:\s*\x22([^\x22]+)\x22""")
            .find(gateHtml)?.groupValues?.get(1) ?: return
        val innerUrl = resolveUrl(
            page.url,
            unescapeJsonUrl(innerRaw).replace("&amp;", "&")
        )
        val inner = app.get(innerUrl, referer = page.url)
        val innerHtml = inner.text

        val playerPath = Regex("""\x22playerUrl\x22\s*:\s*\x22([^\x22]+)\x22""")
            .find(innerHtml)?.groupValues?.get(1) ?: return
        val playerUrl = resolveUrl(
            inner.url,
            unescapeJsonUrl(playerPath).replace("&amp;", "&")
        )

        val playerHtml = app.get(playerUrl, referer = inner.url).text
        val configText = Regex("""window\.CONFIG\s*=\s*(\{.*?\});\s*</script>""", RegexOption.DOT_MATCHES_ALL)
            .find(playerHtml)?.groupValues?.get(1) ?: playerHtml
        val apiBaseRaw = Regex("""\x22api\x22\s*:\s*\x22([^\x22]+)\x22""")
            .find(configText)?.groupValues?.get(1)
            ?: Regex("""\x22(?:metaApi|streamBase)\x22\s*:\s*\x22([^\x22]+)\x22""")
                .find(configText)?.groupValues?.get(1) ?: return
        val apiBase = apiBaseRaw
            .replace("\\/", "/")
            .replace("\\u0026", "&")
            .replace("&amp;", "&")
        // Movies expose "api" already ending in stream_urls; TV exposes only
        // "metaApi"/"streamBase" and needs "&stream_urls" appended.
        val streamApi = if (apiBase.contains("stream_urls", true)) apiBase else {
            apiBase + (if (apiBase.contains("?")) "&" else "?") + "stream_urls"
        }
        val token = Regex("""\x22apiToken\x22\s*:\s*\x22([^\x22]+)\x22""")
            .find(configText)?.groupValues?.get(1) ?: return

        val apiUrl = streamApi + (if (streamApi.contains("?")) "&" else "?") +
                "api_token=" + URLEncoder.encode(token, "UTF-8")
        val playerReferer = baseOf(playerUrl).ifBlank { "https://stellarconductornexus.com" } + "/"
        val apiText = app.get(apiUrl, referer = playerUrl).text
        val genToken = Regex("""\x22gen_token\x22\s*:\s*\x22([^\x22]+)\x22""")
            .find(apiText)?.groupValues?.get(1)?.replace("\\/", "/").orEmpty()
        val streamB64 = Regex("""\x22stream_urls\x22\s*:\s*\x22([^\x22]+)\x22""")
            .find(apiText)?.groupValues?.get(1)?.replace("\\/", "/")

        val streamUrls = mutableListOf<String>()
        val encodedStreams = streamB64?.takeIf { it.isNotBlank() }
        if (encodedStreams != null) {
            val raw = decodeBase64Flexible(encodedStreams)
            if (raw != null && raw.size > 12) {
                val key = detectVidsrcKey(apiText, raw, playerReferer)
                if (key != null) {
                    String(chacha20Decrypt(key, raw), Charsets.UTF_8)
                        .split('\n')
                        .map { it.trim() }
                        .filter { it.startsWith("http") }
                        .forEach { streamUrls.add(it) }
                }
            }
        }
        if (streamUrls.isEmpty()) {
            Regex("""https?://[^"\s]+?\.m3u8[^"\s]*""")
                .findAll(apiText)
                .map { it.value.replace("\\/", "/") }
                .forEach { streamUrls.add(it) }
        }

        val linkHeaders = mapOf(
            "Referer" to playerReferer,
            "Origin" to baseOf(playerReferer),
        )
        val tokens = mutableMapOf<String, String>()
        for (rawUrl in streamUrls.distinct()) {
            val origin = baseOf(rawUrl)
            if (origin.isBlank() || !rawUrl.contains("/plp/")) continue
            if (genToken.isBlank()) continue
            var generated = tokens[origin]
            if (generated == null) {
                val genRes = runCatching {
                    app.get(
                        "$origin/generate.php?api_token=" + URLEncoder.encode(genToken, "UTF-8"),
                        referer = playerReferer,
                        timeout = 20
                    )
                }.getOrNull()
                if (genRes != null && genRes.okhttpResponse.code < 400) {
                    val tokenValue = parseGeneratedToken(genRes.text) ?: ""
                    if (tokenValue.isNotBlank()) {
                        tokens[origin] = tokenValue
                        generated = tokenValue
                    }
                }
            }
            val accessToken = generated ?: continue
            if (accessToken.isBlank()) continue
            if (seen.contains(rawUrl)) continue
            val linkUrl = setQueryParam(rawUrl, "token", accessToken)
            val probe = fetchHls(linkUrl, linkHeaders, playerReferer, 20) ?: continue
            if (!probe.hasVariants || probe.maxHeight < 720) continue
            // A dead mirror can still serve the master playlist while its
            // variants return 403. Verify an HD variant playlist first so
            // only actually playable Vidsrc mirrors are shown.
            var workingHeight = 0
            for ((height, variantUrl) in probe.variants
                .filter { it.first >= 720 }
                .sortedByDescending { it.first }) {
                val variantLink = setQueryParam(variantUrl, "token", accessToken)
                if (fetchHls(variantLink, linkHeaders, playerReferer, 20) != null) {
                    workingHeight = height
                    break
                }
            }
            if (workingHeight == 0) continue
            if (!seen.add(rawUrl)) continue
            callback(
                newExtractorLink("FlixPlay", "Vidsrc", linkUrl, ExtractorLinkType.M3U8) {
                    this.referer = playerReferer
                    this.headers = linkHeaders
                    this.quality = qualityForHeight(workingHeight)
                }
            )
        }
    }

    private fun parseGeneratedToken(text: String): String? {
        val trimmed = text.trim()
        if (trimmed.isBlank() || trimmed.startsWith("<")) return null
        if (trimmed.startsWith("{")) {
            return Regex("""\x22(?:token|data|string|result)\x22\s*:\s*\x22([^\x22]+)\x22""")
                .find(trimmed)?.groupValues?.get(1)
        }
        if (trimmed.startsWith("\"") && trimmed.endsWith("\"")) {
            return runCatching { parseJson<String>(trimmed) }.getOrNull()?.takeIf { it.isNotBlank() }
                ?: trimmed.trim('"').takeIf { it.isNotBlank() }
        }
        return trimmed
    }

    private suspend fun detectVidsrcKey(
        apiText: String,
        encrypted: ByteArray,
        playerReferer: String
    ): ByteArray? {
        val wasmBytes = runCatching {
            val wasmUrl = Regex("""\x22wasm_url\x22\s*:\s*\x22([^\x22]+)\x22""")
                .find(apiText)?.groupValues?.get(1)?.replace("\\/", "/")
                ?.takeIf { it.isNotBlank() }
            if (wasmUrl != null) {
                val url = resolveUrl(playerReferer, wasmUrl)
                app.get(url, referer = playerReferer, timeout = 20).okhttpResponse.body?.bytes()
            } else {
                val wasmB64 = Regex("""\x22wasm\x22\s*:\s*\x22([^\x22]+)\x22""")
                    .find(apiText)?.groupValues?.get(1)?.replace("\\/", "/")
                wasmB64?.let { decodeBase64Flexible(it) }
            }
        }.getOrNull() ?: return null

        val segments = parseWasmDataSegments(wasmBytes)
        val seed = segments.firstOrNull { it.first == 0 && it.second.size >= 32 }?.second ?: return null
        val candidates = segments.filter { it.second.size == 32 && it.first != 0 }
        for (candidate in candidates) {
            val key = ByteArray(32) { i ->
                ((seed[i].toInt() and 0xFF) xor (candidate.second[i].toInt() and 0xFF)).toByte()
            }
            val plain = String(chacha20Decrypt(key, encrypted), Charsets.UTF_8)
            if (plain.trimStart().startsWith("http")) return key
        }
        return null
    }

    private fun parseWasmDataSegments(bytes: ByteArray): List<Pair<Int, ByteArray>> {
        val segments = mutableListOf<Pair<Int, ByteArray>>()
        val pos = intArrayOf(8)
        while (pos[0] < bytes.size) {
            val id = bytes[pos[0]++].toInt() and 0xFF
            val size = readUleb(bytes, pos)
            val end = pos[0] + size
            if (id == 11) {
                val p = intArrayOf(pos[0])
                val count = readUleb(bytes, p)
                repeat(count) {
                    val flags = readUleb(bytes, p)
                    var offset = 0
                    if (flags == 0 || flags == 2) {
                        if (flags == 2) readUleb(bytes, p)
                        if (p[0] < end && (bytes[p[0]].toInt() and 0xFF) == 0x41) {
                            p[0]++
                            offset = readSleb(bytes, p)
                            if (p[0] < end && (bytes[p[0]].toInt() and 0xFF) == 0x0B) p[0]++
                        } else {
                            while (p[0] < end && (bytes[p[0]].toInt() and 0xFF) != 0x0B) p[0]++
                            if (p[0] < end) p[0]++
                        }
                    }
                    val len = readUleb(bytes, p)
                    if (p[0] + len <= bytes.size) {
                        val data = bytes.copyOfRange(p[0], p[0] + len)
                        if (flags == 0) segments.add(offset to data)
                    }
                    p[0] += len
                }
            }
            pos[0] = if (end in 0..bytes.size) end else bytes.size
        }
        return segments
    }

    private fun readUleb(bytes: ByteArray, pos: IntArray): Int {
        var result = 0
        var shift = 0
        while (true) {
            if (pos[0] >= bytes.size) return result
            val b = bytes[pos[0]++].toInt() and 0xFF
            result = result or ((b and 0x7F) shl shift)
            if ((b and 0x80) == 0) return result
            shift += 7
            if (shift > 35) return result
        }
    }

    private fun readSleb(bytes: ByteArray, pos: IntArray): Int {
        var result = 0
        var shift = 0
        var b = 0
        do {
            if (pos[0] >= bytes.size) return result
            b = bytes[pos[0]++].toInt() and 0xFF
            result = result or ((b and 0x7F) shl shift)
            shift += 7
        } while ((b and 0x80) != 0)
        if (shift < 32 && (b and 0x40) != 0) result = result or (-1 shl shift)
        return result
    }

    private fun decodeBase64Flexible(value: String): ByteArray? {
        val clean = value.trim()
        if (clean.isEmpty()) return null
        return runCatching {
            android.util.Base64.decode(clean, android.util.Base64.DEFAULT)
        }.getOrNull() ?: runCatching {
            android.util.Base64.decode(
                clean.replace('-', '+').replace('_', '/'),
                android.util.Base64.DEFAULT
            )
        }.getOrNull()
    }

    private fun rotl(x: Int, n: Int): Int = (x shl n) or (x ushr (32 - n))

    private fun quarterRound(s: IntArray, a: Int, b: Int, c: Int, d: Int) {
        s[a] += s[b]; s[d] = rotl(s[d] xor s[a], 16)
        s[c] += s[d]; s[b] = rotl(s[b] xor s[c], 12)
        s[a] += s[b]; s[d] = rotl(s[d] xor s[a], 8)
        s[c] += s[d]; s[b] = rotl(s[b] xor s[c], 7)
    }

    private fun readLe32(bytes: ByteArray, offset: Int): Int =
        (bytes[offset].toInt() and 0xFF) or
                ((bytes[offset + 1].toInt() and 0xFF) shl 8) or
                ((bytes[offset + 2].toInt() and 0xFF) shl 16) or
                ((bytes[offset + 3].toInt() and 0xFF) shl 24)

    private fun chacha20Block(key: ByteArray, nonce: ByteArray, counter: Int): ByteArray {
        val st = IntArray(16)
        st[0] = 0x61707865
        st[1] = 0x3320646e
        st[2] = 0x79622d32
        st[3] = 0x6b206574
        for (i in 0 until 8) st[4 + i] = readLe32(key, i * 4)
        st[12] = counter
        for (i in 0 until 3) st[13 + i] = readLe32(nonce, i * 4)
        val w = st.copyOf()
        repeat(10) {
            quarterRound(w, 0, 4, 8, 12)
            quarterRound(w, 1, 5, 9, 13)
            quarterRound(w, 2, 6, 10, 14)
            quarterRound(w, 3, 7, 11, 15)
            quarterRound(w, 0, 5, 10, 15)
            quarterRound(w, 1, 6, 11, 12)
            quarterRound(w, 2, 7, 8, 13)
            quarterRound(w, 3, 4, 9, 14)
        }
        val out = ByteArray(64)
        for (i in 0 until 16) {
            val v = w[i] + st[i]
            out[i * 4] = (v and 0xFF).toByte()
            out[i * 4 + 1] = ((v ushr 8) and 0xFF).toByte()
            out[i * 4 + 2] = ((v ushr 16) and 0xFF).toByte()
            out[i * 4 + 3] = ((v ushr 24) and 0xFF).toByte()
        }
        return out
    }

    private fun chacha20Decrypt(key: ByteArray, raw: ByteArray): ByteArray {
        if (raw.size <= 12) return ByteArray(0)
        val nonce = raw.copyOfRange(0, 12)
        val out = ByteArray(raw.size - 12)
        var offset = 0
        var counter = 0
        while (offset < out.size) {
            val block = chacha20Block(key, nonce, counter++)
            val count = minOf(64, out.size - offset)
            for (i in 0 until count) {
                out[offset + i] = (raw[12 + offset + i].toInt() xor block[i].toInt()).toByte()
            }
            offset += count
        }
        return out
    }

    private fun setQueryParam(url: String, key: String, value: String): String {
        val hashIndex = url.indexOf('#')
        val base = if (hashIndex >= 0) url.substring(0, hashIndex) else url
        val suffix = if (hashIndex >= 0) url.substring(hashIndex) else ""
        val queryIndex = base.indexOf('?')
        val path = if (queryIndex >= 0) base.substring(0, queryIndex) else base
        val query = if (queryIndex >= 0) base.substring(queryIndex + 1) else ""
        val params = query.split('&')
            .filter { it.isNotEmpty() && it.substringBefore('=') != key }
            .toMutableList()
        params.add(key + "=" + URLEncoder.encode(value, "UTF-8"))
        return path + "?" + params.joinToString("&") + suffix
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
            .findAll(html).map { it.value }
            .filter { isPlayableUrl(it) }
            .toList()
        if (direct.isNotEmpty()) {
            direct.forEach { addLink(it, label, res.url, seen, callback) }
            return
        }

        if (depth >= 1) return
        val frame = Regex("""<iframe[^>]+src=["']([^"']+)["']""").find(html)?.groupValues?.get(1) ?: return
        val frameUrl = resolveUrl(res.url, frame.replace("&amp;", "&"))
        addGeneric(frameUrl, label, seen, callback, depth + 1)
    }

    private suspend fun addLink(
        url: String,
        label: String,
        referer: String,
        seen: MutableSet<String>,
        callback: (ExtractorLink) -> Unit
    ) {
        if (!isPlayableUrl(url)) return
        // Some CDNs hide the HLS marker in the query (".../token?f=.m3u8");
        // relying on CloudStream's path-based inference would send it to the
        // MP4 extractor and produce a 3003 container error.
        val isHls = url.contains(".m3u8", true) || url.contains("format=m3u8", true)
        var height = qualityHeightFromUrl(url)
        if (isHls) {
            val probe = fetchHls(url, emptyMap(), referer, 15) ?: return
            if (!isHdHls(probe, height)) return
            if (probe.maxHeight > 0) height = probe.maxHeight
        } else {
            if (height in 1..719) return
        }
        if (!seen.add(url)) return
        callback(
            newExtractorLink(
                "FlixPlay",
                label,
                url,
                if (isHls) ExtractorLinkType.M3U8 else ExtractorLinkType.VIDEO
            ) {
                this.referer = referer
                this.quality = qualityForHeight(height)
            }
        )
    }

    /** Reject placeholder URLs such as ".../media/{id}/index.m3u8?api_key=...". */
    private fun isPlayableUrl(url: String): Boolean {
        if (!url.startsWith("http")) return false
        if (url.contains("{") || url.contains("}") || url.contains("...")) return false
        val host = runCatching { java.net.URI(url).host }.getOrNull()
        return !host.isNullOrBlank() && host.contains(".")
    }

    /**
     * CloudStream uses OkHttp for playback when this is non-null. Besides forcing
     * the CDN referer on every manifest/segment request, it rewrites the HLS
     * master playlist so the audio renditions carry a LANGUAGE attribute —
     * otherwise the player labels every track "Und".
     */
    override fun getVideoInterceptor(extractorLink: ExtractorLink): Interceptor {
        val referer = extractorLink.referer
        val origin = if (referer.isNotBlank()) {
            runCatching {
                val uri = java.net.URI(referer)
                val scheme = uri.scheme ?: return@runCatching null
                val host = uri.host ?: return@runCatching null
                "$scheme://$host"
            }.getOrNull()
        } else {
            null
        }
        val apiKeyParam = Regex("""[?&](api_key=[^&#]+)""")
            .find(extractorLink.url)?.groupValues?.get(1)
        val evOrigin = if (extractorLink.url.contains("/hls3/")) {
            runCatching {
                val uri = java.net.URI(extractorLink.url)
                "${uri.scheme}://${uri.host}"
            }.getOrNull()
        } else {
            null
        }
        val vidsrcOrigin = if (extractorLink.url.contains("/plp/")) {
            runCatching {
                val uri = java.net.URI(extractorLink.url)
                "${uri.scheme}://${uri.authority}"
            }.getOrNull()
        } else {
            null
        }
        val vidsrcToken = if (vidsrcOrigin != null) {
            Regex("""[?&]token=([^&#]+)""").find(extractorLink.url)
                ?.groupValues?.get(1)
                ?.let {
                    runCatching { java.net.URLDecoder.decode(it, "UTF-8") }
                        .getOrDefault(it)
                }
        } else {
            null
        }
        val staticpRegex = Regex(
            """/staticp/([0-9a-f]{32})/(?:[0-9a-f]{32})/[A-Za-z0-9_-]{22}-([0-9a-f]{1,10})\.jpg"""
        )

        return Interceptor { chain ->
            val original = chain.request()
            val originalUrl = original.url.toString()
            var targetUrl = appendApiKey(originalUrl, apiKeyParam)
            if (evOrigin != null) targetUrl = swapHls3Host(targetUrl, evOrigin)
            if (vidsrcToken != null && vidsrcOrigin != null &&
                targetUrl.startsWith(vidsrcOrigin)
            ) {
                targetUrl = setQueryParam(targetUrl, "token", vidsrcToken)
            }
            val isPhotoSegment = staticpRegex.containsMatchIn(targetUrl)
            val request = original.newBuilder().apply {
                if (targetUrl != originalUrl) url(targetUrl)
                if (referer.isNotBlank()) header("Referer", referer)
                if (!origin.isNullOrBlank()) header("Origin", origin)
                if (isPhotoSegment) removeHeader("Range")
            }.build()

            val response = chain.proceed(request)
            val body = response.body
            val requestUrl = request.url.toString()

            // Vidsrc /plp/ segments are JPEG photos with MPEG-TS appended.
            // Drop the photo bytes decoded from the URL before handing the
            // segment to the HLS player.
            if (isPhotoSegment && body != null) {
                val match = staticpRegex.find(requestUrl)
                if (match != null) {
                    val ck = match.groupValues[1]
                    val hex = match.groupValues[2]
                    val cut = runCatching {
                        hex.toLong(16) - ck.take(7).toLong(16)
                    }.getOrDefault(0L)
                    if (cut in 1L until 50_000_000L) {
                        val raw = runCatching { body.bytes() }.getOrNull()
                        if (raw != null) {
                            if (raw.size.toLong() > cut) {
                                val stripped = raw.copyOfRange(cut.toInt(), raw.size)
                                return@Interceptor response.newBuilder()
                                    .body(stripped.toResponseBody("video/mp2t".toMediaTypeOrNull()))
                                    .header("Content-Length", stripped.size.toString())
                                    .removeHeader("Content-Encoding")
                                    .build()
                            }
                            return@Interceptor response.newBuilder()
                                .body(raw.toResponseBody(body.contentType()))
                                .header("Content-Length", raw.size.toString())
                                .build()
                        }
                        return@Interceptor response
                    }
                }
            }

            val path = requestUrl.substringBefore('?', requestUrl).lowercase()
            val contentType = response.header("Content-Type").orEmpty()
            val looksLikeSegment = listOf(
                ".ts", ".m4s", ".mp4", ".jpg", ".jpeg", ".png", ".webp",
                ".aac", ".mp3", ".key", ".woff2", ".vtt"
            ).any { path.endsWith(it) }
            // .txt is used for Falcon/Vidout playlists; only read bodies that
            // are playlists, never segment files such as .woff2/.ts/.png.
            val isPlaylist = request.method == "GET" && !looksLikeSegment && (
                requestUrl.contains(".m3u8", ignoreCase = true) ||
                path.endsWith(".txt") ||
                path.contains("/plp/") ||
                path.contains("/plac/") ||
                path.contains("/pl/") ||
                path.contains("/pla/") ||
                contentType.contains("mpegurl", ignoreCase = true)
            )
            if (!isPlaylist || body == null) return@Interceptor response

            // The body is single-shot: once read it cannot be handed back to the
            // player, so always rebuild the response even when nothing was edited.
            val text = runCatching { body.string() }.getOrNull()
                ?: return@Interceptor response
            var fixed = nameAudioLanguages(text)
            if (evOrigin != null) fixed = swapPlaylistHls3Hosts(fixed, evOrigin)
            fixed = filterHlsVariants(fixed)
            val bytes = fixed.toByteArray(Charsets.UTF_8)

            response.newBuilder()
                .body(bytes.toResponseBody(body.contentType()))
                .header("Content-Length", bytes.size.toString())
                .build()
        }
    }

    /** Drop HLS variants below 720p so the player can only select HD renditions. */
    private fun filterHlsVariants(playlist: String): String {
        if (!playlist.contains("#EXT-X-STREAM-INF")) return playlist
        val lines = playlist.lines()
        val out = mutableListOf<String>()
        var i = 0
        while (i < lines.size) {
            val line = lines[i]
            if (line.trimStart().startsWith("#EXT-X-STREAM-INF")) {
                var j = i + 1
                while (j < lines.size && lines[j].isBlank()) j++
                val height = lineVariantHeight(line)
                if (height in 1..719) {
                    i = if (j < lines.size) j + 1 else j
                    continue
                }
                out.add(line)
                while (i + 1 <= j && i + 1 < lines.size) {
                    i++
                    out.add(lines[i])
                }
                i++
            } else {
                out.add(line)
                i++
            }
        }
        return out.joinToString("\n")
    }

    private fun lineVariantHeight(line: String): Int {
        val resolution = Regex("""RESOLUTION=(\d+)x(\d+)""").find(line)
        if (resolution != null) {
            return resolution.groupValues[2].toIntOrNull() ?: 0
        }
        val name = Regex("""NAME=\x22([^\x22]+)\x22""").find(line)?.groupValues?.get(1)
        return qualityHeight(name)
    }

    /**
     * Relative child playlists/segments do not inherit the master URL's query.
     * Orion links carry an api_key that must be forwarded to every request.
     */
    private fun appendApiKey(url: String, apiKeyParam: String?): String {
        if (apiKeyParam.isNullOrBlank() || !url.startsWith("http")) return url
        if (Regex("""[?&]api_key=""").containsMatchIn(url)) return url
        val hashAt = url.indexOf('#')
        val base = if (hashAt == -1) url else url.substring(0, hashAt)
        val hash = if (hashAt == -1) "" else url.substring(hashAt)
        val separator = if (base.contains('?')) "&" else "?"
        return base + separator + apiKeyParam + hash
    }

    private fun swapHls3Host(url: String, evOrigin: String): String {
        if (!url.contains("/hls3/")) return url
        val origin = Regex("""^https?://[^/]+""").find(url)?.value ?: return url
        if (origin.equals(evOrigin, ignoreCase = true)) return url
        return evOrigin.trimEnd('/') + url.removePrefix(origin)
    }

    private fun swapPlaylistHls3Hosts(playlist: String, evOrigin: String): String {
        if (!playlist.contains("/hls3/")) return playlist
        return Regex("""https?://[^/\s"']+(?:/[^\s"']*)?/hls3/[^\s"']*""")
            .replace(playlist) { match ->
                swapHls3Host(match.value, evOrigin)
            }
    }

    private fun nameAudioLanguages(playlist: String): String {
        if (!playlist.contains("#EXT-X-MEDIA") || !playlist.contains("TYPE=AUDIO")) return playlist
        return playlist.lineSequence().joinToString("\n") { line ->
            if (!line.startsWith("#EXT-X-MEDIA") || !line.contains("TYPE=AUDIO")) {
                return@joinToString line
            }
            if (line.contains("LANGUAGE=")) return@joinToString line
            val name = Regex("""NAME=\x22([^\x22]+)\x22""").find(line)?.groupValues?.get(1)
                ?: return@joinToString line
            val code = languageCode(name) ?: return@joinToString line
            "$line,LANGUAGE=\"$code\""
        }
    }

    private fun languageCode(name: String): String? {
        val n = name.trim().lowercase()
        return when {
            n.startsWith("english") -> "en"
            n.startsWith("hindi") -> "hi"
            n.startsWith("french") -> "fr"
            n.startsWith("spanish") -> if (n.contains("latin")) "es-419" else "es"
            n.startsWith("portuguese") -> if (n.contains("brazil")) "pt-BR" else "pt"
            n.startsWith("tamil") -> "ta"
            n.startsWith("telugu") -> "te"
            n.startsWith("kannada") -> "kn"
            n.startsWith("malayalam") -> "ml"
            n.startsWith("bengali") -> "bn"
            n.startsWith("marathi") -> "mr"
            n.startsWith("gujarati") -> "gu"
            n.startsWith("punjabi") -> "pa"
            n.startsWith("urdu") -> "ur"
            n.startsWith("arabic") -> "ar"
            n.startsWith("german") -> "de"
            n.startsWith("italian") -> "it"
            n.startsWith("japanese") -> "ja"
            n.startsWith("korean") -> "ko"
            n.startsWith("chinese") -> "zh"
            n.startsWith("russian") -> "ru"
            n.startsWith("turkish") -> "tr"
            n.startsWith("dutch") -> "nl"
            n.startsWith("polish") -> "pl"
            n.startsWith("thai") -> "th"
            n.startsWith("indonesian") -> "id"
            n.startsWith("vietnamese") -> "vi"
            n.startsWith("filipino") || n.startsWith("tagalog") -> "tl"
            n.startsWith("swedish") -> "sv"
            n.startsWith("norwegian") -> "no"
            n.startsWith("danish") -> "da"
            n.startsWith("finnish") -> "fi"
            n.startsWith("greek") -> "el"
            n.startsWith("hebrew") -> "he"
            n.startsWith("czech") -> "cs"
            n.startsWith("hungarian") -> "hu"
            n.startsWith("romanian") -> "ro"
            n.startsWith("ukrainian") -> "uk"
            else -> null
        }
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
            val scheme = uri.scheme ?: return@runCatching mainUrl
            val host = uri.host ?: return@runCatching mainUrl
            "$scheme://$host"
        }.getOrDefault(mainUrl)
    }

    private fun resolveUrl(base: String, path: String): String {
        val cleaned = path.replace("&amp;", "&").trim()
        if (cleaned.startsWith("http://") || cleaned.startsWith("https://")) return cleaned
        return runCatching {
            java.net.URI(base).resolve(cleaned).toString()
        }.getOrDefault(cleaned)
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

    // --- Vidly sealed player payload ---

    data class VidlySealed(
        val provider: VidlyServer? = null,
        val servers: List<VidlyServer>? = null,
        val streams: List<VidlyStream>? = null,
        val error: String? = null,
    )

    data class VidlyServer(
        val id: String? = null,
        val label: String? = null,
        val tag: String? = null,
    )

    data class VidlyStream(
        val url: String? = null,
        val type: String? = null,
        val quality: String? = null,
        val qualities: List<String>? = null,
        val label: String? = null,
        val noReferrer: Boolean? = null,
        val manualOnly: Boolean? = null,
        val subtitles: List<VidlySubtitle>? = null,
    )

    data class VidlySubtitle(
        val url: String? = null,
        val lang: String? = null,
        val label: String? = null,
    )

    data class VidlySubtitles(
        val subtitles: List<VidlySubtitle>? = null,
    )

    // --- Vidbolt resolve API ---

    data class VidboltResponse(
        val stream: VidboltStream? = null,
        val error: String? = null,
    )

    data class VidboltStream(
        val server: String? = null,
        val sources: List<VidboltSource>? = null,
    )

    data class VidboltSource(
        val url: String? = null,
        val kind: String? = null,
        val quality: String? = null,
        val language: String? = null,
    )

    // --- Vidrock API (each url is an AES-GCM blob) ---

    data class VidrockSource(
        val url: String? = null,
        val language: String? = null,
        val flag: String? = null,
        val type: String? = null,
    )

    // --- GD Mirror (streams.iqsmartgames.com / pro.theneozen.com) ---

    data class GdMirrorApi(
        val data: List<GdMirrorFile>? = null,
    )

    data class GdMirrorFile(
        val filename: String? = null,
        val fileslug: String? = null,
        val fsize: String? = null,
    )

    data class GdMirrorHelper(
        val mresult: String? = null,
        val sources: Map<String, GdMirrorSource>? = null,
    )

    data class GdMirrorSource(
        val friendlyName: String? = null,
        val siteUrl: String? = null,
    )

    // --- Vidara direct HLS API ---

    data class VidaraStream(
        val streaming_url: String? = null,
        val subtitles: List<VidaraSubtitle>? = null,
    )

    data class VidaraSubtitle(
        val file_path: String? = null,
        val language: String? = null,
    )
}

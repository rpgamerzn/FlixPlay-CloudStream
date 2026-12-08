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
        for (server in sources.servers.orEmpty()) {
            val embed = decodeServerUrl(server.data) ?: continue
            runCatching {
                when {
                    embed.contains("vidly.pro") || embed.contains("filmu") ->
                        addVidly(embed, seen, subtitleCallback, callback)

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

                    embed.contains("vidout.pages.dev") ->
                        addFalcon(mediaId, isSeries, season, episode, seen, callback)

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
        seen: MutableSet<String>,
        subtitleCallback: (SubtitleFile) -> Unit,
        callback: (ExtractorLink) -> Unit
    ) {
        val res = app.get(embedUrl, referer = "$mainUrl/")
        val pageUrl = res.url
        val html = res.text

        var added = false

        // Current Vidly builds no longer expose the .m3u8 in the HTML. The player
        // config is shipped as an encrypted "v1." payload (AES-ish custom cipher)
        // that decodes to JSON with the actual stream URLs.
        val sealed = Regex("""v1\.[A-Za-z0-9_=-]+""").find(html)?.value
        val sources = sealed?.let { runCatching { decodeVidlySealed(it) }.getOrNull() }
        for (stream in sources?.streams.orEmpty()) {
            val url = stream.url ?: continue
            if (!seen.add(url)) continue
            added = true
            // Bingr/Vidly URLs are often ".../m/<token>?f=.m3u8", so the HLS
            // marker is only in the query. Without an explicit type CloudStream
            // infers VIDEO from the path and feeds the manifest to the MP4
            // extractor, which fails with PARSING_CONTAINER_UNSUPPORTED (3003).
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
                    this.quality = qualityOf(stream.quality)
                }
            )
            stream.subtitles.orEmpty().forEach { sub ->
                val subUrl = sub.url ?: return@forEach
                subtitleCallback(SubtitleFile(sub.label ?: sub.lang ?: "English", subUrl))
            }
        }

        // Older Vidly players embedded the m3u8 directly in the page.
        if (!added) {
            val direct = Regex("""https?://[^"'\\\s]+?\.m3u8[^"'\\\s]*""").find(html)?.value
            if (direct != null && seen.add(direct)) {
                callback(
                    newExtractorLink(
                        "FlixPlay",
                        "Vidly",
                        direct,
                        ExtractorLinkType.M3U8
                    ) {
                        this.referer = "https://vidly.pro/"
                        this.headers = VIDLY_HEADERS
                        this.quality = Qualities.Unknown.value
                    }
                )
            }
        }

        // Vidly also exposes subtitles keyed by tmdb id.
        val info = Regex("""/(movie|tv)/(\d+)(?:/(\d+)/(\d+))?""").find(pageUrl) ?: return
        val kind = info.groupValues[1]
        val tmdb = info.groupValues[2]
        val query = buildString {
            append("kind=$kind&tmdb=$tmdb")
            if (kind == "tv") {
                append("&s=${info.groupValues.getOrNull(3)?.ifBlank { null } ?: "1"}")
                append("&e=${info.groupValues.getOrNull(4)?.ifBlank { null } ?: "1"}")
            }
        }
        val subs = runCatching {
            parseJson<VidlySubtitles>(
                app.get("https://vidly.pro/api/subtitles?$query", referer = pageUrl).text
            )
        }.getOrNull()
        subs?.subtitles.orEmpty().forEach { sub ->
            val subUrl = sub.url ?: return@forEach
            subtitleCallback(SubtitleFile(sub.label ?: sub.lang ?: "English", subUrl))
        }
    }

    private fun qualityOf(quality: String?): Int {
        val label = quality ?: ""
        if (label.contains("4k", true) || label.contains("uhd", true)) return Qualities.P2160.value
        val height = Regex("""(\d{3,4})""").find(label)
            ?.groupValues?.get(1)?.toIntOrNull() ?: return Qualities.Unknown.value
        return when {
            height >= 2160 -> Qualities.P2160.value
            height >= 1080 -> Qualities.P1080.value
            height >= 720 -> Qualities.P720.value
            height >= 480 -> Qualities.P480.value
            height >= 360 -> Qualities.P360.value
            else -> Qualities.Unknown.value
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
            Regex("""$name\s*=\s*"([^"]+)"""").find(html)?.groupValues?.get(1)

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
            val sid = Regex("""const sid\s*=\s*"([^"]+)"""")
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
        val raw = Regex(""""hls\d*"\s*:\s*"([^"]+)"""")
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
     * Falcon (vidout.pages.dev) publishes its resolvable HLS masters in a public
     * GitHub repo instead of embedding them in the player page.
     */
    private suspend fun addFalcon(
        mediaId: Int,
        isSeries: Boolean,
        season: Int,
        episode: Int,
        seen: MutableSet<String>,
        callback: (ExtractorLink) -> Unit
    ) {
        val url = if (isSeries) {
            val text = app.get(
                "https://raw.githubusercontent.com/Watchout2025/api/refs/heads/main/hls/tv/$mediaId/S$season.json",
                referer = "https://vidout.pages.dev/"
            ).text
            runCatching { parseJson<Map<String, String>>(text) }.getOrNull()
                ?.get(episode.toString())
                ?.trim()
        } else {
            app.get(
                "https://raw.githubusercontent.com/Watchout2025/api/refs/heads/main/hls/movie/$mediaId",
                referer = "https://vidout.pages.dev/"
            ).text.trim()
        }
        if (url.isNullOrBlank() || !url.startsWith("http") || !isPlayableUrl(url)) return
        if (!seen.add(url)) return
        callback(
            newExtractorLink("FlixPlay", "Falcon", url, ExtractorLinkType.M3U8) {
                this.referer = "https://vidout.pages.dev/"
                this.headers = mapOf("Referer" to "https://vidout.pages.dev/")
                this.quality = Qualities.Unknown.value
            }
        )
    }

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
        val token = Regex("""window\.__vbTok="([^"]+)"""")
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
            if (!seen.add(url)) continue
            val language = source.language?.takeIf { it.isNotBlank() }
            val quality = source.quality?.takeIf { it.isNotBlank() }
            val label = listOfNotNull("Vidbolt", language, quality).joinToString(" · ")
            val type = if (
                source.kind.equals("hls", true) || url.contains(".m3u8", true)
            ) ExtractorLinkType.M3U8 else ExtractorLinkType.VIDEO
            callback(
                newExtractorLink("FlixPlay", label, url, type) {
                    this.referer = "https://vidbolt.xyz/"
                    this.headers = mapOf("Referer" to "https://vidbolt.xyz/")
                    this.quality = qualityOf(quality)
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
            // currently answers 502). Probe before handing a broken link to the
            // player, otherwise it shows a network error instead of the next source.
            val code = runCatching {
                app.get(
                    url,
                    referer = "https://vidrock.to/",
                    headers = mapOf(
                        "Range" to "bytes=0-1",
                        "Referer" to "https://vidrock.to/",
                        "Origin" to "https://vidrock.to",
                    ),
                    timeout = 15
                ).okhttpResponse.code
            }.getOrNull()
            if (code != null && code >= 400) continue
            if (!seen.add(url)) continue
            val language = source.language?.takeIf { it.isNotBlank() }
            val label = listOfNotNull("Vidrock $name", language).joinToString(" · ")
            callback(
                newExtractorLink("FlixPlay", label, url, ExtractorLinkType.M3U8) {
                    this.referer = "https://vidrock.to/"
                    this.headers = mapOf(
                        "Referer" to "https://vidrock.to/",
                        "Origin" to "https://vidrock.to",
                    )
                    this.quality = qualityOf(
                        Regex("""/(\d{3,4})/""").find(url)?.groupValues?.get(1)
                    )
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
                .find(html)?.groupValues?.get(1)?.replace("&amp;", "&")
            if (frame != null) {
                val frameUrl = if (frame.startsWith("http")) frame else baseOf(page.url) + frame
                page = app.get(frameUrl, referer = embedUrl)
                html = page.text
            }
        }

        val dataApi = Regex("""data-api=["']([^"']+)["']""")
            .find(html)?.groupValues?.get(1)?.replace("&amp;", "&") ?: return
        val gateUrl = if (dataApi.startsWith("http")) dataApi else baseOf(page.url) + dataApi

        val gateHtml = app.get(gateUrl, referer = page.url).text
        val innerRaw = Regex(""""src"\s*:\s*"([^"]+)"""")
            .find(gateHtml)?.groupValues?.get(1)
            ?.replace("\\u0026", "&")?.replace("&amp;", "&") ?: return
        val innerUrl = if (innerRaw.startsWith("http")) innerRaw else baseOf(page.url) + innerRaw
        val inner = app.get(innerUrl, referer = page.url)
        val innerHtml = inner.text

        val playerPath = Regex(""""playerUrl"\s*:\s*"([^"]+)"""")
            .find(innerHtml)?.groupValues?.get(1)
            ?.replace("\\u0026", "&")?.replace("&amp;", "&") ?: return
        val playerUrl = if (playerPath.startsWith("http")) playerPath else baseOf(inner.url) + playerPath

        val playerHtml = app.get(playerUrl, referer = inner.url).text
        val streamApi = Regex(""""api"\s*:\s*"([^"]+)"""")
            .find(playerHtml)?.groupValues?.get(1)
            ?.replace("\\u0026", "&")?.replace("&amp;", "&") ?: return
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
            .findAll(html).map { it.value }
            .filter { isPlayableUrl(it) }
            .toList()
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
        if (!isPlayableUrl(url)) return
        if (!seen.add(url)) return
        // Some CDNs hide the HLS marker in the query (".../token?f=.m3u8");
        // relying on CloudStream's path-based inference would send it to the
        // MP4 extractor and produce a 3003 container error.
        val type = if (url.contains(".m3u8", true) || url.contains("format=m3u8", true)) {
            ExtractorLinkType.M3U8
        } else {
            ExtractorLinkType.VIDEO
        }
        callback(
            newExtractorLink("FlixPlay", label, url, type) {
                this.referer = referer
                this.quality = Qualities.Unknown.value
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
        val origin = runCatching {
            val uri = java.net.URI(referer)
            "${uri.scheme}://${uri.host}"
        }.getOrNull()

        return Interceptor { chain ->
            val request = chain.request().newBuilder().apply {
                if (referer.isNotBlank()) header("Referer", referer)
                if (!origin.isNullOrBlank()) header("Origin", origin)
            }.build()

            val response = chain.proceed(request)
            val body = response.body
            val isPlaylist = request.method == "GET" &&
                    request.url.toString().contains(".m3u8", ignoreCase = true)
            if (!isPlaylist || body == null) return@Interceptor response

            // The body is single-shot: once read it cannot be handed back to the
            // player, so always rebuild the response even when nothing was edited.
            val text = runCatching { body.string() }.getOrNull()
                ?: return@Interceptor response
            val fixed = nameAudioLanguages(text)
            val bytes = fixed.toByteArray(Charsets.UTF_8)

            response.newBuilder()
                .body(bytes.toResponseBody(body.contentType()))
                .header("Content-Length", bytes.size.toString())
                .build()
        }
    }

    private fun nameAudioLanguages(playlist: String): String {
        if (!playlist.contains("#EXT-X-MEDIA") || !playlist.contains("TYPE=AUDIO")) return playlist
        return playlist.lineSequence().joinToString("\n") { line ->
            if (!line.startsWith("#EXT-X-MEDIA") || !line.contains("TYPE=AUDIO")) {
                return@joinToString line
            }
            if (line.contains("LANGUAGE=")) return@joinToString line
            val name = Regex("""NAME="([^"]+)"""").find(line)?.groupValues?.get(1)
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
        val label: String? = null,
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

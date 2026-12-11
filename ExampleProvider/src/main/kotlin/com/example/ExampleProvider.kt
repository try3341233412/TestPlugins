package com.example

import com.lagradost.cloudstream3.*
import com.lagradost.cloudstream3.utils.*
import com.lagradost.cloudstream3.CloudStreamApp.Companion.getKey
import com.lagradost.cloudstream3.CloudStreamApp.Companion.setKey
import java.net.URLEncoder

class ExampleProvider : MainAPI() {
    override var mainUrl = "https://www.youtube.com"
    override var name = "YouTube"
    override val hasMainPage = false
    override var lang = "en"
    override val supportedTypes = setOf(TvType.Movie)

    // Tried in order; the first one that answers is used
    private val instances = listOf(
        "https://pipedapi.leptons.xyz",
        "https://pipedapi.nosebs.ru",
        "https://pipedapi-libre.kavin.rocks",
        "https://piped-api.privacy.com.de",
        "https://api.piped.yt",
        "https://pipedapi.drgns.space",
        "https://pipedapi.owo.si",
        "https://pipedapi.ducks.party",
        "https://piped-api.codespace.cz",
        "https://pipedapi.reallyaweso.me",
        "https://api.piped.private.coffee",
        "https://pipedapi.darkness.services",
        "https://pipedapi.kavin.rocks",
        "https://pipedapi.adminforge.de",
        "https://pipedapi.orangenet.cc"
    )

    // Live list of working Piped servers, loaded once and added to the list above
    data class PipedInstance(val api_url: String? = null)
    private var allInstances: List<String>? = null

    // Server that worked last time; saved on the phone so it is tried first even after a restart
    private var lastGood: String? = try {
        getKey<String>("YT_PLUGIN_LAST_GOOD")
    } catch (e: Exception) {
        null
    }

    private fun saveGood(api: String) {
        if (lastGood == api) return
        lastGood = api
        try {
            setKey("YT_PLUGIN_LAST_GOOD", api)
        } catch (e: Exception) {
            // saving is optional; ignore problems
        }
    }

    // Servers that failed are skipped for 15 minutes
    private val deadUntil = java.util.concurrent.ConcurrentHashMap<String, Long>()

    private fun markDead(api: String) {
        deadUntil[api] = System.currentTimeMillis() + 15 * 60 * 1000L
    }

    private suspend fun ordered(): List<String> {
        val now = System.currentTimeMillis()
        val all = getInstances()
        var alive = all.filter { (deadUntil[it] ?: 0L) < now }
        if (alive.isEmpty()) {
            // everything looked dead: forget the blacklist and try all again
            deadUntil.clear()
            alive = all
        }
        val good = lastGood
        return if (good != null && good in alive) listOf(good) + alive.filter { it != good } else alive
    }

    private suspend fun getInstances(): List<String> {
        allInstances?.let { return it }
        val live = try {
            app.get("https://piped-instances.kavin.rocks", timeout = 5L)
                .parsedSafe<Array<PipedInstance>>()
                ?.mapNotNull { it.api_url }
                .orEmpty()
        } catch (e: Exception) {
            emptyList()
        }
        val all = (instances + live).distinct()
        allInstances = all
        return all
    }

    data class SearchResult(val items: List<Item>? = null)
    data class Item(
        val url: String? = null,
        val title: String? = null,
        val thumbnail: String? = null,
        val type: String? = null
    )
    data class VideoStream(
        val url: String? = null,
        val videoOnly: Boolean? = null,
        val quality: String? = null,
        val mimeType: String? = null
    )
    data class OEmbed(val title: String? = null, val thumbnail_url: String? = null)
    data class StreamInfo(
        val title: String? = null,
        val description: String? = null,
        val thumbnailUrl: String? = null,
        val hls: String? = null,
        val videoStreams: List<VideoStream>? = null
    )

    override suspend fun search(query: String): List<SearchResponse> {
        val idMatch = Regex("(?:v=|youtu\\.be/|shorts/|live/|embed/)([A-Za-z0-9_-]{11})").find(query)
        if (idMatch != null) {
            val id = idMatch.groupValues[1]
            return listOf(
                newMovieSearchResponse("YouTube video", "$mainUrl/watch?v=$id", TvType.Movie) {
                    this.posterUrl = "https://i.ytimg.com/vi/$id/hqdefault.jpg"
                }
            )
        }

        val q = URLEncoder.encode(query, "UTF-8")
        for (api in ordered()) {
            val items = try {
                app.get("$api/search?q=$q&filter=videos", timeout = 5L)
                    .parsedSafe<SearchResult>()?.items
            } catch (e: Exception) {
                null
            }
            if (items == null) {
                markDead(api)
                continue
            }
            if (items.isEmpty()) continue
            saveGood(api)
            return items
                .filter { it.type == "stream" }
                .mapNotNull { item ->
                    val id = item.url?.substringAfter("v=", "").orEmpty()
                    if (id.isBlank()) return@mapNotNull null
                    newMovieSearchResponse(
                        item.title ?: "Video",
                        "$mainUrl/watch?v=$id",
                        TvType.Movie
                    ) { this.posterUrl = item.thumbnail }
                }
        }
        return emptyList()
    }

    override suspend fun load(url: String): LoadResponse {
        val id = url.substringAfter("v=")

        // Fast: YouTube's own title/thumbnail endpoint (one request)
        val oe = try {
            app.get(
                "https://www.youtube.com/oembed?url=https://www.youtube.com/watch?v=$id&format=json",
                timeout = 5L
            ).parsedSafe<OEmbed>()
        } catch (e: Exception) {
            null
        }
        if (oe?.title != null) {
            return newMovieLoadResponse(oe.title, url, TvType.Movie, url) {
                this.posterUrl = oe.thumbnail_url ?: "https://i.ytimg.com/vi/$id/hqdefault.jpg"
            }
        }

        // Fallback: try the Piped servers, skipping the ones that failed
        var info: StreamInfo? = null
        for (api in ordered()) {
            info = try {
                app.get("$api/streams/$id", timeout = 5L).parsedSafe<StreamInfo>()
            } catch (e: Exception) {
                null
            }
            if (info?.title != null) {
                saveGood(api)
                break
            }
            markDead(api)
        }
        return newMovieLoadResponse(info?.title ?: "Video", url, TvType.Movie, url) {
            this.posterUrl = info?.thumbnailUrl ?: "https://i.ytimg.com/vi/$id/hqdefault.jpg"
            this.plot = info?.description
        }
    }

    override suspend fun loadLinks(
        data: String,
        isCasting: Boolean,
        subtitleCallback: (SubtitleFile) -> Unit,
        callback: (ExtractorLink) -> Unit
    ): Boolean {
        // First try CloudStream's built-in YouTube handling, skipping VP9/AV1/WebM
        var gotLink = false
        loadExtractor(data, subtitleCallback) { link ->
            val n = link.name.lowercase()
            val u = link.url.lowercase()
            val bad = n.contains("vp9") || n.contains("av1") ||
                u.contains("mime=video%2fwebm") || u.contains("mime=video/webm")
            if (!bad) {
                gotLink = true
                callback(link)
            }
        }
        // Also ask the Piped servers for streams, so there is always a backup source
        val id = data.substringAfter("v=")
        for (api in ordered()) {
            val info = try {
                app.get("$api/streams/$id", timeout = 5L).parsedSafe<StreamInfo>()
            } catch (e: Exception) {
                null
            }
            if (info == null) {
                markDead(api)
                continue
            }

            var found = false

            val hlsUrl = info.hls
            if (!hlsUrl.isNullOrBlank()) {
                callback(
                    newExtractorLink(name, "$name Piped HLS", hlsUrl, ExtractorLinkType.M3U8) {
                        this.quality = Qualities.Unknown.value
                    }
                )
                found = true
            }

            info.videoStreams.orEmpty()
                .filter {
                    it.videoOnly == false && !it.url.isNullOrBlank() &&
                        it.mimeType?.contains("webm") != true
                }
                .forEach { stream ->
                    val q = stream.quality?.filter { it.isDigit() }?.toIntOrNull()
                        ?: Qualities.Unknown.value
                    callback(
                        newExtractorLink(
                            name,
                            "$name Piped ${stream.quality ?: ""}",
                            stream.url!!,
                            ExtractorLinkType.VIDEO
                        ) {
                            this.quality = q
                        }
                    )
                    found = true
                }

            if (found) {
                saveGood(api)
                return true
            }
            markDead(api)
        }
        return gotLink
    }
}

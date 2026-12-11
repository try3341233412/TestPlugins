package com.example

import com.lagradost.cloudstream3.*
import com.lagradost.cloudstream3.utils.*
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

    private suspend fun getInstances(): List<String> {
        allInstances?.let { return it }
        val live = try {
            app.get("https://piped-instances.kavin.rocks")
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
        for (api in getInstances()) {
            val items = try {
                app.get("$api/search?q=$q&filter=videos")
                    .parsedSafe<SearchResult>()?.items
            } catch (e: Exception) {
                null
            }
            if (items.isNullOrEmpty()) continue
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
        var info: StreamInfo? = null
        for (api in getInstances()) {
            info = try {
                app.get("$api/streams/$id").parsedSafe<StreamInfo>()
            } catch (e: Exception) {
                null
            }
            if (info?.title != null) break
        }
        return newMovieLoadResponse(info?.title ?: "Video", url, TvType.Movie, url) {
            this.posterUrl = info?.thumbnailUrl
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
        if (gotLink) return true

        // Fallback: ask the Piped servers for the streams directly
        val id = data.substringAfter("v=")
        for (api in getInstances()) {
            val info = try {
                app.get("$api/streams/$id").parsedSafe<StreamInfo>()
            } catch (e: Exception) {
                null
            } ?: continue

            var found = false

            val hlsUrl = info.hls
            if (!hlsUrl.isNullOrBlank()) {
                callback(
                    newExtractorLink(name, "$name HLS", hlsUrl, ExtractorLinkType.M3U8) {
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
                            "$name ${stream.quality ?: ""}",
                            stream.url!!,
                            ExtractorLinkType.VIDEO
                        ) {
                            this.quality = q
                        }
                    )
                    found = true
                }

            if (found) return true
        }
        return false
    }
}

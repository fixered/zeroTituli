package it.zeroTituli

import com.fasterxml.jackson.annotation.JsonProperty
import com.lagradost.cloudstream3.Episode
import com.lagradost.cloudstream3.HomePageList
import com.lagradost.cloudstream3.HomePageResponse
import com.lagradost.cloudstream3.LoadResponse
import com.lagradost.cloudstream3.LoadResponse.Companion.addActors
import com.lagradost.cloudstream3.LoadResponse.Companion.addImdbId
import com.lagradost.cloudstream3.LoadResponse.Companion.addScore
import com.lagradost.cloudstream3.LoadResponse.Companion.addTMDbId
import com.lagradost.cloudstream3.LoadResponse.Companion.addTrailer
import com.lagradost.cloudstream3.MainAPI
import com.lagradost.cloudstream3.MainPageRequest
import com.lagradost.cloudstream3.SearchResponse
import com.lagradost.cloudstream3.SearchResponseList
import com.lagradost.cloudstream3.SubtitleFile
import com.lagradost.cloudstream3.TvType
import com.lagradost.cloudstream3.amap
import com.lagradost.cloudstream3.app
import com.lagradost.cloudstream3.mainPageOf
import com.lagradost.cloudstream3.newEpisode
import com.lagradost.cloudstream3.newHomePageResponse
import com.lagradost.cloudstream3.newMovieLoadResponse
import com.lagradost.cloudstream3.newMovieSearchResponse
import com.lagradost.cloudstream3.newSearchResponseList
import com.lagradost.cloudstream3.newTvSeriesLoadResponse
import com.lagradost.cloudstream3.newTvSeriesSearchResponse
import com.lagradost.cloudstream3.utils.AppUtils.parseJson
import com.lagradost.cloudstream3.utils.AppUtils.toJson
import com.lagradost.cloudstream3.utils.AppUtils.tryParseJson
import com.lagradost.cloudstream3.utils.ExtractorLink
import it.zeroTituli.shared.VixSrc
import it.zeroTituli.shared.VixSrcExtractor
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.concurrent.ConcurrentHashMap

/**
 * VixSrc (vixsrc.to).
 *
 * Il sito non ha un catalogo da sfogliare: è un player che si apre con l'id TMDb. Pubblica però
 * l'elenco degli id che ha (`/api/list/movie`, `/api/list/tv`), quindi schede, ricerca e home
 * vengono da TMDb e si mostrano solo i titoli che VixSrc ha davvero. Gli elenchi sono in ordine
 * di aggiunta, i più recenti in testa: da lì vengono le righe "Aggiunti di recente".
 */
class VixSrcProvider : MainAPI() {
    override var mainUrl = VixSrc.ROOT
    override var name = "VixSrc"
    override var lang = "it"
    override val hasMainPage = true
    override val hasQuickSearch = false
    override var supportedTypes = setOf(TvType.Movie, TvType.TvSeries)

    override val mainPage = mainPageOf(
        "recent/movie" to "Film aggiunti di recente",
        "recent/tv" to "Serie aggiunte di recente",
        "trending/movie/week" to "Film di tendenza",
        "trending/tv/week" to "Serie di tendenza",
        "movie/popular" to "Film popolari",
        "tv/popular" to "Serie popolari",
        "movie/top_rated" to "Film più votati",
        "tv/top_rated" to "Serie più votate",
    )

    // ============= HOME =============

    override suspend fun getMainPage(page: Int, request: MainPageRequest): HomePageResponse? {
        val items: List<SearchResponse>
        val hasNext: Boolean
        if (request.data.startsWith("recent/")) {
            val type = request.data.substringAfter('/')
            val ids = Catalog.ids(type)
            val slice = ids.drop((page - 1) * RECENT_PAGE).take(RECENT_PAGE)
            items = slice.amap { id -> details(type, id)?.toSearch(type) }.filterNotNull()
            hasNext = ids.size > page * RECENT_PAGE
        } else {
            val type = if (request.data.contains("movie")) "movie" else "tv"
            val result = tmdb<TmdbPage>(request.data, mapOf("page" to page.toString()))
            items = result?.results.orEmpty()
                .filter { Catalog.has(type, it.id) }
                .mapNotNull { it.toSearch(type) }
            hasNext = (result?.page ?: 0) < (result?.totalPages ?: 0)
        }
        if (items.isEmpty()) return null
        return newHomePageResponse(
            HomePageList(request.name, items, isHorizontalImages = false),
            hasNext = hasNext
        )
    }

    // ============= RICERCA =============

    override suspend fun search(query: String): List<SearchResponse> = search(query, 1).items

    override suspend fun search(query: String, page: Int): SearchResponseList {
        val result = tmdb<TmdbPage>(
            "search/multi",
            mapOf("query" to query, "page" to page.toString(), "include_adult" to "false")
        )
        val items = result?.results.orEmpty()
            .filter { it.mediaType == "movie" || it.mediaType == "tv" }
            .filter { Catalog.has(it.mediaType!!, it.id) }
            .mapNotNull { it.toSearch(it.mediaType!!) }
        return newSearchResponseList(items, hasNext = (result?.page ?: 0) < (result?.totalPages ?: 0))
    }

    // ============= SCHEDA =============

    override suspend fun load(url: String): LoadResponse? {
        // `https://vixsrc.to/movie/123` oppure `https://vixsrc.to/tv/123`.
        val parts = url.substringAfter("://").split('/').filter { it.isNotBlank() }
        val type = parts.getOrNull(1) ?: return null
        val id = parts.getOrNull(2)?.toIntOrNull() ?: return null
        val d = details(type, id, full = true) ?: return null

        val title = d.title ?: d.name ?: d.originalTitle ?: d.originalName ?: return null
        val year = (d.releaseDate ?: d.firstAirDate)?.take(4)?.toIntOrNull()
        val poster = image(d.posterPath, "w500")
        val backdrop = image(d.backdropPath, "w1280")
        val tags = d.genres?.mapNotNull { it.name }
        val actors = d.credits?.cast?.take(15)?.mapNotNull { it.name }
        val trailers = d.videos?.results.orEmpty()
            .filter { it.site == "YouTube" && it.type == "Trailer" && !it.key.isNullOrBlank() }
            .map { "https://www.youtube.com/watch?v=${it.key}" }
        val imdbId = d.imdbId ?: d.externalIds?.imdbId
        val recommendations = d.recommendations?.results.orEmpty()
            .filter { Catalog.has(it.mediaType ?: type, it.id) }
            .mapNotNull { it.toSearch(it.mediaType ?: type) }

        if (type == "tv") {
            val episodes = episodesOf(d)
            return newTvSeriesLoadResponse(title, url, TvType.TvSeries, episodes) {
                this.posterUrl = poster
                this.backgroundPosterUrl = backdrop
                this.year = year
                this.plot = d.overview
                this.tags = tags
                this.recommendations = recommendations
                addImdbId(imdbId)
                addTMDbId(id.toString())
                addActors(actors)
                addScore(d.voteAverage?.toString())
                if (trailers.isNotEmpty()) addTrailer(trailers)
            }
        }

        val data = LinkData("movie", id)
        return newMovieLoadResponse(title, url, TvType.Movie, dataUrl = data.toJson()) {
            this.posterUrl = poster
            this.backgroundPosterUrl = backdrop
            this.year = year
            this.plot = d.overview
            this.tags = tags
            this.duration = d.runtime
            this.recommendations = recommendations
            addImdbId(imdbId)
            addTMDbId(id.toString())
            addActors(actors)
            addScore(d.voteAverage?.toString())
            if (trailers.isNotEmpty()) addTrailer(trailers)
        }
    }

    /** Solo gli episodi già usciti: quelli annunciati su TMDb VixSrc non li ha ancora. */
    private suspend fun episodesOf(show: TmdbDetails): List<Episode> {
        val today = SimpleDateFormat("yyyy-MM-dd", Locale.US).format(Date())
        val seasons = show.seasons.orEmpty()
            .mapNotNull { it.seasonNumber }
            .filter { it > 0 }
        return seasons.amap { number ->
            val season = tmdb<TmdbSeason>("tv/${show.id}/season/$number") ?: return@amap emptyList<Episode>()
            season.episodes.orEmpty()
                .filter { ep -> ep.airDate != null && ep.airDate <= today }
                .mapNotNull { ep ->
                    val epNumber = ep.episodeNumber ?: return@mapNotNull null
                    newEpisode(LinkData("tv", show.id, number, epNumber).toJson()) {
                        this.name = ep.name
                        this.season = number
                        this.episode = epNumber
                        this.description = ep.overview
                        this.posterUrl = image(ep.stillPath, "w500")
                        this.runTime = ep.runtime
                    }
                }
        }.flatten()
    }

    // ============= FLUSSI =============

    override suspend fun loadLinks(
        data: String,
        isCasting: Boolean,
        subtitleCallback: (SubtitleFile) -> Unit,
        callback: (ExtractorLink) -> Unit
    ): Boolean {
        val link = tryParseJson<LinkData>(data) ?: return false
        val url = VixSrc.embedUrl(link.type, link.tmdbId, link.season, link.episode)
        var found = false
        VixSrcExtractor().getUrl(url, null, subtitleCallback) {
            found = true
            callback(it)
        }
        return found
    }

    // ============= TMDB =============

    private suspend inline fun <reified T : Any> tmdb(path: String, params: Map<String, String> = emptyMap()): T? =
        runCatching {
            val text = app.get(
                "$TMDB_API/$path",
                params = mapOf("api_key" to TMDB_KEY, "language" to "it-IT") + params
            ).text
            parseJson<T>(text)
        }.getOrNull()

    private suspend fun details(type: String, id: Int, full: Boolean = false): TmdbDetails? {
        val params = if (full) mapOf(
            "append_to_response" to "credits,videos,external_ids,recommendations",
            "include_video_language" to "it,en",
        ) else emptyMap()
        return tmdb<TmdbDetails>("$type/$id", params)
    }

    private fun TmdbItem.toSearch(type: String): SearchResponse? {
        val title = title ?: name ?: return null
        val url = "${VixSrc.ROOT}/$type/$id"
        val poster = image(posterPath, "w342")
        return if (type == "tv") {
            newTvSeriesSearchResponse(title, url, TvType.TvSeries) { posterUrl = poster }
        } else {
            newMovieSearchResponse(title, url, TvType.Movie) { posterUrl = poster }
        }
    }

    private fun TmdbDetails.toSearch(type: String): SearchResponse? {
        val title = title ?: name ?: return null
        val url = "${VixSrc.ROOT}/$type/$id"
        val poster = image(posterPath, "w342")
        return if (type == "tv") {
            newTvSeriesSearchResponse(title, url, TvType.TvSeries) { posterUrl = poster }
        } else {
            newMovieSearchResponse(title, url, TvType.Movie) { posterUrl = poster }
        }
    }

    private fun image(path: String?, size: String): String? =
        path?.takeIf { it.isNotBlank() }?.let { "https://image.tmdb.org/t/p/$size$it" }

    // ============= CATALOGO DI VIXSRC =============

    /**
     * Gli id che VixSrc ha davvero, scaricati una volta e tenuti in memoria per qualche ora (film
     * ~600 KB, serie ~200 KB). Se il download non riesce non si filtra niente: meglio una scheda
     * che poi non parte che una home vuota.
     */
    private object Catalog {
        private const val TTL_MS = 6L * 60 * 60 * 1000
        private val lists = ConcurrentHashMap<String, List<Int>>()
        private val sets = ConcurrentHashMap<String, Set<Int>>()
        private val loadedAt = ConcurrentHashMap<String, Long>()

        suspend fun ids(type: String): List<Int> {
            val at = loadedAt[type] ?: 0L
            if (lists[type] == null || System.currentTimeMillis() - at > TTL_MS) {
                val fetched = runCatching {
                    parseJson<List<VixListItem>>(
                        app.get("${VixSrc.ROOT}/api/list/$type/?lang=it", timeout = 30).text
                    ).mapNotNull { it.tmdbId }.distinct()
                }.getOrNull()
                if (!fetched.isNullOrEmpty()) {
                    lists[type] = fetched
                    sets[type] = fetched.toHashSet()
                    loadedAt[type] = System.currentTimeMillis()
                }
            }
            return lists[type].orEmpty()
        }

        suspend fun has(type: String, id: Int): Boolean {
            if (type != "movie" && type != "tv") return false
            if (sets[type] == null) ids(type)
            val set = sets[type] ?: return true
            return id in set
        }
    }

    companion object {
        private const val TMDB_API = "https://api.themoviedb.org/3"
        // La chiave pubblica inclusa nel sorgente di Cloudstream.
        private const val TMDB_KEY = "e6333b32409e02a4a6eba6fb7ff866bb"
        private const val RECENT_PAGE = 20
    }
}

data class LinkData(
    val type: String,
    val tmdbId: Int,
    val season: Int? = null,
    val episode: Int? = null,
)

data class VixListItem(
    @JsonProperty("tmdb_id") val tmdbId: Int? = null,
    @JsonProperty("imdb_id") val imdbId: String? = null,
)

data class TmdbPage(
    @JsonProperty("page") val page: Int? = null,
    @JsonProperty("total_pages") val totalPages: Int? = null,
    @JsonProperty("results") val results: List<TmdbItem>? = null,
)

data class TmdbItem(
    @JsonProperty("id") val id: Int = 0,
    @JsonProperty("media_type") val mediaType: String? = null,
    @JsonProperty("title") val title: String? = null,
    @JsonProperty("name") val name: String? = null,
    @JsonProperty("poster_path") val posterPath: String? = null,
)

data class TmdbDetails(
    @JsonProperty("id") val id: Int = 0,
    @JsonProperty("title") val title: String? = null,
    @JsonProperty("name") val name: String? = null,
    @JsonProperty("original_title") val originalTitle: String? = null,
    @JsonProperty("original_name") val originalName: String? = null,
    @JsonProperty("overview") val overview: String? = null,
    @JsonProperty("poster_path") val posterPath: String? = null,
    @JsonProperty("backdrop_path") val backdropPath: String? = null,
    @JsonProperty("release_date") val releaseDate: String? = null,
    @JsonProperty("first_air_date") val firstAirDate: String? = null,
    @JsonProperty("runtime") val runtime: Int? = null,
    @JsonProperty("vote_average") val voteAverage: Double? = null,
    @JsonProperty("imdb_id") val imdbId: String? = null,
    @JsonProperty("genres") val genres: List<TmdbGenre>? = null,
    @JsonProperty("seasons") val seasons: List<TmdbSeasonRef>? = null,
    @JsonProperty("credits") val credits: TmdbCredits? = null,
    @JsonProperty("videos") val videos: TmdbVideos? = null,
    @JsonProperty("external_ids") val externalIds: TmdbExternalIds? = null,
    @JsonProperty("recommendations") val recommendations: TmdbPage? = null,
)

data class TmdbGenre(@JsonProperty("name") val name: String? = null)

data class TmdbSeasonRef(@JsonProperty("season_number") val seasonNumber: Int? = null)

data class TmdbCredits(@JsonProperty("cast") val cast: List<TmdbCast>? = null)

data class TmdbCast(@JsonProperty("name") val name: String? = null)

data class TmdbVideos(@JsonProperty("results") val results: List<TmdbVideo>? = null)

data class TmdbVideo(
    @JsonProperty("key") val key: String? = null,
    @JsonProperty("site") val site: String? = null,
    @JsonProperty("type") val type: String? = null,
)

data class TmdbExternalIds(@JsonProperty("imdb_id") val imdbId: String? = null)

data class TmdbSeason(@JsonProperty("episodes") val episodes: List<TmdbEpisode>? = null)

data class TmdbEpisode(
    @JsonProperty("episode_number") val episodeNumber: Int? = null,
    @JsonProperty("name") val name: String? = null,
    @JsonProperty("overview") val overview: String? = null,
    @JsonProperty("air_date") val airDate: String? = null,
    @JsonProperty("still_path") val stillPath: String? = null,
    @JsonProperty("runtime") val runtime: Int? = null,
)

package it.zeroTituli.shared

import com.lagradost.cloudstream3.SubtitleFile
import com.lagradost.cloudstream3.app
import com.lagradost.cloudstream3.utils.ExtractorApi
import com.lagradost.cloudstream3.utils.ExtractorLink
import com.lagradost.cloudstream3.utils.ExtractorLinkType
import com.lagradost.cloudstream3.utils.newExtractorLink
import okhttp3.HttpUrl.Companion.toHttpUrl
import org.json.JSONObject

/**
 * Player di vixsrc.to: prende il titolo dall'id TMDb (o IMDb), indipendente da qualsiasi sito.
 * Lo usano sia il plugin VixSrc sia StreamingCommunity, come secondo player.
 *
 * Dal 2026 `vixsrc.to/movie/{id}` e `vixsrc.to/tv/{id}/{s}/{e}` sono una pagina Next.js vuota: il
 * player vero lo chiede il browser a `/api/movie/{id}` (o `/api/tv/{id}/{s}/{e}`), che risponde
 * `{"src": "/embed/<id>?token=...&expires=..."}`. È quella pagina, il solito player VixCloud, ad
 * avere `window.masterPlaylist`. Se l'API non risponde si prova comunque la pagina di partenza,
 * come si faceva prima.
 */
class VixSrcExtractor : ExtractorApi() {
    override val mainUrl = VixSrc.ROOT
    override val name = "VixSrc"
    override val requiresReferer = false

    override suspend fun getUrl(
        url: String,
        referer: String?,
        subtitleCallback: (SubtitleFile) -> Unit,
        callback: (ExtractorLink) -> Unit
    ) {
        val playlist = VixSrc.playlistUrl(url) ?: return
        callback(
            newExtractorLink(
                source = name,
                name = name,
                url = playlist,
                type = ExtractorLinkType.M3U8
            ) {
                this.referer = "${VixSrc.ROOT}/"
                this.headers = mapOf("User-Agent" to VixSrc.UA)
            }
        )
    }
}

internal object VixSrc {

    const val ROOT = "https://vixsrc.to"
    const val UA =
        "Mozilla/5.0 (Windows NT 10.0; Win64; x64; rv:131.0) Gecko/20100101 Firefox/133.0"

    /** Indirizzo del player: `lang=it` fa scegliere al sito l'audio italiano quando c'è. */
    fun embedUrl(type: String, tmdbId: Int, season: Int? = null, episode: Int? = null): String =
        if (type == "movie") "$ROOT/movie/$tmdbId?lang=it"
        else "$ROOT/tv/$tmdbId/${season ?: 1}/${episode ?: 1}?lang=it"

    suspend fun playlistUrl(pageUrl: String): String? {
        val playerUrl = playerUrl(pageUrl) ?: pageUrl
        val script = script(playerUrl, referer = pageUrl) ?: return null
        val master = script.optJSONObject("masterPlaylist") ?: return null
        val params = master.optJSONObject("params")
        val token = params?.optString("token").orEmpty()
        val expires = params?.optString("expires").orEmpty()
        val playlist = master.optString("url").takeIf { it.isNotBlank() } ?: return null

        val query = "token=$token&expires=$expires"
        var result = if ("?b" in playlist) {
            "${playlist.replace("?b:1", "?b=1")}&$query"
        } else {
            "$playlist?$query"
        }
        if (script.optBoolean("canPlayFHD")) result += "&h=1"
        return result
    }

    /** `/movie/1` → `/api/movie/1`, stessa query: risponde con l'indirizzo del player vero. */
    private suspend fun playerUrl(pageUrl: String): String? = runCatching {
        val page = pageUrl.toHttpUrl()
        val segments = page.pathSegments.filter { it.isNotBlank() }
        if (segments.firstOrNull() !in setOf("movie", "tv")) return null
        val api = page.newBuilder().encodedPath("/api/" + segments.joinToString("/")).build()
        val body = app.get(
            api.toString(),
            headers = mapOf(
                "User-Agent" to UA,
                "Accept" to "application/json, text/plain, */*",
                "Referer" to pageUrl,
            )
        ).text
        val src = JSONObject(body).optString("src").takeIf { it.isNotBlank() } ?: return null
        if (src.startsWith("http")) src else "${page.scheme}://${page.host}$src"
    }.getOrNull()

    private suspend fun script(url: String, referer: String): JSONObject? = runCatching {
        val headers = mapOf(
            "Accept" to "*/*",
            "Referer" to referer,
            "Sec-Fetch-Dest" to "iframe",
            "Sec-Fetch-Mode" to "navigate",
            "Sec-Fetch-Site" to "same-origin",
            "User-Agent" to UA,
        )
        val page = app.get(url, headers = headers).document
        val script = page.select("script")
            .find { it.data().contains("masterPlaylist") }
            ?.data()?.replace("\n", "\t")
            ?: return null
        JSONObject(VixScript.toJson(script))
    }.getOrNull()
}

/**
 * Le assegnazioni `window.x = {...}` del player sono JavaScript, non JSON: chiavi senza virgolette,
 * apici singoli e virgole di troppo. Qui vengono rimesse in riga per poterle leggere.
 */
internal object VixScript {

    private val assignment = Regex("""window\.(\w+)\s*=""")

    fun toJson(script: String): String {
        val values = assignment.split(script).drop(1)
        val keys = assignment.findAll(script).map { it.groupValues[1] }.toList()
        val entries = keys.zip(values).map { (key, value) ->
            val cleaned = value
                .replace(";", "")
                .replace(Regex("""(\{|\[|,)\s*(\w+)\s*:"""), "$1 \"$2\":")
                .replace(Regex(""",(\s*[}\]])"""), "$1")
                .trim()
            "\"$key\": $cleaned"
        }
        return "{\n${entries.joinToString(",\n")}\n}".replace("'", "\"")
    }
}

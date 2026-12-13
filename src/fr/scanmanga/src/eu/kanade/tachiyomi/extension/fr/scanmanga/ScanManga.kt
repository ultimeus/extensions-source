package eu.kanade.tachiyomi.extension.fr.scanmanga

import android.content.ComponentName
import android.content.Intent
import android.util.Base64
import eu.kanade.tachiyomi.source.model.Filter
import eu.kanade.tachiyomi.source.model.FilterList
import keiyoushi.annotation.Source
import keiyoushi.network.Fetch
import keiyoushi.network.get
import keiyoushi.source.KeiSource
import keiyoushi.source.model.MangasPage
import keiyoushi.source.model.Page
import keiyoushi.source.model.SChapter
import keiyoushi.source.model.SManga
import keiyoushi.source.model.SMangaUpdate
import keiyoushi.utils.applicationContext
import keiyoushi.utils.asJsoup
import keiyoushi.utils.inflate
import keiyoushi.utils.ownTextOrNull
import keiyoushi.utils.parseAs
import keiyoushi.utils.runWebView
import keiyoushi.utils.toJsonString
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.serialization.SerializationException
import kotlinx.serialization.json.JsonElement
import okhttp3.Headers
import okhttp3.HttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import okhttp3.Interceptor
import okhttp3.MediaType.Companion.toMediaTypeOrNull
import okhttp3.OkHttpClient
import okhttp3.Request
import org.jsoup.Jsoup
import org.jsoup.nodes.Document
import java.io.IOException
import kotlin.time.Duration.Companion.seconds
import kotlin.time.TimeSource

@Source
abstract class ScanManga : KeiSource() {
    private val domain get() = baseUrl.toHttpUrl().topPrivateDomain()!!
    private val baseImageUrl get() = "https://static.$domain/img/manga"
    private val baseSearchUrl get() = "https://bqj.$domain/search/quick.json"

    private val stripEmptyXRequestedWith = Interceptor { chain ->
        val request = chain.request()
        val header = request.header("X-Requested-With")
        if (header != null && header.isEmpty()) {
            chain.proceed(request.newBuilder().removeHeader("X-Requested-With").build())
        } else {
            chain.proceed(request)
        }
    }

    // A refused page image redirects to a valid placeholder PNG, which would otherwise be shown and downloaded as the page
    private val rejectPlaceholder = Interceptor { chain ->
        chain.proceed(chain.request()).also {
            if ("/lelsec" in it.request.url.encodedPath) it.use { throw IOException("Le site a refusé l'image de cette page.") }
        }
    }

    override fun OkHttpClient.Builder.configureClient(): OkHttpClient.Builder = addNetworkInterceptor(stripEmptyXRequestedWith)
        .addInterceptor(rejectPlaceholder)

    override fun Headers.Builder.configureHeaders(): Headers.Builder = add("accept-language", "fr-FR,fr;q=0.9,en-US;q=0.8,en;q=0.7")
        .add("X-Requested-With", "")

    // Popular
    override suspend fun getPopularMangaList(page: Int): MangasPage = getRanking(rankings.first().second)

    private suspend fun getRanking(path: String): MangasPage {
        val document = client.get("$baseUrl/$path", Fetch.DOCUMENT).asJsoup()
        return browseList(document, "#carouselTOPContainer div.top, #liste_series .series-card", "a.atop, a[href]:has(img[alt])")
    }

    // Latest
    override suspend fun getLatestMangaList(page: Int): MangasPage {
        val document = client.get(baseUrl, Fetch.DOCUMENT).asJsoup()
        return browseList(document, "#content_news .publi, #content_news .listing", "a.l_manga, a.nom_manga")
    }

    private fun browseList(document: Document, rowSelector: String, linkSelector: String): MangasPage {
        val mangas = document.select(rowSelector).mapNotNull { row ->
            val link = row.selectFirst(linkSelector) ?: return@mapNotNull null
            val cover = row.selectFirst("img")
            val titleText = link.selectFirst("img[alt]")?.attr("alt")?.takeIf { it.isNotBlank() } ?: link.text()
            val href = link.absUrl("href")
            if (titleText.isBlank() || href.isBlank()) return@mapNotNull null
            SManga.create().apply {
                title = titleText
                setUrlWithoutDomain(href)
                thumbnailUrl = cover?.let { it.absUrl("data-original").ifBlank { it.absUrl("src") } }
            }
        }.distinctBy { it.url }
        return MangasPage(mangas, false)
    }

    private class RankingFilter : Filter.Select<String>("Classement", rankings.map { it.first }.toTypedArray())

    override fun getFilterList(data: JsonElement?): FilterList = FilterList(RankingFilter())

    // Search
    override suspend fun getMangaByUrl(url: HttpUrl): SManga? {
        if (url.topPrivateDomain() != domain || !MANGA_PATH_REGEX.matches(url.encodedPath)) return null

        return mangaDetailsParse(client.get(baseUrl + url.encodedPath, Fetch.DOCUMENT).asJsoup()).apply {
            this.url = url.encodedPath
        }
    }

    override suspend fun getSearchMangaList(page: Int, query: String, filters: FilterList): MangasPage {
        val ranking = filters.filterIsInstance<RankingFilter>().firstOrNull()?.state ?: 0
        if (ranking != 0 || query.isBlank()) {
            val result = getRanking(rankings.getOrElse(ranking) { rankings.first() }.second)
            return if (query.isBlank()) result else MangasPage(result.mangas.filter { it.title.contains(query.trim(), ignoreCase = true) }, false)
        }

        val url = baseSearchUrl.toHttpUrl().newBuilder()
            .addQueryParameter("term", query)
            .build()

        val searchHeaders = headers.newBuilder()
            .add("Content-type", "application/json; charset=UTF-8")
            .build()

        // No results come back as `[]` instead of an object
        val mangas = client.get(url, searchHeaders, Fetch.XHR).parseAs<MangaSearchDto> { if (it == "[]") """{"title":null}""" else it }
            .title?.map {
                SManga.create().apply {
                    title = it.nomMatch
                    setUrlWithoutDomain(it.url)
                    thumbnailUrl = "$baseImageUrl/${it.image}"
                }
            }.orEmpty()

        return MangasPage(mangas, false)
    }

    // Details + chapters (same page)
    override suspend fun getMangaUpdate(
        manga: SManga,
        chapters: List<SChapter>,
        fetchDetails: Boolean,
        fetchChapters: Boolean,
    ): SMangaUpdate {
        val document = client.get(getMangaUrl(manga), Fetch.DOCUMENT).asJsoup()
        // chapterListParse throws for licensed series; don't let that break a details-only refresh
        return SMangaUpdate(
            mangaDetailsParse(document),
            if (fetchChapters) chapterListParse(document) else chapters,
        )
    }

    private fun mangaDetailsParse(document: Document): SManga = SManga.create().apply {
        title = document.selectFirst("meta[itemprop=name]")!!.attr("content")
        // The itemprop div only holds the "Auteur/Artiste" label
        author = document.selectFirst("div[itemprop=author]")?.parent()?.ownTextOrNull()
        description = document.selectFirst("div.titres_desc[itemprop=description]")?.text()
        genre = document.selectFirst("span[itemprop=genre]")?.let { demo ->
            (listOf(demo.text()) + demo.parent()?.ownText().orEmpty().split(","))
                .map { it.trim() }
                .filter { it.isNotEmpty() }
                .joinToString()
        }

        val statutText = document.selectFirst("div.titres_souspart:has(div:containsOwn(Statut))")?.ownText()?.lowercase().orEmpty()
        status = when {
            "en cours" in statutText -> SManga.Status.ONGOING
            "terminé" in statutText -> SManga.Status.COMPLETED
            else -> SManga.Status.UNKNOWN
        }

        thumbnailUrl = document.selectFirst("meta[itemprop=image]")?.absUrl("content")
    }

    private fun chapterListParse(document: Document): List<SChapter> {
        // Licensed series also list chapters hosted by external publishers (izneo, mangaplus, ono.live).
        val chapters = document.select("div.chapt_m:has(td.publimg a[href*=/lecture-en-ligne/])").map { element ->
            val linkEl = element.selectFirst("td.publimg span.i a")!!
            val titleEl = element.selectFirst("td.publititle")

            val chapterName = linkEl.text()
            val extraTitle = titleEl?.text()

            SChapter.create().apply {
                name = if (!extraTitle.isNullOrEmpty()) "$chapterName - $extraTitle" else chapterName
                setUrlWithoutDomain(linkEl.absUrl("href"))
            }
        }

        if (chapters.isEmpty()) {
            val desktopLinks = document.select("li.chapitre .chapitre_nom a[href*=/lecture-en-ligne/]")
            if (desktopLinks.isNotEmpty()) {
                return desktopLinks.map { link ->
                    SChapter.create().apply {
                        name = link.text()
                        setUrlWithoutDomain(link.absUrl("href"))
                    }
                }
            }
        }

        if (chapters.isEmpty() && document.selectFirst("div.chapt_m") != null) {
            val platforms = document.select("a[href*=/plateforme-]").map { it.text() }.distinct()
                .ifEmpty { listOf("le site de l'éditeur") }
                .joinToString()
            throw Exception("Licencié : chapitres disponibles uniquement sur $platforms")
        }

        return chapters
    }

    // Pages
    private val responseHostPattern = Regex("[a-zA-Z0-9.-]{1,253}")

    private fun decodeReaderBody(data: String, idc: Int): String {
        val inflated = String(Base64.decode(data, Base64.NO_WRAP or Base64.NO_PADDING).inflate())

        // Remove trailing hex string and reverse
        val reversed = inflated.removeSuffix(idc.toString(16)).reversed()

        return String(Base64.decode(reversed, Base64.DEFAULT))
    }

    override suspend fun getPageList(chapter: SChapter): List<Page> {
        val chapterUrl = getChapterUrl(chapter)
        val chapterId = chapterUrl.substringAfterLast('_').substringBefore('.').toInt()
        val lelCall = captureLelCall(chapterUrl, chapterId)
            ?: throw Exception("Challenge Cloudflare. Résolvez-le dans la WebView, fermez-la et réessayez.")

        var originalFailure = "no readable response (fetch rejected)"
        val originalPayload = lelCall.reply?.let { reply ->
            try {
                readReaderPayload(reply, chapterId)
            } catch (e: IOException) {
                originalFailure = e.message.orEmpty()
                null
            }
        }
        val payload = originalPayload ?: try {
            readReaderPayload(sendLelCall(lelCall), chapterId)
        } catch (e: IOException) {
            throw IOException("Reader retry: ${e.message} Original request: $originalFailure")
        }
        return payload.generateImageUrls().map { Page(it.first, url = chapterUrl, imageUrl = it.second) }
    }

    private fun readReaderPayload(reply: LelReply, chapterId: Int): UrlPayload {
        val contentType = reply.contentType?.toMediaTypeOrNull()?.let { "${it.type}/${it.subtype}" }
        val host = reply.finalHost?.takeIf(responseHostPattern::matches)
        val status = reply.status.takeIf { it != 0 }?.toString() ?: "unavailable"
        val mitigation = when (reply.cloudflareChallenge) {
            true -> "challenge"
            false -> "absent"
            null -> "unknown"
        }
        val diagnostics = "chapter=$chapterId, HTTP $status, content-type=${contentType ?: "unknown"}, " +
            "final-host=${host ?: "unknown"}, cf-mitigated=$mitigation, " +
            "redirected=${reply.redirected}, same-path=${reply.samePath}"

        val failure = when {
            reply.cloudflareChallenge == true -> "Cloudflare challenge"
            reply.status == 0 -> "Reader request failed without an HTTP response"
            reply.status != 200 -> "Reader request rejected"
            else -> null
        }
        if (failure != null) throw IOException("Scan-Manga: $failure ($diagnostics).")

        // The API can label its encoded response text/html. Check the content at both stages.
        val body = reply.body.trim { it.isWhitespace() || it == '\uFEFF' }
        if (body.startsWith('<')) throw readerHtmlError(body, "response", diagnostics)
        val decoded = try {
            if (body.startsWith('{')) body else decodeReaderBody(body, chapterId).trimStart { it.isWhitespace() || it == '\uFEFF' }
        } catch (_: Exception) {
            throw IOException("Scan-Manga: unreadable encoding ($diagnostics, length=${body.length}).")
        }
        if (decoded.startsWith('<')) throw readerHtmlError(decoded, "decoded response", diagnostics)

        return try {
            decoded.parseAs<UrlPayload>()
        } catch (_: SerializationException) {
            // Serialization exceptions can include a fragment of the response body.
            throw IOException("Scan-Manga: invalid reader payload ($diagnostics).")
        }
    }

    private fun readerHtmlError(body: String, stage: String, diagnostics: String): IOException {
        val document = Jsoup.parse(body.take(32768))
        val label = document.title().ifBlank { document.selectFirst("h1, h2")?.text().orEmpty() }
        val title = label.takeIf { it.matches(Regex("""[\p{L}\d '’!:|.,–-]{1,80}""")) }
            ?.replace(Regex("""[\d.]{5,}|[\w-]{20,}"""), "[redacted]")
        return IOException("Scan-Manga: HTML in $stage ($diagnostics, html=${classifyReaderHtml(body)}, title=${title ?: "unknown"}, length=${body.length}).")
    }

    private fun classifyReaderHtml(body: String): String {
        val head = body.take(32768)
        return when {
            head.contains("window._cf_chl_opt") || head.contains("cf-challenge-running") -> "cloudflare-challenge"
            head.contains("cf-error-details") || head.contains("Cloudflare Ray ID", ignoreCase = true) -> "cloudflare-error"
            head.contains("http-equiv=\"refresh\"", ignoreCase = true) -> "meta-refresh"
            head.contains("lel_head.js") || head.contains("/js/lel.js") -> "scan-manga-reader-page"
            head.contains("scan-manga", ignoreCase = true) -> "scan-manga-html"
            else -> "other-html"
        }
    }

    // The image host answers with a placeholder unless the Referer is the chapter page in full, as the reader sends it.
    // Page lists cached before this have no url.
    override fun getImageRequest(page: Page): Request = super.getImageRequest(page).run {
        if (page.url.isEmpty()) this else newBuilder().header("Referer", page.url).build()
    }

    // The site answers app WebViews with a fake 404 on every request carrying their default value
    private val siteOrigins get() = setOf("https://*.$domain")

    private val webViewMutex = Mutex()

    // A download queue fails its chapters within moments, which would otherwise load and show the challenge for each
    private var challengeRetryAt = TimeSource.Monotonic.markNow()

    /** Null while the user has to solve a challenge. */
    private suspend fun captureLelCall(chapterUrl: String, chapterId: Int): LelCall? = webViewMutex.withLock {
        if (challengeRetryAt.hasNotPassedNow()) return@withLock null

        val lelCall = readLelCall(chapterUrl, chapterId)
        if (lelCall == null) {
            challengeRetryAt = TimeSource.Monotonic.markNow() + 3.seconds
            openChallengeWebView(chapterUrl)
        }
        lelCall
    }

    /**
     * Cloudflare only accepts the reader's cf_clearance from a WebView, so the site's own reader runs in a hidden one
     * and the lel reply is read in place. The original request is kept for WebViews where CORS blocks the reply.
     */
    private suspend fun readLelCall(chapterUrl: String, chapterId: Int): LelCall? {
        val bridge = List(16) { ('a'..'z').random() }.joinToString("")

        return runWebView<LelCall?>(45.seconds) {
            userAgent = headers["User-Agent"]!!
            blockImages = true
            if (System.getProperty("java.vm.name") == "Dalvik") {
                // CEF has no Android app header. Its override would erase the site's own XMLHttpRequest header.
                setOriginMatchedHeader("X-Requested-With", "", siteOrigins)
            }
            webMessageBridge(bridge, siteOrigins) { message ->
                val lelCall = message.parseAs<LelCall>()
                // Third-party scripts share this page and can call the hook too
                if (lelCall.url.toHttpUrlOrNull()?.topPrivateDomain() == domain) resolve(lelCall)
            }
            injectAtDocumentStart(lelHook(bridge, chapterId), siteOrigins)
            onReceivedError { request, error ->
                if (request.isForMainFrame) reject(Exception(error.description.toString()))
            }
            poll {
                // On mature titles the reader only starts once this warning is accepted
                evaluateJs("""[...document.querySelectorAll(".oui-avertissement-btn")].find((button) => button.offsetParent)?.click()""")
                // "challenge", or the page's HTTP status once it has loaded: a challenge page is a 403 too
                evaluateJs("""window._cf_chl_opt ? "challenge" : document.readyState == "complete" && performance.getEntriesByType("navigation")[0].responseStatus""") {
                    if (it == "\"challenge\"") resolve(null)
                    if ((it.toIntOrNull() ?: 0) >= 400) reject(Exception("Le site a répondu HTTP $it pour ce chapitre."))
                }
            }
            loadUrl(chapterUrl)
        }
    }

    private fun lelHook(bridge: String, chapterId: Int) = """
        (function () {
            const original = window.fetch;
            window.fetch = function (input, init) {
                if (!String(input.url || input).includes("/lel/$chapterId.json")) return original.call(this, input, init);
                const request = new Request(input instanceof Request ? input.clone() : input, init);
                const result = original.call(this, input, init);
                const reply = result.then(
                    (response) => ($readLelResponseJs)(response.clone(), request.url),
                ).catch(() => null);
                Promise.all([request.text(), reply]).then(([body, reply]) => {
                    window.$bridge.postMessage(JSON.stringify({ url: request.url, headers: Object.fromEntries(request.headers), body, reply }));
                });
                return result;
            };
        })();
    """.trimIndent()

    /**
     * Sends the captured call from a page on the API's origin, where it needs no CORS preflight. The API refuses the call
     * from the app (HTTP 500, empty body) and the preflight from the chapter page, which WebView sends with its own
     * X-Requested-With. The call itself needs `X-Requested-With: XMLHttpRequest`: any other value gets a 404.
     */
    private suspend fun sendLelCall(lelCall: LelCall): LelReply {
        val bridge = List(16) { ('a'..'z').random() }.joinToString("")
        val apiOrigin = lelCall.url.toHttpUrl().run { "$scheme://$host" }

        return runWebView(30.seconds) {
            userAgent = headers["User-Agent"]!!
            webMessageBridge(bridge, setOf(apiOrigin)) { message ->
                try {
                    resolve(message.parseAs<LelReply>())
                } catch (_: SerializationException) {
                    reject(IOException("Scan-Manga: invalid reader response from WebView."))
                }
            }
            // The API answers HTTP 500 to calls carrying cookies
            onPageFinished {
                evaluateJs(
                    """
                    ((call) => fetch(call.url, { method: "POST", headers: { ...call.headers, "X-Requested-With": "XMLHttpRequest" }, body: call.body, credentials: "omit" })
                        .then((response) => ($readLelResponseJs)(response, call.url))
                        .catch(() => ({ status: 0, body: "" }))
                        .then((reply) => window.$bridge.postMessage(JSON.stringify(reply))))(${lelCall.toJsonString()})
                    """.trimIndent(),
                )
            }
            // Any page works, the root is a bare 403
            loadUrl("$apiOrigin/")
        }
    }

    private val readLelResponseJs = """
        async (response, requestUrl) => ({
            status: response.status,
            contentType: response.headers.get("content-type"),
            finalHost: response.url ? new URL(response.url).hostname : null,
            redirected: response.redirected,
            samePath: response.url ? new URL(response.url).pathname === new URL(requestUrl).pathname : null,
            cloudflareChallenge: response.headers.get("cf-mitigated") === "challenge",
            body: await response.text(),
        })
    """.trimIndent()

    private fun openChallengeWebView(chapterUrl: String) {
        val intent = Intent().apply {
            component = ComponentName(applicationContext, "eu.kanade.tachiyomi.ui.webview.WebViewActivity")
            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_SINGLE_TOP)
            putExtra("url_key", chapterUrl)
            putExtra("source_key", id)
        }
        // Apps without this activity (Suwayomi etc.) still get the error message
        runCatching { applicationContext.startActivity(intent) }
    }

    // The reader downloads pages with fetch(); the image host blocks requests sent as images
    override val imageFetch get() = Fetch.XHR

    companion object {
        private val rankings = listOf(
            "Tout" to "TOP-Manga-Webtoon-47.html",
            "BD" to "TOP-BD-7.html",
            "Novel" to "TOP-Novel.html",
            "One Shot" to "TOP-One-Shot-3.html",
            "Webcomic" to "TOP-Webcomics-14.html",
            "Shonen" to "TOP-Shonen-56.html",
            "Seinen" to "TOP-Seinen-13.html",
            "Ecchi" to "TOP-Ecchi-11.html",
            "Isekai" to "TOP-Isekai-58.html",
            "Shojo" to "TOP-Shojo-40.html",
            "Josei" to "TOP-Josei-28.html",
            "Shonen-Ai" to "TOP-Shonen-Ai-8.html",
            "Shojo-Ai" to "TOP-Shojo-Ai-3.html",
            "Yuri" to "TOP-Yuri-34.html",
            "Yaoi" to "TOP-Yaoi-111.html",
            "Adulte" to "TOP-Adulte-58.html",
            "Licencié" to "TOP-Licencie-37.html",
        )

        private val MANGA_PATH_REGEX = Regex("""/\d+(?:-\d+)?/[^/]+\.html""")
    }
}

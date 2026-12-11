package eu.kanade.tachiyomi.extension.es.manhwashot

import android.util.Log
import eu.kanade.tachiyomi.source.model.FilterList
import eu.kanade.tachiyomi.source.model.MangasPage
import eu.kanade.tachiyomi.source.model.Page
import eu.kanade.tachiyomi.source.model.SChapter
import eu.kanade.tachiyomi.source.model.SManga
import eu.kanade.tachiyomi.source.model.SMangaUpdate
import keiyoushi.annotation.Source
import keiyoushi.network.Fetch
import keiyoushi.network.fetch
import keiyoushi.network.get
import keiyoushi.network.rateLimit
import keiyoushi.source.KeiSource
import keiyoushi.utils.asJsoup
import keiyoushi.utils.decodeHex
import keiyoushi.utils.firstInstanceOrNull
import keiyoushi.utils.get
import keiyoushi.utils.intOrNull
import keiyoushi.utils.parseAs
import keiyoushi.utils.stringOrNull
import keiyoushi.utils.toJsonRequestBody
import keiyoushi.utils.xor
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import okhttp3.CacheControl
import okhttp3.HttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import okhttp3.Interceptor
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.Response
import org.jsoup.nodes.Document
import java.io.IOException
import java.io.InterruptedIOException
import java.util.concurrent.ConcurrentHashMap

@Source
abstract class ManhwaShot : KeiSource() {

    private val chapterSessions = ConcurrentHashMap<String, ChapterPgSession>()
    private val resolvedSlugs = ConcurrentHashMap<String, String>()

    @Volatile
    private var sendCookiesOnPgImages = false

    // Limita las peticiones al CDN de imágenes para evitar descargas cortadas a medias
    override fun OkHttpClient.Builder.configureClient(): OkHttpClient.Builder = this
        .addInterceptor(::interceptProtectedImage)
        .addNetworkInterceptor { chain ->
            val req = chain.request()
            if (req.tag(OmitCookiesTag::class.java) != null) {
                chain.proceed(req.newBuilder().removeHeader("Cookie").build())
            } else {
                chain.proceed(req)
            }
        }
        .rateLimit(permits = 2) { url ->
            url.host == "img.manhwashot.lat" || isProtectedImageUrl(url)
        }

    private fun Response.toDocument(): Document = use {
        if (it.code == 401 || it.code == 403) {
            logCookiesForDebug("HTTP ${it.code} en ${it.request.url}")
            throw IOException(LOGIN_REQUIRED_MESSAGE)
        }
        if (!it.isSuccessful) {
            throw IOException("HTTP ${it.code} al cargar ${it.request.url}")
        }
        it.asJsoup()
    }

    private suspend fun fetchDocument(
        url: HttpUrl,
        cacheControl: CacheControl? = null,
    ): Document {
        val response = if (cacheControl != null) {
            client.get(url, Fetch.DOCUMENT, cacheControl, ensureSuccess = false)
        } else {
            client.get(url, Fetch.DOCUMENT, ensureSuccess = false)
        }
        return response.toDocument()
    }

    private inline fun <reified T> extractInitialData(
        document: Document,
        url: HttpUrl,
    ): T {
        val script = document.selectFirst("script#initial-data")
            ?: throw IOException(buildUnexpectedResponseMessage(document, url, "falta #initial-data"))
        val raw = script.data().trim()
        if (raw.isEmpty()) {
            throw IOException(buildUnexpectedResponseMessage(document, url, "#initial-data vacío"))
        }
        return try {
            raw.parseAs<T>()
        } catch (e: Exception) {
            val preview = raw.replace(WHITESPACE_REGEX, " ").take(200)
            throw IOException(
                "Error al parsear #initial-data en $url (${e.message ?: e::class.simpleName}): $preview",
                e,
            )
        }
    }

    private fun buildUnexpectedResponseMessage(document: Document, url: HttpUrl, reason: String): String {
        val html = document.html()
        val title = document.title().trim()
        val bodyText = (document.selectFirst("main") ?: document.body()).text().trim()
        val preview = bodyText.ifEmpty {
            html.replace(WHITESPACE_REGEX, " ").take(220)
        }.take(220)
        return "Respuesta inesperada (${html.length} bytes, $reason, título='$title') en $url: $preview"
    }

    private fun ensureNotErrorPage(page: String, error: JsonElement?, url: HttpUrl) {
        if (page != "error") return
        val errorObj = error as? JsonObject
        val code = errorObj?.get("code")?.intOrNull
        val message = errorObj?.get("message")?.stringOrNull
        val detail = listOfNotNull(code?.let { "HTTP $it" }, message).joinToString(" - ").ifEmpty { "página de error" }
        throw IOException("Error del sitio en $url: $detail")
    }

    override suspend fun getPopularManga(page: Int): MangasPage = fetchRanking(period = "all")

    private suspend fun fetchRanking(period: String, section: String = ""): MangasPage {
        val data = if (section in RANKING_SECTIONS) {
            val url = "$baseUrl/api/ranking/".toHttpUrl().newBuilder()
                .addQueryParameter("cat", section)
                .build()
            client.get(url, Fetch.XHR, ensureSuccess = false).use { response ->
                if (response.code == 401 || response.code == 403) {
                    logCookiesForDebug("HTTP ${response.code} en $url")
                    throw IOException(LOGIN_REQUIRED_MESSAGE)
                }
                if (!response.isSuccessful) {
                    throw IOException("HTTP ${response.code} al cargar $url")
                }
                response.parseAs<RankingPageDto>()
            }
        } else {
            val url = "$baseUrl/ranking/".toHttpUrl()
            val document = fetchDocument(url)
            extractInitialData<RankingPageDto>(document, url).also {
                ensureNotErrorPage(it.page, it.error, url)
            }
        }

        val items = when (period) {
            "week" -> data.week
            "month" -> data.month
            else -> data.all.ifEmpty { data.month }.ifEmpty { data.week }
        }
        return MangasPage(items.map { it.toSManga(baseUrl) }, hasNextPage = false)
    }

    override suspend fun getLatestUpdates(page: Int): MangasPage {
        val path = if (page <= 1) "/ultimas-actualizaciones/" else "/ultimas-actualizaciones/page/$page/"
        val url = (baseUrl + path).toHttpUrl()
        val document = fetchDocument(url)
        val data = extractInitialData<PaginatedListPageDto>(document, url)
        ensureNotErrorPage(data.page, data.error, url)

        return MangasPage(data.items.map { it.toSManga(baseUrl) }, hasNextPage = data.n < data.pages)
    }

    override suspend fun getSearchMangaList(page: Int, query: String, filters: FilterList): MangasPage {
        val ranking = filters.firstInstanceOrNull<RankingFilter>()?.toUriPart().orEmpty()
        val section = filters.firstInstanceOrNull<SectionFilter>()?.toUriPart().orEmpty()
        val genre = filters.firstInstanceOrNull<GenreFilter>()?.toUriPart().orEmpty()
        val status = filters.firstInstanceOrNull<StatusFilter>()?.toUriPart().orEmpty()
        val type = filters.firstInstanceOrNull<TypeFilter>()?.toUriPart().orEmpty()
        val sort = filters.firstInstanceOrNull<SortFilter>()?.toUriPart().orEmpty()
        val trimmedQuery = query.trim().ifEmpty { null }

        if (ranking.isNotEmpty() && trimmedQuery == null) {
            return fetchRanking(period = ranking, section = section)
        }

        val base = if (section.isEmpty()) "/explorar" else "/explorar/$section"
        val path = if (page <= 1) "$base/" else "$base/page/$page/"
        val url = (baseUrl + path).toHttpUrl().newBuilder().apply {
            if (trimmedQuery != null) addQueryParameter("q", trimmedQuery)
            if (genre.isNotEmpty()) addQueryParameter("genero", genre)
            if (status.isNotEmpty()) addQueryParameter("estado", status)
            if (type.isNotEmpty()) addQueryParameter("type", type)
            if (sort.isNotEmpty()) addQueryParameter("sort", sort)
        }.build()

        var document = fetchDocument(url)
        if (document.selectFirst("script#initial-data") == null) {
            val retryUrl = url.newBuilder().addQueryParameter("_", System.currentTimeMillis().toString()).build()
            document = fetchDocument(retryUrl)
        }

        val data = extractInitialData<PaginatedListPageDto>(document, url)
        ensureNotErrorPage(data.page, data.error, url)

        return MangasPage(data.items.map { it.toSManga(baseUrl) }, hasNextPage = data.n < data.pages)
    }

    override fun getMangaUrl(manga: SManga): String {
        val resolvedSlug = resolvedSlugs[manga.url]
        return if (resolvedSlug != null) "$baseUrl/manga/$resolvedSlug/" else baseUrl + manga.url
    }

    override suspend fun getMangaByUrl(url: HttpUrl): SManga? {
        if (url.host != baseUrl.toHttpUrl().host) return null
        val slug = extractMangaSlug(url) ?: return null
        val seriesUrl = "$baseUrl/manga/$slug/".toHttpUrl()
        val document = fetchDocument(seriesUrl)
        val data = extractInitialData<SeriesPageDto>(document, seriesUrl)
        ensureNotErrorPage(data.page, data.error, seriesUrl)
        val detail = data.m ?: throw IOException("No se encontraron detalles de la serie en $seriesUrl")
        return detail.toSManga(baseUrl, detail.slug.ifEmpty { slug })
    }

    override suspend fun fetchMangaUpdate(
        manga: SManga,
        chapters: List<SChapter>,
        fetchDetails: Boolean,
        fetchChapters: Boolean,
    ): SMangaUpdate {
        val cachedSlug = resolvedSlugs[manga.url]
        val initialPath = if (cachedSlug != null) "/manga/$cachedSlug/" else manga.url
        val initialUrl = resolveAgainstBase(initialPath)

        val response = client.get(initialUrl, Fetch.DOCUMENT, ensureSuccess = false)
        val (effectiveUrl, document) = if (response.code == 404) {
            response.close()
            val recoveredSlug = resolveMovedMangaSlug(manga)
                ?: throw IOException("Serie no encontrada (HTTP 404): ${manga.url}")
            rememberResolvedSlug(manga.url, recoveredSlug)
            val recoveredUrl = "$baseUrl/manga/$recoveredSlug/".toHttpUrl()
            recoveredUrl to fetchDocument(recoveredUrl)
        } else {
            initialUrl to response.toDocument()
        }

        val data = extractInitialData<SeriesPageDto>(document, effectiveUrl)
        ensureNotErrorPage(data.page, data.error, effectiveUrl)
        val detail = data.m ?: throw IOException("No se encontraron detalles de la serie en $effectiveUrl")
        val effectiveSlug = detail.slug.ifEmpty {
            extractMangaSlug(effectiveUrl)
                ?: throw IOException("No se pudo determinar el slug de la serie en $effectiveUrl")
        }

        return SMangaUpdate(
            detail.toSManga(baseUrl, effectiveSlug),
            parseChapters(data, effectiveSlug),
        )
    }

    private suspend fun resolveMovedMangaSlug(manga: SManga): String? {
        val queries = buildList {
            manga.title.trim().takeIf { it.isNotEmpty() }?.let(::add)
            val slugWords = extractMangaSlug(resolveAgainstBase(manga.url))
                ?.replace('-', ' ')
                ?.trim()
                ?.takeIf { it.isNotEmpty() }
            if (slugWords != null && none { it.equals(slugWords, ignoreCase = true) }) {
                add(slugWords)
            }
        }

        for (query in queries) {
            val searchUrl = "$baseUrl/api/search/".toHttpUrl().newBuilder()
                .addQueryParameter("q", query)
                .build()
            val results = runCatching {
                client.get(searchUrl, Fetch.XHR, ensureSuccess = false).use { resp ->
                    if (!resp.isSuccessful) emptyList() else resp.parseAs<SearchApiResponseDto>().results
                }
            }.getOrDefault(emptyList())

            if (results.size == 1) {
                return results.first().slug
            }

            val exactMatches = results.filter { it.title.equals(query, ignoreCase = true) }
            if (exactMatches.size == 1) {
                return exactMatches.first().slug
            }

            val containsMatches = results.filter { it.title.contains(query, ignoreCase = true) }
            if (containsMatches.size == 1) {
                return containsMatches.first().slug
            }
        }
        return null
    }

    private fun rememberResolvedSlug(oldUrl: String, newSlug: String) {
        if (resolvedSlugs.size >= MAX_CACHED_SLUGS && !resolvedSlugs.containsKey(oldUrl)) {
            resolvedSlugs.keys.firstOrNull()?.let(resolvedSlugs::remove)
        }
        resolvedSlugs[oldUrl] = newSlug
    }

    private fun extractMangaSlug(url: HttpUrl): String? {
        val segments = url.pathSegments.filter { it.isNotEmpty() }
        val mangaIdx = segments.indexOf("manga")
        if (mangaIdx >= 0) {
            return segments.getOrNull(mangaIdx + 1)
        }
        return segments.lastOrNull()
    }

    private fun parseChapters(data: SeriesPageDto, slug: String): List<SChapter> = data.chapters.mapNotNull { primitive ->
        val rawNum = primitive.content.trim()
        if (rawNum.isEmpty()) return@mapNotNull null
        val displayNum = rawNum.removeSuffix(".0")
        val trailingSlash = if ('.' in displayNum) "" else "/"
        val epochSeconds = data.chDates[displayNum] ?: data.chDates[rawNum]

        SChapter.create().apply {
            url = "/manga/$slug/capitulo-$displayNum$trailingSlash"
            name = "Capítulo $displayNum"
            chapter_number = displayNum.toFloatOrNull() ?: -1f
            date_upload = epochSeconds?.times(1000L) ?: 0L
        }
    }

    override suspend fun getPageList(chapter: SChapter): List<Page> {
        val chapterUrl = baseUrl + chapter.url
        val chapterHttpUrl = chapterUrl.toHttpUrl()
        val document = fetchDocument(chapterHttpUrl, NO_STORE)
        val reader = extractInitialData<ChapterPageDto>(document, chapterHttpUrl)
        ensureNotErrorPage(reader.page, reader.error, chapterHttpUrl)

        // Capítulos públicos sin login: conservan las URLs directas del CDN (/WP-manga/data/)
        val publicImages = reader.images.filter { it.isNotBlank() }.distinct()
        if (publicImages.isNotEmpty()) {
            return publicImages.mapIndexed { i, imgUrl -> Page(i, url = chapterUrl, imageUrl = imgUrl) }
        }

        logCookiesForDebug("getPageList($chapterUrl)")

        if (!reader.allowed || reader.lockNotice != null) {
            throw IOException(LOGIN_REQUIRED_MESSAGE)
        }

        val postId = reader.postId
        val chapterNum = reader.num ?: parseChapterPrimitive(chapter.url)
        if (postId <= 0 || chapterNum == null) {
            throw IOException(LOGIN_REQUIRED_MESSAGE)
        }

        val session = getOrCreateSession(
            postId = postId,
            chapter = chapterNum,
            chapterUrl = chapterUrl,
            windowN = reader.windowN,
        )

        // Si #initial-data ya incluyó URLs firmadas vigentes las aprovechamos; si no, pedimos /api/pg/urls/
        withContext(Dispatchers.IO) {
            synchronized(session.lock) {
                val ssrUrls = reader.pgUrls.filter { it.isNotBlank() }
                if (ssrUrls.isNotEmpty() && ssrUrls.firstOrNull()?.let(::isSignedUrlFresh) == true) {
                    session.urls = ssrUrls
                    session.keyHex = reader.pgKey.takeIf { it.length >= 32 }.orEmpty()
                    session.updatedAtMs = System.currentTimeMillis()
                } else {
                    refreshSignedUrlsLocked(session)
                }
            }
        }

        val totalPages = session.urls.size.takeIf { it > 0 } ?: reader.pgCount
        if (totalPages <= 0) {
            throw IOException(LOGIN_REQUIRED_MESSAGE)
        }

        // No fijamos imageUrl por adelantado: se resuelve al momento de descargar cada página en getImageUrl
        return List(totalPages) { idx ->
            val virtualUrl = baseUrl.toHttpUrl().newBuilder()
                .encodedPath("/manga-pg/$postId/${chapterNum.content}/$idx")
                .addQueryParameter("ref", chapterUrl)
                .addQueryParameter("win", session.windowN.toString())
                .build()
                .toString()
            Page(idx, url = virtualUrl)
        }
    }

    override suspend fun getImageUrl(page: Page): String = withContext(Dispatchers.IO) {
        page.imageUrl?.let { return@withContext it }

        val pageHttpUrl = page.url.toHttpUrlOrNull()
            ?: throw IOException("URL de página inválida: ${page.url}")

        if (pageHttpUrl.pathSegments.firstOrNull() != "manga-pg") {
            return@withContext page.url
        }

        val postId = pageHttpUrl.pathSegments.getOrNull(1)?.toIntOrNull()
            ?: throw IOException("postId inválido en ${page.url}")
        val chapterRaw = pageHttpUrl.pathSegments.getOrNull(2)
            ?: throw IOException("Capítulo inválido en ${page.url}")
        val idx = pageHttpUrl.pathSegments.getOrNull(3)?.toIntOrNull() ?: page.index
        val chapterUrl = pageHttpUrl.queryParameter("ref") ?: "$baseUrl/"
        val windowN = pageHttpUrl.queryParameter("win")?.toIntOrNull() ?: 0

        val session = getOrCreateSession(postId, toNumericPrimitive(chapterRaw), chapterUrl, windowN)
        resolveSignedImageUrl(session, idx, forceRefresh = false)
    }

    override fun getImageRequest(page: Page): Request {
        val imageUrl = page.imageUrl
            ?: throw IOException("URL de imagen ausente para la página ${page.index + 1}")
        val httpUrl = imageUrl.toHttpUrlOrNull()
        if (httpUrl != null && isProtectedImageUrl(httpUrl)) {
            val session = findSessionForImageUrl(httpUrl)
            val referer = session?.chapterUrl ?: "$baseUrl/"
            return Request.Builder()
                .url(httpUrl)
                .headers(headers)
                .cacheControl(NO_STORE)
                .fetch(Fetch.XHR.from(referer))
                .build()
        }

        val referer = page.url.takeIf { it.startsWith("http") && "/manga-pg/" !in it } ?: "$baseUrl/"
        return Request.Builder()
            .url(imageUrl)
            .headers(headers)
            .fetch(Fetch.IMAGE.from(referer))
            .build()
    }

    private fun interceptProtectedImage(chain: Interceptor.Chain): Response {
        val initialRequest = chain.request()
        val initialUrl = initialRequest.url
        if (!isProtectedImageUrl(initialUrl)) {
            return chain.proceed(initialRequest)
        }

        val postId = initialUrl.pathSegments.getOrNull(2)?.toIntOrNull()
        val chapterRaw = initialUrl.pathSegments.getOrNull(3)
        val idx = initialUrl.pathSegments.getOrNull(4)?.toIntOrNull()
        val session = if (postId != null && chapterRaw != null) {
            getOrCreateSession(
                postId = postId,
                chapter = toNumericPrimitive(chapterRaw),
                chapterUrl = initialRequest.header("Referer") ?: "$baseUrl/",
                windowN = 0,
            )
        } else {
            null
        }

        if (session != null && idx != null && session.windowN > 0 && idx >= session.windowLimit) {
            advanceSeenWindow(session, idx)
        }

        var currentUrl = initialUrl
        if (!isSignedUrlFresh(currentUrl.toString()) && session != null && idx != null) {
            currentUrl = resolveSignedImageUrl(
                session = session,
                idx = idx,
                forceRefresh = true,
                staleUrl = currentUrl.toString(),
            ).toHttpUrl()
        }

        fun buildAttemptRequest(url: HttpUrl, omitCookies: Boolean): Request = initialRequest.newBuilder()
            .url(url)
            .cacheControl(NO_STORE)
            .tag(OmitCookiesTag::class.java, if (omitCookies) OmitCookiesTag else null)
            .build()

        var activeRequest = buildAttemptRequest(currentUrl, omitCookies = !sendCookiesOnPgImages)
        var response = chain.proceed(activeRequest)

        if (response.code == 429) {
            val retryAfterSec = response.header("Retry-After")?.toLongOrNull()
            response.close()
            try {
                Thread.sleep(((retryAfterSec ?: 2L).coerceIn(1L, 5L)) * 1000L)
            } catch (_: InterruptedException) {
                Thread.currentThread().interrupt()
                throw InterruptedIOException("Descarga interrumpida esperando límite de peticiones")
            }
            response = chain.proceed(activeRequest)
        }

        // Si el servidor limita por ventana de lectura (x-pg-window), reportamos progreso en /api/pg/seen/
        if (response.code == 403 && response.header("x-pg-window") != null && session != null && idx != null) {
            response.close()
            session.windowN = maxOf(session.windowN, 1)
            session.windowLimit = minOf(session.windowLimit, idx)
            advanceSeenWindow(session, idx)
            response = chain.proceed(activeRequest)
        }

        // Si la firma e=... expiró en cola, renovamos con /api/pg/urls/ y reintentamos
        if (response.code == 403 && response.header("x-pg-window") == null && session != null && idx != null) {
            response.close()
            val renewedUrl = resolveSignedImageUrl(
                session = session,
                idx = idx,
                forceRefresh = true,
                staleUrl = activeRequest.url.toString(),
            ).toHttpUrl()
            activeRequest = buildAttemptRequest(renewedUrl, omitCookies = !sendCookiesOnPgImages)
            response = chain.proceed(activeRequest)
        }

        // Respaldo por si el servidor exige cookies directamente en el GET de /api/pg/...
        if (response.code == 403 && activeRequest.tag(OmitCookiesTag::class.java) != null) {
            response.close()
            activeRequest = buildAttemptRequest(activeRequest.url, omitCookies = false)
            response = chain.proceed(activeRequest)
            if (response.isSuccessful) {
                sendCookiesOnPgImages = true
            }
        }

        if (response.code == 401 || response.code == 403) {
            response.close()
            logCookiesForDebug("GET imagen protegida -> HTTP ${response.code}")
            throw IOException(LOGIN_REQUIRED_MESSAGE)
        }

        if (!response.isSuccessful) {
            val preview = runCatching { response.peekBody(64).string() }.getOrDefault("")
            response.close()
            if (preview.contains("Forbidden", ignoreCase = true) || preview.contains("login", ignoreCase = true)) {
                logCookiesForDebug("GET imagen protegida -> $preview")
                throw IOException(LOGIN_REQUIRED_MESSAGE)
            }
            throw IOException("HTTP ${response.code} al descargar imagen")
        }

        if (response.header("Content-Type")?.startsWith("text/plain", ignoreCase = true) == true) {
            val preview = runCatching { response.peekBody(32).string() }.getOrDefault("")
            if (preview.contains("Forbidden", ignoreCase = true)) {
                response.close()
                logCookiesForDebug("GET imagen protegida -> texto Forbidden")
                throw IOException(LOGIN_REQUIRED_MESSAGE)
            }
        }

        if (response.header("x-pg-enc") == "1") {
            val keyHex = extractKeyFromFragment(activeRequest.url)
                ?: session?.keyHex
                ?: ""
            if (keyHex.length < 32 || keyHex.length % 2 != 0) {
                response.close()
                throw IOException("Clave de descifrado ausente para la página")
            }
            val keyBytes = keyHex.decodeHex()
            return response.xor(keyBytes).newBuilder()
                .removeHeader("x-pg-enc")
                .build()
        }

        return response
    }

    private fun resolveSignedImageUrl(
        session: ChapterPgSession,
        idx: Int,
        forceRefresh: Boolean,
        staleUrl: String? = null,
    ): String = synchronized(session.lock) {
        val currentRaw = session.urls.getOrNull(idx)
        val staleNormalized = staleUrl?.let(::stripFragment)
        val currentNormalized = currentRaw?.let { stripFragment(resolveAgainstBase(it).toString()) }

        val alreadyReplacedByPeer = forceRefresh &&
            staleNormalized != null &&
            currentNormalized != null &&
            currentNormalized != staleNormalized &&
            isSignedUrlFresh(currentRaw)

        val needsNetworkRefresh = when {
            alreadyReplacedByPeer -> false
            currentRaw == null || !isSignedUrlFresh(currentRaw) -> true
            forceRefresh -> System.currentTimeMillis() - session.lastRenewMs >= FORCE_RENEW_COOLDOWN_MS
            else -> false
        }

        if (needsNetworkRefresh) {
            refreshSignedUrlsLocked(session)
        }

        val signedRaw = session.urls.getOrNull(idx)
            ?: throw IOException(LOGIN_REQUIRED_MESSAGE)

        val resolved = resolveAgainstBase(signedRaw)
        if (session.keyHex.isNotEmpty()) {
            resolved.newBuilder().fragment("key=${session.keyHex}").build().toString()
        } else {
            resolved.toString()
        }
    }

    private fun refreshSignedUrlsLocked(session: ChapterPgSession) {
        val request = Request.Builder()
            .url("$baseUrl/api/pg/urls/")
            .headers(headers)
            .cacheControl(NO_STORE)
            .post(PgUrlsRequest(session.postId, session.chapter).toJsonRequestBody())
            .fetch(Fetch.XHR.from(session.chapterUrl))
            .build()

        client.newCall(request).execute().use { response ->
            if (response.code == 401 || response.code == 403) {
                logCookiesForDebug("POST /api/pg/urls/ -> HTTP ${response.code}")
                throw IOException(LOGIN_REQUIRED_MESSAGE)
            }

            val bodyStr = response.body.string()
            if (!response.isSuccessful) {
                if (bodyStr.contains("Forbidden", ignoreCase = true) || bodyStr.contains("login", ignoreCase = true)) {
                    logCookiesForDebug("POST /api/pg/urls/ -> $bodyStr")
                    throw IOException(LOGIN_REQUIRED_MESSAGE)
                }
                throw IOException("HTTP ${response.code} al consultar /api/pg/urls/")
            }

            if (bodyStr.trim().equals("Forbidden", ignoreCase = true)) {
                logCookiesForDebug("POST /api/pg/urls/ -> Forbidden")
                throw IOException(LOGIN_REQUIRED_MESSAGE)
            }

            val dto = bodyStr.parseAs<PgUrlsResponse>()
            if (dto.error == "login" || dto.urls.isEmpty()) {
                logCookiesForDebug("POST /api/pg/urls/ -> error=${dto.error}, urls=${dto.urls.size}")
                throw IOException(LOGIN_REQUIRED_MESSAGE)
            }

            session.urls = dto.urls
            session.keyHex = dto.key.takeIf { it.length >= 32 }.orEmpty()
            session.lastRenewMs = System.currentTimeMillis()
            session.updatedAtMs = session.lastRenewMs
        }
    }

    private fun advanceSeenWindow(session: ChapterPgSession, targetIdx: Int) {
        synchronized(session.lock) {
            var attempts = 0
            while (targetIdx >= session.windowLimit && attempts < 6) {
                attempts++
                val seenIdx = if (attempts == 1 && session.windowLimit > 0) {
                    (session.windowLimit - 1).coerceAtLeast(0)
                } else {
                    targetIdx.coerceAtLeast(0)
                }

                val request = Request.Builder()
                    .url("$baseUrl/api/pg/seen/")
                    .headers(headers)
                    .cacheControl(NO_STORE)
                    .post(PgSeenRequest(session.postId, session.chapter, seenIdx).toJsonRequestBody())
                    .fetch(Fetch.XHR.from(session.chapterUrl))
                    .build()

                val newLimit = runCatching {
                    client.newCall(request).execute().use { resp ->
                        if (!resp.isSuccessful) null else resp.parseAs<PgSeenResponse>().limit
                    }
                }.getOrNull()

                if (newLimit != null && newLimit > session.windowLimit) {
                    session.windowLimit = newLimit
                } else if (seenIdx < targetIdx) {
                    session.windowLimit = maxOf(session.windowLimit, seenIdx + 1)
                } else {
                    break
                }
            }
        }
    }

    private fun getOrCreateSession(
        postId: Int,
        chapter: JsonPrimitive,
        chapterUrl: String,
        windowN: Int,
    ): ChapterPgSession {
        val key = "$postId:${chapter.content}"
        val session = chapterSessions.compute(key) { _, existing ->
            if (existing != null) {
                if (chapterUrl != "$baseUrl/") existing.chapterUrl = chapterUrl
                if (windowN > 0 && existing.windowN == 0) {
                    existing.windowN = windowN
                    existing.windowLimit = windowN
                }
                existing.updatedAtMs = System.currentTimeMillis()
                existing
            } else {
                ChapterPgSession(postId, chapter, chapterUrl, windowN)
            }
        } ?: ChapterPgSession(postId, chapter, chapterUrl, windowN)

        if (chapterSessions.size > MAX_CACHED_SESSIONS) {
            chapterSessions.entries
                .minByOrNull { it.value.updatedAtMs }
                ?.key
                ?.let(chapterSessions::remove)
        }
        return session
    }

    private fun findSessionForImageUrl(url: HttpUrl): ChapterPgSession? {
        val postId = url.pathSegments.getOrNull(2)?.toIntOrNull() ?: return null
        val chapterRaw = url.pathSegments.getOrNull(3) ?: return null
        return chapterSessions["$postId:$chapterRaw"]
    }

    private fun isProtectedImageUrl(url: HttpUrl): Boolean {
        val segments = url.pathSegments
        return segments.size >= 5 &&
            segments[0] == "api" &&
            segments[1] == "pg" &&
            segments[2].toIntOrNull() != null
    }

    private fun isSignedUrlFresh(rawUrl: String): Boolean {
        val httpUrl = runCatching { resolveAgainstBase(rawUrl) }.getOrNull() ?: return false
        val expSeconds = httpUrl.queryParameter("e")?.toLongOrNull() ?: return true
        if (expSeconds <= 0L) return true
        return expSeconds * 1000L >= System.currentTimeMillis() + EXPIRY_MARGIN_MS
    }

    private fun resolveAgainstBase(rawUrl: String): HttpUrl = if (rawUrl.startsWith("http://") || rawUrl.startsWith("https://")) {
        rawUrl.toHttpUrl()
    } else {
        baseUrl.toHttpUrl().resolve(rawUrl)
            ?: throw IOException("URL relativa inválida: $rawUrl")
    }

    private fun stripFragment(url: String): String = url.substringBefore('#')

    private fun extractKeyFromFragment(url: HttpUrl): String? {
        val fragment = url.fragment ?: return null
        return fragment.split('&')
            .firstOrNull { it.startsWith("key=") }
            ?.substringAfter("key=")
            ?.takeIf { it.isNotEmpty() }
    }

    private fun parseChapterPrimitive(url: String): JsonPrimitive? = CHAPTER_REGEX.find(url)?.groupValues?.get(1)?.let(::toNumericPrimitive)

    private fun toNumericPrimitive(raw: String): JsonPrimitive = raw.toLongOrNull()?.let(::JsonPrimitive)
        ?: raw.toDoubleOrNull()?.let(::JsonPrimitive)
        ?: JsonPrimitive(raw)

    private fun logCookiesForDebug(context: String) {
        runCatching {
            val cookies = client.cookieJar.loadForRequest(baseUrl.toHttpUrl())
            val summary = if (cookies.isEmpty()) {
                "ninguna"
            } else {
                cookies.joinToString { "${it.name}(domain=${it.domain}, len=${it.value.length})" }
            }
            Log.d(LOG_TAG, "[$context] Cookies en AndroidCookieJar: $summary")
        }
    }

    override fun getFilterList(data: JsonElement?): FilterList = FilterList(
        RankingFilter(),
        SectionFilter(),
        StatusFilter(),
        TypeFilter(),
        SortFilter(),
        GenreFilter(),
    )

    private class ChapterPgSession(
        val postId: Int,
        val chapter: JsonPrimitive,
        @Volatile var chapterUrl: String,
        @Volatile var windowN: Int,
    ) {
        val lock = Any()

        @Volatile
        var urls: List<String> = emptyList()

        @Volatile
        var keyHex: String = ""

        @Volatile
        var lastRenewMs: Long = 0L

        @Volatile
        var windowLimit: Int = if (windowN > 0) windowN else Int.MAX_VALUE

        @Volatile
        var updatedAtMs: Long = System.currentTimeMillis()
    }

    private object OmitCookiesTag

    companion object {
        private const val LOG_TAG = "ManhwaShot"
        private const val LOGIN_REQUIRED_MESSAGE = "Inicia sesión en el WebView para acceder a este contenido"
        private const val EXPIRY_MARGIN_MS = 30_000L
        private const val FORCE_RENEW_COOLDOWN_MS = 3_000L
        private const val MAX_CACHED_SESSIONS = 40
        private const val MAX_CACHED_SLUGS = 40

        private val NO_STORE: CacheControl = CacheControl.Builder().noStore().build()
        private val RANKING_SECTIONS = setOf("adult", "bl", "shoujo", "manga")

        private val CHAPTER_REGEX = Regex("""capitulo-(\d+(?:\.\d+)?)""")
        private val WHITESPACE_REGEX = Regex("""\s+""")
    }
}

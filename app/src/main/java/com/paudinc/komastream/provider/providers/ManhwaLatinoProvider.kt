package com.paudinc.komastream.provider.providers

import android.content.Context
import com.paudinc.komastream.data.model.AppLanguage
import com.paudinc.komastream.data.model.CatalogFilterOptions
import com.paudinc.komastream.data.model.CatalogSearchResult
import com.paudinc.komastream.data.model.ChapterSummary
import com.paudinc.komastream.data.model.HomeFeed
import com.paudinc.komastream.data.model.HomeFeedSection
import com.paudinc.komastream.data.model.HomeSectionPageResult
import com.paudinc.komastream.data.model.HomeSectionType
import com.paudinc.komastream.data.model.MangaChapter
import com.paudinc.komastream.data.model.MangaDetail
import com.paudinc.komastream.data.model.MangaSummary
import com.paudinc.komastream.data.model.ReaderData
import com.paudinc.komastream.data.model.ReaderPage
import com.paudinc.komastream.provider.BROWSER_USER_AGENT
import com.paudinc.komastream.provider.BrowserChallenge
import com.paudinc.komastream.provider.MangaProvider
import com.paudinc.komastream.provider.hasBrowserClearance
import com.paudinc.komastream.provider.loadBrowserDocument
import com.paudinc.komastream.provider.withBrowserSession
import com.paudinc.komastream.utils.LibrarySettingsState
import com.paudinc.komastream.utils.chapterValue
import com.paudinc.komastream.utils.normalizeStoredPath
import com.paudinc.komastream.utils.sameChapterPath
import java.io.IOException
import okhttp3.OkHttpClient
import okhttp3.Request
import org.jsoup.Jsoup
import org.jsoup.nodes.Document
import org.jsoup.nodes.Element

class ManhwaLatinoProvider(
    context: Context,
    private val settingsState: LibrarySettingsState,
    baseClient: OkHttpClient = OkHttpClient(),
) : MangaProvider {
    companion object {
        const val PROVIDER_ID = "manhwa-latino-es"
        const val USER_AGENT = BROWSER_USER_AGENT
        private const val WELCOME_TITLE = "Bienvenida a la lectura"
    }

    override val id: String = PROVIDER_ID
    override val displayName: String = "Manhwa Latino"
    override val language: AppLanguage = AppLanguage.ES
    override val websiteUrl: String = "https://manhwa-latino.com"
    override val logoUrl: String = "https://zai.manhwa-latino.com/wp-content/uploads/2023/05/icon-l.png"

    private val baseUrl = websiteUrl
    private val appContext = context.applicationContext
    private val client = baseClient.withBrowserSession("manhwa-latino.com")
    @Volatile private var lastPage: SearchPage? = null
    @Volatile private var mangaPrefix: String? = null

    override fun fetchHomeFeed(): HomeFeed {
        val adultContentEnabled = isAdultContentEnabled()
        val document = getDocument("/")
        val featuredMangas = parseFeaturedMangaCards(document, adultContentEnabled)
        val cards = parseMangaCards(document, adultContentEnabled)
        val mangas = cards.map { it.manga }
        val latestUpdates = cards.mapNotNull { card ->
            card.latestChapterPath?.toChapterSummary(card.manga.title, card.manga.detailPath, card.manga.coverUrl)
        }
        return HomeFeed(
            latestUpdates = latestUpdates,
            popularChapters = latestUpdates,
            popularMangas = mangas,
            sections = listOfNotNull(
                featuredMangas.takeIf { it.isNotEmpty() }?.let {
                    HomeFeedSection(
                        id = "featured",
                        title = "Featured",
                        type = HomeSectionType.MANGAS,
                        mangas = it,
                    )
                },
                latestUpdates.takeIf { it.isNotEmpty() }?.let {
                    HomeFeedSection(
                        id = "latest-updates",
                        title = "Latest Updates",
                        type = HomeSectionType.CHAPTERS,
                        chapters = it,
                    )
                },
            ),
        )
    }

    override fun fetchHomeSectionPage(sectionId: String, page: Int): HomeSectionPageResult? {
        if (page < 1) return null
        val adultContentEnabled = isAdultContentEnabled()
        val document = getDocument(pagePath(page))
        val featuredMangas = parseFeaturedMangaCards(document, adultContentEnabled)
        val cards = parseMangaCards(document, adultContentEnabled)
        val mangas = cards.map { it.manga }
        val latestUpdates = cards.mapNotNull { card ->
            card.latestChapterPath?.toChapterSummary(card.manga.title, card.manga.detailPath, card.manga.coverUrl)
        }
        return when (sectionId) {
            "featured" -> HomeSectionPageResult(
                type = HomeSectionType.MANGAS,
                mangas = featuredMangas,
                hasMore = nextPage(document) != null,
            )
            "latest-updates" -> HomeSectionPageResult(
                type = HomeSectionType.CHAPTERS,
                chapters = latestUpdates,
                hasMore = nextPage(document) != null,
            )
            else -> null
        }
    }

    override fun fetchCatalogFilterOptions(): CatalogFilterOptions {
        return CatalogFilterOptions(
            categories = emptyList(),
            sortOptions = emptyList(),
            statusOptions = emptyList(),
        )
    }

    override fun searchCatalog(
        query: String,
        categoryIds: List<String>,
        sortBy: String,
        broadcastStatus: String,
        onlyFavorites: Boolean,
        skip: Int,
        take: Int,
    ): CatalogSearchResult {
        val adultContentEnabled = isAdultContentEnabled()
        // Search redirects to a site-generated path. Follow its next link and
        // count only visible cards, since filtering changes each page's size.
        val term = query.trim()
        val start = skip.coerceAtLeast(0)
        var page = lastPage?.takeIf {
            start > 0 && it.term == term && it.adult == adultContentEnabled && it.offset <= start
        }
        val visited = mutableSetOf<String>()
        while (page == null || start >= page.offset + page.items.size) {
            val url = if (page == null) {
                if (term.isEmpty()) "/" else "/?s=${java.net.URLEncoder.encode(term, "UTF-8")}&post_type=wp-manga"
            } else {
                page.next ?: return CatalogSearchResult(emptyList(), false)
            }
            if (!visited.add(url)) return CatalogSearchResult(emptyList(), false)
            val document = getDocument(url)
            val items = parseMangaCards(document, adultContentEnabled).map { it.manga }
            page = SearchPage(term, adultContentEnabled, page?.let { it.offset + it.items.size } ?: 0, items, nextPage(document))
            lastPage = page
        }
        val localSkip = start - page.offset
        val items = page.items.drop(localSkip).take(take.coerceAtLeast(1))
        return CatalogSearchResult(
            items = items,
            hasMore = page.next != null || localSkip + items.size < page.items.size,
        )
    }

    override fun fetchMangaDetail(detailPath: String): MangaDetail {
        val normalizedPath = currentMangaPath(detailPath)
        val slug = normalizedPath.trim('/').substringAfterLast('/')
        val document = getDocument(normalizedPath)
        val title = document.selectFirst("h1")?.let(::extractDisplayTitle).orEmpty()
            .ifBlank { document.selectFirst("meta[property=og:title]")?.attr("content")?.trim().orEmpty() }
            .ifBlank { slug.replace('-', ' ') }
        val coverUrl = listOf(
            document.selectFirst("#cover img")?.let(::imageUrlFromElement),
            document.selectFirst(".manga-info-pic img")?.let(::imageUrlFromElement),
            document.selectFirst(".summary_image img")?.let(::imageUrlFromElement),
            document.selectFirst(".summary_image a img")?.let(::imageUrlFromElement),
            document.selectFirst(".tab-summary .summary_image img")?.let(::imageUrlFromElement),
            document.selectFirst("meta[property=og:image]")?.attr("content"),
            document.selectFirst("meta[property=og:image:secure_url]")?.attr("content"),
        ).firstOrNull { !it.isNullOrBlank() }.orEmpty()
        val bannerUrl = coverUrl
        val description = listOf(
            document.selectFirst("meta[property=og:description]")?.attr("content")?.trim(),
            document.selectFirst("meta[name=description]")?.attr("content")?.trim(),
            document.selectFirst(".post-content_item .summary-container")?.text()?.trim(),
            document.selectFirst(".manga-excerpt")?.text()?.trim(),
        ).firstOrNull { !it.isNullOrBlank() }.orEmpty()
        val status = extractStatus(document)
        val publicationDate = document.selectFirst("meta[property=article:modified_time]")?.attr("content")?.trim().orEmpty()
        val chapters = fetchMangaChapters(document, normalizedPath)
        return MangaDetail(
            providerId = id,
            identification = slug,
            title = title,
            detailPath = normalizedPath,
            coverUrl = coverUrl,
            bannerUrl = bannerUrl,
            description = description,
            status = status,
            publicationDate = publicationDate,
            periodicity = "",
            chapters = chapters,
        )
    }

    override fun fetchReaderData(chapterPath: String): ReaderData {
        val normalizedPath = currentMangaPath(chapterPath)
        val document = getDocument(normalizedPath)
        val chapterTitle = document.selectFirst("#chapter-heading")?.text()?.trim().orEmpty()
            .ifBlank { document.title().trim() }
        val mangaDetailPath = normalizedPath.trimEnd('/').substringBeforeLast('/') + "/"
        val mangaLink = document.select(".M-breadcrumb a[href], .breadcrumb a[href]").firstOrNull {
            it.attr("href").normalizePath().trimEnd('/') == mangaDetailPath.trimEnd('/')
        }
        val mangaTitle = listOf(
            mangaLink?.text(),
            document.selectFirst(".M-breadcrumb img")?.attr("alt"),
            document.selectFirst("meta[property=og:title]")?.attr("content"),
            document.selectFirst("meta[name=twitter:title]")?.attr("content"),
            document.title(),
            mangaDetailPath.trim('/').substringAfterLast('/').replace('-', ' '),
        ).asSequence()
            .map { it.toReaderMangaTitle(chapterTitle) }
            .firstOrNull { it.isUsableReaderMangaTitle() }
            .orEmpty()
        val chapterOptions = parseChapterElements(selectChapterElements(document))
        val currentIndex = chapterOptions.indexOfFirst { sameChapterPath(id, it.path, normalizedPath) }
        val previousChapterPath = if (currentIndex >= 0) chapterOptions.getOrNull(currentIndex + 1)?.path else null
        val nextChapterPath = chapterOptions.getOrNull(currentIndex - 1)?.path
        val pages = document.select(
            "#wp-manga-current-chap + div > p > img, " +
                ".wp-manga-chapter-img, " +
                "#readerarea > img, " +
                "#readerarea p > img:not([alt='1 2'],[alt='2 2']), " +
                "#readerarea img[alt$=jpg], " +
                "#readerarea.rdminimal > img, " +
                "#readerarea .gallery-item img[data-src], " +
                ".read-content > img[data-src], " +
                ".read-content > div.page-break > img[data-src], " +
                ".reading-content > p > img[alt][data-src], " +
                ".reading-content .blocks-gallery-item img[data-full-url], " +
                ".reading-detail > .page-chapter > img:not([style]), " +
                ".read-img > img, " +
                ".chapter-img, " +
                ".chapter-image-anchor + img",
        ).mapIndexedNotNull { index, image ->
            val imageUrl = listOf(
                image.absUrl("data-src"),
                image.attr("data-src"),
                image.absUrl("data-full-url"),
                image.attr("data-full-url"),
                image.absUrl("src"),
                image.attr("src"),
                image.attr("data-lazy-src"),
                image.attr("data-original"),
            ).firstOrNull { it.isNotBlank() }.orEmpty().trim()
            if (imageUrl.isBlank()) return@mapIndexedNotNull null
            ReaderPage(
                id = imageUrl.substringAfterLast('/').substringBefore('?').ifBlank { "page-${index + 1}" },
                numberLabel = (index + 1).toString(),
                imageUrl = imageUrl.toAbsoluteUrl(),
            )
        }.distinctBy { it.imageUrl }
        if (pages.isEmpty() || pages.all { it.imageUrl.substringBefore('?').endsWith("/image-placeholder.jpg") }) {
            throw IOException("Manhwa Latino has no available pages for this chapter")
        }
        return ReaderData(
            providerId = id,
            mangaTitle = mangaTitle,
            mangaDetailPath = mangaDetailPath,
            chapterTitle = chapterTitle,
            chapterPath = normalizedPath,
            previousChapterPath = previousChapterPath,
            nextChapterPath = nextChapterPath,
            pages = pages,
        )
    }

    override fun downloadBytes(url: String, referer: String?): ByteArray {
        val request = Request.Builder()
            .url(url.toAbsoluteUrl())
            .header("User-Agent", USER_AGENT)
            .apply {
                if (referer != null) {
                    header("Referer", referer.toAbsoluteUrl())
                }
            }
            .build()
        client.newCall(request).execute().use { response ->
            if (!response.isSuccessful) throw IOException("$displayName returned HTTP ${response.code}")
            return response.body.bytes()
        }
    }

    private fun parseMangaCards(document: Document, adultContentEnabled: Boolean): List<ParsedMangaCard> {
        return buildList {
            document.select(".page-listing-item .page-item-detail").forEach { card ->
                parseArchiveMangaCard(card, adultContentEnabled)?.let(::add)
            }
            document.select(".search-wrap .tab-content-wrap .c-tabs-item__content, .search-wrap .c-tabs-item__content").forEach { card ->
                parseSearchMangaCard(card, adultContentEnabled)?.let(::add)
            }
        }.distinctBy { it.manga.detailPath }
    }

    private fun parseFeaturedMangaCards(document: Document, adultContentEnabled: Boolean): List<MangaSummary> {
        return document.select(".widget-manga-slider .slider__item")
            .mapNotNull { slide ->
                if (!adultContentEnabled && isAdultMarked(slide)) return@mapNotNull null
                val titleLink = slide.selectFirst(".slider__content .post-title a[href], .slider__thumb a[href]") ?: return@mapNotNull null
                val detailPath = titleLink.mangaPath() ?: return@mapNotNull null
                val title = titleLink.text().trim().ifBlank {
                    detailPath.trim('/').substringAfterLast('/').replace('-', ' ')
                }
                val coverUrl = slide.selectFirst(".slider__thumb img")?.let { image ->
                    imageUrlFromElement(image)
                }.orEmpty()
                if (title.isBlank()) return@mapNotNull null
                MangaSummary(
                    providerId = id,
                    title = title,
                    detailPath = detailPath,
                    coverUrl = coverUrl.toAbsoluteUrl(),
                )
            }
            .distinctBy { it.detailPath }
    }

    private fun parseArchiveMangaCard(card: Element, adultContentEnabled: Boolean): ParsedMangaCard? {
        if (!adultContentEnabled && isAdultMarked(card)) return null
        val titleLink = card.selectFirst(".post-title a[href]") ?: return null
        return buildMangaCard(
            rootElement = card,
            titleLink = titleLink,
            coverSelectors = listOf(
                ".item-thumb img",
            ),
            latestChapterSelector = ".list-chapter .chapter a[href]",
            contentType = card.selectFirst(".manga-type")?.text()?.trim().orEmpty(),
            latestPublication = card.selectFirst(".list-chapter .chapter a")?.text()?.trim().orEmpty(),
            chaptersCount = card.select(".list-chapter .chapter").size.takeIf { it > 0 }?.toString().orEmpty(),
            rating = card.selectFirst(".score")?.text()?.trim().orEmpty(),
        )
    }

    private fun parseSearchMangaCard(card: Element, adultContentEnabled: Boolean): ParsedMangaCard? {
        if (!adultContentEnabled && isAdultMarked(card)) return null
        val titleLink = card.selectFirst(".tab-summary .post-title a[href]") ?: return null
        val contentType = card.selectFirst(".tab-thumb .translation_tag")?.text()?.trim().orEmpty()
        val latestPublication = card.selectFirst(".tab-meta .latest-chap .chapter a")?.text()?.trim().orEmpty()
        val chaptersCount = card.selectFirst(".tab-summary .mg_status .summary-content")?.text()?.trim().orEmpty()
        val rating = card.selectFirst(".tab-meta .score, .tab-meta .total_votes")?.text()?.trim().orEmpty()
        return buildMangaCard(
            rootElement = card,
            titleLink = titleLink,
            coverSelectors = listOf(
                ".tab-thumb img",
                ".item-thumb img",
            ),
            latestChapterSelector = ".tab-meta .latest-chap .chapter a[href]",
            contentType = contentType,
            latestPublication = latestPublication,
            chaptersCount = chaptersCount,
            rating = rating,
        )
    }

    private fun buildMangaCard(
        rootElement: Element,
        titleLink: Element,
        coverSelectors: List<String>,
        latestChapterSelector: String,
        contentType: String,
        latestPublication: String,
        chaptersCount: String,
        rating: String,
    ): ParsedMangaCard? {
        val detailPath = titleLink.mangaPath() ?: return null
        val title = titleLink.text().trim().ifBlank {
            detailPath.trim('/').substringAfterLast('/').replace('-', ' ')
        }
        if (title.isBlank()) return null
        val coverUrl = coverSelectors.asSequence()
            .mapNotNull { selector ->
                rootElement.selectFirst(selector)
            }
            .map { imageUrlFromElement(it) }
            .firstOrNull { it.isNotBlank() }
            .orEmpty()
        val manga = MangaSummary(
            providerId = id,
            title = title,
            detailPath = detailPath,
            coverUrl = coverUrl.toAbsoluteUrl(),
            contentType = contentType,
            latestPublication = latestPublication,
            chaptersCount = chaptersCount,
            rating = rating,
        )
        return ParsedMangaCard(
            manga = manga,
            latestChapterPath = rootElement.selectFirst(latestChapterSelector)?.attr("href")?.normalizePath(),
        )
    }

    private fun isAdultMarked(element: Element): Boolean {
        return element.selectFirst(".adult, .adult.badge-round, .adult.badge-round.custom, .manga-title-badges .adult") != null ||
            element.text().contains("18+", ignoreCase = true)
    }

    private fun fetchMangaChapters(document: Document, detailPath: String): List<MangaChapter> {
        val chapterElements = selectChapterElements(document)
        val parsedChapters = parseChapterElements(chapterElements)
        if (parsedChapters.isNotEmpty()) {
            return parsedChapters
        }

        val mangaId = extractMangaId(document, detailPath)
        if (mangaId.isBlank()) return emptyList()

        val ajaxDocument = runCatching {
            val request = Request.Builder()
                .url("$baseUrl/wp-admin/admin-ajax.php?manga_id=$mangaId&action=chapter_list")
                .header("User-Agent", USER_AGENT)
                .header("Referer", "$baseUrl${normalizeStoredPath(detailPath).ifBlank { "/" }}")
                .header("X-Requested-With", "XMLHttpRequest")
                .build()
            client.newCall(request).execute().use { response ->
                response.body?.string().orEmpty()
            }
        }.getOrElse {
            if (it is BrowserChallenge) throw it
            ""
        }

        if (ajaxDocument.isBlank()) {
            return emptyList()
        }
        val ajaxChapters = parseChapterElements(
            Jsoup.parseBodyFragment(ajaxDocument, baseUrl).select("*"),
        )
        return ajaxChapters
    }

    private fun selectChapterElements(document: Document): org.jsoup.select.Elements {
        val selectors = listOf(
            "#tab-chapter-listing .listing-chapters_wrap ul.main.version-chap > li.wp-manga-chapter",
            ".page-content-listing.single-page .listing-chapters_wrap ul.main.version-chap > li.wp-manga-chapter",
            ".page-content-listing.single-page .listing-chapters_wrap ul.main.no-volumn.version-chap > li.wp-manga-chapter",
            ".listing-chapters_wrap ul.main.version-chap > li.wp-manga-chapter",
            ".listing-chapters_wrap li.wp-manga-chapter",
            ".manga-detailchapter .detail-chlist li",
            "#chapterlist li",
            ".chapter-list li",
            ".box-list-chapter li",
            ".row-content-chapter li",
            "#list_chapter_id_detail li",
            ".list-chapter .chapter",
            "select.single-chapter-select option[data-redirect]",
            ".page-content-listing.single-page .wp-manga-chapter",
        )
        for (selector in selectors) {
            val elements = document.select(selector)
            if (elements.isNotEmpty()) {
                return elements
            }
        }
        return org.jsoup.select.Elements()
    }

    private fun parseChapterElements(chapterElements: org.jsoup.select.Elements): List<MangaChapter> {
        val parsed = chapterElements.mapIndexedNotNull { index, element ->
            val chapterLinks = when {
                element.tagName().equals("a", ignoreCase = true) -> listOf(element)
                element.tagName().equals("option", ignoreCase = true) -> emptyList()
                else -> element.select("a[href], a[data-redirect]").toList()
            }
            val chapterPath = when {
                element.tagName().equals("option", ignoreCase = true) ->
                    element.attr("data-redirect").ifBlank { element.attr("value") }
                else -> sequenceOf(
                    element.attr("data-redirect"),
                    chapterLinks.firstOrNull()?.attr("data-redirect").orEmpty(),
                    chapterLinks.firstOrNull()?.attr("href").orEmpty(),
                    chapterLinks.firstOrNull()?.absUrl("href").orEmpty(),
                    chapterLinks.asSequence().map { it.attr("data-redirect").ifBlank { it.attr("href") } }
                        .firstOrNull { it.isNotBlank() }
                        .orEmpty(),
                ).firstOrNull { it.isNotBlank() }.orEmpty()
            }
            val normalizedPath = chapterPath.normalizePath()
            val chapterLabel = listOfNotNull(
                element.selectFirst("h5, .chapternum, .chapter-name, .chapter-title")?.text()?.trim(),
                chapterLinks.firstOrNull()?.selectFirst("h4")?.text()?.trim(),
                chapterLinks.firstOrNull()?.text()?.trim(),
                element.selectFirst("h4")?.text()?.trim(),
                element.selectFirst(".mini-letters")?.text()?.trim(),
                element.selectFirst(".chapter-name")?.text()?.trim(),
                if (element.tagName().equals("option", ignoreCase = true)) element.text().trim() else null,
                element.text().trim(),
            ).firstOrNull { it.isNotBlank() }
                ?: normalizedPath.trim('/').substringAfterLast('/').replace('-', ' ')
            if (normalizedPath.isBlank() || chapterLabel.isBlank()) return@mapIndexedNotNull null
            val chapterId = normalizedPath.trim('/').substringAfterLast('/')
            MangaChapter(
                id = chapterId,
                chapterLabel = chapterLabel,
                chapterNumberUrl = chapterId,
                path = normalizedPath,
                pagesCount = 0,
                registrationDate = "",
            )
        }
            .distinctBy { it.path }
            .sortedWith(
                compareByDescending<MangaChapter> { chapterValue(it) }
                    .thenByDescending { it.path },
            )
        return parsed
    }

    private fun extractMangaId(document: Document, detailPath: String): String {
        val candidates = listOfNotNull(
            document.selectFirst("[data-manga-id]")?.attr("data-manga-id")?.trim(),
            document.selectFirst(".chapter-list")?.attr("data-manga-id")?.trim(),
            document.selectFirst("#chapter-list")?.attr("data-manga-id")?.trim(),
            document.selectFirst(".manga-detailchapter")?.attr("data-manga-id")?.trim(),
            Regex("""data-manga-id=["'](\d+)["']""")
                .find(document.outerHtml())
                ?.groupValues
                ?.getOrNull(1)
                ?.trim(),
            Regex("""manga_id\s*=\s*["']?(\d+)["']?""")
                .find(document.outerHtml())
                ?.groupValues
                ?.getOrNull(1)
                ?.trim(),
            Regex("""manga_id\s*:\s*["']?(\d+)["']?""")
                .find(document.outerHtml())
                ?.groupValues
                ?.getOrNull(1)
                ?.trim(),
        )
        return candidates.firstOrNull { it.isNotBlank() }.orEmpty().ifBlank {
            detailPath.trim('/').substringAfterLast('/').takeIf { it.any(Char::isDigit) }.orEmpty()
        }
    }

    private fun imageUrlFromElement(element: Element): String {
        val candidates = listOf(
            element.attr("data-src"),
            element.attr("src"),
            element.attr("data-lazy-src"),
            element.attr("data-original"),
            element.attr("data-srcset").substringBefore(','),
            element.attr("srcset").substringBefore(','),
        )
        return candidates.asSequence()
            .map { it.trim() }
            .firstOrNull { it.isNotBlank() }
            .orEmpty()
    }

    private fun String.toChapterSummary(mangaTitle: String, mangaPath: String, coverUrl: String): com.paudinc.komastream.data.model.ChapterSummary? {
        val chapterPath = normalizeStoredPath(this)
        val chapterLabel = chapterPath.trim('/').substringAfterLast('/').replace('-', ' ').capitalizeChapterLabel()
        if (chapterPath.isBlank()) return null
        return com.paudinc.komastream.data.model.ChapterSummary(
            providerId = id,
            mangaTitle = mangaTitle,
            chapterLabel = chapterLabel,
            chapterNumberUrl = chapterPath.trim('/').substringAfterLast('/'),
            chapterId = chapterPath.trim('/').substringAfterLast('/'),
            mangaPath = mangaPath,
            chapterPath = chapterPath,
            coverUrl = coverUrl,
        )
    }

    private fun extractStatus(document: Document): String {
        val candidates = document.select(".post-status .summary-content, .summary_content .post-status, .post-status")
            .map { it.text().trim() }
        return candidates.firstOrNull { it.isNotBlank() }
            .orEmpty()
    }

    private fun extractDisplayTitle(element: Element): String {
        val cloned = element.clone()
        cloned.select(".adult, .badge-round, .manga-title-badges, .translation_tag, .new, .new-tag").remove()
        return cloned.text().substringBefore(" >> ")
            .replace(Regex("\\b18\\+\\b", RegexOption.IGNORE_CASE), "")
            .replace(Regex("\\bNEW\\b", RegexOption.IGNORE_CASE), "")
            .replace(Regex("\\s{2,}"), " ")
            .trim()
    }

    private fun String?.toReaderMangaTitle(chapterTitle: String): String {
        val cleaned = this
            ?.trim()
            ?.replace(Regex("\\s*[|\\-–—]\\s*Manhwa[\\s-]+Latino.*$", RegexOption.IGNORE_CASE), "")
            ?.replace(Regex("\\s{2,}"), " ")
            ?.trim()
            .orEmpty()
        if (cleaned.isBlank()) return ""

        val parts = cleaned.split(Regex("\\s+[-–—|]\\s+"))
            .map { it.trim() }
            .filter { it.isNotBlank() }
        if (parts.size > 1) {
            val chapterPartIndex = parts.indexOfFirst { it.isChapterTitlePart(chapterTitle) }
            if (chapterPartIndex >= 0) {
                parts.getOrNull(chapterPartIndex + 1)
                    ?.takeIf { it.isUsableReaderMangaTitle() }
                    ?.let { return it }
                parts.getOrNull(chapterPartIndex - 1)
                    ?.takeIf { it.isUsableReaderMangaTitle() }
                    ?.let { return it }
            }
            parts.firstOrNull { it.isUsableReaderMangaTitle() && !it.isChapterTitlePart(chapterTitle) }
                ?.let { return it }
        }

        return cleaned
    }

    private fun String.isUsableReaderMangaTitle(): Boolean {
        val normalized = trim()
        if (normalized.isBlank()) return false
        return normalized.lowercase() !in setOf(
            "manga",
            "image",
            "manga image",
            "imagen manga",
            "manga imagen",
        )
    }

    private fun String.isChapterTitlePart(chapterTitle: String): Boolean {
        val normalized = trim()
        return normalized.equals(chapterTitle.trim(), ignoreCase = true) ||
            Regex("""(?i)\b(chapter|cap[ií]tulo|cap)\.?\s*\d+""").containsMatchIn(normalized)
    }

    private fun isAdultContentEnabled(): Boolean =
        settingsState.current.adultContentEnabled

    private fun Element.mangaPath(): String? {
        val href = absUrl("href").takeIf { it.startsWith("$baseUrl/") } ?: return null
        val path = href.normalizePath()
        if (path.trim('/').count { it == '/' } != 1) return null
        mangaPrefix = path.trimStart('/').substringBefore('/')
        return path
    }

    // Older library entries used /manga/. Obtain the live prefix from a title
    // link instead of embedding the current site-specific path in the app.
    private fun currentMangaPath(path: String): String {
        val normalized = normalizeStoredPath(path)
        if (!normalized.startsWith("/manga/")) return normalized
        if (mangaPrefix == null) {
            getDocument("/").selectFirst(".page-item-detail .post-title a[href]")?.mangaPath()
        }
        val prefix = mangaPrefix ?: return normalized
        return normalized.replaceFirst("/manga/", "/$prefix/")
    }

    private fun pagePath(page: Int): String {
        return if (page <= 1) "/" else "/page/$page/"
    }

    private fun nextPage(document: Document): String? =
        document.selectFirst("a.nextpostslink[href], .wp-pagenavi a.next[href]")?.absUrl("href")
            ?.takeIf { it.startsWith("$baseUrl/") && it != document.location() }

    private fun getDocument(path: String): Document {
        val url = path.toAbsoluteUrl()
        require(url.startsWith("$baseUrl/"))
        val document = try {
            if (hasBrowserClearance(url)) loadBrowserDocument(appContext, url) else requestDocument(url)
        } catch (challenge: BrowserChallenge) {
            throw BrowserChallenge(challenge.url, WELCOME_TITLE)
        }
        if (document.title() == WELCOME_TITLE) throw BrowserChallenge(url, WELCOME_TITLE)
        return document
    }

    private fun requestDocument(url: String): Document {
        val request = Request.Builder()
            .url(url)
            .header("User-Agent", USER_AGENT)
            .header("Referer", baseUrl)
            .build()
        client.newCall(request).execute().use { response ->
            if (!response.isSuccessful) throw IOException("Manhwa Latino returned HTTP ${response.code}")
            return Jsoup.parse(response.body.string(), response.request.url.toString())
        }
    }

    private fun String.normalizePath(): String {
        return normalizeStoredPath(this)
    }

    private fun String.toAbsoluteUrl(): String {
        val trimmed = trim()
        return when {
            trimmed.startsWith("http://") || trimmed.startsWith("https://") -> trimmed
            trimmed.startsWith("//") -> "https:$trimmed"
            else -> "$baseUrl${if (trimmed.startsWith("/")) trimmed else "/$trimmed"}"
        }
    }

    private fun String.capitalizeChapterLabel(): String {
        return split(' ')
            .joinToString(" ") { token ->
                token.lowercase().replaceFirstChar { it.uppercase() }
            }
    }

    private data class SearchPage(
        val term: String,
        val adult: Boolean,
        val offset: Int,
        val items: List<MangaSummary>,
        val next: String?,
    )

    private data class ParsedMangaCard(
        val manga: MangaSummary,
        val latestChapterPath: String?,
    )
}

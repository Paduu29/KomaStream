package com.paudinc.komastream.provider.providers

import android.content.Context
import com.paudinc.komastream.data.model.*
import com.paudinc.komastream.provider.MangaProvider
import com.paudinc.komastream.utils.MangaFireWebViewResolver
import com.paudinc.komastream.utils.normalizeStoredPath
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import okhttp3.OkHttpClient
import okhttp3.Request
import org.json.JSONArray
import org.json.JSONObject
import org.jsoup.Jsoup
import java.time.Instant
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import java.util.Locale
import java.io.IOException

class MangaFireProvider(
    context: Context? = null,
    private val client: OkHttpClient = OkHttpClient(),
) : MangaProvider {
    private val browserResolver = context?.let { MangaFireWebViewResolver(it.applicationContext, client) }
    override val id: String = "mangafire-en"
    override val displayName: String = "MangaFire"
    override val language: AppLanguage = AppLanguage.EN
    override val websiteUrl: String = BASE_URL
    override val logoUrl: String = "$BASE_URL/images/icons/favicon.svg"

    override fun fetchHomeFeed(): HomeFeed {
        val (latest, trending) = getResponses(
            latestTitlesUrl(1),
            "$API_URL/titles/top?type=popular&days=1&limit=$HOME_PAGE_SIZE",
        )
        val latestTitles = latest.getJSONArray("data").toMangaSummaries()
        val trendingTitles = trending.getJSONArray("data").toMangaSummaries()
        val latestUpdates = emptyList<ChapterSummary>()

        val sections = listOf(
            HomeFeedSection(
                id = "trending",
                title = "Trending",
                type = HomeSectionType.MANGAS,
                mangas = trendingTitles,
            ),
            HomeFeedSection(
                id = "latest-titles",
                title = "Latest Updates",
                type = HomeSectionType.MANGAS,
                mangas = latestTitles,
            ),
            HomeFeedSection(
                id = "latest-chapters",
                title = "Latest Chapters",
                type = HomeSectionType.CHAPTERS,
                chapters = latestUpdates,
            ),
        ).filter { it.mangas.isNotEmpty() || it.chapters.isNotEmpty() }

        return HomeFeed(
            latestUpdates = latestUpdates,
            popularChapters = latestUpdates,
            popularMangas = trendingTitles,
            sections = sections,
        )
    }

    override fun fetchHomeSectionPage(sectionId: String, page: Int): HomeSectionPageResult? =
        when (sectionId) {
            "latest-titles" -> getResponses(latestTitlesUrl(page)).single().let { result ->
                HomeSectionPageResult(
                    type = HomeSectionType.MANGAS,
                    mangas = result.getJSONArray("data").toMangaSummaries(),
                    hasMore = result.optJSONObject("meta")?.optBoolean("has_more") == true,
                )
            }
            else -> null
        }

    override fun fetchCatalogFilterOptions(): CatalogFilterOptions {
        val data = getResponses("$API_URL/filter-options").single().getJSONObject("data")
        return CatalogFilterOptions(
            categories = data.optJSONArray("genres").toCategoryOptions("genres") +
                data.optJSONArray("themes").toCategoryOptions("themes") +
                data.optJSONArray("demographics").toCategoryOptions("demographics") +
                data.optJSONArray("formats").toCategoryOptions("formats"),
            sortOptions = data.optJSONArray("sorts").toFilterOptions(),
            statusOptions = data.optJSONArray("statuses").toFilterOptions(),
        )
    }

    override fun searchCatalog(
        query: String,
        categoryIds: List<String>,
        sortBy: String,
        broadcastStatus: String,
        onlyFavorites: Boolean,
        skip: Int,
        take: Int
    ): CatalogSearchResult {
        val limit = take.coerceAtLeast(BROWSE_PAGE_SIZE)
        val page = (skip / limit) + 1
        val localSkip = skip % limit
        val url = "$API_URL/titles".toHttpUrl().newBuilder()
            .addQueryParameter("page", page.toString())
            .addQueryParameter("limit", limit.toString())
            .addQueryParameter("with_total", "1")
            .apply {
                if (query.isNotBlank()) addQueryParameter("keyword", query)
                addSortQuery(sortBy.ifBlank { if (query.isBlank()) DEFAULT_SORT else "relevance:desc" })
                categoryIds.forEach { addCategoryQuery(it) }
                if (broadcastStatus.isNotBlank()) addQueryParameter("statuses[]", broadcastStatus)
            }
            .build()
            .toString()
        val response = getResponses(url, referer = "$BASE_URL/browse").single()
        val pageItems = response.getJSONArray("data").toMangaSummaries()
        val meta = response.optJSONObject("meta")
        return CatalogSearchResult(
            items = pageItems.drop(localSkip).take(take),
            hasMore = meta?.optBoolean("has_more") == true || localSkip + take < pageItems.size,
        )
    }

    override fun fetchMangaDetail(detailPath: String): MangaDetail {
        val normalizedPath = normalizePath(detailPath)
        val titleId = extractTitleId(normalizedPath)
        val absoluteDetailUrl = toAbsoluteUrl(normalizedPath)
        val (titleResponse, chaptersResponse) = getResponses(
            "$API_URL/titles/$titleId",
            "$API_URL/titles/$titleId/chapters?language=en&order=desc&page=1&limit=100&with_total=1",
            referer = absoluteDetailUrl,
        )
        val title = titleResponse.getJSONObject("data")
        val titlePath = normalizePath(title.optString("url").ifBlank { normalizedPath })
        val chapters = chaptersResponse.toMangaChapters(titlePath)
        val coverUrl = title.optJSONObject("poster")?.optString("large").orEmpty()
            .ifBlank { title.optJSONObject("poster")?.optString("medium").orEmpty() }
        val synopsis = Jsoup.parseBodyFragment(title.optString("synopsis_html")).text().trim()
        val alternateTitles = title.optJSONArray("alt_titles").toStringList().take(5)
        val genres = title.optJSONArray("genres").toNameList()
        val description = listOf(
            synopsis,
            alternateTitles.takeIf { it.isNotEmpty() }?.joinToString(prefix = "Also known as: "),
            genres.takeIf { it.isNotEmpty() }?.joinToString(prefix = "Genres: "),
        ).filterNotNull().filter { it.isNotBlank() }.joinToString("\n\n").ifBlank { "No description" }

        return MangaDetail(
            providerId = id,
            identification = title.optString("id").ifBlank { titleId },
            title = title.optString("title").ifBlank { normalizedPath.substringAfterLast('/').substringAfter('-') },
            detailPath = titlePath,
            coverUrl = coverUrl,
            bannerUrl = coverUrl,
            description = description,
            status = title.optString("status").toDisplayLabel(),
            publicationDate = title.opt("year")?.toString().orEmpty().takeIf { it != "null" }.orEmpty(),
            periodicity = title.optString("type").toDisplayLabel(),
            chapters = chapters,
        )
    }

    override fun fetchReaderData(chapterPath: String): ReaderData {
        val normalizedPath = normalizePath(chapterPath)
        val chapterId = extractChapterId(normalizedPath)
        val data = getResponses("$API_URL/chapters/$chapterId", referer = toAbsoluteUrl(normalizedPath))
            .single().getJSONObject("data")
        val title = data.optJSONObject("title") ?: JSONObject()
        val titlePath = normalizePath(title.optString("url"))
        val chapterNumber = data.opt("number")?.toString().orEmpty()
        val chapterName = if (data.isNull("name")) "" else data.optString("name")
        val chapterLabel = buildChapterLabel(chapterNumber, chapterName)

        return ReaderData(
            providerId = id,
            mangaTitle = title.optString("name").ifBlank { title.optString("title") },
            mangaDetailPath = titlePath,
            chapterTitle = chapterLabel,
            chapterPath = normalizedPath,
            previousChapterPath = data.optJSONObject("prev")?.optString("url")?.let(::normalizePath),
            nextChapterPath = data.optJSONObject("next")?.optString("url")?.let(::normalizePath),
            pages = data.getJSONObject("pages").getJSONArray("items").toReaderPages(),
        )
    }

    override fun downloadBytes(url: String, referer: String?): ByteArray {
        val request = Request.Builder()
            .url(url)
            .header("User-Agent", USER_AGENT)
            .header("Accept", "image/avif,image/webp,image/png,image/svg+xml,image/*,*/*;q=0.8")
            .header("Referer", "$BASE_URL/")
            .build()
        client.newCall(request).execute().use { response ->
            if (!response.isSuccessful) throw IOException("MangaFire image returned HTTP ${response.code}")
            return response.body.bytes()
        }
    }

    private fun JSONObject.toMangaChapters(detailPath: String): List<MangaChapter> {
        val items = getJSONArray("data")
        return buildList {
            for (index in 0 until items.length()) {
                items.optJSONObject(index)?.toMangaChapter(detailPath)?.let(::add)
            }
        }.distinctBy { it.id }
            .sortedByDescending { it.chapterNumberUrl.toDoubleOrNull() ?: 0.0 }
    }

    private fun latestTitlesUrl(page: Int) =
        "$API_URL/titles?sort=hot&page=${page.coerceAtLeast(1)}&limit=$HOME_PAGE_SIZE"

    private fun getResponses(vararg urls: String, referer: String = BASE_URL): List<JSONObject> =
        browserResolver?.fetchResponses(urls.toList(), referer)
            ?: throw IOException("MangaFire requires a browser session")

    private fun okhttp3.HttpUrl.Builder.addSortQuery(sortBy: String) {
        val field = sortBy.substringBefore(':').ifBlank { "chapter_updated_at" }
        val direction = sortBy.substringAfter(':', "desc").ifBlank { "desc" }
        addQueryParameter("order[$field]", direction)
    }

    private fun okhttp3.HttpUrl.Builder.addCategoryQuery(categoryId: String) {
        val group = categoryId.substringBefore(':', "genres")
        val value = categoryId.substringAfter(':', categoryId)
        val parameter = when (group) {
            "themes" -> "theme_ids[]"
            "demographics" -> "demographics[]"
            "formats" -> "genres_in[]"
            else -> "genres_in[]"
        }
        addQueryParameter(parameter, value)
    }

    private fun JSONArray?.toMangaSummaries(): List<MangaSummary> =
        buildList {
            val source = this@toMangaSummaries ?: return@buildList
            for (index in 0 until source.length()) {
                val item = source.optJSONObject(index) ?: continue
                item.toMangaSummary()?.let(::add)
            }
        }

    private fun JSONObject.toMangaSummary(): MangaSummary? {
        val title = optString("title").trim()
        val detailPath = normalizePath(optString("url"))
        if (title.isBlank() || detailPath.isBlank()) return null
        val poster = optJSONObject("poster")
        return MangaSummary(
            providerId = id,
            title = title,
            detailPath = detailPath,
            coverUrl = poster?.optString("medium").orEmpty().ifBlank { poster?.optString("large").orEmpty() },
            contentType = optString("type").toDisplayLabel(),
            status = optString("status").toDisplayLabel(),
            periodicity = opt("year")?.toString().orEmpty().takeIf { it != "null" }.orEmpty(),
            latestPublication = formatTimestamp(optLong("chapter_updated_at")),
            chaptersCount = optString("latest_chapter").takeUnless { isNull("latest_chapter") }.orEmpty(),
            rating = optString("rated_avg").takeUnless { isNull("rated_avg") }.orEmpty(),
        )
    }

    private fun JSONObject.toMangaChapter(detailPath: String): MangaChapter {
        val number = opt("number")?.toString().orEmpty()
        val name = if (isNull("name")) "" else optString("name")
        val chapterId = getString("id")
        return MangaChapter(
            id = chapterId,
            chapterLabel = buildChapterLabel(number, name),
            chapterNumberUrl = number,
            path = chapterPath(detailPath = detailPath, chapterId = chapterId),
            pagesCount = 0,
            registrationDate = formatTimestamp(optLong("created_at", 0L)),
            languageCode = optString("language"),
            languageLabel = optString("language").uppercase(Locale.ROOT),
            uploaderLabel = optString("type").toDisplayLabel(),
        )
    }

    private fun JSONArray?.toReaderPages(): List<ReaderPage> =
        buildList {
            val source = this@toReaderPages ?: return@buildList
            for (index in 0 until source.length()) {
                val item = source.optJSONObject(index) ?: continue
                val imageUrl = item.optString("url")
                if (imageUrl.isBlank()) continue
                add(
                    ReaderPage(
                        id = (index + 1).toString(),
                        numberLabel = (index + 1).toString(),
                        imageUrl = imageUrl,
                    )
                )
            }
        }

    private fun JSONArray?.toCategoryOptions(group: String): List<CategoryOption> =
        buildList {
            val source = this@toCategoryOptions ?: return@buildList
            for (index in 0 until source.length()) {
                val item = source.optJSONObject(index) ?: continue
                val value = item.opt("id")?.toString().orEmpty()
                val label = item.optString("name")
                if (value.isNotBlank() && label.isNotBlank()) add(CategoryOption("$group:$value", label))
            }
        }

    private fun JSONArray?.toFilterOptions(): List<FilterOption> =
        buildList {
            val source = this@toFilterOptions ?: return@buildList
            for (index in 0 until source.length()) {
                val item = source.optJSONObject(index) ?: continue
                val value = item.optString("value")
                val label = item.optString("label")
                if (value.isNotBlank() && label.isNotBlank()) add(FilterOption(value, label))
            }
        }

    private fun JSONArray?.toStringList(): List<String> =
        buildList {
            val source = this@toStringList ?: return@buildList
            for (index in 0 until source.length()) {
                val value = source.optString(index).trim()
                if (value.isNotBlank()) add(value)
            }
        }

    private fun JSONArray?.toNameList(): List<String> =
        buildList {
            val source = this@toNameList ?: return@buildList
            for (index in 0 until source.length()) {
                val value = source.optJSONObject(index)?.optString("title")
                    ?: source.optJSONObject(index)?.optString("name")
                    ?: ""
                if (value.isNotBlank()) add(value)
            }
        }

    private fun chapterPath(detailPath: String, chapterId: String): String =
        mangaFireChapterPath(normalizePath(detailPath), chapterId)

    private fun buildChapterLabel(number: String, name: String): String =
        listOf(
            number.takeIf { it.isNotBlank() }?.let { "Chapter $it" },
            name.takeIf { it.isNotBlank() },
        ).filterNotNull().joinToString(" - ").ifBlank { "Chapter" }

    private fun extractTitleId(path: String): String =
        normalizePath(path)
            .substringAfter("/title/", "")
            .substringBefore('/')
            .substringBefore('-')
            .ifBlank { path.substringAfterLast('.').substringBefore('/') }

    private fun extractChapterId(path: String): String =
        normalizePath(path)
            .substringAfterLast('/')
            .substringBefore('-')
            .takeIf { it.all(Char::isDigit) }
            ?: path.substringAfterLast('/').substringBefore('.')

    private fun formatTimestamp(timestamp: Long): String =
        if (timestamp <= 0L) {
            ""
        } else {
            DATE_FORMATTER.format(Instant.ofEpochSecond(timestamp))
        }

    private fun String.toDisplayLabel(): String =
        replace('_', ' ')
            .split(' ')
            .filter { it.isNotBlank() }
            .joinToString(" ") { part ->
                part.replaceFirstChar { char ->
                    if (char.isLowerCase()) char.titlecase(Locale.ROOT) else char.toString()
                }
            }

    private fun toAbsoluteUrl(path: String): String =
        if (path.startsWith("http://") || path.startsWith("https://")) path else "$BASE_URL${normalizePath(path)}"

    private fun normalizePath(path: String): String {
        if (path.isBlank()) return ""
        val parsed = path.toHttpUrlOrNull()
        return when {
            parsed != null -> normalizeStoredPath(parsed.encodedPath)
            path.startsWith("/") -> normalizeStoredPath(path)
            else -> normalizeStoredPath("/$path")
        }
    }

    private companion object {
        private const val BASE_URL = "https://mangafire.to"
        private const val API_URL = "$BASE_URL/api/v2"
        private const val USER_AGENT =
            "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/122.0.0.0 Safari/537.36"
        private const val HOME_PAGE_SIZE = 30
        private const val BROWSE_PAGE_SIZE = 30
        private const val DEFAULT_SORT = "chapter_updated_at:desc"
        private val DATE_FORMATTER: DateTimeFormatter =
            DateTimeFormatter.ofPattern("yyyy-MM-dd").withZone(ZoneId.systemDefault())
    }
}

internal fun mangaFireChapterPath(detailPath: String, chapterId: String): String =
    "${detailPath.trimEnd('/')}/chapter/$chapterId"

package com.paudinc.komastream.provider.providers

import com.paudinc.komastream.data.model.AppLanguage
import com.paudinc.komastream.data.model.CatalogFilterOptions
import com.paudinc.komastream.data.model.CatalogSearchResult
import com.paudinc.komastream.data.model.CategoryOption
import com.paudinc.komastream.data.model.FilterOption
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
import com.paudinc.komastream.provider.MangaProvider
import com.paudinc.komastream.provider.withBrowserSession
import com.paudinc.komastream.utils.LibrarySettingsState
import com.paudinc.komastream.utils.normalizeStoredPath
import java.io.IOException
import java.util.concurrent.Callable
import java.util.concurrent.Executors
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import org.json.JSONArray
import org.json.JSONObject

class MangaBallProvider(
    private val settingsState: LibrarySettingsState,
    baseClient: OkHttpClient = OkHttpClient(),
) : MangaProvider {
    companion object {
        const val PROVIDER_ID = "mangaball-en"
        const val PREF_MANGABALL_ADULT_CONTENT = "mangaballAdultContentEnabled"
        private const val API_URL = "https://api.mangaball.net/api/v1"
        internal const val IMAGE_HOST = "bulbasaur.poke-black-and-white.net"
        private const val HOME_PAGE_SIZE = 24
        private val RESOURCE_ID = Regex("""(?:^|[-/])([a-f0-9]{24})(?=[-/]|$)""")
        private const val HOME_FEED_CACHE_MS = 2 * 60 * 1000L
        private const val FILTER_CACHE_MS = 30 * 60 * 1000L
        const val USER_AGENT = BROWSER_USER_AGENT
        private val HOME_FEED_EXECUTOR = Executors.newFixedThreadPool(5)
    }

    override val id: String = PROVIDER_ID
    override val displayName: String = "MangaBall"
    override val language: AppLanguage = AppLanguage.MULTI
    override val websiteUrl: String = "https://mangaball.net"
    override val logoUrl: String = "$websiteUrl/images/favicon.png"

    private val client = baseClient.withBrowserSession("mangaball.net", IMAGE_HOST)
    @Volatile
    private var homeFeedCache: TimedValue<HomeFeed>? = null
    @Volatile
    private var catalogFilterCache: TimedValue<CatalogFilterOptions>? = null

    override fun fetchHomeFeed(): HomeFeed {
        val adultContentEnabled = isAdultContentEnabled()
        homeFeedCache?.takeIf { it.isValidFor(adultContentEnabled, HOME_FEED_CACHE_MS) }?.let { return it.value }
        val latestFuture = loadSection("latest-updates")
        val recommendedFuture = loadSection("recommended")
        val popularFuture = loadSection("popular")
        val featuredFuture = loadSection("featured")
        val latestUpdates = latestFuture.get()
        val recommended = recommendedFuture.get()
        val popular = popularFuture.get()
        val featured = featuredFuture.get()

        return HomeFeed(
            latestUpdates = emptyList(),
            popularChapters = emptyList(),
            popularMangas = popular.ifEmpty { recommended },
            sections = listOfNotNull(
                featured.takeIf { it.isNotEmpty() }?.let {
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
                        type = HomeSectionType.MANGAS,
                        mangas = latestUpdates,
                    )
                },
                recommended.takeIf { it.isNotEmpty() }?.let {
                    HomeFeedSection(
                        id = "recommended",
                        title = "Recommended",
                        type = HomeSectionType.MANGAS,
                        mangas = it,
                    )
                },
                popular.takeIf { it.isNotEmpty() }?.let {
                    HomeFeedSection(
                        id = "popular",
                        title = "Popular",
                        type = HomeSectionType.MANGAS,
                        mangas = it,
                    )
                },
            ),
        ).also { homeFeedCache = TimedValue(adultContentEnabled, it) }
    }

    override fun fetchCatalogFilterOptions(): CatalogFilterOptions {
        val adultContentEnabled = isAdultContentEnabled()
        catalogFilterCache?.takeIf { it.isValidFor(adultContentEnabled, FILTER_CACHE_MS) }?.let { return it.value }
        return CatalogFilterOptions(
            // /tag/get-grouped IDs support multiple selections, unlike the single "type" filter.
            categories = listOf(
                CategoryOption("68ecab1e07ec62d87e627806", "Manga"),
                CategoryOption("68ecab3b07ec62d87e627809", "Manhwa"),
                CategoryOption("68ecab4807ec62d87e62780b", "Manhua"),
                CategoryOption("685148eb15e8b86aae68e56c", "One Shot"),
            ),
            sortOptions = listOf(
                FilterOption("updated_chapters_desc", "Latest"),
                FilterOption("name_asc", "A \u2192 Z"),
                FilterOption("name_desc", "Z \u2192 A"),
                FilterOption("views_desc", "Most viewed"),
                FilterOption("rating_desc", "Top rated"),
            ),
            statusOptions = listOf(
                FilterOption("any", "Any"),
                FilterOption("Ongoing", "Ongoing"),
                FilterOption("Completed", "Completed"),
                FilterOption("Hiatus", "Hiatus"),
            ),
        ).also { catalogFilterCache = TimedValue(adultContentEnabled, it) }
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
        val limit = take.coerceAtLeast(1)
        val sort = when (sortBy) {
            "views_desc" -> "views"
            "rating_desc" -> "rating"
            "name_asc", "name_desc" -> "name"
            else -> "lastupdate"
        }
        val response = requestJson(
            "title/search-advanced",
            "keyword" to query.trim(),
            "page" to (skip / limit + 1).toString(),
            "limit" to limit.toString(),
            "sort_by" to sort,
            "sort_order" to if (sortBy == "name_asc") "asc" else "desc",
            "status" to broadcastStatus.lowercase().takeUnless { it == "any" },
            "included_tags" to categoryIds.joinToString(","),
            "tag_mode" to "or".takeIf { categoryIds.isNotEmpty() },
            "adult_mode" to adultMode(),
        )
        return CatalogSearchResult(response.mangas(), response.hasMore())
    }

    private fun loadSection(sectionId: String) =
        HOME_FEED_EXECUTOR.submit(Callable { fetchHomeSectionPage(sectionId, 1)?.mangas.orEmpty() })

    override fun fetchHomeSectionPage(sectionId: String, page: Int): HomeSectionPageResult? {
        val endpoint = when (sectionId) {
            "latest-updates" -> "recently-updated"
            "popular" -> "search-advanced"
            "featured", "recommended" -> if (page == 1) sectionId else return null
            else -> return null
        }
        val response = requestJson(
            "title/$endpoint",
            "limit" to HOME_PAGE_SIZE.toString(),
            "page" to page.toString().takeIf { sectionId == "latest-updates" || sectionId == "popular" },
            "sort_by" to "views".takeIf { sectionId == "popular" },
            "sort_order" to "desc".takeIf { sectionId == "popular" },
            "adult_mode" to adultMode(),
        )
        return HomeSectionPageResult(
            type = HomeSectionType.MANGAS,
            mangas = response.mangas(),
            hasMore = response.hasMore(),
        )
    }

    override fun fetchMangaDetail(detailPath: String): MangaDetail {
        val normalizedPath = normalizeStoredPath(detailPath)
        val titleId = resourceId(normalizedPath)
        val title = requestJson("title/detail/$titleId").getJSONObject("data")
        val cover = title.coverUrl()
        val listing = requestJson(
            "chapter/chapter-listing-by-title-id",
            body = JSONObject().put("title_id", titleId),
        ).getJSONArray("data")
        return MangaDetail(
            providerId = id,
            identification = titleId,
            title = title.getString("name"),
            detailPath = normalizedPath,
            coverUrl = cover,
            bannerUrl = cover,
            description = title.optJSONArray("description")?.optString(0).orEmpty().ifBlank { "No description" },
            status = title.optString("status"),
            publicationDate = title.optString("date_published"),
            periodicity = "",
            chapters = parseChapters(listing),
        )
    }

    private fun parseChapters(chapters: JSONArray): List<MangaChapter> = buildList(chapters.length()) {
        for (index in 0 until chapters.length()) {
            val chapter = chapters.getJSONObject(index)
            val chapterId = chapter.getString("id")
            val number = chapter.optString("number")
            add(
                MangaChapter(
                    id = chapterId,
                    chapterLabel = chapter.optString("name").ifBlank { number },
                    chapterNumberUrl = number,
                    path = "/chapter-detail/$chapterId",
                    pagesCount = chapter.optInt("pages"),
                    registrationDate = chapter.optString("created_at"),
                    languageCode = chapter.optString("lang").lowercase(),
                    uploaderLabel = chapter.optString("group_name"),
                )
            )
        }
    }

    override fun fetchReaderData(chapterPath: String): ReaderData {
        val normalizedPath = normalizeStoredPath(chapterPath)
        val data = requestJson(
            "chapter-detail",
            "chapter_id" to resourceId(normalizedPath),
        ).getJSONObject("data")
        val chapter = data.getJSONObject("chapter")
        val title = data.getJSONObject("title")
        val images = chapter.getJSONArray("pages")
        val pages = buildList(images.length()) {
            for (index in 0 until images.length()) {
                val imageUrl = images.getString(index)
                if (imageUrl.isBlank()) continue
                add(
                    ReaderPage(
                        id = imageUrl.substringAfterLast('/').substringBefore('?'),
                        numberLabel = (index + 1).toString(),
                        imageUrl = imageUrl,
                    )
                )
            }
        }
        return ReaderData(
            providerId = id,
            mangaTitle = title.getString("name"),
            mangaDetailPath = title.detailPath(),
            chapterTitle = chapter.optString("name").ifBlank { chapter.optString("number") },
            chapterPath = normalizedPath,
            previousChapterPath = chapter.adjacentChapterPath("prev_chapter"),
            nextChapterPath = chapter.adjacentChapterPath("next_chapter"),
            pages = pages,
        )
    }

    private fun JSONObject.adjacentChapterPath(key: String): String? =
        optJSONObject(key)?.optString("id")?.takeIf { it.isNotBlank() }?.let { "/chapter-detail/$it" }

    // Saved links may have the slug before the ID, while the current routes put the ID first.
    private fun resourceId(path: String): String =
        RESOURCE_ID.find(path.substringBefore('?'))?.groupValues?.get(1)
            ?: throw IOException("Missing MangaBall ID in $path")

    private fun JSONObject.detailPath(): String {
        val slug = optString("slug")
        val titleId = getString("id")
        return if (slug.isBlank()) "/title-detail/$titleId" else "/title-detail/$titleId-$slug"
    }

    private fun JSONObject.coverUrl(): String {
        val image = optJSONObject("image") ?: return ""
        val path = image.optJSONObject("cover")?.optString("path").orEmpty().replace('\\', '/')
        return if (path.isBlank()) image.optString("file") else "https://$IMAGE_HOST/covers/$path"
    }

    private fun JSONObject.mangas(): List<MangaSummary> {
        val items = getJSONArray("data")
        return buildList(items.length()) {
            for (index in 0 until items.length()) {
                val item = items.getJSONObject(index)
                add(
                    MangaSummary(
                        providerId = id,
                        title = item.getString("name"),
                        detailPath = item.detailPath(),
                        coverUrl = item.coverUrl(),
                        status = item.optString("status"),
                        latestPublication = item.optString("updated_at"),
                    )
                )
            }
        }
    }

    private fun JSONObject.hasMore(): Boolean {
        val pagination = optJSONObject("pagination") ?: return false
        return pagination.optInt("page", 1) < pagination.optInt("total_pages", 1)
    }

    private fun isAdultContentEnabled(): Boolean = settingsState.current.adultContentEnabled

    private fun adultMode(): String = if (isAdultContentEnabled()) "all" else "no_18"

    private fun requestJson(
        endpoint: String,
        vararg params: Pair<String, String?>,
        body: JSONObject? = null,
    ): JSONObject {
        val url = "$API_URL/$endpoint".toHttpUrl().newBuilder().apply {
            params.forEach { (key, value) ->
                if (!value.isNullOrBlank()) addQueryParameter(key, value)
            }
        }.build()
        val request = Request.Builder()
            .url(url)
            .header("User-Agent", USER_AGENT)
            .header("Referer", "$websiteUrl/")
            .header("Origin", websiteUrl)
            .apply {
                // This endpoint rejects the charset parameter added by String.toRequestBody.
                if (body != null) post(body.toString().toByteArray().toRequestBody("application/json".toMediaType()))
            }
            .build()
        client.newCall(request).execute().use { response ->
            if (!response.isSuccessful) {
                throw IOException("MangaBall returned HTTP ${response.code} for $endpoint")
            }
            return JSONObject(response.body?.string().orEmpty())
        }
    }

    override fun downloadBytes(url: String, referer: String?): ByteArray {
        val request = Request.Builder()
            .url(url)
            .header("User-Agent", USER_AGENT)
            .header("Referer", "$websiteUrl/")
            .build()
        client.newCall(request).execute().use { response ->
            if (!response.isSuccessful) {
                throw IOException("MangaBall returned HTTP ${response.code} for ${request.url}")
            }
            return response.body.bytes()
        }
    }

    override fun invalidateCaches() {
        homeFeedCache = null
        catalogFilterCache = null
    }

    private data class TimedValue<T>(
        val adultContentEnabled: Boolean,
        val value: T,
        val cachedAtMillis: Long = System.currentTimeMillis(),
    ) {
        fun isValidFor(expectedAdultContentEnabled: Boolean, maxAgeMillis: Long): Boolean =
            adultContentEnabled == expectedAdultContentEnabled &&
                System.currentTimeMillis() - cachedAtMillis <= maxAgeMillis
    }
}

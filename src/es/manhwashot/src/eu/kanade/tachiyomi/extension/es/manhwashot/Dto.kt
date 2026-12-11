package eu.kanade.tachiyomi.extension.es.manhwashot

import eu.kanade.tachiyomi.source.model.SManga
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonPrimitive

@Serializable
class SeriesItemDto(
    val slug: String,
    val title: String,
    private val cover: String? = null,
) {
    fun toSManga(baseUrl: String): SManga = SManga.create().apply {
        url = "/manga/$slug/"
        title = this@SeriesItemDto.title
        thumbnail_url = resolveCoverUrl(baseUrl, cover)
    }
}

@Serializable
class RankingPageDto(
    val page: String = "",
    val error: JsonElement? = null,
    val all: List<SeriesItemDto> = emptyList(),
    val month: List<SeriesItemDto> = emptyList(),
    val week: List<SeriesItemDto> = emptyList(),
)

@Serializable
class PaginatedListPageDto(
    val page: String = "",
    val error: JsonElement? = null,
    val n: Int = 1,
    val pages: Int = 1,
    val items: List<SeriesItemDto> = emptyList(),
)

@Serializable
class GenreDto(
    val name: String,
)

@Serializable
class SeriesDetailDto(
    val slug: String,
    val title: String,
    val cover: String? = null,
    val status: String? = null,
    val description: String? = null,
    val genres: List<GenreDto> = emptyList(),
) {
    fun toSManga(baseUrl: String, effectiveSlug: String = slug): SManga = SManga.create().apply {
        url = "/manga/$effectiveSlug/"
        title = this@SeriesDetailDto.title
        thumbnail_url = resolveCoverUrl(baseUrl, cover)
        description = this@SeriesDetailDto.description?.trim()?.ifEmpty { null }
        genre = genres.mapNotNull { it.name.trim().ifEmpty { null } }.joinToString().ifEmpty { null }
        status = when (this@SeriesDetailDto.status?.lowercase()) {
            "on-going" -> SManga.ONGOING
            "end" -> SManga.COMPLETED
            "on-hold" -> SManga.ON_HIATUS
            "canceled" -> SManga.CANCELLED
            else -> SManga.UNKNOWN
        }
        initialized = true
    }
}

@Serializable
class SeriesPageDto(
    val page: String = "",
    val error: JsonElement? = null,
    val m: SeriesDetailDto? = null,
    val chapters: List<JsonPrimitive> = emptyList(),
    val chDates: Map<String, Long> = emptyMap(),
)

@Serializable
class SearchApiResponseDto(
    val results: List<SeriesItemDto> = emptyList(),
)

@Serializable
class LockNoticeDto(
    val level: String? = null,
)

@Serializable
class ChapterPageDto(
    val page: String = "",
    val error: JsonElement? = null,
    val num: JsonPrimitive? = null,
    val images: List<String> = emptyList(),
    val allowed: Boolean = true,
    val lockNotice: LockNoticeDto? = null,
    val postId: Int = 0,
    val windowN: Int = 0,
    val pgCount: Int = 0,
    val pgUrls: List<String> = emptyList(),
    val pgKey: String = "",
)

@Serializable
class PgUrlsRequest(
    val postId: Int,
    val chapter: JsonPrimitive,
)

@Serializable
class PgUrlsResponse(
    val urls: List<String> = emptyList(),
    val key: String = "",
    val error: String? = null,
)

@Serializable
class PgSeenRequest(
    val postId: Int,
    val chapter: JsonPrimitive,
    val idx: Int,
)

@Serializable
class PgSeenResponse(
    val limit: Int? = null,
)

private fun resolveCoverUrl(baseUrl: String, raw: String?): String? {
    val trimmed = raw?.trim().orEmpty()
    if (trimmed.isEmpty()) return null
    return if (trimmed.startsWith("http://") || trimmed.startsWith("https://")) {
        trimmed
    } else {
        baseUrl + if (trimmed.startsWith("/")) trimmed else "/$trimmed"
    }
}

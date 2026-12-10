package com.anilocal.app.domain.repo

import com.anilocal.app.domain.model.AnimeDetail
import com.anilocal.app.domain.model.AnimeSummary
import com.anilocal.app.domain.model.BrowseSort
import com.anilocal.app.domain.model.ContinueWatching
import com.anilocal.app.domain.model.HomeCatalog
import com.anilocal.app.domain.model.Season
import com.anilocal.app.domain.model.SkipMarker
import com.anilocal.app.domain.model.VideoStream
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope

/** Catalog/browse/detail — backed by AniList (public metadata), not the stream source. */
interface CatalogRepository {
    suspend fun popular(page: Int = 1): List<AnimeSummary>
    suspend fun search(query: String): List<AnimeSummary>
    suspend fun detail(animeId: String): AnimeDetail

    /**
     * The seasons of the franchise [animeId] is part of: its main TV/ONA entries along the
     * prequel/sequel chain (walked through any movies or OVAs between them), in release order.
     * Empty when the franchise has fewer than two. [animeId] itself is in the list only when it is
     * one of those seasons — a movie on the chain gets the list without itself.
     */
    suspend fun seasons(animeId: String): List<Season>

    // Home rows
    suspend fun trending(page: Int = 1): List<AnimeSummary>
    suspend fun popularThisSeason(page: Int = 1): List<AnimeSummary>
    suspend fun topAiring(page: Int = 1): List<AnimeSummary>
    suspend fun allTimePopular(page: Int = 1): List<AnimeSummary>
    suspend fun upcoming(page: Int = 1): List<AnimeSummary>

    suspend fun home(): HomeCatalog = coroutineScope {
        val trending = async { trending() }
        val season = async { popularThisSeason() }
        val airing = async { topAiring() }
        val allTime = async { allTimePopular() }
        val upcoming = async { upcoming() }
        HomeCatalog(trending.await(), season.await(), airing.await(), allTime.await(), upcoming.await())
    }

    // Explore grid
    suspend fun browse(genre: String?, sort: BrowseSort, page: Int = 1): List<AnimeSummary>

    /** Map a MAL anime id to its AniList id (to open MAL-synced items in the detail page). */
    suspend fun anilistIdForMal(malId: Int): String?
}

/**
 * Resolves a playable stream for a title+episode via the active AnimeSource plugin. Takes the whole
 * [AnimeDetail], not just a title string: telling a season apart from its prequel on a source needs
 * the AniList id, every alternative name, and the franchise neighbours.
 */
interface StreamRepository {
    /** Best single stream (highest quality) — used for online playback. */
    suspend fun resolveStream(anime: AnimeDetail, episodeNumber: Int): VideoStream

    /** All available quality variants (highest first) — used by the download quality picker. */
    suspend fun resolveStreams(anime: AnimeDetail, episodeNumber: Int): List<VideoStream>

    /**
     * Start resolving [episodeNumber] in the background because the user is likely to play it next
     * (a title they're partway through). A [resolveStream] for the same episode shortly after is
     * served from this result instead of resolving again. Fire-and-forget; failures are ignored.
     */
    fun prefetch(anime: AnimeDetail, episodeNumber: Int)

    /** Re-resolve live sources and measure media speed, bypassing saved source pins and matches. */
    suspend fun recoverStream(
        anime: AnimeDetail,
        episodeNumber: Int,
        failedStreamUrl: String? = null,
    ): VideoStream
}

/** Opening/ending skip windows — AniSkip-backed. */
interface SkipRepository {
    suspend fun markers(idMal: Int?, episodeNumber: Int, episodeLengthSec: Long): List<SkipMarker>
}

/** "My List" — Room-backed. */
interface LibraryRepository {
    val library: Flow<List<AnimeSummary>>
    suspend fun toggle(item: AnimeSummary)
    fun isSaved(id: String): Flow<Boolean>
}

/** "Continue Watching" — Room-backed watch progress. */
interface ProgressRepository {
    /** Recently-watched items, most recent first, each carrying its resume point. */
    val continueWatching: Flow<List<ContinueWatching>>
    suspend fun save(anime: AnimeSummary, episodeNumber: Int, positionMs: Long, durationMs: Long)
    /** Manually drop an anime from Continue Watching (permanent, unlike dismissing the resume bar). */
    suspend fun remove(animeId: String)
}

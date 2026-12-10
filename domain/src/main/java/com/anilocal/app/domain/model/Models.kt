package com.anilocal.app.domain.model

import kotlinx.serialization.Serializable

/** Lightweight catalog row item. */
@Serializable
data class AnimeSummary(
    val id: String,
    val title: String,
    val posterUrl: String?,
    val idMal: Int? = null,
    val format: String? = null,            // prettified, e.g. "TV", "Movie"
    val episodes: Int? = null,
    val averageScore: Int? = null,         // 0–100, as AniList reports it
    /** Every other name AniList knows it by (romaji, English, synonyms) — see [AnimeDetail.altTitles]. */
    val altTitles: List<String> = emptyList(),
    /** Wide (~1900×400) banner art, when the query asked for it and AniList has one — for wide hero slots. */
    val bannerUrl: String? = null,
    /** Higher-resolution cover than [posterUrl], when the query asked for it — for large hero slots. */
    val posterHdUrl: String? = null,
)

/** A "Continue Watching" entry: an anime plus where the user left off. */
data class ContinueWatching(
    val anime: AnimeSummary,
    val episodeNumber: Int,
    val positionMs: Long,
    val durationMs: Long,
    val updatedAt: Long,
) {
    /** Fraction watched in [0,1], or null when the duration isn't known yet. */
    val fraction: Float?
        get() = if (durationMs > 0) (positionMs.toFloat() / durationMs).coerceIn(0f, 1f) else null
}

/** Full detail for the detail screen. */
@Serializable
data class AnimeDetail(
    val id: String,
    val title: String,
    val posterUrl: String?,
    val bannerUrl: String? = null,
    /** Higher-resolution cover, for large slots (and as banner art when a title has no banner). */
    val posterHdUrl: String? = null,
    val synopsis: String = "",
    val genres: List<String> = emptyList(),
    val idMal: Int? = null,
    val episodes: List<Episode> = emptyList(),
    val format: String? = null,            // prettified, e.g. "TV", "Movie"
    val averageScore: Int? = null,         // 0–100, as AniList reports it
    val status: String? = null,            // prettified, e.g. "Airing"
    val seasonYear: Int? = null,
    val duration: Int? = null,             // minutes per episode
    val studio: String? = null,            // first main studio name
    val related: List<RelatedAnime> = emptyList(),   // franchise neighbors, chronological
    /**
     * Every other name AniList knows this title by — romaji, English, native, synonyms (the display
     * [title] excluded). Stream sources title their entries in any of these, so finding THIS entry
     * (and not its prequel) on a source needs all of them. Empty only for a detail cached before
     * the field existed.
     */
    val altTitles: List<String> = emptyList(),
    /** The romaji name when it differs from the (English-first) [title]; shown small under it on
     *  Details only. Null when identical, absent, or for a detail cached before the field existed. */
    val romajiTitle: String? = null,
)

/**
 * A franchise neighbor of a title (previous/next season, movie, side story…), tagged with how it
 * relates. Lists come pre-sorted chronologically: prequels first, then sequels, then the rest,
 * each group ordered by release date.
 */
@Serializable
data class RelatedAnime(
    val relation: String,                  // prettified, e.g. "Prequel", "Sequel", "Side story"
    val anime: AnimeSummary,
)

/**
 * One season of a franchise: a main (TV/ONA) entry on its prequel/sequel chain, numbered in release
 * order. Every season is its own AniList title, so [anime] opens and plays like any other.
 */
@Serializable
data class Season(
    val number: Int,                       // 1-based, in release order
    val anime: AnimeSummary,
    val year: Int? = null,
    val upcoming: Boolean = false,         // announced, nothing released yet
)

@Serializable
data class Episode(
    val id: String,
    val number: Int,
    val title: String? = null,
    val thumbnailUrl: String? = null,
)

/** What a Source resolves an episode to: a playable stream. */
data class VideoStream(
    val url: String,
    val mimeType: String? = null,          // e.g. application/x-mpegURL for HLS
    val headers: Map<String, String> = emptyMap(),
    val subtitles: List<Subtitle> = emptyList(),
    val quality: String? = null,           // human label, e.g. "1080p"
    val height: Int? = null,               // vertical resolution, for sorting/matching
    // Intro/outro windows the SOURCE published for this exact file (Aniyomi `Video.timestamps`).
    // Aligned to this stream by construction, so they beat AniSkip's crowd-sourced times, which
    // belong to whatever cut the submitter watched (a different pre-roll shifts every timestamp).
    val skips: List<SkipMarker> = emptyList(),
)

@Serializable
data class Subtitle(val url: String, val language: String, val label: String = language)

/** A skip window (opening or ending), in milliseconds. */
@Serializable
data class SkipMarker(
    val type: Type,
    val startMs: Long,
    val endMs: Long,
) {
    enum class Type { INTRO, OUTRO }
}

/**
 * Per type, keep this list's window and take [fallback]'s only for a type this list lacks. Each type
 * is decided independently because sources and AniSkip both routinely know one window but not the
 * other; treating "has any marker" as "has every marker" is what lost outros.
 */
fun List<SkipMarker>.withFallback(fallback: List<SkipMarker>): List<SkipMarker> {
    val have = mapTo(HashSet()) { it.type }
    return this + fallback.filter { it.type !in have }.distinctBy { it.type }
}

/** A selectable stream host/server for an episode (Source decides what these mean). */
data class VideoServer(
    val id: String,
    val name: String,
    val episodeId: String,
)

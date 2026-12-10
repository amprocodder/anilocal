package com.anilocal.app.ui.player

import com.anilocal.app.domain.source.NoSourceInstalledException
import android.content.Context
import android.net.Uri
import android.os.Looper
import android.os.SystemClock
import androidx.annotation.OptIn
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import androidx.media3.common.AudioAttributes
import androidx.media3.common.C
import androidx.media3.common.Format
import androidx.media3.common.MediaItem
import androidx.media3.common.MimeTypes
import androidx.media3.common.PlaybackException
import androidx.media3.common.Player
import androidx.media3.common.TrackGroup
import androidx.media3.common.TrackSelectionOverride
import androidx.media3.common.Tracks
import androidx.media3.common.util.ExperimentalApi
import androidx.media3.common.util.UnstableApi
import androidx.media3.datasource.DataSpec
import androidx.media3.datasource.DefaultHttpDataSource
import androidx.media3.datasource.DefaultDataSource
import androidx.media3.datasource.PlaceholderDataSource
import androidx.media3.datasource.cache.Cache
import androidx.media3.datasource.cache.CacheDataSource
import androidx.media3.exoplayer.DefaultLoadControl
import androidx.media3.exoplayer.DefaultRenderersFactory
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.exoplayer.LoadControl
import androidx.media3.exoplayer.Renderer
import androidx.media3.exoplayer.source.DefaultMediaSourceFactory
import androidx.media3.exoplayer.source.MediaSource
import androidx.media3.exoplayer.source.MergingMediaSource
import androidx.media3.exoplayer.source.SingleSampleMediaSource
import androidx.media3.exoplayer.text.TextOutput
import androidx.media3.exoplayer.text.TextRenderer
import com.anilocal.app.domain.model.AnimeDetail
import com.anilocal.app.domain.model.AnimeSummary
import com.anilocal.app.domain.model.Episode
import com.anilocal.app.domain.model.OfflineEpisode
import com.anilocal.app.domain.model.Season
import com.anilocal.app.domain.model.SkipMarker
import com.anilocal.app.domain.model.Subtitle
import com.anilocal.app.domain.model.SubtitleStyle
import com.anilocal.app.domain.model.TrackLanguages
import com.anilocal.app.domain.model.VideoStream
import com.anilocal.app.domain.model.withFallback
import com.anilocal.app.domain.repo.CatalogRepository
import com.anilocal.app.domain.repo.DownloadRepository
import com.anilocal.app.domain.repo.ProgressRepository
import com.anilocal.app.domain.repo.SettingsRepository
import com.anilocal.app.domain.repo.SkipRepository
import com.anilocal.app.domain.repo.StreamRepository
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Job
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import kotlin.coroutines.coroutineContext

/** A selectable subtitle (text) track surfaced to the UI — no Media3 types cross into Compose. */
data class PlayerTextTrack(val label: String, val selected: Boolean)

// ExperimentalApi: the legacy render-time subtitle decoding (see createPlayer) is marked experimental.
@OptIn(UnstableApi::class, ExperimentalApi::class)
class PlayerViewModel(
    private val context: Context,
    startAnimeId: String,
    startEpisode: Int,
    startMs: Long,
    private val cache: Cache,
    private val catalog: CatalogRepository,
    private val streams: StreamRepository,
    private val skip: SkipRepository,
    private val progress: ProgressRepository,
    private val downloads: DownloadRepository,
    // App-lifetime scope so the final save survives viewModelScope being cancelled on teardown.
    private val appScope: CoroutineScope,
    private val settings: SettingsRepository,
    // Built off screen to have the episode ready before it's asked for (see hide/show): it loads
    // paused and buffers only a little until it's shown.
    startHidden: Boolean = false,
) : ViewModel() {

    // The episode currently loaded — the single source of truth, observable by the UI (the overlay's
    // "Episode N" label and the episode picker's highlighted row). Mutable so auto-play-next can
    // advance through a season in place (same player/surface); the screen mirrors it onto the
    // navigation route so a process-death restore resumes the right episode.
    private val _currentEpisode = MutableStateFlow(startEpisode)
    val currentEpisode: StateFlow<Int> = _currentEpisode
    private var episodeNumber: Int
        get() = _currentEpisode.value
        set(value) { _currentEpisode.value = value }

    // The title playing. Mutable so the watch page's season picker can switch to another season's
    // episode in place (playEpisode); the screen mirrors it onto the route, as it does the episode.
    private val _currentAnime = MutableStateFlow(startAnimeId)
    val currentAnime: StateFlow<String> = _currentAnime
    private var animeId: String
        get() = _currentAnime.value
        set(value) { _currentAnime.value = value }

    // Resume point (ms) for the CURRENT episode. Seeded from the Continue-Watching arg for the first
    // episode; reset to 0 when we auto-advance so each subsequent episode starts from the beginning.
    private var resumeFromMs: Long = startMs

    private val session = PlaybackSession(resumeFromMs).apply { playWhenReady = !startHidden }
    private var loadJob: Job? = null
    private var loading = false
    private var cleared = false
    // Off screen: closed and kept for a resume, or warmed up before one (see hide/show).
    private var hidden = startHidden
    // A hidden player's buffer cap, lifted when it's shown.
    private var hiddenLoadControl: StandbyLoadControl? = null
    private val _player = MutableStateFlow(createPlayer(playbackDataSource(emptyMap(), offline = false)))
    val player: StateFlow<ExoPlayer> = _player.asStateFlow()
    private val currentPlayer: ExoPlayer get() = _player.value

    // The system media session, so Bluetooth headset/earbud buttons (and a car, a watch, the
    // Assistant) can play and pause; see PlayerMediaSession for what it may do. It isn't tied to an
    // ExoPlayer, so player swaps don't touch it; its state is fed from the flows below.
    private val mediaSession = PlayerMediaSession(context, ::setPlaying, ::togglePlay).apply { active = !startHidden }

    private val _markers = MutableStateFlow<List<SkipMarker>>(emptyList())
    val markers: StateFlow<List<SkipMarker>> = _markers

    // A short, human-readable reason shown over the player when load/resolve/playback fails — so a
    // failure surfaces as a hint instead of an indistinguishable black screen (matches the app's
    // "short hint, no dialogs/spinners" convention). null = no error.
    private val _error = MutableStateFlow<String?>(null)
    val error: StateFlow<String?> = _error

    private val _position = MutableStateFlow(session.positionMs)
    val position: StateFlow<Long> = _position

    // Secondary "buffered ahead" position for the seek bar's buffered fill (no Flow on the player).
    private val _bufferedPosition = MutableStateFlow(0L)
    val bufferedPosition: StateFlow<Long> = _bufferedPosition

    // Coerced episode duration (0 until known / for live), shared by the seek bar range and seek clamps.
    private val _duration = MutableStateFlow(0L)
    val duration: StateFlow<Long> = _duration

    private val _isPlaying = MutableStateFlow(false)
    val isPlaying: StateFlow<Boolean> = _isPlaying

    // Playback intent also controls Pause while the replacement is connecting/buffering.
    private val _playWhenReady = MutableStateFlow(!startHidden)
    val playWhenReady: StateFlow<Boolean> = _playWhenReady

    // True while the player is rebuffering — drives the centered spinner in the overlay.
    private val _isBuffering = MutableStateFlow(false)
    val isBuffering: StateFlow<Boolean> = _isBuffering

    private val _offline = MutableStateFlow(false)
    val offline: StateFlow<Boolean> = _offline

    // Series title (top bar line 1); the episode number below renders line 2 ("Episode N").
    private val _title = MutableStateFlow("")
    val title: StateFlow<String> = _title

    // The season's episode list for the in-player picker: AniList detail online, or stubs built
    // from the downloaded episodes offline.
    private val _episodes = MutableStateFlow<List<Episode>>(emptyList())
    val episodes: StateFlow<List<Episode>> = _episodes

    // The title's metadata for the non-fullscreen watch page (synopsis, pills, art). The AniList
    // detail online, or a title/poster-only stub built from the download offline; null until known.
    private val _info = MutableStateFlow<AnimeDetail?>(null)
    val info: StateFlow<AnimeDetail?> = _info

    // The franchise's seasons for the watch page's season picker (empty: none, or not loaded yet),
    // and the season whose episodes it's showing when that isn't the one playing (null = playing).
    private val _seasons = MutableStateFlow<List<Season>>(emptyList())
    val seasons: StateFlow<List<Season>> = _seasons
    private var seasonsJob: Job? = null
    private val _browsedSeason = MutableStateFlow<AnimeDetail?>(null)
    val browsedSeason: StateFlow<AnimeDetail?> = _browsedSeason
    private var browseJob: Job? = null

    // Current playback speed (sticky across episode switches — the player keeps its parameters).
    private val _speed = MutableStateFlow(1f)
    val speed: StateFlow<Float> = _speed

    // Prev/next-episode button enablement.
    private val _hasPrev = MutableStateFlow(episodeNumber > 1)
    val hasPrev: StateFlow<Boolean> = _hasPrev
    private val _hasNext = MutableStateFlow(false)
    val hasNext: StateFlow<Boolean> = _hasNext

    // Subtitle (CC) tracks for the overlay's caption menu, plus whether captions are currently Off.
    private val _textTracks = MutableStateFlow<List<PlayerTextTrack>>(emptyList())
    val textTracks: StateFlow<List<PlayerTextTrack>> = _textTracks
    private val _textDisabled = MutableStateFlow(false)
    val textDisabled: StateFlow<Boolean> = _textDisabled
    // Index-aligned with [_textTracks]: the real (TrackGroup, trackIndex) each UI row selects.
    private var textGroups: List<Pair<TrackGroup, Int>> = emptyList()

    val subtitleStyle: StateFlow<SubtitleStyle> =
        settings.subtitleStyle.stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), SubtitleStyle())

    // Title metadata, memoized: AniList detail runs at most once per title — auto-advance and
    // hasEpisode() reuse it instead of re-fetching per episode. A season switch replaces it.
    private var detail: AnimeDetail? = null
    private var summary: AnimeSummary? = null
    private var idMal: Int? = null
    // Keep metadata from an offline row so a damaged cache entry can fall back to live source
    // discovery even while AniList is unavailable. The failed local media is never retried.
    private var offlineEpisode: OfflineEpisode? = null
    private var offlineRecoveryActive = false
    // Remember the failed URI so a fresh source test can prefer a healthy alternative.
    private var currentUri: String? = null
    private var autoSkipEnabled = true
    private val autoSkipped = mutableSetOf<Long>()
    // Auto-play-next state: the season's episode count (from AniList detail, null until known), the user
    // toggle, and a re-entrancy guard so a single STATE_ENDED advances exactly once.
    private var totalEpisodes: Int? = null
    private var autoPlayNextEnabled = true
    private var advancing = false

    // Background-resolved next episode (keyed by number; a Deferred so a racing advance joins it
    // instead of restarting the multi-second source resolve). Consumed/cancelled in load() or promote().
    private var prefetched: Pair<Int, Deferred<VideoStream?>>? = null
    private var prefetchedAtMs = 0L

    // Pre-cache: a hidden, paused player holding the next episode, built during the last stretch of
    // this one and promoted onto the screen at the advance instead of a load (maybePrecacheNext).
    private var standby: Standby? = null
    private var standbyJob: Job? = null
    private var standbyAttemptAtMs = 0L
    private var precacheEnabled = true

    // AniSkip markers are fetched once per episode, but only after a RELIABLE duration is known — at
    // the first STATE_READY the duration is often still TIME_UNSET, which would disable AniSkip's
    // length filter and return a wrong-cut variant (the "skips 30s in" bug). Drive the fetch from the
    // tick loop instead of a single STATE_READY edge so a first empty result can still retry.
    private var markersFetched = false
    private var firstReadyAtMs = 0L
    private var markersJob: Job? = null
    // Skip windows known for the CURRENT media before any AniSkip lookup: the source's own
    // per-stream timestamps online, or the download's snapshot offline. AniSkip only ever fills a
    // type these lack — its crowd-sourced times belong to the submitter's cut, not this file.
    private var knownMarkers: List<SkipMarker> = emptyList()

    private val episodeLoaded: Boolean get() = session.attached
    private data class TextChoice(val label: String?, val language: String?)
    private var textChoice: TextChoice? = null
    private var restoreTextChoice = false
    // The language settings the current media was built with (its default caption, the track
    // selector's preferences), and whether the "captions off" setting has had its one say yet.
    private var mediaPrefs = TrackPrefs(TrackLanguages.AUTO, TrackLanguages.JAPANESE)
    private var subtitleSettingApplied = false

    private val recovery = PlaybackRecovery(viewModelScope) {
        val generation = session.generation
        load(recovering = true, failedUrl = it.failedStreamUrl, generation = generation)
    }.also { if (startHidden) it.pauseRetries() }
    val recoveryState: StateFlow<PlaybackRecoveryState> = recovery.state

    init {
        viewModelScope.launch {
            combine(_isPlaying, _playWhenReady) { playing, wanted -> playing to wanted }.collect { (playing, wanted) ->
                mediaSession.setState(playing = playing, buffering = wanted && !playing)
            }
        }
        viewModelScope.launch {
            combine(_title, _currentEpisode) { t, ep -> t to ep }.collect { (t, ep) -> mediaSession.setTitle(t, ep) }
        }
        viewModelScope.launch { settings.autoSkip.collect { autoSkipEnabled = it } }
        viewModelScope.launch { settings.autoPlayNext.collect { autoPlayNextEnabled = it } }
        viewModelScope.launch { settings.precacheNextEpisode.collect { precacheEnabled = it } }

        viewModelScope.launch {
            recovery.state.collect { state ->
                when (state) {
                    is PlaybackRecoveryState.Restarting -> _error.value = if (state.automatic) {
                        "Reconnecting… checking sources automatically"
                    } else {
                        "Reconnecting… checking sources (${state.attempt}/3)"
                    }
                    PlaybackRecoveryState.Failed -> _error.value = "Playback couldn't reconnect. Retrying automatically…"
                    PlaybackRecoveryState.Idle -> Unit
                }
            }
        }

        loadJob = viewModelScope.launch { loadSafely(session.generation) }

        viewModelScope.launch {
            var tick = 0
            while (isActive) {
                // AniSkip responses are cached independently of the media cut. Once Media3 reports
                // a real duration, discard any stale window BEFORE auto-skip can seek beyond this
                // episode (offline records need the same protection).
                if (session.durationMs > 0L && _markers.value.isNotEmpty()) {
                    val playable = playableMarkers(_markers.value, session.durationMs)
                    if (playable != _markers.value) _markers.value = playable
                }
                if (!loading && recoveryState.value == PlaybackRecoveryState.Idle) {
                    captureProgress()
                    maybeAutoSkip(session.positionMs)
                    maybeFetchMarkers()
                    if (!hidden) maybePrecacheNext()
                }
                _position.value = session.positionMs
                _duration.value = session.durationMs
                _bufferedPosition.value = if (session.prepared) currentPlayer.bufferedPosition else session.positionMs
                _isBuffering.value = loading || recoveryState.value is PlaybackRecoveryState.Restarting ||
                    currentPlayer.playbackState == Player.STATE_BUFFERING
                if (++tick % 20 == 0 && !hidden) saveProgress()   // ~ every 6s
                delay(300)
            }
        }
    }

    private fun playbackDataSource(headers: Map<String, String>, offline: Boolean): CacheDataSource.Factory {
        // The source's own UA, which scraper CDNs gate on and a cf_clearance cookie is bound to. Only
        // when it gave none, a browser UA — never "AniLocal", which UA-gated CDNs reject outright.
        val agent = headers.entries.firstOrNull { it.key.equals("User-Agent", ignoreCase = true) }?.value
            ?: FALLBACK_USER_AGENT
        val http = DefaultHttpDataSource.Factory().setUserAgent(agent)
            .setAllowCrossProtocolRedirects(true).setDefaultRequestProperties(headers)
        // READ-ONLY over the downloads cache: Media3 builds a write sink by default, which made
        // ordinary streaming write every byte into the DownloadManager's SimpleCache — never
        // evicted (NoOpCacheEvictor, and an evictor can't tell downloads from streams), and keyed
        // by tokenized URLs, so each re-watch wrote another full copy. An unreadable downloaded span
        // falls through to upstream rather than failing the episode.
        return CacheDataSource.Factory().setCache(cache)
            .setCacheWriteDataSinkFactory(null)
            .setFlags(CacheDataSource.FLAG_IGNORE_CACHE_ON_ERROR)
            .setUpstreamDataSourceFactory(DefaultDataSource.Factory(context,
                if (offline) PlaceholderDataSource.FACTORY else http))
    }

    // [owner] ties the player's callbacks to an episode generation; a pre-cache standby is built with
    // an inactive owner and re-bound when it's promoted. [loadControl] caps that standby's buffer.
    private fun createPlayer(dataSource: CacheDataSource.Factory,
        owner: PlayerOwner = PlayerOwner(session.generation), loadControl: LoadControl? = null): ExoPlayer {
        // Phase2's legacy renderer and isolated sidecars must survive every recreation.
        val replacement = ExoPlayer.Builder(context, object : DefaultRenderersFactory(context) {
            @Suppress("DEPRECATION")
            override fun buildTextRenderers(context: Context, output: TextOutput, outputLooper: Looper,
                extensionRendererMode: Int, out: ArrayList<Renderer>) {
                out.add(TextRenderer(output, outputLooper).apply { experimentalSetLegacyDecodingEnabled(true) })
            }
        }).setSeekBackIncrementMs(10_000L).setSeekForwardIncrementMs(10_000L)
            // Take audio focus like any video app: starting an episode pauses another app's music.
            // A call only holds playback (still READY, so recovery leaves it alone) and resumes it
            // after; another app taking over, or headphones being unplugged or disconnected (no
            // blaring from the speaker), pauses by turning playWhenReady off, which
            // onPlayWhenReadyChanged mirrors into the session's play intent.
            .setAudioAttributes(AudioAttributes.Builder().setUsage(C.USAGE_MEDIA)
                .setContentType(C.AUDIO_CONTENT_TYPE_MOVIE).build(), /* handleAudioFocus= */ true)
            .setHandleAudioBecomingNoisy(true)
            .setMediaSourceFactory(DefaultMediaSourceFactory(dataSource).experimentalParseSubtitlesDuringExtraction(false))
            .apply { if (loadControl != null) setLoadControl(loadControl) }
            .build()
        replacement.addListener(object : Player.Listener {
            private fun active() = !cleared && session.generation == owner.generation && _player.value === replacement

            override fun onPlaybackStateChanged(state: Int) {
                if (!active()) return
                if (state == Player.STATE_READY) {
                    onReady(replacement)
                } else if (state == Player.STATE_ENDED) {
                    endEpisode()
                }
            }

            override fun onPlayWhenReadyChanged(playWhenReady: Boolean, reason: Int) {
                if (active()) {
                    session.playWhenReady = playWhenReady
                    _playWhenReady.value = playWhenReady
                    recovery.onPlaybackIntentChanged(playWhenReady)
                }
            }

            override fun onIsPlayingChanged(isPlaying: Boolean) {
                if (!active()) return
                _isPlaying.value = isPlaying
                if (isPlaying) recovery.onPlaybackStarted() else recovery.onPlaybackStopped()
                if (!isPlaying) viewModelScope.launch { saveProgress() }
            }

            override fun onTracksChanged(tracks: Tracks) {
                if (active()) rebuildTextTracks(tracks)
            }

            override fun onPlayerError(error: PlaybackException) {
                if (!active()) return
                session.failed(replacement.currentPosition, replacement.duration)
                session.playWhenReady = replacement.playWhenReady
                replacement.stop()
                startRecovery()
            }
        })
        return replacement
    }

    private fun onReady(player: ExoPlayer) {
        // A replacement reached READY, so a previously failed offline file is no
        // longer the active media. Future episode switches may use their own downloads.
        offlineRecoveryActive = false
        session.ready(player.currentPosition, player.duration)
        _error.value = null
        recovery.onPlayerReady()
        if (!_offline.value && !hidden) prefetchNext()
    }

    private fun startRecovery() {
        if (cleared) return
        prefetched?.second?.cancel()
        prefetched = null
        discardStandby()
        markersJob?.cancel()
        if (_offline.value || offlineRecoveryActive) {
            // A completed Room row may still point to a truncated/corrupt cache entry. Leave the
            // row intact for Downloads, but switch this player to fresh online source discovery.
            offlineRecoveryActive = true
            _offline.value = false
        }
        // The replacement stream may come from another source/cut: its windows are re-derived.
        _markers.value = emptyList()
        knownMarkers = emptyList()
        markersFetched = false
        firstReadyAtMs = 0L
        _error.value = "Reconnecting… checking sources"
        recovery.onError(PlaybackRestart(session.positionMs, session.playWhenReady, currentUri))
    }

    private suspend fun checkSession(generation: Int) {
        coroutineContext.ensureActive()
        if (cleared || session.generation != generation) throw CancellationException("Episode changed")
    }

    private suspend fun loadSafely(generation: Int) {
        try {
            load(generation = generation)
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (error: Exception) {
            checkSession(generation)
            if (error.isNoSourceInstalled()) {
                // Nothing to reconnect to: the app ships with no sources. Say so plainly and stop,
                // rather than "Reconnecting… (1/3)" over a player that looks like it's playing.
                // The player was never started, so pause() fires no callback: reflect it directly
                // or the controls keep showing "Pause" over a player with nothing loaded.
                currentPlayer.playWhenReady = false
                session.playWhenReady = false
                _playWhenReady.value = false
                _isPlaying.value = false
                _error.value = error.message
                return
            }
            session.failed(currentPlayer.currentPosition, currentPlayer.duration)
            _error.value = "Couldn't start playback: ${error.message ?: error.javaClass.simpleName}"
            // Use the same bounded recovery for synchronous prepare/resolve failures.
            startRecovery()
        }
    }

    private suspend fun load(recovering: Boolean = false, failedUrl: String? = null,
        generation: Int = session.generation) {
        val episode = episodeNumber
        loading = true
        try {
            // Once local media has failed, every retry must reach recoverStream. Selecting the
            // same completed row again would loop forever on a corrupt/truncated cache file.
            val cached = if (recovering && offlineRecoveryActive) null
            else optional { downloads.getOffline(animeId, episode) }
            checkSession(generation)
            if (cached != null) {
                _offline.value = true
                playOffline(cached, generation)
                return
            }
            _offline.value = false
            val d = ensureTitle() ?: error("Couldn't load title details (no connection?)")
            checkSession(generation)
            val stream = if (recovering) {
                // Fresh source/server discovery and byte measurements: no stale prefetch or winner pin.
                streams.recoverStream(d, episode, failedUrl)
            } else {
                val pre = prefetched?.takeIf { it.first == episode }?.second
                prefetched?.let { if (it.first != episode) it.second.cancel() }
                prefetched = null
                val prefetchedStream = pre?.let {
                    try { it.await() }
                    catch (cancelled: CancellationException) { coroutineContext.ensureActive(); null }
                    catch (_: Exception) { null }
                }
                prefetchedStream ?: streams.resolveStream(d, episode)
            }
            checkSession(generation)
            knownMarkers = stream.skips
            play(stream.url, stream.mimeType, stream.subtitles, stream.headers, generation)
        } finally {
            if (session.generation == generation) loading = false
        }
    }

    private suspend fun <T> optional(action: suspend () -> T): T? =
        try { action() } catch (cancelled: CancellationException) { throw cancelled } catch (_: Exception) { null }

    // Resolve the title's AniList detail at most once; populate idMal/totalEpisodes/summary/title.
    private suspend fun ensureTitle(): AnimeDetail? {
        detail?.let { return it }
        val d = optional { catalog.detail(animeId) }
        if (d == null) {
            // Offline launches can have no AniList connection. Preserve the downloaded title and
            // episode metadata long enough for FreshStreamRecovery to search live sources by
            // title; it performs the exact episode match independently.
            val cached = offlineEpisode ?: return null
            val episodes = _episodes.value.ifEmpty {
                listOf(
                    Episode(
                        id = "offline-${cached.episodeNumber}",
                        number = cached.episodeNumber,
                        title = "Episode ${cached.episodeNumber}",
                    ),
                )
            }
            return AnimeDetail(
                id = animeId,
                title = cached.title,
                posterUrl = cached.posterUrl,
                idMal = cached.idMal,
                episodes = episodes,
            ).also { fallback ->
                idMal = fallback.idMal
                totalEpisodes = episodes.maxOfOrNull { it.number }
                summary = AnimeSummary(animeId, fallback.title, fallback.posterUrl, fallback.idMal)
                _title.value = fallback.title
                _episodes.value = episodes
                _info.value = fallback
                updateNavState()
            }
        }
        coroutineContext.ensureActive()
        if (cleared) throw CancellationException("Player closed")
        applyTitle(d)
        updateNavState()
        return d
    }

    private fun applyTitle(d: AnimeDetail) {
        detail = d
        idMal = d.idMal
        d.episodes.size.takeIf { it > 0 }?.let { totalEpisodes = it }
        summary = AnimeSummary(d.id, d.title, d.posterUrl, d.idMal)
        _title.value = d.title
        _episodes.value = d.episodes
        _info.value = d
        maybeLoadSeasons()
    }

    // The season list is the same for every season of a franchise, so it's loaded once — on screen
    // only (a warm-up for the resume bar has no watch page to show it on).
    private fun maybeLoadSeasons() {
        val d = detail ?: return
        if (hidden || _seasons.value.isNotEmpty() || seasonsJob?.isActive == true) return
        seasonsJob = viewModelScope.launch {
            optional { catalog.seasons(d.id) }?.let { _seasons.value = it }
        }
    }

    /** Shows [season]'s episodes in the watch page's list (playback carries on until one is picked). */
    fun browseSeason(season: Season) {
        browseJob?.cancel()
        if (season.anime.id == animeId) {
            _browsedSeason.value = null
            return
        }
        // The list switches once the season has loaded; offline and uncached, it stays as it is.
        browseJob = viewModelScope.launch {
            optional { catalog.detail(season.anime.id) }?.let { _browsedSeason.value = it }
        }
    }

    /** Plays episode [number] of [season] — another season's, picked from the watch page — in place. */
    fun playSeasonEpisode(season: AnimeDetail, number: Int) {
        if (season.id == animeId) return jumpTo(number)
        if (advancing) return
        advancing = true
        loadJob?.cancel()
        loadJob = viewModelScope.launch { try { playEpisode(number, season) } finally { advancing = false } }
    }

    private suspend fun playOffline(ep: OfflineEpisode, generation: Int) {
        applyOfflineEpisode(ep, generation)
        play(ep.streamUri, ep.mimeType, ep.subtitles, generation = generation)
    }

    // A downloaded episode's title/picker/marker bookkeeping, shared by a load and a promotion.
    private suspend fun applyOfflineEpisode(ep: OfflineEpisode, generation: Int) {
        offlineEpisode = ep
        offlineRecoveryActive = false
        idMal = ep.idMal
        summary = AnimeSummary(animeId, ep.title, ep.posterUrl, ep.idMal)
        _title.value = ep.title
        updateNavState()
        // Offline the AniList detail may be unreachable, but the downloaded set is knowable from
        // Room — feed the episode picker and the prev/next enablement from it so a binge of
        // downloaded episodes doesn't require backing out to the Downloads tab between episodes.
        val downloadedNumbers =
            optional { downloads.downloadedEpisodes(animeId).first() }.orEmpty()
        checkSession(generation)
        if (downloadedNumbers.isNotEmpty()) {
            if (_episodes.value.isEmpty()) {
                _episodes.value = downloadedNumbers.sorted().map { n ->
                    Episode(id = "offline-$n", number = n, title = "Episode $n (downloaded)")
                }
            }
            if (!_hasNext.value) _hasNext.value = downloadedNumbers.any { it > episodeNumber }
            if (!_hasPrev.value) _hasPrev.value = downloadedNumbers.any { it < episodeNumber }
        }
        // The duration is normally unknown until the offline media prepares; the tick loop applies
        // the same playable-window filter once Media3 reports it.
        _markers.value = ep.markers
        // Never latch here: maybeFetchMarkers skips the lookup only when the record already holds
        // BOTH windows. A snapshot is best-effort (a failed lookup bakes [] into skipMarkersJson; a
        // season queued the day an episode airs has no submissions yet) and often holds just one
        // type, and that column has no refresh path — latching on "any marker" made the missing
        // window permanently dead for that episode.
        knownMarkers = ep.markers
        markersFetched = false
    }

    private suspend fun play(uri: String, mimeType: String?, subtitles: List<Subtitle>,
        headers: Map<String, String> = emptyMap(), generation: Int = session.generation) {
        val prefs = trackPrefs()
        val dataSource = playbackDataSource(headers, offline = _offline.value)
        val media = buildMedia(uri, mimeType, subtitles, dataSource, prefs)

        checkSession(generation)
        // "Off" starts the session with captions hidden; turning them on in the player then
        // carries to the next episodes like any other caption choice.
        if (!subtitleSettingApplied) {
            subtitleSettingApplied = true
            if (prefs.subtitles == TrackLanguages.OFF) _textDisabled.value = true
        }
        val previous = currentPlayer
        hiddenLoadControl = if (hidden) StandbyLoadControl() else null
        val replacement = createPlayer(dataSource, loadControl = hiddenLoadControl)
        replacement.setPlaybackSpeed(_speed.value)
        replacement.volume = previous.volume
        replacement.trackSelectionParameters = carriedTrackParameters(previous, prefs)
        mediaPrefs = prefs
        restoreTextChoice = textChoice != null
        textGroups = emptyList()
        _textTracks.value = emptyList()
        currentUri = uri
        swapPlayer(replacement)
        session.attach()
        replacement.setMediaSource(media, session.positionMs)
        replacement.playWhenReady = session.playWhenReady
        // A prepare can remain in BUFFERING without ever emitting a fatal callback. Let the
        // recovery watchdog retry this replacement when the user's intent is to keep playing.
        recovery.onReplacementPrepared(replacement.playWhenReady)
        replacement.prepare()
    }

    // Put [replacement] on screen and behind the media session, then release the outgoing player.
    private fun swapPlayer(replacement: ExoPlayer) {
        val previous = currentPlayer
        _player.value = replacement
        previous.release()
    }

    // The outgoing player's track parameters minus its text override (that names the old media's
    // TrackGroup); captions stay off if the user turned them off. The language settings steer the
    // tracks a stream carries itself (an HLS stream's own caption and audio renditions): left alone,
    // the track selector takes whichever the stream flags as default, which can be any language.
    private fun carriedTrackParameters(from: ExoPlayer, prefs: TrackPrefs) = from.trackSelectionParameters.buildUpon()
        .clearOverridesOfType(C.TRACK_TYPE_TEXT)
        .setTrackTypeDisabled(C.TRACK_TYPE_TEXT, _textDisabled.value)
        .setPreferredTextLanguages(*TrackLanguages.subtitleOrder(prefs.subtitles).toTypedArray())
        .setPreferredAudioLanguages(*listOf(prefs.audio).filter { it != TrackLanguages.AUTO }.toTypedArray())
        .build()

    private suspend fun trackPrefs() = TrackPrefs(settings.subtitleLanguage.first(), settings.audioLanguage.first())

    private suspend fun buildMedia(uri: String, mimeType: String?, subtitles: List<Subtitle>,
        dataSource: CacheDataSource.Factory, prefs: TrackPrefs): MediaSource {
        val mediaSourceFactory = DefaultMediaSourceFactory(dataSource)
            .experimentalParseSubtitlesDuringExtraction(false)

        // Build the video item WITHOUT subtitle configs. If subs rode on the MediaItem, Media3's
        // DefaultMediaSourceFactory would auto-merge and prepare them *eagerly* (independent of track
        // selection) — and a sideloaded sub that 404s (ERROR_CODE_IO_BAD_HTTP_STATUS) or whose bytes
        // don't match its declared mime (ERROR_CODE_PARSING_CONTAINER_MALFORMED) would then abort the
        // whole playback. So we attach each sub ourselves below as a fault-isolated source instead.
        val videoItem = MediaItem.Builder()
            .setUri(uri)
            .apply {
                when {
                    mimeType != null -> setMimeType(mimeType)
                    uri.substringBefore('?').endsWith(".m3u8", ignoreCase = true) -> setMimeType(MimeTypes.APPLICATION_M3U8)
                }
            }
            .build()
        val videoSource: MediaSource = mediaSourceFactory.createMediaSource(videoItem)

        // Each sidecar subtitle as its own SingleSampleMediaSource with load errors treated as
        // end-of-stream: a 404/403/timeout fetching a caption degrades that one track to empty
        // instead of failing the video. (Parse errors are made non-fatal separately, by the
        // render-time decoding enabled on the player's renderers factory.) Auto-enable a track on
        // load: DefaultTrackSelector honours SELECTION_FLAG_DEFAULT for text but NEVER reads
        // AUTOSELECT for text, so the first track is DEFAULT (it auto-shows) and the rest AUTOSELECT
        // (the CC button can switch to them). Only ONE track may be DEFAULT. setLabel carries the
        // source's human name ("English", "Spanish - sub") into the CC menu.
        // Resolve each subtitle's real format BEFORE attaching it. Many sources (AnimeOnsen) serve a
        // sidecar at an extension-less URL; declaring it VTT by default makes the WebVTT decoder drop
        // every cue. resolveSubtitleMime sniffs the content when the path has no known suffix. Sniffed
        // in parallel (tiny files) and bounded by a timeout, so it adds at most one short round-trip.
        val subMimes = coroutineScope { subtitles.map { sub -> async { resolveSubtitleMime(sub.url, dataSource) } }.awaitAll() }
        val subFactory = SingleSampleMediaSource.Factory(dataSource)
            .setTreatLoadErrorsAsEndOfStream(true)
        // Sources name a sidecar's language in free text ("English", "Spanish - Latino"); as an ISO
        // code it compares with the stream's own tracks and the track selector's preferences.
        val order = TrackLanguages.subtitleOrder(prefs.subtitles)
        val codes = languageCodes(subtitles.map { "${it.language} ${it.label}" }, order)
        val defaultTrack = defaultSubtitleIndex(codes, order)
        val subSources = subtitles.mapIndexed { index, sub ->
            val flags = if (index == defaultTrack) {
                C.SELECTION_FLAG_DEFAULT or C.SELECTION_FLAG_AUTOSELECT
            } else {
                C.SELECTION_FLAG_AUTOSELECT
            }
            val subConfig = MediaItem.SubtitleConfiguration.Builder(Uri.parse(sub.url))
                .setMimeType(subMimes[index])
                .setLanguage(codes[index] ?: sub.language)
                .setLabel(sub.label)
                .setSelectionFlags(flags)
                .build()
            // C.TIME_UNSET = a full-file sidecar; cues carry their own timestamps.
            subFactory.createMediaSource(subConfig, C.TIME_UNSET)
        }

        return if (subSources.isEmpty()) videoSource
            else MergingMediaSource(*(listOf(videoSource) + subSources).toTypedArray())
    }

    /**
     * Which sidecar shows by default: the first in the subtitle setting's language, else the device's,
     * else English ([order]). Sources order tracks arbitrarily (one lists Arabic first). Failing those,
     * the first track whose language can't be told (a lone "Default" track is usually the site's own
     * language) — never one known to be in another language, which starting on its own looks like the
     * app picking the wrong one; the CC menu still offers it. -1 = none.
     */
    private fun defaultSubtitleIndex(codes: List<String?>, order: List<String>): Int =
        firstInOrder(codes, order).takeIf { it >= 0 } ?: codes.indexOf(null)

    /** The ISO code each of [texts] (a track's language and label) names, or null. */
    private fun languageCodes(texts: List<String>, order: List<String>): List<String?> {
        val among = (TrackLanguages.choices + order).distinct()
        return texts.map { TrackLanguages.identify(it, among) }
    }

    /** The first of [codes] in [order]'s earliest language, or -1. */
    private fun firstInOrder(codes: List<String?>, order: List<String>): Int {
        for (code in order) codes.indexOf(code).let { if (it >= 0) return it }
        return -1
    }

    // Resolve the next episode's stream in the background so the advance/Next transition isn't stalled
    // on a fresh source resolve. One-shot per next-episode (STATE_READY fires repeatedly after seeks),
    // unless the existing resolve is older than [maxAgeMs] — the pre-cache asks for a fresh link.
    private fun prefetchNext(maxAgeMs: Long = Long.MAX_VALUE): Deferred<VideoStream?>? {
        val next = episodeNumber + 1
        prefetched?.let { (episode, pending) ->
            if (episode == next && SystemClock.elapsedRealtime() - prefetchedAtMs <= maxAgeMs) return pending
        }
        prefetched?.second?.cancel()
        val anime = detail ?: run { prefetched = null; return null }
        prefetchedAtMs = SystemClock.elapsedRealtime()
        return viewModelScope.async(Dispatchers.IO) {
            // A failed speculative resolve is optional; cancellation must still stop its requests.
            optional {
                coroutineContext.ensureActive()
                if (!hasEpisode(next)) return@optional null
                if (downloads.getOffline(animeId, next) != null) return@optional null
                // A normal advance may join this exact next-episode resolve after changing generation.
                coroutineContext.ensureActive()
                streams.resolveStream(anime, next).also { coroutineContext.ensureActive() }
            }
        }.also { prefetched = next to it }
    }

    // ---- Pre-cache next episode ---------------------------------------------------------------
    //
    // Near the end, resolve a FRESH link for the next episode (the READY-time prefetch is about a
    // whole episode old by then, and tokenized links expire), build its media into a hidden, paused
    // player, and let that buffer [STANDBY_BUFFER_US] once this episode has finished downloading, so
    // the two never compete for bandwidth. The advance then promotes it instead of loading. Any
    // failure just drops the standby; the ordinary advance path is untouched.

    private fun maybePrecacheNext() {
        if (advancing || !episodeLoaded) return
        val next = episodeNumber + 1
        val durationMs = session.durationMs
        // Measured to where the content ends, so an outro skip finds the standby ready.
        val remainingMs = contentEndMs() - session.positionMs
        // No _hasNext gate: a session started on a download doesn't know the episode count yet.
        // buildStandby asks hasEpisode(), the same check the advance makes.
        val wanted = precacheEnabled && autoPlayNextEnabled && session.prepared &&
            durationMs > 0 && remainingMs <= STANDBY_KEEP_MS
        if (!wanted) {
            discardStandby()
            return
        }
        standby?.let { held ->
            val expired = held.offline == null &&
                SystemClock.elapsedRealtime() - held.resolvedAtMs > STANDBY_MAX_AGE_MS
            if (held.episode != next || expired) discardStandby()
        }
        if (remainingMs > STANDBY_LEAD_MS || standby != null || standbyJob?.isActive == true) return
        // A failed attempt (the source couldn't resolve) is retried at most once a minute.
        val now = SystemClock.elapsedRealtime()
        if (now - standbyAttemptAtMs < STANDBY_RETRY_MS) return
        standbyAttemptAtMs = now
        startStandby(next)
    }

    private fun startStandby(next: Int) {
        val generation = session.generation
        standbyJob = viewModelScope.launch {
            val warm = optional { buildStandby(next, generation) } ?: return@launch
            while (!standbyMayLoad()) delay(STANDBY_POLL_MS)
            warm.prepare()
        }
    }

    // Resolve and build (but don't prepare) the next episode's player. A downloaded copy needs no
    // link. Registered as [standby] in the same main-thread step that creates the player, so a
    // cancellation can never leak an unowned player.
    private suspend fun buildStandby(next: Int, generation: Int): Standby? {
        if (!hasEpisode(next)) return null
        val offline = optional { downloads.getOffline(animeId, next) }
        checkSession(generation)
        var resolvedAtMs = SystemClock.elapsedRealtime()
        var stream: VideoStream? = null
        if (offline == null) {
            val pending = prefetchNext(maxAgeMs = PREFETCH_FRESH_MS) ?: return null
            resolvedAtMs = prefetchedAtMs
            stream = try { pending.await() }
                catch (cancelled: CancellationException) { coroutineContext.ensureActive(); null }
            if (stream == null) {
                // Don't let a failed resolve pass for a fresh one on the retry.
                if (prefetched?.second === pending) prefetched = null
                return null
            }
        }
        checkSession(generation)
        val uri = offline?.streamUri ?: checkNotNull(stream).url
        val dataSource = playbackDataSource(stream?.headers.orEmpty(), offline = offline != null)
        val prefs = trackPrefs()
        val media = buildMedia(uri, offline?.mimeType ?: stream?.mimeType,
            offline?.subtitles ?: stream?.subtitles.orEmpty(), dataSource, prefs)
        checkSession(generation)
        val owner = PlayerOwner(INACTIVE_GENERATION)
        val loadControl = StandbyLoadControl()
        val player = createPlayer(dataSource, owner, loadControl)
        player.setPlaybackSpeed(_speed.value)
        player.volume = currentPlayer.volume
        player.trackSelectionParameters = carriedTrackParameters(currentPlayer, prefs)
        player.playWhenReady = false
        // An expired link, or a device that won't open a second decoder, only drops the standby.
        player.addListener(object : Player.Listener {
            override fun onPlayerError(error: PlaybackException) {
                if (standby?.player === player) discardStandby()
            }
        })
        return Standby(next, player, owner, loadControl, media, uri,
            skips = offline?.markers ?: stream?.skips.orEmpty(), offline = offline,
            resolvedAtMs = resolvedAtMs, prefs = prefs).also { standby = it }
    }

    // Start the standby's download once this episode is buffered to where its content ends (Media3
    // buffers ~50s ahead, so roughly the last 50s), or in the final seconds anyway — but not while
    // this episode is stalled for data (e.g. just after skipping an outro that a preview follows):
    // it needs the bandwidth first. Local media on either side needs no network, so it can start
    // at once.
    private fun standbyMayLoad(): Boolean {
        if (_offline.value || standby?.offline != null) return true
        val endMs = contentEndMs()
        if (endMs <= 0) return true
        if (currentPlayer.bufferedPosition >= endMs - BUFFERED_SLACK_MS) return true
        return endMs - session.positionMs <= STANDBY_FORCE_MS &&
            currentPlayer.playbackState == Player.STATE_READY
    }

    // Where this episode's content ends: the start of an outro that runs to the end of the file
    // (skipping it finishes the episode — see skipPast), else the file's end.
    private fun contentEndMs(): Long {
        val durationMs = session.durationMs
        return _markers.value.firstOrNull { it.endsEpisode(durationMs, END_THRESHOLD_MS) }?.startMs
            ?: durationMs
    }

    // Claim the standby for [number], releasing any other.
    private fun takeStandby(number: Int): Standby? {
        val warm = standby?.takeIf { it.episode == number }
        if (warm != null) standby = null
        discardStandby()
        return warm
    }

    private fun discardStandby() {
        standbyJob?.cancel()
        standbyJob = null
        standby?.player?.release()
        standby = null
    }

    // Put a pre-cached player on screen in place of a load: play()'s bookkeeping, minus the resolve
    // and the buffering, which already happened while the previous episode was ending. False = it
    // failed while hidden; the caller loads normally.
    private suspend fun promote(warm: Standby, generation: Int): Boolean {
        val player = warm.player
        if (player.playerError != null) {
            player.release()
            return false
        }
        try {
            val offline = warm.offline
            if (offline != null) {
                _offline.value = true
                applyOfflineEpisode(offline, generation)
            } else {
                knownMarkers = warm.skips
            }
            checkSession(generation)
        } catch (error: Throwable) {
            player.release()
            throw error
        }
        // Nothing below suspends, so the swap is atomic.
        val previous = currentPlayer
        warm.loadControl.capped = false
        player.setPlaybackSpeed(_speed.value)
        player.volume = previous.volume
        player.trackSelectionParameters = carriedTrackParameters(previous, warm.prefs)
        mediaPrefs = warm.prefs
        restoreTextChoice = textChoice != null
        textGroups = emptyList()
        _textTracks.value = emptyList()
        currentUri = warm.uri
        prefetched = null   // this episode's link, now consumed
        warm.owner.generation = generation
        swapPlayer(player)
        session.attach()
        warm.prepare()
        player.playWhenReady = session.playWhenReady
        // While hidden its callbacks were ignored: replay the ones that already happened.
        if (!player.currentTracks.isEmpty) rebuildTextTracks(player.currentTracks)
        if (player.playbackState == Player.STATE_READY) onReady(player)
        return true
    }

    // Leave a finished episode — at STATE_ENDED, or straight from an outro skip that reaches the end.
    // Serialized by [advancing] like every episode switch, so whichever comes first wins.
    private fun endEpisode() {
        if (!episodeLoaded || advancing || loading) return
        advancing = true
        loadJob?.cancel()
        loadJob = viewModelScope.launch {
            try { advanceToNextOrFinish() }
            catch (cancelled: CancellationException) { throw cancelled }
            catch (error: Exception) { _error.value = error.message ?: "Couldn't advance episode" }
            finally { advancing = false }
        }
    }

    // Advance to the next episode within this screen when the current one ends, or end
    // the session by dropping it from Continue Watching when there's nothing after it.
    private suspend fun advanceToNextOrFinish() {
        val next = episodeNumber + 1
        if (autoPlayNextEnabled && hasEpisode(next)) {
            playEpisode(next)
        } else {
            // Media3 keeps playWhenReady=true after reaching END, which would leave the custom
            // control showing Pause even though this episode has no next item. Make the ended
            // state explicit; togglePlay() below can still replay it from the beginning.
            session.playWhenReady = false
            _playWhenReady.value = false
            _isPlaying.value = false
            currentPlayer.playWhenReady = false
            summary?.let { progress.remove(it.id) }
        }
    }

    // Reset per-episode state and resolve the given episode's stream into a fresh player.
    // load() itself re-picks offline vs online (and consumes/cancels any prefetch), so a downloaded
    // next episode plays from cache. The memoized title (detail/summary) is kept unless [title]
    // switches to another one (a season picked on the watch page).
    private suspend fun playEpisode(number: Int, title: AnimeDetail? = null) {
        captureProgress()
        val outgoing = summary
        val outgoingEpisode = episodeNumber
        val outgoingPosition = session.positionMs
        val outgoingDuration = session.durationMs
        val saveOutgoing = episodeLoaded
        val switching = title != null && title.id != animeId
        // A pre-cached player for exactly this episode replaces the load below; any other is released.
        // Both it and the prefetch are keyed by episode number alone: another title's are never used.
        val warm = if (switching) { discardStandby(); null } else takeStandby(number)
        if (switching) {
            prefetched?.second?.cancel()
            prefetched = null
        }
        recovery.reset()
        markersJob?.cancel()
        currentPlayer.pause()
        session.switchEpisode()
        currentPlayer.stop()
        episodeNumber = number
        resumeFromMs = 0L
        loading = false
        _playWhenReady.value = true
        _isPlaying.value = false
        _markers.value = emptyList()
        knownMarkers = emptyList()
        markersFetched = false
        firstReadyAtMs = 0L
        autoSkipped.clear()
        _position.value = 0L
        _bufferedPosition.value = 0L
        _duration.value = 0L
        _error.value = null
        _offline.value = false
        offlineEpisode = null
        offlineRecoveryActive = false
        currentUri = null
        if (switching) {
            animeId = title.id
            totalEpisodes = null
            idMal = null
            applyTitle(title)
            browseJob?.cancel()
            _browsedSeason.value = null
        }
        updateNavState()
        // Keep the captured episode number even if teardown occurs while Room saves this snapshot.
        try {
            if (outgoing != null && saveOutgoing) appScope.async {
                persist(outgoing, outgoingEpisode, outgoingPosition, outgoingDuration)
            }.await()
            checkSession(session.generation)
        } catch (error: Throwable) {
            warm?.player?.release()
            throw error
        }
        if (warm == null || !promote(warm, session.generation)) loadSafely(session.generation)
    }

    // Is there an episode [number] to advance into? A downloaded copy always counts; otherwise it must
    // be within the title's AniList episode count (via the memoized detail, not a fresh fetch).
    private suspend fun hasEpisode(number: Int): Boolean {
        if (number < 1) return false
        if (optional { downloads.getOffline(animeId, number) } != null) return true
        val total = totalEpisodes ?: run { ensureTitle(); totalEpisodes }
        return total != null && number <= total
    }

    private fun updateNavState() {
        _hasPrev.value = episodeNumber > 1
        _hasNext.value = totalEpisodes?.let { episodeNumber < it } ?: false
    }

    private fun maybeAutoSkip(pos: Long) {
        if (!autoSkipEnabled) return
        val active = _markers.value.firstOrNull { pos in it.startMs until it.endMs } ?: return
        if (autoSkipped.add(active.startMs)) skipPast(active)
    }

    // Jump past [marker]. An outro that runs to the end of the file finishes the episode now
    // instead of waiting on Media3: a seek onto the last frame has it fetch and decode the final
    // segment just to reach end-of-stream, and nothing watches for a stall there, so skipping the
    // credits froze on their first frame until STATE_ENDED finally came (if it did). The seek still
    // goes out, so the playhead — and the position the switch saves — is the end, as before.
    private fun skipPast(marker: SkipMarker) {
        val durationMs = session.durationMs
        if (marker.endsEpisode(durationMs, END_THRESHOLD_MS)) {
            seekTo(durationMs)
            endEpisode()
        } else {
            seekTo(marker.endMs)
        }
    }

    // Settle this episode's skip windows once, after a RELIABLE (>0) duration is known (so AniSkip's
    // length-matched query pins the same cut). After a short grace, accept a still-unknown duration
    // (length=0, best-effort) so the Skip control never wedges to "never appears".
    // The media's own windows (knownMarkers) always win; AniSkip is asked only for a type they lack.
    private fun maybeFetchMarkers() {
        if (markersFetched) return
        if (currentPlayer.playbackState != Player.STATE_READY) return
        if (firstReadyAtMs == 0L) firstReadyAtMs = SystemClock.elapsedRealtime()
        val durMs = currentPlayer.duration
        val durKnown = durMs > 0
        if (!durKnown && SystemClock.elapsedRealtime() - firstReadyAtMs < MARKER_GRACE_MS) return
        markersFetched = true   // set before the suspend fetch so the next tick doesn't double-fire.
        val known = if (durKnown) playableMarkers(knownMarkers, durMs) else knownMarkers
        if (known.isNotEmpty()) _markers.value = known
        if (SkipMarker.Type.entries.all { type -> known.any { it.type == type } }) return
        val lengthSec = durMs.coerceAtLeast(0) / 1000
        val ep = episodeNumber
        val generation = session.generation
        markersJob = viewModelScope.launch {
            // A failed lookup is empty, so the merge below can only ADD windows, never clobber
            // the ones already on screen.
            val m = optional { skip.markers(idMal, ep, lengthSec) }.orEmpty()
            checkSession(generation)
            val merged = known.withFallback(m)
            val playable = if (durKnown) playableMarkers(merged, durMs) else merged
            if (playable.isNotEmpty()) _markers.value = playable
        }
    }

    private fun rebuildTextTracks(tracks: Tracks) {
        val ui = mutableListOf<PlayerTextTrack>()
        val groups = mutableListOf<Pair<TrackGroup, Int>>()
        tracks.groups.filter { it.type == C.TRACK_TYPE_TEXT }.forEach { g ->
            for (i in 0 until g.length) {
                if (!g.isTrackSupported(i)) continue
                val f = g.getTrackFormat(i)
                ui.add(PlayerTextTrack(f.label ?: f.language ?: "Track ${i + 1}", g.isTrackSelected(i)))
                groups.add(g.mediaTrackGroup to i)
            }
        }
        textGroups = groups
        _textTracks.value = ui
        _textDisabled.value = currentPlayer.trackSelectionParameters.disabledTrackTypes.contains(C.TRACK_TYPE_TEXT)
        if (restoreTextChoice && groups.isNotEmpty()) {
            restoreTextChoice = false
            val choice = textChoice ?: return
            if (_textDisabled.value) return
            // A pick this episode doesn't have leaves its default (the setting's language) showing.
            val match = matchTextChoice(choice, groups.map { (group, index) -> group.getFormat(index) })
            if (match >= 0) selectTextTrack(match)
        }
    }

    private fun captureProgress() {
        if (session.prepared) session.capture(currentPlayer.currentPosition, currentPlayer.duration)
    }

    private suspend fun saveProgress() {
        if (!episodeLoaded) return   // mid-switch: player position doesn't match episodeNumber yet.
        val s = summary ?: return
        captureProgress()
        persist(s, episodeNumber, session.positionMs, session.durationMs)
    }

    private suspend fun persist(s: AnimeSummary, episode: Int, pos: Long, dur: Long) {
        if (pos <= 0) return
        // Don't record a position in the final stretch — otherwise "Continue" would resume at the
        // credits. Scale the window down for short clips so they still get a resumable point.
        val threshold = if (dur > 0) minOf(END_THRESHOLD_MS, dur / 10) else 0L
        if (dur > 0 && pos >= dur - threshold) return
        progress.save(s, episode, pos, dur)
    }

    // ---- Overlay control surface --------------------------------------------------------------

    fun togglePlay() = setPlaying(!session.playWhenReady)

    // The one way play intent changes on request — the overlay's button and the media session
    // (headset buttons) both land here, so an ended episode replays from the start either way.
    private fun setPlaying(play: Boolean) {
        if (play && !session.playWhenReady && currentPlayer.playbackState == Player.STATE_ENDED) {
            session.seek(0L)
            currentPlayer.seekTo(0L)
            _position.value = 0L
        }
        session.playWhenReady = play
        _playWhenReady.value = play
        currentPlayer.playWhenReady = play
    }

    fun seekBack() = seekTo(session.positionMs - 10_000L)

    fun seekForward() = seekTo(session.positionMs + 10_000L)

    fun seekTo(positionMs: Long) {
        val target = if (session.durationMs > 0) positionMs.coerceIn(0L, session.durationMs)
            else positionMs.coerceAtLeast(0L)
        // Treat a window the user deliberately seeks into as already consumed, so auto-skip doesn't
        // immediately yank them straight back out of it.
        _markers.value.firstOrNull { target in it.startMs until it.endMs }?.let { autoSkipped.add(it.startMs) }
        session.seek(target)
        if (session.attached) currentPlayer.seekTo(target)
        _position.value = target
    }

    // 'advancing' serializes every episode switch (manual prev/next AND the STATE_ENDED auto-advance),
    // so a double-tap or a tap-then-STATE_ENDED can't launch two concurrent playEpisode/load passes.
    fun goNext() {
        if (advancing || !_hasNext.value) return
        advancing = true
        loadJob?.cancel()
        loadJob = viewModelScope.launch { try { playEpisode(episodeNumber + 1) } finally { advancing = false } }
    }

    fun goPrev() {
        if (advancing || episodeNumber <= 1) return
        advancing = true
        loadJob?.cancel()
        loadJob = viewModelScope.launch { try { playEpisode(episodeNumber - 1) } finally { advancing = false } }
    }

    /**
     * Jump straight to an episode from the in-player picker (same in-place switch as prev/next).
     * No lower bound: the picker only offers episodes that exist, and some series expose an
     * episode 0 (specials) that a `< 1` guard would silently swallow.
     */
    fun jumpTo(number: Int) {
        if (advancing || number == episodeNumber) return
        advancing = true
        loadJob?.cancel()
        loadJob = viewModelScope.launch { try { playEpisode(number) } finally { advancing = false } }
    }

    fun setSpeed(speed: Float) {
        val s = speed.coerceIn(0.25f, 3f)
        currentPlayer.setPlaybackSpeed(s)
        _speed.value = s
    }

    fun selectTextTrack(index: Int) {
        val (group, trackIndex) = textGroups.getOrNull(index) ?: return
        val format = group.getFormat(trackIndex)
        textChoice = TextChoice(format.label, format.language)
        restoreTextChoice = false
        showTextTrack(group, trackIndex)
    }

    private fun showTextTrack(group: TrackGroup, trackIndex: Int) {
        currentPlayer.trackSelectionParameters = currentPlayer.trackSelectionParameters.buildUpon()
            .setTrackTypeDisabled(C.TRACK_TYPE_TEXT, false)
            .setOverrideForType(TrackSelectionOverride(group, trackIndex))
            .build()
        _textDisabled.value = false
    }

    /**
     * The keyboard's C: captions showing → off; off → back on with the track the user last picked
     * (matched as across episodes), else the one in the subtitle setting's language, else the one the
     * media flags as default, else the first. Only a pick from the menu is remembered, so the default
     * case doesn't follow the user to the next episode. Returns the label now showing, or null when
     * captions went off or there are none.
     */
    fun toggleCaptions(): String? {
        if (textGroups.isEmpty()) return null
        // A pick made a moment ago is in the parameters before the tracks report it selected.
        val showing = currentPlayer.trackSelectionParameters.overrides.values.any { it.type == C.TRACK_TYPE_TEXT } ||
            _textTracks.value.any { it.selected }
        if (!_textDisabled.value && showing) {
            disableTextTrack()
            return null
        }
        val formats = textGroups.map { (group, index) -> group.getFormat(index) }
        val picked = textChoice?.let { matchTextChoice(it, formats) }?.takeIf { it >= 0 }
        val index = picked ?: preferredTextIndex(formats)
        if (picked != null) selectTextTrack(index)
        else textGroups[index].let { (group, trackIndex) -> showTextTrack(group, trackIndex) }
        return _textTracks.value.getOrNull(index)?.label
    }

    // The user's pick in another episode's list: the same label and language, else the same
    // language, else -1. Never the same position — the next list can hold another language there.
    private fun matchTextChoice(choice: TextChoice, formats: List<Format>): Int {
        val byLabel = formats.indexOfFirst { choice.label != null && it.label == choice.label && it.language == choice.language }
        if (byLabel >= 0) return byLabel
        return formats.indexOfFirst { choice.language != null && it.language == choice.language }
    }

    // Captions coming back on without a remembered pick: the subtitle setting's language, as when
    // an episode starts, else the media's own default, else the first.
    private fun preferredTextIndex(formats: List<Format>): Int {
        val order = TrackLanguages.subtitleOrder(mediaPrefs.subtitles)
        val codes = languageCodes(formats.map { "${it.language.orEmpty()} ${it.label.orEmpty()}" }, order)
        return firstInOrder(codes, order).takeIf { it >= 0 }
            ?: formats.indexOfFirst { it.selectionFlags and C.SELECTION_FLAG_DEFAULT != 0 }.coerceAtLeast(0)
    }

    fun disableTextTrack() {
        currentPlayer.trackSelectionParameters = currentPlayer.trackSelectionParameters.buildUpon()
            .clearOverridesOfType(C.TRACK_TYPE_TEXT)
            .setTrackTypeDisabled(C.TRACK_TYPE_TEXT, true)
            .build()
        _textDisabled.value = true
    }

    /** Manual Skip-Intro/Outro button — jump past the active window. */
    fun seekPast(marker: SkipMarker) {
        autoSkipped.add(marker.startMs)
        skipPast(marker)
    }

    fun retryPlayback() = recovery.retry()

    // ---- Off screen ----------------------------------------------------------------------------
    //
    // Closing the player doesn't throw it away: it's hidden — paused, its position saved — and kept
    // (AppNavigation's warm slot), so resuming the same episode continues this very player, buffer,
    // tracks and all, instead of loading again. One built for the resume bar's episode at app open
    // starts hidden: it resolves and buffers that episode, paused at the saved position, so Resume
    // starts at once. Hidden, it takes no media buttons, saves no progress, resolves nothing ahead
    // and builds no next-episode standby; a warmed one buffers only [STANDBY_BUFFER_US].

    /** The player left the screen (closed). */
    fun hide() {
        if (hidden || cleared) return
        hidden = true
        setPlaying(false)
        mediaSession.active = false
        recovery.pauseRetries()
        discardStandby()
        viewModelScope.launch { saveProgress() }
    }

    /**
     * The player is on screen. A hidden one comes back playing; [startMs] 0 (an episode started from
     * its beginning rather than resumed) also takes it back to the start.
     */
    fun show(startMs: Long) {
        if (!hidden) return
        hidden = false
        hiddenLoadControl?.capped = false
        mediaSession.active = true
        if (startMs == 0L && session.positionMs > 0L) seekTo(0L)
        setPlaying(true)
        recovery.resumeRetries()
        maybeLoadSeasons()
    }

    override fun onCleared() {
        // viewModelScope is already cancelled here, so persist the final position on the app scope
        // (capturing values before release(), after which the player can't be read).
        val s = summary
        captureProgress()
        val episode = episodeNumber
        val pos = session.positionMs
        val dur = session.durationMs
        cleared = true
        loadJob?.cancel()
        prefetched?.second?.cancel()
        discardStandby()
        markersJob?.cancel()
        recovery.close()
        // Only persist if the current media matches episodeNumber (not mid-switch) — the outgoing
        // episode was already saved at the top of playEpisode().
        if (s != null && episodeLoaded) appScope.launch { persist(s, episode, pos, dur) }
        mediaSession.release()
        currentPlayer.release()
    }

    /** The language settings, as read for one episode's media: [subtitles] and [audio] are ISO codes or [TrackLanguages.AUTO]/[TrackLanguages.OFF]. */
    private data class TrackPrefs(val subtitles: String, val audio: String)

    /** The episode generation a player's callbacks belong to; mutable so a standby can be promoted. */
    private class PlayerOwner(var generation: Int)

    /** Caps a hidden standby's buffer; once promoted ([capped] = false) it's the default control. */
    private class StandbyLoadControl : DefaultLoadControl() {
        @Volatile var capped = true

        override fun shouldContinueLoading(parameters: LoadControl.Parameters): Boolean =
            super.shouldContinueLoading(parameters) &&
                !(capped && parameters.bufferedDurationUs >= STANDBY_BUFFER_US)
    }

    /** The next episode's pre-cached player, its unprepared media, and what its promotion needs. */
    private class Standby(
        val episode: Int,
        val player: ExoPlayer,
        val owner: PlayerOwner,
        val loadControl: StandbyLoadControl,
        private val media: MediaSource,
        val uri: String,
        val skips: List<SkipMarker>,
        val offline: OfflineEpisode?,
        val resolvedAtMs: Long,
        val prefs: TrackPrefs,
    ) {
        private var prepared = false

        fun prepare() {
            if (prepared) return
            prepared = true
            player.setMediaSource(media, 0L)
            player.prepare()
        }
    }

    private companion object {
        const val END_THRESHOLD_MS = 5_000L
        const val MARKER_GRACE_MS = 2_500L
        const val SNIFF_TIMEOUT_MS = 1_500L

        // Pre-cache timing: resolve the next episode this long before the end, keep a standby
        // while within STANDBY_KEEP_MS of it (seeking further back releases it), and start its
        // download by STANDBY_FORCE_MS before the end even if this episode is still downloading.
        const val STANDBY_LEAD_MS = 120_000L
        const val STANDBY_KEEP_MS = 300_000L
        const val STANDBY_FORCE_MS = 20_000L
        const val STANDBY_POLL_MS = 500L
        const val STANDBY_RETRY_MS = 60_000L
        // bufferedPosition can stop a hair short of the duration once fully loaded.
        const val BUFFERED_SLACK_MS = 1_000L
        // A link older than this is re-resolved before a standby uses it, and an unpromoted online
        // standby older than STANDBY_MAX_AGE_MS (e.g. paused at the credits) is rebuilt.
        const val PREFETCH_FRESH_MS = 180_000L
        const val STANDBY_MAX_AGE_MS = 600_000L
        // Enough to ride out a cold CDN connection's slow start; more buys nothing once promoted.
        const val STANDBY_BUFFER_US = 15_000_000L
        const val INACTIVE_GENERATION = -1

        // Duplicated from :data's DownloadModule rather than shared: :app must not import
        // com.anilocal.app.data.*, and a user-agent string is not domain logic.
        const val FALLBACK_USER_AGENT =
            "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 " +
                "(KHTML, like Gecko) Chrome/124.0.0.0 Safari/537.36"
    }

    // Resolve a subtitle's MIME: trust a known file extension on the URL path, else sniff the actual
    // bytes (some sources — e.g. AnimeOnsen — serve ASS at an extension-less API URL, and declaring it
    // VTT makes the WebVTT decoder silently drop every cue). The sniff is bounded by a timeout so a
    // slow/hung sidecar can't stall playback start; VTT is the last-resort fallback (a
    // SubtitleConfiguration requires a non-null mime).
    private suspend fun resolveSubtitleMime(url: String, dataSource: CacheDataSource.Factory): String =
        subtitleMimeByPath(url)
            ?: withTimeoutOrNull(SNIFF_TIMEOUT_MS) { sniffSubtitleMime(url, dataSource) }
            ?: MimeTypes.TEXT_VTT

    // Classify by the URL *path* only (ignoring any "?token=…" query), or null if the suffix is unknown.
    private fun subtitleMimeByPath(url: String): String? {
        val path = (Uri.parse(url).path ?: url).lowercase()
        return when {
            path.endsWith(".vtt") -> MimeTypes.TEXT_VTT
            path.endsWith(".srt") -> MimeTypes.APPLICATION_SUBRIP
            path.endsWith(".ass") || path.endsWith(".ssa") -> MimeTypes.TEXT_SSA
            path.endsWith(".ttml") || path.endsWith(".dfxp") -> MimeTypes.APPLICATION_TTML
            else -> null
        }
    }

    // Read the subtitle's first bytes and classify by signature. Goes through the cache-backed factory
    // so it works for both http(s) and offline file:// subs and reuses the stream's request headers.
    // Returns null on any failure (→ caller falls back to VTT).
    private suspend fun sniffSubtitleMime(url: String, dataSource: CacheDataSource.Factory): String? = withContext(Dispatchers.IO) {
        try {
            val ds = dataSource.createDataSource()
            try {
                ds.open(DataSpec(Uri.parse(url)))
                val buf = ByteArray(1024)
                var total = 0
                while (total < buf.size) {
                    val n = ds.read(buf, total, buf.size - total)
                    if (n <= 0) break // RESULT_END_OF_INPUT (-1) or no more bytes
                    total += n
                }
                sniffSubtitleFormat(String(buf, 0, total, Charsets.UTF_8))
            } finally {
                runCatching { ds.close() }
            }
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (_: Exception) {
            null
        }
    }

    private fun sniffSubtitleFormat(raw: String): String? {
        val head = raw.trimStart('\uFEFF').trimStart()
        return when {
            head.startsWith("WEBVTT", ignoreCase = true) -> MimeTypes.TEXT_VTT
            head.startsWith("[Script Info]", ignoreCase = true) ||
                head.contains("[V4+ Styles]", ignoreCase = true) ||
                head.contains("[V4 Styles]", ignoreCase = true) -> MimeTypes.TEXT_SSA
            head.startsWith("<?xml", ignoreCase = true) || head.contains("<tt", ignoreCase = true) ->
                MimeTypes.APPLICATION_TTML
            // Cue-based: SRT uses comma millis ("…,000 -->"), WebVTT uses a dot — distinguish on that.
            head.contains("-->") ->
                if (Regex("\\d{2}:\\d{2}:\\d{2},\\d{3}\\s*-->").containsMatchIn(head)) {
                    MimeTypes.APPLICATION_SUBRIP
                } else {
                    MimeTypes.TEXT_VTT
                }
            else -> null
        }
    }
}

private fun Throwable.isNoSourceInstalled(): Boolean =
    generateSequence(this) { it.cause }.take(5).any { it is NoSourceInstalledException }

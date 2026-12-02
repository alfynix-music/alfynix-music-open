package `in`.alfynix.music

import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.media.audiofx.DynamicsProcessing
import android.media.audiofx.Equalizer
import android.media.audiofx.LoudnessEnhancer
import android.net.Uri
import android.os.Build
import androidx.media3.common.*
import androidx.media3.exoplayer.DefaultRenderersFactory
import androidx.media3.exoplayer.ExoPlaybackException
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.exoplayer.audio.DefaultAudioSink
import androidx.media3.session.MediaSession
import androidx.media3.session.MediaSessionService
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow

fun Song.item(url: String) =
    MediaItem.Builder()
        .setMediaId(id)
        .setUri(url)
        .setMediaMetadata(
            MediaMetadata.Builder()
                .setTitle(name)
                .setArtist(artist)
                .setAlbumTitle(album)
                .setExtras(
                    android.os.Bundle().apply {
                        putString("artistId", artistId)
                        putString("albumId", albumId)
                    }
                )
                .setArtworkUri(art.takeIf { it.isNotBlank() }?.let(Uri::parse))
                .build()
        )
        .build()

fun MediaItem.song() =
    Song(
        mediaId,
        mediaMetadata.title?.toString().orEmpty(),
        mediaMetadata.artist?.toString().orEmpty(),
        mediaMetadata.artworkUri?.toString().orEmpty(),
        artistId = mediaMetadata.extras?.getString("artistId").orEmpty(),
        albumId = mediaMetadata.extras?.getString("albumId").orEmpty(),
        album = mediaMetadata.albumTitle?.toString().orEmpty(),
    )

val frequencies = listOf(60, 150, 400, 1000, 3000, 10000)

data class TrackSuggestions(
    val seed: String = "",
    val tracks: List<Song> = emptyList(),
    val loading: Boolean = false,
)

class PlaybackService : MediaSessionService() {
    companion object {
        private val suggestions = MutableStateFlow(TrackSuggestions())
        val moreLikeThis = suggestions.asStateFlow()
    }

    private lateinit var exo: Player
    private lateinit var playbackListener: Player.Listener
    private lateinit var session: MediaSession
    private val jobs = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private var autoJob: Job? = null
    private var nextSuggestedId: String? = null
    private var track: Song? = null
    private val recent = ArrayDeque<Song>()
    private var played = 0
    private var recorded = false
    private var snapshotAt = 0L
    private var networkRetry: Job? = null
    private var retryItem: MediaItem? = null
    private var retryCount = 0

    private fun checkpoint() {
        if (exo.currentMediaItem == null) return
        val items = org.json.JSONArray()
        for (i in 0 until exo.mediaItemCount) {
            val m = exo.getMediaItemAt(i)
            items.put(m.song().json().put("uri", m.localConfiguration?.uri?.toString()))
        }
        Store.prefs
            .edit()
            .putString("resume-queue", items.toString())
            .putInt("resume-index", exo.currentMediaItemIndex)
            .putLong("resume-pos", exo.contentPosition.coerceAtLeast(0))
            .apply()
    }

    private var processor: DynamicsProcessing? = null
    private var legacyEq: Equalizer? = null
    private var frameworkBoost: LoudnessEnhancer? = null
    private val boost = BoostProcessor()
    private var effectSession = 0
    private val changed =
        android.content.SharedPreferences.OnSharedPreferenceChangeListener { _, key ->
            if (key == "boost") {
                boost.percent = Store.prefs.getInt("boost", 100)
                if (exo is CompatibilityPlayer) applyAudio(effectSession)
            }
            if (key?.startsWith("eq") == true) applyAudio(effectSession)
            if (key == "autoplay") {
                if (Store.prefs.getBoolean("autoplay", true)) recommend()
                else {
                    for (i in exo.mediaItemCount - 1 downTo exo.currentMediaItemIndex + 1) {
                        if (exo.getMediaItemAt(i).mediaId == nextSuggestedId) exo.removeMediaItem(i)
                    }
                    nextSuggestedId = null
                }
            }
        }

    override fun onCreate() {
        super.onCreate()
        Store.init(this)
        boost.percent = Store.prefs.getInt("boost", 100)
        val renderers =
            object : DefaultRenderersFactory(this) {
                override fun buildAudioSink(
                    context: Context,
                    enableFloatOutput: Boolean,
                    enableAudioTrackPlaybackParams: Boolean,
                ) =
                    DefaultAudioSink.Builder(context)
                        .setEnableFloatOutput(false)
                        .setAudioProcessors(arrayOf(boost))
                        .build()
            }
        renderers.setEnableDecoderFallback(true)
        exo =
            ExoPlayer.Builder(this, renderers).build().apply {
                setAudioAttributes(
                    AudioAttributes.Builder()
                        .setUsage(C.USAGE_MEDIA)
                        .setContentType(C.AUDIO_CONTENT_TYPE_MUSIC)
                        .build(),
                    true,
                )
                setHandleAudioBecomingNoisy(true)
                setWakeMode(C.WAKE_MODE_LOCAL)
            }
        val open =
            PendingIntent.getActivity(
                this,
                0,
                Intent(this, MusicActivity::class.java),
                PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
            )
        session = MediaSession.Builder(this, exo).setSessionActivity(open).build()
        runCatching {
            val saved =
                org.json
                    .JSONArray(Store.prefs.getString("resume-queue", "[]"))
                    .objects()
                    .mapNotNull { o ->
                        val url = o.optString("uri")
                        val song = Song.saved(o)
                        val local = Offline.local(song)?.stream(Store.prefs.getInt("quality", 320))
                        if (local != null) song.item(local)
                        else if (
                            url.startsWith("https://") ||
                                url.startsWith("file:") &&
                                    java.io.File(android.net.Uri.parse(url).path.orEmpty()).isFile
                        )
                            song.item(url)
                        else null
                    }
            if (saved.isNotEmpty()) {
                exo.setMediaItems(
                    saved,
                    Store.prefs.getInt("resume-index", 0).coerceIn(saved.indices),
                    Store.prefs.getLong("resume-pos", 0),
                )
                track = exo.currentMediaItem?.song()
            }
            exo.repeatMode = Store.prefs.getInt("repeat", Player.REPEAT_MODE_OFF)
        }
        playbackListener =
            object : Player.Listener {
                override fun onAudioSessionIdChanged(id: Int) {
                    applyAudio(id)
                }

                override fun onMediaItemTransition(item: MediaItem?, reason: Int) {
                    val prev = track
                    if (!recorded && prev != null && played > 0)
                        event(
                            prev,
                            if (reason == Player.MEDIA_ITEM_TRANSITION_REASON_AUTO) "play"
                            else "skip",
                        )
                    track = item?.song()
                    track?.let {
                        recent.addLast(it)
                        if (recent.size > 30) recent.removeFirst()
                    }
                    played = 0
                    recorded = false
                    autoJob?.cancel()
                    autoJob = null
                    suggestions.value =
                        TrackSuggestions(item?.mediaId.orEmpty(), loading = item != null)
                    recommend()
                }

                override fun onIsPlayingChanged(playing: Boolean) {
                    if (playing) recommend() else checkpoint()
                }

                override fun onPlayerError(error: PlaybackException) {
                    android.util.Log.e(
                        "AlfynixPlayback",
                        "Playback failed: ${error.errorCodeName}",
                        error,
                    )
                    val original = exo
                    val failedItem = original.currentMediaItem
                    if (failedItem != retryItem) {
                        retryItem = failedItem
                        retryCount = 0
                    }
                    if (error.errorCode in 2000..2004 && retryCount < 2 && original.playWhenReady) {
                        retryCount++
                        networkRetry?.cancel()
                        networkRetry =
                            jobs.launch {
                                delay(retryCount * 900L)
                                if (
                                    exo === original &&
                                        original.currentMediaItem == failedItem &&
                                        original.playerError === error &&
                                        original.playWhenReady
                                )
                                    original.prepare()
                            }
                        return
                    }
                    val unexpected =
                        (error as? ExoPlaybackException)?.type ==
                            ExoPlaybackException.TYPE_UNEXPECTED
                    if (
                        original is ExoPlayer &&
                            (unexpected ||
                                error.errorCode in 4001..4006 ||
                                error.errorCode in 5001..5004) &&
                            original.currentMediaItem != null
                    ) {
                        val id = original.currentMediaItem?.mediaId
                        // Media3 dispatches the error before completing its transition to IDLE.
                        jobs.launch {
                            yield()
                            if (
                                exo === original &&
                                    original.currentMediaItem?.mediaId == id &&
                                    original.playerError === error
                            )
                                recoverWithFramework(original)
                        }
                    } else {
                        val cause = generateSequence<Throwable>(error) { it.cause }.last()
                        Store.notice =
                            "${error.errorCodeName}: ${cause.javaClass.simpleName} · ${cause.message.orEmpty().substringBefore("https://").take(120)}"
                    }
                }
            }
        exo.addListener(playbackListener)
        Store.prefs.registerOnSharedPreferenceChangeListener(changed)
        jobs.launch {
            while (isActive) {
                delay(1000)
                val now = System.currentTimeMillis()
                val deadline = Store.prefs.getLong("sleep-until", 0)
                if (deadline > 0 && now >= deadline) {
                    exo.pause()
                    Store.prefs.edit().remove("sleep-until").apply()
                }
                if (exo.isPlaying) {
                    if (now - snapshotAt > 10000) {
                        checkpoint()
                        snapshotAt = now
                    }
                    played++
                    if (
                        !recorded &&
                            played >=
                                minOf(30, (exo.duration.coerceAtLeast(3000) * 0.65 / 1000).toInt())
                    ) {
                        recorded = true
                        track?.let { event(it, "play") }
                    }
                    if (played == 3) recommend()
                }
            }
        }
    }

    private fun recoverWithFramework(original: ExoPlayer) {
        val items = (0 until original.mediaItemCount).map(original::getMediaItemAt)
        if (items.isEmpty()) return
        val start = original.currentMediaItemIndex.coerceIn(items.indices)
        val position = original.contentPosition.coerceAtLeast(0)
        val resume = original.playWhenReady
        val replacement = CompatibilityPlayer(this, ::applyAudio)
        original.removeListener(playbackListener)
        autoJob?.cancel()
        releaseEffects()
        effectSession = 0
        replacement.setMediaItems(items, start, position)
        replacement.repeatMode = original.repeatMode
        session.setPlayer(replacement)
        exo = replacement
        original.release()
        replacement.addListener(playbackListener)
        replacement.prepare()
        replacement.playWhenReady = resume
        recommend()
    }

    private fun event(song: Song, kind: String) {
        jobs.launch {
            runCatching { Store.record(song, kind) }
                .onFailure { Store.notice = "Listening history could not sync." }
        }
    }

    private fun recommend() {
        val seed = track ?: return
        fun appendIfNeeded(tracks: List<Song>) {
            if (
                exo.currentMediaItem?.mediaId != seed.id ||
                    exo.repeatMode != Player.REPEAT_MODE_OFF ||
                    exo.hasNextMediaItem() ||
                    !Store.prefs.getBoolean("autoplay", true)
            )
                return
            val next = tracks.firstOrNull() ?: return
            val url = next.stream(Store.prefs.getInt("quality", 320)) ?: return
            nextSuggestedId = next.id
            val ended = exo.playbackState == Player.STATE_ENDED && exo.playWhenReady
            exo.addMediaItem(next.item(url))
            if (ended) {
                exo.seekToNextMediaItem()
                exo.prepare()
                exo.play()
            }
        }
        val cached = suggestions.value
        if (cached.seed == seed.id && cached.tracks.isNotEmpty()) {
            appendIfNeeded(cached.tracks)
            return
        }
        if (autoJob?.isActive == true) return
        autoJob =
            jobs.launch {
                val prior = Store.recentPicks()
                val related = async {
                    runCatching { Catalog.related(seed.id) }.getOrDefault(emptyList())
                }
                val artist =
                    Store.collection.history
                        .firstOrNull { it.kind == "play" && it.song.artist != seed.artist }
                        ?.song
                        ?.artist
                val extra = async {
                    runCatching { Catalog.search((artist ?: seed.artist).substringBefore(',')) }
                        .getOrDefault(emptyList())
                }
                fun matching(candidates: List<Song>) =
                    rank(
                            distinctTracks(
                                candidates,
                                recent.toList() +
                                    prior +
                                    (0 until exo.mediaItemCount).map {
                                        exo.getMediaItemAt(it).song()
                                    },
                            ),
                            Store.collection,
                            seed.id.hashCode(),
                            seed,
                        )
                        .filter { it.urls.isNotEmpty() }
                        .take(16)
                val primary = related.await()
                ensureActive()
                val early = matching(primary)
                if (early.isNotEmpty() && exo.currentMediaItem?.mediaId == seed.id) {
                    suggestions.value = TrackSuggestions(seed.id, early)
                    appendIfNeeded(early)
                }
                var tracks = matching(primary + extra.await())
                if (tracks.size < 5) {
                    val deeper =
                        runCatching {
                                Catalog.search(
                                    seed.artist.substringBefore(','),
                                    2 + (recent.size % 4),
                                )
                            }
                            .getOrDefault(emptyList())
                    tracks = matching(primary + extra.await() + deeper)
                }
                ensureActive()
                if (exo.currentMediaItem?.mediaId != seed.id) return@launch
                suggestions.value = TrackSuggestions(seed.id, tracks)
                Store.issued(tracks)
                appendIfNeeded(tracks)
            }
    }

    private fun releaseEffects() {
        if (Build.VERSION.SDK_INT >= 28) processor?.release()
        legacyEq?.release()
        frameworkBoost?.release()
        frameworkBoost = null
        processor = null
        legacyEq = null
    }

    private fun applyAudio(id: Int) {
        if (id <= 0) return
        if (effectSession != id) {
            releaseEffects()
            effectSession = id
        }
        val gain =
            if (exo is CompatibilityPlayer)
                (20 * kotlin.math.log10(boost.percent.coerceIn(100, 200) / 100.0)).toFloat()
            else 0f
        if (gain == 0f && frequencies.indices.all { Store.prefs.getInt("eq$it", 0) == 0 }) {
            releaseEffects()
            return
        }
        if (Build.VERSION.SDK_INT >= 28) {
            val applied =
                runCatching {
                        val dp =
                            processor
                                ?: DynamicsProcessing(
                                        0,
                                        id,
                                        DynamicsProcessing.Config.Builder(
                                                0,
                                                2,
                                                true,
                                                6,
                                                false,
                                                0,
                                                false,
                                                0,
                                                true,
                                            )
                                            .build(),
                                    )
                                    .also { processor = it }
                        for (i in frequencies.indices) {
                            dp.setPreEqBandAllChannelsTo(
                                i,
                                DynamicsProcessing.EqBand(
                                    true,
                                    frequencies[i].toFloat(),
                                    Store.prefs.getInt("eq$i", 0).toFloat(),
                                ),
                            )
                        }
                        dp.setLimiterAllChannelsTo(
                            DynamicsProcessing.Limiter(true, true, 0, 1f, 65f, 20f, -2f, 0f)
                        )
                        val headroom =
                            frequencies.indices
                                .maxOf { Store.prefs.getInt("eq$it", 0) }
                                .coerceAtLeast(0)
                        dp.setInputGainAllChannelsTo(gain - headroom)
                        dp.enabled = true
                    }
                    .isSuccess
            if (applied) return
        }
        runCatching {
            val eq = legacyEq ?: Equalizer(0, id).also { legacyEq = it }
            val headroom =
                frequencies.indices.maxOf { Store.prefs.getInt("eq$it", 0) }.coerceAtLeast(0)
            for (i in frequencies.indices) {
                val band = eq.getBand(frequencies[i] * 1000)
                eq.setBandLevel(
                    band,
                    ((Store.prefs.getInt("eq$i", 0) - headroom) * 100)
                        .coerceIn(eq.bandLevelRange[0].toInt(), eq.bandLevelRange[1].toInt())
                        .toShort(),
                )
            }
            eq.enabled = true
        }
        if (exo is CompatibilityPlayer)
            runCatching {
                val effect = frameworkBoost ?: LoudnessEnhancer(id).also { frameworkBoost = it }
                effect.setTargetGain((gain * 100).toInt())
                effect.enabled = gain > 0
            }
    }

    override fun onGetSession(controllerInfo: MediaSession.ControllerInfo) = session

    override fun onDestroy() {
        checkpoint()
        Store.prefs.unregisterOnSharedPreferenceChangeListener(changed)
        jobs.cancel()
        releaseEffects()
        session.release()
        exo.release()
        super.onDestroy()
    }
}

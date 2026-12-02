package `in`.alfynix.music

import android.content.*
import android.media.AudioFocusRequest
import android.media.AudioManager
import android.media.MediaPlayer
import android.os.Looper
import android.os.PowerManager
import androidx.core.content.ContextCompat
import androidx.media3.common.*
import com.google.common.util.concurrent.Futures

/** Framework playback for devices where the MediaCodec/AudioTrack path fails at startup. */
class CompatibilityPlayer(private val context: Context, private val audioSession: (Int) -> Unit) :
    SimpleBasePlayer(Looper.getMainLooper()) {
    private data class Entry(
        val item: MediaItem,
        val uid: Any = Any(),
        var duration: Long = C.TIME_UNSET,
    )

    private val queue = mutableListOf<Entry>()
    private var index = 0
    private var engine: MediaPlayer? = null
    private var phase = Player.STATE_IDLE
    private var repeatSetting = Player.REPEAT_MODE_OFF
    private var requested = false
    private var resumeOnFocus = false
    private var position = 0L
    private var failure: PlaybackException? = null
    private val frameworkAttributes =
        android.media.AudioAttributes.Builder()
            .setUsage(android.media.AudioAttributes.USAGE_MEDIA)
            .setContentType(android.media.AudioAttributes.CONTENT_TYPE_MUSIC)
            .build()
    private val manager = context.getSystemService(AudioManager::class.java)
    private var focused = false
    private val focus =
        AudioFocusRequest.Builder(AudioManager.AUDIOFOCUS_GAIN)
            .setAudioAttributes(frameworkAttributes)
            .setOnAudioFocusChangeListener { change ->
                when (change) {
                    AudioManager.AUDIOFOCUS_GAIN -> {
                        focused = true
                        engine?.setVolume(1f, 1f)
                        if (resumeOnFocus) {
                            requested = true
                            startIfReady()
                        }
                        resumeOnFocus = false
                    }
                    AudioManager.AUDIOFOCUS_LOSS_TRANSIENT_CAN_DUCK -> engine?.setVolume(.25f, .25f)
                    else -> {
                        resumeOnFocus =
                            change == AudioManager.AUDIOFOCUS_LOSS_TRANSIENT && requested
                        requested = false
                        focused = false
                        pauseIfPlaying()
                    }
                }
                invalidateState()
            }
            .build()
    private val noisy =
        object : BroadcastReceiver() {
            override fun onReceive(context: Context, intent: Intent) {
                if (intent.action == AudioManager.ACTION_AUDIO_BECOMING_NOISY) pause()
            }
        }

    init {
        ContextCompat.registerReceiver(
            context,
            noisy,
            IntentFilter(AudioManager.ACTION_AUDIO_BECOMING_NOISY),
            ContextCompat.RECEIVER_NOT_EXPORTED,
        )
    }

    private fun abandon() {
        if (focused || resumeOnFocus) manager.abandonAudioFocusRequest(focus)
        focused = false
        resumeOnFocus = false
    }

    private fun pauseIfPlaying() {
        if (phase == Player.STATE_READY && engine?.isPlaying == true) engine?.pause()
    }

    private fun drop() {
        engine?.release()
        engine = null
    }

    private fun fail(cause: Throwable) {
        phase = Player.STATE_IDLE
        requested = false
        drop()
        abandon()
        failure =
            PlaybackException(
                "Android audio: ${cause.message}",
                cause,
                PlaybackException.ERROR_CODE_UNSPECIFIED,
            )
        invalidateState()
    }

    private fun startIfReady() {
        if (phase != Player.STATE_READY || !requested) return
        if (!focused)
            focused = manager.requestAudioFocus(focus) == AudioManager.AUDIOFOCUS_REQUEST_GRANTED
        if (focused) engine?.start() else requested = false
    }

    private fun open() {
        drop()
        failure = null
        val entry =
            queue.getOrNull(index)
                ?: run {
                    phase = Player.STATE_IDLE
                    return
                }
        phase = Player.STATE_BUFFERING
        try {
            val uri = requireNotNull(entry.item.localConfiguration?.uri) { "Missing audio link" }
            val p = MediaPlayer()
            engine = p
            p.setAudioAttributes(frameworkAttributes)
            p.setWakeMode(context, PowerManager.PARTIAL_WAKE_LOCK)
            p.setOnPreparedListener {
                if (engine !== it) return@setOnPreparedListener
                try {
                    phase = Player.STATE_READY
                    entry.duration = it.duration.toLong().takeIf { ms -> ms > 0 } ?: C.TIME_UNSET
                    if (position > 0) it.seekTo(position, MediaPlayer.SEEK_CLOSEST)
                    audioSession(it.audioSessionId)
                    startIfReady()
                    invalidateState()
                } catch (e: RuntimeException) {
                    fail(e)
                }
            }
            p.setOnErrorListener { mp, what, extra ->
                if (engine === mp) fail(IllegalStateException("MediaPlayer $what/$extra"))
                true
            }
            p.setOnCompletionListener { mp ->
                if (engine === mp) {
                    if (repeatSetting != Player.REPEAT_MODE_OFF || index + 1 < queue.size) {
                        if (repeatSetting != Player.REPEAT_MODE_ONE)
                            index = (index + 1) % queue.size
                        position = 0
                        open()
                    } else {
                        position = entry.duration.coerceAtLeast(0)
                        phase = Player.STATE_ENDED
                        abandon()
                    }
                    invalidateState()
                }
            }
            p.setDataSource(context, uri)
            p.prepareAsync()
        } catch (e: Exception) {
            fail(e)
        }
    }

    private val commands =
        Player.Commands.Builder()
            .addAll(
                Player.COMMAND_PLAY_PAUSE,
                Player.COMMAND_SET_REPEAT_MODE,
                Player.COMMAND_PREPARE,
                Player.COMMAND_STOP,
                Player.COMMAND_RELEASE,
                Player.COMMAND_SET_MEDIA_ITEM,
                Player.COMMAND_CHANGE_MEDIA_ITEMS,
                Player.COMMAND_GET_TIMELINE,
                Player.COMMAND_GET_CURRENT_MEDIA_ITEM,
                Player.COMMAND_GET_METADATA,
                Player.COMMAND_SEEK_IN_CURRENT_MEDIA_ITEM,
                Player.COMMAND_SEEK_TO_MEDIA_ITEM,
                Player.COMMAND_SEEK_TO_DEFAULT_POSITION,
                Player.COMMAND_SEEK_TO_NEXT,
                Player.COMMAND_SEEK_TO_PREVIOUS,
                Player.COMMAND_SEEK_TO_NEXT_MEDIA_ITEM,
                Player.COMMAND_SEEK_TO_PREVIOUS_MEDIA_ITEM,
            )
            .build()

    override fun getState(): State {
        val builder =
            State.Builder()
                .setAvailableCommands(commands)
                .setRepeatMode(repeatSetting)
                .setPlaylist(
                    queue.map {
                        MediaItemData.Builder(it.uid)
                            .setMediaItem(it.item)
                            .setMediaMetadata(it.item.mediaMetadata)
                            .setDurationUs(
                                if (it.duration == C.TIME_UNSET) C.TIME_UNSET
                                else it.duration * 1000
                            )
                            .setIsSeekable(true)
                            .build()
                    }
                )
                .setPlayWhenReady(requested, Player.PLAY_WHEN_READY_CHANGE_REASON_USER_REQUEST)
                .setPlaybackState(phase)
                .setPlayerError(failure)
        if (queue.isNotEmpty()) builder.setCurrentMediaItemIndex(index)
        return builder
            .setContentPositionMs(
                if (phase == Player.STATE_READY) engine?.currentPosition?.toLong() ?: position
                else position
            )
            .build()
    }

    override fun handlePrepare() =
        Futures.immediateVoidFuture().also { if (queue.isNotEmpty()) open() }

    override fun handleSetRepeatMode(mode: Int) =
        Futures.immediateVoidFuture().also { repeatSetting = mode }

    override fun handleSetPlayWhenReady(play: Boolean) =
        Futures.immediateVoidFuture().also {
            requested = play
            resumeOnFocus = false
            if (play) startIfReady()
            else {
                pauseIfPlaying()
                abandon()
            }
        }

    override fun handleSetMediaItems(items: List<MediaItem>, start: Int, pos: Long) =
        Futures.immediateVoidFuture().also {
            val prepared = phase != Player.STATE_IDLE
            drop()
            queue.clear()
            queue.addAll(items.map { Entry(it) })
            index = start.coerceIn(0, maxOf(0, queue.lastIndex))
            position = pos.coerceAtLeast(0)
            phase = Player.STATE_IDLE
            failure = null
            if (prepared) open()
        }

    override fun handleAddMediaItems(at: Int, items: List<MediaItem>) =
        Futures.immediateVoidFuture().also {
            if (queue.isNotEmpty() && at <= index) index += items.size
            queue.addAll(at, items.map { Entry(it) })
        }

    override fun handleMoveMediaItems(from: Int, to: Int, newIndex: Int) =
        Futures.immediateVoidFuture().also {
            val active = queue.getOrNull(index)
            val moved = queue.subList(from, to).toList()
            queue.subList(from, to).clear()
            queue.addAll(newIndex, moved)
            index = queue.indexOf(active).coerceAtLeast(0)
        }

    override fun handleRemoveMediaItems(from: Int, to: Int) =
        Futures.immediateVoidFuture().also {
            val active = queue.getOrNull(index)
            queue.subList(from, to).clear()
            val after = queue.indexOf(active)
            if (after >= 0) index = after
            else {
                index = from.coerceAtMost(queue.lastIndex).coerceAtLeast(0)
                position = 0
                open()
            }
        }

    override fun handleSeek(item: Int, pos: Long, command: Int) =
        Futures.immediateVoidFuture().also {
            if (item !in queue.indices) return@also
            position = pos.coerceAtLeast(0)
            if (index != item || phase == Player.STATE_ENDED) {
                index = item
                open()
            } else if (phase == Player.STATE_READY)
                engine?.seekTo(position, MediaPlayer.SEEK_CLOSEST)
        }

    override fun handleStop() =
        Futures.immediateVoidFuture().also {
            drop()
            abandon()
            phase = Player.STATE_IDLE
            failure = null
            position = 0
        }

    override fun handleRelease() =
        Futures.immediateVoidFuture().also {
            context.unregisterReceiver(noisy)
            drop()
            abandon()
        }
}

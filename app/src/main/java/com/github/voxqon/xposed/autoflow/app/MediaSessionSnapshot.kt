package com.github.voxqon.xposed.autoflow.app

import android.media.session.MediaController
import android.media.session.PlaybackState

/** Privacy-minimal state from a platform media session; metadata and track names are omitted. */
internal data class MediaSessionSnapshot(
    val packageName: String,
    val playback: Playback,
    val supportedActions: Long,
) {
    enum class Playback { PLAYING, PAUSED, STOPPED, BUFFERING, CONNECTING, ERROR, OTHER, UNKNOWN }
    enum class Control { PLAY, PAUSE, PLAY_PAUSE, NEXT, PREVIOUS, STOP }

    fun supports(control: Control): Boolean {
        val required = when (control) {
            Control.PLAY -> PlaybackState.ACTION_PLAY
            Control.PAUSE -> PlaybackState.ACTION_PAUSE
            Control.PLAY_PAUSE -> PlaybackState.ACTION_PLAY_PAUSE
            Control.NEXT -> PlaybackState.ACTION_SKIP_TO_NEXT
            Control.PREVIOUS -> PlaybackState.ACTION_SKIP_TO_PREVIOUS
            Control.STOP -> PlaybackState.ACTION_STOP
        }
        return (supportedActions and required) != 0L
    }

    companion object {
        fun from(controller: MediaController): MediaSessionSnapshot {
            val playbackState = controller.playbackState
            return MediaSessionSnapshot(
                packageName = controller.packageName,
                playback = fromPlatformState(playbackState?.state),
                supportedActions = playbackState?.actions ?: 0L,
            )
        }

        internal fun fromPlatformState(state: Int?): Playback = when (state) {
            PlaybackState.STATE_PLAYING -> Playback.PLAYING
            PlaybackState.STATE_PAUSED -> Playback.PAUSED
            PlaybackState.STATE_STOPPED, PlaybackState.STATE_NONE -> Playback.STOPPED
            PlaybackState.STATE_BUFFERING -> Playback.BUFFERING
            PlaybackState.STATE_CONNECTING -> Playback.CONNECTING
            PlaybackState.STATE_ERROR -> Playback.ERROR
            null -> Playback.UNKNOWN
            else -> Playback.OTHER
        }
    }
}

internal sealed interface MediaTargetResolution {
    data class Selected(val session: MediaSessionSnapshot) : MediaTargetResolution
    data object NoSession : MediaTargetResolution
    data class NotFound(val packageName: String) : MediaTargetResolution
    data class Ambiguous(val packageNames: List<String>) : MediaTargetResolution
}

internal fun resolveMediaTarget(
    sessions: List<MediaSessionSnapshot>,
    packageName: String? = null,
): MediaTargetResolution {
    if (sessions.isEmpty()) return MediaTargetResolution.NoSession
    val candidates = if (packageName.isNullOrBlank()) sessions else sessions.filter { it.packageName == packageName }
    if (candidates.isEmpty()) return MediaTargetResolution.NotFound(packageName.orEmpty())
    return if (candidates.size == 1) MediaTargetResolution.Selected(candidates.single())
    else MediaTargetResolution.Ambiguous(candidates.map { it.packageName }.distinct().sorted())
}

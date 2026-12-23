package com.github.voxqon.xposed.autoflow.app

import android.media.session.PlaybackState
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class MediaSessionSnapshotTest {
    @Test
    fun mapsStatesWithoutIncludingTrackMetadata() {
        assertEquals(MediaSessionSnapshot.Playback.PLAYING,
            MediaSessionSnapshot.fromPlatformState(PlaybackState.STATE_PLAYING))
        assertEquals(MediaSessionSnapshot.Playback.PAUSED,
            MediaSessionSnapshot.fromPlatformState(PlaybackState.STATE_PAUSED))
        assertEquals(MediaSessionSnapshot.Playback.UNKNOWN, MediaSessionSnapshot.fromPlatformState(null))
    }

    @Test
    fun controlsAreCheckedAgainstPlayerCapabilities() {
        val session = MediaSessionSnapshot("com.player", MediaSessionSnapshot.Playback.PLAYING,
            PlaybackState.ACTION_PAUSE or PlaybackState.ACTION_SKIP_TO_NEXT)
        assertTrue(session.supports(MediaSessionSnapshot.Control.PAUSE))
        assertTrue(session.supports(MediaSessionSnapshot.Control.NEXT))
        assertFalse(session.supports(MediaSessionSnapshot.Control.PLAY))
    }

    @Test
    fun targetResolutionExplainsAbsentAndAmbiguousSessions() {
        val one = MediaSessionSnapshot("com.player", MediaSessionSnapshot.Playback.PAUSED, 0)
        assertEquals(MediaTargetResolution.Selected(one), resolveMediaTarget(listOf(one), "com.player"))
        assertEquals(MediaTargetResolution.NoSession, resolveMediaTarget(emptyList()))
        assertEquals(MediaTargetResolution.NotFound("com.missing"),
            resolveMediaTarget(listOf(one), "com.missing"))
        assertTrue(resolveMediaTarget(listOf(one, one)) is MediaTargetResolution.Ambiguous)
    }
}

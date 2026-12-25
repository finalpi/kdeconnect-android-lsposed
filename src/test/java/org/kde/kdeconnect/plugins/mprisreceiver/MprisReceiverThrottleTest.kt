/* SPDX-License-Identifier: GPL-3.0-only */
package org.kde.kdeconnect.plugins.mprisreceiver

import android.media.session.PlaybackState
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class MprisReceiverThrottleTest {
    @Test
    fun firstStateAlwaysNotifies() {
        val current = MprisReceiverPlayer.PlaybackSignature(
            state = PlaybackState.STATE_PLAYING,
            actions = PlaybackState.ACTION_PLAY_PAUSE,
            speed = 1.0f,
            position = 10_000L,
            timestampMs = 1_000L,
        )
        assertTrue(MprisReceiverPlayer.shouldNotifyPlaybackState(null, current))
    }

    @Test
    fun linearPlayingProgressTicksAreSuppressed() {
        val base = MprisReceiverPlayer.PlaybackSignature(
            state = PlaybackState.STATE_PLAYING,
            actions = PlaybackState.ACTION_PLAY_PAUSE or PlaybackState.ACTION_SEEK_TO,
            speed = 1.0f,
            position = 10_000L,
            timestampMs = 50_000L,
        )
        // Simulate Flutter audio_service firing every 30ms for 10 seconds with steady 1.0x progress
        for (step in 1..300) {
            val dt = step * 30L
            val tick = base.copy(position = base.position + dt, timestampMs = base.timestampMs + dt)
            assertFalse("Steady progress tick at +${dt}ms should be suppressed", MprisReceiverPlayer.shouldNotifyPlaybackState(base, tick))
        }
    }

    @Test
    fun stateActionSpeedAndSeekChangesNotifyImmediately() {
        val base = MprisReceiverPlayer.PlaybackSignature(
            state = PlaybackState.STATE_PLAYING,
            actions = PlaybackState.ACTION_PLAY_PAUSE or PlaybackState.ACTION_SEEK_TO,
            speed = 1.0f,
            position = 30_000L,
            timestampMs = 100_000L,
        )
        // Pause
        assertTrue(MprisReceiverPlayer.shouldNotifyPlaybackState(base, base.copy(state = PlaybackState.STATE_PAUSED, timestampMs = 100_500L)))
        // Speed change
        assertTrue(MprisReceiverPlayer.shouldNotifyPlaybackState(base, base.copy(speed = 1.5f, position = 30_500L, timestampMs = 100_500L)))
        // Actions change
        assertTrue(MprisReceiverPlayer.shouldNotifyPlaybackState(base, base.copy(actions = PlaybackState.ACTION_PLAY_PAUSE, position = 30_500L, timestampMs = 100_500L)))
        // User seek forward by 10 seconds
        assertTrue(MprisReceiverPlayer.shouldNotifyPlaybackState(base, base.copy(position = 40_500L, timestampMs = 100_500L)))
        // User seek backward by 5 seconds
        assertTrue(MprisReceiverPlayer.shouldNotifyPlaybackState(base, base.copy(position = 25_500L, timestampMs = 100_500L)))
        // Duplicate paused callback with same position is suppressed
        val paused = base.copy(state = PlaybackState.STATE_PAUSED, speed = 0f, position = 30_000L, timestampMs = 101_000L)
        assertFalse(MprisReceiverPlayer.shouldNotifyPlaybackState(paused, paused.copy(timestampMs = 102_000L)))
    }
}

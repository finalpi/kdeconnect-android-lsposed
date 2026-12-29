/*
 * SPDX-FileCopyrightText: 2018 Nicolas Fella <nicolas.fella@gmx.de>
 *
 * SPDX-License-Identifier: GPL-2.0-only OR GPL-3.0-only OR LicenseRef-KDE-Accepted-GPL
 */
package org.kde.kdeconnect.plugins.mprisreceiver

import android.graphics.Bitmap
import android.media.MediaMetadata
import android.media.session.MediaController
import android.media.session.PlaybackState
import android.net.Uri
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.util.Pair
import androidx.core.net.toUri
import org.kde.kdeconnect.NetworkPacket
import java.io.ByteArrayOutputStream
import kotlin.math.abs

internal class MprisReceiverPlayer(
    private val controller: MediaController,
    val name: String,
    private val onChanged: (MprisReceiverPlayer) -> Unit,
) {
    /**
     * Immutable snapshot of the current album art. Updated on the main thread but read from
     * other threads, so it is swapped as a whole to keep the url and bitmap consistent.
     */
    class AlbumArt(
        val hash: Long,
        val bitmap: Bitmap,
        val url: String,
        val album: String?,
        val artist: String?,
    ) {
        /**
         * Get the art as a JPG image serialized into a bytearray.
         */
        fun toJpeg(): ByteArray {
            val stream = ByteArrayOutputStream()
            bitmap.compress(Bitmap.CompressFormat.JPEG, 90, stream)
            return stream.toByteArray()
        }
    }

    @Volatile
    var art: AlbumArt? = null
        private set

    private val handler = Handler(Looper.getMainLooper())
    private var released = false
    private var emitScheduled = false
    private var cachedPlaybackState: PlaybackState? = null
    private var cachedMetadata: MediaMetadata? = null
    private var cachedVolume: Int? = null

    private var lastNotifiedPlayback: PlaybackSignature? = null
    private var lastNotifiedMetadata: MetadataSignature? = null
    private var lastNotifiedVolume: Int? = null

    private val emitRunnable = Runnable {
        emitScheduled = false
        if (!released) {
            onChanged(this@MprisReceiverPlayer)
        }
    }

    private fun scheduleChanged() {
        if (released || emitScheduled) return
        emitScheduled = true
        handler.postDelayed(emitRunnable, COALESCE_DELAY_MS)
    }

    private val callback = object : MediaController.Callback() {
        override fun onPlaybackStateChanged(state: PlaybackState?) {
            cachedPlaybackState = state
            val nowMs = SystemClock.elapsedRealtime()
            val candidate = PlaybackSignature.from(state, nowMs)
            if (shouldNotifyPlaybackState(lastNotifiedPlayback, candidate)) {
                scheduleChanged()
            }
        }

        override fun onMetadataChanged(metadata: MediaMetadata?) {
            cachedMetadata = metadata
            updateArt(metadata)
            val candidate = MetadataSignature.from(metadata, art?.url ?: "")
            if (candidate != lastNotifiedMetadata) {
                scheduleChanged()
            }
        }

        override fun onAudioInfoChanged(info: MediaController.PlaybackInfo) {
            // Note: not called by all media players
            val newVol = computeVolumePercent(info)
            cachedVolume = newVol
            if (newVol != lastNotifiedVolume) {
                scheduleChanged()
            }
        }
    }

    init {
        val initialMeta = controller.metadata
        cachedMetadata = initialMeta
        cachedPlaybackState = controller.playbackState
        val artAndUri: Pair<Bitmap, String>? = getArtAndUri(initialMeta)
        if (artAndUri != null) {
            val hash = hashBitmap(artAndUri.first)
            art = AlbumArt(hash, artAndUri.first, makeArtUrl(hash, artAndUri.second), extractAlbum(initialMeta), extractArtist(initialMeta))
        }
        controller.registerCallback(callback, handler)
    }

    fun release() {
        released = true
        emitScheduled = false
        handler.removeCallbacks(emitRunnable)
        controller.unregisterCallback(callback)
    }

    /**
     * Populates a metadata [NetworkPacket] with at most a single Binder snapshot per field group,
     * avoiding redundant per-property Binder IPCs and recording the sent state for throttling.
     */
    fun fillMetadataPacket(np: NetworkPacket, forceRefresh: Boolean = false) {
        val meta = if (forceRefresh) controller.metadata.also { cachedMetadata = it } else (cachedMetadata ?: controller.metadata.also { cachedMetadata = it })
        val state = if (forceRefresh) controller.playbackState.also { cachedPlaybackState = it } else (cachedPlaybackState ?: controller.playbackState.also { cachedPlaybackState = it })
        val currentVol = if (forceRefresh || cachedVolume == null) {
            computeVolumePercent(controller.playbackInfo).also { cachedVolume = it }
        } else {
            cachedVolume!!
        }

        val currentTitle = extractTitle(meta)
        val currentArtist = extractArtist(meta)
        val currentAlbum = extractAlbum(meta)
        val currentLength = meta?.getLong(MediaMetadata.METADATA_KEY_DURATION) ?: 0L
        val currentArtUrl = art?.url ?: ""

        val playbackStateCode = state?.state ?: PlaybackState.STATE_NONE
        val playbackActions = state?.actions ?: 0L
        val playing = playbackStateCode == PlaybackState.STATE_PLAYING

        np["player"] = name
        np["title"] = currentTitle
        np["artist"] = currentArtist
        np["nowPlaying"] = currentTitle // GSConnect 50 (so, Ubuntu 22.04) needs this
        np["album"] = currentAlbum
        np["isPlaying"] = playing
        np["pos"] = state?.position ?: 0L
        np["length"] = currentLength
        np["canPlay"] = playing || (playbackActions and (PlaybackState.ACTION_PLAY or PlaybackState.ACTION_PLAY_PAUSE)) != 0L
        np["canPause"] = (playbackStateCode == PlaybackState.STATE_PAUSED) || (playbackActions and (PlaybackState.ACTION_PAUSE or PlaybackState.ACTION_PLAY_PAUSE)) != 0L
        np["canGoPrevious"] = (playbackActions and PlaybackState.ACTION_SKIP_TO_PREVIOUS) != 0L
        np["canGoNext"] = (playbackActions and PlaybackState.ACTION_SKIP_TO_NEXT) != 0L
        np["canFastForward"] = (playbackActions and PlaybackState.ACTION_FAST_FORWARD) != 0L
        np["canRewind"] = (playbackActions and PlaybackState.ACTION_REWIND) != 0L
        np["canSeek"] = (playbackActions and PlaybackState.ACTION_SEEK_TO) != 0L
        val playbackSpeed = state?.playbackSpeed ?: 0.0f
        np["rate"] = if (playbackSpeed > 0.0f) playbackSpeed else 1.0f
        np["volume"] = currentVol
        np["albumArtUrl"] = currentArtUrl

        lastNotifiedPlayback = PlaybackSignature.from(state, SystemClock.elapsedRealtime())
        lastNotifiedMetadata = MetadataSignature(currentTitle, currentArtist, currentAlbum, currentLength, currentArtUrl)
        lastNotifiedVolume = currentVol
    }

    private fun updateArt(metadata: MediaMetadata?) {
        if (metadata == null) {
            art = null
            return
        }
        // We could check hasRequestedAlbumArt to avoid hashing art for clients that don't support it
        //  But upon running the profiler, looks like hashBitmap is a minuscule (<1%) part so no
        //  need to optimize prematurely.
        val artAndUri: Pair<Bitmap, String>? = getArtAndUri(metadata)
        val newAlbum = metadata.getString(MediaMetadata.METADATA_KEY_ALBUM)
        val newArtist = metadata.getString(MediaMetadata.METADATA_KEY_ARTIST)
        val currentArt = art
        if (artAndUri == null) {
            // Check if the album+artist is still the same. some players don't send art every time
            if (newAlbum != currentArt?.album || newArtist != currentArt?.artist) {
                // there really is no new art
                art = null
            }
        } else {
            val newHash: Long = hashBitmap(artAndUri.first)
            // In case the hashes are equal, we do a full comparison to protect against collisions
            if (newHash != currentArt?.hash || !artAndUri.first.sameAs(currentArt.bitmap)) {
                art = AlbumArt(newHash, artAndUri.first, makeArtUrl(newHash, artAndUri.second), newAlbum, newArtist)
            }
        }
    }

    fun isPlaying(): Boolean {
        val state = controller.playbackState ?: return false
        return state.state == PlaybackState.STATE_PLAYING
    }

    fun canPlay(): Boolean {
        val state = controller.playbackState ?: return false
        if (state.state == PlaybackState.STATE_PLAYING) return true
        return (state.actions and (PlaybackState.ACTION_PLAY or PlaybackState.ACTION_PLAY_PAUSE)) != 0L
    }

    fun canPause(): Boolean {
        val state = controller.playbackState ?: return false
        if (state.state == PlaybackState.STATE_PAUSED) return true
        return (state.actions and (PlaybackState.ACTION_PAUSE or PlaybackState.ACTION_PLAY_PAUSE)) != 0L
    }

    fun canGoPrevious(): Boolean {
        val state = controller.playbackState ?: return false
        return (state.actions and PlaybackState.ACTION_SKIP_TO_PREVIOUS) != 0L
    }

    fun canGoNext(): Boolean {
        val state = controller.playbackState ?: return false
        return (state.actions and PlaybackState.ACTION_SKIP_TO_NEXT) != 0L
    }

    fun canFastForward(): Boolean {
        val state = controller.playbackState ?: return false
        return (state.actions and PlaybackState.ACTION_FAST_FORWARD) != 0L
    }

    fun canRewind(): Boolean {
        val state = controller.playbackState ?: return false
        return (state.actions and PlaybackState.ACTION_REWIND) != 0L
    }

    fun canSeek(): Boolean {
        val state = controller.playbackState ?: return false
        return (state.actions and PlaybackState.ACTION_SEEK_TO) != 0L
    }

    fun playbackRate(): Float {
        val state = controller.playbackState ?: return 1.0f
        val speed = state.playbackSpeed
        return if (speed > 0.0f) {
            speed
        } else {
            1.0f
        }
    }

    fun playPause() {
        if (this.isPlaying()) {
            controller.transportControls.pause()
        } else {
            controller.transportControls.play()
        }
    }

    val album: String
        get() {
            val metadata = controller.metadata ?: return ""
            return metadata.getString(MediaMetadata.METADATA_KEY_ALBUM) ?: ""
        }

    val artist: String
        get() {
            val metadata = controller.metadata ?: return ""
            return listOf(
                metadata.getString(MediaMetadata.METADATA_KEY_ARTIST),
                metadata.getString(MediaMetadata.METADATA_KEY_AUTHOR),
                metadata.getString(MediaMetadata.METADATA_KEY_WRITER)
            ).firstOrNull { !it.isNullOrEmpty() } ?: ""
        }

    val title: String
        get() {
            val metadata = controller.metadata ?: return ""
            return listOf(
                metadata.getString(MediaMetadata.METADATA_KEY_TITLE),
                metadata.getString(MediaMetadata.METADATA_KEY_DISPLAY_TITLE)
            ).firstOrNull { !it.isNullOrEmpty() } ?: ""
        }

    fun previous() {
        controller.transportControls.skipToPrevious()
    }

    fun next() {
        controller.transportControls.skipToNext()
    }

    fun fastForward() {
        controller.transportControls.fastForward()
    }

    fun rewind() {
        controller.transportControls.rewind()
    }

    fun play() {
        controller.transportControls.play()
    }

    fun pause() {
        controller.transportControls.pause()
    }

    fun stop() {
        controller.transportControls.stop()
    }

    var volume: Int
        get() {
            val vol = computeVolumePercent(controller.playbackInfo)
            cachedVolume = vol
            return vol
        }
        set(volume) {
            val info = controller.playbackInfo
            // Use rounding for the volume, since most devices don't have a very large range
            val unroundedVolume = info.maxVolume * volume / 100.0 + 0.5
            controller.setVolumeTo(unroundedVolume.toInt(), 0)
            cachedVolume = volume.coerceIn(0, 100)
        }

    var position: Long
        get() {
            val state = controller.playbackState ?: return 0
            return state.position
        }
        set(position) {
            controller.transportControls.seekTo(position)
        }

    val length: Long
        get() {
            val metadata = controller.metadata ?: return 0
            return metadata.getLong(MediaMetadata.METADATA_KEY_DURATION)
        }

    val metadata: MediaMetadata?
        get() = controller.metadata

    internal data class PlaybackSignature(
        val state: Int,
        val actions: Long,
        val speed: Float,
        val position: Long,
        val timestampMs: Long,
    ) {
        companion object {
            fun from(state: PlaybackState?, nowMs: Long): PlaybackSignature = PlaybackSignature(
                state = state?.state ?: PlaybackState.STATE_NONE,
                actions = state?.actions ?: 0L,
                speed = state?.playbackSpeed ?: 0f,
                position = state?.position ?: 0L,
                timestampMs = nowMs,
            )
        }
    }

    internal data class MetadataSignature(
        val title: String,
        val artist: String,
        val album: String,
        val length: Long,
        val artUrl: String,
    ) {
        companion object {
            fun from(meta: MediaMetadata?, artUrl: String): MetadataSignature = MetadataSignature(
                title = extractTitle(meta),
                artist = extractArtist(meta),
                album = extractAlbum(meta),
                length = meta?.getLong(MediaMetadata.METADATA_KEY_DURATION) ?: 0L,
                artUrl = artUrl,
            )
        }
    }

    companion object {
        internal const val COALESCE_DELAY_MS = 120L
        internal const val SEEK_DRIFT_THRESHOLD_MS = 2_000L

        /**
         * Returns true only when playback state, supported actions, speed, or a real seek occurred.
         * Suppresses high-frequency linear position progress updates emitted by players such as
         * Flutter audio_service / ExoPlayer (which otherwise trigger dozens of Binder IPCs/sec).
         */
        internal fun shouldNotifyPlaybackState(
            previous: PlaybackSignature?,
            current: PlaybackSignature,
        ): Boolean {
            if (previous == null) return true
            if (previous.state != current.state ||
                previous.actions != current.actions ||
                previous.speed != current.speed
            ) {
                return true
            }
            val expectedPos = if (current.state == PlaybackState.STATE_PLAYING) {
                val elapsedMs = (current.timestampMs - previous.timestampMs).coerceAtLeast(0L)
                val effectiveSpeed = if (previous.speed > 0f) previous.speed else 1f
                previous.position + (elapsedMs * effectiveSpeed).toLong()
            } else {
                previous.position
            }
            return abs(current.position - expectedPos) > SEEK_DRIFT_THRESHOLD_MS
        }

        private fun computeVolumePercent(info: MediaController.PlaybackInfo?): Int {
            if (info == null || info.maxVolume <= 0) return 0
            return 100 * info.currentVolume / info.maxVolume
        }

        private fun extractAlbum(metadata: MediaMetadata?): String {
            return metadata?.getString(MediaMetadata.METADATA_KEY_ALBUM) ?: ""
        }

        private fun extractArtist(metadata: MediaMetadata?): String {
            if (metadata == null) return ""
            return listOf(
                metadata.getString(MediaMetadata.METADATA_KEY_ARTIST),
                metadata.getString(MediaMetadata.METADATA_KEY_AUTHOR),
                metadata.getString(MediaMetadata.METADATA_KEY_WRITER)
            ).firstOrNull { !it.isNullOrEmpty() } ?: ""
        }

        private fun extractTitle(metadata: MediaMetadata?): String {
            if (metadata == null) return ""
            return listOf(
                metadata.getString(MediaMetadata.METADATA_KEY_TITLE),
                metadata.getString(MediaMetadata.METADATA_KEY_DISPLAY_TITLE)
            ).firstOrNull { !it.isNullOrEmpty() } ?: ""
        }

        private val PREFERRED_BITMAP_ORDER = arrayOf(MediaMetadata.METADATA_KEY_DISPLAY_ICON, MediaMetadata.METADATA_KEY_ART, MediaMetadata.METADATA_KEY_ALBUM_ART)

        private val PREFERRED_URI_ORDER = arrayOf(
            MediaMetadata.METADATA_KEY_DISPLAY_ICON_URI,
            MediaMetadata.METADATA_KEY_ART_URI,
            MediaMetadata.METADATA_KEY_ALBUM_ART_URI,  // Fall back to album name if none of the above is set
            MediaMetadata.METADATA_KEY_ALBUM,  // YouTube doesn't normally provide album info
            MediaMetadata.METADATA_KEY_TITLE,  // Last option, use artist
            MediaMetadata.METADATA_KEY_ALBUM_ARTIST,
            MediaMetadata.METADATA_KEY_ARTIST,
        )

        private fun encodeAsUri(kind: String?, data: String?): String {
            // there's probably a better way to do this, but meh
            // TODO: do we want to include the player name?
            return Uri.Builder()
                .scheme("kdeconnect")
                .path("/artUri")
                .appendQueryParameter(kind, data)
                .build().toString()
        }

        /**
         * Extract the art bitmap and corresponding uri from the media metadata.
         *
         * @return Pair of art,artUrl. May be null if either was not found.
         */
        private fun getArtAndUri(metadata: MediaMetadata?): Pair<Bitmap, String>? {
            if (metadata == null) return null
            var art: Bitmap? = null
            for (s in PREFERRED_BITMAP_ORDER) {
                val next = metadata.getBitmap(s)
                if (next != null) {
                    art = next
                    break
                }
            }
            var uri: String? = null
            for (s in PREFERRED_URI_ORDER) {
                val next = metadata.getString(s)
                if (!next.isNullOrEmpty()) {
                    val kind = when (s) {
                        MediaMetadata.METADATA_KEY_ALBUM -> "album"
                        MediaMetadata.METADATA_KEY_TITLE -> "title"
                        MediaMetadata.METADATA_KEY_ARTIST, MediaMetadata.METADATA_KEY_ALBUM_ARTIST -> "artist"
                        else -> "orig"
                    }
                    uri = encodeAsUri(kind, next)
                    break
                }
            }

            if (art == null || uri == null) return null
            return Pair(art, uri)
        }

        private fun hashBitmap(bitmap: Bitmap): Long {
            val buffer = IntArray(bitmap.width * bitmap.height)
            bitmap.getPixels(buffer, 0, bitmap.width, 0, 0, bitmap.width, bitmap.height)
            return buffer.contentHashCode().toLong()
        }

        private fun makeArtUrl(artHash: Long, artUrl: String): String {
            // we include the hash in the URL to handle the case when the player changes the bitmap
            // without changing the url- the PC side won't know the art was modified if we don't do this
            // also useful when the input url contains only the artist name (eg: YouTube)
            return artUrl.toUri()
                .buildUpon()
                .appendQueryParameter("kdeArtHash", artHash.toString())
                .build()
                .toString()
        }
    }
}

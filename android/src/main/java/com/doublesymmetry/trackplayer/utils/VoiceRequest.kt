package com.doublesymmetry.trackplayer.utils

import android.os.Bundle
import android.provider.MediaStore
import androidx.media3.common.MediaItem.RequestMetadata
import timber.log.Timber

/**
 * What was asked by voice, as JS gets it (RemotePlaySearchEvent): the words, and what the
 * assistant says they stand for. "Beatrice" alone can be a song or a playlist, and only the extras
 * tell which (https://developer.android.com/guide/components/intents-common#PlaySearch).
 *
 * What the assistant does not say is left out, "anything" included: it is what every request in
 * plain words comes with.
 */
fun voiceRequest(asked: RequestMetadata): Bundle {
    val request = Bundle().apply { putString("query", asked.searchQuery) }
    val extras = asked.extras ?: return request
    try {
        focusOf(extras.getString(MediaStore.EXTRA_MEDIA_FOCUS))?.let { request.putString("focus", it) }
        for ((name, extra) in NAMES) {
            extras.getString(extra)?.trim()?.takeIf { it.isNotEmpty() }?.let { request.putString(name, it) }
        }
    } catch (e: RuntimeException) {
        // They come from another app, and can hold a class this one does not know. The words are enough.
        Timber.tag("APM").w(e, "voice request with extras that cannot be read")
    }
    return request
}

private val NAMES = mapOf(
    "playlist" to MediaStore.EXTRA_MEDIA_PLAYLIST,
    "title" to MediaStore.EXTRA_MEDIA_TITLE,
    "artist" to MediaStore.EXTRA_MEDIA_ARTIST,
    "album" to MediaStore.EXTRA_MEDIA_ALBUM
)

@Suppress("DEPRECATION") // Android's own playlists are gone, the name of the kind is not.
private fun focusOf(type: String?): String? = when (type) {
    MediaStore.Audio.Playlists.ENTRY_CONTENT_TYPE -> "playlist"
    MediaStore.Audio.Artists.ENTRY_CONTENT_TYPE -> "artist"
    MediaStore.Audio.Albums.ENTRY_CONTENT_TYPE -> "album"
    MediaStore.Audio.Genres.ENTRY_CONTENT_TYPE -> "genre"
    "vnd.android.cursor.item/audio" -> "song"
    else -> null
}

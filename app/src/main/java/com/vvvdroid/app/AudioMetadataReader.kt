package com.vvvdroid.app

import android.media.MediaExtractor
import android.media.MediaFormat
import android.media.MediaMetadataRetriever

/** One FILES_AUDIO_METADATA row minus FILE_ID (the scanner supplies it):
 *  the eleven track columns the desktop stores. A null field was not
 *  found in the file — the desktop only writes values it found, every
 *  other column stays NULL. */
data class AudioTags(
    val title: String?,
    val artist: String?,
    val album: String?,
    val year: Int?,
    val comment: String?,
    val number: Int?,
    val genre: String?,
    val bitrate: Int?, // kbit/s, like TagLib
    val sampleRate: Int?, // hertz
    val channels: Int?,
    val lengthSeconds: Int?,
) {
    /** The desktop's found rule: a row is stored only when at least one
     *  field was actually read from the file. */
    val found: Boolean
        get() = title != null || artist != null || album != null ||
                comment != null || genre != null || year != null ||
                number != null || bitrate != null || sampleRate != null ||
                channels != null || lengthSeconds != null
}

/** Android's counterpart of the desktop's CAudioMetadata: reads a file's
 *  audio tags with the platform extractors where the desktop uses
 *  TagLib. The extension gate is TagLib's defaultFileExtensions() (2.3.1)
 *  so the same files qualify as audio on both platforms; formats Android
 *  cannot parse simply yield no tags, so no row is stored for them —
 *  never a wrong row. The gate is case-insensitive here (the desktop
 *  compares case-sensitively, an acknowledged quirk not worth copying:
 *  "SONG.MP3" deserves its tags too). */
object AudioMetadataReader {

    private val AUDIO_EXTENSIONS = setOf(
        "mp3", "mp2", "aac",
        "ogg", "flac", "oga", "opus", "spx",
        "mpc", "wv", "ape", "tta",
        "m4a", "m4r", "m4b", "m4p", "3g2", "mp4", "m4v",
        "wma", "asf",
        "aif", "aiff", "afc", "aifc", "wav",
        "mod", "module", "nst", "wow", "s3m", "it", "xm",
        "dsf", "dff", "dsdiff", "shn",
        "mkv", "mka", "webm",
    )

    fun isAudioExtension(ext: String): Boolean =
        ext.lowercase() in AUDIO_EXTENSIONS

    /** Reads [path]'s tags, or null when nothing could be extracted
     *  (the desktop's ReadAudioMetadata false). Any parse failure is a
     *  null, never an exception: a broken tag block must not abort a
     *  scan. */
    fun read(path: String): AudioTags? {
        try {
            val mmr = MediaMetadataRetriever()
            try {
                mmr.setDataSource(path)
                val title = mmr.string(MediaMetadataRetriever.METADATA_KEY_TITLE)
                val artist = mmr.string(MediaMetadataRetriever.METADATA_KEY_ARTIST)
                val album = mmr.string(MediaMetadataRetriever.METADATA_KEY_ALBUM)
                val genre = mmr.string(MediaMetadataRetriever.METADATA_KEY_GENRE)
                val year = mmr.int(MediaMetadataRetriever.METADATA_KEY_YEAR)
                // "3/12" style; the desktop stores the track number alone
                val number = mmr.extractMetadata(
                    MediaMetadataRetriever.METADATA_KEY_CD_TRACK_NUMBER
                )?.substringBefore('/')?.trim()?.toIntOrNull()?.takeIf { it != 0 }
                // Android's retriever exposes no comment field, so the
                // desktop's Tag::comment() has no Android counterpart.
                val bitrate = mmr.int(MediaMetadataRetriever.METADATA_KEY_BITRATE)
                    ?.let { it / 1000 }?.takeIf { it > 0 }
                val lengthSeconds = mmr.extractMetadata(
                    MediaMetadataRetriever.METADATA_KEY_DURATION
                )?.toLongOrNull()?.takeIf { it > 0 }
                    ?.let { ((it + 500) / 1000).toInt() }

                // Sample rate and channels are track-format facts, not
                // metadata keys; MediaExtractor (the demuxer behind the
                // retriever) exposes both. Failure leaves them null.
                var sampleRate: Int? = null
                var channels: Int? = null
                try {
                    val extractor = MediaExtractor()
                    try {
                        extractor.setDataSource(path)
                        if (extractor.trackCount > 0) {
                            val format = extractor.getTrackFormat(0)
                            if (format.containsKey(MediaFormat.KEY_SAMPLE_RATE)) {
                                sampleRate = format.getInteger(MediaFormat.KEY_SAMPLE_RATE)
                                    .takeIf { it != 0 }
                            }
                            if (format.containsKey(MediaFormat.KEY_CHANNEL_COUNT)) {
                                channels = format.getInteger(MediaFormat.KEY_CHANNEL_COUNT)
                                    .takeIf { it != 0 }
                            }
                        }
                    } finally {
                        extractor.release()
                    }
                } catch (_: Throwable) {
                }

                val tags = AudioTags(
                    title, artist, album, year, null, number, genre,
                    bitrate, sampleRate, channels, lengthSeconds,
                )
                return tags.takeIf { it.found }
            } finally {
                mmr.release()
            }
        } catch (_: Throwable) {
            return null
        }
    }

    private fun MediaMetadataRetriever.string(key: Int): String? =
        extractMetadata(key)?.takeIf { it.isNotBlank() }

    private fun MediaMetadataRetriever.int(key: Int): Int? =
        extractMetadata(key)?.trim()?.toIntOrNull()?.takeIf { it != 0 }
}

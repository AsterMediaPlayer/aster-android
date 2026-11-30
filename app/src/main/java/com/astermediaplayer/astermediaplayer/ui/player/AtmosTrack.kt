package com.astermediaplayer.astermediaplayer.ui.player

import android.content.Context
import android.media.AudioDeviceInfo
import android.media.AudioManager
import android.os.Build
import org.jellyfin.sdk.model.api.MediaStream
import org.jellyfin.sdk.model.api.MediaStreamType

/**
 * Which Atmos track a title with both starts on: Dolby TrueHD or Dolby Digital Plus. A TV playing from its own apps hands its
 * soundbar TrueHD as 5.1 PCM (a Hisense U7 does, over eARC; over plain ARC TrueHD can't go at all), where Dolby Digital Plus
 * Atmos reaches it as Atmos. A box on an HDMI input passes TrueHD whole.
 */
enum class AtmosTrack(val raw: String, val title: String) {
    /** Dolby Digital Plus where the sound leaves by ARC or eARC (this device is the TV), TrueHD otherwise. */
    Auto("auto", "Auto"),
    TrueHd("truehd", "Dolby TrueHD"),
    DolbyDigitalPlus("eac3", "Dolby Digital Plus");

    companion object {
        fun of(raw: String?) = entries.firstOrNull { it.raw == raw } ?: Auto

        /**
         * The track to start on: [defaultIndex] (the server's choice, which follows the viewer's language), unless it's TrueHD
         * with Atmos, [preferDolbyDigitalPlus] is set and there's a Dolby Digital Plus Atmos track in its language (not a commentary).
         */
        fun startingTrack(streams: List<MediaStream>, defaultIndex: Int?, preferDolbyDigitalPlus: Boolean): Int? {
            if (!preferDolbyDigitalPlus) return defaultIndex
            val audio = streams.filter { it.type == MediaStreamType.AUDIO && !it.isExternal }
            val default = audio.firstOrNull { it.index == defaultIndex } ?: return defaultIndex
            if (!default.codec.equals("truehd", true) || !isAtmos(default)) return defaultIndex
            return audio.firstOrNull {
                it.codec.equals("eac3", true) && isAtmos(it) && it.language == default.language &&
                    it.title?.contains("commentary", true) != true
            }?.index ?: defaultIndex
        }

        /** Whether the server reads the track as Dolby Atmos (TrueHD or Dolby Digital Plus). */
        fun isAtmos(stream: MediaStream) =
            stream.audioSpatialFormat == org.jellyfin.sdk.model.api.AudioSpatialFormat.DOLBY_ATMOS ||
                stream.profile?.contains("Atmos", true) == true || stream.displayTitle?.contains("Atmos", true) == true

        /** Whether this device's sound goes out by ARC or eARC: it's the TV, sending its own apps' sound on to a soundbar or receiver. */
        fun soundGoesByArc(context: Context): Boolean = runCatching {
            val audio = context.getSystemService(AudioManager::class.java)
            val arc = buildSet {
                add(AudioDeviceInfo.TYPE_HDMI_ARC)
                if (Build.VERSION.SDK_INT >= 31) add(AudioDeviceInfo.TYPE_HDMI_EARC)
            }
            if (Build.VERSION.SDK_INT >= 33) {
                val media = android.media.AudioAttributes.Builder().setUsage(android.media.AudioAttributes.USAGE_MEDIA)
                    .setContentType(android.media.AudioAttributes.CONTENT_TYPE_MOVIE).build()
                audio.getAudioDevicesForAttributes(media).any { it.type in arc }
            } else {
                audio.getDevices(AudioManager.GET_DEVICES_OUTPUTS).any { it.type in arc }
            }
        }.getOrDefault(false)
    }
}

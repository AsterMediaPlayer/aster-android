package com.astermediaplayer.astermediaplayer.ui.player

import org.jellyfin.sdk.model.api.AudioSpatialFormat
import org.jellyfin.sdk.model.api.MediaStream
import org.jellyfin.sdk.model.api.MediaStreamType
import org.jellyfin.sdk.model.api.VideoRange
import org.jellyfin.sdk.model.api.VideoRangeType
import org.junit.Assert.assertEquals
import org.junit.Test

class AtmosTrackTest {
    private fun audio(index: Int, codec: String, language: String = "eng", atmos: Boolean = true, title: String? = null) = MediaStream(
        codec = codec, language = language, title = title, profile = if (atmos) "Dolby Atmos" else null,
        videoRange = VideoRange.UNKNOWN, videoRangeType = VideoRangeType.UNKNOWN, audioSpatialFormat = AudioSpatialFormat.NONE,
        isInterlaced = false, isDefault = false, isForced = false, isHearingImpaired = false, isOriginal = false,
        type = MediaStreamType.AUDIO, index = index, isExternal = false, isTextSubtitleStream = false, supportsExternalStream = false,
    )

    @Test fun trueHdAtmosGivesWayToItsDolbyDigitalPlusTwin() {
        // Toy Story 5: TrueHD Atmos (the default), Dolby Digital Plus Atmos, a commentary.
        val toyStory = listOf(audio(1, "truehd"), audio(2, "eac3"), audio(3, "ac3", atmos = false, title = "Commentary"))
        assertEquals(2, AtmosTrack.startingTrack(toyStory, 1, preferDolbyDigitalPlus = true))
        assertEquals(1, AtmosTrack.startingTrack(toyStory, 1, preferDolbyDigitalPlus = false))
    }

    @Test fun otherwiseTheDefaultStands() {
        // Plain TrueHD, downmixed losslessly, beats lossy Dolby Digital Plus.
        assertEquals(1, AtmosTrack.startingTrack(listOf(audio(1, "truehd", atmos = false), audio(2, "eac3")), 1, true))
        // Only in the default's language, and never a commentary.
        assertEquals(1, AtmosTrack.startingTrack(listOf(audio(1, "truehd"), audio(2, "eac3", language = "rus")), 1, true))
        assertEquals(1, AtmosTrack.startingTrack(listOf(audio(1, "truehd"), audio(2, "eac3", title = "Director's Commentary")), 1, true))
        // A default that isn't TrueHD (the IT episode's is a Russian dub) is left alone.
        assertEquals(4, AtmosTrack.startingTrack(listOf(audio(4, "ac3", "rus", atmos = false), audio(10, "truehd"), audio(11, "eac3")), 4, true))
        assertEquals(null, AtmosTrack.startingTrack(emptyList(), null, true))
    }
}

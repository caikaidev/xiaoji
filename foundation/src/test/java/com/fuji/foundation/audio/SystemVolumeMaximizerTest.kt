package com.fuji.foundation.audio

import android.media.AudioManager
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class SystemVolumeMaximizerTest {

    private class FakeVolumeController(
        override val isVolumeFixed: Boolean = false,
        private var ringerModeNormal: Boolean = true,
        private val ringerModeChangeSucceeds: Boolean = true,
        private val ringerModeThrows: RuntimeException? = null,
        private val maxVolumes: Map<Int, Int> = emptyMap(),
        private val currentVolumes: MutableMap<Int, Int> = mutableMapOf(),
        private val mutedStreams: MutableSet<Int> = mutableSetOf(),
        private val failingSetStreams: Map<Int, RuntimeException> = emptyMap(),
        private val failingMaxStreams: Map<Int, RuntimeException> = emptyMap(),
        private val clampSetStreams: Map<Int, Int> = emptyMap(),
        private val unmuteFailsStreams: Set<Int> = emptySet(),
    ) : SystemVolumeController {
        val unmutedCalls = mutableListOf<Int>()
        val setCalls = mutableListOf<Pair<Int, Int>>()

        override fun ensureNormalRingerMode(): RingerModeResult {
            ringerModeThrows?.let { throw it }
            if (ringerModeNormal) return RingerModeResult.ALREADY_NORMAL
            return if (ringerModeChangeSucceeds) {
                ringerModeNormal = true
                RingerModeResult.CHANGED_TO_NORMAL
            } else {
                RingerModeResult.FAILED
            }
        }

        override fun getStreamMaxVolume(streamType: Int): Int {
            failingMaxStreams[streamType]?.let { throw it }
            return maxVolumes[streamType] ?: 15
        }

        override fun getStreamVolume(streamType: Int): Int =
            currentVolumes[streamType] ?: 0

        override fun isStreamMute(streamType: Int): Boolean =
            streamType in mutedStreams

        override fun unmuteStream(streamType: Int) {
            unmutedCalls += streamType
            if (streamType in unmuteFailsStreams) {
                throw SecurityException("cannot unmute")
            }
            mutedStreams.remove(streamType)
        }

        override fun setStreamVolume(streamType: Int, volume: Int) {
            setCalls += streamType to volume
            failingSetStreams[streamType]?.let { throw it }
            val actual = clampSetStreams[streamType] ?: volume
            currentVolumes[streamType] = actual
            if (actual > 0 && streamType !in unmuteFailsStreams) {
                mutedStreams.remove(streamType)
            }
        }
    }

    @Test
    fun standardStreamsMatchAndroidAudioManagerConstants() {
        val byKey = SystemVolumeStream.STANDARD_STREAMS.associate { it.key to it.streamType }
        assertEquals(AudioManager.STREAM_VOICE_CALL, byKey["voice_call"])
        assertEquals(AudioManager.STREAM_SYSTEM, byKey["system"])
        assertEquals(AudioManager.STREAM_RING, byKey["ring"])
        assertEquals(AudioManager.STREAM_MUSIC, byKey["music"])
        assertEquals(AudioManager.STREAM_ALARM, byKey["alarm"])
        assertEquals(AudioManager.STREAM_NOTIFICATION, byKey["notification"])
        assertEquals(AudioManager.STREAM_DTMF, byKey["dtmf"])
        assertEquals(AudioManager.STREAM_ACCESSIBILITY, byKey["accessibility"])
        assertEquals(8, SystemVolumeStream.STANDARD_STREAMS.size)
    }

    @Test
    fun maximizesAllStandardStreamsAndRestoresRingerMode() {
        val maxMap = mapOf(
            0 to 6, 1 to 7, 2 to 7, 3 to 15, 4 to 7, 5 to 7, 8 to 15, 10 to 15,
        )
        val currentMap = mutableMapOf(
            0 to 2, 1 to 3, 2 to 0, 3 to 5, 4 to 7, 5 to 1, 8 to 0, 10 to 8,
        )
        val controller = FakeVolumeController(
            ringerModeNormal = false,
            maxVolumes = maxMap,
            currentVolumes = currentMap,
        )

        val report = SystemVolumeMaximizer.maximize(controller)

        assertFalse(report.volumeFixed)
        assertEquals(RingerModeResult.CHANGED_TO_NORMAL, report.ringerModeResult)
        assertEquals(7, report.updatedCount)
        assertEquals(1, report.alreadyMaxCount) // alarm 已经是 7
        assertEquals(0, report.failedCount)
        assertEquals(0, report.skippedCount)
        assertEquals(maxMap, currentMap)
        // 已满且未静音的 alarm 不重复调用 setStreamVolume
        assertFalse(controller.setCalls.any { it.first == 4 })
    }

    @Test
    fun unmutesMutedStreamEvenWhenVolumeIndexAlreadyAtMax() {
        val currentMap = mutableMapOf(3 to 15)
        val controller = FakeVolumeController(
            maxVolumes = mapOf(3 to 15),
            currentVolumes = currentMap,
            mutedStreams = mutableSetOf(3),
        )

        val report = SystemVolumeMaximizer.maximize(
            controller,
            listOf(SystemVolumeStream("music", 3)),
        )

        assertEquals(listOf(3), controller.unmutedCalls)
        assertEquals(listOf(3 to 15), controller.setCalls)
        assertEquals(StreamMaximizeStatus.UPDATED, report.results.single().status)
        assertTrue(report.results.single().wasMuted)
    }

    @Test
    fun fixedVolumeDeviceSkipsAllAdjustments() {
        val controller = FakeVolumeController(isVolumeFixed = true)

        val report = SystemVolumeMaximizer.maximize(controller)

        assertTrue(report.volumeFixed)
        assertNull(report.ringerModeResult)
        assertTrue(report.results.isEmpty())
        assertTrue(controller.setCalls.isEmpty())
    }

    @Test
    fun singleStreamFailureOrRingerFailureDoesNotBlockOtherStreams() {
        val currentMap = mutableMapOf(2 to 1, 3 to 4, 10 to 2)
        val controller = FakeVolumeController(
            ringerModeThrows = SecurityException("dnd"),
            maxVolumes = mapOf(2 to 7, 3 to 15, 10 to 15),
            currentVolumes = currentMap,
            failingSetStreams = mapOf(2 to SecurityException("ring blocked")),
        )

        val report = SystemVolumeMaximizer.maximize(
            controller,
            listOf(
                SystemVolumeStream("ring", 2),
                SystemVolumeStream("music", 3),
                SystemVolumeStream("accessibility", 10),
            ),
        )

        assertEquals(RingerModeResult.FAILED, report.ringerModeResult)
        assertEquals(1, report.failedCount)
        assertEquals(2, report.updatedCount)
        assertEquals(15, currentMap[3])
        assertEquals(15, currentMap[10])
        assertEquals(StreamMaximizeStatus.FAILED, report.results[0].status)
        assertEquals("set:SecurityException", report.results[0].detail)
    }

    @Test
    fun skipsUnsupportedStreamWithNonPositiveMaxAndMarksPartialWhenReadbackLower() {
        val currentMap = mutableMapOf(3 to 2, 10 to 1)
        val controller = FakeVolumeController(
            maxVolumes = mapOf(1 to 0, 3 to 15, 10 to 15),
            currentVolumes = currentMap,
            failingMaxStreams = mapOf(6 to IllegalArgumentException("unsupported")),
            clampSetStreams = mapOf(10 to 10),
        )

        val report = SystemVolumeMaximizer.maximize(
            controller,
            listOf(
                SystemVolumeStream("system", 1),
                SystemVolumeStream("music", 3),
                SystemVolumeStream("bluetooth_sco", 6),
                SystemVolumeStream("accessibility", 10),
            ),
        )

        assertEquals(StreamMaximizeStatus.SKIPPED, report.results[0].status)
        assertEquals(StreamMaximizeStatus.UPDATED, report.results[1].status)
        assertEquals(StreamMaximizeStatus.FAILED, report.results[2].status)
        assertEquals("getMax:IllegalArgumentException", report.results[2].detail)
        assertEquals(StreamMaximizeStatus.PARTIAL, report.results[3].status)
        assertEquals("readback=10/15", report.results[3].detail)
    }

    @Test
    fun deduplicatesRepeatedStreamTypes() {
        val controller = FakeVolumeController(
            maxVolumes = mapOf(3 to 15),
            currentVolumes = mutableMapOf(3 to 1),
        )

        val report = SystemVolumeMaximizer.maximize(
            controller,
            listOf(SystemVolumeStream("music", 3), SystemVolumeStream("music_dup", 3)),
        )

        assertEquals(1, report.results.size)
        assertEquals(1, controller.setCalls.size)
    }
}

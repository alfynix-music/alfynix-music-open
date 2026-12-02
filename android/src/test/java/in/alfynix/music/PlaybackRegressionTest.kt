package `in`.alfynix.music

import java.nio.ByteBuffer
import java.nio.ByteOrder
import kotlin.math.abs
import kotlin.math.log10
import kotlin.math.sin
import kotlin.math.sqrt
import org.junit.Assert.*
import org.junit.Test

class PlaybackRegressionTest {
    @Test
    fun nextRejectsDuplicateIdTitleAndStream() {
        val seed = Song("1", "Believer", "Imagine Dragons", "", mapOf(320 to "stream-a"))
        val alternateEdition =
            seed.copy(id = "2", name = "Believer (Remastered)", urls = mapOf(320 to "stream-b"))
        val sameFile = seed.copy(id = "3", name = "Different title")
        val next = seed.copy(id = "4", name = "Birds", urls = mapOf(320 to "stream-c"))
        val results =
            distinctTracks(listOf(seed, alternateEdition, sameFile, next, next), listOf(seed))
        assertEquals(listOf(next), results)
        assertEquals(
            listOf(next),
            rank(
                listOf(seed, alternateEdition, next),
                Collection(history = listOf(Played(seed, "play"))),
                0,
                seed,
            ),
        )
    }

    private fun signal(amplitude: Int, target: Float): ShortArray {
        val frames = 48000
        val input = ByteBuffer.allocate(frames * 4).order(ByteOrder.LITTLE_ENDIAN)
        repeat(frames) { i ->
            val left = (amplitude * sin(2 * Math.PI * 500 * i / frames)).toInt()
            input.putShort(left.toShort()).putShort((left / 2).toShort())
        }
        input.flip()
        val output = ByteBuffer.allocate(input.remaining()).order(ByteOrder.LITTLE_ENDIAN)
        PcmGain(frames).process(input, output, 2, target)
        output.flip()
        return ShortArray(frames * 2) { output.short }
    }

    @Test
    fun unityGainPreservesEveryStereoSample() {
        val values = shortArrayOf(-32768, 32767, -25300, 113, 0, -1, 1, 15874)
        val input = ByteBuffer.allocate(values.size * 2).order(ByteOrder.nativeOrder())
        values.forEach(input::putShort)
        input.flip()
        val output = ByteBuffer.allocate(input.remaining()).order(ByteOrder.nativeOrder())
        PcmGain(44100).process(input, output, 2, 1f)
        output.flip()
        assertArrayEquals(values, ShortArray(values.size) { output.short })
    }

    @Test
    fun quietAudioDoublesAndLoudStereoPeaksStayBelowCeiling() {
        fun rms(samples: ShortArray): Double {
            val channel = samples.indices.step(2).drop(24000)
            return sqrt(channel.map { samples[it].toDouble() * samples[it] }.average())
        }
        val gain = 20 * log10(rms(signal(3200, 2f)) / rms(signal(3200, 1f)))
        assertEquals(6.02, gain, .03)
        val loud = signal(32767, 2f)
        for (i in loud.indices step 2) {
            assertTrue(abs(loud[i].toInt()) <= 31128)
            assertTrue(abs(loud[i] - 2 * loud[i + 1]) <= 4)
        }
    }
}

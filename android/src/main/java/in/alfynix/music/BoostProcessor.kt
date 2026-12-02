package `in`.alfynix.music

import androidx.media3.common.C
import androidx.media3.common.audio.AudioProcessor
import androidx.media3.common.audio.BaseAudioProcessor
import java.nio.ByteBuffer
import kotlin.math.abs
import kotlin.math.exp
import kotlin.math.roundToInt

/** Ramps gain over 8 ms and limits all channels together, preserving stereo balance. */
class PcmGain(rate: Int) {
    private val ramp = (1 - exp(-1.0 / (rate * .008))).toFloat()
    private val release = (1 - exp(-1.0 / (rate * .080))).toFloat()
    private var gain = 1f
    private var limit = 1f

    fun process(input: ByteBuffer, output: ByteBuffer, channels: Int, target: Float) {
        if (target == 1f && abs(gain - 1f) < 0.0001f && abs(limit - 1f) < 0.0001f) {
            gain = 1f
            limit = 1f
            output.put(input)
            return
        }
        while (input.remaining() >= channels * 2) {
            gain += (target - gain) * ramp
            var peak = 0
            for (i in 0 until channels) peak =
                maxOf(peak, abs(input.getShort(input.position() + i * 2).toInt()))
            val ceiling = if (target == 1f) 32767f else 31128f
            val allowed = minOf(1f, ceiling / maxOf(1f, peak * gain))
            limit = if (allowed < limit) allowed else limit + (allowed - limit) * release
            repeat(channels) {
                val scaled = (input.short * gain * limit).roundToInt().coerceIn(-32768, 32767)
                output.putShort(scaled.toShort())
            }
        }
    }
}

class BoostProcessor : BaseAudioProcessor() {
    @Volatile var percent = 100
    private lateinit var dsp: PcmGain

    override fun onConfigure(format: AudioProcessor.AudioFormat): AudioProcessor.AudioFormat {
        if (format.encoding != C.ENCODING_PCM_16BIT)
            throw AudioProcessor.UnhandledAudioFormatException(format)
        return format
    }

    override fun onFlush() {
        dsp = PcmGain(inputAudioFormat.sampleRate.coerceAtLeast(1))
    }

    override fun queueInput(input: ByteBuffer) {
        val output = replaceOutputBuffer(input.remaining())
        dsp.process(input, output, inputAudioFormat.channelCount, percent.coerceIn(100, 200) / 100f)
        output.flip()
    }
}

package it.ondamusica.app

import androidx.media3.common.C
import androidx.media3.common.audio.AudioProcessor
import androidx.media3.common.audio.BaseAudioProcessor
import androidx.media3.common.util.UnstableApi
import java.nio.ByteBuffer
import java.nio.ByteOrder

/** Inserisce [AutoGain] nella catena audio di ExoPlayer (PCM 16 bit o float). */
@UnstableApi
class LoudnessProcessor(private val agc: AutoGain) : BaseAudioProcessor() {

    override fun onConfigure(inputAudioFormat: AudioProcessor.AudioFormat): AudioProcessor.AudioFormat {
        val encoding = inputAudioFormat.encoding
        if (encoding != C.ENCODING_PCM_16BIT && encoding != C.ENCODING_PCM_FLOAT) {
            // Formato non gestito (es. PCM a 24/32 bit): il processore si fa da parte e l'audio passa intatto
            return AudioProcessor.AudioFormat.NOT_SET
        }
        agc.configure(inputAudioFormat.sampleRate, inputAudioFormat.channelCount)
        return inputAudioFormat
    }

    override fun queueInput(inputBuffer: ByteBuffer) {
        val size = inputBuffer.remaining()
        if (size == 0) return
        inputBuffer.order(ByteOrder.nativeOrder())
        val out = replaceOutputBuffer(size)
        if (inputAudioFormat.encoding == C.ENCODING_PCM_16BIT) {
            while (inputBuffer.remaining() >= 2) out.putShort(agc.process(inputBuffer.getShort()))
        } else {
            while (inputBuffer.remaining() >= 4) out.putFloat(agc.processFloat(inputBuffer.getFloat().toDouble()).toFloat())
        }
        inputBuffer.position(inputBuffer.limit())
        out.flip()
    }

    /** Cambio brano o salto: si riparte da guadagno neutro. */
    override fun onFlush() {
        agc.reset()
    }

    override fun onReset() {
        agc.reset()
    }
}

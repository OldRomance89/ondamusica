package it.ondamusica.app

import kotlin.math.abs
import kotlin.math.exp
import kotlin.math.log10
import kotlin.math.pow
import kotlin.math.sqrt
import kotlin.math.tanh

/**
 * Volume uniforme: controllo automatico del guadagno (AGC) lento + limitatore morbido.
 *
 * Misura il livello medio (RMS) a blocchi da 50 ms, lo segue con un inseguitore lento
 * (le radio forti vengono abbassate, quelle deboli alzate di massimo 12 dB) e applica il
 * guadagno in modo graduale, così non si sentono "pompaggi". Il silenzio non viene misurato,
 * per non alzare il fruscio tra un brano e l'altro.
 *
 * Classe pura (nessuna dipendenza Android): testabile e usata dall'AudioProcessor di Media3.
 */
class AutoGain(
    private val targetDb: Double = -18.0,
    private val maxBoostDb: Double = 12.0,
    private val maxCutDb: Double = -12.0,
) {
    @Volatile
    var enabled: Boolean = true

    private var sampleRate = 44_100
    private var channels = 2
    private var blockFrames = 2_205

    private var blockSumSquares = 0.0
    private var blockCount = 0
    private var levelDb = Double.NaN // livello misurato e lisciato
    private var currentGain = 1.0    // guadagno applicato (lineare)
    private var targetGain = 1.0
    private var gainStep = 0.0       // variazione per campione verso targetGain
    private var elapsedBlocks = 0
    private var channelIndex = 0

    fun configure(sampleRate: Int, channels: Int) {
        this.sampleRate = sampleRate.coerceAtLeast(8_000)
        this.channels = channels.coerceIn(1, 8)
        blockFrames = (this.sampleRate * BLOCK_SECONDS).toInt().coerceAtLeast(1)
        reset()
    }

    /** Nuova stazione o salto: si riparte neutri e ci si adatta rapidamente. */
    fun reset() {
        blockSumSquares = 0.0
        blockCount = 0
        levelDb = Double.NaN
        currentGain = 1.0
        targetGain = 1.0
        gainStep = 0.0
        elapsedBlocks = 0
        channelIndex = 0
    }

    /** Elabora un campione PCM 16 bit (canali interlacciati). */
    fun process(sample: Short): Short {
        val x = sample / 32768.0
        val y = processFloat(x)
        return (y * 32767.0).toInt().coerceIn(-32768, 32767).toShort()
    }

    /** Elabora un campione in virgola mobile [-1, 1] (canali interlacciati). */
    fun processFloat(x: Double): Double {
        // Misura: energia media su tutti i canali
        blockSumSquares += x * x
        channelIndex++
        if (channelIndex >= channels) {
            channelIndex = 0
            blockCount++
            // Il guadagno cambia una volta per frame, uguale su tutti i canali
            if (gainStep != 0.0) {
                currentGain += gainStep
                if ((gainStep > 0 && currentGain >= targetGain) || (gainStep < 0 && currentGain <= targetGain)) {
                    currentGain = targetGain
                    gainStep = 0.0
                }
            }
            if (blockCount >= blockFrames) endBlock()
        }
        if (!enabled) return x
        return softLimit(x * currentGain)
    }

    private fun endBlock() {
        val rms = sqrt(blockSumSquares / (blockCount * channels))
        blockSumSquares = 0.0
        blockCount = 0
        elapsedBlocks++

        val db = if (rms > 0) 20 * log10(rms) else -120.0
        if (db < SILENCE_DB) return // silenzio o pausa: non si adatta

        // Inseguitore: veloce nei primi 2 secondi, poi lento; più rapido ad abbassare che ad alzare
        val tau = when {
            elapsedBlocks < 40 -> 0.4
            !levelDb.isNaN() && db > levelDb -> 1.5
            else -> 4.0
        }
        val alpha = 1 - exp(-BLOCK_SECONDS / tau)
        levelDb = if (levelDb.isNaN()) db else levelDb + alpha * (db - levelDb)

        val desiredDb = (targetDb - levelDb).coerceIn(maxCutDb, maxBoostDb)
        targetGain = 10.0.pow(desiredDb / 20)
        // Arriva al nuovo guadagno nell'arco di un blocco, senza scatti
        gainStep = (targetGain - currentGain) / blockFrames
    }

    /** Sotto 0,8 lineare; sopra, una curva morbida che non supera mai 1 (niente distorsione dura). */
    private fun softLimit(v: Double): Double {
        val a = abs(v)
        if (a <= KNEE) return v
        val over = (a - KNEE) / (1 - KNEE)
        val limited = KNEE + (1 - KNEE) * tanh(over)
        return if (v < 0) -limited else limited
    }

    /** Guadagno attuale in dB (per i test). */
    val currentGainDb: Double get() = 20 * log10(currentGain)

    private companion object {
        const val BLOCK_SECONDS = 0.05
        const val SILENCE_DB = -50.0
        const val KNEE = 0.8
    }
}

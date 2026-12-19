package com.autismprime.animationmaker

import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Matrix
import android.media.MediaCodec
import android.media.MediaCodecInfo
import android.media.MediaFormat
import android.media.MediaMuxer
import android.view.Surface
import java.io.File
import java.nio.ByteBuffer

/**
 * Codifica una sequenza di immagini in un H.264/MP4 usando solo le API di
 * piattaforma (MediaCodec + MediaMuxer).
 *
 * Una chiamata a [addFrame] = una immagine a schermo per [frameDurationUs]
 * microsecondi. Se [audioFormat] è non nullo, oltre alla traccia video viene
 * creata una traccia audio AAC e i campioni [audioSamples] vengono scritti
 * intercalati nel tempo con i campioni video.
 *
 * IMPORTANTE (timeline): con l'input da Surface il codec timbra ogni frame
 * con l'ora di sistema (nanosecondi dall'avvio del telefono), non con 0.
 * Scrivere quei timestamp nel muxer insieme a un audio che parte da 0
 * produce un file lungo quanto l'uptime del dispositivo (es. 13h) con il
 * video "in fondo". Per questo i timestamp video vengono RISCRITTI qui:
 * campione N -> N * frameDurationUs. Anche l'audio viene traslato in modo
 * che il suo primo campione cada a 0.
 *
 * Ciclo di vita: start() -> addFrame()... -> finish() (che scrive il moov e
 * rilascia tutto). [release] è idempotente e serve solo per il finally.
 */
class VideoEncoder(
    private val outputFile: File,
    private val width: Int,
    private val height: Int,
    private val frameDurationUs: Long,
    private val hintFps: Int,
    private val audioFormat: MediaFormat? = null,
    audioSamples: List<AudioLoader.Sample> = emptyList()
) {
    private val mimeType = "video/avc"
    private var encoder: MediaCodec? = null
    private var muxer: MediaMuxer? = null
    private var inputSurface: Surface? = null
    private var trackIndex = -1
    private var audioTrackIndex = -1
    private var muxerStarted = false
    private var closed = false
    private val bufferInfo = MediaCodec.BufferInfo()

    // Campioni audio in attesa di essere scritti (solo se c'è una traccia audio).
    private val pendingAudio: List<AudioLoader.Sample> =
        if (audioFormat != null) audioSamples.toList() else emptyList()
    private var nextAudio = 0
    private var lastAudioPtsUs = Long.MIN_VALUE
    // PTS del primo campione audio: viene sottratto a tutti, così l'audio parte da 0.
    private val audioBaseUs: Long =
        pendingAudio.minOfOrNull { it.presentationTimeUs } ?: 0L

    // Contatore dei campioni video effettivamente usciti dal codec: serve a
    // generare timestamp 0, durata, 2*durata, ... indipendenti dall'orologio.
    private var videoSampleIndex = 0L

    // Pacing in tempo reale: il Surface via Canvas timbra ogni frame con l'ora
    // reale di invio, quindi il ritmo di invio deve rispettare la durata.
    private var scheduledNextFrameAtNs = -1L
    private val frameDurationNs = frameDurationUs * 1000L

    fun start() {
        val format = MediaFormat.createVideoFormat(mimeType, width, height).apply {
            setInteger(
                MediaFormat.KEY_COLOR_FORMAT,
                MediaCodecInfo.CodecCapabilities.COLOR_FormatSurface
            )
            setInteger(MediaFormat.KEY_BIT_RATE, width * height * 4)
            setInteger(MediaFormat.KEY_FRAME_RATE, hintFps)
            setInteger(MediaFormat.KEY_I_FRAME_INTERVAL, 1)
        }
        val enc = MediaCodec.createEncoderByType(mimeType)
        enc.configure(format, null, null, MediaCodec.CONFIGURE_FLAG_ENCODE)
        inputSurface = enc.createInputSurface()
        enc.start()
        encoder = enc
        muxer = MediaMuxer(outputFile.absolutePath, MediaMuxer.OutputFormat.MUXER_OUTPUT_MPEG_4)
    }

    /** Mostra [bitmap] come prossimo frame e lo codifica. */
    fun addFrame(bitmap: Bitmap) {
        pacedWait()
        val surface = inputSurface ?: error("VideoEncoder non avviato")
        val canvas: Canvas = surface.lockCanvas(null)
        try {
            canvas.drawColor(Color.BLACK)
            canvas.drawBitmap(bitmap, fitMatrix(bitmap.width, bitmap.height), null)
        } finally {
            surface.unlockCanvasAndPost(canvas)
        }
        // Importante: svuotare il codec a ogni frame, altrimenti i buffer di
        // uscita si riempiono e i frame vengono persi.
        drainEncoder(endOfStream = false)
    }

    private fun pacedWait() {
        val nowNs = System.nanoTime()
        if (scheduledNextFrameAtNs < 0) {
            scheduledNextFrameAtNs = nowNs + frameDurationNs
            return
        }
        val waitNs = scheduledNextFrameAtNs - nowNs
        if (waitNs > 0) {
            Thread.sleep(waitNs / 1_000_000L, (waitNs % 1_000_000L).toInt())
        }
        // Avanza dal tempo target, non da "now", per non accumulare deriva.
        scheduledNextFrameAtNs += frameDurationNs
    }

    /**
     * Segnala la fine del video, scrive l'audio rimanente, ferma il muxer
     * (è qui che viene scritto l'atom "moov", senza il quale il file non si
     * apre) e rilascia le risorse. Se il muxer non riesce a fermarsi,
     * l'eccezione viene propagata: meglio un errore visibile che un MP4 rotto.
     */
    fun finish() {
        if (closed) return
        try {
            drainEncoder(endOfStream = true)
            flushRemainingAudio()
            val m = muxer
            if (muxerStarted && m != null) {
                m.stop() // scrive moov/indice: indispensabile per un MP4 valido
            }
        } finally {
            releaseResources()
        }
    }

    /** Rilascia le risorse; idempotente, da chiamare nel finally. */
    fun release() {
        if (!closed) releaseResources()
    }

    private fun releaseResources() {
        if (closed) return
        closed = true
        try {
            muxer?.release()
        } catch (_: Exception) {
        }
        try {
            encoder?.stop()
        } catch (_: Exception) {
        }
        try {
            encoder?.release()
        } catch (_: Exception) {
        }
        try {
            inputSurface?.release()
        } catch (_: Exception) {
        }
        muxer = null
        encoder = null
        inputSurface = null
    }

    private fun fitMatrix(srcW: Int, srcH: Int): Matrix {
        val scale = minOf(width.toFloat() / srcW, height.toFloat() / srcH)
        val dstW = srcW * scale
        val dstH = srcH * scale
        val dx = (width - dstW) / 2f
        val dy = (height - dstH) / 2f
        val m = Matrix()
        m.postScale(scale, scale)
        m.postTranslate(dx, dy)
        return m
    }

    /** PTS audio relativo all'inizio della traccia (primo campione = 0). */
    private fun audioPtsUs(s: AudioLoader.Sample): Long =
        s.presentationTimeUs - audioBaseUs

    /** Scrive i campioni audio con PTS <= [limitUs] (intercalati col video). */
    private fun flushAudioUntil(limitUs: Long) {
        val m = muxer ?: return
        if (!muxerStarted || audioTrackIndex < 0) return
        while (nextAudio < pendingAudio.size &&
            audioPtsUs(pendingAudio[nextAudio]) <= limitUs
        ) {
            writeAudioSample(m, pendingAudio[nextAudio])
            nextAudio++
        }
    }

    private fun flushRemainingAudio() {
        val m = muxer ?: return
        if (!muxerStarted || audioTrackIndex < 0) return
        while (nextAudio < pendingAudio.size) {
            writeAudioSample(m, pendingAudio[nextAudio])
            nextAudio++
        }
    }

    private fun writeAudioSample(m: MediaMuxer, s: AudioLoader.Sample) {
        val ptsUs = audioPtsUs(s)
        // Salta eventuali campioni con PTS non strettamente crescente:
        // MediaMuxer pretende PTS monotoni per ogni traccia.
        if (ptsUs < 0 || ptsUs <= lastAudioPtsUs) return
        val info = MediaCodec.BufferInfo()
        info.set(
            0,
            s.data.size,
            ptsUs,
            if (s.isKeyFrame) MediaCodec.BUFFER_FLAG_KEY_FRAME else 0
        )
        m.writeSampleData(audioTrackIndex, ByteBuffer.wrap(s.data), info)
        lastAudioPtsUs = ptsUs
    }

    private fun drainEncoder(endOfStream: Boolean) {
        val enc = encoder ?: return
        val m = muxer ?: return
        if (endOfStream) {
            enc.signalEndOfInputStream()
        }
        while (true) {
            val outputBufferId = enc.dequeueOutputBuffer(bufferInfo, 10_000)
            when {
                outputBufferId == MediaCodec.INFO_TRY_AGAIN_LATER -> {
                    if (!endOfStream) return else continue
                }

                outputBufferId == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED -> {
                    check(!muxerStarted) { "Output format changed twice" }
                    trackIndex = m.addTrack(enc.outputFormat)
                    // La traccia audio va aggiunta PRIMA di muxer.start().
                    if (audioFormat != null) {
                        audioTrackIndex = m.addTrack(audioFormat)
                    }
                    muxerStarted = true
                    m.start()
                }

                outputBufferId >= 0 -> {
                    val encodedData: ByteBuffer =
                        enc.getOutputBuffer(outputBufferId) ?: continue
                    if ((bufferInfo.flags and MediaCodec.BUFFER_FLAG_CODEC_CONFIG) != 0) {
                        // I dati di configurazione sono già in outputFormat (csd-0).
                        bufferInfo.size = 0
                    }
                    if (bufferInfo.size != 0 && muxerStarted) {
                        encodedData.limit(bufferInfo.offset + bufferInfo.size)
                        // Riscrive il timestamp: il codec mette l'ora di sistema
                        // (uptime), noi vogliamo la timeline del video a partire da 0.
                        bufferInfo.presentationTimeUs = videoSampleIndex * frameDurationUs
                        videoSampleIndex++
                        m.writeSampleData(trackIndex, encodedData, bufferInfo)
                        // Intercala l'audio che è "già arrivato" a questo punto
                        // della timeline video.
                        flushAudioUntil(bufferInfo.presentationTimeUs)
                    }
                    enc.releaseOutputBuffer(outputBufferId, false)
                    if ((bufferInfo.flags and MediaCodec.BUFFER_FLAG_END_OF_STREAM) != 0) {
                        return
                    }
                }
            }
        }
    }
}

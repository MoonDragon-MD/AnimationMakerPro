package com.autismprime.animationmaker

import android.content.Context
import android.media.MediaCodec
import android.media.MediaCodecInfo
import android.media.MediaExtractor
import android.media.MediaFormat
import android.net.Uri

/**
 * Legge un file audio in qualsiasi formato supportato dalla piattaforma
 * (MP3, AAC/M4A, WAV, FLAC, OGG...), lo decodifica in PCM e lo ricodifica
 * in AAC-LC, tenendo in memoria i campioni codificati con i relativi
 * timestamp. I campioni vengono poi scritti nel MediaMuxer dell'export video.
 */
object AudioLoader {

    class Sample(val data: ByteArray, val presentationTimeUs: Long, val isKeyFrame: Boolean)

    class EncodedAudio(
        /** Formato AAC pronto per muxer.addTrack() (contiene csd-0). */
        val format: MediaFormat,
        /** Durata totale dell'audio in microsecondi. */
        val durationUs: Long,
        val samples: List<Sample>
    )

    class AudioLoadException(message: String, cause: Throwable? = null) : Exception(message, cause)

    fun load(context: Context, uri: Uri): EncodedAudio {
        val extractor = MediaExtractor()
        try {
            extractor.setDataSource(context, uri, null)
        } catch (e: Exception) {
            throw AudioLoadException("Impossibile leggere il file audio", e)
        }

        try {
            var trackIndex = -1
            var trackFormat: MediaFormat? = null
            for (i in 0 until extractor.trackCount) {
                val f = extractor.getTrackFormat(i)
                if (f.getString(MediaFormat.KEY_MIME)?.startsWith("audio/") == true) {
                    trackIndex = i
                    trackFormat = f
                    break
                }
            }
            val fmt = trackFormat ?: throw AudioLoadException("Nessuna traccia audio trovata nel file")
            extractor.selectTrack(trackIndex)
            val srcMime = fmt.getString(MediaFormat.KEY_MIME)!!

            // Decoder: sorgente -> PCM
            val decoder = MediaCodec.createDecoderByType(srcMime)
            decoder.configure(fmt, null, null, 0)
            decoder.start()

            // Encoder: PCM -> AAC-LC
            val sampleRate = fmt.getInteger(MediaFormat.KEY_SAMPLE_RATE)
            val channels = fmt.getInteger(MediaFormat.KEY_CHANNEL_COUNT)
            val encoder = MediaCodec.createEncoderByType(MediaFormat.MIMETYPE_AUDIO_AAC)
            val encFormat =
                MediaFormat.createAudioFormat(MediaFormat.MIMETYPE_AUDIO_AAC, sampleRate, channels).apply {
                    setInteger(MediaFormat.KEY_AAC_PROFILE, MediaCodecInfo.CodecProfileLevel.AACObjectLC)
                    setInteger(MediaFormat.KEY_BIT_RATE, if (channels >= 2) 128_000 else 96_000)
                    setInteger(MediaFormat.KEY_MAX_INPUT_SIZE, 131_072)
                }
            encoder.configure(encFormat, null, null, MediaCodec.CONFIGURE_FLAG_ENCODE)
            encoder.start()

            val samples = ArrayList<Sample>()
            var outputFormat: MediaFormat? = null
            var durationUs = 0L
            val decInfo = MediaCodec.BufferInfo()
            val encInfo = MediaCodec.BufferInfo()
            var decoderEof = false
            var encoderEof = false
            var encoderEofQueued = false

            fun drainEncoder() {
                while (!encoderEof) {
                    val idx = encoder.dequeueOutputBuffer(encInfo, if (encoderEofQueued) 10_000 else 0)
                    when {
                        idx == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED -> outputFormat = encoder.outputFormat
                        idx >= 0 -> {
                            if (encInfo.size > 0 && outputFormat != null) {
                                val buf = encoder.getOutputBuffer(idx)!!
                                buf.position(encInfo.offset)
                                buf.limit(encInfo.offset + encInfo.size)
                                val data = ByteArray(encInfo.size)
                                buf.get(data)
                                samples.add(
                                    Sample(
                                        data,
                                        encInfo.presentationTimeUs,
                                        encInfo.flags and MediaCodec.BUFFER_FLAG_KEY_FRAME != 0
                                    )
                                )
                                if (encInfo.presentationTimeUs > durationUs) {
                                    durationUs = encInfo.presentationTimeUs
                                }
                            }
                            encoder.releaseOutputBuffer(idx, false)
                            if (encInfo.flags and MediaCodec.BUFFER_FLAG_END_OF_STREAM != 0) encoderEof = true
                        }
                        else -> return
                    }
                }
            }

            fun queueEosToEncoder() {
                if (encoderEofQueued) return
                var tries = 0
                while (tries < 500) {
                    val idx = encoder.dequeueInputBuffer(10_000)
                    if (idx >= 0) {
                        encoder.queueInputBuffer(idx, 0, 0, 0, MediaCodec.BUFFER_FLAG_END_OF_STREAM)
                        encoderEofQueued = true
                        return
                    }
                    drainEncoder()
                    tries++
                }
                throw AudioLoadException("Encoder audio non risponde")
            }

            // Invia un buffer PCM all'encoder, spezzandolo se supera la capacità
            // del buffer di ingresso; il timestamp viene interpolato per gli spezzoni.
            val bytesPerUs = sampleRate.toDouble() * channels * 2 / 1_000_000.0 // 16 bit = 2 byte
            fun feedPcm(pcm: java.nio.ByteBuffer, ptsUs: Long) {
                var offsetBytes = 0L
                while (pcm.hasRemaining()) {
                    val idx = encoder.dequeueInputBuffer(10_000)
                    if (idx < 0) {
                        drainEncoder()
                        continue
                    }
                    val encBuf = encoder.getInputBuffer(idx)!!
                    encBuf.clear()
                    val len = minOf(encBuf.capacity(), pcm.remaining())
                    val tmp = ByteArray(len)
                    pcm.get(tmp)
                    encBuf.put(tmp)
                    val slicePts = ptsUs + (offsetBytes / bytesPerUs).toLong()
                    encoder.queueInputBuffer(idx, 0, len, slicePts, 0)
                    offsetBytes += len
                }
            }

            while (!encoderEof) {
                // 1) alimenta il decoder dal file
                if (!decoderEof) {
                    val inIdx = decoder.dequeueInputBuffer(10_000)
                    if (inIdx >= 0) {
                        val buf = decoder.getInputBuffer(inIdx)!!
                        val size = extractor.readSampleData(buf, 0)
                        if (size < 0) {
                            decoder.queueInputBuffer(inIdx, 0, 0, 0, MediaCodec.BUFFER_FLAG_END_OF_STREAM)
                        } else {
                            decoder.queueInputBuffer(inIdx, 0, size, extractor.sampleTime, 0)
                            extractor.advance()
                        }
                    }
                }
                // 2) scarica il decoder e reinvia il PCM all'encoder
                while (true) {
                    val outIdx = decoder.dequeueOutputBuffer(decInfo, 0)
                    if (outIdx >= 0) {
                        if (decInfo.size > 0) {
                            val pcm = decoder.getOutputBuffer(outIdx)!!
                            pcm.position(decInfo.offset)
                            pcm.limit(decInfo.offset + decInfo.size)
                            feedPcm(pcm, decInfo.presentationTimeUs)
                        }
                        decoder.releaseOutputBuffer(outIdx, false)
                        if (decInfo.flags and MediaCodec.BUFFER_FLAG_END_OF_STREAM != 0) {
                            decoderEof = true
                            queueEosToEncoder()
                        }
                    } else break
                }
                // 3) svuota l'encoder
                drainEncoder()
            }

            val outFmt = outputFormat ?: throw AudioLoadException("Formato AAC non ottenuto")

            decoder.stop(); decoder.release()
            encoder.stop(); encoder.release()

            if (samples.isEmpty()) throw AudioLoadException("Audio vuoto o non leggibile")
            return EncodedAudio(outFmt, durationUs, samples)
        } catch (e: AudioLoadException) {
            throw e
        } catch (e: Exception) {
            throw AudioLoadException("Errore durante l'elaborazione dell'audio: ${e.message}", e)
        } finally {
            try {
                extractor.release()
            } catch (_: Exception) {
            }
        }
    }
}

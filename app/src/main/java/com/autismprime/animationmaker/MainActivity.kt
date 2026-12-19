package com.autismprime.animationmaker

import android.Manifest
import android.content.ActivityNotFoundException
import android.content.ContentValues
import android.content.pm.PackageManager
import android.media.MediaMetadataRetriever
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.Environment
import android.provider.MediaStore
import android.view.View
import android.widget.SeekBar
import android.widget.Toast
import androidx.activity.result.PickVisualMediaRequest
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.ContextCompat
import androidx.recyclerview.widget.ItemTouchHelper
import androidx.recyclerview.widget.LinearLayoutManager
import com.autismprime.animationmaker.databinding.ActivityMainBinding
import java.io.File
import java.io.FileInputStream
import java.io.OutputStream
import java.util.Locale
import java.util.concurrent.atomic.AtomicLong
import android.content.Context
import android.graphics.Bitmap
import android.graphics.Matrix
import androidx.exifinterface.media.ExifInterface
import androidx.appcompat.app.AlertDialog

class MainActivity : AppCompatActivity() {

    private lateinit var binding: ActivityMainBinding
    private lateinit var adapter: FrameAdapter
    private lateinit var itemTouchHelper: ItemTouchHelper

    private var fps = 12
    private val nextId = AtomicLong(0)
    private var isExporting = false
    private var audioUri: Uri? = null

    private val pickImages =
        registerForActivityResult(ActivityResultContracts.PickMultipleVisualMedia()) { uris ->
            if (uris.isNotEmpty()) addFrames(uris)
        }

    private val pickAudio =
        registerForActivityResult(ActivityResultContracts.GetContent()) { uri ->
            if (uri != null) {
                audioUri = uri
                updateAudioLabel()
            }
        }

    private var pendingExportPermissionRequest = false
    private val requestWritePermission =
        registerForActivityResult(ActivityResultContracts.RequestPermission()) { granted ->
            if (granted) {
                startExport()
            } else {
                Toast.makeText(this, R.string.permission_needed, Toast.LENGTH_LONG).show()
            }
        }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        binding = ActivityMainBinding.inflate(layoutInflater)
        setContentView(binding.root)

        setupList()
        setupFpsControl()
        
        binding.buttonInfo.setOnClickListener {
            AlertDialog.Builder(this, androidx.appcompat.R.style.Theme_AppCompat_Light_Dialog_Alert)
                .setTitle(R.string.info_title)
                .setMessage(R.string.info_guide)
                .setPositiveButton(android.R.string.ok, null)
                .show()
        }

        binding.buttonAddImages.setOnClickListener {
            try {
                pickImages.launch(
                    PickVisualMediaRequest(
                        ActivityResultContracts.PickVisualMedia.ImageOnly,
                        isOrderedSelection = true
                    )
                )
            } catch (e: ActivityNotFoundException) {
                Toast.makeText(
                    this,
                    "No image picker is available on this device",
                    Toast.LENGTH_LONG
                ).show()
            }
        }

        binding.buttonExport.setOnClickListener { onExportClicked() }

        binding.buttonAddAudio.setOnClickListener { pickAudio.launch("audio/*") }
        binding.textAudio.setOnClickListener {
            audioUri = null
            updateAudioLabel()
        }

        updateEmptyState()
    }

    private fun setupList() {
        adapter = FrameAdapter(
            onRemove = { position ->
                adapter.removeAt(position)
                updateEmptyState()
            },
            onStartDrag = { holder -> itemTouchHelper.startDrag(holder) }
        )
        binding.recyclerFrames.layoutManager = LinearLayoutManager(this)
        binding.recyclerFrames.adapter = adapter

        itemTouchHelper = ItemTouchHelper(DragCallback(adapter))
        itemTouchHelper.attachToRecyclerView(binding.recyclerFrames)
    }

    private fun setupFpsControl() {
        updateFpsLabel()
        binding.seekFps.setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
            override fun onProgressChanged(seekBar: SeekBar?, progress: Int, fromUser: Boolean) {
                fps = progress + 1 // SeekBar starts at 0; allow 1..30 fps
                updateFpsLabel()
            }

            override fun onStartTrackingTouch(seekBar: SeekBar?) {}
            override fun onStopTrackingTouch(seekBar: SeekBar?) {}
        })
    }

    private fun audioDurationMs(uri: Uri): Long? {
        val retriever = MediaMetadataRetriever()
        return try {
            retriever.setDataSource(this, uri)
            retriever.extractMetadata(MediaMetadataRetriever.METADATA_KEY_DURATION)?.toLongOrNull()
        } catch (_: Exception) {
            null
        } finally {
            try {
                retriever.release()
            } catch (_: Exception) {
            }
        }
    }

    // Formato m:ss (o "N s" se sotto il minuto), con cifre sempre 0-9.
    private fun formatDuration(ms: Long): String {
        val totalSec = ms / 1000
        val min = totalSec / 60
        val sec = totalSec % 60
        return if (min > 0) {
            String.format(Locale.US, "%d:%02d", min, sec)
        } else {
            String.format(Locale.US, "%d s", sec)
        }
    }

    private fun updateAudioLabel() {
        val uri = audioUri
        if (uri == null) {
            binding.textAudio.visibility = View.GONE
        } else {
            val dur = audioDurationMs(uri)?.let { formatDuration(it) }
                ?: getString(R.string.audio_duration_unknown)
            binding.textAudio.visibility = View.VISIBLE
            binding.textAudio.text = getString(R.string.audio_selected, dur)
        }
        // Con un audio la durata è fissata dalla traccia: lo slider fps non ha effetto.
        updateFpsLabel()
    }

    private fun updateFpsLabel() {
        if (audioUri != null) {
            binding.textFps.text = getString(R.string.fps_locked_by_audio)
        } else {
            binding.textFps.text = getString(R.string.fps_label, fps)
        }
        binding.seekFps.isEnabled = !isExporting && audioUri == null
    }

    private fun addFrames(uris: List<Uri>) {
        val newItems = uris.map { FrameItem(nextId.getAndIncrement(), it) }
        adapter.submit(adapter.currentItems() + newItems)
        updateEmptyState()
    }

    private fun updateEmptyState() {
        val hasItems = adapter.itemCount > 0
        binding.recyclerFrames.visibility = if (hasItems) View.VISIBLE else View.GONE
        binding.textEmptyHint.visibility = if (hasItems) View.GONE else View.VISIBLE
    }

    private fun onExportClicked() {
        if (isExporting) return
        if (adapter.itemCount < 2) {
            Toast.makeText(this, R.string.need_at_least_two, Toast.LENGTH_SHORT).show()
            return
        }
        if (Build.VERSION.SDK_INT <= Build.VERSION_CODES.P &&
            ContextCompat.checkSelfPermission(this, Manifest.permission.WRITE_EXTERNAL_STORAGE)
            != PackageManager.PERMISSION_GRANTED
        ) {
            requestWritePermission.launch(Manifest.permission.WRITE_EXTERNAL_STORAGE)
            return
        }
        startExport()
    }
    
    /** Ritorna 0, 90, 180 o 270: i gradi di rotazione indicati dall'EXIF. */
    private fun readExifOrientation(context: Context, uri: Uri): Int {
        return try {
            context.contentResolver.openInputStream(uri)?.use { stream ->
                when (
                    ExifInterface(stream).getAttributeInt(
                        ExifInterface.TAG_ORIENTATION,
                        ExifInterface.ORIENTATION_NORMAL
                    )
                ) {
                    ExifInterface.ORIENTATION_ROTATE_90 -> 90
                    ExifInterface.ORIENTATION_ROTATE_180 -> 180
                    ExifInterface.ORIENTATION_ROTATE_270 -> 270
                    else -> 0
                }
            } ?: 0
        } catch (_: Exception) {
            0
        }
    }
    
    private fun applyExifRotation(bitmap: Bitmap, degrees: Int): Bitmap {
        if (degrees == 0 || bitmap.isRecycled) return bitmap
        val matrix = Matrix()
        matrix.postRotate(degrees.toFloat())
        return Bitmap.createBitmap(bitmap, 0, 0, bitmap.width, bitmap.height, matrix, true)
    }
    
    private fun startExport() {
        val frames = adapter.currentItems()
        val fpsAtExport = fps
        val audioAtExport = audioUri

        isExporting = true
        setExportUiEnabled(false)
        binding.progressExport.visibility = View.VISIBLE
        binding.progressExport.max = frames.size
        binding.progressExport.progress = 0
        binding.textStatus.visibility = View.VISIBLE
        binding.textStatus.text = getString(R.string.exporting)

        Thread {
            try {
                exportVideo(frames, fpsAtExport, audioAtExport) { done ->
                    runOnUiThread { binding.progressExport.progress = done }
                }
                runOnUiThread {
                    binding.textStatus.text = getString(R.string.export_success)
                    Toast.makeText(this, R.string.export_success, Toast.LENGTH_LONG).show()
                }
            } catch (t: Throwable) {
                runOnUiThread {
                    binding.textStatus.text = getString(R.string.export_failed, t.message ?: "")
                    Toast.makeText(
                        this,
                        getString(R.string.export_failed, t.message ?: ""),
                        Toast.LENGTH_LONG
                    ).show()
                }
            } finally {
                runOnUiThread {
                    isExporting = false
                    setExportUiEnabled(true)
                    binding.progressExport.visibility = View.GONE
                }
            }
        }.start()
    }

    private fun setExportUiEnabled(enabled: Boolean) {
        binding.buttonExport.isEnabled = enabled
        binding.buttonAddImages.isEnabled = enabled
        binding.buttonAddAudio.isEnabled = enabled
        binding.seekFps.isEnabled = enabled && audioUri == null
    }

    // Runs on a background thread. Decodes each image, encodes to mp4, saves via MediaStore.
    private fun exportVideo(
        frames: List<FrameItem>,
        fps: Int,
        audioUri: Uri?,
        onProgress: (Int) -> Unit
    ) {
        val orientation = readExifOrientation(this, frames[0].uri)
        val (rawW, rawH) = BitmapUtils.readDimensions(this, frames[0].uri)
        val (firstW, firstH) = if (orientation == 90 || orientation == 270) {
            rawH to rawW
        } else {
            rawW to rawH
        }
        val maxDim = 1280
        val scale = minOf(1f, maxDim.toFloat() / maxOf(firstW, firstH))

        // H.264 requires even dimensions.
        var targetW = ((firstW * scale).toInt() / 2) * 2
        var targetH = ((firstH * scale).toInt() / 2) * 2
        if (targetW <= 0) targetW = 2
        if (targetH <= 0) targetH = 2

        val tempFile = File(cacheDir, "export_${System.currentTimeMillis()}.mp4")

        // NUOVO: carica e ricodifica l'audio in AAC (null se nessun audio selezionato)
        val audio = audioUri?.let { AudioLoader.load(this, it) }

        // NUOVO: durata totale = durata dell'audio; senza audio si usa lo slider fps
        val totalDurationUs = audio?.durationUs ?: (frames.size * (1_000_000L / fps))
        if (totalDurationUs <= 0) {
            throw AudioLoader.AudioLoadException("Durata audio non valida")
        }

        // NUOVO: distribuzione uniforme delle immagini sulla durata totale
        val frameDurationUs = totalDurationUs / frames.size
        if (frameDurationUs <= 0) {
            throw AudioLoader.AudioLoadException("Audio troppo breve per il numero di immagini")
        }
        val hintFps = ((frames.size * 1_000_000L) / totalDurationUs).toInt().coerceIn(1, 30)

        val encoder = VideoEncoder(
            tempFile, targetW, targetH, frameDurationUs, hintFps,
            audio?.format,
            audio?.samples ?: emptyList()
        )
        try {
            encoder.start()
            frames.forEachIndexed { index, frame ->
                val bmp = BitmapUtils.decodeSampled(this, frame.uri, maxDim)
                    ?.let { applyExifRotation(it, readExifOrientation(this, frame.uri)) }
                    ?: throw IllegalStateException("Could not read an image")
                encoder.addFrame(bmp)
                onProgress(index + 1)
            }
            encoder.finish()   // scrive audio residuo, moov, e rilascia
            saveToMovies(tempFile)
        } finally {
            encoder.release()
        }
    }

    private fun saveToMovies(sourceFile: File) {
        val name = "animationmaker_${System.currentTimeMillis()}.mp4"
        val resolver = contentResolver

        val values = ContentValues().apply {
            put(MediaStore.Video.Media.DISPLAY_NAME, name)
            put(MediaStore.Video.Media.MIME_TYPE, "video/mp4")
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                put(MediaStore.Video.Media.RELATIVE_PATH, Environment.DIRECTORY_MOVIES + "/AnimationMaker")
                put(MediaStore.Video.Media.IS_PENDING, 1)
            }
        }

        val collection = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            MediaStore.Video.Media.getContentUri(MediaStore.VOLUME_EXTERNAL_PRIMARY)
        } else {
            MediaStore.Video.Media.EXTERNAL_CONTENT_URI
        }

        val uri = resolver.insert(collection, values)
            ?: throw IllegalStateException("Could not create output file")

        var out: OutputStream? = null
        try {
            out = resolver.openOutputStream(uri)
                ?: throw IllegalStateException("Could not open output stream")
            FileInputStream(sourceFile).use { input ->
                input.copyTo(out)
            }
        } finally {
            out?.close()
        }

        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            values.clear()
            values.put(MediaStore.Video.Media.IS_PENDING, 0)
            resolver.update(uri, values, null, null)
        }
    }
}

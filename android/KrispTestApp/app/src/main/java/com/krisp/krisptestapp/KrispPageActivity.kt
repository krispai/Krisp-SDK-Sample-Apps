package com.krisp.krisptestapp

import android.app.ActivityManager
import android.content.Intent
import android.net.Uri
import android.provider.OpenableColumns
import android.util.Log
import android.widget.TextView
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AlertDialog
import androidx.core.content.ContextCompat
import androidx.documentfile.provider.DocumentFile
import androidx.lifecycle.lifecycleScope
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.FileOutputStream

/**
 * What the test pages (file processing, audio capture) share: ✔/✘ status marks, file name/size lookups, the free
 * memory check, picking + loading the model (one model for all pages, see [KrispSdk]), and the processed audio of the
 * last run with its precision line and its save.
 */
abstract class KrispPageActivity : KrispActivity() {

    companion object {
        private const val TAG = "KrispPage"

        fun megabytes(bytes: Long) = bytes / (1024.0 * 1024.0)
    }

    /** Processed audio in native memory, savable as a mono WAV of [audioFormat] (1 = PCM, 3 = IEEE float). */
    protected class ProcessedAudio(
        val buffer: NativeAudioBuffer,
        val audioFormat: Int,
        val bitsPerSample: Int,
        val sampleRate: Int,
    )

    // The last run's processed audio, in native memory (a long recording doesn't fit in the Java heap); null when
    // there is none.
    protected var processedAudio: ProcessedAudio? = null
        private set
    protected var processedSaved = false
        private set
    // A save is writing processedAudio. The page locks its controls meanwhile, so nothing frees the audio under it.
    protected var isSaving = false
        private set
    // The low-precision setting the shown result was measured with, null when there is no result.
    protected var lastRunLowPrecision: Boolean? = null

    /** Called after a model was picked: [loaded] is false when the SDK rejected it (the previous one stays). */
    protected abstract fun onModelPicked(loaded: Boolean)

    /** The page's status line, where a save reports its progress and outcome. */
    protected abstract val statusView: TextView

    /** Enables the page's controls and sets its ✔/✘ marks from its state; also called when a save starts and ends. */
    protected abstract fun refreshUi()

    protected fun setStatusMark(view: TextView, ok: Boolean) {
        view.text = getString(if (ok) R.string.status_ok else R.string.status_fail)
        view.setTextColor(ContextCompat.getColor(this, if (ok) R.color.status_ok else R.color.status_fail))
    }

    /** The model line: the loaded model's name, or that none is loaded. */
    protected fun modelText(): String =
        KrispSdk.modelName?.let { getString(R.string.txt_model_loaded, it) } ?: getString(R.string.txt_model)

    /** The file name the user sees (e.g. "speech.wav"), not the content:// URI. */
    protected fun displayName(uri: Uri): String {
        val name = try {
            contentResolver.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME), null, null, null)?.use { c ->
                if (c.moveToFirst()) c.getString(0) else null
            }
        } catch (_: Throwable) {
            null
        }
        return name ?: uri.lastPathSegment?.substringAfterLast('/')?.substringAfterLast(':') ?: uri.toString()
    }

    /** The file's size in bytes, or -1 if the provider doesn't tell. */
    protected fun fileSize(uri: Uri): Long {
        val size = try {
            contentResolver.query(uri, arrayOf(OpenableColumns.SIZE), null, null, null)?.use { c ->
                if (c.moveToFirst() && !c.isNull(0)) c.getLong(0) else null
            }
        } catch (_: Throwable) {
            null
        }
        if (size != null && size > 0) return size
        return try {
            contentResolver.openFileDescriptor(uri, "r")?.use { it.statSize } ?: -1
        } catch (_: Throwable) {
            -1
        }
    }

    /** Null if [bytes] fit in the memory the system can give the app, else why they don't, ending with [advice]. */
    protected fun memoryShortageFor(bytes: Long, advice: Int = R.string.msg_memory_advice_file): String? {
        val activityManager = getSystemService(ACTIVITY_SERVICE) as ActivityManager
        val memory = ActivityManager.MemoryInfo().also { activityManager.getMemoryInfo(it) }
        // Below the threshold the system starts killing apps, this one included.
        val usable = (memory.availMem - memory.threshold).coerceAtLeast(0)
        return if (bytes > usable) {
            getString(R.string.msg_not_enough_memory, megabytes(bytes), megabytes(usable), getString(advice))
        } else {
            null
        }
    }

    // --- The processed audio of the last run.

    /** Makes [audio] the page's processed audio (not saved yet), freeing the previous one. */
    protected fun setProcessedAudio(audio: ProcessedAudio) {
        processedAudio?.buffer?.release()
        processedAudio = audio
        processedSaved = false
    }

    /** Frees the processed audio, and forgets the setting it was measured with. */
    protected fun releaseProcessedAudio() {
        processedAudio?.buffer?.release()
        processedAudio = null
        processedSaved = false
        lastRunLowPrecision = null
    }

    /** The low-precision setting the shown result was measured with (the checkbox may have changed since). */
    protected fun precisionText(): String {
        val cpuFp16 = getString(if (KrispSdk.cpuHasFp16) R.string.txt_yes else R.string.txt_no)
        return when (lastRunLowPrecision) {
            null -> getString(R.string.txt_precision_none, cpuFp16)
            true -> getString(R.string.txt_precision, getString(R.string.txt_on), cpuFp16)
            false -> getString(R.string.txt_precision, getString(R.string.txt_off), cpuFp16)
        }
    }

    /** Asks where to save the processed audio, suggesting [fileName], and saves it there as a WAV. */
    protected fun saveProcessedAudio(fileName: String) {
        if (processedAudio != null) createWavDocument.launch(fileName)
    }

    private val createWavDocument = registerForActivityResult(ActivityResultContracts.CreateDocument("audio/wav")) { uri: Uri? ->
        val audio = processedAudio
        if (uri == null || audio == null) {
            if (audio != null) statusView.text = getString(R.string.txt_save_canceled)
            return@registerForActivityResult
        }
        // A header made for the audio actually written: an input file's may give a wrong size.
        val header = monoWavHeader(audio.audioFormat, audio.bitsPerSample, audio.sampleRate, audio.buffer.size)
        // Hundreds of MB can take a while to write: do it off the UI thread, with the page's controls locked so the
        // buffer can't be freed (e.g. by loading another file) while it's being written.
        isSaving = true
        statusView.text = getString(R.string.txt_saving)
        refreshUi()
        lifecycleScope.launch {
            try {
                withContext(Dispatchers.IO) {
                    // "wt" truncates an existing file first. With "w", some providers keep the rest of a longer old
                    // file after the new data.
                    contentResolver.openFileDescriptor(uri, "wt")?.use { pfd ->
                        // Header first, then the samples straight from native memory, on the same file descriptor.
                        // The stream isn't closed: that would close the descriptor the samples still go to.
                        FileOutputStream(pfd.fileDescriptor).write(header)
                        audio.buffer.writeTo(pfd.fd)
                    } ?: throw IllegalStateException("Unable to open the destination file")
                }
                processedSaved = true
                statusView.text = getString(R.string.txt_saved_to, displayName(uri))
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (t: Throwable) {
                processedSaved = false
                statusView.text = getString(R.string.txt_save_failed, t.message ?: t.javaClass.simpleName)
                Log.e(TAG, "Saving the processed audio failed for $uri", t)
            } finally {
                isSaving = false
                if (isDestroyed) {
                    audio.buffer.release() // onDestroy left it to us, it was being written
                } else {
                    refreshUi()
                }
            }
        }
    }

    override fun onDestroy() {
        if (!isSaving) {
            // A save in progress frees the buffer itself when it's done writing.
            processedAudio?.buffer?.release()
            processedAudio = null
        }
        super.onDestroy()
    }

    // --- Model picking: the Files picker, or (long press) a folder to choose a .kef from.

    protected fun openModelPicker() {
        pickModelDoc.launch(arrayOf("application/*", "application/octet-stream", "*/*"))
    }

    protected fun openModelFolderPicker() {
        // Launch tree picker; user can pick "Downloads" manually if not pre-seeded
        pickFolder.launch(null)
    }

    private val pickModelDoc = registerForActivityResult(ActivityResultContracts.OpenDocument()) { uri: Uri? ->
        uri ?: return@registerForActivityResult
        try {
            // Persist only if supported (OpenDocument supports; GetContent does not)
            contentResolver.takePersistableUriPermission(uri, Intent.FLAG_GRANT_READ_URI_PERMISSION)
        } catch (_: Throwable) { /* ignore */ }
        loadModel(uri)
    }

    private val pickFolder = registerForActivityResult(ActivityResultContracts.OpenDocumentTree()) { treeUri: Uri? ->
        treeUri ?: return@registerForActivityResult
        try {
            contentResolver.takePersistableUriPermission(treeUri, Intent.FLAG_GRANT_READ_URI_PERMISSION)
        } catch (_: Throwable) {}
        val dir = DocumentFile.fromTreeUri(this, treeUri) ?: return@registerForActivityResult
        showKefChooser(dir)
    }

    private fun showKefChooser(dir: DocumentFile) {
        val files = dir.listFiles().filter { it.isFile && (it.name?.endsWith(".kef", true) == true) }
        if (files.isEmpty()) {
            AlertDialog.Builder(this)
                .setTitle("No .kef files found")
                .setMessage("Pick a different folder or copy your model into this folder.")
                .setPositiveButton(android.R.string.ok, null)
                .show()
            return
        }
        val names = files.map { it.name ?: "(unnamed)" }.toTypedArray()
        AlertDialog.Builder(this)
            .setTitle("Select model")
            .setItems(names) { _, which -> loadModel(files[which].uri) }
            .show()
    }

    private fun loadModel(uri: Uri) {
        val name = displayName(uri)
        try {
            val bytes = contentResolver.openInputStream(uri)?.use { it.readBytes() }
            when {
                bytes == null -> showError(getString(R.string.title_file_import_error), "Unable to access the selected file.")
                bytes.isEmpty() -> showError(getString(R.string.title_file_import_error), "File is empty")
                KrispSdk.loadModel(bytes, name) -> {
                    onModelPicked(true)
                    return
                }
                else -> showError(
                    getString(R.string.title_file_import_error),
                    KrispSdk.withSdkError(getString(R.string.msg_model_load_failed, name))
                )
            }
        } catch (t: Throwable) {
            // Reading the file failed before it reached the SDK: the loaded model (if any) is still in use.
            Log.e(TAG, "Loading the model failed for $uri", t)
            showError(getString(R.string.title_file_import_error), "Model open failed: ${t.javaClass.simpleName}: ${t.message}")
        }
        onModelPicked(false)
    }
}

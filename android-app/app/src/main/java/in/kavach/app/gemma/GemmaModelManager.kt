package `in`.kavach.app.gemma

import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.StatFs
import android.provider.OpenableColumns
import java.io.Closeable
import java.io.File
import java.io.FileOutputStream
import java.nio.file.Files
import java.nio.file.StandardCopyOption
import java.security.MessageDigest
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicBoolean

sealed interface GemmaModelStatus {
    data object Missing : GemmaModelStatus

    data class Importing(
        val bytesCopied: Long,
        val totalBytes: Long?,
    ) : GemmaModelStatus

    data class Ready(
        val modelId: String,
        val file: File,
        val bytes: Long,
        val sha256: String,
    ) : GemmaModelStatus

    data class Error(val message: String) : GemmaModelStatus
}

/** Copies a user-selected `.litertlm` package into private storage and fingerprints it. */
class GemmaModelManager(context: Context) : Closeable {
    private val appContext = context.applicationContext
    private val executor = Executors.newSingleThreadExecutor { runnable ->
        Thread(runnable, "kavach-model-import").apply { isDaemon = true }
    }
    private val importing = AtomicBoolean(false)

    fun status(): GemmaModelStatus = readyModel(appContext) ?: GemmaModelStatus.Missing

    fun importFromDocument(uri: Uri, onStatus: (GemmaModelStatus) -> Unit) {
        if (!importing.compareAndSet(false, true)) {
            onStatus(GemmaModelStatus.Error("A Gemma model import is already running."))
            return
        }
        executor.execute {
            val modelDirectory = modelDirectory(appContext).apply { mkdirs() }
            val temporary = File(modelDirectory, "$MODEL_FILE_NAME.importing")
            try {
                val source = inspectDocument(uri)
                require(source.name.equals(MODEL_FILE_NAME, ignoreCase = true)) {
                    "Choose the official $MODEL_FILE_NAME package from $MODEL_ID."
                }
                source.bytes?.let { total ->
                    require(total >= MINIMUM_PLAUSIBLE_MODEL_BYTES) {
                        "The selected file is too small to be the Gemma 4 E2B LiteRT-LM package."
                    }
                    val available = StatFs(modelDirectory.absolutePath).availableBytes
                    require(available >= total + IMPORT_HEADROOM_BYTES) {
                        "Not enough private storage to import this model."
                    }
                }

                temporary.delete()
                val digest = MessageDigest.getInstance("SHA-256")
                var copied = 0L
                var lastPublished = 0L
                onStatus(GemmaModelStatus.Importing(0, source.bytes))
                appContext.contentResolver.openInputStream(uri).use { input ->
                    requireNotNull(input) { "The selected document could not be opened." }
                    FileOutputStream(temporary).use { output ->
                        val buffer = ByteArray(COPY_BUFFER_BYTES)
                        while (true) {
                            check(!Thread.currentThread().isInterrupted) { "Model import was cancelled." }
                            val read = input.read(buffer)
                            if (read < 0) break
                            if (read == 0) continue
                            output.write(buffer, 0, read)
                            digest.update(buffer, 0, read)
                            copied += read
                            if (copied - lastPublished >= PROGRESS_STEP_BYTES) {
                                lastPublished = copied
                                onStatus(GemmaModelStatus.Importing(copied, source.bytes))
                            }
                        }
                        output.fd.sync()
                    }
                }
                require(copied >= MINIMUM_PLAUSIBLE_MODEL_BYTES) {
                    "The copied file is too small to be the Gemma 4 E2B LiteRT-LM package."
                }
                source.bytes?.let { expected ->
                    require(copied == expected) { "Model copy ended early ($copied of $expected bytes)." }
                }

                val destination = modelFile(appContext)
                runCatching {
                    Files.move(
                        temporary.toPath(),
                        destination.toPath(),
                        StandardCopyOption.ATOMIC_MOVE,
                        StandardCopyOption.REPLACE_EXISTING,
                    )
                }.getOrElse {
                    Files.move(
                        temporary.toPath(),
                        destination.toPath(),
                        StandardCopyOption.REPLACE_EXISTING,
                    )
                }

                val sha256 = digest.digest().joinToString("") { byte -> "%02x".format(byte) }
                preferences(appContext).edit()
                    .putString(KEY_MODEL_ID, MODEL_ID)
                    .putString(KEY_SHA256, sha256)
                    .putLong(KEY_BYTES, copied)
                    .putLong(KEY_LAST_MODIFIED, destination.lastModified())
                    .apply()
                onStatus(
                    GemmaModelStatus.Ready(
                        modelId = MODEL_ID,
                        file = destination,
                        bytes = copied,
                        sha256 = sha256,
                    ),
                )
            } catch (error: Exception) {
                temporary.delete()
                onStatus(GemmaModelStatus.Error(error.message ?: "Gemma model import failed."))
            } finally {
                importing.set(false)
                runCatching {
                    appContext.contentResolver.releasePersistableUriPermission(
                        uri,
                        Intent.FLAG_GRANT_READ_URI_PERMISSION,
                    )
                }
            }
        }
    }

    override fun close() {
        executor.shutdownNow()
    }

    private fun inspectDocument(uri: Uri): SourceDocument {
        var name = ""
        var bytes: Long? = null
        appContext.contentResolver.query(
            uri,
            arrayOf(OpenableColumns.DISPLAY_NAME, OpenableColumns.SIZE),
            null,
            null,
            null,
        )?.use { cursor ->
            if (cursor.moveToFirst()) {
                val nameIndex = cursor.getColumnIndex(OpenableColumns.DISPLAY_NAME)
                val sizeIndex = cursor.getColumnIndex(OpenableColumns.SIZE)
                if (nameIndex >= 0) name = cursor.getString(nameIndex).orEmpty()
                if (sizeIndex >= 0 && !cursor.isNull(sizeIndex)) bytes = cursor.getLong(sizeIndex)
            }
        }
        if (name.isBlank()) name = uri.lastPathSegment.orEmpty()
        return SourceDocument(name = name, bytes = bytes?.takeIf { it >= 0 })
    }

    private data class SourceDocument(val name: String, val bytes: Long?)

    companion object {
        const val MODEL_ID = "litert-community/gemma-4-E2B-it-litert-lm"
        const val MODEL_FILE_NAME = "gemma-4-E2B-it.litertlm"

        private const val PREFERENCES = "kavach_gemma_model"
        private const val KEY_MODEL_ID = "model_id"
        private const val KEY_SHA256 = "sha256"
        private const val KEY_BYTES = "bytes"
        private const val KEY_LAST_MODIFIED = "last_modified"
        private const val COPY_BUFFER_BYTES = 1024 * 1024
        private const val PROGRESS_STEP_BYTES = 16L * 1024L * 1024L
        private const val IMPORT_HEADROOM_BYTES = 256L * 1024L * 1024L
        private const val MINIMUM_PLAUSIBLE_MODEL_BYTES = 1_500_000_000L

        fun modelFile(context: Context): File = File(modelDirectory(context), MODEL_FILE_NAME)

        fun readyModel(context: Context): GemmaModelStatus.Ready? {
            val file = modelFile(context)
            if (!file.isFile) return null
            val preferences = preferences(context)
            val modelId = preferences.getString(KEY_MODEL_ID, null) ?: return null
            val sha256 = preferences.getString(KEY_SHA256, null)?.takeIf { it.length == 64 } ?: return null
            val bytes = preferences.getLong(KEY_BYTES, -1L)
            val modified = preferences.getLong(KEY_LAST_MODIFIED, -1L)
            if (
                modelId != MODEL_ID ||
                bytes < MINIMUM_PLAUSIBLE_MODEL_BYTES ||
                file.length() != bytes ||
                file.lastModified() != modified
            ) {
                return null
            }
            return GemmaModelStatus.Ready(MODEL_ID, file, bytes, sha256)
        }

        private fun modelDirectory(context: Context) = File(context.filesDir, "models")

        private fun preferences(context: Context) =
            context.getSharedPreferences(PREFERENCES, Context.MODE_PRIVATE)
    }
}

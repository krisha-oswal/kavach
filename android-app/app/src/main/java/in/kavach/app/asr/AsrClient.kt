package `in`.kavach.app.asr

import org.json.JSONObject
import java.net.HttpURLConnection
import java.net.URL
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors

data class TranscriptResult(
    val text: String,
    val language: String?,
    val durationSeconds: Double,
)

class AsrClient(
    baseUrl: String,
    private val executor: ExecutorService = Executors.newSingleThreadExecutor(),
) {
    private val endpoint = "${baseUrl.trimEnd('/')}/v1/transcribe"

    fun transcribe(
        pcmSamples: ShortArray,
        onResult: (TranscriptResult) -> Unit,
        onError: (String) -> Unit,
    ) {
        val wav = WavEncoder.pcm16Mono(pcmSamples)
        executor.execute {
            try {
                val connection = URL(endpoint).openConnection() as HttpURLConnection
                try {
                    connection.requestMethod = "POST"
                    connection.connectTimeout = 5_000
                    connection.readTimeout = 90_000
                    connection.doOutput = true
                    connection.setFixedLengthStreamingMode(wav.size)
                    connection.setRequestProperty("Content-Type", "audio/wav")
                    connection.outputStream.use { it.write(wav) }

                    val responseCode = connection.responseCode
                    val responseText = (if (responseCode in 200..299) {
                        connection.inputStream
                    } else {
                        connection.errorStream
                    }).bufferedReader().use { it.readText() }

                    if (responseCode !in 200..299) {
                        onError("ASR backend returned HTTP $responseCode")
                        return@execute
                    }

                    val json = JSONObject(responseText)
                    val text = json.optString("transcript").trim()
                    if (text.isNotEmpty()) {
                        onResult(
                            TranscriptResult(
                                text = text,
                                language = json.optString("language").takeIf(String::isNotBlank),
                                durationSeconds = json.optDouble("duration_seconds", 0.0),
                            ),
                        )
                    }
                } finally {
                    connection.disconnect()
                }
            } catch (error: Exception) {
                onError(error.message ?: "Could not reach the local ASR backend.")
            }
        }
    }

    fun close() {
        executor.shutdownNow()
    }
}


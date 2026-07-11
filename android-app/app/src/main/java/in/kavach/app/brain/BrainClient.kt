package `in`.kavach.app.brain

import `in`.kavach.app.domain.ScamStation
import `in`.kavach.app.domain.Signal
import `in`.kavach.app.domain.SignalSource
import org.json.JSONObject
import java.net.HttpURLConnection
import java.net.URL
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors

/** Serializes brain requests so call-state confirmations preserve transcript order. */
class BrainClient(
    baseUrl: String,
    private val executor: ExecutorService = Executors.newSingleThreadExecutor(),
) {
    private val endpoint = "${baseUrl.trimEnd('/')}/v1/analyze"

    fun analyze(
        transcript: String,
        preliminary: Signal?,
        onResult: (Signal?) -> Unit,
    ) {
        executor.execute {
            if (preliminary == null) {
                onResult(null)
                return@execute
            }

            val confirmed = runCatching { requestModel(transcript) }.getOrNull()
            onResult(confirmed ?: preliminary)
        }
    }

    fun close() {
        executor.shutdownNow()
    }

    private fun requestModel(transcript: String): Signal? {
        val body = JSONObject().put("transcript", transcript).toString().encodeToByteArray()
        val connection = URL(endpoint).openConnection() as HttpURLConnection
        return try {
            connection.requestMethod = "POST"
            connection.connectTimeout = 5_000
            connection.readTimeout = 60_000
            connection.doOutput = true
            connection.setFixedLengthStreamingMode(body.size)
            connection.setRequestProperty("Content-Type", "application/json")
            connection.outputStream.use { it.write(body) }

            if (connection.responseCode !in 200..299) return null
            val response = connection.inputStream.bufferedReader().use { it.readText() }
            val signal = JSONObject(response).optJSONObject("signal") ?: return null
            Signal(
                script = signal.getString("script"),
                station = ScamStation.valueOf(signal.getString("station").uppercase()),
                confidence = signal.getDouble("confidence"),
                quote = signal.getString("quote"),
                name = signal.getString("name"),
                counter = signal.getString("counter"),
                source = when (signal.optString("source")) {
                    "model" -> SignalSource.MODEL
                    "online" -> SignalSource.ONLINE
                    else -> SignalSource.TRANSCRIPT
                },
                tactic = signal.optString("tactic"),
                explanation = signal.optString("explanation"),
            )
        } finally {
            connection.disconnect()
        }
    }
}

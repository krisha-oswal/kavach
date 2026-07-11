package `in`.kavach.app.asr

import `in`.kavach.app.domain.ScamStation
import `in`.kavach.app.domain.Signal
import `in`.kavach.app.domain.SignalSource
import org.json.JSONArray
import org.json.JSONObject
import java.net.URI

sealed interface LiveServerMessage {
    data class Transcript(
        val text: String,
        val isFinal: Boolean,
        val language: String? = null,
    ) : LiveServerMessage

    data class SignalEvent(
        val signal: LiveSignal,
        val state: String? = null,
        val trust: Double? = null,
        val reached: List<String> = emptyList(),
    ) : LiveServerMessage

    data class State(
        val state: String,
        val message: String? = null,
        val trust: Double? = null,
        val reached: List<String> = emptyList(),
    ) : LiveServerMessage

    data class Intervention(
        val text: String,
        val action: String,
        val severity: String? = null,
    ) : LiveServerMessage

    data class Interruption(val interrupted: Boolean) : LiveServerMessage

    data class Mode(
        val mode: String,
        val model: String? = null,
    ) : LiveServerMessage

    data class Error(
        val message: String,
        val recoverable: Boolean,
        val code: String? = null,
    ) : LiveServerMessage

    data class Unknown(val type: String) : LiveServerMessage
}

data class LiveSignal(
    val script: String = "",
    val name: String = "",
    val station: String = "",
    val confidence: Double = 0.0,
    val quote: String = "",
    val counter: String = "",
    val tactic: String = "",
    val explanation: String = "",
    val mode: String = "",
) {
    /** Converts a wire signal to the app's model without trusting malformed enum/value input. */
    fun toDomainSignal(fallbackTranscript: String = ""): Signal? {
        val parsedStation = when (station.normalizedToken()) {
            "HOOK" -> ScamStation.HOOK
            "AUTHORITY" -> ScamStation.AUTHORITY
            "ISOLATION" -> ScamStation.ISOLATION
            "URGENCY" -> ScamStation.URGENCY
            "EXTRACTION", "PAYMENT", "MONEY_EXTRACTION" -> ScamStation.EXTRACTION
            else -> return null
        }
        val evidence = quote.trim().ifEmpty { fallbackTranscript.trim() }
        if (evidence.isEmpty()) return null

        val source = when (mode.normalizedToken()) {
            "GEMINI_LIVE", "GEMINI", "ONLINE" -> SignalSource.ONLINE
            "GEMMA_LOCAL", "GEMMA", "MODEL" -> SignalSource.MODEL
            else -> SignalSource.TRANSCRIPT
        }
        return Signal(
            script = script.trim().ifEmpty { "live_guardian" },
            station = parsedStation,
            confidence = confidence.takeIf(Double::isFinite)?.coerceIn(0.0, 1.0) ?: 0.0,
            quote = evidence,
            name = name.trim().ifEmpty { "Suspicious manipulation" },
            counter = counter.trim().ifEmpty {
                "Pause the call and verify independently before taking any action."
            },
            source = source,
            tactic = tactic.trim(),
            explanation = explanation.trim(),
        )
    }
}

object LiveProtocol {
    const val INPUT_SAMPLE_RATE = 16_000
    const val OUTPUT_SAMPLE_RATE = 24_000
    const val START_MESSAGE =
        "{\"type\":\"start\",\"sample_rate\":16000,\"language\":\"auto\"}"

    fun webSocketUrl(baseUrl: String): String {
        val raw = baseUrl.trim().trimEnd('/')
        require(raw.isNotEmpty()) { "ASR base URL must not be blank" }
        val withScheme = if (SCHEME_PATTERN.containsMatchIn(raw)) raw else "http://$raw"
        val parsed = URI(withScheme)
        val socketScheme = when (parsed.scheme?.lowercase()) {
            "http", "ws" -> "ws"
            "https", "wss" -> "wss"
            else -> throw IllegalArgumentException("Unsupported ASR URL scheme: ${parsed.scheme}")
        }
        require(!parsed.host.isNullOrBlank()) { "ASR base URL must contain a host" }
        val basePath = parsed.rawPath.orEmpty().trimEnd('/')
        val livePath = if (basePath.isEmpty()) "/v1/live" else "$basePath/v1/live"
        return URI(
            socketScheme,
            parsed.rawUserInfo,
            parsed.host,
            parsed.port,
            livePath,
            null,
            null,
        ).toASCIIString()
    }

    fun pcm16LittleEndian(samples: ShortArray): ByteArray {
        val bytes = ByteArray(samples.size * Short.SIZE_BYTES)
        samples.forEachIndexed { index, sample ->
            val value = sample.toInt()
            bytes[index * 2] = (value and 0xff).toByte()
            bytes[(index * 2) + 1] = ((value ushr 8) and 0xff).toByte()
        }
        return bytes
    }

    fun parse(text: String): LiveServerMessage {
        val root = JSONObject(text)
        val type = root.firstString("type")?.lowercase()
            ?: throw IllegalArgumentException("Live message is missing type")
        val data = root.optJSONObject("data") ?: root

        return when (type) {
            "transcript" -> LiveServerMessage.Transcript(
                text = data.firstString("text", "transcript", "delta").orEmpty(),
                isFinal = data.firstBoolean("final", "is_final") ?: true,
                language = data.firstString("language"),
            )

            "signal" -> {
                val payload = root.optJSONObject("signal")
                    ?: data.optJSONObject("signal")
                    ?: data
                LiveServerMessage.SignalEvent(
                    signal = payload.toLiveSignal(),
                    state = root.firstString("state") ?: data.firstString("state"),
                    trust = root.firstDouble("trust") ?: data.firstDouble("trust"),
                    reached = (root.optJSONArray("reached") ?: data.optJSONArray("reached")).strings(),
                )
            }

            "state" -> LiveServerMessage.State(
                state = data.firstString("state", "risk", "stage").orEmpty(),
                message = data.firstString("message", "detail"),
                trust = data.firstDouble("trust"),
                reached = data.optJSONArray("reached").strings(),
            )

            "intervention" -> LiveServerMessage.Intervention(
                text = data.firstString("text", "message", "counter").orEmpty(),
                action = data.firstString("action").orEmpty().lowercase(),
                severity = data.firstString("severity"),
            )

            "interruption" -> LiveServerMessage.Interruption(
                interrupted = data.firstBoolean("interrupted") ?: true,
            )

            "mode" -> LiveServerMessage.Mode(
                mode = data.firstString("mode").orEmpty(),
                model = data.firstString("model"),
            )

            "error" -> LiveServerMessage.Error(
                message = data.firstString("message", "detail", "error")
                    ?: "The live companion reported an error.",
                recoverable = data.firstBoolean("recoverable") ?: true,
                code = data.firstString("code"),
            )

            else -> LiveServerMessage.Unknown(type)
        }
    }

    private fun JSONObject.toLiveSignal() = LiveSignal(
        script = firstString("script").orEmpty(),
        name = firstString("name").orEmpty(),
        station = firstString("station").orEmpty(),
        confidence = firstDouble("confidence") ?: 0.0,
        quote = firstString("quote", "text").orEmpty(),
        counter = firstString("counter").orEmpty(),
        tactic = firstString("tactic").orEmpty(),
        explanation = firstString("explanation").orEmpty(),
        mode = firstString("mode", "source").orEmpty(),
    )

    private val SCHEME_PATTERN = Regex("^[a-zA-Z][a-zA-Z0-9+.-]*://")
}

private fun JSONObject.firstString(vararg keys: String): String? {
    for (key in keys) {
        if (!has(key) || isNull(key)) continue
        val value = optString(key).trim()
        if (value.isNotEmpty() && value != "null") return value
    }
    return null
}

private fun JSONObject.firstBoolean(vararg keys: String): Boolean? {
    for (key in keys) {
        if (!has(key) || isNull(key)) continue
        return when (val value = opt(key)) {
            is Boolean -> value
            is Number -> value.toInt() != 0
            is String -> when (value.trim().lowercase()) {
                "true", "1", "yes" -> true
                "false", "0", "no" -> false
                else -> null
            }
            else -> null
        }
    }
    return null
}

private fun JSONObject.firstDouble(vararg keys: String): Double? {
    for (key in keys) {
        if (!has(key) || isNull(key)) continue
        val value = when (val raw = opt(key)) {
            is Number -> raw.toDouble()
            is String -> raw.toDoubleOrNull()
            else -> null
        }
        if (value != null && value.isFinite()) return value
    }
    return null
}

private fun JSONArray?.strings(): List<String> {
    if (this == null) return emptyList()
    return buildList {
        for (index in 0 until length()) {
            optString(index).trim().takeIf(String::isNotEmpty)?.let(::add)
        }
    }
}

private fun String.normalizedToken(): String =
    trim().uppercase().replace(Regex("[^A-Z0-9]+"), "_").trim('_')

package `in`.kavach.app.domain

/** A model-independent observation consumed by the call risk state machine. */
data class Signal(
    val script: String,
    val station: ScamStation,
    val confidence: Double,
    val quote: String,
    val name: String,
    val counter: String,
    val source: SignalSource = SignalSource.TRANSCRIPT,
) {
    init {
        require(confidence in 0.0..1.0) { "confidence must be between 0 and 1" }
        require(quote.isNotBlank()) { "quote must not be blank" }
    }
}

enum class SignalSource {
    TRANSCRIPT,
    VISUAL,
    MODEL,
    ONLINE,
}

enum class ScamStation {
    HOOK,
    AUTHORITY,
    ISOLATION,
    URGENCY,
}

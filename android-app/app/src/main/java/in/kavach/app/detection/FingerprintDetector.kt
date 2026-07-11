package `in`.kavach.app.detection

import `in`.kavach.app.domain.ScamStation
import `in`.kavach.app.domain.Signal

data class FingerprintRule(
    val script: String,
    val name: String,
    val station: ScamStation,
    val keywords: List<String>,
    val counter: String,
)

/** Cheap first-tier matching. An LLM should only run when this tier returns a signal. */
class FingerprintDetector(
    private val rules: List<FingerprintRule> = DefaultFingerprintRules.all,
) {
    fun analyze(transcript: String): Signal? {
        val normalized = transcript.lowercase().replace(Regex("[^a-z0-9]+"), " ").trim()
        if (normalized.isBlank()) return null

        val match = rules
            .map { rule -> rule to rule.keywords.filter { normalize(it) in normalized } }
            .filter { (_, keywords) -> keywords.isNotEmpty() }
            .maxWithOrNull(
                compareBy<Pair<FingerprintRule, List<String>>> { it.second.size }
                    .thenBy { longestMatch(it.second) },
            ) ?: return null

        val (rule, keywords) = match
        val confidence = (0.50 + ((keywords.size - 1) * 0.15)).coerceAtMost(0.90)
        return Signal(
            script = rule.script,
            station = rule.station,
            confidence = confidence,
            quote = transcript.trim(),
            name = rule.name,
            counter = rule.counter,
        )
    }

    private fun normalize(value: String): String =
        value.lowercase().replace(Regex("[^a-z0-9]+"), " ").trim()

    private companion object {
        fun longestMatch(values: List<String>): Int = values.maxOfOrNull(String::length) ?: 0
    }
}

object DefaultFingerprintRules {
    val all: List<FingerprintRule> = listOf(
        rule(
            "digital_arrest", "Digital arrest", ScamStation.HOOK,
            "Verify independently using an official published number.",
            "illegal parcel", "suspicious package", "mobile number linked", "aadhaar linked",
        ),
        rule(
            "digital_arrest", "Digital arrest", ScamStation.AUTHORITY,
            "Real authorities do not conduct arrests or demand payment over a call.",
            "cbi", "cyber crime", "police department", "enforcement directorate",
            "supreme court warrant",
        ),
        rule(
            "digital_arrest", "Digital arrest", ScamStation.ISOLATION,
            "End the call and speak with a trusted person immediately.",
            "do not disconnect", "do not tell anyone", "stay on the call",
            "move to a private room", "digital arrest",
        ),
        rule(
            "digital_arrest", "Digital arrest", ScamStation.URGENCY,
            "Do not transfer money; pause and verify through official channels.",
            "transfer immediately", "pay now", "within one hour", "account will be frozen",
            "arrest warrant",
        ),
        rule(
            "banking_otp", "Banking OTP theft", ScamStation.HOOK,
            "Open the bank's official app or call the number printed on your card.",
            "kyc expired", "suspicious transaction", "card blocked",
        ),
        rule(
            "banking_otp", "Banking OTP theft", ScamStation.AUTHORITY,
            "Bank staff will never ask for an OTP, PIN, or password.",
            "bank security team", "rbi officer", "fraud department",
        ),
        rule(
            "banking_otp", "Banking OTP theft", ScamStation.ISOLATION,
            "Never install remote-access software at a caller's request.",
            "install this app", "screen sharing", "remote access", "don t visit the branch",
        ),
        rule(
            "banking_otp", "Banking OTP theft", ScamStation.URGENCY,
            "Stop the call and contact the bank independently.",
            "share the otp", "tell me the pin", "account blocked today", "verify immediately",
        ),
    )

    private fun rule(
        script: String,
        name: String,
        station: ScamStation,
        counter: String,
        vararg keywords: String,
    ) = FingerprintRule(script, name, station, keywords.toList(), counter)
}


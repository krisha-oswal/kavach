package `in`.kavach.app.status

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import androidx.core.content.ContextCompat
import `in`.kavach.app.domain.CallRisk
import `in`.kavach.app.domain.CallRiskSnapshot

data class GuardianStatus(
    val active: Boolean = false,
    val risk: CallRisk = CallRisk.BENIGN,
    val transcript: String = "",
    val station: String = "",
    val source: String = "",
    val counter: String = "",
    val confirmations: Int = 0,
    val callState: String = "IDLE",
    val mode: String = "",
    val agentPhase: String = "",
    val agentHits: Int = 0,
    val selfChecked: Boolean = false,
    val humanReview: Boolean = false,
    val message: String = "Protection is off.",
)

object GuardianStatusBroadcast {
    private const val ACTION = "in.kavach.app.action.GUARDIAN_STATUS"
    private const val EXTRA_ACTIVE = "active"
    private const val EXTRA_RISK = "risk"
    private const val EXTRA_TRANSCRIPT = "transcript"
    private const val EXTRA_STATION = "station"
    private const val EXTRA_SOURCE = "source"
    private const val EXTRA_COUNTER = "counter"
    private const val EXTRA_CONFIRMATIONS = "confirmations"
    private const val EXTRA_CALL_STATE = "call_state"
    private const val EXTRA_MODE = "mode"
    private const val EXTRA_AGENT_PHASE = "agent_phase"
    private const val EXTRA_AGENT_HITS = "agent_hits"
    private const val EXTRA_SELF_CHECKED = "self_checked"
    private const val EXTRA_HUMAN_REVIEW = "human_review"
    private const val EXTRA_MESSAGE = "message"

    fun publish(
        context: Context,
        active: Boolean,
        snapshot: CallRiskSnapshot? = null,
        callState: String,
        message: String,
        transcript: String = snapshot?.signal?.quote.orEmpty(),
        mode: String = "",
        agentPhase: String = "",
        agentHits: Int = 0,
        selfChecked: Boolean = false,
        humanReview: Boolean = false,
    ) {
        context.sendBroadcast(
            Intent(ACTION)
                .setPackage(context.packageName)
                .putExtra(EXTRA_ACTIVE, active)
                .putExtra(EXTRA_RISK, snapshot?.risk?.name ?: CallRisk.BENIGN.name)
                .putExtra(EXTRA_TRANSCRIPT, transcript)
                .putExtra(EXTRA_STATION, snapshot?.signal?.station?.name.orEmpty())
                .putExtra(EXTRA_SOURCE, snapshot?.signal?.source?.name.orEmpty())
                .putExtra(EXTRA_COUNTER, snapshot?.signal?.counter.orEmpty())
                .putExtra(EXTRA_CONFIRMATIONS, snapshot?.consecutiveCriticalConfirmations ?: 0)
                .putExtra(EXTRA_CALL_STATE, callState)
                .putExtra(EXTRA_MODE, mode)
                .putExtra(EXTRA_AGENT_PHASE, agentPhase)
                .putExtra(EXTRA_AGENT_HITS, agentHits)
                .putExtra(EXTRA_SELF_CHECKED, selfChecked)
                .putExtra(EXTRA_HUMAN_REVIEW, humanReview)
                .putExtra(EXTRA_MESSAGE, message),
        )
    }

    fun register(context: Context, onStatus: (GuardianStatus) -> Unit): BroadcastReceiver {
        val receiver = object : BroadcastReceiver() {
            override fun onReceive(context: Context?, intent: Intent?) {
                if (intent?.action != ACTION) return
                onStatus(intent.toStatus())
            }
        }
        ContextCompat.registerReceiver(
            context,
            receiver,
            IntentFilter(ACTION),
            ContextCompat.RECEIVER_NOT_EXPORTED,
        )
        return receiver
    }

    private fun Intent.toStatus() = GuardianStatus(
        active = getBooleanExtra(EXTRA_ACTIVE, false),
        risk = runCatching {
            CallRisk.valueOf(getStringExtra(EXTRA_RISK) ?: CallRisk.BENIGN.name)
        }.getOrDefault(CallRisk.BENIGN),
        transcript = getStringExtra(EXTRA_TRANSCRIPT).orEmpty(),
        station = getStringExtra(EXTRA_STATION).orEmpty(),
        source = getStringExtra(EXTRA_SOURCE).orEmpty(),
        counter = getStringExtra(EXTRA_COUNTER).orEmpty(),
        confirmations = getIntExtra(EXTRA_CONFIRMATIONS, 0),
        callState = getStringExtra(EXTRA_CALL_STATE).orEmpty(),
        mode = getStringExtra(EXTRA_MODE).orEmpty(),
        agentPhase = getStringExtra(EXTRA_AGENT_PHASE).orEmpty(),
        agentHits = getIntExtra(EXTRA_AGENT_HITS, 0),
        selfChecked = getBooleanExtra(EXTRA_SELF_CHECKED, false),
        humanReview = getBooleanExtra(EXTRA_HUMAN_REVIEW, false),
        message = getStringExtra(EXTRA_MESSAGE).orEmpty(),
    )
}

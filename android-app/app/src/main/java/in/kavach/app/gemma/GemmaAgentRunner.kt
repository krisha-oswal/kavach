package `in`.kavach.app.gemma

import android.content.Context
import java.io.Closeable
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger

enum class GemmaRuntimeState {
    NOT_INSTALLED,
    INITIALIZING,
    READY,
    ANALYZING,
    UNAVAILABLE,
    CLOSED,
}

data class GemmaRuntimeStatus(
    val state: GemmaRuntimeState,
    val detail: String,
)

/** Serializes multi-second local inference while keeping AudioRecord and the service responsive. */
class GemmaAgentRunner(
    context: Context,
    private val onStatus: (GemmaRuntimeStatus) -> Unit,
    backendFactory: (Context) -> LocalInferenceBackend = ::LiteRtGemmaBackend,
) : Closeable {
    private val appContext = context.applicationContext
    private val backend = backendFactory(appContext)
    private val agent = GemmaSafetyAgent(backend)
    private val executor = Executors.newSingleThreadExecutor { runnable ->
        Thread(runnable, "kavach-gemma4-agent").apply { isDaemon = true }
    }
    private val closed = AtomicBoolean(false)
    private val callGeneration = AtomicInteger(1)

    @Volatile
    private var runtimeState = GemmaRuntimeState.NOT_INSTALLED

    val isReady: Boolean
        get() = runtimeState == GemmaRuntimeState.READY ||
            runtimeState == GemmaRuntimeState.ANALYZING

    fun prepare() {
        if (closed.get()) return
        val installed = GemmaModelManager.readyModel(appContext)
        if (installed == null) {
            transition(
                GemmaRuntimeState.NOT_INSTALLED,
                "Gemma 4 E2B is not imported; offline rules remain available.",
            )
            return
        }
        if (runtimeState == GemmaRuntimeState.INITIALIZING || isReady) return
        transition(
            GemmaRuntimeState.INITIALIZING,
            "Loading Gemma 4 E2B on-device (${installed.sha256.take(12)}…).",
        )
        executor.execute {
            try {
                agent.initialize()
                val acceleration = (backend as? LiteRtGemmaBackend)?.acceleration ?: "device"
                transition(
                    GemmaRuntimeState.READY,
                    "Gemma 4 E2B ready fully offline on $acceleration.",
                )
            } catch (error: Throwable) {
                transition(
                    GemmaRuntimeState.UNAVAILABLE,
                    "Gemma 4 could not initialize on this hardware: " +
                        (error.message ?: error::class.java.simpleName),
                )
            }
        }
    }

    /** Returns false immediately when the service should continue to deterministic/HTTP fallback. */
    fun analyze(
        pcmSamples: ShortArray?,
        transcript: String? = null,
        onResult: (Result<LocalAgentDecision>) -> Unit,
    ): Boolean {
        if (closed.get() || !isReady) return false
        val generation = callGeneration.get()
        executor.execute {
            transition(GemmaRuntimeState.ANALYZING, "Gemma 4 is analyzing this local call window…")
            val result = runCatching { agent.analyze(pcmSamples, transcript) }
            val backendStillReady = backend.isReady
            transition(
                if (result.isSuccess || backendStillReady) {
                    GemmaRuntimeState.READY
                } else {
                    GemmaRuntimeState.UNAVAILABLE
                },
                when {
                    result.isSuccess -> "Gemma 4 E2B ready for the next offline window."
                    backendStillReady -> "Gemma 4 audio analysis failed; transcript retry remains available."
                    else -> "Gemma 4 local inference failed: " +
                        (result.exceptionOrNull()?.message ?: "unknown error")
                },
            )
            if (!closed.get() && generation == callGeneration.get()) onResult(result)
        }
        return true
    }

    fun resetCall() {
        if (closed.get()) return
        callGeneration.incrementAndGet()
        executor.execute { agent.resetCall() }
    }

    override fun close() {
        if (!closed.compareAndSet(false, true)) return
        callGeneration.incrementAndGet()
        runtimeState = GemmaRuntimeState.CLOSED
        executor.execute { agent.close() }
        executor.shutdown()
        onStatus(GemmaRuntimeStatus(GemmaRuntimeState.CLOSED, "Gemma 4 local agent closed."))
    }

    private fun transition(state: GemmaRuntimeState, detail: String) {
        if (closed.get() && state != GemmaRuntimeState.CLOSED) return
        runtimeState = state
        onStatus(GemmaRuntimeStatus(state, detail))
    }
}

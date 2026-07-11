package `in`.kavach.app.gemma

import android.content.Context
import com.google.ai.edge.litertlm.Backend
import com.google.ai.edge.litertlm.Content
import com.google.ai.edge.litertlm.Contents
import com.google.ai.edge.litertlm.Conversation
import com.google.ai.edge.litertlm.ConversationConfig
import com.google.ai.edge.litertlm.Engine
import com.google.ai.edge.litertlm.EngineConfig
import com.google.ai.edge.litertlm.ExperimentalApi
import com.google.ai.edge.litertlm.ExperimentalFlags
import com.google.ai.edge.litertlm.OpenApiTool
import com.google.ai.edge.litertlm.SamplerConfig
import com.google.ai.edge.litertlm.tool
import com.google.gson.Gson
import org.json.JSONObject

/** Official LiteRT-LM 0.14+ adapter for the imported Gemma 4 E2B `.litertlm` package. */
class LiteRtGemmaBackend(context: Context) : LocalInferenceBackend {
    private val appContext = context.applicationContext
    private val gson = Gson()
    private var engine: Engine? = null
    private var conversation: Conversation? = null

    @Volatile
    override var isReady: Boolean = false
        private set

    @Volatile
    var acceleration: String = "not initialized"
        private set

    @Synchronized
    @OptIn(ExperimentalApi::class)
    override fun initialize() {
        if (isReady) return
        val model = requireNotNull(GemmaModelManager.readyModel(appContext)) {
            "Import and fingerprint ${GemmaModelManager.MODEL_ID} before starting local inference."
        }

        // Current Gemma 4 packages support MTP speculative decoding; LiteRT-LM recommends it
        // for lower latency, while preserving identical tool-validation policy above the model.
        ExperimentalFlags.enableSpeculativeDecoding = true
        val initialized = runCatching { initializeEngine(model.file.path, Backend.GPU(), "GPU + MTP") }
            .recoverCatching { initializeEngine(model.file.path, Backend.CPU(), "CPU + MTP") }
            .getOrThrow()
        engine = initialized.first
        acceleration = initialized.second
        conversation = createConversation(initialized.first)
        isReady = true
    }

    @Synchronized
    override fun infer(request: LocalInferenceRequest): LocalModelResponse {
        check(isReady) { "Gemma 4 E2B is not initialized." }
        val activeConversation = requireNotNull(conversation)
        return try {
            send(activeConversation, request, includeAudio = request.audioWav != null)
        } catch (audioError: Exception) {
            val transcript = request.transcript?.takeIf(String::isNotBlank) ?: throw audioError
            // LiteRT-LM 0.14 exposes AudioBytes for Gemma 4. If a device/audio delegate rejects
            // it, preserve the on-device decision path with the supplied local transcript.
            conversation?.close()
            conversation = createConversation(requireNotNull(engine))
            send(
                requireNotNull(conversation),
                request.copy(audioWav = null, transcript = transcript),
                includeAudio = false,
            )
        }
    }

    @Synchronized
    override fun resetCall() {
        if (!isReady) return
        conversation?.close()
        conversation = createConversation(requireNotNull(engine))
    }

    @Synchronized
    override fun close() {
        isReady = false
        conversation?.close()
        conversation = null
        engine?.close()
        engine = null
        acceleration = "closed"
    }

    private fun initializeEngine(
        modelPath: String,
        backend: Backend,
        label: String,
    ): Pair<Engine, String> {
        val candidate = Engine(
            EngineConfig(
                modelPath = modelPath,
                backend = backend,
                audioBackend = Backend.CPU(),
                maxNumTokens = MAX_CONTEXT_TOKENS,
                cacheDir = appContext.cacheDir.path,
            ),
        )
        return try {
            candidate.initialize()
            candidate to label
        } catch (error: Exception) {
            candidate.close()
            throw error
        }
    }

    private fun createConversation(engine: Engine): Conversation = engine.createConversation(
        ConversationConfig(
            systemInstruction = Contents.of(SYSTEM_INSTRUCTION),
            tools = SAFETY_TOOLS.map { schema -> tool(SchemaOnlyTool(schema)) },
            samplerConfig = SamplerConfig(
                topK = 10,
                topP = 0.90,
                temperature = 0.10,
                seed = 7,
            ),
            automaticToolCalling = false,
        ),
    )

    private fun send(
        conversation: Conversation,
        request: LocalInferenceRequest,
        includeAudio: Boolean,
    ): LocalModelResponse {
        val content = buildList<Content> {
            if (includeAudio) request.audioWav?.let { add(Content.AudioBytes(it)) }
            add(Content.Text(request.prompt))
        }
        val response = conversation.sendMessage(
            Contents.of(content),
            extraContext = mapOf("enable_thinking" to request.enableThinking),
        )
        val text = response.contents.contents
            .filterIsInstance<Content.Text>()
            .joinToString(separator = "") { it.text }
            .trim()
        val nativeCalls = response.toolCalls.map { call ->
            LocalToolCall(call.name, gson.toJson(call.arguments))
        }
        return LocalModelResponse(
            toolCalls = nativeCalls.ifEmpty { strictTextToolCall(text)?.let(::listOf).orEmpty() },
            text = text,
        )
    }

    /** Compatibility for models that serialize a tool proposal as exact JSON text. */
    private fun strictTextToolCall(text: String): LocalToolCall? {
        val trimmed = text.trim()
        if (!trimmed.startsWith('{') || !trimmed.endsWith('}')) return null
        val json = runCatching { JSONObject(trimmed) }.getOrNull() ?: return null
        if (json.keys().asSequence().toSet() != setOf("tool", "arguments")) return null
        val name = json.optString("tool").trim().takeIf(String::isNotEmpty) ?: return null
        val arguments = json.optJSONObject("arguments") ?: return null
        return LocalToolCall(name, arguments.toString())
    }

    private class SchemaOnlyTool(
        private val schema: String,
    ) : OpenApiTool {
        override fun getToolDescriptionJsonString(): String = schema

        override fun execute(paramsJsonString: String): String =
            """{"accepted":false,"reason":"Kavach validates and executes tools manually"}"""
    }

    private companion object {
        const val MAX_CONTEXT_TOKENS = 4_096
        const val SYSTEM_INSTRUCTION = """
            You are Kavach's offline Gemma 4 safety analyst for opted-in phone-microphone audio.
            Detect manipulation, not accents or identity. Support English, Hindi, and Hinglish.
            Work as sense, decide, act, check. Quote only evidence actually present in this window.
            Use exactly one registered tool per turn. Never claim to call police, banks, or family.
            Never execute an action yourself. When evidence is incomplete or ambiguous, call
            request_human_review. A safety intervention requires two distinct corroborating hits;
            the host application enforces that rule and validates every argument.
        """

        val SAFETY_TOOLS = listOf(
            """
            {
              "name":"record_scam_signal",
              "description":"Record one manipulation signal supported by a verbatim audio-window quote.",
              "parameters":{
                "type":"object",
                "additionalProperties":false,
                "properties":{
                  "stage":{"type":"string","enum":["HOOK","AUTHORITY","ISOLATION","URGENCY","EXTRACTION"]},
                  "tactic":{"type":"string"},
                  "evidence":{"type":"string"},
                  "confidence":{"type":"number","minimum":0,"maximum":1}
                },
                "required":["stage","tactic","evidence","confidence"]
              }
            }
            """.trimIndent(),
            """
            {
              "name":"record_no_signal",
              "description":"Record that this window contains no supported scam-manipulation signal.",
              "parameters":{
                "type":"object",
                "additionalProperties":false,
                "properties":{"reason":{"type":"string"}},
                "required":["reason"]
              }
            }
            """.trimIndent(),
            """
            {
              "name":"request_safety_intervention",
              "description":"Propose a reviewed warning only when prior state already has two corroborating hits.",
              "parameters":{
                "type":"object",
                "additionalProperties":false,
                "properties":{
                  "reason":{"type":"string"},
                  "severity":{"type":"string","enum":["elevated","critical"]}
                },
                "required":["reason","severity"]
              }
            }
            """.trimIndent(),
            """
            {
              "name":"request_human_review",
              "description":"Defer when evidence, intent, transcription, or confidence is ambiguous.",
              "parameters":{
                "type":"object",
                "additionalProperties":false,
                "properties":{"reason":{"type":"string"}},
                "required":["reason"]
              }
            }
            """.trimIndent(),
        )
    }
}

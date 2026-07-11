package `in`.kavach.app.asr

import `in`.kavach.app.domain.ScamStation
import `in`.kavach.app.domain.SignalSource
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class LiveProtocolTest {
    @Test
    fun buildsLiveEndpointFromHttpHttpsAndBareLocalAddress() {
        assertEquals(
            "ws://10.0.2.2:8000/v1/live",
            LiveProtocol.webSocketUrl("http://10.0.2.2:8000/"),
        )
        assertEquals(
            "wss://guardian.example/api/v1/live",
            LiveProtocol.webSocketUrl("https://guardian.example/api"),
        )
        assertEquals(
            "ws://192.168.1.20:8000/v1/live",
            LiveProtocol.webSocketUrl("192.168.1.20:8000"),
        )
    }

    @Test
    fun startMessageDeclaresExactCaptureFormat() {
        val start = JSONObject(LiveProtocol.START_MESSAGE)

        assertEquals("start", start.getString("type"))
        assertEquals(16_000, start.getInt("sample_rate"))
        assertEquals("auto", start.getString("language"))
    }

    @Test
    fun encodesSignedPcm16LittleEndian() {
        val bytes = LiveProtocol.pcm16LittleEndian(shortArrayOf(0x1234, -2))

        assertEquals(listOf(0x34, 0x12, 0xfe, 0xff), bytes.map { it.toInt() and 0xff })
    }

    @Test
    fun parsesFinalTranscriptAndMode() {
        val transcript = LiveProtocol.parse(
            """{"type":"transcript","text":"Do not disconnect","final":true}""",
        ) as LiveServerMessage.Transcript
        val mode = LiveProtocol.parse(
            """{"type":"mode","mode":"gemma_local","model":"gemma-4-E2B-it"}""",
        ) as LiveServerMessage.Mode

        assertEquals("Do not disconnect", transcript.text)
        assertTrue(transcript.isFinal)
        assertEquals("gemma_local", mode.mode)
        assertEquals("gemma-4-E2B-it", mode.model)
    }

    @Test
    fun parsesSignalEnvelopeAndMapsGemmaExtractionSignal() {
        val event = LiveProtocol.parse(
            """
            {
              "type":"signal",
              "signal":{
                "script":"digital_arrest",
                "name":"Payment demand",
                "station":"extraction",
                "confidence":0.94,
                "quote":"Transfer the safe custody fee now",
                "counter":"Do not transfer money.",
                "tactic":"forced payment",
                "explanation":"Authorities do not demand safe-account transfers.",
                "mode":"gemma_local"
              },
              "state":"critical",
              "trust":0.18,
              "reached":["hook","authority","extraction"]
            }
            """.trimIndent(),
        ) as LiveServerMessage.SignalEvent
        val domain = requireNotNull(event.signal.toDomainSignal())

        assertEquals("critical", event.state)
        assertEquals(0.18, event.trust ?: 0.0, 0.0001)
        assertEquals(listOf("hook", "authority", "extraction"), event.reached)
        assertEquals(ScamStation.EXTRACTION, domain.station)
        assertEquals(SignalSource.MODEL, domain.source)
        assertEquals(0.94, domain.confidence, 0.0001)
    }

    @Test
    fun parsesInterventionInterruptionStateAndRecoverability() {
        val intervention = LiveProtocol.parse(
            """{"type":"intervention","text":"Pause and verify.","action":"speak","severity":"high"}""",
        ) as LiveServerMessage.Intervention
        val interruption = LiveProtocol.parse(
            """{"type":"interruption","interrupted":true}""",
        ) as LiveServerMessage.Interruption
        val state = LiveProtocol.parse(
            """{"type":"state","state":"elevated","trust":42,"reached":["hook"]}""",
        ) as LiveServerMessage.State
        val error = LiveProtocol.parse(
            """{"type":"error","message":"Gemini unavailable","recoverable":false}""",
        ) as LiveServerMessage.Error

        assertEquals("speak", intervention.action)
        assertTrue(interruption.interrupted)
        assertEquals("elevated", state.state)
        assertEquals(listOf("hook"), state.reached)
        assertFalse(error.recoverable)
    }
}

package `in`.kavach.app.service

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.os.Build
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import androidx.core.app.NotificationCompat
import androidx.core.app.ServiceCompat
import `in`.kavach.app.BuildConfig
import `in`.kavach.app.MainActivity
import `in`.kavach.app.asr.AsrClient
import `in`.kavach.app.asr.LiveAudioClient
import `in`.kavach.app.asr.LiveServerMessage
import `in`.kavach.app.audio.MicrophoneCapture
import `in`.kavach.app.audio.PcmAudioPlayer
import `in`.kavach.app.brain.BrainClient
import `in`.kavach.app.detection.CallRiskMachine
import `in`.kavach.app.detection.FingerprintDetector
import `in`.kavach.app.domain.CallRisk
import `in`.kavach.app.domain.CallRiskSnapshot
import `in`.kavach.app.domain.Signal
import `in`.kavach.app.gemma.GemmaAgentRunner
import `in`.kavach.app.gemma.GemmaRuntimeState
import `in`.kavach.app.gemma.GemmaRuntimeStatus
import `in`.kavach.app.gemma.LocalAgentDecision
import `in`.kavach.app.intervention.InterventionController
import `in`.kavach.app.status.GuardianStatusBroadcast

class GuardianService : Service() {
    private lateinit var preferences: GuardianPreferences
    private lateinit var callStateMonitor: CallStateMonitor
    private lateinit var microphoneCapture: MicrophoneCapture
    private lateinit var asrClient: AsrClient
    private lateinit var liveAudioClient: LiveAudioClient
    private lateinit var liveAudioPlayer: PcmAudioPlayer
    private lateinit var brainClient: BrainClient
    private lateinit var interventionController: InterventionController
    private lateinit var gemmaAgentRunner: GemmaAgentRunner

    private val fingerprintDetector = FingerprintDetector()
    private val riskMachine = CallRiskMachine()
    private val riskLock = Any()
    private val mainHandler = Handler(Looper.getMainLooper())

    private var callState = ObservedCallState.IDLE
    private var audioStatus = "Starting phone-microphone analysis…"
    private var utteranceCount = 0
    private var latestRisk: CallRiskSnapshot? = null
    private var latestTranscript = ""
    private var liveMode = ""
    private var analysisMode = "Starting"
    private var agentPhase = ""
    private var agentHits = 0
    private var agentSelfChecked = false
    private var agentHumanReview = false
    private var latestGemmaStatus = GemmaRuntimeStatus(
        GemmaRuntimeState.NOT_INSTALLED,
        "Gemma 4 status not checked.",
    )
    private var criticalAlerted = false
    private var spokenIntervention = false
    private var serverAudioAnnounced = false
    private var speechFallback: Runnable? = null

    override fun onCreate() {
        super.onCreate()
        preferences = GuardianPreferences(this)
        asrClient = AsrClient(BuildConfig.ASR_BASE_URL)
        brainClient = BrainClient(BuildConfig.ASR_BASE_URL)
        interventionController = InterventionController(this)
        gemmaAgentRunner = GemmaAgentRunner(
            context = this,
            onStatus = { status -> handleGemmaStatus(status) },
        )
        liveAudioPlayer = PcmAudioPlayer { message ->
            audioStatus = message
            refreshNotification()
            publishStatus(message)
        }
        liveAudioClient = LiveAudioClient(
            baseUrl = BuildConfig.ASR_BASE_URL,
            listener = object : LiveAudioClient.Listener {
                override fun onConnectionChanged(
                    state: LiveAudioClient.ConnectionState,
                    detail: String?,
                ) {
                    handleLiveConnection(state, detail)
                }

                override fun onMessage(message: LiveServerMessage) {
                    handleLiveMessage(message)
                }

                override fun onAudio(pcm16Mono24Khz: ByteArray) {
                    handleLiveAudio(pcm16Mono24Khz)
                }
            },
        )
        createNotificationChannel()

        callStateMonitor = CallStateMonitor(this) { state ->
            if (state == ObservedCallState.IDLE && callState != ObservedCallState.IDLE) {
                resetCallSession()
            }
            callState = state
            refreshNotification()
            publishStatus("Call state changed to ${state.name.lowercase()}.")
        }

        microphoneCapture = MicrophoneCapture(
            context = this,
            onUtterance = { samples ->
                // Gemini Live receives continuous frames. Its outage path is Gemma 4 local
                // audio first, followed by deterministic rules + HTTP ASR compatibility.
                if (!liveAudioClient.isStreaming) handleOfflineUtterance(samples)
            },
            onFrame = { frame -> liveAudioClient.sendPcm(frame) },
            onError = { message ->
                audioStatus = message
                refreshNotification()
                publishStatus(audioStatus)
            },
        )
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (intent?.action == ACTION_STOP) {
            stopGuardian()
            return START_NOT_STICKY
        }

        ServiceCompat.startForeground(
            this,
            NOTIFICATION_ID,
            buildNotification(),
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
                ServiceInfo.FOREGROUND_SERVICE_TYPE_MICROPHONE
            } else {
                0
            },
        )
        preferences.active = true
        callStateMonitor.start()
        gemmaAgentRunner.prepare()
        liveAudioClient.connect()
        if (microphoneCapture.start()) {
            audioStatus = "Phone microphone active; connecting to your configured companion."
            refreshNotification()
        }
        publishStatus(
            "Protection is active. Use speakerphone for a cellular call so the mic can hear both sides.",
        )
        return START_NOT_STICKY
    }

    override fun onDestroy() {
        preferences.active = false
        callStateMonitor.stop()
        microphoneCapture.stop()
        cancelSpeechFallback()
        liveAudioClient.close()
        liveAudioPlayer.close()
        gemmaAgentRunner.close()
        asrClient.close()
        brainClient.close()
        interventionController.close()
        GuardianStatusBroadcast.publish(
            context = this,
            active = false,
            callState = callState.name,
            message = "Protection stopped.",
        )
        super.onDestroy()
    }

    override fun onBind(intent: Intent?): IBinder? = null

    private fun stopGuardian() {
        preferences.active = false
        callStateMonitor.stop()
        microphoneCapture.stop()
        cancelSpeechFallback()
        liveAudioPlayer.interrupt()
        ServiceCompat.stopForeground(this, ServiceCompat.STOP_FOREGROUND_REMOVE)
        stopSelf()
    }

    private fun resetCallSession() {
        synchronized(riskLock) {
            riskMachine.reset()
            latestRisk = null
            latestTranscript = ""
            criticalAlerted = false
            spokenIntervention = false
            agentPhase = ""
            agentHits = 0
            agentSelfChecked = false
            agentHumanReview = false
        }
        cancelSpeechFallback()
        liveAudioPlayer.interrupt()
        gemmaAgentRunner.resetCall()
        serverAudioAnnounced = false
    }

    private fun handleOfflineUtterance(samples: ShortArray) {
        val accepted = gemmaAgentRunner.analyze(samples) { result ->
            result.fold(
                onSuccess = { decision -> handleLocalDecision(decision) },
                onFailure = { error ->
                    rulesHttpFallback(
                        samples,
                        "Gemma 4 local inference failed: ${error.message ?: "unknown error"}",
                        retryGemmaWithTranscript = true,
                    )
                },
            )
        }
        if (!accepted) {
            rulesHttpFallback(
                samples,
                latestGemmaStatus.detail,
                retryGemmaWithTranscript = false,
            )
        }
    }

    private fun rulesHttpFallback(
        samples: ShortArray,
        reason: String,
        retryGemmaWithTranscript: Boolean,
    ) {
        if (liveAudioClient.isStreaming) return
        analysisMode = "Deterministic rules + HTTP ASR compatibility"
        utteranceCount += 1
        audioStatus = "Gemini Live unavailable; $reason Transcribing fallback window $utteranceCount…"
        refreshNotification()
        publishStatus(audioStatus)
        asrClient.transcribe(
            pcmSamples = samples,
            onResult = { result ->
                val retried = retryGemmaWithTranscript && gemmaAgentRunner.analyze(
                    pcmSamples = null,
                    transcript = result.text,
                ) { localResult ->
                    localResult.fold(
                        onSuccess = { decision ->
                            handleLocalDecision(
                                decision,
                                mode = "Gemma 4 local · HTTP transcript compatibility",
                            )
                        },
                        onFailure = { analyzeTranscript(result.text) },
                    )
                }
                if (!retried) analyzeTranscript(result.text)
                refreshNotification()
            },
            onError = { message ->
                audioStatus = "Speech recognition unavailable: $message"
                refreshNotification()
                publishStatus(audioStatus)
            },
        )
    }

    private fun handleLocalDecision(
        decision: LocalAgentDecision,
        mode: String = "Gemma 4 E2B local · on-device",
    ) {
        if (liveAudioClient.isStreaming) return
        analysisMode = mode
        agentPhase = decision.state.phase.name
        agentHits = decision.state.consecutiveCorroboratingHits
        agentSelfChecked = decision.selfChecked
        agentHumanReview = decision is LocalAgentDecision.HumanReview
        when (decision) {
            is LocalAgentDecision.EvidenceRecorded -> {
                applySignal(decision.signal.quote, decision.signal, preferServerSpeech = false)
                audioStatus = "Gemma 4 recorded corroborating hit " +
                    "${decision.state.consecutiveCorroboratingHits}/2" +
                    if (decision.selfChecked) " after self-check." else "."
            }

            is LocalAgentDecision.Intervene -> {
                applyCorroboratedSignal(decision.signal)
                audioStatus = "Gemma 4 validated two hits and issued a reviewed local warning."
            }

            is LocalAgentDecision.NoSignal -> {
                synchronized(riskLock) {
                    riskMachine.update(null).also { latestRisk = it }
                }
                audioStatus = if (decision.checkCompleted) {
                    "Gemma 4 post-action check found no continuing coercion."
                } else {
                    "Gemma 4 found no supported scam signal in this window."
                }
            }

            is LocalAgentDecision.HumanReview -> {
                audioStatus = "Gemma 4 deferred to human review: ${decision.reason}"
            }
        }
        refreshNotification()
        publishStatus(audioStatus)
    }

    private fun handleGemmaStatus(status: GemmaRuntimeStatus) {
        latestGemmaStatus = status
        if (liveAudioClient.isStreaming) return
        when (status.state) {
            GemmaRuntimeState.READY,
            GemmaRuntimeState.ANALYZING,
            -> analysisMode = "Gemma 4 E2B local · on-device"

            GemmaRuntimeState.NOT_INSTALLED,
            GemmaRuntimeState.UNAVAILABLE,
            -> analysisMode = "Deterministic rules + HTTP ASR compatibility"

            GemmaRuntimeState.INITIALIZING -> analysisMode = "Loading Gemma 4 E2B locally"
            GemmaRuntimeState.CLOSED -> return
        }
        audioStatus = status.detail
        refreshNotification()
        publishStatus(audioStatus)
    }

    private fun handleLiveConnection(
        state: LiveAudioClient.ConnectionState,
        detail: String?,
    ) {
        when (state) {
            LiveAudioClient.ConnectionState.IDLE,
            LiveAudioClient.ConnectionState.CLOSED,
            -> return

            LiveAudioClient.ConnectionState.CONNECTING -> {
                analysisMode = "Connecting to Gemini 3.1 Live"
                audioStatus = "Connecting the phone microphone to your local companion…"
            }

            LiveAudioClient.ConnectionState.STREAMING -> {
                analysisMode = "Gemini 3.1 Live · companion stream"
                agentPhase = ""
                agentHits = 0
                agentSelfChecked = false
                agentHumanReview = false
                audioStatus = "Live 16 kHz phone-mic stream connected to your local companion."
            }

            LiveAudioClient.ConnectionState.UNAVAILABLE -> {
                liveAudioPlayer.interrupt()
                serverAudioAnnounced = false
                analysisMode = if (gemmaAgentRunner.isReady) {
                    "Gemma 4 E2B local · on-device"
                } else {
                    "Deterministic rules + HTTP ASR compatibility"
                }
                audioStatus = buildString {
                    append("Gemini 3.1 Live unavailable; VAD windows use ")
                    append(if (gemmaAgentRunner.isReady) "Gemma 4 on-device." else "compatibility fallback.")
                    detail?.takeIf(String::isNotBlank)?.let { append(" ").append(it) }
                }
            }
        }
        refreshNotification()
        publishStatus(audioStatus)
    }

    private fun handleLiveMessage(message: LiveServerMessage) {
        when (message) {
            is LiveServerMessage.Transcript -> {
                if (!message.isFinal || message.text.isBlank()) return
                synchronized(riskLock) { latestTranscript = message.text.trim() }
                audioStatus = "Live transcript received; waiting for guardian analysis."
                refreshNotification()
                publishStatus(audioStatus)
            }

            is LiveServerMessage.SignalEvent -> {
                val wireSignal = if (message.signal.mode.isBlank() && liveMode.isNotBlank()) {
                    message.signal.copy(mode = liveMode)
                } else {
                    message.signal
                }
                val transcript = wireSignal.quote.ifBlank {
                    synchronized(riskLock) { latestTranscript }
                }
                val signal = wireSignal.toDomainSignal(transcript)
                if (signal == null) {
                    audioStatus = "Live companion sent an unsupported guardian signal."
                    refreshNotification()
                    publishStatus(audioStatus)
                } else {
                    applySignal(transcript, signal, preferServerSpeech = true)
                }
            }

            is LiveServerMessage.State -> {
                val stateLabel = message.state.ifBlank { "updated" }
                val trustLabel = message.trust?.let { " · trust ${formatTrust(it)}" }.orEmpty()
                audioStatus = message.message ?: "Live guardian state: $stateLabel$trustLabel"
                refreshNotification()
                publishStatus(audioStatus)
            }

            is LiveServerMessage.Intervention -> handleLiveIntervention(message)

            is LiveServerMessage.Interruption -> {
                if (!message.interrupted) return
                // Do this synchronously on the socket callback: stale model audio is flushed
                // before any subsequent server event can enqueue more speech.
                liveAudioPlayer.interrupt()
                cancelSpeechFallback()
                serverAudioAnnounced = false
                audioStatus = "Live response interrupted; Kavach is listening again."
                refreshNotification()
                publishStatus(audioStatus)
            }

            is LiveServerMessage.Mode -> {
                liveMode = message.mode
                val label = modeLabel(message.mode)
                analysisMode = label
                audioStatus = buildString {
                    append("Live analysis mode: ").append(label)
                    message.model?.takeIf(String::isNotBlank)?.let { append(" (").append(it).append(")") }
                    append(".")
                }
                refreshNotification()
                publishStatus(audioStatus)
            }

            is LiveServerMessage.Error -> {
                audioStatus = buildString {
                    append("Live companion: ").append(message.message)
                    if (message.recoverable) append(" Kavach will keep listening.")
                }
                refreshNotification()
                publishStatus(audioStatus)
            }

            is LiveServerMessage.Unknown -> Unit
        }
    }

    private fun handleLiveIntervention(message: LiveServerMessage.Intervention) {
        val text = message.text.ifBlank {
            synchronized(riskLock) { latestRisk?.signal?.counter.orEmpty() }
        }
        when (message.action) {
            "speak" -> {
                audioStatus = "Live spoken warning requested; listening remains open for interruption."
                scheduleSpeechFallback(text)
            }

            "family" -> {
                audioStatus = "Family alert suggested; review the SMS before sending."
            }

            "defer" -> {
                audioStatus = text.ifBlank { "Kavach needs you to review this call before acting." }
            }

            else -> {
                audioStatus = text.ifBlank { "Live intervention received." }
            }
        }
        refreshNotification()
        publishStatus(audioStatus)
    }

    private fun handleLiveAudio(pcm16Mono24Khz: ByteArray) {
        cancelSpeechFallback()
        spokenIntervention = true
        liveAudioPlayer.enqueue(pcm16Mono24Khz)
        if (!serverAudioAnnounced) {
            serverAudioAnnounced = true
            audioStatus = "Playing the live 24 kHz warning; speak to interrupt it."
            refreshNotification()
            publishStatus(audioStatus)
        }
    }

    private fun analyzeTranscript(transcript: String) {
        if (liveAudioClient.isStreaming) return
        val normalizedTranscript = transcript.trim()
        val preliminary = fingerprintDetector.analyze(normalizedTranscript)
        if (preliminary != null) {
            audioStatus = "Suspicious phrase found; verifying with the local guardian…"
            publishStatus(audioStatus)
        }
        brainClient.analyze(normalizedTranscript, preliminary) { signal ->
            applySignal(normalizedTranscript, signal, preferServerSpeech = false)
        }
    }

    private fun applySignal(
        transcript: String,
        signal: Signal?,
        preferServerSpeech: Boolean,
    ) {
        val snapshot = synchronized(riskLock) {
            latestTranscript = transcript
            riskMachine.update(signal).also { latestRisk = it }
        }
        audioStatus = when {
            transcript.isBlank() -> "No speech recognized."
            signal == null -> "No new scam pattern detected."
            snapshot.risk == CallRisk.ELEVATED -> "Suspicious language detected."
            snapshot.risk == CallRisk.CRITICAL -> "Critical risk requires another confirmation."
            snapshot.risk == CallRisk.INTERVENED -> "Scam pattern confirmed. Check the warning."
            else -> "No scam pattern detected."
        }
        refreshNotification()
        publishStatus(audioStatus)
        runIntervention(snapshot, speakImmediately = !preferServerSpeech)
    }

    private fun applyCorroboratedSignal(signal: Signal) {
        val snapshot = synchronized(riskLock) {
            latestTranscript = signal.quote
            riskMachine.updateCorroborated(signal).also { latestRisk = it }
        }
        refreshNotification()
        publishStatus("Gemma 4 confirmed two distinct scam signals on-device.")
        runIntervention(snapshot, speakImmediately = true)
    }

    private fun publishStatus(message: String) {
        GuardianStatusBroadcast.publish(
            context = this,
            active = preferences.active,
            snapshot = latestRisk,
            callState = callState.name,
            message = message,
            transcript = latestTranscript,
            mode = analysisMode,
            agentPhase = agentPhase,
            agentHits = agentHits,
            selfChecked = agentSelfChecked,
            humanReview = agentHumanReview,
        )
    }

    private fun runIntervention(snapshot: CallRiskSnapshot, speakImmediately: Boolean) {
        if (snapshot.risk < CallRisk.CRITICAL) return
        val signal = snapshot.signal ?: return
        if (!criticalAlerted) {
            criticalAlerted = true
            interventionController.vibrateCritical()
        }
        if (snapshot.risk == CallRisk.INTERVENED && speakImmediately) {
            speakLocally(signal.counter)
        }

        val title = if (snapshot.risk == CallRisk.INTERVENED) {
            "Kavach: scam pattern confirmed"
        } else {
            "Kavach: critical call risk"
        }
        val familyAction = if (preferences.familyPhone.isNotBlank()) {
            PendingIntent.getActivity(
                this,
                2,
                FamilyAlertIntent.create(preferences.familyPhone, signal.quote),
                PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
            )
        } else {
            PendingIntent.getActivity(
                this,
                2,
                Intent(this, MainActivity::class.java),
                PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
            )
        }
        val why = if (signal.explanation.isNotBlank()) "\n\nWhy: ${signal.explanation}" else ""
        val notification = NotificationCompat.Builder(this, ALERT_CHANNEL_ID)
            .setSmallIcon(android.R.drawable.ic_dialog_alert)
            .setContentTitle(title)
            .setContentText(if (signal.explanation.isNotBlank()) signal.explanation else signal.counter)
            .setStyle(NotificationCompat.BigTextStyle().bigText("${signal.quote}$why\n\n${signal.counter}"))
            .setPriority(NotificationCompat.PRIORITY_HIGH)
            .setCategory(NotificationCompat.CATEGORY_ALARM)
            .setAutoCancel(true)
            .addAction(0, "Review family SMS", familyAction)
            .build()
        getSystemService(NotificationManager::class.java).notify(ALERT_NOTIFICATION_ID, notification)
    }

    private fun scheduleSpeechFallback(counter: String) {
        if (spokenIntervention || counter.isBlank()) return
        cancelSpeechFallback()
        val pending = Runnable {
            speechFallback = null
            if (preferences.active && !spokenIntervention) speakLocally(counter)
        }
        speechFallback = pending
        mainHandler.postDelayed(pending, LOCAL_TTS_FALLBACK_DELAY_MS)
    }

    private fun cancelSpeechFallback() {
        speechFallback?.let(mainHandler::removeCallbacks)
        speechFallback = null
    }

    private fun speakLocally(counter: String) {
        if (spokenIntervention) return
        spokenIntervention = true
        cancelSpeechFallback()
        liveAudioPlayer.interrupt()
        microphoneCapture.stop()
        interventionController.speakCounter(counter) {
            if (preferences.active) microphoneCapture.start()
        }
    }

    private fun refreshNotification() {
        getSystemService(NotificationManager::class.java).notify(
            NOTIFICATION_ID,
            buildNotification(),
        )
    }

    private fun buildNotification(): Notification {
        val openApp = PendingIntent.getActivity(
            this,
            0,
            Intent(this, MainActivity::class.java),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
        )
        val stopGuardian = PendingIntent.getService(
            this,
            1,
            Intent(this, GuardianService::class.java).setAction(ACTION_STOP),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
        )
        val callLabel = when (callState) {
            ObservedCallState.IDLE -> "No active cellular call detected; phone mic remains active."
            ObservedCallState.RINGING -> "Incoming call detected; use speakerphone to analyze both sides."
            ObservedCallState.ACTIVE -> "Cellular call detected; speakerphone is required for both sides."
        }
        val riskLabel = latestRisk?.risk?.name?.lowercase()?.replaceFirstChar(Char::uppercase)
        val status = listOfNotNull(callLabel, riskLabel?.let { "Risk: $it." }, audioStatus)
            .joinToString(" ")

        return NotificationCompat.Builder(this, CHANNEL_ID)
            .setSmallIcon(android.R.drawable.ic_lock_lock)
            .setContentTitle("Kavach phone-mic protection is on")
            .setContentText(status)
            .setContentIntent(openApp)
            .setOngoing(true)
            .setOnlyAlertOnce(true)
            .setCategory(NotificationCompat.CATEGORY_SERVICE)
            .addAction(0, "Stop", stopGuardian)
            .build()
    }

    private fun createNotificationChannel() {
        val channel = NotificationChannel(
            CHANNEL_ID,
            "Phone-mic protection",
            NotificationManager.IMPORTANCE_LOW,
        ).apply {
            description = "Shows when Kavach is using the phone microphone for opted-in protection"
            setShowBadge(false)
        }
        getSystemService(NotificationManager::class.java).createNotificationChannel(channel)
        val alertChannel = NotificationChannel(
            ALERT_CHANNEL_ID,
            "Scam warnings",
            NotificationManager.IMPORTANCE_HIGH,
        ).apply {
            description = "Urgent warnings when Kavach confirms scam patterns"
        }
        getSystemService(NotificationManager::class.java).createNotificationChannel(alertChannel)
    }

    private fun modeLabel(mode: String): String = when (mode.lowercase()) {
        "gemini_live" -> "Gemini 3.1 Live · companion"
        "gemma_local" -> "Gemma fallback · configured companion"
        "rules" -> "Safety rules · configured companion"
        else -> mode.ifBlank { "unknown" }
    }

    private fun formatTrust(value: Double): String = if (value in 0.0..1.0) {
        "${(value * 100).toInt()}%"
    } else {
        "${value.toInt()}%"
    }

    companion object {
        private const val CHANNEL_ID = "kavach_guardian"
        private const val ALERT_CHANNEL_ID = "kavach_alerts"
        private const val NOTIFICATION_ID = 1001
        private const val ALERT_NOTIFICATION_ID = 1002
        private const val ACTION_START = "in.kavach.app.action.START_GUARDIAN"
        private const val ACTION_STOP = "in.kavach.app.action.STOP_GUARDIAN"
        private const val LOCAL_TTS_FALLBACK_DELAY_MS = 2_500L

        fun start(context: Context) {
            val intent = Intent(context, GuardianService::class.java).setAction(ACTION_START)
            androidx.core.content.ContextCompat.startForegroundService(context, intent)
        }

        fun stop(context: Context) {
            context.startService(Intent(context, GuardianService::class.java).setAction(ACTION_STOP))
        }
    }

    private object FamilyAlertIntent {
        fun create(phone: String, quote: String): Intent {
            val sanitizedPhone = phone.filter { it.isDigit() || it == '+' }
            val message = "Kavach detected a high-risk scam pattern during my call. " +
                "Please contact me now. Suspicious line: ‘${quote.take(180)}’"
            return Intent(Intent.ACTION_SENDTO, android.net.Uri.parse("smsto:$sanitizedPhone"))
                .putExtra("sms_body", message)
        }
    }
}

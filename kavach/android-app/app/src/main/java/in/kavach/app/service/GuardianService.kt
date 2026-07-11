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
import android.os.IBinder
import androidx.core.app.NotificationCompat
import androidx.core.app.ServiceCompat
import `in`.kavach.app.MainActivity
import `in`.kavach.app.BuildConfig
import `in`.kavach.app.asr.AsrClient
import `in`.kavach.app.audio.MicrophoneCapture
import `in`.kavach.app.brain.BrainClient
import `in`.kavach.app.detection.CallRiskMachine
import `in`.kavach.app.detection.FingerprintDetector
import `in`.kavach.app.domain.CallRisk
import `in`.kavach.app.domain.CallRiskSnapshot
import `in`.kavach.app.intervention.InterventionController
import `in`.kavach.app.status.GuardianStatusBroadcast

class GuardianService : Service() {
    private lateinit var preferences: GuardianPreferences
    private lateinit var callStateMonitor: CallStateMonitor
    private lateinit var microphoneCapture: MicrophoneCapture
    private lateinit var asrClient: AsrClient
    private lateinit var brainClient: BrainClient
    private val fingerprintDetector = FingerprintDetector()
    private val riskMachine = CallRiskMachine()
    private val riskLock = Any()
    private lateinit var interventionController: InterventionController
    private var callState = ObservedCallState.IDLE
    private var audioStatus = "Starting microphone analysis…"
    private var utteranceCount = 0
    private var latestRisk: CallRiskSnapshot? = null
    private var latestTranscript = ""
    private var criticalAlerted = false
    private var spokenIntervention = false

    override fun onCreate() {
        super.onCreate()
        preferences = GuardianPreferences(this)
        asrClient = AsrClient(BuildConfig.ASR_BASE_URL)
        brainClient = BrainClient(BuildConfig.ASR_BASE_URL)
        interventionController = InterventionController(this)
        createNotificationChannel()
        callStateMonitor = CallStateMonitor(this) { state ->
            if (state == ObservedCallState.IDLE && callState != ObservedCallState.IDLE) {
                synchronized(riskLock) {
                    riskMachine.reset()
                    latestRisk = null
                latestTranscript = ""
                criticalAlerted = false
                spokenIntervention = false
                }
            }
            callState = state
            refreshNotification()
            publishStatus("Call state changed to ${state.name.lowercase()}.")
        }
        microphoneCapture = MicrophoneCapture(
            context = this,
            onUtterance = { samples ->
                utteranceCount += 1
                audioStatus = "Transcribing utterance $utteranceCount locally…"
                refreshNotification()
                asrClient.transcribe(
                    pcmSamples = samples,
                    onResult = { result ->
                        analyzeTranscript(result.text)
                        refreshNotification()
                    },
                    onError = { message ->
                        audioStatus = "ASR unavailable: $message"
                        refreshNotification()
                        publishStatus(audioStatus)
                    },
                )
            },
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
        if (microphoneCapture.start()) {
            audioStatus = "Listening locally; raw audio is not saved."
            refreshNotification()
        }
        publishStatus("Protection is active.")
        return START_NOT_STICKY
    }

    override fun onDestroy() {
        callStateMonitor.stop()
        microphoneCapture.stop()
        asrClient.close()
        brainClient.close()
        interventionController.close()
        preferences.active = false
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
        ServiceCompat.stopForeground(this, ServiceCompat.STOP_FOREGROUND_REMOVE)
        stopSelf()
    }

    private fun refreshNotification() {
        getSystemService(NotificationManager::class.java).notify(
            NOTIFICATION_ID,
            buildNotification(),
        )
    }

    private fun analyzeTranscript(transcript: String) {
        val normalizedTranscript = transcript.trim()
        val preliminary = fingerprintDetector.analyze(normalizedTranscript)
        if (preliminary != null) {
            audioStatus = "Suspicious phrase found; verifying with local Gemma…"
            publishStatus(audioStatus)
        }
        brainClient.analyze(normalizedTranscript, preliminary) { signal ->
            applySignal(normalizedTranscript, signal)
        }
    }

    private fun applySignal(transcript: String, signal: `in`.kavach.app.domain.Signal?) {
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
        publishStatus(audioStatus)
        runIntervention(snapshot)
    }

    private fun publishStatus(message: String) {
        GuardianStatusBroadcast.publish(
            context = this,
            active = preferences.active,
            snapshot = latestRisk,
            callState = callState.name,
            message = message,
            transcript = latestTranscript,
        )
    }

    private fun runIntervention(snapshot: CallRiskSnapshot) {
        if (snapshot.risk < CallRisk.CRITICAL) return
        val signal = snapshot.signal ?: return
        if (!criticalAlerted) {
            criticalAlerted = true
            interventionController.vibrateCritical()
        }
        if (snapshot.risk == CallRisk.INTERVENED && !spokenIntervention) {
            spokenIntervention = true
            microphoneCapture.stop()
            interventionController.speakCounter(signal.counter) {
                if (preferences.active) microphoneCapture.start()
            }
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
            .addAction(0, "Alert family", familyAction)
            .build()
        getSystemService(NotificationManager::class.java).notify(ALERT_NOTIFICATION_ID, notification)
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
            ObservedCallState.IDLE -> "No active cellular call."
            ObservedCallState.RINGING -> "Incoming call detected."
            ObservedCallState.ACTIVE -> "Cellular call active."
        }
        val riskLabel = latestRisk?.risk?.name?.lowercase()?.replaceFirstChar(Char::uppercase)
        val status = listOfNotNull(callLabel, riskLabel?.let { "Risk: $it." }, audioStatus)
            .joinToString(" ")

        return NotificationCompat.Builder(this, CHANNEL_ID)
            .setSmallIcon(android.R.drawable.ic_lock_lock)
            .setContentTitle("Kavach protection is on")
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
            "Call protection",
            NotificationManager.IMPORTANCE_LOW,
        ).apply {
            description = "Shows when Kavach call protection is active"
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

    companion object {
        private const val CHANNEL_ID = "kavach_guardian"
        private const val ALERT_CHANNEL_ID = "kavach_alerts"
        private const val NOTIFICATION_ID = 1001
        private const val ALERT_NOTIFICATION_ID = 1002
        private const val ACTION_START = "in.kavach.app.action.START_GUARDIAN"
        private const val ACTION_STOP = "in.kavach.app.action.STOP_GUARDIAN"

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

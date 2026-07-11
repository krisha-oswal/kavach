package `in`.kavach.app

import android.Manifest
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Build
import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.compose.setContent
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Button
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.Checkbox
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import androidx.core.content.ContextCompat
import `in`.kavach.app.onboarding.OnboardingPreferences
import `in`.kavach.app.service.GuardianPreferences
import `in`.kavach.app.service.GuardianService
import `in`.kavach.app.domain.CallRisk
import `in`.kavach.app.status.GuardianStatus
import `in`.kavach.app.status.GuardianStatusBroadcast
import `in`.kavach.app.intervention.FamilyAlert
import `in`.kavach.app.gemma.GemmaModelManager
import `in`.kavach.app.gemma.GemmaModelStatus
import `in`.kavach.app.ui.theme.KavachTheme

class MainActivity : ComponentActivity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContent {
            KavachTheme {
                KavachApp()
            }
        }
    }
}

@Composable
private fun KavachApp() {
    val context = LocalContext.current
    val preferences = remember { OnboardingPreferences(context) }
    var onboardingCompleted by remember { mutableStateOf(preferences.completed) }

    Surface(modifier = Modifier.fillMaxSize()) {
        if (onboardingCompleted) {
            GuardianHome(
                onReviewConsent = {
                    preferences.completed = false
                    onboardingCompleted = false
                },
            )
        } else {
            OnboardingScreen(
                onComplete = {
                    preferences.completed = true
                    onboardingCompleted = true
                },
            )
        }
    }
}

@Composable
private fun OnboardingScreen(onComplete: () -> Unit) {
    val context = LocalContext.current
    val permissions = remember { requiredPermissions() }
    var permissionResults by remember { mutableStateOf(currentPermissions(context, permissions)) }
    var consentChecked by remember { mutableStateOf(false) }

    val launcher = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.RequestMultiplePermissions(),
    ) { results ->
        permissionResults = permissions.associateWith { permission ->
            results[permission] ?: isGranted(context, permission)
        }
    }

    val mandatoryGranted = permissionResults.values.all { it }

    Column(
        modifier = Modifier
            .fillMaxSize()
            .verticalScroll(rememberScrollState())
            .padding(24.dp),
        verticalArrangement = Arrangement.spacedBy(18.dp),
    ) {
        Spacer(Modifier.height(18.dp))
        Text("Set up Kavach", style = MaterialTheme.typography.headlineLarge)
        Text(
            "Kavach uses this phone's microphone only after you start protection. For a " +
                "cellular call, use speakerphone so the mic can hear both sides.",
            style = MaterialTheme.typography.bodyLarge,
        )

        MicrophoneDisclosureCard()

        Text("Permissions", style = MaterialTheme.typography.titleLarge)
        PermissionRow(
            title = "Microphone",
            detail = "Captures 16 kHz audio from this phone's mic while protection is active.",
            granted = permissionResults[Manifest.permission.RECORD_AUDIO] == true,
        )
        HorizontalDivider()
        PermissionRow(
            title = "Phone state",
            detail = "Detects ringing, active, and ended call states. It does not read call history.",
            granted = permissionResults[Manifest.permission.READ_PHONE_STATE] == true,
        )
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            HorizontalDivider()
            PermissionRow(
                title = "Notifications",
                detail = "Keeps protection visible and shows urgent warnings.",
                granted = permissionResults[Manifest.permission.POST_NOTIFICATIONS] == true,
            )
        }

        Button(
            onClick = { launcher.launch(permissions.toTypedArray()) },
            modifier = Modifier.fillMaxWidth(),
        ) {
            Text(if (mandatoryGranted) "Review permissions" else "Grant permissions")
        }

        Row(
            modifier = Modifier.fillMaxWidth(),
            verticalAlignment = Alignment.Top,
        ) {
            Checkbox(checked = consentChecked, onCheckedChange = { consentChecked = it })
            Text(
                "I consent to this phone's microphone audio being processed on-device and, " +
                    "when Live mode is available, by my configured Kavach companion. I have " +
                    "permission from call participants and will follow local law.",
                modifier = Modifier.padding(top = 11.dp),
            )
        }

        Button(
            onClick = onComplete,
            enabled = mandatoryGranted && consentChecked,
            modifier = Modifier.fillMaxWidth(),
        ) {
            Text("Finish setup")
        }
        Spacer(Modifier.height(24.dp))
    }
}

@Composable
private fun MicrophoneDisclosureCard() {
    Card(modifier = Modifier.fillMaxWidth()) {
        Column(
            modifier = Modifier.padding(18.dp),
            verticalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            Text("What Kavach can hear", style = MaterialTheme.typography.titleMedium)
            Text(
                "Ordinary Android apps cannot directly capture cellular call audio. Kavach " +
                    "hears only sound reaching this phone's microphone, so a cellular call must " +
                    "be on speakerphone for both sides to be analyzed.",
                style = MaterialTheme.typography.bodyMedium,
            )
            Text(
                "While protection is active, live mic frames go to the Kavach companion at the " +
                    "configured network address. If it is unreachable, an imported Gemma 4 model " +
                    "runs on-device before deterministic or HTTP compatibility fallback. Kavach " +
                    "never starts this automatically.",
                style = MaterialTheme.typography.bodyMedium,
            )
        }
    }
}

@Composable
private fun PermissionRow(title: String, detail: String, granted: Boolean) {
    Row(
        modifier = Modifier.fillMaxWidth(),
        horizontalArrangement = Arrangement.spacedBy(12.dp),
        verticalAlignment = Alignment.Top,
    ) {
        Column(modifier = Modifier.weight(1f)) {
            Text(title, style = MaterialTheme.typography.titleMedium)
            Text(detail, style = MaterialTheme.typography.bodyMedium)
        }
        Text(
            if (granted) "Allowed" else "Needed",
            color = if (granted) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.error,
            style = MaterialTheme.typography.labelLarge,
        )
    }
}

@Composable
private fun GuardianHome(onReviewConsent: () -> Unit) {
    val context = LocalContext.current
    val guardianPreferences = remember { GuardianPreferences(context) }
    val modelManager = remember { GemmaModelManager(context) }
    var protecting by remember { mutableStateOf(guardianPreferences.active) }
    var guardianStatus by remember {
        mutableStateOf(GuardianStatus(active = protecting, message = "Waiting for live status."))
    }
    var familyPhone by remember { mutableStateOf(guardianPreferences.familyPhone) }
    var modelStatus by remember { mutableStateOf(modelManager.status()) }
    val modelPicker = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.OpenDocument(),
    ) { uri ->
        if (uri != null) {
            runCatching {
                context.contentResolver.takePersistableUriPermission(
                    uri,
                    Intent.FLAG_GRANT_READ_URI_PERMISSION,
                )
            }
            modelManager.importFromDocument(uri) { status ->
                ContextCompat.getMainExecutor(context).execute { modelStatus = status }
            }
        }
    }

    DisposableEffect(context) {
        val receiver = GuardianStatusBroadcast.register(context) { status ->
            guardianStatus = status
            protecting = status.active
        }
        onDispose { context.unregisterReceiver(receiver) }
    }
    DisposableEffect(modelManager) {
        onDispose { modelManager.close() }
    }

    Column(
        modifier = Modifier
            .fillMaxSize()
            .verticalScroll(rememberScrollState())
            .padding(24.dp),
        verticalArrangement = Arrangement.spacedBy(16.dp),
    ) {
        Spacer(Modifier.height(18.dp))
        Text("Kavach", style = MaterialTheme.typography.displaySmall)
        Text(
            if (protecting) {
                "Phone-mic protection is active. Use speakerphone for cellular calls; live " +
                    "analysis uses your configured Kavach companion when reachable."
            } else {
                "Setup complete. Phone-mic protection is currently off."
            },
            modifier = Modifier.padding(top = 12.dp, bottom = 24.dp),
            style = MaterialTheme.typography.bodyLarge,
        )
        RiskCard(guardianStatus)
        GemmaModelCard(
            status = modelStatus,
            protecting = protecting,
            onImport = { modelPicker.launch(arrayOf("application/octet-stream", "*/*")) },
        )
        OutlinedTextField(
            value = familyPhone,
            onValueChange = {
                familyPhone = it
                guardianPreferences.familyPhone = it
            },
            modifier = Modifier.fillMaxWidth(),
            label = { Text("Trusted family phone") },
            supportingText = { Text("Used only to open a pre-filled SMS for your review.") },
            keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Phone),
            singleLine = true,
        )
        if (guardianStatus.risk >= CallRisk.CRITICAL) {
            Button(
                onClick = {
                    FamilyAlert.openSmsDraft(context, familyPhone, guardianStatus.transcript)
                },
                enabled = familyPhone.any(Char::isDigit),
                modifier = Modifier.fillMaxWidth(),
            ) {
                Text("Review family alert")
            }
        }
        Button(
            onClick = {
                if (protecting) {
                    GuardianService.stop(context)
                    protecting = false
                } else {
                    GuardianService.start(context)
                    protecting = true
                }
            },
        ) {
            Text(if (protecting) "Stop phone-mic protection" else "Start phone-mic protection")
        }
        OutlinedButton(
            onClick = onReviewConsent,
            modifier = Modifier.padding(top = 12.dp),
        ) {
            Text("Review consent")
        }
        Spacer(Modifier.height(24.dp))
    }
}

@Composable
private fun GemmaModelCard(
    status: GemmaModelStatus,
    protecting: Boolean,
    onImport: () -> Unit,
) {
    Card(modifier = Modifier.fillMaxWidth()) {
        Column(
            modifier = Modifier.padding(18.dp),
            verticalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            Text("Gemma 4 offline guardian", style = MaterialTheme.typography.titleLarge)
            Text(
                GemmaModelManager.MODEL_ID,
                style = MaterialTheme.typography.labelMedium,
            )
            Text(
                "Expected file: ${GemmaModelManager.MODEL_FILE_NAME}",
                style = MaterialTheme.typography.bodySmall,
            )
            when (status) {
                GemmaModelStatus.Missing -> Text(
                    "Model not imported. Offline analysis will use deterministic safety rules " +
                        "and compatibility fallback.",
                )

                is GemmaModelStatus.Importing -> {
                    val progress = status.totalBytes?.takeIf { it > 0 }?.let { total ->
                        " (${((status.bytesCopied * 100) / total).coerceIn(0, 100)}%)"
                    }.orEmpty()
                    Text("Copying into app-private storage$progress")
                    Text("Copied ${formatBytes(status.bytesCopied)}")
                }

                is GemmaModelStatus.Ready -> {
                    Text("Ready on-device · ${formatBytes(status.bytes)}")
                    Text("SHA-256", style = MaterialTheme.typography.labelLarge)
                    Text(status.sha256, style = MaterialTheme.typography.bodySmall)
                }

                is GemmaModelStatus.Error -> Text(
                    status.message,
                    color = MaterialTheme.colorScheme.error,
                )
            }
            Text(
                "Select the official .litertlm package yourself. Model weights are copied to " +
                    "private storage and are never bundled in the APK.",
                style = MaterialTheme.typography.bodySmall,
            )
            OutlinedButton(
                onClick = onImport,
                enabled = !protecting && status !is GemmaModelStatus.Importing,
                modifier = Modifier.fillMaxWidth(),
            ) {
                Text(if (status is GemmaModelStatus.Ready) "Replace model" else "Import model")
            }
            if (protecting) {
                Text("Stop protection before replacing the active model.")
            }
        }
    }
}

private fun formatBytes(bytes: Long): String = when {
    bytes >= 1024L * 1024L * 1024L -> "%.2f GiB".format(bytes / (1024.0 * 1024.0 * 1024.0))
    bytes >= 1024L * 1024L -> "%.1f MiB".format(bytes / (1024.0 * 1024.0))
    else -> "$bytes bytes"
}

@Composable
private fun RiskCard(status: GuardianStatus) {
    val color = when (status.risk) {
        CallRisk.BENIGN -> Color(0xFF0B6B53)
        CallRisk.ELEVATED -> Color(0xFFB54708)
        CallRisk.CRITICAL, CallRisk.INTERVENED -> Color(0xFFBA1A1A)
    }
    Card(
        modifier = Modifier.fillMaxWidth(),
        shape = RoundedCornerShape(18.dp),
        colors = CardDefaults.cardColors(containerColor = color.copy(alpha = 0.10f)),
    ) {
        Column(
            modifier = Modifier.padding(18.dp),
            verticalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            Text("Risk: ${status.risk.name}", color = color, style = MaterialTheme.typography.titleLarge)
            Text(status.message, style = MaterialTheme.typography.bodyMedium)
            if (status.mode.isNotBlank()) {
                Text("Active mode: ${status.mode}", style = MaterialTheme.typography.labelLarge)
            }
            if (status.agentPhase.isNotBlank()) {
                Text(
                    "Gemma loop: ${status.agentPhase} · corroborating hits ${status.agentHits}/2",
                    style = MaterialTheme.typography.labelLarge,
                )
                if (status.selfChecked) Text("Ambiguity self-check completed on-device.")
                if (status.humanReview) {
                    Text(
                        "Action deferred for human review.",
                        color = MaterialTheme.colorScheme.error,
                    )
                }
            }
            if (status.station.isNotBlank()) {
                Text("Pattern station: ${status.station}", style = MaterialTheme.typography.labelLarge)
            }
            if (status.source.isNotBlank()) {
                val sourceLabel = when (status.source) {
                    "MODEL" -> when {
                        "on-device" in status.mode.lowercase() -> "Gemma 4 on-device"
                        "companion" in status.mode.lowercase() -> "Gemma on configured companion"
                        else -> "Model via compatibility backend"
                    }
                    "ONLINE" -> if ("Gemini 3.1 Live" in status.mode) {
                        "Gemini 3.1 Live"
                    } else {
                        "Online compatibility model"
                    }
                    else -> "Fingerprint"
                }
                Text("Detection source: $sourceLabel", style = MaterialTheme.typography.labelLarge)
            }
            if (status.transcript.isNotBlank()) {
                Text("“${status.transcript}”", style = MaterialTheme.typography.bodyLarge)
            }
            if (status.counter.isNotBlank()) {
                HorizontalDivider()
                Text(status.counter, color = color, style = MaterialTheme.typography.titleMedium)
            }
            if (status.risk >= CallRisk.CRITICAL) {
                Text(
                    "Critical confirmations: ${status.confirmations}/2",
                    style = MaterialTheme.typography.labelLarge,
                )
            }
        }
    }
}

private fun requiredPermissions(): List<String> = buildList {
    add(Manifest.permission.RECORD_AUDIO)
    add(Manifest.permission.READ_PHONE_STATE)
    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
        add(Manifest.permission.POST_NOTIFICATIONS)
    }
}

private fun currentPermissions(context: android.content.Context, permissions: List<String>) =
    permissions.associateWith { isGranted(context, it) }

private fun isGranted(context: android.content.Context, permission: String): Boolean =
    ContextCompat.checkSelfPermission(context, permission) == PackageManager.PERMISSION_GRANTED

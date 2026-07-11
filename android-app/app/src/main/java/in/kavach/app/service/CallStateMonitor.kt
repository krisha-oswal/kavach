package `in`.kavach.app.service

import android.content.Context
import android.os.Build
import android.telephony.PhoneStateListener
import android.telephony.TelephonyCallback
import android.telephony.TelephonyManager
import androidx.annotation.RequiresApi
import androidx.core.content.ContextCompat

enum class ObservedCallState {
    IDLE,
    RINGING,
    ACTIVE,
}

/** Observes call lifecycle only; it never reads a phone number or call history. */
class CallStateMonitor(
    context: Context,
    private val onStateChanged: (ObservedCallState) -> Unit,
) {
    private val appContext = context.applicationContext
    private val telephonyManager = appContext.getSystemService(TelephonyManager::class.java)
    private var modernCallback: TelephonyCallback? = null
    @Suppress("DEPRECATION")
    private var legacyListener: PhoneStateListener? = null

    fun start() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            startModern()
        } else {
            startLegacy()
        }
    }

    fun stop() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            modernCallback?.let(telephonyManager::unregisterTelephonyCallback)
            modernCallback = null
        } else {
            @Suppress("DEPRECATION")
            legacyListener?.let { telephonyManager.listen(it, PhoneStateListener.LISTEN_NONE) }
            legacyListener = null
        }
    }

    @RequiresApi(Build.VERSION_CODES.S)
    private fun startModern() {
        if (modernCallback != null) return
        val callback = object : TelephonyCallback(), TelephonyCallback.CallStateListener {
            override fun onCallStateChanged(state: Int) {
                onStateChanged(state.toObservedState())
            }
        }
        modernCallback = callback
        telephonyManager.registerTelephonyCallback(
            ContextCompat.getMainExecutor(appContext),
            callback,
        )
    }

    @Suppress("DEPRECATION")
    private fun startLegacy() {
        if (legacyListener != null) return
        val listener = object : PhoneStateListener() {
            override fun onCallStateChanged(state: Int, phoneNumber: String?) {
                onStateChanged(state.toObservedState())
            }
        }
        legacyListener = listener
        telephonyManager.listen(listener, PhoneStateListener.LISTEN_CALL_STATE)
    }

    private fun Int.toObservedState() = when (this) {
        TelephonyManager.CALL_STATE_RINGING -> ObservedCallState.RINGING
        TelephonyManager.CALL_STATE_OFFHOOK -> ObservedCallState.ACTIVE
        else -> ObservedCallState.IDLE
    }
}


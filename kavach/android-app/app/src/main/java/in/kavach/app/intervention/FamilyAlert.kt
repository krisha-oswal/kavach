package `in`.kavach.app.intervention

import android.content.Context
import android.content.Intent
import android.net.Uri

object FamilyAlert {
    fun openSmsDraft(context: Context, phone: String, suspiciousQuote: String): Boolean {
        val sanitizedPhone = phone.filter { it.isDigit() || it == '+' }
        if (sanitizedPhone.isBlank()) return false
        val message = buildString {
            append("Kavach detected a high-risk scam pattern during my call. Please contact me now.")
            if (suspiciousQuote.isNotBlank()) {
                append(" Suspicious line: ‘")
                append(suspiciousQuote.take(180))
                append("’")
            }
        }
        val intent = Intent(Intent.ACTION_SENDTO, Uri.parse("smsto:$sanitizedPhone"))
            .putExtra("sms_body", message)
            .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        return runCatching {
            context.startActivity(intent)
            true
        }.getOrDefault(false)
    }
}


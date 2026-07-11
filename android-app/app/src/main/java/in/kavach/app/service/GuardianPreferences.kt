package `in`.kavach.app.service

import android.content.Context

class GuardianPreferences(context: Context) {
    private val preferences = context.getSharedPreferences(FILE_NAME, Context.MODE_PRIVATE)

    var active: Boolean
        get() = preferences.getBoolean(KEY_ACTIVE, false)
        set(value) = preferences.edit().putBoolean(KEY_ACTIVE, value).apply()

    var familyPhone: String
        get() = preferences.getString(KEY_FAMILY_PHONE, "").orEmpty()
        set(value) = preferences.edit().putString(KEY_FAMILY_PHONE, sanitizePhone(value)).apply()

    private companion object {
        const val FILE_NAME = "kavach_guardian"
        const val KEY_ACTIVE = "active"
        const val KEY_FAMILY_PHONE = "family_phone"

        fun sanitizePhone(value: String): String = value.filter { it.isDigit() || it == '+' }
    }
}

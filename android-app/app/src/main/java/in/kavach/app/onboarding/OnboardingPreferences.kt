package `in`.kavach.app.onboarding

import android.content.Context

class OnboardingPreferences(context: Context) {
    private val preferences = context.getSharedPreferences(FILE_NAME, Context.MODE_PRIVATE)

    var completed: Boolean
        get() = preferences.getBoolean(KEY_COMPLETED, false)
        set(value) = preferences.edit().putBoolean(KEY_COMPLETED, value).apply()

    private companion object {
        const val FILE_NAME = "kavach_onboarding"
        const val KEY_COMPLETED = "completed"
    }
}


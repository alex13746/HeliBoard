package helium314.keyboard.ai

import android.content.Context
import android.content.SharedPreferences
import android.os.Build

object AiPrefs {
    private const val PREFS_NAME = "aitunnel_ai_prefs"
    private const val KEY_ENABLED = "ai_enabled"
    private const val KEY_AUTOCORRECT = "ai_autocorrect"
    private const val KEY_API_KEY = "ai_api_key"
    private const val KEY_MODEL = "ai_model"
    private const val KEY_DEBOUNCE_MS = "ai_debounce_ms"
    private const val KEY_LAST_LOG = "ai_last_log"

    const val DEFAULT_MODEL = "gpt-4o-mini"
    const val DEFAULT_DEBOUNCE_MS = 180L

    private fun prefs(context: Context): SharedPreferences {
        val storageContext = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.N) {
            context.createDeviceProtectedStorageContext()
        } else {
            context
        }
        return storageContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
    }

    fun isEnabled(context: Context): Boolean =
        prefs(context).getBoolean(KEY_ENABLED, true)

    fun setEnabled(context: Context, enabled: Boolean) {
        prefs(context).edit().putBoolean(KEY_ENABLED, enabled).apply()
    }

    fun isAutoCorrectEnabled(context: Context): Boolean =
        prefs(context).getBoolean(KEY_AUTOCORRECT, true)

    fun setAutoCorrectEnabled(context: Context, enabled: Boolean) {
        prefs(context).edit().putBoolean(KEY_AUTOCORRECT, enabled).apply()
    }

    fun getApiKey(context: Context): String =
        prefs(context).getString(KEY_API_KEY, "")?.trim().orEmpty()

    fun setApiKey(context: Context, apiKey: String) {
        prefs(context).edit().putString(KEY_API_KEY, apiKey.trim()).apply()
    }

    fun getModel(context: Context): String =
        prefs(context).getString(KEY_MODEL, DEFAULT_MODEL)?.trim().takeUnless { it.isNullOrEmpty() }
            ?: DEFAULT_MODEL

    fun setModel(context: Context, model: String) {
        val clean = model.trim().ifEmpty { DEFAULT_MODEL }
        prefs(context).edit().putString(KEY_MODEL, clean).apply()
    }

    fun getDebounceMs(context: Context): Long =
        prefs(context).getLong(KEY_DEBOUNCE_MS, DEFAULT_DEBOUNCE_MS)

    fun setDebounceMs(context: Context, ms: Long) {
        prefs(context).edit().putLong(KEY_DEBOUNCE_MS, ms.coerceIn(50L, 1000L)).apply()
    }

    fun getLastLog(context: Context): String =
        prefs(context).getString(KEY_LAST_LOG, "Запросов с клавиатуры пока не было.").orEmpty()

    fun setLastLog(context: Context, text: String) {
        prefs(context).edit().putString(KEY_LAST_LOG, text.take(800)).apply()
    }
}

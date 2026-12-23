package helium314.keyboard.ai

import android.content.Context
import android.text.InputType
import android.view.inputmethod.EditorInfo
import android.view.inputmethod.InputConnection
import kotlinx.coroutines.*
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import org.json.JSONArray
import org.json.JSONObject
import java.util.concurrent.TimeUnit

data class AiResult(
    val correctedText: String?, // null, если ошибок нет ("OK")
    val suggestions: List<String>
)

class AiTunnelEngine(private val context: Context) {
    private val appContext = context.applicationContext
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private var currentJob: Job? = null

    private val client = OkHttpClient.Builder()
        .connectTimeout(3, TimeUnit.SECONDS)
        .readTimeout(6, TimeUnit.SECONDS)
        .build()

    // Память для отката последнего автоисправления по Backspace
    private var lastOriginal: String? = null
    private var lastCorrected: String? = null
    private var lastCorrectionTimeMs: Long = 0L

    companion object {
        const val API_URL = "https://api.aitunnel.ru/v1/chat/completions"
        private const val JSON_MEDIA = "application/json; charset=utf-8"

        private const val SYSTEM_PROMPT = """Ты корректор и модуль предиктивного ввода русской клавиатуры.
На вход дается фрагмент текущего предложения пользователя (с пробелом на конце).
1. Если в тексте есть орфографические, грамматические или пунктуационные ошибки — исправь их, не меняя смысл и стиль. Если ошибок нет — напиши строго OK.
2. Предложи ровно 3 наиболее вероятных следующих слова в правильном падеже, роде и времени.
Формат ответа строго в одну строку без пояснений и кавычек:
OK|слово1,слово2,слово3
ИЛИ
исправленный фрагмент|слово1,слово2,слово3"""
    }

    /**
     * Проверка безопасности: не отправляем текст из полей паролей и PIN.
     */
    fun isSensitiveField(editorInfo: EditorInfo?): Boolean {
        if (editorInfo == null) return true
        val inputType = editorInfo.inputType
        val variation = inputType and InputType.TYPE_MASK_VARIATION
        return variation == InputType.TYPE_TEXT_VARIATION_PASSWORD ||
            variation == InputType.TYPE_TEXT_VARIATION_VISIBLE_PASSWORD ||
            variation == InputType.TYPE_TEXT_VARIATION_WEB_PASSWORD ||
            variation == InputType.TYPE_NUMBER_VARIATION_PASSWORD
    }

    /**
     * Вызывать сразу после ввода пробела.
     * onSuggestionsReady вызывается в Main-потоке, чтобы обновить полосу подсказок.
     */
    fun onSpaceTyped(
        ic: InputConnection?,
        editorInfo: EditorInfo?,
        onSuggestionsReady: (List<String>) -> Unit
    ) {
        if (ic == null || !AiPrefs.isEnabled(appContext) || isSensitiveField(editorInfo)) return
        val apiKey = AiPrefs.getApiKey(appContext)
        if (apiKey.isEmpty()) return

        val beforeCursor = ic.getTextBeforeCursor(300, 0)?.toString() ?: return
        val sentence = extractCurrentSentence(beforeCursor)

        // Запускаем только если введено минимум 2 слова
        val words = sentence.trim().split(Regex("\\s+")).filter { it.isNotEmpty() }
        if (words.size < 2) return

        // Отменяем предыдущий незавершенный запрос
        currentJob?.cancel()

        val sentSnapshot = sentence
        val model = AiPrefs.getModel(appContext)
        val debounceMs = AiPrefs.getDebounceMs(appContext)
        val allowAutoCorrect = AiPrefs.isAutoCorrectEnabled(appContext)

        currentJob = scope.launch {
            delay(debounceMs)

            val result = requestAi(apiKey, model, sentSnapshot) ?: return@launch

            withContext(Dispatchers.Main) {
                if (result.suggestions.isNotEmpty()) {
                    onSuggestionsReady(result.suggestions)
                }

                val fixed = result.correctedText
                if (allowAutoCorrect && fixed != null && fixed != sentSnapshot.trimEnd()) {
                    applySilentCorrection(ic, sentSnapshot, fixed)
                }
            }
        }
    }

    /**
     * Откат последнего автоисправления по Backspace в течение 2.5 секунд.
     */
    fun tryUndoLastCorrection(ic: InputConnection?): Boolean {
        if (ic == null) return false
        val orig = lastOriginal ?: return false
        val corr = lastCorrected ?: return false

        if (System.currentTimeMillis() - lastCorrectionTimeMs > 2500L) {
            clearUndo()
            return false
        }

        val current = ic.getTextBeforeCursor(corr.length + 5, 0)?.toString() ?: return false
        if (current.endsWith(corr)) {
            ic.beginBatchEdit()
            ic.deleteSurroundingText(corr.length, 0)
            ic.commitText(orig, 1)
            ic.endBatchEdit()
            clearUndo()
            return true
        }
        return false
    }

    /**
     * Тест соединения для экрана настроек AiSettingsActivity.
     */
    suspend fun testConnection(apiKey: String, model: String): String = withContext(Dispatchers.IO) {
        if (apiKey.isBlank()) return@withContext "Ошибка: введите API-ключ."
        val start = System.currentTimeMillis()
        val testPhrase = "Я вчера поехал на дчу "
        return@withContext try {
            val raw = executeRawRequest(apiKey.trim(), model.trim(), testPhrase)
            val elapsed = System.currentTimeMillis() - start
            "Успех (${elapsed} мс)\nТест: \"$testPhrase\"\nОтвет: $raw"
        } catch (e: Exception) {
            "Ошибка соединения: ${e.message ?: e.javaClass.simpleName}"
        }
    }

    private fun applySilentCorrection(
        ic: InputConnection,
        sentSnapshot: String,
        fixedWithoutTrailingSpace: String
    ) {
        val currentBefore = ic.getTextBeforeCursor(350, 0)?.toString() ?: return
        val idx = currentBefore.lastIndexOf(sentSnapshot)
        if (idx == -1) return

        val tail = currentBefore.substring(idx + sentSnapshot.length)
        val totalToDelete = sentSnapshot.length + tail.length
        val replacement = "$fixedWithoutTrailingSpace $tail"

        ic.beginBatchEdit()
        ic.deleteSurroundingText(totalToDelete, 0)
        ic.commitText(replacement, 1)
        ic.endBatchEdit()

        lastOriginal = sentSnapshot
        lastCorrected = "$fixedWithoutTrailingSpace "
        lastCorrectionTimeMs = System.currentTimeMillis()
    }

    private fun extractCurrentSentence(text: String): String {
        val lastBreak = text.lastIndexOfAny(charArrayOf('.', '!', '?', '\n'))
        return if (lastBreak == -1) text else text.substring(lastBreak + 1).trimStart()
    }

    private fun requestAi(apiKey: String, model: String, text: String): AiResult? {
        return try {
            val content = executeRawRequest(apiKey, model, text)
            parseResponse(content)
        } catch (e: Exception) {
            null
        }
    }

    private fun executeRawRequest(apiKey: String, model: String, text: String): String {
        val payload = JSONObject().apply {
            put("model", model)
            put("temperature", 0.15)
            put("max_tokens", 80)
            put("messages", JSONArray().apply {
                put(JSONObject().put("role", "system").put("content", SYSTEM_PROMPT))
                put(JSONObject().put("role", "user").put("content", text))
            })
        }

        val request = Request.Builder()
            .url(API_URL)
            .addHeader("Authorization", "Bearer $apiKey")
            .post(payload.toString().toRequestBody(JSON_MEDIA.toMediaType()))
            .build()

        client.newCall(request).execute().use { response ->
            val body = response.body?.string().orEmpty()
            if (!response.isSuccessful) {
                throw IllegalStateException("HTTP ${response.code}: ${body.take(200)}")
            }
            return JSONObject(body)
                .getJSONArray("choices")
                .getJSONObject(0)
                .getJSONObject("message")
                .getString("content")
                .trim()
        }
    }

    private fun parseResponse(raw: String): AiResult? {
        val parts = raw.split("|", limit = 2)
        if (parts.size != 2) return null

        val correctionPart = parts[0].trim()
        val suggestions = parts[1]
            .split(",")
            .map { it.trim() }
            .filter { it.isNotEmpty() }
            .take(3)

        val corrected = if (correctionPart.equals("OK", ignoreCase = true)) null else correctionPart
        return AiResult(corrected, suggestions)
    }

    private fun clearUndo() {
        lastOriginal = null
        lastCorrected = null
        lastCorrectionTimeMs = 0L
    }

    fun destroy() {
        scope.cancel()
    }
}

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
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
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
        .connectTimeout(4, TimeUnit.SECONDS)
        .readTimeout(8, TimeUnit.SECONDS)
        .build()

    // Память для отката последнего автоисправления по Backspace
    private var lastOriginal: String? = null
    private var lastCorrected: String? = null
    private var lastCorrectionTimeMs: Long = 0L

    companion object {
        const val API_URL = "https://api.aitunnel.ru/v1/chat/completions"
        const val MODELS_URL = "https://api.aitunnel.ru/v1/models"
        private const val JSON_MEDIA = "application/json; charset=utf-8"

        private const val SYSTEM_PROMPT = """Ты — модуль автодополнения и коррекции русской клавиатуры.
На вход приходит текст, который пользователь только что набрал (обычно с пробелом на конце).
Если во входе есть строка «Контекст (...)», учитывай её для смысла, но исправляй и возвращай только текст после «Текущая фраза: ».

Выполни две задачи:
1. Проверка: найди орфографические, грамматические или пунктуационные ошибки. Если ошибок нет — верни строго OK. Если есть — верни исправленный текст (не меняй смысл, стиль и порядок слов, не добавляй точку в конце, если её не было).
2. Продолжение: подбери ровно 3 разных следующих слова (по одному слову через запятую, от самого вероятного к менее вероятному).

Строгие правила для 3 слов:
- Если мысленно дописать любое из них после текста пользователя, фраза должна звучать естественно и быть грамматически верной (проверяй падеж, род, число, время и управление предлогов/глаголов).
- Опирайся на смысл всего переданного текста, а не только на последнее слово.
- Избегай общих слов-заглушек вроде «был», «будет», «это», если они нарушают согласование или не несут смысла.
- Не повторяй последнее уже введённое слово.
- Строчный регистр (заглавная буква — только для имён или после точки, ? и !).

Формат ответа — СТРОГО одна строка без пояснений, кавычек и markdown:
OK|слово1,слово2,слово3
или
исправленный текст|слово1,слово2,слово3

Примеры:
Вход: Я вчера поехал на дчу 
Выход: Я вчера поехал на дачу|и,отдохнуть,к

Вход: Думаю, что проблема в промпте. Скорее всего, его 
Выход: OK|надо,нужно,стоит

Вход: Мы обсудим этот вопрос на 
Выход: OK|встрече,созвоне,работе

Вход: Если успею, я обязательно тебе 
Выход: OK|напишу,позвоню,передам"""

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
        if (ic == null) {
            log("Пропуск: InputConnection = null")
            return
        }
        if (!AiPrefs.isEnabled(appContext)) {
            log("Пропуск: AI-подсказки выключены в настройках")
            return
        }
        if (isSensitiveField(editorInfo)) {
            log("Пропуск: поле пароля или защищенный ввод")
            return
        }
        val apiKey = AiPrefs.getApiKey(appContext)
        if (apiKey.isEmpty()) {
            log("Пропуск: API-ключ пустой (нажмите Сохранить настройки)")
            return
        }

        val beforeCursor = ic.getTextBeforeCursor(300, 0)?.toString()
        if (beforeCursor.isNullOrEmpty()) {
            log("Пропуск: getTextBeforeCursor вернул пустую строку")
            return
        }
        val sentence = extractCurrentSentence(beforeCursor)

        // Запускаем только если введено минимум 2 слова
        val words = sentence.trim().split(Regex("\\s+")).filter { it.isNotEmpty() }
        if (words.size < 2) {
            log("Ожидание: введено слов ${words.size} (нужно минимум 2)")
            return
        }

        // Отменяем предыдущий незавершенный запрос
        currentJob?.cancel()

        val sentSnapshot = sentence
        val model = AiPrefs.getModel(appContext)
        val debounceMs = AiPrefs.getDebounceMs(appContext)
        val allowAutoCorrect = AiPrefs.isAutoCorrectEnabled(appContext)

        currentJob = scope.launch {
            delay(debounceMs)

            val startMs = System.currentTimeMillis()
            val raw = try {
                executeRawRequest(apiKey, model, sentSnapshot)
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                log("Ошибка API ($model): ${e.message ?: e.javaClass.simpleName}")
                return@launch
            }

            val elapsed = System.currentTimeMillis() - startMs
            val result = parseResponse(raw)
            if (result == null) {
                log("Не удалось разобрать ответ ($model, ${elapsed} мс): ${raw.take(180)}")
                return@launch
            }

            val fixInfo = result.correctedText ?: "OK"
            log("OK ($model, ${elapsed} мс) | правка: $fixInfo | слова: ${result.suggestions.joinToString(", ")}")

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
        if (model.isBlank()) return@withContext "Ошибка: укажите ID модели."
        val start = System.currentTimeMillis()
        val testPhrase = "Я вчера поехал на дчу "
        return@withContext try {
            val raw = executeRawRequest(apiKey.trim(), model.trim(), testPhrase)
            val elapsed = System.currentTimeMillis() - start
            val parsed = parseResponse(raw)
            val parseNote = if (parsed != null) {
                "Разбор успешен: слова = ${parsed.suggestions.joinToString(", ")}"
            } else {
                "Внимание: формат ответа не совпал с шаблонным OK|слово1,слово2,слово3"
            }
            "Успех (${elapsed} мс)\nМодель: $model\nТест: «$testPhrase»\nСырой ответ: $raw\n$parseNote"
        } catch (e: Exception) {
            "Ошибка ($model): ${e.message ?: e.javaClass.simpleName}"
        }
    }

    /**
     * Запрашивает список доступных моделей с AITUNNEL (GET /v1/models).
     */
    suspend fun fetchAvailableModels(apiKey: String): List<String> = withContext(Dispatchers.IO) {
        if (apiKey.isBlank()) throw IllegalArgumentException("Сначала введите API-ключ")
        val request = Request.Builder()
            .url(MODELS_URL)
            .addHeader("Authorization", "Bearer ${apiKey.trim()}")
            .get()
            .build()

        client.newCall(request).execute().use { response ->
            val body = response.body?.string().orEmpty()
            if (!response.isSuccessful) {
                throw IllegalStateException("HTTP ${response.code}: ${body.take(200)}")
            }
            val data = JSONObject(body).optJSONArray("data") ?: return@withContext emptyList()
            val ids = ArrayList<String>()
            for (i in 0 until data.length()) {
                val id = data.optJSONObject(i)?.optString("id").orEmpty().trim()
                if (id.isNotEmpty()) ids.add(id)
            }
            ids.sorted()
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

    private fun executeRawRequest(apiKey: String, model: String, text: String): String {
        val payload = JSONObject().apply {
            put("model", model)
            put("temperature", 0.15)
            put("max_tokens", 120)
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
                throw IllegalStateException("HTTP ${response.code}: ${body.take(240)}")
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
        // Убираем блоки размышлений и markdown-обертки, если модель их добавила
        val cleaned = raw
            .replace(Regex("(?s)<think>.*?</think>"), "")
            .replace("```", "")
            .trim()

        val line = cleaned.lines()
            .map { it.trim() }
            .firstOrNull { it.contains("|") }
            ?: return null

        val parts = line.split("|", limit = 2)
        if (parts.size != 2) return null

        val correctionPart = parts[0].trim().trim('"', '«', '»')
        val suggestions = parts[1]
            .split(",")
            .map { it.trim().trim('.', '!', '?', '"', '«', '»') }
            .filter { it.isNotEmpty() }
            .take(3)

        if (suggestions.isEmpty()) return null

        // Учитываем и латинскую OK, и кириллическую ОК
        val isOk = correctionPart.equals("OK", ignoreCase = true) ||
            correctionPart.equals("ОК", ignoreCase = true)
        val corrected = if (isOk || correctionPart.isEmpty()) null else correctionPart
        return AiResult(corrected, suggestions)
    }

    private fun log(message: String) {
        val time = SimpleDateFormat("HH:mm:ss", Locale.getDefault()).format(Date())
        AiPrefs.setLastLog(appContext, "[$time] $message")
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

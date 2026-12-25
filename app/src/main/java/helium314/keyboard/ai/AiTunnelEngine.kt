package helium314.keyboard.ai

import android.content.Context
import android.text.InputType
import android.view.inputmethod.EditorInfo
import android.view.inputmethod.InputConnection
import kotlinx.coroutines.*
import okhttp3.Call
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
import java.util.concurrent.atomic.AtomicLong
import kotlin.math.abs
import kotlin.math.max
import kotlin.math.min

data class AiResult(
    val correctedText: String?, // null, если ошибок нет ("OK")
    val suggestions: List<String>,
    val formatWarning: String? = null
)

private data class ExcerptParts(
    val contextBefore: String,
    val currentSentence: String,
    val sentenceTruncated: Boolean
)

class AiTunnelEngine(private val context: Context) {
    private val appContext = context.applicationContext
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private var currentJob: Job? = null

    private val requestCounter = AtomicLong(0L)
    @Volatile
    private var activeCall: Call? = null

    // Временное подавление локального сброса подсказок после ответа ИИ / тихой правки
    @Volatile
    private var suppressLocalUntilMs: Long = 0L

    private val client = OkHttpClient.Builder()
        .connectTimeout(4, TimeUnit.SECONDS)
        .readTimeout(10, TimeUnit.SECONDS)
        .build()

    // Память для отката последнего автоисправления по Backspace
    private var lastOriginal: String? = null
    private var lastCorrected: String? = null
    private var lastCorrectionTimeMs: Long = 0L

    companion object {
        const val API_URL = "https://api.aitunnel.ru/v1/chat/completions"
        const val MODELS_URL = "https://api.aitunnel.ru/v1/models"
        private const val JSON_MEDIA = "application/json; charset=utf-8"

        // Объем анализируемого отрывка (≈250–300 русских слов контекста)
        private const val MAX_CONTEXT_CHARS = 2000
        // Максимальная длина активного предложения для тихого автоисправления
        private const val MAX_CORRECT_CHARS = 700
        // Буфер для безопасного поиска и точечной замены с учетом допечатанного хвоста
        private const val MAX_APPLY_CHARS = 1200
        // Сколько символов пользователь может допечатать за время ответа без отмены правки
        private const val MAX_TAIL_FOR_CORRECTION = 60
        // Хвост, передаваемый в <current>, если одно предложение без точек длиннее MAX_CORRECT_CHARS
        private const val LONG_SENTENCE_TAIL_CHARS = 300

        private val PROMPT_LEAK_MARKERS = listOf(
            "исправленный фрагмент",
            "исправленный текст",
            "проверяемый фрагмент",
            "текст без ошибок",
            "формат ответа",
            "слово1",
            "слово2",
            "слово3",
            "вариант1",
            "вариант2",
            "вариант3",
            "текущая фраза",
            "контекст (",
            "выход:",
            "вход:",
            "<context",
            "</context",
            "<current",
            "</current"
        )

        private const val SYSTEM_PROMPT = """Ты — модуль глубокого контекстного анализа, коррекции и предиктивного ввода русской клавиатуры.

На вход поступают XML-блоки:
- <context> — предшествующий текст (только для понимания смысла; его НЕ нужно исправлять и НЕ нужно возвращать). Блок может отсутствовать.
- <current> — активная фраза, которую пользователь набирает прямо сейчас (курсор стоит в конце; завершающую точку не добавляй).

Мысленно выполни 3 шага (сам ход анализа в ответ НЕ выводи):
1. Контекст и стиль: определи тему, регистр речи (деловой, нейтральный, дружеский, художественный, технический), обращение («вы»/«Вы» или «ты»), ключевые объекты, действующих лиц, их род и число, время и вид глаголов по всему отрывку. Учитывай ранее исправленные слова и не противоречь им.
2. Проверка только <current>: проверь орфографию и опечатки, раздельное/слитное написание (не/ни, чтобы/что бы, тоже/то же, также/так же, предлоги), падежи, род, число, глагольное и предложное управление (в том числе по смыслу из <context>), -тся/-ться, запятые и пунктуацию (причастные/деепричастные обороты, союзы, вводные слова, обращения, тире, границу предложений внутри <current>). Не перефразируй, не меняй стиль, авторский сленг, имена, термины, числа и порядок слов. Если в <current> нет явных ошибок — левая часть ответа строго OK.
3. Предиктивный ввод (3 взаимозаменяемых варианта ОДНОГО следующего слова): НЕ пиши продолжение фразы или словосочетание из трёх слов! Подбери ровно 3 ОТДЕЛЬНЫХ альтернативных слова, каждое из которых можно подставить первым словом сразу после <current> (с учётом правки). Каждое из 3 слов должно грамматически и по смыслу связываться со ВСЕМ отрывком (род, число, падеж, время, вид, управление). Избегай пустых слов-заглушек вроде «был», «будет», «это», если они не диктуются точным смыслом. Не повторяй последнее введённое слово. Без пробелов внутри каждого варианта, строчный регистр (заглавная — только для имён собственных или после точки, «?» и «!»).

Формат вывода — СТРОГО одна строка, без пробелов вокруг |, без пояснений, рассуждений, XML-тегов, кавычек и markdown:
OK|вариант1,вариант2,вариант3
или
отредактированный_текст_current|вариант1,вариант2,вариант3

Примеры формата:
Вход: <context>
Вчера мы обсуждали новый проект.
</context>
<current>Сегодня нужно его </current>
Выход: OK|проверить,доделать,запустить

Вход: <current>Мы завтра пойдем в магазн </current>
Выход: Мы завтра пойдём в магазин|за,после,и"""
    }

    fun shouldSuppressLocalSuggestions(): Boolean =
        System.currentTimeMillis() < suppressLocalUntilMs

    fun clearSuggestionSuppression() {
        suppressLocalUntilMs = 0L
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
     * Чтение getTextBeforeCursor выполняется ПОСЛЕ debounce, чтобы пробел, локальная автозамена
     * и предыдущие исправления ИИ в поле ввода успели примениться.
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

        // Отменяем предыдущий незавершенный запрос (и корутину, и живой HTTP-вызов)
        val requestId = requestCounter.incrementAndGet()
        currentJob?.cancel()
        activeCall?.cancel()

        val model = AiPrefs.getModel(appContext)
        val debounceMs = AiPrefs.getDebounceMs(appContext)
        val allowAutoCorrect = AiPrefs.isAutoCorrectEnabled(appContext)

        currentJob = scope.launch {
            delay(debounceMs)
            if (requestId != requestCounter.get()) return@launch

            val beforeCursorRaw = withContext(Dispatchers.Main) {
                try {
                    ic.getTextBeforeCursor(MAX_CONTEXT_CHARS, 0)?.toString()
                } catch (e: Exception) {
                    null
                }
            }

            if (requestId != requestCounter.get()) return@launch
            if (beforeCursorRaw.isNullOrEmpty()) {
                log("Пропуск: getTextBeforeCursor вернул пустую строку")
                return@launch
            }

            val hitBufferLimit = beforeCursorRaw.length >= MAX_CONTEXT_CHARS
            val normalized = trimCutLeadingWord(
                beforeCursorRaw.replace('\u00A0', ' '),
                hitBufferLimit
            )
            val endsWithSpace = normalized.endsWith(' ')
            val parts = splitContextAndCurrent(normalized, hitBufferLimit)
            val sentenceWords = countWords(parts.currentSentence)
            val totalWords = countWords(normalized)

            if (sentenceWords < 2 && totalWords < 2) {
                val preview = formatPreview(normalized)
                log("Ожидание: слов в предложении $sentenceWords, всего $totalWords (нужно мин. 2) | текст: «$preview»")
                return@launch
            }

            val tooLongForCorrection = parts.sentenceTruncated ||
                parts.currentSentence.length > MAX_CORRECT_CHARS
            val canCorrect = sentenceWords >= 2 && endsWithSpace && !tooLongForCorrection

            // Если одно предложение без точек слишком длинное, переносим его начало в <context>,
            // а в <current> оставляем только последние ~300 символов для точного продолжения.
            val promptContext: String
            val promptCurrent: String
            if (tooLongForCorrection) {
                val combined = parts.currentSentence
                val cutPos = findSplitIndexForTail(combined, LONG_SENTENCE_TAIL_CHARS)
                val headPart = combined.substring(0, cutPos).trim()
                val tailPart = combined.substring(cutPos).trimStart()
                promptContext = listOf(parts.contextBefore, headPart)
                    .filter { it.isNotEmpty() }
                    .joinToString(" ")
                promptCurrent = tailPart
            } else {
                promptContext = parts.contextBefore
                promptCurrent = parts.currentSentence
            }

            val userPrompt = buildUserPrompt(promptContext, promptCurrent)
            val sentSnapshot = promptCurrent
            val tailAnchor = if (sentSnapshot.isNotEmpty()) sentSnapshot else normalized.takeLast(40)

            val maxTokens = if (canCorrect) {
                (sentSnapshot.length + 140).coerceIn(180, 1200)
            } else {
                140
            }

            val startMs = System.currentTimeMillis()
            val raw = try {
                executeRawRequest(
                    apiKey = apiKey,
                    model = model,
                    userPrompt = userPrompt,
                    maxTokens = maxTokens,
                    trackRequestId = requestId
                )
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                if (requestId != requestCounter.get()) return@launch
                log("Ошибка API ($model): ${e.message ?: e.javaClass.simpleName}")
                return@launch
            }

            if (requestId != requestCounter.get()) return@launch

            val elapsed = System.currentTimeMillis() - startMs
            val result = parseResponse(raw, sentSnapshot, promptContext)
            if (result == null) {
                log("Не удалось разобрать ответ ($model, ${elapsed} мс): ${raw.take(180)}")
                return@launch
            }

            withContext(Dispatchers.Main) {
                if (requestId != requestCounter.get()) return@withContext

                val tailBeforeFix = getTailAfterSnapshot(ic, tailAnchor)
                val fixed = result.correctedText
                var didApplyFix = false
                var fixInfo = "OK"

                if (allowAutoCorrect && canCorrect && fixed != null && fixed != sentSnapshot.trimEnd()) {
                    val rejectReason = getCorrectionRejectReason(sentSnapshot, fixed)
                    if (rejectReason != null) {
                        fixInfo = "отклонено ($rejectReason): «${fixed.take(60)}»"
                    } else if (tailBeforeFix.length > MAX_TAIL_FOR_CORRECTION) {
                        fixInfo = "отложено (длина хвоста ${tailBeforeFix.length})"
                    } else {
                        suppressLocalUntilMs = System.currentTimeMillis() + 1200L
                        didApplyFix = applyMinimalCorrection(ic, sentSnapshot, fixed)
                        fixInfo = if (didApplyFix) fixed else "не применено (текст изменился)"
                    }
                } else if (!canCorrect) {
                    fixInfo = when {
                        tooLongForCorrection -> "выкл (фраза длиннее $MAX_CORRECT_CHARS симв.)"
                        else -> "выкл (контекст через точку/перенос)"
                    }
                } else if (fixed != null) {
                    fixInfo = if (allowAutoCorrect) "OK" else "выкл (тумблер)"
                }

                // Если пользователь за время ответа уже успел начать новое слово — фильтруем подсказки по префиксу
                val suggestionsToShow = if (tailBeforeFix.isNotBlank()) {
                    result.suggestions.filter { it.startsWith(tailBeforeFix, ignoreCase = true) }
                } else {
                    result.suggestions
                }

                if (suggestionsToShow.isNotEmpty()) {
                    suppressLocalUntilMs = System.currentTimeMillis() + 1200L
                    onSuggestionsReady(suggestionsToShow)
                }

                val ctxInfo = "контекст: $totalWords сл. / ${normalized.length} симв."
                val tailNote = if (tailBeforeFix.isNotBlank()) " | хвост: «$tailBeforeFix»" else ""
                val warnNote = if (result.formatWarning != null) " | формат: ${result.formatWarning}" else ""
                log("OK ($model, ${elapsed} мс) | $ctxInfo | правка: $fixInfo | слова: ${suggestionsToShow.joinToString(", ")}$tailNote$warnNote")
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
            suppressLocalUntilMs = System.currentTimeMillis() + 600L
            ic.beginBatchEdit()
            val deleted = ic.deleteSurroundingText(corr.length, 0)
            if (deleted) {
                ic.commitText(orig, 1)
            }
            ic.endBatchEdit()
            clearUndo()
            return deleted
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
        val testPrompt = buildUserPrompt("", testPhrase)
        return@withContext try {
            val raw = executeRawRequest(
                apiKey = apiKey.trim(),
                model = model.trim(),
                userPrompt = testPrompt,
                maxTokens = 180,
                trackRequestId = null
            )
            val elapsed = System.currentTimeMillis() - start
            val parsed = parseResponse(raw, testPhrase, "")
            val parseNote = when {
                parsed == null ->
                    "Внимание: формат ответа не совпал с шаблонным OK|слово1,слово2,слово3"
                parsed.formatWarning != null ->
                    "Частичный разбор (${parsed.formatWarning}): правка = ${parsed.correctedText ?: "OK"}, слова = ${parsed.suggestions.joinToString(", ")}"
                else ->
                    "Разбор успешен: правка = ${parsed.correctedText ?: "OK"}, слова = ${parsed.suggestions.joinToString(", ")}"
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

    private fun buildUserPrompt(contextBefore: String, currentSentence: String): String {
        return if (contextBefore.isNotEmpty()) {
            "<context>\n$contextBefore\n</context>\n<current>$currentSentence</current>"
        } else {
            "<current>$currentSentence</current>"
        }
    }

    /**
     * Находит границу последнего предложения (перенос строки либо . / ! / ?,
     * после которого идет пробел или конец строки — так не режутся числа вроде 2.5 и домены).
     */
    private fun splitContextAndCurrent(text: String, hitBufferLimit: Boolean): ExcerptParts {
        var lastBreak = -1
        for (i in text.indices) {
            val ch = text[i]
            if (ch == '\n') {
                lastBreak = i
            } else if (ch == '.' || ch == '!' || ch == '?') {
                val nextIsBoundary = i == text.lastIndex || text[i + 1].isWhitespace()
                if (nextIsBoundary) {
                    lastBreak = i
                }
            }
        }
        return if (lastBreak == -1) {
            ExcerptParts(
                contextBefore = "",
                currentSentence = text,
                sentenceTruncated = hitBufferLimit
            )
        } else {
            ExcerptParts(
                contextBefore = text.substring(0, lastBreak + 1).trim(),
                currentSentence = text.substring(lastBreak + 1).trimStart(),
                sentenceTruncated = false
            )
        }
    }

    private fun findSplitIndexForTail(text: String, maxTailChars: Int): Int {
        if (text.length <= maxTailChars) return 0
        val target = text.length - maxTailChars
        val spaceAfter = text.indexOf(' ', target)
        return if (spaceAfter in target until text.lastIndex) spaceAfter + 1 else target
    }

    private fun trimCutLeadingWord(text: String, wasCut: Boolean): String {
        if (!wasCut) return text
        val firstSpace = text.indexOfFirst { it.isWhitespace() }
        return if (firstSpace in 0 until text.length - 1) {
            text.substring(firstSpace + 1)
        } else {
            text
        }
    }

    private fun getTailAfterSnapshot(ic: InputConnection, anchor: String): String {
        if (anchor.isEmpty()) return ""
        val currentBefore = try {
            ic.getTextBeforeCursor(MAX_APPLY_CHARS, 0)?.toString()?.replace('\u00A0', ' ') ?: return ""
        } catch (e: Exception) {
            return ""
        }
        val idx = currentBefore.lastIndexOf(anchor)
        if (idx == -1) return ""
        return currentBefore.substring(idx + anchor.length)
    }

    /**
     * Меняет только отличающийся хвост (после общего префикса),
     * проверяет результат deleteSurroundingText, чтобы исключить дублирование текста.
     */
    private fun applyMinimalCorrection(
        ic: InputConnection,
        sentSnapshot: String,
        fixedWithoutTrailingSpace: String
    ): Boolean {
        val currentBefore = try {
            ic.getTextBeforeCursor(MAX_APPLY_CHARS, 0)?.toString()?.replace('\u00A0', ' ') ?: return false
        } catch (e: Exception) {
            return false
        }
        val idx = currentBefore.lastIndexOf(sentSnapshot)
        if (idx == -1) return false

        val tail = currentBefore.substring(idx + sentSnapshot.length)
        if (tail.length > MAX_TAIL_FOR_CORRECTION) return false

        val oldFull = sentSnapshot + tail
        val newFull = "$fixedWithoutTrailingSpace $tail"
        val prefixLen = commonPrefixLength(oldFull, newFull)
        val deleteLen = oldFull.length - prefixLen
        val insertText = newFull.substring(prefixLen)

        if (deleteLen == 0 && insertText.isEmpty()) return false

        val deletedAndCommitted = try {
            ic.beginBatchEdit()
            val deleted = if (deleteLen > 0) ic.deleteSurroundingText(deleteLen, 0) else true
            if (deleted && insertText.isNotEmpty()) {
                ic.commitText(insertText, 1)
            }
            deleted
        } finally {
            ic.endBatchEdit()
        }

        if (!deletedAndCommitted) return false

        lastOriginal = oldFull.substring(prefixLen)
        lastCorrected = insertText
        lastCorrectionTimeMs = System.currentTimeMillis()
        return true
    }

    private fun commonPrefixLength(a: String, b: String): Int {
        val n = min(a.length, b.length)
        var i = 0
        while (i < n && a[i] == b[i]) i++
        return i
    }

    /**
     * Фильтр против галлюцинаций, утечек шаблона промпта и дублирования при длинном вводе.
     * Возвращает причину отказа или null, если правка выглядит безопасной.
     */
    private fun getCorrectionRejectReason(original: String, fixed: String): String? {
        val o = original.trim()
        val f = fixed.trim()
        if (f.isEmpty()) return "пустой ответ"
        if (f.contains('\n') && !o.contains('\n')) return "лишний перенос строки"
        if (hasPromptLeak(f, o)) return "утечка шаблона промпта"
        if (hasSuspiciousRepeat(f, o)) return "дублирование фразы"

        val minLen = max(2, (o.length * 0.65).toInt())
        val maxLen = (o.length * 1.35).toInt() + 6
        if (f.length < minLen || f.length > maxLen) {
            return "длина ${o.length}->${f.length}"
        }

        val origWords = countWords(o)
        val fixWords = countWords(f)
        val maxDelta = max(2, origWords / 3)
        if (abs(fixWords - origWords) > maxDelta) {
            return "слов $origWords->$fixWords"
        }

        if (o.length <= 750 && f.length <= 750) {
            val dist = levenshtein(o.lowercase(Locale.ROOT), f.lowercase(Locale.ROOT))
            val sim = 1.0 - dist.toDouble() / max(o.length, f.length)
            val threshold = if (o.length < 10) 0.50 else 0.65
            if (sim < threshold) {
                return "схожесть ${"%.2f".format(Locale.US, sim)}"
            }
        }
        return null
    }

    private fun hasPromptLeak(fixed: String, original: String): Boolean {
        if (fixed.contains('|') && !original.contains('|')) return true
        val fLow = fixed.lowercase(Locale.ROOT)
        val oLow = original.lowercase(Locale.ROOT)
        return PROMPT_LEAK_MARKERS.any { marker -> marker in fLow && marker !in oLow }
    }

    private fun hasSuspiciousRepeat(fixed: String, original: String): Boolean {
        if (fixed.length < 24) return false

        val fParts = fixed.split('.', '!', '?')
            .map { it.trim().lowercase(Locale.ROOT) }
            .filter { it.length >= 12 }
        if (fParts.size != fParts.toSet().size) {
            val oParts = original.split('.', '!', '?')
                .map { it.trim().lowercase(Locale.ROOT) }
                .filter { it.length >= 12 }
            if (oParts.size == oParts.toSet().size) return true
        }

        if (fixed.length >= 38) {
            val fLow = fixed.lowercase(Locale.ROOT)
            val oLow = original.lowercase(Locale.ROOT)
            val chunkLen = 18
            val seen = HashSet<String>()
            var i = 0
            while (i <= fLow.length - chunkLen) {
                val chunk = fLow.substring(i, i + chunkLen)
                if (!seen.add(chunk)) {
                    if (countOccurrences(fLow, chunk) > countOccurrences(oLow, chunk)) {
                        return true
                    }
                }
                i += 6
            }
        }
        return false
    }

    private fun countOccurrences(text: String, needle: String): Int {
        if (needle.isEmpty()) return 0
        var count = 0
        var idx = 0
        while (true) {
            val found = text.indexOf(needle, idx)
            if (found == -1) break
            count++
            idx = found + needle.length
        }
        return count
    }

    private fun levenshtein(a: String, b: String): Int {
        if (a == b) return 0
        if (a.isEmpty()) return b.length
        if (b.isEmpty()) return a.length
        var prev = IntArray(b.length + 1) { it }
        var curr = IntArray(b.length + 1)
        for (i in 1..a.length) {
            curr[0] = i
            val ca = a[i - 1]
            for (j in 1..b.length) {
                val cost = if (ca == b[j - 1]) 0 else 1
                curr[j] = min(min(curr[j - 1] + 1, prev[j] + 1), prev[j - 1] + cost)
            }
            val tmp = prev
            prev = curr
            curr = tmp
        }
        return prev[b.length]
    }

    private fun countWords(text: String): Int =
        text.trim().split(Regex("\\s+")).count { it.isNotEmpty() }

    private fun formatPreview(text: String): String {
        val tail = if (text.length > 40) "..." + text.takeLast(40) else text
        return tail.replace("\n", "\\n").replace("\r", "\\r")
    }

    private fun executeRawRequest(
        apiKey: String,
        model: String,
        userPrompt: String,
        maxTokens: Int,
        trackRequestId: Long?
    ): String {
        if (trackRequestId != null && trackRequestId != requestCounter.get()) {
            throw CancellationException("Устаревший запрос")
        }

        val payload = JSONObject().apply {
            put("model", model)
            put("temperature", 0.0)
            put("max_tokens", maxTokens)
            put("messages", JSONArray().apply {
                put(JSONObject().put("role", "system").put("content", SYSTEM_PROMPT))
                put(JSONObject().put("role", "user").put("content", userPrompt))
            })
        }

        val request = Request.Builder()
            .url(API_URL)
            .addHeader("Authorization", "Bearer $apiKey")
            .post(payload.toString().toRequestBody(JSON_MEDIA.toMediaType()))
            .build()

        val call = client.newCall(request)
        if (trackRequestId != null) {
            activeCall = call
        }

        try {
            call.execute().use { response ->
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
        } finally {
            if (trackRequestId != null && activeCall === call) {
                activeCall = null
            }
        }
    }

    private fun parseResponse(
        raw: String,
        originalSentence: String,
        contextBefore: String
    ): AiResult? {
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

        var correctionRaw = parts[0].trim()
        // Снимаем случайную обертку <current>...</current> или префикс контекста, если модель их повторила
        correctionRaw = correctionRaw
            .removePrefix("<current>")
            .removeSuffix("</current>")
            .removePrefix("Текущая фраза:")
            .trim()
        if (contextBefore.isNotEmpty() && correctionRaw.startsWith(contextBefore)) {
            correctionRaw = correctionRaw.removePrefix(contextBefore).trimStart()
        }

        val correctionPart = unwrapOuterQuotes(correctionRaw, originalSentence)

        if (hasPromptLeak(correctionPart, originalSentence)) {
            return null
        }

        val rawCandidates = parts[1]
            .split(',', ';')
            .map { it.trim().trim('.', '!', '?', '"', '«', '»', ':', ';') }
            .filter { it.isNotEmpty() }

        val placeholderWords = setOf(
            "слово1", "слово2", "слово3",
            "вариант1", "вариант2", "вариант3"
        )

        var suggestions = rawCandidates
            .filter { !it.contains(' ') && it.lowercase(Locale.ROOT) !in placeholderWords }
            .distinctBy { it.lowercase(Locale.ROOT) }
            .take(3)

        var formatWarning: String? = null
        if (suggestions.isEmpty() && rawCandidates.isNotEmpty()) {
            // Модель вернула продолжение фразой (с пробелами и без запятых) —
            // берем только 1-е слово, чтобы не ломать грамматику, но не теряем правку.
            val firstWord = rawCandidates.first()
                .split(Regex("\\s+"))
                .firstOrNull { it.isNotBlank() }
                ?.trim('.', '!', '?', '"', '«', '»', ':', ';', ',')
            if (!firstWord.isNullOrEmpty() && firstWord.lowercase(Locale.ROOT) !in placeholderWords) {
                suggestions = listOf(firstWord)
                formatWarning = "получена фраза без запятых вместо 3 вариантов"
            }
        }

        val isOk = correctionPart.equals("OK", ignoreCase = true) ||
            correctionPart.equals("ОК", ignoreCase = true)
        val corrected = if (isOk || correctionPart.isEmpty()) null else correctionPart

        if (suggestions.isEmpty() && corrected == null) return null
        return AiResult(corrected, suggestions, formatWarning)
    }

    private fun unwrapOuterQuotes(text: String, original: String): String {
        val t = text.trim()
        val origTrim = original.trim()
        if (t.length >= 2 && origTrim.isNotEmpty()) {
            val pairs = listOf('"' to '"', '«' to '»')
            for ((open, close) in pairs) {
                if (t.first() == open && t.last() == close &&
                    !(origTrim.first() == open && origTrim.last() == close)
                ) {
                    return t.substring(1, t.length - 1).trim()
                }
            }
        }
        return t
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
        activeCall?.cancel()
        scope.cancel()
    }
}

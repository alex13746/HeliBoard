package helium314.keyboard.ai

import android.app.Activity
import android.content.res.ColorStateList
import android.graphics.Color
import android.graphics.drawable.GradientDrawable
import android.os.Build
import android.os.Bundle
import android.text.InputType
import android.view.View
import android.view.ViewGroup
import android.view.WindowInsets
import android.widget.*
import kotlinx.coroutines.*

class AiSettingsActivity : Activity() {
    private val uiScope = CoroutineScope(SupervisorJob() + Dispatchers.Main)
    private lateinit var engine: AiTunnelEngine
    private lateinit var lastLogView: TextView

    private val bgColor = Color.parseColor("#FFFFFF")
    private val cardColor = Color.parseColor("#F3F6F8")
    private val textPrimary = Color.parseColor("#161B22")
    private val textSecondary = Color.parseColor("#4A5568")
    private val hintColor = Color.parseColor("#8A94A6")
    private val borderColor = Color.parseColor("#CBD5E1")
    private val primaryBtnColor = Color.parseColor("#00796B")
    private val secondaryBtnColor = Color.parseColor("#37474F")

    private val presetModels = listOf(
        "gpt-4o-mini",
        "gemini-2.5-flash-lite",
        "gemini-2.0-flash-lite",
        "deepseek-chat",
        "Другая (ввести вручную)"
    )

    override fun onCreate(savedInstanceState: Bundle?) {
        // Принудительно светлая тема до super.onCreate, чтобы на всех телефонах не было белого текста на белом фоне
        setTheme(android.R.style.Theme_Material_Light_DarkActionBar)
        super.onCreate(savedInstanceState)
        title = "AITUNNEL AI — Настройки"
        engine = AiTunnelEngine(this)

        val dp = resources.displayMetrics.density
        val pad = (16 * dp).toInt()
        val gap = (12 * dp).toInt()
        val smallGap = (6 * dp).toInt()

        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setBackgroundColor(bgColor)
            setPadding(pad, pad, pad, pad)
        }

        val enabledSwitch = Switch(this).apply {
            text = "Включить AI-подсказки (AITUNNEL)"
            isChecked = AiPrefs.isEnabled(this@AiSettingsActivity)
            textSize = 16f
            setTextColor(textPrimary)
            setPadding(0, smallGap, 0, smallGap)
        }
        root.addView(enabledSwitch)

        val autoCorrectSwitch = Switch(this).apply {
            text = "Тихое автоисправление ошибок и пунктуации"
            isChecked = AiPrefs.isAutoCorrectEnabled(this@AiSettingsActivity)
            textSize = 15f
            setTextColor(textPrimary)
            setPadding(0, gap, 0, gap)
        }
        root.addView(autoCorrectSwitch)

        root.addView(makeLabel("API-ключ AITUNNEL (sk-aitunnel-...):", smallGap))

        val apiKeyInput = EditText(this).apply {
            hint = "Вставьте ваш ключ API"
            setText(AiPrefs.getApiKey(this@AiSettingsActivity))
            setTextColor(textPrimary)
            setHintTextColor(hintColor)
            background = makeInputBox(dp)
            setPadding(gap, gap, gap, gap)
            inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_PASSWORD
            isSingleLine = true
        }
        root.addView(apiKeyInput, matchWrap(bottom = smallGap))

        val showKeyCheck = CheckBox(this).apply {
            text = "Показать API-ключ"
            setTextColor(textPrimary)
            buttonTintList = ColorStateList.valueOf(primaryBtnColor)
            setOnCheckedChangeListener { _, checked ->
                apiKeyInput.inputType = if (checked) {
                    InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_VISIBLE_PASSWORD
                } else {
                    InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_PASSWORD
                }
                apiKeyInput.setSelection(apiKeyInput.text.length)
            }
        }
        root.addView(showKeyCheck, matchWrap(bottom = gap))

        root.addView(makeLabel("Модель нейросети:", smallGap))

        val savedModel = AiPrefs.getModel(this)
        val spinnerAdapter = object : ArrayAdapter<String>(
            this,
            android.R.layout.simple_spinner_item,
            presetModels
        ) {
            override fun getView(position: Int, convertView: View?, parent: ViewGroup): View {
                val tv = super.getView(position, convertView, parent) as TextView
                tv.setTextColor(textPrimary)
                tv.textSize = 15f
                tv.setPadding(gap, gap, gap, gap)
                return tv
            }

            override fun getDropDownView(position: Int, convertView: View?, parent: ViewGroup): View {
                val tv = super.getDropDownView(position, convertView, parent) as TextView
                tv.setTextColor(textPrimary)
                tv.setBackgroundColor(bgColor)
                tv.textSize = 15f
                tv.setPadding(gap, gap, gap, gap)
                return tv
            }
        }

        val modelSpinner = Spinner(this).apply {
            adapter = spinnerAdapter
            background = makeInputBox(dp)
        }
        root.addView(modelSpinner, matchWrap(bottom = smallGap))

        val customModelInput = EditText(this).apply {
            hint = "Точный ID модели из каталога AITUNNEL"
            setText(savedModel)
            setTextColor(textPrimary)
            setHintTextColor(hintColor)
            background = makeInputBox(dp)
            setPadding(gap, gap, gap, gap)
            isSingleLine = true
        }
        root.addView(customModelInput, matchWrap(bottom = smallGap))

        val presetIdx = presetModels.indexOf(savedModel)
        if (presetIdx >= 0) {
            modelSpinner.setSelection(presetIdx)
            customModelInput.visibility = View.GONE
        } else {
            modelSpinner.setSelection(presetModels.lastIndex)
            customModelInput.visibility = View.VISIBLE
        }

        modelSpinner.onItemSelectedListener = object : AdapterView.OnItemSelectedListener {
            override fun onItemSelected(parent: AdapterView<*>?, view: View?, position: Int, id: Long) {
                if (position == presetModels.lastIndex) {
                    customModelInput.visibility = View.VISIBLE
                } else {
                    customModelInput.visibility = View.GONE
                    customModelInput.setText(presetModels[position])
                }
            }
            override fun onNothingSelected(parent: AdapterView<*>?) {}
        }

        root.addView(makeLabel("Задержка перед запросом (мс, по умолчанию 180):", smallGap, top = smallGap))

        val debounceInput = EditText(this).apply {
            inputType = InputType.TYPE_CLASS_NUMBER
            setText(AiPrefs.getDebounceMs(this@AiSettingsActivity).toString())
            setTextColor(textPrimary)
            setHintTextColor(hintColor)
            background = makeInputBox(dp)
            setPadding(gap, gap, gap, gap)
            isSingleLine = true
        }
        root.addView(debounceInput, matchWrap(bottom = gap))

        val statusView = TextView(this).apply {
            text = "Здесь появится результат проверки связи."
            textSize = 13f
            setTextColor(textPrimary)
            background = makeCardBox(dp)
            setPadding(gap, gap, gap, gap)
            setTextIsSelectable(true)
        }

        fun getChosenModel(): String =
            if (modelSpinner.selectedItemPosition == presetModels.lastIndex) {
                customModelInput.text.toString().trim()
            } else {
                presetModels[modelSpinner.selectedItemPosition]
            }

        val saveBtn = makeButton("Сохранить настройки", primaryBtnColor, dp) {
            val chosenModel = getChosenModel()
            val debounce = debounceInput.text.toString().toLongOrNull() ?: AiPrefs.DEFAULT_DEBOUNCE_MS

            AiPrefs.setEnabled(this@AiSettingsActivity, enabledSwitch.isChecked)
            AiPrefs.setAutoCorrectEnabled(this@AiSettingsActivity, autoCorrectSwitch.isChecked)
            AiPrefs.setApiKey(this@AiSettingsActivity, apiKeyInput.text.toString())
            AiPrefs.setModel(this@AiSettingsActivity, chosenModel)
            AiPrefs.setDebounceMs(this@AiSettingsActivity, debounce)

            Toast.makeText(this@AiSettingsActivity, "Настройки сохранены", Toast.LENGTH_SHORT).show()
            statusView.text = "Сохранено.\nПодсказки: ${if (enabledSwitch.isChecked) "ВКЛ" else "ВЫКЛ"}\nАвтоисправление: ${if (autoCorrectSwitch.isChecked) "ВКЛ" else "ВЫКЛ"}\nМодель: ${AiPrefs.getModel(this@AiSettingsActivity)}"
        }
        root.addView(saveBtn, matchWrap(bottom = smallGap))

        val testBtn = makeButton("Проверить соединение с AITUNNEL", secondaryBtnColor, dp) {
            val key = apiKeyInput.text.toString().trim()
            val chosenModel = getChosenModel()
            statusView.text = "Отправка тестового запроса ($chosenModel)..."
            uiScope.launch {
                statusView.text = engine.testConnection(key, chosenModel)
            }
        }
        root.addView(testBtn, matchWrap(bottom = smallGap))

        val modelsBtn = makeButton("Показать доступные модели AITUNNEL", secondaryBtnColor, dp) {
            val key = apiKeyInput.text.toString().trim()
            statusView.text = "Загружаю список моделей..."
            uiScope.launch {
                try {
                    val models = engine.fetchAvailableModels(key)
                    if (models.isEmpty()) {
                        statusView.text = "Список моделей пуст."
                    } else {
                        val preview = models.take(40).joinToString("\n")
                        val extra = if (models.size > 40) "\n...и еще ${models.size - 40}" else ""
                        statusView.text = "Доступно моделей (${models.size}):\n$preview$extra"
                    }
                } catch (e: Exception) {
                    statusView.text = "Не удалось получить модели: ${e.message ?: e.javaClass.simpleName}"
                }
            }
        }
        root.addView(modelsBtn, matchWrap(bottom = gap))

        root.addView(statusView, matchWrap(bottom = gap))

        root.addView(makeLabel("Последний запрос с клавиатуры:", smallGap))

        lastLogView = TextView(this).apply {
            text = AiPrefs.getLastLog(this@AiSettingsActivity)
            textSize = 13f
            setTextColor(textSecondary)
            background = makeCardBox(dp)
            setPadding(gap, gap, gap, gap)
            setTextIsSelectable(true)
        }
        root.addView(lastLogView, matchWrap(bottom = smallGap))

        val refreshLogBtn = makeButton("Обновить лог клавиатуры", secondaryBtnColor, dp) {
            lastLogView.text = AiPrefs.getLastLog(this@AiSettingsActivity)
        }
        root.addView(refreshLogBtn, matchWrap(bottom = gap))

        val scroll = ScrollView(this).apply {
            setBackgroundColor(bgColor)
            fitsSystemWindows = true
            addView(root)
        }

        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            scroll.setOnApplyWindowInsetsListener { v, insets ->
                val sys = insets.getInsets(
                    WindowInsets.Type.systemBars() or WindowInsets.Type.ime()
                )
                v.setPadding(sys.left, sys.top, sys.right, sys.bottom)
                insets
            }
        }

        setContentView(scroll)
    }

    override fun onResume() {
        super.onResume()
        if (::lastLogView.isInitialized) {
            lastLogView.text = AiPrefs.getLastLog(this)
        }
    }

    private fun makeLabel(text: String, bottomDpPx: Int, top: Int = 0): TextView =
        TextView(this).apply {
            this.text = text
            textSize = 14f
            setTextColor(textSecondary)
            setPadding(0, top, 0, bottomDpPx)
        }

    private fun makeButton(text: String, color: Int, dp: Float, onClick: () -> Unit): Button =
        Button(this).apply {
            this.text = text
            isAllCaps = false
            textSize = 15f
            setTextColor(Color.WHITE)
            background = GradientDrawable().apply {
                setColor(color)
                cornerRadius = 10 * dp
            }
            setOnClickListener { onClick() }
        }

    private fun makeInputBox(dp: Float): GradientDrawable =
        GradientDrawable().apply {
            setColor(Color.WHITE)
            setStroke((1 * dp).toInt().coerceAtLeast(1), borderColor)
            cornerRadius = 8 * dp
        }

    private fun makeCardBox(dp: Float): GradientDrawable =
        GradientDrawable().apply {
            setColor(cardColor)
            setStroke((1 * dp).toInt().coerceAtLeast(1), borderColor)
            cornerRadius = 8 * dp
        }

    private fun matchWrap(bottom: Int = 0): LinearLayout.LayoutParams =
        LinearLayout.LayoutParams(
            LinearLayout.LayoutParams.MATCH_PARENT,
            LinearLayout.LayoutParams.WRAP_CONTENT
        ).apply {
            bottomMargin = bottom
        }

    override fun onDestroy() {
        uiScope.cancel()
        engine.destroy()
        super.onDestroy()
    }
}

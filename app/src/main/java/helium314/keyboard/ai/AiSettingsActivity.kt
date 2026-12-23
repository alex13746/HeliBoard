package helium314.keyboard.ai

import android.app.Activity
import android.os.Bundle
import android.text.InputType
import android.view.View
import android.widget.*
import kotlinx.coroutines.*

class AiSettingsActivity : Activity() {
    private val uiScope = CoroutineScope(SupervisorJob() + Dispatchers.Main)
    private lateinit var engine: AiTunnelEngine

    private val presetModels = listOf(
        "gpt-4o-mini",
        "gemini-2.0-flash-lite",
        "gemini-2.5-flash-lite",
        "deepseek-chat",
        "Другая (ввести вручную)"
    )

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        title = "AITUNNEL AI — Настройки клавиатуры"
        engine = AiTunnelEngine(this)

        val dp = resources.displayMetrics.density
        val pad = (16 * dp).toInt()
        val gap = (12 * dp).toInt()

        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(pad, pad, pad, pad)
        }

        val enabledSwitch = Switch(this).apply {
            text = "Включить AI-подсказки (AITUNNEL)"
            isChecked = AiPrefs.isEnabled(this@AiSettingsActivity)
            textSize = 16f
        }
        root.addView(enabledSwitch)

        val autoCorrectSwitch = Switch(this).apply {
            text = "Тихое автоисправление ошибок и пунктуации"
            isChecked = AiPrefs.isAutoCorrectEnabled(this@AiSettingsActivity)
            textSize = 15f
            setPadding(0, gap, 0, gap)
        }
        root.addView(autoCorrectSwitch)

        root.addView(TextView(this).apply {
            text = "API-ключ AITUNNEL (sk-aitunnel-...):"
            textSize = 14f
        })

        val apiKeyInput = EditText(this).apply {
            hint = "Вставьте ваш ключ API"
            setText(AiPrefs.getApiKey(this@AiSettingsActivity))
            inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_PASSWORD
            isSingleLine = true
        }
        root.addView(apiKeyInput)

        val showKeyCheck = CheckBox(this).apply {
            text = "Показать API-ключ"
            setOnCheckedChangeListener { _, checked ->
                apiKeyInput.inputType = if (checked) {
                    InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_VISIBLE_PASSWORD
                } else {
                    InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_PASSWORD
                }
                apiKeyInput.setSelection(apiKeyInput.text.length)
            }
        }
        root.addView(showKeyCheck)

        root.addView(TextView(this).apply {
            text = "Модель нейросети:"
            textSize = 14f
            setPadding(0, gap, 0, 0)
        })

        val savedModel = AiPrefs.getModel(this)
        val modelSpinner = Spinner(this).apply {
            adapter = ArrayAdapter(
                this@AiSettingsActivity,
                android.R.layout.simple_spinner_dropdown_item,
                presetModels
            )
        }
        root.addView(modelSpinner)

        val customModelInput = EditText(this).apply {
            hint = "ID модели из каталога AITUNNEL"
            setText(savedModel)
            isSingleLine = true
        }
        root.addView(customModelInput)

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

        root.addView(TextView(this).apply {
            text = "Задержка перед запросом (мс, по умолчанию 180):"
            textSize = 14f
            setPadding(0, gap, 0, 0)
        })

        val debounceInput = EditText(this).apply {
            inputType = InputType.TYPE_CLASS_NUMBER
            setText(AiPrefs.getDebounceMs(this@AiSettingsActivity).toString())
            isSingleLine = true
        }
        root.addView(debounceInput)

        val statusView = TextView(this).apply {
            textSize = 13f
            setPadding(0, gap, 0, gap)
        }

        val saveBtn = Button(this).apply {
            text = "Сохранить настройки"
            setOnClickListener {
                val chosenModel = if (modelSpinner.selectedItemPosition == presetModels.lastIndex) {
                    customModelInput.text.toString().trim()
                } else {
                    presetModels[modelSpinner.selectedItemPosition]
                }
                val debounce = debounceInput.text.toString().toLongOrNull() ?: AiPrefs.DEFAULT_DEBOUNCE_MS

                AiPrefs.setEnabled(this@AiSettingsActivity, enabledSwitch.isChecked)
                AiPrefs.setAutoCorrectEnabled(this@AiSettingsActivity, autoCorrectSwitch.isChecked)
                AiPrefs.setApiKey(this@AiSettingsActivity, apiKeyInput.text.toString())
                AiPrefs.setModel(this@AiSettingsActivity, chosenModel)
                AiPrefs.setDebounceMs(this@AiSettingsActivity, debounce)

                Toast.makeText(this@AiSettingsActivity, "Настройки сохранены", Toast.LENGTH_SHORT).show()
                statusView.text = "Сохранено. Модель: ${AiPrefs.getModel(this@AiSettingsActivity)}"
            }
        }
        root.addView(saveBtn)

        val testBtn = Button(this).apply {
            text = "Проверить соединение с AITUNNEL"
            setOnClickListener {
                val key = apiKeyInput.text.toString().trim()
                val chosenModel = if (modelSpinner.selectedItemPosition == presetModels.lastIndex) {
                    customModelInput.text.toString().trim()
                } else {
                    presetModels[modelSpinner.selectedItemPosition]
                }
                statusView.text = "Отправка тестового запроса..."
                uiScope.launch {
                    statusView.text = engine.testConnection(key, chosenModel)
                }
            }
        }
        root.addView(testBtn)
        root.addView(statusView)

        val scroll = ScrollView(this).apply {
            addView(root)
        }
        setContentView(scroll)
    }

    override fun onDestroy() {
        uiScope.cancel()
        engine.destroy()
        super.onDestroy()
    }
}

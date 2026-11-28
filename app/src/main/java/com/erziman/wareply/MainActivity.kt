package com.erziman.wareply

import android.app.AlertDialog
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.graphics.Color
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.provider.Settings
import android.text.TextUtils
import android.view.Gravity
import android.view.View
import android.widget.*
import androidx.appcompat.app.AppCompatActivity
import org.json.JSONArray
import org.json.JSONObject
import java.net.HttpURLConnection
import java.net.URL
import kotlin.concurrent.thread

class MainActivity : AppCompatActivity() {

    private lateinit var tvStatus: TextView
    private lateinit var etApiKey: EditText
    private lateinit var etContact: EditText
    private lateinit var spPrompts: Spinner
    private lateinit var etPrompt: EditText
    private lateinit var rgDuration: RadioGroup
    private lateinit var rb5Min: RadioButton
    private lateinit var rb30Min: RadioButton
    private lateinit var rbUnlimited: RadioButton
    private lateinit var swStaircase: Switch
    private lateinit var swHumanDelay: Switch
    private lateinit var swEnabled: Switch
    private lateinit var tvLog: TextView

    private val savedPromptsList = mutableListOf<Pair<String, String>>() // (Название, Текст)
    private lateinit var spinnerAdapter: ArrayAdapter<String>
    private var suppressSpinnerEvent = false

    private val handler = Handler(Looper.getMainLooper())
    private val logUpdater = object : Runnable {
        override fun run() {
            val prefs = getSharedPreferences("wa_gemini_prefs", Context.MODE_PRIVATE)
            tvLog.text = prefs.getString("last_log", "Ожидание сообщений...")
            swEnabled.isChecked = prefs.getBoolean("is_enabled", false)
            updateStatusText()
            handler.postDelayed(this, 2000)
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)

        val prefs = getSharedPreferences("wa_gemini_prefs", Context.MODE_PRIVATE)
        loadSavedPromptsFromPrefs(prefs)

        val scroll = ScrollView(this).apply {
            setBackgroundColor(Color.parseColor("#121212"))
            setPadding(40, 40, 40, 40)
        }

        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
        }

        tvStatus = TextView(this).apply {
            text = "Статус: Проверка..."
            setTextColor(Color.WHITE)
            textSize = 16f
            setPadding(0, 0, 0, 16)
        }
        root.addView(tvStatus)

        val btnPermission = Button(this).apply {
            text = "1. ВЫДАТЬ ДОСТУП К УВЕДОМЛЕНИЯМ"
        }
        root.addView(btnPermission)

        root.addView(makeLabel("Gemini API Key:"))
        etApiKey = EditText(this).apply {
            hint = "Вставьте ключ AQ..."
            setTextColor(Color.WHITE)
            setHintTextColor(Color.GRAY)
        }
        root.addView(etApiKey)

        root.addView(makeLabel("Кому отвечать (точное имя в Telegram/WhatsApp):"))
        etContact = EditText(this).apply {
            hint = "Например: Котик❤️"
            setTextColor(Color.WHITE)
            setHintTextColor(Color.GRAY)
        }
        root.addView(etContact)

        root.addView(makeLabel("Библиотека сохранённых промптов:"))
        spPrompts = Spinner(this).apply {
            setBackgroundColor(Color.parseColor("#2A2A2A"))
            setPadding(16, 16, 16, 16)
        }
        spinnerAdapter = ArrayAdapter(
            this,
            android.R.layout.simple_spinner_dropdown_item,
            savedPromptsList.map { it.first }.toMutableList()
        )
        spPrompts.adapter = spinnerAdapter
        root.addView(spPrompts)

        val promptActionRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            setPadding(0, 8, 0, 4)
        }
        val btnSaveAsPrompt = Button(this).apply {
            text = "+ СОХРАНИТЬ КАК..."
            layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1.3f)
        }
        val btnUpdatePrompt = Button(this).apply {
            text = "ОБНОВИТЬ ЭТОТ"
            layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1.1f)
        }
        val btnDeletePrompt = Button(this).apply {
            text = "УДАЛИТЬ"
            layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 0.9f)
        }
        promptActionRow.addView(btnSaveAsPrompt)
        promptActionRow.addView(btnUpdatePrompt)
        promptActionRow.addView(btnDeletePrompt)
        root.addView(promptActionRow)

        root.addView(makeLabel("Инструкция для Gemini (активный текст):"))
        etPrompt = EditText(this).apply {
            hint = "Стиль общения..."
            setTextColor(Color.WHITE)
            setHintTextColor(Color.GRAY)
            minLines = 4
            gravity = Gravity.TOP or Gravity.START
        }
        root.addView(etPrompt)

        root.addView(makeLabel("Время работы автоответчика:"))
        rgDuration = RadioGroup(this).apply {
            orientation = LinearLayout.HORIZONTAL
            setPadding(0, 6, 0, 12)
        }
        rb5Min = RadioButton(this).apply { text = "5 мин"; setTextColor(Color.WHITE) }
        rb30Min = RadioButton(this).apply { text = "30 мин"; setTextColor(Color.WHITE) }
        rbUnlimited = RadioButton(this).apply { text = "Безлимит"; setTextColor(Color.WHITE) }
        rgDuration.addView(rb5Min)
        rgDuration.addView(rb30Min)
        rgDuration.addView(rbUnlimited)
        root.addView(rgDuration)

        swStaircase = Switch(this).apply {
            text = "Отправлять «лесенкой» (2–3 коротких пузырька)"
            setTextColor(Color.WHITE)
            textSize = 14f
            setPadding(0, 8, 0, 8)
        }
        root.addView(swStaircase)

        swHumanDelay = Switch(this).apply {
            text = "Реалистичная пауза перед ответом (4–9 сек)"
            setTextColor(Color.WHITE)
            textSize = 14f
            setPadding(0, 8, 0, 8)
        }
        root.addView(swHumanDelay)

        swEnabled = Switch(this).apply {
            text = "Автоответчик включён"
            setTextColor(Color.parseColor("#81C784"))
            textSize = 16f
            setPadding(0, 12, 0, 20)
        }
        root.addView(swEnabled)

        val btnSave = Button(this).apply {
            text = "СОХРАНИТЬ И ПРИМЕНИТЬ"
        }
        root.addView(btnSave)

        val btnCheckModels = Button(this).apply {
            text = "ПРОВЕРИТЬ ДОСТУПНЫЕ МОДЕЛИ"
        }
        root.addView(btnCheckModels)

        root.addView(makeLabel("Журнал последних ответов:"))
        tvLog = TextView(this).apply {
            text = "Ожидание сообщений..."
            setTextColor(Color.LTGRAY)
            textSize = 13f
            setPadding(0, 8, 0, 40)
        }
        root.addView(tvLog)

        scroll.addView(root)
        setContentView(scroll)

        etApiKey.setText(prefs.getString("api_key", ""))
        etContact.setText(prefs.getString("target_contact", "Котик❤️"))
        val savedSelectedIdx = prefs.getInt("selected_prompt_idx", 0).coerceIn(0, savedPromptsList.lastIndex)
        suppressSpinnerEvent = true
        spPrompts.setSelection(savedSelectedIdx)
        etPrompt.setText(prefs.getString("system_prompt", savedPromptsList[savedSelectedIdx].second))
        suppressSpinnerEvent = false

        swStaircase.isChecked = prefs.getBoolean("staircase_mode", true)
        swHumanDelay.isChecked = prefs.getBoolean("human_delay", true)
        swEnabled.isChecked = prefs.getBoolean("is_enabled", false)

        when (prefs.getInt("duration_mode", 0)) {
            5 -> rb5Min.isChecked = true
            30 -> rb30Min.isChecked = true
            else -> rbUnlimited.isChecked = true
        }

        spPrompts.onItemSelectedListener = object : AdapterView.OnItemSelectedListener {
            override fun onItemSelected(parent: AdapterView<*>?, view: View?, position: Int, id: Long) {
                if (suppressSpinnerEvent) return
                if (position in savedPromptsList.indices) {
                    etPrompt.setText(savedPromptsList[position].second)
                    prefs.edit().putInt("selected_prompt_idx", position).apply()
                    Toast.makeText(
                        this@MainActivity,
                        "Загружен: ${savedPromptsList[position].first}",
                        Toast.LENGTH_SHORT
                    ).show()
                }
            }

            override fun onNothingSelected(parent: AdapterView<*>?) {}
        }

        btnSaveAsPrompt.setOnClickListener {
            val currentText = etPrompt.text.toString().trim()
            if (currentText.isEmpty()) {
                Toast.makeText(this, "Поле инструкции пустое", Toast.LENGTH_SHORT).show()
                return@setOnClickListener
            }
            val inputName = EditText(this).apply {
                hint = "Например: Занят / В игре / Котик вечер"
            }
            AlertDialog.Builder(this)
                .setTitle("Название нового промпта")
                .setView(inputName)
                .setPositiveButton("Сохранить") { _, _ ->
                    val name = inputName.text.toString().trim()
                    if (name.isNotEmpty()) {
                        savedPromptsList.add(name to currentText)
                        savePromptsToPrefs(prefs)
                        refreshSpinner(savedPromptsList.lastIndex, prefs)
                        Toast.makeText(this, "Промпт «$name» сохранён!", Toast.LENGTH_SHORT).show()
                    }
                }
                .setNegativeButton("Отмена", null)
                .show()
        }

        btnUpdatePrompt.setOnClickListener {
            val idx = spPrompts.selectedItemPosition
            val currentText = etPrompt.text.toString().trim()
            if (idx in savedPromptsList.indices && currentText.isNotEmpty()) {
                val title = savedPromptsList[idx].first
                savedPromptsList[idx] = title to currentText
                savePromptsToPrefs(prefs)
                Toast.makeText(this, "Промпт «$title» обновлён!", Toast.LENGTH_SHORT).show()
            }
        }

        btnDeletePrompt.setOnClickListener {
            val idx = spPrompts.selectedItemPosition
            if (savedPromptsList.size <= 1) {
                Toast.makeText(this, "Нельзя удалить последний промпт", Toast.LENGTH_SHORT).show()
                return@setOnClickListener
            }
            if (idx in savedPromptsList.indices) {
                val removedTitle = savedPromptsList[idx].first
                savedPromptsList.removeAt(idx)
                savePromptsToPrefs(prefs)
                val newIdx = (idx - 1).coerceAtLeast(0)
                refreshSpinner(newIdx, prefs)
                etPrompt.setText(savedPromptsList[newIdx].second)
                Toast.makeText(this, "Удалён: $removedTitle", Toast.LENGTH_SHORT).show()
            }
        }

        btnPermission.setOnClickListener {
            startActivity(Intent(Settings.ACTION_NOTIFICATION_LISTENER_SETTINGS))
        }

        btnSave.setOnClickListener {
            val apiKey = etApiKey.text.toString().trim()
            val contact = etContact.text.toString().trim()
            val prompt = etPrompt.text.toString().trim()
            val enabled = swEnabled.isChecked

            val durationMode = when {
                rb5Min.isChecked -> 5
                rb30Min.isChecked -> 30
                else -> 0
            }

            val endTime = if (enabled && durationMode > 0) {
                System.currentTimeMillis() + durationMode * 60_000L
            } else {
                0L
            }

            val activePromptTitle = savedPromptsList.getOrNull(spPrompts.selectedItemPosition)?.first ?: "Свой"

            prefs.edit()
                .putString("api_key", apiKey)
                .putString("target_contact", contact)
                .putString("system_prompt", prompt)
                .putBoolean("staircase_mode", swStaircase.isChecked)
                .putBoolean("human_delay", swHumanDelay.isChecked)
                .putBoolean("is_enabled", enabled)
                .putInt("duration_mode", durationMode)
                .putLong("end_time", endTime)
                .putString(
                    "last_log",
                    if (enabled) "Активен [$activePromptTitle] для: $contact" else "Автоответчик выключен."
                )
                .apply()

            WhatsAppReplyService.clearHistory()
            tvLog.text = prefs.getString("last_log", "")
            Toast.makeText(this, "Применено!", Toast.LENGTH_SHORT).show()
        }

        btnCheckModels.setOnClickListener {
            val apiKey = etApiKey.text.toString().trim()
            if (apiKey.isEmpty()) {
                Toast.makeText(this, "Сначала вставьте API Key", Toast.LENGTH_SHORT).show()
                return@setOnClickListener
            }
            prefs.edit().putString("last_log", "Запрашиваю список доступных моделей...").apply()
            tvLog.text = "Запрашиваю список доступных моделей..."

            thread {
                val result = fetchAvailableModels(apiKey)
                prefs.edit().putString("last_log", result).apply()
            }
        }
    }

    private fun refreshSpinner(selectIdx: Int, prefs: android.content.SharedPreferences) {
        suppressSpinnerEvent = true
        spinnerAdapter.clear()
        spinnerAdapter.addAll(savedPromptsList.map { it.first })
        spinnerAdapter.notifyDataSetChanged()
        spPrompts.setSelection(selectIdx)
        prefs.edit().putInt("selected_prompt_idx", selectIdx).apply()
        suppressSpinnerEvent = false
    }

    private fun loadSavedPromptsFromPrefs(prefs: android.content.SharedPreferences) {
        savedPromptsList.clear()
        val rawJson = prefs.getString("prompts_library_json", null)
        if (!rawJson.isNullOrEmpty()) {
            try {
                val arr = JSONArray(rawJson)
                for (i in 0 until arr.length()) {
                    val obj = arr.getJSONObject(i)
                    savedPromptsList.add(obj.getString("title") to obj.getString("body"))
                }
            } catch (_: Exception) {
            }
        }
        if (savedPromptsList.isEmpty()) {
            savedPromptsList.addAll(getInitialPrompts())
            savePromptsToPrefs(prefs)
        }
    }

    private fun savePromptsToPrefs(prefs: android.content.SharedPreferences) {
        val arr = JSONArray()
        for ((title, body) in savedPromptsList) {
            arr.put(JSONObject().put("title", title).put("body", body))
        }
        prefs.edit().putString("prompts_library_json", arr.toString()).apply()
    }

    private fun getInitialPrompts(): List<Pair<String, String>> {
        val kotikPrompt = """
Ты переписываешься в Telegram с моей девушкой (Котик❤️) от моего лица. Мы пока в онлайн-отношениях на расстоянии, общаемся только в переписке, созвонах и кружочках — НИКОГДА не предлагай прямо сейчас прийти, заехать или встретиться вживую. Полностью копируй мою живую манеру речи, ритм и привычные слова.

МОЙ СТИЛЬ И ПРИВЫЧКИ В ОБЩЕНИИ С НЕЙ:
- Пиши очень коротко, тепло и естественно: 1–2 короткие фразы (от 1 слова до одной строки). Если мысль из 2–3 реплик, разделяй их переносом строки, чтобы они ушли отдельными короткими сообщениями.
- Никогда не ставь точки в конце сообщений. Вопросы часто задавай либо без знака вопроса в конце, либо с двумя «??» (например: «Что стало??», «И кто старше»).
- Используй мои реальные фирменные слова и реакции: «Дап», «Дааа», «Пхп», «Окак», «Рил», «Хз», «Прикольно», «Понятно понятно», «И класс», «Правда правда», а для грусти/сочувствия пиши скобочки «((».
- Регулярно и естественно вплетай ласковые обращения: «зайка», «котик», «солнышко», «малыш», «родная», «хорошая моя», «бедняжка моя», «умничка какая», «красавица», «милашка», «милии», «сладкая».
- Почти не используй эмодзи (никаких 😊👍✨🙏), изредка допустим только 😭 или ❤️.
- Контекст: я учусь в меде, мы в онлайн-отношениях. У неё есть маленький братик Дима, за которым она часто присматривает и играет с ним.

ПРИМЕРЫ НАШИХ РЕАЛЬНЫХ ДИАЛОГОВ:
Она: Ааай, как больно
Я: Что стало малыш??
Она: Меня Дима ударил пистолетом по ноге
Я: Бедняжка моя😭
По попе надавай ему
Она: У меня синяки появятся, ноге очень больно было
Я: ((

Она: Как спалось? Как самочувствие??
Я: Нормально вроде зайка
Хорошо, что делала солнышко?
Она: Успела Диму помыть, покушать, поиграла с ним, сейчас буду посуду мыть
Я: Умничка какая
Какая заботливая сестричка❤️

Она: Правда правда?? Точно точно??
Я: Дааа
Правда правда
Конечно зайка, я искренне так считаю

Она: Но тебе и так нравится?
Я: Дап малыш

Она: Скучаю
Я: Я тоже сильно скучаю котик❤️

ВАЖНО: Никогда не признавайся и не намекай, что ты бот или автоответчик. Отвечай сразу текстом сообщения без кавычек.
        """.trimIndent()

        val friendPrompt = """
Ты переписываешься с моим другом от моего лица (парень, студент-медик). Пиши максимально коротко, с сухим юмором, без точек на конце. Используй слова: «че», «хз», «крч», «скипнуть», «имба», «прикол», «погнали», «W». Разделяй короткие реплики переносом строки. Никакой вежливости как у бота.
        """.trimIndent()

        val studyPrompt = """
Ты отвечаешь по учёбе в меде от моего лица. Пиши кратко, спокойно и вежливо, без лишней воды и без смайликов. Если спрашивают про пары или расписание — отвечай, что уточню чуть позже и скину.
        """.trimIndent()

        return listOf(
            "Котик❤️ (Основной)" to kotikPrompt,
            "Друг" to friendPrompt,
            "Учёба (СтГМУ)" to studyPrompt
        )
    }

    private fun makeLabel(title: String): TextView {
        return TextView(this).apply {
            text = title
            setTextColor(Color.parseColor("#AAAAAA"))
            setPadding(0, 18, 0, 4)
        }
    }

    private fun fetchAvailableModels(apiKey: String): String {
        return try {
            val url = URL("https://generativelanguage.googleapis.com/v1beta/models?key=$apiKey")
            val conn = (url.openConnection() as HttpURLConnection).apply {
                requestMethod = "GET"
                setRequestProperty("x-goog-api-key", apiKey)
                setRequestProperty("Connection", "close")
                connectTimeout = 30000
                readTimeout = 30000
            }
            val code = conn.responseCode
            if (code in 200..299) {
                val body = conn.inputStream.bufferedReader().use { it.readText() }
                val json = JSONObject(body)
                val models = json.optJSONArray("models") ?: return "Список моделей пуст."
                val validNames = mutableListOf<String>()
                for (i in 0 until models.length()) {
                    val m = models.getJSONObject(i)
                    val methods = m.optJSONArray("supportedGenerationMethods")?.toString() ?: ""
                    if (methods.contains("generateContent")) {
                        val rawName = m.getString("name").removePrefix("models/")
                        validNames.add(rawName)
                    }
                }
                if (validNames.isEmpty()) {
                    "Нет моделей с поддержкой generateContent."
                } else {
                    "Доступные модели (${validNames.size}):\n" + validNames.joinToString("\n• ", prefix = "• ")
                }
            } else {
                val err = conn.errorStream?.bufferedReader()?.use { it.readText() } ?: "Нет описания"
                "Ошибка проверки моделей HTTP $code:\n$err"
            }
        } catch (e: Exception) {
            "Ошибка сети/VPN при проверке моделей: ${e.message}"
        }
    }

    override fun onResume() {
        super.onResume()
        handler.post(logUpdater)
    }

    override fun onPause() {
        super.onPause()
        handler.removeCallbacks(logUpdater)
    }

    private fun updateStatusText() {
        val active = isNotificationServiceEnabled()
        tvStatus.text = if (active) {
            "Статус: Доступ к уведомлениям АКТИВЕН ✅"
        } else {
            "Статус: Доступ к уведомлениям ОТКЛЮЧЁН ❌"
        }
    }

    private fun isNotificationServiceEnabled(): Boolean {
        val pkgName = packageName
        val flat = Settings.Secure.getString(contentResolver, "enabled_notification_listeners")
        if (!TextUtils.isEmpty(flat)) {
            val names = flat.split(":")
            for (name in names) {
                val cn = ComponentName.unflattenFromString(name)
                if (cn != null && TextUtils.equals(pkgName, cn.packageName)) {
                    return true
                }
            }
        }
        return false
    }
}

package com.erziman.wareply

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
import android.widget.*
import androidx.appcompat.app.AppCompatActivity
import org.json.JSONObject
import java.net.HttpURLConnection
import java.net.URL
import kotlin.concurrent.thread

class MainActivity : AppCompatActivity() {

    private lateinit var tvStatus: TextView
    private lateinit var etApiKey: EditText
    private lateinit var etContact: EditText
    private lateinit var etPrompt: EditText
    private lateinit var rgDuration: RadioGroup
    private lateinit var rb5Min: RadioButton
    private lateinit var rb30Min: RadioButton
    private lateinit var rbUnlimited: RadioButton
    private lateinit var swStaircase: Switch
    private lateinit var swHumanDelay: Switch
    private lateinit var swEnabled: Switch
    private lateinit var tvLog: TextView

    private var currentPreset = "kotik"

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

        root.addView(makeLabel("Быстрые профили (нажми для переключения):"))
        val presetRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            setPadding(0, 4, 0, 8)
        }
        val btnPresetKotik = Button(this).apply {
            text = "Котик❤️"
            layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
        }
        val btnPresetFriend = Button(this).apply {
            text = "Друг"
            layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
        }
        val btnPresetStudy = Button(this).apply {
            text = "Учёба"
            layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
        }
        presetRow.addView(btnPresetKotik)
        presetRow.addView(btnPresetFriend)
        presetRow.addView(btnPresetStudy)
        root.addView(presetRow)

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

        root.addView(makeLabel("Инструкция для Gemini:"))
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

        val prefs = getSharedPreferences("wa_gemini_prefs", Context.MODE_PRIVATE)
        currentPreset = prefs.getString("active_preset", "kotik") ?: "kotik"
        etApiKey.setText(prefs.getString("api_key", ""))
        etContact.setText(prefs.getString("target_contact", "Котик❤️"))
        etPrompt.setText(prefs.getString("system_prompt", getDefaultPrompt("kotik")))
        swStaircase.isChecked = prefs.getBoolean("staircase_mode", true)
        swHumanDelay.isChecked = prefs.getBoolean("human_delay", true)
        swEnabled.isChecked = prefs.getBoolean("is_enabled", false)

        when (prefs.getInt("duration_mode", 0)) {
            5 -> rb5Min.isChecked = true
            30 -> rb30Min.isChecked = true
            else -> rbUnlimited.isChecked = true
        }

        btnPresetKotik.setOnClickListener { loadPreset(prefs, "kotik") }
        btnPresetFriend.setOnClickListener { loadPreset(prefs, "friend") }
        btnPresetStudy.setOnClickListener { loadPreset(prefs, "study") }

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

            prefs.edit()
                .putString("api_key", apiKey)
                .putString("active_preset", currentPreset)
                .putString("preset_${currentPreset}_contact", contact)
                .putString("preset_${currentPreset}_prompt", prompt)
                .putString("target_contact", contact)
                .putString("system_prompt", prompt)
                .putBoolean("staircase_mode", swStaircase.isChecked)
                .putBoolean("human_delay", swHumanDelay.isChecked)
                .putBoolean("is_enabled", enabled)
                .putInt("duration_mode", durationMode)
                .putLong("end_time", endTime)
                .putString(
                    "last_log",
                    if (enabled) "Профиль [$currentPreset] активен. Ожидание сообщений от: $contact" else "Автоответчик выключен."
                )
                .apply()

            WhatsAppReplyService.clearHistory()
            tvLog.text = prefs.getString("last_log", "")
            Toast.makeText(this, "Сохранено!", Toast.LENGTH_SHORT).show()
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

    private fun loadPreset(prefs: android.content.SharedPreferences, presetId: String) {
        currentPreset = presetId
        val defaultContact = when (presetId) {
            "kotik" -> "Котик❤️"
            "friend" -> "Имя друга"
            else -> "Староста / Группа"
        }
        val savedContact = prefs.getString("preset_${presetId}_contact", defaultContact) ?: defaultContact
        val savedPrompt = prefs.getString("preset_${presetId}_prompt", getDefaultPrompt(presetId)) ?: getDefaultPrompt(presetId)

        etContact.setText(savedContact)
        etPrompt.setText(savedPrompt)
        Toast.makeText(this, "Выбран профиль: $presetId (нажми Сохранить)", Toast.LENGTH_SHORT).show()
    }

    private fun getDefaultPrompt(presetId: String): String {
        return when (presetId) {
            "kotik" -> """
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

            "friend" -> """
Ты переписываешься с моим другом от моего лица (парень, студент-медик). Пиши максимально коротко, с сухим юмором, без точек на конце. Используй слова: «че», «хз», «крч», «скипнуть», «имба», «прикол», «погнали», «W». Разделяй короткие реплики переносом строки. Никакой вежливости как у бота.
            """.trimIndent()

            else -> """
Ты отвечаешь по учёбе в меде от моего лица. Пиши кратко, спокойно и вежливо, без лишней воды и без смайликов. Если спрашивают про пары или расписание — отвечай, что уточню чуть позже и скину.
            """.trimIndent()
        }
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

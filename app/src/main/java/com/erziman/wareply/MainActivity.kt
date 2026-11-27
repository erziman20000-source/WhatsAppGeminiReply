package com.erziman.wareply

import android.app.Activity
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.os.Bundle
import android.provider.Settings
import android.text.TextUtils
import android.widget.*

class MainActivity : Activity() {

    private var statusText: TextView? = null
    private var logView: TextView? = null

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)

        try {
            val prefs = getSharedPreferences("wa_gemini_prefs", Context.MODE_PRIVATE)

            val scrollView = ScrollView(this)
            val layout = LinearLayout(this).apply {
                orientation = LinearLayout.VERTICAL
                setPadding(45, 50, 45, 50)
            }

            statusText = TextView(this).apply {
                textSize = 16f
                setPadding(0, 0, 0, 24)
            }

            val permBtn = Button(this).apply {
                text = "1. Выдать доступ к уведомлениям"
                setOnClickListener {
                    startActivity(Intent(Settings.ACTION_NOTIFICATION_LISTENER_SETTINGS))
                }
            }

            val apiKeyInput = EditText(this).apply {
                hint = "Вставьте новый Gemini API Key"
                setText(prefs.getString("api_key", ""))
            }

            val contactInput = EditText(this).apply {
                hint = "Имя контакта в WhatsApp (напр. Эльнашка)"
                setText(prefs.getString("target_contact", "Эльнашка"))
            }

            val promptInput = EditText(this).apply {
                hint = "Стиль ответа (системный промт)"
                minLines = 3
                setText(
                    prefs.getString(
                        "system_prompt",
                        "Ты отвечаешь в личной переписке WhatsApp от лица парня. Отвечай коротко, естественно, дружелюбно и с лёгким юмором, как живой человек. Не используй канцелярит и не признавайся, что ты ИИ."
                    )
                )
            }

            val durationLabel = TextView(this).apply {
                text = "\nВремя работы автоответчика:"
                textSize = 15f
            }

            val radioGroup = RadioGroup(this).apply {
                orientation = RadioGroup.HORIZONTAL
            }
            val rb5 = RadioButton(this).apply { text = "5 мин"; id = 5 }
            val rb30 = RadioButton(this).apply { text = "30 мин"; id = 30 }
            val rbInf = RadioButton(this).apply { text = "Безлимит"; id = 0 }
            radioGroup.addView(rb5)
            radioGroup.addView(rb30)
            radioGroup.addView(rbInf)
            radioGroup.check(5)

            val activeSwitch = Switch(this).apply {
                text = "Автоответчик включён"
                textSize = 17f
                setPadding(0, 30, 0, 30)
                isChecked = prefs.getBoolean("is_enabled", false)
            }

            val saveBtn = Button(this).apply {
                text = "Сохранить и применить"
                setOnClickListener {
                    val minutes = radioGroup.checkedRadioButtonId
                    val endTime = if (minutes > 0 && activeSwitch.isChecked) {
                        System.currentTimeMillis() + minutes * 60_000L
                    } else {
                        0L
                    }

                    prefs.edit()
                        .putString("api_key", apiKeyInput.text.toString().trim())
                        .putString("target_contact", contactInput.text.toString().trim())
                        .putString("system_prompt", promptInput.text.toString().trim())
                        .putBoolean("is_enabled", activeSwitch.isChecked)
                        .putLong("end_time", endTime)
                        .apply()

                    WhatsAppReplyService.clearHistory()
                    Toast.makeText(this@MainActivity, "Настройки сохранены!", Toast.LENGTH_SHORT).show()
                }
            }

            val logTitle = TextView(this).apply {
                text = "\nЖурнал последних ответов:"
                textSize = 15f
            }

            logView = TextView(this).apply {
                textSize = 13f
                setPadding(0, 12, 0, 0)
                text = prefs.getString("last_log", "Пока сообщений не было.")
            }

            layout.addView(statusText)
            layout.addView(permBtn)
            layout.addView(TextView(this).apply { text = "\nGemini API Key:" })
            layout.addView(apiKeyInput)
            layout.addView(TextView(this).apply { text = "\nКому отвечать (точное имя в WhatsApp):" })
            layout.addView(contactInput)
            layout.addView(TextView(this).apply { text = "\nИнструкция для Gemini:" })
            layout.addView(promptInput)
            layout.addView(durationLabel)
            layout.addView(radioGroup)
            layout.addView(activeSwitch)
            layout.addView(saveBtn)
            layout.addView(logTitle)
            layout.addView(logView)

            scrollView.addView(layout)
            setContentView(scrollView)

            updateStatus()
        } catch (e: Exception) {
            val errorText = TextView(this).apply {
                text = "Ошибка запуска:\n${e.stackTraceToString()}"
                setPadding(30, 30, 30, 30)
            }
            setContentView(ScrollView(this).apply { addView(errorText) })
        }
    }

    override fun onResume() {
        super.onResume()
        updateStatus()
    }

    private fun updateStatus() {
        val enabled = isNotificationServiceEnabled()
        statusText?.text = if (enabled) {
            "Статус: Доступ к уведомлениям АКТИВЕН ✅"
        } else {
            "Статус: Доступ к уведомлениям НЕ ВЫДАН ❌"
        }
        val prefs = getSharedPreferences("wa_gemini_prefs", Context.MODE_PRIVATE)
        logView?.text = prefs.getString("last_log", "Пока сообщений не было.")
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

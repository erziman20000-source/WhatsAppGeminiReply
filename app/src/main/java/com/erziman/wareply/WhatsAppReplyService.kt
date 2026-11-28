package com.erziman.wareply

import android.app.Notification
import android.app.RemoteInput
import android.content.Context
import android.content.Intent
import android.os.Build
import android.os.Bundle
import android.service.notification.NotificationListenerService
import android.service.notification.StatusBarNotification
import android.service.quicksettings.Tile
import android.service.quicksettings.TileService
import kotlinx.coroutines.*
import org.json.JSONArray
import org.json.JSONObject
import java.io.OutputStreamWriter
import java.net.HttpURLConnection
import java.net.URL
import kotlin.random.Random

class WhatsAppReplyService : NotificationListenerService() {

    private val scope = CoroutineScope(Dispatchers.IO + SupervisorJob())
    private var pendingJob: Job? = null
    private val messageBuffer = mutableListOf<String>()
    private var lastHandledKey: String = ""
    private var activeTargetTitle: String = ""

    companion object {
        private val allowedPackages = setOf(
            "com.whatsapp",
            "org.telegram.messenger",
            "org.telegram.messenger.web"
        )

        private val chatHistories = mutableMapOf<String, MutableList<Pair<String, String>>>()

        fun clearHistory() {
            chatHistories.clear()
        }
    }

    override fun onNotificationRemoved(sbn: StatusBarNotification?) {
        val pkg = sbn?.packageName ?: return
        if (pkg !in allowedPackages) return
        val title = sbn.notification?.extras?.getCharSequence(Notification.EXTRA_TITLE)?.toString()?.trim() ?: return

        if (activeTargetTitle.isNotEmpty() && title.equals(activeTargetTitle, ignoreCase = true)) {
            if (pendingJob?.isActive == true) {
                pendingJob?.cancel()
                synchronized(messageBuffer) { messageBuffer.clear() }
                val prefs = getSharedPreferences("wa_gemini_prefs", Context.MODE_PRIVATE)
                writeLog(prefs, "Пауза: ты открыл чат вручную, автоответ отменён.")
            }
        }
    }

    override fun onNotificationPosted(sbn: StatusBarNotification?) {
        val pkg = sbn?.packageName ?: return
        if (pkg !in allowedPackages) return

        val prefs = getSharedPreferences("wa_gemini_prefs", Context.MODE_PRIVATE)
        if (!prefs.getBoolean("is_enabled", false)) return

        val endTime = prefs.getLong("end_time", 0L)
        if (endTime > 0L && System.currentTimeMillis() > endTime) {
            prefs.edit().putBoolean("is_enabled", false).apply()
            writeLog(prefs, "Таймер истёк — автоответчик выключен.")
            return
        }

        val extras = sbn.notification.extras
        val title = extras.getCharSequence(Notification.EXTRA_TITLE)?.toString()?.trim() ?: return
        val text = extras.getCharSequence(Notification.EXTRA_TEXT)?.toString()?.trim() ?: return
        val isGroup = extras.getBoolean(Notification.EXTRA_IS_GROUP_CONVERSATION, false)

        if (isGroup) return
        if (pkg.startsWith("org.telegram") && title.contains(":")) return

        val targetContact = prefs.getString("target_contact", "")?.trim() ?: ""
        if (targetContact.isEmpty() || !title.equals(targetContact, ignoreCase = true)) return

        val msgSignature = "${pkg}_${sbn.postTime}_$text"
        if (msgSignature == lastHandledKey) return
        lastHandledKey = msgSignature

        val replyAction = findReplyAction(sbn.notification) ?: return
        val sourceLabel = if (pkg == "com.whatsapp") "WhatsApp" else "Telegram"
        val historyKey = "${sourceLabel}_${targetContact.lowercase()}"
        activeTargetTitle = title

        synchronized(messageBuffer) {
            messageBuffer.add(text)
        }

        val humanDelayEnabled = prefs.getBoolean("human_delay", true)
        val waitMs = if (humanDelayEnabled) Random.nextLong(4000L, 9000L) else 2500L

        pendingJob?.cancel()
        pendingJob = scope.launch {
            delay(waitMs)
            val combinedText = synchronized(messageBuffer) {
                val res = messageBuffer.joinToString("\n")
                messageBuffer.clear()
                res
            }
            if (combinedText.isNotEmpty()) {
                processAndReply(prefs, sourceLabel, historyKey, combinedText, replyAction)
            }
        }
    }

    private suspend fun processAndReply(
        prefs: android.content.SharedPreferences,
        sourceLabel: String,
        historyKey: String,
        incomingText: String,
        replyAction: Notification.Action
    ) {
        val apiKey = prefs.getString("api_key", "")?.trim() ?: ""
        if (apiKey.isEmpty()) {
            writeLog(prefs, "Ошибка: не указан API Key.")
            return
        }

        val systemPrompt = prefs.getString("system_prompt", "") ?: ""
        val staircaseMode = prefs.getBoolean("staircase_mode", true)
        val history = chatHistories.getOrPut(historyKey) { mutableListOf() }

        history.add("user" to incomingText)
        while (history.size > 12) {
            history.removeAt(0)
        }

        val modelsQueue = listOf(
            "gemini-3.8-flash",
            "gemini-4-hydrogen",
            "gemini-4-neon",
            "gemini-3.7-flash",
            "gemini-3.6-flash",
            "gemini-3.5-flash",
            "gemini-3.5-flash-lite",
            "gemini-4-argon",
            "gemini-4-carbon"
        )

        var finalReply: String? = null
        var usedModel = ""
        var lastError = ""

        for ((index, modelName) in modelsQueue.withIndex()) {
            val (reply, errorDetail, code) = callGeminiApi(apiKey, modelName, systemPrompt, history)
            if (!reply.isNullOrBlank()) {
                finalReply = reply
                usedModel = modelName
                break
            }
            lastError = errorDetail

            if (code == 429 || code == 503 || code == 404 || code == -1) {
                if (index < modelsQueue.lastIndex) delay(800)
            } else {
                break
            }
        }

        if (!finalReply.isNullOrBlank()) {
            history.add("model" to finalReply)

            val parts = if (staircaseMode) {
                splitIntoStaircaseBubbles(finalReply)
            } else {
                listOf(finalReply)
            }

            for ((idx, bubble) in parts.withIndex()) {
                sendReplyViaNotification(replyAction, bubble)
                if (idx < parts.lastIndex) {
                    delay(Random.nextLong(900L, 1500L))
                }
            }

            writeLog(prefs, "[$sourceLabel | $usedModel]\nВходящее: $incomingText\nБот: ${parts.joinToString(" / ")}")
        } else {
            writeLog(prefs, "[$sourceLabel] Ошибка API: $lastError")
        }
    }

    private fun splitIntoStaircaseBubbles(text: String): List<String> {
        val byLines = text.lines().map { it.trim() }.filter { it.isNotEmpty() }
        if (byLines.size in 2..3) return byLines
        if (byLines.size > 3) {
            return listOf(byLines[0], byLines[1], byLines.drop(2).joinToString(" "))
        }
        return listOf(text.trim())
    }

    private fun callGeminiApi(
        apiKey: String,
        modelName: String,
        systemPrompt: String,
        history: List<Pair<String, String>>
    ): Triple<String?, String, Int> {
        return try {
            val url = URL("https://generativelanguage.googleapis.com/v1beta/models/$modelName:generateContent?key=$apiKey")
            val conn = (url.openConnection() as HttpURLConnection).apply {
                requestMethod = "POST"
                setRequestProperty("Content-Type", "application/json; charset=UTF-8")
                setRequestProperty("x-goog-api-key", apiKey)
                setRequestProperty("Connection", "close")
                connectTimeout = 45000
                readTimeout = 45000
                doOutput = true
            }

            val contentsArray = JSONArray()
            for ((role, msg) in history) {
                val partObj = JSONObject().put("text", msg)
                val partsArr = JSONArray().put(partObj)
                contentsArray.put(JSONObject().put("role", role).put("parts", partsArr))
            }

            val rootJson = JSONObject().apply {
                if (systemPrompt.isNotBlank()) {
                    val sysPart = JSONObject().put("text", systemPrompt)
                    put("systemInstruction", JSONObject().put("parts", JSONArray().put(sysPart)))
                }
                put("contents", contentsArray)
            }

            OutputStreamWriter(conn.outputStream, Charsets.UTF_8).use { writer ->
                writer.write(rootJson.toString())
            }

            val code = conn.responseCode
            if (code in 200..299) {
                val responseStr = conn.inputStream.bufferedReader().use { it.readText() }
                val jsonResponse = JSONObject(responseStr)
                val candidates = jsonResponse.optJSONArray("candidates")
                if (candidates == null || candidates.length() == 0) {
                    return Triple(null, "Ответ заблокирован фильтром безопасности.", code)
                }
                val content = candidates.getJSONObject(0).optJSONObject("content")
                val parts = content?.optJSONArray("parts")
                if (parts == null || parts.length() == 0) {
                    return Triple(null, "Пустой ответ (сработал фильтр безопасности).", code)
                }
                val text = parts.getJSONObject(0).getString("text").trim()
                Triple(text, "", code)
            } else {
                val errBody = conn.errorStream?.bufferedReader()?.use { it.readText() } ?: "Нет описания"
                Triple(null, "HTTP $code ($modelName): $errBody", code)
            }
        } catch (e: Exception) {
            Triple(null, "Сеть/VPN (${e.javaClass.simpleName}): ${e.message}", -1)
        }
    }

    private fun findReplyAction(notification: Notification): Notification.Action? {
        val actions = notification.actions ?: return null
        for (action in actions) {
            val remoteInputs = action.remoteInputs
            if (!remoteInputs.isNullOrEmpty()) {
                return action
            }
        }
        return null
    }

    private fun sendReplyViaNotification(action: Notification.Action, replyText: String) {
        try {
            val intent = Intent()
            val bundle = Bundle()
            for (remoteInput in action.remoteInputs) {
                bundle.putCharSequence(remoteInput.resultKey, replyText)
            }
            RemoteInput.addResultsToIntent(action.remoteInputs, intent, bundle)
            action.actionIntent.send(this, 0, intent)
        } catch (e: Exception) {
            e.printStackTrace()
        }
    }

    private fun writeLog(prefs: android.content.SharedPreferences, text: String) {
        prefs.edit().putString("last_log", text).apply()
    }

    override fun onDestroy() {
        super.onDestroy()
        scope.cancel()
    }
}

class QuickTileService : TileService() {

    override fun onStartListening() {
        super.onStartListening()
        updateTileState()
    }

    override fun onClick() {
        super.onClick()
        val prefs = getSharedPreferences("wa_gemini_prefs", Context.MODE_PRIVATE)
        val newState = !prefs.getBoolean("is_enabled", false)
        val endTime = if (newState) System.currentTimeMillis() + 30 * 60_000L else 0L

        prefs.edit()
            .putBoolean("is_enabled", newState)
            .putLong("end_time", endTime)
            .putString(
                "last_log",
                if (newState) "Включено из шторки на 30 минут." else "Выключено из шторки."
            )
            .apply()

        updateTileState()
    }

    private fun updateTileState() {
        val tile = qsTile ?: return
        val prefs = getSharedPreferences("wa_gemini_prefs", Context.MODE_PRIVATE)
        val enabled = prefs.getBoolean("is_enabled", false)
        tile.state = if (enabled) Tile.STATE_ACTIVE else Tile.STATE_INACTIVE
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            tile.subtitle = if (enabled) "Вкл (30 мин)" else "Выкл"
        }
        tile.updateTile()
    }
}

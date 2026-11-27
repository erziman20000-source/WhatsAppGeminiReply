package com.erziman.wareply

import android.app.Notification
import android.app.RemoteInput
import android.content.Context
import android.content.Intent
import android.os.Bundle
import android.service.notification.NotificationListenerService
import android.service.notification.StatusBarNotification
import kotlinx.coroutines.*
import org.json.JSONArray
import org.json.JSONObject
import java.io.OutputStreamWriter
import java.net.HttpURLConnection
import java.net.URL

class WhatsAppReplyService : NotificationListenerService() {

    private val scope = CoroutineScope(Dispatchers.IO + SupervisorJob())
    private var pendingJob: Job? = null
    private val messageBuffer = mutableListOf<String>()
    private var lastHandledKey: String = ""

    companion object {
        private val chatHistory = mutableListOf<Pair<String, String>>()

        fun clearHistory() {
            chatHistory.clear()
        }
    }

    override fun onNotificationPosted(sbn: StatusBarNotification?) {
        if (sbn == null || sbn.packageName != "com.whatsapp") return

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

        val targetContact = prefs.getString("target_contact", "")?.trim() ?: ""
        if (targetContact.isEmpty() || !title.equals(targetContact, ignoreCase = true)) return

        val msgSignature = "${sbn.postTime}_$text"
        if (msgSignature == lastHandledKey) return
        lastHandledKey = msgSignature

        val replyAction = findReplyAction(sbn.notification) ?: return

        synchronized(messageBuffer) {
            messageBuffer.add(text)
        }

        pendingJob?.cancel()
        pendingJob = scope.launch {
            delay(2500)
            val combinedText = synchronized(messageBuffer) {
                val res = messageBuffer.joinToString("\n")
                messageBuffer.clear()
                res
            }
            if (combinedText.isNotEmpty()) {
                processAndReply(prefs, combinedText, replyAction)
            }
        }
    }

    private fun processAndReply(
        prefs: android.content.SharedPreferences,
        incomingText: String,
        replyAction: Notification.Action
    ) {
        val apiKey = prefs.getString("api_key", "")?.trim() ?: ""
        if (apiKey.isEmpty()) {
            writeLog(prefs, "Ошибка: не указан API Key.")
            return
        }

        val systemPrompt = prefs.getString("system_prompt", "") ?: ""

        chatHistory.add("user" to incomingText)
        while (chatHistory.size > 10) {
            chatHistory.removeAt(0)
        }

        val (reply, errorDetail) = callGeminiApi(apiKey, systemPrompt, chatHistory)
        if (!reply.isNullOrBlank()) {
            chatHistory.add("model" to reply)
            sendReplyViaNotification(replyAction, reply)
            writeLog(prefs, "Входящее: $incomingText\nБот: $reply")
        } else {
            writeLog(prefs, "Ошибка API: $errorDetail")
        }
    }

    private fun callGeminiApi(
        apiKey: String,
        systemPrompt: String,
        history: List<Pair<String, String>>
    ): Pair<String?, String> {
        return try {
            val url = URL("https://generativelanguage.googleapis.com/v1beta/models/gemini-2.5-flash:generateContent?key=$apiKey")
            val conn = (url.openConnection() as HttpURLConnection).apply {
                requestMethod = "POST"
                setRequestProperty("Content-Type", "application/json; charset=UTF-8")
                setRequestProperty("x-goog-api-key", apiKey)
                connectTimeout = 15000
                readTimeout = 15000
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
                    return null to "Ответ заблокирован фильтром безопасности."
                }
                val content = candidates.getJSONObject(0).optJSONObject("content")
                val parts = content?.optJSONArray("parts")
                if (parts == null || parts.length() == 0) {
                    return null to "Пустой ответ (сработал фильтр безопасности)."
                }
                val text = parts.getJSONObject(0).getString("text").trim()
                text to ""
            } else {
                val errBody = conn.errorStream?.bufferedReader()?.use { it.readText() } ?: "Нет описания"
                null to "HTTP $code: $errBody"
            }
        } catch (e: Exception) {
            null to "Сеть/VPN: ${e.message}"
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

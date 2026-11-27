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
        val history = chatHistories.getOrPut(historyKey) { mutableListOf() }

        history.add("user" to incomingText)
        while (history.size > 10) {
            history.removeAt(0)
        }

        val modelsQueue = mutableListOf("gemini-3.8-flash", "gemini-3.8-flash")
        var discoveredFallbacks = false

        var finalReply: String? = null
        var usedModel = "gemini-3.8-flash"
        var lastError = ""

        var index = 0
        while (index < modelsQueue.size) {
            val modelName = modelsQueue[index]
            val (reply, errorDetail, code) = callGeminiApi(apiKey, modelName, systemPrompt, history)
            if (!reply.isNullOrBlank()) {
                finalReply = reply
                usedModel = modelName
                break
            }
            lastError = errorDetail

            if (code == 503 || code == 429 || code == -1) {
                if (!discoveredFallbacks && index >= 1) {
                    discoveredFallbacks = true
                    val dynamicModels = discoverFallbackModels(apiKey)
                    for (m in dynamicModels) {
                        if (m != "gemini-3.8-flash" && m !in modelsQueue) {
                            modelsQueue.add(m)
                        }
                    }
                }
                index++
                if (index < modelsQueue.size) delay(2500)
            } else {
                break
            }
        }

        if (!finalReply.isNullOrBlank()) {
            history.add("model" to finalReply)
            sendReplyViaNotification(replyAction, finalReply)
            writeLog(prefs, "[$sourceLabel | $usedModel]\nВходящее: $incomingText\nБот: $finalReply")
        } else {
            writeLog(prefs, "[$sourceLabel] Ошибка API: $lastError")
        }
    }

    private fun discoverFallbackModels(apiKey: String): List<String> {
        return try {
            val url = URL("https://generativelanguage.googleapis.com/v1beta/models?key=$apiKey")
            val conn = (url.openConnection() as HttpURLConnection).apply {
                requestMethod = "GET"
                setRequestProperty("x-goog-api-key", apiKey)
                setRequestProperty("Connection", "close")
                connectTimeout = 20000
                readTimeout = 20000
            }
            if (conn.responseCode in 200..299) {
                val body = conn.inputStream.bufferedReader().use { it.readText() }
                val models = JSONObject(body).optJSONArray("models") ?: return emptyList()
                val candidates = mutableListOf<String>()
                for (i in 0 until models.length()) {
                    val m = models.getJSONObject(i)
                    val methods = m.optJSONArray("supportedGenerationMethods")?.toString() ?: ""
                    if (methods.contains("generateContent")) {
                        val name = m.getString("name").removePrefix("models/")
                        if (name.contains("gemini") && !name.contains("embedding") && !name.contains("image") && !name.contains("tts")) {
                            candidates.add(name)
                        }
                    }
                }
                candidates.take(4)
            } else {
                emptyList()
            }
        } catch (_: Exception) {
            emptyList()
        }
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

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
import java.util.concurrent.ConcurrentHashMap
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
        private val modelCooldownUntil = ConcurrentHashMap<String, Long>()
        private var cachedGroqModels: List<String> = emptyList()

        fun clearHistory() {
            chatHistories.clear()
            modelCooldownUntil.clear()
            cachedGroqModels = emptyList()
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
        val waitMs = if (humanDelayEnabled) Random.nextLong(2500L, 5000L) else 1000L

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

        val isGroq = apiKey.startsWith("gsk_")
        val systemPrompt = prefs.getString("system_prompt", "") ?: ""
        val staircaseMode = prefs.getBoolean("staircase_mode", true)
        val history = chatHistories.getOrPut(historyKey) { mutableListOf() }

        history.add("user" to incomingText)
        while (history.size > 8) {
            history.removeAt(0)
        }

        val allModels = if (isGroq) {
            if (cachedGroqModels.isEmpty()) {
                cachedGroqModels = fetchGroqChatModels(apiKey)
            }
            cachedGroqModels.ifEmpty {
                listOf("llama-3.3-70b-versatile", "llama-3.1-8b-instant")
            }
        } else {
            listOf(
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
        }

        val now = System.currentTimeMillis()
        var activeQueue = allModels.filter { (modelCooldownUntil[it] ?: 0L) <= now }
        if (activeQueue.isEmpty()) {
            modelCooldownUntil.clear()
            activeQueue = allModels
        }

        var usedModel = ""
        var lastError = ""
        var sentParts: List<String> = emptyList()
        var fullReplyText = ""
        var firstBubbleSec = ""
        val startTime = System.currentTimeMillis()

        for ((index, modelName) in activeQueue.withIndex()) {
            val result = if (isGroq) {
                streamGroqApi(
                    apiKey = apiKey,
                    modelName = modelName,
                    systemPrompt = systemPrompt,
                    history = history,
                    staircaseMode = staircaseMode,
                    startTime = startTime,
                    onBubbleReady = { bubble -> sendReplyViaNotification(replyAction, bubble) }
                )
            } else {
                streamGeminiApi(
                    apiKey = apiKey,
                    modelName = modelName,
                    systemPrompt = systemPrompt,
                    history = history,
                    staircaseMode = staircaseMode,
                    startTime = startTime,
                    onBubbleReady = { bubble -> sendReplyViaNotification(replyAction, bubble) }
                )
            }

            if (result.fullText.isNotBlank()) {
                fullReplyText = result.fullText
                sentParts = result.sentBubbles
                usedModel = modelName
                firstBubbleSec = result.firstBubbleSec
                break
            }

            lastError = result.errorDetail
            when (result.httpCode) {
                429 -> modelCooldownUntil[modelName] = System.currentTimeMillis() + 5 * 60_000L
                404 -> modelCooldownUntil[modelName] = System.currentTimeMillis() + 6 * 60 * 60_000L
                503, -1 -> modelCooldownUntil[modelName] = System.currentTimeMillis() + 2 * 60_000L
            }

            if (result.httpCode == 429 || result.httpCode == 503 || result.httpCode == 404 || result.httpCode == -1) {
                if (index < activeQueue.lastIndex) delay(200)
            } else {
                break
            }
        }

        if (fullReplyText.isNotBlank()) {
            history.add("model" to fullReplyText)
            val totalSec = String.format("%.1f", (System.currentTimeMillis() - startTime) / 1000.0)
            val timingTag = if (firstBubbleSec.isNotEmpty()) "1-й: ${firstBubbleSec}с | всё: ${totalSec}с" else "${totalSec}с"
            val providerTag = if (isGroq) "Groq" else "Gemini"
            writeLog(prefs, "[$sourceLabel | $providerTag: $usedModel | $timingTag]\nВходящее: $incomingText\nБот: ${sentParts.joinToString(" / ")}")
        } else {
            writeLog(prefs, "[$sourceLabel] Ошибка API: $lastError")
        }
    }

    private data class StreamResult(
        val fullText: String,
        val sentBubbles: List<String>,
        val firstBubbleSec: String,
        val errorDetail: String,
        val httpCode: Int
    )

    private fun fetchGroqChatModels(apiKey: String): List<String> {
        return try {
            val url = URL("https://api.groq.com/openai/v1/models")
            val conn = (url.openConnection() as HttpURLConnection).apply {
                requestMethod = "GET"
                setRequestProperty("Authorization", "Bearer $apiKey")
                connectTimeout = 8000
                readTimeout = 8000
            }
            if (conn.responseCode !in 200..299) return emptyList()

            val body = conn.inputStream.bufferedReader().use { it.readText() }
            val data = JSONObject(body).optJSONArray("data") ?: return emptyList()
            val excluded = listOf("whisper", "tts", "guard", "prompt-guard", "playai", "distil-whisper", "orpheus")
            val models = mutableListOf<String>()

            for (i in 0 until data.length()) {
                val id = data.getJSONObject(i).optString("id", "").trim()
                if (id.isNotEmpty() && excluded.none { id.contains(it, ignoreCase = true) }) {
                    models.add(id)
                }
            }
            models.sortedBy { id ->
                when {
                    id.contains("llama", ignoreCase = true) -> 0
                    id.contains("qwen", ignoreCase = true) -> 1
                    id.contains("gemma", ignoreCase = true) -> 2
                    else -> 3
                }
            }
        } catch (_: Exception) {
            emptyList()
        }
    }

    private fun streamGroqApi(
        apiKey: String,
        modelName: String,
        systemPrompt: String,
        history: List<Pair<String, String>>,
        staircaseMode: Boolean,
        startTime: Long,
        onBubbleReady: (String) -> Unit
    ): StreamResult {
        return try {
            val url = URL("https://api.groq.com/openai/v1/chat/completions")
            val conn = (url.openConnection() as HttpURLConnection).apply {
                requestMethod = "POST"
                setRequestProperty("Content-Type", "application/json; charset=UTF-8")
                setRequestProperty("Authorization", "Bearer $apiKey")
                connectTimeout = 10000
                readTimeout = 12000
                doOutput = true
            }

            val messagesArray = JSONArray()
            if (systemPrompt.isNotBlank()) {
                messagesArray.put(JSONObject().put("role", "system").put("content", systemPrompt))
            }
            for ((role, msg) in history) {
                val groqRole = if (role == "model") "assistant" else "user"
                messagesArray.put(JSONObject().put("role", groqRole).put("content", msg))
            }

            val rootJson = JSONObject().apply {
                put("model", modelName)
                put("messages", messagesArray)
                put("max_tokens", 150)
                put("temperature", 0.7)
                put("stream", true)
            }

            OutputStreamWriter(conn.outputStream, Charsets.UTF_8).use { writer ->
                writer.write(rootJson.toString())
            }

            val code = conn.responseCode
            if (code !in 200..299) {
                val errBody = conn.errorStream?.bufferedReader()?.use { it.readText() } ?: "Нет описания"
                return StreamResult("", emptyList(), "", "HTTP $code ($modelName): $errBody", code)
            }

            val fullBuilder = StringBuilder()
            val lineBuffer = StringBuilder()
            val sentBubbles = mutableListOf<String>()
            var firstBubbleSec = ""

            conn.inputStream.bufferedReader(Charsets.UTF_8).use { reader ->
                var line: String?
                while (reader.readLine().also { line = it } != null) {
                    val trimmed = line?.trim() ?: continue
                    if (!trimmed.startsWith("data:")) continue

                    val jsonStr = trimmed.removePrefix("data:").trim()
                    if (jsonStr.isEmpty() || jsonStr == "[DONE]") continue

                    try {
                        val chunk = JSONObject(jsonStr)
                        val choices = chunk.optJSONArray("choices") ?: continue
                        if (choices.length() == 0) continue
                        val delta = choices.getJSONObject(0).optJSONObject("delta") ?: continue
                        val piece = delta.optString("content", "")
                        if (piece.isEmpty()) continue

                        fullBuilder.append(piece)
                        lineBuffer.append(piece)

                        if (staircaseMode && sentBubbles.size < 2) {
                            while (sentBubbles.size < 2) {
                                val nlIdx = lineBuffer.indexOf("\n")
                                if (nlIdx == -1) break

                                val readyLine = lineBuffer.substring(0, nlIdx).trim()
                                lineBuffer.delete(0, nlIdx + 1)

                                if (readyLine.isNotEmpty()) {
                                    if (firstBubbleSec.isEmpty()) {
                                        firstBubbleSec = String.format("%.1f", (System.currentTimeMillis() - startTime) / 1000.0)
                                    }
                                    onBubbleReady(readyLine)
                                    sentBubbles.add(readyLine)
                                }
                            }
                        }
                    } catch (_: Exception) {
                    }
                }
            }

            val remaining = if (staircaseMode) {
                lineBuffer.toString().lines().map { it.trim() }.filter { it.isNotEmpty() }.joinToString(" ")
            } else {
                fullBuilder.toString().trim()
            }

            if (remaining.isNotEmpty()) {
                if (firstBubbleSec.isEmpty()) {
                    firstBubbleSec = String.format("%.1f", (System.currentTimeMillis() - startTime) / 1000.0)
                }
                onBubbleReady(remaining)
                sentBubbles.add(remaining)
            }

            val fullText = fullBuilder.toString().trim()
            if (fullText.isEmpty()) {
                StreamResult("", emptyList(), "", "Пустой ответ от Groq.", code)
            } else {
                StreamResult(fullText, sentBubbles, firstBubbleSec, "", code)
            }
        } catch (e: Exception) {
            StreamResult("", emptyList(), "", "Сеть/VPN Groq (${e.javaClass.simpleName}): ${e.message}", -1)
        }
    }

    private fun streamGeminiApi(
        apiKey: String,
        modelName: String,
        systemPrompt: String,
        history: List<Pair<String, String>>,
        staircaseMode: Boolean,
        startTime: Long,
        onBubbleReady: (String) -> Unit
    ): StreamResult {
        return try {
            val url = URL("https://generativelanguage.googleapis.com/v1beta/models/$modelName:streamGenerateContent?alt=sse&key=$apiKey")
            val conn = (url.openConnection() as HttpURLConnection).apply {
                requestMethod = "POST"
                setRequestProperty("Content-Type", "application/json; charset=UTF-8")
                setRequestProperty("x-goog-api-key", apiKey)
                connectTimeout = 12000
                readTimeout = 15000
                doOutput = true
            }

            val contentsArray = JSONArray()
            for ((role, msg) in history) {
                val partObj = JSONObject().put("text", msg)
                val partsArr = JSONArray().put(partObj)
                contentsArray.put(JSONObject().put("role", role).put("parts", partsArr))
            }

            val generationConfig = JSONObject().apply {
                put("maxOutputTokens", 150)
            }

            val rootJson = JSONObject().apply {
                if (systemPrompt.isNotBlank()) {
                    val sysPart = JSONObject().put("text", systemPrompt)
                    put("systemInstruction", JSONObject().put("parts", JSONArray().put(sysPart)))
                }
                put("contents", contentsArray)
                put("generationConfig", generationConfig)
            }

            OutputStreamWriter(conn.outputStream, Charsets.UTF_8).use { writer ->
                writer.write(rootJson.toString())
            }

            val code = conn.responseCode
            if (code !in 200..299) {
                val errBody = conn.errorStream?.bufferedReader()?.use { it.readText() } ?: "Нет описания"
                return StreamResult("", emptyList(), "", "HTTP $code ($modelName): $errBody", code)
            }

            val fullBuilder = StringBuilder()
            val lineBuffer = StringBuilder()
            val sentBubbles = mutableListOf<String>()
            var firstBubbleSec = ""

            conn.inputStream.bufferedReader(Charsets.UTF_8).use { reader ->
                var line: String?
                while (reader.readLine().also { line = it } != null) {
                    val trimmed = line?.trim() ?: continue
                    if (!trimmed.startsWith("data:")) continue

                    val jsonStr = trimmed.removePrefix("data:").trim()
                    if (jsonStr.isEmpty() || jsonStr == "[DONE]") continue

                    try {
                        val chunk = JSONObject(jsonStr)
                        val candidates = chunk.optJSONArray("candidates") ?: continue
                        if (candidates.length() == 0) continue
                        val content = candidates.getJSONObject(0).optJSONObject("content") ?: continue
                        val parts = content.optJSONArray("parts") ?: continue
                        if (parts.length() == 0) continue

                        val piece = parts.getJSONObject(0).optString("text", "")
                        if (piece.isEmpty()) continue

                        fullBuilder.append(piece)
                        lineBuffer.append(piece)

                        if (staircaseMode && sentBubbles.size < 2) {
                            while (sentBubbles.size < 2) {
                                val nlIdx = lineBuffer.indexOf("\n")
                                if (nlIdx == -1) break

                                val readyLine = lineBuffer.substring(0, nlIdx).trim()
                                lineBuffer.delete(0, nlIdx + 1)

                                if (readyLine.isNotEmpty()) {
                                    if (firstBubbleSec.isEmpty()) {
                                        firstBubbleSec = String.format("%.1f", (System.currentTimeMillis() - startTime) / 1000.0)
                                    }
                                    onBubbleReady(readyLine)
                                    sentBubbles.add(readyLine)
                                }
                            }
                        }
                    } catch (_: Exception) {
                    }
                }
            }

            val remaining = if (staircaseMode) {
                lineBuffer.toString().lines().map { it.trim() }.filter { it.isNotEmpty() }.joinToString(" ")
            } else {
                fullBuilder.toString().trim()
            }

            if (remaining.isNotEmpty()) {
                if (firstBubbleSec.isEmpty()) {
                    firstBubbleSec = String.format("%.1f", (System.currentTimeMillis() - startTime) / 1000.0)
                }
                onBubbleReady(remaining)
                sentBubbles.add(remaining)
            }

            val fullText = fullBuilder.toString().trim()
            if (fullText.isEmpty()) {
                StreamResult("", emptyList(), "", "Пустой ответ (фильтр безопасности).", code)
            } else {
                StreamResult(fullText, sentBubbles, firstBubbleSec, "", code)
            }
        } catch (e: Exception) {
            StreamResult("", emptyList(), "", "Сеть/VPN (${e.javaClass.simpleName}): ${e.message}", -1)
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

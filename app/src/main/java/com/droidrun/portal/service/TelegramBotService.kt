package com.droidrun.portal.service

import android.util.Log
import com.droidrun.portal.agent.GeminiAgent
import com.droidrun.portal.config.ConfigManager
import kotlinx.coroutines.*
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.Response
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.RequestBody.Companion.toRequestBody
import org.json.JSONObject
import java.io.IOException
import java.util.concurrent.TimeUnit
import java.util.Collections

class TelegramBotService(
    private val service: DroidrunAccessibilityService,
    private val configManager: ConfigManager
) {

    companion object {
        private const val TAG = "TelegramBotService"
        private const val ACTION_DELAY_MS = 2000L // Time to wait after an action
    }

    private val client = OkHttpClient.Builder()
        .readTimeout(60, TimeUnit.SECONDS)
        .build()

    private val geminiAgent = GeminiAgent(configManager)
    private var job: Job? = null
    private var isRunning = false
    private var lastUpdateId = 0L

    // Agent execution control
    private var isAgentBusy = false
    private var agentJob: Job? = null

    fun start() {
        if (isRunning) return
        isRunning = true
        job = CoroutineScope(Dispatchers.IO).launch {
            Log.i(TAG, "Telegram Bot Service started")
            while (isActive && isRunning) {
                try {
                    pollUpdates()
                } catch (e: Exception) {
                    Log.e(TAG, "Error in polling loop", e)
                    delay(5000)
                }
            }
        }
    }

    fun stop() {
        isRunning = false
        job?.cancel()
        agentJob?.cancel()
        Log.i(TAG, "Telegram Bot Service stopped")
    }

    private suspend fun pollUpdates() {
        val token = configManager.telegramBotToken
        if (token.startsWith("YOUR_") || token.isBlank()) {
            Log.w(TAG, "Telegram Token not set. Pausing polling.")
            delay(10000)
            return
        }

        val url = "https://api.telegram.org/bot$token/getUpdates?offset=${lastUpdateId + 1}&timeout=10"

        try {
            val request = Request.Builder().url(url).build()
            client.newCall(request).execute().use { response ->
                if (!response.isSuccessful) {
                    Log.e(TAG, "Telegram Poll Failed: ${response.code}")
                    delay(5000)
                    return
                }

                val body = response.body?.string() ?: return
                val json = JSONObject(body)
                if (json.getBoolean("ok")) {
                    val result = json.getJSONArray("result")
                    for (i in 0 until result.length()) {
                        val update = result.getJSONObject(i)
                        val updateId = update.getLong("update_id")
                        lastUpdateId = updateId

                        if (update.has("message")) {
                            handleMessage(update.getJSONObject("message"))
                        }
                    }
                }
            }
        } catch (e: IOException) {
            Log.e(TAG, "Network error polling Telegram", e)
            delay(5000)
        }
    }

    private suspend fun handleMessage(message: JSONObject) {
        val chatId = message.getJSONObject("chat").getLong("id")
        val fromId = message.optJSONObject("from")?.optLong("id")
        val text = message.optString("text", "")

        val allowedUserId = configManager.telegramAllowedUserId
        if (allowedUserId.isNotBlank()) {
            val allowedIdLong = allowedUserId.toLongOrNull()
            if (allowedIdLong != null && fromId != null && fromId != allowedIdLong) {
                Log.w(TAG, "Ignored message from unauthorized user: $fromId")
                return
            }
        }

        if (text.isEmpty()) return

        // Handle /stop command specifically
        if (text.trim().equals("/stop", ignoreCase = true)) {
            if (isAgentBusy) {
                agentJob?.cancel()
                sendMessage(chatId, "Agent process stopped by user.")
                isAgentBusy = false
            } else {
                sendMessage(chatId, "No active agent process to stop.")
            }
            return
        }

        if (isAgentBusy) {
            sendMessage(chatId, "I am currently busy executing a task. Send /stop to cancel.")
            return
        }

        sendMessage(chatId, "Received goal: $text. Starting autonomous agent (max 50 steps)...")
        isAgentBusy = true

        agentJob = CoroutineScope(Dispatchers.IO).launch {
            try {
                runAgentLoop(chatId, text)
            } finally {
                isAgentBusy = false
                agentJob = null
            }
        }
    }

    private suspend fun runAgentLoop(chatId: Long, goal: String) {
        var stepCount = 0
        val maxSteps = 50 // Increased for continuous tasks
        val history = Collections.synchronizedList(mutableListOf<JSONObject>())

        while (stepCount < maxSteps && currentCoroutineContext().isActive) {
            stepCount++

            // Wait for UI to settle
            delay(ACTION_DELAY_MS)

            val stateJson = try {
                 val elements = withContext(Dispatchers.Main) {
                     service.getVisibleElements()
                 }

                 // Convert elements to JSON for Gemini
                 val elementsJson = org.json.JSONArray()
                 elements.forEach { node ->
                     val nodeJson = JSONObject()
                     nodeJson.put("text", node.text)
                     nodeJson.put("contentDescription", node.nodeInfo.contentDescription)
                     nodeJson.put("className", node.className)
                     nodeJson.put("bounds", "${node.rect.centerX()},${node.rect.centerY()} (w:${node.rect.width()}, h:${node.rect.height()})")
                     // Simplified rect for model understanding
                     nodeJson.put("rect", JSONObject().apply {
                         put("left", node.rect.left)
                         put("top", node.rect.top)
                         put("right", node.rect.right)
                         put("bottom", node.rect.bottom)
                     })
                     elementsJson.put(nodeJson)
                 }

                 val root = JSONObject()
                 root.put("elements", elementsJson)

                 val phoneState = withContext(Dispatchers.Main) {
                     service.getPhoneState()
                 }
                 root.put("activity", phoneState.activityName)
                 root.put("package", phoneState.packageName)

                 root
            } catch (e: Exception) {
                Log.e(TAG, "Error getting state", e)
                sendMessage(chatId, "Error reading screen state.")
                return
            }

            // Ask Gemini with history
            val decision = geminiAgent.decideNextStep(goal, stateJson, history)
            val actionType = decision.optString("action")

            // Record into history
            history.add(JSONObject().apply {
                put("step", stepCount)
                put("action_decision", decision)
                put("screen_context_summary", "Package: ${stateJson.optString("package")}, Activity: ${stateJson.optString("activity")}")
            })

            // Limit history size to keep context small? (optional, maybe last 10 steps)
            if (history.size > 10) {
                history.removeAt(0)
            }

            if (actionType == "status") {
                val status = decision.optString("status")
                val msg = decision.optString("message")
                if (status == "success") {
                    sendMessage(chatId, "Task Completed: $msg")
                    return
                } else if (status == "failure") {
                    sendMessage(chatId, "Task Failed: $msg")
                    return
                } else {
                    // Continue/Wait
                    Log.d(TAG, "Agent waiting: $msg")
                    // If it's just a wait, maybe we loop again.
                    // But we should verify if the model intends to stop or just wait.
                    // 'continue' means keep going.
                }
            }

            // Execute Action
            if (actionType != "status") {
                sendMessage(chatId, "Executing: $actionType (${decision.optString("reason")})")
            }

            withContext(Dispatchers.Main) {
                // ActionDispatcher handles the parsing of params from the decision JSON
                service.getActionDispatcher().dispatch(actionType, decision)
            }
        }

        if (currentCoroutineContext().isActive) {
            sendMessage(chatId, "Stopped after $maxSteps steps. Task limit reached.")
        } else {
             sendMessage(chatId, "Agent loop cancelled.")
        }
    }

    private fun sendMessage(chatId: Long, text: String) {
        val token = configManager.telegramBotToken
        if (token.startsWith("YOUR_")) return

        val url = "https://api.telegram.org/bot$token/sendMessage"
        val json = JSONObject().apply {
            put("chat_id", chatId)
            put("text", text)
        }

        val request = Request.Builder()
            .url(url)
            .post(json.toString().toRequestBody("application/json".toMediaType()))
            .build()

        try {
            client.newCall(request).execute().close()
        } catch (e: Exception) {
            Log.e(TAG, "Failed to send message", e)
        }
    }
}

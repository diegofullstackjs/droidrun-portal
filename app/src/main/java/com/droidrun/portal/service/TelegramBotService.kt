package com.droidrun.portal.service

import android.util.Log
import com.droidrun.portal.agent.GeminiAgent
import com.droidrun.portal.config.ConfigManager
import kotlinx.coroutines.*
import kotlin.coroutines.coroutineContext
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.Response
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.RequestBody.Companion.toRequestBody
import org.json.JSONObject
import java.io.IOException
import java.util.concurrent.TimeUnit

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
    private var currentAgentJob: Job? = null
    private var isRunning = false
    private var lastUpdateId = 0L

    // Simple state to prevent handling multiple users at once for MVP
    private var isAgentBusy = false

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
        Log.i(TAG, "Telegram Bot Service stopped")
    }

    private suspend fun pollUpdates() {
        val token = configManager.telegramBotToken
        if (token.startsWith("YOUR_") || token.isBlank()) {
            // Log once every while? For now just pause.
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
                // Ignore messages from unauthorized users
                Log.w(TAG, "Ignored message from unauthorized user: $fromId")
                return
            }
        }

        if (text.isEmpty()) return

        // Command handling
        if (text.startsWith("/")) {
            when (text.trim().lowercase()) {
                "/start" -> {
                    sendMessage(chatId, "Welcome to Droidrun Portal Bot!\n" +
                            "I can control your Android device autonomously using Gemini AI.\n" +
                            "Send me a goal like 'Open Chrome and search for news' or 'Reply to the last WhatsApp message'.\n" +
                            "Commands:\n" +
                            "/start - Show this message\n" +
                            "/help - Show help\n" +
                            "/stop - Stop the current agent task")
                    return
                }
                "/help" -> {
                    sendMessage(chatId, "Help:\n" +
                            "1. Ensure Droidrun Portal service is enabled in Accessibility Settings.\n" +
                            "2. Ensure Gemini API Key is set in the app settings.\n" +
                            "3. Send a text describing what you want me to do.\n" +
                            "4. Use /stop to cancel a running task.")
                    return
                }
                "/stop" -> {
                    if (isAgentBusy) {
                        currentAgentJob?.cancel()
                        isAgentBusy = false
                        sendMessage(chatId, "Agent stopped.")
                    } else {
                        sendMessage(chatId, "No agent task is currently running.")
                    }
                    return
                }
            }
        }

        if (isAgentBusy) {
            sendMessage(chatId, "I am currently busy executing a task. Send /stop to cancel.")
            return
        }

        sendMessage(chatId, "Received goal: $text. Starting autonomous agent...")
        isAgentBusy = true

        // Launch a separate coroutine for the agent loop so we can continue polling if needed
        currentAgentJob = CoroutineScope(Dispatchers.IO).launch {
            try {
                runAgentLoop(chatId, text)
            } catch (e: CancellationException) {
                Log.i(TAG, "Agent loop cancelled")
            } catch (e: Exception) {
                Log.e(TAG, "Agent loop error", e)
                sendMessage(chatId, "Agent encountered an error: ${e.message}")
            } finally {
                isAgentBusy = false
                currentAgentJob = null
            }
        }
    }

    private suspend fun runAgentLoop(chatId: Long, goal: String) {
        var stepCount = 0
        val maxSteps = 100 // Increased limit for continuous execution

        while (stepCount < maxSteps && coroutineContext.isActive) {
            stepCount++

            // Wait for UI to settle before taking state
            // If it's the first step, maybe we don't need to wait?
            // Better to wait if we just launched something.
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

            // Ask Gemini
            val decision = geminiAgent.decideNextStep(goal, stateJson)
            val actionType = decision.optString("action")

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
                    continue
                }
            }

            // Execute Action
            sendMessage(chatId, "Executing: $actionType (${decision.optString("reason")})")

            withContext(Dispatchers.Main) {
                // ActionDispatcher handles the parsing of params from the decision JSON
                service.getActionDispatcher().dispatch(actionType, decision)
            }
        }

        sendMessage(chatId, "Stopped after $maxSteps steps. Task incomplete.")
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

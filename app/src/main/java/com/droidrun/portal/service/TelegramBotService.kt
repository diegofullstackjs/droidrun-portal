package com.droidrun.portal.service

import android.util.Log
import com.droidrun.portal.agent.GeminiAgent
import com.droidrun.portal.config.ConfigManager
import kotlinx.coroutines.*
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.Response
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.MultipartBody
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
    private var isRunning = false
    private var lastUpdateId = 0L
    private var agentJob: Job? = null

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

        when {
            text.startsWith("/start") || text.startsWith("/help") -> {
                val helpText = """
                    🤖 Droidrun Autonomous Agent

                    Send me any goal (e.g. "Reply to the last WhatsApp message") and I will try to execute it.

                    Commands:
                    /stop - Stop the current agent task
                    /screenshot - Take a screenshot
                    /help - Show this help
                """.trimIndent()
                sendMessage(chatId, helpText)
                return
            }
            text.startsWith("/stop") -> {
                if (isAgentBusy && agentJob?.isActive == true) {
                    agentJob?.cancel()
                    sendMessage(chatId, "🛑 Agent task stopped.")
                } else {
                    sendMessage(chatId, "No task is currently running.")
                }
                return
            }
            text.startsWith("/screenshot") -> {
                sendScreenshot(chatId)
                return
            }
        }

        if (isAgentBusy) {
            sendMessage(chatId, "⚠️ I am currently busy executing a task. Please wait or use /stop.")
            return
        }

        sendMessage(chatId, "🚀 Received goal: $text. Starting autonomous agent...")
        isAgentBusy = true

        // Launch a separate coroutine for the agent loop so we can continue polling if needed
        agentJob = CoroutineScope(Dispatchers.IO).launch {
            try {
                runAgentLoop(chatId, text)
            } finally {
                isAgentBusy = false
            }
        }
    }

    private suspend fun runAgentLoop(chatId: Long, goal: String) {
        var stepCount = 0
        val maxSteps = 50 // Increased limit for continuous execution

        while (stepCount < maxSteps && kotlin.coroutines.coroutineContext.isActive) {
            stepCount++

            // Wait for UI to settle before taking state
            delay(ACTION_DELAY_MS)

            var stateJson: JSONObject? = null
            var retryCount = 0

            // Retry logic for state retrieval
            while (stateJson == null && retryCount < 3 && kotlin.coroutines.coroutineContext.isActive) {
                try {
                    stateJson = withContext(Dispatchers.Main) {
                        val elements = service.getVisibleElements()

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

                        val phoneState = service.getPhoneState()
                        root.put("activity", phoneState.activityName)
                        root.put("package", phoneState.packageName)

                        root
                    }
                } catch (e: Exception) {
                    Log.w(TAG, "Error getting state (attempt ${retryCount + 1})", e)
                    retryCount++
                    delay(1000)
                }
            }

            if (stateJson == null) {
                sendMessage(chatId, "⚠️ Error reading screen state after multiple attempts. Aborting.")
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

    private fun sendScreenshot(chatId: Long) {
        val token = configManager.telegramBotToken
        if (token.startsWith("YOUR_")) return

        CoroutineScope(Dispatchers.IO).launch {
            try {
                val base64 = withContext(Dispatchers.Main) {
                    val future = service.takeScreenshotBase64(hideOverlay = false)
                    try {
                        future.get(5, TimeUnit.SECONDS)
                    } catch (e: Exception) {
                        null
                    }
                }

                if (base64 == null || base64.startsWith("error")) {
                    sendMessage(chatId, "Failed to take screenshot.")
                    return@launch
                }

                val imageBytes = android.util.Base64.decode(base64, android.util.Base64.DEFAULT)

                val requestBody = MultipartBody.Builder()
                    .setType(MultipartBody.FORM)
                    .addFormDataPart("chat_id", chatId.toString())
                    .addFormDataPart(
                        "photo",
                        "screenshot.png",
                        imageBytes.toRequestBody("image/png".toMediaType())
                    )
                    .build()

                val request = Request.Builder()
                    .url("https://api.telegram.org/bot$token/sendPhoto")
                    .post(requestBody)
                    .build()

                client.newCall(request).execute().close()
            } catch (e: Exception) {
                Log.e(TAG, "Failed to send screenshot", e)
                sendMessage(chatId, "Failed to send screenshot: ${e.message}")
            }
        }
    }
}

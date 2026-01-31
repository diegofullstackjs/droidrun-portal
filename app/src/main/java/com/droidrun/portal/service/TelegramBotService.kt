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
    private var agentJob: Job? = null
    private var isRunning = false
    private var lastUpdateId = 0L

    // Simple state to prevent handling multiple users at once for MVP
    private var isAgentBusy = false

    private fun stopAgentLoop() {
        if (isAgentBusy) {
            agentJob?.cancel()
            isAgentBusy = false
            Log.i(TAG, "Agent loop stopped manually.")
        }
    }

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
        stopAgentLoop()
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

        if (text.startsWith("/stop")) {
            if (isAgentBusy) {
                stopAgentLoop()
                sendMessage(chatId, "Agent stopped.")
            } else {
                sendMessage(chatId, "Agent is not running.")
            }
            return
        }

        if (isAgentBusy) {
            sendMessage(chatId, "I am currently busy executing a task. Send /stop to cancel.")
            return
        }

        sendMessage(chatId, "Received goal: $text. Starting autonomous agent...")
        isAgentBusy = true

        // Launch a separate coroutine for the agent loop so we can continue polling if needed
        agentJob = CoroutineScope(Dispatchers.IO).launch {
            try {
                runAgentLoop(chatId, text)
            } catch (e: CancellationException) {
                Log.i(TAG, "Agent job cancelled")
            } catch (e: Exception) {
                Log.e(TAG, "Error in agent loop", e)
                sendMessage(chatId, "Error: ${e.message}")
            } finally {
                isAgentBusy = false
            }
        }
    }

    private suspend fun getInstalledApps(): org.json.JSONArray {
        return withContext(Dispatchers.Main) {
            val pm = service.packageManager
            val intent = android.content.Intent(android.content.Intent.ACTION_MAIN, null).apply {
                addCategory(android.content.Intent.CATEGORY_LAUNCHER)
            }
            val apps = if (android.os.Build.VERSION.SDK_INT >= android.os.Build.VERSION_CODES.TIRAMISU) {
                pm.queryIntentActivities(intent, android.content.pm.PackageManager.ResolveInfoFlags.of(0L))
            } else {
                @Suppress("DEPRECATION")
                pm.queryIntentActivities(intent, 0)
            }

            val jsonArray = org.json.JSONArray()
            for (resolveInfo in apps) {
                try {
                    val appInfo = resolveInfo.activityInfo
                    val label = resolveInfo.loadLabel(pm).toString()
                    val packageName = appInfo.packageName
                    val item = JSONObject().apply {
                        put("label", label)
                        put("package", packageName)
                    }
                    jsonArray.put(item)
                } catch (e: Exception) {
                    // Ignore
                }
            }
            jsonArray
        }
    }

    private suspend fun runAgentLoop(chatId: Long, goal: String) {
        var stepCount = 0
        val maxSteps = 100 // Increased for continuous execution

        // Fetch installed apps once at the start
        val installedApps = getInstalledApps()

        while (stepCount < maxSteps && currentCoroutineContext().isActive) {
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
            val decision = geminiAgent.decideNextStep(goal, stateJson, installedApps)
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

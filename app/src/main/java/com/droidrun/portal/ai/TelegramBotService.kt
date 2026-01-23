package com.droidrun.portal.ai

import android.util.Log
import com.droidrun.portal.api.ApiHandler
import com.droidrun.portal.api.ApiResponse
import com.droidrun.portal.config.ConfigManager
import com.droidrun.portal.service.ActionDispatcher
import kotlinx.coroutines.*
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import okhttp3.MediaType.Companion.toMediaType
import org.json.JSONObject
import java.io.IOException
import java.util.concurrent.TimeUnit

class TelegramBotService(
    private val configManager: ConfigManager,
    private val apiHandler: ApiHandler,
    private val actionDispatcher: ActionDispatcher
) {

    companion object {
        private const val TAG = "TelegramBotService"
        private const val POLLING_INTERVAL_MS = 2000L
    }

    private var job: Job? = null
    private val scope = CoroutineScope(Dispatchers.IO + SupervisorJob())
    private val client = OkHttpClient.Builder()
        .connectTimeout(30, TimeUnit.SECONDS)
        .readTimeout(30, TimeUnit.SECONDS)
        .build()

    private var lastUpdateId = 0L
    private var geminiAgent: GeminiAgent? = null

    fun start() {
        if (job?.isActive == true) return

        val token = configManager.telegramBotToken
        val apiKey = configManager.geminiApiKey

        if (token.isBlank() || apiKey.isBlank()) {
            Log.e(TAG, "Cannot start Telegram Bot: Missing tokens")
            return
        }

        geminiAgent = GeminiAgent(apiKey)
        Log.i(TAG, "Starting Telegram Bot Service")

        job = scope.launch {
            while (isActive) {
                try {
                    pollUpdates(token)
                } catch (e: Exception) {
                    Log.e(TAG, "Error polling updates", e)
                }
                delay(POLLING_INTERVAL_MS)
            }
        }
    }

    fun stop() {
        Log.i(TAG, "Stopping Telegram Bot Service")
        job?.cancel()
        job = null
    }

    private suspend fun pollUpdates(token: String) {
        val offset = lastUpdateId + 1
        val url = "https://api.telegram.org/bot$token/getUpdates?offset=$offset&timeout=10"

        try {
            val request = Request.Builder().url(url).build()
            val response = client.newCall(request).execute()

            if (!response.isSuccessful) {
                Log.e(TAG, "Telegram poll failed: ${response.code}")
                response.close()
                return
            }

            val body = response.body?.string() ?: return
            val json = JSONObject(body)

            if (json.optBoolean("ok")) {
                val results = json.optJSONArray("result") ?: return
                for (i in 0 until results.length()) {
                    val update = results.getJSONObject(i)
                    val updateId = update.optLong("update_id")
                    if (updateId >= lastUpdateId) {
                        lastUpdateId = updateId + 1
                        processUpdate(update, token)
                    }
                }
            }
        } catch (e: IOException) {
            Log.e(TAG, "Network error polling Telegram", e)
        }
    }

    private suspend fun processUpdate(update: JSONObject, token: String) {
        val message = update.optJSONObject("message") ?: return
        val text = message.optString("text")
        val chatId = message.optJSONObject("chat")?.optLong("id") ?: return

        if (text.isNotBlank()) {
            Log.d(TAG, "Received message: $text from $chatId")
            handleCommand(chatId, text, token)
        }
    }

    private suspend fun handleCommand(chatId: Long, goal: String, token: String) {
        sendMessage(chatId, "Thinking...", token)

        val currentGoal = goal
        var steps = 0
        val maxSteps = 15 // Safety limit

        while (steps < maxSteps) {
            // 1. Get Screen State
            val stateResponse = apiHandler.getStateFull(filter = true) // Filter small elements to reduce token count
            val screenState = when (stateResponse) {
                is ApiResponse.RawObject -> stateResponse.json.toString()
                is ApiResponse.Success -> stateResponse.data.toString()
                else -> "{}"
            }

            // 2. Ask Gemini
            val actionJsonString = geminiAgent?.generateAction(currentGoal, screenState) ?: "{}"
            Log.d(TAG, "Gemini proposed: $actionJsonString")

            val actionJson = try {
                JSONObject(actionJsonString)
            } catch (e: Exception) {
                Log.e(TAG, "Failed to parse Gemini response", e)
                sendMessage(chatId, "Error: I got confused.", token)
                return
            }

            val actionName = actionJson.optString("action")
            val reason = actionJson.optString("reasoning")

            if (reason.isNotBlank()) {
                // Optional: verbose mode, maybe log it
                Log.i(TAG, "Reason: $reason")
            }

            if (actionName == "done") {
                val message = actionJson.optJSONObject("params")?.optString("message") ?: "Task completed."
                sendMessage(chatId, message, token)
                return
            }

            if (actionName == "error") {
                 val message = actionJson.optJSONObject("params")?.optString("message") ?: "Unknown error"
                 sendMessage(chatId, "Error: $message", token)
                 return
            }

            // 3. Execute Action
            val params = actionJson.optJSONObject("params") ?: JSONObject()

            // Dispatch expects "/action/name" or "name"
            val response = actionDispatcher.dispatch(actionName, params, ActionDispatcher.Origin.WEBSOCKET_LOCAL)

            if (response is ApiResponse.Error) {
                Log.e(TAG, "Action failed: ${response.message}")
                // Continue loop, maybe next action will fix it or Gemini will realize
            }

            delay(3000) // Wait for UI to settle
            steps++
        }

        sendMessage(chatId, "Stopped after $maxSteps steps.", token)
    }

    private fun sendMessage(chatId: Long, text: String, token: String) {
        scope.launch {
            try {
                val url = "https://api.telegram.org/bot$token/sendMessage"
                val json = JSONObject().apply {
                    put("chat_id", chatId)
                    put("text", text)
                }

                val body = json.toString().toRequestBody("application/json".toMediaType())
                val request = Request.Builder().url(url).post(body).build()
                client.newCall(request).execute().close()
            } catch (e: Exception) {
                Log.e(TAG, "Failed to send Telegram message", e)
            }
        }
    }
}

package com.droidrun.portal.ai

import android.util.Log
import com.droidrun.portal.api.ApiHandler
import com.droidrun.portal.service.ActionDispatcher
import kotlinx.coroutines.*
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.RequestBody.Companion.toRequestBody
import org.json.JSONArray
import org.json.JSONObject
import java.io.IOException
import java.util.concurrent.atomic.AtomicBoolean
import android.util.Base64
import com.droidrun.portal.api.ApiResponse

class TelegramBotService(
    private val token: String,
    private val geminiApiKey: String,
    private val actionDispatcher: ActionDispatcher,
    private val apiHandler: ApiHandler
) {
    private val client = OkHttpClient()
    private var lastUpdateId = 0L
    private val isRunning = AtomicBoolean(false)
    private var job: Job? = null
    private val scope = CoroutineScope(Dispatchers.IO + SupervisorJob())
    private val geminiAgent = GeminiAgent(geminiApiKey)

    fun start() {
        if (isRunning.getAndSet(true)) return
        Log.i(TAG, "Starting Telegram Bot Service")

        job = scope.launch {
            while (isRunning.get()) {
                try {
                    val updates = getUpdates(lastUpdateId + 1)
                    if (updates.length() > 0) {
                        for (i in 0 until updates.length()) {
                            val update = updates.getJSONObject(i)
                            lastUpdateId = update.optLong("update_id")
                            processUpdate(update)
                        }
                    }
                } catch (e: Exception) {
                    Log.e(TAG, "Error polling updates: ${e.message}")
                    delay(5000)
                }
                delay(1000)
            }
        }
    }

    fun stop() {
        Log.i(TAG, "Stopping Telegram Bot Service")
        isRunning.set(false)
        job?.cancel()
    }

    private fun getUpdates(offset: Long): JSONArray {
        // Use timeout to avoid frequent polling if no updates
        val url = "https://api.telegram.org/bot$token/getUpdates?offset=$offset&timeout=10"
        val request = Request.Builder().url(url).build()

        client.newCall(request).execute().use { response ->
            if (!response.isSuccessful) throw IOException("Unexpected code $response")
            val body = response.body?.string() ?: return JSONArray()
            val json = JSONObject(body)
            return json.optJSONArray("result") ?: JSONArray()
        }
    }

    private fun sendMessage(chatId: Long, text: String) {
        val url = "https://api.telegram.org/bot$token/sendMessage"
        val json = JSONObject().apply {
            put("chat_id", chatId)
            put("text", text)
        }
        val mediaType = "application/json; charset=utf-8".toMediaType()
        val requestBody = json.toString().toRequestBody(mediaType)
        val request = Request.Builder().url(url).post(requestBody).build()

        try {
            client.newCall(request).execute().close()
        } catch (e: Exception) {
            Log.e(TAG, "Error sending message: ${e.message}")
        }
    }

    private suspend fun processUpdate(update: JSONObject) {
        val message = update.optJSONObject("message") ?: return
        val text = message.optString("text")
        val chatId = message.optLong("chat", JSONObject()).optLong("id")

        if (text.isEmpty() || chatId == 0L) return

        Log.d(TAG, "Received message: $text from $chatId")
        sendMessage(chatId, "Thinking...")

        processCommandLoop(chatId, text)
    }

    private suspend fun processCommandLoop(chatId: Long, initialPrompt: String) {
        var currentPrompt = initialPrompt
        var isTaskDone = false
        var iterations = 0
        val maxIterations = 20

        while (!isTaskDone && iterations < maxIterations) {
            iterations++

            // Get Screen State
            val stateResponse = apiHandler.getStateFull(false)
            val stateJsonString = when(stateResponse) {
                is ApiResponse.Success -> stateResponse.data.toString()
                is ApiResponse.RawObject -> stateResponse.json.toString()
                else -> "{}"
            }

            // Ask Gemini
            val actionJsonString = geminiAgent.generateAction(currentPrompt, stateJsonString)
            Log.d(TAG, "Gemini Action: $actionJsonString")

            try {
                val actionJson = JSONObject(actionJsonString)
                val actionType = actionJson.optString("action")
                val params = actionJson.optJSONObject("params") ?: JSONObject()
                val message = params.optString("message")
                val thought = params.optString("thought")

                if (thought.isNotEmpty()) {
                    sendMessage(chatId, "Thought: $thought")
                }

                if (actionType == "done") {
                    sendMessage(chatId, "Done: $message")
                    isTaskDone = true
                    break
                }

                if (actionType == "think") {
                     // Just a thought step, continue loop
                     // But if we don't change the state or prompt, it might loop.
                     // Assuming 'think' implies the agent is just processing.
                     // We will delay and continue.
                     delay(1000)
                     continue
                }

                // Translate "input_text" to "input" with base64
                if (actionType == "input_text") {
                    val inputText = params.optString("text")
                    val clear = params.optBoolean("clear", true)
                    val base64Text = Base64.encodeToString(inputText.toByteArray(), Base64.DEFAULT)

                    val inputParams = JSONObject().apply {
                        put("base64_text", base64Text)
                        put("clear", clear)
                    }
                    actionDispatcher.dispatch("input", inputParams)
                    sendMessage(chatId, "Executed: Input text")
                } else {
                    val dispatchResult = actionDispatcher.dispatch(actionType, params)
                    sendMessage(chatId, "Executed: $actionType")
                }

                // Update prompt for next iteration
                currentPrompt = "$initialPrompt (Last action: $actionType executed)"

                // Wait for UI to settle
                delay(2000)

            } catch (e: Exception) {
                Log.e(TAG, "Error executing action", e)
                sendMessage(chatId, "Error: ${e.message}")
                // Don't stop on error, maybe the agent can recover?
                // But for now, let's stop to avoid loops.
                isTaskDone = true
            }
        }

        if (iterations >= maxIterations) {
            sendMessage(chatId, "Task stopped: Max iterations reached.")
        }
    }

    companion object {
        private const val TAG = "TelegramBotService"
    }
}

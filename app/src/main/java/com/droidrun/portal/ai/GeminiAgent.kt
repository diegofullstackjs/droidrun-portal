package com.droidrun.portal.ai

import android.util.Log
import com.google.ai.client.generativeai.GenerativeModel
import com.google.ai.client.generativeai.type.content
import com.google.ai.client.generativeai.type.generationConfig
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.json.JSONObject

class GeminiAgent(private val apiKey: String) {

    companion object {
        private const val TAG = "GeminiAgent"
    }

    private val model = GenerativeModel(
        modelName = "gemini-1.5-flash",
        apiKey = apiKey,
        generationConfig = generationConfig {
            temperature = 0.4f
            topK = 32
            topP = 1f
            maxOutputTokens = 4096
        }
    )

    suspend fun generateAction(goal: String, screenState: String): String = withContext(Dispatchers.IO) {
        try {
            val systemPrompt = """
                You are an autonomous AI agent controlling an Android device.
                Your goal is to help the user by executing actions on the device.

                You have access to the current screen state (Accessibility Tree).

                The user will provide a GOAL. You must analyze the screen state and decide the next single action to achieve that goal.

                Return ONLY a valid JSON object with the following structure:
                {
                    "action": "ACTION_NAME",
                    "params": { ... },
                    "reasoning": "Explanation of why you chose this action"
                }

                Available Actions:
                1. TAP(x, y): Tap at coordinates.
                   JSON: { "action": "tap", "params": { "x": 100, "y": 200 } }

                2. INPUT(text, clear=true): Input text into focused or found field.
                   JSON: { "action": "input", "params": { "text": "hello", "clear": true } }

                3. SWIPE(startX, startY, endX, endY): Swipe on screen.
                   JSON: { "action": "swipe", "params": { "startX": 100, "startY": 500, "endX": 100, "endY": 100 } }

                4. HOME: Go to home screen.
                   JSON: { "action": "global", "params": { "action": 2 } } (Action 2 is HOME)

                5. BACK: Go back.
                   JSON: { "action": "global", "params": { "action": 1 } } (Action 1 is BACK)

                6. OPEN(package): Open an app.
                   JSON: { "action": "app", "params": { "package": "com.whatsapp" } }

                7. DONE: Task completed or cannot proceed.
                   JSON: { "action": "done", "params": { "message": "Task completed" } }

                If the user asks a question that requires internet search, use the browser.

                GOAL: $goal

                CURRENT SCREEN STATE:
                $screenState
            """.trimIndent()

            val response = model.generateContent(systemPrompt)
            val responseText = response.text ?: ""

            cleanJson(responseText)
        } catch (e: Exception) {
            Log.e(TAG, "Error generating action", e)
            JSONObject().apply {
                put("action", "error")
                put("params", JSONObject().put("message", e.message))
            }.toString()
        }
    }

    private fun cleanJson(text: String): String {
        var cleaned = text.trim()
        if (cleaned.startsWith("```json")) {
            cleaned = cleaned.substring(7)
        } else if (cleaned.startsWith("```")) {
            cleaned = cleaned.substring(3)
        }

        if (cleaned.endsWith("```")) {
            cleaned = cleaned.substring(0, cleaned.length - 3)
        }
        return cleaned.trim()
    }
}

package com.droidrun.portal.ai

import android.util.Log
import com.google.ai.client.generativeai.GenerativeModel
import com.google.ai.client.generativeai.type.generationConfig
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.json.JSONObject

class GeminiAgent(private val apiKey: String) {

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

    private val systemPrompt = """
        You are an AI agent controlling an Android device via Droidrun Portal.
        You will receive the user's prompt and the current screen state (accessibility tree).

        Your goal is to execute the user's request by outputting a JSON object representing the action to take.

        Available Actions:
        1. TAP: { "action": "tap", "params": { "x": int, "y": int } }
        2. SWIPE: { "action": "swipe", "params": { "startX": int, "startY": int, "endX": int, "endY": int, "duration": int } }
        3. INPUT TEXT: { "action": "input_text", "params": { "text": "string", "clear": boolean } } (I will handle base64 encoding for you)
        4. PRESS KEY: { "action": "key", "params": { "key_code": int } } (Home=3, Back=4, Enter=66, Del=67)
        5. OPEN APP: { "action": "app", "params": { "package": "com.example.package" } }
        6. GLOBAL ACTION: { "action": "global", "params": { "action": int } } (1=Back, 2=Home, 3=Recents, 4=Notifications)
        7. GET STATE: { "action": "state", "params": { "filter": boolean } } (Use this to inspect screen again if needed)
        8. DONE: { "action": "done", "params": { "message": "Task completed" } } (When you have finished the task)
        9. THINK: { "action": "think", "params": { "thought": "reasoning..." } } (If you need to reason before acting, or just to update status)

        Return ONLY a single valid JSON object. Do not include markdown formatting like ```json ... ```.
    """.trimIndent()

    suspend fun generateAction(userPrompt: String, screenState: String): String = withContext(Dispatchers.IO) {
        try {
            val fullPrompt = """
                $systemPrompt

                USER PROMPT: $userPrompt

                SCREEN STATE:
                $screenState
            """.trimIndent()

            val response = model.generateContent(fullPrompt)
            var text = response.text ?: return@withContext "{ \"action\": \"done\", \"params\": { \"message\": \"Error: No response from AI\" } }"

            // Extract JSON object
            val startIndex = text.indexOf('{')
            val endIndex = text.lastIndexOf('}')
            if (startIndex != -1 && endIndex != -1 && endIndex > startIndex) {
                text = text.substring(startIndex, endIndex + 1)
            } else {
                 // Fallback cleanup if braces not found (unlikely given prompt)
                 text = text.replace("```json", "").replace("```", "").trim()
            }

            return@withContext text
        } catch (e: Exception) {
            Log.e("GeminiAgent", "Error generating action", e)
            return@withContext "{ \"action\": \"done\", \"params\": { \"message\": \"Error: ${e.message}\" } }"
        }
    }
}

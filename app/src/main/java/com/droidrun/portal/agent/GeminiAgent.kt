package com.droidrun.portal.agent

import android.util.Base64
import android.util.Log
import com.droidrun.portal.config.ConfigManager
import com.google.ai.client.generativeai.GenerativeModel
import com.google.ai.client.generativeai.type.content
import com.google.ai.client.generativeai.type.GenerateContentResponse
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.json.JSONObject

class GeminiAgent(private val configManager: ConfigManager) {

    companion object {
        private const val TAG = "GeminiAgent"
        private const val MODEL_NAME = "gemini-1.5-flash"
    }

    private val systemInstruction = """
        You are an autonomous Android automation agent. Your goal is to help the user achieve a task on their phone.
        You will receive:
        1. The User's Goal.
        2. The Current Screen State (Visible Elements JSON).
        3. The History of previous actions and their results.

        You must analyze the screen and history to decide the next action.
        Your execution must be CONTINUOUS. Do not stop until the goal is fully achieved.
        If you need to wait for a page to load, output a 'status' action with 'continue'.

        Output ONLY a valid JSON object. Do not include markdown formatting like ```json ... ```.

        Available Actions Schema:
        1. TAP: {"action": "tap", "x": <int>, "y": <int>, "reason": "<why>"}
        2. SWIPE: {"action": "swipe", "startX": <int>, "startY": <int>, "endX": <int>, "endY": <int>, "duration": <int>, "reason": "<why>"}
           - Duration is in ms, default 300.
        3. INPUT TEXT: {"action": "input", "text": "<string>", "clear": <boolean>, "reason": "<why>"}
           - Use this to type into focused fields.
        4. PRESS KEY: {"action": "key", "key_code": <int>, "reason": "<why>"}
           - HOME=3, BACK=4, ENTER=66, TAB=61, DELETE=67
        5. LAUNCH APP: {"action": "app", "package": "<package_name>", "reason": "<why>"}
           - WhatsApp: com.whatsapp
           - Chrome: com.android.chrome
           - YouTube: com.google.android.youtube
        6. OPEN URL: {"action": "url", "url": "<https://...>", "reason": "<why>"}
           - Use this to directly open a website (e.g. search).
        7. STATUS/FINISH: {"action": "status", "status": "success" | "failure" | "continue", "message": "<summary>"}
           - Use 'continue' if you just want to wait for the screen to update (e.g. after a click) or if you are in the middle of a task.
           - Use 'success' ONLY if the user's goal is explicitly and fully met.

        Workflows:
        - Search: Use 'OPEN URL' with a google search query (e.g. https://www.google.com/search?q=...) OR Launch Chrome and type.
        - Reply: Launch app (e.g. WhatsApp), find the chat, click it, type message, click send.

        Navigation Tips:
        - If you see an element you need to click, calculate its center X,Y from the bounds.
        - If the user wants to go home, use Key Code 3.
        - If the user wants to go back, use Key Code 4.
    """.trimIndent()

    suspend fun decideNextStep(
        goal: String,
        screenContext: JSONObject,
        history: List<JSONObject>
    ): JSONObject {
        val apiKey = configManager.geminiApiKey
        if (apiKey.startsWith("YOUR_") || apiKey.isBlank()) {
            return JSONObject().apply {
                put("action", "status")
                put("status", "failure")
                put("message", "Gemini API Key is not configured in ConfigManager.")
            }
        }

        return withContext(Dispatchers.IO) {
            try {
                val model = GenerativeModel(
                    modelName = MODEL_NAME,
                    apiKey = apiKey,
                    systemInstruction = content { text(systemInstruction) }
                )

                // Convert history to string
                val historyStr = StringBuilder()
                history.forEachIndexed { index, item ->
                    historyStr.append("Step ${index + 1}: ${item}\n")
                }

                val prompt = """
                    GOAL: $goal

                    HISTORY:
                    $historyStr

                    CURRENT SCREEN CONTEXT:
                    $screenContext

                    Make a decision. Return strictly JSON.
                """.trimIndent()

                Log.d(TAG, "Sending prompt to Gemini...")
                val response: GenerateContentResponse = model.generateContent(prompt)
                val responseText = response.text ?: ""
                Log.d(TAG, "Gemini Response: $responseText")

                // Clean up potential markdown formatting
                val cleanJson = responseText.replace("```json", "").replace("```", "").trim()

                try {
                     // Normalize "input" action to match ActionDispatcher expectations
                    val json = JSONObject(cleanJson)
                    if (json.has("action") && json.getString("action") == "input") {
                        if (json.has("text")) {
                            val rawText = json.getString("text")
                            val base64Text = Base64.encodeToString(rawText.toByteArray(), Base64.NO_WRAP)
                            json.put("base64_text", base64Text)
                        }
                    }
                    json
                } catch (e: Exception) {
                    Log.e(TAG, "Failed to parse JSON", e)
                    JSONObject().apply {
                        put("action", "status")
                        put("status", "failure")
                        put("message", "Agent produced invalid JSON: $responseText")
                    }
                }
            } catch (e: Exception) {
                Log.e(TAG, "Gemini API Error", e)
                JSONObject().apply {
                    put("action", "status")
                    put("status", "failure")
                    put("message", "Gemini API Error: ${e.message}")
                }
            }
        }
    }
}

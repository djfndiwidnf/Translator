package com.example.mangascreentranslator

import android.content.Context
import com.google.mediapipe.tasks.genai.llminference.LlmInference
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.util.concurrent.TimeUnit

enum class EngineMode {
    OFFLINE_LOCAL_MODEL,
    CLOUD_CLAUDE_API
}

class MangaTranslatorEngine(private val context: Context) {

    private var llmInference: LlmInference? = null
    private val httpClient = OkHttpClient.Builder()
        .connectTimeout(15, TimeUnit.SECONDS)
        .readTimeout(30, TimeUnit.SECONDS)
        .build()

    var currentMode: EngineMode = EngineMode.OFFLINE_LOCAL_MODEL
    var claudeApiKey: String = ""

    fun initOfflineModel(modelFileName: String): Boolean {
        if (modelFileName.isBlank()) return false
        val modelFile = File(context.getExternalFilesDir(null), modelFileName)
        if (!modelFile.exists()) return false

        val options = LlmInference.LlmInferenceOptions.builder()
            .setModelPath(modelFile.absolutePath)
            .setMaxTokens(1024)
            .setTemperature(0.3f)
            .build()

        llmInference?.close()
        llmInference = LlmInference.createFromOptions(context, options)
        return true
    }

    suspend fun translateBatch(japaneseLines: List<String>): List<String> = withContext(Dispatchers.IO) {
        if (japaneseLines.isEmpty()) return@withContext emptyList()

        val numberedInput = japaneseLines.mapIndexed { idx, text -> "${idx + 1}. $text" }.joinToString("\n")
        val systemPrompt = """
            너는 일본 만화 전문 번역가야. 아래 번호가 매겨진 일본어 대사들을 자연스러운 한국어 만화 대사로 번역해줘.
            규칙:
            1. 반드시 입력된 번호(1., 2., ...) 순서와 개수를 정확히 맞춰서 출력할 것.
            2. 부연 설명이나 원문 표기 없이 번역된 한국어 대사만 출력할 것.
            3. 앞뒤 대사의 문맥과 캐릭터 말투를 자연스럽게 연결할 것.
        """.trimIndent()

        val rawResponse = when (currentMode) {
            EngineMode.OFFLINE_LOCAL_MODEL -> runOfflineInference(systemPrompt, numberedInput)
            EngineMode.CLOUD_CLAUDE_API -> runClaudeApi(systemPrompt, numberedInput)
        }

        return@withContext parseNumberedResponse(rawResponse, japaneseLines.size)
    }

    private fun runOfflineInference(systemPrompt: String, input: String): String {
        val engine = llmInference ?: return "1. [오류] 오프라인 모델이 선택되지 않았습니다."
        val prompt = "<start_of_turn>user\n$systemPrompt\n\n$input<end_of_turn>\n<start_of_turn>model\n"
        return try {
            engine.generateResponse(prompt)
        } catch (e: Exception) {
            "1. [로컬 추론 오류] ${e.message}"
        }
    }

    private fun runClaudeApi(systemPrompt: String, input: String): String {
        if (claudeApiKey.isBlank()) return "1. [오류] API 키가 비어있습니다."

        val bodyJson = JSONObject().apply {
            put("model", "claude-sonnet-4-20250514")
            put("max_tokens", 1024)
            put("system", systemPrompt)
            put("messages", JSONArray().apply {
                put(JSONObject().apply {
                    put("role", "user")
                    put("content", input)
                })
            })
        }

        val request = Request.Builder()
            .url("https://api.anthropic.com/v1/messages")
            .addHeader("x-api-key", claudeApiKey)
            .addHeader("anthropic-version", "2023-06-01")
            .addHeader("content-type", "application/json")
            .post(bodyJson.toString().toRequestBody("application/json".toMediaType()))
            .build()

        return try {
            httpClient.newCall(request).execute().use { response ->
                val resText = response.body?.string() ?: return "1. [빈 응답]"
                if (!response.isSuccessful) return "1. [API 오류 ${response.code}]"
                JSONObject(resText).getJSONArray("content").getJSONObject(0).getString("text")
            }
        } catch (e: Exception) {
            "1. [네트워크 오류] ${e.message}"
        }
    }

    private fun parseNumberedResponse(raw: String, expectedCount: Int): List<String> {
        val lines = raw.lines().map { it.trim() }.filter { it.isNotEmpty() }
        val result = MutableList(expectedCount) { "" }

        for (line in lines) {
            val match = Regex("""^(\d+)\.\s*(.+)$""").find(line)
            if (match != null) {
                val index = match.groupValues[1].toIntOrNull()?.minus(1) ?: continue
                if (index in 0 until expectedCount) {
                    result[index] = match.groupValues[2]
                }
            }
        }
        return result.mapIndexed { idx, text -> text.ifBlank { lines.getOrElse(idx) { "..." } } }
    }

    fun release() {
        llmInference?.close()
    }
}

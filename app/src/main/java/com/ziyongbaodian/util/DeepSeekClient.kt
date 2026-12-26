package com.ziyongbaodian.util

import org.json.JSONArray
import org.json.JSONObject
import java.io.BufferedReader
import java.io.InputStreamReader
import java.net.HttpURLConnection
import java.net.URL
import java.nio.charset.StandardCharsets

/**
 * DeepSeek 官方 API 的最小封装：HttpURLConnection + 内置 org.json，零第三方依赖。
 *
 * - 接口：POST https://api.deepseek.com/chat/completions
 * - 鉴权：Authorization: Bearer <用户自己的 Key>
 * - 只在用户开启「AI 兜底」并填入 Key 后才会被调用；仅在本地题库未命中时发起请求。
 * - Key 只存在本机 SharedPreferences，随请求发给 DeepSeek 官方，不经过任何其他服务器。
 */
object DeepSeekClient {

    /** 服务商对话端点 */
    private const val DEEPSEEK_CHAT = "https://api.deepseek.com/chat/completions"
    private const val ZHIPU_CHAT = "https://open.bigmodel.cn/api/paas/v4/chat/completions"

    /** 服务商对话端点（按当前服务商） */
    private fun chatEndpoint(provider: String): String =
        if (provider == com.ziyongbaodian.data.Prefs.AI_PROVIDER_ZHIPU) ZHIPU_CHAT else DEEPSEEK_CHAT

    private const val CONNECT_TIMEOUT = 10_000
    private const val READ_TIMEOUT = 60_000

    /** 发给模型角色设定的最大长度，防止题干超长撑爆上下文 */
    private const val MAX_QUERY_CHARS = 1500

    private const val SYSTEM_PROMPT =
        "你是一个严谨的中文考试答题助手。用户会发给你从屏幕上识别到的题目文本，" +
            "可能包含题干和 A/B/C/D/E 等选项，也可能有识别噪声或无关文字（页头、按钮、导航等）。\n" +
            "请忽略无关文字，找到真正的题目作答。作答前先判断题型：\n" +
            "· 题目标注「多选题 / 多项选择题 / X型题」，或题目明显有多个正确答案 → 多选题\n" +
            "· 只有 对/错 两个选项 → 判断题\n" +
            "· 其余默认单选题\n" +
            "答案要求：\n" +
            "· 单选题输出一个字母\n" +
            "· 多选题必须输出所有正确选项的字母，按顺序连写（如 AC、ABD），绝不能只给一个\n" +
            "· 判断题输出 正确 或 错误\n" +
            "输出格式严格如下：\n" +
            "第一行：答案：<字母连写，如 B 或 AC；判断题输出 正确 或 错误>\n" +
            "第二行起：用不超过两句话简要说明理由。\n" +
            "如果题目信息不完整，按最可能的意图作答，并在末尾加一行：（题目信息不完整，仅供参考）"

    /** 单次请求结果：成功时 answer 非空；失败时 error 描述原因 */
    data class AiResult(val answer: String?, val error: String?)

    /**
     * 同步调用（调用方自行放到后台线程）。
     * reasoning_effort=low：答题任务简单，low 档推理快且不会耗尽 max_tokens
     * （官方思考型模型在默认 high 档下推理可能把额度耗尽导致 content 为空）。
     * @param apiKey 用户在设置里填的 DeepSeek API Key
     * @param model  官方 /models 返回的模型 id
     * @param query  屏幕上识别到的题目文本
     * @param extraNote 题型提示（如「本题为多选题…」），拼在题目文本之后
     */
    fun ask(apiKey: String, model: String, query: String, extraNote: String = ""): AiResult {
        val key = apiKey.trim()
        if (key.isEmpty()) return AiResult(null, "未配置 API Key")
        val q = if (query.length > MAX_QUERY_CHARS) query.take(MAX_QUERY_CHARS) else query
        val userText = if (extraNote.isBlank()) q else "$q\n\n$extraNote"
        val provider = com.ziyongbaodian.data.Prefs.aiProvider

        val body = JSONObject().apply {
            put("model", if (model.isBlank()) "deepseek-chat" else model)
            put("stream", false)
            put("temperature", 0.2)
            put("max_tokens", 2048)
            put("reasoning_effort", "low")
            put(
                "messages",
                JSONArray()
                    .put(JSONObject().put("role", "system").put("content", SYSTEM_PROMPT))
                    .put(JSONObject().put("role", "user").put("content", userText))
            )
        }

        var conn: HttpURLConnection? = null
        return try {
            conn = (URL(chatEndpoint(provider)).openConnection() as HttpURLConnection).apply {
                requestMethod = "POST"
                connectTimeout = CONNECT_TIMEOUT
                readTimeout = READ_TIMEOUT
                doOutput = true
                setRequestProperty("Content-Type", "application/json")
                setRequestProperty("Authorization", "Bearer $key")
                setRequestProperty("Accept", "application/json")
            }
            conn.outputStream.use { os ->
                os.write(body.toString().toByteArray(StandardCharsets.UTF_8))
                os.flush()
            }
            val code = conn.responseCode
            val text = readAll(
                if (code in 200..299) conn.inputStream else conn.errorStream
            )
            if (code !in 200..299) {
                val msg = runCatching {
                    JSONObject(text).optString("message", null)
                }.getOrNull() ?: "HTTP $code"
                AiResult(null, if (msg.isBlank()) "HTTP $code" else msg)
            } else {
                val content = JSONObject(text)
                    .optJSONArray("choices")
                    ?.optJSONObject(0)
                    ?.optJSONObject("message")
                    ?.optString("content", null)
                if (content.isNullOrBlank()) {
                    AiResult(null, "返回内容为空")
                } else {
                    AiResult(content.trim(), null)
                }
            }
        } catch (e: Exception) {
            val msg = e.message
            AiResult(null, if (msg.isNullOrBlank()) e.javaClass.simpleName else msg)
        } finally {
            conn?.disconnect()
        }
    }

    private fun readAll(stream: java.io.InputStream?): String {
        if (stream == null) return ""
        return try {
            BufferedReader(InputStreamReader(stream, StandardCharsets.UTF_8)).use { r ->
                val sb = StringBuilder()
                var line: String?
                while (r.readLine().also { line = it } != null) {
                    sb.append(line).append('\n')
                }
                sb.toString()
            }
        } catch (_: Exception) {
            ""
        }
    }

    /**
     * 拉取当前服务商可用模型列表，返回 模型id 列表 或 错误信息。
     * DeepSeek：GET /models 动态拉取官方列表；
     * 智谱：官方无通用 /models 端点，返回内置常用模型（官方文档口径）。
     */
    fun listModels(apiKey: String): Pair<List<String>?, String?> {
        val key = apiKey.trim()
        if (key.isEmpty()) return null to "未配置 API Key"
        val provider = com.ziyongbaodian.data.Prefs.aiProvider
        if (provider == com.ziyongbaodian.data.Prefs.AI_PROVIDER_ZHIPU) {
            // 智谱常用模型（官方文档口径，2026-12）：
            // glm-5.3-flash 为轻量性价比款；带 -thinking 后缀为深度思考版
            return listOf(
                "glm-5.3-flash",
                "glm-5.3-flash-thinking",
                "glm-4.6"
            ) to null
        }

        val modelsEndpoint = "https://api.deepseek.com/models"
        var conn: HttpURLConnection? = null
        return try {
            conn = (URL(modelsEndpoint).openConnection() as HttpURLConnection).apply {
                requestMethod = "GET"
                connectTimeout = CONNECT_TIMEOUT
                readTimeout = 15_000
                setRequestProperty("Authorization", "Bearer $key")
                setRequestProperty("Accept", "application/json")
            }
            val code = conn.responseCode
            val text = readAll(if (code in 200..299) conn.inputStream else conn.errorStream)
            if (code !in 200..299) {
                val msg = runCatching {
                    JSONObject(text).optString("message", null)
                }.getOrNull() ?: "HTTP $code"
                null to (if (msg.isBlank()) "HTTP $code" else msg)
            } else {
                val arr = JSONObject(text).optJSONArray("data") ?: JSONArray()
                val ids = ArrayList<String>()
                for (i in 0 until arr.length()) {
                    val id = arr.optJSONObject(i)?.optString("id", null)
                    if (!id.isNullOrBlank()) ids.add(id)
                }
                if (ids.isEmpty()) null to "官方返回列表为空" else ids.sorted() to null
            }
        } catch (e: Exception) {
            null to (e.message ?: e.javaClass.simpleName)
        } finally {
            conn?.disconnect()
        }
    }
}

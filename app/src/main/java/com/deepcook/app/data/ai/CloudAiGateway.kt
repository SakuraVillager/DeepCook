package com.deepcook.app.data.ai

import com.deepcook.app.data.cloud.CloudApi
import com.deepcook.app.data.cloud.CloudException
import com.deepcook.app.data.json
import java.io.IOException
import kotlinx.coroutines.channels.awaitClose
import kotlinx.coroutines.channels.trySendBlocking
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.callbackFlow
import kotlinx.coroutines.flow.flowOf
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonArray
import okhttp3.Call
import okhttp3.Callback
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import okhttp3.Response

/** Adapts Android's cooking and recipe prompts to the same authenticated API as the website. */
class CloudAiGateway(private val api: CloudApi?) : AiGateway {
    override fun stream(messages: List<AiMessage>): Flow<AiEvent> {
        val payload = chatPayload(messages, completion = false) ?: return flowOf(AiEvent.Failed(400))
        return events(payload, allowTruncated = true)
    }

    override suspend fun complete(messages: List<AiMessage>): String? {
        val payload = chatPayload(messages, completion = true) ?: return null
        val answer = StringBuilder()
        var done = false
        events(payload, allowTruncated = false).collect { event ->
            when (event) {
                is AiEvent.Delta -> answer.append(event.text)
                AiEvent.Done -> done = true
                else -> Unit
            }
        }
        return answer.toString().takeIf { done && it.isNotBlank() }
    }

    private fun events(payload: JsonObject, allowTruncated: Boolean): Flow<AiEvent> = callbackFlow {
        val cloud = api
        if (cloud == null) {
            trySend(AiEvent.Offline)
            close()
            return@callbackFlow
        }
        val accountId = cloud.accountId
        if (accountId == null) {
            trySend(AiEvent.Failed(401, "请先登录再使用小厨。"))
            close()
            return@callbackFlow
        }
        val request = Request.Builder()
            .url(cloud.base.trimEnd('/') + "/ai/chat")
            .header("X-DeepCook-Account", accountId)
            .header("Cache-Control", "no-store")
            .header("Accept", "application/x-ndjson")
            .post(payload.toString().toRequestBody("application/json; charset=utf-8".toMediaType()))
            .build()
        val call = cloud.http.newCall(request)
        call.enqueue(object : Callback {
            override fun onFailure(call: Call, e: IOException) {
                trySend(if (e is CloudException) AiEvent.Failed(e.status, e.message) else AiEvent.Offline)
                close()
            }

            override fun onResponse(call: Call, response: Response) {
                try {
                    response.use {
                        val body = it.body
                        if (!it.isSuccessful) {
                            val message = parseObject(it.peekBody(4096).string())?.text("error")
                            trySendBlocking(AiEvent.Failed(it.code, message))
                        } else if (body == null || body.contentType()?.subtype != "x-ndjson") {
                            trySendBlocking(AiEvent.Failed(502))
                        } else {
                            val source = body.source()
                            var hasText = false
                            while (!source.exhausted()) {
                                val line = source.readUtf8LineStrict(65_536)
                                if (line.isBlank()) continue
                                val packet = parseObject(line)
                                when (packet?.text("type")) {
                                    "start", "route" -> Unit
                                    "delta" -> {
                                        val text = packet.text("text") ?: break
                                        hasText = hasText || text.isNotBlank()
                                        if (trySendBlocking(AiEvent.Delta(text)).isFailure) return
                                    }
                                    "done" -> {
                                        val truncated = (packet["truncated"] as? JsonPrimitive)?.booleanOrNull == true
                                        val event = if (hasText && (allowTruncated || !truncated)) AiEvent.Done else AiEvent.Failed(502)
                                        trySendBlocking(event)
                                        return
                                    }
                                    "error" -> {
                                        trySendBlocking(AiEvent.Failed(503, packet.text("message")))
                                        return
                                    }
                                    else -> break
                                }
                            }
                            trySendBlocking(AiEvent.Failed(502, "小厨的回复中断了，请重试。"))
                        }
                    }
                } catch (_: IOException) {
                    trySendBlocking(AiEvent.Offline)
                } finally {
                    close()
                }
            }
        })
        awaitClose { call.cancel() }
    }
}

private fun chatPayload(messages: List<AiMessage>, completion: Boolean): JsonObject? {
    val current = messages.lastOrNull()?.takeIf { it.role == "user" }?.content?.trim()
        ?.takeIf(String::isNotEmpty) ?: return null
    val system = messages.firstOrNull()?.takeIf { it.role == "system" }?.content.orEmpty()
    val context = if (completion) current else system
        .removePrefix(PromptRules.SYSTEM).removePrefix(PromptRules.DISH).trim()
    val question = when {
        !completion -> current.takeForGateway(1000)
        system.length + current.length + 2 <= 1000 -> listOf(system, current).filter(String::isNotBlank).joinToString("\n\n")
        else -> system.takeForGateway(900) + "\n\n请按附带资料所列的字段与格式完成任务。"
    }
    val recipe = when {
        completion && system.length + current.length + 2 <= 1000 -> ""
        context.length <= 3000 -> context
        completion -> context.takeForGateway(2240) + "\n…\n" + context.takeLast(750).trimStart { it.isLowSurrogate() }
        else -> context.takeForGateway(3000)
    }
    val history = messages.drop(if (system.isNotBlank()) 1 else 0).dropLast(1).chunked(2)
        .filter { it.size == 2 && it[0].role == "user" && it[1].role == "assistant" && it.all { msg -> msg.content.isNotBlank() } }
        .takeLast(2).flatten()
    return buildJsonObject {
        put("question", question)
        if (recipe.isNotBlank()) put("recipe", recipe)
        if (history.isNotEmpty()) putJsonArray("history") {
            history.forEach { message ->
                add(buildJsonObject {
                    put("role", message.role)
                    put("content", message.content.trim().takeForGateway(750))
                })
            }
        }
    }
}

private fun String.takeForGateway(limit: Int): String = take(limit).trimEnd { it.isHighSurrogate() }

private fun parseObject(text: String): JsonObject? =
    runCatching { json.parseToJsonElement(text) as? JsonObject }.getOrNull()

private fun JsonObject.text(key: String): String? = (this[key] as? JsonPrimitive)?.contentOrNull

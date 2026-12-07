package com.deepcook.app

import com.deepcook.app.data.ai.AiEvent
import com.deepcook.app.data.ai.AiMessage
import com.deepcook.app.data.ai.CloudAiGateway
import com.deepcook.app.data.ai.PromptRules
import com.deepcook.app.data.cloud.CloudAccount
import com.deepcook.app.data.cloud.CloudApi
import com.deepcook.app.data.cloud.CloudCredentialStore
import com.deepcook.app.data.cloud.CloudCredentials
import com.deepcook.app.data.json
import com.sun.net.httpserver.HttpServer
import java.net.InetSocketAddress
import java.util.concurrent.LinkedBlockingQueue
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.junit.Assert.*
import org.junit.Test

class CloudAiGatewayTest {
    @Test fun streamsUsingTheCloudSessionAndGatewayPromptFormat() = runBlocking {
        withGateway(reply = successfulReply("加少许", "清水。")) { gateway, requests ->
            val messages = listOf(
                AiMessage.system(PromptRules.SYSTEM + "\n\n【当前步骤】煮汤"),
                AiMessage.user("第一问"), AiMessage.assistant("第一答"),
                AiMessage.user("第二问"), AiMessage.assistant("第二答"),
                AiMessage.user("第三问"), AiMessage.assistant("第三答"),
                AiMessage.user("该加多少？"),
            )
            assertEquals(listOf(AiEvent.Delta("加少许"), AiEvent.Delta("清水。"), AiEvent.Done), gateway.stream(messages).toList())
            val request = requests.remove()
            assertEquals("POST", request.method)
            assertEquals("https://deepcook.jijiz.cn", request.origin)
            assertEquals("deepcook_session=local-session", request.cookie)
            assertEquals("test-account", request.account)
            assertEquals("application/x-ndjson", request.accept)
            assertEquals("该加多少？", request.body.getValue("question").jsonPrimitive.content)
            assertEquals("【当前步骤】煮汤", request.body.getValue("recipe").jsonPrimitive.content)
            val history = request.body.getValue("history").jsonArray
            assertEquals(listOf("第二问", "第二答", "第三问", "第三答"), history.map { it.jsonObject.getValue("content").jsonPrimitive.content })
            assertEquals(setOf("question", "recipe", "history"), request.body.keys)
        }
    }

    @Test fun missingLoginDoesNotRequestTheGateway() = runBlocking {
        withGateway(reply = successfulReply("无"), signedIn = false) { gateway, requests ->
            assertEquals(listOf(AiEvent.Failed(401, "请先登录再使用小厨。")), gateway.stream(question).toList())
            assertTrue(requests.isEmpty())
        }
    }

    @Test fun preservesTheServerQuotaAndPermissionMessage() = runBlocking {
        withGateway(status = 429, reply = """{"error":"今日对话次数已用完。"}""") { gateway, requests ->
            assertEquals(listOf(AiEvent.Failed(429, "今日对话次数已用完。")), gateway.stream(question).toList())
            assertEquals(1, requests.size)
        }
    }

    @Test fun completeCollectsValidatedChunksAndKeepsLongPromptsWithinTheContract() = runBlocking {
        val longInput = "菜名：豆腐\n" + "材料".repeat(2_000) + "\n只输出 JSON 字段 amounts。"
        withGateway(reply = successfulReply("{\"amounts\":", "{}}")) { gateway, requests ->
            val messages = listOf(AiMessage.system("只输出 JSON。"), AiMessage.user(longInput))
            assertEquals("{\"amounts\":{}}", gateway.complete(messages))
            val body = requests.remove().body
            val prompt = body.getValue("question").jsonPrimitive.content
            val recipe = body.getValue("recipe").jsonPrimitive.content
            assertTrue(prompt.length <= 1000 && prompt.contains("只输出 JSON。"))
            assertTrue(recipe.length <= 3000 && recipe.startsWith("菜名：豆腐") && recipe.endsWith("字段 amounts。"))
        }
    }

    @Test fun incompleteRepliesCannotBeUsedForStructuredResults() = runBlocking {
        withGateway(reply = """{"type":"delta","text":"{\"minutes\":20}"}""" + "\n") { gateway, _ ->
            assertNull(gateway.complete(question))
        }
        withGateway(reply = successfulReply("部分结果").replace("false", "true")) { gateway, _ ->
            assertNull(gateway.complete(question))
        }
    }

    private val question = listOf(AiMessage.user("怎么做？"))

    private fun successfulReply(vararg chunks: String): String = buildString {
        appendLine("""{"type":"start","requestId":"test"}""")
        chunks.forEach { appendLine("""{"type":"delta","text":${kotlinx.serialization.json.JsonPrimitive(it)}}""") }
        appendLine("""{"type":"done","truncated":false}""")
    }

    private data class Received(
        val method: String,
        val origin: String?,
        val cookie: String?,
        val account: String?,
        val accept: String?,
        val body: JsonObject,
    )

    private suspend fun withGateway(
        reply: String,
        status: Int = 200,
        signedIn: Boolean = true,
        test: suspend (CloudAiGateway, LinkedBlockingQueue<Received>) -> Unit,
    ) {
        val requests = LinkedBlockingQueue<Received>()
        val server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
        server.createContext("/deepcook-api/v1/ai/chat") { exchange ->
            exchange.use {
                val headers = it.requestHeaders
                val body = it.requestBody.bufferedReader(Charsets.UTF_8).use { reader -> reader.readText() }
                requests.add(Received(
                    it.requestMethod, headers.getFirst("Origin"), headers.getFirst("Cookie"),
                    headers.getFirst("X-DeepCook-Account"), headers.getFirst("Accept"),
                    json.parseToJsonElement(body).jsonObject,
                ))
                it.responseHeaders.set("Content-Type", if (status == 200) "application/x-ndjson; charset=utf-8" else "application/json")
                it.sendResponseHeaders(status, 0)
                val bytes = reply.toByteArray()
                it.responseBody.use { output ->
                    bytes.asList().chunked(7).forEach { chunk ->
                        output.write(chunk.toByteArray())
                        output.flush()
                    }
                }
            }
        }
        server.start()
        val api = CloudApi(object : CloudCredentialStore {
            private var credentials = if (!signedIn) CloudCredentials() else CloudCredentials(
                cookie = "deepcook_session=local-session", expiresAt = Long.MAX_VALUE,
                account = CloudAccount("test-account", "cook", "测试"),
            )
            override fun read() = credentials
            override fun write(value: CloudCredentials) { credentials = value }
        }, "http://127.0.0.1:${server.address.port}/deepcook-api/v1")
        try {
            test(CloudAiGateway(api), requests)
        } finally {
            api.http.dispatcher.executorService.shutdown()
            api.http.connectionPool.evictAll()
            server.stop(0)
        }
    }
}

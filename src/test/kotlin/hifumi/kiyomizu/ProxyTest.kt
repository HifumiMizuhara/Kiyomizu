package hifumi.kiyomizu

import io.ktor.http.headersOf
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.*
import java.io.File
import java.nio.file.Files
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

class ProxyTest {
    private val tempDir = Files.createTempDirectory("kiyomizu-proxy-test")
    private val testDbPath = tempDir.resolve("kiyomizu_companion.db").toString()

    init {
        System.setProperty("kiyomizu.db.file", testDbPath)
    }

    private fun patch(path: String, body: JsonObject): JsonObject = runBlocking { MessagePatcher.patchJsonBody(path, body) }

    private fun resetDbFiles() {
        listOf(
            File(testDbPath),
            File("${testDbPath}-wal"),
            File("${testDbPath}-shm")
        ).forEach {
            if (it.exists()) it.delete()
        }
    }

    @AfterTest
    fun cleanupIsolatedDb() {
        System.clearProperty("kiyomizu.db.file")
        tempDir.toFile().deleteRecursively()
    }

    private fun resetConfig() {
        Config.preset = "custom"
        Config.upstream = "https://example.com"
        Config.cacheTtl = "1h"
        Config.cacheMode = "explicit"
        Config.cacheStrategy = "stable-prefix"
        Config.cacheBreakpoints = 4
        Config.memoryEnabled = false
        Config.spontaneousRecallProbability = 0.0
        Config.maxRecalledMemories = 5
        Config.injectTimestamp = "none"
    }

    @Test
    fun anthropicPresetPatchesMessagesAndHeaders() {
        resetConfig()
        Config.preset = "anthropic"
        Config.upstream = "https://api.anthropic.com"

        val request = buildJsonObject {
            put("model", "claude-sonnet-4-5")
            put("stream", true)
            put("messages", buildJsonArray {
                add(buildJsonObject {
                    put("role", "system")
                    put("content", "You are concise.")
                })
                add(buildJsonObject {
                    put("role", "user")
                    put("content", "Stable user context.")
                })
                add(buildJsonObject {
                    put("role", "assistant")
                    put("content", buildJsonArray {
                        add(buildJsonObject {
                            put("type", "thinking")
                            put("thinking", "private scratchpad")
                        })
                        add(buildJsonObject {
                            put("type", "text")
                            put("text", "Visible answer.")
                        })
                    })
                })
                add(buildJsonObject {
                    put("role", "user")
                    put("content", "Newest user message.")
                })
            })
        }

        val patched = patch("/v1/messages", request)
        assertTrue("provider" !in patched, "anthropic preset does not inject provider")
        assertTrue("cache_control" !in patched, "explicit mode keeps top-level cache_control absent")

        val messages = patched["messages"]?.jsonArray?.mapNotNull { it as? JsonObject }
        assertNotNull(messages)
        assertEquals(3, MessagePatcher.countExplicitCacheBlocks(messages), "stable prefix gets explicit breakpoints")
        assertEquals(listOf(0, 1, 2), MessagePatcher.findLoggedCacheBreakpointIndexes(messages))
        assertEquals(0, MessagePatcher.countStrippedThinkingBlocks(messages), "thinking blocks stripped")
        assertEquals("Newest user message.", messages.last()["content"]?.jsonPrimitive?.content, "dynamic tail remains untouched")

        assertEquals("/v1/messages", ProxyService.normalizeUpstreamPath("/v1/messages"))

        val adjustedHeaders = ProxyService.adjustHeadersForUpstream(
            ProxyService.cleanHeaders(headersOf("Authorization", "Bearer sk-anthropic-test"))
        )
        assertTrue(adjustedHeaders.none { it.first.equals("Authorization", ignoreCase = true) })
        assertEquals("sk-anthropic-test", adjustedHeaders.first { it.first == "x-api-key" }.second)
        assertEquals("2023-06-01", adjustedHeaders.first { it.first == "anthropic-version" }.second)
    }

    @Test
    fun anthropicAutomaticAddsTopLevelCacheControl() {
        resetConfig()
        Config.preset = "anthropic"
        Config.upstream = "https://api.anthropic.com"
        Config.cacheMode = "automatic"

        val request = buildJsonObject {
            put("model", "claude-sonnet-4-5")
            put("messages", buildJsonArray {
                add(buildJsonObject {
                    put("role", "user")
                    put("content", "Stable prompt.")
                })
                add(buildJsonObject {
                    put("role", "user")
                    put("content", "New prompt.")
                })
            })
        }

        val patched = patch("/v1/messages", request)
        val cacheControl = patched["cache_control"]?.jsonObject
        assertNotNull(cacheControl)
        assertEquals("ephemeral", cacheControl["type"]?.jsonPrimitive?.content)
        assertEquals("1h", cacheControl["ttl"]?.jsonPrimitive?.content)

        val messages = patched["messages"]?.jsonArray?.mapNotNull { it as? JsonObject }
        assertNotNull(messages)
        assertEquals(0, MessagePatcher.countExplicitCacheBlocks(messages), "automatic mode leaves block-level breakpoints alone")
    }

    @Test
    fun customPresetIsDumbPipe() {
        resetConfig()
        Config.preset = "custom"
        Config.upstream = "https://llm.example.test"

        val request = buildJsonObject {
            put("model", "gpt-4.1")
            put("provider", buildJsonObject {
                put("only", buildJsonArray { add("openai") })
            })
            put("cache_control", buildJsonObject {
                put("type", "ephemeral")
            })
            put("messages", buildJsonArray {
                add(buildJsonObject {
                    put("role", "user")
                    put("content", "Pass this through unchanged.")
                })
            })
        }

        val patched = patch("/v1/chat/completions", request)
        assertEquals(request, patched, "custom preset leaves the request body untouched")
        assertEquals("/v1/chat/completions", ProxyService.normalizeUpstreamPath("/v1/chat/completions"))

        val adjustedHeaders = ProxyService.adjustHeadersForUpstream(
            ProxyService.cleanHeaders(headersOf("Authorization", "Token raw-custom-header"))
        )
        assertEquals(listOf("Authorization" to "Token raw-custom-header"), adjustedHeaders)
    }

    @Test
    fun anthropicPresetForwardsNonBearerAuthorizationVerbatim() {
        resetConfig()
        Config.preset = "anthropic"

        // A non-Bearer Authorization (e.g. Basic) must not be stuffed into
        // x-api-key as a literal string; pass it through unchanged instead.
        val adjusted = ProxyService.adjustHeadersForUpstream(
            ProxyService.cleanHeaders(headersOf("Authorization", "Basic dXNlcjpwYXNz"))
        )
        assertTrue(adjusted.any { it.first.equals("Authorization", ignoreCase = true) && it.second == "Basic dXNlcjpwYXNz" })
        assertTrue(adjusted.none { it.first.equals("x-api-key", ignoreCase = true) })
        assertTrue(adjusted.any { it.first.equals("anthropic-version", ignoreCase = true) })
    }

    @Test
    fun anthropicPresetPreservesExistingXApiKey() {
        resetConfig()
        Config.preset = "anthropic"

        val adjusted = ProxyService.adjustHeadersForUpstream(
            ProxyService.cleanHeaders(
                headersOf(
                    "Authorization" to listOf("Bearer should-be-overridden-by-existing"),
                    "x-api-key" to listOf("explicit-key")
                )
            )
        )
        val apiKeys = adjusted.filter { it.first.equals("x-api-key", ignoreCase = true) }
        assertEquals(1, apiKeys.size, "explicit x-api-key must not be duplicated by the Authorization rewrite")
        assertEquals("explicit-key", apiKeys.single().second)
    }

    @Test
    fun cleanHeadersStripsInternalAuthHeaders() {
        val cleaned = ProxyService.cleanHeaders(
            headersOf(
                "Authorization" to listOf("Bearer upstream-key"),
                ConfigAuth.headerName to listOf("config-secret-pass"),
                "Content-Type" to listOf("application/json")
            )
        )

        assertTrue(cleaned.any { it.first == "Authorization" && it.second == "Bearer upstream-key" })
        assertTrue(cleaned.any { it.first == "Content-Type" && it.second == "application/json" })
        assertTrue(cleaned.none { it.first.equals(ConfigAuth.headerName, ignoreCase = true) })
    }

    @Test
    fun explicitCacheOmitsTtlWhenConfiguredNone() {
        resetConfig()
        Config.preset = "anthropic"
        Config.upstream = "https://api.anthropic.com"
        Config.cacheTtl = "none"

        val request = buildJsonObject {
            put("model", "claude-sonnet-4-5")
            put("messages", buildJsonArray {
                add(buildJsonObject {
                    put("role", "user")
                    put("content", "Stable prompt.")
                })
                add(buildJsonObject {
                    put("role", "user")
                    put("content", "New message.")
                })
            })
        }

        val patched = patch("/v1/messages", request)
        val messages = patched["messages"]?.jsonArray?.mapNotNull { it as? JsonObject }
        assertNotNull(messages)
        val cacheControlObj = messages[0]["content"]?.jsonArray?.get(0)?.jsonObject?.get("cache_control")?.jsonObject
        assertNotNull(cacheControlObj)
        assertEquals("ephemeral", cacheControlObj["type"]?.jsonPrimitive?.content)
        assertTrue("ttl" !in cacheControlObj, "ttl key omitted when cacheTtl is none")
    }

    @Test
    fun customChatCompletionsStillGetsCompanionInjection() {
        resetConfig()
        resetDbFiles()
        DatabaseService.initDatabase()
        DatabaseService.updateRelationshipState(50.0, 50.0, "neutral")
        Config.memoryEnabled = true

        val request = buildJsonObject {
            put("model", "openai/gpt-4.1")
            put("messages", buildJsonArray {
                add(buildJsonObject { put("role", "system"); put("content", "You are helpful.") })
                add(buildJsonObject { put("role", "user"); put("content", "Stable user context.") })
                add(buildJsonObject { put("role", "assistant"); put("content", "Stable answer.") })
                add(buildJsonObject { put("role", "user"); put("content", "Newest question.") })
            })
        }

        val patched = patch("/v1/chat/completions", request)
        val messages = patched["messages"]?.jsonArray?.mapNotNull { it as? JsonObject }
        assertNotNull(messages)
        val tailText = MessagePatcher.extractTextContent(messages.last()["content"])
        assertTrue(tailText.contains("Kiyomizu Companion Core"))
        assertTrue(tailText.endsWith("Newest question."))

        Config.memoryEnabled = false
        resetDbFiles()
    }

    @Test
    fun responsesApiGetsCompanionInjectionIntoInput() {
        resetConfig()
        resetDbFiles()
        DatabaseService.initDatabase()
        DatabaseService.updateRelationshipState(50.0, 50.0, "neutral")
        Config.memoryEnabled = true

        val request = buildJsonObject {
            put("model", "gpt-5")
            put("input", buildJsonArray {
                add(buildJsonObject {
                    put("type", "message")
                    put("role", "user")
                    put("content", buildJsonArray {
                        add(buildJsonObject {
                            put("type", "input_text")
                            put("text", "Tell me something.")
                        })
                    })
                })
            })
        }

        val patched = patch("/v1/responses", request)
        val input = patched["input"]?.jsonArray
        assertNotNull(input)
        assertEquals(2, input.size, "single-turn input gets a fresh user turn appended to preserve the stable prefix")
        val appendedContent = input[1].jsonObject["content"]?.jsonArray
        assertNotNull(appendedContent)
        assertTrue(appendedContent[0].jsonObject["text"]?.jsonPrimitive?.content?.contains("Kiyomizu Companion Core") == true)

        Config.memoryEnabled = false
        resetDbFiles()
    }

    @Test
    fun geminiGenerateContentGetsCompanionInjectionIntoParts() {
        resetConfig()
        resetDbFiles()
        DatabaseService.initDatabase()
        DatabaseService.updateRelationshipState(50.0, 50.0, "neutral")
        Config.memoryEnabled = true

        val request = buildJsonObject {
            put("contents", buildJsonArray {
                add(buildJsonObject {
                    put("role", "user")
                    put("parts", buildJsonArray {
                        add(buildJsonObject {
                            put("text", "Hello Gemini direct.")
                        })
                    })
                })
            })
        }

        val patched = patch("/v1beta/models/gemini-2.5-flash:generateContent", request)
        val contents = patched["contents"]?.jsonArray
        assertNotNull(contents)
        assertEquals(2, contents.size, "single-turn contents gets a fresh user turn appended to preserve the stable prefix")
        val appendedParts = contents[1].jsonObject["parts"]?.jsonArray
        assertNotNull(appendedParts)
        assertTrue(appendedParts[0].jsonObject["text"]?.jsonPrimitive?.content?.contains("Kiyomizu Companion Core") == true)

        Config.memoryEnabled = false
        resetDbFiles()
    }

    @Test
    fun timestampInjectionWorksAfterStablePrefix() {
        resetConfig()
        Config.injectTimestamp = "after-stable-prefix"

        val request = buildJsonObject {
            put("messages", buildJsonArray {
                add(buildJsonObject {
                    put("role", "system")
                    put("content", "System prompt.")
                })
                add(buildJsonObject {
                    put("role", "user")
                    put("content", "User message 1.")
                })
                add(buildJsonObject {
                    put("role", "assistant")
                    put("content", "Assistant message 1.")
                })
                add(buildJsonObject {
                    put("role", "user")
                    put("content", "User message 2.")
                })
            })
        }

        val patched = patch("/v1/messages", request)
        val messages = patched["messages"]?.jsonArray?.mapNotNull { it as? JsonObject }
        assertNotNull(messages)
        assertEquals(4, messages.size)

        // Since Config.cacheStrategy is stable-prefix and dynamicTailMessages is 1 (default),
        // stableEndIndex is messages.size - 1 - 1 = 2 (Assistant message 1).
        // First message after stable prefix is index 3 (User message 2).
        // So the timestamp should be prepended to index 3.
        val targetText = messages[3]["content"]?.jsonPrimitive?.content ?: ""
        assertTrue(targetText.startsWith("[Current Time:"), "Timestamp should be prepended to the message after stable prefix: $targetText")
        assertTrue(targetText.contains("User message 2."), "Original content should be retained: $targetText")

        // Other messages should not have timestamp prepended
        val systemText = messages[0]["content"]?.jsonPrimitive?.content ?: ""
        assertTrue(!systemText.startsWith("[Current Time:"), "System prompt should not have timestamp")
    }

    @Test
    fun timestampInjectionWorksAtUserMessageStart() {
        resetConfig()
        Config.injectTimestamp = "user-message-start"

        val request = buildJsonObject {
            put("messages", buildJsonArray {
                add(buildJsonObject {
                    put("role", "system")
                    put("content", "System prompt.")
                })
                add(buildJsonObject {
                    put("role", "user")
                    put("content", "User message 1.")
                })
                add(buildJsonObject {
                    put("role", "assistant")
                    put("content", "Assistant message 1.")
                })
            })
        }

        val patched = patch("/v1/messages", request)
        val messages = patched["messages"]?.jsonArray?.mapNotNull { it as? JsonObject }
        assertNotNull(messages)
        assertEquals(3, messages.size)

        // In user-message-start mode, it should find the last user message, which is index 1.
        val userText = messages[1]["content"]?.jsonPrimitive?.content ?: ""
        assertTrue(userText.startsWith("[Current Time:"), "Timestamp should be prepended to the latest user message: $userText")
        assertTrue(userText.contains("User message 1."), "Original content should be retained: $userText")

        // The assistant message at index 2 should not have it.
        val assistantText = messages[2]["content"]?.jsonPrimitive?.content ?: ""
        assertTrue(!assistantText.startsWith("[Current Time:"), "Assistant message should not have timestamp")
    }

    @Test
    fun timestampInjectionWorksWithStructuredContentArray() {
        resetConfig()
        Config.injectTimestamp = "user-message-start"

        val request = buildJsonObject {
            put("messages", buildJsonArray {
                add(buildJsonObject {
                    put("role", "user")
                    put("content", buildJsonArray {
                        add(buildJsonObject {
                            put("type", "text")
                            put("text", "User prompt text.")
                        })
                    })
                })
            })
        }

        val patched = patch("/v1/messages", request)
        val messages = patched["messages"]?.jsonArray?.mapNotNull { it as? JsonObject }
        assertNotNull(messages)
        val content = messages[0]["content"]?.jsonArray
        assertNotNull(content)
        assertEquals(2, content.size)
        val textBlock = content[0].jsonObject
        assertEquals("text", textBlock["type"]?.jsonPrimitive?.content)
        assertTrue(textBlock["text"]?.jsonPrimitive?.content?.startsWith("[Current Time:") == true)
        
        val originalBlock = content[1].jsonObject
        assertEquals("User prompt text.", originalBlock["text"]?.jsonPrimitive?.content)
    }
}

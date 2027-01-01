package com.dailysatori.service.diary

import io.ktor.client.HttpClient
import io.ktor.client.engine.mock.MockEngine
import io.ktor.client.engine.mock.respond
import io.ktor.client.engine.mock.toByteArray
import io.ktor.http.*
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.*
import kotlin.test.*

class SpeechTranscriptionApiTest {
    @Test fun customAudioPostDoesNotFollowAProviderRedirect() = runBlocking {
        val targets = mutableListOf<String>()
        HttpClient(MockEngine {
            targets += it.url.toString()
            respond("", HttpStatusCode.TemporaryRedirect, headersOf(HttpHeaders.Location, "https://elsewhere.example/"))
        }).use { client ->
            val config = SpeechConfig("compatible", "custom", "https://asr.example:9443/api", "fixture")
            assertFailsWith<SpeechTranscriptionException> {
                SpeechTranscriptionApi(client).transcribe(config, byteArrayOf(1), "fixture.wav")
            }
        }
        assertEquals(listOf("https://asr.example:9443/api/audio/transcriptions"), targets)
    }

    @Test fun compatibleHasNoImplicitEndpointAndInvalidTargetsNeverUpload() = runBlocking {
        val custom = speechProviders.single { it.id == "compatible" }.newConfig().copy(apiKey = "fixture")
        val official = speechProviders.single { it.id == "openai" }.newConfig()
        assertEquals("https://api.openai.com/v1", official.apiAddress)
        assertEquals("", custom.apiAddress)
        var sent = 0
        HttpClient(MockEngine { sent++; respond("{}", HttpStatusCode.BadRequest) }).use { client ->
            for (target in listOf("", "  ", "https://", "https:///v1", "https://:443/v1", "http://asr.example/v1",
                "https://asr.example?token=x", "https://user@asr.example", "https://asr.example:0", "https://bad host",
                "https://asr.example:000", "https://asr.example:65536", "https://..")) {
                val failure = assertFailsWith<SpeechTranscriptionException> {
                    SpeechTranscriptionApi(client).transcribe(custom.copy(apiAddress = target), byteArrayOf(1), "mock.wav")
                }
                assertEquals(TranscriptionErrorCode.CONFIG_INVALID, failure.code, target)
            }
        }
        assertEquals(0, sent)
    }

    @Test fun geminiUsesTheConfirmedPortAndBasePathEvenOnOfficialHost() = runBlocking {
        val targets = mutableListOf<String>()
        HttpClient(MockEngine { request ->
            targets += request.url.toString()
            respond("{}", HttpStatusCode.Unauthorized)
        }).use { client ->
            val api = SpeechTranscriptionApi(client)
            for (address in listOf("https://generativelanguage.googleapis.com:8443/custom",
                "https://proxy.example:9443/a/b/v1beta/")) {
                val config = SpeechConfig("gemini", "gemini-2.5-flash", address, "fixture")
                val error = assertFailsWith<SpeechTranscriptionException> {
                    api.transcribe(config, byteArrayOf(1), "mock.wav")
                }
                assertEquals(TranscriptionErrorCode.AUTH_FAILED, error.code)
            }
        }
        assertEquals(listOf(
            "https://generativelanguage.googleapis.com:8443/custom/v1beta/models/gemini-2.5-flash:generateContent",
            "https://proxy.example:9443/a/b/v1beta/models/gemini-2.5-flash:generateContent",
        ), targets)
    }

    @Test fun openAiUsesSelectedTranscriptionModel() = runBlocking {
        HttpClient(MockEngine { request ->
            assertEquals("/v1/audio/transcriptions", request.url.encodedPath)
            val body = request.body.toByteArray().decodeToString()
            assertTrue(body.contains("gpt-transcribe"))
            assertFalse(body.contains("whisper-1"))
            respond("{\"text\":\"准确转写\"}", HttpStatusCode.OK)
        }).use { client ->
            assertEquals("准确转写", SpeechTranscriptionApi(client).transcribe(
                SpeechConfig("openai", "gpt-transcribe", "https://api.openai.com/v1", "key"), byteArrayOf(1), "diary.m4a",
            ))
        }
    }

    @Test fun geminiPreservesAudioTranscriptionAndUsesItsOwnKeyHeader() = runBlocking {
        HttpClient(MockEngine { request ->
            assertEquals("/v1beta/models/gemini-2.5-flash:generateContent", request.url.encodedPath)
            assertEquals("gemini-key", request.headers["x-goog-api-key"])
            assertNull(request.headers[HttpHeaders.Authorization])
            respond("{\"candidates\":[{\"content\":{\"parts\":[{\"text\":\"第一句\"},{\"text\":\"第二句\"}]}}]}", HttpStatusCode.OK)
        }).use { client ->
            assertEquals("第一句第二句", SpeechTranscriptionApi(client).transcribe(
                SpeechConfig("gemini", "gemini-2.5-flash", "https://generativelanguage.googleapis.com", "gemini-key"), byteArrayOf(1), "diary.m4a",
            ))
        }
    }

    @Test fun emptyAudioIsRejectedBeforeAnyNetworkRequest() = runBlocking {
        HttpClient(MockEngine { error("Empty audio must not be uploaded") }).use { client ->
            val error = assertFailsWith<SpeechTranscriptionException> {
                SpeechTranscriptionApi(client).transcribe(
                    SpeechConfig("minimax", "asr-1.0", "https://api.minimax.cn/v1", "key"), byteArrayOf(), "diary.m4a",
                )
            }
            assertEquals(TranscriptionErrorCode.AUDIO_EMPTY, error.code)
        }
    }

    @Test fun malformedResponsesArePermanentFailuresWithoutSensitiveServerContent() = runBlocking {
        for (body in listOf("key-echo-invalid-json", "{\"text\":null}", "{\"base_resp\":{\"status_code\":1000},\"text\":\"key-echo\"}")) {
            HttpClient(MockEngine { respond(body, HttpStatusCode.OK) }).use { client ->
                val error = assertFailsWith<SpeechTranscriptionException> {
                    SpeechTranscriptionApi(client).transcribe(
                        SpeechConfig("minimax", "asr-1.0", "https://api.minimax.cn/v1", "key"), byteArrayOf(1), "diary.m4a",
                    )
                }
                assertEquals(TranscriptionErrorCode.REQUEST_REJECTED, error.code)
                assertFalse(error.retryable)
                assertFalse(error.message.orEmpty().contains("key-echo"))
            }
        }
    }

    @Test fun miniMaxUsesItsOwnEndpointModelKeyAndJsonResponse() = runBlocking {
        val engine = MockEngine { request ->
            assertEquals("https://api.minimax.cn/v1/speech_to_text", request.url.toString())
            assertEquals("Bearer minimax-key", request.headers[HttpHeaders.Authorization])
            val body = request.body.toByteArray().decodeToString()
            assertTrue(body.contains("asr-1.0"))
            assertTrue(body.contains("name=response_format") || body.contains("name=\"response_format\""))
            respond("{\"text\":\"今天很开心。\"}", HttpStatusCode.OK)
        }
        HttpClient(engine).use { client ->
            val config = SpeechConfig("minimax", "asr-1.0", "https://api.minimax.cn/v1", "minimax-key")
            assertEquals("今天很开心。", SpeechTranscriptionApi(client).transcribe(config, byteArrayOf(1, 2), "diary.m4a"))
        }
    }

    @Test fun siliconFlowUsesSelectedModelAndCompatibleEndpoint() = runBlocking {
        val engine = MockEngine { request ->
            assertEquals("/v1/audio/transcriptions", request.url.encodedPath)
            assertTrue(request.body.toByteArray().decodeToString().contains("FunAudioLLM/SenseVoiceSmall"))
            respond("{\"text\":\"转写结果\"}", HttpStatusCode.OK)
        }
        HttpClient(engine).use { client ->
            val config = SpeechConfig("siliconflow", "FunAudioLLM/SenseVoiceSmall", "https://api.siliconflow.cn/v1", "key")
            assertEquals("转写结果", SpeechTranscriptionApi(client).transcribe(config, byteArrayOf(1), "diary.m4a"))
        }
    }

    @Test fun qwenAudio31UsesNativeHttpAudioInputAndOutputText() = runBlocking {
        val engine = MockEngine { request ->
            assertEquals("/api/v1/services/aigc/multimodal-generation/generation", request.url.encodedPath)
            val body = Json.parseToJsonElement(request.body.toByteArray().decodeToString()).jsonObject
            assertEquals("qwen-audio-3.1-asr-flash", body["model"]!!.jsonPrimitive.content)
            val audio = body["input"]!!.jsonObject["messages"]!!.jsonArray[0].jsonObject["content"]!!.jsonArray[0].jsonObject
            assertEquals("input_audio", audio["type"]!!.jsonPrimitive.content)
            assertEquals("data:audio/mp4;base64,AQI=", audio["input_audio"]!!.jsonObject["data"]!!.jsonPrimitive.content)
            assertEquals("m4a", body["parameters"]!!.jsonObject["format"]!!.jsonPrimitive.content)
            respond("{\"output\":{\"text\":\"我的日记\"}}", HttpStatusCode.OK)
        }
        HttpClient(engine).use { client ->
            val config = SpeechConfig("dashscope", "qwen-audio-3.1-asr-flash", "https://dashscope.aliyuncs.com", "key")
            assertEquals("我的日记", SpeechTranscriptionApi(client).transcribe(config, byteArrayOf(1, 2), "diary.m4a"))
        }
    }

    @Test fun legacyQwenUsesChatAudioRequestInsteadOfWhisperEndpoint() = runBlocking {
        val engine = MockEngine { request ->
            assertEquals("/compatible-mode/v1/chat/completions", request.url.encodedPath)
            respond("{\"choices\":[{\"message\":{\"content\":\"旧模型转写\"}}]}", HttpStatusCode.OK)
        }
        HttpClient(engine).use { client ->
            val config = SpeechConfig("dashscope", "qwen3-asr-flash", "https://dashscope.aliyuncs.com", "key")
            assertEquals("旧模型转写", SpeechTranscriptionApi(client).transcribe(config, byteArrayOf(1), "diary.m4a"))
        }
    }

    @Test fun rejectionIsClassifiedWithoutPuttingServerEchoedKeysInErrors() = runBlocking {
        HttpClient(MockEngine { respond("invalid secret-key", HttpStatusCode.Unauthorized) }).use { client ->
            val error = assertFailsWith<SpeechTranscriptionException> {
                SpeechTranscriptionApi(client).transcribe(
                    SpeechConfig("openai", "gpt-transcribe", "https://api.openai.com/v1", "secret-key"), byteArrayOf(1), "diary.m4a",
                )
            }
            assertEquals(TranscriptionErrorCode.AUTH_FAILED, error.code)
            assertFalse(error.message.orEmpty().contains("secret-key"))
        }
    }

    @Test fun qwenAudio4UsesNativeWorkspaceEndpointAndTopLevelText() = runBlocking {
        var sent: JsonObject? = null
        val address = "https://ws123.cn-beijing.maas.aliyuncs.com/api/v1"
        HttpClient(MockEngine { request ->
            assertEquals("/api/v1/services/aigc/multimodal-generation/generation", request.url.encodedPath)
            assertEquals("ws123.cn-beijing.maas.aliyuncs.com", request.url.host)
            sent = Json.parseToJsonElement(request.body.toByteArray().decodeToString()).jsonObject
            respond("{\"text\":\"新版转写\"}", HttpStatusCode.OK)
        }).use { client ->
            val config = SpeechConfig("dashscope", "qwen-audio-4-asr", address, "key")
            assertEquals("新版转写", SpeechTranscriptionApi(client).transcribe(config, byteArrayOf(1, 2), "diary.m4a"))
        }
        assertEquals("qwen-audio-4-asr", sent!!["model"]!!.jsonPrimitive.content)
        assertTrue(sent!!.containsKey("input"))
    }

    @Test fun qwenAudio31KeepsOutputTextOnWorkspaceBaseWithoutDuplicatingApiV1() = runBlocking {
        HttpClient(MockEngine { request ->
            assertEquals("/api/v1/services/aigc/multimodal-generation/generation", request.url.encodedPath)
            respond("{\"output\":{\"text\":\"旧协议转写\"}}", HttpStatusCode.OK)
        }).use { client ->
            val config = SpeechConfig("dashscope", "qwen-audio-3.1-asr-flash",
                "https://ws123.cn-beijing.maas.aliyuncs.com/api/v1/", "key")
            assertEquals("旧协议转写", SpeechTranscriptionApi(client).transcribe(config, byteArrayOf(1), "diary.m4a"))
        }
    }

    @Test fun qwenAudio4EnforcesBase64RequestBodyLimitBoundary() = runBlocking {
        val config = SpeechConfig("dashscope", "qwen-audio-4-asr", "https://dashscope.aliyuncs.com", "key")
        val limit = speechAudioLimit(config)
        assertTrue(limit in 1 until BAILIAN_BASE64_REQUEST_LIMIT_BYTES)
        HttpClient(MockEngine { error("Oversized audio must not be uploaded") }).use { client ->
            val error = assertFailsWith<SpeechTranscriptionException> {
                SpeechTranscriptionApi(client).transcribe(config, ByteArray(limit + 1), "diary.m4a")
            }
            assertEquals(TranscriptionErrorCode.AUDIO_TOO_LARGE, error.code)
        }
        var requestBytes = -1
        HttpClient(MockEngine { request ->
            requestBytes = request.body.toByteArray().size
            respond("{\"text\":\"ok\"}", HttpStatusCode.OK)
        }).use { client ->
            assertEquals("ok", SpeechTranscriptionApi(client).transcribe(config, ByteArray(limit), "diary.m4a"))
        }
        assertTrue(requestBytes in 1..BAILIAN_BASE64_REQUEST_LIMIT_BYTES, "requestBytes=$requestBytes")
    }

    @Test fun bailianModelsRefreshUsesSameOriginPagingAndFiltersCompatibleModels() = runBlocking {
        val firstPage = buildJsonObject {
            put("output", buildJsonObject {
                put("total", 25)
                putJsonArray("models") {
                    for (model in listOf(
                        "qwen-audio-3.1-asr-flash", "qwen-audio-3.1-asr-flash",
                        "qwen-audio-3.1-asr-flash-message", "qwen-audio-4-asr-realtime", "qwen-audio-4-asr-async",
                    ) + (0 until 15).map { "other-model-$it" }) add(buildJsonObject { put("model", model) })
                }
            })
        }.toString()
        val secondPage = buildJsonObject {
            put("output", buildJsonObject {
                put("total", 25)
                putJsonArray("models") {
                    for (model in listOf("qwen-audio-4-asr", "qwen-audio-3.0-asr-flash", "qwen-audio-3.2-asr",
                        "qwen-audio-2.10-asr-flash", "qwen3-asr-flash")) add(buildJsonObject { put("model", model) })
                }
            })
        }.toString()
        val pages = mutableListOf<Int>()
        HttpClient(MockEngine { request ->
            assertEquals("https://ws.cn-beijing.maas.aliyuncs.com/api/v1/models", request.url.toString().substringBefore('?'))
            assertEquals("ASR", request.url.parameters["capabilities"])
            assertEquals("20", request.url.parameters["page_size"])
            assertEquals("Bearer list-key", request.headers[HttpHeaders.Authorization])
            val page = request.url.parameters["page_no"]!!.toInt().also { pages += it }
            respond(if (page == 1) firstPage else secondPage, HttpStatusCode.OK)
        }).use { client ->
            val models = SpeechTranscriptionApi(client).fetchBailianModels(
                "https://ws.cn-beijing.maas.aliyuncs.com/api/v1/", " list-key ",
            )
            assertEquals(listOf("qwen-audio-4-asr", "qwen-audio-3.2-asr", "qwen-audio-3.1-asr-flash",
                "qwen-audio-3.0-asr-flash", "qwen-audio-2.10-asr-flash"), models)
        }
        assertEquals(listOf(1, 2), pages)
    }

    @Test fun bailianModelsRefreshReadsTotal201WithNewestModelOnPageEleven() = runBlocking {
        val pages = mutableListOf<Int>()
        HttpClient(MockEngine { request ->
            val page = request.url.parameters["page_no"]!!.toInt().also { pages += it }
            val models = if (page == 11) listOf("qwen-audio-4.10-asr")
            else (0 until 20).map { "other-model-$page-$it" }
            respond(modelsPageJson(201, models, pageNo = page), HttpStatusCode.OK)
        }).use { client ->
            val result = SpeechTranscriptionApi(client).fetchBailianModels("https://dashscope.aliyuncs.com", "key")
            assertEquals(listOf("qwen-audio-4.10-asr"), result)
        }
        assertEquals((1..11).toList(), pages)
    }

    @Test fun bailianModelsRefreshStopsAtBoundedPagesAndRejectsBadResponses() = runBlocking {
        var requests = 0
        HttpClient(MockEngine { request ->
            requests++
            val page = request.url.parameters["page_no"]!!.toInt()
            respond(modelsPageJson(1000, (0 until 20).map { "other-$page-$it" }), HttpStatusCode.OK)
        }).use { client ->
            val error = assertFailsWith<SpeechTranscriptionException> {
                SpeechTranscriptionApi(client).fetchBailianModels("https://dashscope.aliyuncs.com", "key")
            }
            assertEquals(TranscriptionErrorCode.REQUEST_REJECTED, error.code)
        }
        assertEquals(BAILIAN_MODELS_MAX_PAGES, requests)
        for (body in listOf("not-json", "{}", "{\"output\":{\"models\":\"bad\",\"total\":1}}",
            "{\"output\":{\"models\":[],\"total\":-1}}")) {
            HttpClient(MockEngine { respond(body, HttpStatusCode.OK) }).use { client ->
                val error = assertFailsWith<SpeechTranscriptionException> {
                    SpeechTranscriptionApi(client).fetchBailianModels("https://dashscope.aliyuncs.com", "key")
                }
                assertEquals(TranscriptionErrorCode.REQUEST_REJECTED, error.code)
            }
        }
        var sent = false
        HttpClient(MockEngine { sent = true; respond("{}", HttpStatusCode.OK) }).use { client ->
            assertFailsWith<SpeechTranscriptionException> {
                SpeechTranscriptionApi(client).fetchBailianModels("http://dashscope.aliyuncs.com", "key")
            }
            assertFailsWith<SpeechTranscriptionException> {
                SpeechTranscriptionApi(client).fetchBailianModels("https://dashscope.aliyuncs.com", "bad key")
            }
        }
        assertFalse(sent)
    }

    @Test fun bailianModelsRefreshRejectsIncompletePagination() = runBlocking {
        val cases = listOf(
            "early-empty" to { page: Int ->
                if (page == 1) modelsPageJson(21, (0 until 20).map { "other-$it" }) else modelsPageJson(21, emptyList())
            },
            "short-page" to { _: Int -> modelsPageJson(40, (0 until 19).map { "short-$it" }) },
            "repeated-page" to { _: Int -> modelsPageJson(40, (0 until 20).map { "same-$it" }) },
            "changed-total" to { page: Int ->
                modelsPageJson(if (page == 1) 40 else 41, (0 until 20).map { "changed-$page-$it" })
            },
        )
        for ((name, bodyFor) in cases) {
            val pages = mutableListOf<Int>()
            HttpClient(MockEngine { request ->
                val page = request.url.parameters["page_no"]!!.toInt().also { pages += it }
                respond(bodyFor(page), HttpStatusCode.OK)
            }).use { client ->
                val error = assertFailsWith<SpeechTranscriptionException>(name) {
                    SpeechTranscriptionApi(client).fetchBailianModels("https://dashscope.aliyuncs.com", "key")
                }
                assertEquals(TranscriptionErrorCode.REQUEST_REJECTED, error.code, name)
            }
            if (name == "early-empty") assertEquals(listOf(1, 2), pages, name)
            if (name == "short-page") assertEquals(listOf(1), pages, name)
            if (name == "repeated-page") assertEquals(listOf(1, 2), pages, name)
        }
    }

    @Test fun bailianModelsRefreshRejectsPageNumberMismatchAndInvalidPageNumbers() = runBlocking {
        val first = (0 until 20).map { "m-$it" }
        val pages = mutableListOf<Int>()
        HttpClient(MockEngine { request ->
            val page = request.url.parameters["page_no"]!!.toInt().also { pages += it }
            respond(modelsPageJson(40, if (page == 1) first else first.reversed(), pageNo = 1), HttpStatusCode.OK)
        }).use { client ->
            val error = assertFailsWith<SpeechTranscriptionException> {
                SpeechTranscriptionApi(client).fetchBailianModels("https://dashscope.aliyuncs.com", "key")
            }
            assertEquals(TranscriptionErrorCode.REQUEST_REJECTED, error.code)
        }
        assertEquals(listOf(1, 2), pages)
        val badBodies = listOf(
            modelsPageJson(20, first, pageNo = 0),
            modelsPageJson(20, first, pageNo = -1),
            "{\"output\":{\"total\":20,\"page_no\":\"1\",\"models\":[{\"model\":\"m-0\"}]}}",
            "{\"output\":{\"total\":20,\"page_no\":null,\"models\":[{\"model\":\"m-0\"}]}}",
        )
        for (body in badBodies) {
            HttpClient(MockEngine { respond(body, HttpStatusCode.OK) }).use { client ->
                val error = assertFailsWith<SpeechTranscriptionException> {
                    SpeechTranscriptionApi(client).fetchBailianModels("https://dashscope.aliyuncs.com", "key")
                }
                assertEquals(TranscriptionErrorCode.REQUEST_REJECTED, error.code)
            }
        }
    }

    @Test fun bailianModelsRefreshRejectsReorderedRepeatedPage() = runBlocking {
        val first = (0 until 20).map { "m-$it" }
        val pages = mutableListOf<Int>()
        HttpClient(MockEngine { request ->
            val page = request.url.parameters["page_no"]!!.toInt().also { pages += it }
            val models = if (page == 1) first else first.reversed()
            respond(modelsPageJson(40, models, pageNo = page), HttpStatusCode.OK)
        }).use { client ->
            val error = assertFailsWith<SpeechTranscriptionException> {
                SpeechTranscriptionApi(client).fetchBailianModels("https://dashscope.aliyuncs.com", "key")
            }
            assertEquals(TranscriptionErrorCode.REQUEST_REJECTED, error.code)
        }
        assertEquals(listOf(1, 2), pages)
    }

    private fun modelsPageJson(total: Int, models: List<String>, pageNo: Int? = null): String = buildJsonObject {
        put("output", buildJsonObject {
            put("total", total)
            if (pageNo != null) put("page_no", pageNo)
            putJsonArray("models") {
                for (model in models) add(buildJsonObject { put("model", model) })
            }
        })
    }.toString()
}

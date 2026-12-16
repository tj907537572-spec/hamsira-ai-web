package com.example

import com.example.data.ai.BACKEND_CHAT_PROXY_URL
import com.example.data.ai.BackendConsultationException
import com.example.data.ai.HamshiraAiRepository
import com.example.data.model.AppLanguage
import com.example.data.model.ChatMessage
import com.example.data.model.ResponseStyle
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.runBlocking
import okhttp3.Interceptor
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Request
import okhttp3.Response
import okhttp3.ResponseBody.Companion.toResponseBody
import okio.Buffer
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.net.SocketTimeoutException
import java.net.UnknownHostException

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36])
class HamshiraAiRepositoryTest {

    @Test
    fun `streamConsultation sends POST JSON with prompt key to backend proxy without API key and parses candidates text`() = runBlocking {
        var capturedRequest: Request? = null
        var capturedBodyText = ""

        val interceptor = Interceptor { chain ->
            val request = chain.request()
            capturedRequest = request
            val buffer = Buffer()
            request.body?.writeTo(buffer)
            capturedBodyText = buffer.readUtf8()

            val generateContentJson = """
                {
                  "candidates": [
                    {
                      "content": {
                        "parts": [
                          { "text": "[МАСЛИҲАТ] Оби гарм нӯшед ва истироҳат кунед." }
                        ],
                        "role": "model"
                      }
                    }
                  ]
                }
            """.trimIndent()

            Response.Builder()
                .request(request)
                .protocol(Protocol.HTTP_1_1)
                .code(200)
                .message("OK")
                .addHeader("Content-Type", "application/json")
                .body(generateContentJson.toResponseBody("application/json".toMediaType()))
                .build()
        }

        val client = OkHttpClient.Builder()
            .addInterceptor(interceptor)
            .build()
        val repository = HamshiraAiRepository(httpClient = client)

        val history = listOf(
            ChatMessage(sessionId = "s1", isUser = true, content = "Салом"),
            ChatMessage(sessionId = "s1", isUser = false, content = "Салом! Чӣ кӯмак расонам?")
        )

        val emissions = repository.streamConsultation(
            history = history,
            userPrompt = "Сарам каме дард мекунад",
            language = AppLanguage.TG,
            responseStyle = ResponseStyle.BALANCED
        ).toList()

        assertEquals(listOf("[МАСЛИҲАТ] Оби гарм нӯшед ва истироҳат кунед."), emissions)

        val req = requireNotNull(capturedRequest)
        assertEquals("POST", req.method)
        assertEquals(BACKEND_CHAT_PROXY_URL, req.url.toString())
        assertEquals("https://hamsira-ai-web.vercel.app/api/chat", req.url.toString())
        assertNull(req.header("x-goog-api-key"))
        assertNull(req.header("Authorization"))

        val payload = JSONObject(capturedBodyText)
        assertTrue(payload.has("prompt"))
        assertFalse(payload.has("contents"))
        val sentPrompt = payload.getString("prompt")
        assertTrue(sentPrompt.contains("Сарам каме дард мекунад"))
        assertTrue(sentPrompt.contains("Салом! Чӣ кӯмак расонам?"))
    }

    @Test
    fun `streamConsultation hides English error text and returns concise localized messages for 500 503 429`() = runBlocking {
        val codesAndLanguages = listOf(
            Triple(500, AppLanguage.TG, "Ҳозир ҷавоб дода наметавонам. Баъдтар кӯшиш кунед. Дар ҳолати хатарнок ба 103 занг занед."),
            Triple(503, AppLanguage.TG, "Ҳозир ҷавоб дода наметавонам. Баъдтар кӯшиш кунед. Дар ҳолати хатарнок ба 103 занг занед."),
            Triple(429, AppLanguage.TG, "Дархостҳо зиёд шуданд. Баъдтар кӯшиш кунед. Дар ҳолати хатарнок ба 103 занг занед."),
            Triple(503, AppLanguage.RU, "Сейчас не удаётся ответить. Попробуйте позже. При опасных симптомах звоните 103."),
            Triple(429, AppLanguage.RU, "Слишком много запросов. Попробуйте позже. При опасных симптомах звоните 103."),
            Triple(500, AppLanguage.UZ_LATN, "Hozir javob bera olmayapman. Keyinroq urinib ko'ring. Xavfli holatda 103 ga qo'ng'iroq qiling."),
            Triple(429, AppLanguage.UZ_LATN, "So'rovlar ko'payib ketdi. Keyinroq urinib ko'ring. Xavfli holatda 103 ga qo'ng'iroq qiling.")
        )

        codesAndLanguages.forEach { (code, lang, expectedMessage) ->
            val interceptor = Interceptor { chain ->
                Response.Builder()
                    .request(chain.request())
                    .protocol(Protocol.HTTP_1_1)
                    .code(code)
                    .message("Internal Error")
                    .addHeader("Content-Type", "application/json")
                    .body("""{"error":"Proxy overloaded or upstream timeout"}""".toResponseBody("application/json".toMediaType()))
                    .build()
            }

            val repository = HamshiraAiRepository(
                httpClient = OkHttpClient.Builder().addInterceptor(interceptor).build()
            )

            val failure = runCatching {
                repository.streamConsultation(
                    history = emptyList(),
                    userPrompt = "Савол",
                    language = lang,
                    responseStyle = ResponseStyle.BALANCED
                ).toList()
            }.exceptionOrNull()

            assertTrue(failure is BackendConsultationException)
            val msg = failure!!.message.orEmpty()
            assertEquals(expectedMessage, msg)
            assertFalse(msg.contains("Proxy", ignoreCase = true))
            assertFalse(msg.contains("HTTP", ignoreCase = true))
            assertFalse(msg.contains("Server", ignoreCase = true))
            assertTrue(msg.contains("103"))
        }
    }

    @Test
    fun `streamConsultation returns concise localized messages on offline timeout and invalid JSON without English text`() = runBlocking {
        val offlineClient = OkHttpClient.Builder()
            .addInterceptor { throw UnknownHostException("Unable to resolve host") }
            .build()
        val offlineRepo = HamshiraAiRepository(httpClient = offlineClient)

        val networkErrorTg = runCatching {
            offlineRepo.streamConsultation(
                history = emptyList(),
                userPrompt = "Савол",
                language = AppLanguage.TG,
                responseStyle = ResponseStyle.CONCISE
            ).toList()
        }.exceptionOrNull()

        assertTrue(networkErrorTg is BackendConsultationException)
        assertEquals(
            "Пайвасти интернет нест. Баъдтар кӯшиш кунед. Дар ҳолати хатарнок ба 103 занг занед.",
            networkErrorTg!!.message
        )
        assertFalse(networkErrorTg.message!!.contains("Unable to resolve host"))

        val timeoutClient = OkHttpClient.Builder()
            .addInterceptor { throw SocketTimeoutException("Read timed out") }
            .build()
        val timeoutRepo = HamshiraAiRepository(httpClient = timeoutClient)

        val timeoutErrorRu = runCatching {
            timeoutRepo.streamConsultation(
                history = emptyList(),
                userPrompt = "Вопрос",
                language = AppLanguage.RU,
                responseStyle = ResponseStyle.CONCISE
            ).toList()
        }.exceptionOrNull()

        assertTrue(timeoutErrorRu is BackendConsultationException)
        assertEquals(
            "Время ожидания истекло. Попробуйте позже. При опасных симптомах звоните 103.",
            timeoutErrorRu!!.message
        )
        assertFalse(timeoutErrorRu.message!!.contains("Read timed out"))

        val badJsonClient = OkHttpClient.Builder()
            .addInterceptor { chain ->
                Response.Builder()
                    .request(chain.request())
                    .protocol(Protocol.HTTP_1_1)
                    .code(200)
                    .message("OK")
                    .body("<html>bad gateway</html>".toResponseBody("text/html".toMediaType()))
                    .build()
            }
            .build()
        val badJsonRepo = HamshiraAiRepository(httpClient = badJsonClient)

        val jsonErrorUz = runCatching {
            badJsonRepo.streamConsultation(
                history = emptyList(),
                userPrompt = "Savol",
                language = AppLanguage.UZ_LATN,
                responseStyle = ResponseStyle.CONCISE
            ).toList()
        }.exceptionOrNull()

        assertTrue(jsonErrorUz is BackendConsultationException)
        assertEquals(
            "Hozir javob bera olmayapman. Keyinroq urinib ko'ring. Xavfli holatda 103 ga qo'ng'iroq qiling.",
            jsonErrorUz!!.message
        )
        assertFalse(jsonErrorUz.message!!.contains("gateway", ignoreCase = true))
    }
}

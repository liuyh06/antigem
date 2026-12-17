package ai.antigem.ui.agents

import ai.antigem.data.agent.AgentPreferences
import ai.antigem.ui.components.ChatInputBar
import ai.antigem.ui.components.ChatWindow
import ai.antigem.domain.model.AiModel
import ai.antigem.domain.model.ThinkingPreference
import androidx.compose.foundation.text.input.TextFieldState
import kotlinx.coroutines.flow.MutableStateFlow
import ai.antigem.data.agent.codex.*
import ai.antigem.data.agent.queue.*
import ai.antigem.data.remote.AgyBridgeService
import ai.antigem.domain.model.AgentKind
import ai.antigem.i18n.L
import ai.antigem.ui.chat.ChatViewModelHolder
import android.app.Application
import android.graphics.Bitmap
import androidx.compose.material3.MaterialTheme
import androidx.compose.ui.graphics.asAndroidBitmap
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.test.core.app.ApplicationProvider
import java.io.File
import kotlin.coroutines.intrinsics.suspendCoroutineUninterceptedOrReturn
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.jsonObject
import java.util.concurrent.CopyOnWriteArrayList
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.first
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Response
import okhttp3.ResponseBody.Companion.toResponseBody
import okio.Buffer
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test

/** Fork-only device checks. The HTTP interceptor responds locally and never forwards requests. */
class AlphaQueueDeviceTest {
    @get:Rule val compose = createComposeRule()
    private val app get() = ApplicationProvider.getApplicationContext<Application>()

    private fun screenshot(mode: String, node: SemanticsNodeInteraction) {
        val bitmap = node.captureToImage().asAndroidBitmap()
        File(app.cacheDir, "alpha-test-$mode.png").outputStream().use {
            check(bitmap.compress(Bitmap.CompressFormat.PNG, 100, it))
        }
    }

    // Feed a simulated turn/completed event via the normal bridge frame handler.
    private suspend fun interrupted(backend: CodexChatBackend) {
        val worker = field(backend, "worker").get(backend) as CoroutineDispatcher
        val frame = Json.parseToJsonElement(
            """{"type":"bridge_line","data":{"method":"turn/completed","params":{"threadId":"sample","turn":{"id":"turn-one","status":"interrupted"}}}}"""
        ).jsonObject
        val handle = backend.javaClass.getDeclaredMethod(
            "handleFrame", JsonObject::class.java, kotlin.coroutines.Continuation::class.java
        ).apply { isAccessible = true }
        withContext(worker) {
            suspendCoroutineUninterceptedOrReturn<Unit> { cont -> handle.invoke(backend, frame, cont) }
        }
    }

    // Supply only an isolated transport and a ready test account. All send logic is the production chat VM.
    private fun field(obj: Any, name: String) = obj.javaClass.getDeclaredField(name).apply { isAccessible = true }

    @Suppress("UNCHECKED_CAST")
    @Test fun queueArrowDuringActiveCodexTurn() = runBlocking {
        val vm = withContext(Dispatchers.Main) { ChatViewModelHolder.get(app) }
        val backend = vm.codexBackend
        val agentPrefs = field(vm, "agentPrefs").get(vm) as AgentPreferences
        val enabled = field(agentPrefs, "_enabled").get(agentPrefs) as MutableStateFlow<Set<AgentKind>>
        val state = field(backend, "_state").get(backend) as MutableStateFlow<CodexState>
        val oldEnabled = enabled.value
        val oldState = state.value
        val original = vm.messageQueue.settings.value
        val client = field(backend, "client")
        val oldClient = client.get(backend)
        val calls = CopyOnWriteArrayList<JSONObject>()
        val http = OkHttpClient.Builder().addInterceptor { chain ->
            val req = chain.request()
            val buf = Buffer()
            req.body?.writeTo(buf)
            val rpc = if (buf.size > 0) JSONObject(buf.readUtf8()) else JSONObject()
            val result = when (rpc.optString("method")) {
                "thread/read" -> """{"thread":{"id":"sample","status":{"type":"active"}}}"""
                "thread/turns/list" -> """{"data":[{"id":"turn-one","status":"inProgress","items":[{"id":"p1","type":"userMessage","content":[{"type":"text","text":"start"}]}]}]}"""
                "thread/queue/list" -> """{"data":[]}"""
                "turn/steer", "thread/queue/add", "turn/start", "turn/interrupt" -> {
                    calls.add(rpc)
                    if (rpc.optString("method") == "turn/start") """{"turn":{"id":"turn-two"}}""" else "{}"
                }
                else -> "{}"
            }
            Response.Builder().request(req).protocol(Protocol.HTTP_1_1).code(200).message("OK")
                .body("""{"success":true,"result":$result}""".toResponseBody()).build()
        }.build()
        try {
            val manager = vm.messageQueue
            withContext(Dispatchers.Main) {
                client.set(backend, CodexBridgeClient(AgyBridgeService(http)))
                enabled.value = oldEnabled + AgentKind.CODEX
                state.value = CodexState.READY
                manager.configure(QueueSettings(persist = false))
                backend.selectConversation("sample")
            }
            withTimeout(15000) { backend.isLoadingConversation.first { !it } }
            assertEquals(QueueTurn("sample", "turn-one"), backend.queueTurn.value)
            val draft = TextFieldState("first correction")
            compose.setContent {
                MaterialTheme {
                    ChatWindow(true, false, "sample", AgentKind.CODEX) {
                        ChatInputBar(
                            selectedModel = AiModel("test", "Codex"), agent = AgentKind.CODEX,
                            quota = null, thinkingPreference = ThinkingPreference(), textFieldState = draft,
                            onOpenModelSelector = {}, onOpenThinkingSelector = {}, isStreaming = true,
                            onSendMessage = { text ->
                                if (vm.sendMessage(text)) draft.edit { replace(0, length, "") }
                            },
                            onStopStreaming = { error("unexpected stop") }, messageQueue = manager,
                            voiceEnabled = false, restoreEditor = false
                        )
                    }
                }
            }
            compose.onNodeWithContentDescription(L.queue.add).assertIsEnabled().performClick()
            compose.waitForIdle()
            assertTrue(calls.isEmpty())
            val arrow = compose.onNodeWithContentDescription(
                L.components.queuedMessagesCard.sendNowValue("first correction")
            )
            arrow.assertIsDisplayed().assertIsEnabled()
            screenshot("arrow", compose.onRoot())
            arrow.performTouchInput { click() }
            compose.onNodeWithText(L.queue.stopAndSendTitle).assertIsDisplayed()
            compose.onNodeWithText(L.queue.stopAndSendWarning).assertIsDisplayed()
            screenshot("confirm", compose.onNode(isDialog()))
            compose.onNodeWithText(L.common.cancel).performClick()
            compose.waitForIdle()
            assertTrue(calls.isEmpty())
            assertEquals("first correction", manager.view.value!!.queue.items.single().text)
            arrow.performTouchInput { click() }
            compose.onNodeWithText(L.queue.stopAndSend).assertIsEnabled().performClick()
            compose.waitUntil(15000) { calls.isNotEmpty() }
            assertEquals(listOf("turn/interrupt"), calls.map { it.getString("method") })
            val params = calls.first().getJSONObject("params")
            assertEquals("sample", params.getString("threadId"))
            assertEquals("turn-one", params.getString("turnId"))
            assertTrue(backend.isStreaming.value)
            interrupted(backend)
            compose.waitUntil(15000) { calls.size >= 2 && manager.view.value == null }
            val methods = calls.map { it.getString("method") }
            assertEquals(listOf("turn/interrupt", "turn/start"), methods)
            val next = calls.last().getJSONObject("params")
            assertEquals("sample", next.getString("threadId"))
            assertTrue(next.getJSONArray("input").getJSONObject(0).getString("text").contains("first correction"))
            File(app.cacheDir, "alpha-test-methods.txt").writeText(methods.joinToString("\n", postfix = "\n"))
        } finally {
            withContext(Dispatchers.Main) {
                vm.messageQueue.view.value?.queue?.let { vm.messageQueue.forget(it.key) }
                vm.messageQueue.configure(original)
                client.set(backend, oldClient)
                enabled.value = oldEnabled
                state.value = oldState
            }
        }
    }
}

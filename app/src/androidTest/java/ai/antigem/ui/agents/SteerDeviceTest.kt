package ai.antigem.ui.agents

import ai.antigem.data.agent.ChatSessionStore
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
class SteerDeviceTest {
    @get:Rule val compose = createComposeRule()
    private val app get() = ApplicationProvider.getApplicationContext<Application>()

    private fun screenshot(mode: String) {
        val bitmap = compose.onRoot().captureToImage().asAndroidBitmap()
        File(app.cacheDir, "steer-test-$mode.png").outputStream().use {
            check(bitmap.compress(Bitmap.CompressFormat.PNG, 100, it))
        }
    }

    @Test fun settingsAndPersistedChoice() {
        compose.setContent { MaterialTheme { MessageQueueSettings() } }
        compose.waitForIdle()
        val storage = AndroidQueueStorage(app)
        val original = storage.settings()
        try {
            compose.onNodeWithText(L.queue.queueMode).assertIsDisplayed().performClick()
            compose.waitForIdle()
            assertFalse(storage.settings().steerCodex)
            screenshot("queue")
            compose.onNodeWithText(L.queue.steerMode).assertIsDisplayed().performClick()
            compose.waitForIdle()
            assertTrue(AndroidQueueStorage(app).settings().steerCodex)
            screenshot("steer")
            compose.onNodeWithText(L.queue.queueMode).performClick()
            compose.waitForIdle()
            assertFalse(storage.settings().steerCodex)
        } finally {
            compose.runOnIdle { ChatViewModelHolder.get(app).messageQueue.configure(original) }
        }
    }

    @Test fun queueAndSteerAgainstLocalTransport() = runBlocking {
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
        val calls = CopyOnWriteArrayList<JSONObject>()
        val http = OkHttpClient.Builder().addInterceptor { chain ->
            val req = chain.request()
            val buf = Buffer()
            req.body?.writeTo(buf)
            val rpc = if (buf.size > 0) JSONObject(buf.readUtf8()) else JSONObject()
            val result = when (rpc.optString("method")) {
                "thread/read" -> """{"thread":{"id":"sample","status":{"type":"active"}}}"""
                "thread/turns/list" -> """{"data":[{"id":"turn-one","status":"inProgress","items":[]}]}"""
                "thread/queue/list" -> """{"data":[]}"""
                "turn/steer", "thread/queue/add", "turn/start", "turn/interrupt" -> {
                    calls.add(rpc)
                    """{"turnId":"turn-one"}"""
                }
                else -> "{}"
            }
            Response.Builder().request(req).protocol(Protocol.HTTP_1_1).code(200).message("OK")
                .body("""{"success":true,"result":$result}""".toResponseBody()).build()
        }.build()
        try {
            val backend = CodexChatBackend(app, scope, ChatSessionStore(), CodexPreferences(app),
                CodexBridgeClient(AgyBridgeService(http)), rememberChoices = false)
            withContext(Dispatchers.Main) { backend.selectConversation("sample") }
            withTimeout(15000) { backend.isLoadingConversation.first { !it } }
            assertEquals("turn-one", backend.steerTurnId("sample"))
            assertNull(backend.steerTurnId("other"))
            val key = QueueKey(AgentKind.CODEX, "sample", "local")
            val storage = object : QueueStorage {
                override fun settings() = QueueSettings()
                override fun configure(settings: QueueSettings) {}
                override suspend fun load() = emptyList<ChatQueue>()
                override suspend fun save(queues: List<ChatQueue>, persist: Boolean) = emptyList<PendingMessage>()
            }
            withContext(Dispatchers.Main) {
                val manager = MessageQueueManager(scope, storage, {
                    QueueTarget(key, backend.isStreaming.value, true, steerTurnId = backend.steerTurnId("sample"))
                }, { _, delivery -> backend.sendMessage(delivery.message.text, delivery) }, { error("storage") })
                assertEquals(QueueDecision.QUEUED, manager.enqueueIfNeeded("later", emptyList()))
                assertNull(manager.view.value!!.queue.sending)
                assertTrue(calls.isEmpty())
                manager.remove(key)
                manager.configure(QueueSettings(steerCodex = true))
                manager.enqueueIfNeeded("change to green", emptyList())
                withTimeout(15000) { manager.view.first { it == null } }
            }
            val rpc = calls.single()
            assertEquals("turn/steer", rpc.getString("method"))
            val params = rpc.getJSONObject("params")
            assertEquals("sample", params.getString("threadId"))
            assertEquals("turn-one", params.getString("expectedTurnId"))
            assertEquals("change to green", params.getJSONArray("input").getJSONObject(0).getString("text"))
            assertTrue(backend.isStreaming.value)
        } finally {
            scope.cancel()
        }
    }
}

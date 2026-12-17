package ai.antigem.data.agent.queue

import ai.antigem.domain.model.AgentKind
import ai.antigem.domain.model.ChatAttachment
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.delay
import kotlinx.coroutines.test.*
import org.junit.Assert.*
import org.junit.Test
import java.io.IOException

@OptIn(ExperimentalCoroutinesApi::class)
class MessageQueueManagerTest {
    private val a = QueueKey(AgentKind.AGY, "same-id", "local")
    private val b = a.copy(agent = AgentKind.CLAUDE)
    private var target = QueueTarget(a, busy = true, available = true)
    private val sent = mutableListOf<QueueDelivery>()
    private var saves = emptyList<ChatQueue>()
    private var settings = QueueSettings()
    private var fail = false
    private var readMs = 0L
    private var errors = 0
    private val disk = object : QueueStorage {
        override fun settings() = settings
        override fun configure(settings: QueueSettings) { this@MessageQueueManagerTest.settings = settings }
        override suspend fun load() = saves
        override suspend fun save(queues: List<ChatQueue>, persist: Boolean): List<PendingMessage> {
            if (fail) throw IOException()
            saves = if (persist) queues else emptyList()
            return emptyList()
        }
        override suspend fun read(item: PendingMessage): PendingMessage {
            delay(readMs)
            return item
        }
    }
    private fun TestScope.manager() = MessageQueueManager(backgroundScope, disk, { target }, { key, delivery ->
        assertEquals(target.key, key)
        sent += delivery
    }, { errors++ }).also { runCurrent() }

    private fun MessageQueueManager.add(text: String) {
        assertEquals(QueueDecision.QUEUED, enqueueIfNeeded(text, emptyList()))
    }
    private fun MessageQueueManager.finish(failed: Boolean = false, stop: Boolean = false) {
        target = target.copy(busy = false)
        finished(target.key.agent, target.key.chat, failed, stop)
    }
    private fun TestScope.tick(ms: Long = 1000) { advanceTimeBy(ms); runCurrent() }

    private val codex = QueueTarget(a.copy(agent = AgentKind.CODEX), busy = true, available = true, steerTurnId = "turn1")

    @Test fun directSteerLeavesOlderQueueItemsAlone() = runTest {
        target = codex
        val m = manager()
        m.add("queue by default")
        m.configure(settings.copy(steerCodex = true))
        runCurrent()
        assertTrue(sent.isEmpty())
        m.add("steer now")
        runCurrent()
        assertEquals("steer now", sent.single().message.text)
        assertEquals("turn1", sent.single().steerTurnId)
        sent.single().accepted()
        runCurrent()
        assertEquals("queue by default", m.view.value!!.queue.items.single().text)
        m.finish()
        tick()
        assertEquals("queue by default", sent[1].message.text)
        assertNull(sent[1].steerTurnId)
    }

    @Test fun queueArrowSteersOnlySelectedMessageAndNeverEnablesAutoSend() = runTest {
        target = codex
        val m = manager()
        m.add("later")
        m.add("now")
        tick(3000)
        val view = m.view.value!!
        val selected = view.queue.items.last()
        assertFalse(view.autoReady)
        assertTrue(view.canSendNow(selected))
        assertTrue(sent.isEmpty())
        m.send(codex.key, selected.id, turnId = view.steerTurnId)
        m.send(codex.key, selected.id, turnId = view.steerTurnId)
        runCurrent()
        assertEquals("now", sent.single().message.text)
        assertEquals("turn1", sent.single().steerTurnId)
        sent.single().accepted()
        tick(3000)
        assertEquals(1, sent.size)
        assertEquals("later", m.view.value!!.queue.items.single().text)
    }

    @Test fun arrowFollowsTurnAvailabilityAndRejectsStaleClicks() = runTest {
        target = codex.copy(steerTurnId = null)
        val m = manager()
        m.add("hold")
        val item = m.view.value!!.queue.items.single()
        assertFalse(m.view.value!!.canSendNow(item))
        target = codex
        m.refresh()
        val arrow = m.view.value!!
        assertTrue(arrow.canSendNow(item))
        target = codex.copy(steerTurnId = "other")
        m.send(codex.key, item.id, turnId = arrow.steerTurnId)
        runCurrent()
        assertTrue(sent.isEmpty())
        target = codex.copy(available = false)
        m.refresh()
        assertFalse(m.view.value!!.canSendNow(item))
    }

    @Test fun directSteerWaitsForActualTurnId() = runTest {
        target = codex.copy(steerTurnId = null, startingTurn = true)
        val m = manager()
        m.configure(settings.copy(steerCodex = true))
        m.add("early")
        runCurrent()
        assertTrue(sent.isEmpty())
        target = codex
        m.refresh()
        runCurrent()
        assertEquals("turn1", sent.single().steerTurnId)
        assertEquals("early", sent.single().message.text)
    }

    @Test fun startupFailureDoesNotSteerTheFollowingTurn() = runTest {
        target = codex.copy(steerTurnId = null, startingTurn = true)
        val m = manager()
        m.configure(settings.copy(steerCodex = true, automatic = false))
        m.add("early")
        m.finish()
        target = codex
        m.refresh()
        runCurrent()
        assertTrue(sent.isEmpty())
    }

    @Test fun commandsAndUnsupportedAgentsStayQueued() = runTest {
        target = codex
        val m = manager()
        m.configure(settings.copy(steerCodex = true))
        m.add("/new")
        var view = m.view.value!!
        assertFalse(view.canSendNow(view.queue.items.single()))
        target = codex.copy(key = a)
        m.add("other agent")
        view = m.view.value!!
        assertFalse(view.canSendNow(view.queue.items.single()))
        runCurrent()
        assertTrue(sent.isEmpty())
    }

    @Test fun steerSerializesFollowUpsAndWaitsForAcknowledgement() = runTest {
        target = codex
        val m = manager()
        m.configure(settings.copy(steerCodex = true, automatic = false))
        m.add("one")
        m.add("two")
        runCurrent()
        assertEquals("turn1", sent.single().steerTurnId)
        assertEquals("one", sent.single().message.text)
        assertEquals(2, m.view.value!!.queue.items.size)
        sent.single().accepted()
        runCurrent()
        assertEquals("two", sent[1].message.text)
        assertEquals("turn1", sent[1].steerTurnId)
        sent[1].accepted()
        runCurrent()
        assertNull(m.view.value)
    }

    @Test fun unknownSteerResultRequiresReviewInsteadOfAutomaticResend() = runTest {
        target = codex
        val m = manager()
        m.configure(settings.copy(steerCodex = true))
        m.add("keep me")
        runCurrent()
        sent.single().rejected()
        runCurrent()
        m.finish()
        tick(5000)
        assertEquals(1, sent.size)
        val q = m.view.value!!.queue
        assertEquals(QueuePause.UNCONFIRMED, q.paused)
        assertEquals("keep me", q.items.single().text)
    }

    @Test fun turnChangeDuringMediaReadDoesNotSteerTheNextTurn() = runTest {
        target = codex
        val m = manager()
        m.configure(settings.copy(steerCodex = true))
        readMs = 100
        m.add("specific to turn one")
        runCurrent()
        target = codex.copy(steerTurnId = "turn2")
        tick(100)
        assertTrue(sent.isEmpty())
        assertNull(m.view.value!!.queue.sending)
        m.finish()
        tick(1200)
        assertNull(sent.single().steerTurnId)
    }

    @Test fun switchingChatsDuringPreparationNeverRedirectsInput() = runTest {
        target = codex
        val m = manager()
        m.configure(settings.copy(steerCodex = true))
        readMs = 100
        m.add("only here")
        runCurrent()
        target = codex.copy(key = codex.key.copy(chat = "other"))
        tick(100)
        assertTrue(sent.isEmpty())
        target = codex
        m.refresh()
        assertEquals("only here", m.view.value!!.queue.items.single().text)
    }

    @Test fun steerKeepsOrdinarySendsAndOtherAgentsUnchanged() = runTest {
        val m = manager()
        m.configure(settings.copy(steerCodex = true))
        target = codex.copy(busy = false, steerTurnId = null)
        assertEquals(QueueDecision.SEND, m.enqueueIfNeeded("idle", emptyList()))
        target = codex.copy(key = b)
        m.add("not Codex")
        target = codex.copy(steerTurnId = null)
        m.add("still starting")
        runCurrent()
        assertTrue(sent.isEmpty())
        m.configure(settings.copy(enabled = false))
        target = codex
        assertEquals(QueueDecision.SEND, m.enqueueIfNeeded("native", emptyList()))
    }

    @Test fun defaultsAndOneAtATime() = runTest {
        val m = manager()
        assertTrue(settings.enabled && settings.automatic)
        m.add("first")
        m.add("second")
        target = target.copy(busy = false)
        m.refresh()
        tick(2000)
        assertTrue(sent.isEmpty()) // a streaming flicker alone is insufficient
        m.finish()
        tick(999)
        assertTrue(sent.isEmpty())
        tick(1)
        assertEquals("first", sent.single().message.text)
        m.send(a, sent.single().message.id)
        tick()
        assertEquals(1, sent.size)
        sent.single().accepted()
        tick(3000)
        assertEquals(1, sent.size)
        assertEquals("second", m.view.value!!.queue.items.single().text)
        m.finish()
        tick()
        assertEquals(2, sent.size)
        sent.last().accepted()
        runCurrent()
        assertNull(m.view.value)
    }

    @Test fun manualReorderEditDeleteAndSelect() = runTest {
        val m = manager()
        m.configure(settings.copy(automatic = false))
        m.add("one")
        m.add("two")
        m.add("three")
        val (first, second, third) = m.view.value!!.queue.items
        m.move(a, second.id, -1)
        assertEquals(second.id, m.view.value!!.queue.items.first().id)
        m.edit(a, third.id, "updated")
        m.remove(a, first.id)
        m.send(a, third.id)
        assertTrue(sent.isEmpty())
        m.finish()
        tick(5000)
        assertTrue(sent.isEmpty())
        m.send(a, third.id)
        runCurrent()
        assertEquals("updated", sent.single().message.text)
        m.remove(a) // cannot remove the in-flight item
        assertEquals(third.id, m.view.value!!.queue.items.single().id)
        sent.single().accepted()
        runCurrent()
        assertNull(m.view.value)
    }

    @Test fun chatSwitchAndConnectivityCancelDelay() = runTest {
        val m = manager()
        m.add("A")
        m.finish()
        tick(500)
        target = QueueTarget(b, busy = true, available = true)
        m.refresh()
        assertNull(m.view.value)
        m.add("B")
        tick()
        assertTrue(sent.isEmpty())
        target = QueueTarget(a, busy = false, available = false)
        m.refresh()
        tick()
        assertTrue(sent.isEmpty())
        target = target.copy(available = true)
        m.refresh()
        tick()
        assertEquals("A", sent.single().message.text)
        m.forget(b)
        target = target.copy(key = b)
        m.refresh()
        assertNull(m.view.value)
    }

    @Test fun pauseStopErrorAndDisabled() = runTest {
        val m = manager()
        m.add("x")
        m.finish(stop = true)
        tick()
        assertEquals(QueuePause.STOPPED, m.view.value!!.queue.paused)
        m.pause(a, false)
        m.finish(failed = true)
        tick()
        assertEquals(QueuePause.ERROR, m.view.value!!.queue.paused)
        m.pause(a, false)
        m.configure(settings.copy(enabled = false))
        tick()
        assertEquals(QueueDecision.SEND, m.enqueueIfNeeded("native", emptyList()))
        assertTrue(sent.isEmpty())
        m.configure(settings.copy(enabled = true))
        tick()
        assertEquals(1, sent.size)
    }

    @Test fun restoredOrUnconfirmedMessagesNeverRetryAutomatically() = runTest {
        val item = PendingMessage("check", emptyList())
        saves = listOf(ChatQueue(a, listOf(item), sending = item.id))
        val m = manager()
        m.finish()
        tick()
        assertTrue(sent.isEmpty())
        assertEquals(QueuePause.UNCONFIRMED, m.view.value!!.queue.paused)
        m.send(a, item.id)
        runCurrent()
        sent.single().rejected()
        tick(5000)
        assertEquals(1, sent.size)
        assertEquals(item, m.view.value!!.queue.items.single())
    }

    @Test fun limitsAreBoundedAndNonDestructive() = runTest {
        val m = manager()
        val large = ChatAttachment(name = "photo", path = "", base64 = "a".repeat(4_200_000))
        val attachments = mutableListOf(large)
        assertEquals(QueueDecision.QUEUED, m.enqueueIfNeeded("", attachments))
        attachments.clear()
        assertEquals(QueueDecision.FULL, m.enqueueIfNeeded("", listOf(large)))
        assertEquals(large, m.view.value!!.queue.items.single().attachments.single())
        m.remove(a)
        repeat(50) { m.add("message $it") }
        val first = m.view.value!!.queue.items.first()
        assertFalse(m.edit(a, first.id, "x".repeat(100_001)))
        assertEquals(QueueDecision.FULL, m.enqueueIfNeeded("51", emptyList()))
        assertEquals(50, m.view.value!!.queue.items.size)
        assertEquals(first, m.view.value!!.queue.items.first())
    }

    @Test fun selectionIsRecheckedAfterMediaRead() = runTest {
        val m = manager()
        readMs = 200
        m.add("queued")
        m.finish()
        tick()
        target = target.copy(key = b)
        m.refresh()
        tick()
        assertTrue(sent.isEmpty())
        target = target.copy(key = a)
        m.refresh()
        tick(1200)
        assertEquals("queued", sent.single().message.text)
    }

    @Test fun diskFailureKeepsItemsAndPausesSending() = runTest {
        val m = manager()
        fail = true
        m.add("keep")
        m.finish()
        tick()
        assertTrue(errors > 0)
        assertEquals(QueuePause.STORAGE, m.view.value!!.queue.paused)
        assertTrue(sent.isEmpty())
        assertEquals("keep", m.view.value!!.queue.items.single().text)
    }

    @Test fun temporaryIdRemappedAndEditsHoldTimer() = runTest {
        val m = manager()
        m.add("keep")
        m.rekey(a.agent, a.chat, "real")
        target = target.copy(key = a.copy(chat = "real"))
        m.refresh()
        m.finish()
        m.editing("editor")
        tick()
        assertTrue(sent.isEmpty())
        m.editing(null)
        tick()
        assertEquals("keep", sent.single().message.text)
    }
}

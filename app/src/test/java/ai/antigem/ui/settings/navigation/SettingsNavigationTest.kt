package ai.antigem.ui.settings.navigation

import ai.antigem.domain.model.AgentKind
import ai.antigem.ui.claude.ClaudeSettingsPage
import ai.antigem.ui.codex.CodexSettingsPage
import ai.antigem.ui.dsh.DshSettingsPage
import ai.antigem.ui.opencode.OpenCodeSettingsPage
import ai.antigem.ui.settings.SettingsSection
import ai.antigem.ui.settings.SettingsSection.*
import ai.antigem.ui.settings.chain
import ai.antigem.ui.settings.search.SearchTarget
import androidx.compose.runtime.mutableStateOf
import org.junit.Assert.*
import org.junit.Test

class SettingsNavigationTest {
    private var access = SettingsAvailability(
        agents = AgentKind.entries.toSet(),
        developer = false,
        remote = false,
        localInstalled = true,
        jarvisEnabled = false,
        voiceAssistant = false
    )
    private var unavailable = 0
    private var dismissed = 0

    private fun navigation(
        initial: SettingsRoute = SettingsRoute.Home,
        allowed: (SettingsSection) -> Boolean = { access.allows(it) }
    ) = SettingsNavigation(
        initial = initial,
        searchVisible = mutableStateOf(false),
        allowed = allowed,
        unavailable = { unavailable++ },
        dismiss = { dismissed++ }
    )

    @Test fun searchKeepsEveryAgentPageDistinct() {
        for (page in ClaudeSettingsPage.entries) {
            assertEquals(SettingsRoute.Claude(page), SettingsRoute.fromSearch(CLAUDE_PAGE, page.name))
        }
        for (page in OpenCodeSettingsPage.entries) {
            assertEquals(SettingsRoute.OpenCode(page), SettingsRoute.fromSearch(OPENCODE_PAGE, page.name))
        }
        for (page in CodexSettingsPage.entries) {
            assertEquals(SettingsRoute.Codex(page), SettingsRoute.fromSearch(CODEX_PAGE, page.name))
        }
        for (page in DshSettingsPage.entries) {
            assertEquals(SettingsRoute.Dsh(page), SettingsRoute.fromSearch(DSH_PAGE, page.name))
        }
        assertNull(SettingsRoute.fromSearch(CODEX_PAGE, "UNKNOWN"))
        assertNull(SettingsRoute.fromSearch(CLAUDE_PAGE, null))
        assertNull(SettingsRoute.fromSearch(PET_EDIT, "missing"))
    }

    @Test fun oldNamesSelectTheirOwnDefaultsAndCanBeRequestedAgain() {
        val nav = navigation()
        nav.receive(SettingsLaunch(SettingsRoute.Dsh(DshSettingsPage.MCP)))
        assertEquals(SettingsRoute.Dsh(DshSettingsPage.MCP), nav.current)
        nav.receive(SettingsLaunch.named("DSH_PAGE"))
        assertEquals(SettingsRoute.Dsh(DshSettingsPage.SERVER), nav.current)
        val original = SettingsLaunch.named("TERMINAL")
        nav.receive(original)
        nav.open(SERVERS)
        nav.receive(original)
        assertEquals(SERVERS, nav.current.section)
        nav.receive(SettingsLaunch.named("TERMINAL"))
        assertEquals(TERMINAL, nav.current.section)
        nav.receive(SettingsLaunch.named("unknown"))
        assertEquals(TERMINAL, nav.current.section)
        assertEquals(1, unavailable)
    }

    @Test fun aSecondRequestCannotReplaceThePendingServerDecision() {
        val nav = navigation(SettingsRoute.of(SERVERS))
        nav.serversUnsaved = true
        nav.receive(SettingsLaunch.named("TERMINAL"))
        nav.receive(SettingsLaunch.named("PETS"))
        assertTrue(nav.confirmingLeave)
        nav.keepEditing()
        assertEquals(SERVERS, nav.current.section)
        assertTrue(nav.serversUnsaved)
        nav.receive(SettingsLaunch.named("TERMINAL"))
        nav.receive(SettingsLaunch.named("PETS"))
        nav.discard()
        assertEquals(TERMINAL, nav.current.section)
        assertFalse(nav.confirmingLeave)
        assertEquals(0, dismissed)
    }

    @Test fun guardsManageSearchBackAndDone() {
        val nav = navigation(SettingsRoute.of(SERVERS))
        nav.serversUnsaved = true
        nav.open(SettingsRoute.Ubuntu("/selected"))
        assertTrue(nav.confirmingLeave)
        nav.keepEditing()
        nav.openSearch()
        var opened = 0
        nav.openResult(SettingsRoute.of(APPEARANCE)) { opened++ }
        assertTrue(nav.confirmingLeave)
        nav.keepEditing()
        assertEquals(0, opened)
        nav.back()
        assertFalse(nav.searchOpen)
        nav.back()
        assertTrue(nav.confirmingLeave)
        nav.keepEditing()
        nav.done()
        assertEquals(0, dismissed)
        nav.discard()
        nav.discard()
        assertEquals(1, dismissed)
    }

    @Test fun aResultReturnsToTheOriginalEntityAndOnlyItsOwnSearch() {
        val other = navigation()
        for (origin in listOf(
            SettingsRoute.LanguageTexts("translation"),
            SettingsRoute.Ubuntu("/instance"),
            SettingsRoute.Pet("pack:custom"),
            SettingsRoute.Codex(CodexSettingsPage.PROVIDERS)
        )) {
            // Exercise the chroot visit even on build variants without an Ubuntu runtime.
            val nav = navigation(origin, allowed = { true })
            nav.openSearch()
            nav.openResult(SettingsRoute.of(AGENT_MEMORY)) {
                nav.search.target = SearchTarget(AGENT_MEMORY, "row", page = null, title = "row", token = 1L)
            }
            assertNull(other.search.target)
            nav.open(AGENT_HISTORY)
            assertNull(nav.search.target)
            nav.back()
            assertEquals(AGENT_MEMORY, nav.current.section)
            nav.back()
            assertTrue(nav.searchOpen)
            assertFalse(other.search.backToResults)
            assertTrue(nav.search.backToResults)
            nav.back()
            assertEquals(origin, nav.current)
        }
    }

    @Test fun hiddenPagesCannotBeOpenedBySearchOrDirectRequests() {
        access = access.copy(agents = setOf(AgentKind.LOCAL), remote = true)
        val nav = navigation()
        for (section in listOf(DEVELOPER, DIAGNOSTICS, DEV_LOGS, DEV_RUNTIME, UTILITIES, TERMUX_ONLY,
            BACKUPS, JARVIS_SETUP, JARVIS_WAKE, JARVIS_VOICE, JARVIS_LISTEN, AGY_CLI, COMMANDS,
            CLAUDE_PAGE, OPENCODE_PAGE, CODEX_PAGE, DSH_PAGE)) {
            nav.receive(SettingsLaunch(section))
            nav.openResult(SettingsRoute.of(section)) { fail("Unavailable result $section") }
            assertEquals(SettingsRoute.Home, nav.current)
        }
        nav.open(LOCAL)
        assertEquals(LOCAL, nav.current.section)
        access = access.copy(agents = setOf(AgentKind.AGY))
        nav.invalidate()
        assertEquals(SettingsRoute.Home, nav.current)
    }

    @Test fun breadcrumbsUseTheDeclaredParentChain() {
        assertEquals(emptyList<SettingsSection>(), MAIN.chain())
        assertEquals(listOf(AGENTS, AGENT_MEMORY, AGENT_HISTORY), AGENT_HISTORY.chain())
        assertEquals(listOf(JARVIS, JARVIS_AGENT), JARVIS_AGENT.chain())
        assertEquals(listOf(CLAUDE, CLAUDE_PAGE), CLAUDE_PAGE.chain())
    }

    @Test fun directEntryStopsAtItsActualBoundary() {
        val nav = navigation(SettingsRoute.of(TERMINAL))
        nav.open(SERVERS)
        nav.back()
        assertEquals(TERMINAL, nav.current.section)
        nav.back()
        assertEquals(1, dismissed)
    }

    @Test fun searchCrossLinksUnwindToResultAndThenOrigin() {
        val nav = navigation(SettingsRoute.LanguageTexts("origin"))
        nav.openSearch()
        val result = SettingsRoute.Claude(ClaudeSettingsPage.MCP)
        nav.openResult(result) {}
        nav.open(REA)
        nav.open(ADB_CONNECT)
        nav.back()
        assertEquals(REA, nav.current.section)
        nav.back()
        assertEquals(result, nav.current)
        nav.back()
        assertTrue(nav.searchOpen)
        nav.back()
        assertEquals(SettingsRoute.LanguageTexts("origin"), nav.current)
    }

    @Test fun setupLinksCannotCreateALoop() {
        val nav = navigation()
        nav.open(REA)
        val first = nav.visit
        nav.open(REA_GROUPS)
        nav.open(REA)
        assertEquals(first, nav.visit)
        nav.back()
        assertTrue(nav.atRoot)
    }

    @Test fun invalidatedDestinationKeepsDirtyFormGuarded() {
        val nav = navigation(SettingsRoute.of(SERVERS))
        nav.serversUnsaved = true
        nav.open(CODEX)
        access = access.copy(agents = setOf(AgentKind.AGY))
        nav.discard()
        assertEquals(SERVERS, nav.current.section)
        nav.done()
        assertTrue(nav.confirmingLeave)
    }
}

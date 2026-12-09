package com.ai.assistance.operit.terminal.view.domain

import com.ai.assistance.operit.terminal.CommandExecutionEvent
import com.ai.assistance.operit.terminal.SessionManager
import com.ai.assistance.operit.terminal.TerminalManager
import com.ai.assistance.operit.terminal.data.CommandHistoryItem
import com.ai.assistance.operit.terminal.data.SessionInitState
import com.ai.assistance.operit.terminal.provider.type.TerminalType
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.mockito.Mockito.mock

class CommandCompletionLineEndingTest {
    private class RunningCommand {
        val events = mutableListOf<CommandExecutionEvent>()
        val completedSessions = mutableListOf<String>()
        val manager = SessionManager(mock(TerminalManager::class.java))
        val id = manager.createNewSession(terminalType = TerminalType.LOCAL).id
        val processor = OutputProcessor(
            onCommandExecutionEvent = { events += it },
            onCommandCompleted = { completedSessions += it },
        )

        init {
            manager.updateSession(id) { session ->
                session.copy(
                    initState = SessionInitState.READY,
                    currentExecutingCommand = CommandHistoryItem("running", "$ ", "false", "", true),
                )
            }
        }

        fun output(chunk: String) = processor.processOutput(id, chunk, manager)
    }

    @Test
    fun completionWithSplitCrLfKeepsExitCodeAndEmitsOnce() {
        val command = RunningCommand()
        command.output("before\r\n__OPERIT_COMMAND_DONE__:running:7\r")
        command.output("\n")

        val completion = command.events.single { it.isCompleted }
        assertEquals(7, completion.exitCode)
        assertEquals("before", completion.outputChunk.trimEnd())
        assertEquals(listOf(command.id), command.completedSessions)
        assertFalse(command.events.any { it.outputChunk.contains("__OPERIT_COMMAND_DONE__") })
    }

    @Test
    fun splitCrLfAfterCommandEchoStillWaitsForRealExit() {
        val command = RunningCommand()
        command.output("printf '__OPERIT_COMMAND_DONE__:running:%s\\n' $?\r")
        command.output("\n")
        assertTrue(command.events.none { it.isCompleted })

        command.output("__OPERIT_COMMAND_DONE__:running:1\n")
        assertEquals(1, command.events.single { it.isCompleted }.exitCode)
        assertFalse(command.events.any { it.outputChunk.contains("__OPERIT_COMMAND_DONE__") })
    }

    @Test
    fun bareCarriageReturnStillPublishesProgress() {
        val command = RunningCommand()
        command.output("working\r")
        assertEquals("working", command.manager.getSession(command.id)?.currentExecutingCommand?.output)

        command.output("done\r\n__OPERIT_COMMAND_DONE__:running:0\r\n")
        assertEquals(0, command.events.single { it.isCompleted }.exitCode)
    }

    @Test
    fun splitLineFeedDoesNotReachTheNextCommand() {
        val command = RunningCommand()
        command.output("__OPERIT_COMMAND_DONE__:running:0\r")
        command.manager.updateSession(command.id) { session ->
            session.copy(currentExecutingCommand = CommandHistoryItem("next", "$ ", "true", "", true))
        }
        command.output("\nnext output\r\n__OPERIT_COMMAND_DONE__:next:0\r\n")

        assertEquals(listOf("running", "next"), command.events.filter { it.isCompleted }.map { it.commandId })
        assertEquals(listOf("next output"), command.events.filter {
            it.commandId == "next" && !it.isCompleted && it.screen == null
        }.map { it.outputChunk })
    }
}

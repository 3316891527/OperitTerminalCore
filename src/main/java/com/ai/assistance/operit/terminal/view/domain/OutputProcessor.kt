package com.ai.assistance.operit.terminal.view.domain

import android.util.Log
import com.ai.assistance.operit.terminal.CommandExecutionEvent
import com.ai.assistance.operit.terminal.SessionDirectoryEvent
import com.ai.assistance.operit.terminal.SessionManager
import com.ai.assistance.operit.terminal.command.CommandCancellationRecovery
import com.ai.assistance.operit.terminal.data.SessionInitState
import com.ai.assistance.operit.terminal.data.TerminalSessionData
import com.ai.assistance.operit.terminal.view.domain.ansi.AnsiUtils
import com.ai.assistance.operit.terminal.view.domain.shell.ShellPromptStream

/**
 * 终端输出的会话处理状态
 * @property justHandledCarriageReturn 如果最近处理的行分隔符是回车符（CR），则为 true
 */
private data class SessionProcessingState(
    var justHandledCarriageReturn: Boolean = false,
    var skipLineFeedAfterMarker: Boolean = false,
    val promptStream: ShellPromptStream = ShellPromptStream()
)

/**
 * 终端输出处理器
 * 负责处理和解析终端输出，更新会话状态
 */
class OutputProcessor(
    private val onCommandExecutionEvent: (CommandExecutionEvent) -> Unit = {},
    private val onDirectoryChangeEvent: (SessionDirectoryEvent) -> Unit = {},
    private val onCommandCompleted: (String) -> Unit = {},
    private val onShellPrompt: (String) -> Unit = {},
    private val onTerminalResponse: (sessionId: String, response: String) -> Unit = { _, _ -> },
) {

    private val sessionStates = java.util.concurrent.ConcurrentHashMap<String, SessionProcessingState>()

    companion object {
        private const val TAG = "OutputProcessor"
        private const val MAX_LINES_PER_HISTORY_ITEM = 10

        private const val MAX_RAW_BUFFER_CHARS = 256 * 1024
        private const val MAX_OUTPUT_PAGES_PER_COMMAND = 100
        private const val COMMAND_COMPLETION_MARKER_PREFIX = "__OPERIT_COMMAND_DONE__:"
    }

    /**
     * 处理终端输出
     */
    fun processOutput(sessionId: String, chunk: String, sessionManager: SessionManager) {
        val session = sessionManager.getSession(sessionId) ?: return
        synchronized(session.commandLifecycle) {
            if (session.commandLifecycle.closed) return
            processSessionOutput(sessionId, chunk, sessionManager)
            val current = sessionManager.getSession(sessionId) ?: return
            if (current.isFullscreen || current.rawBuffer.isNotEmpty() || chunk.contains('\r')) {
                publishScreen(current)
            }
        }
    }

    private fun screenText(session: TerminalSessionData): String =
        session.ansiParser.getScreenContent().map { row ->
            row.joinToString("") { it.char.toString() }.trimEnd()
        }.filterNot {
            it.contains(COMMAND_COMPLETION_MARKER_PREFIX) || it.contains(CommandCancellationRecovery.PROTOCOL_NAME)
        }
            .joinToString("\n").trimEnd().takeLast(12_000)

    private fun publishScreen(session: TerminalSessionData) {
        val item = session.currentExecutingCommand ?: return
        val screen = screenText(session)
        if (screen == session.commandLifecycle.latestScreen) return
        session.commandLifecycle.latestScreen = screen
        onCommandExecutionEvent(CommandExecutionEvent(
            commandId = item.id, sessionId = session.id, outputChunk = "", isCompleted = false,
            screen = screen,
        ))
    }

    private fun processSessionOutput(
        sessionId: String,
        chunk: String,
        sessionManager: SessionManager
    ) {
        if (sessionManager.getSession(sessionId) == null) return
        val state = sessionStates.getOrPut(sessionId) { SessionProcessingState() }
        for (part in state.promptStream.feed(chunk)) {
            when (part) {
                is ShellPromptStream.Part.Output -> processTerminalOutput(sessionId, part.text, sessionManager)
                is ShellPromptStream.Part.Prompt -> handleShellPrompt(sessionId, part.directory, sessionManager)
                is ShellPromptStream.Part.CancellationAcknowledgement -> {
                    val session = sessionManager.getSession(sessionId) ?: return
                    finishCancellationRecovery(session, part.token)
                }
            }
        }
    }

    /** Route replies to the source session even while another session is selected. */
    internal fun processAnsiOutput(session: TerminalSessionData, chunk: String) {
        session.ansiParser.parseWithResponses(chunk).forEach { response ->
            onTerminalResponse(session.id, response)
        }
    }

    private fun processTerminalOutput(
        sessionId: String,
        chunk: String,
        sessionManager: SessionManager
    ) {
        val session = sessionManager.getSession(sessionId) ?: return
        session.rawBuffer.append(chunk)

        if (session.rawBuffer.length > MAX_RAW_BUFFER_CHARS) {
            val over = session.rawBuffer.length - MAX_RAW_BUFFER_CHARS
            session.rawBuffer.delete(0, over)
        }

        Log.d(TAG, "Processing chunk for session $sessionId. New buffer size: ${session.rawBuffer.length}")

        // 先将整个数据块交给渲染器，不能因模式切换丢掉进入、退出或选项内容。
        processAnsiOutput(session, chunk)
        detectFullscreenMode(sessionId, session.rawBuffer, sessionManager)
        
        // 如果在全屏模式下，跳过行解析逻辑（全屏应用自己管理屏幕）
        if (sessionManager.getSession(sessionId)?.isFullscreen == true) {
            // 不需要再次解析，ansiParser 已经更新
            return
        }

        val state = sessionStates.getOrPut(sessionId) { SessionProcessingState() }

        // 从缓冲区中提取并处理行
        while (session.rawBuffer.isNotEmpty()) {
            if (state.skipLineFeedAfterMarker) {
                state.skipLineFeedAfterMarker = false
                if (session.rawBuffer.first() == '\n') {
                    session.rawBuffer.deleteCharAt(0)
                    continue
                }
            }
            val bufferContent = session.rawBuffer.toString()
            val newlineIndex = bufferContent.indexOf('\n')
            val carriageReturnIndex = bufferContent.indexOf('\r')

            if (carriageReturnIndex != -1 && (newlineIndex == -1 || carriageReturnIndex < newlineIndex)) {
                // We have a carriage return.
                val line = bufferContent.substring(0, carriageReturnIndex)

                val isCRLF = carriageReturnIndex + 1 < bufferContent.length && bufferContent[carriageReturnIndex + 1] == '\n'
                val consumedLength = if (isCRLF) carriageReturnIndex + 2 else carriageReturnIndex + 1

                session.rawBuffer.delete(0, consumedLength)

                if (isCRLF) {
                    // It's a CRLF, treat as a normal line. `processLine` will handle the
                    // case where this CRLF finalizes a progress-updated line.
                    Log.d(TAG, "Processing CRLF line: '$line'")
                    processLine(sessionId, line, sessionManager)
                } else if (line.contains(COMMAND_COMPLETION_MARKER_PREFIX) &&
                    sessionManager.getSession(sessionId)?.initState == SessionInitState.READY &&
                    handleCommandCompletionMarker(sessionId, AnsiUtils.stripAnsi(line), sessionManager)
                ) {
                    // PTY 可能分两次交付 CRLF。完成标记优先于进度更新，余下的 LF 不进入下一条命令。
                    state.justHandledCarriageReturn = false
                    state.skipLineFeedAfterMarker = true
                } else {
                    // It's just CR, treat as a progress update.
                    Log.d(TAG, "Processing CR line: '$line'")
                    handleCarriageReturn(sessionId, line, sessionManager)
                }
            } else if (newlineIndex != -1) {
                // We have a newline without a preceding carriage return.
                val line = bufferContent.substring(0, newlineIndex)
                session.rawBuffer.delete(0, newlineIndex + 1)
                Log.d(TAG, "Processing LF line: '$line'")
                processLine(sessionId, line, sessionManager)
            } else {
                // No full line-terminator found in the buffer.
                
                // 首先检查是否是进度行（优先级最高，避免被误判为提示符）
                if (AnsiUtils.isProgressLine(bufferContent)) {
                    Log.d(TAG, "Detected progress line in buffer: '$bufferContent'")
                    val cleanContent = AnsiUtils.stripAnsi(bufferContent)
                    Log.d(TAG, "Stripped progress line: '$cleanContent'")
                    handleCarriageReturn(sessionId, bufferContent, sessionManager)
                    session.rawBuffer.clear()
                    continue // Re-check buffer in case more data came in
                }
                
                // 然后检查是否是提示符
                val cleanContent = AnsiUtils.stripAnsi(bufferContent)
                
                // 检查是否是普通 shell 提示符
                val isShellPrompt = !state.promptStream.hasPromptProtocol && isPrompt(cleanContent)
                
                // 使用 PTY 模式检测是否在等待输入
                val isWaitingInput = isInteractivePrompt(cleanContent, sessionId, sessionManager)
                
                if (isShellPrompt || isWaitingInput) {
                    Log.d(TAG, "Processing remaining buffer as interactive/shell prompt: '$bufferContent'")
                    // Since this is not a newline-terminated line, the justHandledCarriageReturn
                    // state from a previous CR is not relevant here. We reset it to ensure
                    // the prompt is processed correctly by handleReadyState.
                    state.justHandledCarriageReturn = false
                    
                    // 如果是交互式提示符（非普通 shell 提示符），进入交互模式
                    if (isWaitingInput && !isShellPrompt) {
                        handleInteractivePrompt(sessionId, cleanContent, sessionManager)
                    } else {
                        processLine(sessionId, bufferContent, sessionManager)
                    }
                    session.rawBuffer.clear()
                }
                break // Exit loop, wait for more data.
            }
        }
    }

    /**
     * 清理已关闭会话的处理状态，避免状态表长期增长。
     */
    fun clearSessionState(sessionId: String) {
        sessionStates.remove(sessionId)
    }

    private fun handleCarriageReturn(sessionId: String, line: String, sessionManager: SessionManager) {
        val cleanLine = AnsiUtils.stripAnsi(line)
        if (cleanLine.contains(CommandCancellationRecovery.PROTOCOL_NAME)) return
        val session = sessionManager.getSession(sessionId) ?: return
        if (session.initState != SessionInitState.READY) {
            processLine(sessionId, line, sessionManager)
            return
        }
        
        // 检查是否是命令提示符（优先级最高）
        // 即使是 CR line，如果是提示符也应该作为命令完成处理
        if (handlePrompt(sessionId, cleanLine, sessionManager)) {
            Log.d(TAG, "Detected prompt in CR line: '$cleanLine'")
            sessionStates[sessionId]?.justHandledCarriageReturn = false
            return
        }
        
        // 只有在清理后的内容非空时才处理为进度更新
        // 空内容（如 ANSI 控制序列）不应影响下一行的处理
        if (cleanLine.isNotEmpty()) {
            updateProgressOutput(sessionId, cleanLine, sessionManager)
            sessionStates[sessionId]?.justHandledCarriageReturn = true
        }
        // 如果是空内容（纯 ANSI 控制序列），不设置 justHandledCarriageReturn
        // 这样下一行会被正常处理，而不是被当作进度更新
    }

    private fun processLine(
        sessionId: String,
        line: String,
        sessionManager: SessionManager
    ) {
        val session = sessionManager.getSession(sessionId) ?: return
        if (line.contains(CommandCancellationRecovery.PROTOCOL_NAME)) return

        when (session.initState) {
            SessionInitState.INITIALIZING -> {
                handleInitializingState(sessionId, line, sessionManager)
            }
            SessionInitState.LOGGED_IN -> {
                handleLoggedInState(sessionId, line, sessionManager)
            }
            SessionInitState.AWAITING_FIRST_PROMPT -> {
                handleAwaitingFirstPromptState(sessionId, line, sessionManager)
            }
            SessionInitState.READY -> {
                if (handleCommandCompletionMarker(
                        sessionId,
                        AnsiUtils.stripAnsi(line),
                        sessionManager
                    )
                ) {
                    return
                }

                val state = sessionStates.getOrPut(sessionId) { SessionProcessingState() }
                if (state.justHandledCarriageReturn) {
                    // A newline is received after a carriage return. This finalizes the line that was being updated.
                    state.justHandledCarriageReturn = false // Reset state immediately

                    val cleanLine = AnsiUtils.stripAnsi(line)

                    if (cleanLine.isNotEmpty()) {
                        updateProgressOutput(sessionId, cleanLine, sessionManager)
                    }

                    // Always append a newline to finalize the line and move to the next.
                    val currentItem = session.currentExecutingCommand
                    if (currentItem != null) {
                        session.currentCommandOutput.append('\n')
                        currentItem.setOutput(session.currentCommandOutput.toString())
                    }
                } else {
                    handleReadyState(sessionId, line, sessionManager)
                }
            }
        }
    }

    private fun handleInitializingState(
        sessionId: String,
        line: String,
        sessionManager: SessionManager
    ) {
        if (line.contains("LOGIN_SUCCESSFUL")) {
            Log.d(TAG, "Login successful marker found.")
            sessionManager.getSession(sessionId)?.let { session ->
                session.currentCommandOutput.clear()
                sessionManager.updateSession(sessionId) {
                    it.copy(initState = SessionInitState.LOGGED_IN)
                }
            }
        }
    }

    private fun handleLoggedInState(
        sessionId: String,
        line: String,
        sessionManager: SessionManager
    ) {
        if (AnsiUtils.stripAnsi(line).contains("TERMINAL_READY")) {
            Log.d(TAG, "TERMINAL_READY marker found.")
            sessionManager.updateSession(sessionId) { session ->
                session.copy(initState = SessionInitState.AWAITING_FIRST_PROMPT)
            }
        }
    }

    private fun handleAwaitingFirstPromptState(
        sessionId: String,
        line: String,
        sessionManager: SessionManager
    ) {
        val cleanLine = AnsiUtils.stripAnsi(line)
        Log.d(TAG, "handleAwaitingFirstPromptState: checking line: '$cleanLine'")
        if (handlePrompt(sessionId, cleanLine, sessionManager)) {
            Log.d(TAG, "First prompt detected. Session is now ready.")
            sessionManager.updateSession(sessionId) { session ->
                session.copy(initState = SessionInitState.READY)
            }
            
            clearInitialScreen(sessionId, sessionManager)
        } else {
            Log.d(TAG, "Not a prompt, continuing to wait...")
        }
    }

    private fun handleReadyState(
        sessionId: String,
        line: String,
        sessionManager: SessionManager
    ) {
        val cleanLine = AnsiUtils.stripAnsi(line)
        Log.d(TAG, "Stripped line: '$cleanLine'")

        // 跳过TERMINAL_READY信号
        if (cleanLine.trim() == "TERMINAL_READY") {
            return
        }

        val session = sessionManager.getSession(sessionId) ?: return

        // A wrapped command emits a unique marker with the real shell exit code.
        if (handleCommandCompletionMarker(sessionId, cleanLine, sessionManager)) {
            return
        }

        // 检测命令回显
        if (isCommandEcho(cleanLine, session)) {
            Log.d(TAG, "Ignoring command echo: '$cleanLine'")
            return
        }

        // 优先处理常规提示符，因为它表示命令结束
        if (handlePrompt(sessionId, cleanLine, sessionManager)) {
            return
        }

        // 注意：不在这里检测交互式提示符，因为这里处理的是以 CRLF 结束的完整行
        // 真正的交互式提示符通常不以换行结束，会在 buffer 末尾被检测到（第 118 行）

        // 处理普通输出
        updateCommandOutput(sessionId, cleanLine, sessionManager)
    }

    private fun handleCommandCompletionMarker(
        sessionId: String,
        cleanLine: String,
        sessionManager: SessionManager
    ): Boolean {
        val session = sessionManager.getSession(sessionId) ?: return false
        val currentCommand = session.currentExecutingCommand ?: return false
        if (!currentCommand.isExecuting) return false

        val marker = "$COMMAND_COMPLETION_MARKER_PREFIX${currentCommand.id}"
        val markerIndex = cleanLine.indexOf(marker)
        if (markerIndex < 0) return false

        val markerTail = cleanLine.substring(markerIndex + marker.length)
        val exitCode = markerTail.removePrefix(":").trim().toIntOrNull()
        if (exitCode != null && cleanLine.trimStart().startsWith(marker)) {
            finishCurrentCommand(sessionId, sessionManager, exitCode)
        } else {
            // The PTY echoes the injected printf command; it is not command output.
            Log.d(TAG, "Ignoring command completion marker echo: '$cleanLine'")
        }
        return true
    }

    /**
     * 检测是否是提示符
     */
    fun isPrompt(line: String): Boolean {
        val cwdPromptRegex = Regex("<cwd>(.*)</cwd>.*[#$]")
        if (cwdPromptRegex.containsMatchIn(line)) {
            return true
        }

        val trimmed = line.trim()
        return trimmed.endsWith("$") ||
                trimmed.endsWith("#") ||
                trimmed.endsWith("$ ") ||
                trimmed.endsWith("# ") ||
                Regex(".*@[a-zA-Z0-9.\\-]+\\s?:\\s?~?/?.*[#$]\\s*$").matches(trimmed) ||
                Regex("root@[a-zA-Z0-9.\\-]+:\\s?~?/?.*#\\s*$").matches(trimmed)
    }

    /**
     * 处理提示符
     */
    private fun handlePrompt(
        sessionId: String,
        line: String,
        sessionManager: SessionManager
    ): Boolean {
        if (sessionStates[sessionId]?.promptStream?.hasPromptProtocol == true) return false
        val session = sessionManager.getSession(sessionId) ?: return false

        val cwdPromptRegex = Regex("<cwd>(.*)</cwd>.*[#$]")
        val match = cwdPromptRegex.find(line)

        val isAPrompt = if (match != null) {
            val path = match.groups[1]?.value?.trim() ?: "~"
            sessionManager.updateSession(sessionId) { session ->
                session.copy(currentDirectory = "$path $")
            }
            
            // 发出目录变化事件
            onDirectoryChangeEvent(SessionDirectoryEvent(
                sessionId = sessionId,
                currentDirectory = "$path $"
            ))
            
            Log.d(TAG, "Matched CWD prompt. Path: $path")

            val outputBeforePrompt = line.substring(0, match.range.first)
            if (outputBeforePrompt.isNotBlank()) {
                session.currentCommandOutput.append(outputBeforePrompt)
            }
            true
        } else {
            val trimmed = line.trim()
            val isFallbackPrompt = trimmed.endsWith("$") ||
                    trimmed.endsWith("#") ||
                    trimmed.endsWith("$ ") ||
                    trimmed.endsWith("# ") ||
                    Regex(".*@[a-zA-Z0-9.\\-]+\\s?:\\s?~?/?.*[#$]\\s*$").matches(trimmed) ||
                    Regex("root@[a-zA-Z0-9.\\-]+:\\s?~?/?.*#\\s*$").matches(trimmed)

            if (isFallbackPrompt) {
                val regex = Regex(""".*:\s*(~?/?.*)\s*[#$]$""")
                val matchResult = regex.find(trimmed)
                val cleanPrompt = matchResult?.groups?.get(1)?.value?.trim() ?: trimmed
                sessionManager.updateSession(sessionId) { session ->
                    session.copy(currentDirectory = "${cleanPrompt} $")
                }
                
                // 发出目录变化事件
                onDirectoryChangeEvent(SessionDirectoryEvent(
                    sessionId = sessionId,
                    currentDirectory = "${cleanPrompt} $"
                ))
                
                Log.d(TAG, "Matched fallback prompt: $cleanPrompt")
                true
            } else {
                false
            }
        }

        if (isAPrompt) {
            // 检测到常规提示符，表示我们回到了shell。
            // 确保退出任何持久的交互模式。
            if (session.isInteractiveMode) {
                sessionManager.updateSession(sessionId) {
                    it.copy(
                        isInteractiveMode = false,
                        interactivePrompt = ""
                    )
                }
            }
            if (session.currentExecutingCommand?.isExecuting == true) {
                // Wrapped commands complete through the marker so the exit code is preserved.
                Log.d(TAG, "Prompt observed before command completion marker for session $sessionId")
                return true
            }
            finishCurrentCommand(sessionId, sessionManager)
            return true
        }
        return false
    }

    /**
     * 使用 PTY 模式和可见提示文本检测是否正在等待交互式输入。
     * 规范模式下仅凭 FIONREAD=0 不能判断程序是否真的在等待输入。
     */
    fun isInteractivePrompt(line: String, sessionId: String, sessionManager: SessionManager): Boolean {
        val session = sessionManager.getSession(sessionId) ?: return false
        val pty = session.pty ?: return false
        
        // 只在有命令执行时才检测（避免误判普通 shell 提示符）
        if (session.currentExecutingCommand?.isExecuting != true) {
            return false
        }
        
        try {
            val ptyMode = pty.getPtyMode()
            val textLooksLikeInputPrompt = looksLikeCanonicalInputPrompt(line)

            // FIONREAD == 0 is normal after the reader consumes a chunk. Only
            // non-canonical mode is strong evidence; canonical mode needs a prompt hint.
            if (ptyMode.isCanonicalMode) {
                if (!textLooksLikeInputPrompt) return false
            } else if (!ptyMode.isWaitingForInput()) {
                return false
            }

            val mode = if (ptyMode.isCanonicalMode) "canonical" else "non-canonical"
            Log.d(TAG, "Detected interactive prompt ($mode mode, available=${ptyMode.availableBytes}): $line")

            return true
        } catch (e: Exception) {
            Log.e(TAG, "Error checking PTY mode", e)
            return false
        }
    }


    private fun looksLikeCanonicalInputPrompt(line: String): Boolean {
        val normalized = AnsiUtils.stripAnsi(line).trim().lowercase()
        if (normalized.isBlank()) return false

        val inputHints = listOf(
            "password",
            "passphrase",
            "username",
            "login",
            "confirm",
            "continue",
            "press enter",
            "select",
            "choose",
            "[y/n]",
            "(y/n)",
            "yes/no"
        )
        return inputHints.any { normalized.contains(it) }
    }

    private fun handleInteractivePrompt(
        sessionId: String,
        cleanLine: String,
        sessionManager: SessionManager
    ) {
        Log.d(TAG, "Detected interactive prompt: $cleanLine")
        val session = sessionManager.getSession(sessionId) ?: return
        
        sessionManager.updateSession(sessionId) { session ->
            session.copy(
                isWaitingForInteractiveInput = true,
                lastInteractivePrompt = cleanLine,
                isInteractiveMode = true, // 统一标记为交互模式
                interactivePrompt = cleanLine
            )
        }

        // 将交互式提示添加到当前命令的输出中
        if (cleanLine.isNotBlank()) {
            updateCommandOutput(sessionId, cleanLine, sessionManager)
        }
    }



    private fun isCommandEcho(cleanLine: String, session: TerminalSessionData): Boolean {
        val lastExecutingItem = session.currentExecutingCommand
        if (lastExecutingItem != null && lastExecutingItem.isExecuting) {
            val commandToCheck = lastExecutingItem.command.trim()
            val lineToCheck = cleanLine.trim()
            val isMatch = lineToCheck == commandToCheck

            if (session.currentCommandOutput.isEmpty() && isMatch) {
                return true
            }
        }
        return false
    }

    private fun updateCommandOutput(
        sessionId: String,
        cleanLine: String,
        sessionManager: SessionManager
    ) {
        val session = sessionManager.getSession(sessionId) ?: return
        val currentItem = session.currentExecutingCommand

        if (currentItem != null && currentItem.isExecuting) {
            val builder = session.currentCommandOutput
            // 确保输出之间有换行符
            if (builder.isNotEmpty() && builder.last() != '\n') {
                builder.append('\n')
            }
            builder.append(cleanLine)

            // 实时更新当前输出块
            currentItem.setOutput(builder.toString())
            session.currentOutputLineCount++
            
            // 发出命令执行过程事件
            onCommandExecutionEvent(CommandExecutionEvent(
                commandId = currentItem.id,
                sessionId = sessionId,
                outputChunk = cleanLine,
                isCompleted = false
            ))

            if (session.currentOutputLineCount >= MAX_LINES_PER_HISTORY_ITEM) {
                // 当前页已满，将其添加到已完成的页面列表并开始新的一页
                while (currentItem.outputPages.size >= MAX_OUTPUT_PAGES_PER_COMMAND) {
                    currentItem.outputPages.removeAt(0)
                }
                currentItem.outputPages.add(currentItem.output)
                builder.clear()
                session.currentOutputLineCount = 0
                currentItem.setOutput("") // 为新页面清空实时输出
            }
        }
    }

    private fun updateProgressOutput(
        sessionId: String,
        cleanLine: String,
        sessionManager: SessionManager
    ) {
        val session = sessionManager.getSession(sessionId) ?: return
        val builder = session.currentCommandOutput
        val lastExecutingItem = session.currentExecutingCommand

        if (lastExecutingItem != null && lastExecutingItem.isExecuting) {
             // More efficient way to replace the last line
            val lastNewlineIndex = builder.lastIndexOf('\n')
            if (lastNewlineIndex != -1) {
                // Found a newline, replace everything after it
                builder.setLength(lastNewlineIndex + 1)
                builder.append(cleanLine)
            } else {
                // No newline, replace the whole buffer
                builder.clear()
                builder.append(cleanLine)
            }
            // Update history from the builder
            lastExecutingItem.setOutput(builder.toString().trimEnd())
        }
    }

    private fun finishCurrentCommand(
        sessionId: String,
        sessionManager: SessionManager,
        exitCode: Int? = 0
    ) {
        sessionManager.updateSession(sessionId) { session ->
            session.copy(
                isWaitingForInteractiveInput = false,
                lastInteractivePrompt = "",
                isInteractiveMode = false,
                interactivePrompt = ""
            )
        }

        val session = sessionManager.getSession(sessionId) ?: return
        finishExecutingCommand(session, exitCode)
    }

    /** 只完成仍被当前取消请求持有的命令；恢复确认不伪造原命令退出码。 */
    internal fun finishCancellationRecovery(session: TerminalSessionData, token: String): Boolean {
        synchronized(session.commandLifecycle) {
            val lifecycle = session.commandLifecycle
            val recovery = lifecycle.cancellationRecovery ?: return false
            val current = session.currentExecutingCommand ?: return false
            if (lifecycle.closed || lifecycle.cancellingCommandId != current.id ||
                recovery.commandId != current.id || !current.isExecuting ||
                !recovery.acceptsAcknowledgement(token)) return false
            finishExecutingCommand(session, exitCode = null)
            return true
        }
    }

    private fun finishExecutingCommand(session: TerminalSessionData, exitCode: Int?) {
        val sessionId = session.id
        val lastExecutingItem = session.currentExecutingCommand
        if (lastExecutingItem != null && lastExecutingItem.isExecuting) {
            val finalOutput = buildString {
                if (lastExecutingItem.outputPages.isNotEmpty()) {
                    append(lastExecutingItem.outputPages.joinToString("\n"))
                }
                val tail = session.currentCommandOutput.toString().trim()
                if (tail.isNotEmpty()) {
                    if (isNotEmpty()) append('\n')
                    append(tail)
                }
            }.trim()

            lastExecutingItem.setOutput(finalOutput)
            lastExecutingItem.setExecuting(false)

            Log.i(TAG, "Finishing command ${lastExecutingItem.id} for session $sessionId")
            
            // 发出命令完成事件
            onCommandExecutionEvent(CommandExecutionEvent(
                commandId = lastExecutingItem.id,
                sessionId = sessionId,
                outputChunk = finalOutput,
                isCompleted = true,
                exitCode = exitCode,
                terminationReason = if (session.commandLifecycle.cancellingCommandId == lastExecutingItem.id)
                    "cancelled" else null,
                screen = screenText(session),
            ))

            // Clear the reference since command is no longer executing
            session.currentExecutingCommand = null
            session.currentCommandOutput.clear()
            
            // 通知命令已完成，可以处理下一个队列命令
            onCommandCompleted(sessionId)
        }
    }

    fun handleCommandDispatchFailure(
        sessionId: String,
        message: String,
        sessionManager: SessionManager
    ) {
        val session = sessionManager.getSession(sessionId) ?: return
        val currentCommand = session.currentExecutingCommand
        if (currentCommand?.isExecuting != true) return

        updateCommandOutput(
            sessionId = sessionId,
            cleanLine = "Terminal command dispatch failed: $message",
            sessionManager = sessionManager
        )
        finishCurrentCommand(sessionId, sessionManager, exitCode = -1)
    }

    fun handleSessionExit(
        sessionId: String,
        message: String,
        sessionManager: SessionManager,
        exitCode: Int = -1,
    ) {
        val session = sessionManager.getSession(sessionId) ?: return
        synchronized(session.commandLifecycle) {
            finishClosedSession(session, message, exitCode.takeIf { it >= 0 })
        }
    }

    /** 显式关闭和 EOF 共用同一标志，脱离状态表后仍能完成全部等待方。 */
    fun finishClosedSession(
        session: TerminalSessionData,
        message: String,
        sessionExitCode: Int? = null,
    ) {
        synchronized(session.commandLifecycle) {
            if (session.commandLifecycle.closed) return
            session.commandLifecycle.closed = true
            val tail = AnsiUtils.stripAnsi(session.rawBuffer.toString())
            session.rawBuffer.clear()
            session.ansiParser.parse("\r\n$message\r\n")
            val running = session.currentExecutingCommand
            if (running?.isExecuting == true) {
                val output = buildString {
                    if (running.outputPages.isNotEmpty()) append(running.outputPages.joinToString("\n"))
                    val buffered = session.currentCommandOutput.toString() + tail
                    if (buffered.isNotEmpty()) {
                        if (isNotEmpty() && last() != '\n') append('\n')
                        append(buffered)
                    }
                    if (isNotEmpty() && last() != '\n') append('\n')
                    append(message)
                }.trim()
                running.setOutput(output)
                running.setExecuting(false)
                onCommandExecutionEvent(CommandExecutionEvent(
                    commandId = running.id, sessionId = session.id, outputChunk = output, isCompleted = true,
                    terminationReason = "session_closed", sessionExitCode = sessionExitCode,
                    screen = screenText(session),
                ))
            }
            session.commandQueue.forEach { queued ->
                onCommandExecutionEvent(CommandExecutionEvent(
                    commandId = queued.id, sessionId = session.id, outputChunk = "", isCompleted = true,
                    terminationReason = "session_closed",
                ))
            }
            session.currentExecutingCommand = null
            session.currentCommandOutput.clear()
            session.currentOutputLineCount = 0
            session.commandQueue.clear()
            session.commandLifecycle.cancellationRecovery = null
        }
    }

    /**
     * 检测并处理全屏模式切换
     * @return 如果处理了全屏模式切换，则返回 true
     */
    private fun detectFullscreenMode(sessionId: String, buffer: StringBuilder, sessionManager: SessionManager): Boolean {
        // CSI ? 1049 h: 启用备用屏幕缓冲区（进入全屏模式）
        // CSI ? 1049 l: 禁用备用屏幕缓冲区（退出全屏模式）
        val enterFullscreen = "\u001B[?1049h"
        val exitFullscreen = "\u001B[?1049l"

        val bufferContent = buffer.toString()

        val enterIndex = bufferContent.lastIndexOf(enterFullscreen)
        val exitIndex = bufferContent.lastIndexOf(exitFullscreen)

        if (enterIndex > exitIndex) {
            Log.d(TAG, "Entering fullscreen mode for session $sessionId")
            
            sessionManager.updateSession(sessionId) { session ->
                session.copy(isFullscreen = true)
            }
            
            // 清空缓冲区，ansiParser 已经包含所有内容
            buffer.clear()
            return true
        }

        if (exitIndex != -1) {
            Log.d(TAG, "Exiting fullscreen mode for session $sessionId")
            val outputBeforeExit = bufferContent.substring(0, exitIndex)

            // 更新最后一个命令的输出
            if (outputBeforeExit.isNotEmpty()) {
                updateCommandOutput(sessionId, outputBeforeExit, sessionManager)
            }

            sessionManager.updateSession(sessionId) { session ->
                session.copy(isFullscreen = false)
            }

            // 消耗包括退出代码在内的所有内容
            buffer.delete(0, exitIndex + exitFullscreen.length)

            // The command completion marker will arrive after the full-screen process exits.
            return true
        }
        return false
    }

    /** 只清理初始化画面，终端就绪后直接从左上角输入。 */
    private fun clearInitialScreen(sessionId: String, sessionManager: SessionManager) {
        sessionManager.getSession(sessionId)?.ansiParser?.parse("\u001b[2J\u001b[H")
    }

    private fun handleShellPrompt(sessionId: String, directory: String, sessionManager: SessionManager) {
        val session = sessionManager.getSession(sessionId) ?: return
        if (session.rawBuffer.isNotEmpty()) {
            val tail = session.rawBuffer.toString()
            session.rawBuffer.clear()
            processLine(sessionId, tail, sessionManager)
        }
        val state = sessionStates.getOrPut(sessionId) { SessionProcessingState() }
        state.justHandledCarriageReturn = false
        if (session.initState != SessionInitState.READY) clearInitialScreen(sessionId, sessionManager)
        val currentDirectory = "$directory $"
        sessionManager.updateSession(sessionId) {
            it.copy(
                initState = SessionInitState.READY,
                currentDirectory = currentDirectory,
                isFullscreen = false,
                isWaitingForInteractiveInput = false,
                lastInteractivePrompt = "",
                isInteractiveMode = false,
                interactivePrompt = ""
            )
        }
        onDirectoryChangeEvent(SessionDirectoryEvent(sessionId, currentDirectory))
        // 提示符本身不结束运行命令，取消期间仅用来触发带令牌的 shell 确认。
        onShellPrompt(sessionId)
    }
}

package dev.tmls.term

import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.os.Handler
import android.os.Looper
import android.util.Log
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateListOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import com.termux.terminal.TerminalSession
import com.termux.terminal.TerminalSessionClient
import com.termux.view.TerminalView
import dev.tmls.core.openArgv
import dev.tmls.core.prefixArgv
import dev.tmls.core.run
import dev.tmls.settings.Settings
import dev.tmls.ssh.BundledTools
import java.util.concurrent.Executors

/**
 * One open tab (spec TERM-1): a Termux [TerminalSession] running `ssh -t HOST tmux new -A -s NAME`.
 * Closing the tab ends ssh only; the tmux session lives on on the host.
 */
class Tab(val id: Long, val host: String, name: String, session: TerminalSession) {
    /** The tmux session's name; changes when the list renames it. */
    var name: String by mutableStateOf(name)
        internal set
    var session: TerminalSession by mutableStateOf(session)
        internal set
    /** Why ssh ended (TERM-3), or null while it runs. */
    var ended: Ended? by mutableStateOf(null)
        internal set
    /** When the automatic reattach runs (`SystemClock.elapsedRealtime`), or null: none planned. */
    var retryAt: Long? by mutableStateOf(null)
        internal set
    /** Automatic reattaches in a row that did not stay up (TERM-3's backoff step). */
    internal var attempts = 0
    /** When the current ssh started (`elapsedRealtime`). */
    internal var startedAt = 0L
    /** The composer's text for this tab (KB-8). */
    var draft: String by mutableStateOf("")
    /** What the composer's last Send did, for the line under it (KB-8); null: nothing yet. */
    var sendStatus: SendStatus? by mutableStateOf(null)
        internal set
    /** The host's tmux prefix as bytes to send (KB-1 PREFIX); C-b until the host says otherwise. */
    @Volatile var prefix: String = "\u0002"
        internal set

    val label: String get() = "$host: $name"
}

/** The composer's last Send: [ok] false when it fell back to the terminal or failed. */
data class SendStatus(val message: String, val ok: Boolean)

/**
 * How a tab's ssh ended, for the bar over the dead screen (TERM-3, SEC-5). [reconnect]: the
 * connection was lost, so the tab reattaches by itself with backoff.
 */
data class Ended(val message: String, val hostKeyChanged: Boolean = false, val reconnect: Boolean = false)

/**
 * Owns the tabs (spec ARCH-5): lives as long as the process, which [TerminalService] keeps in the
 * foreground while any tab is open, so tabs survive the Activity going away (rotation, Recents).
 * Everything here runs on the main thread, like Termux's sessions.
 */
class SessionManager(
    private val context: Context,
    private val tools: BundledTools,
    private val settings: Settings,
    /** Told the number of open tabs after each change: starts and stops [TerminalService]. */
    private val onTabCount: (Int) -> Unit = { TerminalService.update(context, it) },
    /** Where the open tabs are kept for the next start (NF-5); null: nowhere (tests). */
    private val store: TabStore? = null,
) : TerminalSessionClient {
    /** Whether the network is up (HOST-8): no automatic reattach without one. */
    var networkUp: () -> Boolean = { true }
    /** Told the host of a tab that opened, closed or reattached: its listing changed. */
    var onHostTouched: (String) -> Unit = {}

    val tabs = mutableStateListOf<Tab>()
    var current: Tab? by mutableStateOf(null)
    /** Composer send history, newest first, shared by all tabs (KB-8). */
    val history = mutableStateListOf<String>()

    /** The terminal view on screen, if any, showing [current]. */
    var view: TerminalView? = null
    private val main = Handler(Looper.getMainLooper())
    private val background = Executors.newSingleThreadExecutor()
    private var nextId = 1L
    /** Size of the last laid-out view, so a new session starts at the size it will be shown at. */
    var lastSize = intArrayOf(80, 24, 12, 24)

    /** Opens session [name] on [host], or shows its tab when one is open already (LIST-4). */
    fun open(host: String, name: String): Tab {
        tabs.firstOrNull { it.host == host && it.name == name }?.let { show(it); return it }
        val tab = Tab(nextId++, host, name, newSession(host, name))
        tab.startedAt = android.os.SystemClock.elapsedRealtime()
        tabs.add(tab)
        show(tab)
        readPrefix(tab)
        onTabCount(tabs.size)
        onHostTouched(host)
        return tab
    }

    fun show(tab: Tab) {
        current = tab
        save()
    }

    /**
     * NF-5: opens the tabs that were open when the process last ended, once per process. Every
     * one attaches again (creating its session if it is gone, as Open does).
     */
    fun restore() {
        if (restored) return
        restored = true
        val saved = store?.load() ?: return
        if (tabs.isNotEmpty() || saved.tabs.isEmpty()) return
        Log.i(TAG, "restoring ${saved.tabs.size} tabs (NF-5)")
        saved.tabs.forEach { (host, name) -> open(host, name) }
        tabs.getOrNull(saved.current)?.let(::show)
    }

    private var restored = false

    private fun save() {
        if (!restored && tabs.isEmpty()) return // nothing opened yet: keep what restore() will read
        runCatching { store?.save(tabs.map { it.host to it.name }, tabs.indexOf(current).coerceAtLeast(0)) }
            .onFailure { Log.w(TAG, "saving tabs: ${it.message}") }
    }

    /** TERM-3: a new ssh for an ended tab, same session. */
    fun reattach(tab: Tab) {
        tab.retryAt = null
        tab.session.finishIfRunning()
        tab.ended = null
        tab.session = newSession(tab.host, tab.name)
        tab.startedAt = android.os.SystemClock.elapsedRealtime()
        if (current == tab) view?.let { attach(it, tab) }
        onHostTouched(tab.host)
    }

    /** The list renamed a session: its tab (still attached: tmux keeps the client) follows. */
    fun renamed(host: String, from: String, to: String) {
        tabs.firstOrNull { it.host == host && it.name == from }?.let { it.name = to; save() }
    }

    /** HOST-8: the network is back or changed; every tab that lost its connection reattaches now. */
    fun reattachDropped() {
        tabs.filter { it.ended?.reconnect == true }.forEach(::reattach)
    }

    /** Detaches: ends ssh, closes the tab; the tmux session lives on (TERM-2). */
    fun close(tab: Tab) {
        tab.retryAt = null
        tab.session.finishIfRunning()
        val index = tabs.indexOf(tab)
        tabs.remove(tab)
        if (current == tab) current = tabs.getOrNull(index) ?: tabs.lastOrNull()
        save()
        onTabCount(tabs.size)
        onHostTouched(tab.host)
    }

    fun closeAll() = tabs.toList().forEach(::close)

    fun attach(view: TerminalView, tab: Tab) {
        this.view = view
        view.attachSession(tab.session)
        view.onScreenUpdated()
    }

    /**
     * KB-8: sends [text] as one paste. With [enter], through tmux on the host (`send_text`), which
     * presses Enter 0.2 s after the paste on the host: Enter sent through the terminal can reach
     * the host in the same read as the paste, and Claude Code then does not submit. That falls
     * back to the terminal when it fails. Without [enter], a bracketed paste through the terminal.
     */
    fun sendText(tab: Tab, text: String, enter: Boolean) {
        if (tab.ended != null) return
        if (enter) {
            tab.sendStatus = SendStatus("Sending…", ok = true)
            background.execute {
                val result = runCatching { dev.tmls.core.sendText(tab.host, tab.name, text) }
                main.post {
                    result.fold(
                        onSuccess = { tab.sendStatus = SendStatus("Sent and submitted through tmux on ${tab.host}.", ok = true) },
                        onFailure = {
                            Log.i(TAG, "send through tmux on ${tab.host}: ${it.message}; through the terminal instead")
                            pasteInTerminal(tab, text, enter = true)
                            val why = dev.tmls.ssh.SshErrors.readable(it.message).headline
                            tab.sendStatus = SendStatus("tmux send failed ($why); pasted through the terminal, then Enter.", ok = false)
                        },
                    )
                }
            }
        } else {
            pasteInTerminal(tab, text, enter = false)
            tab.sendStatus = SendStatus("Pasted, not submitted (Paste only).", ok = true)
        }
        if (text.isNotBlank()) {
            history.remove(text)
            history.add(0, text)
            while (history.size > HISTORY) history.removeAt(history.lastIndex)
        }
    }

    /** Internal for tests: the fallback path. */
    internal fun pasteInTerminal(tab: Tab, text: String, enter: Boolean) {
        if (tab.ended != null) return
        val clean = text.replace(Regex("[\u001b\u0080-\u009f]"), "").replace(Regex("\r?\n"), "\r")
        tab.session.write("\u001b[200~$clean\u001b[201~")
        if (enter) main.postDelayed({ if (tab.ended == null) tab.session.write("\r") }, ENTER_DELAY_MS)
    }

    private fun newSession(host: String, name: String): TerminalSession {
        val env = tools.env.map { (k, v) -> "$k=$v" }.toTypedArray()
        val argv = openArgv(host, name)
        // argv[0] is the program ("ssh"); Termux takes its path and the whole argv
        val session = TerminalSession(tools.program(argv[0]).path, tools.home.path, argv.toTypedArray(), env, TRANSCRIPT_ROWS, this)
        val (columns, rows, cellWidth, cellHeight) = lastSize.toList()
        session.updateSize(columns, rows, cellWidth, cellHeight)
        return session
    }

    /**
     * KB-1: asks the host's tmux for its prefix, off the main thread; keeps C-b on failure. The
     * query needs a running server and does not start one (see `prefix_argv`), so it waits for
     * the tab's own `new-session` and retries a few times.
     */
    private fun readPrefix(tab: Tab) {
        background.execute {
            repeat(PREFIX_TRIES) { attempt ->
                Thread.sleep(PREFIX_WAIT_MS)
                if (tab !in tabs) return@execute
                val out = runCatching { run(prefixArgv(tab.host), 15_000u) }
                    .onFailure { Log.i(TAG, "prefix of ${tab.host} (try ${attempt + 1}): ${it.message}") }
                    .getOrNull() ?: return@repeat
                prefixBytes(out.trim())?.let { tab.prefix = it }
                return@execute
            }
        }
    }

    private fun tabOf(session: TerminalSession) = tabs.firstOrNull { it.session === session }

    // TerminalSessionClient

    override fun onTextChanged(changedSession: TerminalSession) {
        view?.takeIf { it.currentSession === changedSession }?.onScreenUpdated()
    }

    override fun onTitleChanged(changedSession: TerminalSession) {}

    override fun onSessionFinished(finishedSession: TerminalSession) {
        val tab = tabOf(finishedSession) ?: return
        val ended = describeEnd(finishedSession.exitStatus, finishedSession.emulator?.screen?.transcriptText.orEmpty())
        tab.ended = ended
        onHostTouched(tab.host)
        if (ended.reconnect) scheduleReattach(tab)
    }

    /**
     * TERM-3: reattaches [tab] after 1, 2, 5, 10, then every 30 s, while the network is up; a
     * connection that stayed up a while starts the steps again. Without a network it waits for
     * HOST-8's callback ([reattachDropped]).
     */
    private fun scheduleReattach(tab: Tab) {
        val now = android.os.SystemClock.elapsedRealtime()
        if (now - tab.startedAt > STAYED_UP_MS) tab.attempts = 0
        val delay = backoffMs(tab.attempts)
        tab.attempts++
        val at = now + delay
        tab.retryAt = at
        main.postDelayed({
            if (tab !in tabs || tab.ended?.reconnect != true || tab.retryAt != at) return@postDelayed
            if (!networkUp()) {
                tab.retryAt = null // HOST-8 reattaches it when a network comes
                return@postDelayed
            }
            Log.i(TAG, "reattaching ${tab.label} (try ${tab.attempts})")
            reattach(tab)
        }, delay)
    }

    override fun onCopyTextToClipboard(session: TerminalSession, text: String?) {
        // a copy from a selection the user made, or OSC 52 from the host (TERM-5's setting)
        val fromSelection = view?.isSelectingText == true
        if (text == null || (!fromSelection && !settings.osc52Copy)) return
        val clipboard = context.getSystemService(ClipboardManager::class.java)
        clipboard.setPrimaryClip(ClipData.newPlainText("tmls", text))
    }

    override fun onPasteTextFromClipboard(session: TerminalSession?) {
        val clipboard = context.getSystemService(ClipboardManager::class.java)
        val text = clipboard.primaryClip?.takeIf { it.itemCount > 0 }?.getItemAt(0)?.coerceToText(context)?.toString()
        if (!text.isNullOrEmpty()) session?.emulator?.paste(text)
    }

    override fun onBell(session: TerminalSession) {}
    override fun onColorsChanged(session: TerminalSession) {}
    override fun onTerminalCursorStateChange(state: Boolean) {}
    override fun getTerminalCursorStyle(): Int? = null
    override fun logError(tag: String?, message: String?) { Log.e(tag ?: TAG, message.orEmpty()) }
    override fun logWarn(tag: String?, message: String?) { Log.w(tag ?: TAG, message.orEmpty()) }
    override fun logInfo(tag: String?, message: String?) { Log.i(tag ?: TAG, message.orEmpty()) }
    override fun logDebug(tag: String?, message: String?) {}
    override fun logVerbose(tag: String?, message: String?) {}
    override fun logStackTraceWithMessage(tag: String?, message: String?, e: Exception?) { Log.e(tag ?: TAG, message, e) }
    override fun logStackTrace(tag: String?, e: Exception?) { Log.e(tag ?: TAG, "", e) }

    companion object {
        private const val TAG = "tmls"
        const val TRANSCRIPT_ROWS = 2000
        private const val HISTORY = 30
        private const val ENTER_DELAY_MS = 500L
        private const val PREFIX_TRIES = 5
        private const val PREFIX_WAIT_MS = 2_000L
        /** A connection up this long counts as working: the next loss starts the backoff again. */
        private const val STAYED_UP_MS = 60_000L
        private val BACKOFF_S = longArrayOf(1, 2, 5, 10, 30)

        /** TERM-3's steps: 1, 2, 5, 10 s, then 30 s for every further try. */
        fun backoffMs(attempt: Int): Long = BACKOFF_S[attempt.coerceIn(0, BACKOFF_S.lastIndex)] * 1000

        /** What the bar over an ended tab says (TERM-3; SEC-5 for a changed host key). */
        fun describeEnd(exitStatus: Int, transcript: String): Ended = when {
            transcript.contains("REMOTE HOST IDENTIFICATION HAS CHANGED") ->
                Ended("The host's key changed, so ssh refused to connect. If you expect this (the host was reinstalled), forget the old key and reattach.", hostKeyChanged = true)
            exitStatus == 0 -> Ended("Session ended (detached, or the session was closed).")
            // ssh could not sign in: trying again changes nothing until the user acts
            exitStatus == 255 && transcript.contains("Permission denied") ->
                Ended("ssh could not sign in (Permission denied). Check the host's key in Hosts, then reattach.")
            exitStatus == 255 -> Ended("Connection lost", reconnect = true)
            else -> Ended("Session ended (exit $exitStatus).")
        }

        /**
         * The bytes for a tmux key name as `show-options -gv prefix` prints it (`C-b`, `C-a`,
         * `` ` ``, `M-a`, `C-Space`); null for what this does not know (keep C-b).
         */
        fun prefixBytes(key: String): String? {
            if (key.startsWith("M-") && key.length > 2) return prefixBytes(key.substring(2))?.let { "\u001b$it" }
            if (key.startsWith("C-") || key.startsWith("^")) {
                val rest = key.removePrefix("C-").removePrefix("^")
                if (rest.equals("Space", ignoreCase = true) || rest == "@") return "\u0000"
                if (rest.length != 1) return null
                val c = rest[0]
                return when (c) {
                    in 'a'..'z' -> (c.code - 'a'.code + 1).toChar().toString()
                    in 'A'..'Z' -> (c.code - 'A'.code + 1).toChar().toString()
                    in "[\\]^_" -> (c.code - 0x40).toChar().toString()
                    else -> null
                }
            }
            if (key.equals("Space", ignoreCase = true)) return " "
            return key.takeIf { it.length == 1 }
        }
    }
}

package dev.tmls

import android.app.Application
import dev.tmls.core.setEnv
import dev.tmls.core.useControlMaster
import dev.tmls.list.Monitor
import dev.tmls.list.PhoneHost
import dev.tmls.settings.Settings
import dev.tmls.ssh.BundledTools
import dev.tmls.ssh.HostStore
import dev.tmls.ssh.Keys
import dev.tmls.term.SessionManager
import dev.tmls.term.TabStore
import java.io.File

/** Sets up the bundled programs and the core's environment once per process (ARCH-3). */
class TmlsApp : Application() {
    lateinit var tools: BundledTools
        private set
    lateinit var settings: Settings
        private set
    lateinit var hosts: HostStore
        private set
    lateinit var keys: Keys
        private set
    /** The open tabs (ARCH-5): as long-lived as the process. */
    lateinit var sessions: SessionManager
        private set

    /** HOST-7: which host is this phone (`android.json`). */
    lateinit var phone: PhoneHost
        private set
    /** The session list (LIST-1); null when the Rust core could not be loaded. */
    var monitor: Monitor? = null
        private set

    /** Why the Rust core could not be reached, if it could not. */
    var coreError: Throwable? = null
        private set

    override fun onCreate() {
        super.onCreate()
        CrashLog.install(this)
        tools = BundledTools(this).install()
        settings = Settings(this)
        hosts = HostStore(tools)
        keys = Keys(tools)
        coreError = runCatching {
            setEnv(tools.env)
            // HOST-6: every ssh the app starts shares one connection per host
            useControlMaster(tools.controlDir.absolutePath)
        }.exceptionOrNull()
        runCatching { hosts.ensureDefaults() }
        phone = PhoneHost(File(tools.configDir, "android.json"))
        sessions = SessionManager(this, tools, settings, store = TabStore(File(filesDir, "tabs.txt")))
        if (coreError == null) {
            monitor = runCatching { Monitor(this, tools.configDir, phone) }
                .onFailure { coreError = it }
                .getOrNull()
                ?.also { m ->
                    // HOST-8 and TERM-3: tabs reattach when the network comes back
                    m.onNetworkBack = { sessions.reattachDropped() }
                    sessions.networkUp = { m.networkUp }
                    sessions.onHostTouched = { m.refreshHost(it) }
                }
        }
    }
}

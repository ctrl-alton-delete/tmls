package dev.tmls

import android.Manifest
import android.app.NotificationManager
import android.os.Build
import android.util.Base64
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.hasTestTag
import androidx.compose.ui.test.junit4.createEmptyComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollToNode
import androidx.compose.ui.test.performTextInput
import androidx.compose.ui.test.performTouchInput
import androidx.compose.ui.test.longClick
import androidx.test.core.app.ActivityScenario
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import androidx.test.rule.GrantPermissionRule
import dev.tmls.core.killArgv
import dev.tmls.core.newSessionArgv
import dev.tmls.core.run
import dev.tmls.ssh.HostEntry
import org.junit.After
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.RuleChain
import org.junit.runner.RunWith
import java.io.File

/**
 * The phone's paths through the real activity. M2 (crash on Open): Open by name starts the tab,
 * the foreground service and the terminal screen (TerminalView + extra keys); the composer sends.
 * Without the CI test host's key, ssh fails but everything up to the ended bar still runs.
 * M3: the session list shows the test host's sessions; tap opens, long-press pins and kills.
 */
@OptIn(ExperimentalTestApi::class)
@RunWith(AndroidJUnit4::class)
class AppFlowTest {
    private val app = InstrumentationRegistry.getInstrumentation().targetContext.applicationContext as TmlsApp
    private val compose = createEmptyComposeRule()
    private val session = "af${System.currentTimeMillis() % 10000}" // short: tmux cuts status-left at 10

    @get:Rule
    val rules: RuleChain = RuleChain
        .outerRule(
            if (Build.VERSION.SDK_INT >= 33) GrantPermissionRule.grant(Manifest.permission.POST_NOTIFICATIONS) else GrantPermissionRule.grant(),
        )
        .around(compose)

    @After
    fun tearDown() {
        InstrumentationRegistry.getInstrumentation().runOnMainSync { app.sessions.closeAll() }
    }

    private fun testHost(): String? {
        val key = InstrumentationRegistry.getArguments().getString("sshKey")
        if (!key.isNullOrBlank()) {
            val identity = File(app.tools.sshDir, "id_testhost")
            identity.writeBytes(Base64.decode(key, Base64.DEFAULT))
            android.system.Os.chmod(identity.absolutePath, "600".toInt(8))
        }
        app.hosts.saveHost(HostEntry("testhost", hostName = "10.0.2.2", port = 2222, user = "tmls", identityFile = "~/.ssh/id_testhost"), null)
        app.monitor?.reload()
        return key
    }

    @Test
    fun openFromHome() {
        val key = testHost()
        app.settings.lastHost = "testhost"
        app.settings.lastSession = session

        ActivityScenario.launch(MainActivity::class.java).use {
            compose.waitUntilAtLeastOneExists(hasTestTag("session-list"), 10_000)
            compose.onNodeWithTag("session-list").performScrollToNode(hasTestTag("open-by-name"))
            compose.onNodeWithTag("open-by-name").performClick()
            compose.waitUntilAtLeastOneExists(hasTestTag("open"), 10_000)
            compose.onNodeWithTag("open").performClick()
            compose.waitUntilAtLeastOneExists(hasTestTag("terminal"), 10_000)

            // the foreground service's notification (ARCH-5)
            val notifications = app.getSystemService(NotificationManager::class.java)
            compose.waitUntil(10_000) { notifications.activeNotifications.isNotEmpty() }

            if (!key.isNullOrBlank()) {
                waitForScreen("[$session")
                compose.onNodeWithTag("compose").performClick()
                compose.onNodeWithTag("composer").performTextInput("echo flow-\$((6*7))-ok")
                compose.onNodeWithTag("send").performClick()
                waitForScreen("flow-42-ok")
            }
            compose.waitForIdle()
            assertTrue(app.sessions.tabs.size == 1)
        }
    }

    @Test
    fun sessionListOpensPinsAndKills() {
        val key = testHost()
        org.junit.Assume.assumeTrue("no sshKey argument: no test host", !key.isNullOrBlank())
        run(newSessionArgv("testhost", "", session), 20_000u)
        val monitor = app.monitor!!

        ActivityScenario.launch(MainActivity::class.java).use {
            // LIST-1: the host's header, then its session within a listing or two
            compose.waitUntilAtLeastOneExists(hasTestTag("host-testhost"), 10_000)
            compose.waitUntilAtLeastOneExists(hasTestTag("row-testhost-$session"), 30_000)

            // LIST-3: Pin from the long-press menu writes the shared pins file
            compose.onNodeWithTag("row-testhost-$session").performTouchInput { longClick() }
            compose.waitUntilAtLeastOneExists(hasTestTag("pin"), 5_000)
            compose.onNodeWithTag("pin").performClick()
            compose.waitUntil(10_000) { monitor.session("testhost", session)?.pinned == true }
            assertTrue(File(app.tools.configDir, "pins").readText().contains("testhost-$session-"))

            // LIST-4: tap opens it in a tab
            compose.onNodeWithTag("row-testhost-$session").performClick()
            compose.waitUntilAtLeastOneExists(hasTestTag("terminal"), 10_000)
            waitForScreen("[$session")
            // TERM-2: the tab is in the strip
            compose.waitUntilAtLeastOneExists(hasTestTag("tab-testhost-$session"), 10_000)
        }
        InstrumentationRegistry.getInstrumentation().runOnMainSync { app.sessions.closeAll() }
        runCatching { monitor.setPinned(monitor.session("testhost", session)!!, false) }
        run(killArgv("testhost", session), 20_000u)
    }

    @Test
    fun crashReportShownOnce() {
        CrashLog.write(app, Thread.currentThread(), IllegalStateException("test crash"))
        val report = CrashLog.pending(app)
        assertTrue(report.orEmpty(), report?.contains("IllegalStateException: test crash") == true && report.contains(BuildConfig.COMMIT))
        CrashLog.dismiss(app)
        assertTrue(CrashLog.pending(app) == null)
    }

    private fun waitForScreen(text: String) {
        runCatching { compose.waitUntil(30_000) { screen().contains(text) } }
            .onFailure { throw AssertionError("'$text' not on screen; ended=${app.sessions.current?.ended}; screen:\n${screen()}") }
    }

    private fun screen(): String {
        var text = ""
        InstrumentationRegistry.getInstrumentation().runOnMainSync {
            text = app.sessions.current?.session?.emulator?.screen?.transcriptText.orEmpty()
        }
        return text
    }
}

package dev.tmls.ssh

import org.junit.Assert.assertEquals
import org.junit.Test

class SshErrorsTest {
    @Test
    fun warningBlockGoesAndTheLastLineLeads() {
        val stderr = """
            ** WARNING: connection is not using a post-quantum key exchange algorithm.
            ** This session may be vulnerable to "store now, decrypt later" attacks.
            ** The server may need to be upgraded. See https://openssh.com/pq.html
            no such identity: AAAAB3NzaC1yc2E: No such file or directory
            alton@localhost: Permission denied (publickey).
        """.trimIndent()
        val r = SshErrors.readable(stderr)
        assertEquals("alton@localhost: Permission denied (publickey).", r.headline)
        assertEquals(listOf("no such identity: AAAAB3NzaC1yc2E: No such file or directory"), r.details)
    }

    @Test
    fun nothingSaid() {
        assertEquals("Failed (no message).", SshErrors.readable("** WARNING: x\n\n").headline)
    }
}

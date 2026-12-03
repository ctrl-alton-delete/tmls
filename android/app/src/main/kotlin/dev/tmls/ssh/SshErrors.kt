package dev.tmls.ssh

/**
 * What ssh's stderr says, for people: without the post-quantum warning block (`** …` lines,
 * which every connection to dropbear and other servers without PQ key exchange prints) and
 * blank lines, and with the line that says what went wrong (ssh's last) first.
 */
object SshErrors {
    data class Readable(val headline: String, val details: List<String>)

    fun readable(message: String?): Readable {
        val lines = message.orEmpty().lines().map { it.trim() }.filter { it.isNotEmpty() && !it.startsWith("**") }
        if (lines.isEmpty()) return Readable("Failed (no message).", emptyList())
        return Readable(lines.last(), lines.dropLast(1))
    }
}

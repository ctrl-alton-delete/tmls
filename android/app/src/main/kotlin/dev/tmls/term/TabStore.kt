package dev.tmls.term

import java.io.File

/**
 * The open tabs on disk (spec NF-5): after the process is killed, the next start opens them
 * again. One `host<TAB>name` line per tab, in order; a first line `current=N` names the tab in
 * front.
 */
class TabStore(private val file: File) {
    data class Saved(val tabs: List<Pair<String, String>>, val current: Int)

    fun save(tabs: List<Pair<String, String>>, current: Int) {
        val tmp = File(file.path + ".tmp")
        tmp.writeText(format(tabs, current))
        tmp.renameTo(file)
    }

    fun load(): Saved = parse(if (file.exists()) file.readText() else "")

    companion object {
        fun format(tabs: List<Pair<String, String>>, current: Int): String = buildString {
            append("current=").append(current).append('\n')
            tabs.forEach { (host, name) -> append(host).append('\t').append(name).append('\n') }
        }

        fun parse(text: String): Saved {
            val lines = text.lines().filter { it.isNotEmpty() }
            val current = lines.firstOrNull()?.takeIf { it.startsWith("current=") }?.removePrefix("current=")?.toIntOrNull() ?: 0
            val tabs = lines.filter { !it.startsWith("current=") }.mapNotNull { line ->
                val (host, name) = line.split('\t', limit = 2).takeIf { it.size == 2 } ?: return@mapNotNull null
                (host to name).takeIf { host.isNotEmpty() && name.isNotEmpty() }
            }.distinct()
            return Saved(tabs, current.coerceIn(0, (tabs.size - 1).coerceAtLeast(0)))
        }
    }
}

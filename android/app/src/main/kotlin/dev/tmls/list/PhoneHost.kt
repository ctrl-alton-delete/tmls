package dev.tmls.list

import android.os.Build
import org.json.JSONObject
import java.io.File

/**
 * Which host is this phone (spec HOST-7): `phone_host` and `label` in `android.json` (CONF-2),
 * defaults `phone` and the device model. The list shows that host first, as "this phone", with
 * the setup help while it is offline. Other keys in the file are kept as they are.
 */
class PhoneHost(private val file: File) {
    private fun json(): JSONObject = runCatching { JSONObject(file.readText()) }.getOrElse { JSONObject() }

    val alias: String get() = json().optString("phone_host", DEFAULT_ALIAS).trim()

    val label: String get() = json().optString("label", "").trim().ifEmpty { "this phone (${Build.MODEL})" }

    fun save(alias: String, label: String = "") {
        val json = json().put("phone_host", alias.trim())
        if (label.isBlank()) json.remove("label") else json.put("label", label.trim())
        file.parentFile?.mkdirs()
        val tmp = File(file.path + ".tmp")
        tmp.writeText(json.toString(2) + "\n")
        tmp.renameTo(file)
    }

    companion object {
        const val DEFAULT_ALIAS = "phone"
        /** z2term's sshd listens here; Termux's on 8022. */
        const val DEFAULT_PORT = 2222
    }
}

package com.moi.lumine

import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import mobile.Mobile

object FdDiag {
    fun dump(dir: File, reason: String, note: String = ""): File? = runCatching {
        val outDir = File(dir, "logs").apply { mkdirs() }
        val stamp = SimpleDateFormat("yyyyMMdd-HHmmss-SSS", Locale.US).format(Date())
        val written = Mobile.dumpFds(
            outDir.absolutePath,
            reason,
            note,
            VpnRuntimeState.status.value.phase,
            stamp,
            VpnRuntimeState.isVpnActive.value,
        )
        written.takeIf { it.isNotEmpty() }?.let(::File)
    }.getOrNull()
}

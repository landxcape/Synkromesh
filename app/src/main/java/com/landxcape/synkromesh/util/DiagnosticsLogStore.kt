package com.landxcape.synkromesh.util

import android.content.Context
import android.content.Intent
import android.util.Log
import androidx.core.content.FileProvider
import com.landxcape.synkromesh.BuildConfig
import com.landxcape.synkromesh.domain.session.DiagnosticsLogger
import java.io.File
import java.text.SimpleDateFormat
import java.util.ArrayDeque
import java.util.Date
import java.util.Locale
import javax.inject.Inject
import javax.inject.Singleton

@Singleton
class DiagnosticsLogStore @Inject constructor() : DiagnosticsLogger {

    companion object {
        private const val MAX_ENTRIES = 500
    }

    private val lock = Any()
    private val ringBuffer = ArrayDeque<String>(MAX_ENTRIES)
    private val timestampFormatter = SimpleDateFormat("HH:mm:ss.SSS", Locale.US)

    override fun info(tag: String, message: String) {
        Log.i(tag, message)
        append("I", tag, message)
    }

    override fun warn(tag: String, message: String) {
        Log.w(tag, message)
        append("W", tag, message)
    }

    override fun error(tag: String, message: String, throwable: Throwable?) {
        Log.e(tag, message, throwable)
        val suffix = throwable?.let { " | ${it.javaClass.simpleName}: ${it.message}" }.orEmpty()
        append("E", tag, "$message$suffix")
    }

    fun snapshot(): List<String> = synchronized(lock) {
        ringBuffer.toList()
    }

    fun exportToShareIntent(context: Context): Intent {
        val dir = File(context.cacheDir, "diagnostics").apply {
            if (!exists()) mkdirs()
        }
        val outFile = File(dir, "synkromesh-diagnostics.txt")
        val header = buildString {
            appendLine("Synkromesh Diagnostics Report")
            appendLine("Version: ${BuildConfig.VERSION_NAME} (build ${BuildConfig.VERSION_CODE})")
            appendLine("Device: ${android.os.Build.MANUFACTURER} ${android.os.Build.MODEL} (SDK ${android.os.Build.VERSION.SDK_INT})")
            appendLine("--------------------------------------------------")
        }
        val lines = snapshot().joinToString("\n")
        outFile.writeText(header + lines + "\n")

        val uri = FileProvider.getUriForFile(
            context,
            "${context.packageName}.fileprovider",
            outFile
        )
        return Intent(Intent.ACTION_SEND).apply {
            type = "text/plain"
            putExtra(Intent.EXTRA_SUBJECT, "Synkromesh Diagnostics v${BuildConfig.VERSION_NAME}")
            putExtra(Intent.EXTRA_STREAM, uri)
            addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
        }
    }

    private fun append(level: String, tag: String, message: String) {
        val ts = synchronized(timestampFormatter) {
            timestampFormatter.format(Date())
        }
        val line = "$ts [$level/$tag] $message"
        synchronized(lock) {
            while (ringBuffer.size >= MAX_ENTRIES) {
                ringBuffer.removeFirst()
            }
            ringBuffer.addLast(line)
        }
    }
}

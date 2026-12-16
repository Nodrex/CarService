package com.nodrex.carservice.util

import android.content.Context
import android.content.pm.PackageManager
import android.os.Build
import android.util.Log
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

object AppLogger {
    private const val TAG = "CarConnectLogs"
    private const val LOG_FILE_NAME = "car_connect_debug.log"
    private const val MAX_LINES = 2000
    private const val MAX_FILE_BYTES = 512 * 1024L

    private val _logs = MutableStateFlow<List<String>>(emptyList())
    val logs: StateFlow<List<String>> = _logs.asStateFlow()

    @Volatile
    var appVersionName: String = "?"
        private set

    @Volatile
    private var logFile: File? = null
    private val fileLock = Any()

    fun init(context: Context) {
        synchronized(fileLock) {
            if (appVersionName == "?") {
                appVersionName = resolveVersionName(context)
            }
            if (logFile != null) return
            val file = File(context.applicationContext.filesDir, LOG_FILE_NAME)
            logFile = file
            if (file.exists()) {
                try {
                    val savedLines = file.readLines().takeLast(MAX_LINES)
                    _logs.value = savedLines
                } catch (e: Throwable) {
                    Log.e(TAG, "Failed to read persisted logs", e)
                }
            }
        }
    }

    fun resolveVersionName(context: Context): String {
        return try {
            val appContext = context.applicationContext
            val packageInfo = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                appContext.packageManager.getPackageInfo(
                    appContext.packageName,
                    PackageManager.PackageInfoFlags.of(0)
                )
            } else {
                @Suppress("DEPRECATION")
                appContext.packageManager.getPackageInfo(appContext.packageName, 0)
            }
            packageInfo.versionName ?: "unknown"
        } catch (_: Throwable) {
            "unknown"
        }
    }

    fun log(message: String) {
        val timestamp = SimpleDateFormat("yyyy-MM-dd HH:mm:ss.SSS", Locale.US).format(Date())
        val formattedMessage = "[$timestamp] [v$appVersionName] $message"

        // Log to Logcat (safe in JVM unit tests where android.util.Log is stubbed)
        try {
            Log.d(TAG, formattedMessage)
        } catch (_: Throwable) {
        }

        // Thread-safe atomic update of in-memory UI state flow
        _logs.update { current ->
            val updated = current + formattedMessage
            if (updated.size > MAX_LINES) {
                updated.takeLast(MAX_LINES)
            } else {
                updated
            }
        }

        // Persist to disk so background service / widget / tile logs survive process restarts
        synchronized(fileLock) {
            val file = logFile ?: return
            try {
                file.appendText("$formattedMessage\n")
                val currentSize = _logs.value.size
                if (currentSize >= MAX_LINES && file.length() > MAX_FILE_BYTES) {
                    file.writeText(_logs.value.joinToString("\n") + "\n")
                }
            } catch (e: Throwable) {
                Log.e(TAG, "Failed to persist log line", e)
            }
        }
    }

    fun clear() {
        _logs.value = emptyList()
        synchronized(fileLock) {
            try {
                logFile?.writeText("")
            } catch (_: Throwable) {
            }
        }
    }
}

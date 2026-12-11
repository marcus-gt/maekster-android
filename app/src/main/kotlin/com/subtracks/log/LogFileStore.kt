package com.subtracks.log

import com.subtracks.MaeksterBrand
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicInteger
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream

enum class LogLevel { VERBOSE, DEBUG, INFO, WARN, ERROR }

class LogFileStore(
    private val rootDir: File,
    @Volatile private var minLevel: LogLevel,
    private val maxFileBytes: Long = DEFAULT_MAX_FILE_BYTES,
    private val maxFiles: Int = DEFAULT_MAX_FILES,
) {
    private val executor =
        Executors.newSingleThreadExecutor { runnable ->
            Thread(runnable, "log-writer").apply { isDaemon = true }
        }
    private val lock = Any()
    private val pending = AtomicInteger()
    private val dateFormat = SimpleDateFormat("yyyy-MM-dd", Locale.US)
    private val lineFormat = SimpleDateFormat("yyyy-MM-dd HH:mm:ss.SSS", Locale.US)
    private var current = currentFile()

    init {
        // Log.init runs in Application.onCreate, so clean up leftovers on the writer thread.
        runCatching { executor.execute { synchronized(lock) { prune() } } }
    }

    fun willLog(level: LogLevel): Boolean = level.ordinal >= minLevel.ordinal

    fun write(
        level: LogLevel,
        tag: String,
        message: String,
        throwable: Throwable?,
    ) {
        if (level.ordinal < minLevel.ordinal) return
        // Drop under pressure rather than grow the queue without bound (verbose logs every request).
        if (pending.get() >= MAX_PENDING) return
        pending.incrementAndGet()
        runCatching {
            executor.execute {
                try {
                    synchronized(lock) { append(level, tag, message, throwable) }
                } finally {
                    pending.decrementAndGet()
                }
            }
        }.onFailure { pending.decrementAndGet() }
    }

    fun writeImmediately(
        level: LogLevel,
        tag: String,
        message: String,
        throwable: Throwable?,
    ) {
        if (level.ordinal < minLevel.ordinal) return
        runCatching { synchronized(lock) { append(level, tag, message, throwable) } }
    }

    fun flush() {
        runCatching { executor.submit {}.get() }
    }

    fun setMinLevel(level: LogLevel) {
        minLevel = level
    }

    fun shutdown() {
        executor.shutdownNow()
    }

    fun files(): List<File> =
        rootDir
            .listFiles { file -> file.isFile && file.name.endsWith(LOG_SUFFIX) }
            ?.sortedByDescending { it.lastModified() }
            .orEmpty()

    fun exportZip(destDir: File): File? =
        synchronized(lock) {
            val logs = files()
            if (logs.isEmpty()) return null
            destDir.mkdirs()
            destDir.listFiles()?.forEach { if (it.isFile) it.delete() }
            val zip = File(destDir, "${MaeksterBrand.CLIENT_ID}-logs-${System.currentTimeMillis()}.zip")
            ZipOutputStream(zip.outputStream().buffered()).use { out ->
                logs.forEach { log ->
                    if (!log.isFile) return@forEach
                    out.putNextEntry(ZipEntry(log.name))
                    log.inputStream().use { it.copyTo(out) }
                    out.closeEntry()
                }
            }
            zip
        }

    private fun append(
        level: LogLevel,
        tag: String,
        message: String,
        throwable: Throwable?,
    ) {
        val text =
            buildString {
                append(lineFormat.format(Date()))
                append(' ')
                append(LEVEL_CHARS[level.ordinal])
                append(' ')
                append(tag)
                append(' ')
                append(message)
                throwable?.let {
                    append('\n')
                    append(it.stackTraceToString().trimEnd())
                }
                append('\n')
            }
        rootDir.mkdirs()
        var rolled = false
        val today = currentFile()
        if (current.name != today.name) {
            current = today
            rolled = true
        }
        if (current.length() >= maxFileBytes) {
            roll()
            rolled = true
        }
        current.appendText(redactLogs(text))
        if (rolled) prune()
    }

    private var rollSequence = 0

    private fun roll() {
        if (current.exists()) {
            current.renameTo(uniqueRolledFile())
        }
        current = currentFile()
    }

    private fun uniqueRolledFile(): File {
        val day = dateFormat.format(Date())
        while (true) {
            val candidate = File(rootDir, "$day-${rollSequence++}$LOG_SUFFIX")
            if (!candidate.exists()) return candidate
        }
    }

    private fun prune() {
        // Never prune the file we are writing to, and never keep fewer than one rolled file slot.
        val rolled = files().filterNot { it == current }
        if (rolled.size > maxFiles - 1) rolled.drop(maxFiles - 1).forEach { it.delete() }
    }

    private fun currentFile(): File = File(rootDir, dateFormat.format(Date()) + LOG_SUFFIX)

    companion object {
        const val DEFAULT_MAX_FILE_BYTES = 1L * 1024 * 1024
        const val DEFAULT_MAX_FILES = 7
        private const val MAX_PENDING = 4096
        private const val LOG_SUFFIX = ".log"
        private val LEVEL_CHARS = charArrayOf('V', 'D', 'I', 'W', 'E')
    }
}

private val URL_USERINFO = Regex("([a-zA-Z][a-zA-Z0-9+.\\-]*://)[^/@\\s]+@")

// Subsonic credentials (u, p, s, t), the OpenSubsonic API key, and any token parameter.
private val URL_PARAM = Regex("([?&](?:u|p|s|t|apiKey|token)=)[^&\\s]+", RegexOption.IGNORE_CASE)

// The credential after an HTTP auth scheme, wherever it appears (a header dump, an exception message).
private val AUTH_SCHEME = Regex("\\b(Bearer|Basic)\\s+[A-Za-z0-9._~+/=-]+", RegexOption.IGNORE_CASE)

// A token field in a JSON message, such as Music Assistant's auth command.
private val JSON_TOKEN = Regex("(\"token\"\\s*:\\s*\")[^\"]*\"", RegexOption.IGNORE_CASE)

// Shorter values would redact ordinary words; real passwords and tokens are longer.
private const val MIN_SECRET_LENGTH = 4

/** The secret group of the active music server (password, header values). */
internal const val SOURCE_SECRETS = "source"

private val secretGroups = mutableMapOf<String, List<String>>()

@Volatile
private var knownSecrets: List<String> = emptyList()

/**
 * Secrets to strip from every log line wherever they appear, such as the active server's password and custom header
 * values. Replaces the previous set of the same [group] only; longest first, so a secret containing another is removed whole.
 */
internal fun setRedactedSecrets(
    secrets: Collection<String>,
    group: String = SOURCE_SECRETS,
) {
    synchronized(secretGroups) {
        secretGroups[group] = secrets.filter { it.length >= MIN_SECRET_LENGTH }
        knownSecrets =
            secretGroups.values
                .flatten()
                .distinct()
                .sortedByDescending { it.length }
    }
}

internal fun clearRedactedSecrets() {
    synchronized(secretGroups) {
        secretGroups.clear()
        knownSecrets = emptyList()
    }
}

internal fun redactLogs(input: String): String {
    val patterns =
        input
            .replace(URL_USERINFO, "$1REDACTED@")
            .replace(URL_PARAM, "$1REDACTED")
            .replace(AUTH_SCHEME, "$1 REDACTED")
            .replace(JSON_TOKEN, "$1REDACTED\"")
    return knownSecrets.fold(patterns) { text, secret -> text.replace(secret, "REDACTED") }
}

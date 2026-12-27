package com.polino.app.backup

import android.content.Context
import java.nio.file.Files
import java.nio.file.LinkOption
import java.nio.file.StandardCopyOption
import com.polino.app.data.*
import java.io.FileOutputStream
import java.io.File
import java.util.Locale

/** یک فایل پشتیبان ساخته‌شده توسط خود پولینو در پوشه پشتیبان‌های برنامه. */
data class BackupFileInfo(
    val name: String,
    val sizeBytes: Long,
    val createdMillis: Long
)

private val BACKUP_NAME_REGEX = Regex("^polino-(?:v[34]-)?backup-(\\d+)\\.json$")

/**
 * نام فایل پشتیبان برای زمان ساخت؛ زمان به‌صورت میلی‌ثانیه در نام می‌نشیند
 * تا مرتب‌سازی و نمایش تاریخ از خود نام ممکن شود.
 */
fun backupFileName(createdMillis: Long): String = "polino-backup-$createdMillis.json"

/** زمان ساخت را از نام فایل می‌خواند؛ نام‌های غیر پشتیبان null برمی‌گردانند. */
fun backupCreatedMillisFromName(name: String): Long? {
    val match = BACKUP_NAME_REGEX.matchEntire(name) ?: return null
    return match.groupValues[1].toLongOrNull()
}

/** اطلاعات فایل را فقط وقتی نامش الگوی پشتیبان است می‌سازد. */
fun toBackupFileInfo(name: String, sizeBytes: Long): BackupFileInfo? {
    val created = backupCreatedMillisFromName(name) ?: return null
    return BackupFileInfo(name, sizeBytes, created)
}

/** جدیدترین اول، بعد نام برای ترتیب قطعی. */
fun sortedBackupFiles(files: List<BackupFileInfo>): List<BackupFileInfo> =
    files.sortedWith(compareByDescending<BackupFileInfo> { it.createdMillis }.thenBy { it.name })

/** اندازه خوانا: بایت / کیلوبایت / مگابایت با یک رقم اعشار. */
fun backupDisplaySize(sizeBytes: Long): String {
    return when {
        sizeBytes < 1024 -> "$sizeBytes بایت"
        sizeBytes < 1024 * 1024 -> "%.1f کیلوبایت".format(Locale.US, sizeBytes / 1024.0)
        else -> "%.1f مگابایت".format(Locale.US, sizeBytes / (1024.0 * 1024.0))
    }
}

/** پوشه پشتیبان‌های خود برنامه (حافظه داخلی، بدون نیاز به دسترسی). */
fun backupDir(context: Context): File = File(context.filesDir, "backups").apply { mkdirs() }

/** فهرست پشتیبان‌های خود برنامه، جدیدترین اول. */
fun listBackupFiles(context: Context): List<BackupFileInfo> {
    val dir = backupDir(context)
    val files = dir.listFiles() ?: return emptyList()
    return sortedBackupFiles(files.mapNotNull { toBackupFileInfo(it.name, it.length()) })
}

/** محتوای پشتیبان را با نام تاریخ‌دار در پوشه پشتیبان‌ها می‌نویسد. */
fun writeBackupFile(context: Context, json: String, createdMillis: Long): File {
    val file = File(backupDir(context), backupFileName(createdMillis))
    file.writeText(json, Charsets.UTF_8)
    return file
}

private val manualV3PublishMonitor = Any()

/**
 * Publish only a verified complete V3 file. Android SELinux forbids hard
 * links for untrusted apps. The same-directory atomic move is guarded by
 * a process monitor and exclusive OS file lock in the app-private folder.
 * Every V3 writer uses this one path; existing names are checked under
 * the lock, and the separate V3 namespace cannot collide with V1/V2.
 * Neither temporary file nor lock matches the listed-backup pattern.
 * No fallback to a non-atomic operation.
 */
internal fun writeVerifiedManualV3(context: Context, data: CompleteBackupV3, createdMillis: Long): File =
    writeVerifiedV3File(backupDir(context), "polino-v3-backup-", data, createdMillis)

internal fun writeVerifiedV3File(directory: File, prefix: String, data: CompleteBackupV3, createdMillis: Long): File {
    require(prefix in setOf("polino-v3-backup-", "polino-v3-auto-backup-"))
    require(validateStandaloneV3(data).isEmpty()) { "invalid standalone backup" }
    val encoded = (encodeCompleteBackupV3(data) as? CompleteV3Result.Accepted<String>)?.value
        ?: error("invalid backup")
    return publishVerifiedCompleteFile(directory, prefix, encoded, createdMillis) {
        (inspectBackupDocument(it) as? BackupDocument.V3)?.data == data
    }
}

internal fun writeVerifiedManualV4(context: Context, data: CompleteBackupV4, createdMillis: Long): File =
    writeVerifiedV4File(backupDir(context), "polino-v4-backup-", data, createdMillis)

internal fun writeVerifiedV4File(directory: File, prefix: String, data: CompleteBackupV4, createdMillis: Long): File {
    require(prefix in setOf("polino-v4-backup-", "polino-v4-auto-backup-"))
    require(validateStandaloneV4(data).valid) { "invalid standalone backup" }
    val encoded = (encodeCompleteBackupV4(data) as? CompleteV3Result.Accepted<String>)?.value
        ?: error("invalid backup")
    return publishVerifiedCompleteFile(directory, prefix, encoded, createdMillis) {
        (inspectBackupDocument(it) as? BackupDocument.V4)?.data == data
    }
}

private fun publishVerifiedCompleteFile(directory: File, prefix: String, encoded: String, createdMillis: Long,
    verifies: (String) -> Boolean): File {
    require(directory.isDirectory || directory.mkdirs())
    val temporary = File.createTempFile(".polino-complete-", ".pending", directory)
    try {
        FileOutputStream(temporary).use { stream ->
            stream.write(encoded.toByteArray(Charsets.UTF_8))
            stream.fd.sync()
        }
        val checked = temporary.inputStream().use(::readBackupImportText)
        require(checked == encoded && verifies(checked))
        synchronized(manualV3PublishMonitor) {
            // The lock file is never removed: concurrent processes must lock the same inode.
            FileOutputStream(File(directory, ".polino-v3-publish.lock"), true).channel.use { channel ->
                val lock = channel.lock()
                try {
                    for (i in 0L..999L) {
                        val stamp = Math.addExact(createdMillis, i)
                        if (prefix.endsWith("-auto-backup-") && epochDay(stamp) != epochDay(createdMillis))
                            error("no unique same-day filename")
                        val file = File(directory, "$prefix$stamp.json")
                        if (Files.exists(file.toPath(), LinkOption.NOFOLLOW_LINKS)) continue
                        // ATOMIC_MOVE is deliberately the only publication method.
                        // Existing target checks are safe against all app complete backup writers
                        // because the OS lock is held for the check and move.
                        Files.move(temporary.toPath(), file.toPath(), StandardCopyOption.ATOMIC_MOVE)
                        return file
                    }
                    error("no unique backup filename")
                } finally {
                    lock.release()
                }
            }
        }
    } finally {
        temporary.delete()
    }
}

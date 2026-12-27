package com.polino.app.backup

import android.content.Context
import com.polino.app.data.*
import java.io.File

private const val PRIVATE_V3_PREFIX = "polino-v3-auto-backup-"
private val PRIVATE_V3_NAME = Regex("^polino-v3-auto-backup-(\\d+)\\.json$")

/** Historical V3 private path, retained for compatibility fixtures. New daily writes are V4. */
internal fun privateAutoV3Dir(context: Context): File =
    File(context.noBackupFilesDir, "polino_complete_autobackups")

internal fun privateAutoV3CreatedMillis(name: String): Long? =
    PRIVATE_V3_NAME.matchEntire(name)?.groupValues?.get(1)?.toLongOrNull()

internal fun listPrivateAutoV3Backups(context: Context): List<BackupFileInfo> =
    sortedBackupFiles(privateAutoV3Dir(context).listFiles().orEmpty().filter { it.isFile }.mapNotNull { file ->
        privateAutoV3CreatedMillis(file.name)?.let { BackupFileInfo(file.name, file.length(), it) }
    })

internal fun privateAutoV3File(context: Context, name: String): File {
    require(privateAutoV3CreatedMillis(name) != null)
    return File(privateAutoV3Dir(context), name)
}

private fun verifyPrivateV3(file: File): Boolean = try {
    val parsed = file.inputStream().use(::readBackupImportText)
    val data = (inspectBackupDocument(parsed) as? BackupDocument.V3)?.data
    data != null && validateStandaloneV3(data).isEmpty()
} catch (_: Exception) { false }

internal fun writePrivateAutoV3(context: Context, data: CompleteBackupV3, timestamp: Long): File =
    writeVerifiedV3File(privateAutoV3Dir(context), PRIVATE_V3_PREFIX, data, timestamp)


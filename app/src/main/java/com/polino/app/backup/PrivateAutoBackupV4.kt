package com.polino.app.backup

import android.content.Context
import com.polino.app.data.*
import java.io.File
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext

private const val PRIVATE_V4_PREFIX = "polino-v4-auto-backup-"
private val PRIVATE_V4_NAME = Regex("^polino-v[34]-auto-backup-(\\d+)\\.json$")
private val privateV4Mutex = Mutex()

/** Full automatic copies never enter Documents, FileProvider paths or Android Auto Backup. */
internal fun privateAutoCompleteDir(context: Context): File =
    File(context.noBackupFilesDir, "polino_complete_autobackups")

internal fun privateAutoCompleteCreatedMillis(name: String): Long? =
    PRIVATE_V4_NAME.matchEntire(name)?.groupValues?.get(1)?.toLongOrNull()

internal fun listPrivateAutoCompleteBackups(context: Context): List<BackupFileInfo> =
    sortedBackupFiles(privateAutoCompleteDir(context).listFiles().orEmpty().filter { it.isFile }.mapNotNull { file ->
        privateAutoCompleteCreatedMillis(file.name)?.let { BackupFileInfo(file.name, file.length(), it) }
    })

internal fun privateAutoCompleteFile(context: Context, name: String): File {
    require(privateAutoCompleteCreatedMillis(name) != null)
    return File(privateAutoCompleteDir(context), name)
}

private fun verifyPrivateV4(file: File): Boolean = try {
    val parsed = file.inputStream().use(::readBackupImportText)
    val data = (inspectBackupDocument(parsed) as? BackupDocument.V4)?.data
    data != null && validateStandaloneV4(data).valid
} catch (_: Exception) { false }

internal fun writePrivateAutoV4(context: Context, data: CompleteBackupV4, timestamp: Long): File =
    writeVerifiedV4File(privateAutoCompleteDir(context), PRIVATE_V4_PREFIX, data, timestamp)

/**
 * Invoked only after normal home initialization, so the existing migration,
 * default records and due recurring transactions have already completed.
 * No settings or data rows are written by this new backup path.
 * Only a verified current-day complete backup permits retention cleanup.
 */
internal suspend fun runDailyPrivateV4BackupIfNeeded(
    context: Context,
    transactionRepository: TransactionRepository,
    budgetRepository: BudgetRepository,
    now: Long = System.currentTimeMillis()
): AutoBackupResult = privateV4Mutex.withLock {
    withContext(Dispatchers.IO) {
        try {
            val today = epochDay(now)
            val files = listPrivateAutoCompleteBackups(context)
            val todayValid = files.any {
                epochDay(it.createdMillis) == today && verifyPrivateV4(privateAutoCompleteFile(context, it.name))
            }
            val result = if (todayValid) AutoBackupResult.TODAY_VERIFIED else {
                val data = transactionRepository.captureManualBackupV4(budgetRepository)
                if (!validateStandaloneV4(data).valid) return@withContext AutoBackupResult.FAILED
                val written = writePrivateAutoV4(context, data, now)
                if (!verifyPrivateV4(written)) {
                    // Only the newly written candidate is eligible for cleanup.
                    written.delete()
                    return@withContext AutoBackupResult.FAILED
                }
                AutoBackupResult.CREATED
            }
            // Never prune until a current-day complete, verified file exists.
            // Only our private automatic filename namespace is eligible.
            listPrivateAutoCompleteBackups(context).filter { isAutoBackupExpired(it.createdMillis, now) }
                .forEach { privateAutoCompleteFile(context, it.name).delete() }
            result
        } catch (e: CancellationException) { throw e }
        catch (_: Exception) { AutoBackupResult.FAILED }
    }
}

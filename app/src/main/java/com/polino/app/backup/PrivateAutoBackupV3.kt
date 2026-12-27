package com.polino.app.backup

import android.content.Context
import com.polino.app.data.*
import java.io.File
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext

private const val PRIVATE_V3_PREFIX = "polino-v3-auto-backup-"
private val PRIVATE_V3_NAME = Regex("^polino-v3-auto-backup-(\\d+)\\.json$")
private val privateV3Mutex = Mutex()

/** Full automatic copies never enter Documents, FileProvider paths or Android Auto Backup. */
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

/**
 * Invoked only after normal home initialization, so the existing migration,
 * default records and due recurring transactions have already completed.
 * No settings or data rows are written by this new backup path.
 * Only a verified current-day complete backup permits retention cleanup.
 */
internal suspend fun runDailyPrivateV3BackupIfNeeded(
    context: Context,
    transactionRepository: TransactionRepository,
    budgetRepository: BudgetRepository,
    now: Long = System.currentTimeMillis()
): AutoBackupResult = privateV3Mutex.withLock {
    withContext(Dispatchers.IO) {
        try {
            val today = epochDay(now)
            val files = listPrivateAutoV3Backups(context)
            val todayValid = files.any {
                epochDay(it.createdMillis) == today && verifyPrivateV3(privateAutoV3File(context, it.name))
            }
            val result = if (todayValid) AutoBackupResult.TODAY_VERIFIED else {
                val data = transactionRepository.captureManualBackupV3(budgetRepository)
                if (validateStandaloneV3(data).isNotEmpty()) return@withContext AutoBackupResult.FAILED
                val written = writePrivateAutoV3(context, data, now)
                if (!verifyPrivateV3(written)) {
                    // Only the newly written candidate is eligible for cleanup.
                    written.delete()
                    return@withContext AutoBackupResult.FAILED
                }
                AutoBackupResult.CREATED
            }
            // Never prune until a current-day complete, verified file exists.
            // Only our private automatic filename namespace is eligible.
            listPrivateAutoV3Backups(context).filter { isAutoBackupExpired(it.createdMillis, now) }
                .forEach { privateAutoV3File(context, it.name).delete() }
            result
        } catch (e: CancellationException) { throw e }
        catch (_: Exception) { AutoBackupResult.FAILED }
    }
}

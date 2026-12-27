package com.polino.app.backup

import android.content.ContentUris
import android.content.ContentValues
import android.content.Context
import android.net.Uri
import android.os.Build
import android.provider.MediaStore
import com.polino.app.data.*
import java.io.File
import java.util.concurrent.atomic.AtomicBoolean
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import com.polino.app.data.BackupData
import com.polino.app.data.BudgetRepository
import com.polino.app.data.TransactionRepository
import com.polino.app.data.fullBackupToJson
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

/** نگهداری پشتیبان خودکار: فقط ۷ روز. */
const val AUTO_BACKUP_RETENTION_DAYS = 7L

private const val AUTO_BACKUP_PREFS = "polino_backup_prefs"
private const val LAST_AUTO_BACKUP_DAY_KEY = "last_auto_backup_day"
private const val DOCUMENTS_RELATIVE_PATH = "Documents/PolinoBackups"
private const val DOCUMENTS_RELATIVE_PATH_QUERY = "Documents/PolinoBackups/"

private val AUTO_BACKUP_NAME_REGEX = Regex("^polino-auto-backup-(\\d+)\\.json$")

/** نام فایل پشتیبان خودکار برای زمان ساخت. */
fun autoBackupFileName(createdMillis: Long): String = "polino-auto-backup-$createdMillis.json"

/** زمان ساخت را از نام فایل خودکار می‌خواند؛ بقیه نام‌ها null. */
fun autoBackupCreatedMillisFromName(name: String): Long? {
    val match = AUTO_BACKUP_NAME_REGEX.matchEntire(name) ?: return null
    return match.groupValues[1].toLongOrNull()
}

/** روز میلادی (از epoch) برای مقایسه «همین امروز». */
fun epochDay(millis: Long): Long = millis / 86400000L

/** آستانه حذف: پشتیبان‌های قدیمی‌تر از این لحظه منقضی‌اند. */
fun retentionCutoffMillis(nowMillis: Long): Long =
    nowMillis - AUTO_BACKUP_RETENTION_DAYS * 86400000L

/** پشتیبان خودکار با زمان ساخت داده‌شده منقضی است؟ */
fun isAutoBackupExpired(createdMillis: Long, nowMillis: Long): Boolean =
    createdMillis < retentionCutoffMillis(nowMillis)

/** امروز هنوز پشتیبان خودکار ساخته نشده است؟ */
fun shouldRunAutoBackup(lastBackupDay: Long?, todayDay: Long): Boolean =
    lastBackupDay != todayDay

/** یک فایل پشتیبان خودکار در پوشه Documents با نشانی محتوایی‌اش. */
data class DocumentsBackup(val info: BackupFileInfo, val uri: Uri?)

/** یک ردیف فهرست یکپارچه: پشتیبان دستی یا خودکار. */
data class ListedBackup(
    val info: BackupFileInfo,
    val isAuto: Boolean,
    val documentUri: Uri?,
    val isPrivateV3: Boolean = false
)

/** ادغام دو فهرست؛ جدیدترین اول، بعد نام برای ترتیب قطعی. */
fun mergeBackupLists(
    manual: List<BackupFileInfo>,
    auto: List<DocumentsBackup>,
    privateV3: List<BackupFileInfo> = emptyList()
): List<ListedBackup> {
    val merged = manual.map { ListedBackup(it, isAuto = false, documentUri = null) } +
        auto.map { ListedBackup(it.info, isAuto = true, documentUri = it.uri) } +
        privateV3.map { ListedBackup(it, isAuto = true, documentUri = null, isPrivateV3 = true) }
    return merged.sortedWith(
        compareByDescending<ListedBackup> { it.info.createdMillis }.thenBy { it.info.name }
    )
}

private fun documentsCollectionUri(): Uri =
    MediaStore.Files.getContentUri(MediaStore.VOLUME_EXTERNAL_PRIMARY)

/** Only validated legacy V2 data may be automatically stored in Documents. */
private fun isVerifiedV2(json: String): Boolean =
    (inspectBackupDocument(json) as? BackupDocument.Older)?.accepted?.format == BackupFormat.V2

private fun matchesDocumentMetadata(context: Context, uri: Uri, name: String, pending: Boolean): Boolean {
    val projection = arrayOf(MediaStore.MediaColumns.DISPLAY_NAME, MediaStore.MediaColumns.IS_PENDING)
    val queryUri = if (pending) MediaStore.setIncludePending(uri) else uri
    return context.contentResolver.query(queryUri, projection, null, null, null)?.use { cursor ->
        cursor.moveToFirst() && cursor.getString(0) == name && cursor.getInt(1) == (if (pending) 1 else 0)
    } ?: false
}

/**
 * The pending URI belongs only to this new staging operation. On failure it is
 * deleted, never an old backup. This split also lets a real emulator verify
 * corrupt/stale pending bytes are rejected before publication.
 */
internal class StagedDocumentsV2 private constructor(
    private val context: Context,
    internal val uri: Uri,
    private val name: String,
    private val expected: String
) {
    private val consumed = AtomicBoolean(false)

    companion object {
        fun create(context: Context, json: String, createdMillis: Long): StagedDocumentsV2? {
            if (Build.VERSION.SDK_INT < Build.VERSION_CODES.Q || !isVerifiedV2(json)) return null
            val name = autoBackupFileName(createdMillis)
            val resolver = context.contentResolver
            var inserted: Uri? = null
            var staged: StagedDocumentsV2? = null
            try {
                val values = ContentValues().apply {
                    put(MediaStore.MediaColumns.DISPLAY_NAME, name)
                    put(MediaStore.MediaColumns.MIME_TYPE, "application/json")
                    put(MediaStore.MediaColumns.RELATIVE_PATH, DOCUMENTS_RELATIVE_PATH)
                    put(MediaStore.MediaColumns.IS_PENDING, 1)
                }
                val uri = resolver.insert(documentsCollectionUri(), values) ?: return null
                inserted = uri
                if (!matchesDocumentMetadata(context, uri, name, pending = true)) return null
                resolver.openOutputStream(uri, "w")?.use { stream ->
                    stream.write(json.toByteArray(Charsets.UTF_8))
                    stream.flush()
                } ?: return null
                staged = StagedDocumentsV2(context, uri, name, json)
                return staged
            } catch (_: Exception) {
                return null
            } finally {
                if (staged == null) inserted?.let { runCatching { resolver.delete(it, null, null) } }
            }
        }
    }

    /** Single-use finalize. Verify pending bytes, then publish and check final metadata. */
    fun finish(): Uri? {
        if (!consumed.compareAndSet(false, true)) return null
        val resolver = context.contentResolver
        var published = false
        try {
            if (!matchesDocumentMetadata(context, uri, name, pending = true)) return null
            val read = resolver.openInputStream(uri)?.use(::readBackupImportText) ?: return null
            if (read != expected || !isVerifiedV2(read)) return null
            val values = ContentValues().apply { put(MediaStore.MediaColumns.IS_PENDING, 0) }
            if (resolver.update(uri, values, null, null) != 1) return null
            if (!matchesDocumentMetadata(context, uri, name, pending = false)) return null
            val readFinal = resolver.openInputStream(uri)?.use(::readBackupImportText) ?: return null
            if (readFinal != expected || !isVerifiedV2(readFinal)) return null
            published = true
            return uri
        } catch (_: Exception) {
            return null
        } finally {
            if (!published) runCatching { resolver.delete(uri, null, null) }
        }
    }
}

/** Existing V2 Documents location and cadence, now with verified pending publication. */
suspend fun writeDocumentsAutoBackup(context: Context, json: String, createdMillis: Long): Uri? =
    withContext(Dispatchers.IO) {
        StagedDocumentsV2.create(context, json, createdMillis)?.finish()
    }

/** فهرست پشتیبان‌های خودکار در Documents/PolinoBackups. */
suspend fun listDocumentsAutoBackups(context: Context): List<DocumentsBackup> {
    if (Build.VERSION.SDK_INT < Build.VERSION_CODES.Q) return emptyList()
    return withContext(Dispatchers.IO) {
        runCatching {
            val projection = arrayOf(
                MediaStore.MediaColumns._ID,
                MediaStore.MediaColumns.DISPLAY_NAME,
                MediaStore.MediaColumns.SIZE
            )
            val selection = "${MediaStore.MediaColumns.RELATIVE_PATH} = ? AND ${MediaStore.MediaColumns.IS_PENDING} = 0"
            val args = arrayOf(DOCUMENTS_RELATIVE_PATH_QUERY)
            val found = mutableListOf<DocumentsBackup>()
            context.contentResolver.query(
                documentsCollectionUri(), projection, selection, args, null
            )?.use { cursor ->
                val idIndex = cursor.getColumnIndex(MediaStore.MediaColumns._ID)
                val nameIndex = cursor.getColumnIndex(MediaStore.MediaColumns.DISPLAY_NAME)
                val sizeIndex = cursor.getColumnIndex(MediaStore.MediaColumns.SIZE)
                while (cursor.moveToNext()) {
                    val name = if (nameIndex >= 0) cursor.getString(nameIndex) ?: "" else ""
                    val created = autoBackupCreatedMillisFromName(name) ?: continue
                    val size = if (sizeIndex >= 0) cursor.getLong(sizeIndex) else 0L
                    val id = if (idIndex >= 0) cursor.getLong(idIndex) else continue
                    found.add(
                        DocumentsBackup(
                            BackupFileInfo(name, size, created),
                            ContentUris.withAppendedId(documentsCollectionUri(), id)
                        )
                    )
                }
            }
            found
        }.getOrDefault(emptyList())
    }
}

/** حذف پشتیبان‌های خودکار منقضی (قدیمی‌تر از ۷ روز)؛ تعداد حذف‌شده برمی‌گردد. */
suspend fun pruneDocumentsAutoBackups(context: Context, nowMillis: Long): Int {
    val expired = listDocumentsAutoBackups(context).filter {
        isAutoBackupExpired(it.info.createdMillis, nowMillis)
    }
    var deleted = 0
    withContext(Dispatchers.IO) {
        expired.forEach { item ->
            val uri = item.uri ?: return@forEach
            runCatching { context.contentResolver.delete(uri, null, null) }
                .onSuccess { count -> if (count > 0) deleted++ }
        }
    }
    return deleted
}

/** خواندن متن پشتیبان خودکار از نشانی محتوایی‌اش. */
suspend fun readDocumentsBackupText(context: Context, uri: Uri): String {
    return withContext(Dispatchers.IO) {
        runCatching {
            context.contentResolver.openInputStream(uri)?.use { stream ->
                stream.readBytes().toString(Charsets.UTF_8)
            } ?: ""
        }.getOrDefault("")
    }
}

/** Serialize startup attempts. Only a verified same-day artifact allows skipping or pruning. */
private val documentsV2Mutex = Mutex()

internal enum class AutoBackupResult { CREATED, TODAY_VERIFIED, FAILED, UNSUPPORTED }

private suspend fun verifiedDocumentsV2(context: Context, item: DocumentsBackup): Boolean =
    withContext(Dispatchers.IO) {
        try {
            val uri = item.uri ?: return@withContext false
            val raw = context.contentResolver.openInputStream(uri)?.use(::readBackupImportText) ?: return@withContext false
            isVerifiedV2(raw)
        } catch (e: CancellationException) { throw e }
        catch (_: Exception) { false }
    }

/**
 * Existing V2 output and settings/last-day marker are preserved. A blind marker
 * cannot suppress replacement of a missing/corrupt same-day file, and no old
 * file is pruned unless a valid today file is verified.
 */
internal suspend fun runDailyAutoBackupIfNeeded(
    context: Context,
    transactionRepository: TransactionRepository,
    budgetRepository: BudgetRepository,
    now: Long = System.currentTimeMillis()
): AutoBackupResult {
    if (Build.VERSION.SDK_INT < Build.VERSION_CODES.Q) return AutoBackupResult.UNSUPPORTED
    return documentsV2Mutex.withLock {
        withContext(Dispatchers.IO) {
            try {
                val prefs = context.getSharedPreferences(AUTO_BACKUP_PREFS, Context.MODE_PRIVATE)
                val today = epochDay(now)
                val validToday = listDocumentsAutoBackups(context).any {
                    epochDay(it.info.createdMillis) == today && verifiedDocumentsV2(context, it)
                }
                if (validToday) {
                    if (prefs.getLong(LAST_AUTO_BACKUP_DAY_KEY, -1L) != today)
                        prefs.edit().putLong(LAST_AUTO_BACKUP_DAY_KEY, today).apply()
                    pruneDocumentsAutoBackups(context, now)
                    return@withContext AutoBackupResult.TODAY_VERIFIED
                }
                transactionRepository.migrateIfNeeded()
                val data = BackupData(
                    transactions = transactionRepository.getAll(),
                    budgets = budgetRepository.getAllBudgets(),
                    categories = transactionRepository.getCategories(),
                    accounts = transactionRepository.getAccounts(),
                    recurring = transactionRepository.getRecurring(),
                    goals = transactionRepository.getGoals(),
                    accountSmsSenders = transactionRepository.getAccountSmsLinks(),
                    installments = transactionRepository.getInstallments(),
                    plans = transactionRepository.getPlans(),
                    notes = transactionRepository.getNotes()
                )
                val names = listDocumentsAutoBackups(context).map { it.info.name }.toSet()
                val stamp = (0L..999L).map { Math.addExact(now, it) }.firstOrNull {
                    epochDay(it) == today && autoBackupFileName(it) !in names
                } ?: return@withContext AutoBackupResult.FAILED
                val written = writeDocumentsAutoBackup(context, fullBackupToJson(data), stamp)
                    ?: return@withContext AutoBackupResult.FAILED
                // The verified publisher is the only success path. The old marker
                // is not advanced on failure and old files remain untouched.
                prefs.edit().putLong(LAST_AUTO_BACKUP_DAY_KEY, today).apply()
                pruneDocumentsAutoBackups(context, now)
                AutoBackupResult.CREATED
            } catch (e: CancellationException) { throw e }
            catch (_: Exception) { AutoBackupResult.FAILED }
        }
    }
}

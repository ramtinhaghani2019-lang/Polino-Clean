package com.polino.app.data

import android.content.SharedPreferences
import androidx.room.withTransaction
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext

/** Existing on-device migration keys only. Never copy or delete the original source. */
internal const val LEGACY_LOCAL_SOURCE_KEY = "transactions"
internal const val LEGACY_LOCAL_MARKER_KEY = "room_migrated_v1"

internal data class LegacyLocalSnapshot(
    val raw: String?,
    val markerPresent: Boolean,
    val migrated: Boolean
) {
    override fun toString(): String = "LegacyLocalSnapshot(redacted)"
}

internal interface LegacyLocalState {
    /** Null denotes missing/invalid state access, not an empty historical source. */
    fun snapshot(): LegacyLocalSnapshot?
    /** Compare original source and record only the existing migration marker. */
    fun markMigrated(expected: LegacyLocalSnapshot): Boolean
}

/** SharedPreferences writes update the process cache even if commit() returns false. */
internal class SharedPrefsLegacyLocalState(private val prefs: SharedPreferences) : LegacyLocalState {
    override fun snapshot(): LegacyLocalSnapshot? = try {
        val all = prefs.all
        val hasMarker = all.containsKey(LEGACY_LOCAL_MARKER_KEY)
        val marker = all[LEGACY_LOCAL_MARKER_KEY]
        val hasRaw = all.containsKey(LEGACY_LOCAL_SOURCE_KEY)
        val raw = all[LEGACY_LOCAL_SOURCE_KEY]
        if ((hasMarker && marker !is Boolean) || (hasRaw && raw !is String)) null
        else LegacyLocalSnapshot(raw as? String, hasMarker, marker == true)
    } catch (_: Exception) { null }

    override fun markMigrated(expected: LegacyLocalSnapshot): Boolean {
        require(!expected.migrated)
        if (snapshot() != expected) return false
        val intended = expected.copy(markerPresent = true, migrated = true)
        var verified = false
        try {
            verified = prefs.edit().putBoolean(LEGACY_LOCAL_MARKER_KEY, true).commit() &&
                snapshot() == intended
        } catch (_: Exception) {
            verified = false
        } finally {
            if (!verified) {
                // Even a failed synchronous commit may have changed the in-memory
                // marker. Restore the exact previous marker state, never the raw
                // source. Disk restoration itself may fail: report unconfirmed,
                // never claim completion. The Room commit already succeeded.
                runCatching {
                    val editor = prefs.edit()
                    if (expected.markerPresent) editor.putBoolean(LEGACY_LOCAL_MARKER_KEY, false)
                    else editor.remove(LEGACY_LOCAL_MARKER_KEY)
                    editor.commit()
                }
            }
        }
        return verified
    }
}

internal enum class LegacyMigrationResult {
    ALREADY_MIGRATED, MIGRATED, INVALID_SOURCE, CONFLICT, SOURCE_CHANGED, WRITE_FAILED,
    MARKER_UNCONFIRMED;

    /** No raw text, identifiers, exception details, or inferred history. */
    fun notice(): String = when (this) {
        ALREADY_MIGRATED, MIGRATED -> ""
        MARKER_UNCONFIRMED -> "ثبت داده‌های معتبر انجام شد، اما نشان پایان مهاجرت تأیید نشد. اصل سوابق قدیمی در منبع محلی قبلی محفوظ است؛ تا بررسی دوباره، کامل‌بودن انتقال به دفتر کل و پشتیبان فعلی تأیید نمی‌شود."
        else -> {
            val reason = when (this) {
                INVALID_SOURCE -> "ساختار یا شناسه‌های سوابق قدیمی نیاز به بررسی دارد."
                CONFLICT -> "سوابق قدیمی با داده‌های فعلی یا سابقهٔ محافظت‌شده تعارض دارد."
                SOURCE_CHANGED -> "منبع سوابق قدیمی در زمان بررسی تغییر کرد."
                WRITE_FAILED -> "ثبت سوابق قدیمی ناموفق بود."
                else -> ""
            }
            "مهاجرت سوابق قدیمی انجام نشد. $reason اصل سوابق در منبع محلی قبلی محفوظ است؛ بخش واردنشده در دفتر کل و پشتیبان فعلی نیست."
        }
    }
}

/** Serialize the two in-process startup callers across independent Room handles. */
private val legacyLocalMigrationMutex = Mutex()
private class LegacyLocalSourceChanged : Exception()

/**
 * A genuine unversioned V1 array with stable IDs only. Unlike a file-import
 * merge, startup never replaces even an *unprotected* existing ledger row.
 * The authoritative snapshot, provenance guard and ABORT insertion are one
 * Room transaction. The old SharedPreferences marker is a distinct durable
 * operation after commit: an interrupted/failed marker write retries as an
 * identical no-op, not an overwrite. This is not cross-storage atomicity.
 */
internal suspend fun migrateLegacyLocal(
    db: PolinoDatabase,
    state: LegacyLocalState
): LegacyMigrationResult = legacyLocalMigrationMutex.withLock {
    val source = withContext(Dispatchers.IO) { state.snapshot() }
        ?: return@withLock LegacyMigrationResult.INVALID_SOURCE
    if (source.migrated) return@withLock LegacyMigrationResult.ALREADY_MIGRATED
    val accepted = withContext(Dispatchers.Default) {
        val raw = source.raw ?: "[]"
        if (raw.length > MAX_IMPORT_BYTES || raw.toByteArray(Charsets.UTF_8).size > MAX_IMPORT_BYTES) null
        else inspectBackupImport(raw) as? BackupImport.Accepted
    } ?: return@withLock LegacyMigrationResult.INVALID_SOURCE
    if (accepted.format != BackupFormat.LEGACY) return@withLock LegacyMigrationResult.INVALID_SOURCE
    val incoming = accepted.data.transactions.map { it.toEntity() }

    val primary = try {
        db.withTransaction {
            if (state.snapshot() != source) return@withTransaction LegacyMigrationResult.SOURCE_CHANGED
            if (incoming.isNotEmpty()) {
                val current = db.transactionDao().getAll()
                val guard = assessProvenanceMerge(current, readProvenanceInTransaction(db), incoming, null)
                if (!guard.accepted) return@withTransaction LegacyMigrationResult.CONFLICT
                val indexed = current.associateBy { it.id }
                if (incoming.any { indexed[it.id]?.let { existing -> existing != it } == true })
                    return@withTransaction LegacyMigrationResult.CONFLICT
                val added = incoming.filter { it.id !in indexed }
                if (added.isNotEmpty()) db.v3PrimaryMergeDao().insertTransactions(added)
            }
            // Source changed after any insert: throw *inside* the transaction
            // so that no candidate from the stale snapshot survives.
            if (state.snapshot() != source) throw LegacyLocalSourceChanged()
            LegacyMigrationResult.MIGRATED
        }
    } catch (c: CancellationException) {
        throw c
    } catch (_: LegacyLocalSourceChanged) {
        LegacyMigrationResult.SOURCE_CHANGED
    } catch (_: Exception) {
        LegacyMigrationResult.WRITE_FAILED
    }
    if (primary != LegacyMigrationResult.MIGRATED) return@withLock primary
    val markerConfirmed = try {
        withContext(Dispatchers.IO) { state.markMigrated(source) }
    } catch (c: CancellationException) { throw c }
      catch (_: Exception) { false }
    if (markerConfirmed) LegacyMigrationResult.MIGRATED else LegacyMigrationResult.MARKER_UNCONFIRMED
}

/** A read-only disclosure for the shared backup screen, including malformed legacy source. */
internal suspend fun legacyLocalSourceUnconfirmed(state: LegacyLocalState): Boolean =
    withContext(Dispatchers.IO) {
        val source = state.snapshot() ?: return@withContext true
        !source.migrated && source.raw != null
    }

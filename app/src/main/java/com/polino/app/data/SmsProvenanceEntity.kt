package com.polino.app.data

import androidx.room.Dao
import androidx.room.Entity
import androidx.room.Index
import androidx.room.Insert
import androidx.room.OnConflictStrategy
import androidx.room.Query
import com.polino.app.sms.SmsProviderKey
import com.polino.app.sms.SmsSourceToken
import com.polino.app.sms.SmsBindingStatus

/** Metadata only; deletion of a linked transaction intentionally retains its tombstone. */
@Entity(tableName = "sms_provenance_v1", primaryKeys = ["namespace", "providerRowId"],
    indices = [Index(value = ["transactionId"], unique = true)])
internal data class SmsProvenanceEntity(
    val namespace: String,
    val providerRowId: Long,
    val receivedMillis: Long,
    val sentMillis: Long?,
    val proof: String,
    val status: String,
    val transactionId: String?
) {
    fun record() = SmsProvenanceRecord(
        SmsSourceToken(SmsProviderKey(namespace, providerRowId), receivedMillis, sentMillis, proof),
        SmsBindingStatus.valueOf(status), transactionId
    )
    override fun toString() = "SmsProvenanceEntity(redacted)"
}

internal fun SmsProvenanceRecord.entity() = SmsProvenanceEntity(source.key.namespace, source.key.rowId,
    source.receivedMillis, source.sentMillis, source.proof, status.name, transactionId)

@Dao
internal interface SmsProvenanceDao {
    @Query("SELECT * FROM sms_provenance_v1 ORDER BY namespace, providerRowId")
    suspend fun all(): List<SmsProvenanceEntity>

    @Insert(onConflict = OnConflictStrategy.ABORT)
    suspend fun insert(rows: List<SmsProvenanceEntity>)
}

internal suspend fun readProvenanceInTransaction(db: PolinoDatabase) =
    db.smsProvenanceDao().all().map { it.record() }

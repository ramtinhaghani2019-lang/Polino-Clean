package com.polino.app.sms

import android.content.ContentResolver
import android.database.Cursor
import android.net.Uri
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

/**
 * Stage133A unused adapter. Existing scan/receiver and all UI routes are
 * untouched. No permission request, database write, key creation or raw
 * content persistence. Complete and bounded partial reads are distinct.
 */
internal enum class SmsAdapterFailure {
    DENIED, NULL_CURSOR, INVALID_REQUEST, MALFORMED_PROJECTION,
    MALFORMED_ROW, DUPLICATE_ROW_ID, INVALID_ROW_ORDER,
    IDENTITY_UNAVAILABLE, READ_FAILED
}
internal sealed class SmsProviderPage {
    class Complete(val rows: List<SmsProviderObservation>) : SmsProviderPage() {
        fun asCompleteRead() = SmsProviderRead.Available(rows)
        override fun toString() = "SmsProviderPage.Complete(count=${rows.size})"
    }
    /** A partial page cannot establish unique live binding or authorize a write. */
    class Partial(val rows: List<SmsProviderObservation>, val nextAfterId: Long) : SmsProviderPage() {
        override fun toString() = "SmsProviderPage.Partial(count=${rows.size})"
    }
    data class Failed(val failure: SmsAdapterFailure, val rowNumber: Int? = null) : SmsProviderPage()
}
internal data class SmsProviderPageRequest(
    val afterRowId: Long = 0L,
    val limit: Int = 500,
    val exactSentMillis: Long? = null,
    val exactRowId: Long? = null
)
internal const val MAX_SMS_PROVIDER_PAGE = 2000
// Bound aggregate in-memory message content, not only the row count.
internal const val MAX_SMS_PROVIDER_PAGE_CHARS = 2_000_000

private val OBSERVATION_COLUMNS = arrayOf("_id", "address", "body", "date", "date_sent")
private val ADDRESS_COLUMNS = arrayOf("address")
internal val SMS_INBOX_URI: Uri = Uri.parse("content://sms/inbox")

private class InvalidProviderRow(val failure: SmsAdapterFailure, val number: Int? = null) : Exception()

private fun Cursor.requireProjection(expected: Array<String>) {
    val actual = columnNames
    if (actual.size != expected.size || actual.toSet() != expected.toSet())
        throw InvalidProviderRow(SmsAdapterFailure.MALFORMED_PROJECTION)
}

private fun Cursor.requiredIndex(column: String): Int =
    getColumnIndex(column).takeIf { it >= 0 } ?: throw InvalidProviderRow(SmsAdapterFailure.MALFORMED_PROJECTION)

private fun Cursor.requiredLong(index: Int, row: Int): Long {
    if (isNull(index) || getType(index) != Cursor.FIELD_TYPE_INTEGER)
        throw InvalidProviderRow(SmsAdapterFailure.MALFORMED_ROW, row)
    return getLong(index)
}

private fun Cursor.requiredText(index: Int, row: Int, maxChars: Int): String {
    if (isNull(index) || getType(index) != Cursor.FIELD_TYPE_STRING)
        throw InvalidProviderRow(SmsAdapterFailure.MALFORMED_ROW, row)
    val value = getString(index)
    if (value.isNullOrBlank() || value.length > maxChars)
        throw InvalidProviderRow(SmsAdapterFailure.MALFORMED_ROW, row)
    return value
}

/**
 * Request exact provider columns. No SQL string interpolation of raw data.
 * For a live envelope, exact sent timestamp may bound the provider query;
 * it is not itself proof of identity. An unavailable or partial read
 * cannot be passed to bindLiveEnvelope as a complete read.
 */
internal suspend fun readSmsProviderPage(
    resolver: ContentResolver,
    identity: SmsIdentitySigner,
    request: SmsProviderPageRequest = SmsProviderPageRequest(),
    uri: Uri = SMS_INBOX_URI
): SmsProviderPage = withContext(Dispatchers.IO) {
    if (request.afterRowId < 0L || request.limit !in 1..MAX_SMS_PROVIDER_PAGE ||
        (request.exactSentMillis != null && !isSmsProviderTimestampValid(request.exactSentMillis)) ||
        (request.exactRowId != null && (request.exactRowId <= 0L || request.afterRowId != 0L ||
            request.exactSentMillis != null || request.limit != 2)))
        return@withContext SmsProviderPage.Failed(SmsAdapterFailure.INVALID_REQUEST)
    val selection = when {
        request.exactRowId != null -> "_id = ?"
        request.exactSentMillis != null -> "_id > ? AND date_sent = ?"
        else -> "_id > ?"
    }
    val arguments = when {
        request.exactRowId != null -> arrayOf(request.exactRowId.toString())
        request.exactSentMillis != null -> arrayOf(request.afterRowId.toString(), request.exactSentMillis.toString())
        else -> arrayOf(request.afterRowId.toString())
    }
    try {
        // A scoped client preserves exceptions Android transports. A generic
        // remote exception may still be collapsed to null by Binder itself;
        // NULL_CURSOR therefore means unavailable, never an empty inbox.
        val client = resolver.acquireUnstableContentProviderClient(uri)
            ?: return@withContext SmsProviderPage.Failed(SmsAdapterFailure.READ_FAILED)
        client.use { provider ->
            val cursor = provider.query(uri, OBSERVATION_COLUMNS.copyOf(), selection, arguments, "_id ASC")
                ?: return@withContext SmsProviderPage.Failed(SmsAdapterFailure.NULL_CURSOR)
            cursor.use {
                it.requireProjection(OBSERVATION_COLUMNS)
                val idIndex = it.requiredIndex("_id")
                val senderIndex = it.requiredIndex("address")
                val bodyIndex = it.requiredIndex("body")
                val receivedIndex = it.requiredIndex("date")
                val sentIndex = it.requiredIndex("date_sent")
                val rows = mutableListOf<SmsProviderObservation>()
                val seen = mutableSetOf<Long>()
                var lastId = request.afterRowId
                var rawChars = 0L
                while (it.moveToNext()) {
                    // Peek only for existence; no raw body read or proof generation
                    // for the additional row. Caller must explicitly continue.
                    if (rows.size == request.limit)
                        return@withContext SmsProviderPage.Partial(rows.toList(), lastId)
                    val number = rows.size + 1
                    val id = it.requiredLong(idIndex, number)
                    if (id <= 0L || id <= request.afterRowId ||
                        (request.exactRowId != null && id != request.exactRowId))
                        throw InvalidProviderRow(SmsAdapterFailure.MALFORMED_ROW, number)
                    if (!seen.add(id)) throw InvalidProviderRow(SmsAdapterFailure.DUPLICATE_ROW_ID, number)
                    if (id <= lastId) throw InvalidProviderRow(SmsAdapterFailure.INVALID_ROW_ORDER, number)
                    val received = it.requiredLong(receivedIndex, number)
                    // Android provider zero/null sent date represents unavailable
                    // sent-time evidence, never fabricated from the received date.
                    val sent = if (it.isNull(sentIndex)) null else it.requiredLong(sentIndex, number).let { value ->
                        if (value == 0L) null else value
                    }
                    if (!isSmsProviderTimestampValid(received) ||
                        (sent != null && !isSmsProviderTimestampValid(sent)) ||
                        (request.exactSentMillis != null && sent != request.exactSentMillis))
                        throw InvalidProviderRow(SmsAdapterFailure.MALFORMED_ROW, number)
                    val sender = it.requiredText(senderIndex, number, MAX_OBSERVED_SENDER_CHARS)
                    val body = it.requiredText(bodyIndex, number, MAX_OBSERVED_BODY_CHARS)
                    val rowChars = sender.length.toLong() + body.length
                    if (rawChars + rowChars > MAX_SMS_PROVIDER_PAGE_CHARS)
                        return@withContext SmsProviderPage.Partial(rows.toList(), lastId)
                    rawChars += rowChars
                    when (val result = identity.token(id, received, sent, sender, body)) {
                        is SmsTokenResult.Available -> rows += SmsProviderObservation(result.token, sender, body)
                        is SmsTokenResult.Unavailable -> throw InvalidProviderRow(
                            if (result.reason == SmsIdentityFailure.INVALID_FIELDS) SmsAdapterFailure.MALFORMED_ROW
                            else SmsAdapterFailure.IDENTITY_UNAVAILABLE, number)
                    }
                    lastId = id
                }
                SmsProviderPage.Complete(rows.toList())
            }
        }
    } catch (e: CancellationException) {
        throw e
    } catch (e: InvalidProviderRow) {
        SmsProviderPage.Failed(e.failure, e.number)
    } catch (_: SecurityException) {
        SmsProviderPage.Failed(SmsAdapterFailure.DENIED)
    } catch (_: Exception) {
        SmsProviderPage.Failed(SmsAdapterFailure.READ_FAILED)
    }
}

/** Exact ID, no range/page fallback. A missing row is distinct from read failure. */
internal sealed class SmsExactRead {
    class Found(val row: SmsProviderObservation) : SmsExactRead() {
        override fun toString() = "SmsExactRead.Found(redacted)"
    }
    object Missing : SmsExactRead()
    data class Failed(val failure: SmsAdapterFailure) : SmsExactRead()
}

internal suspend fun readExactSmsProviderRow(
    resolver: ContentResolver, identity: SmsIdentitySigner, rowId: Long, uri: Uri = SMS_INBOX_URI
): SmsExactRead = when (val page = readSmsProviderPage(resolver, identity,
    SmsProviderPageRequest(limit = 2, exactRowId = rowId), uri)) {
    is SmsProviderPage.Failed -> SmsExactRead.Failed(page.failure)
    is SmsProviderPage.Partial -> SmsExactRead.Failed(SmsAdapterFailure.DUPLICATE_ROW_ID)
    is SmsProviderPage.Complete -> when (page.rows.size) {
        0 -> SmsExactRead.Missing
        1 -> SmsExactRead.Found(page.rows.single())
        else -> SmsExactRead.Failed(SmsAdapterFailure.DUPLICATE_ROW_ID)
    }
}

internal data class SmsObservedSender(val sender: String, val count: Int) {
    override fun toString() = "SmsObservedSender(redacted, count=$count)"
}

internal sealed class SmsAddressDiscovery {
    class Complete(val senders: List<SmsObservedSender>, val examined: Int) : SmsAddressDiscovery() {
        override fun toString() = "SmsAddressDiscovery.Complete(count=${senders.size})"
    }
    /** Counts cover only the bounded observed rows, never the entire inbox. */
    class Partial(val senders: List<SmsObservedSender>, val examined: Int) : SmsAddressDiscovery() {
        override fun toString() = "SmsAddressDiscovery.Partial(count=${senders.size})"
    }
    data class Failed(val failure: SmsAdapterFailure, val rowNumber: Int? = null) : SmsAddressDiscovery()
}

/** Read-only sender discovery; body, dates and provider identity are not queried. */
internal suspend fun discoverSmsAddresses(
    resolver: ContentResolver,
    limit: Int = MAX_SMS_PROVIDER_PAGE,
    uri: Uri = SMS_INBOX_URI
): SmsAddressDiscovery = withContext(Dispatchers.IO) {
    if (limit !in 1..MAX_SMS_PROVIDER_PAGE)
        return@withContext SmsAddressDiscovery.Failed(SmsAdapterFailure.INVALID_REQUEST)
    try {
        val client = resolver.acquireUnstableContentProviderClient(uri)
            ?: return@withContext SmsAddressDiscovery.Failed(SmsAdapterFailure.READ_FAILED)
        client.use { provider ->
            val cursor = provider.query(uri, ADDRESS_COLUMNS.copyOf(), null, null, null)
                ?: return@withContext SmsAddressDiscovery.Failed(SmsAdapterFailure.NULL_CURSOR)
            cursor.use {
                it.requireProjection(ADDRESS_COLUMNS)
                val index = it.requiredIndex("address")
                val counts = linkedMapOf<String, Int>()
                var examined = 0
                fun result() = counts.map { (sender, count) -> SmsObservedSender(sender, count) }
                    .sortedWith(compareByDescending<SmsObservedSender> { row -> row.count }.thenBy { row -> row.sender })
                while (it.moveToNext()) {
                    if (examined == limit)
                        return@withContext SmsAddressDiscovery.Partial(result(), examined)
                    examined++
                    // Existing discovery ignores null/blank sender. Wrong type
                    // or oversized text is a malformed row, not empty success.
                    if (it.isNull(index)) continue
                    if (it.getType(index) != Cursor.FIELD_TYPE_STRING)
                        throw InvalidProviderRow(SmsAdapterFailure.MALFORMED_ROW, examined)
                    val sender = it.getString(index)
                    if (sender.length > MAX_OBSERVED_SENDER_CHARS)
                        throw InvalidProviderRow(SmsAdapterFailure.MALFORMED_ROW, examined)
                    val trimmed = sender.trim()
                    if (trimmed.isNotBlank()) counts[trimmed] = (counts[trimmed] ?: 0) + 1
                }
                SmsAddressDiscovery.Complete(result(), examined)
            }
        }
    } catch (e: CancellationException) {
        throw e
    } catch (e: InvalidProviderRow) {
        SmsAddressDiscovery.Failed(e.failure, e.number)
    } catch (_: SecurityException) {
        SmsAddressDiscovery.Failed(SmsAdapterFailure.DENIED)
    } catch (_: Exception) {
        SmsAddressDiscovery.Failed(SmsAdapterFailure.READ_FAILED)
    }
}

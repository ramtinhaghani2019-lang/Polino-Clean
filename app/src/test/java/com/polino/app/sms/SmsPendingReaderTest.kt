package com.polino.app.sms

import com.polino.app.data.SmsProvenanceEntity
import kotlinx.coroutines.*
import org.junit.Assert.*
import org.junit.Test
import java.util.concurrent.atomic.AtomicInteger

class SmsPendingReaderTest {
    private fun row(id: Long) = SmsProvenanceEntity("fixture_namespace",id,1700000000000L+id,
        null,"a".repeat(64),SmsBindingStatus.PENDING_REVIEW.name,null)

    @Test fun validatesAndKeepsOrderedFirstHundredWithExplicitMore()=runBlocking {
        val calls=AtomicInteger()
        val rows=(101L downTo 1L).map(::row)
        val result=SmsPendingReader({calls.incrementAndGet(); rows}).read() as SmsPendingList.Available
        assertEquals(1,calls.get())
        assertEquals(rows.take(100).map{it.providerRowId},result.sources.map{it.key.rowId})
        assertTrue(result.more)
        val empty=SmsPendingReader({emptyList()}).read() as SmsPendingList.Available
        assertTrue(empty.sources.isEmpty())
        assertFalse(empty.more)
    }

    @Test fun exceptionsInvalidTokenAndResolvedLinkFailClosedInsteadOfEmpty()=runBlocking {
        assertSame(SmsPendingList.Failed,SmsPendingReader({throw IllegalStateException("fixture")}).read())
        assertSame(SmsPendingList.Failed,SmsPendingReader({listOf(row(1).copy(proof="invalid"))}).read())
        assertSame(SmsPendingList.Failed,SmsPendingReader({listOf(row(1).copy(transactionId="linked"))}).read())
        assertSame(SmsPendingList.Failed,SmsPendingReader({listOf(row(1).copy(status="unknown"))}).read())
    }

    @Test fun ownTimeoutIsTypedButCallerCancellationPropagates()=runBlocking {
        val cancelled=AtomicInteger()
        val reader=SmsPendingReader({try { awaitCancellation() } finally { cancelled.incrementAndGet() }},timeoutMillis=150)
        assertSame(SmsPendingList.TimedOut,reader.read())
        assertEquals(1,cancelled.get())
        val entered=CompletableDeferred<Unit>()
        val external=SmsPendingReader({
            entered.complete(Unit)
            try { awaitCancellation() } finally { cancelled.incrementAndGet() }
        },timeoutMillis=6000L)
        val job=async { external.read() }
        withTimeout(3000L){ entered.await() }
        job.cancelAndJoin()
        assertTrue(job.isCancelled)
        assertEquals(2,cancelled.get())
    }
}

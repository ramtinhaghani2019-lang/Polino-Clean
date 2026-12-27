package com.polino.app.data

import org.junit.Assert.*
import org.junit.Test

class BackupDocumentTest {
    @Test fun strictUnifiedClassifierKeepsHistoricalFormatsAndNeverFallsBack() {
        val raw = (encodeCompleteBackupV3(completeFixtureV3()) as CompleteV3Result.Accepted<String>).value
        assertEquals(completeFixtureV3(), (inspectBackupDocument(raw) as BackupDocument.V3).data)
        assertTrue(inspectBackupDocument(raw + " trailing") is BackupDocument.Rejected)
        assertTrue(inspectBackupDocument(raw.replace("\"backupVersion\":3", "\"backupVersion\":4")) is BackupDocument.Rejected)
        assertTrue(inspectBackupDocument(raw.replace("\"backupVersion\":3", "\"backupVersion\":3.0")) is BackupDocument.Rejected)
        assertTrue(inspectBackupDocument(raw.replace(",\"assets\":3", "")) is BackupDocument.Rejected)
        val old = """[{"id":"stable","title":"old","amount":11,"income":false}]"""
        assertEquals(BackupFormat.LEGACY, (inspectBackupDocument(old) as BackupDocument.Older).accepted.format)
        val v2 = """[{"backupVersion":2},{"type":"transaction","id":"stable","title":"old","amount":11,"income":false}]"""
        assertEquals(BackupFormat.V2, (inspectBackupDocument(v2) as BackupDocument.Older).accepted.format)
        assertTrue(inspectBackupDocument(v2.replace("11", "11.5")) is BackupDocument.Rejected)
        assertTrue(inspectBackupDocument("""[{"id":"stable","title":"old","amount":11,"income":false},{"backupVersion":3}]""") is BackupDocument.Rejected)
    }
}

package com.example.cad

import com.example.cad.protocol.BloodPressure
import com.example.cad.protocol.MedicalRecord
import com.example.cad.protocol.RecordCodec
import com.example.cad.storage.CloudUpload
import com.example.cad.storage.SavedNote
import java.time.Instant
import java.time.ZoneId
import org.junit.Assert.assertEquals
import org.junit.Test

class CloudUploadTest {
    private fun note(record: MedicalRecord) =
        SavedNote(id = 1, patientId = "P1", timestampMinutes = record.timestampMinutes, hpId = record.hpId, rawBlob = RecordCodec.encode(record))

    @Test
    fun mapsEveryCardFieldToTheBackendsNames() {
        val record = MedicalRecord(
            timestampMinutes = RecordCodec.minutesFromEpoch(Instant.parse("2026-12-14T05:00:00Z")),
            hpId = "N101",
            bloodPressure = BloodPressure(120, 80),
            temperatureCelsius = 37.5,
            heartRateBpm = 72,
            medications = listOf("Paracetamol", "ORS"),
            description = "Stable",
        )
        assertEquals(
            mapOf(
                "patientId" to "P1", "nurseId" to "N101", "date" to "2026-12-14", "time" to "10:30",
                "bp" to "120/80", "hr" to 72, "temp" to 37.5, "med" to "Paracetamol, ORS", "obs" to "Stable",
            ),
            CloudUpload.fields(note(record), ZoneId.of("Asia/Kolkata")),
        )
    }

    @Test
    fun leavesOutFieldsTheNoteDoesNotHave() {
        val record = MedicalRecord(timestampMinutes = 0, hpId = "N101", heartRateBpm = 60)
        assertEquals(
            mapOf("patientId" to "P1", "nurseId" to "N101", "date" to "2025-01-01", "time" to "00:00", "hr" to 60),
            CloudUpload.fields(note(record), ZoneId.of("UTC")),
        )
    }
}

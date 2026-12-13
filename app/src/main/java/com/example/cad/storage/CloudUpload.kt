package com.example.cad.storage

import com.example.cad.protocol.RecordCodec
import java.io.IOException
import java.net.HttpURLConnection
import java.net.URL
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.json.JSONObject

/** Sends pending notes to Nursing-Backend's POST /api/records, as the nurse who wrote them. */
object CloudUpload {
    private val DATE = DateTimeFormatter.ofPattern("yyyy-MM-dd")
    private val TIME = DateTimeFormatter.ofPattern("HH:mm")

    /** The visit as the fields POST /api/records takes, with the visit time in [zone]. */
    fun fields(note: SavedNote, zone: ZoneId = ZoneId.systemDefault()): Map<String, Any> {
        val r = note.decodedRecord
        val at = RecordCodec.instantFromMinutes(r.timestampMinutes).atZone(zone)
        return buildMap {
            put("patientId", note.patientId)
            put("nurseId", r.hpId)
            put("date", at.format(DATE))
            put("time", at.format(TIME))
            r.bloodPressure?.let { put("bp", "${it.systolic}/${it.diastolic}") }
            r.heartRateBpm?.let { put("hr", it) }
            r.temperatureCelsius?.let { put("temp", it) }
            if (r.medications.isNotEmpty()) put("med", r.medications.joinToString(", "))
            r.description?.let { put("obs", it) }
        }
    }

    /**
     * Uploads every pending note written by [nurseId] and returns how many went up. A note is marked
     * uploaded only after a 2xx, so a failed upload leaves it pending to retry. Throws an exception
     * whose message is shown to the nurse.
     */
    suspend fun uploadPending(store: RecordStore, server: String, nurseId: String, pin: String): Int {
        val mine = store.getPendingNotes().filter { it.hpId == nurseId }
        if (mine.isEmpty()) throw IOException("No notes by $nurseId are waiting to upload")
        for (note in mine) {
            post(server, pin, JSONObject(fields(note)))
            store.markUploaded(note.id)
        }
        return mine.size
    }

    private suspend fun post(server: String, pin: String, body: JSONObject) = withContext(Dispatchers.IO) {
        val conn = URL(server.trim().trimEnd('/') + "/api/records").openConnection() as HttpURLConnection
        try {
            conn.requestMethod = "POST"
            conn.connectTimeout = 10_000
            conn.readTimeout = 30_000
            conn.doOutput = true
            conn.setRequestProperty("Content-Type", "application/json")
            conn.setRequestProperty("x-pin", pin)
            conn.outputStream.use { it.write(body.toString().toByteArray()) }
            // 201 new, 200 already stored: both mean the server has this visit
            if (conn.responseCode !in 200..299) {
                val reply = conn.errorStream?.bufferedReader()?.use { it.readText() }
                val message = runCatching { JSONObject(reply ?: "{}").optString("message") }.getOrNull()
                throw IOException(message?.ifBlank { null } ?: "Server answered ${conn.responseCode}")
            }
        } finally {
            conn.disconnect()
        }
    }
}

package com.redeye.parentalmonitor.repository

import android.content.Context
import android.database.Cursor
import android.provider.Telephony
import com.redeye.parentalmonitor.data.models.SmsData

class SmsRepository(private val context: Context) {

    private val projection = arrayOf(
        Telephony.Sms._ID,
        Telephony.Sms.ADDRESS,
        Telephony.Sms.BODY,
        Telephony.Sms.DATE,
        Telephony.Sms.TYPE
    )

    private val numberSearch = NumberHistorySearch(
        numberColumn = Telephony.Sms.ADDRESS,
        dateColumn = Telephony.Sms.DATE,
        idColumn = Telephony.Sms._ID,
        logTag = "SmsRepository",
        query = { selection, args, sortOrder, limit -> querySms(selection, args, sortOrder, limit, light = true) },
        numberOf = { it.address },
        dateOf = { it.date },
        idOf = { it.id }
    )

    private val lightProjection = arrayOf(
        Telephony.Sms._ID,
        Telephony.Sms.ADDRESS,
        Telephony.Sms.DATE,
        Telephony.Sms.TYPE
    )

    fun getNewSms(afterId: Long, afterDate: Long = 0L, afterIdMax: Long = -1L): List<SmsData> {
        val selection: String
        val args: Array<String>
        if (afterId > 0L && afterDate > 0L) {
            // Keyset atas urutan (DATE, _ID): predikat OR lama melompati
            // baris sudut di bawah kedua maksimum kursor (issue #655).
            selection = "(${Telephony.Sms.DATE} > ? OR (${Telephony.Sms.DATE} = ? AND ${Telephony.Sms._ID} > ?))"
            args = arrayOf(afterDate.toString(), afterDate.toString(), afterId.toString())
        } else if (afterDate > 0L) {
            selection = "${Telephony.Sms.DATE} > ?"
            args = arrayOf(afterDate.toString())
        } else {
            selection = "${Telephony.Sms._ID} > ?"
            args = arrayOf(afterId.toString())
        }
        // Batas masa depan (issue #1374): baris melewati batas
        // ditunda sampai waktunya tiba, tak memajukan kursor.
        val batas = com.redeye.parentalmonitor.utils.CursorAdvance.batasAtas(System.currentTimeMillis())
        val utama = querySms(
            // Hanya INBOX (issue #1477): tanpa saringan tipe,
            // baris DRAFT/OUTBOX/FAILED/QUEUED/SENT sesudah
            // kursor ikut diteruskan sebagai 'SMS baru' —
            // draf yang belum pernah dikirim ikut bocor.
            selection = "($selection) AND ${Telephony.Sms.DATE} <= ? AND ${Telephony.Sms.TYPE} = ${Telephony.Sms.MESSAGE_TYPE_INBOX}",
            args = args + batas.toString(),
            sortOrder = "${Telephony.Sms.DATE} ASC, ${Telephony.Sms._ID} ASC",
            limit = 100,
            strict = true
        )
        // Sapuan baris sisipan terlambat (issue #2020, cermin
        // #2012 sisi panggilan): DATE SMS adalah cap SMSC,
        // sedangkan baris disisipkan saat pesan TIBA — SMS
        // yang ditahan SMSC (store-and-forward) tiba sesudah
        // SMS lebih baru tersinkron membawa DATE di bawah
        // tanggal kursor dan tak pernah terpilih keyset lagi.
        // Calon kasar: id di atas jangkar, tanggal di bawah
        // tanggal kursor DAN di bawah batas (issue #2026:
        // tanpa syarat tanggal kursor, LIMIT 100 bisa habis
        // oleh baris bukan-terlambat); saringan persisnya
        // fungsi murni terlambat.
        // Hanya INBOX seperti jalur utama (#1477).
        if (afterId <= 0L || afterDate <= 0L || afterIdMax <= 0L) return utama
        val calon = querySms(
            selection = "${Telephony.Sms._ID} > ? AND ${Telephony.Sms.DATE} < ? AND ${Telephony.Sms.DATE} <= ? AND ${Telephony.Sms.TYPE} = ${Telephony.Sms.MESSAGE_TYPE_INBOX}",
            args = arrayOf(afterIdMax.toString(), afterDate.toString(), batas.toString()),
            sortOrder = "${Telephony.Sms._ID} ASC",
            limit = 100,
            strict = true
        )
        val terlambat = calon.filter {
            com.redeye.parentalmonitor.utils.CursorAdvance.terlambat(it.id, it.date, afterDate, afterIdMax, batas)
        }
        if (terlambat.isEmpty()) return utama
        return (utama + terlambat).sortedWith(compareBy({ it.date }, { it.id }))
    }

    // Baris terbesar (tanggal, id) yang KETAT di bawah
    // (beforeDate, beforeId) dan tak melewati untilDate —
    // jangkar pulih kursor teracuni tanggal masa depan
    // (issue #1374): korban yang datang selama kursor
    // teracuni semuanya berada sesudah jangkar ini dan di
    // bawah batas, jadi terpilih lagi tanpa kirim ulang
    // baris yang sudah terkirim.
    fun smsPendahulu(beforeDate: Long, beforeId: Long, untilDate: Long): Pair<Long, Long>? {
        val cursor = com.redeye.parentalmonitor.utils.ContentQuery.query(
            context.contentResolver,
            Telephony.Sms.CONTENT_URI,
            arrayOf(Telephony.Sms._ID, Telephony.Sms.DATE),
            "${Telephony.Sms.DATE} <= ? AND (${Telephony.Sms.DATE} < ? OR (${Telephony.Sms.DATE} = ? AND ${Telephony.Sms._ID} < ?))",
            arrayOf(untilDate.toString(), beforeDate.toString(), beforeDate.toString(), beforeId.toString()),
            "${Telephony.Sms.DATE} DESC, ${Telephony.Sms._ID} DESC",
            1
        ) ?: return null
        return try {
            if (cursor.moveToFirst()) {
                cursor.getLong(cursor.getColumnIndexOrThrow(Telephony.Sms._ID)) to
                    cursor.getLong(cursor.getColumnIndexOrThrow(Telephony.Sms.DATE))
            } else null
        } catch (_: Exception) {
            null
        } finally {
            try { cursor.close() } catch (_: Exception) { }
        }
    }

    fun smsDateForId(id: Long): Long {
        if (id <= 0L) return 0L
        val cursor = com.redeye.parentalmonitor.utils.ContentQuery.query(
            context.contentResolver,
            Telephony.Sms.CONTENT_URI,
            arrayOf(Telephony.Sms.DATE),
            "${Telephony.Sms._ID} = ?",
            arrayOf(id.toString()),
            "${Telephony.Sms._ID} ASC",
            1
        ) ?: return 0L
        return try {
            if (cursor.moveToFirst()) cursor.getLong(cursor.getColumnIndexOrThrow(Telephony.Sms.DATE)) else 0L
        } catch (_: Exception) {
            0L
        } finally {
            try { cursor.close() } catch (_: Exception) { }
        }
    }

    fun newestSmsId(): Long {
        val cursor = com.redeye.parentalmonitor.utils.ContentQuery.query(
            context.contentResolver,
            Telephony.Sms.CONTENT_URI,
            arrayOf(Telephony.Sms._ID),
            null,
            null,
            "${Telephony.Sms._ID} DESC",
            1
        ) ?: return -1L
        return try {
            if (cursor.moveToFirst()) cursor.getLong(cursor.getColumnIndexOrThrow(Telephony.Sms._ID)) else 0L
        } catch (e: Exception) {
            android.util.Log.e("SmsRepository", "Error reading newest SMS id: ${com.redeye.parentalmonitor.utils.Redact.token(e.message)}\n${com.redeye.parentalmonitor.utils.Redact.token(android.util.Log.getStackTraceString(e))}")
            -1L
        } finally {
            try { cursor.close() } catch (_: Exception) { }
        }
    }

    fun getSmsForNumber(digits: String, limit: Int = 50): NumberHistoryResult<SmsData> {
        val result = numberSearch.search(digits, limit)
        if (result.items.isEmpty()) return result
        val bodies = HashMap<Long, String>()
        var hydrationComplete = false
        try {
            val ids = result.items.map { it.id }
            val cursor = com.redeye.parentalmonitor.utils.ContentQuery.query(
                context.contentResolver,
                Telephony.Sms.CONTENT_URI,
                arrayOf(Telephony.Sms._ID, Telephony.Sms.BODY),
                "${Telephony.Sms._ID} IN (" + ids.joinToString(",") { "?" } + ")",
                ids.map { it.toString() }.toTypedArray(),
                "${Telephony.Sms._ID} ASC",
                ids.size
            )
            if (cursor == null) {
                android.util.Log.w("SmsRepository", "SMS body hydration query returned no cursor")
            } else {
                try {
                    val idIdx = cursor.getColumnIndexOrThrow(Telephony.Sms._ID)
                    val bodyIdx = cursor.getColumnIndexOrThrow(Telephony.Sms.BODY)
                    while (cursor.moveToNext()) {
                        bodies[cursor.getLong(idIdx)] = cursor.getString(bodyIdx) ?: "(empty message)"
                    }
                    hydrationComplete = true
                } finally {
                    try { cursor.close() } catch (_: Exception) { }
                }
            }
        } catch (e: SecurityException) {
            throw e
        } catch (e: Exception) {
            android.util.Log.w("SmsRepository", "SMS body hydration failed: ${com.redeye.parentalmonitor.utils.Redact.token(e.message)}\n${com.redeye.parentalmonitor.utils.Redact.token(android.util.Log.getStackTraceString(e))}")
        }
        return NumberHistoryResult(result.items.map { item ->
            val body = bodies[item.id]
            when {
                body != null -> item.copy(body = body)
                hydrationComplete -> item.copy(body = "(pesan tidak ditemukan)")
                else -> item.copy(body = "(isi pesan gagal dimuat)")
            }
        }, result.truncated)
    }

    fun getRecentSmsSince(sinceMillis: Long, limit: Int = 200): List<SmsData> {
        val safeLimit = limit.coerceIn(1, REPOSITORY_LIMIT_CAP)
        val now = System.currentTimeMillis()
        return querySms(
            selection = "${Telephony.Sms.DATE} >= ? AND ${Telephony.Sms.DATE} <= ?",
            args = arrayOf(sinceMillis.toString(), now.toString()),
            sortOrder = "${Telephony.Sms.DATE} DESC, ${Telephony.Sms._ID} DESC",
            limit = safeLimit
        )
    }

    fun getRecentSmsSinceLight(sinceMillis: Long, limit: Int = 200): List<SmsData> {
        val safeLimit = limit.coerceIn(1, REPOSITORY_LIMIT_CAP)
        val now = System.currentTimeMillis()
        return querySms(
            selection = "${Telephony.Sms.DATE} >= ? AND ${Telephony.Sms.DATE} <= ?",
            args = arrayOf(sinceMillis.toString(), now.toString()),
            sortOrder = "${Telephony.Sms.DATE} DESC, ${Telephony.Sms._ID} DESC",
            limit = safeLimit,
            light = true
        )
    }

    fun countSmsSince(sinceMillis: Long, limit: Int = 200): Int {
        val safeLimit = limit.coerceIn(1, REPOSITORY_LIMIT_CAP)
        val now = System.currentTimeMillis()
        val cursor = com.redeye.parentalmonitor.utils.ContentQuery.query(
            context.contentResolver,
            Telephony.Sms.CONTENT_URI,
            arrayOf(Telephony.Sms._ID),
            "${Telephony.Sms.DATE} >= ? AND ${Telephony.Sms.DATE} <= ?",
            arrayOf(sinceMillis.toString(), now.toString()),
            "${Telephony.Sms.DATE} DESC, ${Telephony.Sms._ID} DESC",
            safeLimit
        )
        return cursor?.use { it.count } ?: 0
    }


    fun getRecentSms(limit: Int = 20): List<SmsData> {
        val safeLimit = limit.coerceIn(1, REPOSITORY_LIMIT_CAP)
        val now = System.currentTimeMillis()
        return querySms(
            selection = "${Telephony.Sms.DATE} <= ?",
            args = arrayOf(now.toString()),
            sortOrder = "${Telephony.Sms.DATE} DESC, ${Telephony.Sms._ID} DESC",
            limit = safeLimit
        )
    }

    private fun querySms(selection: String?, args: Array<String>?, sortOrder: String, limit: Int = Int.MAX_VALUE, strict: Boolean = false, light: Boolean = false): List<SmsData> {
        val result = mutableListOf<SmsData>()
        var iterationError: Exception? = null
        try {
            val cursor = com.redeye.parentalmonitor.utils.ContentQuery.query(context.contentResolver, Telephony.Sms.CONTENT_URI, if (light) lightProjection else projection, selection, args, sortOrder, limit, strict)
            cursor?.use { cursor ->
                val idIndex = cursor.getColumnIndexOrThrow(Telephony.Sms._ID)
                val addressIndex = cursor.getColumnIndexOrThrow(Telephony.Sms.ADDRESS)
                val bodyIndex = cursor.getColumnIndex(Telephony.Sms.BODY)
                val dateIndex = cursor.getColumnIndexOrThrow(Telephony.Sms.DATE)
                val typeIndex = cursor.getColumnIndexOrThrow(Telephony.Sms.TYPE)
                while (true) {
                    val advanced = try {
                        cursor.moveToNext()
                    } catch (e: Exception) {
                        android.util.Log.e("SmsRepository", "Cursor iteration failed mid-scan: ${com.redeye.parentalmonitor.utils.Redact.token(e.message)}\n${com.redeye.parentalmonitor.utils.Redact.token(android.util.Log.getStackTraceString(e))}")
                        iterationError = e
                        break
                    }
                    if (!advanced) break
                    if (result.size >= limit) break
                    try {
                        result.add(readSms(cursor, idIndex, addressIndex, bodyIndex, dateIndex, typeIndex))
                    } catch (e: Exception) {
                        android.util.Log.e("SmsRepository", "Skipping corrupted SMS row: ${com.redeye.parentalmonitor.utils.Redact.token(e.message)}\n${com.redeye.parentalmonitor.utils.Redact.token(android.util.Log.getStackTraceString(e))}")
                    }
                }
            }
        } catch (e: SecurityException) {
            android.util.Log.e("SmsRepository", "SMS permission denied: ${com.redeye.parentalmonitor.utils.Redact.token(e.message)}\n${com.redeye.parentalmonitor.utils.Redact.token(android.util.Log.getStackTraceString(e))}")
            throw e
        } catch (e: Exception) {
            android.util.Log.e("SmsRepository", "Error querying SMS: ${com.redeye.parentalmonitor.utils.Redact.token(e.message)}\n${com.redeye.parentalmonitor.utils.Redact.token(android.util.Log.getStackTraceString(e))}")
            if (strict) throw e
        }
        iterationError?.let { throw it }
        return result
    }

    private fun readSms(
        cursor: Cursor,
        idIndex: Int,
        addressIndex: Int,
        bodyIndex: Int,
        dateIndex: Int,
        typeIndex: Int
    ): SmsData {
        return SmsData(
            id = cursor.getLong(idIndex),
            address = cursor.getString(addressIndex) ?: "Unknown",
            body = if (bodyIndex >= 0) cursor.getString(bodyIndex) ?: "(empty message)" else "",
            date = cursor.getLong(dateIndex),
            type = cursor.getInt(typeIndex)
        )
    }
}

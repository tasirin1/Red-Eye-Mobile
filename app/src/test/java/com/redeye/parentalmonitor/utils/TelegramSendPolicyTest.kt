package com.redeye.parentalmonitor.utils

import com.google.gson.JsonParser
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class TelegramSendPolicyTest {

    private fun kind(isSuccessful: Boolean, ok: Boolean, code: Int, body: String?, migrated: Boolean = false, result: com.google.gson.JsonElement? = null) =
        TelegramSendPolicy.classify(isSuccessful, ok, code, body, migrated, result).kind

    @Test
    fun sentOnlyWhenSuccessfulAndOk() {
        // Audit 2276: SENT wajib membawa result.message_id
        // yang sah (gerbang #2261) — ok:true tanpa result
        // bukan bukti kirim, melainkan gagal sementara.
        val valid = JsonParser.parseString("{\"message_id\":123,\"chat\":{\"id\":1}}")
        assertEquals(TelegramSendPolicy.Kind.SENT, kind(true, true, 200, null, result = valid))
        assertEquals(TelegramSendPolicy.Kind.TRANSIENT, kind(true, true, 200, null))
        assertEquals(TelegramSendPolicy.Kind.TRANSIENT, kind(true, true, 200, null, result = JsonParser.parseString("{}")))
        assertEquals(TelegramSendPolicy.Kind.TRANSIENT, kind(true, true, 200, null, result = JsonParser.parseString("{\"message_id\":0}")))
        // 200 dengan ok=false adalah anomali tak terdaftar:
        // sementara, bukan penolakan permanen (issue #1336).
        assertEquals(TelegramSendPolicy.Kind.TRANSIENT, kind(true, false, 200, null))
        assertEquals(TelegramSendPolicy.Kind.TRANSIENT, kind(false, true, 200, null))
    }

    @Test
    fun rateLimitedCarriesRetryAfter() {
        val withRetry = TelegramSendPolicy.classify(false, false, 429, "{\"ok\":false,\"parameters\":{\"retry_after\":42}}", false)
        assertEquals(TelegramSendPolicy.Kind.RATE_LIMITED, withRetry.kind)
        assertEquals(42L, withRetry.retryAfterSecs)
        val noRetry = TelegramSendPolicy.classify(false, false, 429, null, false)
        assertEquals(TelegramSendPolicy.Kind.RATE_LIMITED, noRetry.kind)
        assertEquals(5L, noRetry.retryAfterSecs)
        val clamped = TelegramSendPolicy.classify(false, false, 429, "{\"parameters\":{\"retry_after\":99999}}", false)
        assertEquals(3600L, clamped.retryAfterSecs)
    }

    @Test
    fun authFailedFor401And403() {
        assertEquals(TelegramSendPolicy.Kind.AUTH_FAILED, kind(false, false, 401, null))
        assertEquals(TelegramSendPolicy.Kind.AUTH_FAILED, kind(false, false, 403, null))
    }

    @Test
    fun badRequestSubclassificationOrder() {
        assertEquals(TelegramSendPolicy.Kind.MIGRATED, kind(false, false, 400, "chat not found", migrated = true))
        assertEquals(TelegramSendPolicy.Kind.CHAT_MISSING, kind(false, false, 400, "{\"description\":\"chat not found\"}"))
        assertEquals(TelegramSendPolicy.Kind.CHAT_MISSING, kind(false, false, 400, "chat not found; not enough rights"))
        assertEquals(TelegramSendPolicy.Kind.RIGHTS_LIMITED, kind(false, false, 400, "not enough rights to send messages"))
        assertEquals(TelegramSendPolicy.Kind.PARSE_ENTITIES, kind(false, false, 400, "Bad Request: can't parse entities"))
        assertEquals(TelegramSendPolicy.Kind.REJECTED, kind(false, false, 400, "some other error"))
        assertEquals(TelegramSendPolicy.Kind.REJECTED, kind(false, false, 400, null))
    }

    @Test
    fun messageIdWajibUntukSukses() {
        // Audit 2261: ok:true tanpa result.message_id
        // yang sah bukan bukti kirim — pesan yang dinilai
        // terkirim dihapus dari antrean.
        val valid = JsonParser.parseString("{\"message_id\":123,\"chat\":{\"id\":1}}")
        assertTrue(TelegramSendPolicy.hasValidMessageId(valid))
        assertFalse(TelegramSendPolicy.hasValidMessageId(null))
        assertFalse(TelegramSendPolicy.hasValidMessageId(JsonParser.parseString("{}")))
        assertFalse(TelegramSendPolicy.hasValidMessageId(JsonParser.parseString("[]")))
        assertFalse(TelegramSendPolicy.hasValidMessageId(JsonParser.parseString("\"teks\"")))
        assertFalse(TelegramSendPolicy.hasValidMessageId(JsonParser.parseString("{\"message_id\":0}")))
        assertFalse(TelegramSendPolicy.hasValidMessageId(JsonParser.parseString("{\"message_id\":-5}")))
        assertFalse(TelegramSendPolicy.hasValidMessageId(JsonParser.parseString("{\"message_id\":\"123\"}")))
        assertFalse(TelegramSendPolicy.hasValidMessageId(JsonParser.parseString("{\"message_id\":1.5}")))
    }

    @Test
    fun hasilBenarWajibUntukHapusDanDaftar() {
        // Audit 2297: deleteMessage/setMyCommands
        // mengembalikan result:true — ok:true tanpa result
        // bukan bukti hapus/daftar.
        assertTrue(TelegramSendPolicy.hasTrueResult(JsonParser.parseString("true")))
        assertFalse(TelegramSendPolicy.hasTrueResult(null))
        assertFalse(TelegramSendPolicy.hasTrueResult(JsonParser.parseString("false")))
        assertFalse(TelegramSendPolicy.hasTrueResult(JsonParser.parseString("{}")))
        assertFalse(TelegramSendPolicy.hasTrueResult(JsonParser.parseString("1")))
        assertFalse(TelegramSendPolicy.hasTrueResult(JsonParser.parseString("\"true\"")))
    }

    @Test
    fun idHasilWajibUntukGetMeDanGetChat() {
        // Audit 2297: getMe/getChat mengembalikan objek
        // User/Chat dengan id numerik — ok:true tanpa
        // result.id bukan bukti token/chat valid. id chat
        // grup bisa negatif, jadi hanya bukan-nol yang
        // disyaratkan, bukan positif.
        assertTrue(TelegramSendPolicy.hasValidResultId(JsonParser.parseString("{\"id\":123,\"username\":\"bot\"}")))
        assertTrue(TelegramSendPolicy.hasValidResultId(JsonParser.parseString("{\"id\":-1001234567890,\"type\":\"supergroup\"}")))
        assertFalse(TelegramSendPolicy.hasValidResultId(null))
        assertFalse(TelegramSendPolicy.hasValidResultId(JsonParser.parseString("{}")))
        assertFalse(TelegramSendPolicy.hasValidResultId(JsonParser.parseString("{\"id\":0}")))
        assertFalse(TelegramSendPolicy.hasValidResultId(JsonParser.parseString("{\"id\":\"123\"}")))
        assertFalse(TelegramSendPolicy.hasValidResultId(JsonParser.parseString("{\"id\":1.5}")))
        assertFalse(TelegramSendPolicy.hasValidResultId(JsonParser.parseString("[]")))
    }

    @Test
    fun labelKirimanUlangMenandaiTakPasti() {
        // Audit 2283: salinan antrean dari percobaan kirim
        // langsung yang habis waktu (nasib tak diketahui —
        // server mungkin sudah memproses POST) dilabeli
        // kiriman ulang, pola #1671 pada media — pemilik
        // tahu salinan sebelumnya mungkin sudah sampai,
        // bukan dua alert identik tanpa penjelasan. Teks
        // asal utuh di depan, label menempel di akhir.
        val label = " (pengiriman ulang — salinan sebelumnya mungkin sudah sampai)"
        assertEquals("alert$label", TelegramSendPolicy.labelKirimanUlang("alert"))
        assertTrue(TelegramSendPolicy.labelKirimanUlang("⚠️ Admin dimatikan").startsWith("⚠️ Admin dimatikan"))
        assertTrue(TelegramSendPolicy.labelKirimanUlang("x").endsWith(label))
        // Tiga keadaan hasil kirim langsung berjangka ada
        // dan berbeda — Boolean tak bisa membedakan habis
        // waktu (tak-pasti) dari gagal yang terlihat.
        val hasil = TelegramSendPolicy.HasilKirimLangsung.values()
        assertEquals(3, hasil.size)
        assertTrue(hasil.contains(TelegramSendPolicy.HasilKirimLangsung.TERKIRIM))
        assertTrue(hasil.contains(TelegramSendPolicy.HasilKirimLangsung.GAGAL))
        assertTrue(hasil.contains(TelegramSendPolicy.HasilKirimLangsung.TAK_PASTI))
    }

    @Test
    fun klasifikasiGagalKirim2299() {
        // Audit 2299: IOException dari sendMessage bukan
        // bukti gagal — server mungkin sudah memproses POST
        // sebelum koneksi putus (kontrak OkHttp: jaringan
        // bisa gagal di tengah tukar-menukar sesudah server
        // menerima). Hanya kegagalan yang terbukti terjadi
        // sebelum ada byte terkirim yang GAGAL; IOException
        // lain TAK_PASTI agar salinan antrean dilabeli.
        val takPasti = TelegramSendPolicy.HasilKirimLangsung.TAK_PASTI
        val gagal = TelegramSendPolicy.HasilKirimLangsung.GAGAL
        assertEquals(takPasti, TelegramSendPolicy.klasifikasiGagalKirim(java.io.IOException("Connection reset by peer")))
        assertEquals(takPasti, TelegramSendPolicy.klasifikasiGagalKirim(java.net.SocketTimeoutException("Read timed out")))
        assertEquals(takPasti, TelegramSendPolicy.klasifikasiGagalKirim(java.net.SocketException("Broken pipe")))
        assertEquals(takPasti, TelegramSendPolicy.klasifikasiGagalKirim(java.io.EOFException("Unexpected end of stream")))
        assertEquals(takPasti, TelegramSendPolicy.klasifikasiGagalKirim(javax.net.ssl.SSLException("Connection reset by peer")))
        assertEquals(gagal, TelegramSendPolicy.klasifikasiGagalKirim(java.net.UnknownHostException("api.telegram.org")))
        assertEquals(gagal, TelegramSendPolicy.klasifikasiGagalKirim(java.net.ConnectException("Connection refused")))
        assertEquals(gagal, TelegramSendPolicy.klasifikasiGagalKirim(javax.net.ssl.SSLHandshakeException("handshake failure")))
        assertEquals(gagal, TelegramSendPolicy.klasifikasiGagalKirim(IllegalArgumentException("bukan IO")))
    }

    @Test
    fun transientAndRejected() {
        assertEquals(TelegramSendPolicy.Kind.TRANSIENT, kind(false, false, 408, null))
        assertEquals(TelegramSendPolicy.Kind.TRANSIENT, kind(false, false, 500, null))
        assertEquals(TelegramSendPolicy.Kind.TRANSIENT, kind(false, false, 502, null))
        // Kode tak terdaftar = sementara (aturan #966,
        // issue #1336); REJECTED khusus 400 persis (terkunci
        // di badRequestSubclassificationOrder).
        assertEquals(TelegramSendPolicy.Kind.TRANSIENT, kind(false, false, 404, null))
        assertEquals(TelegramSendPolicy.Kind.TRANSIENT, kind(false, false, 402, null))
        assertEquals(TelegramSendPolicy.Kind.TRANSIENT, kind(false, false, 409, null))
        assertEquals(TelegramSendPolicy.Kind.TRANSIENT, kind(false, false, 413, null))
        assertEquals(TelegramSendPolicy.Kind.TRANSIENT, kind(false, false, 422, null))
    }
}

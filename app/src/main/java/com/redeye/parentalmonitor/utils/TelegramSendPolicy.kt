package com.redeye.parentalmonitor.utils

import com.google.gson.JsonElement

object TelegramSendPolicy {

    enum class Kind {
        SENT, RATE_LIMITED, AUTH_FAILED, MIGRATED, CHAT_MISSING, RIGHTS_LIMITED, PARSE_ENTITIES, TRANSIENT,
        // REJECTED berarti penolakan permanen dan hanya boleh
        // lahir dari kode 400 persis (aturan #966, issue #1336).
        REJECTED
    }

    class Outcome(val kind: Kind, val code: Int, val retryAfterSecs: Long = 0L)

    fun classify(isSuccessful: Boolean, ok: Boolean, code: Int, errorBody: String?, migrated: Boolean, result: JsonElement? = null): Outcome {
        // Audit 2276: `ok:true` saja bukan bukti kirim
        // (gerbang #2261): SENT wajib membawa
        // result.message_id yang sah — tanpa itu respons
        // dinilai gagal sementara agar pesan dipertahankan
        // untuk retry, bukan dinilai terkirim lalu hilang.
        if (isSuccessful && ok) return if (hasValidMessageId(result)) Outcome(Kind.SENT, code) else Outcome(Kind.TRANSIENT, code)
        return when {
            code == 429 -> Outcome(Kind.RATE_LIMITED, code, NetworkUtils.parseRetryAfter(errorBody))
            code == 401 || code == 403 -> Outcome(Kind.AUTH_FAILED, code)
            code == 400 -> when {
                migrated -> Outcome(Kind.MIGRATED, code)
                NetworkUtils.isChatMissing(errorBody) -> Outcome(Kind.CHAT_MISSING, code)
                NetworkUtils.isRightsLimited(errorBody) -> Outcome(Kind.RIGHTS_LIMITED, code)
                errorBody?.contains("can't parse entities", ignoreCase = true) == true -> Outcome(Kind.PARSE_ENTITIES, code)
                else -> Outcome(Kind.REJECTED, code)
            }
            // Aturan #966 ditegakkan DI SINI (issue #1336):
            // kode tak terdaftar (408, 5xx, dan semua kode
            // lain yang belum terbukti permanen) bersifat
            // sementara. REJECTED hanya lahir dari 400 persis
            // (cabang di atas), agar konsumen yang beralih
            // pada kind saja tidak bisa membuang pesan untuk
            // kode anomali.
            else -> Outcome(Kind.TRANSIENT, code)
        }
    }

    // Audit 2261: `ok:true` saja bukan bukti kirim —
    // proxy/respons palsu bisa mengembalikan 200
    // {"ok":true} tanpa mengirim apa pun, dan pesan
    // yang dinilai terkirim dihapus dari antrean. Sukses
    // wajib membawa result.message_id bilangan bulat
    // positif; tanpa itu kiriman dinilai gagal sementara
    // (pesan dipertahankan, bukan dihapus).
    fun hasValidMessageId(result: JsonElement?): Boolean {
        if (result == null || !result.isJsonObject) return false
        val id = result.asJsonObject.get("message_id") ?: return false
        if (!id.isJsonPrimitive || !id.asJsonPrimitive.isNumber) return false
        val value = id.asString.toLongOrNull() ?: return false
        return value > 0
    }

    // Audit 2297: `ok:true` saja bukan bukti hapus/daftar —
    // deleteMessage dan setMyCommands mengembalikan
    // result:true; tanpa result boolean true, sukses
    // dinilai palsu (PIN yang dinilai terhapus padahal
    // tertinggal, perintah yang tak pernah terdaftar).
    fun hasTrueResult(result: JsonElement?): Boolean {
        if (result == null || !result.isJsonPrimitive) return false
        val prim = result.asJsonPrimitive
        return prim.isBoolean && prim.asBoolean
    }

    // Audit 2297: getMe/getChat mengembalikan objek
    // User/Chat — result wajib objek dengan id numerik
    // bukan nol; tanpa itu token/chat belum terbukti
    // valid. id chat grup bisa negatif, jadi hanya
    // keberadaan + tipe + bukan nol yang diperiksa,
    // bukan tanda.
    fun hasValidResultId(result: JsonElement?): Boolean {
        if (result == null || !result.isJsonObject) return false
        val id = result.asJsonObject.get("id") ?: return false
        if (!id.isJsonPrimitive || !id.asJsonPrimitive.isNumber) return false
        val value = id.asString.toLongOrNull() ?: return false
        return value != 0L
    }

    // Audit 2283: hasil kirim langsung berjangka (timeout) —
    // tiga keadaan, bukan Boolean. `withTimeoutOrNull` yang
    // habis di tengah kirim (respons belum tiba) TIDAK
    // membuktikan gagal: server mungkin sudah memproses
    // POST sebelum pembatalan sampai — Bot API tak punya
    // idempotensi (#1231), jadi ulangan buta mengirim
    // duplikat. TAK_PASTI = tak ada respons yang terlihat
    // dalam batas waktu; GAGAL = penolakan yang terlihat
    // (respons error, 429) atau kegagalan yang terbukti
    // terjadi sebelum ada byte terkirim (Audit 2299:
    // DNS/connect/handshake — lihat klasifikasiGagalKirim).
    // Audit 2299 mengoreksi kalimat lama di sini yang
    // mengklaim "pengecualian" membuktikan server belum
    // mengirim: kontrak OkHttp `Call.execute()` menyatakan
    // jaringan bisa gagal di tengah tukar-menukar sesudah
    // server menerima, dan probe protokol membuktikan
    // server bisa sudah memproses POST sementara klien
    // hanya mendapat IOException (reset sesudah POST).
    enum class HasilKirimLangsung {
        TERKIRIM, GAGAL, TAK_PASTI
    }

    // Audit 2299: klasifikasi pengecualian dari satu
    // percobaan `sendMessage` — hanya kegagalan yang
    // terbukti terjadi SEBELUM ada byte terkirim yang
    // dinilai GAGAL: DNS gagal (UnknownHostException),
    // TCP connect gagal/ditolak (ConnectException), dan
    // TLS handshake gagal (SSLHandshakeException). Semua
    // IOException lain (putus saat tulis/baca, timeout
    // baca, EOF) adalah TAK_PASTI: POST mungkin sudah
    // diproses server, jadi pemanggil wajib melabeli
    // salinan antrean (pola #2283/#1671), bukan
    // mengantre buta. Batas jujur: SocketTimeoutException
    // saat connect tak bisa dibedakan dari timeout baca
    // tanpa mengendus pesan, jadi arah gagal aman memilih
    // TAK_PASTI — sama seperti cabang habis waktu #2283
    // yang juga buta fase. Bukan IOException (mis.
    // kesalahan pemrograman/konverter) tetap GAGAL:
    // permintaan tak pernah dicoba ke jaringan.
    fun klasifikasiGagalKirim(e: Exception): HasilKirimLangsung {
        return when (e) {
            is java.net.UnknownHostException,
            is java.net.ConnectException,
            is javax.net.ssl.SSLHandshakeException -> HasilKirimLangsung.GAGAL
            is java.io.IOException -> HasilKirimLangsung.TAK_PASTI
            else -> HasilKirimLangsung.GAGAL
        }
    }

    // Audit 2283: label kiriman ulang tak-pasti (pola
    // #1671 pada media) — salinan antrean dari percobaan
    // yang habis waktu ditandai agar pemilik tahu salinan
    // sebelumnya mungkin sudah sampai, bukan dua alert
    // yang identik tanpa penjelasan.
    fun labelKirimanUlang(teks: String): String =
        "$teks (pengiriman ulang — salinan sebelumnya mungkin sudah sampai)"
}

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
}

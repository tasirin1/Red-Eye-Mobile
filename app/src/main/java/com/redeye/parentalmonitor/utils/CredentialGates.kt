package com.redeye.parentalmonitor.utils

// Keputusan gerbang kredensial PreferencesManager yang
// diekstrak ke fungsi murni agar terkunci uji JVM tanpa
// Robolectric (issue #2311, pola RestoreRules #2304 dan
// UpgradeMerge #2253). Nol perubahan perilaku: badan
// fungsi persis kondisi yang dulu tertulis sebaris.
object CredentialGates {

    // Gerbang volatile saveRestoreConfirmed (issue
    // #2291): JSON restore adalah kredensial lengkap —
    // jangan tulis selama penyimpanan belum terenkripsi.
    fun bolehSimpanRestoreConfirmed(storageEncrypted: Boolean): Boolean = storageEncrypted

    // Rencana reset turunan kredensial di
    // putCredentialState: ganti token ATAU chat mereset
    // turunan (hash perintah, kode pairing, penanda
    // sinkron, owner); username bot hanya dikosongkan
    // bila token berubah (issue #2305) — ganti chat saja
    // memakai bot yang sama, username-nya tetap sah.
    data class RencanaReset(val resetTurunan: Boolean, val kosongkanUsername: Boolean)

    fun rencanaReset(tokenChanged: Boolean, chatChanged: Boolean): RencanaReset =
        RencanaReset(
            resetTurunan = tokenChanged || chatChanged,
            kosongkanUsername = tokenChanged
        )
}

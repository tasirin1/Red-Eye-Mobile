package com.redeye.parentalmonitor.utils

object OwnerAccess {
    fun isOwner(senderId: String, chatId: String, ownerId: Long, accessPinActive: Boolean): Boolean {
        if (senderId.isEmpty()) return false
        if (!accessPinActive) {
            if (senderId == chatId) return true
            return ownerId != 0L && senderId == ownerId.toString()
        }
        return ownerId != 0L && senderId == ownerId.toString()
    }

    // Audit 2279: gerbang pra-login tanpa cache kredensial — komponen tanpa
    // cache (ShutdownReceiver, seperti ownerLoginPending di worker #675 dan
    // sendAlert A11yMonitor #2271) hanya bisa membaca prefs: PIN aktif tanpa
    // owner berarti owner belum /login. Logika murni yang sama dengan cabang
    // prefs di awaitingLogin(); diuji di OwnerAccessTest.
    fun awaitingLoginNoCache(prefsOwnerId: Long, prefsPinActive: Boolean): Boolean {
        return prefsOwnerId == 0L && prefsPinActive
    }

    // Audit 2244: gerbang kirim pra-login, fail-closed.
    // Getter prefs menelan gagal baca dan mengembalikan
    // default (owner 0, PIN ""), sehingga gerbang berbasis
    // nilai mentah membaca "tak ada PIN" dan meloloskan
    // kiriman. Cache kredensial hanya diperbarui dari baca
    // yang stabil (refreshCreds), sama seperti gerbang
    // perintah isOwner — bila cache masih mengingat PIN
    // aktif tanpa owner, kiriman tetap terkunci walau prefs
    // gagal dibaca (nilai prefs terbaca default saat itu).
    fun awaitingLogin(cachedPinActive: Boolean, cachedOwnerId: Long, prefsOwnerId: Long, prefsPinActive: Boolean): Boolean {
        if (cachedPinActive && cachedOwnerId == 0L) return true
        return prefsOwnerId == 0L && prefsPinActive
    }
}

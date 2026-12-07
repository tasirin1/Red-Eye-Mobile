package com.redeye.parentalmonitor.utils

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class OwnerAccessTest {
    @Test
    fun requiresOwnerIdWhenPinIsActive() {
        assertTrue(OwnerAccess.isOwner("10", "10", 10L, true))
        assertFalse(OwnerAccess.isOwner("20", "20", 10L, true))
        assertFalse(OwnerAccess.isOwner("20", "10", 10L, true))
    }

    @Test
    fun blocksChatFallbackWhilePinIsActive() {
        assertFalse(OwnerAccess.isOwner("10", "10", 0L, true))
        assertFalse(OwnerAccess.isOwner("20", "10", 0L, true))
    }

    @Test
    fun allowsChatFallbackWithoutPin() {
        assertTrue(OwnerAccess.isOwner("10", "10", 0L, false))
        assertTrue(OwnerAccess.isOwner("20", "20", 10L, false))
        assertFalse(OwnerAccess.isOwner("20", "10", 0L, false))
        assertFalse(OwnerAccess.isOwner("", "", 0L, false))
    }

    @Test
    fun awaitingLoginTerkunciBilaCacheMengingatLogout() {
        // Audit 2244: sesudah logout (PIN aktif, owner 0),
        // bila baca prefs gagal dan mengembalikan default
        // (owner 0, PIN "") — gerbang lama meloloskan
        // (false); cache yang mengingat keadaan logout
        // tetap mengunci (true).
        assertTrue(OwnerAccess.awaitingLogin(true, 0L, 0L, false))
        // Cache dingin + prefs default (pemasangan baru,
        // belum ada PIN): perilaku lama dipertahankan —
        // tak ada yang bisa dikunci.
        assertFalse(OwnerAccess.awaitingLogin(false, 0L, 0L, false))
    }

    @Test
    fun awaitingLoginIkutPrefsBilaCacheSehat() {
        // PIN aktif, belum login, cache sehat: terkunci.
        assertTrue(OwnerAccess.awaitingLogin(true, 0L, 0L, true))
        // Owner sudah login (cache maupun prefs): terbuka.
        assertFalse(OwnerAccess.awaitingLogin(true, 10L, 10L, true))
        assertFalse(OwnerAccess.awaitingLogin(false, 10L, 10L, true))
        // Tanpa PIN sama sekali: terbuka (bukan pra-login).
        assertFalse(OwnerAccess.awaitingLogin(false, 0L, 0L, false))
    }

    @Test
    fun awaitingLoginNoCacheTerkunciBilaPinAktifTanpaOwner() {
        // Audit 2279: sesudah /logout (PIN aktif, owner 0) —
        // gerbang ShutdownReceiver menahan alert perangkat-mati.
        assertTrue(OwnerAccess.awaitingLoginNoCache(0L, true))
    }

    @Test
    fun awaitingLoginNoCacheLolosBilaSudahLoginAtauTanpaPin() {
        // Owner sudah login: terbuka.
        assertFalse(OwnerAccess.awaitingLoginNoCache(10L, true))
        // Tanpa PIN sama sekali (pemasangan baru): terbuka,
        // bukan pra-login.
        assertFalse(OwnerAccess.awaitingLoginNoCache(0L, false))
        assertFalse(OwnerAccess.awaitingLoginNoCache(10L, false))
    }
}

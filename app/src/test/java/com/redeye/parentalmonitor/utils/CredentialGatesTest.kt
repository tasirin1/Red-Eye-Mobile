package com.redeye.parentalmonitor.utils

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class CredentialGatesTest {

    @Test
    fun restoreConfirmedHanyaSaatTerenkripsi() {
        // #2291: selama volatile (belum terenkripsi)
        // catatan restore tak boleh ditulis.
        assertFalse(CredentialGates.bolehSimpanRestoreConfirmed(false))
        assertTrue(CredentialGates.bolehSimpanRestoreConfirmed(true))
    }

    @Test
    fun rencanaResetTurunanDanUsername() {
        // Tak ada perubahan: tak ada reset.
        assertEquals(
            CredentialGates.RencanaReset(resetTurunan = false, kosongkanUsername = false),
            CredentialGates.rencanaReset(tokenChanged = false, chatChanged = false)
        )
        // Ganti chat saja: turunan direset, username bot
        // tetap sah (bot yang sama, #2305).
        assertEquals(
            CredentialGates.RencanaReset(resetTurunan = true, kosongkanUsername = false),
            CredentialGates.rencanaReset(tokenChanged = false, chatChanged = true)
        )
        // Ganti token: turunan direset + username lama
        // dikosongkan.
        assertEquals(
            CredentialGates.RencanaReset(resetTurunan = true, kosongkanUsername = true),
            CredentialGates.rencanaReset(tokenChanged = true, chatChanged = false)
        )
        assertEquals(
            CredentialGates.RencanaReset(resetTurunan = true, kosongkanUsername = true),
            CredentialGates.rencanaReset(tokenChanged = true, chatChanged = true)
        )
    }
}

package com.redeye.parentalmonitor.utils

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

// Issue #2311: aturan gabung upgrade #2253 dikunci uji —
// logika murni dari PreferencesManager.attemptUpgradeToPersistent():
// penghapusan volatile yang tercatat tak boleh membangkitkan
// rahasia dari store persisten lama, dan tulis ulang sesudah
// hapus membatalkan penghapusan itu.
class UpgradeMergeTest {

    @Test
    fun kunciStoreLamaSelamatBilaTakDisentuh() {
        val gabungan = UpgradeMerge.merge(
            mapOf("token" to "lama", "pin" to "1234"),
            emptyMap(),
            emptySet()
        )
        assertEquals("lama", gabungan["token"])
        assertEquals("1234", gabungan["pin"])
    }

    @Test
    fun jepretanKiniMenangPerKunci() {
        val gabungan = UpgradeMerge.merge(
            mapOf("token" to "lama", "pin" to "1234"),
            mapOf("token" to "baru"),
            emptySet()
        )
        assertEquals("baru", gabungan["token"])
        assertEquals("1234", gabungan["pin"])
    }

    @Test
    fun kunciDihapusVolatileDibuangDariGabungan() {
        val gabungan = UpgradeMerge.merge(
            mapOf("rahasia_restore" to "abc", "token" to "lama"),
            emptyMap(),
            setOf("rahasia_restore")
        )
        assertFalse(gabungan.containsKey("rahasia_restore"))
        assertEquals("lama", gabungan["token"])
    }

    @Test
    fun tulisUlangSesudahHapusMembatalkanPenghapusan() {
        val gabungan = UpgradeMerge.merge(
            mapOf("rahasia_restore" to "lama"),
            mapOf("rahasia_restore" to "baru"),
            setOf("rahasia_restore")
        )
        assertEquals("baru", gabungan["rahasia_restore"])
    }

    @Test
    fun hapusKunciYangTakPernahAdaTidakMengubah() {
        val gabungan = UpgradeMerge.merge(
            mapOf("token" to "lama"),
            emptyMap(),
            setOf("tidak_ada")
        )
        assertEquals(mapOf("token" to "lama"), gabungan)
    }

    @Test
    fun gabungKosongMenghasilkanKosong() {
        assertTrue(UpgradeMerge.merge(emptyMap(), emptyMap(), emptySet()).isEmpty())
    }
}

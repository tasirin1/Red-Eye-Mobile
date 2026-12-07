package com.redeye.parentalmonitor.utils

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class AccessPinTest {
    @Test
    fun validatesLengthAndDigits() {
        assertTrue(AccessPin.isValid("123456"))
        assertTrue(AccessPin.isValid(" 123456789012 "))
        assertFalse(AccessPin.isValid("12345"))
        assertFalse(AccessPin.isValid("1234567890123"))
        assertFalse(AccessPin.isValid("12345a"))
        assertFalse(AccessPin.isValid(""))
    }

    @Test
    fun matchesOnlyExactPins() {
        assertTrue(AccessPin.verify("123456", "123456"))
        assertTrue(AccessPin.verify(" 123456 ", "123456"))
        assertFalse(AccessPin.verify("123456", "123457"))
        assertFalse(AccessPin.verify("123456", "12345"))
        assertFalse(AccessPin.verify("", ""))
        assertFalse(AccessPin.verify("123456", ""))
        // #645: PIN warisan di luar format masa kini tetap terverifikasi bila
        // persis sama — syarat format hanya untuk pembuatan PIN (isValid),
        // bukan untuk perbandingan; sebelumnya pemilik sah terkunci permanen
        // dan ikut mengunci gerbang restore bersama.
        assertTrue(AccessPin.verify("12345", "12345"))
        assertTrue(AccessPin.verify("1234567890123", "1234567890123"))
    }

    @Test
    fun hashMemverifikasiPinBenarDanMenolakYangSalah() {
        val hashed = AccessPin.hash("123456")
        assertTrue(hashed.isNotEmpty())
        assertTrue(AccessPin.isHashed(hashed))
        assertTrue(AccessPin.verify(hashed, "123456"))
        assertTrue(AccessPin.verify(hashed, " 123456 "))
        assertFalse(AccessPin.verify(hashed, "123457"))
        assertFalse(AccessPin.verify(hashed, ""))
        assertFalse(AccessPin.verify("", "123456"))
    }

    @Test
    fun pinSamaTidakDianggapBerubah() {
        // Audit 2265: banding string plaintext lawan hash tak
        // pernah sama, jadi simpan ulang PIN yang sama selalu
        // dianggap berubah — isChanged harus memakai verify.
        val hashed = AccessPin.hash("123456")
        assertFalse(AccessPin.isChanged(hashed, "123456"))
        assertFalse(AccessPin.isChanged(hashed, " 123456 "))
        assertTrue(AccessPin.isChanged(hashed, "123457"))
        assertFalse(AccessPin.isChanged("123456", "123456"))
        assertTrue(AccessPin.isChanged("123456", "123457"))
        assertFalse(AccessPin.isChanged("", ""))
        assertTrue(AccessPin.isChanged("", "123456"))
        assertTrue(AccessPin.isChanged(hashed, ""))
        // Hash yang sama persis (mis. dari cadangan) bukan perubahan.
        assertFalse(AccessPin.isChanged(hashed, hashed))
    }

    @Test
    fun hashBerbedaTiapPanggilanKarenaSaltAcak() {
        val a = AccessPin.hash("123456")
        val b = AccessPin.hash("123456")
        assertTrue(a != b)
        assertTrue(AccessPin.verify(a, "123456"))
        assertTrue(AccessPin.verify(b, "123456"))
    }

    @Test
    fun hashRusakDitolakBukanDiterima() {
        // Salt bukan hex, hash terlalu pendek, iterasi bukan angka,
        // segmen kurang — semuanya bukan hash yang sah.
        assertFalse(AccessPin.isHashed("pbkdf2\$100000\$zz" + "00".repeat(15) + "\$" + "00".repeat(32)))
        assertFalse(AccessPin.isHashed("pbkdf2\$100000\$" + "00".repeat(16) + "\$" + "00".repeat(31)))
        assertFalse(AccessPin.isHashed("pbkdf2\$abc\$" + "00".repeat(16) + "\$" + "00".repeat(32)))
        assertFalse(AccessPin.isHashed("pbkdf2\$100000\$" + "00".repeat(16)))
        assertFalse(AccessPin.isHashed("123456"))
        // Format sah tetapi hash nol: derivasi tak cocok.
        val nol = "pbkdf2\$100000\$" + "00".repeat(16) + "\$" + "00".repeat(32)
        assertTrue(AccessPin.isHashed(nol))
        assertFalse(AccessPin.verify(nol, "123456"))
    }

    @Test
    fun forStorageMenghashPlaintextDanMeneruskanHash() {
        assertEquals("", AccessPin.forStorage(""))
        val hashed = AccessPin.hash("123456")
        assertEquals(hashed, AccessPin.forStorage(hashed))
        val stored = AccessPin.forStorage("123456")
        assertTrue(AccessPin.isHashed(stored))
        assertTrue(AccessPin.verify(stored, "123456"))
        assertFalse(AccessPin.verify(stored, "123457"))
    }
}

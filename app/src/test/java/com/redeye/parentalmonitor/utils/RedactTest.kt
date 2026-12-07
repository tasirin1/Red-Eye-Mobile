package com.redeye.parentalmonitor.utils

import org.junit.Assert.assertEquals
import org.junit.Test

class RedactTest {

    @Test
    fun nilaiKosongJadiTeksKosong() {
        assertEquals("", Redact.token(null))
        assertEquals("", Redact.token(""))
    }

    @Test
    fun rahasiaPanjangDigantiMentah() {
        assertEquals("chat *** ok", Redact.token("chat 1234567890 ok", "1234567890"))
        assertEquals("halo", Redact.token("halo", "9999999999"))
    }

    @Test
    fun rahasiaAngkaPendekDibatasiDigit() {
        assertEquals("telp *** ok", Redact.token("telp 5551234 ok", "5551234"))
        assertEquals("x65551234y", Redact.token("x65551234y", "5551234"))
    }

    @Test
    fun tokenTerencodeDanTerbelahBarisDitopeng() {
        // #707: fallback mengenal %3A dan token yang terbelah baris.
        val tok = "123456789:" + "A".repeat(40)
        assertEquals("url *** ok", Redact.token("url " + tok.replace(":", "%3A") + " ok"))
        val split = tok.substring(0, 20) + "\n" + tok.substring(20)
        assertEquals("***", Redact.token(split))
        assertEquals("baris satu\nbaris dua", Redact.token("baris satu\nbaris dua"))
    }

    @Test
    fun sisa707TokenKeduaEncodeKecilDanBelahDiTitikDua() {
        // #724: token terbelah kedua tetap ditopeng walau token utuh
        // pertama sudah kena penggantian langsung.
        val tok = "123456789:" + "A".repeat(40)
        val split = tok.substring(0, 20) + "\n" + tok.substring(20)
        val both = Redact.token("url $tok ok\n$split")
        assertEquals(false, both.contains("A".repeat(10)))
        assertEquals(2, both.split("***").size - 1)
        // %3a huruf kecil.
        assertEquals("url *** ok", Redact.token("url " + tok.replace(":", "%3a") + " ok"))
        // Terbelah tepat di pemisah ':' (kedua sisi).
        assertEquals("***", Redact.token("123456789:\n" + "A".repeat(40)))
        assertEquals("***", Redact.token("123456789\n:" + "A".repeat(40)))
        // Teks jinak berakhiran ':' tidak berubah.
        assertEquals("Error:\nlihat bawah", Redact.token("Error:\nlihat bawah"))
    }

    @Test
    fun rahasiaBukanAngkaDigantiMentah() {
        assertEquals("***", Redact.token("a:b", "a:b"))
    }

    @Test
    fun chatIdCadanganHanyaTanpaRahasia() {
        // #1190: dengan rahasia eksplisit, deret digit sah
        // (epoch detik) tidak ikut tertutup.
        assertEquals("epoch 1730000000 ok", Redact.token("epoch 1730000000 ok", "tokenrahasia123"))
    }

    @Test
    fun chatIdCadanganDitopeng() {
        // #1176: tanpa rahasia eksplisit, bentuk chat ID tetap
        // tertutup; deret 11+ digit (epoch milidetik) dibiarkan.
        assertEquals("ke *** gagal", Redact.token("ke 123456789 gagal"))
        assertEquals("grup *** ok", Redact.token("grup -1001234567890 ok"))
        assertEquals("grup *** ok", Redact.token("grup -100123456789 ok"))
        assertEquals("ts 1730000000000 ok", Redact.token("ts 1730000000000 ok"))
        assertEquals("kode 12345678 ok", Redact.token("kode 12345678 ok"))
    }

    @Test
    fun tokenTelegramTertangkapPolaCadangan() {
        val token = "12345:" + "A".repeat(35)
        assertEquals("x *** y", Redact.token("x $token y"))
    }

    @Test
    fun jejakPengecualianBertokenDitopeng() {
        // #2285: baris pertama jejak pengecualian adalah
        // e.toString() — pesan mentah — jadi Redact.token
        // harus menutup token di dalam teks jejak, bukan
        // hanya di e.message.
        val tok = "123456789:" + "A".repeat(40)
        val jejak = "java.lang.RuntimeException: https://api.telegram.org/bot$tok/sendMessage\n\tat com.example.Foo.bar(Foo.java:10)"
        val hasil = Redact.token(jejak, tok)
        assertEquals(false, hasil.contains("A".repeat(10)))
        assertEquals(true, hasil.contains("***"))
        assertEquals(true, hasil.contains("at com.example.Foo.bar"))
    }
}

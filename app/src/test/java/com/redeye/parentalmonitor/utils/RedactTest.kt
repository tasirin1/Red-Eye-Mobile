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
    fun tokenTerbelahBarisPlusIndentasiDitopeng() {
        // #2329: belahan newline+spasi/tab (log ter-wrap)
        // dulu lolos utuh.
        val tok = "123456789:" + "A".repeat(40)
        val potong = tok.substring(0, 20)
        val sisa = tok.substring(20)
        assertEquals("***", Redact.token(potong + "\n " + sisa))
        assertEquals("***", Redact.token(potong + " \n" + sisa))
        assertEquals("***", Redact.token(potong + "\t\n\t" + sisa))
        assertEquals("***", Redact.token(potong + "\r\n " + sisa))
        assertEquals("***", Redact.token("123456789:\n " + "A".repeat(40)))
        // Teks jinak berindentasi tak berubah.
        assertEquals("halo\n dunia biasa", Redact.token("halo\n dunia biasa"))
    }

    @Test
    fun prosaPanjangSesudahKepalaDigitUtuh() {
        // #2352: plafon kerja lintasan belah-spasi —
        // prosa panjang sesudah "12345:" bukan token dan
        // harus kembali utuh.
        val prosa = "12345: " + "kata biasa berulang ".repeat(500)
        assertEquals(prosa, Redact.token(prosa))
        // Token terbelah sungguhan di awal tetap tertutup.
        val tok = "123456789: " + "A".repeat(20) + " " + "B".repeat(20)
        assertEquals("***", Redact.token(tok))
    }

    @Test
    fun tokenTerbelahSpasiAtauTabDitopeng() {
        // #2289: token terbelah SATU spasi/tab lolos kedua lintasan
        // #724 (LINE_SPLIT hanya baris-baru, TOKEN_FALLBACK
        // menuntut 35+ aksara berkesinambungan).
        val ekor = "A".repeat(40)
        assertEquals("url ***", Redact.token("url 123456789:\t$ekor"))
        assertEquals("url ***", Redact.token("url 123456789: $ekor"))
        assertEquals("url *** ok", Redact.token("url 123456789:\t$ekor ok"))
        // Belah di tengah ekor.
        assertEquals("url *** ok", Redact.token("url 123456789:" + ekor.substring(0, 20) + "\t" + ekor.substring(20) + " ok"))
        assertEquals("url ***", Redact.token("url 123456789:" + ekor.substring(0, 20) + " " + ekor.substring(20)))
        // Belah tepat sebelum ':' dan di kepala digit.
        assertEquals("url *** ok", Redact.token("url 123456789 :$ekor ok"))
        assertEquals("url ***", Redact.token("url 12345 6789:$ekor"))
        // Bentuk ter-encode + tab.
        assertEquals("url ***", Redact.token("url 123456789%3A\t$ekor"))
        // Dengan rahasia lain, kepala ikut tertutup (fallback
        // chat-ID mati, jadi tanpa perbaikan ini kepala tampil).
        assertEquals("url ***", Redact.token("url 123456789:\t$ekor", "rahasialain123"))
        // Teks jinak sesudah ':' tetap utuh — kalimat panjang
        // yang dirampatkan mencapai 35 aksara sengaja dibiarkan.
        assertEquals(
            "Error 12345: please see the documentation for more information today",
            Redact.token("Error 12345: please see the documentation for more information today")
        )
        assertEquals("url 123456789: ABC ok", Redact.token("url 123456789: ABC ok", "rahasialain123"))
    }

    @Test
    fun tokenTerbelahDuaKaliDitopeng() {
        // #2302: residu #2289 — belahan 2x spasi/tab (3 segmen).
        val seg = "A".repeat(15)
        assertEquals("url ***", Redact.token("url 123456789:$seg $seg $seg"))
        assertEquals("url ***", Redact.token("url 123456789:$seg\t$seg\t$seg"))
        assertEquals("url *** ok", Redact.token("url 123456789:$seg $seg $seg ok"))
        // Bentuk ter-encode + belah 2x (3 segmen agar rapat mencapai 35 aksara).
        assertEquals("url ***", Redact.token("url 123456789%3A\t$seg $seg $seg"))
        // Teks jinak tetap utuh.
        assertEquals(
            "Error 12345: please see the documentation for more information today",
            Redact.token("Error 12345: please see the documentation for more information today")
        )
        assertEquals("url 123456789: ABC ok", Redact.token("url 123456789: ABC ok", "rahasialain123"))
    }

    @Test
    fun tokenTerbelahTigaKaliDitopeng() {
        // #2306: belahan 3x spasi/tab (4 segmen) — ekor standar
        // 35 aksara lolos UTUH sebelum perbaikan ini.
        // Nilai token di bawah adalah KONTROL UJI SINTETIS
        // (bukan kredensial) dan ditandai penanda contoh
        // terdokumentasi gerbang (CONTOH-TOKEN-MULAI/SELESAI,
        // issue #1530) agar pemindai token tak menuduhnya token asli.
        // CONTOH-TOKEN-MULAI
        assertEquals("url ***", Redact.token("url 123456:AbC-DEF123 4ghIkl-zyx 57W2v1u123 ew112"))
        // Ekor panjang 60 aksara belah 3x ikut tertutup penuh
        // (segmen lanjutan mirip-token), bukan bocor sebagian.
        val seg = "A".repeat(15)
        assertEquals("url ***", Redact.token("url 123456789:$seg $seg $seg $seg"))
        assertEquals("url ***", Redact.token("url 123456789:$seg\t$seg\t$seg\t$seg"))
        // Bentuk ter-encode + tab sesudah pemisah.
        assertEquals("url ***", Redact.token("url 123456789%3A\t$seg $seg $seg $seg"))
        assertEquals("url ***", Redact.token("url 123456:\tAbC-DEF123 4ghIkl-zyx 57W2v1u123 ew112"))
        // Kata biasa sesudah token tetap utuh.
        assertEquals("url *** ok", Redact.token("url 123456789:$seg $seg $seg $seg ok"))
        assertEquals("url *** Hello", Redact.token("url 123456:AbC-DEF123 4ghIkl-zyx 57W2v1u123 ew112 Hello"))
        // Prosa "digits:" di depan tak boleh menelan token berikut.
        assertEquals(
            "Error 12345: request failed for bot ***",
            Redact.token("Error 12345: request failed for bot 123456:AbC-DEF123 4ghIkl-zyx 57W2v1u123 ew112")
        )
        // CONTOH-TOKEN-SELESAI
        // Kalimat jinak berbelah banyak tetap utuh.
        assertEquals(
            "Error 12345: Jakarta Bandung Surabaya Medan Semarang Yogyakarta Denpasar Makassar",
            Redact.token("Error 12345: Jakarta Bandung Surabaya Medan Semarang Yogyakarta Denpasar Makassar")
        )
        assertEquals(
            "12345: satu dua tiga empat lima enam tujuh delapan sembilan sepuluh",
            Redact.token("12345: satu dua tiga empat lima enam tujuh delapan sembilan sepuluh")
        )
        assertEquals(
            "12345: 1234 5678 9012 3456 7890 1234 5678 9012 3456",
            Redact.token("12345: 1234 5678 9012 3456 7890 1234 5678 9012 3456")
        )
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
    fun pinPlaintextBerlabelDitopengWalauRahasiaBerupaHash() {
        // #2287: accessPin tersimpan berupa hash PBKDF2 sejak
        // #2248 — replace literal tak pernah cocok dengan PIN
        // plaintext, jadi PIN berlabel ditopeng lewat bentuknya
        // (samarkanPinBerlabel di Redact.token).
        val hashPin = "pbkdf2\$100000\$" + "ab".repeat(16) + "\$" + "cd".repeat(32)
        // Bentuk gema paling nyata: JSON restore dari cadangan
        // lama membawa PIN plaintext (SettingsBackup menerima
        // isValid selain isHashed).
        assertEquals("{\"accessPin\":\"***\"}", Redact.token("{\"accessPin\":\"123456\"}", hashPin))
        assertEquals("{\"accessPin\": \"***\"}", Redact.token("{\"accessPin\": \"123456\"}", hashPin))
        assertEquals("PIN *** salah", Redact.token("PIN 123456 salah", hashPin))
        // Tanpa rahasia apa pun, label yang sama tetap ditopeng.
        assertEquals("PIN *** salah", Redact.token("PIN 123456 salah"))
        // PIN terbelah baris: baru utuh sesudah penyatuan.
        assertEquals("err: PIN ***", Redact.token("err: PIN 123\n456", hashPin))
        // Hash literal sendiri tetap tertutup seperti dulu.
        assertEquals("{\"accessPin\":\"***\"}", Redact.token("{\"accessPin\":\"$hashPin\"}", hashPin))
    }

    @Test
    fun pinBerlabelBatasDanBukanLabelTetapUtuh() {
        // #2287: hanya label PIN + deret 6-12 digit yang
        // ditopeng; deret tanpa label (doktrin #1190) dan kata
        // yang mengandung "pin" tetap utuh untuk diagnosis.
        val hashPin = "pbkdf2\$100000\$" + "ab".repeat(16) + "\$" + "cd".repeat(32)
        assertEquals("epoch 1730000000 ok", Redact.token("epoch 1730000000 ok", hashPin))
        assertEquals("kode 12345678 ok", Redact.token("kode 12345678 ok", hashPin))
        assertEquals("mapping 123456 ok", Redact.token("mapping 123456 ok", hashPin))
        assertEquals("PIN salah 3 kali", Redact.token("PIN salah 3 kali", hashPin))
        assertEquals("PIN 12345 ok", Redact.token("PIN 12345 ok", hashPin))
        assertEquals("PIN 1234567890123 ok", Redact.token("PIN 1234567890123 ok", hashPin))
        assertEquals("{\"pinDropped\":false}", Redact.token("{\"pinDropped\":false}", hashPin))
        assertEquals("AccessPin.verify ok", Redact.token("AccessPin.verify ok", hashPin))
    }

    @Test
    fun pinBerlabelPemisahLebarDanPinCodeDitopeng() {
        // #2391: pemisah label-digit >4 aksara (JSON
        // pretty-print) dan bentuk "pin code" dulu lolos
        // utuh; deret tak berlabel/epoch dan deret di luar
        // 6-12 digit tetap utuh (doktrin #1190).
        val hashPin = "pbkdf2\$100000\$" + "ab".repeat(16) + "\$" + "cd".repeat(32)
        assertEquals("{\"accessPin\":\n  \"***\"}", Redact.token("{\"accessPin\":\n  \"123456\"}", hashPin))
        assertEquals("{\"accessPin\" :\n        \"***\"}", Redact.token("{\"accessPin\" :\n        \"123456\"}", hashPin))
        assertEquals("pin code ***", Redact.token("pin code 123456", hashPin))
        assertEquals("PIN code: ***", Redact.token("PIN code: 123456", hashPin))
        assertEquals("pincode ***", Redact.token("pincode 123456", hashPin))
        assertEquals("access pin ***", Redact.token("access pin 123456", hashPin))
        assertEquals("epoch 1730000000 ok", Redact.token("epoch 1730000000 ok", hashPin))
        assertEquals("pin code 12345", Redact.token("pin code 12345", hashPin))
        assertEquals("pin code 1234567890123", Redact.token("pin code 1234567890123", hashPin))
        assertEquals("PIN salah 3 kali", Redact.token("PIN salah 3 kali", hashPin))
    }

    @Test
    fun chatIdCadanganAktifBilaSemuaRahasiaKosong() {
        // #2288: CrashReporter selalu menyerahkan array 7 elemen;
        // bila belum terkonfigurasi semuanya "" — array tak kosong
        // tapi isinya kosong, jadi fallback chat-ID harus aktif.
        assertEquals("ke *** gagal", Redact.token("ke 123456789 gagal", "", "", "", "", "", "", ""))
        assertEquals("grup *** ok", Redact.token("grup -1001234567890 ok", "", ""))
        // Jalur ber-':' (fallback diterapkan paling akhir).
        assertEquals("err: ke *** gagal", Redact.token("err: ke 123456789 gagal", "", ""))
        // Satu rahasia nyata tetap mematikan fallback (doktrin #1190).
        assertEquals("epoch 1730000000 ok", Redact.token("epoch 1730000000 ok", "tokenrahasia123", ""))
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

package com.redeye.parentalmonitor.utils

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class NotificationPrivacyTest {
    @Test
    fun detectsOtpKeywords() {
        assertTrue(NotificationPrivacy.isOtp("Kode OTP Anda 123456"))
        assertTrue(NotificationPrivacy.isOtp("Verification code: 998877"))
        assertTrue(NotificationPrivacy.isOtp("Token akses baru"))
        assertTrue(NotificationPrivacy.isOtp("Your code is 123456"))
        assertTrue(NotificationPrivacy.isOtp("Please verify 998877"))
        assertFalse(NotificationPrivacy.isOtp("Promo belanja hari ini"))
        assertFalse(NotificationPrivacy.isOtp("Shopping promo 12345"))
    }

    @Test
    fun detectsOtpKeywordsAttachedToDigitsAndCompounds() {
        assertTrue(NotificationPrivacy.isOtp("OTP123456"))
        assertTrue(NotificationPrivacy.isOtp("PIN1234 adalah rahasia"))
        assertTrue(NotificationPrivacy.isOtp("KodeOTP: 123456"))
        assertTrue(NotificationPrivacy.isOtp("kodeotp 998877"))
        assertTrue(NotificationPrivacy.isOtp("KodeOTP123456"))
        assertFalse(NotificationPrivacy.isOtp("pindah rumah besok"))
        assertFalse(NotificationPrivacy.isOtp("tokenisasi aset digital"))
        assertFalse(NotificationPrivacy.isOtp("kodeks etik profesi"))
        assertFalse(NotificationPrivacy.isOtp("codename aplikasi rahasia"))
    }

    @Test
    fun hasCodeDetectsPlainAndSeparatedDigitGroups() {
        assertTrue(NotificationPrivacy.hasCode("Kode 123456"))
        assertTrue(NotificationPrivacy.hasCode("PIN code is 123 456"))
        assertTrue(NotificationPrivacy.hasCode("kode 123-456"))
        assertFalse(NotificationPrivacy.hasCode("kode 123"))
        assertFalse(NotificationPrivacy.hasCode("pesan biasa tanpa angka"))
    }

    @Test
    fun shouldMaskTriggersOnCodePatternWithoutOtpKeyword() {
        // Issue #2136: kode bank tanpa kata kunci OTP wajib tetap tertopeng.
        assertTrue(NotificationPrivacy.shouldMask("Transfer berhasil, ref 123456"))
        assertTrue(NotificationPrivacy.shouldMask("Kode OTP Anda 123456"))
        assertFalse(NotificationPrivacy.shouldMask("Promo belanja hari ini"))
        assertFalse(NotificationPrivacy.shouldMask("antrian 123 di loket"))
    }

    @Test
    fun masksDigitGroupsWithFixedLengthToken() {
        val out = NotificationPrivacy.mask("Kode 123456, pin 4321, rekening 1234567890")
        assertEquals("Kode ••••, pin ••••, rekening ••••", out)
    }

    @Test
    fun masksSeparatedCodesAndLongNumbers() {
        val out = NotificationPrivacy.mask("OTP 123 456, kode 123-456, nomor 123456789, panjang 1234567890123")
        assertEquals("OTP ••••, kode ••••, nomor ••••, panjang ••••", out)
        assertEquals("kartu ••••", NotificationPrivacy.mask("kartu 1234 5678 9012 3456"))
    }

    @Test
    fun masksAlphanumericCodesAndIrregularSeparators() {
        assertEquals("Kode verifikasi Anda: ••••", NotificationPrivacy.mask("Kode verifikasi Anda: X7K9P2"))
        assertEquals("Your verification code is ••••, valid 5 minutes", NotificationPrivacy.mask("Your verification code is A1B2C3, valid 5 minutes"))
        assertEquals("token ••••", NotificationPrivacy.mask("token 9F8E7D"))
        assertEquals("kode ••••", NotificationPrivacy.mask("kode AB12CD34EF"))
        assertEquals("Kode OTP ••••", NotificationPrivacy.mask("Kode OTP 123  456"))
        assertEquals("kode ••••", NotificationPrivacy.mask("kode 123 - 456"))
    }

    @Test
    fun masksCommaSlashColonSeparatedCodes() {
        // #912: pemisah koma/garis-miring/titik-dua dulu tidak
        // dikenal pola grup digit sehingga OTP tampil polos.
        assertEquals("Kode verifikasi Anda ••••", NotificationPrivacy.mask("Kode verifikasi Anda 123,456"))
        assertEquals("OTP ••••", NotificationPrivacy.mask("OTP 123/456"))
        assertEquals("kode ••••", NotificationPrivacy.mask("kode 123:456:789"))
        assertTrue(NotificationPrivacy.hasCode("kode 123,456"))
        assertTrue(NotificationPrivacy.hasCode("kode 123/456"))
    }

    @Test
    fun masksUnderscoreSeparatedCodes() {
        // #955: pemisah garis-bawah dulu tak dikenal pola grup
        // digit, jadi OTP "123_456" tampil polos.
        assertEquals("Kode verifikasi Anda ••••", NotificationPrivacy.mask("Kode verifikasi Anda 123_456"))
        assertTrue(NotificationPrivacy.hasCode("kode 123_456"))
    }

    @Test
    fun masksTabAndNbspSeparatedCodes() {
        // #2267: pemisah tab / spasi non-breaking dulu tak
        // dikenal pola grup digit, jadi OTP "123\t456" atau
        // "123\u00A0456" tanpa kata kunci lolos utuh.
        assertEquals("Kode verifikasi Anda ••••", NotificationPrivacy.mask("Kode verifikasi Anda 123\t456"))
        assertEquals("Kode verifikasi Anda ••••", NotificationPrivacy.mask("Kode verifikasi Anda 123\u00A0456"))
        assertTrue(NotificationPrivacy.hasCode("kode 123\t456"))
        assertTrue(NotificationPrivacy.hasCode("kode 123\u00A0456"))
        // Tanpa kata kunci pun gerbang menutup (issue #2136).
        assertTrue(NotificationPrivacy.shouldMask("Transfer berhasil, ref 123\t456"))
        assertTrue(NotificationPrivacy.shouldMask("Transfer berhasil, ref 123\u00A0456"))
    }

    @Test
    fun masksUnicodeSpaceSeparatedCodes() {
        // #2290: pemisah spasi Unicode lain dulu tak dikenal
        // pola grup digit — "123\u2003456" terbelah jadi dua
        // grup 3 digit yang masing-masing di bawah ambang.
        assertEquals("Kode verifikasi Anda ••••", NotificationPrivacy.mask("Kode verifikasi Anda 123\u2003456"))
        assertEquals("Kode verifikasi Anda ••••", NotificationPrivacy.mask("Kode verifikasi Anda 123\u202F456"))
        assertEquals("Kode verifikasi Anda ••••", NotificationPrivacy.mask("Kode verifikasi Anda 123\u205F456"))
        assertEquals("Kode verifikasi Anda ••••", NotificationPrivacy.mask("Kode verifikasi Anda 123\u3000456"))
        assertEquals("Kode verifikasi Anda ••••", NotificationPrivacy.mask("Kode verifikasi Anda 123\u1680456"))
        assertEquals("Kode verifikasi Anda ••••", NotificationPrivacy.mask("Kode verifikasi Anda 123\u200B456"))
        assertEquals("Kode verifikasi Anda ••••", NotificationPrivacy.mask("Kode verifikasi Anda 123\u2009456"))
        assertEquals("Kode verifikasi Anda ••••", NotificationPrivacy.mask("Kode verifikasi Anda 123\u200A456"))
        assertTrue(NotificationPrivacy.hasCode("kode 123\u2003456"))
        assertTrue(NotificationPrivacy.hasCode("kode 123\u200B456"))
        // Tanpa kata kunci pun gerbang menutup (issue #2136).
        assertTrue(NotificationPrivacy.shouldMask("Transfer berhasil, ref 123\u2003456"))
        // Grup alfanumerik campuran berpisah spasi Unicode
        // (GROUPED_CODES_SPACED dulu hanya spasi literal).
        assertEquals("Kode Anda ••••", NotificationPrivacy.mask("Kode Anda AB12\u2003CD34\u2003EF56"))
        // Kontrol #694 tetap: grup murni berspasi bukan kode.
        assertEquals("Alamat RT 04 RW 05", NotificationPrivacy.mask("Alamat RT 04 RW 05"))
    }

    @Test
    fun masksFullwidthColonAndArabicCommaSeparatedCodes() {
        // #2301: pemisah titik dua lebar penuh (U+FF1A) dan
        // koma Arab (U+060C) dulu tak dikenal pola grup digit
        // — residu #2290 yang terbukti probe.
        assertEquals("Kode verifikasi Anda ••••", NotificationPrivacy.mask("Kode verifikasi Anda 123\uFF1A456"))
        assertEquals("Kode verifikasi Anda ••••", NotificationPrivacy.mask("Kode verifikasi Anda 123\u060C456"))
        assertEquals("Kode Anda ••••", NotificationPrivacy.mask("Kode Anda 12\uFF1A34\uFF1A56"))
        assertTrue(NotificationPrivacy.hasCode("kode 123\uFF1A456"))
        assertTrue(NotificationPrivacy.hasCode("kode 123\u060C456"))
        // Tanpa kata kunci pun gerbang menutup (issue #2136).
        assertTrue(NotificationPrivacy.shouldMask("Transfer berhasil, ref 123\uFF1A456"))
        assertTrue(NotificationPrivacy.shouldMask("Transfer berhasil, ref 123\u060C456"))
    }

    @Test
    fun masksZeroWidthJoinerSeparatedCodes() {
        // #2309: keluarga zero-width selain U+200B dulu tak
        // dikenal DIGIT_GROUPS — "123\u200C456" (dan \u200D/
        // \uFEFF/\u00AD) lolos gerbang shouldMask tanpa kata
        // kunci, padahal mask() menutupnya via SHORT_DIGIT_CODE.
        // Residu #2301: klaim "himpunan lengkap mengikuti #845"
        // salah untuk keluarga ini — ZERO_WIDTH_REGEX di
        // MonitoringService mengenal kelimanya.
        assertEquals("Kode verifikasi Anda ••••", NotificationPrivacy.mask("Kode verifikasi Anda 123\u200C456"))
        assertEquals("Kode verifikasi Anda ••••", NotificationPrivacy.mask("Kode verifikasi Anda 123\u200D456"))
        assertEquals("Kode verifikasi Anda ••••", NotificationPrivacy.mask("Kode verifikasi Anda 123\uFEFF456"))
        assertEquals("Kode verifikasi Anda ••••", NotificationPrivacy.mask("Kode verifikasi Anda 123\u00AD456"))
        assertTrue(NotificationPrivacy.hasCode("kode 123\u200C456"))
        assertTrue(NotificationPrivacy.hasCode("kode 123\u200D456"))
        assertTrue(NotificationPrivacy.hasCode("kode 123\uFEFF456"))
        assertTrue(NotificationPrivacy.hasCode("kode 123\u00AD456"))
        // Tanpa kata kunci pun gerbang menutup (issue #2136).
        assertTrue(NotificationPrivacy.shouldMask("Transfer berhasil, ref 123\u200C456"))
        assertTrue(NotificationPrivacy.shouldMask("Transfer berhasil, ref 123\u200D456"))
        assertTrue(NotificationPrivacy.shouldMask("Transfer berhasil, ref 123\uFEFF456"))
        assertTrue(NotificationPrivacy.shouldMask("Transfer berhasil, ref 123\u00AD456"))
        // Kontrol: U+200B dan spasi biasa sudah dikenal (#2290).
        assertTrue(NotificationPrivacy.shouldMask("Transfer berhasil, ref 123\u200B456"))
        assertTrue(NotificationPrivacy.shouldMask("Transfer berhasil, ref 123 456"))
        // Lapisan kedua: grup campuran berpisah zero-width
        // (GROUPED_CODES_SPACED dulu hanya kenal \u200B).
        assertTrue(NotificationPrivacy.shouldMask("AB12\u200CCD34\u200CEF56"))
        assertTrue(NotificationPrivacy.shouldMask("AB12\u200DCD34\u200DEF56"))
        assertTrue(NotificationPrivacy.shouldMask("AB12\uFEFFCD34\uFEFFEF56"))
        assertTrue(NotificationPrivacy.shouldMask("AB12\u00ADCD34\u00ADEF56"))
        assertEquals("Kode Anda ••••", NotificationPrivacy.mask("Kode Anda AB12\u200CCD34\u200CEF56"))
        assertTrue(NotificationPrivacy.shouldMask("AB12\u200BCD34\u200BEF56"))
    }

    @Test
    fun masksGroupedAlphanumericCodesWithoutOtpKeyword() {
        // #2308: gerbang shouldMask dulu hanya mengenal kata kunci
        // OTP atau grup digit — kode bergrup tanpa kata kunci
        // ("AB-12-CD-34", "AB12 CD34 EF56") tak memicu penopengan
        // padahal mask() sudah menutupnya sejak #660/#694.
        // Tes ini mengunci hasGroupedCode()/isMixedCode() baru
        // lewat API publik hasCode()/shouldMask()/mask().
        assertTrue(NotificationPrivacy.shouldMask("AB-12-CD-34"))
        assertTrue(NotificationPrivacy.shouldMask("Here is AB-12-CD-34"))
        assertTrue(NotificationPrivacy.shouldMask("AB12 CD34 EF56"))
        assertTrue(NotificationPrivacy.hasCode("AB-12-CD-34"))
        assertTrue(NotificationPrivacy.hasCode("AB12 CD34 EF56"))
        // Lapisan kedua: pemisah U+FF1A/U+060C dulu tak dikenal
        // pola grup sama sekali — "AB12：CD34" lolos dari mask().
        assertTrue(NotificationPrivacy.shouldMask("AB12：CD34"))
        assertTrue(NotificationPrivacy.shouldMask("AB12،CD34"))
        assertTrue(NotificationPrivacy.shouldMask("AB12：CD34：EF56"))
        assertTrue(NotificationPrivacy.hasCode("AB12：CD34"))
        assertEquals("••••", NotificationPrivacy.mask("AB12：CD34"))
        assertEquals("••••", NotificationPrivacy.mask("AB12،CD34"))
        assertEquals("••••", NotificationPrivacy.mask("AB12：CD34：EF56"))
        assertEquals("Kode Anda ••••", NotificationPrivacy.mask("Kode Anda AB12：CD34"))
        // Kontrol jinak: dua grup pemisah biasa bukan kode,
        // grup huruf-saja bukan kode, alamat berspasi bukan kode.
        assertFalse(NotificationPrivacy.shouldMask("AB-12"))
        assertFalse(NotificationPrivacy.shouldMask("HEMAT-50"))
        assertFalse(NotificationPrivacy.shouldMask("AB：CD"))
        assertFalse(NotificationPrivacy.shouldMask("AB-CD-EF"))
        assertEquals("Kode promo HEMAT-50", NotificationPrivacy.mask("Kode promo HEMAT-50"))
        assertEquals("AB：CD", NotificationPrivacy.mask("AB：CD"))
    }

    @Test
    fun masksHyphenGroupedAlphanumericCodes() {
        // #660: kode bergrup-strip membelah token jadi potongan 2 karakter
        // yang terlalu pendek untuk pola digit maupun token menyambung.
        assertEquals("Kode Anda ••••", NotificationPrivacy.mask("Kode Anda AB-12-CD-34"))
        assertEquals("Kode akses ••••", NotificationPrivacy.mask("Kode akses A1-B2-C3-D4"))
        assertEquals("Kode Anda: ••••", NotificationPrivacy.mask("Kode Anda: AB-1234-CD"))
        // Kontrol: dua grup saja (kode promo, model perangkat) bukan pola ini.
        assertEquals("Kode promo HEMAT-50", NotificationPrivacy.mask("Kode promo HEMAT-50"))
        // #694: pemisah titik/garis-bawah/campuran dan spasi antar grup campuran.
        assertEquals("Kode Anda ••••", NotificationPrivacy.mask("Kode Anda AB.12.CD.34"))
        assertEquals("Kode Anda ••••", NotificationPrivacy.mask("Kode Anda AB_12_CD_34"))
        assertEquals("Kode Anda ••••", NotificationPrivacy.mask("Kode Anda AB-12.CD-34"))
        assertEquals("Kode Anda ••••", NotificationPrivacy.mask("Kode Anda AB12 CD34 EF56"))
        assertEquals("Alamat RT 04 RW 05", NotificationPrivacy.mask("Alamat RT 04 RW 05"))
    }

    @Test
    fun plainSentencesUntouchedLongMixedTokenMasked() {
        // #2229 (dipulihkan #2240): kalimat biasa tanpa kode
        // tetap utuh — kata biasa 6-8 aksara ("dikirim",
        // "aplikasi", "selesai") TIDAK ikut tertopeng bila
        // huruf kecil semua / kapital awal kalimat saja
        // (tindak lanjut #2240: aturan huruf-saja tanpa
        // syarat menelan kata biasa dan memerahkan 4 tes
        // lama di CI). Token campuran panjang tetap ditutup.
        assertEquals(
            "Kode verifikasi sudah dikirim ke aplikasi Anda",
            NotificationPrivacy.mask("Kode verifikasi sudah dikirim ke aplikasi Anda")
        )
        // #654: batas atas token kode dinaikkan 10 -> 16 agar kode OTP
        // alfanumerik yang lebih panjang ikut tertopeng; #2229
        // menaikkannya lagi ke 64 — token campuran 20 aksara
        // kini tertutup, kata "selesai" (7 huruf kecil) utuh.
        assertEquals("kode ••••", NotificationPrivacy.mask("kode AB12CD34EF5"))
        assertEquals("kode ••••", NotificationPrivacy.mask("kode A1B2C3D4E5F6"))
        assertEquals(
            "ID transaksi •••• selesai",
            NotificationPrivacy.mask("ID transaksi TRXAB12CD34EF56GH selesai")
        )
    }

    @Test
    fun regresi2229TokenPanjangDanKodeHurufSajaTertopeng() {
        // #2240 (regresi #2229, diperbaiki c871912 lalu
        // dikembalikan a01a0cd): token campuran 17+ aksara
        // dan kode huruf-saja 6-8 aksara wajib tertopeng.
        assertEquals("Kode verifikasi Anda: ••••", NotificationPrivacy.mask("Kode verifikasi Anda: aB3dE5fG7hJ9kL2mN"))
        assertEquals("Kode verifikasi Anda: ••••", NotificationPrivacy.mask("Kode verifikasi Anda: aB3dE5fG7hJ9kL2mN4pQ"))
        assertEquals("Kode Anda: ••••", NotificationPrivacy.mask("Kode Anda: AbCdEf"))
        assertEquals("Kode Anda: ••••", NotificationPrivacy.mask("Kode Anda: AbCdEfGh"))
        assertEquals("Kode Anda: ••••", NotificationPrivacy.mask("Kode Anda: ABCDEF"))
        // Kontrol: huruf-saja 5 aksara bukan panjang khas kode.
        assertEquals("Kode Anda: AbCdE", NotificationPrivacy.mask("Kode Anda: AbCdE"))
        // Tindak lanjut #2240: huruf-saja tanpa huruf besar
        // setelah huruf pertama tak terbedakan dari kata
        // biasa — huruf kecil semua / kapital awal kalimat
        // saja tetap utuh ("Alamat" 6 aksara lolos).
        assertEquals("Kode Anda: abcdef", NotificationPrivacy.mask("Kode Anda: abcdef"))
        assertEquals("Kode Anda: Abcdef", NotificationPrivacy.mask("Kode Anda: Abcdef"))
        assertEquals("Kode Anda: Alamat", NotificationPrivacy.mask("Kode Anda: Alamat"))
        // Batas atas 64 (issue #2229): token 65+ aksara masih
        // lolos — batas yang diterima, bukan target.
        val token65 = "A1".repeat(32) + "B"
        assertEquals("kode $token65", NotificationPrivacy.mask("kode $token65"))
    }

    @Test
    fun varianBaru2240KodeTigaDigitDanGrupBelahBaris() {
        // Kode <4 digit: "Kode: 123" dulu lolos utuh karena
        // DIGIT_GROUPS butuh >=4 digit.
        assertEquals("Kode: ••••", NotificationPrivacy.mask("Kode: 123"))
        // Grup digit terbelah baris-baru: "123\n456" dulu
        // terbelah jadi dua potong 3 digit yang lolos.
        assertEquals("Kode Anda ••••", NotificationPrivacy.mask("Kode Anda 123\n456"))
        assertEquals("Kode Anda ••••", NotificationPrivacy.mask("Kode Anda 123\n4567"))
        assertEquals("Kode Anda ••••", NotificationPrivacy.mask("Kode Anda 123\r\n456"))
        assertTrue(NotificationPrivacy.hasCode("kode 123\n456"))
        // Gerbangnya TIDAK berubah: angka 3 digit di pesan
        // biasa tetap tidak memicu penopengan.
        assertFalse(NotificationPrivacy.hasCode("kode 123"))
        assertFalse(NotificationPrivacy.shouldMask("antrian 123 di loket"))
    }

    @Test
    fun residu2346GrupPanjangPemisahBaruDanSembilanGrup() {
        // Tanpa kata kunci: gerbang + mask sama-sama menutup.
        assertTrue(NotificationPrivacy.shouldMask("AB12CD34EF-GH56-IJ78"))
        assertEquals("••••", NotificationPrivacy.mask("AB12CD34EF-GH56-IJ78"))
        assertTrue(NotificationPrivacy.shouldMask("AB12/CD34/EF56"))
        assertEquals("••••", NotificationPrivacy.mask("AB12/CD34/EF56"))
        assertTrue(NotificationPrivacy.shouldMask("AB12,CD34,EF56"))
        assertEquals("••••", NotificationPrivacy.mask("AB12,CD34,EF56"))
        val sembilan = "AA11-BB22-CC33-DD44-EE55-FF66-GG77-HH88-II99"
        assertTrue(NotificationPrivacy.shouldMask(sembilan))
        assertEquals("••••", NotificationPrivacy.mask(sembilan))
        // Kontrol jinak tetap utuh.
        assertFalse(NotificationPrivacy.shouldMask("HEMAT-50"))
        assertFalse(NotificationPrivacy.shouldMask("AB-12"))
    }

    @Test
    fun leavesNonOtpTextUntouched() {
        val text = "Pesan biasa tanpa angka"
        assertEquals(text, NotificationPrivacy.mask(text))
    }
}

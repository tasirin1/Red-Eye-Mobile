package com.redeye.parentalmonitor.utils

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class AppWatchTest {

    @Test
    fun kataDipisahKomaSpasiTitikKoma() {
        assertEquals(listOf("judi", "pinjol", "bully"), AppWatch.parseKeywords("Judi, pinjol; BULLY"))
    }

    @Test
    fun kataPendekDibuangDanMaksimalSepuluh() {
        assertEquals(listOf("abc", "def"), AppWatch.parseKeywords("ab abc def"))
        assertEquals(10, AppWatch.parseKeywords("kata1 kata2 kata3 kata4 kata5 kata6 kata7 kata8 kata9 kata10 kata11").size)
    }

    @Test
    fun tokenAppWatchDibatasiSepuluhDanUnik() {
        // Issue #2374.
        assertEquals(listOf("a", "b"), AppWatch.batasiTokenAppWatch(listOf("a", "b", "a")))
        assertEquals(10, AppWatch.batasiTokenAppWatch((1..25).map { "app$it" }).size)
        assertEquals(emptyList<String>(), AppWatch.batasiTokenAppWatch(emptyList()))
    }

    @Test
    fun cocokTanpaBedaHurufBesarKecil() {
        assertEquals("judi", AppWatch.hit(listOf("judi", "pinjol"), "Ayo main JUDI online"))
        assertNull(AppWatch.hit(listOf("judi"), "belajar matematika"))
    }

    @Test
    fun hitLoweredJugaTerbatas() {
        // Issue #879: batas 8.192 #857 sebelumnya hanya di hit();
        // hitLowered yang dipanggil langsung NotificationForwarder-
        // Service memindai teks tak terbatas. Kini batasnya di dalam.
        val jauh = "a".repeat(9000) + " judi"
        assertNull(AppWatch.hitLowered(listOf("judi"), jauh))
        val dekat = "a".repeat(100) + " judi"
        assertEquals("judi", AppWatch.hitLowered(listOf("judi"), dekat))
    }

    @Test
    fun batasKataMenolakPotonganKataUmum() {
        assertNull(AppWatch.hit(listOf("mati"), "matikan"))
        assertNull(AppWatch.hit(listOf("mati"), "mode otomatis aktif"))
        assertNull(AppWatch.hit(listOf("mati"), "belajar matematika"))
        assertNull(AppWatch.hit(listOf("judi"), "Judika tampil di TV"))
        assertNull(AppWatch.hit(listOf("judi"), "main judol yuk"))
        assertNull(AppWatch.hit(listOf("mati"), "suara yang mematikan"))
        assertNull(AppWatch.hit(listOf("mati"), "hp dimatikan tadi"))
    }

    @Test
    fun batasKataMenoleransiImbuhanDanPemanjangan() {
        assertEquals("judi", AppWatch.hit(listOf("judi"), "dia berjudi semalam"))
        assertEquals("judi", AppWatch.hit(listOf("judi"), "judinya ketahuan"))
        assertEquals("judi", AppWatch.hit(listOf("judi"), "judiii seru katanya"))
        assertEquals("judi", AppWatch.hit(listOf("judi"), "perjudian online marak"))
        assertEquals("mati", AppWatch.hit(listOf("mati"), "kematian itu pasti"))
        assertEquals("mati", AppWatch.hit(listOf("mati"), "dia bilang mau mati saja"))
        assertEquals("judol", AppWatch.hit(listOf("judol"), "main judol yuk"))
        assertEquals("judol", AppWatch.hit(listOf("judol"), "judolnya lagi viral"))
        assertEquals("pinjol", AppWatch.hit(listOf("pinjol"), "pinjolnya sudah lunas"))
        assertEquals("bully", AppWatch.hit(listOf("bully"), "dia dibully di sekolah"))
        assertEquals("bully", AppWatch.hit(listOf("bully"), "bullying itu salah"))
    }

    @Test
    fun kasusTepiImbuhanGandaKataUlangDanBatangTersembunyi() {
        assertNull(AppWatch.hit(listOf("judi"), "dia memperjudikan nasibnya"))
        assertNull(AppWatch.hit(listOf("pergi"), "kepergiannya kemarin"))
        assertNull(AppWatch.hit(listOf("main"), "memainkan bola"))
        assertNull(AppWatch.hit(listOf("aman"), "amanah yang dijaga"))
        assertEquals("bully", AppWatch.hit(listOf("bully"), "bully-bully itu berulang"))
        assertEquals("aman", AppWatch.hit(listOf("aman"), "keamanan data terjaga"))
        assertEquals("tidur", AppWatch.hit(listOf("tidur"), "ketiduran di kelas"))
    }

    @Test
    fun potonganKonteksDiSekitarKataCocok() {
        assertEquals("dia berjudi semalam", AppWatch.contextSnippet("judi", "dia berjudi semalam"))
        assertEquals("Kemarin dia BERJUDI di warung", AppWatch.contextSnippet("judi", "Kemarin dia BERJUDI di warung"))
        assertEquals("judinya ketahuan", AppWatch.contextSnippet("judi", "judinya ketahuan"))
        assertEquals("baris satu berjudi baris tiga", AppWatch.contextSnippet("judi", "baris satu\nberjudi\nbaris tiga"))
        assertNull(AppWatch.contextSnippet("mati", "belajar matematika di sekolah"))
        assertNull(AppWatch.contextSnippet("judi", "main judol yuk"))
        val panjang = AppWatch.contextSnippet("judi", "x".repeat(100) + " berjudi " + "y".repeat(100))
        assertEquals(89, panjang?.length)
        assertTrue(panjang!!.startsWith("\u2026") && panjang.endsWith("\u2026") && panjang.contains("berjudi"))
    }

    @Test
    fun paketSensitifDilewati() {
        assertTrue(AppWatch.isSensitivePackage("com.bca"))
        assertTrue(AppWatch.isSensitivePackage("com.gojek.app"))
        assertTrue(AppWatch.isSensitivePackage("com.google.android.apps.walletnfcrel"))
        assertTrue(AppWatch.isSensitivePackage("com.bitwarden"))
        assertTrue(AppWatch.isSensitivePackage("com.revolut.revolut"))
        assertTrue(AppWatch.isSensitivePackage("com.transferwise.android"))
        assertTrue(AppWatch.isSensitivePackage("com.android.chrome"))
        assertFalse(AppWatch.isSensitivePackage("com.whatsapp"))
        assertFalse(AppWatch.isSensitivePackage("org.telegram.messenger"))
        // #683-#685: bursa kripto, pembayaran, dan 2FA/password global.
        assertTrue(AppWatch.isSensitivePackage("com.coinbase.android"))
        assertTrue(AppWatch.isSensitivePackage("io.metamask"))
        assertTrue(AppWatch.isSensitivePackage("com.kraken.trade"))
        assertTrue(AppWatch.isSensitivePackage("com.ledger.live"))
        assertTrue(AppWatch.isSensitivePackage("com.venmo"))
        assertTrue(AppWatch.isSensitivePackage("com.squareup.cash"))
        assertTrue(AppWatch.isSensitivePackage("com.authy.authy"))
        assertTrue(AppWatch.isSensitivePackage("com.dashlane"))
        assertTrue(AppWatch.isSensitivePackage("com.beemdevelopment.aegis"))
    }

    @Test
    fun paketBankNyataDikenali() {
        assertTrue(AppWatch.isSensitivePackage("ovo.id"))
        assertTrue(AppWatch.isSensitivePackage("id.co.bri.brimo"))
        assertTrue(AppWatch.isSensitivePackage("com.bca.mybca"))
        assertTrue(AppWatch.isSensitivePackage("id.dana"))
        assertTrue(AppWatch.isSensitivePackage("com.gojek.gopay"))
        assertTrue(AppWatch.isSensitivePackage("com.shopee.id"))
        assertTrue(AppWatch.isSensitivePackage("id.co.linkaja"))
        assertTrue(AppWatch.isSensitivePackage("id.flip"))
        assertTrue(AppWatch.isSensitivePackage("com.jago.digitalBanking"))
        assertTrue(AppWatch.isSensitivePackage("com.btpn.dc"))
        assertTrue(AppWatch.isSensitivePackage("id.co.seabank"))
        assertTrue(AppWatch.isSensitivePackage("src.com.bni"))
        assertTrue(AppWatch.isSensitivePackage("id.bni.wondr"))
        assertTrue(AppWatch.isSensitivePackage("id.bmri.livin"))
        assertTrue(AppWatch.isSensitivePackage("id.co.cimbniaga.mobile.android"))
        assertTrue(AppWatch.isSensitivePackage("com.dbank.mobile"))
        assertTrue(AppWatch.isSensitivePackage("com.permatabank"))
        assertTrue(AppWatch.isSensitivePackage("com.bsm.activity2"))
        assertTrue(AppWatch.isSensitivePackage("net.myinfosys.PermataMobileX"))
        assertTrue(AppWatch.isSensitivePackage("id.com.uiux.mobile"))
        assertTrue(AppWatch.isSensitivePackage("com.ocbcnisp.onemobileapp"))
        assertTrue(AppWatch.isSensitivePackage("com.alloapp.yump"))
        assertTrue(AppWatch.isSensitivePackage("com.panin.mypanin"))
        assertTrue(AppWatch.isSensitivePackage("com.panin.mobilepanin"))
        assertTrue(AppWatch.isSensitivePackage("com.muamalatdin"))
        assertTrue(AppWatch.isSensitivePackage("id.hsbc.hsbcindonesia"))
        assertTrue(AppWatch.isSensitivePackage("com.isaku.app"))
        assertTrue(AppWatch.isSensitivePackage("com.indodana.app"))
        assertTrue(AppWatch.isSensitivePackage("com.bibit.bibitid"))
        assertTrue(AppWatch.isSensitivePackage("com.stockbit.android"))
        assertTrue(AppWatch.isSensitivePackage("ajaib.co.id"))
        assertTrue(AppWatch.isSensitivePackage("com.nanovest.prod"))
        assertFalse(AppWatch.isSensitivePackage("com.innovest.education"))
        assertTrue(AppWatch.isSensitivePackage("com.loan.cash.credit.easy.kilat.cepat.pinjam.uang.dana.rupiah"))
        assertFalse(AppWatch.isSensitivePackage("com.danarupiah"))
        assertTrue(AppWatch.isSensitivePackage("com.pinjamango"))
        assertFalse(AppWatch.isSensitivePackage("com.mangolanguages.app"))
        assertTrue(AppWatch.isSensitivePackage("com.cmcm.uangme"))
        assertTrue(AppWatch.isSensitivePackage("com.finplus.android"))
        assertTrue(AppWatch.isSensitivePackage("com.stanfordtek.pinjamduit"))
        assertTrue(AppWatch.isSensitivePackage("id.makmur"))
        assertTrue(AppWatch.isSensitivePackage("id.co.shopintar"))
        assertTrue(AppWatch.isSensitivePackage("com.indosk.sensid"))
        assertFalse(AppWatch.isSensitivePackage("com.indosat.ooredoo"))
        assertTrue(AppWatch.isSensitivePackage("com.iss.client.cairin"))
        assertFalse(AppWatch.isSensitivePackage("com.chairin.app"))
        assertTrue(AppWatch.isSensitivePackage("com.sucor.spot"))
        assertFalse(AppWatch.isSensitivePackage("com.spotify.music"))
        assertTrue(AppWatch.isSensitivePackage("com.mncsecurities.mnctrade"))
        assertFalse(AppWatch.isSensitivePackage("com.mncplay.id"))
        assertTrue(AppWatch.isSensitivePackage("com.tunaikumobile.app"))
        assertFalse(AppWatch.isSensitivePackage("com.tunaifishing.app"))
        assertTrue(AppWatch.isSensitivePackage("com.uatas.android"))
        assertFalse(AppWatch.isSensitivePackage("com.kuatas.hitung"))
        assertTrue(AppWatch.isSensitivePackage("id.co.modalku.danacepat"))
        assertTrue(AppWatch.isSensitivePackage("id.co.modalku.investor"))
        assertFalse(AppWatch.isSensitivePackage("id.modalkata.belajar"))
        assertTrue(AppWatch.isSensitivePackage("com.modalnasional.fintech"))
        assertFalse(AppWatch.isSensitivePackage("com.lagunasional.radio"))
        assertFalse(AppWatch.isSensitivePackage("id.co.shopee"))
        assertFalse(AppWatch.isSensitivePackage("id.co.shop"))
        assertFalse(AppWatch.isSensitivePackage("com.makmurjaya.food"))
        assertFalse(AppWatch.isSensitivePackage("id.co.pinjamonline"))
        assertFalse(AppWatch.isSensitivePackage("com.google.android.gm"))
        assertFalse(AppWatch.isSensitivePackage("com.ruangmebel.furniture"))
        assertFalse(AppWatch.isSensitivePackage("id.bibitku.tanam"))
        assertFalse(AppWatch.isSensitivePackage("com.grabtaxi.passenger"))
        assertFalse(AppWatch.isSensitivePackage("com.mobile.legends"))
        assertFalse(AppWatch.isSensitivePackage("com.netflix.mediaclient"))
        assertFalse(AppWatch.isSensitivePackage("com.google.android.youtube"))
        assertFalse(AppWatch.isSensitivePackage("com.tokopedia.tkpd"))
        assertFalse(AppWatch.isSensitivePackage("flipboard.app"))
    }

    @Test
    fun paketInvestasiKriptoNyataDikenali() {
        assertTrue(AppWatch.isSensitivePackage("com.EmasDigi"))
        assertTrue(AppWatch.isSensitivePackage("com.valar.pintu"))
        assertTrue(AppWatch.isSensitivePackage("com.indopremier.ipot"))
        assertTrue(AppWatch.isSensitivePackage("com.bareksa"))
        assertTrue(AppWatch.isSensitivePackage("com.koinworks"))
        assertTrue(AppWatch.isSensitivePackage("com.rekeningku"))
        assertTrue(AppWatch.isSensitivePackage("com.tanamduit"))
        assertFalse(AppWatch.isSensitivePackage("id.bibitku.tanam"))
        assertFalse(AppWatch.isSensitivePackage("com.whatsapp"))
    }

    @Test
    fun paketInvestasiEmasNyataDikenali() {
        assertTrue(AppWatch.isSensitivePackage("id.co.triv"))
        assertTrue(AppWatch.isSensitivePackage("com.simas.siminvest"))
        assertTrue(AppWatch.isSensitivePackage("com.lakuemas.app"))
        assertTrue(AppWatch.isSensitivePackage("io.tr8.gotradeindo.android"))
        assertTrue(AppWatch.isSensitivePackage("id.co.miraeasset.stock"))
        assertTrue(AppWatch.isSensitivePackage("com.bmoney.android"))
        assertFalse(AppWatch.isSensitivePackage("com.whatsapp"))
        assertFalse(AppWatch.isSensitivePackage("com.grabtaxi.passenger"))
        assertFalse(AppWatch.isSensitivePackage("flipboard.app"))
    }

    @Test
    fun paketPinjolBerizinNyataDikenali() {
        assertTrue(AppWatch.isSensitivePackage("com.fintopia.idnEasycash.google"))
        assertTrue(AppWatch.isSensitivePackage("com.kreditpintar"))
        assertTrue(AppWatch.isSensitivePackage("com.adakami.dana.kredit.pinjaman"))
        assertTrue(AppWatch.isSensitivePackage("com.amarthaplus.amarthabeyond"))
        assertFalse(AppWatch.isSensitivePackage("com.whatsapp"))
        assertFalse(AppWatch.isSensitivePackage("org.telegram.messenger"))
        assertFalse(AppWatch.isSensitivePackage("com.tokopedia.tkpd"))
        assertFalse(AppWatch.isSensitivePackage("id.bibitku.tanam"))
    }

    @Test
    fun paketKromNyataDikenali() {
        assertTrue(AppWatch.isSensitivePackage("com.krom.android"))
        assertFalse(AppWatch.isSensitivePackage("com.whatsapp"))
        assertFalse(AppWatch.isSensitivePackage("com.grabtaxi.passenger"))
    }

    @Test
    fun paketGadaiDanKreditNyataDikenali() {
        assertTrue(AppWatch.isSensitivePackage("com.pegadaiandigital"))
        assertTrue(AppWatch.isSensitivePackage("id.co.myhomecredit"))
        assertFalse(AppWatch.isSensitivePackage("com.whatsapp"))
        assertFalse(AppWatch.isSensitivePackage("com.mobile.legends"))
    }

    @Test
    fun hitTerbatasPadaKepalaTeks() {
        // #857: kata pantau di kepala teks tetap kena; yang hanya
        // muncul sesudah 8.192 karakter tidak dinilai.
        val keywords = listOf("judi")
        assertEquals("judi", AppWatch.hit(keywords, "awal judi " + "x".repeat(9000)))
        assertNull(AppWatch.hit(keywords, "x".repeat(9000) + " judi"))
        assertEquals("judi", AppWatch.hit(keywords, "teks pendek ada judi di sini"))
    }
}

package com.redeye.parentalmonitor.utils

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class NetworkUtilsTest {

    @Test
    fun blockAgeJamGanda() {
        // Boot sama: usia dari jam monoton walau jam dinding dimundurkan.
        assertEquals(600_000L, NetworkUtils.blockAgeMs(1_000_000L, 500_000L, 1_000_000L + 600_000L - 3_600_000L, 1_100_000L))
        // Tanpa jangkar + jam mundur: -1 (perilaku warisan).
        assertEquals(-1L, NetworkUtils.blockAgeMs(1_000_000L, 0L, 500_000L, 500_000L))
        // Sesudah reboot (elapsed mengecil): kembali ke jam dinding.
        assertEquals(1_900_000L, NetworkUtils.blockAgeMs(1_000_000L, 500_000L, 2_900_000L, 100_000L))
        // Issue #1008: cap elapsed boot LAMA terlampaui lagi oleh
        // elapsed boot baru (penanda di elapsed 5 hari; kini 6 hari
        // dinding kemudian, elapsed boot baru 5 hari + 1 jam) —
        // usia harus dari jam dinding (6 hari), bukan selisih
        // elapsed palsu (1 jam).
        val hari = 86_400_000L
        assertEquals(6 * hari, NetworkUtils.blockAgeMs(10 * hari, 5 * hari, 16 * hari, 5 * hari + 3_600_000L))
    }

    @Test
    fun remainJamGanda() {
        // Jam dinding dimajukan 1 jam sesudah 60 detik nyata: sisa tetap
        // dihitung dari jam monoton (540 detik), bukan hangus.
        assertEquals(540_000L, NetworkUtils.remainMsDual(1_600_000L, 1_000_000L, 500_000L, 4_660_000L, 560_000L, 3_600_000L))
        // Warisan tanpa jangkar: sisa jam dinding polos, terkurung batas.
        assertEquals(300_000L, NetworkUtils.remainMsDual(1_600_000L, 0L, 0L, 1_300_000L, 0L, 3_600_000L))
        // Lintas reboot (issue #1193): penanda ditulis di boot
        // lama (dinding W, elapsed 2 jam, retry 600 dtk); boot
        // baru 3 hari kemudian pada elapsed 2 jam + 5 mnt tidak
        // boleh menghasilkan sisa hantu 300 dtk — sisa dinding 0.
        val w = 1_700_000_000_000L
        assertEquals(0L, NetworkUtils.remainMsDual(w + 600_000L, w, 7_200_000L, w + 259_200_000L, 7_500_000L, 3_600_000L))
        assertEquals(0L, NetworkUtils.remainMsDual(0L, 0L, 0L, 1_300_000L, 0L, 3_600_000L))
    }

    @Test
    fun retryAfterDariJson() {
        assertEquals(17L, NetworkUtils.parseRetryAfter("{\"parameters\":{\"retry_after\":17}}"))
    }

    @Test
    fun retryAfterDibatasiRentang() {
        assertEquals(1L, NetworkUtils.parseRetryAfter("{\"parameters\":{\"retry_after\":0}}"))
        assertEquals(3600L, NetworkUtils.parseRetryAfter("{\"parameters\":{\"retry_after\":99999}}"))
    }

    @Test
    fun retryAfterFallbackRegexDanBawaan() {
        assertEquals(42L, NetworkUtils.parseRetryAfter("Too Many Requests: retry after 42"))
        assertEquals(5L, NetworkUtils.parseRetryAfter(null))
        assertEquals(5L, NetworkUtils.parseRetryAfter(""))
        assertEquals(5L, NetworkUtils.parseRetryAfter("bukan json sama sekali"))
    }

    @Test
    fun jalurFileTelegramDisanitasi() {
        // Audit 2262: ganti-spasi saja membiarkan `..`,
        // `?`, dan `#` mengubah jalur/kueri unduhan.
        assertEquals("documents/file_1.redeyebak", NetworkUtils.sanitizeTelegramFilePath("documents/file_1.redeyebak"))
        assertEquals("photos/file%201.jpg", NetworkUtils.sanitizeTelegramFilePath("photos/file 1.jpg"))
        assertEquals("a/b%3Fc%23d", NetworkUtils.sanitizeTelegramFilePath("a/b?c#d"))
        assertEquals("a/b%25c", NetworkUtils.sanitizeTelegramFilePath("a/b%c"))
        assertNull(NetworkUtils.sanitizeTelegramFilePath("../rahasia.txt"))
        assertNull(NetworkUtils.sanitizeTelegramFilePath("documents/../../rahasia.txt"))
        assertNull(NetworkUtils.sanitizeTelegramFilePath("documents/./file.txt"))
        assertNull(NetworkUtils.sanitizeTelegramFilePath("/absolut/file.txt"))
        assertNull(NetworkUtils.sanitizeTelegramFilePath("documents//file.txt"))
        assertNull(NetworkUtils.sanitizeTelegramFilePath("documents\\file.txt"))
        assertNull(NetworkUtils.sanitizeTelegramFilePath("documents/file.txt/"))
        assertNull(NetworkUtils.sanitizeTelegramFilePath(null))
        assertNull(NetworkUtils.sanitizeTelegramFilePath(""))
        assertNull(NetworkUtils.sanitizeTelegramFilePath("   "))
    }

    @Test
    fun migrasiChatIdDariJson() {
        assertEquals("-1001234567890", NetworkUtils.extractMigratedChatId("{\"parameters\":{\"migrate_to_chat_id\":-1001234567890}}"))
    }

    @Test
    fun migrasiChatIdFallbackRegexDanLegacyDitolak() {
        // Audit 2243: ID migrasi HANYA dari
        // parameters.migrate_to_chat_id di JSON terstruktur —
        // regex atas badan mentah (dulu: "777" dan "-55" di
        // bawah) bisa ditulis penyerang lewat badan error dan
        // menimpa Chat ID owner secara permanen.
        assertNull(NetworkUtils.extractMigratedChatId("error \"migrate_to_chat_id\":777 di tengah"))
        assertNull(NetworkUtils.extractMigratedChatId("Bad Request: new chat id: -55"))
        assertNull(NetworkUtils.extractMigratedChatId("{\"ok\":false,\"description\":\"Bad Request: new chat id: -55\"}"))
        assertNull(NetworkUtils.extractMigratedChatId("{\"ok\":false,\"description\":\"migrate_to_chat_id: -100999\",\"parameters\":{}}"))
    }

    @Test
    fun migrasiChatIdNolDanKosongDitolak() {
        assertNull(NetworkUtils.extractMigratedChatId("{\"parameters\":{\"migrate_to_chat_id\":0}}"))
        assertNull(NetworkUtils.extractMigratedChatId(null))
        assertNull(NetworkUtils.extractMigratedChatId(""))
        assertNull(NetworkUtils.extractMigratedChatId("{\"ok\":false}"))
    }

    @Test
    fun migrasiChatIdUntukRedaksiDariTeksLaporan() {
        // Audit 2252: laporan crash bukan badan JSON utuh,
        // jadi ekstraktor adopsi (JSON terstruktur) tak bisa
        // dipakai — yang redaksi butuhkan hanya nilai ID-nya
        // dari teks pengecualian yang membawanya.
        assertEquals(
            "-1001234567890",
            NetworkUtils.extractMigratedChatIdForRedaction(
                "java.lang.RuntimeException: {\"ok\":false,\"parameters\":{\"migrate_to_chat_id\":-1001234567890}}"
            )
        )
        assertEquals(
            "-1001234567890",
            NetworkUtils.extractMigratedChatIdForRedaction("laporan\n\"migrate_to_chat_id\" : -1001234567890\nakhir")
        )
    }

    @Test
    fun migrasiChatIdUntukRedaksiMenolakBukanId() {
        // Kunci tanpa kutip, nilai terlalu pendek, dan
        // teks kosong bukan ID migrasi — jangan samarkan
        // angka sembarang di laporan.
        assertNull(NetworkUtils.extractMigratedChatIdForRedaction("error migrate_to_chat_id: -1001234567890 di tengah"))
        assertNull(NetworkUtils.extractMigratedChatIdForRedaction("{\"parameters\":{\"migrate_to_chat_id\":777}}"))
        assertNull(NetworkUtils.extractMigratedChatIdForRedaction("{\"parameters\":{\"migrate_to_chat_id\":0}}"))
        assertNull(NetworkUtils.extractMigratedChatIdForRedaction(null))
        assertNull(NetworkUtils.extractMigratedChatIdForRedaction(""))
        assertNull(NetworkUtils.extractMigratedChatIdForRedaction("laporan biasa tanpa kunci migrasi"))
    }
}

package com.redeye.parentalmonitor.utils

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

// Issue #2369: plafon benang luapan receiver — penguras
// baru hanya di bawah plafon, tugas di atas plafon
// menunggu di antrean (bukan benang handoff baru).
class BackgroundTest {

    @Test fun benangLuapanBaruDiBawahPlafon() {
        assertTrue(Background.perluBenangLuapanBaru(0))
        assertTrue(Background.perluBenangLuapanBaru(15))
    }

    @Test fun benangLuapanBaruDitolakPadaPlafon() {
        assertFalse(Background.perluBenangLuapanBaru(16))
        assertFalse(Background.perluBenangLuapanBaru(17))
        assertFalse(Background.perluBenangLuapanBaru(100))
    }
}

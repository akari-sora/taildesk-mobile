package com.taildesk.mobile

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** 主機那句「別的裝置接手了」沒送到時，從工作階段清單看出來。主機說了的那條路在 [SessionLogicTest] */
class TakeoverTest {
    @Test
    fun ownSessionGoneAndAForeignOneThereIsATakeover() {
        val takeover = Takeover().apply { answered("mine") }
        assertTrue(takeover.tookOver("2.4.0", listOf("theirs")))
        assertTrue(takeover.tookOver("2.3.0", listOf("theirs")))
        assertTrue("以後的版本也查", takeover.tookOver("v2.10.1", listOf("theirs")))
    }

    // ---- 只是斷線 ----

    @Test
    fun aPlainLossIsNotATakeover() {
        val takeover = Takeover().apply { answered("mine") }
        assertFalse("主機還沒發現我們斷了", takeover.tookOver("2.4.0", listOf("mine")))
        assertFalse("主機已經收掉，沒有別人", takeover.tookOver("2.4.0", emptyList()))
        assertFalse("我們的還在，別人只是也在看", takeover.tookOver("2.4.0", listOf("mine", "theirs")))
    }

    @Test
    fun anOlderSessionOfOursThatTheHostStillListsIsNotForeign() {
        val takeover = Takeover().apply {
            answered("first")
            answered("second")
        }
        assertFalse(takeover.tookOver("2.4.0", listOf("first")))
        assertTrue(takeover.tookOver("2.4.0", listOf("first", "theirs")))
    }

    /** offer 送出去、回應沒收到：主機上可能有一個我們不知道編號的自己的工作階段 */
    @Test
    fun anOfferWithoutAnAnswerMakesAnUnknownSessionPossiblyOurs() {
        val takeover = Takeover().apply {
            answered("mine")
            offering()
        }
        assertFalse(takeover.tookOver("2.4.0", listOf("unknown")))
        // 下一次的回應收到了，不知道的那個記成自己的，之後照常判斷
        takeover.answered("next")
        assertFalse(takeover.tookOver("2.4.0", listOf("unknown")))
        assertTrue(takeover.tookOver("2.4.0", listOf("theirs")))
    }

    @Test
    fun theFirstConnectionNeverAsks() {
        assertFalse(Takeover().tookOver("2.4.0", listOf("theirs")))
    }

    // ---- 2.3.0 之前的主機讓好幾台一起看 ----

    @Test
    fun anOlderHostIsNotChecked() {
        val takeover = Takeover().apply { answered("mine") }
        for (version in listOf("2.2.0", "v2.1.0", "1.9.9", "", "unknown", "2")) {
            assertFalse(version, takeover.tookOver(version, listOf("theirs")))
        }
    }

    @Test
    fun versionsAreComparedAsNumbers() {
        assertTrue(Takeover.replacesOtherViewers("2.3.0"))
        assertTrue(Takeover.replacesOtherViewers(" V2.4.0-beta.1 "))
        assertTrue(Takeover.replacesOtherViewers("3.0"))
        assertTrue(Takeover.replacesOtherViewers("2.10"))
        assertFalse(Takeover.replacesOtherViewers("2.2.9"))
        assertFalse(Takeover.replacesOtherViewers("x.4.0"))
    }
}

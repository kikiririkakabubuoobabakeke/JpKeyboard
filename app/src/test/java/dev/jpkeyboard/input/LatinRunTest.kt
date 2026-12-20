package dev.jpkeyboard.input

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class LatinRunTest {

    @Test fun staysActiveWhileTheUppercaseLetterRemains() {
        // 「さ」のあとに「Mac」。c・a を消しても M が残っている間は英字のまま
        val run = LatinRun()
        run.begin(1)
        assertTrue(run.active)
        run.onDeleted(3, 3)
        run.onDeleted(2, 2)
        assertTrue(run.active)
    }

    @Test fun endsWhenTheUppercaseLetterIsDeleted() {
        // 間違えて Shift で打った大文字を消したら、かな入力に戻る
        val run = LatinRun()
        run.begin(1)
        run.onDeleted(1, 1)
        assertFalse(run.active)
    }

    @Test fun beginKeepsTheFirstStart() {
        // 「MacB」の B で始め直さない。M まで消すまで続く
        val run = LatinRun()
        run.begin(0)
        run.begin(3)
        run.onDeleted(3, 3)
        assertTrue(run.active)
        run.onDeleted(2, 2)
        run.onDeleted(1, 1)
        assertTrue(run.active)
        run.onDeleted(0, 0)
        assertFalse(run.active)
    }

    @Test fun deletingBeforeTheRunMovesItsStart() {
        // 「さしM」で範囲を決めて「さ」を消す → 「しM」。M は残っているので続く。M を消したら終わる
        val run = LatinRun()
        run.begin(2)
        run.onDeleted(0, 2)
        assertTrue(run.active)
        run.onDeleted(1, 1)
        assertFalse(run.active)
    }

    @Test fun endStopsTheRun() {
        val run = LatinRun()
        run.begin(0)
        run.end()
        assertFalse(run.active)
        // 始まっていないときに消しても何も起きない
        run.onDeleted(0, 0)
        assertFalse(run.active)
    }

    @Test fun directRunStaysActiveUntilAllTypedCharsAreDeleted() {
        val run = LatinRun()
        run.beginDirect()
        assertTrue(run.active)
        assertTrue(run.isDirect)
        run.onDirectTyped(1) // M
        run.onDirectTyped(1) // a
        run.onDirectTyped(1) // c
        run.onDirectDeleted(1) // Ma
        assertTrue(run.active)
        run.onDirectDeleted(1) // M
        assertTrue(run.active)
        run.onDirectDeleted(1) // empty -> back to kana
        assertFalse(run.active)
        assertFalse(run.isDirect)
    }

    @Test fun directRunEndResetsState() {
        val run = LatinRun()
        run.beginDirect()
        run.onDirectTyped(2)
        run.end()
        assertFalse(run.active)
        assertFalse(run.isDirect)
        run.onDirectDeleted(1)
        assertFalse(run.active)
    }
}

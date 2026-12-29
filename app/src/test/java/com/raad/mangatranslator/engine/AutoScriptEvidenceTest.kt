package com.raad.mangatranslator.engine

import org.junit.Assert.assertTrue
import org.junit.Test

class AutoScriptEvidenceTest {
    @Test fun japaneseKanaOutweighSparseSpuriousHangul() {
        val ja = AutoScript.evidence("ja", listOf("ここで待ってください。", "明日また会いましょう。"))
        val ko = AutoScript.evidence("ko", listOf("가", "나"))
        assertTrue(ja > ko)
    }

    @Test fun koreanHangulOutweighSparseSpuriousKana() {
        val ko = AutoScript.evidence("ko", listOf("잠깐만 기다려 주세요.", "우리 내일 다시 만나요."))
        val ja = AutoScript.evidence("ja", listOf("カ", "ナ"))
        assertTrue(ko > ja)
    }

    @Test fun sharedHanIsWeakerThanDistinctiveScript() {
        assertTrue(AutoScript.evidence("ko", listOf("기다려")) >
            AutoScript.evidence("ja", listOf("明日")))
    }
}

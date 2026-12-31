package jp.nuits.echomuse.service

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** layout34: speech.say text preparation (pure parts). */
class PhotoReplySpeechTest {

    @Test fun sanitizeStripsMarkdownLinksAndEmoji() {
        val out = EchoMuseRuntime.sanitizeSpeechText(
            "## 結果\n**ロジクールのマウス**だね。[詳しくはこちら](https://example.com/x) " +
                "https://example.com/y 🛡\n- 横のボタンが見えるよ",
        )
        assertFalse(out.contains("**"))
        assertFalse(out.contains("http"))
        assertFalse(out.contains("#"))
        assertTrue(out.contains("ロジクールのマウスだね"))
        assertTrue(out.contains("詳しくはこちら"))
        assertTrue(out.contains("横のボタンが見えるよ"))
    }

    @Test fun sanitizeDropsLongCodeBlock() {
        val code = "x".repeat(200)
        val out = EchoMuseRuntime.sanitizeSpeechText("前です。\n```\n$code\n```\n後です。")
        assertFalse(out.contains(code))
        assertTrue(out.contains("コードはチャットで確認してね"))
    }

    @Test fun chunkSplitsAtSentenceBoundariesWithinLimit() {
        val text = "あ".repeat(100) + "。" + "い".repeat(100) + "。" + "う".repeat(50) + "。"
        val chunks = EchoMuseRuntime.chunkSpeechText(text)
        assertTrue(chunks.size >= 2)
        assertTrue(chunks.all { it.length <= EchoMuseRuntime.SPEECH_CHUNK_CHARS })
        assertEquals(text, chunks.joinToString(""))
    }

    @Test fun chunkHardSplitsLongSentence() {
        val chunks = EchoMuseRuntime.chunkSpeechText("あ".repeat(500))
        assertTrue(chunks.all { it.length <= EchoMuseRuntime.SPEECH_CHUNK_CHARS })
        assertEquals(500, chunks.sumOf { it.length })
    }

    @Test fun guidesMentionSpeechSayAndStayWithinLimit() {
        val echo = EchoMuseRuntime.buildDeviceDescription(
            "node",
            EchoMuseRuntime.deviceIdentity("Amzn", "Echo Show 5", "cronos"),
        )
        val phone = EchoMuseRuntime.buildDeviceDescription(
            "node",
            EchoMuseRuntime.deviceIdentity("TINNO", "P780", "P780"),
        )
        for (guide in listOf(echo.guide, phone.guide)) {
            assertTrue(guide.contains("speech.say"))
            assertTrue(guide.contains("NEVER read aloud"))
            assertTrue(guide.toByteArray(Charsets.UTF_8).size in 1..4096)
        }
    }
}

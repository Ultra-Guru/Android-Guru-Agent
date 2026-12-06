package com.arox.agent.core.mcode.repair

import com.arox.agent.core.mcode.contract.AssertSource
import com.arox.agent.core.mcode.contract.ValidatorResult
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * [ErrorSignature] 测试（卷02 A2-15 / 卷03 A3-8）：两次只差路径 / 时间戳 / 随机 id / 行号 / 空白的同类故障
 * 必须归一到同一签名；kind 缺失记 UNKNOWN；failing_set 只含未通过的验证器。
 */
class ErrorSignatureTest {

    @Test
    fun `normalize strips unix paths iso timestamps uuids and file line numbers deterministically`() {
        val a = ErrorSignature.normalize(
            "TIMEOUT",
            "2026-12-05T09:12:03.123+08:00 E/Executor: waitForIdle timed out after 3000ms at /data/user/0/com.apex/files/ui.xml:142:7 (req=550e8400-e29b-41d4-a716-446655440000)",
        )
        val b = ErrorSignature.normalize(
            "TIMEOUT",
            "2026-12-06T10:00:00Z E/Executor: waitForIdle timed out after 3000ms at /data/user/1/com.apex/files/ui.xml:991:2 (req=6ba7b810-9dad-11d1-80b4-00c04fd430c8)",
        )
        assertEquals(a, b)
        assertEquals("TIMEOUT|<ts> E/Executor: waitForIdle timed out after 3000ms at <path>:<line> (req=<uuid>)", a)
        assertEquals(a, ErrorSignature.normalize("TIMEOUT", ErrorSignature.firstLine("\n   \n" + "2026-12-05T09:12:03.123+08:00 E/Executor: waitForIdle timed out after 3000ms at /data/user/0/com.apex/files/ui.xml:142:7 (req=550e8400-e29b-41d4-a716-446655440000)")))
    }

    @Test
    fun `normalize strips logcat timestamps hex ids pids and sdcard paths`() {
        val a = ErrorSignature.normalize(
            "IPC_ERROR",
            "12-05 09:12:03.123 E/Executor( 1234): TimeoutException: idle timeout req=0x7f3a9c2e at /sdcard/Download/a.png",
        )
        val b = ErrorSignature.normalize(
            "IPC_ERROR",
            "12-06 10:00:00.456 E/Executor( 9876): TimeoutException: idle timeout req=0x1a2b3c4d at /sdcard/Download/b.png",
        )
        assertEquals("<ts> E/Executor(<pid>): TimeoutException: idle timeout req=<hex> at <path>", a.substringAfter('|'))
        assertEquals(a, b)
    }

    @Test
    fun `normalize strips windows paths uris epoch millis digests and bare hex tokens`() {
        assertEquals("FILE_NOT_FOUND|Cannot open <path>", ErrorSignature.normalize("FILE_NOT_FOUND", "Cannot open C:\\Users\\z\\AppData\\Local\\Temp\\x.apk"))
        assertEquals("LOAD|failed to fetch <uri> for package <uri>", ErrorSignature.normalize("LOAD", "failed to fetch https://example.invalid/a/b?x=1 for package content://media/document/image%3A123"))
        assertEquals(
            "IDS|epoch <epoch_ms> digest <digest> hex <hex> token <hex>",
            ErrorSignature.normalize("IDS", "epoch 1703030400123 digest sha256:" + "ab".repeat(32) + " hex 0x7F3A9C2E token 7f3a9c2e7f3a9c2e"),
        )
        assertEquals("STABLE|keep small numbers 404 and 3000ms", ErrorSignature.normalize("STABLE", "keep small numbers 404 and 3000ms"))
    }

    @Test
    fun `normalize strips line numbers in every common form`() {
        assertEquals("ASSERT|assert failed at Foo.kt:<line>", ErrorSignature.normalize("ASSERT", "assert failed at Foo.kt:42"))
        assertEquals(ErrorSignature.normalize("ASSERT", "at Foo.kt:42"), ErrorSignature.normalize("ASSERT", "at Foo.kt:991"))
        assertEquals("ASSERT|ValueError: bad value, line <line>", ErrorSignature.normalize("ASSERT", "ValueError: bad value, line 123"))
        assertEquals("ASSERT|ValueError: bad value, line <line>", ErrorSignature.normalize("ASSERT", "ValueError: bad value, Line #7"))
        assertEquals("ASSERT|stack :<line>: mismatch", ErrorSignature.normalize("ASSERT", "stack :123: mismatch"))
        assertEquals("ASSERT|diff line <line> changed", ErrorSignature.normalize("ASSERT", "diff lines 10 - 20 changed"))
        assertEquals("ASSERT|diff line <line> changed", ErrorSignature.normalize("ASSERT", "diff lines 10 to 20 changed"))
        assertEquals("ASSERT|at a/b:12 col 7", ErrorSignature.normalize("ASSERT", "at a/b:12 col 7"))
    }

    @Test
    fun `normalize collapses whitespace and keeps the kind specific`() {
        assertEquals("X|too much whitespace here", ErrorSignature.normalize("X", "too   much\t\twhitespace\n here"))
        assertNotEquals(ErrorSignature.normalize("TIMEOUT", "boom"), ErrorSignature.normalize("IPC_ERROR", "boom"))
        assertEquals(ErrorSignature.normalize("TIMEOUT", "boom"), ErrorSignature.normalize("  TIMEOUT ", "boom"))
    }

    @Test
    fun `normalize uses UNKNOWN for a missing kind and keeps structure for empty lines`() {
        assertEquals("UNKNOWN|boom", ErrorSignature.normalize(null, "boom"))
        assertEquals("UNKNOWN|boom", ErrorSignature.normalize("", "boom"))
        assertEquals("UNKNOWN|boom", ErrorSignature.normalize("   ", "boom"))
        assertEquals("IPC_ERROR|", ErrorSignature.normalize("IPC_ERROR", null))
        assertEquals("IPC_ERROR|", ErrorSignature.normalize("IPC_ERROR", "   \n  "))
        assertEquals("A/B|boom", ErrorSignature.normalize("A|B", "boom"))
        assertEquals("UNKNOWN|", ErrorSignature.normalize(null, null))
    }

    @Test
    fun `firstLine returns the first non-blank line or null`() {
        assertNull(ErrorSignature.firstLine(null))
        assertNull(ErrorSignature.firstLine(""))
        assertNull(ErrorSignature.firstLine("  \n\n\t"))
        assertEquals("single", ErrorSignature.firstLine("single"))
        assertEquals(
            "NullPointerException: boom",
            ErrorSignature.firstLine("  \n  NullPointerException: boom\n\tat Foo.bar(Foo.kt:1)"),
        )
    }

    @Test
    fun `failingSet returns only the failing verifier names in order`() {
        val results = listOf(
            ValidatorResult(verifier = "validate.aci", passed = true),
            ValidatorResult(verifier = "validate.screen", passed = false, detail = "not on target screen"),
            ValidatorResult(verifier = "validate.build", passed = false),
            ValidatorResult(verifier = "validate.aci", passed = true, assertSource = AssertSource.USER_CONFIRMED),
        )
        val failing = ErrorSignature.failingSet(results)
        assertEquals(setOf("validate.screen", "validate.build"), failing)
        assertEquals(listOf("validate.screen", "validate.build"), failing.toList())
        assertTrue(ErrorSignature.failingSet(emptyList()).isEmpty())
        assertTrue(ErrorSignature.failingSet(results.filter { it.passed }).isEmpty())
    }
}

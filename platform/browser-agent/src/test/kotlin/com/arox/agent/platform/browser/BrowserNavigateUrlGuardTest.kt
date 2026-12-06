package com.arox.agent.platform.browser

import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Test

/**
 * #833：BrowserNavigate URL 危险 scheme 拦截契约锁。
 *
 * 浏览器工具语义 = 加载网页。与 IntentTools DeepLinkSchemeGuard（#460）同一名单：
 * 代码执行（javascript:/vbscript:）、本地触达（file:/content:）、组件穿透（intent:）、
 * 内嵌数据（data:）在工具边界结构化拒绝；host:port / 裸域名 / 未知链接型 scheme
 * 交由引擎层判定（guard 不越权）。
 */
class BrowserNavigateUrlGuardTest {

    @Test
    fun `web urls and bare domains pass`() {
        assertNull(BrowserAgentTools.navigateUrlGuard("https://example.com"))
        assertNull(BrowserAgentTools.navigateUrlGuard("http://localhost:8080/console"))
        assertNull(BrowserAgentTools.navigateUrlGuard("HTTPS://EXAMPLE.COM/PAGE"))
        // 裸域名：引擎自行补 https://（工具 description 契约）
        assertNull(BrowserAgentTools.navigateUrlGuard("example.com"))
        assertNull(BrowserAgentTools.navigateUrlGuard("  https://example.com  "))
    }

    @Test
    fun `executable and local-file schemes are blocked`() {
        assertNotNull(BrowserAgentTools.navigateUrlGuard("javascript:alert(1)"))
        assertNotNull(BrowserAgentTools.navigateUrlGuard("vbscript:msgbox(1)"))
        assertNotNull(BrowserAgentTools.navigateUrlGuard("data:text/html,<h1>x</h1>"))
        assertNotNull(BrowserAgentTools.navigateUrlGuard("file:///data/data/com.arox.agent/files/vault.json"))
        assertNotNull(BrowserAgentTools.navigateUrlGuard("content://com.android.providers.media/f/42"))
        assertNotNull(BrowserAgentTools.navigateUrlGuard("intent://evil/#Intent;action=android.intent.action.VIEW;end"))
    }

    @Test
    fun `scheme check is case insensitive`() {
        assertNotNull(BrowserAgentTools.navigateUrlGuard("JAVASCRIPT:alert(1)"))
        assertNotNull(BrowserAgentTools.navigateUrlGuard("File:///etc/passwd"))
        assertNotNull(BrowserAgentTools.navigateUrlGuard("INTENT://x"))
        assertNull(BrowserAgentTools.navigateUrlGuard("HtTp://example.com"))
    }

    @Test
    fun `degenerate inputs do not crash the guard`() {
        // 空串 / 无冒号 / 冒号在首位（无 scheme）/ 数字开头（端口误写形态）
        // → 交由引擎层报错，guard 不越权判定
        assertNull(BrowserAgentTools.navigateUrlGuard(""))
        assertNull(BrowserAgentTools.navigateUrlGuard("example.com:8080/path"))
        assertNull(BrowserAgentTools.navigateUrlGuard(":no-scheme"))
        assertNull(BrowserAgentTools.navigateUrlGuard("8080://weird"))
    }

    @Test
    fun `blocked message names the scheme and points to fix`() {
        val msg = BrowserAgentTools.navigateUrlGuard("javascript:alert(1)")!!
        assert(msg.contains("javascript"))
        assert(msg.contains("https")) // 指引模型改用完整 https:// 链接（可修复拒绝）
    }
}

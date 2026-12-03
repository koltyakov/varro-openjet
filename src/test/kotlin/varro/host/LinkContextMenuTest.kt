package varro.host

import org.junit.Assert.*
import org.junit.Test
import varro.protocol.Json

class LinkContextMenuTest {
    @Test fun `copies HTTP and HTTPS targets without rewriting query strings`() {
        for (url in listOf("http://localhost:3000", "https://example.com/docs?q=one&two=2", "HTTP://example.com", "http://[::1]:3000")) {
            assertTrue(isAllowedExternalUrl(url))
            assertEquals(listOf(LinkContextMenu("Copy link", url)), LinkContextMenu.items(
                Json.obj("webviewSection" to "varroExternalLink", "varroLinkUrl" to url)))
        }
    }

    @Test fun `copies full paths with spaces and Windows drive letters unchanged`() {
        for (path in listOf("/repo/src/shared/protocol.ts", "/repo/folder with spaces/file.ts", "C:/repo/src/App.tsx")) {
            assertEquals(listOf(LinkContextMenu("Copy path", path)), LinkContextMenu.items(
                Json.obj("webviewSection" to "varroFileLink", "varroFilePath" to path)))
        }
    }

    @Test fun `offers the complete Markdown quote alongside a nested link`() {
        val text = "Review `account`.\n\n- See [docs](https://example.com)"
        val quote = LinkContextMenu("Copy quote", text)
        assertEquals(listOf(quote), LinkContextMenu.items(Json.obj("varroQuoteText" to text)))
        assertEquals(listOf(LinkContextMenu("Copy link", "https://example.com"), quote), LinkContextMenu.items(
            Json.obj("webviewSection" to "varroExternalLink", "varroLinkUrl" to "https://example.com", "varroQuoteText" to text)))
        for (value in listOf(null, 42, "")) {
            assertTrue(LinkContextMenu.items(Json.obj("varroQuoteText" to value)).isEmpty())
        }
    }

    @Test fun `rejects unsafe links and malformed copy contexts`() {
        for (url in listOf("javascript:alert(1)", "file:///repo/file.ts", "http://", "https:///path", "not a URL")) {
            assertFalse(isAllowedExternalUrl(url))
            assertTrue(LinkContextMenu.items(Json.obj("webviewSection" to "varroExternalLink", "varroLinkUrl" to url)).isEmpty())
        }
        for (value in listOf(null, 42, "", " ")) {
            assertTrue(LinkContextMenu.items(Json.obj("webviewSection" to "varroExternalLink", "varroLinkUrl" to value)).isEmpty())
            assertTrue(LinkContextMenu.items(Json.obj("webviewSection" to "varroFileLink", "varroFilePath" to value)).isEmpty())
        }
        assertTrue(LinkContextMenu.items(null).isEmpty())
        assertTrue(LinkContextMenu.items(Json.obj()).isEmpty())
        assertTrue(LinkContextMenu.items(Json.obj("webviewSection" to "other", "varroFilePath" to "/repo/file.ts")).isEmpty())
    }

    @Test fun `opens links the webview accepts that java URI would reject`() {
        assertEquals("https://a.com/x?q=a%7Cb", externalBrowserUrl("https://a.com/x?q=a|b"))
        assertEquals("https://a.com/a%20b/%7Bid%7D?x=%5B1%5D#%5E", externalBrowserUrl("https://a.com/a b/{id}?x=[1]#^"))
        assertEquals("https://a.com/100%25", externalBrowserUrl("https://a.com/100%"))
        assertEquals("https://a.com/ok%20", externalBrowserUrl("https://a.com/ok%20"))
        assertEquals("http://[::1]:3000/p", externalBrowserUrl("http://[::1]:3000/p"))
        assertTrue(isAllowedExternalUrl("https://a.com/x?q=a|b"))
        assertEquals(listOf(LinkContextMenu("Copy link", "https://a.com/x?q=a|b")), LinkContextMenu.items(
            Json.obj("webviewSection" to "varroExternalLink", "varroLinkUrl" to "https://a.com/x?q=a|b")))
        assertNull(externalBrowserUrl("https://a.com/\nInjected"))
        assertNull(externalBrowserUrl("https://a.com/" + "\u0000"))
    }
}

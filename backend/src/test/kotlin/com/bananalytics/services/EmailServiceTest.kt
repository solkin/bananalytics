package com.bananalytics.services

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class EmailServiceTest {

    @Test fun `new version HTML escapes app name, version, release notes, and URL`() {
        val html = EmailService.renderNewVersionHtml(
            appName = """My <App> & "Friends" '1'""",
            versionDisplay = "1.0 <script>alert(1)</script>",
            releaseNotes = "Line 1\n<a href=\"https://evil.example\">Click</a>\r\nLine 3",
            distributionUrl = "https://bnn.example/apps/1?a=1&b=\"x\""
        )

        assertFalse(html.contains("<script>"))
        assertFalse(html.contains("<a href=\"https://evil.example\">"))
        assertTrue(html.contains("My &lt;App&gt; &amp; &quot;Friends&quot; &#39;1&#39;"))
        assertTrue(html.contains("1.0 &lt;script&gt;alert(1)&lt;/script&gt;"))
        assertTrue(html.contains("Line 1<br>&lt;a href=&quot;https://evil.example&quot;&gt;Click&lt;/a&gt;<br>Line 3"))
        assertTrue(html.contains("https://bnn.example/apps/1?a=1&amp;b=&quot;x&quot;"))
    }

    @Test fun `invitation HTML escapes app name, role, and URL`() {
        val html = EmailService.renderInvitationHtml(
            appName = "<img src=x onerror=alert(1)>",
            roleName = "Admin & Owner",
            inviteUrl = "https://bnn.example/register?invite=abc\"&x=<y>"
        )

        assertFalse(html.contains("<img src=x"))
        assertTrue(html.contains("&lt;img src=x onerror=alert(1)&gt;"))
        assertTrue(html.contains("Admin &amp; Owner"))
        assertTrue(html.contains("https://bnn.example/register?invite=abc&quot;&amp;x=&lt;y&gt;"))
    }

    @Test fun `sanitizeSubject strips line breaks`() {
        assertEquals("New version of App  Bcc: victim@example.com", EmailService.sanitizeSubject("New version of App\r\nBcc: victim@example.com\n"))
    }
}

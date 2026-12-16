package com.mbafford.notifire

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class CodesTest {
    private fun code(s: String) = Codes.find(s)

    @Test fun commonFormats() {
        assertEquals("482913", code("482913 is your verification code."))
        assertEquals("482913", code("Your Example code is 482913. Don't share it with anyone."))
        assertEquals("482913", code("Your verification code: 482-913"))
        assertEquals("482913", code("Your code is 482 913"))
        assertEquals("582913", code("G-582913 is your Google verification code."))
        assertEquals("1234", code("Your PIN is 1234"))
        assertEquals("12345678", code("Use 12345678 to sign in"))
        assertEquals("K7Q2PX", code("Your login code: K7Q2PX"))
        assertEquals("482913", code("<#> Your code is 482913\nFA+9qCX9VSu"))
    }

    @Test fun picksTheCodeNotOtherNumbers() {
        assertEquals("482913", code("Chase: Don't share this. Your one-time code is 482913. Call 800-935-9935 if you didn't request it."))
        assertEquals("739201", code("You spent $1234.56. Your verification code is 739201, valid for 10 minutes."))
        assertEquals("739201", code("Code 739201 expires at 10:45 on Dec 15, 2026"))
        assertEquals("739201", code("Your code is 739201. Visit https://example.com/help/123456 for help"))
    }

    @Test fun noCode() {
        assertNull(code("Your order 123456 has shipped"))
        assertNull(code("Running late, be there at 1830"))
        assertNull(code("Your code review is ready"))
        assertNull(code("Call me at 555-123-4567 about the login"))
        assertNull(code("Sign in to see your statement from Dec 2026"))
        assertNull(code(""))
    }

    @Test fun redactedPlaceholder() {
        assertTrue(Codes.isRedacted("Sensitive notification content hidden"))
    }

    @Test fun pretty() {
        assertEquals("482 913", Codes.pretty("482913"))
        assertEquals("1234 5678", Codes.pretty("12345678"))
        assertEquals("1234", Codes.pretty("1234"))
        assertEquals("K7Q2PX", Codes.pretty("K7Q2PX"))
    }
}

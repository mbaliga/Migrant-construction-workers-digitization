package org.bocw.platform.identity

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

class SignInSmsTest {
    @Test
    fun `every language names Ankita, has the code and the minutes, and fits one SMS`() {
        assertEquals(setOf("en", "te", "hi", "ur", "or", "bho", "kn", "ta"), SignInSms.LANGUAGES)
        val said = SignInSms.LANGUAGES.map { SignInSms.text("482913", 5, it) }
        assertEquals(said.size, said.toSet().size, "each in its own words")
        said.forEach { assertTrue("482913" in it && " 5 " in it && ':' in it, it) }
        SignInSms.LANGUAGES.forEach { l -> assertTrue(SignInSms.text("482913", 5, l).length <= if (l == "en") 160 else 70, "$l is ${SignInSms.text("482913", 5, l).length} letters") }
    }

    @Test
    fun `the language is the one the app was in, and English when it is not known`() {
        assertTrue(SignInSms.text("482913", 5, null).startsWith("Ankita: your code is 482913. It works for 5 minutes."))
        assertEquals(SignInSms.text("1", 5, "ur"), SignInSms.text("1", 5, "ur-IN, hi;q=0.8, en;q=0.5"))
        assertEquals(SignInSms.text("1", 5, "te"), SignInSms.text("1", 5, "fr, te;q=0.7, en;q=0.9".replace("en;q=0.9", "de;q=0.9")))
        assertEquals(SignInSms.text("1", 5, "en"), SignInSms.text("1", 5, "xx"))
        assertEquals(SignInSms.text("1", 5, "en"), SignInSms.text("1", 5, ";;;not a header"))
    }
}

package org.bocw.platform.eligibility

import java.time.LocalDate
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNotEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

class EligibilityMessagesTest {
    @Test
    fun `somebody who is 60 when the card ends is told about the pension, not to renew`() {
        val end = LocalDate.of(2027, 3, 5)
        for (l in listOf("en", "te", "hi", "bho", "kn", "ta", "or", "ur")) {
            val renew = EligibilityMessages.renewal(l, end, 1968); val pension = EligibilityMessages.renewal(l, end, 1967)
            assertEquals(renew, EligibilityMessages.renewal(l, end)); assertNotEquals(renew, pension)
            for (text in listOf(renew, pension)) assertTrue(text.startsWith("Ankita: ") && "05-03-2027" in text && "{" !in text, l)
        }
        assertTrue("pension" in EligibilityMessages.renewal("en", end, 1960) && "Renew it" !in EligibilityMessages.renewal("en", end, 1960))
    }
}

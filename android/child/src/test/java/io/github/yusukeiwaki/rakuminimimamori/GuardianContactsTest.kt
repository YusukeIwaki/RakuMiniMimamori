package io.github.yusukeiwaki.rakuminimimamori

import org.junit.Assert.assertEquals
import org.junit.Test

class GuardianContactsTest {
    @Test fun ordersAndLimitsGuardianRows() {
        assertEquals(emptyList<List<Int>>(), guardianRows(emptyList<Int>()))
        assertEquals(listOf(listOf(1)), guardianRows(listOf(1)))
        assertEquals(listOf(listOf(1, 2)), guardianRows(listOf(1, 2)))
        assertEquals(listOf(listOf(1, 2), listOf(3)), guardianRows(listOf(1, 2, 3)))
        val four = listOf(listOf(1, 2), listOf(3, 4))
        assertEquals(four, guardianRows(listOf(1, 2, 3, 4)))
        assertEquals(four, guardianRows(listOf(1, 2, 3, 4, 5)))
    }
}

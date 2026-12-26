package zw.co.unipay.payments

import org.junit.Assert.assertEquals
import org.junit.Test
import zw.co.unipay.payments.model.Money
import java.io.File
import java.math.BigDecimal

/** What the bank is asked for has to be the amount the customer was shown, to the cent. */
class MoneyCentsTest {
    @Test
    fun `every amount keeps its last cent`() {
        for (cents in 0L..500_000L) {
            val amount = BigDecimal.valueOf(cents, 2).toDouble()
            assertEquals("for $amount", cents, Money(amount, "USD").cents)
        }
    }

    @Test
    fun `a finer amount is rounded to the nearest cent, half a cent up`() {
        assertEquals(680L, Money(6.79644, "USD").cents)
        assertEquals(679L, Money(6.794, "USD").cents)
        assertEquals(101L, Money(1.005, "USD").cents)
        assertEquals(30L, Money(0.1 + 0.2, "USD").cents)
    }

    @Test
    fun `it is the amount that is shown`() {
        for (thousandths in 0L..50_000L) {
            val money = Money(BigDecimal.valueOf(thousandths, 3).toDouble(), "USD")
            assertEquals("for ${money.amount}", money.format(), "USD " + BigDecimal.valueOf(money.cents, 2).toPlainString())
        }
    }

    @Test
    fun `no other place makes cents by cutting`() {
        val cut = Regex("""\*\s*100(\.0)?\)\.to(Long|Int)\(\)""")
        val found = File("src/main/kotlin").walk().filter { it.extension == "kt" && cut.containsMatchIn(it.readText()) }.map { it.name }.toList()
        assertEquals(emptyList<String>(), found)
    }
}

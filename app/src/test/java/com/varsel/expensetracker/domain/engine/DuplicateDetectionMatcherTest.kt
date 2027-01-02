package com.varsel.expensetracker.domain.engine

import com.varsel.expensetracker.domain.model.Transaction
import com.varsel.expensetracker.domain.model.TransactionType
import com.varsel.expensetracker.parser.TransactionFingerprintGenerator
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Test
import java.time.LocalDate
import java.time.ZoneId

class DuplicateDetectionMatcherTest {

    private val zone: ZoneId = ZoneId.systemDefault()
    private val baseDayMillis: Long = LocalDate.of(2026, 3, 15)
        .atTime(12, 0)
        .atZone(zone)
        .toInstant()
        .toEpochMilli()

    private val fingerprintGenerator = TransactionFingerprintGenerator()

    private fun tx(
        id: Long = 0L,
        amount: Double = 250.0,
        type: TransactionType = TransactionType.EXPENSE,
        description: String = "Swiggy Order",
        rawDescription: String? = null,
        referenceNumber: String? = null,
        dateTimestamp: Long = baseDayMillis,
        accountId: String? = "acc_hdfc",
        fingerprint: String? = null
    ) = Transaction(
        id = id,
        amount = amount,
        type = type,
        description = description,
        category = "Dining & Food",
        dateTimestamp = dateTimestamp,
        referenceNumber = referenceNumber,
        transactionFingerprint = fingerprint,
        accountId = accountId,
        rawDescription = rawDescription
    )

    @Test
    fun `fingerprint is stable when intra-statement millisecond offset shifts`() {
        val firstImport = tx(
            dateTimestamp = baseDayMillis + 2_000L, // HDFC blockIndex = 2
            referenceNumber = "423512345678"
        )
        val overlappingReimport = tx(
            dateTimestamp = baseDayMillis + 19_000L, // HDFC blockIndex = 19
            referenceNumber = "  423512345678  "
        )

        assertEquals(
            fingerprintGenerator.generate(firstImport),
            fingerprintGenerator.generate(overlappingReimport)
        )
    }

    @Test
    fun `fingerprint differs for distinct references on same day and amount`() {
        val first = tx(referenceNumber = "UTR100001")
        val second = tx(referenceNumber = "UTR100002")

        assertNotEquals(
            fingerprintGenerator.generate(first),
            fingerprintGenerator.generate(second)
        )
    }

    @Test
    fun `legacy millisecond fingerprint row still caught via reference and description passes`() {
        val existingWithRef = tx(
            id = 1L,
            dateTimestamp = baseDayMillis + 1_000L,
            referenceNumber = "REF998877",
            description = "OLD-DESC",
            fingerprint = "legacy_ms_fp_1"
        )
        val existingNoRef = tx(
            id = 2L,
            dateTimestamp = baseDayMillis + 2_000L,
            referenceNumber = null,
            description = "Amazon Pay",
            rawDescription = "UPI/AMAZONPAY/INDIA",
            fingerprint = "legacy_ms_fp_2"
        )
        val incomingWithRef = tx(
            dateTimestamp = baseDayMillis + 15_000L,
            referenceNumber = "ref998877",
            description = "Updated Description",
            fingerprint = "new_day_fp_1"
        )
        val incomingNoRef = tx(
            dateTimestamp = baseDayMillis + 16_000L,
            referenceNumber = null,
            description = "Amazon",
            rawDescription = "UPI / AMAZONPAY / INDIA",
            fingerprint = "new_day_fp_2"
        )

        val flags = DuplicateDetectionMatcher.detectImportDuplicates(
            incoming = listOf(incomingWithRef, incomingNoRef),
            existing = listOf(existingWithRef, existingNoRef),
            existingFingerprints = setOf("legacy_ms_fp_1", "legacy_ms_fp_2"),
            zoneId = zone
        )

        assertArrayEquals(booleanArrayOf(true, true), flags)
    }

    @Test
    fun `distinct references on same day amount and description are not falsely flagged`() {
        val existing = listOf(
            tx(id = 1L, amount = 100.0, description = "Swiggy", referenceNumber = "UTR111111", fingerprint = "fp1")
        )
        val incoming = listOf(
            tx(amount = 100.0, description = "Swiggy", referenceNumber = "UTR222222", fingerprint = "fp2")
        )

        val flags = DuplicateDetectionMatcher.detectImportDuplicates(
            incoming = incoming,
            existing = existing,
            existingFingerprints = setOf("fp1"),
            zoneId = zone
        )

        assertArrayEquals(booleanArrayOf(false), flags)
    }

    @Test
    fun `multiset one-to-one matching handles repeated identical same-day purchases`() {
        val coffee = tx(amount = 50.0, description = "Cafe Coffee", fingerprint = "fp_coffee")

        // 0 existing + 2 incoming -> neither is duplicate
        assertArrayEquals(
            booleanArrayOf(false, false),
            DuplicateDetectionMatcher.detectImportDuplicates(
                incoming = listOf(coffee, coffee),
                existing = emptyList(),
                existingFingerprints = emptySet(),
                zoneId = zone
            )
        )

        // 1 existing + 2 incoming -> 1 duplicate, 1 new
        assertArrayEquals(
            booleanArrayOf(true, false),
            DuplicateDetectionMatcher.detectImportDuplicates(
                incoming = listOf(coffee, coffee),
                existing = listOf(coffee.copy(id = 10L)),
                existingFingerprints = setOf("fp_coffee"),
                zoneId = zone
            )
        )

        // 2 existing + 2 incoming -> both duplicate
        assertArrayEquals(
            booleanArrayOf(true, true),
            DuplicateDetectionMatcher.detectImportDuplicates(
                incoming = listOf(coffee, coffee),
                existing = listOf(coffee.copy(id = 10L), coffee.copy(id = 11L)),
                existingFingerprints = setOf("fp_coffee"),
                zoneId = zone
            )
        )
    }

    @Test
    fun `manual entry without accountId or fingerprint matches imported statement row`() {
        val manual = tx(
            id = 5L,
            amount = 499.0,
            description = "Uber",
            rawDescription = null,
            referenceNumber = null,
            accountId = null,
            fingerprint = null
        )
        val imported = tx(
            id = 0L,
            amount = 499.0,
            description = "Uber Trip Airport",
            rawDescription = "UPI/UBER/TRIP/12345",
            referenceNumber = "512345678901",
            accountId = "acc_icici",
            fingerprint = "fp_uber"
        )

        val flags = DuplicateDetectionMatcher.detectImportDuplicates(
            incoming = listOf(imported),
            existing = listOf(manual),
            existingFingerprints = emptySet(),
            zoneId = zone
        )

        assertArrayEquals(booleanArrayOf(true), flags)
    }

    @Test
    fun `canonicalType equates DEBIT with EXPENSE and CREDIT with INCOME`() {
        assertEquals("EXPENSE", DuplicateDetectionMatcher.canonicalType("DEBIT"))
        assertEquals("EXPENSE", DuplicateDetectionMatcher.canonicalType("expense"))
        assertEquals("INCOME", DuplicateDetectionMatcher.canonicalType("CREDIT"))
        assertEquals("INCOME", DuplicateDetectionMatcher.canonicalType("income"))
    }

    @Test
    fun `fingerprint fallback catches match when existing row is outside date range`() {
        val incoming = tx(
            amount = 800.0,
            description = "Electricity Bill",
            fingerprint = "fp_outside_window"
        )
        val flags = DuplicateDetectionMatcher.detectImportDuplicates(
            incoming = listOf(incoming),
            existing = emptyList(),
            existingFingerprints = setOf("fp_outside_window"),
            zoneId = zone
        )

        assertArrayEquals(booleanArrayOf(true), flags)
    }
}

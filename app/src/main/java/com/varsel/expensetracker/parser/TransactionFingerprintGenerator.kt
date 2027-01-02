package com.varsel.expensetracker.parser

import com.varsel.expensetracker.domain.engine.DuplicateDetectionMatcher
import com.varsel.expensetracker.domain.model.Transaction
import java.security.MessageDigest
import java.util.Locale
import javax.inject.Inject

class TransactionFingerprintGenerator @Inject constructor() {

    fun generate(transaction: Transaction): String {

        val reference = DuplicateDetectionMatcher.normalizeRef(transaction.referenceNumber)
        val dayKey = DuplicateDetectionMatcher.dayKey(transaction.dateTimestamp)
        val canonicalType = DuplicateDetectionMatcher.canonicalType(transaction.type.name)

        val normalizedDescription =
            normalizeDescription(transaction.description)

        val identitySource =
            if (reference.isNotEmpty()) {
                buildString {
                    append("REF=")
                    append(reference)
                    append("|DATE=")
                    append(dayKey)
                    append("|AMOUNT=")
                    append(formatAmount(transaction.amount))
                    append("|TYPE=")
                    append(canonicalType)
                }
            } else {
                buildString {
                    append("DATE=")
                    append(dayKey)
                    append("|AMOUNT=")
                    append(formatAmount(transaction.amount))
                    append("|TYPE=")
                    append(canonicalType)
                    append("|DESC=")
                    append(normalizedDescription)
                }
            }

        return sha256(identitySource)
    }

    private fun normalizeDescription(
        description: String
    ): String {

        return description
            .trim()
            .uppercase(Locale.ENGLISH)
            .replace(Regex("\\s+"), " ")
    }

    private fun formatAmount(
        amount: Double
    ): String {

        return String.format(
            Locale.US,
            "%.2f",
            amount
        )
    }

    private fun sha256(
        value: String
    ): String {

        val digest =
            MessageDigest.getInstance("SHA-256")

        val hash =
            digest.digest(
                value.toByteArray(Charsets.UTF_8)
            )

        return hash.joinToString("") {
            "%02x".format(Locale.ROOT, it)
        }
    }
}

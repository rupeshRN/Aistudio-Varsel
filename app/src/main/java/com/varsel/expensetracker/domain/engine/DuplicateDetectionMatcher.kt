package com.varsel.expensetracker.domain.engine

import com.varsel.expensetracker.domain.model.Transaction
import java.time.Instant
import java.time.ZoneId
import java.util.Locale
import kotlin.math.roundToLong

object DuplicateDetectionMatcher {

    private data class CoreKey(
        val dayKey: String,
        val amountCents: Long,
        val canonicalType: String
    )

    private data class RefKey(
        val core: CoreKey,
        val normalizedRef: String
    )

    fun canonicalType(rawType: String): String {
        return when (rawType.trim().uppercase(Locale.ENGLISH)) {
            "DEBIT", "EXPENSE" -> "EXPENSE"
            "CREDIT", "INCOME" -> "INCOME"
            else -> rawType.trim().uppercase(Locale.ENGLISH)
        }
    }

    fun amountCents(amount: Double): Long {
        return (amount * 100.0).roundToLong()
    }

    fun dayKey(timestamp: Long, zoneId: ZoneId = ZoneId.systemDefault()): String {
        return Instant.ofEpochMilli(timestamp).atZone(zoneId).toLocalDate().toString()
    }

    fun normalizeRef(ref: String?): String {
        return ref?.trim()
            ?.uppercase(Locale.ENGLISH)
            ?.replace(Regex("\\s+"), " ")
            .orEmpty()
    }

    fun normalizeText(text: String?): String {
        return text?.lowercase(Locale.ENGLISH)
            ?.replace(Regex("[^a-z0-9]"), "")
            ?.trim()
            .orEmpty()
    }

    fun accountsCompatible(a: String?, b: String?): Boolean {
        val na = a?.trim().orEmpty()
        val nb = b?.trim().orEmpty()
        return na.isEmpty() || nb.isEmpty() || na == nb
    }

    fun refsConflict(a: String?, b: String?): Boolean {
        val na = normalizeRef(a)
        val nb = normalizeRef(b)
        return na.isNotEmpty() && nb.isNotEmpty() && na != nb
    }

    fun areDescriptionsSimilar(a: String?, b: String?): Boolean {
        val da = normalizeText(a)
        val db = normalizeText(b)
        if (da.isEmpty() || db.isEmpty()) return false
        if (da == db) return true
        val minLen = minOf(da.length, db.length)
        if (minLen >= 6 && da.take(6) == db.take(6)) return true
        if (minLen >= 4 && (da.contains(db) || db.contains(da))) return true
        return false
    }

    /**
     * Flags each incoming transaction as duplicate or new using O(N + M) indexed matching
     * with 1-to-1 consumption of existing transactions (multiset semantics).
     *
     * Pass 1: Exact non-blank transactionFingerprint (account-compatible).
     *         Falls back to [existingFingerprints] only when that fingerprint is absent from [existing]
     *         (for example, timezone shifts across the query window boundary).
     * Pass 2: Same calendar day, amount (cents), canonical type, compatible account, and normalized ref.
     * Pass 3: Same calendar day, amount (cents), canonical type, compatible account, no conflicting ref,
     *         matching rawDescription, matching cleaned description (when rawDescription doesn't conflict),
     *         or similar description against a manual (non-imported) entry.
     */
    fun detectImportDuplicates(
        incoming: List<Transaction>,
        existing: List<Transaction>,
        existingFingerprints: Set<String> = emptySet(),
        zoneId: ZoneId = ZoneId.systemDefault()
    ): BooleanArray {
        val flags = BooleanArray(incoming.size)
        if (incoming.isEmpty()) return flags

        val usedExisting = BooleanArray(existing.size)
        val incomingCores = Array(incoming.size) { i ->
            val tx = incoming[i]
            CoreKey(
                dayKey = dayKey(tx.dateTimestamp, zoneId),
                amountCents = amountCents(tx.amount),
                canonicalType = canonicalType(tx.type.name)
            )
        }
        val incomingRefs = Array(incoming.size) { i -> normalizeRef(incoming[i].referenceNumber) }
        val incomingDescs = Array(incoming.size) { i -> normalizeText(incoming[i].description) }
        val incomingRawDescs = Array(incoming.size) { i -> normalizeText(incoming[i].rawDescription) }

        val existingByFingerprint = HashMap<String, MutableList<Int>>()
        val existingByRefKey = HashMap<RefKey, MutableList<Int>>()
        val existingByCoreKey = HashMap<CoreKey, MutableList<Int>>()
        val existingRefs = Array(existing.size) { i -> normalizeRef(existing[i].referenceNumber) }
        val existingDescs = Array(existing.size) { i -> normalizeText(existing[i].description) }
        val existingRawDescs = Array(existing.size) { i -> normalizeText(existing[i].rawDescription) }

        for (j in existing.indices) {
            val ex = existing[j]
            val fp = ex.transactionFingerprint?.trim()
            if (!fp.isNullOrEmpty()) {
                existingByFingerprint.getOrPut(fp) { mutableListOf() }.add(j)
            }
            val core = CoreKey(
                dayKey = dayKey(ex.dateTimestamp, zoneId),
                amountCents = amountCents(ex.amount),
                canonicalType = canonicalType(ex.type.name)
            )
            existingByCoreKey.getOrPut(core) { mutableListOf() }.add(j)
            val ref = existingRefs[j]
            if (ref.isNotEmpty()) {
                existingByRefKey.getOrPut(RefKey(core, ref)) { mutableListOf() }.add(j)
            }
        }

        // Pass 1: Exact fingerprint match
        for (i in incoming.indices) {
            val inc = incoming[i]
            val fp = inc.transactionFingerprint?.trim()
            if (fp.isNullOrEmpty()) continue

            val candidates = existingByFingerprint[fp]
            if (candidates != null) {
                val matchIdx = candidates.firstOrNull { idx ->
                    !usedExisting[idx] && accountsCompatible(inc.accountId, existing[idx].accountId)
                }
                if (matchIdx != null) {
                    usedExisting[matchIdx] = true
                    flags[i] = true
                }
            } else if (fp in existingFingerprints) {
                flags[i] = true
            }
        }

        // Pass 2: Same day + amount + canonical type + compatible account + normalized ref
        for (i in incoming.indices) {
            if (flags[i]) continue
            val ref = incomingRefs[i]
            if (ref.isEmpty()) continue
            val inc = incoming[i]
            val candidates = existingByRefKey[RefKey(incomingCores[i], ref)] ?: continue
            val matchIdx = candidates.firstOrNull { idx ->
                !usedExisting[idx] && accountsCompatible(inc.accountId, existing[idx].accountId)
            }
            if (matchIdx != null) {
                usedExisting[matchIdx] = true
                flags[i] = true
            }
        }

        // Pass 3: Same day + amount + canonical type + compatible account + non-conflicting ref
        // Prefer exact rawDescription/description matches before fuzzy manual-entry matching.
        for (i in incoming.indices) {
            if (flags[i]) continue
            val inc = incoming[i]
            val candidates = existingByCoreKey[incomingCores[i]] ?: continue
            val incRef = incomingRefs[i]
            val incDesc = incomingDescs[i]
            val incRaw = incomingRawDescs[i]

            var exactMatchIdx: Int? = null
            var manualFuzzyIdx: Int? = null

            for (idx in candidates) {
                if (usedExisting[idx]) continue
                val ex = existing[idx]
                if (!accountsCompatible(inc.accountId, ex.accountId)) continue
                val exRef = existingRefs[idx]
                if (incRef.isNotEmpty() && exRef.isNotEmpty() && incRef != exRef) continue

                val exRaw = existingRawDescs[idx]
                val exDesc = existingDescs[idx]

                val bothHaveRaw = incRaw.isNotEmpty() && exRaw.isNotEmpty()
                if (bothHaveRaw) {
                    if (incRaw == exRaw) {
                        exactMatchIdx = idx
                        break
                    }
                    // Distinct raw narrations on the same day likely represent separate purchases
                    continue
                }

                if (incDesc.isNotEmpty() && exDesc.isNotEmpty() && incDesc == exDesc) {
                    exactMatchIdx = idx
                    break
                }

                if (manualFuzzyIdx == null && !ex.isImported) {
                    val similarToDesc = areDescriptionsSimilar(inc.description, ex.description)
                    val similarToRaw = areDescriptionsSimilar(inc.rawDescription, ex.description)
                    if (similarToDesc || similarToRaw) {
                        manualFuzzyIdx = idx
                    }
                }
            }

            val chosenIdx = exactMatchIdx ?: manualFuzzyIdx
            if (chosenIdx != null) {
                usedExisting[chosenIdx] = true
                flags[i] = true
            }
        }

        return flags
    }
}

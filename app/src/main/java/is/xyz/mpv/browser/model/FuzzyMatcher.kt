package `is`.xyz.mpv.browser.model

import java.text.Normalizer

object FuzzyMatcher {
    private val COMBINING_MARKS = Regex("\\p{Mn}+")
    private val WHITESPACE = Regex("\\s+")

    private const val LENGTH_PENALTY_DIVISOR = 4
    private const val EXACT_BASE_SCORE = 100
    private const val EXACT_BOUNDARY_BONUS = 25
    private const val EXACT_CHAR_WEIGHT = 8
    private const val SUBSEQ_CHAR_SCORE = 10
    private const val SUBSEQ_BOUNDARY_BONUS = 12
    private const val CONSECUTIVE_MATCH_BONUS = 14
    private const val MAX_GAP_PENALTY = 8
    private const val MAX_LEADING_OFFSET_PENALTY = 12

    fun normalize(text: String): String {
        if (text.isEmpty()) return ""
        val decomposed = Normalizer.normalize(text, Normalizer.Form.NFD)
        return COMBINING_MARKS.replace(decomposed, "").lowercase()
    }

    fun score(query: String, candidate: String): Int? {
        val normQuery = normalize(query).trim()
        if (normQuery.isEmpty()) return 0
        val normCandidate = normalize(candidate)
        if (normCandidate.isEmpty()) return null

        val terms = normQuery.split(WHITESPACE).filter { it.isNotEmpty() }
        var totalScore = 0
        for (term in terms) {
            val termScore = scoreTerm(term, normCandidate) ?: return null
            totalScore += termScore
        }
        return totalScore - (normCandidate.length / LENGTH_PENALTY_DIVISOR)
    }

    private fun scoreTerm(term: String, candidate: String): Int? {
        val exactIdx = candidate.indexOf(term)
        if (exactIdx >= 0) {
            val boundaryBonus = if (exactIdx == 0 || isWordBoundary(candidate[exactIdx - 1])) EXACT_BOUNDARY_BONUS else 0
            return EXACT_BASE_SCORE + boundaryBonus + (term.length * EXACT_CHAR_WEIGHT) - exactIdx
        }

        var score = 0
        var cIdx = 0
        var prevMatchIdx = -1
        for (qIdx in term.indices) {
            val ch = term[qIdx]
            var found = -1
            var fallback = -1
            var scan = cIdx
            while (scan < candidate.length) {
                if (candidate[scan] == ch) {
                    if (fallback < 0) fallback = scan
                    if (scan == 0 || isWordBoundary(candidate[scan - 1]) || scan == prevMatchIdx + 1) {
                        found = scan
                        break
                    }
                }
                scan++
            }
            val matchedAt = if (found >= 0) found else fallback
            if (matchedAt < 0) return null

            score += SUBSEQ_CHAR_SCORE
            if (matchedAt == 0 || isWordBoundary(candidate[matchedAt - 1])) {
                score += SUBSEQ_BOUNDARY_BONUS
            }
            if (prevMatchIdx >= 0) {
                val gap = matchedAt - prevMatchIdx - 1
                if (gap == 0) {
                    score += CONSECUTIVE_MATCH_BONUS
                } else {
                    score -= gap.coerceAtMost(MAX_GAP_PENALTY)
                }
            } else {
                score -= matchedAt.coerceAtMost(MAX_LEADING_OFFSET_PENALTY)
            }
            prevMatchIdx = matchedAt
            cIdx = matchedAt + 1
        }
        return score
    }

    private fun isWordBoundary(ch: Char): Boolean =
        ch == ' ' || ch == '.' || ch == '_' || ch == '-' || ch == '/' || ch == '(' || ch == '['
}

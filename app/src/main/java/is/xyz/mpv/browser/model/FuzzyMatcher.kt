package `is`.xyz.mpv.browser.model

import java.text.Normalizer

object FuzzyMatcher {
    private val COMBINING_MARKS = Regex("\\p{Mn}+")

    fun normalize(text: String): String {
        if (text.isEmpty()) return ""
        val decomposed = Normalizer.normalize(text, Normalizer.Form.NFD)
        return COMBINING_MARKS.replace(decomposed, "").lowercase()
    }

    /**
     * Returns a match score (higher is better), or null if [query] does not fuzzy-match [candidate].
     * All whitespace-separated query tokens must match [candidate] as ordered subsequences.
     */
    fun score(query: String, candidate: String): Int? {
        val normQuery = normalize(query).trim()
        if (normQuery.isEmpty()) return 0
        val normCandidate = normalize(candidate)
        if (normCandidate.isEmpty()) return null

        val terms = normQuery.split(Regex("\\s+")).filter { it.isNotEmpty() }
        var totalScore = 0
        for (term in terms) {
            val termScore = scoreTerm(term, normCandidate) ?: return null
            totalScore += termScore
        }
        return totalScore - (normCandidate.length / 4)
    }

    private fun scoreTerm(term: String, candidate: String): Int? {
        val exactIdx = candidate.indexOf(term)
        if (exactIdx >= 0) {
            val boundaryBonus = if (exactIdx == 0 || isWordBoundary(candidate[exactIdx - 1])) 25 else 0
            return 100 + boundaryBonus + (term.length * 8) - exactIdx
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

            score += 10
            if (matchedAt == 0 || isWordBoundary(candidate[matchedAt - 1])) {
                score += 12
            }
            if (prevMatchIdx >= 0) {
                val gap = matchedAt - prevMatchIdx - 1
                if (gap == 0) {
                    score += 14
                } else {
                    score -= gap.coerceAtMost(8)
                }
            } else {
                score -= matchedAt.coerceAtMost(12)
            }
            prevMatchIdx = matchedAt
            cIdx = matchedAt + 1
        }
        return score
    }

    private fun isWordBoundary(ch: Char): Boolean =
        ch == ' ' || ch == '.' || ch == '_' || ch == '-' || ch == '/' || ch == '(' || ch == '['
}

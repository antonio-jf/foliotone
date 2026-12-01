package com.linguareader

import java.text.Normalizer

/**
 * Finds passages that resemble a remembered phrase, even when words are misspelled, inflected
 * differently, missing, added or slightly reordered. Case and accents are ignored.
 *
 * Every word of the book is compared once per query word (by spelling distance and shared stem),
 * then short windows of the text are scored by how many query words they contain, weighted so that
 * long words count more than articles, with a bonus for keeping the query's order.
 */
object FuzzySearch {
    /** A passage: [start]..[end] are characters of page [page] of section [section]; [score] is 0..1. */
    data class Match(val section: Int, val page: Int, val start: Int, val end: Int, val score: Double)

    private class Token(val id: Int, val page: Int, val start: Int, val end: Int)

    private val WORD = Regex("[\\p{L}\\p{N}]+")
    private val MARKS = Regex("\\p{M}+")

    fun fold(value: String): String =
        MARKS.replace(Normalizer.normalize(value.lowercase(), Normalizer.Form.NFD), "")

    /** Words of [text], folded. */
    fun words(text: String): List<String> = WORD.findAll(text).map { fold(it.value) }.toList()

    /**
     * Passages of [sections] (each a list of page texts) that resemble [query], best first.
     * [isCancelled] is checked between sections so a new search can stop an old one.
     */
    fun search(
        sections: List<List<String>>,
        query: String,
        limit: Int = 30,
        isCancelled: () -> Boolean = { false },
    ): List<Match> {
        val q = words(query)
        if (q.isEmpty()) return emptyList()
        val weights = DoubleArray(q.size) { weight(q[it]) }
        val total = weights.sum()
        val minScore = when (q.size) { 1 -> 0.7; 2 -> 0.6; 3 -> 0.5; else -> 0.45 }
        val window = q.size + maxOf(2, q.size / 2)

        val ids = HashMap<String, Int>()
        val sims = ArrayList<DoubleArray>() // per word id: similarity to each query word
        val candidates = ArrayList<Pair<Match, IntRange>>() // match and its token span, per section
        val accepted = ArrayList<Match>()

        for ((s, pages) in sections.withIndex()) {
            if (isCancelled()) return emptyList()
            val tokens = ArrayList<Token>()
            for ((p, text) in pages.withIndex()) for (m in WORD.findAll(text)) {
                val word = fold(m.value)
                val id = ids.getOrPut(word) {
                    sims += DoubleArray(q.size) { similarity(word, q[it]) }
                    sims.size - 1
                }
                tokens += Token(id, p, m.range.first, m.range.last + 1)
            }
            candidates.clear()
            for (a in tokens.indices) {
                val anchor = sims[tokens[a].id]
                if (anchor.none { it > 0.0 }) continue
                val end = minOf(a + window, tokens.size)
                val (score, span) = scoreWindow(tokens, a, end, sims, weights, total) ?: continue
                if (score < minScore) continue
                val first = tokens[span.first]
                val last = tokens[span.last]
                val pageLength = pages[first.page].length
                val stop = if (last.page == first.page) last.end else pageLength
                candidates += Match(s, first.page, first.start, stop, score) to span
            }
            // Overlapping windows describe the same passage: keep the best of each.
            candidates.sortWith(compareByDescending<Pair<Match, IntRange>> { it.first.score }.thenBy { it.second.first })
            val taken = ArrayList<IntRange>()
            for ((match, span) in candidates) {
                if (taken.any { it.first <= span.last && span.first <= it.last }) continue
                taken += span
                accepted += match
            }
        }
        return accepted.sortedWith(compareByDescending<Match> { it.score }
            .thenBy { it.section }.thenBy { it.page }.thenBy { it.start }).take(limit)
    }

    /** Short words (articles, prepositions) say little about where a passage is. */
    private fun weight(word: String) = when {
        word.length <= 2 -> 0.4
        word.length == 3 -> 0.7
        else -> 1.0
    }

    /**
     * Best score for tokens [from] until [to]: the larger of an in-order alignment and a slightly
     * discounted any-order one. Returns the score and the span of matched tokens.
     */
    private fun scoreWindow(
        tokens: List<Token>, from: Int, to: Int, sims: List<DoubleArray>,
        weights: DoubleArray, total: Double,
    ): Pair<Double, IntRange>? {
        val n = weights.size
        val w = to - from
        // In order: best[i][j] = top weighted similarity using query words < i and window words < j.
        val best = Array(n + 1) { DoubleArray(w + 1) }
        for (i in 1..n) for (j in 1..w) {
            val pair = best[i - 1][j - 1] + weights[i - 1] * sims[tokens[from + j - 1].id][i - 1]
            best[i][j] = maxOf(best[i - 1][j], best[i][j - 1], pair)
        }
        var i = n; var j = w
        var lo = Int.MAX_VALUE; var hi = -1
        while (i > 0 && j > 0) {
            val sim = sims[tokens[from + j - 1].id][i - 1]
            when {
                best[i][j] == best[i - 1][j] -> i--
                best[i][j] == best[i][j - 1] -> j--
                else -> {
                    if (sim > 0) { lo = minOf(lo, from + j - 1); hi = maxOf(hi, from + j - 1) }
                    i--; j--
                }
            }
        }
        val ordered = best[n][w] / total

        // Any order: each query word takes its best unused window word, most informative words first.
        val used = BooleanArray(w)
        var unordered = 0.0
        var ulo = Int.MAX_VALUE; var uhi = -1
        for (qi in weights.indices.sortedByDescending { weights[it] }) {
            var pick = -1; var top = 0.0
            for (k in 0 until w) {
                val sim = sims[tokens[from + k].id][qi]
                if (!used[k] && sim > top) { top = sim; pick = k }
            }
            if (pick < 0) continue
            used[pick] = true
            unordered += weights[qi] * top
            ulo = minOf(ulo, from + pick); uhi = maxOf(uhi, from + pick)
        }
        unordered = unordered / total * 0.85

        return when {
            hi >= 0 && ordered >= unordered -> ordered to (lo..hi)
            uhi >= 0 -> unordered to (ulo..uhi)
            else -> null
        }
    }

    /** 1 for the same word; partial credit for typos and shared stems ("sembra"/"sembrava"); else 0. */
    fun similarity(a: String, b: String): Double {
        if (a == b) return 1.0
        if (minOf(a.length, b.length) <= 2) return 0.0
        val longest = maxOf(a.length, b.length)
        val edit = 1.0 - levenshtein(a, b, longest).toDouble() / longest
        var prefix = 0
        while (prefix < minOf(a.length, b.length) && a[prefix] == b[prefix]) prefix++
        val stem = if (prefix >= 4) 0.6 + 0.4 * prefix / longest else 0.0
        val score = maxOf(edit, stem)
        return if (score >= 0.7) score.coerceAtMost(0.95) else 0.0
    }

    private fun levenshtein(a: String, b: String, cap: Int): Int {
        if (kotlin.math.abs(a.length - b.length) >= cap) return cap
        var previous = IntArray(b.length + 1) { it }
        var current = IntArray(b.length + 1)
        for (i in 1..a.length) {
            current[0] = i
            for (j in 1..b.length) {
                val cost = if (a[i - 1] == b[j - 1]) 0 else 1
                current[j] = minOf(previous[j] + 1, current[j - 1] + 1, previous[j - 1] + cost)
            }
            val swap = previous; previous = current; current = swap
        }
        return previous[b.length]
    }
}

package app.remotetv.shared.ai

/**
 * Port of the parts of Python's `difflib` the brain uses: `SequenceMatcher(None, a, b).ratio()`
 * and `get_close_matches`. Same matching-block algorithm (incl. autojunk for len(b) >= 200), so
 * ratios and tie-breaks are identical to CPython for BMP strings.
 */
object Difflib {
    fun ratio(a: String, b: String): Double {
        val la = a.length
        val lb = b.length
        if (la + lb == 0) return 1.0
        return 2.0 * matches(a, b) / (la + lb)
    }

    private fun matches(a: String, b: String): Int {
        val n = b.length
        val b2j = HashMap<Char, MutableList<Int>>()
        for (j in 0 until n) b2j.getOrPut(b[j]) { mutableListOf() }.add(j)
        if (n >= 200) {
            val ntest = n / 100 + 1
            b2j.entries.removeAll { it.value.size > ntest }
        }
        var total = 0
        val queue = ArrayDeque<IntArray>()
        queue.addLast(intArrayOf(0, a.length, 0, n))
        while (queue.isNotEmpty()) {
            val (alo, ahi, blo, bhi) = queue.removeLast()
            val m = longest(a, b, b2j, alo, ahi, blo, bhi)
            val i = m[0]; val j = m[1]; val k = m[2]
            if (k > 0) {
                total += k
                if (alo < i && blo < j) queue.addLast(intArrayOf(alo, i, blo, j))
                if (i + k < ahi && j + k < bhi) queue.addLast(intArrayOf(i + k, ahi, j + k, bhi))
            }
        }
        return total
    }

    private fun longest(a: String, b: String, b2j: Map<Char, List<Int>>, alo: Int, ahi: Int, blo: Int, bhi: Int): IntArray {
        var besti = alo; var bestj = blo; var bestsize = 0
        var j2len = HashMap<Int, Int>()
        for (i in alo until ahi) {
            val newj2len = HashMap<Int, Int>()
            for (j in b2j[a[i]] ?: emptyList()) {
                if (j < blo) continue
                if (j >= bhi) break
                val k = (j2len[j - 1] ?: 0) + 1
                newj2len[j] = k
                if (k > bestsize) { besti = i - k + 1; bestj = j - k + 1; bestsize = k }
            }
            j2len = newj2len
        }
        while (besti > alo && bestj > blo && a[besti - 1] == b[bestj - 1]) { besti--; bestj--; bestsize++ }
        while (besti + bestsize < ahi && bestj + bestsize < bhi && a[besti + bestsize] == b[bestj + bestsize]) bestsize++
        return intArrayOf(besti, bestj, bestsize)
    }

    /** `difflib.get_close_matches(word, possibilities, n, cutoff)`: best first, ties -> larger string first. */
    fun getCloseMatches(word: String, possibilities: Collection<String>, n: Int = 3, cutoff: Double = 0.6): List<String> {
        val scored = possibilities.map { ratio(it, word) to it }.filter { it.first >= cutoff }
        return scored.sortedWith(compareByDescending<Pair<Double, String>> { it.first }.thenByDescending { it.second })
            .take(n).map { it.second }
    }
}

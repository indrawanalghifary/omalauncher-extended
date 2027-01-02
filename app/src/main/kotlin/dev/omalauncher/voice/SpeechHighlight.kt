package dev.omalauncher.voice

data class SpeechHighlight(
    val spokenText: String,
    val start: Int,
    val end: Int,
    val isChunk: Boolean = false,
)

object SpeechHighlighter {
    private val wordRegex = Regex("""[\p{L}\p{N}']+""")

    fun findRange(
        displayText: String,
        highlight: SpeechHighlight?,
    ): IntRange? {
        if (displayText.isEmpty() || highlight == null) return null
        val spoken = highlight.spokenText
        if (spoken.isEmpty()) return null
        if (highlight.isChunk) return findChunkRange(displayText, spoken)

        val safeStart = highlight.start.coerceIn(0, spoken.length)
        val safeEnd = highlight.end.coerceIn(safeStart, spoken.length)
        if (safeEnd <= safeStart) return null

        val directIdx = displayText.indexOf(spoken, ignoreCase = true)
        if (directIdx >= 0) {
            val mappedStart = directIdx + safeStart
            val mappedEnd = (directIdx + safeEnd).coerceAtMost(displayText.length)
            if (mappedEnd > mappedStart) return mappedStart until mappedEnd
        }

        val targetRaw = spoken.substring(safeStart, safeEnd)
        val targetNorm = normalizeWord(targetRaw)
        if (targetNorm.isEmpty()) return null

        val displayWords = wordRegex.findAll(displayText).toList()
        if (displayWords.isEmpty()) return null

        val spokenWords = wordRegex.findAll(spoken).toList()
        val targetSpokenIdx =
            spokenWords.indexOfFirst { match ->
                match.range.first <= safeStart && safeStart <= match.range.last + 1
            }.let { idx ->
                if (idx >= 0) idx else spokenWords.indexOfFirst { normalizeWord(it.value) == targetNorm }.coerceAtLeast(0)
            }

        val ratio =
            if (spokenWords.size > 1) {
                targetSpokenIdx.toDouble() / (spokenWords.size - 1).toDouble()
            } else {
                0.0
            }
        val approxIdx = (ratio * (displayWords.size - 1)).toInt().coerceIn(0, displayWords.lastIndex)

        var bestIdx = -1
        var bestDist = Int.MAX_VALUE
        for (i in displayWords.indices) {
            val dw = normalizeWord(displayWords[i].value)
            if (dw == targetNorm) {
                val dist = kotlin.math.abs(i - approxIdx)
                if (dist < bestDist) {
                    bestDist = dist
                    bestIdx = i
                }
            }
        }
        if (bestIdx >= 0) return displayWords[bestIdx].range

        for (i in displayWords.indices) {
            val dw = normalizeWord(displayWords[i].value)
            if (dw.contains(targetNorm) || targetNorm.contains(dw)) {
                val dist = kotlin.math.abs(i - approxIdx)
                if (dist < bestDist) {
                    bestDist = dist
                    bestIdx = i
                }
            }
        }
        return if (bestIdx >= 0) displayWords[bestIdx].range else null
    }

    fun findChunkRange(
        displayText: String,
        chunkText: String,
    ): IntRange? {
        val directIdx = displayText.indexOf(chunkText, ignoreCase = true)
        if (directIdx >= 0) {
            return directIdx until (directIdx + chunkText.length).coerceAtMost(displayText.length)
        }
        val chunkWords = wordRegex.findAll(chunkText).map { normalizeWord(it.value) }.filter { it.isNotEmpty() }.toList()
        if (chunkWords.isEmpty()) return null
        val displayWords = wordRegex.findAll(displayText).toList()
        if (displayWords.isEmpty()) return null

        val first = chunkWords.first()
        val last = chunkWords.last()
        val startMatch = displayWords.firstOrNull { normalizeWord(it.value) == first } ?: return null
        val startIdx = displayWords.indexOf(startMatch)
        val endMatch = displayWords.drop(startIdx).firstOrNull { normalizeWord(it.value) == last } ?: startMatch
        return startMatch.range.first..endMatch.range.last
    }

    fun wordRangeAtFraction(
        text: String,
        fraction: Float,
    ): IntRange? {
        val words = wordRegex.findAll(text).toList()
        if (words.isEmpty()) return null
        if (words.size == 1) return words[0].range
        val clamped = fraction.coerceIn(0f, 1f)
        val weights = DoubleArray(words.size)
        var total = 0.0
        for (i in words.indices) {
            val m = words[i]
            val after = text.getOrNull(m.range.last + 1)
            val pause =
                when (after) {
                    '.', '!', '?', '\n' -> 3.0
                    ',', ';', ':' -> 1.6
                    else -> 0.6
                }
            val w = m.value.length.toDouble().coerceAtLeast(1.0) + pause
            weights[i] = w
            total += w
        }
        if (total <= 0.0) return words.first().range
        val target = clamped.toDouble() * total
        var acc = 0.0
        for (i in words.indices) {
            acc += weights[i]
            if (acc >= target) return words[i].range
        }
        return words.last().range
    }

    fun matchesEntry(
        entryText: String,
        highlight: SpeechHighlight?,
    ): Boolean {
        if (entryText.isBlank() || highlight == null) return false
        return findRange(entryText, highlight) != null
    }

    private fun normalizeWord(raw: String): String =
        wordRegex.find(raw)?.value?.lowercase().orEmpty()
}

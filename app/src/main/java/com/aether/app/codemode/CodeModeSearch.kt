package com.aether.app.codemode

import kotlin.math.ln

object CodeModeSearch {
    private const val ROOT_PREFIX = "tools."
    private const val NAME_WEIGHT = 3.0
    private const val NAMESPACE_WEIGHT = 2.0
    private const val DESCRIPTION_WEIGHT = 1.0
    private const val PARAMETER_WEIGHT = 0.3
    private const val K1 = 1.2
    private const val BREVITY_BOOST = 0.5
    private const val PREFIX_WEIGHT = 0.3
    private const val PREFIX_MIN_LENGTH = 4

    private val camelBoundary = Regex("(?<=[a-z0-9])(?=[A-Z])")
    private val nonAlphanumeric = Regex("[^A-Za-z0-9]+")
    private val parameterName = Regex("""([A-Za-z_$][A-Za-z0-9_$]*)\??\s*:""")

    private class Doc(val entry: CodeToolEntry, val weights: Map<String, Double>, val nameWords: Int)

    fun search(
        catalog: List<CodeToolEntry>,
        query: String,
        namespace: String?,
        limit: Int = 10,
        offset: Int = 0,
    ): CodeSearchResult {
        val ns = namespace?.trim()?.removePrefix(ROOT_PREFIX)?.takeIf { it.isNotEmpty() && it != "tools" }
        val scoped = if (ns == null) catalog else catalog.filter { it.namespace == ns || it.namespace.startsWith(ns) }
        val trimmed = query.trim()
        val pathQuery = trimmed.removePrefix(ROOT_PREFIX)
        if (pathQuery.isNotEmpty()) {
            val exact = scoped.firstOrNull {
                it.path == trimmed || it.name == trimmed || it.path.removePrefix(ROOT_PREFIX) == pathQuery
            }
            if (exact != null) return CodeSearchResult(listOf(exact), 0, null)
        }
        val ranked = rank(catalog, scoped, pathQuery)
        val start = offset.coerceAtLeast(0)
        val items = ranked.drop(start).take(limit.coerceAtLeast(1))
        val remaining = (ranked.size - start - items.size).coerceAtLeast(0)
        return CodeSearchResult(items, remaining, if (remaining > 0) start + items.size else null)
    }

    private fun rank(catalog: List<CodeToolEntry>, scoped: List<CodeToolEntry>, query: String): List<CodeToolEntry> {
        val terms = words(query).distinct()
        if (terms.isEmpty()) return scoped.sortedBy { it.path }
        val docs = catalog.map { doc(it) }
        val inScope = scoped.toHashSet()
        val total = docs.size
        val scores = HashMap<CodeToolEntry, Double>()
        for (term in terms) {
            val matches = HashMap<Doc, Double>()
            var containing = 0
            for (doc in docs) {
                var best = 0.0
                for ((word, weight) in doc.weights) {
                    val factor = when {
                        word == term -> 1.0
                        term.length >= PREFIX_MIN_LENGTH && word.startsWith(term) -> PREFIX_WEIGHT
                        else -> continue
                    }
                    best = maxOf(best, factor * weight)
                }
                if (best > 0.0) {
                    matches[doc] = best
                    containing++
                }
            }
            val idf = ln(1.0 + (total - containing + 0.5) / (containing + 0.5))
            for ((doc, weight) in matches) {
                if (doc.entry !in inScope) continue
                scores.merge(doc.entry, idf * weight * (K1 + 1) / (weight + K1), Double::plus)
            }
        }
        val nameWords = docs.associate { it.entry to it.nameWords }
        return scores.entries
            .map { (entry, score) -> entry to score * (1 + BREVITY_BOOST / maxOf(1, nameWords.getValue(entry))) }
            .sortedWith(compareByDescending<Pair<CodeToolEntry, Double>> { it.second }.thenBy { it.first.path })
            .map { it.first }
    }

    private fun doc(entry: CodeToolEntry): Doc {
        val weights = HashMap<String, Double>()
        fun add(text: String, weight: Double) {
            for (word in words(text)) weights.merge(word, weight, Double::plus)
        }
        val shortName = CodeToolPath.forRegistryName(entry.name).last()
        add(shortName, NAME_WEIGHT)
        add(entry.path.removePrefix(ROOT_PREFIX), NAME_WEIGHT)
        add(entry.namespace, NAMESPACE_WEIGHT)
        add(entry.description, DESCRIPTION_WEIGHT)
        val parameters = parameterName.findAll(entry.signature).map { it.groupValues[1] }.filter { it != "args" }
        add(parameters.joinToString(" "), PARAMETER_WEIGHT)
        return Doc(entry, weights, maxOf(1, words(shortName).size))
    }

    private fun words(text: String): List<String> =
        text.split(camelBoundary).flatMap { it.split(nonAlphanumeric) }.filter { it.isNotEmpty() }.map { it.lowercase() }
}

package eu.kanade.tachiyomi.core.translate.provider.llm

internal fun llmThreadCount(maxFrequencies: List<Int>, cores: Int): Int {
    // Half the cores leaves room for the rest of the app; four threads on a small emulator starved it.
    if (maxFrequencies.isEmpty()) return (cores / 2).coerceIn(2, 4)
    val highest = maxFrequencies.max()
    val fastCores = maxFrequencies.count { it * 10 >= highest * 7 }
    // Two cores stay free on phones where all eight are fast.
    return fastCores.coerceIn(2, 6)
}

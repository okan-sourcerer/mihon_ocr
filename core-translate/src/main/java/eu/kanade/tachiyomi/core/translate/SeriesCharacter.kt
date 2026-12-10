package eu.kanade.tachiyomi.core.translate

/**
 * A character of the series being read, so the translator uses the right pronouns;
 * the name may be in the source script or as it appears in translations.
 */
data class SeriesCharacter(val name: String, val isFemale: Boolean) {
    companion object {
        /** Keeps prompt, page and answer inside the 2048-token context. */
        const val MAX_PER_SERIES = 20
    }
}

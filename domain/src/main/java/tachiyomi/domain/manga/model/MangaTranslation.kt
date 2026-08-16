package tachiyomi.domain.manga.model

import androidx.compose.runtime.Immutable
import eu.kanade.tachiyomi.util.lang.Hash
import kotlinx.serialization.Serializable
import java.io.Serializable as JavaSerializable

/**
 * A cached machine translation of a series' title and description, shown
 * alongside the originals on the detail screen (the originals are never
 * replaced).
 *
 * [titleHash] / [descriptionHash] are hashes of the *source* text the
 * translation was produced from, and [config] identifies the provider + target
 * language that produced it. Together they detect a stale cache: series owners
 * edit descriptions, and switching provider or target language invalidates a
 * translation just as surely as the source text changing.
 */
@Serializable
@Immutable
data class MangaTranslation(
    val title: String?,
    val description: String?,
    val titleHash: String?,
    val descriptionHash: String?,
    val config: String?,
) : JavaSerializable {

    /** True if there is nothing cached worth showing. */
    val isEmpty: Boolean
        get() = title.isNullOrBlank() && description.isNullOrBlank()

    /**
     * True if the cached title no longer matches [sourceTitle] under [config],
     * meaning it should be re-translated (or not trusted).
     */
    fun isTitleStale(sourceTitle: String, config: String): Boolean =
        title != null && (this.config != config || titleHash != hashOf(sourceTitle))

    /** As [isTitleStale], for the description. */
    fun isDescriptionStale(sourceDescription: String?, config: String): Boolean =
        description != null && (this.config != config || descriptionHash != hashOf(sourceDescription))

    companion object {
        /**
         * Rebuilt from the five DB columns; null when nothing has ever been
         * translated for the series.
         */
        fun from(
            title: String?,
            description: String?,
            titleHash: String?,
            descriptionHash: String?,
            config: String?,
        ): MangaTranslation? {
            if (title == null && description == null) return null
            return MangaTranslation(title, description, titleHash, descriptionHash, config)
        }

        /**
         * Stable short hash of source text used for staleness comparison. Null
         * and blank collapse to null so an absent description and an empty one
         * compare equal. Truncated to 16 hex chars — plenty to detect an edit,
         * and keeps the stored value small.
         */
        fun hashOf(text: String?): String? {
            val trimmed = text?.trim()
            if (trimmed.isNullOrEmpty()) return null
            return Hash.sha256(trimmed).take(16)
        }

        /** The `provider:target` identity a cached translation was produced under. */
        fun configOf(providerId: String, targetLang: String): String = "$providerId:$targetLang"
    }
}

package mihon.core.migration.migrations

import dev.zacsweers.metro.AppScope
import dev.zacsweers.metro.ContributesIntoSet
import dev.zacsweers.metro.Inject
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import mihon.core.migration.Migration
import mihon.core.migration.MigrationContext
import tachiyomi.core.common.preference.Preference
import tachiyomi.core.common.preference.PreferenceStore

/**
 * Companion to database migration 15 (22 since the upstream 0.21 schema), which moved the fork's MyMangaList
 * tracker from id 10 to 99.
 *
 * Tracker credentials are keyed by tracker id, so moving the id without moving
 * these leaves the tracker looking signed out even though its tracked series
 * migrated fine — the rows are there, but nothing can talk to the tracker.
 */
@Inject
@ContributesIntoSet(AppScope::class)
class MyMangaListTrackerIdMigration(
    private val preferenceStore: PreferenceStore,
) : Migration {
    override val version: Float = 28f

    override suspend fun invoke(migrationContext: MigrationContext): Boolean = withContext(Dispatchers.IO) {
        KEY_PREFIXES.forEach { prefix ->
            val old = preferenceStore.getString(Preference.privateKey("$prefix$OLD_ID"), "")
            if (old.isSet()) {
                preferenceStore.getString(Preference.privateKey("$prefix$NEW_ID"), "").set(old.get())
                old.delete()
            }
        }

        val oldAuthExpired = preferenceStore.getBoolean(Preference.privateKey("$AUTH_EXPIRED_PREFIX$OLD_ID"), false)
        if (oldAuthExpired.isSet()) {
            preferenceStore.getBoolean(Preference.privateKey("$AUTH_EXPIRED_PREFIX$NEW_ID"), false)
                .set(oldAuthExpired.get())
            oldAuthExpired.delete()
        }

        return@withContext true
    }

    private companion object {
        const val OLD_ID = 10L
        const val NEW_ID = 99L

        val KEY_PREFIXES = listOf(
            "pref_mangasync_username_",
            "pref_mangasync_displayname_",
            "pref_mangasync_password_",
            "track_token_",
        )
        const val AUTH_EXPIRED_PREFIX = "pref_tracker_auth_expired_"
    }
}

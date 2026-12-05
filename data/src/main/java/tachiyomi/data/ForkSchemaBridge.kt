package tachiyomi.data

import app.cash.sqldelight.db.AfterVersion
import app.cash.sqldelight.db.QueryResult
import app.cash.sqldelight.db.SqlDriver
import app.cash.sqldelight.db.SqlSchema

/**
 * Wraps [Database.Schema] so databases from fork builds before the upstream 0.21 schema rewrite migrate cleanly.
 *
 * Those builds shipped their own migrations 14–16 (translation columns on `mangas`, MyMangaList moved to tracker
 * id 99, `manga_sync.review`), leaving them at version 15–17. Upstream later used 14–19 for its schema rewrite, so
 * taken at face value such a database would skip upstream's 14–16 and run 17 against a schema it wasn't written
 * for. Upstream's rebuilds also copy tables through explicit column lists, which would drop the fork's columns.
 *
 * A fork database is told apart from an upstream one at the same version by the `mangas.translated_title` column,
 * which only the fork's migration 14 adds. For one, the fork's data is set aside in `fork_bridge_*` tables and the
 * migration starts over from 14 — the version every fork migration was applied on top of. Migrations 21 and 22
 * put the data back once the new columns exist, and drop the tables. Upstream's 14 (the Kitsu score rescale) runs
 * exactly once this way: the fork's own 14 was unrelated, so its Kitsu scores are still on the old scale.
 */
object ForkSchemaBridge : SqlSchema<QueryResult.AsyncValue<Unit>> {

    /** The version every fork build's own migrations were applied on top of. */
    private const val FORK_BASE_VERSION = 14L

    /** Highest version a fork build with its own migrations reached (1–13 plus its 14–16). */
    private const val FORK_LAST_VERSION = 17L

    override val version: Long
        get() = Database.Schema.version

    override fun create(driver: SqlDriver): QueryResult.AsyncValue<Unit> = Database.Schema.create(driver)

    override fun migrate(
        driver: SqlDriver,
        oldVersion: Long,
        newVersion: Long,
        vararg callbacks: AfterVersion,
    ): QueryResult.AsyncValue<Unit> = QueryResult.AsyncValue {
        val startVersion = if (oldVersion in (FORK_BASE_VERSION + 1)..FORK_LAST_VERSION && isForkDatabase(driver)) {
            setAsideForkData(driver)
            FORK_BASE_VERSION
        } else {
            oldVersion
        }
        Database.Schema.migrate(driver, startVersion, newVersion, *callbacks).await()
        addMissingExtensionStoreIcon(driver)
    }

    /**
     * Unreleased dev builds of the first upstream 0.21 merge numbered the fork's migrations 20–22, before upstream
     * took 20 for `extension_store.icon_url`. Their databases are already past 20, so that column never gets added.
     * Their schema is otherwise the current one, so adding it is all they need.
     */
    private suspend fun addMissingExtensionStoreIcon(driver: SqlDriver) {
        if ("icon_url" in columnsOf(driver, "extension_store")) return
        driver.execute(null, "ALTER TABLE extension_store ADD COLUMN icon_url TEXT", 0).await()
    }

    private suspend fun isForkDatabase(driver: SqlDriver): Boolean {
        return "translated_title" in columnsOf(driver, "mangas")
    }

    private suspend fun setAsideForkData(driver: SqlDriver) {
        // Column names here are read back by migrations 21 and 22
        driver.execute(
            null,
            """
            CREATE TABLE fork_bridge_manga_translation AS
            SELECT
                _id AS id, translated_title, translated_description, translation_title_hash,
                translation_description_hash, translation_config
            FROM mangas
            WHERE translated_title IS NOT NULL
            OR translated_description IS NOT NULL
            """.trimIndent(),
            0,
        ).await()

        // Only fork builds that reached version 17 have the review column
        if ("review" in columnsOf(driver, "manga_sync")) {
            driver.execute(
                null,
                """
                CREATE TABLE fork_bridge_track_review AS
                SELECT _id AS id, review
                FROM manga_sync
                WHERE review IS NOT NULL
                """.trimIndent(),
                0,
            ).await()
        }
    }

    private suspend fun columnsOf(driver: SqlDriver, table: String): Set<String> {
        return driver.executeQuery(
            identifier = null,
            sql = "SELECT name FROM pragma_table_info('$table')",
            // Read while the cursor is open: the driver closes it once the mapper returns, so a lazy
            // AsyncValue would find it empty. The driver is synchronous, as in DatabaseBindings.
            mapper = { cursor ->
                QueryResult.Value(
                    buildSet {
                        while (cursor.next().value) add(cursor.getString(0)!!)
                    },
                )
            },
            parameters = 0,
        ).await()
    }
}

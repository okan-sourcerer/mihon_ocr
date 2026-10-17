package tachiyomi.data

import app.cash.sqldelight.db.QueryResult
import app.cash.sqldelight.db.SqlCursor
import app.cash.sqldelight.driver.jdbc.sqlite.JdbcSqliteDriver
import io.kotest.matchers.shouldBe
import kotlinx.coroutines.test.runTest
import org.junit.jupiter.api.Test
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.ValueSource

/**
 * Migrates databases of every origin this fork can meet to the current schema:
 *
 * - an upstream 0.20 database (version 14), which also stands for fork builds older than the fork's own migrations;
 * - fork databases at 15, 16 and 17, which ran the fork's own migrations 14, 15 and 16 that upstream later reused;
 * - an upstream database at 15, which already rescaled Kitsu scores and must not have them rescaled again.
 *
 * The starting schemas are a fresh 0.20 install (generated from the merge base's .sq files) with the fork's
 * shipped migrations applied on top, so the fork databases look exactly as they do on devices.
 */
class ForkSchemaBridgeTest {

    @Test
    fun `upstream 0_20 database migrates and moves MyMangaList off id 10`() = runTest {
        val driver = databaseAt(14)

        migrate(driver, fromVersion = 14)

        assertCommonData(driver)
        trackerOf(driver, trackId = MML_TRACK) shouldBe MY_MANGA_LIST
        reviewOf(driver, trackId = MML_TRACK) shouldBe null
        translatedTitleOf(driver, mangaId = 1) shouldBe null
        assertMatchesFreshInstall(driver)
    }

    @ParameterizedTest(name = "fork database at version {0}")
    @ValueSource(ints = [15, 16, 17])
    fun `fork database keeps its translations and reviews`(version: Int) = runTest {
        val driver = databaseAt(version)

        migrate(driver, fromVersion = version.toLong())

        assertCommonData(driver)
        trackerOf(driver, trackId = MML_TRACK) shouldBe MY_MANGA_LIST
        reviewOf(driver, trackId = MML_TRACK) shouldBe if (version >= 17) REVIEW else null
        translatedTitleOf(driver, mangaId = 1) shouldBe TRANSLATED_TITLE
        driver.queryString(
            """
            SELECT user_translated_description || '|' || user_translation_title_hash || '|' ||
                user_translation_description_hash || '|' || user_translation_config
            FROM manga WHERE id = 1
            """,
        ) shouldBe "Translated description|th|dh|mlkit:en"
        // The entry without a translation stays without one
        translatedTitleOf(driver, mangaId = 2) shouldBe null
        assertMatchesFreshInstall(driver)
    }

    @Test
    fun `upstream database at version 15 is not rescaled twice`() = runTest {
        val driver = databaseAt(14)
        // What upstream's migration 14 did to it already
        driver.exec("UPDATE manga_sync SET score = score * 2 WHERE sync_id = 3")
        driver.exec("PRAGMA user_version = 15")

        migrate(driver, fromVersion = 15)

        scoreOf(driver, trackId = KITSU_TRACK) shouldBe 10.0
        assertMatchesFreshInstall(driver)
    }

    // ---------------------------------------------------------------------------------------------
    // Setup
    // ---------------------------------------------------------------------------------------------

    /** A database as it is on a device at [version]: 14 is upstream 0.20, 15–17 fork builds. */
    private fun databaseAt(version: Int): JdbcSqliteDriver {
        val driver = JdbcSqliteDriver(JdbcSqliteDriver.IN_MEMORY)
        driver.exec(resource("upstream-v14.sql"))
        driver.exec(
            """
            INSERT INTO categories(_id, name, sort, flags) VALUES (1, 'Reading', 1, 0);
            INSERT INTO sources(_id, lang, name) VALUES (1, 'ja', 'Source');
            INSERT INTO mangas(
                _id, source, url, title, description, status, favorite, initialized, viewer, chapter_flags,
                cover_last_modified, date_added
            ) VALUES
                (1, 1, '/a', 'Original A', 'Original description', 1, 1, 1, 0, 0, 0, 1000),
                (2, 1, '/b', 'Original B', NULL, 1, 0, 1, 0, 0, 0, 0);
            INSERT INTO mangas_categories(_id, manga_id, category_id) VALUES (1, 1, 1);
            INSERT INTO chapters(
                _id, manga_id, url, name, read, bookmark, last_page_read, chapter_number, source_order,
                date_fetch, date_upload
            ) VALUES (10, 1, '/a/1', 'Chapter 1', 1, 0, 0, 1.0, 0, 2000, 1500);
            INSERT INTO history(_id, chapter_id, last_read, time_read) VALUES (1, 10, 3000, 60);
            INSERT INTO manga_sync(
                _id, manga_id, sync_id, remote_id, title, last_chapter_read, total_chapters, status, score,
                remote_url, start_date, finish_date
            ) VALUES
                ($KITSU_TRACK, 1, 3, 100, 'A', 1.0, 10, 1, 5.0, 'https://kitsu', 0, 0),
                ($MML_TRACK, 1, 10, 200, 'A', 1.0, 10, 1, 8.0, 'https://mml', 0, 0),
                ($HIKKA_TRACK, 2, 12, 300, 'B', 0.0, 0, 1, 3.0, 'https://hikka', 0, 0);
            """,
        )
        if (version >= 15) {
            driver.exec(resource("fork-14.sql"))
            driver.exec(
                """
                UPDATE mangas SET
                    translated_title = '$TRANSLATED_TITLE',
                    translated_description = 'Translated description',
                    translation_title_hash = 'th',
                    translation_description_hash = 'dh',
                    translation_config = 'mlkit:en'
                WHERE _id = 1
                """,
            )
        }
        if (version >= 16) driver.exec(resource("fork-15.sql"))
        if (version >= 17) {
            driver.exec(resource("fork-16.sql"))
            driver.exec("UPDATE manga_sync SET review = '$REVIEW' WHERE _id = $MML_TRACK")
        }
        driver.exec("PRAGMA user_version = $version")
        return driver
    }

    private suspend fun migrate(driver: JdbcSqliteDriver, fromVersion: Long) {
        ForkSchemaBridge.migrate(driver, fromVersion, ForkSchemaBridge.version).await()
    }

    // ---------------------------------------------------------------------------------------------
    // Assertions
    // ---------------------------------------------------------------------------------------------

    /** What every origin keeps: entries, chapters, history, categories and tracks. */
    private fun assertCommonData(driver: JdbcSqliteDriver) {
        driver.queryString(
            "SELECT group_concat(remote_title, ',') FROM (SELECT remote_title FROM manga ORDER BY id)",
        ) shouldBe
            "Original A,Original B"
        driver.queryLong("SELECT user_favorite_at FROM manga WHERE id = 1") shouldBe 1000L
        driver.queryLong("SELECT count(*) FROM chapter WHERE manga_id = 1") shouldBe 1L
        driver.queryLong("SELECT read_at FROM history WHERE chapter_id = 10") shouldBe 3000L
        driver.queryLong("SELECT count(*) FROM manga_category WHERE manga_id = 1 AND category_id = 1") shouldBe 1L

        // Upstream's migration 14 runs exactly once on every origin
        scoreOf(driver, trackId = KITSU_TRACK) shouldBe 10.0
        // Hikka sits at 12 in this fork and is left alone
        trackerOf(driver, trackId = HIKKA_TRACK) shouldBe 12L
        scoreOf(driver, trackId = HIKKA_TRACK) shouldBe 3.0

        driver.queryLong("SELECT count(*) FROM sqlite_master WHERE name LIKE 'fork_bridge_%'") shouldBe 0L
    }

    /** Same tables, columns, indexes, triggers and views as a database created on the current version. */
    private suspend fun assertMatchesFreshInstall(driver: JdbcSqliteDriver) {
        val fresh = JdbcSqliteDriver(JdbcSqliteDriver.IN_MEMORY)
        ForkSchemaBridge.create(fresh).await()

        schemaOf(driver) shouldBe schemaOf(fresh)
    }

    private fun schemaOf(driver: JdbcSqliteDriver): List<String> {
        val objects = driver.queryStrings(
            "SELECT type || ' ' || name FROM sqlite_master WHERE name NOT LIKE 'sqlite_%' ORDER BY type, name",
        )
        val columns = driver.queryStrings("SELECT name FROM sqlite_master WHERE type = 'table' ORDER BY name")
            .filterNot { it.startsWith("sqlite_") }
            .flatMap { table ->
                driver.queryStrings(
                    "SELECT '$table.' || name || ' ' || type || ' ' || \"notnull\" || ' ' || " +
                        "coalesce(dflt_value, '-') || ' ' || pk FROM pragma_table_info('$table') ORDER BY cid",
                )
            }
        return objects + columns
    }

    private fun scoreOf(driver: JdbcSqliteDriver, trackId: Long): Double? =
        driver.query("SELECT score FROM manga_track WHERE id = $trackId") { it.getDouble(0) }

    private fun trackerOf(driver: JdbcSqliteDriver, trackId: Long): Long? =
        driver.queryLong("SELECT tracker_id FROM manga_track WHERE id = $trackId")

    private fun reviewOf(driver: JdbcSqliteDriver, trackId: Long): String? =
        driver.queryString("SELECT user_review FROM manga_track WHERE id = $trackId")

    private fun translatedTitleOf(driver: JdbcSqliteDriver, mangaId: Long): String? =
        driver.queryString("SELECT user_translated_title FROM manga WHERE id = $mangaId")

    // ---------------------------------------------------------------------------------------------
    // Driver helpers
    // ---------------------------------------------------------------------------------------------

    private fun resource(name: String): String =
        checkNotNull(javaClass.getResource("/migration/$name")) { "Missing test resource $name" }.readText()

    /** Runs a script of any number of statements, which [JdbcSqliteDriver.execute] can't. */
    private fun JdbcSqliteDriver.exec(sql: String) {
        getConnection().createStatement().use { it.executeUpdate(sql.trimIndent()) }
    }

    private fun <T : Any> JdbcSqliteDriver.query(sql: String, read: (SqlCursor) -> T?): T? =
        executeQuery(
            identifier = null,
            sql = sql.trimIndent(),
            mapper = { cursor -> QueryResult.Value(if (cursor.next().value) read(cursor) else null) },
            parameters = 0,
        ).value

    private fun JdbcSqliteDriver.queryLong(sql: String): Long? = query(sql) { it.getLong(0) }

    private fun JdbcSqliteDriver.queryString(sql: String): String? = query(sql) { it.getString(0) }

    private fun JdbcSqliteDriver.queryStrings(sql: String): List<String> =
        executeQuery(
            identifier = null,
            sql = sql,
            mapper = { cursor ->
                QueryResult.Value(buildList { while (cursor.next().value) add(cursor.getString(0)!!) })
            },
            parameters = 0,
        ).value

    private companion object {
        const val KITSU_TRACK = 1L
        const val MML_TRACK = 2L
        const val HIKKA_TRACK = 3L

        const val MY_MANGA_LIST = 99L

        const val TRANSLATED_TITLE = "Translated A"
        const val REVIEW = "Great"
    }
}

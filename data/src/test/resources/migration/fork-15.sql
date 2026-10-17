-- The fork's own migration 15.sqm as shipped before the upstream 0.21 schema, which took
-- fork databases from version 15 to 16.

-- Move the fork's MyMangaList tracker off id 10, which upstream assigns to
-- Hikka, to 99 — far outside upstream's range so the two never collide again.
--
-- Without this, existing MyMangaList tracks keep sync_id = 10 while the tracker
-- reports 99, so TrackerManager.get() finds nothing for them and every tracked
-- series silently appears untracked.
--
-- Safe because no tracker in this fork claims 10 afterwards: Hikka sits at 12
-- here, so there is no row this could mistakenly convert.
UPDATE manga_sync SET sync_id = 99 WHERE sync_id = 10;

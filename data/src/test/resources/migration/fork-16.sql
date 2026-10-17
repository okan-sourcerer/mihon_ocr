-- The fork's own migration 16.sqm as shipped before the upstream 0.21 schema, which took
-- fork databases from version 16 to 17.

-- The user's own written review of a series, per tracker entry.
--
-- Nullable with no default: null means "no review", which is distinct from an
-- empty one, and lets a tracker that has no review concept simply leave it be.
ALTER TABLE manga_sync ADD COLUMN review TEXT;

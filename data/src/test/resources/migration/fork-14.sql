-- The fork's own migration 14.sqm as shipped before the upstream 0.21 schema, which took
-- fork databases from version 14 to 15.

-- Machine-translated series title/description, shown alongside the originals on
-- the manga detail screen. Deliberately NOT stored in `memo`: that column is
-- source-owned and overwritten on every refresh from the source.
--
-- The hash + config columns exist for cache invalidation: series owners edit
-- descriptions, and switching translation provider or target language also
-- invalidates a cached translation. See MangaTranslation.isStaleFor.
ALTER TABLE mangas ADD COLUMN translated_title TEXT;
ALTER TABLE mangas ADD COLUMN translated_description TEXT;
ALTER TABLE mangas ADD COLUMN translation_title_hash TEXT;
ALTER TABLE mangas ADD COLUMN translation_description_hash TEXT;
ALTER TABLE mangas ADD COLUMN translation_config TEXT;

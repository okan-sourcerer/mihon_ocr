### What's new

- Rebased on upstream Mihon v0.21.2, bringing in everything upstream shipped since v0.20.x, including the Comick tracker.

### Changed

- The library database moves to upstream's new schema. Your translations, reviews and tracked series are carried over automatically on first launch, which can take a moment on a large library.
- In this fork the Comick tracker uses internal id **13** (upstream uses 12, which Hikka already holds here). Anything integrating with this fork by tracker id needs to use 13 for Comick; MyMangaList stays at 99.

### Notes

- The page translation overlay works in the standard paged and webtoon readers. It isn't available with the new high quality renderer option in the reader settings.

If you're unsure which file to download, pick the universal `mihon-ocr` APK (the one with no CPU architecture in its name).

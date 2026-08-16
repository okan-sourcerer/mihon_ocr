### What's new

- The series screen now shows when you last read a series and which chapter it was, just below the description — no more digging through History or scrolling a long chapter list to find your place.
- Series info translation: translate a series' title and description on-device from the series screen, via **Translate info** in the overflow menu.
  - The original title is never replaced — the translation appears as a second line beneath it.
  - The description gets an **Original / Translated** switch, shown only once a translation exists.
  - Translations are stored, so reopening a series doesn't re-translate it. They're also kept in backups.
  - Off by default. **Translate series info automatically** in Translation settings will translate library entries as you open them.
- Another app on this device can now open a series directly by its tracker entry. If nothing is linked to that entry, a series you have read but never added to your library is still matched by title, so you land on the existing entry with its history rather than a fresh search.

- Ratings and written reviews can now be set from Mihon's tracker sheet for MyMangaList, instead of only in the tracker app itself. A rating uses half-point steps; a review is free text and can be cleared from here.

### Changed

- The MyMangaList tracker moved to internal id **99** to stop colliding with a tracker added upstream. Existing tracked series and your sign-in are migrated automatically. Anything integrating with this fork by tracker id needs to use 99.

### Improved

- Translation quality on longer text: text is now split according to what the active translation model actually accepts, instead of a fixed size. ML Kit keeps whole paragraphs together rather than breaking them into small pieces, which reads noticeably better.

### Notes

- Series info translation only covers Japanese, Korean, and Chinese — the languages the translation models support. Series in other languages simply won't offer the action, and won't prompt for a model download.
- Titles and descriptions are machine-translated. Official localized titles frequently differ, so treat the result as a rough guide rather than the real English title.
- Links inside descriptions are preserved through translation, but their labels are left untranslated so the links keep working.
- A translation is refreshed automatically if the series' text changes, or if you switch translation model.

If you're unsure which file to download, pick the universal `mihon-ocr` APK (the one with no CPU architecture in its name).

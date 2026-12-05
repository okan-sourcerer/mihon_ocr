### What's new

- Rebased on the latest upstream Mihon, bringing in everything upstream shipped since v0.20.x: the new navigation, auto scroll and auto page flip in the reader, Ctrl + mouse wheel zoom, extension store icons, the Comick tracker and many fixes.

### Translation fixes

- OPUS-MT no longer turns full-width punctuation (！？…～) into unknown tokens, which garbled many translations.
- Japanese and Chinese bubble lines are joined without spaces, so words split by a line wrap translate as one word.
- Furigana read as separate lines is left out of the text to translate.
- Honorifics no longer fire on everyday words such as ちゃんと, たくさん, 君 ("you"), 彼氏, 날씨 or 인형.
- Erased text no longer leaves faint glyph outlines behind.
- Comic Text Detector now detects text on long webtoon strips instead of shrinking the whole strip into one small input.
- Translation boxes stay inside vertical and noisy bubbles, and the overlay lines up with the page again.
- Translating with OPUS-MT uses much less memory (about 1.5 GB peak instead of 2.4 GB), so it no longer gets killed on 3–4 GB devices. OPUS-MT Light is still the better choice on 3 GB devices.

### Changed

- The library database moves to upstream's new schema. Your translations, reviews and tracked series are carried over automatically on first launch, which can take a moment on a large library.
- In this fork the Comick tracker uses internal id **13** (upstream uses 12, which Hikka already holds here). Anything integrating with this fork by tracker id needs to use 13 for Comick; MyMangaList stays at 99.

### Notes

- The page translation overlay works in the standard paged and webtoon readers. It isn't available with the high quality renderer option in the reader settings.

If you're unsure which file to download, pick the universal `mihon-ocr` APK (the one with no CPU architecture in its name).

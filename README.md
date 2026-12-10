<div align="center">

<a href="https://mihon.app">
    <img src="./.github/assets/logo.png" alt="Mihon logo" title="Mihon logo" width="80"/>
</a>

# Mihon OCR [App](#)

### Full-featured reader
Discover and read manga, webtoons, comics, and more – easier than ever on your Android device.

[![CI](https://img.shields.io/github/actions/workflow/status/okan-sourcerer/mihon_ocr/build.yml?labelColor=27303D)](https://github.com/okan-sourcerer/mihon_ocr/actions/workflows/build_push.yml)
[![License: Apache-2.0](https://img.shields.io/github/license/okan-sourcerer/mihon_ocr?labelColor=27303D&color=0877d2)](/LICENSE)

## Download

[![Mihon Stable](https://img.shields.io/github/release/okan-sourcerer/mihon_ocr.svg?maxAge=3600&label=Stable&labelColor=06599d&color=043b69)](https://github.com/okan-sourcerer/mihon_ocr/releases)

*Requires Android 8.0 or higher.*

## Features

<div align="left">

* Local reading of content.
* A configurable reader with multiple viewers, reading directions and other settings.
* Tracker support: [MangaBaka](https://mangabaka.org), [MyAnimeList](https://myanimelist.net/), [AniList](https://anilist.co/), [Kitsu](https://kitsu.app/), [MangaUpdates](https://mangaupdates.com), [Shikimori](https://shikimori.one), [Bangumi](https://bgm.tv/), and [Hikka](https://hikka.io/) support.
* Categories to organize your library.
* Light and dark themes.
* Schedule updating your library for new chapters.
* Create backups locally to read offline or to your desired cloud service.
* Plus much more...

</div>

## What this fork adds

**Translation inside the reader, on your phone.** Mihon OCR finds the text on a page, translates it and draws the translation over the original art. Everything runs on the device: no account, no server, and the pages never leave your phone. It reads **Japanese, Korean and Chinese** and translates into English or one of about 50 other languages.

<div align="left">

* Works in the paged reader and in long strip. In long strip, a speech bubble cut between two pages is read as one.
* Choose per language how text is read and which translator is used (Settings → Translation).
* Keeps honorifics (-san, sunbae, oppa) and, with TranslateGemma, genre terms (Murim, dantian, Golden Core).
* A character list per series (reader menu → Characters…) tells TranslateGemma who is "he" and who is "she".
* Translates series titles and descriptions too.

</div>

> ⚠️ Experimental, personal project. Machine translation makes mistakes, especially with slang, puns and lines that leave out who is speaking.

## Translation guide

<div align="left">

Translating a page takes two steps: **reading** the text off the image, then **translating** it. You choose both per source language in *Settings → Translation*. A good reader matters as much as a good translator: a translator can't fix text that was read wrong.

### Reading the text

| Option | Download | Speed | Best for |
| --- | --- | --- | --- |
| **ML Kit** (default) | none | about 0.1 s per page | Most pages, especially webtoons and manhwa |
| **Comic Text Detector + PaddleOCR** | 95 MB detector + 13 MB (Korean) or 85 MB (Japanese and Chinese) | about 5–10 s per page | Vertical Japanese text, glowing or outlined captions |
| **Comic Text Detector + ML Kit** | 95 MB detector | about 5–10 s per page | Rarely the best choice: it misses more than either of the others |

*Comic Text Detector* is a model trained on comics that finds where the text is, even on busy art. *PaddleOCR* then reads each piece it found and handles vertical lines. The detector is a large model, which makes these two options slow: on a Snapdragon 8 Elite Gen 5 phone a page takes about 5–10 seconds to read, against 0.1 seconds with ML Kit. Use them for the pages ML Kit gets wrong, not by default.

On a clean Korean webtoon chapter (84 lines), ML Kit read 97.7 % of the characters right, Detector + PaddleOCR 88.3 % and Detector + ML Kit 76.6 %. On harder lettering it is the other way round:

![Glowing caption read by ML Kit and by Comic Text Detector + PaddleOCR](.github/assets/translation/readers-busy.png)

![Vertical Japanese read by ML Kit and by Comic Text Detector + PaddleOCR](.github/assets/translation/readers-vertical.png)

### Translating

| Option | Download | Languages | What to expect |
| --- | --- | --- | --- |
| **ML Kit** | about 30 MB per language, automatic | many | Fast, but literal and often rough |
| **OPUS-MT** | 400 MB per language | into English only | Better than ML Kit sentence by sentence |
| **OPUS-MT Light** | 150 MB per language | into English only | A smaller OPUS-MT, a little rougher |
| **TranslateGemma 4B** | 2.5 GB once, for all languages | about 50 | Most natural. Translates the whole page at once, so lines that belong together stay together. Keeps genre terms and uses the character list. Needs a 64-bit phone with 6 GB of memory or more; about 1.5 s per page on a Snapdragon 8 Elite Gen 5 phone |

![The same page translated by ML Kit, OPUS-MT Light and TranslateGemma](.github/assets/translation/translators.png)

No translator is always right: here TranslateGemma turns "I left first" into "he left earlier", where ML Kit is closer.

### What should I pick?

* **Korean or Chinese webtoons:** read with ML Kit, translate with TranslateGemma if your phone can run it, ML Kit otherwise.
* **Japanese manga (vertical text):** read with Comic Text Detector + PaddleOCR, translate with TranslateGemma or OPUS-MT.
* **A page that comes out as nonsense:** first switch the reader for that language. Most bad translations start with text that was read wrong.
* **A phone with 4 GB of memory or less:** ML Kit for both, or OPUS-MT Light for Japanese.

### Other settings

* **Translate to:** the language you read in. OPUS-MT only translates into English and disappears from the list for other languages.
* **Keep honorifics and genre terms:** keeps -san, -kun, sunbae, oppa as they are. TranslateGemma also keeps genre terms.
* **Translation language** (reader menu): which language a series is written in, if detection guesses wrong.
* **Characters…** (reader menu, TranslateGemma only): names with he or she, for lines that don't say who is meant.

</div>

## Contributing

[Code of conduct](./CODE_OF_CONDUCT.md) · [Contributing guide](./CONTRIBUTING.md)

Pull requests are welcome. For major changes, please open an issue first to discuss what you would like to change.

Before reporting a new issue, take a look at the [FAQ](https://mihon.app/docs/faq/general), the [changelog](https://mihon.app/changelogs/) and the already opened [issues](https://github.com/okan-sourcerer/mihon_ocr/issues).


### Credits

Based on [Mihon](https://github.com/mihonapp/mihon) by [Mihon Open Source Project](https://github.com/mihonapp).

<a href="https://github.com/mihonapp/mihon/graphs/contributors">
    <img src="https://contrib.rocks/image?repo=mihonapp/mihon" alt="Mihon app contributors" title="Mihon app contributors" width="800"/>
</a>

### Disclaimer

The developer(s) of this application does not have any affiliation with the content providers available, and this application hosts zero content.

### License

<pre>
Copyright © 2015 Javier Tomás
Copyright © 2024 Mihon Open Source Project

Licensed under the Apache License, Version 2.0 (the "License");
you may not use this file except in compliance with the License.
You may obtain a copy of the License at

http://www.apache.org/licenses/LICENSE-2.0

Unless required by applicable law or agreed to in writing, software
distributed under the License is distributed on an "AS IS" BASIS,
WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
See the License for the specific language governing permissions and
limitations under the License.
</pre>

</div>

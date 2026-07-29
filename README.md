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

On-device, offline **OCR translation** built into the reader — it detects the text on a page, translates it, and draws the translation in place over the original art. No servers; every model runs locally on your device.

<div align="left">

* **In-reader translation overlay** — masks the original text, samples the bubble's background colour, and renders auto-sized translated text with a contrasting outline so it stays readable on any art. Works in both the paged and webtoon (continuous) viewers; webtoon mode stitches bubbles that span a page break.
* **Pluggable pipeline**, configurable in *Settings → Translation*:
    * *Text detection*: ML Kit (bundled) or **Comic Text Detector** (downloadable, manga-trained, higher recall).
    * *Text recognition*: ML Kit (bundled) or **PaddleOCR** (downloadable per language; also reads vertical Japanese/Chinese).
    * *Translation*: ML Kit (bundled) or **OPUS-MT** (downloadable, higher quality; full and lightweight variants).
* **Languages**: Japanese, Korean, and Chinese → English, with automatic source-language detection or a per-series override.
* **Honorific preservation** (optional) — keeps terms like *-san*, *-kun*, *senpai*, *sunbae*, *oppa*, *noona* romanized instead of letting them get dropped in translation.
* **Per-language model management** — download or delete each model, and clear all translation data, from settings.

</div>

> ⚠️ Experimental and a personal project: translation quality depends on the source art and the models you enable, and it's currently focused on CJK → English.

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

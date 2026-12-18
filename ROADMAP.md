# DantotsuImmersion Roadmap

Fork of [itsmechinmoy/Dantotsu](https://github.com/itsmechinmoy/Dantotsu) integrating language-immersion capabilities from [Chimahon/chimahon](https://github.com/Chimahon/chimahon), SeAnime-style extension health checking, Jimaku subtitle auto-fetching, Gemini translations, and asbplayer-style Anki annotations & auto-mining.

## Guiding Principles
- Keep Dantotsu's UI, AniList two-way sync, and extension ecosystem intact.
- Port Chimahon's immersion tools cleanly into Dantotsu's Compose / Material 3 UI with clear, non-confusing option names.
- Follow `AGENTS.md` and `CONSISTENCY.md` (use `PrefManager`/`PrefName`, `DantotsuTheme`, `SettingsScreen`, `NetworkHelper`, `snackString`, etc.).

## Phases

### Phase 1 — Fork Setup & Immersion UI Shell
- [x] Fork & clone `uncripted/DantotsuImmersion`
- [x] Add dedicated **Immersion** settings screen & preferences (`PrefName`) in Dantotsu's Settings
- [x] Verify baseline Android Kotlin & debug APK build locally

### Phase 2 — Core Japanese Immersion (Chimahon Port + Jimaku)
- [x] **Jimaku API**: Auto-search & load Japanese subtitles from AniList ID / title + episode metadata, plus Jimaku provider tab in subtitle picker
- [x] **Dictionary & Video Player Lookup**: Streaming Yomitan ZIP importer + smart Japanese word tokenizer/deinflector (with Jisho fallback), direct clickable subtitle overlay (tap snaps to full token, long-press exact char), and PixelCopy OCR fallback
- [x] **Seamless Manga Reader**: Background auto-OCR text-region cache, single-tap bubble lookup, accidental-click protection on edge page-turn zones

### Phase 3 — Extension Health Auto-Tester & Manual Anki Mining
- [x] **Extension Health Checker (SeAnime-style)**: End-to-end auto-prober for installed Anime/Manga extensions (catalog -> episodes/chapters -> playable streams/pages) with live Working / Cloudflare / Broken badges and "Test all" button
- [x] **Manual Anki Mining & Gemini API**: 1-tap "Mine" button on every dictionary match card with Gemini 2.5 Flash sentence translation, screenshot capture, clip timestamps, and AnkiDroid ContentProvider / Intent / TSV clipboard export
- [x] **Fork polish**: Fixed upstream 404 update nag on launch; defaulted Extension Installer to Private for fast installs

### Phase 4 — asbplayer-Style Annotations & Auto-Mining
- [x] **Anki Word Knowledge DB**: SQLite store (`AnkiKnownWordsStore`) syncing known/learning words from AnkiDroid ContentProvider, conjugation/lemma matching (no false idiom substring matches), filler/interjection filtering, and 1-tap familiarity cycling
- [x] **Frequency Dictionaries & Rarity Cap**: Streaming `term_meta_bank_*.json` importer (JPDB/Innocent/etc.), `#rank` pills, and configurable auto-mine frequency threshold (default Top 50,000)
- [x] **Subtitle Annotations & Dual Popup Modes**: Live asbplayer-style underlines directly on clickable subtitles, **Compact Yomitan floating popup** + **Full bottom sheet**, toggleable pause-on-lookup, and Jidoujisho-grade styling (tags, frequency, numbered senses, example cards, matching Anki HTML)
- [x] **Context-Buffered Smart Auto-Miner & Custom Anki/Kiku Field Mapper**: Prior/next sentence ring buffer for short lines, multi-unknown grouping (`1..5`), screenshot + clip window + Gemini 2.5 Flash translation, `AnkiFieldMappingSheet` (Kiku preset + arbitrary static fields like `IsCloze = 1`), and **Mined cards log** with TSV export
- [x] **Verified Sources Quick-Add**: Curated & live-verified 1-tap extension installer sheet right in Extensions & Immersion settings
- [x] **End-to-End Emulator Verification & GitHub Release**: Verified live on `emulator-5554` and tagged `v3.2.2-immersion.1`

### Phase 5 — Modern Keiyoushi `index.pb`, Integrated Nyaa Raws & Reader Performance
- [x] **Full `index.pb` Protobuf & Mihon 1.6 Extension Compatibility**: Added unknown-field-tolerant `KeiyoushiProtoDecoder`, updated `ExtensionStoreModels` (`iconUrl`, `jarUrl`), fixed Mihon 1.6 `SManga.contentRating` nullability / `SManga.trackers` / `Page.musicKey` / `SChapter.hasMusic` / `SMangaUpdate` 3-lambda constructor, defaulted private extension installs to `true`, and added 1-tap **Add Keiyoushi (`index.pb`)** in Verified Sources
- [x] **Integrated Nyaa Raws Torrent Streamers (Anime & Manga)**: Built `NyaaRawsClient`, `NyaaRawsAnimeParser`, and `NyaaRawsMangaParser` on Dantotsu's built-in `libtorrent4j` server with instant HTTPS `.torrent` metadata resolution (listing raw anime MKVs and raw manga `.cbz`/`.zip`/image volumes in ~1–2s)
- [x] **Raw Source Search & Cosmetics**: Added `title { native }` to AniList GraphQL queries, `[RAW]` cosmetic badges on Japanese/raw sources, Japanese-first raw auto-search (`nameNative` -> Japanese kana -> romaji), and eliminated multi-language synonym spam (Arabic/Chinese/Russian)
- [x] **Infinite Loading Fix & Fast Manga Loading**: Fixed `MangaReadAdapter` / `AnimeWatchAdapter` infinite spinner on empty/timed-out sources, added strict search/episode/chapter/image timeouts, eliminated blocking upfront `getImageUrl` loops in `DynamicMangaParser.loadImages`, added single-download AVIF/JXL libvips fallback + in-flight bitmap deduplication (zero duplicate fetches for OCR) + next-3-pages background prefetch
- [x] **AnkiDroid Android 11+ `<queries>` & Runtime Permission + Live Dummy AnkiDroid E2E**: Verified real ContentProvider sync (`Known: 5 · Learning: 1`), Kiku 9-field auto-detection, and direct Kiku card insertion (`INSERT /media`, `INSERT /notes`, `UPDATE /notes/#/cards`) on `emulator-5554`, tagged `v3.2.2-immersion.2`
- [x] **Layout- & Furigana-Aware On-Click Manga OCR + Health Tester Fixes**: Removed dedicated manga OCR toolbar button; wired exact source-pixel tap hit-testing (`viewToSourceCoord` + fixed recycled `MotionEvent` in `GesturesListener` + `RGB_565 -> ARGB_8888` ML Kit fix) with vertical RTL / horizontal LTR reading order, furigana separation (`ルビ` chips independently lookupable), scroll/edge accidental-click guards, live reader toggles, and fixed `ExtensionHealthTester` false negatives for Mihon 1.6 & multi-language extensions (`Rawkuma`, `Comick`, `MangaDex`, `AniZone`, `Torrentio` verified live)
- [x] **SeAnime-Style Nyaa Raws Torrent File-Tree Explorer, Remote ZIP Byte-Range Extraction & Persistent Cache Manager**: Added sleek Material 3 `NyaaTorrentExplorerSheet` with expandable folder/chapter trees, vertical indentation guides, seeder health dots, interactive breadcrumbs, and `TorrentZipInspector` (reads ONLY the tail ~2–3 MB ZIP Central Directory of multi-GB single-ZIP Nyaa uploads + nested `STORED` ZIP-inside-ZIPs and downloads ONLY the chosen chapter/volume's BitTorrent pieces via `TorrentHandle.prioritizePieces`), **instant sequential page-by-page manga streaming** (opens `MangaReaderActivity` as soon as Page 1 arrives while remaining pages stream & cache in the background, with on-demand BitTorrent piece boosting when seeking with the page slider), native `libarchive` `.rar`/`.cbr`/`.7z`/`.cb7` extraction, `NyaaCacheManager` + `NyaaCacheCleanupWorker` (persistent per-chapter caching, immediate raw piece cleanup, Pin protection, configurable TTL age & LRU size caps), and full integration into Dantotsu's **Downloads** screen (`Nyaa` tab + active queue tracking) and **Immersion Settings**

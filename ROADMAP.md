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

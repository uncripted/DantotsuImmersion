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
- [x] **Manual Anki Mining & Gemini API**: 1-tap "Mine" button on every dictionary match card with Gemini 2.5 Flash sentence translation and AnkiDroid ContentProvider / Intent / TSV clipboard export
- [x] **Fork polish**: Fixed upstream 404 update nag on launch; defaulted Extension Installer to Private for fast installs
- [ ] **Review Checkpoint #3**

### Phase 4 — asbplayer-Style Annotations & Auto-Mining
- [ ] **Anki Word Knowledge DB**: Sync cards from Anki to classify unknown / learning / known words
- [ ] **Subtitle Annotations**: Highlight/annotate subtitles by familiarity
- [ ] **Toggleable Auto-Mining**: Optional hands-free mode that mines unknown words (clip, screenshot, sentence, Gemini translation) to the configured Anki deck

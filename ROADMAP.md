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
- [x] **Dictionary & Video Player Lookup**: Offline Yomitan ZIP dictionary importer + Japanese deinflector (with Jisho fallback), MPV `sub-text` lookup button + PixelCopy OCR fallback
- [x] **Seamless Manga Reader**: Background auto-OCR text-region cache, single-tap bubble lookup, accidental-click protection on edge page-turn zones
- [ ] **Review Checkpoint #2**

### Phase 3 — Extension Health Auto-Tester & Manual Anki Mining
- [ ] **Extension Health Checker (SeAnime-style)**: Auto-probe installed extensions (search + media scrape + playable check) and badge working vs defunct/stale
- [ ] **Manual Anki Mining**: One-tap export of sentence, clip/audio, screenshot, dictionary gloss, and Gemini API translation to Anki
- [ ] **Review Checkpoint #3**

### Phase 4 — asbplayer-Style Annotations & Auto-Mining
- [ ] **Anki Word Knowledge DB**: Sync cards from Anki to classify unknown / learning / known words
- [ ] **Subtitle Annotations**: Highlight/annotate subtitles by familiarity
- [ ] **Toggleable Auto-Mining**: Optional hands-free mode that mines unknown words (clip, screenshot, sentence, Gemini translation) to the configured Anki deck

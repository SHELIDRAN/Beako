Beako is a manga reader for Windows, based on the [Neko](https://github.com/nekomangaorg/Neko) Android app (Apache-2.0).

## Beako 0.1.13

**Install:** on 0.1.9 or later, choose **Update now** when Beako offers this version (or More → General → About → Check for updates). Otherwise download `Beako-0.1.13-windows-x64.msi` below and run it; it upgrades earlier versions in place and keeps your library and settings. The installer isn't code-signed yet, so Windows SmartScreen may warn you: choose *More info → Run anyway*. The `.sha256` file lets you check the download.

### Faster
- **Title pages load sooner.** Your installed sources are searched at the same time as MangaDex, not after it.
- **Chapter lists download once.** Sources that fill gaps in the list are fetched together, and switching source reuses the list already loaded instead of downloading it again. A source that failed or came back empty is asked again next time.
- **No wait between chapters.** Near the end of a chapter, Beako gets the next chapter's pages ready, so it opens straight away.

### Fixed
- **More titles from Comick get a synopsis.** When Comick has none, Beako now falls back to MangaDex once it finds the title there.
- **Retry on a title page** no longer runs two loads at once.

Beako uses comick.dev only for discovery and tracking: it never reads chapters or images from Comick. Not affiliated with Comick, MangaDex, Mangayomi or Neko. The extension bridge and site templates are adapted from [Mangayomi](https://github.com/kodjodevf/mangayomi) and its extensions (Apache-2.0). Country flags from [flag-icons](https://github.com/lipis/flag-icons) (MIT).

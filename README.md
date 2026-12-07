# FlixPlay – CloudStream extension

A CloudStream 3 extension for **flixplay.site.je**. It reuses the site's own
catalogue (TMDB metadata) and plays the streams in CloudStream's built-in
player, with HLS quality, audio-track and subtitle selection.

## Install

1. Open CloudStream → **Settings → Extensions → Add repository**.
2. Paste this repository URL:

```
https://raw.githubusercontent.com/rpgamerzn/FlixPlay-CloudStream/builds/plugins.json
```

3. Install **FlixPlay** and open it.

## Features

- Popular movies & series home page, search, quick search
- Full details: plot, rating, genres, trailers, recommendations
- Season / episode browsing
- Multiple servers from the FlixPlay API; streams are resolved to direct HLS
  so CloudStream's native player handles quality, audio and subtitles
- Built-in support for the site's rotating `__test` anti-bot cookie

## Notes

- This is a personal/testing plugin. It scrapes a third-party site and does
  not host any media itself.
- The site has several embed providers. The **Vidly / Filmu** source is the
  most reliable; the plugin also tries the other servers opportunistically.

## Build

Pushing to `main` runs GitHub Actions, which compiles the plugin and publishes
the `.cs3` and `plugins.json` to the `builds` branch.

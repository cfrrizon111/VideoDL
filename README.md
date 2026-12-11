# VideoDL

An Android video downloader built with Kotlin and [yt-dlp](https://github.com/yt-dlp/yt-dlp). Share a link from any app, or tap the floating button, and the video is saved to your phone.

## Three tabs

**Download (no login).** Paste a link, share one to VideoDL, or tap the floating ⬇ button.
- Public Instagram posts, reels and multi-photo carousels: every photo and video, no login
- Facebook public videos and reels, YouTube, TikTok, X and other sites supported by yt-dlp
- Quality choice: best MP4, up to 720p, or MP3 audio only

**Profile (Instagram login).** Enter a username and pick what to save:
- Posts and reels (latest 12 / 50 / 200 / all)
- Current stories
- Story highlights, one folder each
- Full-size profile picture

Files go to `Downloads/VideoDL/<username>/Posts`, `Stories` and `Highlights`. Requests are spaced out, the run stops if Instagram starts limiting, and re-running skips files you already have.

**History.** Tap a saved file to open it.

Other features:
- Downloads run one at a time in a queue, with a progress notification
- **Cancel all** stops the current download and clears the queue
- yt-dlp updates itself on first use, so sites keep working

## Limits

- Instagram limits no-login requests. If a post fails, wait a few minutes. Stories and private accounts need the login.
- Use a spare Instagram account for the Profile tab. Instagram can restrict accounts that download a lot.
- Instagram Instants (view-once photos) are not supported.
- Facebook profiles, photo posts and private videos are not supported.

## Tech stack

| Area | Used |
|---|---|
| Language | Kotlin |
| Download engine | yt-dlp via [youtubedl-android](https://github.com/yausername/youtubedl-android), FFmpeg for merging and MP3 |
| Android | Foreground service, MediaStore, overlay window, share intents, coroutines |
| CI/CD | GitHub Actions builds a signed APK on every push |

## Install

1. Open the **Actions** tab and select the latest green run.
2. Download the **VideoDL-debug-apk** artifact, unzip it and install `app-debug.apk`.

Requires Android 10 or newer.

## Build it yourself

Push to `main` and GitHub Actions builds the APK automatically, or run `gradle assembleDebug` locally with JDK 17.

## Notes

- Works with sites supported by yt-dlp. DRM-protected services (Netflix, Prime Video and similar) are not supported.
- Only download content you have the right to save.
- The repo includes a debug signing key so updates install over older versions. It's for personal use, not Play Store release.

# VideoDL

An Android video downloader built with Kotlin and [yt-dlp](https://github.com/yt-dlp/yt-dlp). Share a link from any app, or tap the floating button, and the video is saved to your phone.

<!-- Add screenshots: upload images to a `screenshots/` folder and they will show here -->
<p>
  <img src="screenshots/home.jpg" width="250" alt="Home screen" />
  <img src="screenshots/share.jpg" width="250" alt="Share menu" />
</p>

## Features

- **Share-menu integration:** tap Share → VideoDL in any app or browser
- **Floating button:** copy a link anywhere, tap the ⬇ bubble, and the download starts
- **Quality choice:** best-quality MP4, up to 720p, or MP3 audio only
- **Instagram:** stories, highlights, reels and posts. A multi-photo post downloads every photo and video in one go (needs a login inside the app)
- **Download history:** tap a saved file to play it
- **Cancel** running downloads
- **Progress notification** while downloading in the background
- **Self-updating engine:** yt-dlp updates itself on app start, so sites keep working
- Files are saved to `Downloads/VideoDL`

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

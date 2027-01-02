# arrows FjHome Tweaks

[![GitHub stars](https://img.shields.io/github/stars/ryuya0124/arrows-m08-fjhome-tweaks?style=flat-square&color=e0a500)](https://github.com/ryuya0124/arrows-m08-fjhome-tweaks/stargazers)
[![GitHub release downloads](https://img.shields.io/github/downloads/ryuya0124/arrows-m08-fjhome-tweaks/total?style=flat-square&color=007ec6)](https://github.com/ryuya0124/arrows-m08-fjhome-tweaks/releases)
[![GitHub release](https://img.shields.io/github/v/release/ryuya0124/arrows-m08-fjhome-tweaks?style=flat-square&color=2da44e)](https://github.com/ryuya0124/arrows-m08-fjhome-tweaks/releases/latest)
![Android 16](https://img.shields.io/badge/Android-16-168454?style=flat-square&logo=android&logoColor=white)

[日本語](README.md) | **English**

A **Vector module & companion settings app** for FCNT **arrows Alpha (M08)** that enhances the stock **arrows Home** launcher with icon-origin launch animations, parallel/reversible open-close transitions, and MultiplePictureWallpaper rotation flicker mitigation.

It works without modifying the stock launcher APK, and each feature can be toggled individually with instant apply.

> **Latest Release**
> The latest release is **[v1.6.6](https://github.com/ryuya0124/arrows-m08-fjhome-tweaks/releases/tag/v1.6.6)** (includes in-app Open Source Licenses viewer and full third-party license texts).

---

## Features

### Animations

- **Restore icon-origin app launch animations**: Restores the standard Android launch transition expanding from the tapped app icon instead of the simplified stock arrows Home transition.
- **Parallel & reversible open/close animations**: Smoothly animates the app and home screen in parallel, supporting swipe-up cancellation back to Home mid-launch.
- **Fast app switching & re-tap during closing transitions**: Allows tapping icons on Home, dock, or open folders while a close animation is still playing, seamlessly closing the previous app while opening the next one.

### Wallpaper

- **MultiplePictureWallpaper rotation / black-screen mitigation**: Suppresses momentary black screens and stretched wallpaper frames during rotation or display-size changes when using MultiplePictureWallpaper (inactive if not installed).

---

## Supported Environment

| Item | Details |
|---|---|
| Target Device | FCNT **arrows Alpha (M08)** (Android 16 / `arm64-v8a`) |
| Framework | **Vector** (libxposed API 102) |
| Required Scope | **arrows Home** (`com.fujitsu.mobile_phone.fjhome`)<br>**System UI** (`com.android.systemui`) |
| Optional Scope | **MultiplePictureWallpaper** (`jp.kamesan.android.multiple_picture_wallpaper_2`) — only if using wallpaper mitigation |

*The app itself declares minSdk 35 (Android 15), but behavior outside arrows Alpha (M08 / Android 16) is untested.*

---

## Installation & Updates

1. Download the signed APK from [Releases](https://github.com/ryuya0124/arrows-m08-fjhome-tweaks/releases).
2. Install via ADB using the included safety check script:

```bash
./scripts/safe-install.sh -s <device-serial> <path-to-apk>
```

3. Open **Vector Manager**, enable **arrows FjHome Tweaks**, and verify that **arrows Home** and **System UI** (plus **MultiplePictureWallpaper** if used) are enabled in scope.
4. For the first installation only, restart arrows Home and System UI (or reboot once). Subsequent updates support automatic hot-reload from the settings app.

---

## Settings & Controls

| Category | Option | Description | Default |
|---|---|---|---|
| Animation | **Restore app launch animation** | Enables icon-origin launch animations. | ON |
| Animation | **Parallel & reversible animation** | Enables parallel open/close transitions, mid-launch swipe-back, and fast switching during close transitions. | ON |
| Wallpaper | **MultiplePictureWallpaper fix** | Mitigates rotation black screens and stretching. | ON |

- **Advanced animation tuning**: Customize timing and spring stiffness for launch and return-to-home transitions, with presets to restore either the optimized profile or stock arrows defaults.
- **Crash protection (Safe Mode)**: Automatically disables hooks after 3 consecutive startup crashes and can be reset manually from the app.
- **Open Source Licenses**: Full license texts for the app and all bundled third-party libraries can be viewed directly from the app.

---

## Building from Source

Requires JDK 21 and Android SDK:

```bash
./gradlew assembleRelease
```

Without signing properties configured, Gradle outputs an unsigned release APK.

## License

[MIT License](LICENSE)

## Support development

If this project helps you, consider supporting my work on [GitHub Sponsors](https://github.com/sponsors/ryuya0124).

[![Support development](https://img.shields.io/badge/Sponsor-EA4AAA?style=for-the-badge&logo=githubsponsors&logoColor=white)](https://github.com/sponsors/ryuya0124)

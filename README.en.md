# WangFind · 望寻

[简体中文](README.md) · [Contributing](CONTRIBUTING.md) · [Security](SECURITY.md)

An offline Android file manager for finding recent downloads and searching Chinese filenames by pinyin. Browse folders, select multiple files, copy, move, rename, restore from trash and work with ZIP archives.

**0.1.0-dev15 · Android 8.0+ · Developer preview**  
Test on spare copies. Full validation on Huawei hardware is pending. No stable APK is offered here.

## What's new in dev15

- Open the search command panel to combine folder, type and date filters. Edit or remove individual conditions, or select several extensions in one condition.
- Select attachments in WangFind when the calling app allows an external picker. The caller controls accepted types and multiple selection. Only confirmed files receive read grants.
- On one Huawei device, WeChat exposed the standalone picker. ChatGPT exposed the WangFind document source in the system picker without a launch button. Other versions may differ. End-to-end compatibility is still under evaluation.

[Android preview](https://github.com/uwulileweho409-rgb/WangFind-Android/releases) · [Changelog](CHANGELOG.md)

## Try it

Wait for the initial local index. Search for `bysj` or `biyesheji` to find 毕业设计.pdf. Tap the folder icon to reveal its location. Try `path:Download ext:zip`, `size:>100MB` or `is:pending`. Pending items may still be changing.

<img src="docs/delivery/dev12/screens/keyboard-second-open.png" width="520" alt="搜索毕业设计 · Search results">

<img src="docs/delivery/dev12/screens/picker-title-320-f200.png" width="210" alt="大字号文件选择器 · File picker at 200% font size">

dev12 screenshots. Landscape search and large-text picker with synthetic data.

## Privacy and limitations

Full storage management on Android 11+ requires All files access. Android still restricts other apps’ private directories. Search runs locally. The app's main manifest declares no Internet permission. Opening or sharing gives the chosen receiver access to the selected content.

Wait for ZIP writes to finish and reopen the preview before extracting. Concurrent changes can yield stale output. Keep originals until verified. Some devices may fail to open permission settings. If signatures differ, stop installation. Removing the app or clearing data may lose trash recovery records.

## Build

Install JDK 17, Android SDK Platform 35, Build Tools 35.0.0 and platform-tools. Set `ANDROID_HOME` or local `sdk.dir` in `local.properties`. The first build downloads Gradle 8.9 and dependencies. On Windows use `.\gradlew.bat`.

```sh
./gradlew --version
./gradlew --continue :app:testDebugUnitTest :app:lintDebug :app:assembleDebug
```

Use `app/build/outputs/apk/debug/app-debug.apk` on a disposable emulator. Debug builds cannot update privately signed installs.

## License

Original WangFind code is licensed under the GNU General Public License version 3 only (SPDX: GPL-3.0-only), without warranty to the extent permitted by law. See [LICENSE](LICENSE) and [third-party notices](THIRD_PARTY_NOTICES.md).

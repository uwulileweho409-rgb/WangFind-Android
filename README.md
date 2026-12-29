# 望寻 WangFind

[English](README.en.md) · [参与开发](CONTRIBUTING.md) · [安全反馈](SECURITY.md) · [GPL-3.0-only](LICENSE)

望寻是一款 Android 离线文件管理器。在首页找回刚下载的文件，或者用拼音首字母搜索记不清全名的旧文档。支持多选、复制、移动、重命名、回收站和 ZIP 压缩解压。

**0.1.0-dev14 · Android 8.0 及以上 · 开发预览**  
请先用副本试用。这个版本没有经过华为真机完整验收。没有提供正式版下载。

## dev14 更新

- 搜索结果刷新、排序或翻页后，可继续操作原先选中的文件。若检测到文件被替换或权限已变化，望寻会停止操作。
- 修复回收站因无关目录更新而打断永久删除确认的问题。保留永久删除确认和回收记录校验。
- 改进多窗口目录更新、批量改名回滚提示和 ZIP 输入文件检查。

本次发布源码与测试。开发环境中有 197 项定向用例通过，Android 12 模拟器已验证从 dev13 同签名覆盖安装。自行构建的调试包使用不同签名。详见[版本记录](CHANGELOG.md)。

## 试一次搜索

授权后等待首次索引完成。首页会区分历史文件和近期新增。点击搜索结果的文件夹图标，可进入文件所在位置。

| 输入 | 查找内容 |
| --- | --- |
| `bysj` 或 `biyesheji` | 文件名含“毕业设计”的文档 |
| `今天 pdf` | 今天收到的 PDF |
| `path:Download ext:zip` | 路径含 Download 的 ZIP |
| `size:>100MB` | 大于 100 MiB 的文件 |
| `is:pending` | 系统尚未确认写入完成的条目 |

<img src="docs/delivery/dev12/screens/keyboard-second-open.png" width="520" alt="搜索毕业设计 · Search results">

<img src="docs/delivery/dev12/screens/picker-title-320-f200.png" width="210" alt="大字号文件选择器 · File picker at 200% font size">

截图来自 dev12，展示合成数据下的横屏搜索与双倍字号文件选择器。

## 权限与边界

- Android 11 及以上的全盘管理需要“所有文件访问权限”。仅在信任应用且需要此功能时授权。系统仍会限制其他应用的私有目录。
- 索引和拼音匹配在设备上运行。应用主清单没有声明联网权限。打开或分享时，接收应用可读取你选中的内容。
- 正在改写的 ZIP 可能产生过期解压结果。请等写入停止，关闭旧预览再打开，核对输出前保留原件。部分系统可能无法跳转到授权页面。
- 回收站依赖本地记录。签名不兼容时请停止安装，避免卸载或清数据导致恢复记录丢失。

## 从源码构建

安装 JDK 17、Android SDK Platform 35、Build Tools 35.0.0 和 platform-tools。设置 `ANDROID_HOME` 或在本地 `local.properties` 指定 `sdk.dir`。首次构建需联网获取 Gradle 8.9 和依赖。Windows 使用 `.\gradlew.bat`。

```sh
./gradlew --version
./gradlew --continue :app:testDebugUnitTest :app:lintDebug :app:assembleDebug
```

输出为 `app/build/outputs/apk/debug/app-debug.apk`。请使用空白模拟器测试，调试签名无法覆盖私测签名。

## 许可

望寻原创代码采用 GNU 通用公共许可证第 3 版，仅限此版本（SPDX: GPL-3.0-only）。在法律允许的范围内不提供担保。见[许可证全文](LICENSE)与[第三方声明](THIRD_PARTY_NOTICES.md)。

# 参与望寻 · Contributing

1. 先用合成文件在空白模拟器复现。记录版本、Android API、屏幕尺寸、授权状态、最短操作步骤和预期结果。涉及数据安全的问题请走[私密反馈](SECURITY.md)。
2. 每次提交只解决一个问题。文件操作应在取消、空间不足和授权失效时保留原件。搜索与扫描避免占用主线程。变更权限时说明原因。
3. 按 [README](README.md) 执行单测、Lint 和调试构建。需要设备时只连接一个可清空的模拟器，再运行 `./gradlew :app:connectedDebugAndroidTest`。在 PR 中列出通过、失败和未执行项。界面变更附合成数据截图。
4. 不提交私钥、口令、个人文件、真实日志或本地 SDK 配置。新增依赖需注明来源、版本、许可证、所需声明和用途。

请仅提交有权按 GPL-3.0-only 授权的原创贡献。第三方内容须保留上游声明。

Keep each pull request focused. Include a synthetic reproduction, expected behavior, test results and any untested cases. Follow the [build steps](README.en.md). Run device tests only on a disposable emulator. Preserve originals on failure or cancellation. Submit original contributions under GPL-3.0-only and document third-party provenance and licenses.

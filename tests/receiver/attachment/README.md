# 通用附件收件测试

仅在隔离的 Android 12 x86_64 模拟器中安装。客户端是独立 UID 的 testOnly 应用，无存储和网络权限，使用一次性测试证书，不能替代望寻安装包。仅把以下合成文件返回给此客户端。不要在真实设备或使用真实数据的模拟器上运行。

## 本地策略测试与构建

```sh
out=$(mktemp -d)
src=tests/receiver/attachment
javac -d "$out" "$src/AttachmentPolicy.java" "$src/test/AttachmentPolicyTest.java"
java -cp "$out" com.wangfind.journey.attachment.AttachmentPolicyTest
python3 -B tests/receiver/build.py --attachment --out "$out/WF15Receipt.apk"
```

本轮主机输出为 `WF15_CLIENT_POLICY_OK files=2 negative=35`，客户端 APK 已构建并通过签名校验。上面只校验收件规则，跨应用结果需在模拟器上另行记录。

## 系统操作

明确指定测试设备序列号，确认已安装望寻，使用 `adb -s "$serial" install -t "$out/WF15Receipt.apk"`。在隔离空目录中准备两份合成文件。下面使用固定的 8 位小写十六进制标识作为示例，重新运行请选用新的标识和目录。

```sh
set -C
printf 'WF15 f71552a9 text\n' > wf15-f71552a9.txt
printf '%%PDF-1.4\n%%WF15 f71552a9\n%%%%EOF\n' > wf15-f71552a9.pdf
```

上传到模拟器内新建的专用测试目录并等待望寻发现。一次仅运行一个场景，启动后须在设备时间 180 秒内完成。结果页点文字结束本次测试，确认上一操作已结束后再启动下一个场景。

```sh
client=com.wangfind.journey.attachment
mode=PICK
adb -s "$serial" shell am start -n "$client/.AttachmentActivity" -a "$client.$mode" --es nonce f71552a9
```

- PICK 由调用方直接请求望寻选择纯文本，选中合成 TXT 并确认。
- PAIR 允许多选，只接受纯文本和 PDF，需返回上述两个不同文件。
- CANCEL 在选择界面取消，应收到取消状态且无数据。
- OPEN 经系统 DocumentsUI 进入望寻，选择纯文本。记录系统实际返回的权限位。客户端不申请持久权限或试写。
- ARM_SINGLE 或 ARM_PAIR 在看到 READY 后点击退出，在望寻主动分享一项 TXT 或上述两项，在系统选择器中明确点选 WF15Receipt。只对该次场景临时开放分享接收入口。

收件方核对返回结构、内容 URI、类型、数量、标识、文件名、大小、文件标志及内容字节。GET_CONTENT 和主动分享要求逐项只读，不得有目录、写入或持久授权。拒绝结果仅显示阶段名，不记录 URI、真实内容或路径。

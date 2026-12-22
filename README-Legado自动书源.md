# 墨水瓶阅读器 · Legado v3.26.120811

基于 Legado（开源阅读）源码构建的 Android 版本，增加了“粘贴/添加网址后自动探测可用书源”的能力。当前版本已重新构建并验证：向书架添加真实网址后，可自动识别书源、显示书名作者和章节目录，并能正常加载正文阅读页。

## 产物

| 文件 | 大小 | 适用设备 |
|---|---:|---|
| `墨水瓶阅读器-legado-v3.26.120811-arm64.apk` | 12,842,977 bytes | 现代 ARM64 手机 |
| `墨水瓶阅读器-legado-v3.26.120811-universal.apk` | 22,185,411 bytes | 通用安装包 |

SHA256：

- arm64：`68D952947E3A7EEEBC1FDE9BE798B1096F0C5EBD238928DF14736EB818AD4A08`
- universal：`EECBCA9B554FEED0C937E4DF67CF3EAB83A166FA0EAFAAEC9F8DAA562258B25D`

## 应用信息

- 包名：`shutiao.reader.release`
- versionCode：`10000`
- versionName：`3.26.120811`
- minSdkVersion：`24`
- targetSdkVersion：`36`
- 签名方案：v2（apksigner 校验通过）
- zipalign 校验：通过

## 安装

```powershell
adb install -r -t "墨水瓶阅读器-legado-v3.26.120811-universal.apk"
```

或使用 arm64 版：

```powershell
adb install -r -t "墨水瓶阅读器-legado-v3.26.120811-arm64.apk"
```

## 使用

1. 打开应用，进入书架。
2. 点击右上角 **More menu** → **Add url**。
3. 粘贴或输入书籍详情页网址，例如 `https://www.sudugu.cc/1916/`。
4. 确认后应用会自动探测可用书源并把书加入书架。
5. 点击书封面进入阅读页，正文会自动加载并可翻页。

## 已验证

在独立模拟器 `ink_reader`（Android 14 / API 34 / emulator-5556）上完成真机流程验证：

- 添加 `https://www.sudugu.cc/1916/` 后成功识别书源；
- 书架显示 `大奉打更人`、`923` 章、`作者：卖报小郎君`；
- 打开第 1 章后正文完整显示，页脚为 `1/3`；
- 截图证据：`.shots/read-latest.png`。

## 说明

该 APK 由现有 Gradle 工程执行 `:app:assembleAppRelease` 构建，构建成功；单元测试 `AutoRuleE2ETest` 通过。box 技能面向 iOS/Xcode/Mac，不适用于此 Android 项目；android-apk-builder 技能建议已有 Gradle 项目优先用 Gradle 构建并验证，本流程遵循了该要求。

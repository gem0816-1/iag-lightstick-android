# 公开版验证记录

2026-12-01，在独立公开副本上验证 v0.9.33/code43。使用 JDK 21、Gradle Wrapper 9.7.1、AGP 9.3.2 和 Kotlin/Compose 2.4.10。

```powershell
.\gradlew.bat :app:assembleDebug :app:assembleRelease :app:assembleDirect :app:bundleRelease :app:testDebugUnitTest :ampp-glass:testDebugUnitTest :app:lintDebug :app:lintRelease :app:lintDirect -I tools/play-bundle-check.init.gradle checkPlayBundle --offline --console=plain --rerun-tasks
```

Gradle 返回 `BUILD SUCCESSFUL in 4m 46s`，245 项任务全部实际执行。

| 检查 | 实际结果 |
| --- | --- |
| Debug、Release、Direct APK 与 Release AAB | 均构建成功。三个 APK 包名均为 `com.iag.lightstick`，版本 v0.9.33/code43。安装更新权限仅见于 Direct。 |
| JVM | App 120 项，玻璃模块 92 项。0 失败、0 错误、0 跳过。 |
| Android Lint | Debug 0 错误、21 警告、7 提示。Release 0 错误、23 警告、7 提示。Direct 0 错误、21 警告、7 提示。 |
| AAB 结构和签名 | bundletool 验证及 Manifest/config 导出成功，`jarsigner` 返回 `jar is unsigned`。 |
| 16 KB 静态兼容 | AAB 中四个 ABI 的 ELF 段和打包对齐通过。三个 APK 的 `zipalign -c -P 16 4` 均退出 0。 |
| 网页后台 | `npm run lint` 与 `npm run build` 通过。37 项 Python 测试通过。 |
| 本地 HTTPS 后台 | Edge 完成登录、两栏与窄屏布局、备注保存、真实签名 APK 从 code42 切换到 code43、历史 APK 下载及哈希核对。测试使用临时数据库与发布目录。 |
| 设备和 Play | `adb devices -l` 退出 0，在线列表为空。手机安装、BLE、16 KB 设备运行与 Google Play 审核未执行。 |

本地构建产物的哈希见 [validation-results.json](validation-results.json)。

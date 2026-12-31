# 第三方声明

## 源码衍生关系

本仓库是 **N3urda/hongguoTV**（GPL-3.0）的搬迁式重构，源码与其 main 分支
[`eea73e6a`](https://github.com/N3urda/hongguoTV/commit/eea73e6a)（2026-09-23 提交，2026-10-26 在线核验）同源：

- 上游仓库：https://github.com/N3urda/hongguoTV
- 原生应用源码与派生实现以 **GPL-3.0-only** 发布，许可证全文见 [LICENSE](LICENSE)。
- 本仓库相对上游的改动：模块结构重划（7 个 Gradle 模块 + 依赖方向强制校验）、协议层与业务层分离、
  移除首页推荐 / 榜单 / 局域网与扫码服务、本地数据层与季线逻辑重写。
  应用内更新为本仓库重写（2026-10-26 加回：CNB / GitHub 双源，自建清单与下载，非上游实现）。
  逐阶段的搬迁记录见提交历史。
- `core` 中的内容请求签名、Spade URL / key 处理、MP4 CENC 处理是以下 GPL-3.0 源码的 Kotlin 移植：
  - drpys, `spider/js/红果果[短].js`
  - [`woshishiq1/drpys` @ `22261adf`](https://github.com/woshishiq1/drpys/tree/22261adfa31435e3b3ef5a730b8a2a75bcaf1715)（2026-10-26 在线核验快照可达）
  - 对照源与许可全文：`licenses/LICENSE.drpys`（建仓前取回归档，原对照源为旧仓库 `vendor/hongguo.cjs`）
  - 本仓库改动：完整 Kotlin 实现；加密媒体通过 Media3 DataSource 直接读取；增加样本边界检查、子样本处理和 AVC 原始编码恢复。
  - 原 drpys 版旧签名（`v04.06.04`、hash branch 0）已于 2026-12-30 整体移除。
- `core` 的 **V5 请求签名**（F13 field 13 / Medusa v04.10.03 / Helios / Gorgon / AES-V5、播放 V5 请求组装、设备信封派生）
  移植自 **beilunyang/openhongguo** 0.4.2（Apache-2.0）：
  - 上游仓库：https://github.com/beilunyang/openhongguo
  - 许可全文：`licenses/LICENSE.openhongguo`（Apache-2.0；与 GPL-3.0-only 兼容，保留原声明）
  - 移植范围：`core/protocol/{F13V5,MedusaV5,HeliosV5,GorgonV5,PlaybackV5Aes,PlaybackV5Signer,Signer,V5Tables}.kt`、
    `Bytes.kt` 的 `getIv`、`MultiVideoRequest.kt` 的播放请求体字段序；
    签名黄金向量（`core/src/test/resources/protocol/v5/`）取自其 `internal/protocol/sign/testdata`。
- 工程骨架思想源自旧仓库；旧仓库骨架派生自 @react-native-tvos/template-tv 0.81.0-0（MIT，版本号取自旧仓库 `vendor/NOTICE.md` 的记载），许可全文见 `licenses/LICENSE.template-tv`。

APK 不包含 Node、React Native、JavaScript 引擎或该 JavaScript 源文件。本应用不是内容平台官方客户端。

## 依赖

- Kotlin 标准库：https://github.com/JetBrains/kotlin — Apache-2.0
- kotlinx.coroutines：https://github.com/Kotlin/kotlinx.coroutines — Apache-2.0
- AndroidX Media3：https://github.com/androidx/media — Apache-2.0
- OkHttp / Okio：https://github.com/square/okhttp / https://github.com/square/okio — Apache-2.0
- AndroidX core：https://developer.android.com/jetpack/androidx — Apache-2.0
- 导航与排序图标（`uikit` 内的矢量图）取自 Material Icons：https://github.com/google/material-design-icons — Apache-2.0
  （品牌标记为本项目自绘，随源码以 GPL-3.0-only 发布）
- org.json（仅 JVM 工具，APK 使用 Android 内置实现）：https://github.com/stleary/JSON-java — 公有领域声明
- JUnit（仅测试）：https://github.com/junit-team/junit4 — EPL-1.0

> 各阶段搬迁若引入新依赖，必须同步更新本清单。

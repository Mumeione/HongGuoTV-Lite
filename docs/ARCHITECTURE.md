# 架构

## 一句话

把变化挡在接缝后面：上游协议会变、存储介质会变、播放实现会变、遥控器布局会变。
每个「会变」的东西都有一个专门的接缝，接缝之外的人不需要知道它变了。

## 模块与依赖

```
app               壳：Activity、导航、依赖组装
├── feature-catalog   搜索 / 收藏 / 历史 / 设置
├── feature-detail    详情 / 收藏系列
├── feature-player    播放页 / 侧栏 / 播放会话
├── uikit             设计令牌 / 控件 / 焦点图 / 页面骨架
└── data              端口实现：上游 HTTP / 本地存储 / 取流 / 封面 / 诊断
    └── core          纯 JVM：protocol / model / port / usecase
```

| 模块 | 类型 | 不得依赖 |
| --- | --- | --- |
| `core` | `kotlin("jvm")`，无 Android SDK | 任何本工程模块 |
| `data` | android library | `uikit`、`feature-*` |
| `uikit` | android library | `data`、`feature-*` |
| `feature-*` | android library | 互相之间、`data` |
| `app` | android application | —（顶层） |

依赖方向由根 `build.gradle.kts` 在**配置期**校验，反向依赖会让任何 Gradle 任务直接失败。
`-Plite.skipRules=true` 只在排查 Gradle 自身问题时用。

三条由此获得的性质：

1. **`core` 可脱机单测。** 没有 Android SDK，`import android.*` 编译不过，业务逻辑必须纯。
2. **页面互不感知。** 目录页要跳详情，调 `Navigator.toDetail(id)`，不知道详情页在哪个模块。
3. **换实现只改一处。** feature 只依赖 `core.port` 的接口，实现由 `app` 注入；
   换存储介质不需要动任何页面。

## 端口

六个业务端口 + 五个支撑端口。业务端口回答「要做什么」，支撑端口回答「怎么做才不散」：

| 端口 | 接口 | 背后藏着 |
| --- | --- | --- |
| `ContentPort` | `search / suggest / detail / seasons / stream` | 端点表、签名、HTTP、字段解析、季线排序、锚点补全、清晰度选择 |
| `ProgressPort` | 进度 / 历史 / 写入 | prefs 键、编解码、写队列、节流 |
| `FavoritesPort` | 收藏 / 季键 / 季线缓存 / 确认更新 / 当前季 | 系列语义、LRU、检查结果 |
| `SettingsPort` | 读 / 原子更新 | 七项偏好的读写路径 |
| `MediaPort` | `open(vid, maxHeight) → MediaStream` | Range 分段、CENC 索引、逐样本解密 |
| `Navigator` | `toCatalog / toDetail / toSeries / toPlayer / back` | 页面栈与返回语义 |
| `ArtworkPort` | `load / prefetch / cancelPage / trim` | 优先级队列、LRU、磁盘缓存（200 文件 / 30MB / 落盘压缩 512px JPEG）、低内存分档 |
| `DiagnosticsPort` | `stage / event` | 五段探针与日志节点 |
| `DecoderCapabilities` | `supports(codec)` | 平台 `MediaCodecList` 查询；取流选档先按它过滤，避开本机解不了的编码 |
| `UpdatePort` | `check / download / autoCheck` | CNB+GitHub 双源清单、版本比较、下载状态机（安装 Intent 在 `app` 层） |
| `DevicePort` | `reRegister()` | 强制重新注册一台设备；自动换新藏在 `ContentPort` 背后 |

**换设备只有一道门：`data/DeviceGate`。** 内容请求（搜索/联想/详情/季线）与取流都经它带着身份执行；
「何时换、换几台、同设备重试几次」按两套固定策略判定：内容请求只在平台明确码 `263175 / 263176` 时
换 1 台并重试 1 次；取流在同设备连续 2 次 200 空体（间隔 300ms）后才换，一次最多换 2 台，
外层同样受平台码规则覆盖。换新成功后由门卫回调刷新签名器并作废旧搜索游标；
`DeviceSession` 只管注册、落盘、档案轮换与注册失败后 60 秒退避；
限流退避与换备用地址仍属 `StreamResolver` 的单次尝试。

`ContentPort` 只有五个方法，这是刻意的：把「上游长什么样」全部挡在背后，
调用方只谈业务（搜索、详情、季线、取流）。协议细节见 [PROTOCOL.md](PROTOCOL.md)。

`ArtworkPort`、`DiagnosticsPort`、`DecoderCapabilities`、`UpdatePort` 与 `DevicePort` 是五个支撑端口：
它们不属于业务能力，但同样需要接缝，否则封面策略、日志字段、解码能力查询、更新流程与
设备身份的应急出口会重新散回每个页面。

## 状态归属

每个可变状态只有一个所有者，其他模块只能读或发事件：

| 状态 | 所有者 | 形态 |
| --- | --- | --- |
| 页面栈与来源 | `app` | 密封类 `Route` + `RouteStack`（规则是纯逻辑，可脱机单测；渲染在 `LiteActivity`） |
| 目录页 | `feature-catalog` | feature 字段持有（`CatalogFeature.currentTab`）；**当前 tab 也归它**，宿主不复制 |
| 播放 | `feature-player` | 密封类 `PlaybackState`（Idle / Preparing / Playing(pausedBy) / Ended / Failed） |
| 在途请求 | 每个 feature 自己的页面作用域 | 取消域局部化——打字不会取消搜索 |

两条硬规则：

- **路由不带 tab。** `Route.Catalog` 是标记；「用户在目录的哪一页」只有 `CatalogFeature` 知道。
  两边各存一份，切完 tab 再按返回就会拿到过期值。
- **宿主持有唯一的主线程作用域**（`AppGraph` 建、`onDestroy` 取消）。feature 收到的 `scope`
  都是它；写进度、写设置这类「必须活过页面」的动作挂它上面。

搜索/翻页的流程属于 `feature-catalog/SearchPager`（不碰 View）：首页清空与加载态、内存窗口、
缺页按序补拉、完整剧名命中锚点后补季线聚合（失败静默回退）、`SearchSessionExpired` 清空回第 1 页、
首页失败写 `SearchModel.error` 与翻页失败只回 `pageFailed` 的分类都在这里；`SearchPage` 只负责
输入框/联想/卡片与「把结果变成 toast、落焦和渲染」。`ContentPort.search` 与仓库里的游标/TTL 规则不动。

## 焦点状态归属

- **光标位置归 feature，不归页面**：目录页按 tab、详情页按页面标识存在 feature 层
  （`CatalogFeature.lastFocus` / `DetailFeature.lastFocus`），页面销毁重建后按它落点；
  页面自己那份 `FocusSession` 记忆只在本页存活期间有效。
- **「进页落在哪」是页面声明的阶梯，不是焦点图的第一个 key。** 回退链固定为
  「本次显式目标 → 本页记忆 → 页面阶梯 → 焦点图首项」，顶栏只能是最后兜底。
- **详情两页的焦点装配在 `DetailFocusPlan`（纯数据模块）**：页面只判「哪些键在屏上」并填
  `DetailFocusState`（检查键 / 重试键 / 附加键 / 排序键 / 网格 key / 长条侧翼），
  `DetailFocusPlanBuilder.build` 统一产出 sections、方向键出口、落焦阶梯与侧栏入口；
  `DetailPage.submitFocus` 按计划给出的 `keys` 反向向页面取 View——绑定清单只有计划一份，
  「段里声明了 key、views 里漏了它」在结构上不会发生。焦点 key 前缀两页仍各自保留（`detail:*` / `series:*`）。
  规则与断言见 `feature-detail/src/test/.../DetailFocusPlanTest.kt`。
- 焦点机制、选中语义与落点规则见 [UI/UI-RULES.md](UI/UI-RULES.md)。

## 失败分类

```kotlin
UpstreamError: Network / HttpStatus(code) / EmptyBody / Shape(path) / RiskControl(code) / Decrypt(step) / Device(step)
LocalError:    Storage / Corrupt(partition)
```

- **运行期失败**一律走这两类，UI 只按类型映射文案，不匹配中文字符串。
- **页面加载兜底不崩进程**（V1.0.0 审计 P1-3 起）：页面作用域里的加载调用一律走
  `core.usecase.loadCatching`——取消原样抛出，其余 `Exception`（含脏数据从仓库 `require`
  抛出的 `IllegalArgumentException`）归入失败态或按语义静默，不让它冒出 `launch`。
- **静态配置错误**（端点表坏了、缺参数）直接抛参数异常，在启动时就炸——包成 `UpstreamError`
  会让人误以为上游变了。
- **用 `runCatching` 包 suspend 调用会吞掉 `CancellationException`**（取消不是失败）。
  `data` 层的降级一律走 `runCatchingIo`（取消原样抛出，目前是 `ContentRepository` 内的私有工具）；
  第二个地方需要它时提到共用位置，不要各写一份。

## 收藏更新检查

- **每部只问一次**（`FavoriteUpdateCheck`）：季线里至少两季才问 `seasons()`，其余问 `detail()`。
  以前是 `detail + seasons` 两次，而 `seasons()` 在锚点没有专辑证据时还会补一次详情，
  100 部收藏的实际请求量是 200~500 次。
- **有意的取舍**：多季剧的「当前季又加了几集」只有在季线带了那一季时才看得到（plan 的相关作品
  通常不含锚点本尊，那一格是收藏时的快照）。**多季剧的日常更新不是重点，新季上线才是**——
  这是产品口径，不是 bug。
- **集数未知（0）是合法值**：季线里没有当前季时只写检查时间（`FavoriteUpdateRow(total = 0)`，
  `added` 恒 0），不拿别的季的数字顶——顶上去角标会写成「更新到第十一季 第60集」而 60 是上一季的。
- **自动检查分批**：12 小时有效期 + 全局 6 小时门槛 + 每轮最多 40 部（按最旧优先），
  100 部分三轮扫完；手动检查全量；离开收藏页即取消。
  6 小时门槛读**整轮时间**（`favoriteCheckRoundAt`），不是 `max(checkedAt)`：单部检查
  （剧集详情 / 选季页）也写 checkedAt，拿最大值当门槛会让"查了一部"停掉整轮 6 小时。
- 「有新集」判的是**本次探针集数 > 已知集数**，不读历史未读标记——那个标记只给卡片角标用。
- **整轮检查与单部检查是两套探针，分属两个用例**：整轮在 `FavoriteUpdateCheck`（省请求：缓存不足两季先问详情）；
  单部在 `SingleFavoriteCheck`（要答案：固定问 `seasons()`，两季以上落季线、记检查时间）。
  单部检查的集数来源由入口给：剧集详情页传详情集数、不改写收藏行当前季；选季页传 `null`
  （取季线里本次所查那一季的那一格，缺则 0）并把锚点写回当前季。
  「有没有新季」与文案仍由 `feature-detail` 的 `DetailText.checkFinding / checkStatus` 派生，用例只返回事实；
  `acknowledge` 永远记在本次检查的那一季（传入的 `Series.id`）上。两页不再各自写做请求、落库与失败兜底的并发样板。
- **入口按剧型分两处**（2026-10-29）：多季剧在**选季页**（检查结果就是季卡行上的新季），
  单季剧（没有季线）在**剧集详情页**。两处都写回 `checkedAt`，这一部因此退出自动轮转 12 小时。
  详情页键在"这一查查出了第二季"时会收起（入口归选季页），结果改用 toast 说一次。

## 封面

- 缓存键里的尺寸**按 64px 桶取整**：宽高是布局量出来的（hero 封面跟着右列文字高度走），
  不归桶就是「差几像素 = 一次新下载」；同一个 URL 换尺寸也不清屏（旧位图顶到新图贴上）。
- 落盘资格只有收藏 / 历史（`ArtworkSpec.persist`）；「继续看」与历史页是同一批 URL，
  因此也开落盘——不多占一个文件，只是不再每次重下。
- 季线封面**按当前分组**渲染：只建当前 7 张卡，翻组时重建这一行，不预先拉全部季的图。

## 本地数据的不变量

- **prefs 文件名 `native-library-v1` 不许改。** 升级安装读旧数据的唯一桥梁，
  改了等于让老用户的收藏与进度归零。更新检查的节流时间戳单独放 `update-check-v1`（非用户数据）；
  设备注册结果单独放 `device-session-v1`（与收藏/历史的写线程隔离，避免对同一 prefs 文件并发 `commit`；
  换文件意味着升级后重新注册一次设备身份）。
- **三个端口读的是同一份事实**（进度 / 收藏 / 设置分区），不许为了「干净」另开一份存储。
- **容量上限**（V1.0.0 容量治理）：历史 30 行、收藏 100 行（写入端按 `addedAt` 最旧淘汰）、
  季线缓存 20 条、封面磁盘 200 文件 / 30MB（落盘重编码为长边 512px JPEG）。
- 旧版遗留分区 `later` / `hidden` / `favorites` / `searches` **故意不读、不写、不删**；
  唯一例外是旧 `favorites`：迁移时只读一次（`PrefsLibrary` 的旧版迁移），之后同样不动。
  将来哪个端口要接管，先去旧仓库 `LibraryIndex` 查键名结构，并写迁移。
- 坏分区加载时不炸启动，但要在 `PrefsLibrary.corruptPartitions` 留痕，供诊断端口消费；
  分区内部的**单条坏行**（如收藏 id 非法）整条丢弃、不留痕——行级脏数据不值得让整页变错误态。

## 边界与体积纪律

- 明确不做：Compose、Leanback、重写媒体解密层、SQLite、多端同步、下载、榜单、推荐流。
- 不引入大型 UI 库；新增依赖必须同时更新 `NOTICE.md`。
- 日常验证只用 `./gradlew verify`（全模块单测 + 六模块 lint + `:app:assembleDebug`）；
  release 包只在发版时构建，版本号由 `HONGGUOTV_VERSION_NAME` / `HONGGUOTV_VERSION_CODE` 显式传入。

### 包体瘦身（2027-01-01）

同代码基线 `1,640,903 B` → 配置层后 `1,280,093 B`（−22.0%）→ 位图转 WebP 后
`1,222,232 B`（−25.5%）→ 去掉 media3-ui 后 `959,683 B`（累计 −681,220 B，−41.5%）。
前两步只改构建配置与资源格式；最后一步只动 `feature-player` 的播放画面实现。
配置层改动都在 `app/build.gradle.kts`：

- **库资源只保留 `zh-rCN` 与 `zh-rTW`**（`androidResources.localeFilters`）：应用自身文案都写在
  Kotlin 代码里（资源 `values` 只有主题），被过滤的是 media3-ui 等依赖自带的多语言翻译。
- **release 开启 `isShrinkResources`**（配合已有 `isMinifyEnabled`）：移除未被引用的库资源
  （`exo_*` 控件资源、androidx 通知模板等）。验证依据：全仓没有 `getIdentifier` 动态取资源，
  `R.drawable` 引用均为静态。
- **排除三项非运行时必需资源**（`packaging.resources.excludes`）：

| 排除项 | 是什么 | 为什么安全 / 验证依据 |
| --- | --- | --- |
| `okhttp3/internal/publicsuffix/**` | OkHttp 公共后缀表（约 41 KB） | 只有 `CookieJar` / `topPrivateDomain()` 会加载它；全仓无这两处引用，内容请求、取流、封面与更新下载都不经过该表 |
| `DebugProbesKt.bin` | kotlinx.coroutines 调试探针清单 | 仅调试探针使用，release 不加载 |
| `kotlin-tooling-metadata.json` | Kotlin 构建元数据 | 仅构建期工具读取 |

此外，自有位图（`drawable-*/tv_banner` 3 张 + `mipmap-*/ic_launcher` 5 张）全部转为**无损 WebP**
（PNG 共 101,181 B → WebP 43,232 B，解码像素与原图逐一比对一致），再省 57,949 B。

最后，**去掉 media3-ui**：播放画面只用到它的四条窄行为（黑底、缓冲转圈、FIT / ZOOM / FILL 比例、
切集保留末帧），改由 `feature-player/PlayerSurface` 自持（SurfaceView + 首帧前黑遮罩 + `ProgressBar`，
比例算术在 `VideoFrameSize.kt`，`VideoFrameSizeTest` 覆盖三档模式与兜底）；`ExoPlayerEngine` 用
`Player.setVideoSurfaceView` 绑定，仍只依赖 `media3-exoplayer`。`recyclerview` / `customview` 两个
传递依赖随 `media3-ui` 消失，包内 `exo_*` 资源与控件资源表清零（APK 条目 233 → 50，`resources.arsc`
41.8 KB → 8.4 KB）。`media3` 仍只出现在 `ExoPlayerEngine` 与 `StreamDataSource` 两个适配文件里。

验证：`./gradlew verify` 865 项全绿；瘦身后的 release 包在 TV_API23 实测安装启动、更新检查、
设备注册、封面、详情、季线、V5 取流与播放（起播、上下键切集旧帧保留）、桌面图标与横幅均正常。
三档画面比例由 `VideoFrameSizeTest` 覆盖（现有片源为 16:9，与屏幕同比例时三档观感一致）。
以后新增排除项，按上表写清是什么、为什么安全、怎么验证。

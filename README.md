# OHealth Fluid Unlock

针对 **OPPO 健康（`com.heytap.health`）** 的 libxposed API 102 模块。

它做三件事：

1. **解锁闸门** —— 把流体云的环境判定方法强制返回“支持”，让 App 内部的流体云管线继续往下走；
2. **注入卡片** —— 把命中内置白名单的第三方通知（百度地图、高德、外卖…）经
   `ExternalFluidCloudInjector` 组装成流体云卡片推给手表：标题 / 正文 / 图标 / 桌面距离方位指示窗；
3. **输出探针日志** —— 在数据分发的关键节点打印日志，用于定位载荷、模板与能力判定问题。

> 原生链路对第三方通知**不产卡**（做过对照实验，见下文「卡片注入」），
> 所以卡片内容必须由本模块自己组装；字段契约全部来自对 OPPO 健康 6.9.40 的反编译。

---

## 一、背景：流体云的判定链

分析 APK `OPPO 健康_6.9.40_f91e7bd_260930.apk`（versionCode 6094000，19 个 dex）得到的关键结论：

### 判定闸门（全部依赖 ColorOS 环境）

`NotificationBaseAbility$Info.isSupportFluid()` 是一道多重合取：

```
isAboveOS14()
  && !isFamilyDevice()
  && (非副机 || isSupportSecondFluid())
  && getApplicationInfo("com.oplus.pantanal.ums").metaData.supportWatch == 1
  && PantaCardTools.isSupportFluidCloud(ctx)
  && isDeviceSupportFluid() > 0
```

其中 `isSupportFluidCloud` 最终落到一次纯系统调用：

```java
// SeedlingIntentUtil.isSupportFeatureFromUms
Uri uri = Uri.parse("content://intelligent_data_expositor/switch");   // Constants.INTENT_PROVIDER_URI
ContentProviderClient c = cr.acquireUnstableContentProviderClient(uri);
Bundle r = c.call("isFluidCloudSupport", null, null);                 // 由 com.oplus.pantanal.ums 提供
return r.getBoolean("is_fluid_cloud_support");
```

解析不到 Provider 就直接 `false`。这就是非 OPPO 手机上流体云不工作的根因之一。

### 数据出口（与 ColorOS 卡片无关）

`FluidManager.sendCardData(...)` 的尾部依次做了这些事，**没有任何 ColorOS 卡片服务调用**：

```
applyNotifyLevel(...)
  → NotificationCompat.Builder.setLargeIcon/setContentTitle/setContentText → build()
  → new StatusBarNotification(...)
  → HealthNotificationBean.convert(sbn).setAppName(pkg)
  → ProcessorBase.buildWebpFollowUpBundle(bundle)
  → HealthNotificationRegisterCenter.onNotificationFluid(hnb, bundle)   ← 推送手表就在这一行
```

这个方法的**开头**才有白名单检查：

```java
FluidConfigCenter.getSupportApp(dataSourcePkgName);   // null 就 return false
```

### App 内置白名单（`FluidConfigCenter.defaultApps()`）

固定 23 项，另加 2 项按系统版本条件注入：

| 类别 | 条目 |
|---|---|
| OHealth 自有服务 | `com.heytap.health:pickup` 取单码提醒、`:carlock` 离车安心、`:safeguard` 出行守护、`:touchwf` 一碰传表盘、`:express` 快递 |
| 地图出行 | `com.baidu.BaiduMap` 百度地图、`com.autonavi.minimap` 高德地图、`com.sdu.didi.psnger` 滴滴出行 |
| 交通票务 | `com.umetrip.android.msky.app` 航旅纵横、`com.crgt.ilife` 国铁吉讯、`com.MobileTicket` 12306 |
| 外卖零售 | `me.ele` 饿了么、`com.sankuai.meituan` 美团、`com.sankuai.meituan.takeoutnew` 美团外卖、`com.pupumall.customer` 朴朴超市、`com.dianping.v1` 大众点评 |
| 电商票务 | `com.jingdong.app.mall` 京东、`com.taobao.taobao` 淘宝、`com.taobao.movie.android` 淘票票、`cn.damai` 大麦 |
| 支付/出行 | `com.eg.android.AlipayGphone` 支付宝、`com.jingyao.easybike` 哈啰 |
| 其他 | `com.teamtalk.im` TeamTalk |
| 条件项 | `com.coloros.sceneservice.quickapp.checkin` 考勤打卡（需 `com.oplus.pantanal.ums`≥`0x1039cf1` 且 `com.oplus.metis`≥`0xf48339` 且 `com.coloros.sceneservice`≥`0x1036e10`）<br>`com.coloros.sceneservice.quickapp.game` 体育赛事（需 `com.oplus.pantanal.ums` 版本达标） |

机型子集：`IWATCH_FLUID_LISTS`（Watch 系列 12 项）、`BAND2_FLUID_LISTS`（手环 2 项）。

---

## 二、模块做了什么

### 闸门 Hook（`[GATE]` 日志）

| 类 | 方法 |
|---|---|
| `com.oplus.pantanal.seedling.util.BaseTool$Companion` | `isSupport$seedling_support_manualRelease(Context,String,String,long)` → `true` |
| `com.oplus.seedling.sdk.utils.SeedlingIntentUtil` | `isSupportFeatureFromUms(Context,String,String)` → `true` |
| `com.oplus.seedling.sdk.SeedlingSdk` | `isSupportFluidCloud(Context)` → `true` |
| `com.oplus.pantanal.seedling.util.SeedlingTool` | `isSupportFluidCloud(Context)` → `true` |
| `com.heytap.health.watch.notification.NotificationBaseAbility$Info` | `isSupportFluid()` / `isSupportSecondFluid()` → `true`，`isDeviceSupportFluid()` → `1` |
| `NotificationAbility$Info` 等 deviceability 实现类 | 同样三项，按方法名容错匹配 |
| `FluidManager` | **兜底**：`init()` 返回后把 `supportFluid` 字段强制置 `true` |

### 容错设计

不同 ROM / 版本覆写能力判定的类并不一致，因此：

- 类不存在 → `SKIP (absent)`，INFO 级，不是错误；
- 方法不存在 → 先按**精确签名**找，失败再按**方法名**匹配同名重载，仍失败则 `SKIP (not declared)`；
- 最终由 `FluidManager.supportFluid` 字段兜底，不依赖任何单个判定方法被命中。

> 早期版本曾对 `NotificationAbility$Info#isSupportSecondFluid` 报 `NoSuchMethodException`——
> 该方法只在接口 `NotificationBaseAbility$Info` 中声明，实现类并未覆写。
> 现已改为容错查找，此类情况不会再报错。

### 探针 Hook（`[OBS]` 日志）

| 类 | 方法 | 作用 |
|---|---|---|
| `HealthNotificationRegisterCenter` | `onNotificationFluid(HealthNotificationBean, Bundle)` | **推手表必经之路**，所有卡片都经过 |
| `FluidManager` | `sendCardData(CardViewInfo, SeedlingUIData, boolean, Integer, Function1)` | 卡片数据出口 |
| `FluidConfigCenter` | `getSupportApp(String)` | 白名单查询，命中即内置支持 |
| `ExternalFluidCloudInjector` | `doInject(Bundle)` / `doRemove(Bundle)` | 外部注入通道 |

`Bundle` 参数会被完整展开打印（字节数组只显示长度）。

### 卡片注入与多场景模板引擎（`[INJECT]` / `[BRIDGE]` 日志）

原生链路对第三方 App 的通知**不产卡**（做过对照实验：`sendCardData` / `cloudPush` 一次都没命中），所以卡片内容由本模块经 `ExternalFluidCloudInjector`（6.11.10+ 为 `...impl.fluid.external.a`）组装下发。

基于对 **OPPO 健康 6.11.10** 与手表端 **桌面（`com.heytap.wearable.launcher`）** 的反编译，`FluidTemplateRouter` 会按应用与通知内容自动路由到手表原生流体云模板（不再全部退化成 `center:compat`）：

| 场景 | 适用应用 / 触发特征 | 手表原生 `KEY_TYPES` | 核心槽位与特性 |
|---|---|---|---|
| **外卖 / 快递（3 段进度）** | 美团、美团外卖、饿了么、朴朴超市、京东、淘宝、快递 | `center:common` + `ProcessInfo(allSteps=3)` | `ALL_STEPS=3`、`CURRENT_STEP`、`PERCENT`（优先使用 HyperOS 焦点通知实时进度）、`KEY_D13_NODES`（`接单/取货/送达` 或 `揽收/运输/派送`）、`D12` 进度图标、品牌主题色 `F_COLOR` 与 `F1` 背景渐变 |
| **打车 / 骑行（2 段进度）** | 滴滴出行、哈啰、含车牌/网约车文案 | `center:common` + `ProcessInfo(allSteps=2)` | `ALL_STEPS=2`、`CURRENT_STEP`、`PERCENT`、`D12` 进度图标、自动识别车牌号并以绿牌/蓝牌 `TextSpan` 胶囊高亮、桌面指示窗 `B`/`B0` 显示阶段与剩余时间/距离 |
| **公交 / 地铁出行与到站** | 百度地图、高德地图、支付宝（含线路/站数/到站文案） | `center:public-transit-arrive` / `center:realtime_vehicle_arrival` / `center:public-transit1` | 到站提醒、实时车辆到站（`C4`/`C5`/`G5`）、乘车中多站 `key_process_transit_*` 站点进度条；**剩余 2 站 / 1 站 / 到站各震动一次**（>2 站静默） |
| **取餐码 / 取件码** | 取单码提醒、或任意白名单通知含取餐码/取件码/核销码 | `center:access-code` | `C1` 主取码、`C2` 副文、`B1` 标题、`D20` 图标（手表 `Le6/b0#d` 实测映射），桌面指示窗 `B` 直接显示取码 |
| **航班 / 高铁 / 12306** | 航旅纵横、国铁吉讯、12306、含真实车次/航班号通知 | `custom:travel` | 严格过滤，**仅含真实车次号或航班号**才进流体云（其余走普通通知）；支持 `date`、`departureStation`/`arrivalStation`、`departureTime`/`arrivalTime`、`number`、`subTitle1`（检票口/登机口）、`subTitle2`（座位/航站楼）；桌面详细视窗显示**检票口 + 座位位置** |
| **地图导航** | 百度地图、高德地图 | `center:common` | 严格过滤无关推送及「正在骑行导航」「正在步行导航」「……正在持续为您导航」占位通知；优先提取 **HyperOS 超级岛原生转向箭头**（兜底自绘 90° 折线左右转/掉头箭头）；有焦点实时进度时启用 2 段进度条，否则保持清爽双行导航卡；**简略视窗 `A1` 优先显示转向箭头**；震动支持 **200m / 100m / 20m** 距离分档（新路段静默吸收起始档位不误震）及**偏航/偏离/重新规划路线**即时提醒 |

- **双版本兼容（`OHealthCompat`）**：同时兼容 **OPPO 健康 6.9.40**（未混淆）与 **6.11.10+**（R8 混淆后的 `jg0.f`、`impl.fluid.external.a`、`impl.fluid.j`、`t0`、`zs.h1`、`zs.f1` 等）。
- **全场景桌面指示窗规范**：所有场景的**详细弧形视窗均不前置应用 logo**（导航保留转向箭头，其余纯文本展示），收起后的**简略视窗 `A1`** 保留应用 logo（导航优先显示转向箭头）；并 Hook `SeedingCardStyleProto$Builder#setUpdateIndicator(1 -> 2)` 消除图标与文本交替闪烁。
- **关键节点震动与展开页保活**：`KEY_NOTIFY_LEVEL = 1` 仅在首次出现或关键状态变化（导航 200m/100m/20m/偏航、公交 2 站/1 站/到站、外卖阶段推进、司机到达、取码变化、检票口变化）时触发，其余静默更新（`0`）；同时保持 `KEY_NOTIFY_FORCE_SHOW = true`，防止手表端在静默刷新时把已展开的完整流体云退回桌面。

---

## 三、构建

### GitHub Actions（推荐）

推送代码或手动触发 `Build APK` 工作流即可。产物在 Actions 的 **Artifacts** 里；打 `v*` 标签会自动创建 Release。

工作流会：

1. 准备 JDK 17 与 Gradle 8.9；
2. 现场生成签名密钥（`ohealth` / 口令 `android`）；
3. 编译 release APK；
4. **校验 APK 内确实包含 `META-INF/xposed/` 清单**，缺失则直接失败。

### 本地构建

```bash
# 使用系统 Gradle 8.9+，JDK 17
gradle assembleRelease

# 或安装 Android Studio 后直接 Build
```

本地若没有 `keystore.jks`，release 构建会自动沿用 debug 签名，装到手机上同样可用。

产物路径：`app/build/outputs/apk/release/app-release.apk`

---

## 四、使用

1. 在 LSPosed 中安装 APK，**勾选作用域 `OPPO 健康`（以及如需百度地图公交/地铁真实逐站信息，一并勾选 `百度地图`）**（`scope.list` 已内置，通常会自动选中）；
2. 强制停止并重新打开 OPPO 健康（及百度地图）；
3. 查看 LSPosed 日志，过滤标签 `OHealthFluidUnlock`。

### 日志含义

```
[GATE] com.oplus.seedling.sdk.SeedlingSdk#isSupportFluidCloud -> true
```
闸门已生效，App 认为环境支持流体云。

```
[OBS] FluidConfigCenter#getSupportApp (com.sdu.didi.psnger) => FluidAppInfo
```
白名单命中，说明该应用被 App 内置支持。

```
[OBS] HealthNotificationRegisterCenter#onNotificationFluid (HealthNotificationBean, Bundle{...}) => null
```
**关键行**：数据成功抵达「推送手表」节点。若这一行出现，说明通道打通。

### 判读建议

| 现象 | 结论 |
|---|---|
| 只有 `[GATE]`，没有 `[OBS]` | 上游仍被卡住：PantanalClient 拿不到 ColorOS 决策回调 |
| 有 `getSupportApp` 但总是 `=> null` | 包名不在白名单，需扩展支持列表 |
| 有 `sendCardData` / `onNotificationFluid` | 通道打通，可进入下一步（自定义配置） |

---

## 五、当前进度与开发交接（重要）

本节记录针对 **OPPO 健康 6.11.10** + **全智能手表桌面（`com.heytap.wearable.launcher`）** 的反编译结论与当前真实进度，供后续继续开发时直接接手，避免重复踩坑。

### 1. 已完成项
- **OPPO 健康 6.11.10 R8 混淆适配**（见 `OHealthCompat.java`）：
  - `ExternalFluidCloudInjector` → `com.heytap.health.watch.notification.impl.fluid.external.a`（`a`/`b`）
  - `FluidConfigCenter` → `com.heytap.health.watch.notification.impl.fluid.j`（`f`/`c`/`e`）
  - `FluidManager` → `com.heytap.health.watch.notification.impl.fluid.u`（`d`）
  - `ConverterWorker` → `jg0.f`（`f(hnb, bundle, parsedBuilder)`）
  - 能力闸门：`zs.h1#n3`（`isSupportFluid`）、`t0#H1`（`isSupportSecondFluid`）、`t0#q`（`isDeviceSupportFluid`）、**`zs.f1#o3`（`isNewPbFieldCompat`，必须 Hook 为 `false`）**
  - 设置页：`FluidViewModel#s`（6.9.40 为 `loadData`）
- **手表端渲染机制已完全摸清**（反编译自 `com.heytap.wearable.launcher`，**无联网模板**，全部本地写死）：
  - `FluidDetailsView` + `FluidProtoMapper`（`Le6/w`、`Le6/b0`）共分发到 5 套原生布局：`FluidExpandTemplate1`（`Li6/f`，2/3 段进度条 + 公交站点/到站/实时车）、`FluidExpandTemplate2`（`multi-texts`/倒计时）、`FluidExpandTemplate3`（`Lf2/d`，大图标双行大字导航卡 + `access-code` 取码卡）、`FluidExpandTemplate4SportMatch`（`center:mirror` 赛事比分）、`custom:travel`（航班/高铁/12306）。
- **已踩过并修复的 6 个关键协议与手表端渲染坑**：
  1. **`zs.f1#o3()`（`isNewPbFieldCompat`）**：若为 `true`，`jg0.f#f` 会把除 3 个出行 App 外的所有卡片强行覆盖成 `center:compat`，而手表收到 `compat` 会把 `allSteps`/`currentStep` 清零并退化成单行卡。现已强制 Hook 为 `false`。
  2. **`BG_COLOR` / `F_COLOR` 格式**：`jg0.f#f` 使用 `Integer.parseInt(String)` 解析，必须传**十进制有符号 ARGB 整数字符串**（如 `"-12032"`），传 `"#RRGGBB"` 会抛 `NumberFormatException` 导致进度条消失。
  3. **`KEY_TYPES` 前缀校验**：`jg0.f#f` 只放行包含 `center:` 或 `custom:` 的值，否则重置为 `center:common`，因此取码模板必须写 `center:access-code`。
  4. **`access-code` 槽位**：手表 `Le6/b0#d` 读取的是 `C1`（主取码）、`C2`（副文）、`B1`（标题）、`D20`（图标），并非 `B4`。
  5. **弧形胶囊交替闪烁**：通用 Hook `SeedingCardStyleProto$Builder#setUpdateIndicator(1 -> 2)`（同时兼容 6.9.40 与 6.11.10），消除桌面指示窗图标与文案来回闪烁。
  6. **静默刷新时展开页退回桌面**：手表端 `La8/f#invoke` 在收到 `notifyLevel == 0` 的静默更新时，若 `forceShow`（`KEY_NOTIFY_FORCE_SHOW`）为 `false`，会直接调用 `Le6/m#n()`（`removeFluidView`）把当前已展开的完整流体云退回表盘；保持 `KEY_NOTIFY_FORCE_SHOW = true` 即可走 `Le6/m#s()` 原地更新内容（且由 `notifyLevel = 0` 保证不震动不乱弹卡）。
- **已接入小米 HyperOS 焦点通知 / 超级岛桥接（`HyperOsFocusParser.java` + `NotificationBridge.java`）**：
  - 最高优先级解析 `miui.focus.param`（`param_v2` / `param_island` 含 `bigIslandArea`/`smallIslandArea` / `progressInfo` / `multiProgressInfo` / `highlightInfo` / `baseInfo`）、`miui.focus.param.custom`、`miui.focus.ticker`、`miui.focus.pics`（支持通过源包 `PackageContext` 解码资源 `Icon` 与 `Bitmap`），并**无条件展开** `miui.focus.rv.island.expand` / `miui.focus.rv` / `miui.focus.rvNight` / `miui.focus.rvBar` 等自定义焦点 `RemoteViews` 提取全部可见 `TextView`、`ProgressBar` 实时进度与 `ImageView` 图标；
  - 支持放行并映射**小米智能助理（`com.miui.personalassistant`）**代理发出的焦点通知（如 12306 高铁票、航班、快递、取餐码等），按内容自动映射到 OPPO 健康白名单目标包名并在撤销时按映射包名清理；
  - 12306 / 航班 `custom:travel` 模板支持 `date` 槽位、从焦点卡片独立 `TextView` 顺序配对出发站/到达站，以及桌面详细视窗显示检票口 + 座位位置；
  - 导航仅在收到真实焦点进度时启用 2 段进度条（避免无数据时进度条不动），外卖/快递（3 段）与打车/骑行（2 段）优先使用焦点通知真实进度百分比；
  - `NotificationBridge.isDuplicate` 已将 `miui.focus.param` / `param.custom` / `ticker` 及 `miui.focus.pics` 对象标识哈希纳入签名，确保文案不变但进度推进或转向箭头切换时持续刷新。
- **精细化震动、过滤与指示窗体验**：
  - **导航震动状态机**：剩余距离分档 **200m / 100m / 20m**；转向变化或进入新路段（距离跳大 >30m）时静默吸收起始档位不误震；**偏航 / 偏离 / 重新规划路线**时立即震动一次；
  - **公交/地铁震动**：统一在**剩余 2 站 / 1 站 / 到站**各震动一次，其余站数静默；
  - **严格通道过滤**：地图 App 仅响应导航/卫星信号/公交/打车相关通知，忽略「正在骑行导航」「正在步行导航」「……正在持续为您导航」占位通知；12306 / 国铁吉讯 / 航旅纵横仅含真实车次号或航班号才走流体云，其余走普通通知通道；
  - **桌面指示窗**：全场景详细弧形视窗不再前置应用 logo，导航简略视窗 `A1` 优先显示转向箭头；非焦点通知兜底展开 `bigContentView`/`contentView` 提取真实文案和 `ImageView` 位图。

### 2. 后续可继续精调项
- 实测各主流 App 在 HyperOS 下的 `[FOCUS]` 日志（百度地图、高德、美团、饿了么、滴滴、12306、航旅纵横），针对个别 App 特有的 `param_v2` / `param_island` 嵌套字段做微调。

---

## 六、已知限制

- **手表端才会渲染**。手机侧的流体云胶囊由 ColorOS 的 `com.oplus.pantanal.ums` 决定，App 只是服务方，本模块不碰手机状态栏。
- **部分图标为自绘 PNG**：无法从 `RemoteViews`/`largeIcon` 提取到原生图标时，导航箭头与进度条 `D12` 图标使用代码绘制 PNG 兜底。
- **`webp_md5` 未提供**：原生卡片支持 webp 动图，目前只发 PNG 静图。
- **`ExternalFluidCloudReceiver` 是动态注册的**（`AndroidManifest.xml` 中搜不到），广播注入路线未采用。
- 兼容 Android 14+ 的 LSPosed，需正确声明作用域。

---

## 七、免责声明

仅供在**你本人拥有的设备**上做技术验证与学习交流。请勿用于绕过系统安全机制或商业用途。作者不对任何滥用行为负责。

## 八、许可

[MIT](LICENSE)

# OHealth Fluid Unlock 完整技术架构与参考文档

> 本文档完整记录 `ohealth-fluid-unlock` 项目的设计背景、双进程架构、全部 Hook 点、协议字段契约、HyperOS 超级岛解析、百度地图全场景结构化直连、外卖/出行/导航多场景模板、震动状态机、DexKit 动态适配及已踩过的核心坑与实测结论。

---

## 一、项目总览与运行环境

### 1.1 项目目标
在**非 ColorOS 手机**（当前核心验证环境为 **小米 HyperOS**）上，为配对的 **OPPO Watch（ColorOS Watch）** 完整解锁并增强 **OPPO 健康（`com.heytap.health`）** 的**流体云（Fluid Cloud / 实时活动胶囊）**能力，实现：

1. **解锁 OPPO 健康流体云判定闸门与设置页**：绕过 ColorOS 私有 UMS / SceneService / Metis 依赖，支持 OPPO 健康 `6.9.40`（未混淆）与 `6.11.10+`（R8 混淆）。
2. **双通道通知分拣**：只把带有小米超级岛协议（`miui.focus.param`）的焦点通知分拣进流体云通道；普通通知放行回 OPPO 健康原生「同步手机通知」白名单，且解除 OPPO 健康的 `forceAbandon` 强制屏蔽，让同一应用可同时接收流体云和普通通知。
3. **百度地图全场景结构化直连**：在百度地图进程内直接 Hook 内部引导数据出口（公交/地铁多段换乘、步行/骑行、驾车 + 红绿灯倒计时、巡航红绿灯），通过定向广播直连 OPPO 健康渲染原生流体云卡片；百度打车与高德地图等其他应用继续走 HyperOS 超级岛通知通道。
4. **全场景原生手表模板与震动精细化控制**：覆盖外卖（淘宝闪购/京东/美团）、快递、公交地铁换乘、步行/骑行/驾车导航、巡航红绿灯、打车/共享单车、12306/航旅纵横、取餐码/取件码。

### 1.2 技术栈与模块配置
- **框架**：`libxposed` 现代 API（`compileOnly("io.github.libxposed:api:102.0.0")`）
- **动态定位**：`org.luckypray:dexkit:2.0.2` + `kotlin-stdlib:2.0.21`（仅在应用升级导致硬编码混淆名失效时按需扫描并缓存）
- **编译配置**：`compileSdk = 35`、`minSdk = 29`、`targetSdk = 35`、`Java 17`、`isMinifyEnabled = false`
- **Xposed 清单**（`app/src/main/resources/META-INF/xposed/`）：
  - `module.prop`：`minApiVersion=101`、`targetApiVersion=102`、`staticScope=true`、`exceptionMode=protective`
  - `scope.list`：
    1. `com.heytap.health`（OPPO 健康）
    2. `com.baidu.BaiduMap`（百度地图）
- **CI 自动构建**：`.github/workflows/build.yml` 在推送到 `main` / `master` / `feat/**` 或 `v*` tag 时，使用 JDK 17 + Gradle 8.9 自动生成临时签名构建 Release APK，校验 `META-INF/xposed/` 清单并上传 Artifact。

---

## 二、整体系统架构与数据流

```mermaid
flowchart TB
    subgraph BAIDU["进程 1：com.baidu.BaiduMap（百度地图 22.2.20+）"]
        BH["BaiduTransitHook<br/>解锁云控开关 w0#d/e/f/g<br/>解锁白名单 w0#c / ExtGuideClientManager#r<br/>拦截公交/步行/驾车/红绿灯/巡航/结束回调"]
        DK1["DexKitResolver<br/>版本缓存 + 混淆失效自动扫描"]
        BH -.失效兜底.-> DK1
    end

    subgraph SYSTEM["Android 系统通知栏（小米 HyperOS）"]
        SBN["StatusBarNotification<br/>（美团/淘宝闪购/京东/高德/12306/航旅/滴滴/菜鸟/智能助理等）"]
    end

    subgraph OHEALTH["进程 2：com.heytap.health（OPPO 健康 6.9.40 / 6.11.10+）"]
        MOD["FluidUnlockModule<br/>总入口 + 闸门 Hook + 强制指示窗刷新<br/>+ 震动档位覆写 + 解除 forceAbandon"]
        FG["FluidGate + FluidUiFactory + FakeData<br/>解锁「设备 → 通知 → 流体云」设置页"]
        CG["CrashGuard<br/>拦截缺失的 ColorOS 通知管理跳转防闪退"]
        NB["NotificationBridge<br/>Hook HeytapNotificationListenerService<br/>双通道分拣 + 去重 + 导航震动状态机"]
        HFP["HyperOsFocusParser<br/>解析 miui.focus.param / pics / rv*"]
        BTB["BaiduTransitBridge<br/>接收百度定向广播<br/>900ms 驾车合并 + 1.5s 强杀撤卡"]
        FTR["FluidTemplateRouter<br/>多场景模板路由 + 进度条分段映射<br/>+ 图标/箭头绘制 + 详细指示窗编排"]
        FI["FluidInjector + OHealthCompat<br/>序列化 fluid_data Bundle<br/>图片 MD5 缓存 + 调用 doInject/doRemove"]
        DK2["DexKitResolver + HookAlertNotifier<br/>混淆兜底 + 仅关键 Hook 失效时系统告警"]
        FP["FluidProbe<br/>全链路只读探针日志"]

        NB -->|无 miui.focus.param| NORMAL["OPPO 健康原生普通通知通道<br/>（遵循用户同步手机通知白名单）"]
        NB -->|有 miui.focus.param| HFP
        HFP --> FTR
        BTB --> FTR
        FTR --> FI
        FI --> OHEALTH_PIPE["ExternalFluidCloudInjector#doInject/doRemove<br/>→ ConverterWorker (jg0.f#f)<br/>→ HealthNotificationRegisterCenter#onNotificationFluid"]
        MOD -.控制闸门/档位/指示窗.-> OHEALTH_PIPE
        OHEALTH_PIPE --> WATCH["OPPO Watch（ColorOS Watch）<br/>展开大卡 + 桌面详细/简略指示窗 + 震动"]
        FI -.失效兜底.-> DK2
    end

    BH -- "定向广播<br/>com.baidu.baidumaps.xposed.BUS_GUIDE_INFO" --> BTB
    SBN --> NB
```

---

## 三、代码模块清单（全 16 个 Java 类）

全部源码位于 `app/src/main/java/io/github/endlessworld/ohealthfluid/`：

| 类名 | 所属进程 | 职责 |
|---|---|---|
| `FluidUnlockModule` | 双进程入口 | `XposedModule` 主入口；按包名分发至 `BaiduTransitHook` 或安装 OPPO 健康全套闸门、探针、桥接与 4 秒延迟健康检查。 |
| `OHealthCompat` | `com.heytap.health` | OPPO 健康 6.9.40（未混淆）与 6.11.10+（R8 混淆）双版本反射解析层，内置 `DexKitResolver` 兜底与小写 32 位 `md5Hex`。 |
| `DexKitResolver` | 双进程 | 基于 `libdexkit.so` 的按需动态定位器，按 `(pkg, versionCode)` 持久化至 `SharedPreferences`（`ohealth_fluid_dexkit_cache_v1`），日常冷启动零扫描开销。 |
| `HookAlertNotifier` | 双进程 | 仅在目标 App 更新导致关键 Hook 全部（含 DexKit 兜底）失效时发一次高优先级通知提醒，同版本去重；全部成功时完全静默。 |
| `FluidGate` | `com.heytap.health` | 解锁「设备 → 通知 → 流体云」设置页：直接接管 `FluidViewModel#loadData/s` 返回值，并辅以 Secure Settings / AIDL / UMS Provider / 网络状态 Hook。 |
| `FluidUiFactory` | `com.heytap.health` | 反射构造 `FluidUiData` 与 `BrandItem` 列表供 `FluidViewModel#loadData` 返回。 |
| `FakeData` | `com.heytap.health` | 生成模拟的手表支持应用列表 JSON（`key_fluid_app_list_json`）与 UMS 品牌列表 JSON。 |
| `CrashGuard` | `com.heytap.health` | Hook `Activity#startActivity(Intent)`，拦截发往 `com.oplus.notificationmanager` 或 `oplus.fluid.*` 的跳转，弹一次 Toast 避免 `ActivityNotFoundException` 闪退。 |
| `NotificationBridge` | `com.heytap.health` | Hook `HeytapNotificationListenerService#onNotificationPosted/Removed`，执行双通道通知分拣、智能助理代理映射、内容+图片签名去重、导航/通用震动判定及撤卡联动。 |
| `HyperOsFocusParser` | `com.heytap.health` | 解析小米 HyperOS 焦点通知（`miui.focus.param` / `miui.focus.param.custom` / `miui.focus.pics` / `miui.focus.ticker` / `miui.focus.rv*`），剥离 HTML 标签，拆分超级岛左右文本，按源包 `Context` 解码官方 `Icon`。 |
| `FluidTemplateSpec` | `com.heytap.health` | 流体云卡片渲染规格数据结构：模板类型、文本槽位（含富文本 `spans`）、图片槽位、背景渐变、通用进度条 `ProcessSpec`、公交多站进度 `TransitProcessSpec`、指示窗文本/颜色、倒计时目标时间戳、震动指纹与导航状态。 |
| `FluidTemplateRouter` | `com.heytap.health` | 按包名与内容把通知/焦点数据路由到 6 大原生手表模板，处理外卖 3 节点进度条分段映射、详细指示窗去 Logo 与品牌色标题、动态绘制转向箭头/进度圆点图标。 |
| `FluidInjector` | `com.heytap.health` | 将 `FluidTemplateSpec` 序列化为 OPPO 健康 `fluid_data` Bundle，附加图片 MD5、震动自定义标记 `ohealth_notify_level` 和保活标记 `KEY_NOTIFY_FORCE_SHOW=true`，调用 `doInject` / `doRemove`。 |
| `BaiduTransitHook` | `com.baidu.BaiduMap` | 在百度地图进程内解锁 4 个非打车云控开关与订阅白名单，拦截公交/步行/驾车/红绿灯/巡航/结束回调，序列化为 JSON 通过定向广播发送给 OPPO 健康。 |
| `BaiduTransitBridge` | `com.heytap.health` | 接收百度地图定向广播，维护公交多段换乘、步行/骑行、驾车+红绿灯、巡航 4 套状态机，负责驾车 900ms 推卡合并、单卡 ID 复用与 App 强杀后 1.5s 宽限期自动撤卡。 |
| `FluidProbe` | `com.heytap.health` | 全链路只读诊断探针，在 `convertFluidNew` / `newPb` / `oldPb` / `cloudPush` 等节点输出结构化日志。 |

---

## 四、OPPO 健康解锁闸门与双版本兼容层

### 4.1 为什么非 ColorOS 上流体云默认不工作？
反编译 OPPO 健康 `6.9.40` 与 `6.11.10` 确认，`NotificationBaseAbility$Info.isSupportFluid()` 要求全部满足：
```text
isAboveOS14()
  && !isFamilyDevice()
  && (非副机 || isSupportSecondFluid())
  && getApplicationInfo("com.oplus.pantanal.ums").metaData.supportWatch == 1
  && PantaCardTools.isSupportFluidCloud(ctx)   // 最终查询 content://intelligent_data_expositor/switch
  && isDeviceSupportFluid() > 0
```
非 ColorOS 手机不存在 `com.oplus.pantanal.ums` 与 `intelligent_data_expositor`，因此原生判定直接返回 `false`。但实际推手表出口 `FluidManager.sendCardData` → `HealthNotificationRegisterCenter.onNotificationFluid(hnb, bundle)` 完全不依赖 ColorOS 卡片服务。

### 4.2 全部闸门 Hook 清单（`FluidUnlockModule#hookGates`）

| 类别 | Hook 目标（6.9.40 / 6.11.10+） | 改写行为 | 作用 |
|---|---|---|---|
| Seedling 判定 | `BaseTool$Companion#isSupport$seedling_support_manualRelease`<br>`SeedlingIntentUtil#isSupportFeatureFromUms`<br>`SeedlingSdk#isSupportFluidCloud`<br>`SeedlingTool#isSupportFluidCloud` | 返回 `true` | 绕过 UMS Provider 支持查询 |
| 能力判定（6.9.40） | `NotificationBaseAbility$Info` 及 6 个 `*AbilityDevice` 实现类的 `isSupportFluid` / `isSupportSecondFluid` / `isDeviceSupportFluid` | `true` / `true` / `1` | 解锁设备侧流体云能力 |
| 能力判定（6.11.10+） | `zs.h1#n3`、`...watch.notification.t0#H1`、`...watch.notification.t0#q` | `true` / `true` / `1` | 适配 6.11.10 R8 混淆路径 |
| **禁用 compat 降级** | `zs.f1#o3`、`NotificationBaseAbility$Info#isNewPbFieldCompat`、`NotificationAbility$Info#isNewPbFieldCompat` | **返回 `false`** | **极其关键**：防止 `ConverterWorker` 把非出行卡片强行降级为 `center:compat` 导致进度条消失、退化为单行卡 |
| 兜底标志位 | `FluidManager#init` / `...impl.fluid.u` | 强制 `supportFluid = true` | 摆脱对单个能力方法的依赖 |
| 震动档位覆写 | 6.9.40：`ExternalFluidCloudInjector#normalizeFluidBundle`<br>6.11.10+：`ConverterWorker (jg0.f#f)` 入参前 | 把 `ohealth_notify_level` 写回 `KEY_NOTIFY_LEVEL` | 绕过 `normalizeFluidBundle` 无条件把 `KEY_NOTIFY_LEVEL` 写死为 `1`（导致每帧震动）的行为 |
| 指示窗持续刷新 | `SeedingCardStyleProto$Builder#setUpdateIndicator(int)`（通用）<br>`ConverterWorker#isDuplicateFluidSeedingCard`（6.9.40 兜底） | 将参数 `1` 改为 `2` | 消除手表桌面弧形指示窗在图标与文字间交替闪烁 |
| **解除普通通知屏蔽** | `NotificationConfigBean#getForceAbandon()` | 返回 `Collections.emptyList()` | **极其关键**：防止 `lg0/k#d` 在开启流体云后强行丢弃美团/京东/高德/12306 等应用的普通通知 |

### 4.3 OPPO 健康 6.9.40 → 6.11.10+ 混淆映射表（`OHealthCompat`）

| 逻辑类 / 方法 | 6.9.40 未混淆路径 | 6.11.10+ R8 混淆路径 | DexKit 兜底 Key |
|---|---|---|---|
| 外部注入器 | `...impl.fluid.external.ExternalFluidCloudInjector` (`doInject`/`doRemove`) | `...impl.fluid.external.a` (`a`/`b`) | `do_inject` / `do_remove` |
| 配置中心 | `...impl.fluid.FluidConfigCenter` (`getSupportApp`/`defaultApps`/`getSUPPORT_APPS`) | `...impl.fluid.j` (`f`/`c`/`e`) | `config_center_cls` |
| 流体云管理器 | `...impl.fluid.FluidManager` | `...impl.fluid.u` (`d`) | — |
| 协议转换器 | `...transceiver.convert.ConverterWorker#convertFluidNew` | `jg0.f#f(hnb, bundle, builder)` | `convert_fluid_new` |
| 通知能力接口 | `NotificationBaseAbility$Info` (`isSupportFluid`/`isSupportSecondFluid`/`isDeviceSupportFluid`/`isNewPbFieldCompat`) | `zs.h1#n3` / `t0#H1` / `t0#q` / `zs.f1#o3` | — |
| 设置页 ViewModel | `FluidViewModel#loadData` | `FluidViewModel#s` | — |

### 4.4 DexKit 动态定位特征清单（`DexKitResolver`）
- **缓存键**：`SharedPreferences("ohealth_fluid_dexkit_cache_v1")`，按 `ver_<pkg>` 校验 `versionCode`，命中直接反射加载，零 `.so` 扫描耗时。
- **OPPO 健康 4 项指纹**：
  - `do_inject`：参数 `(Bundle)` + 字符串 `"NTF_FluidInjector"`, `"inject: fluid_data missing"`
  - `do_remove`：参数 `(Bundle)` + 字符串 `"NTF_FluidInjector"`, `"remove: card id missing"`
  - `convert_fluid_new`：3 参 + 字符串 `"ALL_STEPS"`, `"KEY_D12_IMAGE"`, `"key_process_transit_node_names"`
  - `config_center_cls`：类包含 `"com.baidu.BaiduMap"`, `"com.autonavi.minimap"`, `"com.sdu.didi.psnger"`
- **百度地图 13 项指纹**：
  - 4 个云控开关：`ext_service_toggle_cruisetraffic_info` / `ext_service_toggle_bus` / `ext_service_toggle_car` / `ext_service_toggle`
  - 白名单：`auth str empty` + `authMap length:`
  - 5 个内部派发出口：`updateMessage mWalkServer = null, return`、`mCarServer = null, return` + `carGuideInfo`、`carTrafficLight` + `mCarServer send msg err:`、`cruiseTrafficLightInfo` + `mCruiseTrafficLightServer not registered, return`、`sendEnd subscribeType:` + ` endReason:`
  - 序列化工具：`cruise_to_json`（`countdownTime`/`roadName`/`deeplink`/`lights`）、`utils_to_json`（`ExtGuideInfoUtils` 中 `"{}"`/`"[]"`）、`bus_dispatch`（`ExtBusGuideInfoManager` 中参数为 `ExtBusGuideInfo` 的方法）

---

## 五、双通道通知分拣架构（`NotificationBridge`）

用户经常希望**同一个应用**（如美团、京东、淘宝、12306）既能在下单/出行时上流体云，又能在收到普通消息/客服回复/优惠提醒时正常同步普通通知到手表。

### 5.1 为什么以前普通通知会丢失？
OPPO 健康内部 `lg0/k#d` 在 `isSupportFluid() == true` 时会读取 `NotificationConfigBean#getForceAbandon()`，把流体云白名单里的全部应用加入强制丢弃名单，导致这些应用的普通通知被直接吞掉。
通过 `FluidUnlockModule#hookUnblockForceAbandon` 将 `getForceAbandon()` 改为返回空列表，彻底恢复普通通知通道。

### 5.2 分拣决策流水线（`NotificationBridge#onNotificationPosted`）
1. **O(1) 包名快筛（`isTrackedPackage`）**：合并 `FluidConfigCenter.defaultApps()`、`getSUPPORT_APPS()`、`com.miui.personalassistant`（小米智能助理）与 16 个常用兜底包名。非白名单应用直接 `chain.proceed()` 放行，零额外开销。
2. **严格超级岛门槛（`hasFocusParam`）**：检查 `extras` 是否包含非空 `miui.focus.param` 或 `miui.focus.param.custom`。
   - **不含** → 返回 `false` → 调用 `chain.proceed()`，走 OPPO 健康原生「同步手机通知」白名单。
   - **包含** → 进入流体云通道。
3. **百度地图非打车焦点通知拦截**：除打车外，百度地图已由 `BaiduTransitHook` + `BaiduTransitBridge` 结构化直连，此处直接返回 `true`（阻止普通通知重复推送）。
4. **小米智能助理代理映射（`mapFocusProxyToWhitelistedPkg`）**：将 `com.miui.personalassistant` 发出的焦点通知按关键词映射至 OPPO 健康白名单包名（如 `12306/高铁/检票口` → `com.MobileTicket`、`航班/登机口` → `com.umetrip.android.msky.app`、`取餐码` → `com.heytap.health:pickup`、`快递/菜鸟` → `com.heytap.health:express` 等）。
5. **去重签名（`isDuplicate`）**：签名 = `title + body + focusRaw.hashCode() + focusCustom.hashCode() + focusTicker + focusPicsSig`。
   - **关键细节**：必须把 `miui.focus.pics` 中每个对象的 `System.identityHashCode` 纳入签名，否则地图切换转向箭头时若复用了同一个 key 名（如 `miui.focus.pic_turn`），会被误判为重复通知丢弃。
6. **模板路由与返回**：`FluidTemplateRouter.route(...)` 若返回 `null`（例如 12306 无车次号的「购票成功通知」或地图占位通知），则交回原生普通通知通道；若成功注入流体云，返回 `true` 跳过原普通通知通道，避免双推送。
7. **同步撤卡（`onNotificationRemoved`）**：源通知被移除时同步调用 `FluidInjector.remove(cl, targetPkg, sbn.getId())`，清理手表残留卡片；若是百度地图常驻通知被移除，则触发 `BaiduTransitBridge.onBaiduOngoingNotificationRemoved(cl)` 的 1.5s 宽限期撤卡。

---

## 六、小米 HyperOS 超级岛解析器（`HyperOsFocusParser`）

解析顺序为 `param_v2` 优先，v1 顶层字段兜底：

| 目标字段（`FocusData`） | 解析来源（优先级从高到低） |
|---|---|
| `scene` / `business` | `root.scene` / `v2.scene`、`v2.business` / `root.business`（用于识别 `foodDelivery` / `food_delivery`） |
| `title` / `content` / `subContent` | `baseInfo` → `chatInfo` → `animTextInfo` → `coverInfo` → `hintInfo` → `highlightInfo` / `highlightInfoV3` → `v2`/`root` 顶层 |
| `progress`（`0..100`，无为 `-1`） | `multiProgressInfo.progress` → `progressInfo.progress` → `v2.progress` → `root.progress` |
| `progressColor` | `multiProgressInfo.color` → `progressInfo.colorProgress`/`colorProgressEnd` → `param_island.highlightColor` |
| `islandLeftText` | `param_island.bigIslandArea.imageTextInfoLeft.textInfo`（如淘宝闪购 `商家接单`/`骑士接单`/`骑士到店`/`正在配送`；京东 `进行中`/`备餐中`/`取餐中`/`配送中`） |
| `islandRightText` | `imageTextInfoRight.textInfo` → `bigIslandArea.textInfo`（`title + content` 拼接，如 `17:01送达`/`19:34送达`/`待接单`/`已送达`）→ `aodTitle` |
| `islandText` | 超级岛短文案汇总，兜底 `aodTitle` / `ticker` / `miui.focus.ticker` |
| `mainIconPng` | 从 `miui.focus.pics` 解码；导航类优先取 `bigIslandArea.imageTextInfoLeft.picInfo.pic`，并支持使用源应用 `createPackageContext` 解码资源型 `Icon` |
| `progressIconPng` | `progressInfo.picForward` → `pickForwardPicFromBundle` → `picEnd`（对应手表 `D12` 骑手/车辆/箱子图标） |
| `rvTexts` | 展开 `miui.focus.rv.island.expand` / `miui.focus.rv` / `rvNight` / `rvBar` / `rv.tiny` / `rvAod` 提取全部可见文本 |
| HTML 清洗 | `stripHtml(...)` 统一清理淘宝闪购、京东在 `baseInfo.title`/`content` 中嵌入的 `<font color='#...'>...</font>` 标签 |

---

## 七、手表流体云协议与字段契约（`FluidInjector` & `FluidTemplateSpec`）

### 7.1 `KEY_TYPES` 原生模板类型

| `KEY_TYPES` 值 | 手表端模板形态 | 适用场景 |
|---|---|---|
| `center:common` | 通用卡片（支持 2 节点或 3 节点 `ProcessInfo` 进度条 + 右上/左图） | 外卖、快递、打车、骑行、步行/骑行/驾车导航、巡航红绿灯 |
| `access-code` | 大号高亮取码卡片 | 麦当劳/瑞幸/霸王茶姬/菜鸟/丰巢等取餐码与取件码 |
| `custom:travel` | 交通行程卡片（出发/到达站、车次/航班、检票口/登机口、座位） | 12306、国铁吉讯、航旅纵横 |
| `center:public-transit1` | 公交/地铁多站节点进度条（支持多段换乘线路） | 百度地图/高德/支付宝公交地铁乘车与换乘 |
| `center:realtime_vehicle_arrival` | 实时候车卡片（几站/几分钟到达） | 百度地图 `type=4` 实时候车 |
| `center:public-transit-arrive` | 公交/地铁即将下车/到站卡片 | 距离下车站 1 站或 0 站到站 |

### 7.2 文本槽位（`fluid_texts`）与图片槽位（`fluid_images`）

| 槽位 | 展示位置 | 关键规则 |
|---|---|---|
| `B1` | 展开大卡主标题 | 支持 `spans` 富文本高亮胶囊（如车牌绿/蓝牌、换乘线路色块、红绿灯倒计时） |
| `C1` / `C2` | 展开大卡正文 / 副文 | 导航左下剩余距离+时间 / 外卖状态+店名 / 换乘提示 |
| `B` | 桌面详细指示窗左侧主文本 | 支持自定义前景 `color`（如淘宝闪购橙 `#FF6200`、京东红 `#FF0400`、美团黄 `#FFD100`） |
| `B0` | 桌面详细指示窗右侧副文本 | 同步写入扁平键 `B0` 与 `B0_COLOR`（如外卖纯时间 `17:01`、红灯纯秒数 `25秒`） |
| `D1` | 展开大卡主图 | 导航为转向箭头，外卖为应用 Logo |
| `A1` | 桌面**简略**指示窗图标（收起态） | 导航为转向箭头，外卖/出行保持应用 Logo |
| `A` | 桌面**详细**指示窗开头图标（展开态） | `FluidInjector` **不再自动回填 `A1` 到 `A`**；仅导航等显式写入 `A` 才显示，外卖/12306 设置 `suppressArcIcon=true` 且不写 `A` 即可去掉开头 Logo |
| `D12` | 进度条滑块图标 | 同步写入 `KEY_D12_IMAGE = md5`，由 `OHealthCompat.md5Hex` 计算 32 位小写 MD5 供手表缓存，避免每帧重传图像导致卡顿 |

### 7.3 `ProcessInfo` 通用进度条契约（核心避坑点）

`FluidInjector` 写入 `fluid_data` 的 7 个键：
- `ALL_STEPS`、`CURRENT_STEP`、`PERCENT`（字符串整数）
- `BG_COLOR`、`F_COLOR`：**必须写十进制有符号 ARGB 整数字符串**（如 `"-12032"`），`ConverterWorker (jg0.f)` 调用 `Integer.parseInt(String)`，写 `"#RRGGBB"` 会抛 `NumberFormatException` 导致整条进度条消失！
- `KEY_D12_IMAGE`（MD5）、`KEY_D13_NODES`（`String[]` 节点文案）

**节点数与 `ALL_STEPS` 实测铁律**：
- **2 节点（1 段）滑动进度条**（步行/骑行/驾车导航）：`ALL_STEPS = 1`，`CURRENT_STEP = 1`，`PERCENT = 0..100`（触发原生左图 2 节点滑动进度条）。
- **3 节点（2 段）进度条**（外卖 `["接单", "取货", "送达"]`）：**`ALL_STEPS = 2`**（2 段 = 3 个圆点），绝不能传 `3`！
  - 第 1 段（`接单 → 取货`）：`CURRENT_STEP = 1`，`PERCENT = 0..100`（对应总进度 `0..49` 乘以 2）
  - 第 2 段（`取货 → 送达`）：`CURRENT_STEP = 2`，`PERCENT = 0..100`（对应总进度 `50..100` 减去 50 再乘以 2）
  - 实测验证：`progress = 50` 映射为 `(2, 2, 0)` 稳稳停在「取货」圆点不回跳；`progress = 100` 或已送达映射为 `(2, 2, 100)` 稳稳走到「送达」末尾圆点。

### 7.4 保活、震动与原生倒计时键
- `KEY_NOTIFY_FORCE_SHOW = true`：**必须恒为 `true`**！手表端 `La8/f#invoke` 实测：当 `notifyLevel == 0` 静默刷新时，若 `forceShow == false`，手表会直接调用 `Le6/m#n()`（`removeFluidView`）把当前展开的流体云卡片退回桌面；只有 `forceShow == true` 才会走 `Le6/m#s()` 原地静默刷新内容。
- `ohealth_notify_level`（`0` 静默刷新 / `1` 弹卡+震动）：由 `FluidUnlockModule#hookNotifyLevel` 覆写到 `KEY_NOTIFY_LEVEL`。
- `KEY_COUNT_TIME`（目标 epoch 毫秒）+ `KEY_COUNT_TIME_START = true`：驱动手表展开态弧形指示窗本地每秒自动倒计时（用于驾车红灯读秒）。

---

## 八、全场景模板与渲染策略详解（`FluidTemplateRouter`）

### 8.1 外卖三巨头统一适配（淘宝闪购 / 京东外卖 / 美团外卖）

三家外卖均采用统一高辨识度规范（[FluidTemplateRouter.java](file:///C:/Users/87057/Documents/deepseek-harness/default-workspace/ohealth-fluid-unlock/app/src/main/java/io/github/endlessworld/ohealthfluid/FluidTemplateRouter.java#L562-L755)）：
- **展开大卡**：`B1` 优先跟随 `miui.focus.param` 的 `title`；`C1/C2` 展示状态与店名（如 `骑士已到店 · CoCo都可...`）；`D1` 使用应用 Logo；底部为 `ALL_STEPS=2` 的 3 节点（`接单`—`取货`—`送达`）进度条 + 超级岛官方骑手/等待滑块图标（`D12`）。
- **桌面简略指示窗**：保留应用 Logo（`A1`）。
- **桌面详细指示窗**：**去掉开头 App Logo**（`suppressArcIcon = true`，不写 `A`），左侧 `B` 为品牌色阶段短标题，右侧 `B0` 为白色纯预计到达时间（通过 `ETA_CLOCK_PATTERN` 剥离「预计」「送达」，仅留 `17:01` / `19:34` 或 `5分`；已送达/已完成/退款态不重复显示右侧时间）。
- **震动**：每次阶段、标题或时间变更指纹均变化，触发手表震动提醒。

| 平台 | 识别条件 | 详细视窗左侧 `B` 颜色 | 实测全流程状态映射（基于抓包） |
|---|---|---|---|
| **淘宝闪购** | `me.ele` 且 `progressColor == #FF6200` | 橙色 `#FF6200` | `待接单(0→1/0%)` → `商家接单(10→1/20%)` → `骑士接单(35→1/70%)` → `骑士到店(50→2/0%)` → `正在配送(75→2/50%)` → `已送达(100→2/100%)`；`退款成功` 无进度条 |
| **京东外卖** | `com.jingdong.app.mall` 且非快递 | 红色 `#FF0400` / `#FF3B30` | `进行中(0→1/0%)` → `备餐中(0→1/0%)` → `取餐中(25→1/50%)` → `配送中(75→2/50%)` → `已送达`（`订单已完成` 无 `progressInfo` 自动补满 `2/100%`） |
| **美团外卖** | `com.sankuai.meituan` / `com.sankuai.meituan.takeoutnew` 且非快递 | 黄色 `#FFD100` | 同 2 段 3 节点精确映射；左侧 `备餐中`/`取货中`/`骑手到店`/`配送中`/`已送达`，右侧纯时刻或分钟数 |

### 8.2 出行票务（12306 / 国铁吉讯 / 航旅纵横）
- **严格过滤（`hasRealTravelTripInfo`）**：必须包含真实车次号（`TRAIN_NO_PATTERN`，如 `G1234`/`D234`/`Z271`）或航班号（`FLIGHT_NO_PATTERN`，如 `MU5101`/`CA1234`）才上流体云；购票成功通知、候补、积分、营销等直接返回 `null` 走普通通知。
- **详细视窗**：去掉开头 App Logo，直接展示**检票口/登机口 + 座位号**。

### 8.3 公交 / 地铁及多段换乘
- 通知/超级岛通道与百度结构化通道均支持多段换乘（`key_process_transit_is_transfer_line` + 换乘节点高亮 + 线路色数组）。
- **桌面指示窗精简规则**：按用户要求仅保留**剩余站数 + 预计到达时间（ETA）**，不再显示冗长的公交/地铁线路名。

### 8.4 取餐码 / 取件码、打车 / 骑行、高德导航
- **取餐码/取件码**：跨 App 自动正则提取（`access-code` 模板），大号突出码值。
- **打车/骑行**：识别新能源绿牌（8 位）与普通蓝牌（7 位）并用高对比度 `spans` 胶囊高亮；支持百度地图打车通知继续走通知桥接。
- **高德地图**：保留通知 + HyperOS 超级岛读取模式（已移除高德私有 Hook）；过滤「正在持续为您导航」「正在骑行/步行导航」等无信息量占位通知；简略指示窗优先显示转向箭头，详细指示窗去应用 Logo。

---

## 九、百度地图全场景结构化直连架构（`BaiduTransitHook` + `BaiduTransitBridge`）

### 9.1 为什么要单独直连百度地图？
百度地图普通通知栏信息残缺（缺少真实多站站表、换乘衔接段、精确出入口、驾车实时红绿灯倒计时与精确剩余里程）。我们在 `com.baidu.BaiduMap` 进程内直接复用其官方对外桌件/手表引导协议，以**单卡 ID 复用（`GUIDE_CARD_ID = 0x54524E53`）**方式覆盖除打车外的全部场景。

### 9.2 百度地图 22.2.20+ Hook 清单（`BaiduTransitHook`）

| 序号 | 目标类与方法（22.2.20 混淆名） | Hook 作用 |
|---|---|---|
| 1 | `walkinfo.w0#d() / e() / f() / g()` | 解锁 4 个云控开关：`cruise` / `bus` / `car` / `walk` 全返回 `true` |
| 2 | `walkinfo.w0#c(String, String, String, SubscribeType)`<br>`ExtGuideClientManager#r(...)` | 订阅白名单放行：`busGuideInfo`、`walkGuideInfo`、`carGuideInfo`、`cruiseTrafficLightInfo` |
| 3 | `ExtBusGuideInfoManager#e0(ExtBusGuideInfo)` | 拦截公交/地铁全量引导数据（按 `type` 区分路线、实时定位、`type=4` 实时候车、`type=9` 换乘步行/骑行衔接等） |
| 4 | `walkinfo.v0` 内部派发方法 | 拦截步行/骑行（`ExtGuideInfo`）、驾车引导（`ExtCarGuideInfo`）、驾车红绿灯（`ExtCarTrafficInfo`）、巡航红绿灯（`ExtCruiseTrafficLightInfo`）、引导结束（`sendEnd`） |
| 5 | `ExtGuideService#onDestroy()` | 引导服务销毁时发送 `scene = "end", type = "*"` 立即撤卡 |

所有数据经 `ExtGuideInfoUtils#i(Object)`（巡航经 `p0` 序列化）转为 JSON（上限 `380_000` 字符），通过显式定向广播 `com.baidu.baidumaps.xposed.BUS_GUIDE_INFO`（`setPackage("com.heytap.health")`）发给 `BaiduTransitBridge`。

### 9.3 百度地图 4 大子场景渲染细节（`BaiduTransitBridge`）
1. **公交/地铁（`bus`）**：
   - 完整解析多段 `steps`（区分步行衔接段、公交段、地铁段、换乘站与出入口 `entrancePort`/`exitPort`）。
   - 严格区分步行衔接与乘车态，修正误判到站问题；接管时自动调用 `NotificationBridge.clearPackage(cl, "com.baidu.BaiduMap")` 清理旧通知卡片。
   - 支持 `type=4` 实时候车（`center:realtime_vehicle_arrival`）、乘车中（`center:public-transit1`）、换乘步行引导（`type=9`）与下车提醒（`center:public-transit-arrive`）。
2. **步行/骑行（`walk`）**：
   - 统一使用 `center:common` + `ALL_STEPS=1` 2 节点滑动进度条 + 白色轮廓步行/骑行 `D12` 图标 + 解码真实 Base64 转向箭头；左下显示剩余距离/时间，右下「目的地」。
   - （注：步行/骑行红绿灯 JNI Hook 因稳定性已回退，当前专注主引导。）
3. **驾车导航 + 红绿灯（`car` + `car_traffic`）**：
   - 使用 `center:common` + `ALL_STEPS=1` 2 节点进度条（按初始剩余里程基线实时计算 `0..100%`）+ 白色轮廓驾车 `D12` 图标。
   - **900ms 推卡合并（`CAR_PUSH_COALESCE_MS = 900L`）**：合并高频连续到达的 `car` 与 `car_traffic` 广播，配合图片 MD5 缓存，彻底解决驾车指示窗卡顿与掉帧。
   - **红灯读秒**：处于有效红灯（`color == 1`、`TTL = 15s`）时，详细指示窗 `B0` 展示红色纯秒数（如 `25秒`），同时写入 `KEY_COUNT_TIME` 驱动手表本地每秒自动倒计时。
4. **巡航红绿灯（`cruise`）**：无主动导航时展示前方路口红绿灯倒计时与道路名。
5. **防僵尸卡（强杀/划掉 App 兜底）**：当用户直接从后台划掉百度地图时，进程不会回调 `sendEnd`，`NotificationBridge` 监听到百度地图常驻前台通知被系统移除后，触发 `BaiduTransitBridge.onBaiduOngoingNotificationRemoved` 启动 **1.5s 宽限期**；若期间无新广播则自动重置会话并撤掉手表卡片。

---

## 十、全场景震动策略总表

| 场景 | 触发震动（`KEY_NOTIFY_LEVEL = 1`）的条件 | 静默刷新（`KEY_NOTIFY_LEVEL = 0`） |
|---|---|---|
| **步行 / 骑行 / 驾车导航** | ① 首次出现；<br>② **偏航 / 重新规划路线**（由非偏航切入偏航）；<br>③ **同一路段内距离逼近跨档**：`200m` / `100m` / `20m`（`curBucket > lastBucket`）。<br>*注：刚转弯进入新路段或距离跳大 `>30m` 时，**静默吸收**新路段初始档位，不误震。* | 距离缓慢递减未跨档、新路段起始档位吸收、红绿灯秒数刷新 |
| **公交 / 地铁** | 首次上车、换乘段切换、距离下车站 **剩余 2 站 / 1 站 / 0 站（到站）** | 站间行驶常规距离刷新、候车分钟微调 |
| **外卖 / 快递** | 首次出现 + **每次状态变更**（焦点标题 / 正文 / 进度阶段 / 到达时间变化导致 `stateFingerprint` 变化） | 后台每分钟推送完全相同状态的心跳更新（去重或指纹不变） |
| **打车 / 12306 / 取餐码 / 巡航** | 首次出现 + 关键状态指纹变化（司机到达 / 检票口变更 / 新取码） | 重复内容刷新 |

---

## 十一、开发与排查核心踩坑实录（已实测验证）

1. **展开态静默刷新自动退回桌面**：`notifyLevel == 0` 且 `KEY_NOTIFY_FORCE_SHOW == false` 时手表主动调用 `removeFluidView`。**解**：`FluidInjector` 恒写 `KEY_NOTIFY_FORCE_SHOW = true`。
2. **进度条整条消失**：`ConverterWorker` 对 `BG_COLOR`/`F_COLOR` 用 `Integer.parseInt(String)` 解析，传 `"#RRGGBB"` 直接抛异常跳过整个 `ProcessInfo`。**解**：统一传 `String.valueOf(intArgb)`。
3. **非出行卡片被强行降级、进度条丢失**：手表回报 `isNewPbFieldCompat = true` 会触发 `ConverterWorker` 覆盖模板为 `center:compat` 并清零步数。**解**：Hook `zs.f1#o3` / `isNewPbFieldCompat` 恒返回 `false`。
4. **桌面弧形指示窗在箭头与距离间交替闪烁**：`SeedingCardStyleProto.updateIndicator` 在 `1` 和 `2` 之间抖动。**解**：Hook `SeedingCardStyleProto$Builder#setUpdateIndicator(int)` 将 `1 → 2`。
5. **开启流体云后应用普通通知消失**：OPPO 健康 `lg0/k#d` 通过 `NotificationConfigBean#getForceAbandon()` 强制丢弃流体云白名单应用的普通通知。**解**：Hook `getForceAbandon()` 返回空列表，并在 `NotificationBridge` 按 `miui.focus.param` 做严格双通道分拣。
6. **3 节点进度条矛盾回跳且到达走不到末尾**：3 节点（`接单`—`取货`—`送达`）只有 **2 段**（`ALL_STEPS = 2`），之前传 `ALL_STEPS = 3` 且直传 `0..100` 总进度导致 `progress=50` 在 50%/25% 间打架、`progress=100` 卡在 75%。**解**：改为 `ALL_STEPS = 2` 并将 `0..49` / `50..100` 分段折算为段内 `0..100%`。
7. **2 节点导航进度条不显示左图滑动样式**：2 节点只有 **1 段**，必须传 `ALL_STEPS = 1, CURRENT_STEP = 1`。
8. **驾车导航手表指示窗卡顿**：每帧重复上传相同转向图字节且高频连续推送 `car` + `car_traffic`。**解**：为 `fluid_images` 统一计算 32 位小写 MD5 缓存 + 驾车推送 `900ms` 合并防抖。
9. **转向箭头切换被去重吞掉**：导航应用常复用相同 `miui.focus.pics` key 名替换底层 `Icon`。**解**：将 `pics` 内对象 `System.identityHashCode` 纳入去重签名。
10. **纯 Java 模块接入 DexKit 编译报错**：`dexkit:2.0.2` 传递依赖缺少 Kotlin 标准库。**解**：显式补齐 `implementation("org.jetbrains.kotlin:kotlin-stdlib:2.0.21")`。
11. **京东外卖「订单已完成」无 `progressInfo`**：完成态 JSON 省略了 `progressInfo` 字段。**解**：检测到 `已送达`/`已完成` 时直接下发 `(2, 2, 100)` 拉满至「送达」末尾。
12. **百度地图被划掉后手表留僵尸卡**：强杀进程不触发 `sendEnd`。**解**：监听百度地图常驻通知移除 + 1.5s 宽限期自动撤卡。

---

## 十二、构建、部署与调试指南

### 12.1 安装与启用
1. 在 LSPosed / libxposed 管理器中启用 **OHealth Fluid Unlock**；
2. 勾选作用域：**OPPO 健康（`com.heytap.health`）** 与 **百度地图（`com.baidu.BaiduMap`）**；
3. 强停并重启两个应用，同时在系统设置中确保 OPPO 健康拥有「通知使用权」；
4. 若后续应用升级导致关键 Hook 失效，系统会弹出「流体云 Hook 适配异常」通知提示具体失效点位，正常运行时完全静默。

### 12.2 调试日志过滤
统一使用 Logcat 标签 `OHealthFluidUnlock`，常用子前缀：
- `[GATE]`：闸门与设置页解锁命中日志
- `[BRIDGE]`：通知分拣、去重、震动判定、撤卡日志
- `[INJECT]`：最终下发给 OPPO 健康的模板、槽位、进度与档位摘要
- `[BAIDU_GUIDE]` / `[BAIDU_GUIDE_BRIDGE]`：百度地图 Hook 挂载与结构化广播桥接日志
- `[DEXKIT]`：动态混淆定位与缓存命中日志
- `[GUARD]`：ColorOS 缺失组件跳转拦截日志
- `[ALERT]`：关键 Hook 失效告警日志

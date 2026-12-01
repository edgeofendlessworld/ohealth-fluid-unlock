package io.github.endlessworld.ohealthfluid;

import android.os.Bundle;
import android.os.Parcelable;
import android.util.Log;

import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.util.List;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;

import io.github.libxposed.api.XposedModule;
import io.github.libxposed.api.XposedModuleInterface.PackageReadyParam;

/**
 * OPPO 健康（com.heytap.health）流体云通道探针。
 *
 * <p>本模块做两件事：
 * <ol>
 *   <li><b>闸门</b>：把流体云的环境判定方法强制改为“支持”，让 App 内部的流体云管线继续往下走；</li>
 *   <li><b>探针</b>：在数据分发的关键节点打印日志，用于判断在非 OPPO 环境下
 *       App 自带白名单应用的数据究竟能不能流到“推送手表”这一步。</li>
 * </ol>
 *
 * <p>本模块做三件事：解锁流体云判定闸门、把白名单应用的通知注入成流体云卡片、
 * 在关键节点打印探针日志。卡片字段契约来自对 OPPO 健康 6.9.40 的反编译。
 *
 * <h3>设计要点</h3>
 * <ul>
 *   <li>不同 ROM / 版本下，哪些类覆写了能力判定方法并不一致，
 *       因此所有 hook 都做成<b>容错</b>：类或方法不存在只记 SKIP，不算错误。</li>
 *   <li>兜底手段：直接把 {@code FluidManager.supportFluid} 字段钉死为 true，
 *       不依赖任何单个判定方法是否被命中。</li>
 * </ul>
 */
public final class FluidUnlockModule extends XposedModule {

    private static final String TAG = "OHealthFluidUnlock";
    private static final String TARGET_PKG = "com.heytap.health";

    /** 用于给 [GATE] 日志去重，避免高频方法刷屏。 */
    private static final Set<String> GATE_LOGGED = ConcurrentHashMap.newKeySet();

    /**
     * 把卡片模板全局钉成 {@code center:compat}。
     *
     * <p>{@code ConverterWorker.newPb} 选模板：缺 {@code KEY_TYPES} 时落到
     * {@code "center:common"}；只有 {@code isNewPbFieldCompat()} 与
     * {@code FluidConfigCenter.compatMode(pkg)} 同时为真时才用 {@code "center:compat"}。
     *
     * <p>现在关掉：模板改由注入侧逐卡指派（{@code fluid_data} 里的
     * {@code probe_type_override}，由探针在 {@code newPb} 返回后覆盖 builder 上的 type）。
     * 全局开关会把每张卡都压成 compat，层级标签喷雾就分不出「模板选错」还是「层级写错」。
     */
    private static final boolean FORCE_COMPAT_TEMPLATE = false;

    /**
     * 每次下发都把 {@code SeedingCardStyleProto.updateIndicator} 钉成 2。
     *
     * <p>{@code ConverterWorker.isDuplicateFluidSeedingCard} 的规则是：
     * 指示器元素（A1/A/A0 图 + B/B0 文本）变了才写 2，否则写 1。
     * 原生导航卡每帧都在改距离，所以恒为 2；我们抠到的距离文案不是每帧都变，
     * 于是 1/2 交替 —— 手表桌面指示窗跟着在“箭头”和“距离”之间跳。
     * 钉死 2 之后每次都走“刷新指示窗”这条路。
     */
    private static final boolean FORCE_INDICATOR_REFRESH = true;

    @Override
    public void onPackageReady(PackageReadyParam param) {
        final String pkg = param.getPackageName();
        if (BaiduTransitHook.BAIDU_MAP_PKG.equals(pkg)) {
            BaiduTransitHook.install(param, this);
            return;
        }
        if (!TARGET_PKG.equals(pkg)) {
            return;
        }

        final ClassLoader cl = param.getClassLoader();
        log(Log.INFO, TAG, "==================================================");
        log(Log.INFO, TAG, "injecting into " + TARGET_PKG
                + " (thread=" + Thread.currentThread().getName() + ")");
        log(Log.INFO, TAG, "framework=" + getFrameworkName() + " " + getFrameworkVersion()
                + ", api=" + getApiVersion());

        hookGates(cl);
        hookObservers(cl);

        // 全链路只读探针：convertFluidNew / newPb / oldPb / cloudPush
        // 日志走模块自己的 log(...)，这样带 LSPosed 模块前缀，能和 [OBS]/[GATE] 一起看到；
        // 之前用 android.util.Log 打的是 OHealthFluidUnlock 标签，在按前缀过滤的视图里整片消失。
        try {
            FluidProbe.install(cl, this, msg -> log(Log.INFO, TAG, msg));
        } catch (Throwable t) {
            log(Log.ERROR, TAG, "FluidProbe.install failed: " + t);
        }

        // 方案 A：解锁「设备 → 通知 → 流体云」设置页
        FluidGate.install(cl, this);

        // 兜住因 ColorOS 组件缺失导致的跳转崩溃
        CrashGuard.install(cl, this);

        // 方案 A 第二步：把白名单应用的通知桥接成流体云卡片
        NotificationBridge.install(cl, this);

        // 百度地图全场景结构化实时引导桥接（接收 BaiduTransitHook 定向广播）
        BaiduTransitBridge.install(cl, this);

        // 仅在关键 Hook 失效（应用更新导致混淆名变化且 DexKit 兜底也未命中）时发一次系统通知
        scheduleOHealthHealthCheck(cl);

        log(Log.INFO, TAG, "hook installation finished; watch for [GATE]/[OBS] lines");
        log(Log.INFO, TAG, "==================================================");
    }

    private void scheduleOHealthHealthCheck(ClassLoader cl) {
        new android.os.Handler(android.os.Looper.getMainLooper()).postDelayed(() -> {
            try {
                final android.content.Context ctx = FluidInjector.appContext();
                if (ctx == null) {
                    return;
                }
                final java.util.List<String> failed = new java.util.ArrayList<>();
                if (OHealthCompat.resolveDoInject(cl) == null) {
                    failed.add("ExternalFluidCloudInjector#doInject");
                }
                if (OHealthCompat.resolveDoRemove(cl) == null) {
                    failed.add("ExternalFluidCloudInjector#doRemove");
                }
                if (OHealthCompat.resolveConvertFluidNew(cl) == null) {
                    failed.add("ConverterWorker#convertFluidNew");
                }
                HookAlertNotifier.notifyIfFailed(ctx, "OPPO 健康", TARGET_PKG, failed);
            } catch (Throwable ignored) {
            }
        }, 4000L);
    }

    // ------------------------------------------------------------------
    // 一、闸门：让 App 认为当前环境支持流体云
    // ------------------------------------------------------------------

    private void hookGates(ClassLoader cl) {
        // 1) Seedling 支持判定的总入口（带 $ 的 Kotlin 内部方法名）
        hookBool(cl, "com.oplus.pantanal.seedling.util.BaseTool$Companion",
                "isSupport$seedling_support_manualRelease",
                "android.content.Context", "java.lang.String", "java.lang.String", "long");

        // 2) 真正决定 is_fluid_cloud_support 的 UMS 特性查询
        hookBool(cl, "com.oplus.seedling.sdk.utils.SeedlingIntentUtil",
                "isSupportFeatureFromUms",
                "android.content.Context", "java.lang.String", "java.lang.String");

        // 3) 对外暴露的流体云支持查询
        hookBool(cl, "com.oplus.seedling.sdk.SeedlingSdk",
                "isSupportFluidCloud", "android.content.Context");
        hookBool(cl, "com.oplus.pantanal.seedling.util.SeedlingTool",
                "isSupportFluidCloud", "android.content.Context");

        // 4) 能力判定：接口默认方法（6.9.40 未混淆路径）
        final String base = "com.heytap.health.watch.notification.NotificationBaseAbility$Info";
        hookBool(cl, base, "isSupportFluid");
        hookBool(cl, base, "isSupportSecondFluid");
        hookInt(cl, base, "isDeviceSupportFluid", 1);

        // 4b) 能力判定：6.11.10+ R8 混淆路径（zs.h1#n3 = isSupportFluid, t0#H1 = isSupportSecondFluid, t0#q = isDeviceSupportFluid）
        hookBool(cl, "zs.h1", "n3");
        hookBool(cl, "com.heytap.health.watch.notification.t0", "H1");
        hookInt(cl, "com.heytap.health.watch.notification.t0", "q", 1);

        // 4c) 禁用 compat 降级闸门（isNewPbFieldCompat / 6.11.10 zs.f1#o3）：
        //     当手表能力返回 isNewPbFieldCompat=true 时，ConverterWorker (jg0.f#f) 会把除 3 个
        //     出行应用外的全部卡片强行覆盖成 "center:compat"；而手表收到 compat 后会直接清零
        //     allSteps/currentStep（进度条消失）并退化成单行兼容卡。必须强制为 false 才能透传
        //     KEY_TYPES（center:common / center:access-code / center:public-transit1 等）。
        hookFalse(cl, "zs.f1", "o3");
        hookFalse(cl, base, "isNewPbFieldCompat");
        hookFalse(cl, "com.heytap.health.watch.notification.impl.ability.NotificationAbility$Info",
                "isNewPbFieldCompat");

        // 5) 具体实现类：按方法名容错查找，缺失即跳过。
        //    不同机型/版本覆写情况不同，这里不做精确签名匹配。
        final String[] impls = {
                "com.heytap.health.watch.notification.impl.ability.NotificationAbility$Info",
                "com.heytap.health.deviceability.NotificationBaseAbilityDevice",
                "com.heytap.health.deviceability.NotificationAbilityDevice",
                "com.heytap.health.deviceability.DeviceEntranceAbilityDevice",
                "com.heytap.health.deviceability.OobeAbilityDevice",
                "com.heytap.health.deviceability.MoreSettingItemAbilityDevice",
        };
        for (String impl : impls) {
            hookBool(cl, impl, "isSupportFluid");
            hookBool(cl, impl, "isSupportSecondFluid");
            hookInt(cl, impl, "isDeviceSupportFluid", 1);
        }

        // 6) 兜底：把 FluidManager 的支持标志位钉死，摆脱对单个判定方法的依赖
        hookSupportFlag(cl);

        // 7) 卡片模板：让 newPb 选中 center:compat（镜像普通通知）而不是 center:common
        if (FORCE_COMPAT_TEMPLATE) {
            hookBool(cl, "com.heytap.health.watch.notification.impl.fluid.FluidConfigCenter",
                    "compatMode", "java.lang.String");
        }

        // 8) 震动档位：把 normalizeFluidBundle 硬写的“重要”盖回我们想要的档位
        hookNotifyLevel(cl);

        // 9) 桌面指示窗：每次下发都标记“指示器元素已变”，让指示窗持续刷新
        if (FORCE_INDICATOR_REFRESH) {
            hookForceIndicator(cl);
        }
    }

    /**
     * 桌面指示窗刷新。
     *
     * <p>{@code ConverterWorker.isDuplicateFluidSeedingCard} 末尾会根据
     * {@code isIndicatorElementChanged} 把 builder 的 {@code updateIndicator} 写成 2 或 1。
     * 这里在它返回后统一改成 2 —— 手表桌面指示窗只在 2 的时候刷新，
     * 恒为 1 时就会出现「箭头和距离交替」。
     *
     * <p>只改 proto 字段，重复卡的去重判断仍然沿用原逻辑（返回值不碰）。
     */
    private void hookForceIndicator(ClassLoader cl) {
        // 路径 1（通用，同时兼容 6.9.40 与 6.11.10+）：
        // 直接 hook protobuf Builder 的 setUpdateIndicator(int)，把 1 改写成 2，
        // 确保手表桌面弧形指示窗持续保持展开刷新态，不因 1/2 交替而在图标与文字间闪烁。
        final String protoBuilder = "com.heytap.health.watch.notification.SeedingCardStyleProto$Builder";
        try {
            final Class<?> bc = Class.forName(protoBuilder, false, cl);
            final Method setInd = bc.getDeclaredMethod("setUpdateIndicator", int.class);
            setInd.setAccessible(true);
            hook(setInd).intercept(chain -> {
                final Object arg0 = chain.getArg(0);
                if (arg0 instanceof Integer && ((Integer) arg0) == 1) {
                    return chain.proceed(new Object[]{2});
                }
                return chain.proceed();
            });
            log(Log.INFO, TAG, "hooked indicator: SeedingCardStyleProto$Builder#setUpdateIndicator(1->2)");
        } catch (Throwable t) {
            logSoft("hookForceIndicator", protoBuilder + "#setUpdateIndicator", t);
        }

        // 路径 2（6.9.40 兜底）：ConverterWorker#isDuplicateFluidSeedingCard
        final String cls = "com.heytap.health.watch.notification.impl.transceiver.convert"
                + ".ConverterWorker";
        try {
            final Class<?> c = Class.forName(cls, false, cl);
            Method target = null;
            for (Method m : c.getDeclaredMethods()) {
                if ("isDuplicateFluidSeedingCard".equals(m.getName())) {
                    target = m;
                    break;
                }
            }
            if (target == null) {
                logSoft("hookForceIndicator", cls + "#isDuplicateFluidSeedingCard",
                        new NoSuchMethodException("not found"));
                return;
            }
            target.setAccessible(true);
            hook(target).intercept(chain -> {
                final Object result = chain.proceed();
                for (Object arg : chain.getArgs()) {
                    if (arg != null
                            && arg.getClass().getName().contains("SeedingCardStyleProto$Builder")) {
                        try {
                            arg.getClass().getMethod("setUpdateIndicator", int.class)
                                    .invoke(arg, 2);
                        } catch (Throwable ignored) {
                            // proto 版本不同就先算了，指示窗退回原生节奏
                        }
                    }
                }
                return result;
            });
            log(Log.INFO, TAG, "hooked indicator: " + cls + "#isDuplicateFluidSeedingCard"
                    + " -> updateIndicator=2");
        } catch (Throwable t) {
            logSoft("hookForceIndicator", cls + "#isDuplicateFluidSeedingCard", t);
        }

        // 路径 2（6.11.10+ 通用 protobuf 入口，不依赖混淆名）：
        // 手表端 Le6/r#b 把 fluid_show_anim_state (= updateIndicator==2) 写入 SharedPreferences，
        // 当连续多秒红灯读秒都发送 updateIndicator=2 且 fluid_info_key 不变时，手表端 Sp 监听因值未变化
        // 不会触发 Lw6/o#i(FLUID) -> IndicatorView.setupMixedContent()，导致展开态秒数停滞。
        // 在红灯读秒活跃期间对出站 updateIndicator==2 交替翻转为 2 / 1（1 同样会执行 setupMixedContent + invalidate），
        // 迫使手表每秒都收到状态变化并原地重绘展开指示窗。
        final String protoBuilderCls =
                "com.heytap.health.watch.notification.SeedingCardStyleProto$Builder";
        try {
            final Class<?> bc = Class.forName(protoBuilderCls, false, cl);
            final Method setUpd = bc.getDeclaredMethod("setUpdateIndicator", int.class);
            setUpd.setAccessible(true);
            final java.util.concurrent.atomic.AtomicBoolean alt =
                    new java.util.concurrent.atomic.AtomicBoolean(false);
            hook(setUpd).intercept(chain -> {
                final Object arg0 = chain.getArg(0);
                if (FluidInjector.sRedLightTickActive && Integer.valueOf(2).equals(arg0)) {
                    final int nextVal = alt.getAndSet(!alt.get()) ? 1 : 2;
                    return chain.proceed(new Object[]{nextVal});
                }
                return chain.proceed();
            });
            log(Log.INFO, TAG, "hooked indicator: " + protoBuilderCls
                    + "#setUpdateIndicator(int) (red-light live refresh)");
        } catch (Throwable t) {
            logSoft("hookForceIndicator", protoBuilderCls + "#setUpdateIndicator", t);
        }
    }

    /**
     * 震动档位。
     *
     * <p>{@code ExternalFluidCloudInjector.normalizeFluidBundle} 末尾会<b>无条件</b>
     * {@code putInt("KEY_NOTIFY_LEVEL", 1)}（= 重要），于是同一个导航通知每刷新一次，
     * 手表就震一下。这里在它返回之后再盖回去：
     * 只处理我们自己注入的 bundle（带 {@link FluidInjector#NOTIFY_LEVEL_KEY} 标记），
     * 原生卡片的档位一概不碰。
     */
    private void hookNotifyLevel(ClassLoader cl) {
        // 路径 1（6.9.40）：ExternalFluidCloudInjector.normalizeFluidBundle 返回后写回
        final String cls = "com.heytap.health.watch.notification.impl.fluid.external"
                + ".ExternalFluidCloudInjector";
        try {
            final Class<?> c = Class.forName(cls, false, cl);
            final Method m = c.getDeclaredMethod("normalizeFluidBundle", Bundle.class, String.class);
            m.setAccessible(true);
            hook(m).intercept(chain -> {
                final Object result = chain.proceed();
                if (result instanceof Bundle) {
                    applyDesiredNotifyLevel((Bundle) result);
                }
                return result;
            });
            log(Log.INFO, TAG, "hooked level : " + cls + "#normalizeFluidBundle");
        } catch (Throwable t) {
            logSoft("hookNotifyLevel", cls + "#normalizeFluidBundle", t);
        }

        // 路径 2（6.11.10+ / DexKit 动态定位）：normalizeFluidBundle 已内联进 external.a.a，
        // 直接在 ConverterWorker (jg0.f#f) 读取 KEY_NOTIFY_LEVEL 之前改写 Bundle。
        try {
            final Method convM = OHealthCompat.resolveConvertFluidNew(cl);
            if (convM != null) {
                convM.setAccessible(true);
                hook(convM).intercept(chain -> {
                    final Object arg1 = chain.getArg(1);
                    if (arg1 instanceof Bundle) {
                        applyDesiredNotifyLevel((Bundle) arg1);
                    }
                    return chain.proceed();
                });
                log(Log.INFO, TAG, "hooked level : " + convM.getDeclaringClass().getName()
                        + "#" + convM.getName());
            }
        } catch (Throwable t) {
            logSoft("hookNotifyLevel", "ConverterWorker#convertFluidNew", t);
        }
    }

    private void applyDesiredNotifyLevel(Bundle b) {
        if (b.containsKey(FluidInjector.NOTIFY_LEVEL_KEY)) {
            final int level = b.getInt(FluidInjector.NOTIFY_LEVEL_KEY, 1);
            b.putInt("KEY_NOTIFY_LEVEL", level);
            logOnce("normalizeFluidBundle", "[GATE] KEY_NOTIFY_LEVEL -> " + level
                    + " (injector would force 1)");
        }
    }

    /**
     * 兜底闸门：{@code FluidManager.init()} 会把 {@code isSupportFluid()} 的结果写进
     * {@code supportFluid} 字段，这里在其返回后强制改写为 true。
     */
    private void hookSupportFlag(ClassLoader cl) {
        final String cls = "com.heytap.health.watch.notification.impl.fluid.FluidManager";
        try {
            final Class<?> c = Class.forName(cls, false, cl);

            final Method init = c.getDeclaredMethod("init");
            init.setAccessible(true);

            final Field flag = c.getDeclaredField("supportFluid");
            flag.setAccessible(true);

            hook(init).intercept(chain -> {
                final Object result = chain.proceed();
                final Object self = chain.getThisObject();
                if (self != null) {
                    try {
                        flag.setBoolean(self, true);
                        logOnce("FluidManager#init", "[GATE] FluidManager.supportFluid forced -> true"
                                + " (original init()=" + result + ")");
                    } catch (Throwable t) {
                        log(Log.WARN, TAG, "force supportFluid failed: " + t);
                    }
                }
                return result;
            });
            log(Log.INFO, TAG, "hooked flag  : " + cls + "#init -> supportFluid=true");
        } catch (Throwable t) {
            logSoft("hookSupportFlag", cls + "#init / supportFluid", t);
        }
    }

    // ------------------------------------------------------------------
    // 二、探针：观测流体云数据流
    // ------------------------------------------------------------------

    private void hookObservers(ClassLoader cl) {
        // A. 分发中心：推送给手表的必经之路，所有卡片都会经过这里
        observe(cl, "com.heytap.health.watch.notification.HealthNotificationRegisterCenter",
                "onNotificationFluid",
                "com.heytap.health.watch.notification.HealthNotificationBean", "android.os.Bundle");

        // B. 卡片数据出口：App 自己生成流体云卡片的统一入口
        observe(cl, "com.heytap.health.watch.notification.impl.fluid.FluidManager", "sendCardData",
                "pantanal.app.bean.CardViewInfo",
                "com.oplus.seedling.sdk.seedling.SeedlingUIData",
                "boolean", "java.lang.Integer", "kotlin.jvm.functions.Function1");

        // C. 白名单查询：可直观看到哪些包名在请求流体云（命中=内置支持）
        observe(cl, "com.heytap.health.watch.notification.impl.fluid.FluidConfigCenter",
                "getSupportApp", "java.lang.String");

        // D. 外部注入通道：观察是否有人在用广播喂数据（兼容 6.9.40 与 6.11.10）
        final String injector =
                "com.heytap.health.watch.notification.impl.fluid.external.ExternalFluidCloudInjector";
        observe(cl, injector, "doInject", "android.os.Bundle");
        observe(cl, injector, "doRemove", "android.os.Bundle");
        final String injector611 =
                "com.heytap.health.watch.notification.impl.fluid.external.a";
        observe(cl, injector611, "a", "android.os.Bundle");
        observe(cl, injector611, "b", "android.os.Bundle");
        observe(cl, "com.heytap.health.watch.notification.impl.fluid.j", "f", "java.lang.String");
        observe(cl, "jg0.f", "f",
                "com.heytap.health.watch.notification.HealthNotificationBean",
                "android.os.Bundle",
                "com.heytap.health.watch.notification.ParsedNotificationProto$Builder");

        // E. doInject 内部的四个判定/转换点 —— 判断注入是「被设备能力拦下」
        //    还是「转换后字段为空」，这两者修法完全不同。
        observe(cl, injector, "isFluidTypeSupported", "android.os.Bundle");   // 设备能力闸门
        observe(cl, injector, "normalizeFluidBundle",
                "android.os.Bundle", "java.lang.String");                     // 真正下发的 bundle
        observe(cl, injector, "parseTextItems", "android.os.Bundle");         // fluid_texts → TextBean
        observe(cl, injector, "parseImageItems", "android.os.Bundle");        // fluid_images → ImageBean
        observe(cl, injector, "pickLargeIcon", "android.os.Bundle");          // D1/A1 图标

        // F. 手表世代：决定走 newPb(KEY_TEXTS) 还是 oldPb(B/B0/B1/C1..) 两套字段契约
        final String ability = "com.heytap.health.watch.notification.impl.ability.NotificationAbility$Info";
        observe(cl, ability, "isNewPbField");
        observe(cl, ability, "isOldFluid");
        observe(cl, ability, "isSupportWebp");
    }

    // ------------------------------------------------------------------
    // 通用 Hook 工具
    // ------------------------------------------------------------------

    /** 把返回 boolean 的方法强制为 true（精确签名，兼容按名查找）。 */
    private void hookBool(ClassLoader cl, String className, String methodName, String... paramTypes) {
        hookBoolValue(cl, className, methodName, true, paramTypes);
    }

    /** 把返回 boolean 的方法强制为 false（用于关闭强制降级成 center:compat 的开关）。 */
    private void hookFalse(ClassLoader cl, String className, String methodName, String... paramTypes) {
        hookBoolValue(cl, className, methodName, false, paramTypes);
    }

    private void hookBoolValue(ClassLoader cl, String className, String methodName,
                               boolean targetValue, String... paramTypes) {
        final Method m = findMethod(cl, className, methodName, paramTypes);
        if (m == null) {
            return;
        }
        hook(m).intercept(chain -> {
            String original;
            try {
                original = String.valueOf(chain.proceed());
            } catch (Throwable t) {
                original = "threw:" + t.getClass().getSimpleName();
            }
            logOnce(className + "#" + methodName,
                    "[GATE] " + className + "#" + methodName + " -> " + targetValue
                            + " (original=" + original + ")");
            return Boolean.valueOf(targetValue);
        });
        log(Log.INFO, TAG, "hooked bool  : " + className + "#" + methodName + " -> " + targetValue);
    }

    /** 把返回 int 的方法强制为指定值。 */
    private void hookInt(ClassLoader cl, String className, String methodName, int value, String... paramTypes) {
        final Method m = findMethod(cl, className, methodName, paramTypes);
        if (m == null) {
            return;
        }
        hook(m).intercept(chain -> {
            String original;
            try {
                original = String.valueOf(chain.proceed());
            } catch (Throwable t) {
                original = "threw:" + t.getClass().getSimpleName();
            }
            logOnce(className + "#" + methodName,
                    "[GATE] " + className + "#" + methodName + " -> " + value + " (original=" + original + ")");
            return value;
        });
        log(Log.INFO, TAG, "hooked int   : " + className + "#" + methodName);
    }

    /** 不改写行为，只记录入参与返回值。 */
    private void observe(ClassLoader cl, String className, String methodName, String... paramTypes) {
        final Method m = findMethod(cl, className, methodName, paramTypes);
        if (m == null) {
            return;
        }
        final String label = simpleName(className) + "#" + methodName;
        final boolean returnsVoid = m.getReturnType() == void.class;
        try {
            hook(m).intercept(chain -> {
                final Object result;
                try {
                    result = chain.proceed();
                } catch (Throwable t) {
                    log(Log.WARN, TAG, "[OBS] " + label + " threw: " + t);
                    throw t;
                }
                final StringBuilder sb = new StringBuilder("[OBS] ").append(label);
                final List<Object> args = chain.getArgs();
                for (int i = 0; i < args.size(); i++) {
                    sb.append(i == 0 ? " (" : ", ").append(summarize(args.get(i)));
                }
                if (!args.isEmpty()) {
                    sb.append(')');
                }
                // void 方法不要打印 "=> null"，之前那条 doInject => null 是被这句误导的
                if (!returnsVoid) {
                    sb.append(" => ").append(summarize(result));
                }
                log(Log.INFO, TAG, sb.toString());
                return result;
            });
        } catch (Throwable t) {
            // 接口默认方法 / 抽象方法在某些框架下无法 hook：跳过，不影响其它探针
            log(Log.INFO, TAG, "SKIP observe " + label + ": " + t.getClass().getSimpleName());
            return;
        }
        log(Log.INFO, TAG, "observed     : " + className + "#" + methodName);
    }

    /**
     * 容错查找方法：
     * <ol>
     *   <li>先按精确签名找；</li>
     *   <li>找不到时退化为“按方法名找”（取第一个同名声明的重载），
     *       以适配不同 ROM 上参数列表的细微差异；</li>
     *   <li>都没有则记一条 SKIP 日志返回 null。</li>
     * </ol>
     */
    private Method findMethod(ClassLoader cl, String className, String methodName, String... paramTypes) {
        Class<?> c;
        try {
            c = Class.forName(className, false, cl);
        } catch (Throwable t) {
            logSoft(className, methodName, t);
            return null;
        }

        // 1) 精确签名
        try {
            final Method m = c.getDeclaredMethod(methodName, resolve(cl, paramTypes));
            m.setAccessible(true);
            return m;
        } catch (NoSuchMethodException ignored) {
            // 继续尝试按名匹配
        } catch (Throwable t) {
            logSoft(className, methodName, t);
            return null;
        }

        // 2) 按名匹配（同名重载取第一个）
        for (Method m : c.getDeclaredMethods()) {
            if (m.getName().equals(methodName)) {
                m.setAccessible(true);
                return m;
            }
        }

        // 3) 确实不存在：这是正常情况，不算错误
        log(Log.INFO, TAG, "SKIP (not declared): " + className + "#" + methodName);
        return null;
    }

    /**
     * 类或方法不存在属于预期情况（不同机型覆写不同），
     * 只记 INFO 级别的 SKIP；其它异常才记 ERROR。
     */
    private void logSoft(String className, String methodName, Throwable t) {
        if (t instanceof ClassNotFoundException || t instanceof NoSuchMethodException
                || t instanceof NoSuchFieldException) {
            log(Log.INFO, TAG, "SKIP (absent): " + className + "#" + methodName
                    + " :: " + t.getClass().getSimpleName());
        } else {
            log(Log.ERROR, TAG, "hook FAILED: " + className + "#" + methodName + " :: " + t);
        }
    }

    private void logOnce(String key, String message) {
        if (GATE_LOGGED.add(key)) {
            log(Log.INFO, TAG, message);
        }
    }

    private static Class<?>[] resolve(ClassLoader cl, String... names) throws ClassNotFoundException {
        final Class<?>[] out = new Class<?>[names.length];
        for (int i = 0; i < names.length; i++) {
            out[i] = resolveOne(cl, names[i]);
        }
        return out;
    }

    private static Class<?> resolveOne(ClassLoader cl, String name) throws ClassNotFoundException {
        switch (name) {
            case "boolean":
                return boolean.class;
            case "int":
                return int.class;
            case "long":
                return long.class;
            default:
                return Class.forName(name, false, cl);
        }
    }

    // ------------------------------------------------------------------
    // 日志格式化
    // ------------------------------------------------------------------

    private static String simpleName(String className) {
        final int dot = className.lastIndexOf('.');
        return dot < 0 ? className : className.substring(dot + 1);
    }

    private static String summarize(Object o) {
        if (o == null) {
            return "null";
        }
        if (o instanceof Bundle) {
            return "Bundle" + dumpBundle((Bundle) o);
        }
        if (o instanceof CharSequence || o instanceof Number || o instanceof Boolean) {
            return String.valueOf(o);
        }
        // parseTextItems / parseImageItems 返回的 ArrayList<TextBean|ImageBean>：
        // 逐项打印 level/text，这是判断「层级对不对」最直接的证据。
        if (o instanceof List) {
            final List<?> list = (List<?>) o;
            final StringBuilder sb = new StringBuilder("List(size=").append(list.size()).append(")[");
            for (int i = 0; i < list.size(); i++) {
                if (i > 0) {
                    sb.append(", ");
                }
                sb.append(describeElement(list.get(i)));
            }
            return sb.append(']').toString();
        }
        if (o instanceof Parcelable) {
            return describeElement(o);
        }
        return o.getClass().getName();
    }

    /** Bean 类摘要：优先取 level + text（TextBean / ImageBean 都有 getLevel）。 */
    private static String describeElement(Object e) {
        if (e == null) {
            return "null";
        }
        try {
            final String level = callString(e, "getLevel");
            final String text = callString(e, "getText");
            if (level != null || text != null) {
                return simpleName(e.getClass().getName())
                        + "{level=" + level + ", text=" + text + "}";
            }
        } catch (Throwable ignored) {
            // 落到下面的通用分支
        }
        return simpleName(e.getClass().getName());
    }

    private static String callString(Object target, String getter) {
        try {
            final Method m = target.getClass().getMethod(getter);
            m.setAccessible(true);
            final Object v = m.invoke(target);
            return v == null ? null : String.valueOf(v);
        } catch (Throwable t) {
            return null;
        }
    }

    /** 打印 Bundle 的全部键值，字节数组只显示长度。 */
    private static String dumpBundle(Bundle bundle) {
        final Set<String> keys = bundle.keySet();
        final StringBuilder sb = new StringBuilder(keys.size() * 32).append('{');
        boolean first = true;
        for (String key : keys) {
            if (!first) {
                sb.append(", ");
            }
            first = false;
            sb.append(key).append('=');
            try {
                final Object v = bundle.get(key);
                if (v instanceof byte[]) {
                    sb.append("byte[").append(((byte[]) v).length).append(']');
                } else if (v instanceof Bundle) {
                    sb.append("Bundle").append(dumpBundle((Bundle) v));
                } else {
                    sb.append(v);
                }
            } catch (Throwable t) {
                sb.append('<').append(t.getClass().getSimpleName()).append('>');
            }
        }
        return sb.append('}').toString();
    }
}

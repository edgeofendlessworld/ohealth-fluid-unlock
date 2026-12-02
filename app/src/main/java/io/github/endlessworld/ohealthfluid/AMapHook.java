package io.github.endlessworld.ohealthfluid;

import android.app.Application;
import android.content.Context;
import android.content.Intent;
import android.os.Build;
import android.util.Log;

import org.json.JSONObject;

import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Map;
import java.util.WeakHashMap;
import java.util.concurrent.atomic.AtomicBoolean;

import io.github.libxposed.api.XposedModule;
import io.github.libxposed.api.XposedModuleInterface.PackageReadyParam;

/**
 * 高德地图（{@code com.autonavi.minimap} 17.05.0.2005+）全场景（除打车外）OPPO 通道拦截 Hook。
 *
 * <p>覆盖场景（不含打车 {@code 201/202} 与 {@code OPPOSharedStorageDevice}）：
 * <ol>
 *   <li><b>驾车导航（{@code bizType=111}）</b>：{@code OppoDriveLiveViewDevice} + {@code DriveLiveViewMsgFormatterForOppo}</li>
 *   <li><b>驾车巡航红绿灯（{@code bizType=112}）</b>：{@code TrafficLightConnectDevice} + {@code TrafficLightMsgFormatter}</li>
 *   <li><b>步行 / 骑行（{@code bizType=101/102}）</b>：{@code OPPOFootRideSharedStorageDevice}</li>
 *   <li><b>公交 / 地铁原生（{@code bizType=103}）</b>：{@code OPPOAodConnectDevice}</li>
 *   <li><b>通用动态流体云模板（{@code bizType=10200}）</b>：{@code LiveCardOppoIntelligentTemplate}（过滤打车）</li>
 * </ol>
 *
 * <p>优先使用 17.05.0.2005 已知类/方法名直接反射（零开销），任意点位缺失时自动回退
 * {@link DexKitResolver#resolveAMapTargets} 按稳定字符串动态定位并按版本缓存；
 * 仅在关键 Hook 失效时通过 {@link HookAlertNotifier} 发一次系统通知，成功保持静默。
 */
final class AMapHook {

    private static final String TAG = "OHealthFluidUnlock";

    static final String AMAP_PKG = "com.autonavi.minimap";
    static final String OHEALTH_PKG = "com.heytap.health";
    static final String ACTION_AMAP_GUIDE_INFO = "com.autonavi.minimap.xposed.AMAP_GUIDE_INFO";
    static final String EXTRA_SCENE = "scene";
    static final String EXTRA_JSON = "json";
    static final String EXTRA_TIMESTAMP = "timestamp";

    static final String SCENE_CAR = "car";
    static final String SCENE_GLASS = "glass";
    static final String SCENE_CRUISE = "cruise";
    static final String SCENE_WALK_RIDE = "walk_ride";
    static final String SCENE_BUS_AOD = "bus_aod";
    static final String SCENE_LIVE_TEMPLATE = "live_template";
    static final String SCENE_END = "end";

    private static final String CLS_NATIVES_WEARABLE =
            "com.amap.bundle.wearable.ajx.NativesModuleWearable";
    private static final String CLS_OPPO_DRIVE =
            "com.amap.bundle.wearable.connect.third.oppo.OppoDriveLiveViewDevice";
    private static final String CLS_GLASS_DEVICE =
            "com.amap.bundle.wearable.connect.glass.AMapGlassIPCDevice";
    private static final String CLS_XIAOMI_UA_DEVICE =
            "com.amap.bundle.wearable.connect.third.xiaomi.XiaomiUAConnectedDevice";
    private static final String CLS_NOTIF_ADAPTER =
            "com.autonavi.minimap.route.common.notification.NotificationServiceAdapter";
    private static final String CLS_IROUTE_NOTIF =
            "com.autonavi.bundle.routecommon.api.IRouteNotification";
    private static final String CLS_OPPO_TRAFFIC =
            "com.amap.bundle.wearable.connect.third.oppo.TrafficLightConnectDevice";
    private static final String CLS_OPPO_FOOT_RIDE =
            "com.amap.bundle.wearable.connect.third.oppostorage.OPPOFootRideSharedStorageDevice";
    private static final String CLS_OPPO_AOD =
            "com.amap.bundle.wearable.connect.third.oppoaod.OPPOAodConnectDevice";
    private static final String CLS_OPPO_TEMPLATE =
            "com.amap.bundle.wearable.connect.template.oppo.intelligent.LiveCardOppoIntelligentTemplate";
    private static final String CLS_BIZ_DEVICE_CONFIG =
            "com.amap.bundle.wearable.connect.config.BizDeviceConfig";
    private static final String CLS_IDEVICE_CALLBACK =
            "com.amap.bundle.wearable.connect.sdk.inter.IDevice$Callback";
    private static final String CLS_IDEVICE_SEND_CALLBACK =
            "com.amap.bundle.wearable.connect.sdk.inter.IDeviceSendCallback";
    private static final String CLS_FORMATTER_SPEC =
            "com.amap.bundle.wearable.connect.FormatterSpec";
    private static final String CLS_BASE_DEVICE =
            "com.amap.bundle.wearable.connect.sdk.BaseDevice";

    private static final int MAX_JSON_LEN = 380_000;

    private static final AtomicBoolean INSTALLED = new AtomicBoolean(false);
    private static volatile Context sAppContext;
    private static volatile Map<String, DexKitResolver.TargetMethod> sDexKitCache;

    /** 缓存每个设备实例对应的有状态 Formatter，避免每次 send 重建丢失状态。 */
    private static final Map<Object, Object> FORMATTER_CACHE =
            Collections.synchronizedMap(new WeakHashMap<>());

    private AMapHook() {
    }

    static void install(PackageReadyParam param, XposedModule xp) {
        final String proc = currentProcessName();
        xp.log(Log.INFO, TAG, "[AMAP_GUIDE] Loaded package=" + param.getPackageName()
                + ", process=" + proc);

        try {
            final Method attach = Application.class.getDeclaredMethod("attach", Context.class);
            attach.setAccessible(true);
            xp.hook(attach).intercept(chain -> {
                final Object ret = chain.proceed();
                final Object arg0 = chain.getArg(0);
                if (arg0 instanceof Context) {
                    final Context base = (Context) arg0;
                    sAppContext = base.getApplicationContext() != null
                            ? base.getApplicationContext() : base;
                    tryInstallHooks(base.getClassLoader(), proc, xp);
                }
                return ret;
            });
        } catch (Throwable t) {
            xp.log(Log.WARN, TAG, "[AMAP_GUIDE] hook Application#attach failed: " + t);
        }

        tryInstallHooks(param.getClassLoader(), proc, xp);
    }

    private static Map<String, DexKitResolver.TargetMethod> dexKitTargets() {
        if (sDexKitCache == null) {
            synchronized (AMapHook.class) {
                if (sDexKitCache == null) {
                    final Context ctx = resolveContext();
                    sDexKitCache = ctx != null
                            ? DexKitResolver.resolveAMapTargets(ctx)
                            : Collections.emptyMap();
                }
            }
        }
        return sDexKitCache;
    }

    private static boolean tryInstallHooks(ClassLoader cl, String proc, XposedModule xp) {
        final Class<?> nativesCls = findClassOrNull(CLS_NATIVES_WEARABLE, cl);
        final Class<?> driveCls = findClassOrNull(CLS_OPPO_DRIVE, cl);
        if (nativesCls == null && driveCls == null) {
            return false;
        }
        if (!INSTALLED.compareAndSet(false, true)) {
            return true;
        }

        final List<String> failedHooks = new ArrayList<>();
        final Class<?> cfgCls = findClassOrNull(CLS_BIZ_DEVICE_CONFIG, cl);
        final Class<?> devCbCls = findClassOrNull(CLS_IDEVICE_CALLBACK, cl);
        final Class<?> sendCbCls = findClassOrNull(CLS_IDEVICE_SEND_CALLBACK, cl);

        // 1. 解锁 AJX 实况窗/流体云总开关 NativesModuleWearable#areActivitiesEnabled()
        hookAreActivitiesEnabled(cl, proc, xp, failedHooks);

        // 2. 驾车导航实况窗（bizType = 111）
        hookDriveDevice(cl, cfgCls, devCbCls, sendCbCls, proc, xp, failedHooks);

        // 3. 驾车巡航红绿灯（bizType = 112）
        hookTrafficLightDevice(cl, cfgCls, devCbCls, sendCbCls, proc, xp, failedHooks);

        // 4. 步行 / 骑行（bizType = 101 / 102）
        hookFootRideDevice(cl, cfgCls, devCbCls, sendCbCls, proc, xp, failedHooks);

        // 5. 公交 / 地铁原生通道（bizType = 103）
        hookBusAodDevice(cl, cfgCls, devCbCls, proc, xp, failedHooks);

        // 6. 通用动态流体云模板（bizType = 10200，排除打车）
        hookLiveTemplateDevice(cl, cfgCls, devCbCls, sendCbCls, proc, xp, failedHooks);

        // 7. 智能眼镜/外屏通道（bizType = 113，驾车前台+后台持续刷新，补充总剩余距离与时间）
        hookGlassDevice(cl, sendCbCls, proc, xp);

        // 8. 旁路监听公交/地铁通知与小米 UA 卡片（补充所在站、上下车站、剩余站数与剩余时间）
        hookBusNotificationSources(cl, sendCbCls, proc, xp);

        xp.log(Log.INFO, TAG, "[AMAP_GUIDE] Hooks installed in process=" + proc
                + ", failed=" + failedHooks.size());

        if (!failedHooks.isEmpty() && AMAP_PKG.equals(proc)) {
            HookAlertNotifier.notifyIfFailed(resolveContext(), "高德地图", AMAP_PKG, failedHooks);
        }
        return true;
    }

    private static void hookAreActivitiesEnabled(ClassLoader cl, String proc,
                                                 XposedModule xp, List<String> failed) {
        final Method m = resolveMethod(cl, CLS_NATIVES_WEARABLE, "areActivitiesEnabled",
                "amap_are_activities_enabled");
        if (m == null) {
            failed.add("NativesModuleWearable#areActivitiesEnabled");
            return;
        }
        try {
            xp.hook(m).intercept(chain -> true);
            xp.log(Log.INFO, TAG, "[AMAP_GUIDE] [" + proc + "] hooked "
                    + m.getDeclaringClass().getSimpleName() + "#" + m.getName() + "() -> true");
        } catch (Throwable t) {
            failed.add("NativesModuleWearable#areActivitiesEnabled");
        }
    }

    private static void hookDriveDevice(ClassLoader cl, Class<?> cfgCls, Class<?> devCbCls,
                                        Class<?> sendCbCls, String proc, XposedModule xp,
                                        List<String> failed) {
        final Method isSup = resolveDeviceMethod(cl, CLS_OPPO_DRIVE, "isSupport",
                "amap_drive_is_support", cfgCls, devCbCls);
        if (isSup != null) {
            hookIsSupportAlwaysTrue(isSup, "OppoDriveLiveViewDevice", proc, xp);
        } else {
            failed.add("OppoDriveLiveViewDevice#isSupport");
        }

        final Method send = resolveDeviceMethod(cl, CLS_OPPO_DRIVE, "send",
                "amap_drive_send", String.class, sendCbCls);
        if (send != null) {
            try {
                xp.hook(send).intercept(chain -> {
                    final Object self = chain.getThisObject();
                    final Object arg0 = chain.getArg(0);
                    if (self != null && arg0 instanceof String && !((String) arg0).isEmpty()) {
                        handleFormattedDeviceSend(cl, self, (String) arg0, SCENE_CAR, xp);
                    }
                    return null;
                });
                xp.log(Log.INFO, TAG, "[AMAP_GUIDE] [" + proc + "] hooked OppoDriveLiveViewDevice#send");
            } catch (Throwable t) {
                failed.add("OppoDriveLiveViewDevice#send");
            }
        } else {
            failed.add("OppoDriveLiveViewDevice#send");
        }

        final Class<?> driveCls = send != null ? send.getDeclaringClass() : findClassOrNull(CLS_OPPO_DRIVE, cl);
        hookDisconnect(driveCls, SCENE_CAR, proc, xp);
    }

    private static void hookTrafficLightDevice(ClassLoader cl, Class<?> cfgCls, Class<?> devCbCls,
                                               Class<?> sendCbCls, String proc, XposedModule xp,
                                               List<String> failed) {
        final Method isSup = resolveDeviceMethod(cl, CLS_OPPO_TRAFFIC, "isSupport",
                "amap_traffic_is_support", cfgCls, devCbCls);
        if (isSup != null) {
            hookIsSupportAlwaysTrue(isSup, "TrafficLightConnectDevice", proc, xp);
        } else {
            failed.add("TrafficLightConnectDevice#isSupport");
        }

        final Method send = resolveDeviceMethod(cl, CLS_OPPO_TRAFFIC, "send",
                "amap_traffic_send", String.class, sendCbCls);
        if (send != null) {
            try {
                xp.hook(send).intercept(chain -> {
                    final Object self = chain.getThisObject();
                    final Object arg0 = chain.getArg(0);
                    if (self != null && arg0 instanceof String && !((String) arg0).isEmpty()) {
                        handleFormattedDeviceSend(cl, self, (String) arg0, SCENE_CRUISE, xp);
                    }
                    return null;
                });
                xp.log(Log.INFO, TAG, "[AMAP_GUIDE] [" + proc + "] hooked TrafficLightConnectDevice#send");
            } catch (Throwable t) {
                failed.add("TrafficLightConnectDevice#send");
            }
        } else {
            failed.add("TrafficLightConnectDevice#send");
        }

        final Class<?> trafficCls = send != null ? send.getDeclaringClass() : findClassOrNull(CLS_OPPO_TRAFFIC, cl);
        hookDisconnect(trafficCls, SCENE_CRUISE, proc, xp);
    }

    private static void hookFootRideDevice(ClassLoader cl, Class<?> cfgCls, Class<?> devCbCls,
                                           Class<?> sendCbCls, String proc, XposedModule xp,
                                           List<String> failed) {
        final Method isSup = resolveDeviceMethod(cl, CLS_OPPO_FOOT_RIDE, "isSupport",
                "amap_foot_is_support", cfgCls, devCbCls);
        if (isSup != null) {
            hookIsSupportAlwaysTrue(isSup, "OPPOFootRideSharedStorageDevice", proc, xp);
        } else {
            failed.add("OPPOFootRideSharedStorageDevice#isSupport");
        }

        final Method formatMethod = resolveMethod(cl, CLS_OPPO_FOOT_RIDE, "a",
                "amap_foot_format", String.class);
        final Method send = resolveDeviceMethod(cl, CLS_OPPO_FOOT_RIDE, "send",
                "amap_foot_send", String.class, sendCbCls);
        if (send != null) {
            try {
                xp.hook(send).intercept(chain -> {
                    final Object self = chain.getThisObject();
                    final Object arg0 = chain.getArg(0);
                    if (self != null && arg0 instanceof String && !((String) arg0).isEmpty()) {
                        try {
                            String outJson = null;
                            if (formatMethod != null) {
                                final Object res = formatMethod.invoke(self, arg0);
                                if (res instanceof String && !((String) res).isEmpty()) {
                                    outJson = (String) res;
                                }
                            }
                            if (outJson == null) {
                                outJson = (String) arg0;
                            }
                            broadcastGuide(SCENE_WALK_RIDE, outJson, xp);
                        } catch (Throwable t) {
                            xp.log(Log.WARN, TAG, "[AMAP_GUIDE] foot/ride format failed: " + t);
                        }
                    }
                    return null;
                });
                xp.log(Log.INFO, TAG, "[AMAP_GUIDE] [" + proc + "] hooked OPPOFootRideSharedStorageDevice#send");
            } catch (Throwable t) {
                failed.add("OPPOFootRideSharedStorageDevice#send");
            }
        } else {
            failed.add("OPPOFootRideSharedStorageDevice#send");
        }

        final Class<?> footCls = send != null ? send.getDeclaringClass() : findClassOrNull(CLS_OPPO_FOOT_RIDE, cl);
        hookDisconnect(footCls, SCENE_WALK_RIDE, proc, xp);
    }

    private static void hookBusAodDevice(ClassLoader cl, Class<?> cfgCls, Class<?> devCbCls,
                                         String proc, XposedModule xp, List<String> failed) {
        final Method isSup = resolveDeviceMethod(cl, CLS_OPPO_AOD, "isSupport",
                "amap_aod_is_support", cfgCls, devCbCls);
        if (isSup != null) {
            hookIsSupportAlwaysTrue(isSup, "OPPOAodConnectDevice", proc, xp);
        } else {
            failed.add("OPPOAodConnectDevice#isSupport");
        }

        final Class<?> aodCls = isSup != null ? isSup.getDeclaringClass() : findClassOrNull(CLS_OPPO_AOD, cl);
        if (aodCls != null) {
            // 拦截 connect()：不绑定不存在的 OPPO FlashViewsService，直接回调 onConnect
            try {
                final Method connect = aodCls.getDeclaredMethod("connect");
                connect.setAccessible(true);
                xp.hook(connect).intercept(chain -> {
                    final Object self = chain.getThisObject();
                    if (self != null) {
                        setAodConnectedFlag(self, true);
                        notifyBaseDeviceConnected(self, "OPPOAod", xp);
                    }
                    return null;
                });
            } catch (Throwable t) {
                xp.log(Log.WARN, TAG, "[AMAP_GUIDE] hook OPPOAodConnectDevice#connect failed: " + t);
            }

            try {
                final Method isConn = aodCls.getDeclaredMethod("isConnected");
                isConn.setAccessible(true);
                xp.hook(isConn).intercept(chain -> {
                    final Object self = chain.getThisObject();
                    return self != null && getAodConnectedFlag(self);
                });
            } catch (Throwable ignored) {
            }

            try {
                final Method disconnect = aodCls.getDeclaredMethod("disconnect");
                disconnect.setAccessible(true);
                xp.hook(disconnect).intercept(chain -> {
                    final Object self = chain.getThisObject();
                    if (self != null) {
                        setAodConnectedFlag(self, false);
                    }
                    broadcastGuide(SCENE_END, SCENE_BUS_AOD, xp);
                    return null;
                });
            } catch (Throwable ignored) {
            }
        }

        final Method sendNotify = resolveMethod(cl, CLS_OPPO_AOD, "sendNotify",
                "amap_aod_send_notify", String.class, String.class);
        if (sendNotify != null) {
            try {
                xp.hook(sendNotify).intercept(chain -> {
                    final Object t0 = chain.getArg(0);
                    final Object m0 = chain.getArg(1);
                    final String title = t0 instanceof String ? (String) t0 : "";
                    final String msg = m0 instanceof String ? (String) m0 : "";
                    if (!title.isEmpty() || !msg.isEmpty()) {
                        try {
                            final JSONObject jo = new JSONObject();
                            jo.put("title", title);
                            jo.put("msg", msg);
                            broadcastGuide(SCENE_BUS_AOD, jo.toString(), xp);
                        } catch (Throwable ignored) {
                        }
                    }
                    return null;
                });
                xp.log(Log.INFO, TAG, "[AMAP_GUIDE] [" + proc + "] hooked OPPOAodConnectDevice#sendNotify");
            } catch (Throwable t) {
                failed.add("OPPOAodConnectDevice#sendNotify");
            }
        } else {
            failed.add("OPPOAodConnectDevice#sendNotify");
        }
    }

    private static void hookLiveTemplateDevice(ClassLoader cl, Class<?> cfgCls, Class<?> devCbCls,
                                               Class<?> sendCbCls, String proc, XposedModule xp,
                                               List<String> failed) {
        final Method isSup = resolveDeviceMethod(cl, CLS_OPPO_TEMPLATE, "isSupport",
                "amap_tpl_is_support", cfgCls, devCbCls);
        if (isSup != null) {
            try {
                xp.hook(isSup).intercept(chain -> {
                    final Object self = chain.getThisObject();
                    final Object cb = chain.getArg(1);
                    final String intentName = readStringField(self, "g");
                    final boolean allow = !isTaxiText(intentName);
                    invokeDeviceCallback(cb, allow);
                    return null;
                });
                xp.log(Log.INFO, TAG, "[AMAP_GUIDE] [" + proc + "] hooked LiveCardOppoIntelligentTemplate#isSupport");
            } catch (Throwable t) {
                xp.log(Log.WARN, TAG, "[AMAP_GUIDE] hook LiveCardOppoIntelligentTemplate#isSupport failed: " + t);
            }
        }

        final Method send = resolveDeviceMethod(cl, CLS_OPPO_TEMPLATE, "send",
                "amap_tpl_send", String.class, sendCbCls);
        if (send != null) {
            try {
                xp.hook(send).intercept(chain -> {
                    final Object arg0 = chain.getArg(0);
                    if (arg0 instanceof String && !((String) arg0).isEmpty()) {
                        final String msg = (String) arg0;
                        if (!isTaxiText(msg)) {
                            broadcastGuide(SCENE_LIVE_TEMPLATE, msg, xp);
                        }
                    }
                    return null;
                });
                xp.log(Log.INFO, TAG, "[AMAP_GUIDE] [" + proc + "] hooked LiveCardOppoIntelligentTemplate#send");
            } catch (Throwable t) {
                xp.log(Log.WARN, TAG, "[AMAP_GUIDE] hook LiveCardOppoIntelligentTemplate#send failed: " + t);
            }
        }

        final Class<?> tplCls = send != null ? send.getDeclaringClass() : findClassOrNull(CLS_OPPO_TEMPLATE, cl);
        hookDisconnect(tplCls, SCENE_LIVE_TEMPLATE, proc, xp);
    }

    /**
     * 智能眼镜/HUD 通道（{@code AMapGlassIPCDevice}，{@code bizType=113}）：
     * 与仅在后台触发的 {@code OppoDriveLiveViewDevice} 不同，该通道在驾车前台与后台都会持续推送。
     */
    private static void hookGlassDevice(ClassLoader cl, Class<?> sendCbCls,
                                        String proc, XposedModule xp) {
        final Method connect = resolveMethod(cl, CLS_GLASS_DEVICE, "connect", "amap_glass_connect");
        if (connect != null) {
            try {
                xp.hook(connect).intercept(chain -> {
                    final Object self = chain.getThisObject();
                    if (self != null) {
                        setAtomicBoolField(self, "c", true);
                        notifyBaseDeviceConnected(self, "amap_glass", xp);
                    }
                    return null;
                });
                xp.log(Log.INFO, TAG, "[AMAP_GUIDE] [" + proc + "] hooked AMapGlassIPCDevice#connect");
            } catch (Throwable t) {
                xp.log(Log.WARN, TAG, "[AMAP_GUIDE] hook AMapGlassIPCDevice#connect failed: " + t);
            }
        }

        final Method send = resolveDeviceMethod(cl, CLS_GLASS_DEVICE, "send",
                "amap_glass_send", String.class, sendCbCls);
        if (send != null) {
            try {
                xp.hook(send).intercept(chain -> {
                    final Object arg0 = chain.getArg(0);
                    final Object cb = chain.getArg(1);
                    if (arg0 instanceof String && !((String) arg0).isEmpty()) {
                        final String msg = (String) arg0;
                        if (!isTaxiText(msg)) {
                            broadcastGuide(SCENE_GLASS, msg, xp);
                        }
                    }
                    invokeSendCallback(cb);
                    return null;
                });
                xp.log(Log.INFO, TAG, "[AMAP_GUIDE] [" + proc + "] hooked AMapGlassIPCDevice#send");
            } catch (Throwable t) {
                xp.log(Log.WARN, TAG, "[AMAP_GUIDE] hook AMapGlassIPCDevice#send failed: " + t);
            }
        }

        final Class<?> glassCls = send != null ? send.getDeclaringClass() : findClassOrNull(CLS_GLASS_DEVICE, cl);
        if (glassCls != null) {
            try {
                final Method isConn = glassCls.getDeclaredMethod("isConnected");
                isConn.setAccessible(true);
                xp.hook(isConn).intercept(chain -> {
                    final Object self = chain.getThisObject();
                    return self != null && getAtomicBoolField(self, "c");
                });
            } catch (Throwable ignored) {
            }
            try {
                final Method disc = glassCls.getDeclaredMethod("disconnect");
                disc.setAccessible(true);
                xp.hook(disc).intercept(chain -> {
                    final Object self = chain.getThisObject();
                    if (self != null) {
                        setAtomicBoolField(self, "c", false);
                    }
                    broadcastGuide(SCENE_END, SCENE_GLASS, xp);
                    return chain.proceed();
                });
            } catch (Throwable ignored) {
            }
        }
    }

    /**
     * 旁路监听高德公交/地铁通知适配器与小米 UA 焦点卡片（不阻断原逻辑），
     * 补齐 {@code OPPOAodConnectDevice} 缺失的所在站、上下车站与剩余时间信息。
     */
    private static void hookBusNotificationSources(ClassLoader cl, Class<?> sendCbCls,
                                                   String proc, XposedModule xp) {
        // 1) NotificationServiceAdapter#notify(IRouteNotification)
        final Class<?> notifCls = findClassOrNull(CLS_NOTIF_ADAPTER, cl);
        final Class<?> iRouteNotif = findClassOrNull(CLS_IROUTE_NOTIF, cl);
        if (notifCls != null && iRouteNotif != null) {
            try {
                final Method notifyM = notifCls.getDeclaredMethod("notify", iRouteNotif);
                notifyM.setAccessible(true);
                xp.hook(notifyM).intercept(chain -> {
                    final Object ret = chain.proceed();
                    try {
                        final Object rn = chain.getArg(0);
                        if (rn != null) {
                            final String title = invokeStringMethod(rn, "getTitle");
                            final String content = invokeStringMethod(rn, "getContent");
                            final String all = title + " " + content;
                            if (!all.trim().isEmpty() && !isTaxiText(all) && isTransitHint(all)) {
                                final JSONObject jo = new JSONObject();
                                jo.put("title", title);
                                jo.put("msg", content);
                                jo.put("source", "route_notif");
                                broadcastGuide(SCENE_BUS_AOD, jo.toString(), xp);
                            }
                        }
                    } catch (Throwable ignored) {
                    }
                    return ret;
                });
                xp.log(Log.INFO, TAG, "[AMAP_GUIDE] [" + proc + "] hooked NotificationServiceAdapter#notify");
            } catch (Throwable t) {
                xp.log(Log.WARN, TAG, "[AMAP_GUIDE] hook NotificationServiceAdapter#notify failed: " + t);
            }
        }

        // 2) XiaomiUAConnectedDevice#send(String, IDeviceSendCallback)（旁路读取，不拦截原流程）
        final Method uaSend = resolveDeviceMethod(cl, CLS_XIAOMI_UA_DEVICE, "send",
                "amap_xiaomi_ua_send", String.class, sendCbCls);
        if (uaSend != null) {
            try {
                xp.hook(uaSend).intercept(chain -> {
                    final Object ret = chain.proceed();
                    try {
                        final Object arg0 = chain.getArg(0);
                        if (arg0 instanceof String && !((String) arg0).isEmpty()) {
                            final String msg = (String) arg0;
                            if (!isTaxiText(msg)) {
                                final JSONObject jo = new JSONObject(msg);
                                final String mainTitle = jo.optString("mainTitle", "").trim();
                                final String subTitle = jo.optString("subTitle", "").trim();
                                if ((!mainTitle.isEmpty() || !subTitle.isEmpty())
                                        && isTransitHint(mainTitle + " " + subTitle + " " + msg)) {
                                    jo.put("title", mainTitle);
                                    jo.put("msg", subTitle);
                                    jo.put("source", "xiaomi_ua");
                                    broadcastGuide(SCENE_BUS_AOD, jo.toString(), xp);
                                }
                            }
                        }
                    } catch (Throwable ignored) {
                    }
                    return ret;
                });
                xp.log(Log.INFO, TAG, "[AMAP_GUIDE] [" + proc + "] hooked XiaomiUAConnectedDevice#send (tap)");
            } catch (Throwable t) {
                xp.log(Log.WARN, TAG, "[AMAP_GUIDE] hook XiaomiUAConnectedDevice#send failed: " + t);
            }
        }
    }

    private static boolean isTransitHint(String text) {
        if (text == null || text.isEmpty()) {
            return false;
        }
        return text.contains("站") || text.contains("号线") || text.contains("地铁")
                || text.contains("公交") || text.contains("路") || text.contains("换乘")
                || text.contains("下车") || text.contains("上车") || text.contains("候车")
                || text.contains("轻轨") || text.contains("BRT");
    }

    private static void invokeSendCallback(Object cb) {
        if (cb == null) {
            return;
        }
        try {
            final Method m = cb.getClass().getMethod("onSendCallback", int.class, String.class);
            m.setAccessible(true);
            m.invoke(cb, 0, "");
        } catch (Throwable ignored) {
        }
    }

    private static String invokeStringMethod(Object obj, String methodName) {
        try {
            final Method m = obj.getClass().getMethod(methodName);
            m.setAccessible(true);
            final Object r = m.invoke(obj);
            return r instanceof String ? ((String) r).trim() : "";
        } catch (Throwable ignored) {
            return "";
        }
    }

    private static void setAtomicBoolField(Object self, String fieldName, boolean val) {
        try {
            final Field f = self.getClass().getDeclaredField(fieldName);
            f.setAccessible(true);
            final Object o = f.get(self);
            if (o instanceof AtomicBoolean) {
                ((AtomicBoolean) o).set(val);
            }
        } catch (Throwable ignored) {
        }
    }

    private static boolean getAtomicBoolField(Object self, String fieldName) {
        try {
            final Field f = self.getClass().getDeclaredField(fieldName);
            f.setAccessible(true);
            final Object o = f.get(self);
            if (o instanceof AtomicBoolean) {
                return ((AtomicBoolean) o).get();
            }
        } catch (Throwable ignored) {
        }
        return false;
    }

    private static void handleFormattedDeviceSend(ClassLoader cl, Object device, String rawMsg,
                                                  String scene, XposedModule xp) {
        try {
            final Object formatter = getOrResolveFormatter(cl, device);
            if (formatter == null) {
                // 兜底直接发送原始 JSON，由 Bridge 尝试解析
                broadcastGuide(scene, rawMsg, xp);
                return;
            }
            final JSONObject out = new JSONObject();
            final Method fmtMethod = formatter.getClass().getMethod("format", String.class, Object.class);
            final Object res = fmtMethod.invoke(formatter, rawMsg, out);
            if (Boolean.TRUE.equals(res) || out.length() > 0) {
                if (SCENE_CRUISE.equals(scene) && !out.has("intentEntity")
                        && out.optInt("status", 1) == 0) {
                    broadcastGuide(SCENE_END, SCENE_CRUISE, xp);
                } else {
                    broadcastGuide(scene, out.toString(), xp);
                }
            }
        } catch (Throwable t) {
            xp.log(Log.WARN, TAG, "[AMAP_GUIDE] format " + scene + " failed: " + t);
        }
    }

    private static Object getOrResolveFormatter(ClassLoader cl, Object device) {
        final Object cached = FORMATTER_CACHE.get(device);
        if (cached != null) {
            return cached;
        }
        try {
            // BaseDevice.a (DeviceInfo) -> c (BizDeviceConfig) -> d (IMdMsgFormatterProvider)
            final Object deviceInfo = readFieldHierarchy(device, "a");
            if (deviceInfo == null) {
                return null;
            }
            final Object bizConfig = readFieldHierarchy(deviceInfo, "c");
            if (bizConfig == null) {
                return null;
            }
            final Object provider = readFieldHierarchy(bizConfig, "d");
            if (provider == null) {
                return null;
            }
            final Class<?> specCls = Class.forName(CLS_FORMATTER_SPEC, false, cl);
            final Object spec = specCls.getDeclaredConstructor().newInstance();
            final Method getFmt = provider.getClass().getMethod("getFormatter", specCls);
            final Object formatter = getFmt.invoke(provider, spec);
            if (formatter != null) {
                FORMATTER_CACHE.put(device, formatter);
            }
            return formatter;
        } catch (Throwable ignored) {
            return null;
        }
    }

    private static void hookIsSupportAlwaysTrue(Method m, String label, String proc, XposedModule xp) {
        try {
            xp.hook(m).intercept(chain -> {
                invokeDeviceCallback(chain.getArg(1), true);
                return null;
            });
            xp.log(Log.INFO, TAG, "[AMAP_GUIDE] [" + proc + "] hooked " + label + "#isSupport -> true");
        } catch (Throwable t) {
            xp.log(Log.WARN, TAG, "[AMAP_GUIDE] hook " + label + "#isSupport failed: " + t);
        }
    }

    private static void hookDisconnect(Class<?> cls, String scene, String proc, XposedModule xp) {
        if (cls == null) {
            return;
        }
        try {
            final Method m = cls.getDeclaredMethod("disconnect");
            m.setAccessible(true);
            xp.hook(m).intercept(chain -> {
                broadcastGuide(SCENE_END, scene, xp);
                return chain.proceed();
            });
            xp.log(Log.INFO, TAG, "[AMAP_GUIDE] [" + proc + "] hooked "
                    + cls.getSimpleName() + "#disconnect (" + scene + ")");
        } catch (Throwable ignored) {
        }
    }

    private static void invokeDeviceCallback(Object cb, boolean supported) {
        if (cb == null) {
            return;
        }
        try {
            final Method onCb = cb.getClass().getMethod("onCallback", boolean.class);
            onCb.setAccessible(true);
            onCb.invoke(cb, supported);
        } catch (Throwable ignored) {
        }
    }

    private static void setAodConnectedFlag(Object self, boolean connected) {
        try {
            final Field f = self.getClass().getDeclaredField("e");
            f.setAccessible(true);
            final Object val = f.get(self);
            if (val instanceof AtomicBoolean) {
                ((AtomicBoolean) val).set(connected);
            }
        } catch (Throwable ignored) {
        }
    }

    private static boolean getAodConnectedFlag(Object self) {
        try {
            final Field f = self.getClass().getDeclaredField("e");
            f.setAccessible(true);
            final Object val = f.get(self);
            if (val instanceof AtomicBoolean) {
                return ((AtomicBoolean) val).get();
            }
        } catch (Throwable ignored) {
        }
        return false;
    }

    private static void notifyBaseDeviceConnected(Object self, String name, XposedModule xp) {
        try {
            final Object helper = readFieldHierarchy(self, "b");
            if (helper == null) {
                return;
            }
            for (Method m : helper.getClass().getMethods()) {
                if ("onConnect".equals(m.getName()) && m.getParameterCount() == 3) {
                    m.setAccessible(true);
                    m.invoke(helper, self, 0, "{\"name\":\"" + name + "\",\"status\":\"connect_success\"}");
                    return;
                }
            }
        } catch (Throwable t) {
            xp.log(Log.WARN, TAG, "[AMAP_GUIDE] notifyBaseDeviceConnected failed: " + t);
        }
    }

    static boolean isTaxiText(String text) {
        if (text == null || text.isEmpty()) {
            return false;
        }
        final String lower = text.toLowerCase();
        return lower.contains("ridehailing")
                || lower.contains("ride_hailing")
                || lower.contains("536877203")
                || lower.contains("taxi")
                || text.contains("打车")
                || text.contains("网约车")
                || text.contains("快车")
                || text.contains("专车")
                || text.contains("顺风车")
                || text.contains("司机已接单");
    }

    private static void broadcastGuide(String scene, String json, XposedModule xp) {
        if (json == null || json.isEmpty()) {
            return;
        }
        if (json.length() > MAX_JSON_LEN) {
            xp.log(Log.WARN, TAG, "[AMAP_GUIDE] skip oversized payload: scene=" + scene
                    + ", len=" + json.length());
            return;
        }
        final Context ctx = resolveContext();
        if (ctx == null) {
            return;
        }
        try {
            final Intent intent = new Intent(ACTION_AMAP_GUIDE_INFO);
            intent.setPackage(OHEALTH_PKG);
            intent.putExtra(EXTRA_SCENE, scene);
            intent.putExtra(EXTRA_JSON, json);
            intent.putExtra(EXTRA_TIMESTAMP, System.currentTimeMillis());
            ctx.sendBroadcast(intent);
        } catch (Throwable t) {
            xp.log(Log.WARN, TAG, "[AMAP_GUIDE] sendBroadcast failed (" + scene + "): " + t);
        }
    }

    private static Method resolveMethod(ClassLoader cl, String defaultClass, String defaultMethod,
                                        String dexKitKey, Class<?>... paramTypes) {
        if (defaultClass != null && defaultMethod != null) {
            try {
                final Class<?> c = Class.forName(defaultClass, false, cl);
                final Method m = c.getDeclaredMethod(defaultMethod, paramTypes);
                m.setAccessible(true);
                return m;
            } catch (Throwable ignored) {
            }
        }
        if (dexKitKey != null) {
            return DexKitResolver.loadMethod(cl, dexKitTargets().get(dexKitKey), paramTypes);
        }
        return null;
    }

    private static Method resolveDeviceMethod(ClassLoader cl, String defaultClass,
                                              String defaultMethod, String dexKitKey,
                                              Class<?> p0, Class<?> p1) {
        if (p0 != null && p1 != null) {
            final Method exact = resolveMethod(cl, defaultClass, defaultMethod, dexKitKey, p0, p1);
            if (exact != null) {
                return exact;
            }
        }
        try {
            final Class<?> c = Class.forName(defaultClass, false, cl);
            for (Method m : c.getDeclaredMethods()) {
                if (m.getName().equals(defaultMethod) && m.getParameterCount() == 2) {
                    m.setAccessible(true);
                    return m;
                }
            }
        } catch (Throwable ignored) {
        }
        if (dexKitKey != null) {
            return DexKitResolver.loadMethod(cl, dexKitTargets().get(dexKitKey));
        }
        return null;
    }

    private static Object readFieldHierarchy(Object obj, String fieldName) {
        if (obj == null) {
            return null;
        }
        Class<?> c = obj.getClass();
        while (c != null && c != Object.class) {
            try {
                final Field f = c.getDeclaredField(fieldName);
                f.setAccessible(true);
                return f.get(obj);
            } catch (NoSuchFieldException ignored) {
                c = c.getSuperclass();
            } catch (Throwable ignored) {
                return null;
            }
        }
        return null;
    }

    private static String readStringField(Object obj, String fieldName) {
        final Object v = readFieldHierarchy(obj, fieldName);
        return v instanceof String ? (String) v : "";
    }

    private static Class<?> findClassOrNull(String name, ClassLoader cl) {
        try {
            return Class.forName(name, false, cl);
        } catch (Throwable ignored) {
            return null;
        }
    }

    private static Context resolveContext() {
        if (sAppContext != null) {
            return sAppContext;
        }
        try {
            final Class<?> at = Class.forName("android.app.ActivityThread");
            final Method currentApp = at.getDeclaredMethod("currentApplication");
            currentApp.setAccessible(true);
            final Object app = currentApp.invoke(null);
            if (app instanceof Context) {
                sAppContext = (Context) app;
                return sAppContext;
            }
        } catch (Throwable ignored) {
        }
        return null;
    }

    private static String currentProcessName() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
            try {
                final String p = Application.getProcessName();
                if (p != null && !p.isEmpty()) {
                    return p;
                }
            } catch (Throwable ignored) {
            }
        }
        return AMAP_PKG;
    }
}

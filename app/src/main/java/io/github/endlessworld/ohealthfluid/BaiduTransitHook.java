package io.github.endlessworld.ohealthfluid;

import android.app.Application;
import android.content.Context;
import android.content.Intent;
import android.os.Build;
import android.util.Log;

import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.atomic.AtomicBoolean;

import io.github.libxposed.api.XposedModule;
import io.github.libxposed.api.XposedModuleInterface.PackageReadyParam;

/**
 * 百度地图（{@code com.baidu.BaiduMap} 22.2.20+）全场景（除打车外）实时引导 Hook（libxposed API 102）。
 *
 * <p>特性：
 * <ul>
 *   <li>优先按 22.2.20 已知混淆名直接反射（零开销），任意点位缺失时自动回退
 *       {@link DexKitResolver} 按稳定字符串与签名动态定位并缓存，适配百度地图后续更新；</li>
 *   <li>仅当关键 Hook 失效时通过 {@link HookAlertNotifier} 发送一次系统通知，成功时静默；</li>
 *   <li>步行/骑行红绿灯读秒：拦截 {@code WNaviGuidance#setEnableTrafficLightOutData(boolean)}
 *       防止无蓝牙手表时被关掉，并同时 Hook + 主动拉取 {@code getTrafficLightOutData()}。</li>
 * </ul>
 */
final class BaiduTransitHook {

    private static final String TAG = "OHealthFluidUnlock";

    static final String BAIDU_MAP_PKG = "com.baidu.BaiduMap";
    static final String OHEALTH_PKG = "com.heytap.health";
    static final String ACTION_BUS_GUIDE_INFO = "com.baidu.baidumaps.xposed.BUS_GUIDE_INFO";
    static final String EXTRA_SCENE = "scene";
    static final String EXTRA_TYPE = "type";
    static final String EXTRA_JSON = "json";
    static final String EXTRA_TIMESTAMP = "timestamp";

    static final String SCENE_BUS = "bus";
    static final String SCENE_WALK = "walk";
    static final String SCENE_WALK_TRAFFIC = "walk_traffic";
    static final String SCENE_CAR = "car";
    static final String SCENE_CAR_TRAFFIC = "car_traffic";
    static final String SCENE_CRUISE = "cruise";
    static final String SCENE_END = "end";
    static final String END_ALL = "*";

    static final String SUBSCRIBE_BUS = "busGuideInfo";
    static final String SUBSCRIBE_WALK = "walkGuideInfo";
    static final String SUBSCRIBE_CAR = "carGuideInfo";
    static final String SUBSCRIBE_CRUISE = "cruiseTrafficLightInfo";

    private static final Set<String> ALLOWED_SUBSCRIBES = new HashSet<>(Arrays.asList(
            SUBSCRIBE_BUS,
            SUBSCRIBE_WALK,
            SUBSCRIBE_CAR,
            SUBSCRIBE_CRUISE
    ));

    private static final String CLS_MATERIAL_MANAGER =
            "com.baidu.baidumaps.desktopwidget.walkinfo.w0";
    private static final String CLS_INNER_CLIENT =
            "com.baidu.baidumaps.desktopwidget.walkinfo.v0";
    private static final String CLS_CLIENT_MANAGER =
            "com.baidu.baidumaps.desktopwidget.walkinfo.ExtGuideClientManager";
    private static final String CLS_SUBSCRIBE_TYPE =
            "com.baidu.baidumaps.desktopwidget.walkinfo.ExtGuideClientManager$SubscribeType";
    private static final String CLS_BUS_GUIDE_MANAGER =
            "com.baidu.baidumaps.desktopwidget.walkinfo.ExtBusGuideInfoManager";
    private static final String CLS_BUS_GUIDE_INFO =
            "com.baidu.baidumaps.desktopwidget.walkinfo.ExtBusGuideInfo";
    private static final String CLS_WALK_GUIDE_INFO =
            "com.baidu.baidumaps.desktopwidget.walkinfo.ExtGuideInfo";
    private static final String CLS_CAR_GUIDE_INFO =
            "com.baidu.baidumaps.desktopwidget.walkinfo.ExtCarGuideInfo";
    private static final String CLS_CAR_TRAFFIC_INFO =
            "com.baidu.baidumaps.desktopwidget.walkinfo.ExtCarTrafficInfo";
    private static final String CLS_CRUISE_LIGHT_INFO =
            "com.baidu.baidumaps.desktopwidget.walkinfo.ExtCruiseTrafficLightInfo";
    private static final String CLS_CRUISE_HELPER =
            "com.baidu.baidumaps.desktopwidget.walkinfo.p0";
    private static final String CLS_GUIDE_INFO_UTILS =
            "com.baidu.baidumaps.desktopwidget.walkinfo.ExtGuideInfoUtils";
    private static final String CLS_EXT_GUIDE_SERVICE =
            "com.baidu.baidumaps.desktopwidget.walkinfo.ExtGuideService";
    private static final String CLS_WALK_NAVIGATOR =
            "com.baidu.walknavi.WNavigator";
    private static final String CLS_WALK_GUIDANCE =
            "jr2.a";
    private static final String CLS_JNI_GUIDANCE_CONTROL =
            "com.baidu.walknavi.jni.JNIGuidanceControl";
    private static final String CLS_SWITCH_BIKE_UI =
            "com.baidu.bikenavi.ui.SwitchBikeUiController";
    private static final String CLS_SWITCH_WALK_UI =
            "com.baidu.walknavi.ui.SwitchWalkUiController";
    private static final String CLS_WALK_BT_MANAGER =
            "com.baidu.walknavi.ui.bluetooth.WalkBluetoothManager";

    private static final int MAX_JSON_LEN = 380_000;

    private static final AtomicBoolean INSTALLED = new AtomicBoolean(false);
    private static volatile Context sAppContext;
    private static volatile Map<String, DexKitResolver.TargetMethod> sDexKitCache;

    private static volatile boolean sWalkNavActive = false;
    private static volatile boolean sWalkTrafficLightEnabled = false;
    private static volatile Method sWalkGetTrafficMethod;
    private static volatile Method sWalkSetTrafficMethod;
    private static volatile Object sJniGuidanceInstance;
    private static volatile long sJniGuidanceHandle = 0L;
    private static volatile Method sJniSetTrafficMethod;
    private static volatile Method sJniGetTrafficMethod;
    private static volatile Method sJniGetTrafficUpdateMethod;
    private static volatile String sLastWalkTrafficJson = "";

    private BaiduTransitHook() {
    }

    static void install(PackageReadyParam param, XposedModule xp) {
        final String proc = currentProcessName();
        xp.log(Log.INFO, TAG, "[BAIDU_GUIDE] Loaded package=" + param.getPackageName()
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
            xp.log(Log.WARN, TAG, "[BAIDU_GUIDE] hook Application#attach failed: " + t);
        }

        tryInstallHooks(param.getClassLoader(), proc, xp);
    }

    private static Map<String, DexKitResolver.TargetMethod> dexKitTargets() {
        if (sDexKitCache == null) {
            synchronized (BaiduTransitHook.class) {
                if (sDexKitCache == null) {
                    final Context ctx = resolveContext();
                    sDexKitCache = ctx != null
                            ? DexKitResolver.resolveBaiduTargets(ctx)
                            : Collections.emptyMap();
                }
            }
        }
        return sDexKitCache;
    }

    private static boolean tryInstallHooks(ClassLoader cl, String proc, XposedModule xp) {
        final Class<?> subTypeClass = findClassOrNull(CLS_SUBSCRIBE_TYPE, cl);
        final Class<?> w0Class = findClassOrNull(CLS_MATERIAL_MANAGER, cl);
        if (subTypeClass == null && w0Class == null) {
            // 类尚未加载（如 attach 之前），等待 attach 后重试
            return false;
        }
        if (!INSTALLED.compareAndSet(false, true)) {
            return true;
        }

        final List<String> failedHooks = new ArrayList<>();

        // 1. 解锁全部非打车云控开关（d=巡航红绿灯, e=公交, f=驾车, g=步行/骑行）
        hookCloudToggle(cl, w0Class, "d", "toggle_cruise", proc, xp, failedHooks);
        hookCloudToggle(cl, w0Class, "e", "toggle_bus", proc, xp, failedHooks);
        hookCloudToggle(cl, w0Class, "f", "toggle_car", proc, xp, failedHooks);
        hookCloudToggle(cl, w0Class, "g", "toggle_walk", proc, xp, failedHooks);

        // 2. 解锁白名单
        if (subTypeClass != null) {
            hookWhitelist(cl, w0Class, subTypeClass, proc, xp, failedHooks);
        } else {
            failedHooks.add("SubscribeType");
        }

        // 3. 拦截各场景结构化数据出口
        final Method toJson = findToJsonMethod(cl, xp);
        if (toJson == null) {
            failedHooks.add("ExtGuideInfoUtils#toJson");
        }
        hookBusGuideDispatch(cl, toJson, proc, xp, failedHooks);
        hookInnerClientDispatches(cl, subTypeClass, toJson, proc, xp, failedHooks);
        hookWalkBikeTrafficLight(cl, proc, xp);
        hookExtGuideServiceDestroy(cl, proc, xp);

        xp.log(Log.INFO, TAG, "[BAIDU_GUIDE] Hooks installed in process=" + proc
                + ", failed=" + failedHooks.size());

        // 仅在主进程且存在失败项时发通知（全部成功保持静默）
        if (!failedHooks.isEmpty() && BAIDU_MAP_PKG.equals(proc)) {
            HookAlertNotifier.notifyIfFailed(resolveContext(), "百度地图", BAIDU_MAP_PKG, failedHooks);
        }
        return true;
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

    private static void hookCloudToggle(ClassLoader cl, Class<?> w0Class, String methodName,
                                        String dexKitKey, String proc, XposedModule xp,
                                        List<String> failedHooks) {
        final String clsName = w0Class != null ? w0Class.getName() : CLS_MATERIAL_MANAGER;
        final Method m = resolveMethod(cl, clsName, methodName, dexKitKey);
        if (m == null) {
            xp.log(Log.WARN, TAG, "[BAIDU_GUIDE] [" + proc + "] missing toggle " + dexKitKey);
            failedHooks.add("云控开关(" + dexKitKey + ")");
            return;
        }
        try {
            xp.hook(m).intercept(chain -> true);
            xp.log(Log.INFO, TAG, "[BAIDU_GUIDE] [" + proc + "] hooked "
                    + m.getDeclaringClass().getSimpleName() + "#" + m.getName() + "() -> true");
        } catch (Throwable t) {
            xp.log(Log.WARN, TAG, "[BAIDU_GUIDE] [" + proc + "] hook " + dexKitKey + " failed: " + t);
            failedHooks.add("云控开关(" + dexKitKey + ")");
        }
    }

    private static void hookWhitelist(ClassLoader cl, Class<?> w0Class,
                                      Class<?> subscribeTypeClass, String proc,
                                      XposedModule xp, List<String> failedHooks) {
        final String w0Name = w0Class != null ? w0Class.getName() : CLS_MATERIAL_MANAGER;
        final Method m1 = resolveMethod(cl, w0Name, "c", "material_auth",
                String.class, String.class, String.class, subscribeTypeClass);
        if (m1 != null) {
            hookAllowSubscribes(m1, proc, xp);
        } else {
            failedHooks.add("白名单(material_auth)");
        }
        final Class<?> clientMgr = findClassOrNull(CLS_CLIENT_MANAGER, cl);
        if (clientMgr != null) {
            Method m2 = resolveMethod(cl, CLS_CLIENT_MANAGER, "r", null,
                    String.class, String.class, String.class, subscribeTypeClass);
            if (m2 == null) {
                for (Method cand : clientMgr.getDeclaredMethods()) {
                    if (cand.getReturnType() == boolean.class
                            && cand.getParameterCount() == 4
                            && cand.getParameterTypes()[3] == subscribeTypeClass) {
                        cand.setAccessible(true);
                        m2 = cand;
                        break;
                    }
                }
            }
            if (m2 != null) {
                hookAllowSubscribes(m2, proc, xp);
            }
        }
    }

    private static void hookAllowSubscribes(Method m, String proc, XposedModule xp) {
        try {
            xp.hook(m).intercept(chain -> {
                final Object subType = chain.getArg(3);
                final String val = subType != null ? readFieldString(subType, "mValue") : null;
                if (val != null && ALLOWED_SUBSCRIBES.contains(val)) {
                    return true;
                }
                return chain.proceed();
            });
            xp.log(Log.INFO, TAG, "[BAIDU_GUIDE] [" + proc + "] hooked "
                    + m.getDeclaringClass().getSimpleName() + "#" + m.getName() + "(...)");
        } catch (Throwable t) {
            xp.log(Log.WARN, TAG, "[BAIDU_GUIDE] [" + proc + "] hook whitelist failed: " + t);
        }
    }

    private static Method findToJsonMethod(ClassLoader cl, XposedModule xp) {
        final Method m = resolveMethod(cl, CLS_GUIDE_INFO_UTILS, "i", "utils_to_json", Object.class);
        if (m == null) {
            xp.log(Log.WARN, TAG, "[BAIDU_GUIDE] find ExtGuideInfoUtils#i(Object) failed");
        }
        return m;
    }

    private static void hookBusGuideDispatch(ClassLoader cl, Method toJson,
                                             String proc, XposedModule xp,
                                             List<String> failedHooks) {
        if (toJson == null) {
            return;
        }
        try {
            final Class<?> infoClass = Class.forName(CLS_BUS_GUIDE_INFO, false, cl);
            final Method e0 = resolveMethod(cl, CLS_BUS_GUIDE_MANAGER, "e0", "bus_dispatch", infoClass);
            if (e0 == null) {
                failedHooks.add("公交引导(ExtBusGuideInfoManager)");
                return;
            }
            Method getType = null;
            try {
                getType = infoClass.getDeclaredMethod("i");
                getType.setAccessible(true);
            } catch (Throwable ignored) {
                for (Method cand : infoClass.getDeclaredMethods()) {
                    if (cand.getParameterCount() == 0 && cand.getReturnType() == int.class) {
                        cand.setAccessible(true);
                        getType = cand;
                        break;
                    }
                }
            }
            final Method finalGetType = getType;
            xp.hook(e0).intercept(chain -> {
                try {
                    final Object info = chain.getArg(0);
                    if (info != null) {
                        final Object tObj = finalGetType != null ? finalGetType.invoke(info) : null;
                        final int type = (tObj instanceof Integer) ? (Integer) tObj : -1;
                        final String json = serializeJson(toJson, info);
                        if (json != null && !json.isEmpty()) {
                            sendToOHealth(SCENE_BUS, type, json, proc, xp);
                        }
                    }
                } catch (Throwable t) {
                    xp.log(Log.WARN, TAG, "[BAIDU_GUIDE] bus dispatch error: " + t);
                }
                return chain.proceed();
            });
            xp.log(Log.INFO, TAG, "[BAIDU_GUIDE] [" + proc
                    + "] hooked " + e0.getDeclaringClass().getSimpleName() + "#" + e0.getName());
        } catch (Throwable t) {
            xp.log(Log.WARN, TAG, "[BAIDU_GUIDE] [" + proc + "] hook bus dispatch failed: " + t);
            failedHooks.add("公交引导(ExtBusGuideInfoManager)");
        }
    }

    private static void hookInnerClientDispatches(ClassLoader cl, Class<?> subscribeTypeClass,
                                                  Method toJson, String proc, XposedModule xp,
                                                  List<String> failedHooks) {
        if (toJson != null) {
            hookWalkUpdate(toJson, cl, proc, xp, failedHooks);
            hookSimpleUpdate("Y", CLS_CAR_GUIDE_INFO, "inner_car", SCENE_CAR, toJson, cl, proc, xp, failedHooks);
            hookSimpleUpdate("Z", CLS_CAR_TRAFFIC_INFO, "inner_car_traffic", SCENE_CAR_TRAFFIC, toJson, cl, proc, xp, failedHooks);
        }
        hookCruiseDispatch(cl, proc, xp);
        if (subscribeTypeClass != null) {
            hookSendEnd(subscribeTypeClass, cl, proc, xp, failedHooks);
        }
    }

    private static void hookWalkUpdate(Method toJson, ClassLoader cl,
                                       String proc, XposedModule xp,
                                       List<String> failedHooks) {
        try {
            final Class<?> argClass = Class.forName(CLS_WALK_GUIDE_INFO, false, cl);
            final Method m = resolveMethod(cl, CLS_INNER_CLIENT, "b0", "inner_walk", argClass);
            if (m == null) {
                failedHooks.add("步行/骑行导航(inner_walk)");
                return;
            }
            xp.hook(m).intercept(chain -> {
                try {
                    sWalkNavActive = true;
                    if (!sWalkTrafficLightEnabled) {
                        enableWalkTrafficLightOutData(cl, xp);
                    }
                    final Object info = chain.getArg(0);
                    if (info != null) {
                        final String json = serializeJson(toJson, info);
                        if (json != null && !json.isEmpty()) {
                            sendToOHealth(SCENE_WALK, 0, json, proc, xp);
                        }
                    }
                    // 兜底主动拉取一次步行/骑行红绿灯数据，避免部分机型引擎未主动回调 onTrafficLightUpdate
                    pollWalkTrafficLightIfReady(cl, proc, xp);
                } catch (Throwable t) {
                    xp.log(Log.WARN, TAG, "[BAIDU_GUIDE] walk dispatch error: " + t);
                }
                return chain.proceed();
            });
            xp.log(Log.INFO, TAG, "[BAIDU_GUIDE] [" + proc + "] hooked "
                    + m.getDeclaringClass().getSimpleName() + "#" + m.getName() + " -> walk");
        } catch (Throwable t) {
            xp.log(Log.WARN, TAG, "[BAIDU_GUIDE] [" + proc + "] hook walk failed: " + t);
            failedHooks.add("步行/骑行导航(inner_walk)");
        }
    }

    /**
     * 步行/骑行红绿灯读秒：
     * 1) 直接 Hook 不混淆的原生 JNI 入口 {@code JNIGuidanceControl}：
     *    - {@code prepareRouteGuide(long)} / {@code startRouteGuide(long)}：导航引擎启动前/后立即调用
     *      {@code setEnableTrafficLightOutData(handle, true)} 并缓存原生句柄；
     *    - {@code setEnableTrafficLightOutData(long, boolean)}：阻止 {@code Lor/b} 在未连百度蓝牙手表时
     *      把它改回 {@code false}（不再受 {@code sWalkNavActive} 竞态或跨进程影响）；
     *    - {@code getTrafficLightOutData(long)}：实时捕获引擎返回的红绿灯 JSON 并广播给 OPPO 健康；
     *    - {@code stopRouteGuide(long)}：导航停止时清理句柄与状态；
     * 2) 同时兼容保留 {@code WNaviGuidance} ({@code jr2.a#x0}/{@code a0}) 与
     *    {@code SwitchBikeUiController}/{@code SwitchWalkUiController}/{@code WalkBluetoothManager#initNaviData}
     *    的拦截与兜底拉取。
     */
    private static void hookWalkBikeTrafficLight(ClassLoader cl, String proc, XposedModule xp) {
        hookJniWalkTrafficLight(cl, proc, xp);

        final Method getM = resolveMethod(cl, CLS_WALK_GUIDANCE, "a0", "walk_get_traffic");
        final Method setM = resolveMethod(cl, CLS_WALK_GUIDANCE, "x0", "walk_set_traffic", boolean.class);
        sWalkGetTrafficMethod = getM;
        sWalkSetTrafficMethod = setM;

        if (setM != null) {
            try {
                xp.hook(setM).intercept(chain -> {
                    final Object arg0 = chain.getArg(0);
                    if (Boolean.FALSE.equals(arg0)) {
                        return chain.proceed(new Object[]{true});
                    }
                    return chain.proceed();
                });
                xp.log(Log.INFO, TAG, "[BAIDU_GUIDE] [" + proc + "] hooked "
                        + setM.getDeclaringClass().getSimpleName() + "#" + setM.getName()
                        + "(boolean) -> always true");
            } catch (Throwable t) {
                xp.log(Log.WARN, TAG, "[BAIDU_GUIDE] hook setEnableTrafficLightOutData failed: " + t);
            }
        }

        if (getM != null) {
            try {
                xp.hook(getM).intercept(chain -> {
                    final Object ret = chain.proceed();
                    try {
                        if (ret instanceof String) {
                            dispatchWalkTrafficJson((String) ret, proc, xp);
                        }
                    } catch (Throwable t) {
                        xp.log(Log.WARN, TAG, "[BAIDU_GUIDE] walk traffic dispatch error: " + t);
                    }
                    return ret;
                });
                xp.log(Log.INFO, TAG, "[BAIDU_GUIDE] [" + proc + "] hooked "
                        + getM.getDeclaringClass().getSimpleName() + "#" + getM.getName()
                        + "() (WNaviGuidance.getTrafficLightOutData)");
            } catch (Throwable t) {
                xp.log(Log.WARN, TAG, "[BAIDU_GUIDE] hook getTrafficLightOutData failed: " + t);
            }
        }

        hookInitNaviData(cl, CLS_SWITCH_BIKE_UI, proc, xp);
        hookInitNaviData(cl, CLS_SWITCH_WALK_UI, proc, xp);
        hookInitNaviData(cl, CLS_WALK_BT_MANAGER, proc, xp);
    }

    private static void hookJniWalkTrafficLight(ClassLoader cl, String proc, XposedModule xp) {
        try {
            final Class<?> jniCls = findClassOrNull(CLS_JNI_GUIDANCE_CONTROL, cl);
            if (jniCls == null) {
                return;
            }
            final Method jniSet = jniCls.getDeclaredMethod(
                    "setEnableTrafficLightOutData", long.class, boolean.class);
            jniSet.setAccessible(true);
            sJniSetTrafficMethod = jniSet;

            final Method jniGet = jniCls.getDeclaredMethod("getTrafficLightOutData", long.class);
            jniGet.setAccessible(true);
            sJniGetTrafficMethod = jniGet;

            try {
                final Method jniGetUpd = jniCls.getDeclaredMethod(
                        "getTrafficLightOutDataUpdateContent", long.class);
                jniGetUpd.setAccessible(true);
                sJniGetTrafficUpdateMethod = jniGetUpd;
            } catch (Throwable ignored) {
            }

            xp.hook(jniSet).intercept(chain -> {
                final Object self = chain.getThisObject();
                final Object hObj = chain.getArg(0);
                final Object enObj = chain.getArg(1);
                if (self != null && hObj instanceof Long && (Long) hObj != 0L) {
                    sJniGuidanceInstance = self;
                    sJniGuidanceHandle = (Long) hObj;
                }
                if (Boolean.FALSE.equals(enObj)) {
                    return chain.proceed(new Object[]{hObj, true});
                }
                return chain.proceed();
            });

            xp.hook(jniGet).intercept(chain -> {
                final Object self = chain.getThisObject();
                final Object hObj = chain.getArg(0);
                if (self != null && hObj instanceof Long && (Long) hObj != 0L) {
                    sJniGuidanceInstance = self;
                    sJniGuidanceHandle = (Long) hObj;
                }
                final Object ret = chain.proceed();
                if (ret instanceof String) {
                    dispatchWalkTrafficJson((String) ret, proc, xp);
                }
                return ret;
            });

            for (String startName : new String[]{"prepareRouteGuide", "startRouteGuide"}) {
                try {
                    final Method startM = jniCls.getDeclaredMethod(startName, long.class);
                    startM.setAccessible(true);
                    xp.hook(startM).intercept(chain -> {
                        final Object self = chain.getThisObject();
                        final Object hObj = chain.getArg(0);
                        if (self != null && hObj instanceof Long && (Long) hObj != 0L) {
                            final long handle = (Long) hObj;
                            sJniGuidanceInstance = self;
                            sJniGuidanceHandle = handle;
                            sWalkNavActive = true;
                            try {
                                jniSet.invoke(self, handle, true);
                                sWalkTrafficLightEnabled = true;
                            } catch (Throwable ignored) {
                            }
                        }
                        final Object ret = chain.proceed();
                        if (self != null && hObj instanceof Long && (Long) hObj != 0L) {
                            try {
                                jniSet.invoke(self, (Long) hObj, true);
                                sWalkTrafficLightEnabled = true;
                            } catch (Throwable ignored) {
                            }
                        }
                        return ret;
                    });
                } catch (Throwable ignored) {
                }
            }

            try {
                final Method stopM = jniCls.getDeclaredMethod("stopRouteGuide", long.class);
                stopM.setAccessible(true);
                xp.hook(stopM).intercept(chain -> {
                    sWalkNavActive = false;
                    sWalkTrafficLightEnabled = false;
                    sJniGuidanceHandle = 0L;
                    sLastWalkTrafficJson = "";
                    return chain.proceed();
                });
            } catch (Throwable ignored) {
            }

            xp.log(Log.INFO, TAG, "[BAIDU_GUIDE] [" + proc
                    + "] hooked JNIGuidanceControl traffic light methods");
        } catch (Throwable t) {
            xp.log(Log.WARN, TAG, "[BAIDU_GUIDE] hook JNIGuidanceControl failed: " + t);
        }
    }

    private static void hookInitNaviData(ClassLoader cl, String clsName,
                                         String proc, XposedModule xp) {
        try {
            final Class<?> c = findClassOrNull(clsName, cl);
            if (c == null) {
                return;
            }
            final Method m = c.getDeclaredMethod("initNaviData");
            m.setAccessible(true);
            xp.hook(m).intercept(chain -> {
                sWalkNavActive = true;
                final Object ret = chain.proceed();
                enableWalkTrafficLightOutData(cl, xp);
                return ret;
            });
            xp.log(Log.INFO, TAG, "[BAIDU_GUIDE] [" + proc + "] hooked "
                    + c.getSimpleName() + "#initNaviData() -> enable traffic light");
        } catch (Throwable ignored) {
        }
    }

    private static void dispatchWalkTrafficJson(String raw, String proc, XposedModule xp) {
        if (raw == null) {
            return;
        }
        final String json = raw.trim();
        if (json.isEmpty() || "{}".equals(json) || json.equals(sLastWalkTrafficJson)) {
            return;
        }
        sLastWalkTrafficJson = json;
        xp.log(Log.INFO, TAG, "[BAIDU_GUIDE] [" + proc + "] walk_traffic raw="
                + (json.length() > 160 ? json.substring(0, 160) : json));
        sendToOHealth(SCENE_WALK_TRAFFIC, 0, json, proc, xp);
    }

    private static void enableWalkTrafficLightOutData(ClassLoader cl, XposedModule xp) {
        try {
            final Object jni = sJniGuidanceInstance;
            final long handle = sJniGuidanceHandle;
            final Method jniSet = sJniSetTrafficMethod;
            if (jni != null && handle != 0L && jniSet != null) {
                jniSet.invoke(jni, handle, true);
                sWalkTrafficLightEnabled = true;
                xp.log(Log.INFO, TAG, "[BAIDU_GUIDE] enabled JNIGuidanceControl.setEnableTrafficLightOutData(true)");
            }
            final Object guidance = getWalkGuidanceInstance(cl);
            final Method x0 = sWalkSetTrafficMethod;
            if (guidance != null && x0 != null) {
                x0.invoke(guidance, true);
                sWalkTrafficLightEnabled = true;
                xp.log(Log.INFO, TAG, "[BAIDU_GUIDE] enabled WNaviGuidance.setEnableTrafficLightOutData(true)");
            }
        } catch (Throwable t) {
            xp.log(Log.WARN, TAG, "[BAIDU_GUIDE] enableWalkTrafficLightOutData failed: " + t);
        }
    }

    private static void pollWalkTrafficLightIfReady(ClassLoader cl, String proc, XposedModule xp) {
        try {
            final Object jni = sJniGuidanceInstance;
            final long handle = sJniGuidanceHandle;
            if (jni != null && handle != 0L) {
                if (sJniGetTrafficMethod != null) {
                    final Object ret = sJniGetTrafficMethod.invoke(jni, handle);
                    if (ret instanceof String) {
                        dispatchWalkTrafficJson((String) ret, proc, xp);
                    }
                }
                if (sJniGetTrafficUpdateMethod != null) {
                    final Object upd = sJniGetTrafficUpdateMethod.invoke(jni, handle);
                    if (upd instanceof String) {
                        dispatchWalkTrafficJson((String) upd, proc, xp);
                    }
                }
                return;
            }
            final Method a0 = sWalkGetTrafficMethod;
            if (a0 == null) {
                return;
            }
            final Object guidance = getWalkGuidanceInstance(cl);
            if (guidance == null) {
                return;
            }
            final Object ret = a0.invoke(guidance);
            if (ret instanceof String) {
                dispatchWalkTrafficJson((String) ret, proc, xp);
            }
        } catch (Throwable ignored) {
        }
    }

    private static Object getWalkGuidanceInstance(ClassLoader cl) {
        try {
            final Class<?> navCls = Class.forName(CLS_WALK_NAVIGATOR, false, cl);
            final Object nav = navCls.getMethod("getInstance").invoke(null);
            return nav != null ? navCls.getMethod("getNaviGuidance").invoke(nav) : null;
        } catch (Throwable ignored) {
            return null;
        }
    }

    private static void hookExtGuideServiceDestroy(ClassLoader cl, String proc, XposedModule xp) {
        try {
            final Class<?> svcCls = Class.forName(CLS_EXT_GUIDE_SERVICE, false, cl);
            final Method onDestroy = svcCls.getDeclaredMethod("onDestroy");
            onDestroy.setAccessible(true);
            xp.hook(onDestroy).intercept(chain -> {
                try {
                    sWalkNavActive = false;
                    sWalkTrafficLightEnabled = false;
                    sLastWalkTrafficJson = "";
                    sendToOHealth(SCENE_END, 0, END_ALL, proc, xp);
                } catch (Throwable ignored) {
                }
                return chain.proceed();
            });
            xp.log(Log.INFO, TAG, "[BAIDU_GUIDE] [" + proc + "] hooked ExtGuideService#onDestroy()");
        } catch (Throwable ignored) {
        }
    }

    private static void hookSimpleUpdate(String methodName, String argClassName, String dexKitKey,
                                         String scene, Method toJson, ClassLoader cl,
                                         String proc, XposedModule xp, List<String> failedHooks) {
        try {
            final Class<?> argClass = Class.forName(argClassName, false, cl);
            final Method m = resolveMethod(cl, CLS_INNER_CLIENT, methodName, dexKitKey, argClass);
            if (m == null) {
                failedHooks.add(scene + "(" + dexKitKey + ")");
                return;
            }
            xp.hook(m).intercept(chain -> {
                try {
                    final Object info = chain.getArg(0);
                    if (info != null) {
                        final String json = serializeJson(toJson, info);
                        if (json != null && !json.isEmpty()) {
                            sendToOHealth(scene, 0, json, proc, xp);
                        }
                    }
                } catch (Throwable t) {
                    xp.log(Log.WARN, TAG, "[BAIDU_GUIDE] " + scene + " dispatch error: " + t);
                }
                return chain.proceed();
            });
            xp.log(Log.INFO, TAG, "[BAIDU_GUIDE] [" + proc + "] hooked "
                    + m.getDeclaringClass().getSimpleName() + "#" + m.getName() + " -> " + scene);
        } catch (Throwable t) {
            xp.log(Log.WARN, TAG, "[BAIDU_GUIDE] [" + proc + "] hook " + scene + " failed: " + t);
            failedHooks.add(scene + "(" + dexKitKey + ")");
        }
    }

    private static void hookCruiseDispatch(ClassLoader cl, String proc, XposedModule xp) {
        try {
            final Class<?> infoClass = Class.forName(CLS_CRUISE_LIGHT_INFO, false, cl);
            final Method a0 = resolveMethod(cl, CLS_INNER_CLIENT, "a0", "inner_cruise", infoClass);
            final Method toCruiseJson = resolveMethod(cl, CLS_CRUISE_HELPER, "c", "cruise_to_json", infoClass);
            if (a0 == null || toCruiseJson == null) {
                return;
            }
            xp.hook(a0).intercept(chain -> {
                try {
                    final Object info = chain.getArg(0);
                    if (info == null) {
                        sendToOHealth(SCENE_END, 0, SUBSCRIBE_CRUISE, proc, xp);
                    } else {
                        final Object jObj = toCruiseJson.invoke(null, info);
                        final String json = (jObj instanceof String) ? (String) jObj : null;
                        if (json == null || json.isEmpty() || "{}".equals(json)) {
                            sendToOHealth(SCENE_END, 0, SUBSCRIBE_CRUISE, proc, xp);
                        } else {
                            sendToOHealth(SCENE_CRUISE, 0, json, proc, xp);
                        }
                    }
                } catch (Throwable t) {
                    xp.log(Log.WARN, TAG, "[BAIDU_GUIDE] cruise dispatch error: " + t);
                }
                return chain.proceed();
            });
            xp.log(Log.INFO, TAG, "[BAIDU_GUIDE] [" + proc + "] hooked "
                    + a0.getDeclaringClass().getSimpleName() + "#" + a0.getName() + " -> cruise");
        } catch (Throwable t) {
            xp.log(Log.WARN, TAG, "[BAIDU_GUIDE] [" + proc + "] hook cruise failed: " + t);
        }
    }

    private static void hookSendEnd(Class<?> subscribeTypeClass, ClassLoader cl,
                                    String proc, XposedModule xp, List<String> failedHooks) {
        final Method sendEnd = resolveMethod(cl, CLS_INNER_CLIENT, "O", "inner_send_end",
                subscribeTypeClass, String.class);
        if (sendEnd == null) {
            failedHooks.add("导航结束(inner_send_end)");
            return;
        }
        try {
            xp.hook(sendEnd).intercept(chain -> {
                try {
                    final Object subType = chain.getArg(0);
                    final String val = subType != null ? readFieldString(subType, "mValue") : null;
                    if (val != null && ALLOWED_SUBSCRIBES.contains(val)) {
                        if (SUBSCRIBE_WALK.equals(val)) {
                            sWalkNavActive = false;
                            sWalkTrafficLightEnabled = false;
                            sLastWalkTrafficJson = "";
                        }
                        sendToOHealth(SCENE_END, 0, val, proc, xp);
                    }
                } catch (Throwable t) {
                    xp.log(Log.WARN, TAG, "[BAIDU_GUIDE] sendEnd dispatch error: " + t);
                }
                return chain.proceed();
            });
            xp.log(Log.INFO, TAG, "[BAIDU_GUIDE] [" + proc + "] hooked "
                    + sendEnd.getDeclaringClass().getSimpleName() + "#" + sendEnd.getName());
        } catch (Throwable t) {
            xp.log(Log.WARN, TAG, "[BAIDU_GUIDE] [" + proc + "] hook sendEnd failed: " + t);
            failedHooks.add("导航结束(inner_send_end)");
        }
    }

    private static String serializeJson(Method toJson, Object obj) throws Exception {
        final Object jObj = toJson.invoke(null, obj);
        if (!(jObj instanceof String)) {
            return null;
        }
        final String json = (String) jObj;
        if (json.length() > MAX_JSON_LEN) {
            return null;
        }
        return json;
    }

    private static void sendToOHealth(String scene, int type, String payload,
                                      String proc, XposedModule xp) {
        final Context ctx = resolveContext();
        if (ctx == null) {
            return;
        }
        final Intent intent = new Intent(ACTION_BUS_GUIDE_INFO);
        intent.setPackage(OHEALTH_PKG);
        intent.putExtra(EXTRA_SCENE, scene);
        intent.putExtra(EXTRA_TYPE, type);
        intent.putExtra(EXTRA_JSON, payload);
        intent.putExtra(EXTRA_TIMESTAMP, System.currentTimeMillis());
        ctx.sendBroadcast(intent);
        xp.log(Log.INFO, TAG, "[BAIDU_GUIDE] [" + proc + "] sent scene=" + scene
                + ", type=" + type + ", len=" + (payload == null ? 0 : payload.length()));
    }

    private static Context resolveContext() {
        if (sAppContext != null) {
            return sAppContext;
        }
        try {
            final Class<?> at = Class.forName("android.app.ActivityThread");
            final Object app = at.getMethod("currentApplication").invoke(null);
            if (app instanceof Context) {
                sAppContext = ((Context) app).getApplicationContext();
                return sAppContext != null ? sAppContext : (Context) app;
            }
        } catch (Throwable ignored) {
        }
        return null;
    }

    private static Class<?> findClassOrNull(String name, ClassLoader cl) {
        try {
            return Class.forName(name, false, cl);
        } catch (Throwable ignored) {
            return null;
        }
    }

    private static String readFieldString(Object obj, String fieldName) {
        try {
            final Field f = obj.getClass().getDeclaredField(fieldName);
            f.setAccessible(true);
            final Object v = f.get(obj);
            return v instanceof String ? (String) v : null;
        } catch (Throwable ignored) {
            return null;
        }
    }

    private static String currentProcessName() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
            final String p = Application.getProcessName();
            if (p != null) {
                return p;
            }
        }
        return BAIDU_MAP_PKG;
    }
}

package io.github.endlessworld.ohealthfluid;

import android.app.Application;
import android.content.Context;
import android.content.Intent;
import android.os.Build;
import android.util.Log;

import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.util.Arrays;
import java.util.HashSet;
import java.util.Set;
import java.util.concurrent.atomic.AtomicBoolean;

import io.github.libxposed.api.XposedModule;
import io.github.libxposed.api.XposedModuleInterface.PackageReadyParam;

/**
 * 百度地图（{@code com.baidu.BaiduMap} 22.2.20）全场景（除打车外）实时引导 Hook（libxposed API 102）。
 *
 * <p>同时作用于主进程 {@code com.baidu.BaiduMap} 与独立服务进程
 * {@code com.baidu.BaiduMap:ExtGuideProcess}：
 * <ol>
 *   <li>解锁云控开关：{@code w0#d/e/f/g()} → {@code true}（分别对应巡航红绿灯、公交/地铁、
 *       驾车、步行/骑行；保留打车 {@code w0#h()} 不动）；</li>
 *   <li>解锁客户端白名单：{@code w0#c(...)} 与 {@code ExtGuideClientManager#r(...)} 对
 *       {@code busGuideInfo / walkGuideInfo / carGuideInfo / cruiseTrafficLightInfo} 返回 {@code true}；</li>
 *   <li>拦截结构化数据出口并定向广播给 {@code com.heytap.health}（由 {@link BaiduTransitBridge} 消费并推手表流体云）：
 *       <ul>
 *         <li>公交/地铁：{@code ExtBusGuideInfoManager#e0(ExtBusGuideInfo)}</li>
 *         <li>步行/骑行：{@code v0#b0(ExtGuideInfo)}</li>
 *         <li>驾车导航：{@code v0#Y(ExtCarGuideInfo)} + {@code v0#Z(ExtCarTrafficInfo)}</li>
 *         <li>巡航红绿灯：{@code v0#a0(ExtCruiseTrafficLightInfo)}</li>
 *         <li>导航结束：{@code v0#O(SubscribeType, String)}</li>
 *       </ul>
 *   </li>
 * </ol>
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

    /** Intent 单次广播 JSON 安全上限（避免大 Base64 触发 Binder TransactionTooLargeException）。 */
    private static final int MAX_JSON_LEN = 380_000;

    private static final AtomicBoolean INSTALLED = new AtomicBoolean(false);
    private static volatile Context sAppContext;

    private BaiduTransitHook() {
    }

    static void install(PackageReadyParam param, XposedModule xp) {
        final String proc = currentProcessName();
        xp.log(Log.INFO, TAG, "[BAIDU_GUIDE] Loaded package=" + param.getPackageName()
                + ", process=" + proc);

        // 兜底捕获 Application Context（并处理部分类在 Application.attach 后才加载的情况）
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

    private static boolean tryInstallHooks(ClassLoader cl, String proc, XposedModule xp) {
        final Class<?> w0Class = findClassOrNull(CLS_MATERIAL_MANAGER, cl);
        if (w0Class == null) {
            return false;
        }
        if (!INSTALLED.compareAndSet(false, true)) {
            return true;
        }

        // 1. 解锁全部非打车云控开关：
        //    d()=cruiseTrafficLight, e()=bus, f()=car, g()=walk/bike（h()=rentCar 不解锁）
        for (String toggleMethod : new String[]{"d", "e", "f", "g"}) {
            hookCloudToggle(w0Class, toggleMethod, proc, xp);
        }

        // 2. 解锁白名单：w0#c(...) 与 ExtGuideClientManager#r(...)
        final Class<?> subscribeTypeClass = findClassOrNull(CLS_SUBSCRIBE_TYPE, cl);
        if (subscribeTypeClass != null) {
            hookWhitelist(cl, w0Class, subscribeTypeClass, proc, xp);
        }

        // 3. 拦截各场景结构化数据出口并定向广播给 OPPO 健康
        final Method toJson = findToJsonMethod(cl, xp);
        hookBusGuideDispatch(cl, toJson, proc, xp);
        hookInnerClientDispatches(cl, subscribeTypeClass, toJson, proc, xp);
        hookWalkBikeTrafficLight(cl, proc, xp);
        hookExtGuideServiceDestroy(cl, proc, xp);

        xp.log(Log.INFO, TAG, "[BAIDU_GUIDE] All non-taxi hooks installed in process=" + proc);
        return true;
    }

    private static void hookCloudToggle(Class<?> w0Class, String methodName,
                                        String proc, XposedModule xp) {
        try {
            final Method m = w0Class.getDeclaredMethod(methodName);
            m.setAccessible(true);
            xp.hook(m).intercept(chain -> true);
            xp.log(Log.INFO, TAG, "[BAIDU_GUIDE] [" + proc + "] hooked w0#" + methodName + "() -> true");
        } catch (Throwable t) {
            xp.log(Log.WARN, TAG, "[BAIDU_GUIDE] [" + proc + "] hook w0#" + methodName + "() failed: " + t);
        }
    }

    private static void hookWhitelist(ClassLoader cl, Class<?> w0Class,
                                      Class<?> subscribeTypeClass, String proc, XposedModule xp) {
        hookAllowSubscribes(w0Class, "c", subscribeTypeClass, proc, xp);
        final Class<?> clientMgr = findClassOrNull(CLS_CLIENT_MANAGER, cl);
        if (clientMgr != null) {
            hookAllowSubscribes(clientMgr, "r", subscribeTypeClass, proc, xp);
        }
    }

    private static void hookAllowSubscribes(Class<?> targetCls, String methodName,
                                            Class<?> subscribeTypeClass, String proc,
                                            XposedModule xp) {
        try {
            final Method m = targetCls.getDeclaredMethod(
                    methodName, String.class, String.class, String.class, subscribeTypeClass);
            m.setAccessible(true);
            xp.hook(m).intercept(chain -> {
                final Object subType = chain.getArg(3);
                final String val = subType != null ? readFieldString(subType, "mValue") : null;
                if (val != null && ALLOWED_SUBSCRIBES.contains(val)) {
                    return true;
                }
                return chain.proceed();
            });
            xp.log(Log.INFO, TAG, "[BAIDU_GUIDE] [" + proc + "] hooked "
                    + targetCls.getSimpleName() + "#" + methodName + "(...)");
        } catch (Throwable t) {
            xp.log(Log.WARN, TAG, "[BAIDU_GUIDE] [" + proc + "] hook "
                    + targetCls.getSimpleName() + "#" + methodName + " failed: " + t);
        }
    }

    private static Method findToJsonMethod(ClassLoader cl, XposedModule xp) {
        try {
            final Class<?> utilsClass = Class.forName(CLS_GUIDE_INFO_UTILS, false, cl);
            final Method toJson = utilsClass.getDeclaredMethod("i", Object.class);
            toJson.setAccessible(true);
            return toJson;
        } catch (Throwable t) {
            xp.log(Log.WARN, TAG, "[BAIDU_GUIDE] find ExtGuideInfoUtils#i(Object) failed: " + t);
            return null;
        }
    }

    private static void hookBusGuideDispatch(ClassLoader cl, Method toJson,
                                             String proc, XposedModule xp) {
        if (toJson == null) {
            return;
        }
        try {
            final Class<?> managerClass = Class.forName(CLS_BUS_GUIDE_MANAGER, false, cl);
            final Class<?> infoClass = Class.forName(CLS_BUS_GUIDE_INFO, false, cl);

            final Method e0 = managerClass.getDeclaredMethod("e0", infoClass);
            final Method getType = infoClass.getDeclaredMethod("i");
            e0.setAccessible(true);
            getType.setAccessible(true);

            xp.hook(e0).intercept(chain -> {
                try {
                    final Object info = chain.getArg(0);
                    if (info != null) {
                        final Object tObj = getType.invoke(info);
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
                    + "] hooked ExtBusGuideInfoManager#e0(ExtBusGuideInfo)");
        } catch (Throwable t) {
            xp.log(Log.WARN, TAG, "[BAIDU_GUIDE] [" + proc
                    + "] hook ExtBusGuideInfoManager#e0 failed: " + t);
        }
    }

    private static void hookInnerClientDispatches(ClassLoader cl, Class<?> subscribeTypeClass,
                                                  Method toJson, String proc, XposedModule xp) {
        final Class<?> v0Class = findClassOrNull(CLS_INNER_CLIENT, cl);
        if (v0Class == null) {
            xp.log(Log.WARN, TAG, "[BAIDU_GUIDE] [" + proc + "] v0 (ExtGuideInnerClient) not found");
            return;
        }

        // 步行 / 骑行：v0#b0(ExtGuideInfo)
        if (toJson != null) {
            hookWalkUpdate(v0Class, toJson, cl, proc, xp);
            // 驾车导航：v0#Y(ExtCarGuideInfo)
            hookSimpleUpdate(v0Class, "Y", CLS_CAR_GUIDE_INFO, SCENE_CAR, toJson, cl, proc, xp);
            // 驾车红绿灯：v0#Z(ExtCarTrafficInfo)
            hookSimpleUpdate(v0Class, "Z", CLS_CAR_TRAFFIC_INFO, SCENE_CAR_TRAFFIC, toJson, cl, proc, xp);
        }

        // 巡航红绿灯：v0#a0(ExtCruiseTrafficLightInfo)（使用 p0#c 序列化，null 表示结束）
        hookCruiseDispatch(v0Class, cl, proc, xp);

        // 统一导航结束出口：v0#O(SubscribeType, String)
        if (subscribeTypeClass != null) {
            hookSendEnd(v0Class, subscribeTypeClass, proc, xp);
        }
    }

    private static volatile boolean sWalkTrafficLightEnabled = false;

    private static void hookWalkUpdate(Class<?> v0Class, Method toJson, ClassLoader cl,
                                       String proc, XposedModule xp) {
        try {
            final Class<?> argClass = Class.forName(CLS_WALK_GUIDE_INFO, false, cl);
            final Method m = v0Class.getDeclaredMethod("b0", argClass);
            m.setAccessible(true);
            xp.hook(m).intercept(chain -> {
                try {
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
                } catch (Throwable t) {
                    xp.log(Log.WARN, TAG, "[BAIDU_GUIDE] walk dispatch error: " + t);
                }
                return chain.proceed();
            });
            xp.log(Log.INFO, TAG, "[BAIDU_GUIDE] [" + proc + "] hooked v0#b0(ExtGuideInfo) -> walk");
        } catch (Throwable t) {
            xp.log(Log.WARN, TAG, "[BAIDU_GUIDE] [" + proc + "] hook v0#b0 failed: " + t);
        }
    }

    /**
     * 步行/骑行红绿灯读秒：
     * 1) 在导航启动后开启引擎开关 {@code WNaviGuidance(jr2.a)#x0(true)}；
     * 2) 拦截 {@code jr2.a#a0()}（{@code getTrafficLightOutData()}），将引擎返回的红绿灯 JSON
     *    （含 {@code countDown / lightStatus / lightType / showType / dist}）定向广播给 OPPO 健康。
     */
    private static void hookWalkBikeTrafficLight(ClassLoader cl, String proc, XposedModule xp) {
        try {
            final Class<?> guidanceCls = Class.forName(CLS_WALK_GUIDANCE, false, cl);
            final Method a0 = guidanceCls.getDeclaredMethod("a0");
            a0.setAccessible(true);
            xp.hook(a0).intercept(chain -> {
                final Object ret = chain.proceed();
                try {
                    if (ret instanceof String) {
                        final String json = ((String) ret).trim();
                        if (!json.isEmpty() && !"{}".equals(json)) {
                            sendToOHealth(SCENE_WALK_TRAFFIC, 0, json, proc, xp);
                        }
                    }
                } catch (Throwable t) {
                    xp.log(Log.WARN, TAG, "[BAIDU_GUIDE] walk traffic dispatch error: " + t);
                }
                return ret;
            });
            xp.log(Log.INFO, TAG, "[BAIDU_GUIDE] [" + proc
                    + "] hooked jr2.a#a0() (WNaviGuidance.getTrafficLightOutData)");
        } catch (Throwable t) {
            xp.log(Log.WARN, TAG, "[BAIDU_GUIDE] [" + proc + "] hook jr2.a#a0() failed: " + t);
        }
    }

    private static void enableWalkTrafficLightOutData(ClassLoader cl, XposedModule xp) {
        try {
            final Class<?> navCls = Class.forName(CLS_WALK_NAVIGATOR, false, cl);
            final Object nav = navCls.getMethod("getInstance").invoke(null);
            if (nav == null) {
                return;
            }
            final Object guidance = navCls.getMethod("getNaviGuidance").invoke(nav);
            if (guidance == null) {
                return;
            }
            final Method x0 = guidance.getClass().getDeclaredMethod("x0", boolean.class);
            x0.setAccessible(true);
            x0.invoke(guidance, true);
            sWalkTrafficLightEnabled = true;
            xp.log(Log.INFO, TAG, "[BAIDU_GUIDE] enabled WNaviGuidance.setEnableTrafficLightOutData(true)");
        } catch (Throwable t) {
            xp.log(Log.WARN, TAG, "[BAIDU_GUIDE] enableWalkTrafficLightOutData failed: " + t);
        }
    }

    private static void hookExtGuideServiceDestroy(ClassLoader cl, String proc, XposedModule xp) {
        try {
            final Class<?> svcCls = Class.forName(CLS_EXT_GUIDE_SERVICE, false, cl);
            final Method onDestroy = svcCls.getDeclaredMethod("onDestroy");
            onDestroy.setAccessible(true);
            xp.hook(onDestroy).intercept(chain -> {
                try {
                    sWalkTrafficLightEnabled = false;
                    sendToOHealth(SCENE_END, 0, END_ALL, proc, xp);
                } catch (Throwable ignored) {
                }
                return chain.proceed();
            });
            xp.log(Log.INFO, TAG, "[BAIDU_GUIDE] [" + proc + "] hooked ExtGuideService#onDestroy()");
        } catch (Throwable t) {
            xp.log(Log.INFO, TAG, "[BAIDU_GUIDE] [" + proc + "] skip ExtGuideService#onDestroy: "
                    + t.getClass().getSimpleName());
        }
    }

    private static void hookSimpleUpdate(Class<?> v0Class, String methodName, String argClassName,
                                         String scene, Method toJson, ClassLoader cl,
                                         String proc, XposedModule xp) {
        try {
            final Class<?> argClass = Class.forName(argClassName, false, cl);
            final Method m = v0Class.getDeclaredMethod(methodName, argClass);
            m.setAccessible(true);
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
            xp.log(Log.INFO, TAG, "[BAIDU_GUIDE] [" + proc + "] hooked v0#" + methodName
                    + "(" + argClass.getSimpleName() + ") -> " + scene);
        } catch (Throwable t) {
            xp.log(Log.WARN, TAG, "[BAIDU_GUIDE] [" + proc + "] hook v0#" + methodName
                    + " failed: " + t);
        }
    }

    private static void hookCruiseDispatch(Class<?> v0Class, ClassLoader cl,
                                           String proc, XposedModule xp) {
        try {
            final Class<?> infoClass = Class.forName(CLS_CRUISE_LIGHT_INFO, false, cl);
            final Class<?> helperClass = Class.forName(CLS_CRUISE_HELPER, false, cl);
            final Method a0 = v0Class.getDeclaredMethod("a0", infoClass);
            final Method toCruiseJson = helperClass.getDeclaredMethod("c", infoClass);
            a0.setAccessible(true);
            toCruiseJson.setAccessible(true);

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
            xp.log(Log.INFO, TAG, "[BAIDU_GUIDE] [" + proc
                    + "] hooked v0#a0(ExtCruiseTrafficLightInfo) -> cruise");
        } catch (Throwable t) {
            xp.log(Log.WARN, TAG, "[BAIDU_GUIDE] [" + proc + "] hook v0#a0 failed: " + t);
        }
    }

    private static void hookSendEnd(Class<?> v0Class, Class<?> subscribeTypeClass,
                                    String proc, XposedModule xp) {
        try {
            final Method sendEnd = v0Class.getDeclaredMethod("O", subscribeTypeClass, String.class);
            sendEnd.setAccessible(true);
            xp.hook(sendEnd).intercept(chain -> {
                try {
                    final Object subType = chain.getArg(0);
                    final String val = subType != null ? readFieldString(subType, "mValue") : null;
                    if (val != null && ALLOWED_SUBSCRIBES.contains(val)) {
                        if (SUBSCRIBE_WALK.equals(val)) {
                            sWalkTrafficLightEnabled = false;
                        }
                        sendToOHealth(SCENE_END, 0, val, proc, xp);
                    }
                } catch (Throwable t) {
                    xp.log(Log.WARN, TAG, "[BAIDU_GUIDE] sendEnd dispatch error: " + t);
                }
                return chain.proceed();
            });
            xp.log(Log.INFO, TAG, "[BAIDU_GUIDE] [" + proc + "] hooked v0#O(SubscribeType, String)");
        } catch (Throwable t) {
            xp.log(Log.WARN, TAG, "[BAIDU_GUIDE] [" + proc + "] hook v0#O failed: " + t);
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

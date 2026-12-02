package io.github.endlessworld.ohealthfluid;

import android.content.Context;
import android.content.SharedPreferences;
import android.content.pm.ApplicationInfo;
import android.content.pm.PackageInfo;
import android.os.Build;
import android.util.Log;

import org.luckypray.dexkit.DexKitBridge;
import org.luckypray.dexkit.query.FindClass;
import org.luckypray.dexkit.query.FindMethod;
import org.luckypray.dexkit.query.matchers.ClassMatcher;
import org.luckypray.dexkit.query.matchers.MethodMatcher;
import org.luckypray.dexkit.result.ClassData;
import org.luckypray.dexkit.result.MethodData;

import java.lang.reflect.Method;
import java.util.HashMap;
import java.util.Map;

/**
 * 基于 DexKit 的动态混淆类/方法定位器（带版本缓存）。
 *
 * <p>策略：
 * <ol>
 *   <li>优先读取按 {@code (pkg, versionCode)} 持久化的 {@link SharedPreferences} 缓存；</li>
 *   <li>仅当缓存未命中（例如目标 App 刚更新了版本、R8 混淆名变化）时才按需加载
 *       {@code libdexkit.so} 扫描 APK，并将新映射写入缓存；</li>
 *   <li>单次版本升级只扫描一次，日常冷启动零额外开销。</li>
 * </ol>
 */
final class DexKitResolver {

    private static final String TAG = "OHealthFluidUnlock";
    private static final String PREF_NAME = "ohealth_fluid_dexkit_cache_v1";

    private static volatile boolean sLibAttempted = false;
    private static volatile boolean sLibLoaded = false;

    private DexKitResolver() {
    }

    static final class TargetMethod {
        final String className;
        final String methodName;

        TargetMethod(String className, String methodName) {
            this.className = className;
            this.methodName = methodName;
        }
    }

    private static boolean ensureLibLoaded() {
        if (sLibAttempted) {
            return sLibLoaded;
        }
        sLibAttempted = true;
        try {
            System.loadLibrary("dexkit");
            sLibLoaded = true;
            Log.i(TAG, "[DEXKIT] libdexkit.so loaded");
        } catch (Throwable t) {
            sLibLoaded = false;
            Log.w(TAG, "[DEXKIT] loadLibrary(dexkit) failed: " + t);
        }
        return sLibLoaded;
    }

    private static long getVersionCode(Context ctx, String pkg) {
        if (ctx == null || pkg == null) {
            return -1L;
        }
        try {
            final PackageInfo pi = ctx.getPackageManager().getPackageInfo(pkg, 0);
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
                return pi.getLongVersionCode();
            }
            return pi.versionCode;
        } catch (Throwable ignored) {
            return -1L;
        }
    }

    private static String getApkPath(Context ctx, String pkg) {
        if (ctx == null || pkg == null) {
            return null;
        }
        try {
            final ApplicationInfo ai = ctx.getPackageManager().getApplicationInfo(pkg, 0);
            return ai != null ? ai.sourceDir : null;
        } catch (Throwable ignored) {
            return null;
        }
    }

    // ------------------------------------------------------------------
    // 百度地图动态解析（com.baidu.BaiduMap）
    // ------------------------------------------------------------------

    static Map<String, TargetMethod> resolveBaiduTargets(Context ctx) {
        final Map<String, TargetMethod> result = new HashMap<>();
        if (ctx == null) {
            return result;
        }
        final String pkg = BaiduTransitHook.BAIDU_MAP_PKG;
        final long ver = getVersionCode(ctx, pkg);
        final SharedPreferences sp = ctx.getSharedPreferences(PREF_NAME, Context.MODE_PRIVATE);
        final String verKey = "ver_" + pkg;
        if (ver > 0 && sp.getLong(verKey, -1L) == ver) {
            loadCachedMap(sp, pkg, result);
            if (!result.isEmpty()) {
                Log.i(TAG, "[DEXKIT] Baidu cache hit (ver=" + ver + ", entries=" + result.size() + ")");
                return result;
            }
        }
        final String apkPath = getApkPath(ctx, pkg);
        if (apkPath == null || !ensureLibLoaded()) {
            return result;
        }

        Log.i(TAG, "[DEXKIT] Scanning Baidu Map APK (ver=" + ver + ") ...");
        try (DexKitBridge bridge = DexKitBridge.create(apkPath)) {
            if (bridge == null) {
                return result;
            }
            putIfFound(result, "toggle_cruise", findMethod(bridge,
                    MethodMatcher.create().paramCount(0).returnType("boolean")
                            .usingStrings("ext_service_toggle_cruisetraffic_info")));
            putIfFound(result, "toggle_bus", findMethod(bridge,
                    MethodMatcher.create().paramCount(0).returnType("boolean")
                            .usingStrings("ext_service_toggle_bus")));
            putIfFound(result, "toggle_car", findMethod(bridge,
                    MethodMatcher.create().paramCount(0).returnType("boolean")
                            .usingStrings("ext_service_toggle_car")));
            putIfFound(result, "toggle_walk", findMethod(bridge,
                    MethodMatcher.create().paramCount(0).returnType("boolean")
                            .usingStrings("ext_service_toggle")));
            putIfFound(result, "material_auth", findMethod(bridge,
                    MethodMatcher.create().paramCount(4).returnType("boolean")
                            .usingStrings("auth str empty", "authMap length:")));
            putIfFound(result, "inner_walk", findMethod(bridge,
                    MethodMatcher.create().paramCount(1)
                            .usingStrings("updateMessage mWalkServer = null, return")));
            putIfFound(result, "inner_car", findMethod(bridge,
                    MethodMatcher.create().paramCount(1)
                            .usingStrings("mCarServer = null, return", "carGuideInfo")));
            putIfFound(result, "inner_car_traffic", findMethod(bridge,
                    MethodMatcher.create().paramCount(1)
                            .usingStrings("carTrafficLight", "mCarServer send msg err:")));
            putIfFound(result, "inner_cruise", findMethod(bridge,
                    MethodMatcher.create().paramCount(1)
                            .usingStrings("cruiseTrafficLightInfo", "mCruiseTrafficLightServer not registered, return")));
            putIfFound(result, "inner_send_end", findMethod(bridge,
                    MethodMatcher.create().paramCount(2)
                            .usingStrings("sendEnd subscribeType:", " endReason:")));
            putIfFound(result, "cruise_to_json", findMethod(bridge,
                    MethodMatcher.create().paramCount(1).returnType("java.lang.String")
                            .usingStrings("countdownTime", "roadName", "deeplink", "lights")));
            putIfFound(result, "utils_to_json", findMethod(bridge,
                    MethodMatcher.create()
                            .declaredClass("com.baidu.baidumaps.desktopwidget.walkinfo.ExtGuideInfoUtils")
                            .paramCount(1).returnType("java.lang.String")
                            .usingStrings("{}", "[]")));
            putIfFound(result, "bus_dispatch", findMethod(bridge,
                    MethodMatcher.create()
                            .declaredClass("com.baidu.baidumaps.desktopwidget.walkinfo.ExtBusGuideInfoManager")
                            .paramTypes("com.baidu.baidumaps.desktopwidget.walkinfo.ExtBusGuideInfo")));

            if (!result.isEmpty() && ver > 0) {
                saveCachedMap(sp, pkg, ver, result);
            }
            Log.i(TAG, "[DEXKIT] Baidu scan done: resolved " + result.size() + " targets");
        } catch (Throwable t) {
            Log.w(TAG, "[DEXKIT] Baidu scan failed: " + t);
        }
        return result;
    }

    // ------------------------------------------------------------------
    // 高德地图动态解析（com.autonavi.minimap）
    // ------------------------------------------------------------------

    static Map<String, TargetMethod> resolveAMapTargets(Context ctx) {
        final Map<String, TargetMethod> result = new HashMap<>();
        if (ctx == null) {
            return result;
        }
        final String pkg = AMapHook.AMAP_PKG;
        final long ver = getVersionCode(ctx, pkg);
        final SharedPreferences sp = ctx.getSharedPreferences(PREF_NAME, Context.MODE_PRIVATE);
        final String verKey = "ver_" + pkg;
        if (ver > 0 && sp.getLong(verKey, -1L) == ver) {
            loadCachedMap(sp, pkg, result);
            if (!result.isEmpty()) {
                Log.i(TAG, "[DEXKIT] AMap cache hit (ver=" + ver + ", entries=" + result.size() + ")");
                return result;
            }
        }
        final String apkPath = getApkPath(ctx, pkg);
        if (apkPath == null || !ensureLibLoaded()) {
            return result;
        }

        Log.i(TAG, "[DEXKIT] Scanning AMap APK (ver=" + ver + ") ...");
        try (DexKitBridge bridge = DexKitBridge.create(apkPath)) {
            if (bridge == null) {
                return result;
            }
            putIfFound(result, "amap_are_activities_enabled", findMethod(bridge,
                    MethodMatcher.create().paramCount(0).returnType("boolean")
                            .usingStrings("oppo", "oneplus", "realme")));
            putIfFound(result, "amap_drive_is_support", findMethod(bridge,
                    MethodMatcher.create().paramCount(2)
                            .usingStrings("Navigation.NotifyDrivingNavigationStatus", "queryFeature")));
            putIfFound(result, "amap_drive_send", findMethod(bridge,
                    MethodMatcher.create().paramCount(2)
                            .usingStrings("OppoDriveLiveViewDevice", "shareIntent", "isLaneInfo")));
            putIfFound(result, "amap_traffic_is_support", findMethod(bridge,
                    MethodMatcher.create().paramCount(2)
                            .usingStrings("TrafficLight client is null", "bg_traffic")));
            putIfFound(result, "amap_traffic_send", findMethod(bridge,
                    MethodMatcher.create().paramCount(2)
                            .usingStrings("Navigation.NotifyCruiseTrafficLightStatus", "send data show card:")));
            putIfFound(result, "amap_foot_is_support", findMethod(bridge,
                    MethodMatcher.create().paramCount(2)
                            .usingStrings("foot_ride_config", "oppo_foot_ride")));
            putIfFound(result, "amap_foot_send", findMethod(bridge,
                    MethodMatcher.create().paramCount(2)
                            .usingStrings("OPPOFootRideSharedStorageDevice", "send() finalData is empty")));
            putIfFound(result, "amap_foot_format", findMethod(bridge,
                    MethodMatcher.create().paramCount(1).returnType("java.lang.String")
                            .usingStrings("fnt_action1.png", "first_desc", "route_remain_dist")));
            putIfFound(result, "amap_aod_is_support", findMethod(bridge,
                    MethodMatcher.create().paramCount(2)
                            .usingStrings("OPPOAodConnectManager", "key_scene_continuation")));
            putIfFound(result, "amap_aod_send_notify", findMethod(bridge,
                    MethodMatcher.create().paramCount(2)
                            .usingStrings("OPPOAodConnectManager", "sendNotify() title:")));
            putIfFound(result, "amap_tpl_is_support", findMethod(bridge,
                    MethodMatcher.create().paramCount(2)
                            .usingStrings("LiveCardOppoIntelligentTemplate", "queryFeature")));
            putIfFound(result, "amap_tpl_send", findMethod(bridge,
                    MethodMatcher.create().paramCount(2)
                            .usingStrings("LiveCardOppoIntelligentTemplate", "IntelligentTemplateSendError")));
            putIfFound(result, "amap_glass_connect", findMethod(bridge,
                    MethodMatcher.create().paramCount(0)
                            .usingStrings("amap_glass", "connect_success")));
            putIfFound(result, "amap_glass_send", findMethod(bridge,
                    MethodMatcher.create()
                            .declaredClass("com.amap.bundle.wearable.connect.glass.AMapGlassIPCDevice")
                            .paramCount(2)));
            putIfFound(result, "amap_xiaomi_ua_send", findMethod(bridge,
                    MethodMatcher.create().paramCount(2)
                            .usingStrings("XiaomiUAConnectedDevice", "miui.focus.pic_forward")));

            if (!result.isEmpty() && ver > 0) {
                saveCachedMap(sp, pkg, ver, result);
            }
            Log.i(TAG, "[DEXKIT] AMap scan done: resolved " + result.size() + " targets");
        } catch (Throwable t) {
            Log.w(TAG, "[DEXKIT] AMap scan failed: " + t);
        }
        return result;
    }

    // ------------------------------------------------------------------
    // OPPO 健康动态解析（com.heytap.health）
    // ------------------------------------------------------------------

    static Map<String, TargetMethod> resolveOHealthTargets(Context ctx) {
        final Map<String, TargetMethod> result = new HashMap<>();
        if (ctx == null) {
            return result;
        }
        final String pkg = BaiduTransitHook.OHEALTH_PKG;
        final long ver = getVersionCode(ctx, pkg);
        final SharedPreferences sp = ctx.getSharedPreferences(PREF_NAME, Context.MODE_PRIVATE);
        final String verKey = "ver_" + pkg;
        if (ver > 0 && sp.getLong(verKey, -1L) == ver) {
            loadCachedMap(sp, pkg, result);
            if (!result.isEmpty()) {
                Log.i(TAG, "[DEXKIT] OHealth cache hit (ver=" + ver + ", entries=" + result.size() + ")");
                return result;
            }
        }
        final String apkPath = getApkPath(ctx, pkg);
        if (apkPath == null || !ensureLibLoaded()) {
            return result;
        }

        Log.i(TAG, "[DEXKIT] Scanning OHealth APK (ver=" + ver + ") ...");
        try (DexKitBridge bridge = DexKitBridge.create(apkPath)) {
            if (bridge == null) {
                return result;
            }
            putIfFound(result, "do_inject", findMethod(bridge,
                    MethodMatcher.create().paramTypes("android.os.Bundle")
                            .usingStrings("NTF_FluidInjector", "inject: fluid_data missing")));
            putIfFound(result, "do_remove", findMethod(bridge,
                    MethodMatcher.create().paramTypes("android.os.Bundle")
                            .usingStrings("NTF_FluidInjector", "remove: card id missing")));
            putIfFound(result, "convert_fluid_new", findMethod(bridge,
                    MethodMatcher.create().paramCount(3)
                            .usingStrings("ALL_STEPS", "KEY_D12_IMAGE", "key_process_transit_node_names")));
            final ClassData cfgCls = findClass(bridge,
                    ClassMatcher.create().usingStrings(
                            "com.baidu.BaiduMap", "com.autonavi.minimap", "com.sdu.didi.psnger"));
            if (cfgCls != null) {
                result.put("config_center_cls", new TargetMethod(cfgCls.getName(), ""));
            }

            if (!result.isEmpty() && ver > 0) {
                saveCachedMap(sp, pkg, ver, result);
            }
            Log.i(TAG, "[DEXKIT] OHealth scan done: resolved " + result.size() + " targets");
        } catch (Throwable t) {
            Log.w(TAG, "[DEXKIT] OHealth scan failed: " + t);
        }
        return result;
    }

    static Method loadMethod(ClassLoader cl, TargetMethod tm, Class<?>... paramTypes) {
        if (tm == null || tm.className == null || tm.methodName == null || tm.methodName.isEmpty()) {
            return null;
        }
        try {
            final Class<?> cls = Class.forName(tm.className, false, cl);
            if (paramTypes != null && paramTypes.length > 0) {
                try {
                    final Method m = cls.getDeclaredMethod(tm.methodName, paramTypes);
                    m.setAccessible(true);
                    return m;
                } catch (NoSuchMethodException ignored) {
                }
            }
            for (Method m : cls.getDeclaredMethods()) {
                if (m.getName().equals(tm.methodName)) {
                    m.setAccessible(true);
                    return m;
                }
            }
        } catch (Throwable ignored) {
        }
        return null;
    }

    private static TargetMethod findMethod(DexKitBridge bridge, MethodMatcher matcher) {
        try {
            final MethodData md = bridge.findMethod(FindMethod.create().matcher(matcher)).singleOrNull();
            if (md != null) {
                return new TargetMethod(md.getDeclaredClassName(), md.getMethodName());
            }
        } catch (Throwable ignored) {
        }
        return null;
    }

    private static ClassData findClass(DexKitBridge bridge, ClassMatcher matcher) {
        try {
            return bridge.findClass(FindClass.create().matcher(matcher)).singleOrNull();
        } catch (Throwable ignored) {
            return null;
        }
    }

    private static void putIfFound(Map<String, TargetMethod> map, String key, TargetMethod tm) {
        if (tm != null) {
            map.put(key, tm);
        }
    }

    private static void saveCachedMap(SharedPreferences sp, String pkg, long ver,
                                      Map<String, TargetMethod> map) {
        final SharedPreferences.Editor ed = sp.edit();
        final String prefix = "m_" + pkg + "_";
        for (String existing : sp.getAll().keySet()) {
            if (existing.startsWith(prefix)) {
                ed.remove(existing);
            }
        }
        ed.putLong("ver_" + pkg, ver);
        for (Map.Entry<String, TargetMethod> e : map.entrySet()) {
            ed.putString(prefix + e.getKey(),
                    e.getValue().className + "#" + e.getValue().methodName);
        }
        ed.apply();
    }

    private static void loadCachedMap(SharedPreferences sp, String pkg,
                                      Map<String, TargetMethod> out) {
        final String prefix = "m_" + pkg + "_";
        for (Map.Entry<String, ?> e : sp.getAll().entrySet()) {
            if (!e.getKey().startsWith(prefix) || !(e.getValue() instanceof String)) {
                continue;
            }
            final String val = (String) e.getValue();
            final int sep = val.indexOf('#');
            if (sep > 0) {
                final String key = e.getKey().substring(prefix.length());
                out.put(key, new TargetMethod(val.substring(0, sep), val.substring(sep + 1)));
            }
        }
    }
}

package io.github.endlessworld.ohealthfluid;

import android.app.Application;
import android.content.Context;
import android.content.Intent;
import android.os.Build;
import android.util.Log;

import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.util.concurrent.atomic.AtomicBoolean;

import io.github.libxposed.api.XposedModule;
import io.github.libxposed.api.XposedModuleInterface.PackageReadyParam;

/**
 * 百度地图（{@code com.baidu.BaiduMap} 22.2.20）公交/地铁实时引导 Hook（libxposed API 102）。
 *
 * <p>同时作用于主进程 {@code com.baidu.BaiduMap} 与独立服务进程
 * {@code com.baidu.BaiduMap:ExtGuideProcess}：
 * <ol>
 *   <li>解锁云控开关：{@code w0#e()} → {@code true}（解锁 {@code ext_service_toggle_bus}）；</li>
 *   <li>解锁客户端白名单：{@code w0#c(...)} 与 {@code ExtGuideClientManager#r(...)}
 *       对 {@code subscribeType = "busGuideInfo"} 返回 {@code true}；</li>
 *   <li>拦截 {@code ExtBusGuideInfoManager#e0(ExtBusGuideInfo)}，通过
 *       {@code ExtGuideInfoUtils#i(ExtBusGuideInfo)} 序列化为完整 JSON，
 *       定向广播给 {@code com.heytap.health}（由 {@link BaiduTransitBridge} 消费并推手表流体云）。</li>
 * </ol>
 */
final class BaiduTransitHook {

    private static final String TAG = "OHealthFluidUnlock";

    static final String BAIDU_MAP_PKG = "com.baidu.BaiduMap";
    static final String OHEALTH_PKG = "com.heytap.health";
    static final String ACTION_BUS_GUIDE_INFO = "com.baidu.baidumaps.xposed.BUS_GUIDE_INFO";
    static final String EXTRA_TYPE = "type";
    static final String EXTRA_JSON = "json";
    static final String EXTRA_TIMESTAMP = "timestamp";
    private static final String SUBSCRIBE_BUS_GUIDE_INFO = "busGuideInfo";

    private static final String CLS_MATERIAL_MANAGER =
            "com.baidu.baidumaps.desktopwidget.walkinfo.w0";
    private static final String CLS_CLIENT_MANAGER =
            "com.baidu.baidumaps.desktopwidget.walkinfo.ExtGuideClientManager";
    private static final String CLS_SUBSCRIBE_TYPE =
            "com.baidu.baidumaps.desktopwidget.walkinfo.ExtGuideClientManager$SubscribeType";
    private static final String CLS_BUS_GUIDE_MANAGER =
            "com.baidu.baidumaps.desktopwidget.walkinfo.ExtBusGuideInfoManager";
    private static final String CLS_BUS_GUIDE_INFO =
            "com.baidu.baidumaps.desktopwidget.walkinfo.ExtBusGuideInfo";
    private static final String CLS_GUIDE_INFO_UTILS =
            "com.baidu.baidumaps.desktopwidget.walkinfo.ExtGuideInfoUtils";

    private static final AtomicBoolean INSTALLED = new AtomicBoolean(false);
    private static volatile Context sAppContext;

    private BaiduTransitHook() {
    }

    static void install(PackageReadyParam param, XposedModule xp) {
        final String proc = currentProcessName();
        xp.log(Log.INFO, TAG, "[BAIDU_TRANSIT] Loaded package=" + param.getPackageName()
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
            xp.log(Log.WARN, TAG, "[BAIDU_TRANSIT] hook Application#attach failed: " + t);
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

        // 1. 解锁云控开关：w0#e() -> true
        hookCloudToggle(w0Class, proc, xp);

        // 2. 解锁白名单：w0#c(...) 与 ExtGuideClientManager#r(...)
        final Class<?> subscribeTypeClass = findClassOrNull(CLS_SUBSCRIBE_TYPE, cl);
        if (subscribeTypeClass != null) {
            hookWhitelist(cl, w0Class, subscribeTypeClass, proc, xp);
        }

        // 3. 拦截 ExtBusGuideInfoManager#e0(ExtBusGuideInfo) 并定向广播给 OPPO 健康
        hookBusGuideDispatch(cl, proc, xp);

        xp.log(Log.INFO, TAG, "[BAIDU_TRANSIT] Hooks installed in process=" + proc);
        return true;
    }

    private static void hookCloudToggle(Class<?> w0Class, String proc, XposedModule xp) {
        try {
            final Method e = w0Class.getDeclaredMethod("e");
            e.setAccessible(true);
            xp.hook(e).intercept(chain -> true);
            xp.log(Log.INFO, TAG, "[BAIDU_TRANSIT] [" + proc + "] hooked w0#e() -> true");
        } catch (Throwable t) {
            xp.log(Log.WARN, TAG, "[BAIDU_TRANSIT] [" + proc + "] hook w0#e() failed: " + t);
        }
    }

    private static void hookWhitelist(ClassLoader cl, Class<?> w0Class,
                                      Class<?> subscribeTypeClass, String proc, XposedModule xp) {
        hookAllowBusGuide(w0Class, "c", subscribeTypeClass, proc, xp);
        final Class<?> clientMgr = findClassOrNull(CLS_CLIENT_MANAGER, cl);
        if (clientMgr != null) {
            hookAllowBusGuide(clientMgr, "r", subscribeTypeClass, proc, xp);
        }
    }

    private static void hookAllowBusGuide(Class<?> targetCls, String methodName,
                                          Class<?> subscribeTypeClass, String proc,
                                          XposedModule xp) {
        try {
            final Method m = targetCls.getDeclaredMethod(
                    methodName, String.class, String.class, String.class, subscribeTypeClass);
            m.setAccessible(true);
            xp.hook(m).intercept(chain -> {
                final Object subType = chain.getArg(3);
                if (subType != null && SUBSCRIBE_BUS_GUIDE_INFO.equals(readFieldString(subType, "mValue"))) {
                    return true;
                }
                return chain.proceed();
            });
            xp.log(Log.INFO, TAG, "[BAIDU_TRANSIT] [" + proc + "] hooked "
                    + targetCls.getSimpleName() + "#" + methodName + "(...)");
        } catch (Throwable t) {
            xp.log(Log.WARN, TAG, "[BAIDU_TRANSIT] [" + proc + "] hook "
                    + targetCls.getSimpleName() + "#" + methodName + " failed: " + t);
        }
    }

    private static void hookBusGuideDispatch(ClassLoader cl, String proc, XposedModule xp) {
        try {
            final Class<?> managerClass = Class.forName(CLS_BUS_GUIDE_MANAGER, false, cl);
            final Class<?> infoClass = Class.forName(CLS_BUS_GUIDE_INFO, false, cl);
            final Class<?> utilsClass = Class.forName(CLS_GUIDE_INFO_UTILS, false, cl);

            final Method e0 = managerClass.getDeclaredMethod("e0", infoClass);
            final Method getType = infoClass.getDeclaredMethod("i");
            final Method toJson = utilsClass.getDeclaredMethod("i", infoClass);
            e0.setAccessible(true);
            getType.setAccessible(true);
            toJson.setAccessible(true);

            xp.hook(e0).intercept(chain -> {
                try {
                    final Object info = chain.getArg(0);
                    if (info != null) {
                        final Object tObj = getType.invoke(info);
                        final int type = (tObj instanceof Integer) ? (Integer) tObj : -1;
                        final Object jObj = toJson.invoke(null, info);
                        final String json = (jObj instanceof String) ? (String) jObj : null;
                        if (json != null && !json.isEmpty()) {
                            final Context ctx = resolveContext();
                            if (ctx != null) {
                                final Intent intent = new Intent(ACTION_BUS_GUIDE_INFO);
                                intent.setPackage(OHEALTH_PKG);
                                intent.putExtra(EXTRA_TYPE, type);
                                intent.putExtra(EXTRA_JSON, json);
                                intent.putExtra(EXTRA_TIMESTAMP, System.currentTimeMillis());
                                ctx.sendBroadcast(intent);
                                xp.log(Log.INFO, TAG, "[BAIDU_TRANSIT] [" + proc
                                        + "] sent type=" + type + ", len=" + json.length());
                            }
                        }
                    }
                } catch (Throwable t) {
                    xp.log(Log.WARN, TAG, "[BAIDU_TRANSIT] dispatch error: " + t);
                }
                return chain.proceed();
            });
            xp.log(Log.INFO, TAG, "[BAIDU_TRANSIT] [" + proc
                    + "] hooked ExtBusGuideInfoManager#e0(ExtBusGuideInfo)");
        } catch (Throwable t) {
            xp.log(Log.WARN, TAG, "[BAIDU_TRANSIT] [" + proc
                    + "] hook ExtBusGuideInfoManager#e0 failed: " + t);
        }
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

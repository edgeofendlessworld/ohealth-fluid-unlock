package io.github.endlessworld.ohealthfluid;

import android.os.Bundle;
import android.util.Log;

import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.security.MessageDigest;

/**
 * OPPO 健康 6.9.40（未混淆）与 6.11.10+（R8 混淆）的双版本兼容定位层。
 *
 * <p>6.11.10 起 OPPO 健康对 {@code watch.notification} 模块启用了 R8 混淆与重打包：
 * <ul>
 *   <li>{@code ExternalFluidCloudInjector} → {@code ...impl.fluid.external.a}（{@code a}/{@code b}）</li>
 *   <li>{@code FluidConfigCenter} → {@code ...impl.fluid.j}（{@code f}/{@code c}/{@code e}）</li>
 *   <li>{@code FluidManager} → {@code ...impl.fluid.u}（{@code d}）</li>
 *   <li>{@code ConverterWorker} → {@code jg0.f}（{@code f(hnb, bundle, parsedBuilder)}）</li>
 *   <li>{@code NotificationBaseAbility$Info} → {@code ...watch.notification.t0} / {@code zs.h1}</li>
 * </ul>
 *
 * <p>本类按「优先未混淆名 → 回退 6.11.10 混淆名」的顺序解析类、单例与方法，
 * 让模块在两个世代的 APK 上都能无缝工作。
 */
final class OHealthCompat {

    private static final String TAG = "OHealthFluidUnlock";

    static final String[] EXTERNAL_INJECTOR_CLASSES = {
            "com.heytap.health.watch.notification.impl.fluid.external.ExternalFluidCloudInjector",
            "com.heytap.health.watch.notification.impl.fluid.external.a",
    };

    static final String[] FLUID_CONFIG_CENTER_CLASSES = {
            "com.heytap.health.watch.notification.impl.fluid.FluidConfigCenter",
            "com.heytap.health.watch.notification.impl.fluid.j",
    };

    static final String[] FLUID_MANAGER_CLASSES = {
            "com.heytap.health.watch.notification.impl.fluid.FluidManager",
            "com.heytap.health.watch.notification.impl.fluid.u",
    };

    static final String[] CONVERTER_WORKER_CLASSES = {
            "com.heytap.health.watch.notification.impl.transceiver.convert.ConverterWorker",
            "jg0.f",
    };

    private static volatile java.util.Map<String, DexKitResolver.TargetMethod> sDexKitTargets;

    private OHealthCompat() {
    }

    private static java.util.Map<String, DexKitResolver.TargetMethod> dexKitTargets() {
        if (sDexKitTargets == null) {
            synchronized (OHealthCompat.class) {
                if (sDexKitTargets == null) {
                    sDexKitTargets = DexKitResolver.resolveOHealthTargets(FluidInjector.appContext());
                }
            }
        }
        return sDexKitTargets;
    }

    static Method resolveConvertFluidNew(ClassLoader cl) {
        final Class<?> conv = findFirstClass(cl, CONVERTER_WORKER_CLASSES);
        if (conv != null) {
            for (Method m : conv.getDeclaredMethods()) {
                if (("convertFluidNew".equals(m.getName()) || "f".equals(m.getName()))
                        && m.getParameterCount() == 3) {
                    m.setAccessible(true);
                    return m;
                }
            }
        }
        final DexKitResolver.TargetMethod tm = dexKitTargets().get("convert_fluid_new");
        return DexKitResolver.loadMethod(cl, tm);
    }

    /** 依次尝试加载候选类，返回第一个存在的 Class；全部缺失返回 null。 */
    static Class<?> findFirstClass(ClassLoader cl, String... classNames) {
        for (String name : classNames) {
            try {
                return Class.forName(name, false, cl);
            } catch (Throwable ignored) {
                // 尝试下一个候选
            }
        }
        return null;
    }

    /** 读取 Kotlin object 的 {@code INSTANCE} 单例字段。 */
    static Object getSingleton(Class<?> cls) {
        if (cls == null) {
            return null;
        }
        try {
            final Field f = cls.getField("INSTANCE");
            f.setAccessible(true);
            return f.get(null);
        } catch (Throwable ignored) {
            return null;
        }
    }

    /** 按候选方法名列表查找精确参数签名的方法。 */
    static Method findFirstMethod(Class<?> cls, String[] names, Class<?>... paramTypes) {
        if (cls == null) {
            return null;
        }
        for (String name : names) {
            try {
                final Method m = cls.getDeclaredMethod(name, paramTypes);
                m.setAccessible(true);
                return m;
            } catch (NoSuchMethodException ignored) {
                // 尝试下一个名字
            } catch (Throwable t) {
                Log.w(TAG, "findFirstMethod(" + cls.getName() + "#" + name + "): " + t);
            }
        }
        return null;
    }

    /**
     * 解析 {@code ExternalFluidCloudInjector} 的 {@code doInject(Bundle)} / {@code a(Bundle)}。
     * 返回 {@code [singletonInstance, method]}，失败返回 null。
     */
    static Object[] resolveDoInject(ClassLoader cl) {
        final Class<?> cls = findFirstClass(cl, EXTERNAL_INJECTOR_CLASSES);
        if (cls != null) {
            final Object inst = getSingleton(cls);
            final Method m = findFirstMethod(cls, new String[]{"doInject", "a"}, Bundle.class);
            if (inst != null && m != null) {
                return new Object[]{inst, m};
            }
        }
        final DexKitResolver.TargetMethod tm = dexKitTargets().get("do_inject");
        final Method m = DexKitResolver.loadMethod(cl, tm, Bundle.class);
        if (m != null) {
            final Object inst = getSingleton(m.getDeclaringClass());
            if (inst != null) {
                return new Object[]{inst, m};
            }
        }
        return null;
    }

    /**
     * 解析 {@code ExternalFluidCloudInjector} 的 {@code doRemove(Bundle)} / {@code b(Bundle)}。
     * 返回 {@code [singletonInstance, method]}，失败返回 null。
     */
    static Object[] resolveDoRemove(ClassLoader cl) {
        final Class<?> cls = findFirstClass(cl, EXTERNAL_INJECTOR_CLASSES);
        if (cls != null) {
            final Object inst = getSingleton(cls);
            final Method m = findFirstMethod(cls, new String[]{"doRemove", "b"}, Bundle.class);
            if (inst != null && m != null) {
                return new Object[]{inst, m};
            }
        }
        final DexKitResolver.TargetMethod tm = dexKitTargets().get("do_remove");
        final Method m = DexKitResolver.loadMethod(cl, tm, Bundle.class);
        if (m != null) {
            final Object inst = getSingleton(m.getDeclaringClass());
            if (inst != null) {
                return new Object[]{inst, m};
            }
        }
        return null;
    }

    /**
     * 调用 {@code FluidConfigCenter.getSupportApp(pkg)}（6.11.10 为 {@code j.f(String)}）。
     */
    static Object getSupportApp(ClassLoader cl, String pkg) {
        if (pkg == null || pkg.isEmpty()) {
            return null;
        }
        final Class<?> cls = findFirstClass(cl, FLUID_CONFIG_CENTER_CLASSES);
        final Object inst = getSingleton(cls);
        if (inst == null) {
            return null;
        }
        final Method m = findFirstMethod(cls, new String[]{"getSupportApp", "f"}, String.class);
        if (m == null) {
            return null;
        }
        try {
            return m.invoke(inst, pkg);
        } catch (Throwable t) {
            return null;
        }
    }

    /**
     * 调用 {@code FluidConfigCenter.defaultApps()}（6.11.10 为 {@code j.c()}）。
     */
    static Object getDefaultApps(ClassLoader cl) {
        final Class<?> cls = findFirstClass(cl, FLUID_CONFIG_CENTER_CLASSES);
        final Object inst = getSingleton(cls);
        if (inst == null) {
            return null;
        }
        final Method m = findFirstMethod(cls, new String[]{"defaultApps", "c"});
        if (m == null) {
            return null;
        }
        try {
            return m.invoke(inst);
        } catch (Throwable t) {
            return null;
        }
    }

    /**
     * 调用 {@code FluidConfigCenter.getSUPPORT_APPS()}（6.11.10 为 {@code j.e()}）。
     */
    static Object getSupportAppsMap(ClassLoader cl) {
        final Class<?> cls = findFirstClass(cl, FLUID_CONFIG_CENTER_CLASSES);
        final Object inst = getSingleton(cls);
        if (inst == null) {
            return null;
        }
        final Method m = findFirstMethod(cls, new String[]{"getSUPPORT_APPS", "e"});
        if (m == null) {
            return null;
        }
        try {
            return m.invoke(inst);
        } catch (Throwable t) {
            return null;
        }
    }

    /** 计算与 {@code ExternalFluidCloudInjector} 完全一致的小写 32 位十六进制 MD5。 */
    static String md5Hex(byte[] data) {
        if (data == null || data.length == 0) {
            return "";
        }
        try {
            final byte[] digest = MessageDigest.getInstance("MD5").digest(data);
            final StringBuilder sb = new StringBuilder(digest.length * 2);
            for (byte b : digest) {
                sb.append(Character.forDigit((b >>> 4) & 0xF, 16));
                sb.append(Character.forDigit(b & 0xF, 16));
            }
            return sb.toString();
        } catch (Throwable t) {
            return "";
        }
    }
}

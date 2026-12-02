package io.github.endlessworld.ohealthfluid;

import android.app.Notification;
import android.os.Bundle;
import android.service.notification.NotificationListenerService;
import android.service.notification.StatusBarNotification;
import android.util.Log;

import java.util.HashSet;
import java.util.Set;

/**
 * 把第三方应用通知桥接成流体云卡片。
 *
 * <p>不自行注册新的 {@link NotificationListenerService}（那需要用户在系统设置里重新授权），
 * 而是 hook OPPO 健康自己的监听服务 —— 它本来就在接收全系统通知：
 *
 * <pre>
 * com.heytap.health.watch.commonnotification.HeytapNotificationListenerService
 *   extends NotificationListenerService
 * </pre>
 *
 * <p>在 {@code onNotificationPosted} 处取到 {@link StatusBarNotification}，
 * 命中内置白名单的包就转成卡片，通过 {@link FluidInjector} 走外部注入通道。
 */
final class NotificationBridge {

    private static final String TAG = "OHealthFluidUnlock";

    private static final String NLS =
            "com.heytap.health.watch.commonnotification.HeytapNotificationListenerService";

    private static final String MIUI_FOCUS_PROXY_PKG = "com.miui.personalassistant";

    /**
     * 只监听并处理的目标应用白名单缓存（O(1) 过滤）：
     * 其余无关应用的通知在入口直接丢弃，不做反射、不展开 RemoteViews、不加锁。
     */
    private static volatile Set<String> sTrackedPackages;

    /** 最近一次注入的内容签名：{@code pkg|id|tag → title\u0001text}，用于丢掉完全相同的重复回调。 */
    private static final java.util.Map<String, String> LAST_SIG = new java.util.HashMap<>();

    /** 我们真正注入过的卡片 key → 实际注入给 OPPO 健康的白名单包名（用于撤销，兼容智能助理代理包名映射）。 */
    private static final java.util.Map<String, String> INJECTED_PKG = new java.util.HashMap<>();

    /** 卡片 key → 注入时使用的 sbnId（供 BaiduTransitBridge 接管时精准清理旧通知卡片）。 */
    private static final java.util.Map<String, Integer> INJECTED_ID = new java.util.HashMap<>();

    /** 非导航场景的状态指纹：{@code pkg|id|tag → spec.stateFingerprint}。 */
    private static final java.util.Map<String, Integer> MANEUVER = new java.util.HashMap<>();

    /**
     * 导航专属震动状态机：{@code pkg|id|tag → NavVibState}。
     *
     * <p>规则：转向变动或进入新路段（距离跳大 >30m）时静默吸收新路段的起始档位，不直接震动；
     * 例如刚转弯到新街、下一路口只有 150m，此时 200-50m 档位会被静默吸收，直到进入 50-5m / <5m 才震动。
     */
    private static final java.util.Map<String, NavVibState> NAV_STATE = new java.util.HashMap<>();

    private static final class NavVibState {
        int lastAngle;
        int lastMeters;
        int lastBucket;
        boolean lastOffRoute;

        NavVibState(int angle, int meters, int bucket, boolean offRoute) {
            this.lastAngle = angle;
            this.lastMeters = meters;
            this.lastBucket = bucket;
            this.lastOffRoute = offRoute;
        }
    }

    /**
     * 是否把第三方通知伪造成卡片。
     *
     * <p>对照实验做过一轮（关掉伪造、只留闸门），原生链路对百度地图这类通知<b>完全不产卡</b>：
     * {@code FluidManager.sendCardData} / {@code CloudPushManager.cloudPush} 一次都没命中，
     * 只有我们自己的注入进得来。所以卡片内容只能由我们来喂，这里重新打开。
     *
     * <p>随之补上的载荷（见 {@code FluidInjector}）：原生卡片必带的 {@code KEY_IMAGES}
     * （D1 大图 + A1 小图，来自数据源 App 图标）和 {@code KEY_TYPES} 模板键。
     */
    private static final boolean BRIDGE_ENABLED = true;

    private NotificationBridge() {
    }

    static void install(ClassLoader cl, io.github.libxposed.api.XposedInterface xp) {
        if (!BRIDGE_ENABLED) {
            Log.i(TAG, "[BRIDGE] disabled -> 观察原生链路（白名单应用通知由 App 自己处理）");
            return;
        }
        final Class<?> rankingMapCls = NotificationListenerService.RankingMap.class;

        // 主路径：hook OPPO 健康自己的监听服务实现
        final boolean main = tryHook(cl, xp, NLS, rankingMapCls, false);
        if (main) {
            // 撤销回调不一定被子类重写：基类实现也挂一份（restricted 只处理健康进程内的实例）
            hookRemoved(cl, xp, NotificationListenerService.class, rankingMapCls, true);
            return;
        }
        // 兜底：hook 系统基类回调（仅处理 com.heytap.health 进程内的实例）
        tryHook(cl, xp, NotificationListenerService.class.getName(), rankingMapCls, true);
    }

    /**
     * @param restricted 为 true 时只处理 com.heytap.health 包内的实例，避免影响其它 App
     */
    private static boolean tryHook(ClassLoader cl,
                                   io.github.libxposed.api.XposedInterface xp,
                                   String className,
                                   Class<?> rankingMapCls,
                                   boolean restricted) {
        try {
            final Class<?> cls = restricted
                    ? NotificationListenerService.class
                    : Class.forName(className, false, cl);

            final java.lang.reflect.Method onPosted = cls.getDeclaredMethod(
                    "onNotificationPosted", StatusBarNotification.class, rankingMapCls);
            onPosted.setAccessible(true);

            xp.hook(onPosted).intercept(chain -> {
                final Object result;
                try {
                    result = chain.proceed();
                } catch (Throwable t) {
                    // 原实现抛错也不能影响我们处理
                    handleQuietly(cl, chain, restricted);
                    throw t;
                }
                handleQuietly(cl, chain, restricted);
                return result;
            });
            Log.i(TAG, "hooked bridge   : " + className
                    + "#onNotificationPosted(StatusBarNotification, RankingMap)");
            hookRemoved(cl, xp, cls, rankingMapCls, restricted);
            return true;
        } catch (Throwable t) {
            Log.i(TAG, "SKIP bridge on " + className + ": " + t.getClass().getSimpleName());
            return false;
        }
    }

    /**
     * 通知消失时把卡片一并撤掉。
     *
     * <p>原生链路是在 {@code onNotificationRemoved} 里推 {@code onNotificationFluidRemoved}；
     * 我们只 hook 了 posted，所以以前源通知没了、手表上的卡却一直挂着。
     * 3 参版本（API 26+ 的 {@code reason}）存在时也一起挂上。
     */
    private static void hookRemoved(ClassLoader cl, io.github.libxposed.api.XposedInterface xp,
                                    Class<?> cls, Class<?> rankingMapCls, boolean restricted) {
        String hooked = null;
        for (String desc : new String[]{"(sbn, map)", "(sbn, map, reason)"}) {
            try {
                final java.lang.reflect.Method m = desc.equals("(sbn, map)")
                        ? cls.getDeclaredMethod("onNotificationRemoved",
                                StatusBarNotification.class, rankingMapCls)
                        : cls.getDeclaredMethod("onNotificationRemoved",
                                StatusBarNotification.class, rankingMapCls, int.class);
                m.setAccessible(true);
                xp.hook(m).intercept(chain -> {
                    final Object result;
                    try {
                        result = chain.proceed();
                    } catch (Throwable t) {
                        handleRemovedQuietly(cl, chain, restricted);
                        throw t;
                    }
                    handleRemovedQuietly(cl, chain, restricted);
                    return result;
                });
                hooked = hooked == null ? desc : hooked + " + " + desc;
            } catch (Throwable t) {
                Log.i(TAG, "SKIP onNotificationRemoved" + desc + " on " + cls.getSimpleName()
                        + ": " + t.getClass().getSimpleName());
            }
        }
        if (hooked != null) {
            Log.i(TAG, "hooked bridge   : " + cls.getName() + "#onNotificationRemoved" + hooked);
        }
    }

    private static void handleRemovedQuietly(ClassLoader cl,
                                             io.github.libxposed.api.XposedInterface.Chain chain,
                                             boolean restricted) {
        try {
            if (restricted) {
                final Object self = chain.getThisObject();
                if (self == null
                        || !self.getClass().getName().startsWith("com.heytap.health")) {
                    return;
                }
            }
            final Object sbnArg = chain.getArg(0);
            if (sbnArg instanceof StatusBarNotification) {
                handleRemoved(cl, (StatusBarNotification) sbnArg);
            }
        } catch (Throwable t) {
            Log.e(TAG, "[BRIDGE] handleRemoved failed: " + t, t);
        }
    }

    private static void handleQuietly(ClassLoader cl, io.github.libxposed.api.XposedInterface.Chain chain,
                                      boolean restricted) {
        try {
            if (restricted) {
                final Object self = chain.getThisObject();
                if (self == null
                        || !self.getClass().getName().startsWith("com.heytap.health")) {
                    return;
                }
            }
            final Object sbnArg = chain.getArg(0);
            if (sbnArg instanceof StatusBarNotification) {
                handle(cl, (StatusBarNotification) sbnArg);
            }
        } catch (Throwable t) {
            Log.e(TAG, "[BRIDGE] handle failed: " + t, t);
        }
    }

    private static boolean isTrackedPackage(ClassLoader cl, String pkg) {
        if (pkg == null || pkg.isEmpty() || "com.heytap.health".equals(pkg)) {
            return false;
        }
        Set<String> set = sTrackedPackages;
        if (set == null) {
            set = buildTrackedPackages(cl);
            sTrackedPackages = set;
        }
        return set.contains(pkg);
    }

    private static Set<String> buildTrackedPackages(ClassLoader cl) {
        final Set<String> set = new HashSet<>();
        set.add(MIUI_FOCUS_PROXY_PKG);
        try {
            final Object def = OHealthCompat.getDefaultApps(cl);
            if (def instanceof java.util.Collection) {
                for (Object item : (java.util.Collection<?>) def) {
                    if (item instanceof String && !((String) item).isEmpty()) {
                        set.add((String) item);
                    }
                }
            }
            final Object map = OHealthCompat.getSupportAppsMap(cl);
            if (map instanceof java.util.Map) {
                for (Object k : ((java.util.Map<?, ?>) map).keySet()) {
                    if (k instanceof String && !((String) k).isEmpty()) {
                        set.add((String) k);
                    }
                }
            }
        } catch (Throwable ignored) {
        }
        // 兜底常用白名单，防止应用初始化前首帧为空
        final String[] fallback = {
                "com.baidu.BaiduMap", "com.autonavi.minimap",
                "com.sdu.didi.psnger", "com.jingyao.easybike",
                "me.ele", "com.sankuai.meituan", "com.sankuai.meituan.takeoutnew",
                "com.MobileTicket", "com.crgt.ilife", "com.umetrip.android.msky.app",
                "com.jingdong.app.mall", "com.taobao.taobao", "com.eg.android.AlipayGphone",
                "com.pupumall.customer", "com.taobao.movie.android", "cn.damai",
        };
        for (String p : fallback) {
            set.add(p);
        }
        set.remove("com.heytap.health");
        Log.i(TAG, "[BRIDGE] tracked packages cached: " + set.size());
        return set;
    }

    private static void handle(ClassLoader cl, StatusBarNotification sbn) {
        final String pkg = sbn.getPackageName();
        // 第一道 O(1) 闸门：只处理白名单目标应用与智能助理，其余应用一律直接跳过
        if (!isTrackedPackage(cl, pkg)) {
            return;
        }
        // 只处理带内容的通知
        final Notification n = sbn.getNotification();
        if (n == null) {
            return;
        }

        // 百度/高德地图非打车通知快速通道：先检查标准 extras，非打车直接跳过（不展开 RemoteViews）
        if (BaiduTransitHook.BAIDU_MAP_PKG.equals(pkg) || AMapHook.AMAP_PKG.equals(pkg)) {
            final Bundle ex = n.extras;
            final String quickTitle = ex != null ? String.valueOf(ex.getCharSequence(Notification.EXTRA_TITLE, "")) : "";
            final String quickText = ex != null ? String.valueOf(ex.getCharSequence(Notification.EXTRA_TEXT, "")) : "";
            final String quickTicker = n.tickerText != null ? n.tickerText.toString() : "";
            if (!FluidTemplateRouter.isBaiduTaxiNotification(quickTitle, quickText + " " + quickTicker)
                    && !AMapHook.isTaxiText(quickTitle + " " + quickText + " " + quickTicker)
                    && !hasHyperOsFocusExtras(ex)) {
                return;
            }
        }

        final boolean isFocusProxy = MIUI_FOCUS_PROXY_PKG.equals(pkg)
                && hasHyperOsFocusExtras(n.extras);
        if (MIUI_FOCUS_PROXY_PKG.equals(pkg) && !isFocusProxy) {
            return;
        }
        final boolean directlyWhitelisted = !isFocusProxy && FluidInjector.isWhitelisted(cl, pkg);
        if (!directlyWhitelisted && !isFocusProxy) {
            return;
        }

        final String[] text = FluidInjector.extractText(sbn);
        final String title = text[0].isEmpty() ? pkg : text[0];
        final String body = text[1];

        final String targetPkg = directlyWhitelisted
                ? pkg
                : mapFocusProxyToWhitelistedPkg(cl, title, body);
        if (targetPkg == null) {
            return;
        }

        // 百度地图除打车外的全部场景（公交/地铁/步行/骑行/驾车/巡航红绿灯）已改由 BaiduTransitHook
        // 直接获取内部结构化数据并交由 BaiduTransitBridge 渲染，取消原有的通知栏读取模式；
        // 仅保留百度打车/网约车通知继续走通知桥接。
        if (BaiduTransitHook.BAIDU_MAP_PKG.equals(targetPkg)
                && !FluidTemplateRouter.isBaiduTaxiNotification(title, body)) {
            Log.d(TAG, "[BRIDGE] ignored non-taxi BaiduMap notification (handled by BaiduTransitHook): "
                    + title);
            return;
        }
        if (AMapHook.AMAP_PKG.equals(targetPkg)
                && !FluidTemplateRouter.isBaiduTaxiNotification(title, body)
                && !AMapHook.isTaxiText(title + " " + body)) {
            Log.d(TAG, "[BRIDGE] ignored non-taxi AMap notification (handled by AMapHook): "
                    + title);
            return;
        }

        if (isDuplicate(sbn, title, body)) {
            return;
        }

        Log.i(TAG, "[BRIDGE] whitelisted notification: srcPkg=" + pkg
                + (targetPkg.equals(pkg) ? "" : " -> targetPkg=" + targetPkg)
                + ", id=" + sbn.getId()
                + ", title=" + title + ", text=" + body);
        // 方向词/距离到底藏在哪个 extras 键里，靠这行日志判断（12 条上限，已截断）
        Log.i(TAG, "[BRIDGE] raw: " + FluidInjector.describeRawExtras(sbn));

        // 震动判定：
        //   - 导航场景：转向变动/进入新路段（距离跳大 >30m）时静默吸收初始档位，不直接震动；
        //     仅在同一路段内距离跨入更近档位（0→1 / 1→2 / 2→3）时震动；
        //   - 其他场景：首次出现或状态指纹变化（外卖阶段推进 / 司机到达 / 取码变化 / 到站 / 检票口变化）时震动。
        final FluidTemplateSpec spec = FluidInjector.buildSpec(targetPkg, title, body, sbn);
        if (spec == null) {
            Log.d(TAG, "[BRIDGE] ignored non-template notification: pkg=" + targetPkg
                    + ", title=" + title);
            return;
        }
        final String key = keyOf(sbn);
        final boolean first = !isInjected(sbn);
        final boolean shouldVibrate;
        if ("navigation".equals(spec.sceneName)) {
            shouldVibrate = evaluateNavVibration(key, first, spec);
        } else {
            final int fp = spec.stateFingerprint;
            final boolean stateChanged;
            synchronized (MANEUVER) {
                final Integer prev = MANEUVER.put(key, fp);
                stateChanged = prev != null && prev != fp;
            }
            shouldVibrate = first || stateChanged;
        }
        final int notifyLevel = shouldVibrate ? 1 : 0;

        // 卡片 id 沿用源通知 id：更新才是替换同一张卡，撤销也才找得到它
        if (FluidInjector.inject(cl, targetPkg, title, body, spec, sbn.getId(), notifyLevel)) {
            synchronized (INJECTED_PKG) {
                INJECTED_PKG.put(key, targetPkg);
                INJECTED_ID.put(key, sbn.getId());
            }
            Log.i(TAG, "[BRIDGE] scene=" + spec.sceneName + ", type=" + spec.keyTypes
                    + ", vibrate=" + shouldVibrate
                    + " (first=" + first + ", navMeters=" + spec.navMeters
                    + ", navBucket=" + spec.navBucket + ")");
        }
    }

    /**
     * 导航距离档位震动状态机：
     * <ul>
     *   <li>首次出现：记录初始状态并震一次；</li>
     *   <li>转向变动（{@code angle} 变化）或距离明显跳大（{@code curMeters > lastMeters + 30}，
     *       说明刚过路口进入下一段路）：<b>静默吸收</b>新路段的起始档位，不震动；</li>
     *   <li>同一路段内距离继续逼近且跨入更近档位（{@code curBucket > lastBucket}）：震动一次。</li>
     * </ul>
     */
    private static boolean evaluateNavVibration(String key, boolean first, FluidTemplateSpec spec) {
        synchronized (NAV_STATE) {
            final NavVibState prev = NAV_STATE.get(key);
            if (prev == null || first) {
                NAV_STATE.put(key, new NavVibState(
                        spec.navAngle, spec.navMeters, spec.navBucket, spec.navOffRoute));
                return first || spec.navOffRoute;
            }
            // 偏航 / 偏离导航 / 重新规划路线：由非偏航切入偏航时立刻震动一次
            final boolean enteredOffRoute = spec.navOffRoute && !prev.lastOffRoute;
            prev.lastOffRoute = spec.navOffRoute;
            if (enteredOffRoute) {
                prev.lastAngle = spec.navAngle;
                if (spec.navMeters >= 0) {
                    prev.lastMeters = spec.navMeters;
                }
                prev.lastBucket = spec.navBucket;
                return true;
            }

            final boolean angleChanged = spec.navAngle != prev.lastAngle;
            final boolean distanceJumpedUp = spec.navMeters >= 0
                    && prev.lastMeters >= 0
                    && spec.navMeters > prev.lastMeters + 30;
            if (angleChanged || distanceJumpedUp) {
                // 新路段：静默吸收初始档位（例如刚转弯后下一路口 150m，200-100 档不震）
                prev.lastAngle = spec.navAngle;
                if (spec.navMeters >= 0) {
                    prev.lastMeters = spec.navMeters;
                }
                prev.lastBucket = spec.navBucket;
                return false;
            }
            if (spec.navMeters >= 0) {
                prev.lastMeters = spec.navMeters;
            }
            if (spec.navBucket > prev.lastBucket) {
                prev.lastBucket = spec.navBucket;
                return true;
            }
            return false;
        }
    }

    private static boolean hasHyperOsFocusExtras(Bundle extras) {
        if (extras == null) {
            return false;
        }
        if (extras.containsKey("miui.focus.param")
                || extras.containsKey("miui.focus.param.custom")
                || extras.containsKey("miui.focus.ticker")) {
            return true;
        }
        for (String rvKey : HyperOsFocusParser.FOCUS_RV_KEYS) {
            if (extras.getParcelable(rvKey) != null) {
                return true;
            }
        }
        return false;
    }

    /**
     * 把小米智能助理（{@code com.miui.personalassistant}）代理发出的焦点通知
     * 映射为 OPPO 健康白名单中对应的目标包名（如 12306 / 航旅纵横 / 快递 / 取单码）。
     */
    private static String mapFocusProxyToWhitelistedPkg(ClassLoader cl, String title, String body) {
        final String all = (title == null ? "" : title) + " " + (body == null ? "" : body);
        final String candidate;
        if (all.contains("12306") || all.contains("铁路") || all.contains("检票口")
                || all.contains("车厢") || all.contains("高铁") || all.contains("动车")
                || all.contains("火车") || all.contains("乘车码")) {
            candidate = "com.MobileTicket";
        } else if (all.contains("航班") || all.contains("登机口") || all.contains("航站楼")
                || all.contains("值机") || all.contains("起飞") || all.contains("航旅")) {
            candidate = "com.umetrip.android.msky.app";
        } else if (!FluidTemplateRouter.extractPickupCode(all).isEmpty()
                || all.contains("取餐") || all.contains("取单")) {
            candidate = "com.heytap.health:pickup";
        } else if (all.contains("快递") || all.contains("驿站") || all.contains("派送")
                || all.contains("揽收") || all.contains("签收") || all.contains("菜鸟")) {
            candidate = "com.heytap.health:express";
        } else if (all.contains("饿了么")) {
            candidate = "me.ele";
        } else if (all.contains("美团") || all.contains("外卖") || all.contains("骑手")) {
            candidate = "com.sankuai.meituan.takeoutnew";
        } else if (all.contains("滴滴") || all.contains("网约车") || all.contains("快车")
                || all.contains("专车") || all.contains("接驾")) {
            candidate = "com.sdu.didi.psnger";
        } else if (all.contains("电影") || all.contains("影院")) {
            candidate = "com.taobao.movie.android";
        } else if (all.contains("演出") || all.contains("演唱会") || all.contains("大麦")) {
            candidate = "cn.damai";
        } else {
            candidate = "com.MobileTicket";
        }
        return FluidInjector.isWhitelisted(cl, candidate) ? candidate : "com.MobileTicket";
    }

    private static boolean isInjected(StatusBarNotification sbn) {
        synchronized (INJECTED_PKG) {
            return INJECTED_PKG.containsKey(keyOf(sbn));
        }
    }

    /**
     * 清理某个目标包名此前通过老通知桥接注入的所有卡片（例如百度公交/地铁结构化引导接管时）。
     */
    static void clearPackage(ClassLoader cl, String targetPkg) {
        if (targetPkg == null || targetPkg.isEmpty()) {
            return;
        }
        final java.util.List<String> keysToRemove = new java.util.ArrayList<>();
        final java.util.List<Integer> idsToRemove = new java.util.ArrayList<>();
        synchronized (INJECTED_PKG) {
            for (java.util.Map.Entry<String, String> e : INJECTED_PKG.entrySet()) {
                if (targetPkg.equals(e.getValue())) {
                    keysToRemove.add(e.getKey());
                    final Integer id = INJECTED_ID.get(e.getKey());
                    if (id != null) {
                        idsToRemove.add(id);
                    }
                }
            }
            for (String k : keysToRemove) {
                INJECTED_PKG.remove(k);
                INJECTED_ID.remove(k);
            }
        }
        if (keysToRemove.isEmpty()) {
            return;
        }
        synchronized (LAST_SIG) {
            for (String k : keysToRemove) {
                LAST_SIG.remove(k);
            }
        }
        synchronized (MANEUVER) {
            for (String k : keysToRemove) {
                MANEUVER.remove(k);
            }
        }
        synchronized (NAV_STATE) {
            for (String k : keysToRemove) {
                NAV_STATE.remove(k);
            }
        }
        for (int id : idsToRemove) {
            Log.i(TAG, "[BRIDGE] clearing stale notification card: pkg=" + targetPkg + ", id=" + id);
            FluidInjector.remove(cl, targetPkg, id);
        }
    }

    /** 源通知被移除 → 手表上的卡也要撤掉，否则会留一张关不掉的僵尸卡。 */
    private static void handleRemoved(ClassLoader cl, StatusBarNotification sbn) {
        final String pkg = sbn.getPackageName();
        if (!isTrackedPackage(cl, pkg)) {
            return;
        }
        // 百度地图非打车场景由 BaiduTransitBridge 直接推卡：当百度地图被划掉/强杀时，
        // 进程不会走 v0#O 结束回调，但系统会立刻移除百度地图的常驻导航通知，借此即时触发撤卡。
        if (BaiduTransitHook.BAIDU_MAP_PKG.equals(pkg)) {
            final Notification n = sbn.getNotification();
            final boolean ongoing = n != null && ((n.flags & Notification.FLAG_ONGOING_EVENT) != 0
                    || (n.flags & Notification.FLAG_FOREGROUND_SERVICE) != 0);
            if (ongoing) {
                BaiduTransitBridge.onBaiduOngoingNotificationRemoved(cl);
            }
        }
        if (AMapHook.AMAP_PKG.equals(pkg)) {
            final Notification n = sbn.getNotification();
            final boolean ongoing = n != null && ((n.flags & Notification.FLAG_ONGOING_EVENT) != 0
                    || (n.flags & Notification.FLAG_FOREGROUND_SERVICE) != 0);
            if (ongoing) {
                AMapBridge.onAMapOngoingNotificationRemoved(cl);
            }
        }
        final String key = keyOf(sbn);
        final String targetPkg;
        synchronized (INJECTED_PKG) {
            targetPkg = INJECTED_PKG.remove(key);
            INJECTED_ID.remove(key);
        }
        synchronized (LAST_SIG) {
            LAST_SIG.remove(key);
        }
        synchronized (MANEUVER) {
            MANEUVER.remove(key);
        }
        synchronized (NAV_STATE) {
            NAV_STATE.remove(key);
        }
        if (targetPkg == null) {
            return;
        }
        Log.i(TAG, "[BRIDGE] notification removed: srcPkg=" + pkg + " -> targetPkg=" + targetPkg
                + ", id=" + sbn.getId());
        FluidInjector.remove(cl, targetPkg, sbn.getId());
    }

    private static String keyOf(StatusBarNotification sbn) {
        return sbn.getPackageName() + "|" + sbn.getId() + "|" + sbn.getTag();
    }

    /**
     * 是否与上一次注入的内容完全一样。
     *
     * <p>导航类通知几秒钟就更新一次正文；以前的实现用「10 秒时间窗」去重，
     * 把真正的更新也一起丢了 —— 手表上表现为「内容永远不变」。
     * 现在只按内容签名去重：内容变了就放行，内容没变则不必重复推。
     */
    private static boolean isDuplicate(StatusBarNotification sbn, String title, String body) {
        final String key = keyOf(sbn);
        // 把 HyperOS 焦点通知 JSON / ticker / 图片对象哈希一并纳入去重签名：
        // 百度/高德换转向箭头时常复用同一个 pic key 名但替换了 miui.focus.pics 里的 Icon/Bitmap，
        // 若不把 pics 纳入签名就会把转向箭头切换当成重复通知丢掉！
        final Bundle extras = sbn.getNotification() != null ? sbn.getNotification().extras : null;
        final String focusRaw = extras != null ? extras.getString("miui.focus.param") : null;
        final String focusCustom = extras != null ? extras.getString("miui.focus.param.custom") : null;
        final String focusTicker = extras != null ? extras.getString("miui.focus.ticker") : null;
        final Bundle focusPics = extras != null ? extras.getBundle("miui.focus.pics") : null;
        final int picsSig = focusPicsSig(focusPics);
        final String sig = title + '\u0001' + body
                + '\u0001' + (focusRaw == null ? "" : focusRaw.hashCode())
                + '\u0001' + (focusCustom == null ? "" : focusCustom.hashCode())
                + '\u0001' + (focusTicker == null ? "" : focusTicker)
                + '\u0001' + picsSig;
        synchronized (LAST_SIG) {
            if (sig.equals(LAST_SIG.get(key))) {
                return true;
            }
            LAST_SIG.put(key, sig);
            if (LAST_SIG.size() > 256) {
                LAST_SIG.clear();
            }
        }
        return false;
    }

    private static int focusPicsSig(Bundle pics) {
        if (pics == null || pics.isEmpty()) {
            return 0;
        }
        int h = 1;
        for (String k : pics.keySet()) {
            final Object v = pics.get(k);
            h = 31 * h + (k == null ? 0 : k.hashCode());
            h = 31 * h + (v == null ? 0 : System.identityHashCode(v));
        }
        return h;
    }
}

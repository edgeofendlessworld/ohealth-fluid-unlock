package io.github.endlessworld.ohealthfluid;

import android.app.Application;
import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;
import android.content.IntentFilter;
import android.graphics.Bitmap;
import android.graphics.BitmapFactory;
import android.os.Build;
import android.util.Base64;
import android.util.Log;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.ByteArrayOutputStream;
import java.lang.reflect.Method;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.concurrent.atomic.AtomicBoolean;

import io.github.libxposed.api.XposedModule;

/**
 * 百度地图全场景（除打车外）结构化实时引导桥接器（运行在 {@code com.heytap.health} 进程内）。
 *
 * <p>接收 {@link BaiduTransitHook} 从百度地图发出的 {@code com.baidu.baidumaps.xposed.BUS_GUIDE_INFO}
 * 定向广播，直接利用结构化数据渲染手表原生流体云卡片：
 * <ul>
 *   <li><b>公交/地铁（{@code bus}）</b>：{@code center:public-transit1} /
 *       {@code center:realtime_vehicle_arrival} / {@code center:public-transit-arrive}，
 *       剩余 2/1/0 站及换乘精准震动；</li>
 *   <li><b>步行/骑行（{@code walk}）</b>：解码百度真实转向箭头 Base64 PNG，支持真实路线进度条
 *       （{@code center:common} + 2 段 {@code ProcessSpec}）及 200/100/20m 路段震动状态机；</li>
 *   <li><b>驾车导航（{@code car} + {@code car_traffic}）</b>：{@code center:compat} 双行大字导航卡，
 *       解码真实转向箭头、融合实时红绿灯倒计时及 200/100/20m 路段震动状态机；</li>
 *   <li><b>巡航红绿灯（{@code cruise}）</b>：无主动导航时展示前方路口红绿灯倒计时与路名。</li>
 * </ul>
 */
final class BaiduTransitBridge {

    private static final String TAG = "OHealthFluidUnlock";

    /** 专用于百度地图结构化实时引导的稳定卡片 id（全场景复用单卡，避免残留双卡）。 */
    private static final int GUIDE_CARD_ID = 0x54524E53;
    private static final long ACTIVE_TIMEOUT_MS = 120_000L;
    private static final long RIDING_PRIORITY_MS = 20_000L;
    private static final long CAR_TRAFFIC_TTL_MS = 15_000L;

    private static final AtomicBoolean REGISTERED = new AtomicBoolean(false);
    private static volatile ClassLoader sClassLoader;

    private static final Object LOCK = new Object();
    private static final TransitSession sBusSession = new TransitSession();
    private static final NavSession sNavSession = new NavSession();
    private static final CruiseSession sCruiseSession = new CruiseSession();

    /** 当前正在驱动手表卡片的场景（"bus" / "walk" / "car" / "cruise" / ""）。 */
    private static String sActiveScene = "";
    private static boolean sCardInjected = false;
    private static volatile long sLastActiveMs = 0L;

    private static final class StepInfo {
        String lineName = "";
        String startName = "";
        String endName = "";
        int stopNum = -1;
        boolean isSubway = false;
    }

    private static final class TransitSession {
        final List<StepInfo> steps = new ArrayList<>();
        int stepIndex = -1;
        int remainStations = -1;
        String remainDis = "";
        String curStation = "";
        String nextStation = "";
        String bindStatus = "";
        boolean isSubway = false;
        String entrancePort = "";
        String exitPort = "";
        String etaText = "";
        boolean inTransfer = false;
        long lastBindMs = 0L;

        // 实时候车信息（type=4）
        String rtLineName = "";
        String rtStationName = "";
        int rtRemainStations = -1;
        int rtRemainSec = -1;
        String rtEtwText = "";

        int lastVibFp = 0;
        String lastRenderSig = "";

        void reset() {
            steps.clear();
            stepIndex = -1;
            remainStations = -1;
            remainDis = "";
            curStation = "";
            nextStation = "";
            bindStatus = "";
            isSubway = false;
            entrancePort = "";
            exitPort = "";
            etaText = "";
            inTransfer = false;
            lastBindMs = 0L;
            rtLineName = "";
            rtStationName = "";
            rtRemainStations = -1;
            rtRemainSec = -1;
            rtEtwText = "";
            lastVibFp = 0;
            lastRenderSig = "";
        }

        StepInfo currentStep() {
            if (stepIndex >= 0 && stepIndex < steps.size()) {
                return steps.get(stepIndex);
            }
            for (StepInfo s : steps) {
                if (!s.lineName.isEmpty()) {
                    return s;
                }
            }
            return null;
        }

        StepInfo nextTransitStep() {
            final int start = Math.max(0, stepIndex + 1);
            for (int i = start; i < steps.size(); i++) {
                if (!steps.get(i).lineName.isEmpty()) {
                    return steps.get(i);
                }
            }
            return null;
        }
    }

    /** 步行/骑行/驾车共用的导航状态与震动状态机。 */
    private static final class NavSession {
        String mode = ""; // "walk" / "bike" / "car"
        boolean hasState = false;
        int lastAngle = 0;
        int lastMeters = -1;
        int lastBucket = 0;
        boolean lastOffRoute = false;
        String lastRenderSig = "";

        // 驾车实时红绿灯缓存
        int trafficDir = -1;
        int trafficColor = -1;
        int trafficCountdown = -1;
        long trafficUpdatedMs = 0L;

        // 缓存最近一次解码的 Base64 图标，避免每帧重复解码
        String lastIconBase64 = "";
        byte[] lastIconPng = null;

        void reset() {
            mode = "";
            hasState = false;
            lastAngle = 0;
            lastMeters = -1;
            lastBucket = 0;
            lastOffRoute = false;
            lastRenderSig = "";
            trafficDir = -1;
            trafficColor = -1;
            trafficCountdown = -1;
            trafficUpdatedMs = 0L;
            lastIconBase64 = "";
            lastIconPng = null;
        }

        String activeTrafficSummary() {
            if (trafficCountdown <= 0
                    || (System.currentTimeMillis() - trafficUpdatedMs) > CAR_TRAFFIC_TTL_MS) {
                return "";
            }
            final String c = trafficColorLabel(trafficColor);
            if (c.isEmpty()) {
                return "";
            }
            final String d = trafficDirLabel(trafficDir);
            return (d.isEmpty() ? "" : (d + "")) + c + "灯" + trafficCountdown + "秒";
        }
    }

    private static final class CruiseSession {
        String lastRenderSig = "";
        boolean vibrated = false;

        void reset() {
            lastRenderSig = "";
            vibrated = false;
        }
    }

    private BaiduTransitBridge() {
    }

    static void install(ClassLoader cl, XposedModule xp) {
        sClassLoader = cl;
        if (tryRegisterReceiver(xp)) {
            return;
        }
        // onPackageReady 时 Application 可能尚未完成 onCreate，延后注册
        try {
            final Method onCreate = Application.class.getDeclaredMethod("onCreate");
            onCreate.setAccessible(true);
            xp.hook(onCreate).intercept(chain -> {
                final Object ret = chain.proceed();
                final Object self = chain.getThisObject();
                if (self instanceof Context
                        && BaiduTransitHook.OHEALTH_PKG.equals(((Context) self).getPackageName())) {
                    tryRegisterReceiverWithContext((Context) self, xp);
                }
                return ret;
            });
        } catch (Throwable t) {
            xp.log(Log.WARN, TAG, "[BAIDU_GUIDE_BRIDGE] hook Application#onCreate failed: " + t);
        }
    }

    /** 当前是否正由百度结构化引导驱动。 */
    static boolean isActive() {
        final long ts = sLastActiveMs;
        return ts > 0L && (System.currentTimeMillis() - ts) < ACTIVE_TIMEOUT_MS;
    }

    private static boolean tryRegisterReceiver(XposedModule xp) {
        final Context ctx = FluidInjector.appContext();
        if (ctx == null) {
            return false;
        }
        return tryRegisterReceiverWithContext(ctx, xp);
    }

    private static boolean tryRegisterReceiverWithContext(Context ctx, XposedModule xp) {
        if (!REGISTERED.compareAndSet(false, true)) {
            return true;
        }
        try {
            final IntentFilter filter = new IntentFilter(BaiduTransitHook.ACTION_BUS_GUIDE_INFO);
            final BroadcastReceiver receiver = new BroadcastReceiver() {
                @Override
                public void onReceive(Context context, Intent intent) {
                    if (intent == null
                            || !BaiduTransitHook.ACTION_BUS_GUIDE_INFO.equals(intent.getAction())) {
                        return;
                    }
                    String scene = intent.getStringExtra(BaiduTransitHook.EXTRA_SCENE);
                    if (scene == null || scene.isEmpty()) {
                        scene = BaiduTransitHook.SCENE_BUS;
                    }
                    final int type = intent.getIntExtra(BaiduTransitHook.EXTRA_TYPE, -1);
                    final String json = intent.getStringExtra(BaiduTransitHook.EXTRA_JSON);
                    if (json != null && !json.isEmpty()) {
                        handleBroadcast(scene, type, json);
                    }
                }
            };
            final Context appCtx = ctx.getApplicationContext() != null
                    ? ctx.getApplicationContext() : ctx;
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                appCtx.registerReceiver(receiver, filter, Context.RECEIVER_EXPORTED);
            } else {
                appCtx.registerReceiver(receiver, filter);
            }
            xp.log(Log.INFO, TAG, "[BAIDU_GUIDE_BRIDGE] registered receiver for "
                    + BaiduTransitHook.ACTION_BUS_GUIDE_INFO);
            return true;
        } catch (Throwable t) {
            REGISTERED.set(false);
            xp.log(Log.ERROR, TAG, "[BAIDU_GUIDE_BRIDGE] registerReceiver failed: " + t);
            return false;
        }
    }

    private static void handleBroadcast(String scene, int type, String json) {
        final ClassLoader cl = sClassLoader;
        if (cl == null) {
            return;
        }
        try {
            synchronized (LOCK) {
                switch (scene) {
                    case BaiduTransitHook.SCENE_END:
                        handleSceneEnd(cl, json);
                        return;
                    case BaiduTransitHook.SCENE_BUS:
                        handleBusBroadcast(cl, type, new JSONObject(json));
                        return;
                    case BaiduTransitHook.SCENE_WALK:
                        handleWalkBikeBroadcast(cl, new JSONObject(json));
                        return;
                    case BaiduTransitHook.SCENE_CAR:
                        handleCarBroadcast(cl, new JSONObject(json));
                        return;
                    case BaiduTransitHook.SCENE_CAR_TRAFFIC:
                        handleCarTrafficBroadcast(new JSONObject(json));
                        return;
                    case BaiduTransitHook.SCENE_CRUISE:
                        handleCruiseBroadcast(cl, new JSONObject(json));
                        return;
                    default:
                        return;
                }
            }
        } catch (Throwable t) {
            Log.w(TAG, "[BAIDU_GUIDE_BRIDGE] handleBroadcast error (scene=" + scene
                    + ", type=" + type + "): " + t);
        }
    }

    // ==================================================================
    // 统一结束处理
    // ==================================================================

    private static void handleSceneEnd(ClassLoader cl, String subscribeValue) {
        final String endedScene;
        if (BaiduTransitHook.SUBSCRIBE_BUS.equals(subscribeValue)) {
            endedScene = BaiduTransitHook.SCENE_BUS;
            sBusSession.reset();
        } else if (BaiduTransitHook.SUBSCRIBE_WALK.equals(subscribeValue)) {
            endedScene = BaiduTransitHook.SCENE_WALK;
            if ("walk".equals(sNavSession.mode) || "bike".equals(sNavSession.mode)) {
                sNavSession.reset();
            }
        } else if (BaiduTransitHook.SUBSCRIBE_CAR.equals(subscribeValue)) {
            endedScene = BaiduTransitHook.SCENE_CAR;
            if ("car".equals(sNavSession.mode)) {
                sNavSession.reset();
            }
        } else if (BaiduTransitHook.SUBSCRIBE_CRUISE.equals(subscribeValue)) {
            endedScene = BaiduTransitHook.SCENE_CRUISE;
            sCruiseSession.reset();
        } else {
            return;
        }

        if (endedScene.equals(sActiveScene)) {
            removeGuideCard(cl, "end:" + subscribeValue);
        }
    }

    private static void removeGuideCard(ClassLoader cl, String reason) {
        final boolean wasInjected = sCardInjected;
        sCardInjected = false;
        sActiveScene = "";
        sLastActiveMs = 0L;
        if (wasInjected) {
            FluidInjector.remove(cl, BaiduTransitHook.BAIDU_MAP_PKG, GUIDE_CARD_ID);
            Log.i(TAG, "[BAIDU_GUIDE_BRIDGE] removed card (" + reason + ")");
        }
    }

    // ==================================================================
    // 场景 1：公交 / 地铁（ExtBusGuideInfo）
    // ==================================================================

    private static void handleBusBroadcast(ClassLoader cl, int type, JSONObject root) {
        if (type == 8 || type == 11 || type == 12) {
            sBusSession.reset();
            if (BaiduTransitHook.SCENE_BUS.equals(sActiveScene)) {
                removeGuideCard(cl, "bus type=" + type);
            }
            return;
        }

        sLastActiveMs = System.currentTimeMillis();

        switch (type) {
            case 1: // NAV_START
                sBusSession.reset();
                NotificationBridge.clearPackage(cl, BaiduTransitHook.BAIDU_MAP_PKG);
                return;
            case 2: // OVERVIEW
                parseOverview(root, sBusSession);
                Log.i(TAG, "[BAIDU_GUIDE_BRIDGE] bus overview steps=" + sBusSession.steps.size());
                return;
            case 3: // BIND_DATA（当前所在站 / 剩余站数 / 进出站口）
                parseBindData(root, sBusSession);
                sBusSession.lastBindMs = System.currentTimeMillis();
                sBusSession.inTransfer = false;
                pushTransitCard(cl, sBusSession, false);
                return;
            case 4: // REALTIME（实时公交/地铁到站）
                parseRealtime(root, sBusSession);
                final boolean ridingRecent = !sBusSession.curStation.isEmpty()
                        && (System.currentTimeMillis() - sBusSession.lastBindMs) < RIDING_PRIORITY_MS;
                if (!ridingRecent) {
                    pushRealtimeCard(cl, sBusSession);
                }
                return;
            case 5: // ETA
                parseEta(root, sBusSession);
                if (sCardInjected && BaiduTransitHook.SCENE_BUS.equals(sActiveScene)
                        && !sBusSession.curStation.isEmpty()) {
                    pushTransitCard(cl, sBusSession, false);
                }
                return;
            case 9: // TRANSFER
                sBusSession.inTransfer = true;
                pushTransitCard(cl, sBusSession, true);
                return;
            case 10: // TRANSFER_END
                sBusSession.inTransfer = false;
                return;
            default:
                return;
        }
    }

    // ==================================================================
    // 场景 2：步行 / 骑行（ExtGuideInfo）
    // ==================================================================

    private static void handleWalkBikeBroadcast(ClassLoader cl, JSONObject root) {
        final String guideInfo = root.optString("guideInfo", "").trim();
        final String disInfo = root.optString("disInfo", "").trim();
        final String nextDisInfo = root.optString("nextDisInfo", "").trim();
        final String timeInfo = root.optString("timeInfo", "").trim();
        final String iconBase64 = root.optString("icon", "").trim();
        final String jumpLink = root.optString("jumpLink", "").trim();
        final int bwalkFlag = root.optInt("bwalkFlag", 0);
        final double rawPercent = root.optDouble("percent", -1.0);

        if (guideInfo.isEmpty() && nextDisInfo.isEmpty() && disInfo.isEmpty()) {
            return;
        }

        final boolean isBike = bwalkFlag != 0 || jumpLink.contains("bikenavi");
        final String mode = isBike ? "bike" : "walk";
        if (!mode.equals(sNavSession.mode)) {
            sNavSession.reset();
            sNavSession.mode = mode;
        }

        sLastActiveMs = System.currentTimeMillis();

        // 主标题：距离下一节点 + 转向指引（避免重复拼接距离）
        final String mainText;
        if (!nextDisInfo.isEmpty() && !guideInfo.isEmpty() && !guideInfo.contains(nextDisInfo)) {
            mainText = nextDisInfo + " " + guideInfo;
        } else if (!guideInfo.isEmpty()) {
            mainText = guideInfo;
        } else {
            mainText = nextDisInfo;
        }

        // 副标题：剩余总距离 + 剩余时间
        final StringBuilder sub = new StringBuilder();
        if (!disInfo.isEmpty()) {
            sub.append(disInfo);
        }
        if (!timeInfo.isEmpty()) {
            if (sub.length() > 0) sub.append(" · ");
            sub.append(timeInfo);
        }
        final String subText = sub.toString();

        // 进度条百分比（兼容 0~1 小数与 0~100 整数）
        int progress = -1;
        if (rawPercent > 0.0) {
            if (rawPercent <= 1.0) {
                progress = (int) Math.round(rawPercent * 100.0);
            } else if (rawPercent <= 100.0) {
                progress = (int) Math.round(rawPercent);
            }
        }

        final String allText = mainText + " " + subText;
        final String distText = !nextDisInfo.isEmpty()
                ? nextDisInfo : FluidTemplateRouter.distanceText(mainText, subText);
        final int meters = FluidTemplateRouter.distanceMeters(
                !nextDisInfo.isEmpty() ? nextDisInfo : mainText, "");
        final int angle = FluidTemplateRouter.turnAngle(guideInfo.isEmpty() ? mainText : guideInfo);
        final boolean offRoute = isOffRouteText(allText);

        final byte[] arrowPng = decodeOrFallbackArrow(iconBase64, guideInfo.isEmpty() ? mainText : guideInfo);
        final byte[] appIcon = FluidInjector.appIconPng(BaiduTransitHook.BAIDU_MAP_PKG);

        final boolean useProgress = progress > 0 && progress <= 100;
        final FluidTemplateSpec spec = new FluidTemplateSpec(
                isBike ? "baidu-bike" : "baidu-walk",
                useProgress ? "center:common" : "center:compat");

        spec.addText("B1", mainText, 0xFFFFFFFF, 0);
        if (!subText.isEmpty()) {
            spec.addText("C2", subText, 0xCCFFFFFF, 0);
            spec.addText("C1", subText, 0xCCFFFFFF, 0);
        }

        final String turnLabel = FluidTemplateRouter.turnLabel(allText);
        spec.indicatorText = !distText.isEmpty() ? shortStr(distText, 8)
                : (!turnLabel.isEmpty() ? turnLabel : shortStr(mainText, 6));
        if (!spec.indicatorText.isEmpty()) {
            spec.addText("B", spec.indicatorText, 0xFFFFFFFF, 0);
        }

        // 详细弧形视窗与简略视窗优先显示真实转向箭头，不前置应用 logo
        spec.suppressArcIcon = true;
        if (arrowPng != null) {
            spec.addImage("D1", arrowPng, false);
            spec.addImage("A", arrowPng, false);
            spec.addImage("A1", arrowPng, false);
        } else if (appIcon != null) {
            spec.addImage("D1", appIcon, false);
            spec.addImage("A1", appIcon, false);
        }

        if (useProgress) {
            final int progColor = isBike ? 0xFF18C964 : 0xFF009DFF;
            final String leftLabel = !subText.isEmpty()
                    ? shortStr(subText, 14) : (isBike ? "骑行中" : "步行中");
            final byte[] d12 = FluidTemplateRouter.drawBadgePng(isBike ? "骑" : "步", progColor, 48);
            spec.process = new FluidTemplateSpec.ProcessSpec(
                    2,
                    progress >= 95 ? 2 : 1,
                    progress,
                    0x33FFFFFF,
                    progColor,
                    d12,
                    new String[]{leftLabel, "目的地"}
            );
            spec.setGradient(0xFF19222C, 0xFF0C1016);
        } else {
            spec.setGradient(isBike ? 0xFF083B22 : 0xFF0A2A36, 0xFF051318);
        }

        spec.legacyB1 = mainText;
        spec.legacyC1 = subText.isEmpty() ? mainText : subText;
        spec.defaultC = mainText;

        final String renderSig = mode + "|" + mainText + "|" + subText + "|" + progress
                + "|" + (iconBase64.isEmpty() ? "" : iconBase64.hashCode());
        pushNavCard(cl, BaiduTransitHook.SCENE_WALK, mainText, subText, spec,
                angle, meters, offRoute, renderSig);
    }

    // ==================================================================
    // 场景 3：驾车导航（ExtCarGuideInfo + ExtCarTrafficInfo）
    // ==================================================================

    private static void handleCarTrafficBroadcast(JSONObject root) {
        final int dir = root.optInt("direction", -1);
        final int color = root.optInt("color", -1);
        final int countdown = root.optInt("countdownTime", -1);
        sNavSession.trafficDir = dir;
        sNavSession.trafficColor = color;
        sNavSession.trafficCountdown = countdown;
        sNavSession.trafficUpdatedMs = System.currentTimeMillis();
    }

    private static void handleCarBroadcast(ClassLoader cl, JSONObject root) {
        final String mainNavInfo = root.optString("mainNavInfo", "").trim();
        final String subNavInfo = root.optString("subNavInfo", "").trim();
        final String distance = root.optString("distance", "").trim();
        final String distanceUnit = root.optString("distanceUnit", "").trim();
        final String operation = root.optString("operation", "").trim();
        final String where = root.optString("where", "").trim();
        final String remainDistance = root.optString("remainDistance", "").trim();
        final String remainDistanceUnit = root.optString("remainDistanceUnit", "").trim();
        final String arriveTime = root.optString("arriveTime", "").trim();
        final String turnImage = root.optString("turnImage", "").trim();

        final String nextDist = distance.isEmpty() ? "" : (distance + distanceUnit);

        // 主标题组装：优先「距离 + 转向 + 路名」，缺失时回退 mainNavInfo
        final StringBuilder titleSb = new StringBuilder();
        if (!nextDist.isEmpty()) {
            titleSb.append(nextDist);
        }
        if (!operation.isEmpty()) {
            if (titleSb.length() > 0) titleSb.append(' ');
            titleSb.append(operation);
        }
        if (!where.isEmpty()) {
            if (titleSb.length() > 0) titleSb.append(' ');
            titleSb.append(where);
        }
        final String mainText;
        if (titleSb.length() > 0) {
            mainText = titleSb.toString();
        } else if (!mainNavInfo.isEmpty()) {
            mainText = mainNavInfo;
        } else {
            return;
        }

        if (!"car".equals(sNavSession.mode)) {
            sNavSession.reset();
            sNavSession.mode = "car";
        }
        sLastActiveMs = System.currentTimeMillis();

        // 副标题：剩余里程 + 预计到达 + 驾车红绿灯倒计时
        final StringBuilder subSb = new StringBuilder();
        if (!remainDistance.isEmpty()) {
            subSb.append("剩").append(remainDistance).append(remainDistanceUnit);
        }
        if (!arriveTime.isEmpty()) {
            if (subSb.length() > 0) subSb.append(" · ");
            subSb.append(arriveTime);
        }
        if (subSb.length() == 0 && !subNavInfo.isEmpty()) {
            subSb.append(subNavInfo);
        }
        final String trafficText = sNavSession.activeTrafficSummary();
        if (!trafficText.isEmpty()) {
            if (subSb.length() > 0) subSb.append(" · ");
            subSb.append(trafficText);
        }
        final String subText = subSb.toString();

        final String maneuverText = !operation.isEmpty() ? operation : (mainNavInfo + " " + mainText);
        final int meters = parseDistanceMeters(distance, distanceUnit, mainText);
        final int angle = FluidTemplateRouter.turnAngle(maneuverText);
        final boolean offRoute = isOffRouteText(mainText + " " + subText + " " + mainNavInfo);

        final byte[] arrowPng = decodeOrFallbackArrow(turnImage, maneuverText);
        final byte[] appIcon = FluidInjector.appIconPng(BaiduTransitHook.BAIDU_MAP_PKG);

        final FluidTemplateSpec spec = new FluidTemplateSpec("baidu-car", "center:compat");
        spec.addText("B1", mainText, 0xFFFFFFFF, 0);
        if (!subText.isEmpty()) {
            spec.addText("C2", subText, 0xCCFFFFFF, 0);
            spec.addText("C1", subText, 0xCCFFFFFF, 0);
        }

        final String turnLabel = FluidTemplateRouter.turnLabel(maneuverText);
        spec.indicatorText = !nextDist.isEmpty() ? shortStr(nextDist, 8)
                : (!turnLabel.isEmpty() ? turnLabel : shortStr(mainText, 6));
        if (!spec.indicatorText.isEmpty()) {
            spec.addText("B", spec.indicatorText, 0xFFFFFFFF, 0);
        }

        spec.suppressArcIcon = true;
        if (arrowPng != null) {
            spec.addImage("D1", arrowPng, false);
            spec.addImage("A", arrowPng, false);
            spec.addImage("A1", arrowPng, false);
        } else if (appIcon != null) {
            spec.addImage("D1", appIcon, false);
            spec.addImage("A1", appIcon, false);
        }

        spec.setGradient(0xFF0A2A36, 0xFF051318);
        spec.legacyB1 = mainText;
        spec.legacyC1 = subText.isEmpty() ? mainText : subText;
        spec.defaultC = mainText;

        final String renderSig = "car|" + mainText + "|" + subText
                + "|" + (turnImage.isEmpty() ? "" : turnImage.hashCode());
        pushNavCard(cl, BaiduTransitHook.SCENE_CAR, mainText, subText, spec,
                angle, meters, offRoute, renderSig);
    }

    // ==================================================================
    // 场景 4：巡航红绿灯（ExtCruiseTrafficLightInfo）
    // ==================================================================

    private static void handleCruiseBroadcast(ClassLoader cl, JSONObject root) {
        // 有主动导航（公交/步行/骑行/驾车）运行时不让巡航红绿灯抢卡
        if (sCardInjected && !sActiveScene.isEmpty()
                && !BaiduTransitHook.SCENE_CRUISE.equals(sActiveScene)
                && isActive()) {
            return;
        }

        final JSONArray lights = root.optJSONArray("lights");
        if (lights == null || lights.length() == 0) {
            sCruiseSession.reset();
            if (BaiduTransitHook.SCENE_CRUISE.equals(sActiveScene)) {
                removeGuideCard(cl, "cruise empty lights");
            }
            return;
        }

        final String roadName = root.optString("roadName", "").trim();
        final StringBuilder titleSb = new StringBuilder();
        int primaryColor = -1;
        int primaryCountdown = -1;
        for (int i = 0; i < lights.length() && i < 2; i++) {
            final JSONObject item = lights.optJSONObject(i);
            if (item == null) {
                continue;
            }
            final int dir = item.optInt("direction", -1);
            final int color = item.optInt("color", -1);
            final int cd = item.optInt("countdownTime", -1);
            final String colorStr = trafficColorLabel(color);
            if (colorStr.isEmpty() && cd <= 0) {
                continue;
            }
            if (primaryColor < 0) {
                primaryColor = color;
                primaryCountdown = cd;
            }
            if (titleSb.length() > 0) {
                titleSb.append(" · ");
            }
            final String dirStr = trafficDirLabel(dir);
            if (!dirStr.isEmpty()) {
                titleSb.append(dirStr).append(' ');
            }
            titleSb.append(colorStr).append("灯");
            if (cd > 0) {
                titleSb.append(' ').append(cd).append("秒");
            }
        }
        if (titleSb.length() == 0) {
            return;
        }

        sLastActiveMs = System.currentTimeMillis();
        final String mainText = titleSb.toString();
        final String subText = !roadName.isEmpty() ? (roadName + " · 巡航红绿灯") : "巡航红绿灯";
        final String renderSig = "cruise|" + mainText + "|" + subText;
        if (renderSig.equals(sCruiseSession.lastRenderSig)
                && BaiduTransitHook.SCENE_CRUISE.equals(sActiveScene)) {
            return;
        }

        final int badgeColor = trafficColorArgb(primaryColor);
        final String glyph = trafficColorLabel(primaryColor);
        final byte[] badgePng = FluidTemplateRouter.drawBadgePng(
                glyph.isEmpty() ? "灯" : glyph, badgeColor, 120);

        final FluidTemplateSpec spec = new FluidTemplateSpec("baidu-cruise", "center:compat");
        spec.addText("B1", mainText, 0xFFFFFFFF, 0);
        spec.addText("C2", subText, 0xCCFFFFFF, 0);
        spec.addText("C1", subText, 0xCCFFFFFF, 0);

        final String arc = (glyph.isEmpty() ? "灯" : glyph)
                + (primaryCountdown > 0 ? (primaryCountdown + "s") : "");
        spec.indicatorText = shortStr(arc, 6);
        spec.addText("B", spec.indicatorText, 0xFFFFFFFF, 0);

        spec.suppressArcIcon = true;
        if (badgePng != null) {
            spec.addImage("D1", badgePng, false);
            spec.addImage("A", badgePng, false);
            spec.addImage("A1", badgePng, false);
        }

        spec.setGradient(primaryColor == 0 ? 0xFF471212 : (primaryColor == 2 ? 0xFF083B22 : 0xFF473308),
                0xFF0A1014);
        spec.legacyB1 = mainText;
        spec.legacyC1 = subText;
        spec.defaultC = mainText;

        final boolean first = !sCardInjected || !BaiduTransitHook.SCENE_CRUISE.equals(sActiveScene);
        if (first) {
            NotificationBridge.clearPackage(cl, BaiduTransitHook.BAIDU_MAP_PKG);
        }
        final int notifyLevel = (first && !sCruiseSession.vibrated) ? 1 : 0;
        if (FluidInjector.inject(cl, BaiduTransitHook.BAIDU_MAP_PKG,
                mainText, subText, spec, GUIDE_CARD_ID, notifyLevel)) {
            sCardInjected = true;
            sActiveScene = BaiduTransitHook.SCENE_CRUISE;
            sCruiseSession.lastRenderSig = renderSig;
            sCruiseSession.vibrated = true;
            Log.i(TAG, "[BAIDU_GUIDE_BRIDGE] pushed cruise: " + mainText
                    + ", vibrate=" + (notifyLevel == 1));
        }
    }

    // ==================================================================
    // 导航推卡 + 200/100/20m 新路段静默吸收震动状态机
    // ==================================================================

    private static void pushNavCard(ClassLoader cl, String scene,
                                    String title, String body,
                                    FluidTemplateSpec spec,
                                    int angle, int meters, boolean offRoute,
                                    String renderSig) {
        if (renderSig.equals(sNavSession.lastRenderSig)
                && sCardInjected && scene.equals(sActiveScene)) {
            return;
        }
        final boolean first = !sCardInjected || !scene.equals(sActiveScene);
        if (first) {
            NotificationBridge.clearPackage(cl, BaiduTransitHook.BAIDU_MAP_PKG);
        }
        final int bucket = FluidTemplateRouter.navDistanceBucket(meters);
        final boolean shouldVibrate = evaluateNavVibration(first, angle, meters, bucket, offRoute);
        final int notifyLevel = shouldVibrate ? 1 : 0;

        if (FluidInjector.inject(cl, BaiduTransitHook.BAIDU_MAP_PKG,
                title, body, spec, GUIDE_CARD_ID, notifyLevel)) {
            sCardInjected = true;
            sActiveScene = scene;
            sNavSession.lastRenderSig = renderSig;
            Log.i(TAG, "[BAIDU_GUIDE_BRIDGE] pushed scene=" + spec.sceneName
                    + ", title=" + title + ", vibrate=" + shouldVibrate
                    + " (meters=" + meters + ", bucket=" + bucket + ")");
        }
    }

    private static boolean evaluateNavVibration(boolean first, int angle, int meters,
                                                int bucket, boolean offRoute) {
        if (first || !sNavSession.hasState) {
            sNavSession.hasState = true;
            sNavSession.lastAngle = angle;
            sNavSession.lastMeters = meters;
            sNavSession.lastBucket = bucket;
            sNavSession.lastOffRoute = offRoute;
            return first || offRoute;
        }
        final boolean enteredOffRoute = offRoute && !sNavSession.lastOffRoute;
        sNavSession.lastOffRoute = offRoute;
        if (enteredOffRoute) {
            sNavSession.lastAngle = angle;
            if (meters >= 0) {
                sNavSession.lastMeters = meters;
            }
            sNavSession.lastBucket = bucket;
            return true;
        }

        final boolean angleChanged = angle != sNavSession.lastAngle;
        final boolean distanceJumpedUp = meters >= 0
                && sNavSession.lastMeters >= 0
                && meters > sNavSession.lastMeters + 30;
        if (angleChanged || distanceJumpedUp) {
            // 新路段静默吸收起始档位
            sNavSession.lastAngle = angle;
            if (meters >= 0) {
                sNavSession.lastMeters = meters;
            }
            sNavSession.lastBucket = bucket;
            return false;
        }
        if (meters >= 0) {
            sNavSession.lastMeters = meters;
        }
        if (bucket > sNavSession.lastBucket) {
            sNavSession.lastBucket = bucket;
            return true;
        }
        return false;
    }

    // ==================================================================
    // 公交 / 地铁解析与推卡
    // ==================================================================

    private static void parseOverview(JSONObject root, TransitSession session) {
        final JSONObject overview = root.optJSONObject("overviewInfo");
        if (overview == null) {
            return;
        }
        final JSONObject route = overview.optJSONObject("route");
        if (route == null) {
            return;
        }
        final JSONArray stepsArr = route.optJSONArray("steps");
        if (stepsArr == null) {
            return;
        }
        session.steps.clear();
        for (int i = 0; i < stepsArr.length(); i++) {
            final Object item = stepsArr.opt(i);
            if (item instanceof JSONObject) {
                addStepIfVehicle((JSONObject) item, session.steps);
            } else if (item instanceof JSONArray) {
                final JSONArray sub = (JSONArray) item;
                for (int j = 0; j < sub.length(); j++) {
                    final JSONObject obj = sub.optJSONObject(j);
                    if (obj != null) {
                        addStepIfVehicle(obj, session.steps);
                    }
                }
            }
        }
    }

    private static void addStepIfVehicle(JSONObject stepObj, List<StepInfo> out) {
        final StepInfo info = new StepInfo();
        final JSONObject vehicle = stepObj.optJSONObject("vehicle");
        if (vehicle != null) {
            info.lineName = vehicle.optString("name", "").trim();
            info.startName = vehicle.optString("start_name", "").trim();
            info.endName = vehicle.optString("end_name", "").trim();
            info.stopNum = vehicle.optInt("stop_num", -1);
            final int vType = vehicle.optInt("type", -1);
            info.isSubway = vType == 1
                    || info.lineName.contains("地铁")
                    || info.lineName.contains("号线")
                    || info.lineName.contains("轻轨");
        }
        out.add(info);
    }

    private static void parseBindData(JSONObject root, TransitSession session) {
        final JSONObject bind = root.optJSONObject("extBindDataInfo");
        if (bind == null) {
            return;
        }
        final int idx = bind.optInt("step_index", -1);
        if (idx >= 0) {
            session.stepIndex = idx;
        }
        if (bind.has("remain_station_num")) {
            session.remainStations = bind.optInt("remain_station_num", session.remainStations);
        }
        final String dis = bind.optString("remain_dis_in_step", "").trim();
        if (!dis.isEmpty()) {
            session.remainDis = dis;
        }
        final JSONObject st = bind.optJSONObject("station_info");
        if (st != null) {
            String cur = st.optString("currentStationName", "").trim();
            if (cur.isEmpty()) {
                cur = st.optString("name", "").trim();
            }
            if (!cur.isEmpty()) {
                session.curStation = cur;
            }
            final String next = st.optString("nextStationName", "").trim();
            if (!next.isEmpty()) {
                session.nextStation = next;
            }
            session.bindStatus = st.optString("bindStatus", "").trim();
            if (st.has("isSubway")) {
                session.isSubway = st.optBoolean("isSubway", session.isSubway);
            }
            session.entrancePort = st.optString("entrancePort", "").trim();
            session.exitPort = st.optString("exitPort", "").trim();
        }
    }

    private static void parseRealtime(JSONObject root, TransitSession session) {
        final JSONArray list = root.optJSONArray("extRealtimeInfoList");
        if (list == null || list.length() == 0) {
            return;
        }
        final JSONObject item = list.optJSONObject(0);
        if (item == null) {
            return;
        }
        final String line = item.optString("line_name", "").trim();
        if (!line.isEmpty()) {
            session.rtLineName = line;
        }
        final String st = item.optString("station_name", "").trim();
        if (!st.isEmpty()) {
            session.rtStationName = st;
        }
        if (item.has("remain_station_num")) {
            session.rtRemainStations = item.optInt("remain_station_num", -1);
        }
        if (item.has("remain_time")) {
            session.rtRemainSec = item.optInt("remain_time", -1);
        }
        session.rtEtwText = item.optString("etw_text", "").trim();
    }

    private static void parseEta(JSONObject root, TransitSession session) {
        final JSONObject eta = root.optJSONObject("extEtaInfo");
        if (eta == null) {
            return;
        }
        final String text = eta.optString("eta_text",
                eta.optString("text", "")).trim();
        if (!text.isEmpty()) {
            session.etaText = text;
            return;
        }
        final int remainSec = eta.optInt("remain_time", -1);
        if (remainSec > 0) {
            final int mins = Math.max(1, (remainSec + 30) / 60);
            session.etaText = "预计" + mins + "分钟";
        }
    }

    private static void pushTransitCard(ClassLoader cl, TransitSession s, boolean isTransferEvent) {
        final StepInfo curStep = s.currentStep();
        final StepInfo nextStep = s.nextTransitStep();
        final boolean isSubway = s.isSubway || (curStep != null && curStep.isSubway);
        final int lineColor = isSubway ? 0xFF18C964 : 0xFF009DFF;
        final String lineName = (curStep != null && !curStep.lineName.isEmpty())
                ? curStep.lineName : (isSubway ? "地铁" : "公交");
        final String endName = (curStep != null && !curStep.endName.isEmpty())
                ? curStep.endName : (nextStep != null ? "换乘站" : "下车站");
        final boolean hasTransfer = nextStep != null;

        final byte[] appIcon = FluidInjector.appIconPng(BaiduTransitHook.BAIDU_MAP_PKG);
        final byte[] icon = appIcon != null
                ? appIcon : FluidTemplateRouter.drawBadgePng(isSubway ? "铁" : "公", lineColor, 120);

        final boolean isArrived = !isTransferEvent && (s.remainStations == 0
                || s.bindStatus.contains("ARRIVE") || s.bindStatus.contains("到站")
                || s.bindStatus.contains("下车"));

        final FluidTemplateSpec spec;
        final String title;
        final String body;
        final int vibFp;

        if (isTransferEvent) {
            spec = new FluidTemplateSpec("transit-arrive", "center:public-transit-arrive");
            final String nextLine = nextStep != null ? nextStep.lineName : "";
            final String statusText = nextLine.isEmpty() ? "请准备换乘" : ("换乘 " + nextLine);
            final String mainTitle = !s.curStation.isEmpty() ? s.curStation : endName;
            title = mainTitle + " " + statusText;
            body = !s.entrancePort.isEmpty() ? ("进站口 " + s.entrancePort)
                    : (!s.exitPort.isEmpty() ? ("出站口 " + s.exitPort) : statusText);

            spec.addSpanText("B1", mainTitle + " 换乘", Arrays.asList(
                    new FluidTemplateSpec.SpanItem(" 换乘 ", 0xFFFFFFFF, 0xFFFF9800),
                    new FluidTemplateSpec.SpanItem(" " + mainTitle, 0xFFFFFFFF, 0)
            ));
            spec.addText("C2", statusText, 0xFFFFD166, 0);
            spec.addText("C1", body, 0xCCFFFFFF, 0);
            spec.indicatorText = shortStr(mainTitle, 6);
            spec.addText("B", spec.indicatorText, 0xFFFFFFFF, 0);
            spec.addText("B0", "换乘", 0xFFFFD166, 0);
            spec.addImage("D1", icon, false);
            spec.addImage("A1", icon, false);
            spec.setGradient(0xFF472B08, 0xFF1A1105);
            spec.legacyB1 = title;
            spec.legacyC1 = body;
            spec.defaultC = title;
            vibFp = 8300 + Math.max(0, s.stepIndex);
        } else if (isArrived) {
            spec = new FluidTemplateSpec("transit-arrive", "center:public-transit-arrive");
            final String mainTitle = !s.curStation.isEmpty() ? s.curStation : endName;
            final String statusText = !s.exitPort.isEmpty()
                    ? ("已到站 · " + s.exitPort) : "已到站 · 请下车";
            title = lineName + " " + mainTitle;
            body = statusText;

            spec.addSpanText("B1", title, Arrays.asList(
                    new FluidTemplateSpec.SpanItem(" " + lineName + " ", 0xFFFFFFFF, lineColor),
                    new FluidTemplateSpec.SpanItem(" " + mainTitle, 0xFFFFFFFF, 0)
            ));
            spec.addText("C2", statusText, 0xFF66E0A3, 0);
            spec.addText("C1", statusText, 0xCCFFFFFF, 0);
            spec.indicatorText = shortStr(lineName, 6);
            spec.addText("B", spec.indicatorText, 0xFFFFFFFF, 0);
            spec.addText("B0", "已到站", 0xFF66E0A3, 0);
            spec.addImage("D1", icon, false);
            spec.addImage("A1", icon, false);
            spec.setGradient(isSubway ? 0xFF083B22 : 0xFF072D4A, 0xFF05131E);
            spec.legacyB1 = title;
            spec.legacyC1 = statusText;
            spec.defaultC = title;
            vibFp = 8200;
        } else {
            spec = new FluidTemplateSpec("public-transit", "center:public-transit1");
            final String curNode = !s.curStation.isEmpty() ? s.curStation : lineName;
            final String midNode = !s.nextStation.isEmpty() ? s.nextStation : endName;
            final String remainLabel = s.remainStations > 0 ? ("剩" + s.remainStations + "站") : "";
            final String headerRight = !remainLabel.isEmpty()
                    ? (remainLabel + " · 下站" + shortStr(midNode, 6))
                    : ("下一站 " + shortStr(midNode, 8));
            title = lineName + " " + headerRight;

            final StringBuilder sub = new StringBuilder();
            if (!s.curStation.isEmpty()) {
                sub.append("当前 ").append(s.curStation);
            }
            if (!s.exitPort.isEmpty()) {
                if (sub.length() > 0) sub.append(" · ");
                sub.append(s.exitPort);
            } else if (!s.etaText.isEmpty()) {
                if (sub.length() > 0) sub.append(" · ");
                sub.append(s.etaText);
            }
            body = sub.length() > 0 ? sub.toString() : (curNode + " → " + endName);

            spec.addSpanText("B1", title, Arrays.asList(
                    new FluidTemplateSpec.SpanItem(" " + lineName + " ", 0xFFFFFFFF, lineColor),
                    new FluidTemplateSpec.SpanItem(" " + headerRight, 0xFFFFFFFF, 0)
            ));
            spec.addText("C1", body, 0xCCFFFFFF, 0);
            spec.addText("C2", body, 0xCCFFFFFF, 0);

            // 真实站点进度条：当前站 → 下一站 → 下车站/换乘站
            final String[] nodes;
            final int[] colors;
            final boolean[] transfers;
            final int[] types;
            if (midNode.equals(endName)) {
                nodes = new String[]{shortStr(curNode, 6), shortStr(endName, 6)};
                colors = new int[]{lineColor, lineColor};
                transfers = new boolean[]{false, hasTransfer};
                types = new int[]{0, 2};
            } else {
                nodes = new String[]{shortStr(curNode, 6), shortStr(midNode, 6), shortStr(endName, 6)};
                colors = new int[]{lineColor, lineColor, lineColor};
                transfers = new boolean[]{false, false, hasTransfer};
                types = new int[]{0, 1, 2};
            }
            final boolean isAtStation = s.bindStatus.isEmpty()
                    || s.bindStatus.contains("IN") || s.bindStatus.contains("AT")
                    || s.bindStatus.contains("停靠");
            spec.transitProcess = new FluidTemplateSpec.TransitProcessSpec(
                    nodes, colors, transfers, types, 0, isAtStation, hasTransfer);

            spec.indicatorText = shortStr(lineName, 6);
            spec.addText("B", spec.indicatorText, 0xFFFFFFFF, 0);
            final String rightArc = !remainLabel.isEmpty() ? remainLabel : shortStr(midNode, 6);
            if (!rightArc.isEmpty() && !rightArc.equals(spec.indicatorText)) {
                spec.addText("B0", rightArc, 0xFF66E0A3, 0);
            }

            spec.addImage("D1", icon, false);
            spec.addImage("A1", icon, false);
            spec.setGradient(isSubway ? 0xFF083B22 : 0xFF072D4A, 0xFF05131E);
            spec.legacyB1 = title;
            spec.legacyC1 = body;
            spec.defaultC = title;
            vibFp = transitVibFp(s.remainStations);
        }

        injectBusIfChanged(cl, s, title, body, spec, vibFp);
    }

    private static void pushRealtimeCard(ClassLoader cl, TransitSession s) {
        if (s.rtLineName.isEmpty() && s.rtRemainStations < 0 && s.rtEtwText.isEmpty()) {
            return;
        }
        final boolean isSubway = s.rtLineName.contains("地铁")
                || s.rtLineName.contains("号线") || s.rtLineName.contains("轻轨");
        final int lineColor = isSubway ? 0xFF18C964 : 0xFF009DFF;
        final String routeLabel = !s.rtLineName.isEmpty() ? s.rtLineName : "实时公交";
        final String etaLabel;
        if (s.rtRemainStations == 0) {
            etaLabel = "即将进站";
        } else if (s.rtRemainStations > 0) {
            final int mins = s.rtRemainSec > 0 ? Math.max(1, (s.rtRemainSec + 30) / 60) : -1;
            etaLabel = s.rtRemainStations + "站" + (mins > 0 ? (" · " + mins + "分") : "");
        } else if (!s.rtEtwText.isEmpty()) {
            etaLabel = s.rtEtwText;
        } else {
            etaLabel = "候车中";
        }
        final String dirText = !s.rtStationName.isEmpty()
                ? ("候车站 " + s.rtStationName) : (!s.rtEtwText.isEmpty() ? s.rtEtwText : "实时公交");

        final FluidTemplateSpec spec = new FluidTemplateSpec(
                "realtime-vehicle", "center:realtime_vehicle_arrival");
        spec.addSpanText("B1", routeLabel, Arrays.asList(
                new FluidTemplateSpec.SpanItem(" " + routeLabel + " ", 0xFFFFFFFF, lineColor)
        ));
        spec.addText("C2", dirText, 0xCCFFFFFF, 0);
        spec.addText("C4", etaLabel, 0xFF66E0A3, 0);
        spec.addText("C5", !s.rtEtwText.isEmpty() ? s.rtEtwText : dirText, 0xB3FFFFFF, 0);
        spec.addText("G5", "实时", 0xFFFFFFFF, lineColor);
        spec.addText("C1", etaLabel + " " + dirText, 0xCCFFFFFF, 0);

        final String rightArc = s.rtRemainStations == 0 ? "进站"
                : (s.rtRemainStations > 0 ? (s.rtRemainStations + "站") : shortStr(etaLabel, 6));
        spec.indicatorText = shortStr(routeLabel, 6);
        spec.addText("B", spec.indicatorText, 0xFFFFFFFF, 0);
        if (!rightArc.isEmpty() && !rightArc.equals(spec.indicatorText)) {
            spec.addText("B0", rightArc, 0xFF66E0A3, 0);
        }

        final byte[] appIcon = FluidInjector.appIconPng(BaiduTransitHook.BAIDU_MAP_PKG);
        final byte[] icon = appIcon != null
                ? appIcon : FluidTemplateRouter.drawBadgePng(isSubway ? "铁" : "公", lineColor, 120);
        spec.addImage("D1", icon, false);
        spec.addImage("A1", icon, false);
        spec.setGradient(0xFF072D4A, 0xFF05131E);
        spec.legacyB1 = routeLabel + " " + etaLabel;
        spec.legacyC1 = dirText;
        spec.defaultC = spec.legacyB1;

        injectBusIfChanged(cl, s, spec.legacyB1, dirText, spec, transitVibFp(s.rtRemainStations));
    }

    private static void injectBusIfChanged(ClassLoader cl, TransitSession s,
                                           String title, String body,
                                           FluidTemplateSpec spec, int vibFp) {
        final String renderSig = spec.keyTypes + "|" + title + "|" + body + "|" + spec.indicatorText
                + "|" + s.remainStations + "|" + s.rtRemainStations;
        if (renderSig.equals(s.lastRenderSig)
                && sCardInjected && BaiduTransitHook.SCENE_BUS.equals(sActiveScene)) {
            return;
        }
        final boolean first = !sCardInjected || !BaiduTransitHook.SCENE_BUS.equals(sActiveScene);
        if (first) {
            NotificationBridge.clearPackage(cl, BaiduTransitHook.BAIDU_MAP_PKG);
        }
        final boolean vibChanged = !first && vibFp != s.lastVibFp && vibFp != 8100;
        final int notifyLevel = (first || vibChanged) ? 1 : 0;

        if (FluidInjector.inject(cl, BaiduTransitHook.BAIDU_MAP_PKG,
                title, body, spec, GUIDE_CARD_ID, notifyLevel)) {
            sCardInjected = true;
            sActiveScene = BaiduTransitHook.SCENE_BUS;
            s.lastVibFp = vibFp;
            s.lastRenderSig = renderSig;
            Log.i(TAG, "[BAIDU_GUIDE_BRIDGE] pushed scene=" + spec.sceneName
                    + ", title=" + title + ", vibrate=" + (notifyLevel == 1)
                    + " (remain=" + s.remainStations + ", rtRemain=" + s.rtRemainStations + ")");
        }
    }

    // ==================================================================
    // 工具方法
    // ==================================================================

    private static byte[] decodeOrFallbackArrow(String base64, String fallbackText) {
        if (base64 != null && !base64.isEmpty()) {
            if (base64.equals(sNavSession.lastIconBase64) && sNavSession.lastIconPng != null) {
                return sNavSession.lastIconPng;
            }
            try {
                final byte[] raw = Base64.decode(base64, Base64.DEFAULT);
                if (raw != null && raw.length > 0) {
                    final Bitmap bmp = BitmapFactory.decodeByteArray(raw, 0, raw.length);
                    if (bmp != null) {
                        final byte[] png = normalizeIconPng(bmp);
                        bmp.recycle();
                        if (png != null && png.length > 0) {
                            sNavSession.lastIconBase64 = base64;
                            sNavSession.lastIconPng = png;
                            return png;
                        }
                    }
                }
            } catch (Throwable t) {
                Log.w(TAG, "[BAIDU_GUIDE_BRIDGE] decode turn icon failed: " + t.getClass().getSimpleName());
            }
        }
        return FluidTemplateRouter.turnArrowPng(fallbackText);
    }

    private static byte[] normalizeIconPng(Bitmap bmp) {
        final int w = bmp.getWidth();
        final int h = bmp.getHeight();
        if (w <= 0 || h <= 0) {
            return null;
        }
        final Bitmap target;
        if (w > 120 || h > 120) {
            final float scale = 120f / Math.max(w, h);
            target = Bitmap.createScaledBitmap(
                    bmp, Math.max(1, Math.round(w * scale)), Math.max(1, Math.round(h * scale)), true);
        } else {
            target = bmp;
        }
        try {
            final ByteArrayOutputStream out = new ByteArrayOutputStream();
            target.compress(Bitmap.CompressFormat.PNG, 100, out);
            return out.toByteArray();
        } finally {
            if (target != bmp) {
                target.recycle();
            }
        }
    }

    private static int parseDistanceMeters(String distance, String unit, String fallbackText) {
        if (distance != null && !distance.isEmpty()) {
            try {
                final double val = Double.parseDouble(distance.trim());
                final String u = unit == null ? "" : unit.trim();
                if ("公里".equals(u) || "千米".equals(u) || "km".equalsIgnoreCase(u)) {
                    return (int) Math.round(val * 1000.0);
                }
                return (int) Math.round(val);
            } catch (Throwable ignored) {
            }
        }
        return FluidTemplateRouter.distanceMeters(fallbackText, "");
    }

    private static boolean isOffRouteText(String text) {
        if (text == null || text.isEmpty()) {
            return false;
        }
        return text.contains("偏航") || text.contains("偏离")
                || text.contains("重新规划") || text.contains("重新算路");
    }

    private static String trafficDirLabel(int dir) {
        switch (dir) {
            case 0:
                return "直行";
            case 1:
                return "左转";
            case 2:
                return "右转";
            case 3:
                return "掉头";
            default:
                return "";
        }
    }

    private static String trafficColorLabel(int color) {
        switch (color) {
            case 0:
                return "红";
            case 1:
                return "黄";
            case 2:
                return "绿";
            default:
                return "";
        }
    }

    private static int trafficColorArgb(int color) {
        switch (color) {
            case 0:
                return 0xFFE53935;
            case 1:
                return 0xFFFFB300;
            case 2:
                return 0xFF18C964;
            default:
                return 0xFF009DFF;
        }
    }

    private static int transitVibFp(int remainStations) {
        if (remainStations == 0) {
            return 8200;
        }
        if (remainStations == 1) {
            return 8101;
        }
        if (remainStations == 2) {
            return 8102;
        }
        return 8100;
    }

    private static String shortStr(String s, int maxChars) {
        if (s == null) {
            return "";
        }
        final String t = s.trim();
        return t.length() <= maxChars ? t : t.substring(0, maxChars);
    }
}

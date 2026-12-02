package io.github.endlessworld.ohealthfluid;

import android.app.Application;
import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;
import android.content.IntentFilter;
import android.graphics.Bitmap;
import android.graphics.BitmapFactory;
import android.os.Build;
import android.os.Handler;
import android.os.Looper;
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
 *       区分步行衔接段与乘车段、严格判定下车站到达，剩余 2/1/0 站及换乘精准震动；</li>
 *   <li><b>步行/骑行（{@code walk}）</b>：始终使用 {@code center:common} + 2 段进度条
 *       （白轮廓步行/骑行 {@code D12} 图标 + 左下剩余距离/时间 + 右下「目的地」），
 *       解码真实转向箭头，接入 200/100/20m 路段震动状态机；</li>
 *   <li><b>驾车导航（{@code car} + {@code car_traffic}）</b>：同样使用 {@code center:common} + 2 段进度条
 *       （白轮廓驾车 {@code D12} 图标 + 实时计算行程进度 + 左下剩余里程/到达时间 + 右下「目的地」），
 *       解码真实转向箭头并融合驾车红绿灯倒计时；</li>
 *   <li><b>巡航红绿灯（{@code cruise}）</b>：无主动导航时展示前方路口红绿灯倒计时与路名。</li>
 * </ul>
 */
final class BaiduTransitBridge {

    private static final String TAG = "OHealthFluidUnlock";

    /** 专用于百度地图结构化实时引导的稳定卡片 id（全场景复用单卡，避免残留双卡）。 */
    private static final int GUIDE_CARD_ID = 0x54524E53;
    private static final long ACTIVE_TIMEOUT_MS = 120_000L;
    private static final long ONGOING_REMOVED_GRACE_MS = 1_500L;
    private static final long CAR_PUSH_COALESCE_MS = 900L;
    private static final long RIDING_PRIORITY_MS = 20_000L;
    private static final long CAR_TRAFFIC_TTL_MS = 15_000L;

    private static final AtomicBoolean REGISTERED = new AtomicBoolean(false);
    private static volatile ClassLoader sClassLoader;
    private static final Handler MAIN_HANDLER = new Handler(Looper.getMainLooper());
    private static Runnable sRemovalGraceTask;
    private static Runnable sCarCoalesceTask;
    private static long sLastCarPushMs = 0L;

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
        int stepType = -1;
        boolean isSubway = false;
    }

    private static final class TransitSession {
        final List<StepInfo> steps = new ArrayList<>();
        int stepIndex = -1;
        int stepType = -1;
        int remainStations = -1;
        int maxRemainInStep = -1;
        boolean isStartPoint = false;
        boolean isEndPoint = false;
        boolean isFinalStep = false;
        String startPointName = "";
        String endPointName = "";
        String remainDis = "";
        String totalDis = "";
        String totalDur = "";
        String curStation = "";
        String nextStation = "";
        String bindStatus = "";
        boolean isSubway = false;
        String entrancePort = "";
        String exitPort = "";
        String etaText = "";
        boolean inTransfer = false;
        long lastBindMs = 0L;

        // 换乘步行/骑行引导信息（type=9 transferWalkBikeInfo）
        String transferGuideInfo = "";
        String transferDisInfo = "";
        String transferNextDisInfo = "";
        String transferTimeInfo = "";
        String transferIconBase64 = "";
        int transferBwalkFlag = 0;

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
            stepType = -1;
            remainStations = -1;
            maxRemainInStep = -1;
            isStartPoint = false;
            isEndPoint = false;
            isFinalStep = false;
            startPointName = "";
            endPointName = "";
            remainDis = "";
            totalDis = "";
            totalDur = "";
            curStation = "";
            nextStation = "";
            bindStatus = "";
            isSubway = false;
            entrancePort = "";
            exitPort = "";
            etaText = "";
            inTransfer = false;
            lastBindMs = 0L;
            transferGuideInfo = "";
            transferDisInfo = "";
            transferNextDisInfo = "";
            transferTimeInfo = "";
            transferIconBase64 = "";
            transferBwalkFlag = 0;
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
            return null;
        }

        StepInfo firstTransitStep() {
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

        StepInfo prevTransitStep() {
            final int end = Math.min(steps.size() - 1, stepIndex - 1);
            for (int i = end; i >= 0; i--) {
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

        // 驾车行程总距离基线（用于计算 0~100% 实时进度条）
        int initialRemainMeters = -1;
        int lastProgress = 0;

        // 驾车实时红绿灯缓存 + 最近一次驾车导航原始 JSON（红绿灯秒数刷新时原地重绘）
        int trafficDir = -1;
        int trafficColor = -1;
        int trafficCountdown = -1;
        long trafficUpdatedMs = 0L;
        JSONObject lastCarRoot = null;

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
            initialRemainMeters = -1;
            lastProgress = 0;
            trafficDir = -1;
            trafficColor = -1;
            trafficCountdown = -1;
            trafficUpdatedMs = 0L;
            lastCarRoot = null;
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
            return d + c + "灯" + trafficCountdown + "秒";
        }

        /** 若当前处于有效红灯（color==1）倒计时，返回剩余秒数，否则返回 0。 */
        int activeRedLightSeconds() {
            if (trafficColor != 1 || trafficCountdown <= 0
                    || (System.currentTimeMillis() - trafficUpdatedMs) > CAR_TRAFFIC_TTL_MS) {
                return 0;
            }
            return trafficCountdown;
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

    static boolean isActive() {
        final long ts = sLastActiveMs;
        return ts > 0L && (System.currentTimeMillis() - ts) < ACTIVE_TIMEOUT_MS;
    }

    /**
     * 当系统通知栏移除百度地图的常驻/前台导航通知时调用（典型场景：用户在后台划掉或强停百度地图）。
     * 等待短暂宽限期（1.5s），若期间未再收到任何百度地图新广播，则立即撤掉手表流体云卡片，避免残留僵尸卡。
     */
    static void onBaiduOngoingNotificationRemoved(ClassLoader cl) {
        final long removedAt = System.currentTimeMillis();
        synchronized (LOCK) {
            if (!sCardInjected) {
                return;
            }
            if (sRemovalGraceTask != null) {
                MAIN_HANDLER.removeCallbacks(sRemovalGraceTask);
            }
            final ClassLoader targetCl = cl != null ? cl : sClassLoader;
            sRemovalGraceTask = () -> {
                synchronized (LOCK) {
                    sRemovalGraceTask = null;
                    if (sCardInjected && sLastActiveMs <= removedAt) {
                        sBusSession.reset();
                        sNavSession.reset();
                        sCruiseSession.reset();
                        removeGuideCard(targetCl, "baidu-app-closed");
                    }
                }
            };
            MAIN_HANDLER.postDelayed(sRemovalGraceTask, ONGOING_REMOVED_GRACE_MS);
        }
    }

    private static void cancelRemovalGrace() {
        if (sRemovalGraceTask != null) {
            MAIN_HANDLER.removeCallbacks(sRemovalGraceTask);
            sRemovalGraceTask = null;
        }
    }

    private static void cancelCarCoalesce() {
        if (sCarCoalesceTask != null) {
            MAIN_HANDLER.removeCallbacks(sCarCoalesceTask);
            sCarCoalesceTask = null;
        }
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
                        handleCarTrafficBroadcast(cl, new JSONObject(json));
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
        if (BaiduTransitHook.END_ALL.equals(subscribeValue)) {
            sBusSession.reset();
            sNavSession.reset();
            sCruiseSession.reset();
            removeGuideCard(cl, "service-destroy");
            return;
        }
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
        cancelRemovalGrace();
        cancelCarCoalesce();
        sLastCarPushMs = 0L;
        final boolean wasInjected = sCardInjected;
        sCardInjected = false;
        sActiveScene = "";
        sLastActiveMs = 0L;
        if (wasInjected && cl != null) {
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
                final StepInfo cur = sBusSession.currentStep();
                final boolean onTransitStep = cur != null && !cur.lineName.isEmpty()
                        && !sBusSession.isStartPoint;
                final boolean ridingRecent = onTransitStep && !sBusSession.curStation.isEmpty()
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
            case 9: // TRANSFER（换乘提示 + transferWalkBikeInfo 换乘步行/骑行引导）
                sBusSession.inTransfer = true;
                parseBindData(root, sBusSession);
                parseTransferWalkBike(root, sBusSession);
                pushTransitCard(cl, sBusSession, true);
                return;
            case 10: // TRANSFER_END
                sBusSession.inTransfer = false;
                sBusSession.transferGuideInfo = "";
                sBusSession.transferDisInfo = "";
                sBusSession.transferNextDisInfo = "";
                sBusSession.transferTimeInfo = "";
                sBusSession.transferIconBase64 = "";
                sBusSession.transferBwalkFlag = 0;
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

        // 按手表原生导航卡片双行拆分：
        //   B1 = 距离 + 转向动作（如 "23米后左转"）
        //   C1/C2 = 目标道路/补充指引（如 "到马路斜对面"）
        final String[] lines = splitNavTwoLines(nextDisInfo, guideInfo);
        final String line1 = lines[0];
        final String line2 = lines[1];

        // 底部进度条左侧文案：剩余距离 + 剩余时间（如 "剩余2km，约9分钟"）
        final String remainSummary = buildRemainSummary(disInfo, timeInfo, isBike ? "骑行导航中" : "步行导航中");

        // 进度条百分比（0~100；起步 0% 同样显示 2 节点进度条，与手表原生效果一致）
        int progress = sNavSession.lastProgress;
        if (rawPercent > 0.0) {
            if (rawPercent <= 1.0) {
                progress = clampPercent((int) Math.round(rawPercent * 100.0));
            } else if (rawPercent <= 100.0) {
                progress = clampPercent((int) Math.round(rawPercent));
            }
            sNavSession.lastProgress = progress;
        } else {
            // 若 rawPercent 尚未上报或为 0，则按剩余总距离动态估算进度
            final int curRemainMeters = FluidTemplateRouter.distanceMeters(disInfo, "");
            if (curRemainMeters > 0) {
                if (sNavSession.initialRemainMeters <= 0
                        || curRemainMeters > sNavSession.initialRemainMeters) {
                    sNavSession.initialRemainMeters = curRemainMeters;
                }
                if (sNavSession.initialRemainMeters > 0) {
                    progress = clampPercent((int) Math.round(
                            (sNavSession.initialRemainMeters - curRemainMeters) * 100.0
                                    / sNavSession.initialRemainMeters));
                    sNavSession.lastProgress = progress;
                }
            }
        }

        final String allText = line1 + " " + line2 + " " + guideInfo;
        final String distText = !nextDisInfo.isEmpty()
                ? nextDisInfo : FluidTemplateRouter.distanceText(line1, guideInfo);
        final int meters = FluidTemplateRouter.distanceMeters(
                !nextDisInfo.isEmpty() ? nextDisInfo : line1, "");
        final int angle = FluidTemplateRouter.turnAngle(guideInfo.isEmpty() ? line1 : guideInfo);
        final boolean offRoute = isOffRouteText(allText);

        final byte[] arrowPng = decodeOrFallbackArrow(iconBase64, guideInfo.isEmpty() ? line1 : guideInfo);
        final byte[] appIcon = FluidInjector.appIconPng(BaiduTransitHook.BAIDU_MAP_PKG);

        final FluidTemplateSpec spec = build2NodeNavSpec(
                isBike ? "baidu-bike" : "baidu-walk",
                mode,
                line1,
                line2,
                remainSummary,
                distText,
                allText,
                arrowPng,
                appIcon,
                progress,
                0xFF2B8CFF,
                0
        );

        final String renderSig = mode + "|" + line1 + "|" + line2 + "|" + remainSummary
                + "|" + progress
                + "|" + (iconBase64.isEmpty() ? "" : iconBase64.hashCode());
        pushNavCard(cl, BaiduTransitHook.SCENE_WALK, line1,
                line2.isEmpty() ? remainSummary : line2, spec,
                angle, meters, offRoute, renderSig);
    }

    // ==================================================================
    // 场景 3：驾车导航（ExtCarGuideInfo + ExtCarTrafficInfo）— 原生 2 段进度条样式
    // ==================================================================

    private static void handleCarTrafficBroadcast(ClassLoader cl, JSONObject root) {
        final int dir = root.optInt("direction", -1);
        final int color = root.optInt("color", -1);
        final int countdown = root.optInt("countdownTime", -1);
        final boolean changed = dir != sNavSession.trafficDir
                || color != sNavSession.trafficColor
                || countdown != sNavSession.trafficCountdown;
        sNavSession.trafficDir = dir;
        sNavSession.trafficColor = color;
        sNavSession.trafficCountdown = countdown;
        sNavSession.trafficUpdatedMs = System.currentTimeMillis();

        // 红绿灯倒计时变化时，若当前正处于驾车导航，合并到驾车推卡节流窗口内重绘，
        // 避免 ExtCarGuideInfo 与 ExtCarTrafficInfo 毫秒级连发压爆手表指示窗刷新队列。
        if (changed && BaiduTransitHook.SCENE_CAR.equals(sActiveScene)
                && sNavSession.lastCarRoot != null) {
            handleCarBroadcast(cl, sNavSession.lastCarRoot, false);
        }
    }

    private static void handleCarBroadcast(ClassLoader cl, JSONObject root) {
        handleCarBroadcast(cl, root, false);
    }

    private static void handleCarBroadcast(ClassLoader cl, JSONObject root, boolean fromCoalesce) {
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

        // 双行拆分：
        //   B1 = 距离 + 转向动作（如 "200米后左转"）
        //   C1/C2 = 目标道路 + 实时红绿灯（如 "进入解放路 · 红灯25秒"）
        final String line1;
        String line2;
        if (!nextDist.isEmpty() && !operation.isEmpty()) {
            final String op = operation.startsWith("后") ? operation : ("后" + operation);
            line1 = nextDist + op;
            line2 = !where.isEmpty() ? where : subNavInfo;
        } else if (!mainNavInfo.isEmpty()) {
            final String[] parts = splitNavTwoLines(nextDist, mainNavInfo);
            line1 = parts[0];
            line2 = !parts[1].isEmpty() ? parts[1] : (!where.isEmpty() ? where : subNavInfo);
        } else if (!nextDist.isEmpty() || !where.isEmpty()) {
            line1 = !nextDist.isEmpty() ? nextDist : where;
            line2 = !nextDist.isEmpty() ? where : subNavInfo;
        } else {
            return;
        }

        if (!"car".equals(sNavSession.mode)) {
            sNavSession.reset();
            sNavSession.mode = "car";
        }
        sNavSession.lastCarRoot = root;
        sLastActiveMs = System.currentTimeMillis();

        // 融合驾车红绿灯倒计时到副标题
        final String trafficText = sNavSession.activeTrafficSummary();
        if (!trafficText.isEmpty()) {
            line2 = line2.isEmpty() ? trafficText : (line2 + " · " + trafficText);
        }

        // 底部进度条左侧文案：剩余里程 + 预计到达
        final String remainDisStr = remainDistance.isEmpty()
                ? "" : ("剩余" + remainDistance + remainDistanceUnit);
        final String remainSummary = buildRemainSummary(remainDisStr, arriveTime, "驾车导航中");

        // 根据剩余总里程估算驾车 0~100% 实时进度
        final int curRemainMeters = parseDistanceMeters(remainDistance, remainDistanceUnit, "");
        if (curRemainMeters > 0) {
            if (sNavSession.initialRemainMeters <= 0 || curRemainMeters > sNavSession.initialRemainMeters) {
                sNavSession.initialRemainMeters = curRemainMeters;
            }
            if (sNavSession.initialRemainMeters > 0) {
                final int pct = (int) Math.round(
                        (sNavSession.initialRemainMeters - curRemainMeters) * 100.0
                                / sNavSession.initialRemainMeters);
                sNavSession.lastProgress = clampPercent(pct);
            }
        }

        final String maneuverText = !operation.isEmpty() ? operation : (mainNavInfo + " " + line1);
        final int meters = parseDistanceMeters(distance, distanceUnit, line1);
        final int angle = FluidTemplateRouter.turnAngle(maneuverText);
        final boolean offRoute = isOffRouteText(line1 + " " + line2 + " " + mainNavInfo);

        final byte[] arrowPng = decodeOrFallbackArrow(turnImage, maneuverText);
        final byte[] appIcon = FluidInjector.appIconPng(BaiduTransitHook.BAIDU_MAP_PKG);

        final int redSec = sNavSession.activeRedLightSeconds();
        final FluidTemplateSpec spec = build2NodeNavSpec(
                "baidu-car",
                "car",
                line1,
                line2,
                remainSummary,
                nextDist,
                maneuverText + " " + line1,
                arrowPng,
                appIcon,
                sNavSession.lastProgress,
                0xFF2B8CFF,
                redSec
        );

        final String renderSig = "car|" + line1 + "|" + line2 + "|" + remainSummary
                + "|" + sNavSession.lastProgress + "|" + redSec
                + "|" + (turnImage.isEmpty() ? "" : turnImage.hashCode());

        // 驾车模式下 ExtCarGuideInfo 与 ExtCarTrafficInfo 双流并行，若距上次推卡不足 900ms 且
        // 非首卡/非转向变化/非偏航，则合并到下一拍单次推送，防止高频连发导致手表指示窗刷新堵塞。
        final boolean urgent = !sCardInjected
                || !BaiduTransitHook.SCENE_CAR.equals(sActiveScene)
                || !sNavSession.hasState
                || angle != sNavSession.lastAngle
                || offRoute;
        final long now = System.currentTimeMillis();
        final long elapsed = now - sLastCarPushMs;
        if (!fromCoalesce && !urgent && sLastCarPushMs > 0L && elapsed < CAR_PUSH_COALESCE_MS) {
            if (sCarCoalesceTask == null) {
                final long delay = Math.max(80L, CAR_PUSH_COALESCE_MS - elapsed);
                sCarCoalesceTask = () -> {
                    synchronized (LOCK) {
                        sCarCoalesceTask = null;
                        if (BaiduTransitHook.SCENE_CAR.equals(sActiveScene)
                                && sNavSession.lastCarRoot != null) {
                            handleCarBroadcast(cl, sNavSession.lastCarRoot, true);
                        }
                    }
                };
                MAIN_HANDLER.postDelayed(sCarCoalesceTask, delay);
            }
            return;
        }
        cancelCarCoalesce();
        sLastCarPushMs = now;
        pushNavCard(cl, BaiduTransitHook.SCENE_CAR, line1,
                line2.isEmpty() ? remainSummary : line2, spec,
                angle, meters, offRoute, renderSig);
    }

    /**
     * 构造与手表原生一致的 2 段进度条导航卡片（{@code center:common} + {@code FluidExpandTemplate1}）：
     * 左上转向箭头 {@code D1}、右上双行（{@code B1} + {@code C1/C2}）、中间 2 段进度条 + 白轮廓
     * {@code D12} 出行图标、底部左右节点（剩余距离时间 + 目的地）。
     */
    private static FluidTemplateSpec build2NodeNavSpec(String sceneName, String mode,
                                                       String line1, String line2,
                                                       String remainSummary,
                                                       String distText, String turnSearchText,
                                                       byte[] arrowPng, byte[] appIcon,
                                                       int progress, int accentColor,
                                                       int redLightSeconds) {
        final FluidTemplateSpec spec = new FluidTemplateSpec(sceneName, "center:common");
        spec.addText("B1", line1, 0xFFFFFFFF, 0);
        if (!line2.isEmpty()) {
            spec.addText("C1", line2, 0xB3FFFFFF, 0);
            spec.addText("C2", line2, 0xB3FFFFFF, 0);
        }

        final String turnLabel = FluidTemplateRouter.turnLabel(turnSearchText);
        spec.indicatorText = !distText.isEmpty() ? shortStr(distText, 8)
                : (!turnLabel.isEmpty() ? turnLabel : shortStr(line1, 6));
        if (!spec.indicatorText.isEmpty()) {
            spec.addText("B", spec.indicatorText, 0xFFFFFFFF, 0);
        }
        // 红灯倒计时：在手表桌面指示窗详细展开右侧（B0）附加醒目红色纯秒数（如 "6秒"）
        if (redLightSeconds > 0) {
            final String secStr = redLightSeconds + "秒";
            spec.addText("B0", secStr, 0xFFFF4D4F, 0);
            spec.indicatorRightText = secStr;
            spec.indicatorRightColor = 0xFFFF4D4F;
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

        // 手表端 Li6/f#v 严格判定：is2Node = (allSteps == 1)！
        // 只有 ALL_STEPS=1 时手表才会：
        //   1) 将转向箭头 D1 放在左侧、双行文字放在右侧；
        //   2) 绘制 2 节点单段进度条（起点 ○ ────── 终点 ○）；
        //   3) 用 percent (0~100) 实时驱动 D12 出行图标沿进度条滑动；
        //   4) 将 KEY_D13_NODES[0] 左对齐、[1]("目的地") 右对齐。
        final int safePct = clampPercent(progress);
        final byte[] d12 = FluidTemplateRouter.drawNavModeIconPng(mode);
        spec.process = new FluidTemplateSpec.ProcessSpec(
                1,
                1,
                safePct,
                0x33FFFFFF,
                accentColor,
                d12,
                new String[]{shortStr(remainSummary, 16), "目的地"}
        );
        spec.setGradient(0xFF19222C, 0xFF0C1016);
        spec.legacyB1 = line1;
        spec.legacyC1 = !line2.isEmpty() ? line2 : remainSummary;
        spec.defaultC = line1;
        return spec;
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

        spec.setGradient(primaryColor == 1 ? 0xFF471212 : (primaryColor == 3 ? 0xFF083B22 : 0xFF473308),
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
                    + ", title=" + title + ", B=" + spec.indicatorText
                    + ", B0=" + spec.indicatorRightText + ", vibrate=" + shouldVibrate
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
    // 公交 / 地铁解析与推卡（修复“一直显示到站”与步行衔接段误判）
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
                // 保持 steps 索引与 extBindDataInfo.step_index 严格 1:1 对齐：
                // 同一步骤的多个备选车次（JSONArray）只取首选车次，避免后续换乘段 step_index 全部错位。
                final JSONArray sub = (JSONArray) item;
                JSONObject chosen = null;
                for (int j = 0; j < sub.length(); j++) {
                    final JSONObject obj = sub.optJSONObject(j);
                    if (obj != null) {
                        if (chosen == null) {
                            chosen = obj;
                        }
                        if (obj.optJSONObject("vehicle") != null) {
                            chosen = obj;
                            break;
                        }
                    }
                }
                if (chosen != null) {
                    addStepIfVehicle(chosen, session.steps);
                } else {
                    session.steps.add(new StepInfo());
                }
            } else {
                session.steps.add(new StepInfo());
            }
        }
    }

    private static void parseTransferWalkBike(JSONObject root, TransitSession session) {
        final JSONObject tw = root.optJSONObject("transferWalkBikeInfo");
        if (tw == null) {
            return;
        }
        session.transferGuideInfo = tw.optString("guideInfo", "").trim();
        session.transferDisInfo = tw.optString("disInfo", "").trim();
        session.transferNextDisInfo = tw.optString("nextDisInfo", "").trim();
        session.transferTimeInfo = tw.optString("timeInfo", "").trim();
        session.transferIconBase64 = tw.optString("icon", "").trim();
        session.transferBwalkFlag = tw.optInt("bwalkFlag", 0);
    }

    private static void addStepIfVehicle(JSONObject stepObj, List<StepInfo> out) {
        final StepInfo info = new StepInfo();
        info.stepType = stepObj.optInt("type", -1);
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
            if (idx != session.stepIndex) {
                session.stepIndex = idx;
                session.maxRemainInStep = -1;
            }
        }
        session.stepType = bind.optInt("step_type", session.stepType);
        session.isStartPoint = bind.optBoolean("is_start_point", false);
        session.isEndPoint = bind.optBoolean("is_end_point", false);
        session.isFinalStep = bind.optBoolean("is_final_step", false);
        session.startPointName = bind.optString("start_point_name", "").trim();
        session.endPointName = bind.optString("end_point_name", "").trim();
        session.totalDis = bind.optString("distance", "").trim();
        session.totalDur = bind.optString("duration", "").trim();

        if (bind.has("remain_station_num")) {
            final int rem = bind.optInt("remain_station_num", -1);
            session.remainStations = rem;
            if (rem > session.maxRemainInStep) {
                session.maxRemainInStep = rem;
            }
        }
        final String dis = bind.optString("remain_dis_in_step", "").trim();
        if (!dis.isEmpty()) {
            session.remainDis = dis;
        }
        final String startPort = bind.optString("start_port_name", "").trim();
        if (!startPort.isEmpty()) {
            session.entrancePort = startPort;
        }
        final String endPort = bind.optString("end_port_name", "").trim();
        if (!endPort.isEmpty()) {
            session.exitPort = endPort;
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
            final String ep = st.optString("entrancePort", "").trim();
            if (!ep.isEmpty()) {
                session.entrancePort = ep;
            }
            final String xp = st.optString("exitPort", "").trim();
            if (!xp.isEmpty()) {
                session.exitPort = xp;
            }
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
        final boolean isTransitStep = curStep != null && !curStep.lineName.isEmpty();

        // 若当前处于公交行程的步行衔接段（如步行去上车站 / 下车后步行去目的地）：
        // 绝不能因 remain_station_num == 0 误判为“公交已到站”！
        if (!isTransferEvent && !isTransitStep && !s.steps.isEmpty()) {
            pushTransitWalkStepCard(cl, s, nextStep);
            return;
        }

        final StepInfo effectiveStep = isTransitStep ? curStep : s.firstTransitStep();
        final boolean isSubway = s.isSubway || (effectiveStep != null && effectiveStep.isSubway);
        final int lineColor = isSubway ? 0xFF18C964 : 0xFF009DFF;
        final String lineName = (effectiveStep != null && !effectiveStep.lineName.isEmpty())
                ? effectiveStep.lineName : (isSubway ? "地铁" : "公交");
        final String startName = (effectiveStep != null && !effectiveStep.startName.isEmpty())
                ? effectiveStep.startName : s.startPointName;
        final String endName = (effectiveStep != null && !effectiveStep.endName.isEmpty())
                ? effectiveStep.endName
                : (!s.endPointName.isEmpty() ? s.endPointName : (nextStep != null ? "换乘站" : "下车站"));
        final boolean hasTransfer = nextStep != null;

        final byte[] appIcon = FluidInjector.appIconPng(BaiduTransitHook.BAIDU_MAP_PKG);
        final byte[] icon = appIcon != null
                ? appIcon : FluidTemplateRouter.drawBadgePng(isSubway ? "铁" : "公", lineColor, 120);

        // 严格判定是否真正到达本段下车站：
        //   bindStatus == ARRIVE_STATION 仅表示“车辆当前停靠在某站”（含起点站与任意途经站），
        //   绝不能单独据此判为到站下车！必须满足：
        //   1) remainStations <= 0（不能 > 0），且不在起点上车站；
        //   2) is_end_point == true，或当前站名匹配下车站名，或已从 >0 站倒数到 0 站。
        final boolean atDestStation = sameStationName(s.curStation, endName);
        final boolean atStartStation = !atDestStation && sameStationName(s.curStation, startName);
        final boolean isArrived = !isTransferEvent
                && !s.isStartPoint
                && !atStartStation
                && s.remainStations <= 0
                && (s.isEndPoint
                || atDestStation
                || (s.remainStations == 0 && s.maxRemainInStep > 0));

        final FluidTemplateSpec spec;
        final String title;
        final String body;
        final int vibFp;

        if (isTransferEvent) {
            final String nextLine = nextStep != null ? nextStep.lineName : "";
            final String transferMode = s.transferBwalkFlag != 0 ? "bike" : "walk";
            // 若 type=9 附带了 transferWalkBikeInfo（换乘步行/骑行实时转向引导），直接走 2 节点换乘引导卡
            if (!s.transferGuideInfo.isEmpty() || !s.transferNextDisInfo.isEmpty()) {
                final String[] lines = splitNavTwoLines(s.transferNextDisInfo, s.transferGuideInfo);
                final String line1 = !lines[0].isEmpty() ? lines[0]
                        : (!nextLine.isEmpty() ? ("换乘 " + nextLine) : "步行换乘");
                final String line2 = !nextLine.isEmpty()
                        ? ("换乘 " + nextLine + (!s.entrancePort.isEmpty() ? (" · " + s.entrancePort) : ""))
                        : (!lines[1].isEmpty() ? lines[1] : "前往换乘站");
                final String remainSummary = buildRemainSummary(
                        !s.transferDisInfo.isEmpty() ? s.transferDisInfo : s.remainDis,
                        !s.transferTimeInfo.isEmpty() ? s.transferTimeInfo : s.etaText,
                        !nextLine.isEmpty() ? ("换乘 " + nextLine) : "步行换乘");
                final String distInd = !s.transferNextDisInfo.isEmpty()
                        ? s.transferNextDisInfo
                        : (!s.transferDisInfo.isEmpty() ? s.transferDisInfo : "换乘中");
                final byte[] arrowPng = decodeOrFallbackArrow(
                        s.transferIconBase64, s.transferGuideInfo + " " + s.transferNextDisInfo);
                final FluidTemplateSpec walkSpec = build2NodeNavSpec(
                        "transit-transfer-walk",
                        transferMode,
                        line1,
                        line2,
                        remainSummary,
                        distInd,
                        s.transferGuideInfo + " " + s.transferNextDisInfo,
                        arrowPng,
                        appIcon,
                        0,
                        0xFFFF9800,
                        0
                );
                final String etaShort = compactEtaLabel(
                        !s.transferTimeInfo.isEmpty() ? s.transferTimeInfo : s.etaText);
                if (!etaShort.isEmpty() && !etaShort.equals(walkSpec.indicatorText)) {
                    walkSpec.addText("B0", etaShort, 0xFFFFD166, 0);
                    walkSpec.indicatorRightText = etaShort;
                    walkSpec.indicatorRightColor = 0xFFFFD166;
                }
                injectBusIfChanged(cl, s, line1, line2, walkSpec, 8300 + Math.max(0, s.stepIndex));
                return;
            }

            spec = new FluidTemplateSpec("transit-arrive", "center:public-transit-arrive");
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
            spec.indicatorText = "请换乘";
            spec.addText("B", spec.indicatorText, 0xFFFFD166, 0);
            final String transferRight = compactEtaLabel(!s.etaText.isEmpty() ? s.etaText : s.totalDur);
            if (!transferRight.isEmpty()) {
                spec.addText("B0", transferRight, 0xFF66E0A3, 0);
                spec.indicatorRightText = transferRight;
                spec.indicatorRightColor = 0xFF66E0A3;
            } else if (!mainTitle.isEmpty()) {
                final String stRight = shortStr(mainTitle, 6);
                spec.addText("B0", stRight, 0xFFFFFFFF, 0);
                spec.indicatorRightText = stRight;
                spec.indicatorRightColor = 0xFFFFFFFF;
            }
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
            final String nextLine = nextStep != null ? nextStep.lineName : "";
            final String statusText;
            if (hasTransfer && !nextLine.isEmpty()) {
                statusText = "下车换乘 " + nextLine
                        + (!s.exitPort.isEmpty() ? (" · " + s.exitPort) : "");
            } else if (hasTransfer) {
                statusText = !s.exitPort.isEmpty() ? ("已到换乘站 · " + s.exitPort) : "已到换乘站 · 请下车换乘";
            } else {
                statusText = !s.exitPort.isEmpty() ? ("已到站 · " + s.exitPort) : "已到站 · 请下车";
            }
            title = (hasTransfer ? "换乘 " : (lineName + " ")) + mainTitle;
            body = statusText;

            if (hasTransfer) {
                spec.addSpanText("B1", title, Arrays.asList(
                        new FluidTemplateSpec.SpanItem(" 换乘 ", 0xFFFFFFFF, 0xFFFF9800),
                        new FluidTemplateSpec.SpanItem(" " + mainTitle, 0xFFFFFFFF, 0)
                ));
                spec.addText("C2", statusText, 0xFFFFD166, 0);
                spec.addText("C1", statusText, 0xCCFFFFFF, 0);
                spec.indicatorText = "已到站";
                spec.addText("B", spec.indicatorText, 0xFFFFD166, 0);
                spec.addText("B0", "去换乘", 0xFFFFD166, 0);
                spec.indicatorRightText = "去换乘";
                spec.indicatorRightColor = 0xFFFFD166;
                spec.setGradient(0xFF472B08, 0xFF1A1105);
            } else {
                spec.addSpanText("B1", title, Arrays.asList(
                        new FluidTemplateSpec.SpanItem(" " + lineName + " ", 0xFFFFFFFF, lineColor),
                        new FluidTemplateSpec.SpanItem(" " + mainTitle, 0xFFFFFFFF, 0)
                ));
                spec.addText("C2", statusText, 0xFF66E0A3, 0);
                spec.addText("C1", statusText, 0xCCFFFFFF, 0);
                spec.indicatorText = "已到站";
                spec.addText("B", spec.indicatorText, 0xFF66E0A3, 0);
                if (!mainTitle.isEmpty()) {
                    final String rightSt = shortStr(mainTitle, 6);
                    spec.addText("B0", rightSt, 0xFFFFFFFF, 0);
                    spec.indicatorRightText = rightSt;
                    spec.indicatorRightColor = 0xFFFFFFFF;
                }
                spec.setGradient(isSubway ? 0xFF083B22 : 0xFF072D4A, 0xFF05131E);
            }
            spec.addImage("D1", icon, false);
            spec.addImage("A1", icon, false);
            spec.legacyB1 = title;
            spec.legacyC1 = statusText;
            spec.defaultC = title;
            vibFp = hasTransfer ? (8300 + Math.max(0, s.stepIndex)) : 8200;
        } else {
            spec = new FluidTemplateSpec("public-transit", "center:public-transit1");
            final String curNode = !s.curStation.isEmpty()
                    ? s.curStation : (!startName.isEmpty() ? startName : lineName);
            final String midNode = !s.nextStation.isEmpty() ? s.nextStation : endName;
            final int displayRemain = s.remainStations > 0
                    ? s.remainStations
                    : (effectiveStep != null && effectiveStep.stopNum > 0 && atStartStation
                    ? effectiveStep.stopNum : -1);
            final String remainLabel = displayRemain > 0 ? ("剩" + displayRemain + "站") : "";
            final String headerRight = !remainLabel.isEmpty()
                    ? (remainLabel + " · 下站" + shortStr(midNode, 6))
                    : ("下一站 " + shortStr(midNode, 8));
            title = lineName + " " + headerRight;

            final StringBuilder sub = new StringBuilder();
            if (!s.curStation.isEmpty()) {
                sub.append("当前 ").append(s.curStation);
            } else if (!startName.isEmpty()) {
                sub.append("上车站 ").append(startName);
            }
            if (hasTransfer && nextStep != null && !nextStep.lineName.isEmpty()) {
                if (sub.length() > 0) sub.append(" · ");
                sub.append("换乘").append(nextStep.lineName);
            } else if (!s.exitPort.isEmpty()) {
                if (sub.length() > 0) sub.append(" · ");
                sub.append(s.exitPort);
            }
            if (!s.etaText.isEmpty()) {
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

            // 真实站点进度条：当前站 → 下一站 → 下车站/换乘站（换乘段终点使用下程线路色与换乘徽标）
            final int endNodeColor = (hasTransfer && nextStep != null)
                    ? (nextStep.isSubway ? 0xFF18C964 : 0xFF009DFF)
                    : lineColor;
            final String[] nodes;
            final int[] colors;
            final boolean[] transfers;
            final int[] types;
            if (sameStationName(midNode, endName)) {
                nodes = new String[]{shortStr(curNode, 6), shortStr(endName, 6)};
                colors = new int[]{lineColor, endNodeColor};
                transfers = new boolean[]{false, hasTransfer};
                types = new int[]{0, 2};
            } else {
                nodes = new String[]{shortStr(curNode, 6), shortStr(midNode, 6), shortStr(endName, 6)};
                colors = new int[]{lineColor, lineColor, endNodeColor};
                transfers = new boolean[]{false, false, hasTransfer};
                types = new int[]{0, 1, 2};
            }
            final boolean isAtStation = s.bindStatus.contains("ARRIVE")
                    || s.bindStatus.contains("IN") || s.bindStatus.contains("AT")
                    || s.bindStatus.contains("停靠");
            spec.transitProcess = new FluidTemplateSpec.TransitProcessSpec(
                    nodes, colors, transfers, types, 0, isAtStation, hasTransfer);

            // 桌面指示窗不显示车次/地铁线路名，只保留「剩余几站 + 剩余时间」
            final String compactEta = compactEtaLabel(!s.etaText.isEmpty() ? s.etaText : s.totalDur);
            if (!remainLabel.isEmpty()) {
                spec.indicatorText = remainLabel;
                spec.addText("B", spec.indicatorText, 0xFFFFFFFF, 0);
                if (!compactEta.isEmpty() && !compactEta.equals(spec.indicatorText)) {
                    spec.addText("B0", compactEta, 0xFF66E0A3, 0);
                    spec.indicatorRightText = compactEta;
                    spec.indicatorRightColor = 0xFF66E0A3;
                }
            } else if (!compactEta.isEmpty()) {
                spec.indicatorText = compactEta;
                spec.addText("B", spec.indicatorText, 0xFF66E0A3, 0);
            } else {
                spec.indicatorText = shortStr(midNode, 6);
                spec.addText("B", spec.indicatorText, 0xFFFFFFFF, 0);
            }

            spec.addImage("D1", icon, false);
            spec.addImage("A1", icon, false);
            spec.setGradient(isSubway ? 0xFF083B22 : 0xFF072D4A, 0xFF05131E);
            spec.legacyB1 = title;
            spec.legacyC1 = body;
            spec.defaultC = title;
            vibFp = transitVibFp(displayRemain);
        }

        injectBusIfChanged(cl, s, title, body, spec, vibFp);
    }

    /** 公交/地铁行程中的步行衔接段（含两段乘车之间的「换乘步行」以及起终点步行）。 */
    private static void pushTransitWalkStepCard(ClassLoader cl, TransitSession s, StepInfo nextStep) {
        final StepInfo prevStep = s.prevTransitStep();
        final boolean isTransferWalk = prevStep != null && nextStep != null
                && !nextStep.lineName.isEmpty();
        final String destName = !s.endPointName.isEmpty()
                ? s.endPointName
                : (nextStep != null && !nextStep.startName.isEmpty() ? nextStep.startName : "目的地");
        final String line1;
        final String line2;
        if (s.isFinalStep && s.isEndPoint) {
            line1 = "已到达目的地";
            line2 = "本次行程结束";
        } else if (isTransferWalk) {
            line1 = "换乘 " + nextStep.lineName;
            line2 = "步行前往 " + shortStr(destName, 8)
                    + (!s.entrancePort.isEmpty() ? (" · " + s.entrancePort) : "");
        } else {
            line1 = "步行前往 " + shortStr(destName, 8);
            line2 = (nextStep != null && !nextStep.lineName.isEmpty())
                    ? ("随后乘坐 " + nextStep.lineName + (!s.entrancePort.isEmpty() ? (" · " + s.entrancePort) : ""))
                    : (!s.remainDis.isEmpty() ? ("本段剩余 " + s.remainDis) : "步行衔接");
        }
        final String remainSummary = buildRemainSummary(
                !s.remainDis.isEmpty() ? ("剩余" + s.remainDis) : s.totalDis,
                !s.etaText.isEmpty() ? s.etaText : s.totalDur,
                isTransferWalk ? "步行换乘" : "步行前往");

        final byte[] arrowPng = FluidTemplateRouter.turnArrowPng("直行");
        final byte[] appIcon = FluidInjector.appIconPng(BaiduTransitHook.BAIDU_MAP_PKG);
        final FluidTemplateSpec spec = build2NodeNavSpec(
                isTransferWalk ? "transit-transfer-walk" : "transit-walk",
                "walk",
                line1,
                line2,
                remainSummary,
                !s.remainDis.isEmpty() ? s.remainDis : (isTransferWalk ? "换乘中" : ""),
                "直行",
                arrowPng,
                appIcon,
                (s.isFinalStep && s.isEndPoint) ? 100 : 0,
                isTransferWalk ? 0xFFFF9800 : 0xFF2B8CFF,
                0
        );
        final String compactEta = compactEtaLabel(!s.etaText.isEmpty() ? s.etaText : s.totalDur);
        if (!compactEta.isEmpty() && !compactEta.equals(spec.indicatorText)) {
            spec.addText("B0", compactEta, isTransferWalk ? 0xFFFFD166 : 0xFF66E0A3, 0);
            spec.indicatorRightText = compactEta;
            spec.indicatorRightColor = isTransferWalk ? 0xFFFFD166 : 0xFF66E0A3;
        }
        final int vibFp = (s.isFinalStep && s.isEndPoint) ? 8200
                : (isTransferWalk ? (8300 + Math.max(0, s.stepIndex)) : 8100);
        injectBusIfChanged(cl, s, line1, line2, spec, vibFp);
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

        // 桌面指示窗不显示车次/地铁线路名，只保留「剩余几站 + 剩余时间」
        final String rtCompactEta = s.rtRemainSec > 0
                ? (Math.max(1, (s.rtRemainSec + 30) / 60) + "分")
                : compactEtaLabel(s.rtEtwText);
        final String rtStopsLabel = s.rtRemainStations == 0 ? "即将进站"
                : (s.rtRemainStations > 0 ? ("剩" + s.rtRemainStations + "站") : "");
        if (!rtStopsLabel.isEmpty()) {
            spec.indicatorText = rtStopsLabel;
            spec.addText("B", spec.indicatorText, 0xFFFFFFFF, 0);
            if (!rtCompactEta.isEmpty() && !rtCompactEta.equals(spec.indicatorText)) {
                spec.addText("B0", rtCompactEta, 0xFF66E0A3, 0);
                spec.indicatorRightText = rtCompactEta;
                spec.indicatorRightColor = 0xFF66E0A3;
            }
        } else if (!rtCompactEta.isEmpty()) {
            spec.indicatorText = rtCompactEta;
            spec.addText("B", spec.indicatorText, 0xFF66E0A3, 0);
        } else {
            spec.indicatorText = shortStr(etaLabel, 6);
            spec.addText("B", spec.indicatorText, 0xFFFFFFFF, 0);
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
                + "|" + spec.indicatorRightText + "|" + s.remainStations + "|" + s.rtRemainStations
                + "|" + s.stepIndex;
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
                    + " (step=" + s.stepIndex + ", remain=" + s.remainStations
                    + ", status=" + s.bindStatus + ", endPt=" + s.isEndPoint + ")");
        }
    }

    // ==================================================================
    // 文本拆分与图标工具
    // ==================================================================

    /**
     * 把步行/骑行导航文案拆成手表双行（自动清洗百度 {@code ExtGuideInfoUtils#f} 拼入的 {@code #} 分隔符）：
     * 例如 nextDisInfo="23米", guideInfo="左转#到马路斜对面"
     * → ["23米后左转", "到马路斜对面"]；
     * 或 nextDisInfo="12米", guideInfo="#到经七路辅路"
     * → ["12米后", "到经七路辅路"]（绝不残留 #）。
     */
    private static String[] splitNavTwoLines(String nextDisInfo, String guideInfo) {
        final String nd = sanitizeGuideSegment(nextDisInfo);
        final String raw = guideInfo == null ? "" : guideInfo.trim();
        if (raw.isEmpty()) {
            return new String[]{nd, ""};
        }
        // 0) 百度 ExtGuideInfoUtils#f 用 '#' 拼接转向段与道路段，优先按 '#' 拆分并清除所有 '#'
        if (raw.contains("#")) {
            final String[] hashParts = raw.split("#+");
            final List<String> nonEmpty = new ArrayList<>();
            for (String p : hashParts) {
                final String clean = sanitizeGuideSegment(p);
                if (!clean.isEmpty()) {
                    nonEmpty.add(clean);
                }
            }
            if (nonEmpty.size() >= 2) {
                String l1 = nonEmpty.get(0);
                final StringBuilder l2 = new StringBuilder();
                for (int i = 1; i < nonEmpty.size(); i++) {
                    if (l2.length() > 0) l2.append(' ');
                    l2.append(nonEmpty.get(i));
                }
                if (!nd.isEmpty() && !l1.contains(nd)) {
                    l1 = nd + (l1.startsWith("后") ? "" : "后") + l1;
                }
                return new String[]{l1, l2.toString()};
            } else if (nonEmpty.size() == 1) {
                final String only = nonEmpty.get(0);
                if (!nd.isEmpty() && !only.contains(nd)) {
                    // 只有道路段（如 "#到经七路辅路"）时：拆到第二行，第一行显示距离提示
                    for (String kw : new String[]{"进入", "到", "沿", "朝", "往"}) {
                        if (only.startsWith(kw)) {
                            return new String[]{nd + "后前方", only};
                        }
                    }
                    return new String[]{nd + (only.startsWith("后") ? "" : "后") + only, ""};
                }
                return splitPlainGuideInfo(nd, only);
            }
            return new String[]{nd, ""};
        }
        return splitPlainGuideInfo(nd, sanitizeGuideSegment(raw));
    }

    private static String[] splitPlainGuideInfo(String nd, String g) {
        if (g.isEmpty()) {
            return new String[]{nd, ""};
        }
        // 1) 按逗号/换行自然分句
        final String[] sep = g.split("[，,\\n]+", 2);
        if (sep.length == 2 && !sep[0].trim().isEmpty() && !sep[1].trim().isEmpty()) {
            String l1 = sep[0].trim();
            final String l2 = sep[1].trim();
            if (!nd.isEmpty() && !l1.contains(nd)) {
                l1 = nd + (l1.startsWith("后") ? "" : "后") + l1;
            }
            return new String[]{l1, l2};
        }
        // 2) 按“进入 / 到 / 沿 / 朝 / 往”拆出目标道路作为第二行
        for (String kw : new String[]{"进入", "到", "沿", "朝", "往"}) {
            final int idx = g.indexOf(kw);
            if (idx > 1 && idx < g.length() - 1) {
                String l1 = g.substring(0, idx).trim();
                final String l2 = g.substring(idx).trim();
                if (!nd.isEmpty() && !l1.contains(nd)) {
                    l1 = nd + (l1.startsWith("后") ? "" : "后") + l1;
                }
                return new String[]{l1, l2};
            }
        }
        // 3) 无法拆出第二行时，若有独立 nextDisInfo 则前置距离
        if (!nd.isEmpty() && !g.contains(nd)) {
            return new String[]{nd + (g.startsWith("后") ? "" : "后") + g, ""};
        }
        return new String[]{g, ""};
    }

    private static String sanitizeGuideSegment(String s) {
        if (s == null) {
            return "";
        }
        return s.replace("#", "").trim();
    }

    private static String buildRemainSummary(String dis, String time, String fallback) {
        final String d = dis == null ? "" : dis.trim();
        String t = time == null ? "" : time.trim();
        if (!d.isEmpty() && !t.isEmpty()) {
            String combined = d + "，" + t;
            if (combined.length() > 14) {
                t = t.replace("预计", "").replace("大约", "").trim();
                combined = d + "，" + t;
            }
            return combined;
        }
        if (!d.isEmpty()) {
            return d;
        }
        if (!t.isEmpty()) {
            return t;
        }
        return fallback;
    }

    private static boolean sameStationName(String a, String b) {
        if (a == null || b == null) {
            return false;
        }
        final String na = normalizeStationName(a);
        final String nb = normalizeStationName(b);
        if (na.isEmpty() || nb.isEmpty()) {
            return false;
        }
        return na.equals(nb) || na.contains(nb) || nb.contains(na);
    }

    private static String normalizeStationName(String s) {
        String t = s.trim();
        if (t.endsWith("站") && t.length() > 2) {
            t = t.substring(0, t.length() - 1);
        }
        return t;
    }

    private static int clampPercent(int pct) {
        return Math.max(0, Math.min(100, pct));
    }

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

    /** 百度 ExtCarTrafficInfo#toString() 字节码精确枚举：1=直行, 2=左转, 3=右转, 4=掉头。 */
    private static String trafficDirLabel(int dir) {
        switch (dir) {
            case 1:
                return "直行";
            case 2:
                return "左转";
            case 3:
                return "右转";
            case 4:
                return "掉头";
            default:
                return "";
        }
    }

    /** 百度 ExtCarTrafficInfo#toString() 字节码精确枚举：1=红, 2=黄, 3=绿。 */
    private static String trafficColorLabel(int color) {
        switch (color) {
            case 1:
                return "红";
            case 2:
                return "黄";
            case 3:
                return "绿";
            default:
                return "";
        }
    }

    private static int trafficColorArgb(int color) {
        switch (color) {
            case 1:
                return 0xFFE53935;
            case 2:
                return 0xFFFFB300;
            case 3:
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

    private static String compactEtaLabel(String eta) {
        if (eta == null || eta.isEmpty()) {
            return "";
        }
        return eta.replace("预计", "").replace("大约", "").replace("约", "")
                .replace("剩余", "").replace("剩", "").replace("分钟", "分")
                .replace("小时", "时").replace(" ", "").trim();
    }

    private static String shortStr(String s, int maxChars) {
        if (s == null) {
            return "";
        }
        final String t = s.trim();
        return t.length() <= maxChars ? t : t.substring(0, maxChars);
    }
}

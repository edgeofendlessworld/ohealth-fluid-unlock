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

import org.json.JSONObject;

import java.io.ByteArrayOutputStream;
import java.lang.reflect.Method;
import java.util.Arrays;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import io.github.libxposed.api.XposedModule;

/**
 * 高德地图全场景（除打车外）结构化实时引导桥接器（运行在 {@code com.heytap.health} 进程内）。
 *
 * <p>接收 {@link AMapHook} 从高德地图发出的 {@code com.autonavi.minimap.xposed.AMAP_GUIDE_INFO}
 * 定向广播，直接渲染手表原生流体云卡片：
 * <ul>
 *   <li><b>驾车导航（{@code car}）</b>：{@code center:common} + 2 段进度条（白轮廓驾车 {@code D12}），
 *       解码真实转向箭头，融合红绿灯纯秒数 {@code B0}（{@code XX秒}），带 900ms 常规节流防指示窗积压；</li>
 *   <li><b>步行 / 骑行（{@code walk_ride}）</b>：{@code center:common} + 2 段进度条（白轮廓步行/骑行 {@code D12}
 *       + 真实全程进度 + 左下剩余里程/时间 + 右下「目的地」），接入 200/100/20m 震动状态机；</li>
 *   <li><b>巡航红绿灯（{@code cruise}）</b>：无主动导航时展示前方红绿灯倒计时；</li>
 *   <li><b>公交 / 地铁原生（{@code bus_aod}）</b>：展示到站与换乘文案，状态变化震动；</li>
 *   <li><b>通用动态流体云模板（{@code live_template}）</b>：排除打车，渲染 AJX 动态推送的公交/地铁/出行卡片。</li>
 * </ul>
 */
final class AMapBridge {

    private static final String TAG = "OHealthFluidUnlock";

    /** 专用于高德地图结构化实时引导的稳定卡片 id（"AMAP"，避免残留双卡）。 */
    private static final int GUIDE_CARD_ID = 0x414D4150;
    private static final long ONGOING_REMOVED_GRACE_MS = 1_500L;
    private static final long CAR_PUSH_COALESCE_MS = 900L;

    private static final AtomicBoolean REGISTERED = new AtomicBoolean(false);
    private static volatile ClassLoader sClassLoader;
    private static final Handler MAIN_HANDLER = new Handler(Looper.getMainLooper());
    private static Runnable sRemovalGraceTask;
    private static Runnable sCarCoalesceTask;
    private static long sLastCarPushMs = 0L;

    private static final Object LOCK = new Object();
    private static final NavSession sNavSession = new NavSession();
    private static String sActiveScene = "";
    private static boolean sCardInjected = false;
    private static String sLastNonNavSig = "";
    private static boolean sLoggedGlassSample = false;

    private static final Pattern PAT_LINE = Pattern.compile(
            "((?:地铁)?\\d{1,2}号线|S\\d+号线|[A-Za-z]?\\d{1,4}路|快线\\d+号?|BRT\\d*|机场[\\u4e00-\\u9fa5]{1,4}线)");
    private static final Pattern PAT_REMAIN_STOPS = Pattern.compile(
            "(?:还有|剩余|剩|还差|距离下车|距下车|再坐)\\s*(\\d{1,2}|两|一)\\s*站|(\\d{1,2}|两|一)\\s*站(?:后下车|后换乘|下车|换乘|到达)");
    private static final Pattern PAT_ETA = Pattern.compile(
            "(?:约|预计|剩余|剩)?\\s*(\\d{1,2}\\s*小时\\s*\\d{1,2}\\s*分(?:钟)?|\\d{1,3}\\s*分钟|\\d{1,3}\\s*分)");
    private static final Pattern PAT_CUR_STATION = Pattern.compile(
            "(?:当前站|当前|所在站|已到达|到达)[：:\\s]*([\\u4e00-\\u9fa5A-Za-z0-9()（）]{2,14}?)(?=[，,。\\s·|]|下一站|下车|换乘|$)");
    private static final Pattern PAT_NEXT_STATION = Pattern.compile(
            "(?:下一站|下站|即将到达)[：:\\s]*([\\u4e00-\\u9fa5A-Za-z0-9()（）]{2,14}?)(?=[，,。\\s·|]|下车|换乘|还有|剩|$)");
    private static final Pattern PAT_BOARD_STATION = Pattern.compile(
            "(?:上车站|从|在)[：:\\s]*([\\u4e00-\\u9fa5A-Za-z0-9()（）]{2,14}?)(?:站?上车)");
    private static final Pattern PAT_ALIGHT_STATION = Pattern.compile(
            "(?:下车站|换乘站)[：:\\s]*([\\u4e00-\\u9fa5A-Za-z0-9()（）]{2,14}?)(?=[，,。\\s·|]|$)"
                    + "|(?:在|至|到)\\s*([\\u4e00-\\u9fa5A-Za-z0-9()（）]{2,14}?)(?:站?(?:下车|换乘))");

    private static final class NavSession {
        String mode = ""; // "car" / "walk" / "bike"
        boolean hasState = false;
        int lastAngle = 0;
        int lastMeters = -1;
        int lastBucket = 0;
        boolean lastOffRoute = false;
        String lastRenderSig = "";

        int initialRemainMeters = -1;
        int lastRemainDistMeters = -1;
        int lastRemainTimeSec = -1;
        int lastProgress = 0;

        String lastIconBase64 = "";
        byte[] lastIconPng = null;
        JSONObject lastCarRoot = null;

        void reset() {
            mode = "";
            hasState = false;
            lastAngle = 0;
            lastMeters = -1;
            lastBucket = 0;
            lastOffRoute = false;
            lastRenderSig = "";
            initialRemainMeters = -1;
            lastRemainDistMeters = -1;
            lastRemainTimeSec = -1;
            lastProgress = 0;
            lastIconBase64 = "";
            lastIconPng = null;
            lastCarRoot = null;
        }
    }

    private AMapBridge() {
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
                tryRegisterReceiver(xp);
                return ret;
            });
        } catch (Throwable t) {
            xp.log(Log.WARN, TAG, "[AMAP_GUIDE_BRIDGE] hook Application#onCreate failed: " + t);
        }
    }

    private static boolean tryRegisterReceiver(XposedModule xp) {
        if (REGISTERED.get()) {
            return true;
        }
        final Context ctx = FluidInjector.appContext();
        if (ctx == null) {
            return false;
        }
        if (!REGISTERED.compareAndSet(false, true)) {
            return true;
        }
        try {
            final IntentFilter filter = new IntentFilter(AMapHook.ACTION_AMAP_GUIDE_INFO);
            final BroadcastReceiver receiver = new BroadcastReceiver() {
                @Override
                public void onReceive(Context context, Intent intent) {
                    if (intent == null) {
                        return;
                    }
                    final String scene = intent.getStringExtra(AMapHook.EXTRA_SCENE);
                    final String json = intent.getStringExtra(AMapHook.EXTRA_JSON);
                    if (scene == null || json == null || json.isEmpty()) {
                        return;
                    }
                    try {
                        handleBroadcast(scene, json);
                    } catch (Throwable t) {
                        Log.e(TAG, "[AMAP_GUIDE_BRIDGE] handleBroadcast failed: " + t, t);
                    }
                }
            };
            if (Build.VERSION.SDK_INT >= 33) {
                ctx.registerReceiver(receiver, filter, Context.RECEIVER_EXPORTED);
            } else {
                ctx.registerReceiver(receiver, filter);
            }
            xp.log(Log.INFO, TAG, "[AMAP_GUIDE_BRIDGE] BroadcastReceiver registered for "
                    + AMapHook.ACTION_AMAP_GUIDE_INFO);
            return true;
        } catch (Throwable t) {
            REGISTERED.set(false);
            xp.log(Log.ERROR, TAG, "[AMAP_GUIDE_BRIDGE] registerReceiver failed: " + t);
            return false;
        }
    }

    /**
     * 当高德地图常驻导航通知被系统移除（如应用被划掉/强杀）时调用。
     * 若 1.5s 内未收到新的高德引导广播，立即撤除手表流体云卡片，避免残留。
     */
    static void onAMapOngoingNotificationRemoved(ClassLoader cl) {
        synchronized (LOCK) {
            if (!sCardInjected) {
                return;
            }
            cancelRemovalGraceLocked();
            final ClassLoader targetCl = cl != null ? cl : sClassLoader;
            sRemovalGraceTask = () -> {
                synchronized (LOCK) {
                    sRemovalGraceTask = null;
                    if (!sCardInjected) {
                        return;
                    }
                    removeGuideCardLocked(targetCl, "amap_ongoing_notification_removed");
                }
            };
            MAIN_HANDLER.postDelayed(sRemovalGraceTask, ONGOING_REMOVED_GRACE_MS);
        }
    }

    private static void cancelRemovalGraceLocked() {
        if (sRemovalGraceTask != null) {
            MAIN_HANDLER.removeCallbacks(sRemovalGraceTask);
            sRemovalGraceTask = null;
        }
    }

    private static void cancelCarCoalesceLocked() {
        if (sCarCoalesceTask != null) {
            MAIN_HANDLER.removeCallbacks(sCarCoalesceTask);
            sCarCoalesceTask = null;
        }
    }

    private static void handleBroadcast(String scene, String json) {
        final ClassLoader cl = sClassLoader;
        if (cl == null) {
            return;
        }
        synchronized (LOCK) {
            cancelRemovalGraceLocked();
            if (AMapHook.SCENE_END.equals(scene)) {
                handleEndLocked(cl, json);
                return;
            }
            if (AMapHook.SCENE_CAR.equals(scene)) {
                handleCarLocked(cl, json);
            } else if (AMapHook.SCENE_GLASS.equals(scene)) {
                handleGlassLocked(cl, json);
            } else if (AMapHook.SCENE_WALK_RIDE.equals(scene)) {
                handleWalkRideLocked(cl, json);
            } else if (AMapHook.SCENE_CRUISE.equals(scene)) {
                handleCruiseLocked(cl, json);
            } else if (AMapHook.SCENE_BUS_AOD.equals(scene)) {
                handleBusAodLocked(cl, json);
            } else if (AMapHook.SCENE_LIVE_TEMPLATE.equals(scene)) {
                handleLiveTemplateLocked(cl, json);
            }
        }
    }

    private static void handleEndLocked(ClassLoader cl, String endedScene) {
        if (endedScene == null || endedScene.isEmpty() || endedScene.equals(sActiveScene)
                || ("*".equals(endedScene))) {
            removeGuideCardLocked(cl, "scene_end(" + endedScene + ")");
        }
    }

    private static void removeGuideCardLocked(ClassLoader cl, String reason) {
        cancelRemovalGraceLocked();
        cancelCarCoalesceLocked();
        if (sCardInjected && cl != null) {
            FluidInjector.remove(cl, AMapHook.AMAP_PKG, GUIDE_CARD_ID);
            Log.i(TAG, "[AMAP_GUIDE_BRIDGE] removed guide card: reason=" + reason
                    + ", prevScene=" + sActiveScene);
        }
        sCardInjected = false;
        sActiveScene = "";
        sLastNonNavSig = "";
        sNavSession.reset();
    }

    // ==================================================================
    // 1. 驾车导航（OppoDriveLiveViewDevice）
    // ==================================================================

    private static void handleCarLocked(ClassLoader cl, String json) {
        final JSONObject root;
        try {
            root = new JSONObject(json);
        } catch (Throwable t) {
            return;
        }
        final JSONObject entity = root.optJSONObject("intentEntity");
        final JSONObject src = entity != null ? entity : root;

        // 检查结束状态
        final JSONObject action = root.optJSONObject("intentAction");
        if (action != null && action.optInt("actionStatus", 0) == 2) {
            removeGuideCardLocked(cl, "car_action_ended");
            return;
        }

        sNavSession.lastCarRoot = root;
        final String distance = src.optString("distance", "").trim();
        final String unit = src.optString("distanceUnit", src.optString("unit", "")).trim();
        final String operation = src.optString("operation", src.optString("nextAction", "")).trim();
        final String mainTitle = src.optString("mainTitle", "").trim();
        final String subTitle = src.optString("subTitle", src.optString("nextTarget", "")).trim();

        final String distText = formatDistUnit(distance, unit);
        final String actionText = !operation.isEmpty() ? operation : mainTitle;
        final String targetRoad = !subTitle.isEmpty() ? subTitle : mainTitle;
        if (distText.isEmpty() && actionText.isEmpty() && targetRoad.isEmpty()) {
            return;
        }

        final String actionHint = actionText + " " + targetRoad;
        final int curAngle = FluidTemplateRouter.turnAngle(actionHint);
        final boolean offRoute = isOffRouteText(actionHint);
        final boolean urgent = !sCardInjected
                || !AMapHook.SCENE_CAR.equals(sActiveScene)
                || !"car".equals(sNavSession.mode)
                || !sNavSession.hasState
                || (curAngle != 0 && curAngle != sNavSession.lastAngle)
                || (offRoute && !sNavSession.lastOffRoute);

        final long now = System.currentTimeMillis();
        final long elapsed = now - sLastCarPushMs;
        if (urgent || elapsed >= CAR_PUSH_COALESCE_MS) {
            cancelCarCoalesceLocked();
            sLastCarPushMs = now;
            renderCarFromRootLocked(cl, root);
        } else {
            cancelCarCoalesceLocked();
            final long delay = Math.max(80L, CAR_PUSH_COALESCE_MS - elapsed);
            sCarCoalesceTask = () -> {
                synchronized (LOCK) {
                    sCarCoalesceTask = null;
                    if (sNavSession.lastCarRoot != null) {
                        sLastCarPushMs = System.currentTimeMillis();
                        renderCarFromRootLocked(cl, sNavSession.lastCarRoot);
                    }
                }
            };
            MAIN_HANDLER.postDelayed(sCarCoalesceTask, delay);
        }
    }

    private static void renderCarFromRootLocked(ClassLoader cl, JSONObject root) {
        final JSONObject entity = root.optJSONObject("intentEntity");
        final JSONObject src = entity != null ? entity : root;

        final String distance = src.optString("distance", "").trim();
        final String unit = src.optString("distanceUnit", src.optString("unit", "")).trim();
        final String operation = src.optString("operation", src.optString("nextAction", "")).trim();
        final String mainTitle = src.optString("mainTitle", "").trim();
        final String subTitle = src.optString("subTitle", src.optString("nextTarget", "")).trim();
        final String navIconB64 = src.optString("navigationIcon", "").trim();

        final int tlStatus = src.optInt("trafficLightStatus", 0);
        final int tlDir = src.optInt("trafficLightDirection", 0);
        final int tlRemain = src.optInt("trafficLightRemainSeconds", 0);

        final String distText = formatDistUnit(distance, unit);
        final String actionText = !operation.isEmpty() ? operation : "前方行驶";
        final String roadText = !subTitle.isEmpty() ? subTitle : mainTitle;

        final String headline = buildNavHeadline(actionText, roadText);
        final String trafficSummary = buildTrafficSummary(tlStatus, tlDir, tlRemain);
        final String detail = !trafficSummary.isEmpty()
                ? trafficSummary
                : (!distText.isEmpty() ? (distText + "后" + actionText) : "驾车导航中");
        final String indicatorDist = !distText.isEmpty() ? distText : shortStr(actionText, 6);
        final int redSeconds = (tlStatus == 1 && tlRemain > 0) ? tlRemain : 0;

        final String actionHint = actionText + " " + roadText;
        final byte[] arrowPng = decodeOrFallbackArrow(navIconB64, actionHint);
        final byte[] appIcon = FluidInjector.appIconPng(AMapHook.AMAP_PKG);
        final int meters = parseDistanceMeters(distance, unit, distText);

        // 底部左下角优先显示全程剩余里程/时间（由 Glass 通道补充），避免与副标题重复显示红绿灯
        final String totalRemainDis = sNavSession.lastRemainDistMeters >= 0
                ? ("剩余" + formatMeters(sNavSession.lastRemainDistMeters)) : "";
        final String totalRemainTime = sNavSession.lastRemainTimeSec > 0
                ? formatRemainTime(sNavSession.lastRemainTimeSec) : "";
        final String remainSummary = buildRemainSummary(
                totalRemainDis,
                totalRemainTime,
                !distText.isEmpty() ? ("前方" + distText) : "驾车导航中");

        final FluidTemplateSpec spec = build2NodeNavSpec(
                "amap-car",
                "car",
                headline,
                detail,
                remainSummary,
                indicatorDist,
                actionHint,
                arrowPng,
                appIcon,
                sNavSession.lastProgress,
                0xFF009DFF,
                redSeconds
        );
        pushNavCardLocked(cl, AMapHook.SCENE_CAR, "car", headline, detail, spec,
                actionHint, meters, sNavSession.lastProgress);
    }

    /**
     * 处理 {@code AMapGlassIPCDevice}（{@code bizType=113}）通道数据：
     * 驾车导航在前台和后台均会持续推送，弥补 {@code OppoDriveLiveViewDevice} 仅后台刷新的限制，
     * 并提取全程剩余距离与剩余时间驱动真实进度条。
     */
    private static void handleGlassLocked(ClassLoader cl, String json) {
        if (!sLoggedGlassSample) {
            sLoggedGlassSample = true;
            Log.i(TAG, "[AMAP_GUIDE_BRIDGE] glass sample: " + shortStr(json, 240));
        }
        final JSONObject root;
        try {
            root = new JSONObject(json);
        } catch (Throwable t) {
            return;
        }
        // 若步行/骑行通道已活跃且 glass 是步行/骑行包，让专用通道处理即可
        final JSONObject msgObj = root.optJSONObject("message");
        final JSONObject dataObj = root.optJSONObject("data");
        final JSONObject src = msgObj != null ? msgObj : (dataObj != null ? dataObj : root);

        final int eventType = root.optInt("eventType", src.optInt("eventType", -1));
        if (eventType == 2) {
            if (AMapHook.SCENE_CAR.equals(sActiveScene) || AMapHook.SCENE_GLASS.equals(sActiveScene)) {
                removeGuideCardLocked(cl, "glass_end_event");
            }
            return;
        }

        // 提取全程剩余距离/时间（更新驾车进度条）
        final int totalRemDist = firstPositiveInt(src,
                "route_remain_dist", "routeRemainDist", "routeRemainDis", "totalRemainDist");
        final int totalRemTime = firstPositiveInt(src,
                "route_remain_time", "routeRemainTime", "totalRemainTime");
        if (totalRemDist >= 0) {
            sNavSession.lastRemainDistMeters = totalRemDist;
            if (sNavSession.initialRemainMeters < 0 || totalRemDist > sNavSession.initialRemainMeters) {
                sNavSession.initialRemainMeters = totalRemDist;
            }
            if (sNavSession.initialRemainMeters > 0) {
                sNavSession.lastProgress = clampPercent((int) Math.round(
                        (sNavSession.initialRemainMeters - totalRemDist) * 100.0
                                / sNavSession.initialRemainMeters));
            }
        }
        if (totalRemTime > 0) {
            sNavSession.lastRemainTimeSec = totalRemTime;
        }

        // 若包含转向/距离文案，直接构造等价驾车载荷走同一条 900ms 节流渲染链路（前台也能实时刷新！）
        final String segDist = firstNonEmpty(
                src.optString("distance", ""),
                src.optString("segRemainDis", ""),
                src.optString("segmentRemainDist", ""),
                src.optString("remain_length", ""));
        final String unit = firstNonEmpty(src.optString("distanceUnit", ""), src.optString("unit", ""));
        final String op = firstNonEmpty(
                src.optString("operation", ""),
                src.optString("nextAction", ""),
                src.optString("first_desc", ""));
        final String road = firstNonEmpty(
                src.optString("nextRoadName", ""),
                src.optString("nextTarget", ""),
                src.optString("subTitle", ""),
                src.optString("roadName", ""),
                src.optString("second_desc", ""));
        if (segDist.isEmpty() && op.isEmpty() && road.isEmpty()) {
            return;
        }

        try {
            final JSONObject synth = new JSONObject();
            final JSONObject entity = new JSONObject();
            // 若 segDist 是纯数字且没有 unit，按米格式化
            if (!segDist.isEmpty() && unit.isEmpty() && segDist.matches("\\d+")) {
                final int m = Integer.parseInt(segDist);
                entity.put("distance", m >= 1000
                        ? String.format(java.util.Locale.US, "%.1f", m / 1000.0) : String.valueOf(m));
                entity.put("distanceUnit", m >= 1000 ? "公里" : "米");
            } else {
                entity.put("distance", segDist);
                entity.put("distanceUnit", unit);
            }
            entity.put("operation", op);
            entity.put("subTitle", road);
            final String iconB64 = src.optString("navigationIcon", "");
            if (!iconB64.isEmpty()) {
                entity.put("navigationIcon", iconB64);
            }
            final int tlSt = src.optInt("trafficLightStatus", 0);
            final int tlDir = src.optInt("trafficLightDirection", 0);
            final int tlRem = src.optInt("trafficLightRemainSeconds", 0);
            if (tlSt > 0 && tlRem > 0) {
                entity.put("trafficLightStatus", tlSt);
                entity.put("trafficLightDirection", tlDir);
                entity.put("trafficLightRemainSeconds", tlRem);
            }
            synth.put("intentEntity", entity);
            handleCarLocked(cl, synth.toString());
        } catch (Throwable ignored) {
        }
    }

    private static int firstPositiveInt(JSONObject obj, String... keys) {
        for (String k : keys) {
            if (obj.has(k)) {
                final int v = obj.optInt(k, -1);
                if (v >= 0) {
                    return v;
                }
            }
        }
        return -1;
    }

    /** 避免出现「进入进入七里山西路」之类的重复前缀拼接。 */
    private static String buildNavHeadline(String actionText, String roadText) {
        final String a = actionText == null ? "" : actionText.trim();
        final String r = roadText == null ? "" : roadText.trim();
        if (r.isEmpty()) {
            return a;
        }
        if (a.isEmpty()) {
            return r;
        }
        if (r.startsWith(a)) {
            return r;
        }
        if (a.endsWith("进入") || a.endsWith("上") || a.endsWith("往") || a.endsWith("向")
                || r.startsWith("进入") || r.startsWith("沿") || r.startsWith("向")) {
            return a + r;
        }
        return a + "进入" + r;
    }

    // ==================================================================
    // 2. 步行 / 骑行（OPPOFootRideSharedStorageDevice）
    // ==================================================================

    private static void handleWalkRideLocked(ClassLoader cl, String json) {
        final JSONObject root;
        try {
            root = new JSONObject(json);
        } catch (Throwable t) {
            return;
        }
        final int eventType = root.optInt("eventType", 1);
        if (eventType == 2) {
            removeGuideCardLocked(cl, "walk_ride_end_event");
            return;
        }

        JSONObject body = root.optJSONObject("eventBody");
        if (body == null) {
            body = root.optJSONObject("message");
        }
        if (body == null) {
            body = root;
        }

        final boolean arrived = body.optBoolean("isArrived", false);
        final int routeType = body.optInt("route_type", 0); // 1 = RIDE, 0 = WALK
        final String mode = routeType == 1 ? "bike" : "walk";
        final String firstDesc = body.optString("first_desc", "").trim();
        final String secondDesc = body.optString("second_desc", "").trim();
        final String iconName = body.optString("icon", "").trim();
        final int remainLen = body.optInt("remain_length", -1);
        final int totalDist = body.optInt("route_total_dist", -1);
        final int remainDist = body.optInt("route_remain_dist", -1);
        final int remainTimeSec = body.optInt("route_remain_time", -1);

        if (firstDesc.isEmpty() && secondDesc.isEmpty() && remainLen < 0 && !arrived) {
            return;
        }

        final String stepDist = remainLen >= 0 ? formatMeters(remainLen) : "";
        final String headline = arrived
                ? "已到达目的地"
                : (!firstDesc.isEmpty() ? firstDesc : (!secondDesc.isEmpty() ? secondDesc : (routeType == 1 ? "骑行导航中" : "步行导航中")));
        final String detail = arrived
                ? "导航结束"
                : (!secondDesc.isEmpty() ? secondDesc : (!stepDist.isEmpty() ? ("前方" + stepDist) : (routeType == 1 ? "高德骑行导航" : "高德步行导航")));

        final String totalRemainStr = remainDist >= 0 ? ("剩余" + formatMeters(remainDist)) : "";
        final String timeStr = remainTimeSec > 0 ? formatRemainTime(remainTimeSec) : "";
        final String remainSummary = buildRemainSummary(totalRemainStr, timeStr,
                routeType == 1 ? "骑行导航" : "步行导航");

        int progress = arrived ? 100 : 0;
        if (!arrived && totalDist > 0 && remainDist >= 0 && remainDist <= totalDist) {
            progress = clampPercent((int) Math.round((totalDist - remainDist) * 100.0 / totalDist));
        }

        final String indicatorDist = arrived
                ? "已到达"
                : (!stepDist.isEmpty() ? stepDist
                : (!firstDesc.isEmpty() ? shortStr(firstDesc, 6) : (routeType == 1 ? "骑行" : "步行")));

        final String actionHint = mapAmapFootIconToHint(iconName) + " " + firstDesc + " " + secondDesc;
        final byte[] arrowPng = FluidTemplateRouter.turnArrowPng(actionHint);
        final byte[] appIcon = FluidInjector.appIconPng(AMapHook.AMAP_PKG);
        final int meters = remainLen >= 0 ? remainLen
                : FluidTemplateRouter.distanceMeters(firstDesc, secondDesc);

        final FluidTemplateSpec spec = build2NodeNavSpec(
                "amap-" + mode,
                mode,
                headline,
                detail,
                remainSummary,
                indicatorDist,
                actionHint,
                arrowPng,
                appIcon,
                progress,
                routeType == 1 ? 0xFF18C964 : 0xFF2B8CFF,
                0
        );
        pushNavCardLocked(cl, AMapHook.SCENE_WALK_RIDE, mode, headline, detail, spec,
                actionHint, meters, progress);
    }

    // ==================================================================
    // 3. 驾车巡航红绿灯（TrafficLightConnectDevice）
    // ==================================================================

    private static void handleCruiseLocked(ClassLoader cl, String json) {
        // 主动导航进行中，巡航红绿灯不抢占主导航卡
        if (sCardInjected && (AMapHook.SCENE_CAR.equals(sActiveScene)
                || AMapHook.SCENE_WALK_RIDE.equals(sActiveScene))) {
            return;
        }
        final JSONObject root;
        try {
            root = new JSONObject(json);
        } catch (Throwable t) {
            return;
        }
        final JSONObject entity = root.optJSONObject("intentEntity");
        if (entity == null) {
            if (root.optInt("status", 1) == 0) {
                removeGuideCardLocked(cl, "cruise_status_0");
            }
            return;
        }

        final int tlStatus = entity.optInt("trafficLightStatus", 0);
        final int tlDir = entity.optInt("trafficLightDirection", 0);
        int remainSec = entity.optInt("trafficLightRemainSeconds", 0);
        if (remainSec <= 0) {
            final long ts = entity.optLong("countDownTimestamp", 0L);
            if (ts > 0L) {
                final long tsMs = ts < 10_000_000_000L ? ts * 1000L : ts;
                remainSec = (int) Math.max(0L, (tsMs - System.currentTimeMillis() + 500L) / 1000L);
            }
        }
        final String colorLabel = amapTrafficColorLabel(tlStatus);
        if (colorLabel.isEmpty() || remainSec <= 0) {
            return;
        }

        final String dirLabel = amapTrafficDirLabel(tlDir);
        final String title = dirLabel + colorLabel + "灯 " + remainSec + "秒";
        final String body = "前方路口红绿灯倒计时";
        final int badgeColor = amapTrafficColorArgb(tlStatus);

        final FluidTemplateSpec spec = new FluidTemplateSpec("amap-cruise", "center:common");
        spec.addText("B1", title, 0xFFFFFFFF, 0);
        spec.addText("C1", body, 0xB3FFFFFF, 0);
        spec.addText("C2", body, 0xB3FFFFFF, 0);
        spec.indicatorText = dirLabel + colorLabel + "灯";
        spec.addText("B", spec.indicatorText, 0xFFFFFFFF, 0);
        final String secStr = remainSec + "秒";
        final int secColor = tlStatus == 1 ? 0xFFFF4D4F : badgeColor;
        spec.addText("B0", secStr, secColor, 0);
        spec.indicatorRightText = secStr;
        spec.indicatorRightColor = secColor;
        spec.suppressArcIcon = true;
        final byte[] badge = FluidTemplateRouter.drawBadgePng(colorLabel, badgeColor, 120);
        final byte[] appIcon = FluidInjector.appIconPng(AMapHook.AMAP_PKG);
        spec.addImage("D1", badge, false);
        spec.addImage("A", badge, false);
        spec.addImage("A1", appIcon != null ? appIcon : badge, false);
        spec.setGradient(0xFF1F2A38, 0xFF0E141C);
        spec.legacyB1 = title;
        spec.legacyC1 = body;
        spec.defaultC = title;

        final String sig = "cruise|" + tlStatus + "|" + tlDir + "|" + remainSec;
        if (sig.equals(sLastNonNavSig) && sCardInjected && AMapHook.SCENE_CRUISE.equals(sActiveScene)) {
            return;
        }
        final boolean first = !sCardInjected || !AMapHook.SCENE_CRUISE.equals(sActiveScene);
        if (first) {
            NotificationBridge.clearPackage(cl, AMapHook.AMAP_PKG);
        }
        if (FluidInjector.inject(cl, AMapHook.AMAP_PKG, title, body, spec,
                GUIDE_CARD_ID, first ? 1 : 0)) {
            sCardInjected = true;
            sActiveScene = AMapHook.SCENE_CRUISE;
            sLastNonNavSig = sig;
            Log.i(TAG, "[AMAP_GUIDE_BRIDGE] pushed scene=amap-cruise, title=" + title);
        }
    }

    // ==================================================================
    // 4. 公交 / 地铁（OPPOAodConnectDevice / NotificationServiceAdapter / XiaomiUA）
    // ==================================================================

    private static void handleBusAodLocked(ClassLoader cl, String json) {
        final JSONObject root;
        try {
            root = new JSONObject(json);
        } catch (Throwable t) {
            return;
        }
        final String title = firstNonEmpty(root.optString("title", ""), root.optString("mainTitle", ""));
        final String msg = firstNonEmpty(root.optString("msg", ""), root.optString("subTitle", ""));
        if (title.isEmpty() && msg.isEmpty()) {
            return;
        }
        final String rawAll = title + " " + msg;
        final boolean isSubway = rawAll.contains("地铁") || rawAll.contains("号线") || rawAll.contains("轻轨");
        final int lineColor = isSubway ? 0xFF18C964 : 0xFF009DFF;

        // 1) 从结构化字段或文本中提取：线路名、当前站、下一站、上车站、下车站、剩余站数、剩余时间
        String lineName = firstNonEmpty(root.optString("lineName", ""), root.optString("routeName", ""),
                extractRegex(PAT_LINE, rawAll));
        if (lineName.isEmpty()) {
            lineName = isSubway ? "地铁" : "公交";
        }
        final String curStation = firstNonEmpty(
                root.optString("curStation", ""), root.optString("currentStation", ""),
                extractRegex(PAT_CUR_STATION, rawAll));
        final String boardStation = firstNonEmpty(
                root.optString("startStation", ""), root.optString("boardStation", ""),
                root.optString("getOnStation", ""),
                extractRegex(PAT_BOARD_STATION, rawAll));
        final String nextStation = firstNonEmpty(
                root.optString("nextStation", ""),
                extractRegex(PAT_NEXT_STATION, rawAll));
        final String alightStation = firstNonEmpty(
                root.optString("endStation", ""), root.optString("alightStation", ""),
                root.optString("getOffStation", ""), root.optString("destStation", ""),
                extractRegex(PAT_ALIGHT_STATION, rawAll));
        int remainStops = firstPositiveInt(root, "remainStations", "leftStationCount", "remainStop");
        if (remainStops < 0) {
            remainStops = parseRemainStopsFromText(rawAll);
        }
        String etaText = firstNonEmpty(root.optString("etaText", ""), root.optString("eta", ""),
                extractRegex(PAT_ETA, rawAll));
        if (etaText.isEmpty()) {
            final int remSec = firstPositiveInt(root, "remainTime", "route_remain_time");
            if (remSec > 0) {
                etaText = formatRemainTime(remSec);
            }
        }
        final String compactEta = compactEtaLabel(etaText);
        final String remainLabel = remainStops == 0 ? "即将到站"
                : (remainStops > 0 ? ("剩" + remainStops + "站") : "");
        final boolean hasTransfer = rawAll.contains("换乘");

        final String startNode = !curStation.isEmpty() ? curStation : boardStation;
        final String endNode = !alightStation.isEmpty() ? alightStation : nextStation;
        final boolean hasStationDetail = !startNode.isEmpty() || !nextStation.isEmpty() || !alightStation.isEmpty();

        final FluidTemplateSpec spec;
        final String cardTitle;
        final String cardBody;
        if (hasStationDetail) {
            spec = new FluidTemplateSpec("amap-bus-transit", "center:public-transit1");
            final String headerRight;
            if (!remainLabel.isEmpty() && !nextStation.isEmpty()) {
                headerRight = remainLabel + " · 下站" + shortStr(nextStation, 6);
            } else if (!remainLabel.isEmpty()) {
                headerRight = remainLabel + (!compactEta.isEmpty() ? (" · " + compactEta) : "");
            } else if (!nextStation.isEmpty()) {
                headerRight = "下一站 " + shortStr(nextStation, 8);
            } else {
                headerRight = shortStr(!title.isEmpty() ? title : msg, 12);
            }
            cardTitle = lineName + " " + headerRight;

            final StringBuilder sub = new StringBuilder();
            if (!curStation.isEmpty()) {
                sub.append("当前 ").append(curStation);
            } else if (!boardStation.isEmpty()) {
                sub.append("上车 ").append(boardStation);
            }
            if (!alightStation.isEmpty()) {
                if (sub.length() > 0) sub.append(" → ");
                sub.append(hasTransfer ? "换乘 " : "下车 ").append(alightStation);
            }
            if (!compactEta.isEmpty()) {
                if (sub.length() > 0) sub.append(" · ");
                sub.append(compactEta);
            }
            cardBody = sub.length() > 0 ? sub.toString() : (!msg.isEmpty() ? msg : title);

            spec.addSpanText("B1", cardTitle, Arrays.asList(
                    new FluidTemplateSpec.SpanItem(" " + lineName + " ", 0xFFFFFFFF, lineColor),
                    new FluidTemplateSpec.SpanItem(" " + headerRight, 0xFFFFFFFF, 0)
            ));
            spec.addText("C1", cardBody, 0xCCFFFFFF, 0);
            spec.addText("C2", cardBody, 0xCCFFFFFF, 0);

            // 真实站点进度条：当前站/上车站 → 下一站 → 下车站/换乘站
            final String n0 = !startNode.isEmpty() ? startNode : lineName;
            final String n1 = !nextStation.isEmpty() ? nextStation : endNode;
            final String n2 = !endNode.isEmpty() ? endNode : "目的地";
            final String[] nodes;
            final int[] colors;
            final boolean[] transfers;
            final int[] types;
            if (n1.isEmpty() || sameStationName(n1, n2) || sameStationName(n0, n1)) {
                nodes = new String[]{shortStr(n0, 6), shortStr(n2, 6)};
                colors = new int[]{lineColor, lineColor};
                transfers = new boolean[]{false, hasTransfer};
                types = new int[]{0, 2};
            } else {
                nodes = new String[]{shortStr(n0, 6), shortStr(n1, 6), shortStr(n2, 6)};
                colors = new int[]{lineColor, lineColor, lineColor};
                transfers = new boolean[]{false, false, hasTransfer};
                types = new int[]{0, 1, 2};
            }
            final boolean isAtStation = rawAll.contains("到站") || rawAll.contains("已到达") || remainStops == 0;
            spec.transitProcess = new FluidTemplateSpec.TransitProcessSpec(
                    nodes, colors, transfers, types, 0, isAtStation, hasTransfer);
        } else {
            spec = new FluidTemplateSpec("amap-bus-aod", "center:common");
            cardTitle = !title.isEmpty() ? title : msg;
            cardBody = !msg.isEmpty() && !msg.equals(cardTitle) ? msg : "高德公交地铁引导";
            spec.addText("B1", cardTitle, 0xFFFFFFFF, 0);
            spec.addText("C1", cardBody, 0xB3FFFFFF, 0);
            spec.addText("C2", cardBody, 0xB3FFFFFF, 0);
        }

        // 桌面指示窗：左侧线路名 + 右侧「剩余站数 + 剩余时间」
        spec.indicatorText = shortStr(!lineName.isEmpty() ? lineName : cardTitle, 6);
        spec.addText("B", spec.indicatorText, 0xFFFFFFFF, 0);
        final String rightArc = buildTransitIndicatorRight(remainLabel, compactEta, nextStation);
        if (!rightArc.isEmpty() && !rightArc.equals(spec.indicatorText)) {
            spec.addText("B0", rightArc, 0xFF66E0A3, 0);
            spec.indicatorRightText = rightArc;
            spec.indicatorRightColor = 0xFF66E0A3;
        }

        final byte[] appIcon = FluidInjector.appIconPng(AMapHook.AMAP_PKG);
        final byte[] badge = appIcon != null
                ? appIcon : FluidTemplateRouter.drawBadgePng(isSubway ? "铁" : "公", lineColor, 120);
        spec.addImage("D1", badge, false);
        spec.addImage("A", badge, false);
        spec.addImage("A1", badge, false);
        spec.setGradient(isSubway ? 0xFF083B22 : 0xFF072D4A, 0xFF05131E);
        spec.legacyB1 = cardTitle;
        spec.legacyC1 = cardBody;
        spec.defaultC = cardTitle;

        final String sig = "bus_aod|" + cardTitle + "|" + cardBody + "|" + rightArc;
        if (sig.equals(sLastNonNavSig) && sCardInjected && AMapHook.SCENE_BUS_AOD.equals(sActiveScene)) {
            return;
        }
        final boolean first = !sCardInjected || !AMapHook.SCENE_BUS_AOD.equals(sActiveScene);
        if (first) {
            NotificationBridge.clearPackage(cl, AMapHook.AMAP_PKG);
        }
        if (FluidInjector.inject(cl, AMapHook.AMAP_PKG, cardTitle, cardBody, spec,
                GUIDE_CARD_ID, 1)) {
            sCardInjected = true;
            sActiveScene = AMapHook.SCENE_BUS_AOD;
            sLastNonNavSig = sig;
            Log.i(TAG, "[AMAP_GUIDE_BRIDGE] pushed scene=" + spec.sceneName
                    + ", title=" + cardTitle + ", B=" + spec.indicatorText + ", B0=" + rightArc);
        }
    }

    private static String extractRegex(Pattern p, String text) {
        if (text == null || text.isEmpty()) {
            return "";
        }
        final Matcher m = p.matcher(text);
        if (m.find()) {
            for (int g = 1; g <= m.groupCount(); g++) {
                final String val = m.group(g);
                if (val != null && !val.trim().isEmpty()) {
                    return val.trim();
                }
            }
        }
        return "";
    }

    private static int parseRemainStopsFromText(String text) {
        if (text == null || text.isEmpty()) {
            return -1;
        }
        if (text.contains("即将到站") || text.contains("即将到达下车站")) {
            return 0;
        }
        final String raw = extractRegex(PAT_REMAIN_STOPS, text);
        if (raw.isEmpty()) {
            return -1;
        }
        if ("一".equals(raw)) return 1;
        if ("两".equals(raw)) return 2;
        try {
            return Integer.parseInt(raw);
        } catch (Throwable ignored) {
            return -1;
        }
    }

    private static String compactEtaLabel(String eta) {
        if (eta == null || eta.isEmpty()) {
            return "";
        }
        String t = eta.replace("预计", "").replace("大约", "").replace("约", "")
                .replace("剩余", "").replace("剩", "").replace("分钟", "分")
                .replace("小时", "时").replace(" ", "").trim();
        return t;
    }

    private static String buildTransitIndicatorRight(String remainLabel, String compactEta, String fallbackStation) {
        if (!remainLabel.isEmpty() && !compactEta.isEmpty()) {
            final String full = remainLabel + " " + compactEta;
            if (full.length() <= 9) {
                return full;
            }
            return remainLabel.replace("剩", "") + " " + compactEta;
        }
        if (!remainLabel.isEmpty()) {
            return remainLabel;
        }
        if (!compactEta.isEmpty()) {
            return compactEta;
        }
        return shortStr(fallbackStation, 6);
    }

    private static boolean sameStationName(String a, String b) {
        if (a == null || b == null || a.isEmpty() || b.isEmpty()) {
            return false;
        }
        final String na = a.endsWith("站") && a.length() > 2 ? a.substring(0, a.length() - 1) : a;
        final String nb = b.endsWith("站") && b.length() > 2 ? b.substring(0, b.length() - 1) : b;
        return na.equals(nb) || na.contains(nb) || nb.contains(na);
    }

    // ==================================================================
    // 5. 通用动态流体云模板（LiveCardOppoIntelligentTemplate，排除打车）
    // ==================================================================

    private static void handleLiveTemplateLocked(ClassLoader cl, String json) {
        if (AMapHook.isTaxiText(json)) {
            return;
        }
        final JSONObject root;
        try {
            root = new JSONObject(json);
        } catch (Throwable t) {
            return;
        }
        final JSONObject action = root.optJSONObject("intentAction");
        if (action != null && action.optInt("actionStatus", 0) == 2) {
            removeGuideCardLocked(cl, "live_template_ended");
            return;
        }
        final JSONObject entity = root.optJSONObject("intentEntity");
        final JSONObject src = entity != null ? entity : root;

        final String mainTitle = firstNonEmpty(
                src.optString("mainTitle", ""),
                src.optString("title", ""),
                src.optString("operation", ""),
                src.optString("first_desc", ""));
        final String subTitle = firstNonEmpty(
                src.optString("subTitle", ""),
                src.optString("content", ""),
                src.optString("desc", ""),
                src.optString("second_desc", ""));
        final String distance = src.optString("distance", "").trim();
        final String unit = src.optString("distanceUnit", "").trim();
        final String distText = formatDistUnit(distance, unit);
        final String navIconB64 = src.optString("navigationIcon", "").trim();

        final String line1 = !mainTitle.isEmpty() ? mainTitle : distText;
        final String line2 = !subTitle.isEmpty() ? subTitle : (!distText.isEmpty() && !distText.equals(line1) ? distText : "高德实时提醒");
        if (line1.isEmpty()) {
            return;
        }
        if (AMapHook.isTaxiText(line1 + " " + line2)) {
            return;
        }

        final String all = line1 + " " + line2;
        final boolean isSubway = all.contains("地铁") || all.contains("号线") || all.contains("轻轨");
        final int accent = isSubway ? 0xFF18C964 : 0xFF009DFF;

        final FluidTemplateSpec spec = new FluidTemplateSpec("amap-live-tpl", "center:common");
        spec.addText("B1", line1, 0xFFFFFFFF, 0);
        spec.addText("C1", line2, 0xB3FFFFFF, 0);
        spec.addText("C2", line2, 0xB3FFFFFF, 0);
        spec.indicatorText = !distText.isEmpty() ? distText : shortStr(line1, 8);
        spec.addText("B", spec.indicatorText, 0xFFFFFFFF, 0);
        final byte[] appIcon = FluidInjector.appIconPng(AMapHook.AMAP_PKG);
        final byte[] mainIcon = !navIconB64.isEmpty()
                ? decodeOrFallbackArrow(navIconB64, all)
                : (appIcon != null ? appIcon : FluidTemplateRouter.drawBadgePng("高", accent, 120));
        spec.addImage("D1", mainIcon, false);
        spec.addImage("A", mainIcon, false);
        spec.addImage("A1", appIcon != null ? appIcon : mainIcon, false);
        spec.setGradient(isSubway ? 0xFF0A3822 : 0xFF072D4A, 0xFF05131E);
        spec.legacyB1 = line1;
        spec.legacyC1 = line2;
        spec.defaultC = line1;

        final String sig = "live_tpl|" + line1 + "|" + line2 + "|" + spec.indicatorText;
        if (sig.equals(sLastNonNavSig) && sCardInjected
                && AMapHook.SCENE_LIVE_TEMPLATE.equals(sActiveScene)) {
            return;
        }
        final boolean first = !sCardInjected || !AMapHook.SCENE_LIVE_TEMPLATE.equals(sActiveScene);
        if (first) {
            NotificationBridge.clearPackage(cl, AMapHook.AMAP_PKG);
        }
        if (FluidInjector.inject(cl, AMapHook.AMAP_PKG, line1, line2, spec,
                GUIDE_CARD_ID, first ? 1 : 0)) {
            sCardInjected = true;
            sActiveScene = AMapHook.SCENE_LIVE_TEMPLATE;
            sLastNonNavSig = sig;
            Log.i(TAG, "[AMAP_GUIDE_BRIDGE] pushed scene=amap-live-tpl, title=" + line1);
        }
    }

    // ==================================================================
    // 导航 2 段进度条构建 + 震动状态机
    // ==================================================================

    private static FluidTemplateSpec build2NodeNavSpec(String sceneName,
                                                       String mode,
                                                       String headline,
                                                       String detail,
                                                       String remainSummary,
                                                       String indicatorDist,
                                                       String actionHint,
                                                       byte[] arrowPng,
                                                       byte[] appIcon,
                                                       int progress,
                                                       int accentColor,
                                                       int redLightSeconds) {
        final FluidTemplateSpec spec = new FluidTemplateSpec(sceneName, "center:common");
        spec.addText("B1", headline, 0xFFFFFFFF, 0);
        if (detail != null && !detail.isEmpty()) {
            spec.addText("C1", detail, 0xB3FFFFFF, 0);
            spec.addText("C2", detail, 0xB3FFFFFF, 0);
        }

        final String indText = (indicatorDist != null && !indicatorDist.isEmpty())
                ? shortStr(indicatorDist, 8) : shortStr(headline, 8);
        spec.indicatorText = indText;
        if (!indText.isEmpty()) {
            spec.addText("B", indText, 0xFFFFFFFF, 0);
        }
        if (redLightSeconds > 0) {
            final String secStr = redLightSeconds + "秒";
            spec.addText("B0", secStr, 0xFFFF4D4F, 0);
            spec.indicatorRightText = secStr;
            spec.indicatorRightColor = 0xFFFF4D4F;
        }

        spec.suppressArcIcon = true;
        final byte[] turnImg = arrowPng != null ? arrowPng
                : FluidTemplateRouter.turnArrowPng(actionHint);
        if (turnImg != null) {
            spec.addImage("D1", turnImg, false);
            spec.addImage("A", turnImg, false);
            spec.addImage("A1", turnImg, false);
        } else if (appIcon != null) {
            spec.addImage("D1", appIcon, false);
            spec.addImage("A1", appIcon, false);
        }

        final int safePct = clampPercent(progress);
        final byte[] d12 = FluidTemplateRouter.drawNavModeIconPng(mode);
        spec.process = new FluidTemplateSpec.ProcessSpec(
                1,
                1,
                safePct,
                0x33FFFFFF,
                accentColor,
                d12 != null ? d12 : appIcon,
                new String[]{shortStr(remainSummary, 16), "目的地"}
        );
        spec.setGradient(0xFF19222C, 0xFF0C1016);
        spec.legacyB1 = headline;
        spec.legacyC1 = (detail != null && !detail.isEmpty()) ? detail : remainSummary;
        spec.defaultC = headline;
        return spec;
    }

    private static void pushNavCardLocked(ClassLoader cl, String scene, String mode,
                                          String title, String body, FluidTemplateSpec spec,
                                          String actionHint, int meters, int progress) {
        final String indB = spec.indicatorText != null ? spec.indicatorText : "";
        final String indB0 = spec.indicatorRightText != null ? spec.indicatorRightText : "";
        final String renderSig = scene + "|" + mode + "|" + title + "|" + body
                + "|" + indB + "|" + indB0 + "|" + progress;
        if (renderSig.equals(sNavSession.lastRenderSig)
                && sCardInjected && scene.equals(sActiveScene)) {
            return;
        }
        final boolean first = !sCardInjected || !scene.equals(sActiveScene)
                || !mode.equals(sNavSession.mode);
        if (first) {
            NotificationBridge.clearPackage(cl, AMapHook.AMAP_PKG);
            sNavSession.mode = mode;
            sNavSession.hasState = false;
        }
        final boolean shouldVibrate = evaluateNavVibrationLocked(first, actionHint, meters);
        final int notifyLevel = shouldVibrate ? 1 : 0;

        if (FluidInjector.inject(cl, AMapHook.AMAP_PKG, title, body, spec,
                GUIDE_CARD_ID, notifyLevel)) {
            sCardInjected = true;
            sActiveScene = scene;
            sNavSession.lastRenderSig = renderSig;
            Log.i(TAG, "[AMAP_GUIDE_BRIDGE] pushed scene=" + spec.sceneName
                    + ", title=" + title + ", B=" + indB + ", B0=" + indB0
                    + ", meters=" + meters + ", progress=" + progress
                    + ", vibrate=" + shouldVibrate);
        }
    }

    private static boolean evaluateNavVibrationLocked(boolean first, String actionHint, int meters) {
        final int curAngle = FluidTemplateRouter.turnAngle(actionHint);
        final int curBucket = navBucketForMeters(meters);
        final boolean curOffRoute = isOffRouteText(actionHint);
        if (first || !sNavSession.hasState) {
            sNavSession.hasState = true;
            sNavSession.lastAngle = curAngle;
            sNavSession.lastMeters = meters;
            sNavSession.lastBucket = curBucket;
            sNavSession.lastOffRoute = curOffRoute;
            return true;
        }
        if (curOffRoute && !sNavSession.lastOffRoute) {
            sNavSession.lastOffRoute = true;
            sNavSession.lastAngle = curAngle;
            sNavSession.lastMeters = meters;
            sNavSession.lastBucket = curBucket;
            return true;
        }
        sNavSession.lastOffRoute = curOffRoute;

        final boolean angleChanged = curAngle != 0 && curAngle != sNavSession.lastAngle;
        final boolean jumpedFurther = meters >= 0 && sNavSession.lastMeters >= 0
                && meters > sNavSession.lastMeters + 30;
        if (angleChanged || jumpedFurther) {
            sNavSession.lastAngle = curAngle != 0 ? curAngle : sNavSession.lastAngle;
            sNavSession.lastMeters = meters;
            sNavSession.lastBucket = curBucket;
            return false;
        }

        final boolean enteredCloser = curBucket > sNavSession.lastBucket && curBucket > 0;
        if (meters >= 0) {
            sNavSession.lastMeters = meters;
        }
        if (curBucket > sNavSession.lastBucket) {
            sNavSession.lastBucket = curBucket;
        }
        return enteredCloser;
    }

    private static int navBucketForMeters(int meters) {
        if (meters < 0) {
            return 0;
        }
        if (meters <= 20) {
            return 3;
        }
        if (meters <= 100) {
            return 2;
        }
        if (meters <= 200) {
            return 1;
        }
        return 0;
    }

    // ==================================================================
    // 图标与文案工具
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
                Log.w(TAG, "[AMAP_GUIDE_BRIDGE] decode turn icon failed: " + t.getClass().getSimpleName());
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

    /** 将高德步行/骑行 icon 文件名映射到方向提示词，供 {@link FluidTemplateRouter#turnArrowPng} 生成箭头。 */
    private static String mapAmapFootIconToHint(String iconName) {
        if (iconName == null || iconName.isEmpty()) {
            return "";
        }
        final String s = iconName.toLowerCase();
        if (s.contains("turn_left_diagonal") || s.contains("action3")) {
            return "左前方";
        }
        if (s.contains("turn_right_diagonal") || s.contains("action4")) {
            return "右前方";
        }
        if (s.contains("turn_left") || s.contains("action1")) {
            return "左转";
        }
        if (s.contains("turn_right") || s.contains("action2")) {
            return "右转";
        }
        if (s.contains("action5")) {
            return "左后方";
        }
        if (s.contains("action6")) {
            return "右后方";
        }
        if (s.contains("action_7") || s.contains("action_8")) {
            return "掉头";
        }
        if (s.contains("action0") || s.contains("crosswalk") || s.contains("flyover")
                || s.contains("underpass")) {
            return "直行";
        }
        return "";
    }

    private static String buildTrafficSummary(int status, int dir, int remainSec) {
        if (remainSec <= 0) {
            return "";
        }
        final String color = amapTrafficColorLabel(status);
        if (color.isEmpty()) {
            return "";
        }
        return amapTrafficDirLabel(dir) + color + "灯" + remainSec + "秒";
    }

    /** DriveLiveViewMsgFormatterForOppo#d 精确枚举：1=红, 2=绿, 3=黄。 */
    private static String amapTrafficColorLabel(int status) {
        switch (status) {
            case 1:
                return "红";
            case 2:
                return "绿";
            case 3:
                return "黄";
            default:
                return "";
        }
    }

    /** DriveLiveViewMsgFormatterForOppo#d 精确枚举：1=右转, 2=左转, 3=直行。 */
    private static String amapTrafficDirLabel(int dir) {
        switch (dir) {
            case 1:
                return "右转";
            case 2:
                return "左转";
            case 3:
                return "直行";
            default:
                return "";
        }
    }

    private static int amapTrafficColorArgb(int status) {
        switch (status) {
            case 1:
                return 0xFFE53935;
            case 2:
                return 0xFF18C964;
            case 3:
                return 0xFFFFB300;
            default:
                return 0xFF009DFF;
        }
    }

    private static String formatDistUnit(String distance, String unit) {
        if (distance == null || distance.isEmpty()) {
            return "";
        }
        final String d = distance.trim();
        final String u = unit == null ? "" : unit.trim();
        if (u.isEmpty() || d.endsWith(u)) {
            return d;
        }
        return d + u;
    }

    private static String formatMeters(int meters) {
        if (meters < 0) {
            return "";
        }
        if (meters >= 1000) {
            final double km = meters / 1000.0;
            return String.format(java.util.Locale.US, "%.1f公里", km);
        }
        return meters + "米";
    }

    private static String formatRemainTime(int sec) {
        if (sec <= 0) {
            return "";
        }
        final int mins = Math.max(1, (sec + 30) / 60);
        if (mins >= 60) {
            final int h = mins / 60;
            final int m = mins % 60;
            return m > 0 ? (h + "小时" + m + "分") : (h + "小时");
        }
        return mins + "分钟";
    }

    private static String buildRemainSummary(String dis, String time, String fallback) {
        final String d = dis == null ? "" : dis.trim();
        final String t = time == null ? "" : time.trim();
        if (!d.isEmpty() && !t.isEmpty()) {
            return d + "，" + t;
        }
        if (!d.isEmpty()) {
            return d;
        }
        if (!t.isEmpty()) {
            return t;
        }
        return fallback;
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

    private static String firstNonEmpty(String... vals) {
        for (String v : vals) {
            if (v != null && !v.trim().isEmpty()) {
                return v.trim();
            }
        }
        return "";
    }

    private static int clampPercent(int pct) {
        return Math.max(0, Math.min(100, pct));
    }

    private static String shortStr(String s, int maxChars) {
        if (s == null) {
            return "";
        }
        final String t = s.trim();
        return t.length() <= maxChars ? t : t.substring(0, maxChars);
    }
}

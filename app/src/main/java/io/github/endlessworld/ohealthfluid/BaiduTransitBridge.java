package io.github.endlessworld.ohealthfluid;

import android.app.Application;
import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;
import android.content.IntentFilter;
import android.os.Build;
import android.util.Log;

import org.json.JSONArray;
import org.json.JSONObject;

import java.lang.reflect.Method;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.concurrent.atomic.AtomicBoolean;

import io.github.libxposed.api.XposedModule;

/**
 * 百度地图公交/地铁实时引导桥接器（运行在 {@code com.heytap.health} 进程内）。
 *
 * <p>接收 {@link BaiduTransitHook} 从百度地图发出的 {@code com.baidu.baidumaps.xposed.BUS_GUIDE_INFO}
 * 定向广播，直接利用结构化的路线全量站点、当前所在站/绑站、实时车辆到站与换乘信息，
 * 渲染手表原生公交/地铁流体云卡片（{@code center:public-transit1} /
 * {@code center:realtime_vehicle_arrival} / {@code center:public-transit-arrive}），
 * 并在剩余 2 站、1 站、到站、换乘时精准震动。
 */
final class BaiduTransitBridge {

    private static final String TAG = "OHealthFluidUnlock";

    /** 专用于百度公交/地铁实时引导的稳定卡片 id，避免与普通通知 id 冲突。 */
    private static final int TRANSIT_CARD_ID = 0x54524E53;
    private static final long ACTIVE_TIMEOUT_MS = 120_000L;
    private static final long RIDING_PRIORITY_MS = 20_000L;

    private static final AtomicBoolean REGISTERED = new AtomicBoolean(false);
    private static volatile ClassLoader sClassLoader;

    private static final Object LOCK = new Object();
    private static TransitSession sSession = new TransitSession();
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

        boolean injected = false;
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
            injected = false;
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
            xp.log(Log.WARN, TAG, "[BAIDU_TRANSIT_BRIDGE] hook Application#onCreate failed: " + t);
        }
    }

    /** 当前是否正由百度实时公交/地铁结构化广播驱动（用于压制重复的普通公交通知）。 */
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
                    final int type = intent.getIntExtra(BaiduTransitHook.EXTRA_TYPE, -1);
                    final String json = intent.getStringExtra(BaiduTransitHook.EXTRA_JSON);
                    if (json != null && !json.isEmpty()) {
                        handleBroadcast(type, json);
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
            xp.log(Log.INFO, TAG, "[BAIDU_TRANSIT_BRIDGE] registered receiver for "
                    + BaiduTransitHook.ACTION_BUS_GUIDE_INFO);
            return true;
        } catch (Throwable t) {
            REGISTERED.set(false);
            xp.log(Log.ERROR, TAG, "[BAIDU_TRANSIT_BRIDGE] registerReceiver failed: " + t);
            return false;
        }
    }

    private static void handleBroadcast(int type, String json) {
        final ClassLoader cl = sClassLoader;
        if (cl == null) {
            return;
        }
        try {
            final JSONObject root = new JSONObject(json);
            synchronized (LOCK) {
                if (type == 8 || type == 11 || type == 12) {
                    // 导航结束 / 启动失败 / 隐私拒绝 → 撤卡并重置会话
                    final boolean wasInjected = sSession.injected;
                    sSession.reset();
                    sLastActiveMs = 0L;
                    if (wasInjected) {
                        FluidInjector.remove(cl, BaiduTransitHook.BAIDU_MAP_PKG, TRANSIT_CARD_ID);
                        Log.i(TAG, "[BAIDU_TRANSIT_BRIDGE] removed card on type=" + type);
                    }
                    return;
                }

                sLastActiveMs = System.currentTimeMillis();

                switch (type) {
                    case 1: // NAV_START
                        sSession.reset();
                        NotificationBridge.clearPackage(cl, BaiduTransitHook.BAIDU_MAP_PKG);
                        return;
                    case 2: // OVERVIEW
                        parseOverview(root, sSession);
                        Log.i(TAG, "[BAIDU_TRANSIT_BRIDGE] overview steps=" + sSession.steps.size());
                        return;
                    case 3: // BIND_DATA（当前所在站 / 剩余站数 / 进出站口）
                        parseBindData(root, sSession);
                        sSession.lastBindMs = System.currentTimeMillis();
                        sSession.inTransfer = false;
                        pushTransitCard(cl, sSession, false);
                        return;
                    case 4: // REALTIME（实时公交/地铁到站）
                        parseRealtime(root, sSession);
                        final boolean ridingRecent = !sSession.curStation.isEmpty()
                                && (System.currentTimeMillis() - sSession.lastBindMs) < RIDING_PRIORITY_MS;
                        if (!ridingRecent) {
                            pushRealtimeCard(cl, sSession);
                        }
                        return;
                    case 5: // ETA
                        parseEta(root, sSession);
                        if (sSession.injected && !sSession.curStation.isEmpty()) {
                            pushTransitCard(cl, sSession, false);
                        }
                        return;
                    case 9: // TRANSFER
                        sSession.inTransfer = true;
                        pushTransitCard(cl, sSession, true);
                        return;
                    case 10: // TRANSFER_END
                        sSession.inTransfer = false;
                        return;
                    default:
                        return;
                }
            }
        } catch (Throwable t) {
            Log.w(TAG, "[BAIDU_TRANSIT_BRIDGE] handleBroadcast error (type=" + type + "): " + t);
        }
    }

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

        injectIfChanged(cl, s, title, body, spec, vibFp);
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

        injectIfChanged(cl, s, spec.legacyB1, dirText, spec, transitVibFp(s.rtRemainStations));
    }

    private static void injectIfChanged(ClassLoader cl, TransitSession s,
                                        String title, String body,
                                        FluidTemplateSpec spec, int vibFp) {
        final String renderSig = spec.keyTypes + "|" + title + "|" + body + "|" + spec.indicatorText
                + "|" + s.remainStations + "|" + s.rtRemainStations;
        if (renderSig.equals(s.lastRenderSig)) {
            return;
        }
        final boolean first = !s.injected;
        if (first) {
            // 首次接管前先清掉老通知桥接可能提前发出的百度地图卡片，防止双卡或覆盖
            NotificationBridge.clearPackage(cl, BaiduTransitHook.BAIDU_MAP_PKG);
        }
        final boolean vibChanged = s.injected && vibFp != s.lastVibFp && vibFp != 8100;
        final int notifyLevel = (first || vibChanged) ? 1 : 0;

        if (FluidInjector.inject(cl, BaiduTransitHook.BAIDU_MAP_PKG,
                title, body, spec, TRANSIT_CARD_ID, notifyLevel)) {
            s.injected = true;
            s.lastVibFp = vibFp;
            s.lastRenderSig = renderSig;
            Log.i(TAG, "[BAIDU_TRANSIT_BRIDGE] pushed scene=" + spec.sceneName
                    + ", title=" + title + ", vibrate=" + (notifyLevel == 1)
                    + " (remain=" + s.remainStations + ", rtRemain=" + s.rtRemainStations + ")");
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

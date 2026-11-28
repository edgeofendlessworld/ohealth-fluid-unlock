package io.github.endlessworld.ohealthfluid;

import android.graphics.Bitmap;
import android.graphics.Canvas;
import android.graphics.Paint;
import android.graphics.Path;
import android.util.Log;

import java.io.ByteArrayOutputStream;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * 应用/场景流体云模板路由器。
 *
 * <p>根据反编译手表桌面（{@code com.heytap.wearable.launcher}）的 {@code FluidDetailsView}、
 * {@code FluidProtoMapper} 与 {@code FluidExpandTemplate1~4}，将白名单应用的通知精准映射到
 * 手表原生支持的 5 大类模板，而不是全部退化成 {@code center:compat}：
 * <ol>
 *   <li><b>取餐码 / 取件码</b> → {@code access-code}（{@code B4} 大号取码 + {@code B1}/{@code C1}/{@code C2}）</li>
 *   <li><b>航班 / 高铁 / 12306</b> → {@code custom:travel}（出发/到达站、时间、车次/航班号、检票/登机口）</li>
 *   <li><b>公交 / 地铁出行与到站</b> → {@code center:public-transit-arrive} /
 *       {@code center:realtime_vehicle_arrival} / {@code center:public-transit1}（多站进度条）</li>
 *   <li><b>外卖 / 快递（3 段进度）</b> → {@code center:common} + {@code ProcessInfo(allSteps=3)}</li>
 *   <li><b>打车 / 骑行（2 段进度）</b> → {@code center:common} + {@code ProcessInfo(allSteps=2)} + 车牌高亮标签</li>
 *   <li><b>地图导航</b> → {@code center:compat} + 方位箭头 {@code A1}/{@code D1} + 距离指示窗 {@code B}</li>
 * </ol>
 */
final class FluidTemplateRouter {

    private static final String TAG = "OHealthFluidUnlock";

    // ---- 正则模式 ----

    private static final Pattern PICKUP_CODE_PATTERN = Pattern.compile(
            "(?:取餐码|取单码|取件码|取货码|提货码|取票码|凭证码|核销码|凭码)"
                    + "[：:\\s#为是]*([A-Za-z0-9]{1,5}(?:-[A-Za-z0-9]{1,5}){0,3})");

    private static final Pattern PLATE_PATTERN = Pattern.compile(
            "([京津沪渝冀豫云辽黑湘皖鲁新苏浙赣鄂桂甘晋蒙陕吉闽贵粤青藏川宁琼使领]"
                    + "[A-Z][·•\\-\\s]?[A-Z0-9]{5,6})");

    private static final Pattern TRAIN_NO_PATTERN = Pattern.compile(
            "\\b([GDCZTKYL]\\d{1,4})\\b");

    private static final Pattern FLIGHT_NO_PATTERN = Pattern.compile(
            "\\b((?:CA|MU|CZ|HU|ZH|MF|3U|SC|9C|HO|GS|FM|KN|EU|TV|GJ|JD|PN|8L|G5|OQ|DR|KY|QW|NS|DZ|RY|BK|GT|UQ|Y8)\\d{3,4})\\b");

    private static final Pattern TIME_PATTERN = Pattern.compile("([01]?\\d|2[0-3]):([0-5]\\d)");

    private static final Pattern ROUTE_PAIR_PATTERN = Pattern.compile(
            "([\\u4e00-\\u9fa5]{2,6}站?)\\s*(?:-|—|–|→|->|至|到|开往)\\s*([\\u4e00-\\u9fa5]{2,6}站?)");

    private static final Pattern GATE_PATTERN = Pattern.compile(
            "((?:检票口|登机口|候车室|站台|口)[：:\\s]*[A-Za-z0-9\\u4e00-\\u9fa5]{1,8})");

    private static final Pattern SEAT_PATTERN = Pattern.compile(
            "(\\d{1,2}车\\d{1,3}[A-Fa-f]?号?|T\\d航站楼|[A-Z]\\d{1,2}值机)");

    private static final Pattern TRANSIT_LINE_PATTERN = Pattern.compile(
            "(\\d{1,4}路|\\d{1,2}号线|快线\\d+号?|BRT\\d*|地铁[\\u4e00-\\u9fa50-9]{1,6}线)");

    private static final Pattern STOPS_LEFT_PATTERN = Pattern.compile(
            "(?:还有|距|剩余|剩)\\s*(\\d{1,2})\\s*站");

    private static final Pattern NEXT_STATION_PATTERN = Pattern.compile(
            "(?:下一站|即将到达|到达|当前站)[：:\\s]*([\\u4e00-\\u9fa5A-Za-z0-9]{2,10})");

    private static final Pattern DIRECTION_PATTERN = Pattern.compile(
            "(开往[\\u4e00-\\u9fa5A-Za-z0-9]{2,10}(?:方向)?)");

    private static final Pattern ETA_MIN_PATTERN = Pattern.compile(
            "(?:约|预计|还有|剩余|剩)?\\s*(\\d{1,3})\\s*(?:分钟|分)");

    private static final Pattern REMAIN_DIST_PATTERN = Pattern.compile(
            "(?:剩余|剩|全程|距目的地)\\s*([0-9]+(?:\\.[0-9]+)?)\\s*(公里|千米|米|km|KM|m)");

    private static final Pattern DISTANCE_PATTERN = Pattern.compile(
            "([0-9]+(?:\\.[0-9]+)?)\\s*(公里|千米|米|km|KM|m)");

    /** 记录每次导航会话观测到的最大剩余距离（米），用于估算 2 段进度条百分比。 */
    private static final java.util.Map<String, Integer> NAV_MAX_REMAIN_METERS =
            new java.util.concurrent.ConcurrentHashMap<>();

    private FluidTemplateRouter() {
    }

    /**
     * 按包名 + 通知文案路由到最佳手表原生流体云模板。
     */
    static FluidTemplateSpec route(String pkg, String title, String body, byte[] appIcon) {
        return route(pkg, title, body, appIcon, null);
    }

    static FluidTemplateSpec route(String pkg, String title, String body,
                                   byte[] appIcon, byte[] notifIcon) {
        final String safeTitle = title == null ? "" : title.trim();
        final String safeBody = body == null ? "" : body.trim();
        final String all = safeTitle + " " + safeBody;

        // 1) 取餐码 / 取件码（跨 App 识别：麦当劳/瑞幸/美团/饿了么/菜鸟/支付宝/京东/取单码）
        final String pickupCode = extractPickupCode(all);
        if (!pickupCode.isEmpty() || "com.heytap.health:pickup".equals(pkg)) {
            return buildAccessCode(pkg, safeTitle, safeBody, pickupCode, appIcon);
        }

        // 2) 航班 / 高铁 / 12306
        if (isTravelApp(pkg) || looksLikeTravelTicket(all)) {
            return buildTravel(pkg, safeTitle, safeBody, appIcon);
        }

        // 3) 公交 / 地铁出行、到站提醒（优先于普通地图导航，避免被导航抢走）
        if (looksLikePublicTransit(pkg, all)) {
            return buildPublicTransit(pkg, safeTitle, safeBody, appIcon);
        }

        // 4) 打车 / 骑行（2 段进度条；地图 App 自身的骑行导航走导航模板，不抢走）
        if (isRideHailingApp(pkg) || (!isMapApp(pkg) && looksLikeRideHailing(all))
                || (isMapApp(pkg) && PLATE_PATTERN.matcher(all).find())) {
            return buildRideHailing(pkg, safeTitle, safeBody, appIcon);
        }

        // 5) 外卖 / 快递（3 段进度条）
        if (isDeliveryOrExpressApp(pkg) || looksLikeDeliveryOrExpress(all)) {
            return buildDeliveryOrExpress(pkg, safeTitle, safeBody, appIcon);
        }

        // 6) 地图导航（百度地图 / 高德地图）
        if (isMapApp(pkg)) {
            return buildNavigation(pkg, safeTitle, safeBody, appIcon, notifIcon);
        }

        // 7) 通用白名单卡片兜底
        return buildCommonFallback(pkg, safeTitle, safeBody, appIcon);
    }

    // ------------------------------------------------------------------
    // 场景 1：取餐码 / 取件码（access-code）
    // ------------------------------------------------------------------

    private static FluidTemplateSpec buildAccessCode(String pkg, String title, String body,
                                                     String code, byte[] appIcon) {
        // 必须带 "center:" 前缀：jg0.f 只放行包含 "center:" 或 "custom:" 的 KEY_TYPES，
        // 否则会重置为 "center:common"；手表侧检查 contains("access-code")。
        final FluidTemplateSpec spec = new FluidTemplateSpec("access-code", "center:access-code");
        final String displayCode = code.isEmpty() ? firstShortToken(title, body) : code;
        final String cardTitle = title.isEmpty() ? "取码提醒" : title;
        final String detail = body.isEmpty() ? cardTitle : body;

        // 手表 Le6/b0;->d (access-code 分支) 严格映射：
        //   C1 (hash 2126) -> a1 (第一大号取码文本)
        //   C2 (hash 2127) -> b1 (第二行副文)
        //   B1 (hash 2095) -> c1 (第三行标题/来源)
        //   D20            -> Z0 (取码图标)
        spec.addText("C1", !displayCode.isEmpty() ? displayCode : cardTitle, 0xFFFFFFFF, 0);
        spec.addText("C2", detail, 0xCCFFFFFF, 0);
        spec.addText("B1", cardTitle, 0xFFFFFFFF, 0);
        if (!displayCode.isEmpty()) {
            spec.addText("B4", displayCode, 0xFFFFFFFF, 0);
        }

        spec.indicatorText = displayCode.isEmpty() ? shortSummary(cardTitle, 6) : displayCode;
        spec.addText("B", spec.indicatorText, 0xFFFFD166, 0);

        final byte[] icon = appIcon != null ? appIcon : drawBadgePng("码", 0xFFFF9800, 120);
        spec.addImage("D20", icon, false);
        spec.addImage("D1", icon, false);
        spec.addImage("A1", icon, false);

        spec.setGradient(0xFF472B08, 0xFF1A1105);
        spec.legacyB1 = displayCode.isEmpty() ? cardTitle : (displayCode + " · " + cardTitle);
        spec.legacyC1 = detail;
        spec.defaultC = spec.legacyB1;
        spec.stateFingerprint = ("code:" + displayCode).hashCode();
        return spec;
    }

    // ------------------------------------------------------------------
    // 场景 2：航班 / 高铁 / 12306（custom:travel）
    // ------------------------------------------------------------------

    private static FluidTemplateSpec buildTravel(String pkg, String title, String body,
                                                 byte[] appIcon) {
        final FluidTemplateSpec spec = new FluidTemplateSpec("travel", "custom:travel");
        final String all = title + " " + body;

        final String number = extractFirstGroup(TRAIN_NO_PATTERN, all,
                extractFirstGroup(FLIGHT_NO_PATTERN, all, ""));
        final String[] stations = extractStationPair(all);
        final String[] times = extractTimes(all);
        final String gate = extractFirstGroup(GATE_PATTERN, all, "");
        final String seat = extractFirstGroup(SEAT_PATTERN, all, "");

        final String depStation = stations[0];
        final String arrStation = stations[1];
        final String depTime = times[0];
        final String arrTime = times[1];

        // 手表 e6/w.l 专属 travel 槽位
        spec.addText("title", title.isEmpty() ? (number.isEmpty() ? "出行行程" : number) : title);
        if (!number.isEmpty()) {
            spec.addText("number", number, 0xFF66C7FF, 0);
            spec.addText("compatLeftText", number, 0xFFFFFFFF, 0);
        }
        if (!depStation.isEmpty()) {
            spec.addText("departureStation", depStation);
        }
        if (!arrStation.isEmpty()) {
            spec.addText("arrivalStation", arrStation);
        }
        if (!depTime.isEmpty()) {
            spec.addText("departureTime", depTime, 0xFFFFFFFF, 0);
        }
        if (!arrTime.isEmpty()) {
            spec.addText("arrivalTime", arrTime, 0xCCFFFFFF, 0);
        }
        final String sub1 = !gate.isEmpty() ? gate : (!depTime.isEmpty() ? (depTime + " 出发") : body);
        final String sub2 = !seat.isEmpty() ? seat : body;
        spec.addText("subTitle1", sub1, 0xFFFFD166, 0);
        if (!sub2.isEmpty() && !sub2.equals(sub1)) {
            spec.addText("subTitle2", sub2, 0xCCFFFFFF, 0);
        }
        final String rightCompat = !gate.isEmpty() ? gate : (!depTime.isEmpty() ? depTime : "");
        if (!rightCompat.isEmpty()) {
            spec.addText("compatRightText", rightCompat, 0xFFFFD166, 0);
        }

        // 同时补 B1/C1/C2 兜底，兼容回落到 center:common 的固件
        final String headline = !depStation.isEmpty() && !arrStation.isEmpty()
                ? (depStation + " → " + arrStation)
                : (title.isEmpty() ? number : title);
        spec.addText("B1", headline);
        spec.addText("C1", sub1, 0xFFFFD166, 0);
        if (!sub2.isEmpty()) {
            spec.addText("C2", sub2, 0xCCFFFFFF, 0);
        }

        spec.indicatorText = !gate.isEmpty() ? shortSummary(gate, 8)
                : (!number.isEmpty() ? number : shortSummary(headline, 8));
        spec.addText("B", spec.indicatorText, 0xFF66C7FF, 0);

        final byte[] icon = appIcon != null ? appIcon : drawBadgePng("行", 0xFF0088FF, 120);
        spec.addImage("icon", icon, false);
        spec.addImage("D1", icon, false);
        spec.addImage("A1", icon, false);

        spec.setGradient(0xFF0A2F52, 0xFF061524);
        spec.legacyB1 = headline;
        spec.legacyC1 = sub1;
        spec.legacyC2 = sub2;
        spec.defaultC = headline;
        spec.stateFingerprint = ("travel:" + number + "|" + gate + "|" + depTime).hashCode();
        return spec;
    }

    // ------------------------------------------------------------------
    // 场景 3：公交 / 地铁出行与到站提醒
    // ------------------------------------------------------------------

    private static FluidTemplateSpec buildPublicTransit(String pkg, String title, String body,
                                                        byte[] appIcon) {
        final String all = title + " " + body;
        final String line = extractFirstGroup(TRANSIT_LINE_PATTERN, all, "");
        final String stopsStr = extractFirstGroup(STOPS_LEFT_PATTERN, all, "");
        final String etaMin = extractFirstGroup(ETA_MIN_PATTERN, all, "");
        final String nextStation = extractFirstGroup(NEXT_STATION_PATTERN, all, "");
        final String direction = extractFirstGroup(DIRECTION_PATTERN, all, "");
        final boolean isSubway = all.contains("地铁") || all.contains("号线") || all.contains("轻轨");
        final int lineColor = isSubway ? 0xFF18C964 : 0xFF009DFF;
        final byte[] transitIcon = appIcon != null ? appIcon
                : drawBadgePng(isSubway ? "铁" : "公", lineColor, 120);

        // 3a) 已到站 / 即将到站 → center:public-transit-arrive
        if (all.contains("已到站") || all.contains("即将到站") || all.contains("准备下车")
                || all.contains("进站")) {
            final FluidTemplateSpec spec = new FluidTemplateSpec(
                    "transit-arrive", "center:public-transit-arrive");
            final String statusText = all.contains("已到站") ? "已到站" : "即将到站";
            final String mainTitle = !nextStation.isEmpty() ? nextStation
                    : (!line.isEmpty() ? line : (title.isEmpty() ? statusText : title));

            if (!line.isEmpty()) {
                spec.addSpanText("B1", line + " " + mainTitle, Arrays.asList(
                        new FluidTemplateSpec.SpanItem(" " + line + " ", 0xFFFFFFFF, lineColor),
                        new FluidTemplateSpec.SpanItem(" " + mainTitle, 0xFFFFFFFF, 0)
                ));
            } else {
                spec.addText("B1", mainTitle);
            }
            spec.addText("C2", statusText, 0xFF66E0A3, 0);
            spec.addText("C1", body.isEmpty() ? statusText : body, 0xCCFFFFFF, 0);
            spec.indicatorText = statusText;
            spec.addText("B", spec.indicatorText, 0xFF66E0A3, 0);

            spec.addImage("D1", transitIcon, false);
            spec.addImage("A1", transitIcon, false);
            spec.setGradient(isSubway ? 0xFF083B22 : 0xFF072D4A, 0xFF05131E);
            spec.legacyB1 = mainTitle;
            spec.legacyC1 = statusText;
            spec.defaultC = mainTitle;
            spec.stateFingerprint = ("arrive:" + line + "|" + statusText).hashCode();
            return spec;
        }

        // 3b) 实时车辆到站（候车中：还有 N 站 / N 分钟）→ center:realtime_vehicle_arrival
        if (!stopsStr.isEmpty() || (!etaMin.isEmpty() && !all.contains("下一站"))) {
            final FluidTemplateSpec spec = new FluidTemplateSpec(
                    "realtime-vehicle", "center:realtime_vehicle_arrival");
            final String routeLabel = line.isEmpty() ? (title.isEmpty() ? "实时公交" : title) : line;
            final String etaLabel = !stopsStr.isEmpty()
                    ? (stopsStr + "站" + (etaMin.isEmpty() ? "" : (" · " + etaMin + "分")))
                    : (etaMin + "分钟");

            spec.addSpanText("B1", routeLabel, Arrays.asList(
                    new FluidTemplateSpec.SpanItem(" " + routeLabel + " ", 0xFFFFFFFF, lineColor)
            ));
            final String dirText = !direction.isEmpty() ? direction
                    : (!body.isEmpty() ? body : title);
            spec.addText("C2", dirText, 0xCCFFFFFF, 0);
            spec.addText("C4", etaLabel, 0xFF66E0A3, 0);
            spec.addText("C5", body.isEmpty() ? dirText : body, 0xB3FFFFFF, 0);
            spec.addText("G5", "实时", 0xFFFFFFFF, lineColor);
            spec.addText("C1", etaLabel + " " + dirText, 0xCCFFFFFF, 0);

            spec.indicatorText = !stopsStr.isEmpty() ? (stopsStr + "站") : (etaMin + "分");
            spec.addText("B", spec.indicatorText, 0xFF66E0A3, 0);

            spec.addImage("D1", transitIcon, false);
            spec.addImage("A1", transitIcon, false);
            spec.setGradient(0xFF072D4A, 0xFF05131E);
            spec.legacyB1 = routeLabel + " " + etaLabel;
            spec.legacyC1 = dirText;
            spec.defaultC = spec.legacyB1;
            // 只在剩余站数变化且 <= 2 站时震动提醒
            final int stopsNum = safeInt(stopsStr, 9);
            spec.stateFingerprint = stopsNum <= 2 ? (8100 + stopsNum) : 8100;
            return spec;
        }

        // 3c) 乘车中多站进度 → center:public-transit1 + TransitProcessSpec
        final FluidTemplateSpec spec = new FluidTemplateSpec(
                "public-transit", "center:public-transit1");
        final String curNode = !line.isEmpty() ? line : "当前";
        final String midNode = !nextStation.isEmpty() ? nextStation : "下一站";
        final boolean transfer = all.contains("换乘");
        final String endNode = transfer ? "换乘站" : "下车站";

        if (!line.isEmpty()) {
            spec.addSpanText("B1", line + " " + midNode, Arrays.asList(
                    new FluidTemplateSpec.SpanItem(" " + line + " ", 0xFFFFFFFF, lineColor),
                    new FluidTemplateSpec.SpanItem(" " + (title.isEmpty() ? midNode : title), 0xFFFFFFFF, 0)
            ));
        } else {
            spec.addText("B1", title.isEmpty() ? midNode : title);
        }
        spec.addText("C1", body.isEmpty() ? midNode : body, 0xCCFFFFFF, 0);
        spec.addText("C2", body.isEmpty() ? midNode : body, 0xCCFFFFFF, 0);

        spec.transitProcess = new FluidTemplateSpec.TransitProcessSpec(
                new String[]{curNode, midNode, endNode},
                new int[]{lineColor, lineColor, lineColor},
                new boolean[]{false, false, transfer},
                new int[]{0, 1, 2},
                1,
                true,
                transfer
        );

        spec.indicatorText = shortSummary(midNode, 6);
        spec.addText("B", spec.indicatorText, 0xFF66C7FF, 0);
        spec.addImage("D1", transitIcon, false);
        spec.addImage("A1", transitIcon, false);
        spec.setGradient(isSubway ? 0xFF083B22 : 0xFF072D4A, 0xFF05131E);
        spec.legacyB1 = title.isEmpty() ? (curNode + " → " + midNode) : title;
        spec.legacyC1 = body;
        spec.defaultC = spec.legacyB1;
        spec.stateFingerprint = ("transit:" + midNode + "|" + transfer).hashCode();
        return spec;
    }

    // ------------------------------------------------------------------
    // 场景 4：外卖 / 快递（3 段进度条 center:common + ProcessInfo）
    // ------------------------------------------------------------------

    private static FluidTemplateSpec buildDeliveryOrExpress(String pkg, String title, String body,
                                                            byte[] appIcon) {
        final String all = title + " " + body;
        final boolean isExpress = "com.heytap.health:express".equals(pkg)
                || "com.taobao.taobao".equals(pkg)
                || all.contains("快递") || all.contains("揽收") || all.contains("驿站")
                || all.contains("签收") || all.contains("运单") || all.contains("快件");

        final String[] nodes = isExpress
                ? new String[]{"揽收", "运输", "派送"}
                : new String[]{"接单", "取货", "送达"};

        final int step;
        final int percent;
        final String stageTag;
        if (all.contains("已送达") || all.contains("已签收") || all.contains("已放至")
                || all.contains("已存入") || all.contains("代收点")) {
            step = 3;
            percent = 100;
            stageTag = isExpress ? "已送达" : "已送达";
        } else if (all.contains("即将送达") || all.contains("距您") || all.contains("正在派送")
                || all.contains("派送中") || all.contains("派件")) {
            step = 3;
            percent = 85;
            stageTag = isExpress ? "派送中" : "即将送达";
        } else if (all.contains("配送中") || all.contains("已取餐") || all.contains("已取货")
                || all.contains("骑手已") || all.contains("运输中") || all.contains("已发出")
                || all.contains("正在配送") || all.contains("赶往")) {
            step = 2;
            percent = 55;
            stageTag = isExpress ? "运输中" : "配送中";
        } else {
            step = 1;
            percent = 22;
            stageTag = isExpress ? "已揽收" : "备餐中";
        }

        // 品牌主题色（进度条 + 背景渐变）
        final int accentColor;
        final int gradStart;
        final int gradEnd;
        if ("com.sankuai.meituan".equals(pkg) || "com.sankuai.meituan.takeoutnew".equals(pkg)) {
            accentColor = 0xFFFFD100;
            gradStart = 0xFF3D3206;
            gradEnd = 0xFF171304;
        } else if ("me.ele".equals(pkg)) {
            accentColor = 0xFF009DFF;
            gradStart = 0xFF072D4A;
            gradEnd = 0xFF041320;
        } else if ("com.jingdong.app.mall".equals(pkg)) {
            accentColor = 0xFFFF3B30;
            gradStart = 0xFF421010;
            gradEnd = 0xFF1A0606;
        } else if ("com.taobao.taobao".equals(pkg)) {
            accentColor = 0xFFFF6A00;
            gradStart = 0xFF451E05;
            gradEnd = 0xFF1A0B03;
        } else if ("com.pupumall.customer".equals(pkg)) {
            accentColor = 0xFF00C853;
            gradStart = 0xFF07381C;
            gradEnd = 0xFF04170C;
        } else {
            accentColor = 0xFFFFDF4D;
            gradStart = 0xFF332B08;
            gradEnd = 0xFF141104;
        }

        final FluidTemplateSpec spec = new FluidTemplateSpec(
                isExpress ? "express-3step" : "delivery-3step", "center:common");

        final String etaMin = extractFirstGroup(ETA_MIN_PATTERN, all, "");
        final String dist = distanceText(title, body);
        final String mainText = title.isEmpty() ? stageTag : title;
        final String subText = body.isEmpty() ? mainText : body;

        // 进度条卡片 B1 保持干净标题（阶段由下方 3 段进度条与节点文案展示，避免胶囊挤占标题宽度）
        spec.addText("B1", mainText, 0xFFFFFFFF, 0);
        spec.addText("C1", subText, 0xCCFFFFFF, 0);
        spec.addText("C2", subText, 0xCCFFFFFF, 0);

        // 3 段进度条 + D12 进度节点图标（BG_COLOR / F_COLOR 传 ARGB int，由 FluidInjector 转为十进制字符串）
        final byte[] d12 = drawProgressDotPng(accentColor, isExpress ? "箱" : "骑");
        spec.process = new FluidTemplateSpec.ProcessSpec(
                3, step, percent, 0x33FFFFFF, accentColor, d12, nodes);

        spec.indicatorText = !etaMin.isEmpty() ? (etaMin + "分")
                : (!dist.isEmpty() ? dist : stageTag);
        spec.addText("B", spec.indicatorText, accentColor, 0);

        final byte[] icon = appIcon != null ? appIcon : drawBadgePng(isExpress ? "递" : "餐", accentColor, 120);
        spec.addImage("D1", icon, false);
        spec.addImage("A1", icon, false);

        spec.setGradient(gradStart, gradEnd);
        spec.legacyB1 = mainText;
        spec.legacyC1 = subText;
        spec.defaultC = mainText;
        spec.stateFingerprint = 3000 + step;
        return spec;
    }

    // ------------------------------------------------------------------
    // 场景 5：打车 / 骑行（2 段进度条 center:common + ProcessInfo）
    // ------------------------------------------------------------------

    private static FluidTemplateSpec buildRideHailing(String pkg, String title, String body,
                                                      byte[] appIcon) {
        final String all = title + " " + body;
        final boolean isBike = "com.jingyao.easybike".equals(pkg)
                || all.contains("单车") || all.contains("助力车") || all.contains("骑行");
        final String plate = extractFirstGroup(PLATE_PATTERN, all, "");
        final String etaMin = extractFirstGroup(ETA_MIN_PATTERN, all, "");
        final String dist = distanceText(title, body);

        final int step;
        final int percent;
        final String stageTag;
        if (all.contains("已到达") || all.contains("已上车点") || all.contains("请上车")) {
            step = 2;
            percent = 100;
            stageTag = "已到达";
        } else if (all.contains("行程中") || all.contains("前往目的地") || all.contains("骑行中")) {
            step = 2;
            percent = 65;
            stageTag = isBike ? "骑行中" : "行程中";
        } else if (all.contains("即将到达") || all.contains("距离您")) {
            step = 1;
            percent = 75;
            stageTag = "即将到达";
        } else if (all.contains("正在呼叫") || all.contains("派单中") || all.contains("排队")) {
            step = 1;
            percent = 18;
            stageTag = "呼叫中";
        } else {
            step = 1;
            percent = 45;
            stageTag = isBike ? "骑行" : "接驾中";
        }

        final int accentColor = isBike ? 0xFF00A6FF : 0xFFFF7A00;
        final int gradStart = isBike ? 0xFF072D4A : 0xFF452306;
        final int gradEnd = isBike ? 0xFF041320 : 0xFF1A0E04;

        final FluidTemplateSpec spec = new FluidTemplateSpec(
                isBike ? "bike-2step" : "taxi-2step", "center:common");

        final String mainText = title.isEmpty() ? stageTag : title;
        final String subText = body.isEmpty() ? mainText : body;

        // 若识别到车牌号，在 B1 中用高对比度车牌胶囊高亮（新能源绿牌 / 普通蓝牌）
        if (!plate.isEmpty()) {
            final String cleanPlate = plate.replace(" ", "");
            final boolean isEv = cleanPlate.replace("·", "").replace("•", "")
                    .replace("-", "").length() >= 8;
            final int plateBg = isEv ? 0xFF00C853 : 0xFF1E88E5;
            final int plateFg = isEv ? 0xFF0E1A12 : 0xFFFFFFFF;
            spec.addSpanText("B1", cleanPlate + " " + mainText, Arrays.asList(
                    new FluidTemplateSpec.SpanItem(" " + cleanPlate + " ", plateFg, plateBg),
                    new FluidTemplateSpec.SpanItem(" " + stageTag, 0xFFFFFFFF, 0)
            ));
        } else {
            spec.addText("B1", mainText, 0xFFFFFFFF, 0);
        }
        spec.addText("C1", subText, 0xCCFFFFFF, 0);
        spec.addText("C2", subText, 0xCCFFFFFF, 0);

        final byte[] d12 = drawProgressDotPng(accentColor, isBike ? "车" : "驾");
        spec.process = new FluidTemplateSpec.ProcessSpec(
                2, step, percent, 0x33FFFFFF, accentColor, d12, null);

        spec.indicatorText = !etaMin.isEmpty() ? (etaMin + "分")
                : (!dist.isEmpty() ? dist : (!plate.isEmpty() ? shortSummary(plate, 7) : stageTag));
        spec.addText("B", spec.indicatorText, accentColor, 0);

        final byte[] icon = appIcon != null ? appIcon : drawBadgePng(isBike ? "骑" : "车", accentColor, 120);
        spec.addImage("D1", icon, false);
        spec.addImage("A1", icon, false);

        spec.setGradient(gradStart, gradEnd);
        spec.legacyB1 = plate.isEmpty() ? mainText : (plate + " · " + stageTag);
        spec.legacyC1 = subText;
        spec.defaultC = spec.legacyB1;
        spec.stateFingerprint = 2000 + step * 31 + plate.hashCode();
        return spec;
    }

    // ------------------------------------------------------------------
    // 场景 6：地图导航（百度地图 / 高德地图）
    // ------------------------------------------------------------------

    private static FluidTemplateSpec buildNavigation(String pkg, String title, String body,
                                                     byte[] appIcon, byte[] notifIcon) {
        // 原生导航流体云卡片 = center:common + 2 段进度条（FluidExpandTemplate1）：
        //   左上 D1 = 转向箭头；右上 B1 = 主转向文案（如 "23米后左转"），C2 = 路名/补充（如 "到马路斜对面"）；
        //   中间 = 2 段进度条（ALL_STEPS=2，蓝色 F_COLOR=#009DFF）+ D12 骑行/步行/驾车剪影图标；
        //   底部 KEY_D13_NODES = [左端剩余距离与时间（如 "剩余2km，约9分钟"）, 右端 "目的地"]。
        final FluidTemplateSpec spec = new FluidTemplateSpec("navigation", "center:common");
        final String all = title + " " + body;

        // 清理冗余占位副文（如 title="正在骑行导航", body="百度地图 正在骑行导航"）
        final String mainText = title.isEmpty() ? "导航中" : title;
        String subText = body;
        if (!subText.isEmpty() && subText.contains(mainText)) {
            final String stripped = subText.replace(mainText, "")
                    .replace("百度地图", "").replace("高德地图", "").trim();
            if (!stripped.isEmpty()) {
                subText = stripped;
            }
        }

        spec.addText("B1", mainText, 0xFFFFFFFF, 0);
        if (!subText.isEmpty()) {
            spec.addText("C2", subText, 0xCCFFFFFF, 0);
            spec.addText("C1", subText, 0xCCFFFFFF, 0);
        }

        final String dist = distanceText(title, body);
        final String turn = turnLabel(all);
        spec.indicatorText = !dist.isEmpty() ? dist : (!turn.isEmpty() ? turn : shortSummary(mainText, 6));
        if (!spec.indicatorText.isEmpty()) {
            spec.addText("B", spec.indicatorText, 0xFFFFFFFF, 0);
        }

        // 优先用地图通知自带的原生转向箭头图（RemoteViews ImageView / largeIcon），取不到再自绘折线转向箭头
        final byte[] arrow = notifIcon != null ? notifIcon : turnArrowPng(all);
        final byte[] shared = arrow != null ? arrow : appIcon;
        if (shared != null) {
            spec.addImage("D1", shared, false);
            spec.addImage("A1", shared, false);
        }

        // 2 段进度条：提取剩余距离/时间 + 估算进度百分比 + 绘制骑行/步行/驾车 D12 小图标
        final String remainSummary = buildNavRemainSummary(all);
        final int navPercent = estimateNavPercent(pkg, all);
        final byte[] d12ModeIcon = drawNavModeIconPng(all);
        spec.process = new FluidTemplateSpec.ProcessSpec(
                2,
                navPercent >= 95 ? 2 : 1,
                navPercent,
                0x33FFFFFF,
                0xFF009DFF,
                d12ModeIcon,
                new String[]{remainSummary, "目的地"}
        );

        spec.setGradient(0xFF19222C, 0xFF0C1016);
        spec.legacyB1 = mainText;
        spec.legacyC1 = subText.isEmpty() ? mainText : subText;
        spec.defaultC = mainText;

        // 导航震动指纹：转向动作变化 + 临近路口/目的地距离分档（100m / 30m / 5m 各震一次）
        final int angle = turnAngle(all);
        final boolean arriving = all.contains("到达") || all.contains("目的地");
        final int meters = distanceMeters(title, body);
        final int distBucket = (angle != 0 || arriving) ? navDistanceBucket(meters) : 0;
        spec.stateFingerprint = angle * 16 + (arriving ? 8 : 0) + distBucket;
        return spec;
    }

    /** 拼出进度条左下角文案（如 "剩余2km，约9分钟"）。 */
    private static String buildNavRemainSummary(String all) {
        final Matcher rm = REMAIN_DIST_PATTERN.matcher(all);
        String remDist = "";
        if (rm.find()) {
            String unit = rm.group(2);
            if ("公里".equals(unit) || "千米".equals(unit) || "KM".equals(unit)) {
                unit = "km";
            } else if ("米".equals(unit)) {
                unit = "m";
            }
            remDist = "剩余" + rm.group(1) + unit;
        }
        final String etaMin = extractFirstGroup(ETA_MIN_PATTERN, all, "");
        if (!remDist.isEmpty() && !etaMin.isEmpty()) {
            return remDist + "，约" + etaMin + "分钟";
        }
        if (!remDist.isEmpty()) {
            return remDist;
        }
        if (!etaMin.isEmpty()) {
            return "约" + etaMin + "分钟";
        }
        return all.contains("骑行") ? "骑行导航中" : (all.contains("步行") ? "步行导航中" : "导航中");
    }

    /** 按同一导航会话观测到的最大剩余距离估算 2 段进度百分比（5%..100%）。 */
    private static int estimateNavPercent(String pkg, String all) {
        if (all.contains("已到达") || all.contains("到达目的地")) {
            NAV_MAX_REMAIN_METERS.remove(pkg);
            return 100;
        }
        final Matcher rm = REMAIN_DIST_PATTERN.matcher(all);
        if (!rm.find()) {
            return 10;
        }
        try {
            final double val = Double.parseDouble(rm.group(1));
            final String unit = rm.group(2);
            final int curMeters = ("公里".equals(unit) || "千米".equals(unit) || "km".equalsIgnoreCase(unit))
                    ? (int) Math.round(val * 1000.0)
                    : (int) Math.round(val);
            if (curMeters <= 0) {
                return 98;
            }
            Integer maxMeters = NAV_MAX_REMAIN_METERS.get(pkg);
            if (maxMeters == null || curMeters > maxMeters) {
                maxMeters = curMeters;
                NAV_MAX_REMAIN_METERS.put(pkg, maxMeters);
                return 8;
            }
            if (maxMeters <= 0) {
                return 10;
            }
            final int pct = (int) Math.round(8.0 + 90.0 * (maxMeters - curMeters) / maxMeters);
            return Math.max(8, Math.min(98, pct));
        } catch (Throwable t) {
            return 10;
        }
    }

    /** 绘制 48×48 透明底白色剪影：骑行自行车 / 步行小人 / 驾车轮廓（用于 D12 进度滑块图标）。 */
    private static byte[] drawNavModeIconPng(String all) {
        try {
            final int size = 48;
            final Bitmap bmp = Bitmap.createBitmap(size, size, Bitmap.Config.ARGB_8888);
            final Canvas c = new Canvas(bmp);
            final Paint p = new Paint(Paint.ANTI_ALIAS_FLAG);
            p.setColor(0xFFFFFFFF);
            p.setStrokeCap(Paint.Cap.ROUND);
            p.setStrokeJoin(Paint.Join.ROUND);

            if (all.contains("骑行") || all.contains("单车")) {
                // 简洁白色自行车剪影
                p.setStyle(Paint.Style.STROKE);
                p.setStrokeWidth(3.2f);
                c.drawCircle(13f, 34f, 7.5f, p);
                c.drawCircle(35f, 34f, 7.5f, p);
                c.drawLine(13f, 34f, 22f, 22f, p);
                c.drawLine(22f, 22f, 32f, 22f, p);
                c.drawLine(32f, 22f, 35f, 34f, p);
                c.drawLine(22f, 22f, 24f, 34f, p);
                c.drawLine(29f, 16f, 35f, 16f, p);
                c.drawLine(32f, 22f, 31f, 16f, p);
                p.setStyle(Paint.Style.FILL);
                c.drawCircle(27f, 12f, 3.5f, p);
            } else if (all.contains("步行")) {
                // 简洁白色步行剪影
                p.setStyle(Paint.Style.FILL);
                c.drawCircle(25f, 10f, 4.5f, p);
                p.setStyle(Paint.Style.STROKE);
                p.setStrokeWidth(3.8f);
                c.drawLine(25f, 16f, 23f, 28f, p);
                c.drawLine(24f, 20f, 16f, 26f, p);
                c.drawLine(24f, 20f, 33f, 25f, p);
                c.drawLine(23f, 28f, 16f, 40f, p);
                c.drawLine(23f, 28f, 32f, 40f, p);
            } else {
                // 简洁白色汽车剪影
                p.setStyle(Paint.Style.FILL);
                final Path car = new Path();
                car.moveTo(10f, 24f);
                car.lineTo(15f, 14f);
                car.lineTo(33f, 14f);
                car.lineTo(38f, 24f);
                car.lineTo(42f, 25f);
                car.lineTo(42f, 34f);
                car.lineTo(6f, 34f);
                car.lineTo(6f, 25f);
                car.close();
                c.drawPath(car, p);
                c.drawCircle(14f, 36f, 4f, p);
                c.drawCircle(34f, 36f, 4f, p);
            }
            return toPng(bmp);
        } catch (Throwable t) {
            return drawProgressDotPng(0xFF009DFF, "导");
        }
    }

    // ------------------------------------------------------------------
    // 场景 7：通用白名单卡片兜底
    // ------------------------------------------------------------------

    private static FluidTemplateSpec buildCommonFallback(String pkg, String title, String body,
                                                         byte[] appIcon) {
        final FluidTemplateSpec spec = new FluidTemplateSpec("common", "center:common");
        final String mainText = title.isEmpty() ? pkg : title;
        spec.addText("B1", mainText);
        if (!body.isEmpty()) {
            spec.addText("C1", body, 0xCCFFFFFF, 0);
            spec.addText("C2", body, 0xCCFFFFFF, 0);
        }
        spec.indicatorText = shortSummary(mainText, 6);
        if (!spec.indicatorText.isEmpty()) {
            spec.addText("B", spec.indicatorText, 0xFFFFFFFF, 0);
        }
        if (appIcon != null) {
            spec.addImage("D1", appIcon, false);
            spec.addImage("A1", appIcon, false);
        }
        spec.legacyB1 = mainText;
        spec.legacyC1 = body.isEmpty() ? mainText : body;
        spec.defaultC = mainText;
        spec.stateFingerprint = mainText.hashCode();
        return spec;
    }

    // ------------------------------------------------------------------
    // 分类判定
    // ------------------------------------------------------------------

    private static boolean isMapApp(String pkg) {
        return "com.baidu.BaiduMap".equals(pkg) || "com.autonavi.minimap".equals(pkg);
    }

    private static boolean isTravelApp(String pkg) {
        return "com.umetrip.android.msky.app".equals(pkg)
                || "com.crgt.ilife".equals(pkg)
                || "com.MobileTicket".equals(pkg);
    }

    private static boolean isRideHailingApp(String pkg) {
        return "com.sdu.didi.psnger".equals(pkg)
                || "com.jingyao.easybike".equals(pkg);
    }

    private static boolean isDeliveryOrExpressApp(String pkg) {
        return "me.ele".equals(pkg)
                || "com.sankuai.meituan".equals(pkg)
                || "com.sankuai.meituan.takeoutnew".equals(pkg)
                || "com.pupumall.customer".equals(pkg)
                || "com.jingdong.app.mall".equals(pkg)
                || "com.taobao.taobao".equals(pkg)
                || "com.heytap.health:express".equals(pkg);
    }

    private static boolean looksLikeTravelTicket(String text) {
        final boolean hasNo = TRAIN_NO_PATTERN.matcher(text).find()
                || FLIGHT_NO_PATTERN.matcher(text).find();
        return hasNo && (text.contains("检票") || text.contains("登机")
                || text.contains("候车") || text.contains("站") || text.contains("航站楼")
                || text.contains("起飞") || text.contains("发车"));
    }

    private static boolean looksLikePublicTransit(String pkg, String text) {
        if (TRANSIT_LINE_PATTERN.matcher(text).find()) {
            return true;
        }
        return (isMapApp(pkg) || "com.eg.android.AlipayGphone".equals(pkg))
                && (text.contains("公交") || text.contains("地铁")
                || text.contains("还有") && text.contains("站")
                || text.contains("即将到站") || text.contains("已到站")
                || text.contains("下一站"));
    }

    private static boolean looksLikeRideHailing(String text) {
        return PLATE_PATTERN.matcher(text).find()
                || text.contains("网约车") || text.contains("快车")
                || text.contains("专车") || text.contains("出租车")
                || text.contains("接驾") || text.contains("上车点")
                || text.contains("顺风车") || text.contains("共享单车");
    }

    private static boolean looksLikeDeliveryOrExpress(String text) {
        return text.contains("骑手") || text.contains("外卖")
                || text.contains("配送中") || text.contains("即将送达")
                || text.contains("快递") || text.contains("派送中")
                || text.contains("已揽收") || text.contains("驿站");
    }

    // ------------------------------------------------------------------
    // 文本解析工具
    // ------------------------------------------------------------------

    static String extractPickupCode(String text) {
        return extractFirstGroup(PICKUP_CODE_PATTERN, text, "");
    }

    private static String extractFirstGroup(Pattern p, String text, String fallback) {
        if (text == null || text.isEmpty()) {
            return fallback;
        }
        final Matcher m = p.matcher(text);
        if (m.find() && m.groupCount() >= 1 && m.group(1) != null) {
            return m.group(1).trim();
        }
        return fallback;
    }

    private static String[] extractStationPair(String text) {
        final Matcher m = ROUTE_PAIR_PATTERN.matcher(text);
        if (m.find()) {
            return new String[]{m.group(1).trim(), m.group(2).trim()};
        }
        return new String[]{"", ""};
    }

    private static String[] extractTimes(String text) {
        final Matcher m = TIME_PATTERN.matcher(text);
        final List<String> times = new ArrayList<>(2);
        while (m.find() && times.size() < 2) {
            times.add(m.group(0));
        }
        return new String[]{
                times.size() > 0 ? times.get(0) : "",
                times.size() > 1 ? times.get(1) : ""
        };
    }

    static String distanceText(String title, String text) {
        final String all = (title == null ? "" : title) + " " + (text == null ? "" : text);
        final Matcher m = DISTANCE_PATTERN.matcher(all);
        if (!m.find()) {
            return "";
        }
        String unit = m.group(2);
        if ("km".equalsIgnoreCase(unit) || "千米".equals(unit)) {
            unit = "公里";
        } else if ("m".equals(unit)) {
            unit = "米";
        }
        return m.group(1) + unit;
    }

    /** 提取文案中第一个距离并统一换算成米；解析不到返回 -1。 */
    static int distanceMeters(String title, String text) {
        final String all = (title == null ? "" : title) + " " + (text == null ? "" : text);
        final Matcher m = DISTANCE_PATTERN.matcher(all);
        if (!m.find()) {
            return -1;
        }
        try {
            final double val = Double.parseDouble(m.group(1));
            final String unit = m.group(2);
            if ("公里".equals(unit) || "千米".equals(unit) || "km".equalsIgnoreCase(unit)) {
                return (int) Math.round(val * 1000.0);
            }
            return (int) Math.round(val);
        } catch (Throwable t) {
            return -1;
        }
    }

    /** 导航临近路口距离分档：>100m → 0，≤100m → 1，≤30m → 2，≤5m → 3。 */
    private static int navDistanceBucket(int meters) {
        if (meters < 0 || meters > 100) {
            return 0;
        }
        if (meters <= 5) {
            return 3;
        }
        if (meters <= 30) {
            return 2;
        }
        return 1;
    }

    static String turnLabel(String text) {
        if (text == null || text.isEmpty()) {
            return "";
        }
        final String[] turns = {
                "左前方", "右前方", "左后方", "右后方",
                "左前", "右前", "左后", "右后",
                "左转", "右转", "掉头", "调头",
                "靠左", "靠右", "向左", "向右", "左拐", "右拐",
        };
        for (String turn : turns) {
            if (text.contains(turn)) {
                return turn;
            }
        }
        final String[] dirs = {"东北", "东南", "西北", "西南", "东", "南", "西", "北"};
        for (String dir : dirs) {
            if (text.contains("向" + dir) || text.contains("往" + dir)
                    || text.contains("朝" + dir) || text.contains("正" + dir)
                    || text.contains(dir + "方向")) {
                return dir;
            }
        }
        final String[] straight = {"直行", "直走", "前行", "继续", "沿"};
        for (String s : straight) {
            if (text.contains(s)) {
                return s;
            }
        }
        return "";
    }

    static int turnAngle(String text) {
        switch (turnLabel(text)) {
            case "左前方":
            case "左前":
                return -45;
            case "右前方":
            case "右前":
                return 45;
            case "左后方":
            case "左后":
                return -135;
            case "右后方":
            case "右后":
                return 135;
            case "左转":
            case "向左":
            case "左拐":
            case "靠左":
                return -90;
            case "右转":
            case "向右":
            case "右拐":
            case "靠右":
                return 90;
            case "掉头":
            case "调头":
                return 180;
            case "东北":
                return 45;
            case "东南":
                return 135;
            case "西南":
                return 225;
            case "西北":
                return 315;
            case "东":
                return 90;
            case "南":
                return 180;
            case "西":
                return 270;
            default:
                return 0;
        }
    }

    private static String firstShortToken(String title, String body) {
        final Matcher m = Pattern.compile("\\b([A-Za-z]?\\d{2,6})\\b").matcher(title + " " + body);
        return m.find() ? m.group(1) : "";
    }

    private static String shortSummary(String s, int maxLen) {
        if (s == null) {
            return "";
        }
        final String t = s.trim();
        return t.length() <= maxLen ? t : t.substring(0, maxLen);
    }

    private static int safeInt(String s, int fallback) {
        try {
            return Integer.parseInt(s);
        } catch (Throwable t) {
            return fallback;
        }
    }

    // ------------------------------------------------------------------
    // 图标绘制（导航箭头 / 进度条节点小图 / 场景徽章）
    // ------------------------------------------------------------------

    static byte[] turnArrowPng(String text) {
        try {
            final int size = 120;
            final Bitmap bmp = Bitmap.createBitmap(size, size, Bitmap.Config.ARGB_8888);
            final Canvas canvas = new Canvas(bmp);
            canvas.drawColor(0x00000000);

            final int angle = turnAngle(text);
            final Paint stroke = new Paint(Paint.ANTI_ALIAS_FLAG);
            stroke.setColor(0xFFFFFFFF);
            stroke.setStyle(Paint.Style.STROKE);
            stroke.setStrokeWidth(14f);
            stroke.setStrokeCap(Paint.Cap.ROUND);
            stroke.setStrokeJoin(Paint.Join.ROUND);

            final Paint fill = new Paint(Paint.ANTI_ALIAS_FLAG);
            fill.setColor(0xFFFFFFFF);
            fill.setStyle(Paint.Style.FILL);

            if (angle == -90 || angle == 90) {
                // 90° 折线左转 / 右转（与原生导航 ↰ / ↱ 一致）
                final boolean left = angle == -90;
                final float sx = left ? 76f : 44f;
                final float tipX = left ? 22f : 98f;
                final float headBaseX = left ? 46f : 74f;

                final Path stem = new Path();
                stem.moveTo(sx, 98f);
                stem.lineTo(sx, 48f);
                stem.quadTo(sx, 36f, left ? sx - 12f : sx + 12f, 36f);
                stem.lineTo(headBaseX, 36f);
                canvas.drawPath(stem, stroke);

                final Path head = new Path();
                head.moveTo(tipX, 36f);
                head.lineTo(headBaseX, 16f);
                head.lineTo(headBaseX, 56f);
                head.close();
                canvas.drawPath(head, fill);
            } else if (angle == 180) {
                // 掉头 U 型箭头
                final Path u = new Path();
                u.moveTo(78f, 96f);
                u.lineTo(78f, 44f);
                u.cubicTo(78f, 18f, 40f, 18f, 40f, 44f);
                u.lineTo(40f, 70f);
                canvas.drawPath(u, stroke);

                final Path head = new Path();
                head.moveTo(40f, 96f);
                head.lineTo(20f, 68f);
                head.lineTo(60f, 68f);
                head.close();
                canvas.drawPath(head, fill);
            } else {
                // 直行 / 斜向（-45° / +45° 等）
                final float cx = size / 2f;
                final float cy = size / 2f;
                canvas.save();
                canvas.rotate(angle, cx, cy);
                canvas.drawLine(cx, 98f, cx, 44f, stroke);
                final Path head = new Path();
                head.moveTo(cx, 16f);
                head.lineTo(cx + 22f, 46f);
                head.lineTo(cx - 22f, 46f);
                head.close();
                canvas.drawPath(head, fill);
                canvas.restore();
            }

            return toPng(bmp);
        } catch (Throwable t) {
            Log.w(TAG, "[TEMPLATE] arrow failed: " + t.getClass().getSimpleName());
            return null;
        }
    }

    /** 绘制 48×48 的进度条滑块图标（D12）。 */
    private static byte[] drawProgressDotPng(int accentColor, String glyph) {
        return drawBadgePng(glyph, accentColor, 48);
    }

    /** 绘制圆形底 + 居中单字的场景徽章 PNG。 */
    private static byte[] drawBadgePng(String glyph, int bgColor, int size) {
        try {
            final Bitmap bmp = Bitmap.createBitmap(size, size, Bitmap.Config.ARGB_8888);
            final Canvas canvas = new Canvas(bmp);
            final Paint bg = new Paint(Paint.ANTI_ALIAS_FLAG);
            bg.setColor(bgColor);
            final float r = size / 2f;
            canvas.drawCircle(r, r, r - 2f, bg);

            final Paint border = new Paint(Paint.ANTI_ALIAS_FLAG);
            border.setStyle(Paint.Style.STROKE);
            border.setStrokeWidth(Math.max(2f, size * 0.05f));
            border.setColor(0xFFFFFFFF);
            canvas.drawCircle(r, r, r - border.getStrokeWidth(), border);

            if (glyph != null && !glyph.isEmpty()) {
                final Paint tp = new Paint(Paint.ANTI_ALIAS_FLAG);
                tp.setColor(bgColor == 0xFFFFD100 || bgColor == 0xFFFFDF4D ? 0xFF1A1A1A : 0xFFFFFFFF);
                tp.setTextAlign(Paint.Align.CENTER);
                tp.setTextSize(size * 0.48f);
                tp.setFakeBoldText(true);
                final Paint.FontMetrics fm = tp.getFontMetrics();
                final float ty = r - (fm.ascent + fm.descent) / 2f;
                canvas.drawText(glyph, r, ty, tp);
            }
            return toPng(bmp);
        } catch (Throwable t) {
            return null;
        }
    }

    private static byte[] toPng(Bitmap bmp) {
        final ByteArrayOutputStream out = new ByteArrayOutputStream();
        bmp.compress(Bitmap.CompressFormat.PNG, 100, out);
        return out.toByteArray();
    }
}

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

    private static final Pattern DATE_PATTERN = Pattern.compile(
            "(\\d{4}[/\\-]\\d{1,2}[/\\-]\\d{1,2}|\\d{1,2}月\\d{1,2}日)");

    private static final Pattern GATE_PATTERN = Pattern.compile(
            "((?:检票口|登机口|候车室|站台|口)[：:\\s]*[A-Za-z0-9\\u4e00-\\u9fa5\\-]{1,8})");

    private static final Pattern SEAT_PATTERN = Pattern.compile(
            "(\\d{1,2}车\\d{1,3}[A-Fa-f]?号?|T\\d航站楼|[A-Z]\\d{1,2}值机)");

    private static final Pattern TRANSIT_LINE_PATTERN = Pattern.compile(
            "(\\d{1,4}路|\\d{1,2}号线|快线\\d+号?|BRT\\d*|地铁[\\u4e00-\\u9fa50-9]{1,6}线)");

    private static final Pattern TRANSFER_LINE_PATTERN = Pattern.compile(
            "(?:换乘|转乘|改乘)[：:\\s]*([A-Za-z]?\\d{1,4}路|(?:地铁)?\\d{1,2}号线|S\\d+号线|快线\\d+号?|BRT\\d*|地铁[\\u4e00-\\u9fa50-9]{1,6}线)");

    private static final Pattern TRANSFER_STATION_PATTERN = Pattern.compile(
            "(?:在|至|到)\\s*([\\u4e00-\\u9fa5A-Za-z0-9]{2,10}?)(?:站)?\\s*(?:换乘|转乘)");

    private static final Pattern STOPS_LEFT_PATTERN = Pattern.compile(
            "(?:还有|距离下车|距下车|距离目的地|距目的地|距|剩余|剩|还差|再坐)\\s*(\\d{1,2}|两|一)\\s*站"
                    + "|(\\d{1,2}|两|一)\\s*站(?:后下车|后换乘|下车|换乘|到达|到站)");

    private static final Pattern NEXT_STATION_PATTERN = Pattern.compile(
            "(?:下一站|即将到达|到达|当前站)[：:\\s]*([\\u4e00-\\u9fa5A-Za-z0-9]{2,10})");

    private static final Pattern DIRECTION_PATTERN = Pattern.compile(
            "(开往[\\u4e00-\\u9fa5A-Za-z0-9]{2,10}(?:方向)?)");

    private static final Pattern ETA_MIN_PATTERN = Pattern.compile(
            "(?:约|预计|还有|剩余|剩)?\\s*(\\d{1,3})\\s*(?:分钟|分)");

    private static final Pattern ETA_CLOCK_PATTERN = Pattern.compile(
            "(?:预计)?\\s*(\\d{1,2}:\\d{2})");

    private static final Pattern DISTANCE_PATTERN = Pattern.compile(
            "([0-9]+(?:\\.[0-9]+)?)\\s*(公里|千米|米|km|KM|m)");

    private FluidTemplateRouter() {
    }

    /**
     * 按包名 + 通知文案路由到最佳手表原生流体云模板。
     */
    static FluidTemplateSpec route(String pkg, String title, String body, byte[] appIcon) {
        return route(pkg, title, body, appIcon, null, null);
    }

    static FluidTemplateSpec route(String pkg, String title, String body,
                                   byte[] appIcon, byte[] notifIcon) {
        return route(pkg, title, body, appIcon, notifIcon, null);
    }

    static FluidTemplateSpec route(String pkg, String title, String body,
                                   byte[] appIcon, byte[] notifIcon,
                                   HyperOsFocusParser.FocusData focus) {
        final String safeTitle = title == null ? "" : title.trim();
        final String safeBody = body == null ? "" : body.trim();
        final String all = safeTitle + " " + safeBody;

        // 0) 地图常驻占位通知（如 "高德地图正在持续为您导航"、"正在骑行导航"、"正在步行导航"）
        //    在所有分支之前直接忽略，避免误入公交/导航等流体云模板。
        if (isMapApp(pkg) && isBareNavPlaceholder(all)) {
            return null;
        }

        // 1) 取餐码 / 取件码（跨 App 识别：麦当劳/瑞幸/美团/饿了么/菜鸟/支付宝/京东/取单码）
        final String pickupCode = extractPickupCode(all);
        if (!pickupCode.isEmpty() || "com.heytap.health:pickup".equals(pkg)) {
            return buildAccessCode(pkg, safeTitle, safeBody, pickupCode, appIcon);
        }

        // 2) 航班 / 高铁 / 12306：严格过滤，仅包含真实车次号或航班号的行程信息才走流体云，
        //    其余（如 "购票成功通知 / 您已购票成功"、候补、积分、营销等）返回 null 走普通通知通道。
        if (isTravelApp(pkg)) {
            if (!hasRealTravelTripInfo(all)) {
                return null;
            }
            return buildTravel(pkg, safeTitle, safeBody, appIcon, focus);
        }
        if (looksLikeTravelTicket(all)) {
            return buildTravel(pkg, safeTitle, safeBody, appIcon, focus);
        }

        // 3) 公交 / 地铁出行、到站提醒（优先于普通地图导航，避免被导航抢走）
        if (looksLikePublicTransit(pkg, all)) {
            return buildPublicTransit(pkg, safeTitle, safeBody, appIcon);
        }

        // 4) 打车 / 骑行（2 段进度条；地图 App 自身的骑行导航走导航模板，不抢走）
        if (isRideHailingApp(pkg) || (!isMapApp(pkg) && looksLikeRideHailing(all))
                || (BaiduTransitHook.BAIDU_MAP_PKG.equals(pkg) && isBaiduTaxiNotification(safeTitle, safeBody))
                || (isMapApp(pkg) && PLATE_PATTERN.matcher(all).find())) {
            return buildRideHailing(pkg, safeTitle, safeBody, appIcon, focus);
        }

        // 5) 外卖 / 快递（3 段进度条；显式识别淘宝闪购/饿了么等 foodDelivery 焦点通知）
        if ((focus != null && focus.isFoodDelivery())
                || isDeliveryOrExpressApp(pkg) || looksLikeDeliveryOrExpress(all)) {
            return buildDeliveryOrExpress(pkg, safeTitle, safeBody, appIcon, focus);
        }

        // 6) 地图导航：百度地图非打车导航已改由 BaiduTransitHook + BaiduTransitBridge 直接接管，
        //    此处仅保留高德地图等其他地图 App 的通知导航路由；无关推送一律忽略（返回 null）。
        if (isMapApp(pkg)) {
            if (BaiduTransitHook.BAIDU_MAP_PKG.equals(pkg)) {
                return null;
            }
            if (!isNavigationRelevant(all, focus)) {
                return null;
            }
            return buildNavigation(pkg, safeTitle, safeBody, appIcon, notifIcon, focus);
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
                                                 byte[] appIcon,
                                                 HyperOsFocusParser.FocusData focus) {
        final FluidTemplateSpec spec = new FluidTemplateSpec("travel", "custom:travel");
        final String all = title + " " + body;

        final String number = extractFirstGroup(TRAIN_NO_PATTERN, all,
                extractFirstGroup(FLIGHT_NO_PATTERN, all, ""));
        final String[] stations = extractStationPair(all, focus);
        final String[] times = extractTimes(all);
        final String date = extractFirstGroup(DATE_PATTERN, all, "");
        final String gate = extractFirstGroup(GATE_PATTERN, all, "");
        final String seat = extractFirstGroup(SEAT_PATTERN, all, "");

        final String depStation = stations[0];
        final String arrStation = stations[1];
        final String depTime = times[0];
        final String arrTime = times[1];

        // 手表 e6/w.l 专属 travel 槽位
        final String displayTitle = !number.isEmpty()
                ? (title.contains(number) ? title : (number + " " + (title.isEmpty() ? "行程提醒" : title)))
                : (title.isEmpty() ? "出行行程" : title);
        spec.addText("title", displayTitle);
        if (!number.isEmpty()) {
            spec.addText("number", number, 0xFF66C7FF, 0);
        }
        if (!date.isEmpty()) {
            spec.addText("date", date, 0xCCFFFFFF, 0);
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
        final String sub2 = !seat.isEmpty() ? seat : "";
        spec.addText("subTitle1", sub1, 0xFFFFD166, 0);
        if (!sub2.isEmpty() && !sub2.equals(sub1)) {
            spec.addText("subTitle2", sub2, 0xCCFFFFFF, 0);
        }

        // 12306 / 航旅桌面详细弧形视窗：左侧显示检票口/登机口，右侧显示座位/航站楼（缺失时依次回退车次/出发时间）；
        // 不写 compatLeftIcon 与 A（suppressArcIcon=true），简略视窗通过 A1 保留应用 logo。
        final String leftArc = !gate.isEmpty() ? shortSummary(gate, 10)
                : (!number.isEmpty() ? number : shortSummary(displayTitle, 8));
        final String rightArc = !seat.isEmpty() ? shortSummary(seat, 10)
                : (!depTime.isEmpty() ? depTime : "");
        if (!leftArc.isEmpty()) {
            spec.addText("compatLeftText", leftArc, 0xFFFFFFFF, 0);
        }
        if (!rightArc.isEmpty() && !rightArc.equals(leftArc)) {
            spec.addText("compatRightText", rightArc, 0xFFFFD166, 0);
        }

        // 同时补 B1/C1/C2 兜底，兼容回落到 center:common 的固件
        final String headline = !depStation.isEmpty() && !arrStation.isEmpty()
                ? (depStation + " → " + arrStation)
                : displayTitle;
        spec.addText("B1", headline);
        spec.addText("C1", sub1, 0xFFFFD166, 0);
        if (!sub2.isEmpty()) {
            spec.addText("C2", sub2, 0xCCFFFFFF, 0);
        }

        spec.suppressArcIcon = true;
        spec.indicatorText = leftArc;
        spec.addText("B", leftArc, 0xFFFFFFFF, 0);
        if (!rightArc.isEmpty() && !rightArc.equals(leftArc)) {
            spec.addText("B0", rightArc, 0xFFFFD166, 0);
        }

        final byte[] icon = appIcon != null ? appIcon : drawBadgePng("行", 0xFF0088FF, 120);
        spec.addImage("icon", icon, false);
        spec.addImage("D1", icon, false);
        spec.addImage("A1", icon, false);

        spec.setGradient(0xFF0A2F52, 0xFF061524);
        spec.legacyB1 = headline;
        spec.legacyC1 = sub1;
        spec.legacyC2 = sub2;
        spec.defaultC = headline;
        spec.stateFingerprint = ("travel:" + number + "|" + depStation + "|" + arrStation + "|" + gate + "|" + depTime).hashCode();
        return spec;
    }

    // ------------------------------------------------------------------
    // 场景 3：公交 / 地铁出行与到站提醒
    // ------------------------------------------------------------------

    private static FluidTemplateSpec buildPublicTransit(String pkg, String title, String body,
                                                        byte[] appIcon) {
        final String all = title + " " + body;
        final String line = extractFirstGroup(TRANSIT_LINE_PATTERN, all, "");
        final int stopsNum = extractStopsLeft(all);
        final String stopsStr = stopsNum >= 0 ? String.valueOf(stopsNum) : "";
        final String etaMin = extractFirstGroup(ETA_MIN_PATTERN, all, "");
        final String nextStation = extractFirstGroup(NEXT_STATION_PATTERN, all, "");
        final String direction = extractFirstGroup(DIRECTION_PATTERN, all, "");
        final boolean isSubway = all.contains("地铁") || all.contains("号线") || all.contains("轻轨");
        final int lineColor = isSubway ? 0xFF18C964 : 0xFF009DFF;
        final byte[] transitIcon = appIcon != null ? appIcon
                : drawBadgePng(isSubway ? "铁" : "公", lineColor, 120);

        final String transferLine = extractFirstGroup(TRANSFER_LINE_PATTERN, all, "");
        final String transferStation = extractFirstGroup(TRANSFER_STATION_PATTERN, all, "");
        final boolean hasTransfer = all.contains("换乘") || all.contains("转乘") || !transferLine.isEmpty();
        final boolean transferIsSubway = transferLine.contains("地铁") || transferLine.contains("号线")
                || transferLine.contains("轻轨");
        final int transferLineColor = !transferLine.isEmpty()
                ? (transferIsSubway ? 0xFF18C964 : 0xFF009DFF)
                : 0xFFFF9800;

        // 3a) 已到站 / 即将到站（含到站换乘）→ center:public-transit-arrive
        final boolean isArrivedNow = all.contains("已到站") || all.contains("已到达")
                || all.contains("请下车") || all.contains("本站下车") || stopsNum == 0;
        final boolean isArrivingSoon = all.contains("即将到站") || all.contains("准备下车")
                || all.contains("进站");
        if (isArrivedNow || isArrivingSoon) {
            final FluidTemplateSpec spec = new FluidTemplateSpec(
                    "transit-arrive", "center:public-transit-arrive");
            final String statusText;
            if (hasTransfer && !transferLine.isEmpty()) {
                statusText = (isArrivedNow ? "下车换乘 " : "即将换乘 ") + transferLine;
            } else if (hasTransfer) {
                statusText = isArrivedNow ? "已到换乘站 · 请换乘" : "即将到达换乘站";
            } else {
                statusText = isArrivedNow ? "已到站" : "即将到站";
            }
            final String mainTitle = !transferStation.isEmpty() ? transferStation
                    : (!nextStation.isEmpty() ? nextStation
                    : (!line.isEmpty() ? line : (title.isEmpty() ? statusText : title)));

            if (hasTransfer) {
                spec.addSpanText("B1", "换乘 " + mainTitle, Arrays.asList(
                        new FluidTemplateSpec.SpanItem(" 换乘 ", 0xFFFFFFFF, 0xFFFF9800),
                        new FluidTemplateSpec.SpanItem(" " + mainTitle, 0xFFFFFFFF, 0)
                ));
                spec.addText("C2", statusText, 0xFFFFD166, 0);
            } else if (!line.isEmpty()) {
                spec.addSpanText("B1", line + " " + mainTitle, Arrays.asList(
                        new FluidTemplateSpec.SpanItem(" " + line + " ", 0xFFFFFFFF, lineColor),
                        new FluidTemplateSpec.SpanItem(" " + mainTitle, 0xFFFFFFFF, 0)
                ));
                spec.addText("C2", statusText, 0xFF66E0A3, 0);
            } else {
                spec.addText("B1", mainTitle);
                spec.addText("C2", statusText, 0xFF66E0A3, 0);
            }
            spec.addText("C1", body.isEmpty() ? statusText : body, 0xCCFFFFFF, 0);
            // 桌面指示窗不显示车次/地铁线路名
            spec.indicatorText = isArrivedNow ? "已到站" : "即将到站";
            spec.addText("B", spec.indicatorText, hasTransfer ? 0xFFFFD166 : 0xFF66E0A3, 0);
            if (hasTransfer) {
                spec.addText("B0", "去换乘", 0xFFFFD166, 0);
                spec.indicatorRightText = "去换乘";
                spec.indicatorRightColor = 0xFFFFD166;
            } else if (!nextStation.isEmpty()) {
                final String rightSt = shortSummary(nextStation, 6);
                spec.addText("B0", rightSt, 0xFFFFFFFF, 0);
                spec.indicatorRightText = rightSt;
                spec.indicatorRightColor = 0xFFFFFFFF;
            }

            spec.addImage("D1", transitIcon, false);
            spec.addImage("A1", transitIcon, false);
            spec.setGradient(hasTransfer ? 0xFF472B08 : (isSubway ? 0xFF083B22 : 0xFF072D4A),
                    hasTransfer ? 0xFF1A1105 : 0xFF05131E);
            spec.legacyB1 = mainTitle;
            spec.legacyC1 = statusText;
            spec.defaultC = mainTitle;
            // 统一公交震动档位：剩余2站=8102、剩余1站=8101、到站=8200
            spec.stateFingerprint = (!isArrivedNow && stopsNum == 1) ? 8101 : 8200;
            return spec;
        }

        // 3b) 实时车辆到站（候车中：还有 N 站 / N 分钟；非换乘乘车态）→ center:realtime_vehicle_arrival
        if (!hasTransfer && (!stopsStr.isEmpty() || (!etaMin.isEmpty() && !all.contains("下一站")))) {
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

            // 桌面指示窗不显示车次/地铁线路名，只保留「剩余几站 + 剩余时间」
            if (!stopsStr.isEmpty()) {
                spec.indicatorText = "剩" + stopsStr + "站";
                spec.addText("B", spec.indicatorText, 0xFFFFFFFF, 0);
                if (!etaMin.isEmpty()) {
                    final String etaShort = etaMin + "分";
                    spec.addText("B0", etaShort, 0xFF66E0A3, 0);
                    spec.indicatorRightText = etaShort;
                    spec.indicatorRightColor = 0xFF66E0A3;
                }
            } else if (!etaMin.isEmpty()) {
                spec.indicatorText = etaMin + "分";
                spec.addText("B", spec.indicatorText, 0xFF66E0A3, 0);
            }

            spec.addImage("D1", transitIcon, false);
            spec.addImage("A1", transitIcon, false);
            spec.setGradient(0xFF072D4A, 0xFF05131E);
            spec.legacyB1 = routeLabel + " " + etaLabel;
            spec.legacyC1 = dirText;
            spec.defaultC = spec.legacyB1;
            // 仅在剩余 2 站（8102）、剩余 1 站（8101）或到站（8200）时震动，>2 站保持 8100 静默
            spec.stateFingerprint = transitVibFingerprint(stopsNum);
            return spec;
        }

        // 3c) 乘车中多站进度（含公交/地铁换乘双色节点）→ center:public-transit1 + TransitProcessSpec
        final FluidTemplateSpec spec = new FluidTemplateSpec(
                "public-transit", "center:public-transit1");
        final String curNode = !line.isEmpty() ? line : "当前";
        final String midNode = !nextStation.isEmpty() ? nextStation : "下一站";
        final String endNode = !transferStation.isEmpty()
                ? shortSummary(transferStation, 6)
                : (hasTransfer ? "换乘站" : "下车站");

        if (!line.isEmpty()) {
            spec.addSpanText("B1", line + " " + midNode, Arrays.asList(
                    new FluidTemplateSpec.SpanItem(" " + line + " ", 0xFFFFFFFF, lineColor),
                    new FluidTemplateSpec.SpanItem(" " + (title.isEmpty() ? midNode : title), 0xFFFFFFFF, 0)
            ));
        } else {
            spec.addText("B1", title.isEmpty() ? midNode : title);
        }
        final String subBody;
        if (hasTransfer && !transferLine.isEmpty()) {
            subBody = body.isEmpty() ? ("换乘 " + transferLine)
                    : (body.contains(transferLine) ? body : (body + " · 换乘" + transferLine));
        } else {
            subBody = body.isEmpty() ? midNode : body;
        }
        spec.addText("C1", subBody, 0xCCFFFFFF, 0);
        spec.addText("C2", subBody, 0xCCFFFFFF, 0);

        spec.transitProcess = new FluidTemplateSpec.TransitProcessSpec(
                new String[]{curNode, midNode, endNode},
                new int[]{lineColor, lineColor, hasTransfer ? transferLineColor : lineColor},
                new boolean[]{false, false, hasTransfer},
                new int[]{0, 1, 2},
                1,
                true,
                hasTransfer
        );

        // 桌面指示窗不显示车次/地铁线路名，只保留「剩余几站 + 剩余时间」
        if (!stopsStr.isEmpty()) {
            spec.indicatorText = "剩" + stopsStr + "站";
            spec.addText("B", spec.indicatorText, 0xFFFFFFFF, 0);
            if (!etaMin.isEmpty()) {
                final String etaShort = etaMin + "分";
                spec.addText("B0", etaShort, 0xFF66E0A3, 0);
                spec.indicatorRightText = etaShort;
                spec.indicatorRightColor = 0xFF66E0A3;
            }
        } else if (!etaMin.isEmpty()) {
            spec.indicatorText = etaMin + "分";
            spec.addText("B", spec.indicatorText, 0xFF66E0A3, 0);
        } else {
            spec.indicatorText = shortSummary(midNode, 6);
            spec.addText("B", spec.indicatorText, 0xFF66C7FF, 0);
        }
        spec.addImage("D1", transitIcon, false);
        spec.addImage("A1", transitIcon, false);
        spec.setGradient(isSubway ? 0xFF083B22 : 0xFF072D4A, 0xFF05131E);
        spec.legacyB1 = title.isEmpty() ? (curNode + " → " + midNode) : title;
        spec.legacyC1 = body;
        spec.defaultC = spec.legacyB1;
        // 公交/地铁乘车中同样仅在剩余 2 站、1 站、到站时触发震动
        spec.stateFingerprint = transitVibFingerprint(stopsNum);
        return spec;
    }

    // ------------------------------------------------------------------
    // 场景 4：外卖 / 快递（3 段进度条 center:common + ProcessInfo）
    // ------------------------------------------------------------------

    private static FluidTemplateSpec buildDeliveryOrExpress(String pkg, String title, String body,
                                                            byte[] appIcon,
                                                            HyperOsFocusParser.FocusData focus) {
        final String all = title + " " + body;
        final boolean isFoodDeliveryFocus = focus != null && focus.isFoodDelivery();
        final boolean isExpress = !isFoodDeliveryFocus && ("com.heytap.health:express".equals(pkg)
                || "com.taobao.taobao".equals(pkg)
                || all.contains("快递") || all.contains("揽收") || all.contains("驿站")
                || all.contains("签收") || all.contains("运单") || all.contains("快件"));

        final String[] nodes = isExpress
                ? new String[]{"揽收", "运输", "派送"}
                : new String[]{"接单", "取货", "送达"};

        final String focusTitle = (focus != null && !focus.title.isEmpty()) ? focus.title.trim() : "";
        final String focusIsland = focus != null ? focus.islandText.trim() : "";
        final String statusAll = focusTitle + " " + focusIsland + " " + all;

        final int step;
        final int percent;
        final String stageTag;
        if (statusAll.contains("已送达") || statusAll.contains("已签收") || statusAll.contains("已放至")
                || statusAll.contains("已存入") || statusAll.contains("代收点")) {
            step = 3;
            percent = 100;
            stageTag = "已送达";
        } else if (statusAll.contains("即将送达") || statusAll.contains("距您") || statusAll.contains("正在派送")
                || statusAll.contains("派送中") || statusAll.contains("派件")) {
            step = 3;
            percent = 85;
            stageTag = isExpress ? "派送中" : "即将送达";
        } else if (statusAll.contains("配送中") || statusAll.contains("已取餐") || statusAll.contains("已取货")
                || statusAll.contains("正在配送") || statusAll.contains("运输中") || statusAll.contains("已发出")) {
            step = 2;
            percent = 65;
            stageTag = isExpress ? "运输中" : "配送中";
        } else if (statusAll.contains("取货中") || statusAll.contains("取餐中") || statusAll.contains("骑手到店")
                || statusAll.contains("已到店") || statusAll.contains("骑手已") || statusAll.contains("已接单")
                || statusAll.contains("赶往")) {
            step = 2;
            percent = 45;
            stageTag = isExpress ? "已发出" : (statusAll.contains("到店") ? "骑手到店" : "取货中");
        } else {
            step = 1;
            percent = 22;
            stageTag = isExpress ? "已揽收" : "备餐中";
        }

        // 品牌主题色（进度条 + 背景渐变）
        final boolean isTaobaoFlash = "me.ele".equals(pkg)
                && focus != null && focus.progressColor == 0xFFFF6200;
        final boolean isJdDelivery = "com.jingdong.app.mall".equals(pkg) && !isExpress;
        final boolean isMeituanDelivery = ("com.sankuai.meituan".equals(pkg)
                || "com.sankuai.meituan.takeoutnew".equals(pkg)) && !isExpress;
        final boolean useCustomTakeoutStyle = isTaobaoFlash || isJdDelivery || isMeituanDelivery;
        final int accentColor;
        final int gradStart;
        final int gradEnd;
        if ("com.sankuai.meituan".equals(pkg) || "com.sankuai.meituan.takeoutnew".equals(pkg)) {
            accentColor = 0xFFFFD100;
            gradStart = 0xFF3D3206;
            gradEnd = 0xFF171304;
        } else if ("me.ele".equals(pkg)) {
            // 淘宝闪购复用 me.ele 包名但携带橙色主题 #FF6200；饿了么原生为蓝色 #009DFF
            accentColor = isTaobaoFlash ? 0xFFFF6200 : 0xFF009DFF;
            gradStart = isTaobaoFlash ? 0xFF451E05 : 0xFF072D4A;
            gradEnd = isTaobaoFlash ? 0xFF1A0B03 : 0xFF041320;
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

        final String etaMin = extractFirstGroup(ETA_MIN_PATTERN, statusAll, "");
        final String etaClock = extractFirstGroup(ETA_CLOCK_PATTERN, statusAll, "");
        final String dist = distanceText(title, body);
        // 优先跟随 miui.focus.param 的 title（如「预计5分钟后接单」「骑手已到店」「取货中」「配送中」）
        final String mainText = !focusTitle.isEmpty() ? focusTitle
                : (title.isEmpty() ? stageTag : title);
        final String focusContent = (focus != null && !focus.content.isEmpty()) ? focus.content.trim() : "";
        final String focusSub = (focus != null && !focus.subContent.isEmpty()) ? focus.subContent.trim() : "";
        final String subText;
        if (!focusContent.isEmpty() && !focusSub.isEmpty() && !focusContent.contains(focusSub)) {
            subText = focusContent + " · " + focusSub;
        } else if (!focusContent.isEmpty()) {
            subText = focusContent;
        } else if (!focusSub.isEmpty()) {
            subText = focusSub;
        } else {
            subText = body.isEmpty() ? mainText : body;
        }

        // 进度条卡片 B1 保持干净标题（阶段由下方 3 段进度条与节点文案展示，避免胶囊挤占标题宽度）
        spec.addText("B1", mainText, 0xFFFFFFFF, 0);
        spec.addText("C1", subText, 0xCCFFFFFF, 0);
        spec.addText("C2", subText, 0xCCFFFFFF, 0);

        // 3 节点进度条 + D12 进度节点图标：若 HyperOS 焦点通知提供了实时进度与滑块图标则优先使用
        final int effColor = (focus != null && focus.progressColor != 0)
                ? focus.progressColor : accentColor;
        final byte[] d12 = (focus != null && focus.progressIconPng != null)
                ? focus.progressIconPng
                : drawProgressDotPng(effColor, isExpress ? "箱" : "骑");
        final boolean isDelivered = statusAll.contains("已送达") || statusAll.contains("已完成")
                || statusAll.contains("已签收");
        final boolean isCancelledOrRefund = statusAll.contains("退款") || statusAll.contains("已取消");
        final int effStep;
        if (useCustomTakeoutStyle) {
            // 淘宝闪购 / 京东外卖 / 美团外卖：3 节点（接单-取货-送达）对应 2 段（ALL_STEPS=2），
            // 将小米超级岛 0..100 总进度精确折算到当前段，避免段数错位和到达走不到末尾：
            // 0..49 -> 第 1 段 (1, p*2)，50..99 -> 第 2 段 (2, (p-50)*2)，100 或已送达/已完成 -> (2, 100)。
            // 退款/取消且不带 progress 时不下发假进度条。
            if (isDelivered) {
                effStep = 2;
                spec.process = new FluidTemplateSpec.ProcessSpec(
                        2, 2, 100, 0x33FFFFFF, effColor, d12, nodes);
            } else if (focus != null && focus.hasProgress()) {
                final int rawP = focus.progress;
                final int segStep;
                final int segPercent;
                if (rawP >= 100) {
                    segStep = 2;
                    segPercent = 100;
                } else if (rawP >= 50) {
                    segStep = 2;
                    segPercent = Math.min(100, (rawP - 50) * 2);
                } else {
                    segStep = 1;
                    segPercent = Math.max(0, rawP * 2);
                }
                effStep = segStep;
                spec.process = new FluidTemplateSpec.ProcessSpec(
                        2, segStep, segPercent, 0x33FFFFFF, effColor, d12, nodes);
            } else if (!isCancelledOrRefund) {
                final int segStep = percent >= 50 ? 2 : 1;
                final int segPercent = percent >= 50
                        ? Math.min(100, (percent - 50) * 2)
                        : Math.max(0, percent * 2);
                effStep = segStep;
                spec.process = new FluidTemplateSpec.ProcessSpec(
                        2, segStep, segPercent, 0x33FFFFFF, effColor, d12, nodes);
            } else {
                effStep = step;
            }
        } else {
            final int effPercent = (focus != null && focus.hasProgress()) ? focus.progress : percent;
            effStep = (focus != null && focus.hasProgress())
                    ? (effPercent >= 80 ? 3 : (effPercent >= 35 ? 2 : 1))
                    : step;
            spec.process = new FluidTemplateSpec.ProcessSpec(
                    3, effStep, effPercent, 0x33FFFFFF, effColor, d12, nodes);
        }

        final String leftLabel;
        final String rightMetric;
        if (useCustomTakeoutStyle) {
            // 淘宝闪购（橙）/ 京东外卖（红）/ 美团外卖（黄）桌面详细视窗：
            // 去掉开头 app logo（仅保留 A1 简略视窗 logo），左侧 B 显示对应品牌色阶段标题，右侧 B0 显示纯到达时间。
            final int leftTitleColor = isMeituanDelivery ? 0xFFFFD100
                    : (isJdDelivery ? (effColor != 0 ? effColor : 0xFFFF3B30) : effColor);
            final String islandLeft = focus != null ? focus.islandLeftText.trim() : "";
            final String islandRight = focus != null ? focus.islandRightText.trim() : "";
            final String cleanIslandRight = islandRight.replace("预计", "").replace("送达", "").trim();
            final String pureTime = !etaClock.isEmpty() ? etaClock
                    : (cleanIslandRight.contains(":") ? cleanIslandRight
                    : (!etaMin.isEmpty() ? (etaMin + "分") : ""));
            if (!islandLeft.isEmpty()) {
                leftLabel = shortSummary(islandLeft, 6);
                rightMetric = (isDelivered || isCancelledOrRefund) ? ""
                        : (!pureTime.isEmpty() && !pureTime.equals(leftLabel)
                        ? shortSummary(pureTime, 8)
                        : (!cleanIslandRight.isEmpty() && !cleanIslandRight.equals(leftLabel)
                        ? shortSummary(cleanIslandRight, 8) : ""));
            } else if (!islandRight.isEmpty() && !islandRight.contains(":") && !islandRight.contains("分")) {
                leftLabel = shortSummary(islandRight, 6);
                rightMetric = (isDelivered || isCancelledOrRefund) ? "" : pureTime;
            } else if (!focusTitle.isEmpty() && focusTitle.length() <= 6
                    && !focusTitle.contains(":") && !focusTitle.contains("分")) {
                leftLabel = focusTitle;
                rightMetric = (isDelivered || isCancelledOrRefund) ? "" : pureTime;
            } else {
                leftLabel = stageTag;
                rightMetric = (isDelivered || isCancelledOrRefund) ? "" : pureTime;
            }
            spec.suppressArcIcon = true;
            spec.indicatorText = leftLabel;
            spec.addText("B", leftLabel, leftTitleColor, 0);
            if (!rightMetric.isEmpty() && !rightMetric.equals(leftLabel) && !leftLabel.contains(rightMetric)) {
                spec.addText("B0", rightMetric, 0xFFFFFFFF, 0);
                spec.indicatorRightText = rightMetric;
                spec.indicatorRightColor = 0xFFFFFFFF;
            }
        } else {
            // 桌面指示窗左侧 B：短标题直接跟随 focus.title（如「骑手已到店」「取货中」）；
            // 若 focus.title 较长（如「预计5分钟后接单」）且有超级岛短态（如「待接单」），则用超级岛短态 + 右侧时间（如「待接单 5分」）。
            if (!focusTitle.isEmpty() && focusTitle.length() <= 6) {
                leftLabel = focusTitle;
            } else if (!focusIsland.isEmpty()) {
                leftLabel = shortSummary(focusIsland, 6);
            } else if (!focusTitle.isEmpty()) {
                leftLabel = shortSummary(focusTitle, 6);
            } else {
                leftLabel = !title.isEmpty() ? shortSummary(title, 6) : stageTag;
            }
            rightMetric = !etaMin.isEmpty() ? (etaMin + "分")
                    : (!dist.isEmpty() ? dist
                    : (!focusIsland.isEmpty() && !focusIsland.equals(leftLabel) ? shortSummary(focusIsland, 6) : ""));
            spec.indicatorText = leftLabel;
            spec.addText("B", leftLabel, 0xFFFFFFFF, 0);
            if (!rightMetric.isEmpty() && !rightMetric.equals(leftLabel) && !leftLabel.contains(rightMetric)) {
                spec.addText("B0", rightMetric, effColor, 0);
                spec.indicatorRightText = rightMetric;
                spec.indicatorRightColor = effColor;
            }
        }

        // 外卖大卡主图（D1）与简略指示窗（A1）优先使用应用 Logo；
        // 淘宝闪购/京东外卖/美团外卖详细视窗按要求去掉开头 app logo（不写入 A 槽位）。
        final byte[] icon = (appIcon != null) ? appIcon
                : ((focus != null && focus.mainIconPng != null) ? focus.mainIconPng
                : drawBadgePng(isExpress ? "递" : "餐", effColor, 120));
        spec.addImage("D1", icon, false);
        if (!useCustomTakeoutStyle) {
            spec.addImage("A", icon, false);
        }
        spec.addImage("A1", icon, false);

        spec.setGradient(gradStart, gradEnd);
        spec.legacyB1 = mainText;
        spec.legacyC1 = subText;
        spec.defaultC = mainText;
        // 外卖/快递每次状态（焦点标题/正文/进度阶段）更新都变化指纹，触发手表震动提醒
        spec.stateFingerprint = (3000 + effStep) * 31
                + (mainText + "|" + subText + "|" + rightMetric).hashCode();
        return spec;
    }

    // ------------------------------------------------------------------
    // 场景 5：打车 / 骑行（2 段进度条 center:common + ProcessInfo）
    // ------------------------------------------------------------------

    private static FluidTemplateSpec buildRideHailing(String pkg, String title, String body,
                                                      byte[] appIcon,
                                                      HyperOsFocusParser.FocusData focus) {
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

        final int effPercent = (focus != null && focus.hasProgress()) ? focus.progress : percent;
        final int effStep = (focus != null && focus.hasProgress())
                ? (effPercent >= 90 ? 2 : 1) : step;
        final int effColor = (focus != null && focus.progressColor != 0)
                ? focus.progressColor : accentColor;
        final byte[] d12 = (focus != null && focus.progressIconPng != null)
                ? focus.progressIconPng
                : drawProgressDotPng(effColor, isBike ? "车" : "驾");
        spec.process = new FluidTemplateSpec.ProcessSpec(
                2, effStep, effPercent, 0x33FFFFFF, effColor, d12, null);

        final String focusIsland = focus != null ? focus.islandText : "";
        final String rightMetric = !etaMin.isEmpty() ? (etaMin + "分")
                : (!dist.isEmpty() ? dist : (!focusIsland.isEmpty() ? shortSummary(focusIsland, 7) : ""));
        final String leftLabel = !plate.isEmpty() ? shortSummary(plate.replace(" ", ""), 7) : stageTag;
        spec.indicatorText = !rightMetric.isEmpty() ? rightMetric : leftLabel;
        spec.addText("B", leftLabel, 0xFFFFFFFF, 0);
        if (!rightMetric.isEmpty() && !rightMetric.equals(leftLabel)) {
            spec.addText("B0", rightMetric, effColor, 0);
        }

        final byte[] icon = (focus != null && focus.mainIconPng != null) ? focus.mainIconPng
                : (appIcon != null ? appIcon : drawBadgePng(isBike ? "骑" : "车", effColor, 120));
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
                                                     byte[] appIcon, byte[] notifIcon,
                                                     HyperOsFocusParser.FocusData focus) {
        // 必须用 center:common：
        // - 当 HyperOS 焦点通知提供真实实时进度（focus.hasProgress()）时，启用 2 段进度条（FluidExpandTemplate1），
        //   复现原生导航「左上转向图 + 右上主副文案 + 中间实时进度条与骑行/驾车图标 + 底部剩余距离/目的地」；
        // - 当通知不带真实进度时，不构造假进度条，保持清爽的 FluidExpandTemplate3 双行大字导航卡。
        final FluidTemplateSpec spec = new FluidTemplateSpec("navigation", "center:common");
        final String all = title + " " + body;

        // 清理冗余占位副文（如 title="正在骑行导航", body="百度地图 正在骑行导航"）
        final String mainText = title.isEmpty() ? "导航中" : title;
        String subText = (focus != null && !focus.content.isEmpty()) ? focus.content : body;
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
        final String focusIsland = focus != null ? focus.islandText : "";
        spec.indicatorText = !dist.isEmpty() ? dist
                : (!focusIsland.isEmpty() ? shortSummary(focusIsland, 7)
                : (!turn.isEmpty() ? turn : shortSummary(mainText, 6)));
        if (!spec.indicatorText.isEmpty()) {
            spec.addText("B", spec.indicatorText, 0xFFFFFFFF, 0);
        }

        // 详细弧形视窗与简略视窗均优先使用转向箭头，绝不放地图应用 logo 抢占导航指示：
        // - 有真实转向箭头（或距离/方向词）时，详细视窗 A 与简略视窗 A1 均显示转向箭头；
        // - 像「卫星信号弱 / 导航开始」这类无转向指示的状态，详细视窗只显示文字（suppressArcIcon=true），
        //   简略视窗 A1 回退地图应用 logo。
        spec.suppressArcIcon = true;
        final boolean hasNavArrow = notifIcon != null || !dist.isEmpty() || !turn.isEmpty();
        final byte[] arrow = notifIcon != null ? notifIcon : (hasNavArrow ? turnArrowPng(all) : null);
        if (arrow != null) {
            spec.addImage("D1", arrow, false);
            spec.addImage("A", arrow, false);
        } else if (appIcon != null) {
            spec.addImage("D1", appIcon, false);
        }
        final byte[] collapsedIcon = arrow != null ? arrow : appIcon;
        if (collapsedIcon != null) {
            spec.addImage("A1", collapsedIcon, false);
        }

        // 仅在 HyperOS 焦点通知确实提供实时进度时启用 2 段进度条（避免无数据时进度条不动）
        if (focus != null && focus.hasProgress()) {
            final int progColor = focus.progressColor != 0 ? focus.progressColor : 0xFF009DFF;
            final String leftLabel = !focus.subContent.isEmpty() ? focus.subContent
                    : (!focus.highlightContent.isEmpty() ? focus.highlightContent
                    : (!subText.isEmpty() ? shortSummary(subText, 14) : "导航中"));
            final byte[] d12 = focus.progressIconPng != null
                    ? focus.progressIconPng
                    : drawProgressDotPng(progColor, all.contains("骑行") ? "骑" : (all.contains("步行") ? "步" : "导"));
            spec.process = new FluidTemplateSpec.ProcessSpec(
                    1,
                    1,
                    focus.progress,
                    0x33FFFFFF,
                    progColor,
                    d12,
                    new String[]{leftLabel, "目的地"}
            );
            spec.setGradient(0xFF19222C, 0xFF0C1016);
        } else {
            spec.setGradient(0xFF0A2A36, 0xFF051318);
        }

        spec.legacyB1 = mainText;
        spec.legacyC1 = subText.isEmpty() ? mainText : subText;
        spec.defaultC = mainText;

        // 导航震动数据：交由 NotificationBridge 的路段状态机判定
        // （转向变化或距离跳大时静默吸收新路段初始档位，不直接震动；仅在同一路段跨入更近档位时震动）
        final int angle = turnAngle(all);
        final boolean arriving = all.contains("到达") || all.contains("目的地");
        final boolean offRoute = all.contains("偏航") || all.contains("偏离")
                || all.contains("重新规划") || all.contains("重新算路");
        final int meters = distanceMeters(title, body);
        final int distBucket = navDistanceBucket(meters);
        spec.navAngle = angle;
        spec.navMeters = meters;
        spec.navBucket = distBucket;
        spec.navOffRoute = offRoute;
        spec.stateFingerprint = angle * 16 + (arriving ? 8 : 0) + distBucket;
        return spec;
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

    /**
     * 地图软件（百度地图 / 高德地图）严格过滤：只响应导航、卫星/GPS信号、开始导航等实时行程通知，
     * 过滤掉广告、营销活动、签到红包、限行提醒、版本更新等无关推送。
     */
    private static boolean isNavigationRelevant(String text, HyperOsFocusParser.FocusData focus) {
        if (isBareNavPlaceholder(text)) {
            return false;
        }
        if (focus != null) {
            return true;
        }
        if (text == null || text.isEmpty()) {
            return false;
        }
        final String[] navKeywords = {
                "导航", "卫星", "GPS", "gps", "信号弱", "信号已恢复", "定位中",
                "偏航", "重新规划", "目的地", "即将到达", "已到达", "终点",
                "前方", "米后", "公里后", "环岛", "高架", "隧道", "出口",
                "左转", "右转", "掉头", "调头", "直行", "靠左", "靠右",
                "左前", "右前", "左后", "右后", "剩余", "全程",
        };
        for (String kw : navKeywords) {
            if (text.contains(kw)) {
                return true;
            }
        }
        return !turnLabel(text).isEmpty() && distanceMeters(text, "") >= 0;
    }

    /**
     * 过滤掉只有占位词的常驻提示（如 "高德地图正在持续为您导航"、"XXX正在持续为您导航"、
     * "正在骑行导航"、"正在步行导航"），避免进入流体云或覆盖真正的转向导航卡片。
     */
    private static boolean isBareNavPlaceholder(String text) {
        if (text == null) {
            return false;
        }
        if (text.contains("正在持续为您导航") || text.contains("持续为您导航")) {
            return true;
        }
        final String stripped = text
                .replace("百度地图", "")
                .replace("高德地图", "")
                .replace("正在骑行导航", "")
                .replace("正在步行导航", "")
                .replaceAll("[\\s·•,，。!！:：\\-]", "");
        return stripped.isEmpty()
                && (text.contains("正在骑行导航") || text.contains("正在步行导航"));
    }

    private static boolean isTravelApp(String pkg) {
        return "com.umetrip.android.msky.app".equals(pkg)
                || "com.crgt.ilife".equals(pkg)
                || "com.MobileTicket".equals(pkg);
    }

    /**
     * 出行软件（12306 / 国铁吉讯 / 航旅纵横）严格过滤：
     * 必须包含真实的车次号（如 G1234 / Z271）或航班号（如 MU5101 / CA1234）才走流体云，
     * 否则返回 false，让该消息只走普通通知通道。
     */
    private static boolean hasRealTravelTripInfo(String text) {
        if (text == null || text.isEmpty()) {
            return false;
        }
        return TRAIN_NO_PATTERN.matcher(text).find()
                || FLIGHT_NO_PATTERN.matcher(text).find();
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

    static boolean looksLikePublicTransit(String pkg, String text) {
        if (TRANSIT_LINE_PATTERN.matcher(text).find()) {
            return true;
        }
        return (isMapApp(pkg) || "com.eg.android.AlipayGphone".equals(pkg))
                && (text.contains("公交") || text.contains("地铁")
                || text.contains("还有") && text.contains("站")
                || text.contains("即将到站") || text.contains("已到站")
                || text.contains("下一站"));
    }

    static boolean isBaiduTaxiNotification(String title, String body) {
        final String all = (title == null ? "" : title) + " " + (body == null ? "" : body);
        if (PLATE_PATTERN.matcher(all).find()) {
            return true;
        }
        return all.contains("打车") || all.contains("网约车")
                || all.contains("快车") || all.contains("专车")
                || all.contains("出租车") || all.contains("顺风车")
                || all.contains("接驾") || all.contains("上车点")
                || all.contains("司机") || all.contains("已接单")
                || all.contains("派单") || all.contains("拼车");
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

    private static String[] extractStationPair(String text, HyperOsFocusParser.FocusData focus) {
        final Matcher m = ROUTE_PAIR_PATTERN.matcher(text);
        if (m.find()) {
            return new String[]{m.group(1).trim(), m.group(2).trim()};
        }
        // HyperOS 12306/航旅焦点卡片里，出发站与到达站是两个独立的 TextView（如 ["济南", "大明湖"]），
        // 中间没有 "-" 或 "→" 连接符，这里按纯中文短站名从 rvTexts 中顺序配对。
        if (focus != null && !focus.rvTexts.isEmpty()) {
            final List<String> candidates = new ArrayList<>(2);
            for (String raw : focus.rvTexts) {
                final String t = raw == null ? "" : raw.trim();
                if (isLikelyStationToken(t)) {
                    candidates.add(t);
                    if (candidates.size() == 2) {
                        return new String[]{candidates.get(0), candidates.get(1)};
                    }
                }
            }
        }
        return new String[]{"", ""};
    }

    private static boolean isLikelyStationToken(String t) {
        if (t.length() < 2 || t.length() > 6) {
            return false;
        }
        for (int i = 0; i < t.length(); i++) {
            final char c = t.charAt(i);
            if (c < '\u4e00' || c > '\u9fa5') {
                return false;
            }
        }
        // 排除焦点卡片常见的非站名中文标签
        final String[] noise = {
                "购票成功", "退票成功", "改签成功", "乘车码", "检票口", "登机口",
                "候车室", "中国铁路", "提供服务",
                "行程提醒", "购票通知", "车票信息", "查看详情",
        };
        for (String n : noise) {
            if (t.contains(n) || n.equals(t)) {
                return false;
            }
        }
        return true;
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

    /** 提取公交/地铁剩余站数（支持阿拉伯数字及 "两"/"一"）；未匹配返回 -1。 */
    private static int extractStopsLeft(String text) {
        if (text == null || text.isEmpty()) {
            return -1;
        }
        final Matcher m = STOPS_LEFT_PATTERN.matcher(text);
        if (!m.find()) {
            return -1;
        }
        String token = m.group(1);
        if (token == null || token.isEmpty()) {
            token = m.group(2);
        }
        if (token == null || token.isEmpty()) {
            return -1;
        }
        if ("两".equals(token)) {
            return 2;
        }
        if ("一".equals(token)) {
            return 1;
        }
        return safeInt(token, -1);
    }

    /**
     * 公交/地铁震动指纹：
     * 剩余 2 站（8102）、剩余 1 站（8101）、到站（8200）各震动一次；
     * 其余站数（>2 站或未知）统一返回 8100 保持静默。
     */
    private static int transitVibFingerprint(int stopsNum) {
        if (stopsNum == 0) {
            return 8200;
        }
        if (stopsNum == 1) {
            return 8101;
        }
        if (stopsNum == 2) {
            return 8102;
        }
        return 8100;
    }

    /**
     * 导航距离范围分档：
     * <ul>
     *   <li>{@code > 200m} 或无距离 → 0</li>
     *   <li>{@code (100m, 200m]}（200m 档）→ 1</li>
     *   <li>{@code (20m, 100m]}（100m 档）→ 2</li>
     *   <li>{@code <= 20m}（20m 档）→ 3</li>
     * </ul>
     */
    static int navDistanceBucket(int meters) {
        if (meters < 0 || meters > 200) {
            return 0;
        }
        if (meters <= 20) {
            return 3;
        }
        if (meters <= 100) {
            return 2;
        }
        return 1;
    }

    static String turnLabel(String text) {
        if (text == null || text.isEmpty()) {
            return "";
        }
        final String[] turns = {
                "向左前方", "向右前方", "向左后方", "向右后方",
                "左前方", "右前方", "左后方", "右后方",
                "左转掉头", "右转掉头", "左转调头", "右转调头",
                "稍向左", "稍向右", "偏左", "偏右",
                "左前", "右前", "左后", "右后",
                "左转", "右转", "掉头", "调头",
                "靠左", "靠右", "向左", "向右", "左拐", "右拐", "左行", "右行",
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
            case "向左前方":
            case "左前方":
            case "左前":
            case "稍向左":
            case "偏左":
                return -45;
            case "向右前方":
            case "右前方":
            case "右前":
            case "稍向右":
            case "偏右":
                return 45;
            case "向左后方":
            case "左后方":
            case "左后":
                return -135;
            case "向右后方":
            case "右后方":
            case "右后":
                return 135;
            case "左转":
            case "向左":
            case "左拐":
            case "靠左":
            case "左行":
                return -90;
            case "右转":
            case "向右":
            case "右拐":
            case "靠右":
            case "右行":
                return 90;
            case "左转掉头":
            case "右转掉头":
            case "左转调头":
            case "右转调头":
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
                // 90° 折线左转 / 右转（↰ / ↱）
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
        if ("骑".equals(glyph)) {
            return drawNavModeIconPng("bike");
        }
        if ("步".equals(glyph)) {
            return drawNavModeIconPng("walk");
        }
        if ("驾".equals(glyph) || "导".equals(glyph)) {
            return drawNavModeIconPng("car");
        }
        return drawBadgePng(glyph, accentColor, 48);
    }

    /**
     * 绘制手表原生风格的 48×48 透明底白色轮廓出行图标（用于 {@code D12} 2 段进度条上方）：
     * {@code "bike"}（骑行）/ {@code "walk"}（步行）/ {@code "car"}（驾车）。
     */
    static byte[] drawNavModeIconPng(String mode) {
        try {
            final int size = 48;
            final Bitmap bmp = Bitmap.createBitmap(size, size, Bitmap.Config.ARGB_8888);
            final Canvas canvas = new Canvas(bmp);
            canvas.drawColor(0x00000000);

            final Paint stroke = new Paint(Paint.ANTI_ALIAS_FLAG);
            stroke.setColor(0xFFFFFFFF);
            stroke.setStyle(Paint.Style.STROKE);
            stroke.setStrokeWidth(3.2f);
            stroke.setStrokeCap(Paint.Cap.ROUND);
            stroke.setStrokeJoin(Paint.Join.ROUND);

            final Paint fill = new Paint(Paint.ANTI_ALIAS_FLAG);
            fill.setColor(0xFFFFFFFF);
            fill.setStyle(Paint.Style.FILL);

            if ("bike".equals(mode)) {
                // 骑行剪影：前/后轮 + 车架 + 骑行者头部与躯干
                canvas.drawCircle(13f, 34f, 7.5f, stroke);
                canvas.drawCircle(35f, 34f, 7.5f, stroke);
                canvas.drawLine(13f, 34f, 23f, 22f, stroke);
                canvas.drawLine(23f, 22f, 32f, 22f, stroke);
                canvas.drawLine(32f, 22f, 35f, 34f, stroke);
                canvas.drawLine(23f, 22f, 25f, 33f, stroke);
                canvas.drawLine(30f, 16f, 34f, 16f, stroke);
                canvas.drawLine(32f, 16f, 32f, 22f, stroke);
                canvas.drawCircle(27f, 11f, 3.6f, fill);
            } else if ("walk".equals(mode)) {
                // 步行剪影：头部 + 躯干 + 摆臂 + 迈步双腿
                canvas.drawCircle(25f, 9.5f, 4.2f, fill);
                canvas.drawLine(24f, 15f, 22f, 27f, stroke);
                canvas.drawLine(24f, 18f, 15f, 24f, stroke);
                canvas.drawLine(24f, 18f, 32f, 23f, stroke);
                canvas.drawLine(22f, 27f, 15f, 40f, stroke);
                canvas.drawLine(22f, 27f, 31f, 39f, stroke);
            } else {
                // 驾车剪影：车身 + 车顶 + 双轮
                final Path car = new Path();
                car.moveTo(8f, 28f);
                car.lineTo(10f, 22f);
                car.lineTo(15f, 14f);
                car.lineTo(33f, 14f);
                car.lineTo(38f, 22f);
                car.lineTo(40f, 28f);
                car.lineTo(40f, 34f);
                car.lineTo(8f, 34f);
                car.close();
                canvas.drawPath(car, stroke);
                canvas.drawLine(11f, 23f, 37f, 23f, stroke);
                canvas.drawCircle(15f, 35.5f, 3.6f, fill);
                canvas.drawCircle(33f, 35.5f, 3.6f, fill);
            }
            return toPng(bmp);
        } catch (Throwable t) {
            return drawBadgePng("导", 0xFF009DFF, 48);
        }
    }

    /** 绘制圆形底 + 居中单字的场景徽章 PNG。 */
    static byte[] drawBadgePng(String glyph, int bgColor, int size) {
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

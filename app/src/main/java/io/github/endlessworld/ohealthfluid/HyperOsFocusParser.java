package io.github.endlessworld.ohealthfluid;

import android.app.Notification;
import android.content.Context;
import android.graphics.Bitmap;
import android.graphics.Canvas;
import android.graphics.Color;
import android.graphics.drawable.BitmapDrawable;
import android.graphics.drawable.Drawable;
import android.graphics.drawable.Icon;
import android.os.Bundle;
import android.service.notification.StatusBarNotification;
import android.util.Log;

import org.json.JSONObject;

import java.io.ByteArrayOutputStream;
import java.util.ArrayList;
import java.util.List;

/**
 * 小米澎湃 OS（HyperOS）焦点通知（{@code miui.focus.param} + {@code miui.focus.pics}）解析器。
 *
 * <p>在小米 HyperOS 手机上，百度地图、高德地图、美团、饿了么、滴滴、12306、航旅纵横、
 * 菜鸟、瑞幸等主流应用都会把完整的实时结构化数据（精确进度百分比、转向/骑手/车辆图标、
 * 剩余距离与时间、车牌/取餐码高亮、超级岛短文案）直接写进通知的 {@code extras}：
 * <ul>
 *   <li>{@code miui.focus.param}：JSON 字符串（v2 结构位于 {@code param_v2}，兼顾 v1 扁平字段）</li>
 *   <li>{@code miui.focus.pics}：子 {@code Bundle}，按 key 存放 {@link Icon} / {@link Bitmap}</li>
 * </ul>
 *
 * <p>本类把这份官方焦点通知数据无损提取为 {@link FocusData}，直接驱动手表端的原生流体云模板
 * （包括真实推进的 2/3 段进度条与官方转向/骑手图标），无需额外 Hook 第三方应用。
 */
final class HyperOsFocusParser {

    private static final String TAG = "OHealthFluidUnlock";

    private static final String KEY_FOCUS_PARAM = "miui.focus.param";
    private static final String KEY_FOCUS_PARAM_CUSTOM = "miui.focus.param.custom";
    private static final String KEY_FOCUS_PICS = "miui.focus.pics";
    private static final String KEY_FOCUS_TICKER = "miui.focus.ticker";
    private static final String KEY_FOCUS_PIC_TICKER = "miui.focus.pic_ticker";

    /** HyperOS 焦点通知自定义 RemoteViews 键（按信息量从大到小排序）。 */
    static final String[] FOCUS_RV_KEYS = {
            "miui.focus.rv.island.expand",
            "miui.focus.rv",
            "miui.focus.rvNight",
            "miui.focus.rvBar",
            "miui.focus.rv.tiny",
            "miui.focus.rvAod",
    };

    private HyperOsFocusParser() {
    }

    static final class FocusData {
        /** 主标题（如 "23米后左转" / "骑手配送中" / "京A·D12345"）。 */
        String title = "";
        /** 主正文（如 "到马路斜对面" / "预计12:35送达"）。 */
        String content = "";
        /** 补充副文（如 "剩余2km，约9分钟"）。 */
        String subContent = "";
        /** 高亮主文本（如取餐码 / 车牌 / 剩余分钟）。 */
        String highlightTitle = "";
        /** 高亮副文本。 */
        String highlightContent = "";
        /** 超级岛 / ticker 短文案（适合直接放手表桌面指示窗 B 槽位）。 */
        String islandText = "";
        /** 超级岛大岛左侧短标题（如淘宝闪购「商家接单」「骑士接单」「骑士到店」「正在配送」）。 */
        String islandLeftText = "";
        /** 超级岛大岛右侧文案（如淘宝闪购「17:01送达」「待接单」「已送达」）。 */
        String islandRightText = "";
        /** 场景/业务标识（如 "foodDelivery" / "food_delivery"）。 */
        String scene = "";
        String business = "";
        /** 焦点通知原生进度百分比（0..100）；-1 表示本条通知不带进度条。 */
        int progress = -1;
        /** 多段进度节点数（2 / 3 / 4）；0 表示未指定。 */
        int progressPoints = 0;
        /** 进度条主题色 ARGB；0 表示未指定。 */
        int progressColor = 0;
        /** 焦点通知主图 PNG（转向箭头 / 商家或应用图标）。 */
        byte[] mainIconPng;
        /** 焦点通知进度条滑块图 PNG（骑行/步行/汽车/骑手官方图标，对应手表 D12）。 */
        byte[] progressIconPng;
        /** 从 {@code miui.focus.rv*} 自定义 RemoteViews 提取的全部可见文本（按界面顺序）。 */
        final List<String> rvTexts = new ArrayList<>();

        boolean hasText() {
            return !title.isEmpty() || !content.isEmpty() || !highlightTitle.isEmpty() || !rvTexts.isEmpty();
        }

        boolean hasProgress() {
            return progress >= 0;
        }

        boolean isFoodDelivery() {
            return "foodDelivery".equalsIgnoreCase(scene)
                    || "food_delivery".equalsIgnoreCase(business)
                    || "takeout".equalsIgnoreCase(business);
        }
    }

    /**
     * 尝试从 {@link StatusBarNotification} 解析 HyperOS 焦点通知。
     * 若不是焦点通知或解析失败则返回 {@code null}。
     */
    static FocusData parse(StatusBarNotification sbn, Context ctx) {
        if (sbn == null || sbn.getNotification() == null) {
            return null;
        }
        final Bundle extras = sbn.getNotification().extras;
        if (extras == null) {
            return null;
        }
        final String rawJson = firstNonEmpty(
                extras.getString(KEY_FOCUS_PARAM),
                extras.getString(KEY_FOCUS_PARAM_CUSTOM));
        final String tickerExtra = extras.getString(KEY_FOCUS_TICKER);
        final Bundle pics = extras.getBundle(KEY_FOCUS_PICS);
        final boolean hasFocusRv = hasAnyFocusRv(extras);
        if (rawJson.isEmpty() && (tickerExtra == null || tickerExtra.trim().isEmpty()) && !hasFocusRv) {
            return null;
        }

        try {
            final FocusData data = new FocusData();
            if (tickerExtra != null && !tickerExtra.trim().isEmpty()) {
                data.islandText = tickerExtra.trim();
            }

            String progressPicKey = "";
            String mainPicKey = "";
            if (!rawJson.isEmpty()) {
                final JSONObject root = new JSONObject(rawJson);

                // 优先解析 param_v2（HyperOS 1/2/3 主流协议），再回退 root 顶层（v1 协议）
                final JSONObject v2 = root.optJSONObject("param_v2");
                final JSONObject src = v2 != null ? v2 : root;
                data.scene = firstNonEmpty(root.optString("scene"), src.optString("scene"));
                data.business = firstNonEmpty(src.optString("business"), root.optString("business"));

                // 1) baseInfo / chatInfo / animTextInfo / coverInfo
                final JSONObject baseInfo = src.optJSONObject("baseInfo");
                if (baseInfo != null) {
                    data.title = firstNonEmpty(data.title, baseInfo.optString("title"));
                    data.content = firstNonEmpty(data.content, baseInfo.optString("content"));
                    data.subContent = firstNonEmpty(data.subContent, baseInfo.optString("subContent"));
                }
                final JSONObject chatInfo = src.optJSONObject("chatInfo");
                if (chatInfo != null) {
                    data.title = firstNonEmpty(data.title, chatInfo.optString("title"));
                    data.content = firstNonEmpty(data.content, chatInfo.optString("content"));
                }
                final JSONObject animTextInfo = src.optJSONObject("animTextInfo");
                if (animTextInfo != null) {
                    data.title = firstNonEmpty(data.title, animTextInfo.optString("title"));
                    data.content = firstNonEmpty(data.content, animTextInfo.optString("content"));
                }
                final JSONObject coverInfo = src.optJSONObject("coverInfo");
                if (coverInfo != null) {
                    data.title = firstNonEmpty(data.title, coverInfo.optString("title"));
                    data.content = firstNonEmpty(data.content, coverInfo.optString("content"));
                }
                final JSONObject hintInfo = src.optJSONObject("hintInfo");
                if (hintInfo != null) {
                    data.subContent = firstNonEmpty(data.subContent,
                            joinNonEmpty(" ", hintInfo.optString("title"), hintInfo.optString("content")));
                }

                // 2) highlightInfo / highlightInfoV3（常见于导航主转向、车牌、取餐码、剩余时间）
                final JSONObject hl = src.optJSONObject("highlightInfo");
                if (hl != null) {
                    data.highlightTitle = firstNonEmpty(hl.optString("title"), hl.optString("highLightText"));
                    data.highlightContent = firstNonEmpty(hl.optString("content"), hl.optString("subContent"));
                }
                final JSONObject hl3 = src.optJSONObject("highlightInfoV3");
                if (hl3 != null) {
                    data.highlightTitle = firstNonEmpty(data.highlightTitle, hl3.optString("primaryText"));
                    data.highlightContent = firstNonEmpty(data.highlightContent, hl3.optString("secondaryText"));
                }

                // 3) 顶层 v1 兜底字段
                data.title = firstNonEmpty(data.title, src.optString("title"), root.optString("title"));
                data.content = firstNonEmpty(data.content, src.optString("content"), root.optString("content"));
                data.subContent = firstNonEmpty(data.subContent, src.optString("subTitle"), root.optString("subTitle"));

                if (data.title.isEmpty() && !data.highlightTitle.isEmpty()) {
                    data.title = data.highlightTitle;
                }
                if (data.content.isEmpty() && !data.highlightContent.isEmpty()) {
                    data.content = data.highlightContent;
                }

                // 4) progressInfo / multiProgressInfo（真实进度百分比 + 滑块图标 + 主题色）
                final JSONObject multiProg = src.optJSONObject("multiProgressInfo");
                if (multiProg != null) {
                    if (multiProg.has("progress")) {
                        data.progress = clampPercent(multiProg.optInt("progress", -1));
                    }
                    data.progressPoints = multiProg.optInt("points", 0);
                    data.progressColor = parseColorSafe(multiProg.optString("color"));
                    progressPicKey = firstNonEmpty(multiProg.optString("picForward"),
                            multiProg.optString("picMiddle"));
                }
                final JSONObject prog = src.optJSONObject("progressInfo");
                if (prog != null) {
                    if (data.progress < 0 && prog.has("progress")) {
                        data.progress = clampPercent(prog.optInt("progress", -1));
                    }
                    if (data.progressColor == 0) {
                        data.progressColor = parseColorSafe(firstNonEmpty(
                                prog.optString("colorProgress"), prog.optString("colorProgressEnd")));
                    }
                    if (progressPicKey.isEmpty()) {
                        progressPicKey = firstNonEmpty(prog.optString("picForward"),
                                pickForwardPicFromBundle(pics),
                                prog.optString("picEnd"));
                    }
                }
                if (data.progress < 0 && src.has("progress")) {
                    data.progress = clampPercent(src.optInt("progress", -1));
                }
                if (data.progress < 0 && root.has("progress")) {
                    data.progress = clampPercent(root.optInt("progress", -1));
                }

                // 5) param_island（HyperOS 2/3 超级岛）与 ticker / aodTitle
                String islandPicKey = "";
                final JSONObject island = src.optJSONObject("param_island");
                if (island != null) {
                    if (data.progressColor == 0) {
                        data.progressColor = parseColorSafe(island.optString("highlightColor"));
                    }
                    final JSONObject big = island.optJSONObject("bigIslandArea");
                    if (big != null) {
                        final JSONObject right = big.optJSONObject("imageTextInfoRight");
                        final JSONObject left = big.optJSONObject("imageTextInfoLeft");
                        final JSONObject digit = big.optJSONObject("fixedWidthDigitInfo");
                        final JSONObject directText = big.optJSONObject("textInfo");
                        if (right != null) {
                            final JSONObject ti = right.optJSONObject("textInfo");
                            if (ti != null) {
                                final String rt = joinNonEmpty("", ti.optString("title"), ti.optString("content"));
                                data.islandRightText = firstNonEmpty(data.islandRightText, rt);
                                data.islandText = firstNonEmpty(data.islandText,
                                        ti.optString("title"), ti.optString("content"));
                            }
                        }
                        if (directText != null) {
                            final String dt = joinNonEmpty("", directText.optString("title"),
                                    directText.optString("content"));
                            data.islandRightText = firstNonEmpty(data.islandRightText, dt);
                            if (data.islandText.isEmpty()) {
                                data.islandText = firstNonEmpty(directText.optString("title"),
                                        directText.optString("content"));
                            }
                        }
                        if (data.islandText.isEmpty() && digit != null) {
                            data.islandText = firstNonEmpty(digit.optString("digit"), digit.optString("content"));
                        }
                        if (left != null) {
                            final JSONObject ti = left.optJSONObject("textInfo");
                            if (ti != null) {
                                data.islandLeftText = firstNonEmpty(data.islandLeftText,
                                        ti.optString("title"), ti.optString("content"));
                                if (data.islandText.isEmpty()) {
                                    data.islandText = firstNonEmpty(ti.optString("title"), ti.optString("content"));
                                }
                            }
                            final JSONObject pi = left.optJSONObject("picInfo");
                            if (pi != null) {
                                islandPicKey = firstNonEmpty(pi.optString("pic"),
                                        pi.optString("picDark"), pi.optString("picLight"));
                            }
                        }
                    }
                    if (islandPicKey.isEmpty()) {
                        final JSONObject small = island.optJSONObject("smallIslandArea");
                        if (small != null) {
                            final JSONObject spi = small.optJSONObject("picInfo");
                            if (spi != null) {
                                islandPicKey = firstNonEmpty(spi.optString("pic"),
                                        spi.optString("picDark"), spi.optString("picLight"));
                            }
                            if (islandPicKey.isEmpty()) {
                                final JSONObject cpi = small.optJSONObject("combinePicInfo");
                                final JSONObject inner = cpi != null ? cpi.optJSONObject("picInfo") : null;
                                if (inner != null) {
                                    islandPicKey = firstNonEmpty(inner.optString("pic"),
                                            inner.optString("picDark"));
                                }
                            }
                        }
                    }
                }
                if (data.islandRightText.isEmpty()) {
                    data.islandRightText = firstNonEmpty(src.optString("aodTitle"), root.optString("aodTitle"));
                }
                if (data.islandText.isEmpty()) {
                    data.islandText = firstNonEmpty(
                            src.optString("aodTitle"), root.optString("aodTitle"),
                            src.optString("ticker"), root.optString("ticker"));
                }

                // 清理淘宝闪购/饿了么等在 baseInfo.title 里带入的 <font color='...'> 富文本标签
                data.title = stripHtml(data.title);
                data.content = stripHtml(data.content);
                data.subContent = stripHtml(data.subContent);
                data.highlightTitle = stripHtml(data.highlightTitle);
                data.highlightContent = stripHtml(data.highlightContent);
                data.islandText = stripHtml(data.islandText);
                data.islandLeftText = stripHtml(data.islandLeftText);
                data.islandRightText = stripHtml(data.islandRightText);

                // 6) 主图标 key：导航类应用优先取手机超级岛左侧的实时转向箭头（islandPicKey），
                //    其次再取 picInfo / highlightInfo.picFunction / tickerPic。
                final boolean isMapPkg = "com.baidu.BaiduMap".equals(sbn.getPackageName())
                        || "com.autonavi.minimap".equals(sbn.getPackageName());
                if (isMapPkg && !islandPicKey.isEmpty()) {
                    mainPicKey = islandPicKey;
                }
                if (mainPicKey.isEmpty()) {
                    final JSONObject picInfo = src.optJSONObject("picInfo");
                    if (picInfo != null) {
                        mainPicKey = firstNonEmpty(picInfo.optString("pic"),
                                picInfo.optString("picDark"), picInfo.optString("picLight"));
                    }
                }
                if (mainPicKey.isEmpty() && hl != null) {
                    mainPicKey = firstNonEmpty(hl.optString("picFunction"));
                }
                if (mainPicKey.isEmpty() && chatInfo != null) {
                    mainPicKey = firstNonEmpty(chatInfo.optString("picProfile"));
                }
                if (mainPicKey.isEmpty() && coverInfo != null) {
                    mainPicKey = firstNonEmpty(coverInfo.optString("picCover"));
                }
                if (mainPicKey.isEmpty()) {
                    mainPicKey = firstNonEmpty(islandPicKey, src.optString("tickerPic"),
                            src.optString("pic"), root.optString("pic"));
                }
            }

            // 7) 标准 Notification.EXTRA_PROGRESS 兜底
            if (data.progress < 0 && extras.containsKey(Notification.EXTRA_PROGRESS)
                    && extras.containsKey(Notification.EXTRA_PROGRESS_MAX)) {
                final int max = extras.getInt(Notification.EXTRA_PROGRESS_MAX, 0);
                final int cur = extras.getInt(Notification.EXTRA_PROGRESS, -1);
                if (max > 0 && cur >= 0) {
                    data.progress = clampPercent((int) Math.round(cur * 100.0 / max));
                }
            }

            // 8) miui.focus.pics 提取图标（若指定 key 没取到，遍历 pics 找最佳转向/主图标兜底）
            if (pics != null) {
                if (mainPicKey.isEmpty() && pics.containsKey(KEY_FOCUS_PIC_TICKER)) {
                    mainPicKey = KEY_FOCUS_PIC_TICKER;
                }
                data.mainIconPng = extractPicPng(pics, mainPicKey, ctx, sbn.getPackageName());
                if (data.mainIconPng == null) {
                    data.mainIconPng = findFallbackFocusPic(pics, progressPicKey, ctx, sbn.getPackageName());
                }
                data.progressIconPng = extractPicPng(pics, progressPicKey, ctx, sbn.getPackageName());
            }

            // 9) 只要存在自定义焦点 RemoteViews（miui.focus.rv / rv.island.expand / rvBar），
            //    就必须展开提取全部可见 TextView / ProgressBar / ImageView：
            //    12306、百度地图等在 miui.focus.param 里往往只放了 "购票成功通知" 等占位标题，
            //    真正的车次/站点/时间/座位/检票口全在 miui.focus.rv 里。
            if (hasFocusRv) {
                FluidInjector.enrichFromFocusRemoteViews(sbn, data);
            }

            Log.i(TAG, "[FOCUS] pkg=" + sbn.getPackageName()
                    + ", title=" + data.title
                    + ", content=" + data.content
                    + ", sub=" + data.subContent
                    + ", hl=" + data.highlightTitle + "/" + data.highlightContent
                    + ", progress=" + data.progress + " (pts=" + data.progressPoints + ")"
                    + ", island=" + data.islandText
                    + ", rvTexts=" + data.rvTexts
                    + ", picsKeys=" + (pics != null ? pics.keySet() : "null")
                    + ", mainPic=" + mainPicKey + ":" + (data.mainIconPng != null ? data.mainIconPng.length + "B" : "none")
                    + ", progPic=" + (data.progressIconPng != null ? data.progressIconPng.length + "B" : "none"));

            return (data.hasText() || data.hasProgress() || data.mainIconPng != null) ? data : null;
        } catch (Throwable t) {
            Log.w(TAG, "[FOCUS] parse failed for " + sbn.getPackageName() + ": " + t.getMessage());
            return null;
        }
    }

    private static boolean hasAnyFocusRv(Bundle extras) {
        for (String key : FOCUS_RV_KEYS) {
            if (extras.getParcelable(key) != null) {
                return true;
            }
        }
        return false;
    }

    private static byte[] extractPicPng(Bundle pics, String key, Context ctx, String srcPkg) {
        if (pics == null || key == null || key.isEmpty()) {
            return null;
        }
        try {
            final Object obj = pics.get(key);
            if (obj == null) {
                return null;
            }
            Bitmap bmp = null;
            if (obj instanceof Bitmap) {
                bmp = (Bitmap) obj;
            } else if (obj instanceof Icon && ctx != null) {
                Drawable d = null;
                try {
                    d = ((Icon) obj).loadDrawable(ctx);
                } catch (Throwable ignored) {
                    // 部分资源型 Icon 需要源应用 Context
                }
                if (d == null && srcPkg != null && !srcPkg.isEmpty()) {
                    try {
                        final Context pkgCtx = ctx.createPackageContext(
                                srcPkg, Context.CONTEXT_IGNORE_SECURITY);
                        d = ((Icon) obj).loadDrawable(pkgCtx);
                    } catch (Throwable ignored) {
                        // 忽略
                    }
                }
                if (d != null) {
                    bmp = drawableToBitmap(d);
                }
            }
            if (bmp == null || bmp.isRecycled()) {
                return null;
            }
            final ByteArrayOutputStream out = new ByteArrayOutputStream();
            bmp.compress(Bitmap.CompressFormat.PNG, 100, out);
            return out.toByteArray();
        } catch (Throwable t) {
            Log.d(TAG, "[FOCUS] pic extract failed key=" + key + ": " + t.getClass().getSimpleName());
            return null;
        }
    }

    /** 当 JSON 里未直接给出有效 key 时，扫描 miui.focus.pics 优先找转向/导航/岛图标。 */
    private static byte[] findFallbackFocusPic(Bundle pics, String skipKey,
                                               Context ctx, String srcPkg) {
        String bestKey = null;
        for (String k : pics.keySet()) {
            if (k == null || k.equals(skipKey)) {
                continue;
            }
            final String low = k.toLowerCase();
            if (low.contains("bg") || low.contains("app_icon") || low.contains("logo")) {
                continue;
            }
            if (low.contains("turn") || low.contains("arrow") || low.contains("nav")
                    || low.contains("guide") || low.contains("island") || low.contains("ticker")) {
                final byte[] png = extractPicPng(pics, k, ctx, srcPkg);
                if (png != null) {
                    return png;
                }
            }
            if (bestKey == null) {
                bestKey = k;
            }
        }
        return bestKey != null ? extractPicPng(pics, bestKey, ctx, srcPkg) : null;
    }

    private static Bitmap drawableToBitmap(Drawable d) {
        if (d instanceof BitmapDrawable) {
            return ((BitmapDrawable) d).getBitmap();
        }
        final int w = Math.max(1, d.getIntrinsicWidth());
        final int h = Math.max(1, d.getIntrinsicHeight());
        final Bitmap bmp = Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888);
        final Canvas c = new Canvas(bmp);
        d.setBounds(0, 0, w, h);
        d.draw(c);
        return bmp;
    }

    private static int clampPercent(int p) {
        if (p < 0) {
            return -1;
        }
        return Math.min(100, p);
    }

    private static int parseColorSafe(String s) {
        if (s == null || s.trim().isEmpty()) {
            return 0;
        }
        try {
            return Color.parseColor(s.trim());
        } catch (Throwable ignored) {
            return 0;
        }
    }

    private static String firstNonEmpty(String... vals) {
        for (String v : vals) {
            if (v != null && !v.trim().isEmpty()) {
                return v.trim();
            }
        }
        return "";
    }

    private static String pickForwardPicFromBundle(Bundle pics) {
        if (pics == null || pics.isEmpty()) {
            return "";
        }
        final String[] candidates = {
                "miui.focus.pic_forward_wait",
                "miui.focus.pic_forward",
                "miui.focus.pic_forward_box"
        };
        for (String key : candidates) {
            if (pics.containsKey(key) && pics.get(key) != null) {
                return key;
            }
        }
        return "";
    }

    /** 剥离淘宝闪购/饿了么等在 title 中嵌入的 {@code <font color='...'>...</font>} HTML 标签。 */
    private static String stripHtml(String s) {
        if (s == null || s.isEmpty() || s.indexOf('<') < 0) {
            return s == null ? "" : s.trim();
        }
        return s.replaceAll("<[^>]+>", "")
                .replace("&nbsp;", " ")
                .replace("&amp;", "&")
                .replace("&lt;", "<")
                .replace("&gt;", ">")
                .replace("&quot;", "\"")
                .trim();
    }

    private static String joinNonEmpty(String sep, String a, String b) {
        final String sa = a == null ? "" : a.trim();
        final String sb = b == null ? "" : b.trim();
        if (sa.isEmpty()) {
            return sb;
        }
        if (sb.isEmpty() || sb.equals(sa)) {
            return sa;
        }
        return sa + sep + sb;
    }
}

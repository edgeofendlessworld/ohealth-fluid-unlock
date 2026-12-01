package io.github.endlessworld.ohealthfluid;

import android.app.Notification;
import android.content.Context;
import android.graphics.Bitmap;
import android.graphics.Canvas;
import android.graphics.drawable.BitmapDrawable;
import android.graphics.drawable.Drawable;
import android.graphics.drawable.Icon;
import android.os.Bundle;
import android.service.notification.StatusBarNotification;
import android.util.Log;
import android.view.View;
import android.view.ViewGroup;
import android.widget.FrameLayout;
import android.widget.ImageView;
import android.widget.ProgressBar;
import android.widget.RemoteViews;
import android.widget.TextView;

import java.io.ByteArrayOutputStream;
import java.lang.reflect.Method;
import java.util.ArrayList;
import java.util.List;

/**
 * 把第三方应用的通知转成流体云卡片，直接喂给 OPPO 健康的外部注入通道。
 *
 * <p>兼容 OPPO 健康 6.9.40（{@code ExternalFluidCloudInjector.doInject/doRemove}）
 * 与 6.11.10+（混淆后的 {@code ...impl.fluid.external.a.a/b}），并把
 * {@link FluidTemplateRouter} 产出的多场景原生模板规格完整序列化为 {@code fluid_data}：
 * <ul>
 *   <li>{@code KEY_TYPES}（{@code access-code} / {@code custom:travel} /
 *       {@code center:public-transit1} / {@code center:realtime_vehicle_arrival} /
 *       {@code center:public-transit-arrive} / {@code center:common} / {@code center:compat}）</li>
 *   <li>{@code fluid_texts}（含 6.11.10 新增的 {@code spans} 富文本高亮标签）</li>
 *   <li>{@code fluid_images}（{@code D1}/{@code A1}/{@code D12}/{@code icon} 等）</li>
 *   <li>{@code ProcessInfo}（2/3 段通用进度条 {@code ALL_STEPS}/{@code CURRENT_STEP}/{@code PERCENT}
 *       /{@code BG_COLOR}/{@code F_COLOR}/{@code KEY_D12_IMAGE}/{@code KEY_D13_NODES}，
 *       以及公交地铁站点进度 {@code key_process_transit_*}）</li>
 *   <li>{@code F1_COLOR}/{@code F1_COLOR_START}/{@code F1_COLOR_END}（卡片背景渐变）</li>
 *   <li>旧协议扁平键 {@code B}/{@code B1}/{@code C1}/{@code C2}/{@code DEFAULT_C}</li>
 * </ul>
 */
final class FluidInjector {

    private static final String TAG = "OHealthFluidUnlock";

    /** {@code normalizeFluidBundle} 未指定时使用的默认文案 key。 */
    private static final String DEFAULT_C = "DEFAULT_C";

    /**
     * 自用标记：期望的 {@code KEY_NOTIFY_LEVEL}（0 = 正常/不震，1 = 重要/震）。
     * 外部注入通道会无条件把 {@code KEY_NOTIFY_LEVEL} 写成 1，由回包/转换 hook 按此键写回真实值。
     */
    static final String NOTIFY_LEVEL_KEY = "ohealth_notify_level";

    private FluidInjector() {
    }

    /**
     * 根据通知内容构造对应的原生流体云模板规格（同时返回状态指纹供震动判定）。
     */
    static FluidTemplateSpec buildSpec(String pkg, String title, String text) {
        return buildSpec(pkg, title, text, null);
    }

    static FluidTemplateSpec buildSpec(String pkg, String title, String text,
                                       StatusBarNotification sbn) {
        final byte[] icon = appIconPng(pkg);
        final HyperOsFocusParser.FocusData focus = sbn != null
                ? HyperOsFocusParser.parse(sbn, appContext()) : null;
        final byte[] notifIcon = (focus != null && focus.mainIconPng != null)
                ? focus.mainIconPng
                : (sbn != null ? extractNotificationIconPng(sbn) : null);
        return FluidTemplateRouter.route(pkg, title, text, icon, notifIcon, focus);
    }

    /**
     * 注入一张按 {@link FluidTemplateSpec} 拼装好的流体云卡片。
     */
    static boolean inject(ClassLoader cl, String pkg, String title, String text,
                          FluidTemplateSpec spec, int sbnId, int notifyLevel) {
        try {
            final Bundle extras = buildExtras(pkg, title, text, spec, sbnId, notifyLevel);
            final Object[] resolved = OHealthCompat.resolveDoInject(cl);
            if (resolved == null) {
                Log.e(TAG, "[INJECT] ExternalFluidCloudInjector not found (6.9.40/6.11.10)");
                return false;
            }
            final Object injector = resolved[0];
            final Method doInject = (Method) resolved[1];
            doInject.invoke(injector, extras);

            Log.i(TAG, "[INJECT] doInject ok: pkg=" + pkg + ", scene=" + spec.sceneName
                    + ", type=" + spec.keyTypes + ", id=" + sbnId);
            return true;
        } catch (Throwable t) {
            Log.e(TAG, "[INJECT] failed: pkg=" + pkg, t);
            return false;
        }
    }

    /** 兼容旧调用签名（内部自动走 {@link FluidTemplateRouter}）。 */
    static boolean inject(ClassLoader cl, String pkg, String title, String text, int smallIconRes,
                          int sbnId, int notifyLevel) {
        return inject(cl, pkg, title, text, buildSpec(pkg, title, text), sbnId, notifyLevel);
    }

    /**
     * 让手表撤掉一张卡片（对应 {@code doRemove(Bundle)} / 6.11.10 {@code external.a.b(Bundle)}）。
     */
    static boolean remove(ClassLoader cl, String pkg, int sbnId) {
        try {
            final Object[] resolved = OHealthCompat.resolveDoRemove(cl);
            if (resolved == null) {
                Log.e(TAG, "[INJECT] doRemove not found");
                return false;
            }
            final Bundle extras = new Bundle();
            extras.putString("sbn_package", pkg);
            extras.putInt("sbn_id", sbnId);
            ((Method) resolved[1]).invoke(resolved[0], extras);

            Log.i(TAG, "[INJECT] doRemove ok: pkg=" + pkg + ", id=" + sbnId);
            return true;
        } catch (Throwable t) {
            Log.e(TAG, "[INJECT] remove failed: pkg=" + pkg + ", id=" + sbnId, t);
            return false;
        }
    }

    private static Bundle buildExtras(String pkg, String title, String text,
                                      FluidTemplateSpec spec, int sbnId, int notifyLevel) {
        final Bundle fluidData = new Bundle();

        // 1) 模板类型 KEY_TYPES
        fluidData.putString("KEY_TYPES", spec.keyTypes);

        // 2) 文本槽位 fluid_texts（支持 spans 富文本标签）
        final ArrayList<Bundle> textItems = new ArrayList<>(spec.texts.size() + 1);
        for (FluidTemplateSpec.TextItem item : spec.texts) {
            textItems.add(textItem(item));
        }
        if (textItems.isEmpty()) {
            textItems.add(simpleTextItem("B1", title == null || title.isEmpty() ? pkg : title, -1));
        }
        fluidData.putParcelableArrayList("fluid_texts", textItems);

        // 3) 图片槽位 fluid_images（含 D12 进度图标；详细弧形视窗 A 不再自动回填应用 logo，
        //    仅由场景按需显式指定（如导航转向箭头），收起后的简略视窗继续通过 A1 展示应用 logo）
        final ArrayList<Bundle> imageItems = new ArrayList<>(spec.images.size() + 1);
        for (FluidTemplateSpec.ImageItem img : spec.images) {
            final String md5 = (img.bytes != null && img.bytes.length > 0)
                    ? OHealthCompat.md5Hex(img.bytes) : null;
            imageItems.add(imageItem(img.level, img.bytes, img.square, md5));
        }
        if (spec.process != null && spec.process.d12Bytes != null && spec.process.d12Bytes.length > 0) {
            final String d12Md5 = OHealthCompat.md5Hex(spec.process.d12Bytes);
            imageItems.add(imageItem("D12", spec.process.d12Bytes, false, d12Md5));
            fluidData.putString("KEY_D12_IMAGE", d12Md5);
        }
        if (!imageItems.isEmpty()) {
            fluidData.putParcelableArrayList("fluid_images", imageItems);
        }

        // 4) 卡片背景渐变色 F1_COLOR / F1_COLOR_START / F1_COLOR_END
        if (spec.bgColor != 0) {
            fluidData.putInt("F1_COLOR", spec.bgColor);
        }
        if (spec.bgColorStart != 0 && spec.bgColorEnd != 0) {
            fluidData.putInt("F1_COLOR_START", spec.bgColorStart);
            fluidData.putInt("F1_COLOR_END", spec.bgColorEnd);
        }

        // 5) 2/3 段通用进度条（外卖 / 快递 / 打车 / 骑行）
        //    注意：ConverterWorker (jg0.f) 对 BG_COLOR / F_COLOR 调用 Integer.parseInt(String)，
        //    必须写十进制 ARGB 整数字符串（如 "-12032"），写 "#RRGGBB" 会抛 NumberFormatException 导致进度条丢失！
        if (spec.process != null) {
            final FluidTemplateSpec.ProcessSpec p = spec.process;
            fluidData.putString("ALL_STEPS", String.valueOf(p.allSteps));
            fluidData.putString("CURRENT_STEP", String.valueOf(p.currentStep));
            fluidData.putString("PERCENT", String.valueOf(p.percent));
            fluidData.putString("BG_COLOR", String.valueOf(p.bgColorInt));
            fluidData.putString("F_COLOR", String.valueOf(p.foreColorInt));
            if (p.d13Nodes != null && p.d13Nodes.length > 0) {
                fluidData.putStringArray("KEY_D13_NODES", p.d13Nodes);
            }
        }

        // 6) 公交 / 地铁多站进度条
        if (spec.transitProcess != null) {
            final FluidTemplateSpec.TransitProcessSpec tp = spec.transitProcess;
            fluidData.putStringArray("key_process_transit_node_names", tp.nodeNames);
            fluidData.putIntArray("key_process_transit_node_colors", tp.nodeColors);
            fluidData.putBooleanArray("key_process_transit_node_transfer", tp.nodeTransfers);
            fluidData.putIntArray("key_process_transit_node_types", tp.nodeTypes);
            fluidData.putInt("key_process_transit_cur_index", tp.curIndex);
            fluidData.putBoolean("key_process_transit_is_current", tp.isCurrent);
            fluidData.putBoolean("key_process_transit_is_transfer_line", tp.isTransferLine);
        }

        // 7) 震动档位 & 展开页保活标记：
        //    手表端 La8/f#invoke 实测：
        //    - notifyLevel (Lb6/c->d)：决定是否主动弹卡并震动（0=静默刷新，1=弹卡+震动）；
        //    - forceShow (Lb6/c->p = KEY_NOTIFY_FORCE_SHOW)：在 notifyLevel==0 静默刷新时，
        //      若 forceShow==false，手表会直接调用 Le6/m#n() (removeFluidView) 把当前展开的完整流体云退回桌面；
        //      只有 forceShow==true 才会跳过 removeFluidView 并走 Le6/m#s() 原地刷新内容（且不震动不弹卡）。
        fluidData.putInt(NOTIFY_LEVEL_KEY, notifyLevel);
        fluidData.putBoolean("KEY_NOTIFY_FORCE_SHOW", true);

        // 8) 旧协议扁平键 + DEFAULT_C 兜底
        final String titleSafe = title == null ? "" : title;
        final String textSafe = text == null ? "" : text;
        final String defC = !spec.defaultC.isEmpty() ? spec.defaultC
                : (!titleSafe.isEmpty() ? titleSafe : pkg);
        fluidData.putString(DEFAULT_C, defC);
        if (!spec.legacyB1.isEmpty()) {
            fluidData.putString("B1", spec.legacyB1);
        } else if (!titleSafe.isEmpty()) {
            fluidData.putString("B1", titleSafe);
        }
        if (!spec.legacyC1.isEmpty()) {
            fluidData.putString("C1", spec.legacyC1);
        } else if (!textSafe.isEmpty()) {
            fluidData.putString("C1", textSafe);
        }
        if (!spec.legacyC2.isEmpty()) {
            fluidData.putString("C2", spec.legacyC2);
        }
        if (!spec.indicatorText.isEmpty()) {
            fluidData.putString("B", spec.indicatorText);
        }
        if (!spec.indicatorRightText.isEmpty()) {
            fluidData.putString("B0", spec.indicatorRightText);
            if (spec.indicatorRightColor != 0) {
                fluidData.putInt("B0_COLOR", spec.indicatorRightColor);
            }
        }
        if (spec.countDownTargetMs > 0L) {
            fluidData.putLong("KEY_COUNT_TIME", spec.countDownTargetMs);
            fluidData.putBoolean("KEY_COUNT_TIME_START", spec.countDownStart);
        }

        final Bundle extras = new Bundle();
        extras.putString("sbn_package", pkg);
        extras.putString("sbn_title", titleSafe);
        extras.putString("sbn_text", textSafe);
        extras.putInt("sbn_id", sbnId);
        extras.putBundle("fluid_data", fluidData);

        Log.i(TAG, "[INJECT] extras: pkg=" + pkg + ", scene=" + spec.sceneName
                + ", type=" + spec.keyTypes
                + ", texts=" + textItems.size() + ", images=" + imageItems.size()
                + ", indicator=" + spec.indicatorText
                + ", process=" + (spec.process != null
                ? (spec.process.allSteps + "step@" + spec.process.currentStep + "/" + spec.process.percent + "%")
                : (spec.transitProcess != null ? "transit(" + spec.transitProcess.nodeNames.length + ")" : "none"))
                + ", notifyLevel=" + notifyLevel);
        return extras;
    }

    private static Bundle textItem(FluidTemplateSpec.TextItem item) {
        final Bundle b = simpleTextItem(item.level, item.text, item.color);
        b.putInt("bg_color", item.bgColor);
        if (item.spans != null && !item.spans.isEmpty()) {
            final ArrayList<Bundle> spanBundles = new ArrayList<>(item.spans.size());
            for (FluidTemplateSpec.SpanItem sp : item.spans) {
                final Bundle sb = new Bundle();
                sb.putString("text", sp.text);
                sb.putInt("color", sp.color);
                sb.putInt("bg_color", sp.bgColor);
                spanBundles.add(sb);
            }
            b.putParcelableArrayList("spans", spanBundles);
        }
        return b;
    }

    private static Bundle simpleTextItem(String level, String content, int color) {
        final Bundle item = new Bundle();
        item.putString("level", level);
        item.putString("text", content == null ? "" : content);
        item.putInt("color", color);
        item.putInt("bg_color", 0);
        return item;
    }

    private static Bundle imageItem(String level, byte[] bytes, boolean square, String md5) {
        final Bundle item = new Bundle();
        item.putString("level", level);
        item.putByteArray("bytes", bytes);
        item.putBoolean("square", square);
        if (md5 != null && !md5.isEmpty()) {
            item.putString("md5", md5);
        }
        return item;
    }

    /** 取数据源 App 的图标，压成 PNG。 */
    static byte[] appIconPng(String pkg) {
        try {
            final Context ctx = appContext();
            if (ctx == null) {
                return null;
            }
            final Drawable d = ctx.getPackageManager().getApplicationIcon(pkg);
            final Bitmap bmp;
            if (d instanceof BitmapDrawable) {
                bmp = ((BitmapDrawable) d).getBitmap();
            } else {
                final int w = Math.max(1, d.getIntrinsicWidth());
                final int h = Math.max(1, d.getIntrinsicHeight());
                bmp = Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888);
                final Canvas canvas = new Canvas(bmp);
                d.setBounds(0, 0, w, h);
                d.draw(canvas);
            }
            final ByteArrayOutputStream out = new ByteArrayOutputStream();
            bmp.compress(Bitmap.CompressFormat.PNG, 100, out);
            return out.toByteArray();
        } catch (Throwable t) {
            Log.w(TAG, "[INJECT] icon failed for " + pkg + ": " + t.getClass().getSimpleName());
            return null;
        }
    }

    static Context appContext() {
        try {
            final Class<?> at = Class.forName("android.app.ActivityThread");
            final Object thread = at.getMethod("currentActivityThread").invoke(null);
            final Object app = thread == null ? null : at.getMethod("getApplication").invoke(thread);
            return app instanceof Context ? (Context) app : null;
        } catch (Throwable t) {
            return null;
        }
    }

    // ------------------------------------------------------------------
    // 通知 → 卡片字段的提取
    // ------------------------------------------------------------------

    static String[] extractText(StatusBarNotification sbn) {
        if (sbn == null || sbn.getNotification() == null) {
            return new String[]{"", ""};
        }
        final Notification n = sbn.getNotification();
        final Bundle extras = n.extras;

        // 0) 最高优先级：小米 HyperOS 焦点通知（miui.focus.param + miui.focus.rv）
        //    包含精确的实时转向文案、剩余距离/时间、车次/站点/时间/检票口、车牌、取餐码。
        final HyperOsFocusParser.FocusData focus = HyperOsFocusParser.parse(sbn, appContext());
        if (focus != null && focus.hasText()) {
            final String fTitle = !focus.title.isEmpty() ? focus.title
                    : (!focus.highlightTitle.isEmpty() ? focus.highlightTitle
                    : (!focus.rvTexts.isEmpty() ? focus.rvTexts.get(0) : ""));
            final StringBuilder fBody = new StringBuilder();
            appendUnique(fBody, focus.content);
            appendUnique(fBody, focus.subContent);
            if (!focus.highlightTitle.isEmpty() && !focus.highlightTitle.equals(fTitle)) {
                appendUnique(fBody, focus.highlightTitle);
            }
            appendUnique(fBody, focus.highlightContent);
            for (String t : focus.rvTexts) {
                if (!t.equals(fTitle)) {
                    appendUnique(fBody, t);
                }
            }
            return new String[]{fTitle, fBody.toString()};
        }

        // 1) 其次尝试从自定义 RemoteViews（bigContentView / contentView）提取真实 UI 文案：
        //    百度地图、高德地图、美团、滴滴等实时通知常把转向/距离/剩余时间画在 RemoteViews 里，
        //    而 EXTRA_TITLE/EXTRA_TEXT 里只有占位词（如 "正在骑行导航" / "百度地图 正在骑行导航"）。
        final List<String> rvTexts = extractRemoteViewsTexts(sbn);
        if (!rvTexts.isEmpty()) {
            final String rvTitle = rvTexts.get(0);
            final StringBuilder rvBody = new StringBuilder();
            for (int i = 1; i < rvTexts.size(); i++) {
                appendUnique(rvBody, rvTexts.get(i));
            }
            Log.i(TAG, "[BRIDGE] rvTexts=" + rvTexts);
            return new String[]{rvTitle, rvBody.toString()};
        }

        // 2) 回退到标准 Notification.extras
        String title = "";
        final StringBuilder joined = new StringBuilder();

        if (extras != null) {
            title = str(extras.getCharSequence(Notification.EXTRA_TITLE)).trim();
            if (title.isEmpty()) {
                title = str(extras.getCharSequence(Notification.EXTRA_TITLE_BIG)).trim();
            }
            appendUnique(joined, extras.getCharSequence(Notification.EXTRA_TEXT));
            appendUnique(joined, extras.getCharSequence(Notification.EXTRA_BIG_TEXT));
            appendUnique(joined, extras.getCharSequence(Notification.EXTRA_SUB_TEXT));
            appendUnique(joined, extras.getCharSequence(Notification.EXTRA_INFO_TEXT));
            appendUnique(joined, extras.getCharSequence(Notification.EXTRA_SUMMARY_TEXT));
        }
        appendUnique(joined, n.tickerText);

        // 避免正文和标题完全重复（如 "正在骑行导航" / "百度地图 正在骑行导航"）
        String body = joined.toString().trim();
        if (!title.isEmpty() && body.equals(title)) {
            body = "";
        }
        return new String[]{title, body};
    }

    /**
     * 安全展开通知的 {@code bigContentView} / {@code contentView}，
     * 递归收集所有可见 {@link TextView} 的非空文本。
     */
    /**
     * 从 HyperOS 焦点通知的自定义 RemoteViews（{@code miui.focus.rv} / {@code miui.focus.rv.island.expand} 等）
     * 补齐文案、真实 {@link ProgressBar} 进度百分比与主图。
     */
    static void enrichFromFocusRemoteViews(StatusBarNotification sbn, HyperOsFocusParser.FocusData data) {
        try {
            final Bundle extras = sbn.getNotification() != null ? sbn.getNotification().extras : null;
            final Context base = appContext();
            if (extras == null || base == null) {
                return;
            }
            RemoteViews rv = null;
            for (String key : HyperOsFocusParser.FOCUS_RV_KEYS) {
                final Object p = extras.getParcelable(key);
                if (p instanceof RemoteViews) {
                    rv = (RemoteViews) p;
                    break;
                }
            }
            if (rv == null) {
                return;
            }
            final Context pkgCtx = base.createPackageContext(
                    sbn.getPackageName(), Context.CONTEXT_IGNORE_SECURITY);
            final View root = rv.apply(pkgCtx, new FrameLayout(pkgCtx));

            final List<String> texts = new ArrayList<>();
            collectTexts(root, texts);
            if (!texts.isEmpty()) {
                data.rvTexts.addAll(texts);
                if (data.title.isEmpty()) {
                    data.title = texts.get(0);
                }
                if (data.content.isEmpty() && texts.size() > 1) {
                    data.content = texts.get(1);
                }
                if (data.subContent.isEmpty() && texts.size() > 2) {
                    final StringBuilder sb = new StringBuilder();
                    for (int i = 2; i < texts.size(); i++) {
                        appendUnique(sb, texts.get(i));
                    }
                    data.subContent = sb.toString();
                }
            }
            if (!data.hasProgress()) {
                final int pct = findProgressPercent(root);
                if (pct >= 0) {
                    data.progress = pct;
                }
            }
            if (data.mainIconPng == null) {
                final Bitmap bmp = findBestImageBitmap(root);
                if (bmp != null) {
                    data.mainIconPng = bitmapToPng(bmp);
                }
            }
        } catch (Throwable t) {
            Log.d(TAG, "[FOCUS] focus RV enrich skipped: " + t.getClass().getSimpleName());
        }
    }

    private static int findProgressPercent(View v) {
        if (v == null || v.getVisibility() != View.VISIBLE) {
            return -1;
        }
        if (v instanceof ProgressBar) {
            final ProgressBar pb = (ProgressBar) v;
            if (!pb.isIndeterminate() && pb.getMax() > 0) {
                final int pct = (int) Math.round(pb.getProgress() * 100.0 / pb.getMax());
                return Math.max(0, Math.min(100, pct));
            }
            return -1;
        }
        if (v instanceof ViewGroup) {
            final ViewGroup vg = (ViewGroup) v;
            for (int i = 0; i < vg.getChildCount(); i++) {
                final int pct = findProgressPercent(vg.getChildAt(i));
                if (pct >= 0) {
                    return pct;
                }
            }
        }
        return -1;
    }

    private static List<String> extractRemoteViewsTexts(StatusBarNotification sbn) {
        final List<String> out = new ArrayList<>();
        try {
            final Notification n = sbn.getNotification();
            final RemoteViews rv = n.bigContentView != null ? n.bigContentView : n.contentView;
            if (rv == null) {
                return out;
            }
            final Context base = appContext();
            if (base == null) {
                return out;
            }
            final Context pkgCtx = base.createPackageContext(
                    sbn.getPackageName(), Context.CONTEXT_IGNORE_SECURITY);
            final View root = rv.apply(pkgCtx, new FrameLayout(pkgCtx));
            collectTexts(root, out);
        } catch (Throwable t) {
            Log.d(TAG, "[BRIDGE] RemoteViews text extract skipped: " + t.getClass().getSimpleName());
        }
        return out;
    }

    private static void collectTexts(View v, List<String> out) {
        if (v == null || v.getVisibility() != View.VISIBLE) {
            return;
        }
        if (v instanceof TextView) {
            final CharSequence cs = ((TextView) v).getText();
            final String s = cs == null ? "" : cs.toString().trim();
            if (!s.isEmpty() && !out.contains(s)) {
                out.add(s);
            }
            return;
        }
        if (v instanceof ViewGroup) {
            final ViewGroup vg = (ViewGroup) v;
            for (int i = 0; i < vg.getChildCount(); i++) {
                collectTexts(vg.getChildAt(i), out);
            }
        }
    }

    /**
     * 提取通知自带的大图 / RemoteViews 里的主图标（如百度地图/高德地图原生的转向箭头图）。
     */
    private static byte[] extractNotificationIconPng(StatusBarNotification sbn) {
        try {
            final Notification n = sbn.getNotification();
            final Context base = appContext();
            if (n == null || base == null) {
                return null;
            }
            // 1) 优先从 RemoteViews 中提取第一个较大可见 ImageView 的位图（导航通知的原生转向箭头）
            final RemoteViews rv = n.bigContentView != null ? n.bigContentView : n.contentView;
            if (rv != null) {
                try {
                    final Context pkgCtx = base.createPackageContext(
                            sbn.getPackageName(), Context.CONTEXT_IGNORE_SECURITY);
                    final View root = rv.apply(pkgCtx, new FrameLayout(pkgCtx));
                    final Bitmap rvBmp = findBestImageBitmap(root);
                    if (rvBmp != null) {
                        return bitmapToPng(rvBmp);
                    }
                } catch (Throwable ignored) {
                    // 回退到 largeIcon
                }
            }
            // 2) 回退到 Notification.getLargeIcon()
            final Icon large = n.getLargeIcon();
            if (large != null) {
                final Drawable d = large.loadDrawable(base);
                if (d != null) {
                    return drawableToPng(d);
                }
            }
        } catch (Throwable ignored) {
            // 失败时交由模板路由器用自绘箭头或 App 图标兜底
        }
        return null;
    }

    private static Bitmap findBestImageBitmap(View v) {
        if (v == null || v.getVisibility() != View.VISIBLE) {
            return null;
        }
        if (v instanceof ImageView) {
            final Drawable d = ((ImageView) v).getDrawable();
            if (d instanceof BitmapDrawable) {
                final Bitmap b = ((BitmapDrawable) d).getBitmap();
                if (b != null && !b.isRecycled() && b.getWidth() >= 32 && b.getHeight() >= 32) {
                    return b;
                }
            }
            return null;
        }
        if (v instanceof ViewGroup) {
            final ViewGroup vg = (ViewGroup) v;
            for (int i = 0; i < vg.getChildCount(); i++) {
                final Bitmap b = findBestImageBitmap(vg.getChildAt(i));
                if (b != null) {
                    return b;
                }
            }
        }
        return null;
    }

    private static byte[] bitmapToPng(Bitmap bmp) {
        final ByteArrayOutputStream out = new ByteArrayOutputStream();
        bmp.compress(Bitmap.CompressFormat.PNG, 100, out);
        return out.toByteArray();
    }

    private static byte[] drawableToPng(Drawable d) {
        final Bitmap bmp;
        if (d instanceof BitmapDrawable) {
            bmp = ((BitmapDrawable) d).getBitmap();
        } else {
            final int w = Math.max(1, d.getIntrinsicWidth());
            final int h = Math.max(1, d.getIntrinsicHeight());
            bmp = Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888);
            final Canvas canvas = new Canvas(bmp);
            d.setBounds(0, 0, w, h);
            d.draw(canvas);
        }
        return bitmapToPng(bmp);
    }

    static String describeRawExtras(StatusBarNotification sbn) {
        if (sbn == null || sbn.getNotification() == null) {
            return "";
        }
        final Bundle extras = sbn.getNotification().extras;
        if (extras == null) {
            return "";
        }
        final StringBuilder sb = new StringBuilder();
        int n = 0;
        for (String key : extras.keySet()) {
            if (key == null || key.startsWith("android.") || key.startsWith("com.android.")) {
                continue;
            }
            final Object v = extras.get(key);
            if (!(v instanceof CharSequence) && !(v instanceof String[])) {
                continue;
            }
            if (n++ >= 12) {
                sb.append(" ...");
                break;
            }
            if (sb.length() > 0) {
                sb.append(", ");
            }
            String value = v instanceof String[] ? String.join("/", (String[]) v) : str(v);
            if (value.length() > 60) {
                value = value.substring(0, 60) + "…";
            }
            sb.append(key).append('=').append(value);
        }
        return sb.toString();
    }

    private static void appendUnique(StringBuilder sb, CharSequence cs) {
        final String value = str(cs).trim();
        if (value.isEmpty() || sb.indexOf(value) >= 0) {
            return;
        }
        if (sb.length() > 0) {
            sb.append("  ");
        }
        sb.append(value);
    }

    /**
     * 判断某个包名能否被流体云接受：命中 OPPO 健康内置白名单（兼容 6.9.40 与 6.11.10）。
     */
    static boolean isWhitelisted(ClassLoader cl, String pkg) {
        if (pkg == null || pkg.isEmpty()) {
            return false;
        }
        return OHealthCompat.getSupportApp(cl, pkg) != null;
    }

    private static String str(Object o) {
        return o == null ? "" : String.valueOf(o);
    }
}

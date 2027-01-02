import android.content.Context;
import android.graphics.Canvas;
import android.graphics.Color;
import android.graphics.Paint;
import android.graphics.RectF;
import android.os.SystemClock;
import android.view.Gravity;
import android.view.View;
import android.view.ViewGroup;
import android.view.WindowManager;
import android.widget.FrameLayout;
import android.widget.LinearLayout;
import android.widget.RelativeLayout;

import java.io.File;
import java.io.FileInputStream;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Comparator;
import java.util.List;

/**
 * Собственный индикатор мобильной сети в правом верхнем углу штатной полосы ГУ.
 * Читает tmpfs-файл /data/local/tmp/evodeck/modem.state (его пишет evo-modem.sh) и рисует
 * уровень сигнала + тип сети. Не зависит от TBOX и штатной сотовой иконки.
 */
final class EvoModemBar {
    private static final String STATE_FILE = "/data/local/tmp/evodeck/modem.state";
    private static final long READ_INTERVAL_MS = 800L;

    private static View indicator;
    private static String lastRaw = null;
    private static long lastMod = -1L;
    private static long lastReadAt = -10000L;
    private static long lastAttachAt = 0L;
    private static long lastSlotAt = 0L;
    private static float slotCenterX = -1f;
    private static int lastLog = 0;

    private static boolean enabled = false;
    private static boolean present = false;
    private static boolean noService = true;
    private static int bars = 0;
    private static String netType = "";

    static void apply() {
        try {
            long now = SystemClock.elapsedRealtime();
            if (now - lastReadAt >= READ_INTERVAL_MS) {
                lastReadAt = now;
                String raw = readFile();
                if (raw != null && !raw.equals(lastRaw)) {
                    lastRaw = raw;
                    parse(raw);
                    if (indicator != null) indicator.invalidate();
                }
            }
            if (!enabled) {
                if (indicator != null && !indicator.isAttachedToWindow()) clearIndicator();
                hide();
                return;
            }
            attachIfNeeded();
            if (indicator != null) {
                indicator.setVisibility(View.VISIBLE);
                indicator.invalidate();
            }
        } catch (Throwable t) {
            log("modem bar: " + t);
        }
    }

    private static String readFile() {
        File f = new File(STATE_FILE);
        if (!f.isFile()) {
            lastMod = -1L;
            return "";
        }
        long mod = f.lastModified();
        if (lastRaw != null && mod != 0L && mod == lastMod) return lastRaw;
        FileInputStream in = null;
        try {
            in = new FileInputStream(f);
            byte[] buf = new byte[4096];
            int n = 0;
            int r;
            while (n < buf.length && (r = in.read(buf, n, buf.length - n)) > 0) n += r;
            lastMod = mod;
            return new String(buf, 0, n, "UTF-8");
        } catch (Throwable t) {
            return lastRaw == null ? "" : lastRaw;
        } finally {
            if (in != null) try { in.close(); } catch (Throwable ignored) { }
        }
    }

    private static void parse(String raw) {
        boolean e = false, p = false, reg = false, sim = true;
        int b = 0;
        String nt = "";
        for (String line : raw.split("\n")) {
            String s = line.trim();
            int at = s.indexOf('=');
            if (at <= 0) continue;
            String k = s.substring(0, at).trim().toLowerCase();
            String v = s.substring(at + 1).trim();
            if (k.equals("enabled")) e = truth(v);
            else if (k.equals("present")) p = truth(v);
            else if (k.equals("registered")) reg = truth(v);
            else if (k.equals("sim")) sim = truth(v);
            else if (k.equals("bars")) {
                try { b = Math.max(0, Math.min(5, Integer.parseInt(v))); } catch (Throwable ignored) { b = 0; }
            } else if (k.equals("nettype")) nt = normalize(v);
        }
        enabled = e;
        present = p;
        bars = b;
        netType = nt;
        noService = !sim || !reg;
    }

    private static boolean truth(String v) {
        return v.equals("1") || v.equalsIgnoreCase("true") || v.equalsIgnoreCase("on") || v.equalsIgnoreCase("yes");
    }

    private static String normalize(String v) {
        String s = v == null ? "" : v.trim().toUpperCase();
        if (s.contains("LTE") || s.contains("4G") || s.contains("E-UTRAN")) return "LTE";
        if (s.contains("5G") || s.contains("NR")) return "5G";
        if (s.contains("3G") || s.contains("UMTS") || s.contains("HSPA") || s.contains("UTRAN")) return "3G";
        if (s.contains("2G") || s.contains("GSM") || s.contains("GPRS") || s.contains("EDGE") || s.contains("GERAN")) return "2G";
        return "";
    }

    private static void hide() {
        if (indicator != null && indicator.getVisibility() != View.GONE) {
            indicator.setVisibility(View.GONE);
        }
    }

    private static void clearIndicator() {
        if (indicator != null) {
            if (indicator.getParent() instanceof ViewGroup) {
                try { ((ViewGroup) indicator.getParent()).removeView(indicator); } catch (Throwable ignored) { }
            }
            indicator = null;
        }
    }

    private static void attachIfNeeded() {
        if (indicator != null && !indicator.isAttachedToWindow()) {
            clearIndicator();
        }
        if (indicator != null && indicator.getParent() != null) {
            updatePosition();
            return;
        }
        long now = SystemClock.elapsedRealtime();
        if (now - lastAttachAt < 1000L) return;
        lastAttachAt = now;
        try {
            List<Object> windows = EvoBarDimParams.views();
            if (windows == null) return;
            ViewGroup root = null;
            for (Object o : windows) {
                if (!(o instanceof View)) continue;
                View v = (View) o;
                ViewGroup.LayoutParams lp = v.getLayoutParams();
                if (lp instanceof WindowManager.LayoutParams) {
                    CharSequence t = ((WindowManager.LayoutParams) lp).getTitle();
                    if (t != null && t.toString().contains("TopCarSystemBar")) {
                        if (v instanceof ViewGroup) root = (ViewGroup) v;
                        else if (v.getParent() instanceof ViewGroup) root = (ViewGroup) v.getParent();
                        if (root != null) break;
                    }
                }
            }
            if (root == null) return;
            Context ctx = root.getContext();
            float d = ctx.getResources().getDisplayMetrics().density;
            int w = Math.round(62f * d);
            int h = Math.round(34f * d);
            if (indicator == null) {
                indicator = new SignalView(ctx);
                indicator.setClickable(false);
                indicator.setFocusable(false);
                indicator.setImportantForAccessibility(View.IMPORTANT_FOR_ACCESSIBILITY_NO);
            }
            if (indicator.getParent() instanceof ViewGroup) {
                ((ViewGroup) indicator.getParent()).removeView(indicator);
            }
            ViewGroup.LayoutParams lp;
            if (root instanceof FrameLayout) lp = new FrameLayout.LayoutParams(w, h);
            else if (root instanceof LinearLayout) lp = new LinearLayout.LayoutParams(w, h);
            else if (root instanceof RelativeLayout) lp = new RelativeLayout.LayoutParams(w, h);
            else lp = new ViewGroup.LayoutParams(w, h);
            root.addView(indicator, lp);
            indicator.setVisibility(View.VISIBLE);
            updatePosition();
            if (lastLog++ < 5) log("modem bar attached to " + root.getClass().getName() + " w=" + root.getWidth());
        } catch (Throwable t) {
            log("modem bar attach: " + t);
        }
    }

    private static void updatePosition() {
        if (indicator == null || !(indicator.getParent() instanceof View)) return;
        View parent = (View) indicator.getParent();
        int pw = parent.getWidth();
        int ph = parent.getHeight();
        if (pw <= 0 || ph <= 0) return;
        float d = indicator.getResources().getDisplayMetrics().density;
        long now = SystemClock.elapsedRealtime();
        if (slotCenterX < 0f || now - lastSlotAt >= 2000L) {
            lastSlotAt = now;
            float c = findSlotCenter(parent);
            if (c > 0f) slotCenterX = c;
        }
        float center = slotCenterX > 0f ? slotCenterX : pw * 0.695f;
        int iw = indicator.getWidth();
        int ih = indicator.getHeight();
        if (iw <= 0) iw = Math.round(62f * d);
        if (ih <= 0) ih = Math.round(34f * d);
        float x = center - iw / 2f;
        indicator.setX(Math.max(0f, Math.min(pw - iw, x)));
        indicator.setY(Math.max(0f, (ph - ih) / 2f));
    }

    private static final class Box {
        int left, right;
        Box(int l, int r) { left = l; right = r; }
    }

    private static void collectLeaves(View v, View root, int[] rootLoc, List<Box> out) {
        if (v == null || v == indicator || v.getVisibility() != View.VISIBLE) return;
        if (v instanceof ViewGroup) {
            ViewGroup g = (ViewGroup) v;
            for (int i = 0; i < g.getChildCount(); i++) collectLeaves(g.getChildAt(i), root, rootLoc, out);
            return;
        }
        int w = v.getWidth(), h = v.getHeight();
        if (w <= 0 || h <= 0) return;
        float d = v.getResources().getDisplayMetrics().density;
        if (w < 5f * d || w > 80f * d || h < 5f * d || h > 60f * d) return;
        int[] loc = new int[2];
        v.getLocationOnScreen(loc);
        int l = loc[0] - rootLoc[0];
        int t = loc[1] - rootLoc[1];
        if (l < root.getWidth() * 0.55f || t > root.getHeight()) return;
        if (v.getAlpha() < 0.2f) return;
        out.add(new Box(l, l + w));
    }

    private static float findSlotCenter(View root) {
        try {
            int rw = root.getWidth();
            if (rw <= 0) return -1f;
            float d = root.getResources().getDisplayMetrics().density;
            int[] rootLoc = new int[2];
            root.getLocationOnScreen(rootLoc);
            List<Box> boxes = new ArrayList<Box>();
            collectLeaves(root, root, rootLoc, boxes);
            if (boxes.size() < 2) return -1f;
            Collections.sort(boxes, new Comparator<Box>() {
                @Override public int compare(Box a, Box b) { return Integer.compare(a.left, b.left); }
            });
            List<Float> centers = new ArrayList<Float>();
            int cl = boxes.get(0).left, cr = boxes.get(0).right;
            for (int i = 1; i < boxes.size(); i++) {
                Box b = boxes.get(i);
                if (b.left <= cr + Math.round(25f * d)) {
                    if (b.right > cr) cr = b.right;
                } else {
                    centers.add((cl + cr) / 2f);
                    cl = b.left; cr = b.right;
                }
            }
            centers.add((cl + cr) / 2f);
            if (centers.size() < 2) return -1f;
            List<Float> gaps = new ArrayList<Float>();
            for (int i = 1; i < centers.size(); i++) {
                float gap = centers.get(i) - centers.get(i - 1);
                if (gap > 50f * d && gap < 160f * d) gaps.add(gap);
            }
            if (gaps.isEmpty()) return -1f;
            Collections.sort(gaps);
            float spacing = gaps.get(gaps.size() / 2);
            float center = centers.get(0) - spacing;
            if (lastLog++ < 8) log("modem slot center=" + Math.round(center) + " spacing=" + Math.round(spacing)
                    + " icons=" + centers.size());
            return center;
        } catch (Throwable t) {
            log("modem slot: " + t);
            return -1f;
        }
    }

    private static void log(String s) {
        try { EvoBarDimTask.nativeLog(s); } catch (Throwable ignored) { }
    }

    private static final class SignalView extends View {
        private final Paint paint = new Paint(Paint.ANTI_ALIAS_FLAG);
        private final Paint textPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
        private final RectF rect = new RectF();

        SignalView(Context ctx) {
            super(ctx);
            textPaint.setColor(Color.WHITE);
            textPaint.setTextSize(11f * ctx.getResources().getDisplayMetrics().scaledDensity);
            textPaint.setFakeBoldText(true);
            setBackgroundColor(Color.TRANSPARENT);
        }

        @Override
        protected void onDraw(Canvas canvas) {
            super.onDraw(canvas);
            if (!enabled) return;
            float d = getResources().getDisplayMetrics().density;
            int h = getHeight();
            int w = getWidth();
            float barW = 4.0f * d;
            float gap = 2.6f * d;
            float maxH = 19f * d;
            float baseY = (h + maxH) / 2f;
            int total = 4;
            float barsW = total * barW + (total - 1) * gap;
            boolean missing = !present || noService;
            boolean hasType = !missing && netType != null && !netType.isEmpty();
            float typeW = hasType ? textPaint.measureText(netType) + 4f * d : 0f;
            float blockW = typeW + barsW;
            float blockLeft = (w - blockW) / 2f;
            float left = blockLeft + typeW;
            float right = left + barsW;
            int lit = missing ? 0 : Math.max(0, Math.min(total, bars == 0 ? 0 : (int) Math.ceil(bars * total / 5.0)));
            for (int i = 0; i < total; i++) {
                float bh = maxH * (0.35f + 0.65f * i / (total - 1f));
                float x = left + i * (barW + gap);
                rect.set(x, baseY - bh, x + barW, baseY);
                float alpha = i < lit ? 1f : 0.28f;
                paint.setColor(Color.argb((int) (alpha * 255), 255, 255, 255));
                canvas.drawRoundRect(rect, barW * 0.4f, barW * 0.4f, paint);
            }
            if (missing) {
                paint.setColor(Color.WHITE);
                paint.setStrokeWidth(2f * d);
                paint.setStrokeCap(Paint.Cap.ROUND);
                paint.setStyle(Paint.Style.STROKE);
                canvas.drawLine(left - 2f * d, baseY - maxH * 0.9f, right + 2f * d, baseY - maxH * 0.05f, paint);
                paint.setStrokeCap(Paint.Cap.BUTT);
                paint.setStyle(Paint.Style.FILL);
                return;
            }
            if (hasType) {
                paint.setColor(Color.WHITE);
                Paint.FontMetrics fm = textPaint.getFontMetrics();
                float ty = (h - fm.ascent - fm.descent) / 2f;
                canvas.drawText(netType, blockLeft, ty, textPaint);
            }
        }
    }
}

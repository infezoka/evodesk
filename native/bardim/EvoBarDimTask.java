import android.graphics.ColorMatrix;
import android.graphics.ColorMatrixColorFilter;
import android.graphics.Paint;
import android.view.View;
import android.view.WindowManager;

import java.lang.reflect.Field;
import java.util.ArrayList;
import java.util.List;
import java.util.WeakHashMap;

/**
 * Задача для SystemUI: вызывается на main thread через Handler.post из EvoBarDimHook.c.
 * Все классы этого файла собираются в один dex (build-bardim.ps1) и загружаются хуком через
 * InMemoryDexClassLoader; native-методы хук регистрирует сам.
 */
public final class EvoBarDimTask implements Runnable {
    public static native void nativeRun();

    /** Нужная альфа полос; меньше нуля - затемнение выключено, альфу не трогать. */
    static native float nativeAlpha();

    /** Затемнение остальных окон SystemUI, 0..99 %. */
    static native int nativeTint();

    /** Строка в bardim-hook.log. */
    static native void nativeLog(String s);

    private static boolean installed;

    @Override
    public void run() {
        if (!installed) {
            installed = true;
            try {
                EvoBarDimParams.install();
            } catch (Throwable t) {
                // Без перехвата остаётся прежний путь: проверка окон раз в 3 с.
                nativeLog("params filter failed: " + t);
            }
        }
        nativeRun();
        try {
            EvoBarDimTint.applyAll();
        } catch (Throwable t) {
            nativeLog("tint failed: " + t);
        }
        try {
            EvoModemBar.apply();
        } catch (Throwable t) {
            nativeLog("modem bar failed: " + t);
        }
    }
}

/**
 * Список WindowManagerGlobal.mParams с проверкой альфы полос.
 *
 * CarNavigationBar при смене окон заново ставит полосе свои LayoutParams с alpha 1. Раньше хук
 * замечал это при следующем проходе (до 3 с) - полоса вспыхивала. И updateViewLayout, и addView
 * кладут параметры в этот список ДО того, как передать их ViewRootImpl, поэтому поправленная здесь
 * альфа попадает уже в первый кадр: и при обновлении, и у пересозданного окна.
 */
final class EvoBarDimParams extends ArrayList<Object> {
    private static final int LOG_FIRST = 20;
    private static Object global;
    private static Field viewsField;
    private static Object lock;
    private static int fixed;

    static boolean isBar(CharSequence title) {
        if (title == null) return false;
        String t = title.toString();
        return t.contains("BottomCarSystemBar") || t.contains("TopCarSystemBar");
    }

    static void install() throws Exception {
        Class<?> c = Class.forName("android.view.WindowManagerGlobal");
        global = c.getMethod("getInstance").invoke(null);
        Field f = c.getDeclaredField("mLock");
        f.setAccessible(true);
        lock = f.get(global);
        viewsField = c.getDeclaredField("mViews");
        viewsField.setAccessible(true);
        Field params = c.getDeclaredField("mParams");
        params.setAccessible(true);
        synchronized (lock) {
            Object old = params.get(global);
            // Другая реализация WindowManagerGlobal - не подменяем.
            if (old == null || old.getClass() != ArrayList.class) {
                EvoBarDimTask.nativeLog("params filter: skip, mParams=" + old);
                return;
            }
            EvoBarDimParams p = new EvoBarDimParams();
            for (Object o : (List<?>) old) p.addRaw(o);
            params.set(global, p);
            EvoBarDimTask.nativeLog("params filter: " + (params.get(global) == p ? "on" : "not set")
                    + " windows=" + p.size());
        }
    }

    /** Копия списка окон; null - перехват не поставлен. */
    static List<Object> views() throws Exception {
        if (viewsField == null) return null;
        synchronized (lock) {
            return new ArrayList<Object>((List<?>) viewsField.get(global));
        }
    }

    private void addRaw(Object o) {
        super.add(o);
    }

    @Override
    public boolean add(Object o) {
        fix(o);
        boolean r = super.add(o);
        // addView: окно уже в mViews под тем же номером, но ещё не показано.
        try {
            List<?> v = (List<?>) viewsField.get(global);
            int i = size() - 1;
            if (i < v.size()) EvoBarDimTint.apply((View) v.get(i), (WindowManager.LayoutParams) o);
        } catch (Throwable t) {
            EvoBarDimTask.nativeLog("tint new: " + t);
        }
        return r;
    }

    @Override
    public void add(int index, Object o) {
        fix(o);
        super.add(index, o);
    }

    /** Исключение отсюда уронило бы SystemUI. */
    private static void fix(Object o) {
        try {
            if (!(o instanceof WindowManager.LayoutParams)) return;
            WindowManager.LayoutParams lp = (WindowManager.LayoutParams) o;
            if (!isBar(lp.getTitle())) return;
            float want = EvoBarDimTask.nativeAlpha();
            if (want < 0f || Math.abs(lp.alpha - want) <= 0.001f) return;
            float was = lp.alpha;
            lp.alpha = want;
            fixed++;
            if (fixed <= LOG_FIRST || fixed % 50 == 0) {
                EvoBarDimTask.nativeLog("reset caught " + lp.getTitle() + " " + was + " -> " + want + " n=" + fixed);
            }
        } catch (Throwable t) {
            EvoBarDimTask.nativeLog("params fix: " + t);
        }
    }
}

/**
 * Остальные окна SystemUI выше TYPE_APPLICATION_OVERLAY (шторка и панели в SystemUIOverlayWindow,
 * громкость, системные диалоги). Прозрачность им не годится: сквозь панель проступило бы приложение.
 * Поэтому умножаем их собственный цвет через hardware layer. Касания не затрагиваются.
 */
final class EvoBarDimTint {
    private static final WeakHashMap<View, Integer> DONE = new WeakHashMap<View, Integer>();

    /** Слои WindowManagerPolicy (Android 11) выше overlay EvoDeck; типы ниже он затемняет сам. */
    static boolean above(int type) {
        switch (type) {
            case 2000: // STATUS_BAR
            case 2006: // SYSTEM_OVERLAY
            case 2009: // KEYGUARD_DIALOG
            case 2010: // SYSTEM_ERROR
            case 2017: // STATUS_BAR_SUB_PANEL
            case 2019: // NAVIGATION_BAR
            case 2020: // VOLUME_OVERLAY
            case 2024: // NAVIGATION_BAR_PANEL
            case 2040: // NOTIFICATION_SHADE
            case 2041: // STATUS_BAR_ADDITIONAL
                return true;
            default:
                return false;
        }
    }

    static boolean target(WindowManager.LayoutParams lp) {
        if (EvoBarDimParams.isBar(lp.getTitle()) || !above(lp.type)) return false;
        // Зона жеста невидима. Окну без ускорения hardware layer не поможет.
        if (String.valueOf(lp.getTitle()).contains("EdgeBackGesture")) return false;
        return (lp.flags & WindowManager.LayoutParams.FLAG_HARDWARE_ACCELERATED) != 0;
    }

    static void applyAll() throws Exception {
        List<Object> views = EvoBarDimParams.views();
        if (views == null) return;
        for (Object o : views) {
            View v = (View) o;
            if (v.getLayoutParams() instanceof WindowManager.LayoutParams) {
                apply(v, (WindowManager.LayoutParams) v.getLayoutParams());
            }
        }
    }

    static void apply(View v, WindowManager.LayoutParams lp) {
        // Чужое окно могло быть создано не на main thread - его View отсюда трогать нельзя.
        if (!target(lp) || android.os.Looper.myLooper() != android.os.Looper.getMainLooper()) return;
        int p = EvoBarDimTask.nativeTint();
        Integer was = DONE.get(v);
        if ((was == null ? 0 : was) == p) {
            if (p <= 0 || v.getLayerType() == View.LAYER_TYPE_HARDWARE) return;
            // SystemUI сбросил слой — накладываем заново.
            DONE.remove(v);
        }
        // Свой слой у корня окна - не наш, не перебиваем.
        if (was == null && v.getLayerType() != View.LAYER_TYPE_NONE) return;
        if (p <= 0) {
            v.setLayerType(View.LAYER_TYPE_NONE, null);
            DONE.remove(v);
        } else {
            float k = 1f - p / 100f;
            ColorMatrix m = new ColorMatrix();
            m.setScale(k, k, k, 1f);
            Paint paint = new Paint();
            paint.setColorFilter(new ColorMatrixColorFilter(m));
            v.setLayerType(View.LAYER_TYPE_HARDWARE, paint);
            DONE.put(v, p);
        }
        EvoBarDimTask.nativeLog("tint " + lp.getTitle() + " type=" + lp.type + " " + p + "%");
    }
}

package app.zen.extension.tv;

import android.content.Context;
import android.content.res.Configuration;
import android.graphics.Canvas;
import android.graphics.Paint;
import android.graphics.Rect;
import android.graphics.RectF;
import android.os.SystemClock;
import android.util.Log;
import android.view.Gravity;
import android.view.InputDevice;
import android.view.KeyEvent;
import android.view.MotionEvent;
import android.view.View;
import android.view.ViewGroup;
import android.view.ViewParent;
import android.view.accessibility.AccessibilityNodeInfo;
import android.view.accessibility.AccessibilityNodeProvider;
import android.widget.FrameLayout;
import android.widget.LinearLayout;

import java.lang.ref.WeakReference;
import java.lang.reflect.Method;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Comparator;
import java.util.List;
import java.util.Map;
import java.util.WeakHashMap;

/**
 * Выдвижная боковая панель вкладок для телевизора.
 *
 * <ul>
 *   <li>Нижняя панель «Дзена» (tab_bar_container, ряд вкладок в Compose) на телевизоре убирается за нижний
 *       край экрана отрицательным отступом: она по-прежнему размечена и работает, но не видна и не занимает
 *       место — содержимое растягивается на весь экран.</li>
 *   <li>По стрелке влево (с левого края экрана) поверх содержимого выдвигается эта панель. Она рисует
 *       настоящие вкладки приложения (иконки, подписи, выделение) друг под другом, а ОК превращает
 *       в касание по настоящей вкладке.</li>
 *   <li>Панель прячется сама: после выбора вкладки, по стрелке вправо или «Назад», когда фокус уходит
 *       и через несколько секунд без нажатий.</li>
 * </ul>
 *
 * Границы вкладок берутся из семантики Compose (кликабельные узлы панели). Если прочитать семантику
 * не удалось — панель делится на равные части.
 */
final class SideRail extends View {
    private static final int FALLBACK_TABS = 5;
    private static final int MAX_SCAN_ID = 20000;
    private static final long AUTO_HIDE_MS = 6000;

    /** Контейнер вкладок → панель. */
    private static final Map<View, SideRail> RAILS = new WeakHashMap<>();

    private final LinearLayout container;
    private final View bar;
    private final float density;
    private final List<Rect> tabs = new ArrayList<>();
    private final List<RectF> slots = new ArrayList<>();
    private final RectF settingsSlot = new RectF();
    private final Paint focusOuter = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint focusInner = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint background = new Paint();
    private final Paint shadow = new Paint();
    private final Paint text = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final int[] barLoc = new int[2];
    private final int[] selfLoc = new int[2];
    private int selected;
    private boolean scanned;
    private WeakReference<View> returnFocus = new WeakReference<>(null);

    private final Runnable autoHide = new Runnable() {
        @Override public void run() { close(true); }
    };
    private final Runnable refresh = new Runnable() {
        @Override public void run() {
            if (getVisibility() == VISIBLE) {
                invalidate();
                postDelayed(this, 400);
            }
        }
    };

    // ---------- установка ----------

    /**
     * Вызывается на каждый проход разметки окна: находит экран вкладок, прячет нижнюю панель и
     * держит наготове выдвижную панель.
     */
    static void sync(View decor) {
        if (TvMode.tabBarId == 0 || TvMode.tabNavContainerId == 0) return;
        View c = decor.findViewById(TvMode.tabNavContainerId);
        if (!(c instanceof LinearLayout)) return;
        LinearLayout container = (LinearLayout) c;
        View bar = container.findViewById(TvMode.tabBarId);
        if (bar == null || bar.getParent() != container) return;

        // Нижняя панель уходит за край: bottomMargin = -высота (размер и вкладки сохраняются).
        if (bar.getLayoutParams() instanceof LinearLayout.LayoutParams) {
            LinearLayout.LayoutParams lp = (LinearLayout.LayoutParams) bar.getLayoutParams();
            int h = bar.getHeight();
            if (h > 0 && lp.bottomMargin != -h) {
                lp.bottomMargin = -h;
                bar.setLayoutParams(lp);
            }
        }

        SideRail rail = RAILS.get(container);
        if (rail == null || !rail.isAttachedToWindow()) {
            ViewParent p = container.getParent();
            if (!(p instanceof FrameLayout)) return;
            rail = new SideRail(container.getContext(), container, bar);
            FrameLayout.LayoutParams lp = new FrameLayout.LayoutParams(
                    Math.round(112 * rail.density), ViewGroup.LayoutParams.MATCH_PARENT, Gravity.START | Gravity.TOP);
            ((FrameLayout) p).addView(rail, lp);
            RAILS.put(container, rail);
            Log.i(TvMode.TAG, "side rail ready");
        }
        if (rail.getVisibility() == VISIBLE && !rail.canOpen()) rail.close(false);
    }

    /** Панель для окна с корнем root (если в нём есть экран вкладок). */
    static SideRail forRoot(View root) {
        for (SideRail r : RAILS.values()) {
            if (r != null && r.isAttachedToWindow() && r.getRootView() == root) return r;
        }
        return null;
    }

    private SideRail(Context context, LinearLayout container, View bar) {
        super(context);
        this.container = container;
        this.bar = bar;
        density = getResources().getDisplayMetrics().density;
        setVisibility(GONE);
        setFocusable(true);
        setElevation(16 * density);

        focusOuter.setStyle(Paint.Style.STROKE);
        focusOuter.setStrokeWidth(3.5f * density);
        focusOuter.setColor(0xFF2F7BFF);
        focusInner.setStyle(Paint.Style.STROKE);
        focusInner.setStrokeWidth(1.5f * density);
        focusInner.setColor(0xFFFFFFFF);
        text.setTextAlign(Paint.Align.CENTER);
    }

    private boolean canOpen() {
        return container.isShown() && bar.getVisibility() == VISIBLE && bar.getWidth() > 0 && bar.getHeight() > 0;
    }

    // ---------- открыть / закрыть ----------

    /** Стрелка влево с края экрана. */
    boolean open(View focused) {
        try {
            if (!canOpen()) return false;
            returnFocus = new WeakReference<>(focused);
            scan();
            setVisibility(VISIBLE);
            bringToFront();
            requestFocus();
            removeCallbacks(refresh);
            post(refresh);
            restartAutoHide();
            invalidate();
            return true;
        } catch (Throwable t) {
            Log.e(TvMode.TAG, "rail open", t);
            return false;
        }
    }

    void close(boolean restoreFocus) {
        try {
            if (getVisibility() != VISIBLE) return;
            removeCallbacks(autoHide);
            removeCallbacks(refresh);
            boolean hadFocus = hasFocus();
            setVisibility(GONE);
            if (restoreFocus && hadFocus) {
                View back = returnFocus.get();
                if (back == null || !back.isAttachedToWindow() || !back.isShown() || !back.requestFocus()) {
                    container.requestFocus();
                }
            }
        } catch (Throwable t) {
            Log.e(TvMode.TAG, "rail close", t);
        }
    }

    private void restartAutoHide() {
        removeCallbacks(autoHide);
        postDelayed(autoHide, AUTO_HIDE_MS);
    }

    // ---------- вкладки ----------

    private void scan() {
        List<Rect> found = new ArrayList<>();
        int selectedFromSemantics = -1;
        try {
            int[] sel = new int[]{-1};
            found = scanSemantics(sel);
            selectedFromSemantics = sel[0];
        } catch (Throwable t) {
            Log.w(TvMode.TAG, "tab scan", t);
        }
        scanned = !found.isEmpty();
        if (found.isEmpty()) {
            int w = bar.getWidth() / FALLBACK_TABS;
            for (int i = 0; i < FALLBACK_TABS; i++) found.add(new Rect(i * w, 0, (i + 1) * w, bar.getHeight()));
        }
        tabs.clear();
        tabs.addAll(found);
        if (selectedFromSemantics >= 0) selected = selectedFromSemantics;
        if (selected > tabs.size()) selected = 0;
        layoutSlots();
    }

    /** Кликабельные узлы семантики Compose внутри нижней панели, слева направо. */
    private List<Rect> scanSemantics(int[] selectedOut) throws Exception {
        List<Rect> result = new ArrayList<>();
        View host = findProviderHost(bar);
        if (host == null) return result;
        AccessibilityNodeProvider provider = host.getAccessibilityNodeProvider();
        if (provider == null) return result;
        bar.getLocationOnScreen(barLoc);
        List<Rect> clickable = new ArrayList<>();
        List<Boolean> selectedFlags = new ArrayList<>();
        Method getChildId = null;
        try {
            getChildId = AccessibilityNodeInfo.class.getMethod("getChildId", int.class);
        } catch (Throwable ignored) {
        }
        if (getChildId != null) {
            try {
                walk(provider, AccessibilityNodeProvider.HOST_VIEW_ID, getChildId, clickable, selectedFlags, 0);
            } catch (Throwable t) {
                clickable.clear();
                selectedFlags.clear();
            }
        }
        if (clickable.isEmpty()) {
            for (int id = 0; id < MAX_SCAN_ID; id++) {
                AccessibilityNodeInfo info = provider.createAccessibilityNodeInfo(id);
                if (info != null) collect(info, clickable, selectedFlags);
            }
        }
        int barW = bar.getWidth(), barH = bar.getHeight();
        List<Rect> candidates = new ArrayList<>();
        List<Boolean> candidateSelected = new ArrayList<>();
        for (int i = 0; i < clickable.size(); i++) {
            Rect r = clickable.get(i);
            r.offset(-barLoc[0], -barLoc[1]);
            if (r.height() < barH * 0.4f || r.width() <= 0 || r.width() > barW * 0.6f) continue;
            if (r.right <= 0 || r.left >= barW || r.bottom <= 0 || r.top >= barH) continue;
            candidates.add(r);
            candidateSelected.add(selectedFlags.get(i));
        }
        // «Листья»: если узел содержит другой кликабельный узел, берём внутренний; без дублей.
        List<Rect> leaves = new ArrayList<>();
        final List<Boolean> leafSelected = new ArrayList<>();
        for (int i = 0; i < candidates.size(); i++) {
            Rect r = candidates.get(i);
            boolean containsOther = false;
            for (Rect o : candidates) {
                if (o != r && !o.equals(r) && r.contains(o)) { containsOther = true; break; }
            }
            boolean duplicate = false;
            for (Rect l : leaves) if (l.equals(r)) duplicate = true;
            if (!containsOther && !duplicate) {
                leaves.add(r);
                leafSelected.add(candidateSelected.get(i));
            }
        }
        List<Integer> order = new ArrayList<>();
        for (int i = 0; i < leaves.size(); i++) order.add(i);
        final List<Rect> fl = leaves;
        Collections.sort(order, new Comparator<Integer>() {
            @Override public int compare(Integer a, Integer b) { return fl.get(a).left - fl.get(b).left; }
        });
        if (leaves.size() < 2) return result;
        for (int i = 0; i < order.size(); i++) {
            result.add(leaves.get(order.get(i)));
            if (leafSelected.get(order.get(i))) selectedOut[0] = i;
        }
        return result;
    }

    private static void walk(AccessibilityNodeProvider provider, int id, Method getChildId,
                             List<Rect> out, List<Boolean> selected, int depth) throws Exception {
        if (depth > 30) return;
        AccessibilityNodeInfo info = provider.createAccessibilityNodeInfo(id);
        if (info == null) return;
        collect(info, out, selected);
        int count = info.getChildCount();
        for (int i = 0; i < count; i++) {
            long childId = (Long) getChildId.invoke(info, i);
            walk(provider, (int) (childId >> 32), getChildId, out, selected, depth + 1);
        }
    }

    private static void collect(AccessibilityNodeInfo info, List<Rect> out, List<Boolean> selected) {
        if (!info.isClickable()) return;
        Rect r = new Rect();
        info.getBoundsInScreen(r);
        if (r.isEmpty()) return;
        out.add(r);
        selected.add(info.isSelected() || info.isChecked());
    }

    private static View findProviderHost(View v) {
        if (v.getAccessibilityNodeProvider() != null) return v;
        if (v instanceof ViewGroup) {
            ViewGroup g = (ViewGroup) v;
            for (int i = 0; i < g.getChildCount(); i++) {
                View h = findProviderHost(g.getChildAt(i));
                if (h != null) return h;
            }
        }
        return null;
    }

    private void layoutSlots() {
        slots.clear();
        int width = getWidth() > 0 ? getWidth() : Math.round(112 * density);
        int height = getHeight() > 0 ? getHeight() : container.getHeight();
        float pad = 8 * density;
        float top = 28 * density;
        float gap = 8 * density;
        float maxH = 0;
        for (Rect t : tabs) {
            float scale = Math.min(1.15f, (width - 2 * pad) / Math.max(1f, t.width()));
            maxH = Math.max(maxH, t.height() * scale);
        }
        float available = height - top - 76 * density;
        float total = tabs.size() * (maxH + gap);
        if (total > available && total > 0) {
            float k = available / total;
            maxH *= k;
            gap *= k;
        }
        for (int i = 0; i < tabs.size(); i++) {
            slots.add(new RectF(pad, top, width - pad, top + maxH));
            top += maxH + gap;
        }
        float sTop = Math.max(top + 8 * density, height - 68 * density);
        settingsSlot.set(pad, sTop, width - pad, sTop + 56 * density);
    }

    @Override protected void onSizeChanged(int w, int h, int oldw, int oldh) {
        super.onSizeChanged(w, h, oldw, oldh);
        layoutSlots();
    }

    // ---------- отрисовка ----------

    private boolean night() {
        return (getResources().getConfiguration().uiMode & Configuration.UI_MODE_NIGHT_MASK)
                == Configuration.UI_MODE_NIGHT_YES;
    }

    @Override protected void onDraw(Canvas canvas) {
        try {
            drawRail(canvas);
        } catch (Throwable t) {
            Log.e(TvMode.TAG, "rail draw", t);
        }
    }

    private void drawRail(Canvas canvas) {
        if (slots.size() != tabs.size()) layoutSlots();
        boolean night = night();
        background.setColor(night ? 0xF2151517 : 0xF5FFFFFF);
        canvas.drawRect(0, 0, getWidth(), getHeight(), background);
        shadow.setColor(night ? 0x33FFFFFF : 0x22000000);
        canvas.drawRect(getWidth() - Math.max(1f, density), 0, getWidth(), getHeight(), shadow);

        // Вкладки: срезы настоящей нижней панели (она за краем экрана, но размечена и рисуется).
        for (int i = 0; i < tabs.size() && i < slots.size(); i++) {
            Rect t = tabs.get(i);
            RectF s = slots.get(i);
            float scale = Math.min(s.width() / Math.max(1f, t.width()), s.height() / Math.max(1f, t.height()));
            int save = canvas.save();
            canvas.clipRect(s);
            canvas.translate(s.centerX() - t.exactCenterX() * scale, s.centerY() - t.exactCenterY() * scale);
            canvas.scale(scale, scale);
            canvas.clipRect(t);
            bar.draw(canvas);
            canvas.restoreToCount(save);
        }

        text.setColor(night ? 0xDDFFFFFF : 0xDD000000);
        text.setTextSize(22 * density);
        canvas.drawText("\u2699", settingsSlot.centerX(), settingsSlot.top + 26 * density, text);
        text.setTextSize(11 * density);
        canvas.drawText("Настройки TV", settingsSlot.centerX(), settingsSlot.top + 45 * density, text);

        if (hasFocus()) {
            RectF f = new RectF(selected < slots.size() ? slots.get(selected) : settingsSlot);
            f.inset(-3 * density, -3 * density);
            float r = 10 * density;
            float o = focusOuter.getStrokeWidth() / 2;
            f.inset(o, o);
            canvas.drawRoundRect(f, r, r, focusOuter);
            float in = focusOuter.getStrokeWidth() / 2 + focusInner.getStrokeWidth() / 2;
            f.inset(in, in);
            canvas.drawRoundRect(f, r - in, r - in, focusInner);
        }
    }

    @Override protected void onFocusChanged(boolean gainFocus, int direction, Rect previouslyFocusedRect) {
        super.onFocusChanged(gainFocus, direction, previouslyFocusedRect);
        if (!gainFocus) close(false); // фокус ушёл (касание, диалог) — панель прячется
        invalidate();
    }

    // ---------- пульт ----------

    @Override public boolean dispatchKeyEvent(KeyEvent event) {
        try {
            return onRailKey(event);
        } catch (Throwable t) {
            Log.e(TvMode.TAG, "rail key", t);
            close(true);
            return true;
        }
    }

    private boolean onRailKey(KeyEvent event) {
        if (getVisibility() != VISIBLE) return false;
        boolean down = event.getAction() == KeyEvent.ACTION_DOWN;
        if (down) restartAutoHide();
        switch (event.getKeyCode()) {
            case KeyEvent.KEYCODE_DPAD_UP:
                if (down) { selected = Math.max(0, selected - 1); invalidate(); }
                return true;
            case KeyEvent.KEYCODE_DPAD_DOWN:
                if (down) { selected = Math.min(tabs.size(), selected + 1); invalidate(); }
                return true;
            case KeyEvent.KEYCODE_DPAD_LEFT:
                return true;
            case KeyEvent.KEYCODE_DPAD_RIGHT:
            case KeyEvent.KEYCODE_BACK:
            case KeyEvent.KEYCODE_ESCAPE:
                if (!down) close(true);
                return true;
            case KeyEvent.KEYCODE_DPAD_CENTER:
            case KeyEvent.KEYCODE_ENTER:
            case KeyEvent.KEYCODE_NUMPAD_ENTER:
                if (!down && event.getRepeatCount() == 0) activate();
                return true;
            default:
                return false;
        }
    }

    private void activate() {
        if (selected >= tabs.size()) {
            close(true);
            TvSettings.show(getContext());
            return;
        }
        Rect t = tabs.get(selected);
        returnFocus = new WeakReference<>(null); // после смены вкладки прежний элемент неактуален
        close(true);
        tap(bar, t.exactCenterX(), t.exactCenterY());
    }

    /** Касание в точке (x, y) view. Compose берёт координаты из getRawX/Y, поэтому они экранные. */
    static void tap(View target, float x, float y) {
        int[] loc = new int[2];
        target.getLocationOnScreen(loc);
        float rawX = x + loc[0];
        float rawY = y + loc[1];
        long now = SystemClock.uptimeMillis();
        MotionEvent down = MotionEvent.obtain(now, now, MotionEvent.ACTION_DOWN, rawX, rawY, 0);
        MotionEvent up = MotionEvent.obtain(now, now + 60, MotionEvent.ACTION_UP, rawX, rawY, 0);
        down.setSource(InputDevice.SOURCE_TOUCHSCREEN);
        up.setSource(InputDevice.SOURCE_TOUCHSCREEN);
        down.offsetLocation(-loc[0], -loc[1]);
        up.offsetLocation(-loc[0], -loc[1]);
        try {
            target.dispatchTouchEvent(down);
            target.dispatchTouchEvent(up);
        } finally {
            down.recycle();
            up.recycle();
        }
    }

    /** Касание мышью/указателем по панели. */
    @Override public boolean onTouchEvent(MotionEvent ev) {
        try {
            if (ev.getAction() != MotionEvent.ACTION_UP) return true;
            float x = ev.getX(), y = ev.getY();
            for (int i = 0; i < slots.size(); i++) {
                if (slots.get(i).contains(x, y)) { selected = i; activate(); return true; }
            }
            if (settingsSlot.contains(x, y)) { selected = tabs.size(); activate(); }
        } catch (Throwable t) {
            Log.e(TvMode.TAG, "rail touch", t);
        }
        return true;
    }

    boolean semanticsOk() {
        return scanned;
    }
}

package app.zen.extension.tv;

import android.content.Context;
import android.content.res.Configuration;
import android.graphics.Canvas;
import android.graphics.Paint;
import android.graphics.Rect;
import android.graphics.RectF;
import android.os.SystemClock;
import android.util.Log;
import android.view.InputDevice;
import android.view.KeyEvent;
import android.view.MotionEvent;
import android.view.View;
import android.view.ViewGroup;
import android.view.accessibility.AccessibilityNodeInfo;
import android.view.accessibility.AccessibilityNodeProvider;
import android.widget.FrameLayout;
import android.widget.LinearLayout;

import java.lang.reflect.Method;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Comparator;
import java.util.List;

/**
 * Боковая панель вкладок для телевизора.
 *
 * Нижняя панель «Дзена» (tab_bar_container) — горизонтальный ряд вкладок в Compose, перестроить её
 * в столбец изнутри нельзя. Поэтому панель остаётся как есть (в ширину телефона), но не рисуется сама:
 * {@link SideRail} рисует каждую вкладку отдельным «срезом» друг под другом в узком столбце слева,
 * а ОК на выбранной вкладке превращает в касание по настоящей вкладке. Так сохраняются иконки,
 * подписи, выделение текущей вкладки и счётчики, которые рисует само приложение.
 *
 * Границы вкладок берутся из семантики Compose (AccessibilityNodeProvider): кликабельные узлы
 * внутри панели. Если семантику прочитать не удалось — панель делится на равные части.
 *
 * Последний пункт столбца — «Настройки TV» ({@link TvSettings}).
 */
final class SideRail extends FrameLayout {
    private static final int FALLBACK_TABS = 5;
    private static final long RESCAN_MS = 10000;
    private static final int MAX_SCAN_ID = 20000;

    private final View bar;
    private final float density;
    private final int railWidth;
    private final int barWidth;
    private final List<Rect> tabs = new ArrayList<>();
    private final List<RectF> slots = new ArrayList<>();
    private final RectF settingsSlot = new RectF();
    private final Paint focusOuter = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint focusInner = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint background = new Paint();
    private final Paint text = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint divider = new Paint();
    private final int[] barLoc = new int[2];
    private int selected;
    private long lastScan;
    private boolean scannedFromSemantics;

    /** Превращает вертикальный tab_nav_container (контент + нижняя панель) в горизонтальный: столбец слева + контент. */
    static SideRail install(View decor) {
        if (TvMode.tabBarId == 0 || TvMode.tabNavContainerId == 0) return null;
        View containerView = decor.findViewById(TvMode.tabNavContainerId);
        if (!(containerView instanceof LinearLayout)) return null;
        LinearLayout container = (LinearLayout) containerView;
        if (container.getChildCount() > 0 && container.getChildAt(0) instanceof SideRail) {
            return (SideRail) container.getChildAt(0);
        }
        View bar = container.findViewById(TvMode.tabBarId);
        if (bar == null || bar.getParent() != container) return null; // другая разметка
        try {
            container.removeView(bar);
            container.setOrientation(LinearLayout.HORIZONTAL);
            SideRail rail = new SideRail(container.getContext(), bar);
            container.addView(rail, 0, new LinearLayout.LayoutParams(rail.railWidth, ViewGroup.LayoutParams.MATCH_PARENT));
            for (int i = 1; i < container.getChildCount(); i++) {
                View child = container.getChildAt(i);
                LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.MATCH_PARENT, 1f);
                child.setLayoutParams(lp);
            }
            Log.i(TvMode.TAG, "side rail installed");
            return rail;
        } catch (Throwable t) {
            Log.e(TvMode.TAG, "side rail", t);
            return null;
        }
    }

    static SideRail find(View root) {
        if (root instanceof SideRail) return (SideRail) root;
        if (root instanceof ViewGroup) {
            ViewGroup g = (ViewGroup) root;
            for (int i = 0; i < g.getChildCount(); i++) {
                SideRail r = find(g.getChildAt(i));
                if (r != null) return r;
            }
        }
        return null;
    }

    private SideRail(Context context, View bar) {
        super(context);
        this.bar = bar;
        density = getResources().getDisplayMetrics().density;
        railWidth = Math.round(96 * density);
        barWidth = Math.round(412 * density);
        setWillNotDraw(false);
        setFocusable(true);
        setClipChildren(true);
        setDescendantFocusability(FOCUS_BLOCK_DESCENDANTS);
        addView(bar, new LayoutParams(barWidth, ViewGroup.LayoutParams.WRAP_CONTENT));

        focusOuter.setStyle(Paint.Style.STROKE);
        focusOuter.setStrokeWidth(3.5f * density);
        focusOuter.setColor(0xFF2F7BFF);
        focusInner.setStyle(Paint.Style.STROKE);
        focusInner.setStrokeWidth(1.5f * density);
        focusInner.setColor(0xFFFFFFFF);
        text.setTextAlign(Paint.Align.CENTER);
        divider.setStrokeWidth(Math.max(1f, density));

        bar.addOnLayoutChangeListener(new OnLayoutChangeListener() {
            @Override public void onLayoutChange(View v, int l, int t, int r, int b, int ol, int ot, int or, int ob) {
                lastScan = 0;
                invalidate();
            }
        });
    }

    private boolean night() {
        return (getResources().getConfiguration().uiMode & Configuration.UI_MODE_NIGHT_MASK)
                == Configuration.UI_MODE_NIGHT_YES;
    }

    @Override protected void onMeasure(int widthMeasureSpec, int heightMeasureSpec) {
        int height = MeasureSpec.getSize(heightMeasureSpec);
        bar.measure(MeasureSpec.makeMeasureSpec(barWidth, MeasureSpec.EXACTLY),
                MeasureSpec.makeMeasureSpec(Math.max(height, 1), MeasureSpec.AT_MOST));
        setMeasuredDimension(railWidth, height);
    }

    @Override protected void onLayout(boolean changed, int left, int top, int right, int bottom) {
        bar.layout(0, 0, bar.getMeasuredWidth(), bar.getMeasuredHeight());
    }

    // ---------- вкладки ----------

    private void rescanIfNeeded() {
        long now = SystemClock.uptimeMillis();
        if (now - lastScan < RESCAN_MS && !tabs.isEmpty()) return;
        lastScan = now;
        List<Rect> found = new ArrayList<>();
        try {
            found = scanSemantics();
        } catch (Throwable t) {
            Log.w(TvMode.TAG, "tab scan", t);
        }
        scannedFromSemantics = !found.isEmpty();
        if (found.isEmpty() && bar.getWidth() > 0 && bar.getHeight() > 0) {
            int w = bar.getWidth() / FALLBACK_TABS;
            for (int i = 0; i < FALLBACK_TABS; i++) found.add(new Rect(i * w, 0, (i + 1) * w, bar.getHeight()));
        }
        tabs.clear();
        tabs.addAll(found);
        if (selected > tabs.size()) selected = tabs.size();
        layoutSlots();
    }

    /** Кликабельные узлы семантики Compose внутри панели, слева направо. */
    private List<Rect> scanSemantics() throws Exception {
        List<Rect> result = new ArrayList<>();
        View host = findProviderHost(bar);
        if (host == null) return result;
        AccessibilityNodeProvider provider = host.getAccessibilityNodeProvider();
        if (provider == null) return result;
        bar.getLocationOnScreen(barLoc);
        int barH = bar.getHeight();
        List<Rect> clickable = new ArrayList<>();
        Method getChildId = null;
        try {
            getChildId = AccessibilityNodeInfo.class.getMethod("getChildId", int.class);
        } catch (Throwable ignored) {
        }
        if (getChildId != null) {
            walk(provider, AccessibilityNodeProvider.HOST_VIEW_ID, getChildId, clickable, 0);
        }
        if (clickable.isEmpty()) {
            // Без getChildId: перебор идентификаторов узлов (они небольшие целые числа).
            for (int id = 0; id < MAX_SCAN_ID; id++) {
                AccessibilityNodeInfo info = provider.createAccessibilityNodeInfo(id);
                if (info == null) continue;
                collect(info, clickable);
            }
        }
        for (Rect r : clickable) {
            r.offset(-barLoc[0], -barLoc[1]);
            if (r.height() < barH * 0.4f || r.width() <= 0 || r.width() > bar.getWidth() * 0.6f) continue;
            if (r.right <= 0 || r.left >= bar.getWidth()) continue;
            result.add(r);
        }
        // Оставляем «листья»: если узел содержит другой кликабельный узел, берём внутренний.
        List<Rect> leaves = new ArrayList<>();
        for (Rect r : result) {
            boolean containsOther = false;
            for (Rect o : result) {
                if (o != r && r.contains(o) && !o.equals(r)) { containsOther = true; break; }
            }
            boolean duplicate = false;
            for (Rect l : leaves) if (l.equals(r)) duplicate = true;
            if (!containsOther && !duplicate) leaves.add(r);
        }
        Collections.sort(leaves, new Comparator<Rect>() {
            @Override public int compare(Rect a, Rect b) { return a.left - b.left; }
        });
        return leaves.size() >= 2 ? leaves : new ArrayList<Rect>();
    }

    private static void walk(AccessibilityNodeProvider provider, int id, Method getChildId,
                             List<Rect> out, int depth) throws Exception {
        if (depth > 30) return;
        AccessibilityNodeInfo info = provider.createAccessibilityNodeInfo(id);
        if (info == null) return;
        collect(info, out);
        int count = info.getChildCount();
        for (int i = 0; i < count; i++) {
            long childId = (Long) getChildId.invoke(info, i);
            int virtualId = (int) (childId >> 32); // AccessibilityNodeInfo: virtual id в старших 32 битах
            walk(provider, virtualId, getChildId, out, depth + 1);
        }
    }

    private static void collect(AccessibilityNodeInfo info, List<Rect> out) {
        if (!info.isClickable() || !info.isVisibleToUser()) return;
        Rect r = new Rect();
        info.getBoundsInScreen(r);
        if (!r.isEmpty()) out.add(r);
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
        float top = 24 * density;
        float gap = 6 * density;
        float maxH = 0;
        for (Rect t : tabs) {
            float scale = Math.min(1f, (railWidth - 8 * density) / Math.max(1f, t.width()));
            maxH = Math.max(maxH, t.height() * scale);
        }
        float available = getHeight() - top - (64 * density);
        float total = tabs.size() * (maxH + gap);
        if (total > available && total > 0) {
            float k = available / total;
            maxH *= k;
            gap *= k;
        }
        for (int i = 0; i < tabs.size(); i++) {
            slots.add(new RectF(4 * density, top, railWidth - 4 * density, top + maxH));
            top += maxH + gap;
        }
        float sTop = Math.max(top + 8 * density, getHeight() - 60 * density);
        settingsSlot.set(4 * density, sTop, railWidth - 4 * density, sTop + 52 * density);
    }

    @Override protected void onSizeChanged(int w, int h, int oldw, int oldh) {
        super.onSizeChanged(w, h, oldw, oldh);
        lastScan = 0;
    }

    // ---------- отрисовка ----------

    @Override protected void dispatchDraw(Canvas canvas) {
        rescanIfNeeded();
        if (slots.size() != tabs.size()) layoutSlots();
        boolean night = night();
        background.setColor(night ? 0xFF151517 : 0xFFFFFFFF);
        canvas.drawRect(0, 0, getWidth(), getHeight(), background);
        divider.setColor(night ? 0x22FFFFFF : 0x22000000);
        canvas.drawLine(getWidth() - divider.getStrokeWidth(), 0, getWidth() - divider.getStrokeWidth(), getHeight(), divider);

        long time = getDrawingTime();
        for (int i = 0; i < tabs.size() && i < slots.size(); i++) {
            Rect t = tabs.get(i);
            RectF s = slots.get(i);
            float scale = Math.min(s.width() / Math.max(1f, t.width()), s.height() / Math.max(1f, t.height()));
            float dx = s.centerX() - t.exactCenterX() * scale;
            float dy = s.centerY() - t.exactCenterY() * scale;
            int save = canvas.save();
            canvas.clipRect(s);
            canvas.translate(dx, dy);
            canvas.scale(scale, scale);
            canvas.clipRect(t);
            drawChild(canvas, bar, time);
            canvas.restoreToCount(save);
        }

        // «Настройки TV»
        text.setColor(night ? 0xDDFFFFFF : 0xDD000000);
        text.setTextSize(22 * density);
        canvas.drawText("\u2699", settingsSlot.centerX(), settingsSlot.top + 24 * density, text);
        text.setTextSize(11 * density);
        canvas.drawText("Настройки", settingsSlot.centerX(), settingsSlot.top + 42 * density, text);

        if (hasFocus() && !isInTouchMode()) {
            RectF f = new RectF(selected < slots.size() ? slots.get(selected) : settingsSlot);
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
        if (gainFocus) lastScan = 0;
        invalidate();
    }

    // ---------- пульт ----------

    @Override public boolean dispatchKeyEvent(KeyEvent event) {
        if (!hasFocus()) return super.dispatchKeyEvent(event);
        int code = event.getKeyCode();
        boolean down = event.getAction() == KeyEvent.ACTION_DOWN;
        switch (code) {
            case KeyEvent.KEYCODE_DPAD_UP:
                if (down) { selected = Math.max(0, selected - 1); invalidate(); }
                return true;
            case KeyEvent.KEYCODE_DPAD_DOWN:
                if (down) { selected = Math.min(tabs.size(), selected + 1); invalidate(); }
                return true;
            case KeyEvent.KEYCODE_DPAD_LEFT:
                return true;
            case KeyEvent.KEYCODE_DPAD_CENTER:
            case KeyEvent.KEYCODE_ENTER:
            case KeyEvent.KEYCODE_NUMPAD_ENTER:
                if (event.getAction() == KeyEvent.ACTION_UP) activate();
                return true;
            default:
                return super.dispatchKeyEvent(event);
        }
    }

    private void activate() {
        if (selected >= tabs.size()) {
            TvSettings.show(getContext());
            return;
        }
        Rect t = tabs.get(selected);
        tap(bar, t.exactCenterX(), t.exactCenterY());
        // После выбора вкладки фокус уходит в её содержимое.
        postDelayed(new Runnable() {
            @Override public void run() {
                View next = focusSearch(FOCUS_RIGHT);
                if (next != null && next != SideRail.this) next.requestFocus(FOCUS_RIGHT);
            }
        }, 350);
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
        target.dispatchTouchEvent(down);
        target.dispatchTouchEvent(up);
        down.recycle();
        up.recycle();
    }

    /** Чтобы при возвращении в столбец подсвечивалась вкладка, на которую нажимали. */
    boolean focusRail() {
        return requestFocus();
    }

    /** Нижняя панель скрыта приложением (полноэкранный режим и т.п.) — скрываем и столбец. */
    void syncVisibility() {
        int want = bar.getVisibility() == VISIBLE ? VISIBLE : GONE;
        if (getVisibility() != want) setVisibility(want);
    }

    @Override public boolean onInterceptTouchEvent(MotionEvent ev) {
        return true;
    }

    /** Касание мышью/пальцем по столбцу (если у телевизора есть указатель). */
    @Override public boolean onTouchEvent(MotionEvent ev) {
        if (ev.getAction() != MotionEvent.ACTION_UP) return true;
        float x = ev.getX(), y = ev.getY();
        for (int i = 0; i < slots.size(); i++) {
            if (slots.get(i).contains(x, y)) { selected = i; activate(); return true; }
        }
        if (settingsSlot.contains(x, y)) { selected = tabs.size(); activate(); }
        return true;
    }

    boolean semanticsOk() {
        return scannedFromSemantics;
    }
}

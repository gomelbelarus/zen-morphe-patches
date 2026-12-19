package app.zen.extension.tv;

import android.app.Activity;
import android.os.SystemClock;
import android.util.Log;
import android.view.InputDevice;
import android.view.KeyEvent;
import android.view.MotionEvent;
import android.view.View;
import android.view.ViewConfiguration;
import android.view.ViewGroup;
import android.view.Window;
import android.webkit.WebView;
import android.widget.AbsListView;
import android.widget.TextView;

import java.lang.reflect.InvocationHandler;
import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Method;
import java.lang.reflect.Proxy;

/**
 * Кнопки пульта. Обёртка над Window.Callback окна: сначала кнопку обрабатывает приложение и
 * обычная навигация фокуса Android, а этот класс включается только там, где они ничего не делают.
 *
 * <ul>
 *   <li>Стрелка, которой некуда перевести фокус → прокрутка ближайшего списка, статьи или веб-страницы
 *       (в «Роликах» и других списках с постраничной прокруткой — переход к следующей странице).</li>
 *   <li>Стрелка влево, когда слева ничего нет → выдвигается боковая панель вкладок ({@link SideRail}).</li>
 *   <li>Веб-страницы и статьи: ↑/↓ прокручивают страницу; если прокрутить нечем — «пальцем».</li>
 *   <li>Открытый плеер — кнопки обрабатывает {@link TvPlayer}.</li>
 *   <li>ОК на элементе, который реагирует только на касания (карточки лент, видео в «Роликах») → касание
 *       в центре элемента.</li>
 *   <li>Ничего не выбрано — стрелка выбирает первый элемент экрана; в фокусе сам список — его элемент.</li>
 * </ul>
 */
final class RemoteKeys implements InvocationHandler {
    private static final String RECYCLER_VIEW = "androidx.recyclerview.widget.RecyclerView";

    private final Window window;
    private final Window.Callback original;
    /** ОК был нажат на элементе, который его не обработал: на отпускание делаем касание. */
    private boolean pendingTap;

    private RemoteKeys(Window window, Window.Callback original) {
        this.window = window;
        this.original = original;
    }

    static void wrap(Window window) {
        Window.Callback callback = window.getCallback();
        if (callback == null) return;
        if (Proxy.isProxyClass(callback.getClass())
                && Proxy.getInvocationHandler(callback) instanceof RemoteKeys) return;
        Object proxy = Proxy.newProxyInstance(Window.Callback.class.getClassLoader(),
                new Class<?>[]{Window.Callback.class}, new RemoteKeys(window, callback));
        window.setCallback((Window.Callback) proxy);
    }

    @Override
    public Object invoke(Object proxy, Method method, Object[] args) throws Throwable {
        if (args != null && args.length == 1 && args[0] instanceof KeyEvent
                && "dispatchKeyEvent".equals(method.getName())) {
            KeyEvent event = (KeyEvent) args[0];
            try {
                if (beforeApp(event)) return true;
            } catch (Throwable t) {
                Log.e(TvMode.TAG, "key (before)", t);
            }
            boolean handled = (Boolean) call(method, args);
            if (!handled) {
                try {
                    handled = onUnhandledKey(event);
                } catch (Throwable t) {
                    Log.e(TvMode.TAG, "key", t);
                }
            }
            return handled;
        }
        if (method.getDeclaringClass() == Object.class) {
            if ("equals".equals(method.getName())) return proxy == args[0];
            if ("hashCode".equals(method.getName())) return System.identityHashCode(proxy);
        }
        return call(method, args);
    }

    private Object call(Method method, Object[] args) throws Throwable {
        try {
            return method.invoke(original, args);
        } catch (InvocationTargetException e) {
            throw e.getCause();
        }
    }

    /**
     * Кнопки, которые нужно перехватить раньше приложения:
     * открытый плеер (перемотка, интерфейс, пауза, «Назад») и веб-страницы/статьи (прокрутка ↑/↓).
     */
    private boolean beforeApp(KeyEvent event) {
        if (!TvMode.isTvDevice()) return false;
        View root = window.peekDecorView();
        if (root == null) return false;
        int code = event.getKeyCode();
        if (isPlayerKey(code) && TvPlayer.isPlayerMode(root)) {
            Activity activity = TvMode.resumedActivity();
            if (activity != null && activity.getWindow() == window) {
                return TvPlayer.onKey(activity, root, event);
            }
        }
        if (code == KeyEvent.KEYCODE_DPAD_UP || code == KeyEvent.KEYCODE_DPAD_DOWN) {
            View focused = root.findFocus();
            View web = focused != null && isWebView(focused) ? focused : null;
            if (web == null && focused == null) web = largestWebView(root);
            if (web != null) {
                if (event.getAction() == KeyEvent.ACTION_DOWN) {
                    swipe(web, code == KeyEvent.KEYCODE_DPAD_DOWN ? 1 : -1, 0, web.getWidth());
                }
                return true;
            }
        }
        return false;
    }

    private static boolean isPlayerKey(int code) {
        switch (code) {
            case KeyEvent.KEYCODE_DPAD_LEFT:
            case KeyEvent.KEYCODE_DPAD_RIGHT:
            case KeyEvent.KEYCODE_DPAD_UP:
            case KeyEvent.KEYCODE_DPAD_DOWN:
            case KeyEvent.KEYCODE_DPAD_CENTER:
            case KeyEvent.KEYCODE_ENTER:
            case KeyEvent.KEYCODE_NUMPAD_ENTER:
            case KeyEvent.KEYCODE_BACK:
            case KeyEvent.KEYCODE_MEDIA_REWIND:
            case KeyEvent.KEYCODE_MEDIA_FAST_FORWARD:
            case KeyEvent.KEYCODE_MEDIA_PLAY_PAUSE:
                return true;
            default:
                return false;
        }
    }

    private static boolean isWebView(View v) {
        for (Class<?> c = v.getClass(); c != null && c != View.class; c = c.getSuperclass()) {
            if (c == WebView.class) return true;
        }
        return false;
    }

    private static View largestWebView(View root) {
        View[] best = new View[1];
        long[] bestArea = new long[1];
        findWeb(root, best, bestArea, new android.graphics.Rect());
        if (best[0] == null) return null;
        long window = (long) root.getWidth() * root.getHeight();
        return bestArea[0] >= window * 0.3f ? best[0] : null;
    }

    private static void findWeb(View v, View[] best, long[] bestArea, android.graphics.Rect r) {
        if (!v.isShown()) return;
        if (isWebView(v) && v.getGlobalVisibleRect(r)) {
            long a = (long) r.width() * r.height();
            if (a > bestArea[0]) { bestArea[0] = a; best[0] = v; }
            return;
        }
        if (v instanceof ViewGroup) {
            ViewGroup g = (ViewGroup) v;
            for (int i = 0; i < g.getChildCount(); i++) findWeb(g.getChildAt(i), best, bestArea, r);
        }
    }

    /**
     * Прокрутка «пальцем»: медленное перетаскивание без броска по view (координаты локальные,
     * getRaw — экранные, как у настоящего касания; Compose и WebView понимают оба варианта).
     * События идут прямо во view, мимо ViewRootImpl, поэтому окно не переходит в режим касаний.
     */
    static void swipe(View target, int sign, float left, float right) {
        int h = target.getHeight();
        if (h <= 0) return;
        int[] loc = new int[2];
        target.getLocationOnScreen(loc);
        float x = (left + right) / 2f;
        float from = sign > 0 ? h * 0.78f : h * 0.22f;
        float to = sign > 0 ? h * 0.22f : h * 0.78f;
        long t0 = SystemClock.uptimeMillis();
        int steps = 12;
        dispatch(target, t0, t0, MotionEvent.ACTION_DOWN, x, from, loc);
        for (int i = 1; i <= steps; i++) {
            float y = from + (to - from) * i / steps;
            dispatch(target, t0, t0 + i * 16L, MotionEvent.ACTION_MOVE, x, y, loc);
        }
        // Пауза в конце — скорость ~0, чтобы список не «улетал» броском.
        dispatch(target, t0, t0 + steps * 16L + 120, MotionEvent.ACTION_MOVE, x, to, loc);
        dispatch(target, t0, t0 + steps * 16L + 130, MotionEvent.ACTION_UP, x, to, loc);
    }

    private static void dispatch(View target, long downTime, long time, int action, float x, float y, int[] loc) {
        MotionEvent e = MotionEvent.obtain(downTime, time, action, x + loc[0], y + loc[1], 0);
        e.setSource(InputDevice.SOURCE_TOUCHSCREEN);
        e.offsetLocation(-loc[0], -loc[1]);
        target.dispatchTouchEvent(e);
        e.recycle();
    }

    /** Прокрутка содержимого «пальцем» в центре окна. */
    private static boolean swipeContent(View root, int sign) {
        swipe(root, sign, 0, root.getWidth());
        return true;
    }

    private boolean onUnhandledKey(KeyEvent event) {
        View root = window.peekDecorView();
        if (root == null) return false;
        int code = event.getKeyCode();

        if (code == KeyEvent.KEYCODE_DPAD_CENTER || code == KeyEvent.KEYCODE_ENTER
                || code == KeyEvent.KEYCODE_NUMPAD_ENTER) {
            return onCenter(root, event);
        }

        int direction;
        switch (code) {
            case KeyEvent.KEYCODE_DPAD_UP: direction = View.FOCUS_UP; break;
            case KeyEvent.KEYCODE_DPAD_DOWN: direction = View.FOCUS_DOWN; break;
            case KeyEvent.KEYCODE_DPAD_LEFT: direction = View.FOCUS_LEFT; break;
            case KeyEvent.KEYCODE_DPAD_RIGHT: direction = View.FOCUS_RIGHT; break;
            default: return false;
        }
        if (event.getAction() != KeyEvent.ACTION_DOWN) return false;

        boolean vertical = direction == View.FOCUS_UP || direction == View.FOCUS_DOWN;
        int sign = direction == View.FOCUS_DOWN || direction == View.FOCUS_RIGHT ? 1 : -1;

        View focused = root.findFocus();
        if (focused == null && TvMode.isTvDevice() && root instanceof ViewGroup) {
            // Ничего не выбрано (только что открылся экран): выбираем первый элемент.
            try {
                if (((ViewGroup) root).requestFocus(direction) && root.findFocus() != null) return true;
            } catch (Throwable ignored) {
            }
        }
        if (focused == null) {
            // Фокусироваться не на чем (например, открытая статья): просто прокручиваем.
            if (direction == View.FOCUS_LEFT && focusTabBar(root, null)) return true;
            if (!vertical) return false;
            View target = largestScrollable(root, true, sign);
            if (target != null) return scroll(target, true, sign);
            return TvMode.isTvDevice() && swipeContent(root, sign);
        }
        View next = focused.focusSearch(direction);
        if (next != null && next != focused && next.isShown() && canTakeFocus(next)) {
            return false; // фокус переведёт обычная навигация Android
        }
        // В фокусе сам список (элементы стали выбираемыми позже) — переходим к его элементам.
        if (focused instanceof ViewGroup && ListFocus.isRecycler(focused.getClass()) && hasFocusableChild((ViewGroup) focused)) {
            if (((ViewGroup) focused).requestFocus(direction) && root.findFocus() != focused) return true;
        }

        if (direction == View.FOCUS_LEFT) {
            // Карусель внутри экрана прокручиваем, а с края экрана переходим на панель вкладок.
            View carousel = scrollableAncestor(focused, false, sign, root.getWidth() * 0.9f);
            if (carousel != null) return scroll(carousel, false, sign);
            if (focusTabBar(root, focused)) return true;
        }

        View target = scrollableAncestor(focused, vertical, sign, Float.MAX_VALUE);
        if (target == null) target = largestScrollable(root, vertical, sign);
        if (target != null) return scroll(target, vertical, sign);
        // Compose-списки и статьи не сообщают, что их можно прокрутить: прокручиваем «пальцем».
        if (vertical && TvMode.isTvDevice()) return swipeContent(root, sign);
        return false;
    }

    /** ОК на элементе, который не обрабатывает нажатие (только жесты касанием) → касание. */
    private boolean onCenter(View root, KeyEvent event) {
        View focused = root.findFocus();
        if (focused == null || focused instanceof TextView && ((TextView) focused).onCheckIsTextEditor()) {
            pendingTap = false;
            return false;
        }
        if (event.getAction() == KeyEvent.ACTION_DOWN) {
            if (event.getRepeatCount() == 0) pendingTap = !focused.isClickable() && !focused.isLongClickable();
            return pendingTap;
        }
        if (event.getAction() == KeyEvent.ACTION_UP && pendingTap) {
            pendingTap = false;
            tapCenter(root, focused);
            return true;
        }
        return false;
    }

    private static void tapCenter(View root, View focused) {
        android.graphics.Rect r = new android.graphics.Rect();
        if (focused instanceof TextView) focused.getDrawingRect(r); else focused.getFocusedRect(r);
        r.offset(-focused.getScrollX(), -focused.getScrollY());
        int[] loc = new int[2];
        int[] rootLoc = new int[2];
        focused.getLocationInWindow(loc);
        root.getLocationInWindow(rootLoc);
        float x = r.exactCenterX() + loc[0] - rootLoc[0];
        float y = r.exactCenterY() + loc[1] - rootLoc[1];
        SideRail.tap(root, x, y);
    }

    /** Выдвинуть боковую панель вкладок (или перейти на нижнюю панель, если боковой нет). */
    private static boolean focusTabBar(View root, View focused) {
        SideRail rail = SideRail.forRoot(root);
        if (rail != null) {
            if (focused == rail) return true;
            return rail.open(focused);
        }
        if (TvMode.tabBarId == 0) return false;
        View bar = root.findViewById(TvMode.tabBarId);
        if (bar == null || !bar.isShown() || (focused != null && isDescendant(focused, bar))) return false;
        return bar.requestFocus(View.FOCUS_LEFT);
    }

    private static boolean canTakeFocus(View v) {
        if (v.isFocusable()) return true;
        if (!(v instanceof ViewGroup)) return false;
        java.util.ArrayList<View> list = new java.util.ArrayList<>();
        v.addFocusables(list, View.FOCUS_DOWN);
        return !list.isEmpty();
    }

    private static boolean hasFocusableChild(ViewGroup g) {
        for (int i = 0; i < g.getChildCount(); i++) {
            View c = g.getChildAt(i);
            if (c.isShown() && canTakeFocus(c)) return true;
        }
        return false;
    }

    private static boolean isDescendant(View view, View ancestor) {
        for (View v = view; v != null; v = v.getParent() instanceof View ? (View) v.getParent() : null) {
            if (v == ancestor) return true;
        }
        return false;
    }

    private static boolean canScroll(View v, boolean vertical, int sign) {
        return v.isShown() && (vertical ? v.canScrollVertically(sign) : v.canScrollHorizontally(sign));
    }

    private static View scrollableAncestor(View from, boolean vertical, int sign, float maxWidth) {
        for (View v = from; v != null; v = v.getParent() instanceof View ? (View) v.getParent() : null) {
            if (canScroll(v, vertical, sign) && v.getWidth() < maxWidth) return v;
        }
        return null;
    }

    /** Самый большой видимый view, который можно прокрутить в нужную сторону. */
    private static View largestScrollable(View root, boolean vertical, int sign) {
        View[] best = new View[1];
        long[] bestArea = new long[1];
        find(root, vertical, sign, best, bestArea, new android.graphics.Rect());
        return best[0];
    }

    private static void find(View v, boolean vertical, int sign, View[] best, long[] bestArea,
                             android.graphics.Rect r) {
        if (!v.isShown()) return;
        if (canScroll(v, vertical, sign) && v.getGlobalVisibleRect(r)) {
            long area = (long) r.width() * r.height();
            if (area > bestArea[0]) {
                bestArea[0] = area;
                best[0] = v;
            }
        }
        if (v instanceof ViewGroup) {
            ViewGroup g = (ViewGroup) v;
            for (int i = 0; i < g.getChildCount(); i++) find(g.getChildAt(i), vertical, sign, best, bestArea, r);
        }
    }

    private static boolean scroll(View v, boolean vertical, int sign) {
        int size = vertical ? v.getHeight() : v.getWidth();
        int delta = sign * Math.max(1, Math.round(size * 0.6f));
        int dx = vertical ? 0 : delta;
        int dy = vertical ? delta : 0;
        try {
            if (isRecyclerView(v.getClass())) {
                Class<?> c = recyclerViewClass(v.getClass());
                // Постраничный список (PagerSnapHelper: «Ролики», ViewPager2) — к следующей странице.
                Object snap = c.getMethod("getOnFlingListener").invoke(v);
                if (snap != null) {
                    int velocity = ViewConfiguration.get(v.getContext()).getScaledMinimumFlingVelocity() * 6 * sign;
                    Object flung = c.getMethod("fling", int.class, int.class)
                            .invoke(v, vertical ? 0 : velocity, vertical ? velocity : 0);
                    if (Boolean.TRUE.equals(flung)) return done();
                }
                c.getMethod("smoothScrollBy", int.class, int.class).invoke(v, dx, dy);
                return done();
            }
            if (v instanceof AbsListView) {
                if (vertical) ((AbsListView) v).smoothScrollBy(dy, 250); else v.scrollBy(dx, 0);
                return done();
            }
            Method smooth = findMethod(v.getClass(), "smoothScrollBy");
            if (smooth != null) {
                smooth.invoke(v, dx, dy); // ScrollView, NestedScrollView, HorizontalScrollView
                return done();
            }
        } catch (Throwable t) {
            Log.w(TvMode.TAG, "smooth scroll failed: " + v.getClass().getName(), t);
        }
        v.scrollBy(dx, dy);
        return done();
    }

    /** Рамка фокуса обновится сама на следующем кадре (onPreDraw). */
    private static boolean done() {
        return true;
    }

    private static Method findMethod(Class<?> c, String name) {
        for (; c != null && c != View.class; c = c.getSuperclass()) {
            try {
                Method m = c.getDeclaredMethod(name, int.class, int.class);
                m.setAccessible(true);
                return m;
            } catch (NoSuchMethodException ignored) {
            }
        }
        return null;
    }

    private static boolean isRecyclerView(Class<?> c) {
        return recyclerViewClass(c) != null;
    }

    private static Class<?> recyclerViewClass(Class<?> c) {
        for (; c != null && c != View.class; c = c.getSuperclass()) {
            if (RECYCLER_VIEW.equals(c.getName())) return c;
        }
        return null;
    }
}

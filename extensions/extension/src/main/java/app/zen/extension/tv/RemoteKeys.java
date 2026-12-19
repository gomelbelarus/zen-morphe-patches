package app.zen.extension.tv;

import android.os.SystemClock;
import android.util.Log;
import android.view.InputDevice;
import android.view.KeyEvent;
import android.view.MotionEvent;
import android.view.View;
import android.view.ViewConfiguration;
import android.view.ViewGroup;
import android.view.Window;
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
 *   <li>Стрелка влево, когда слева ничего нет → нижняя панель вкладок («Главное», «Видео» …).</li>
 *   <li>ОК на элементе, который реагирует только на касания (например, видео в «Роликах») → касание
 *       в центре элемента.</li>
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

        View focused = root.findFocus();
        // Без фокуса первую стрелку обрабатывает Android: он сам выберет элемент.
        if (focused == null) return false;
        View next = focused.focusSearch(direction);
        if (next != null && next != focused && next.isShown()) {
            return false; // фокус переведёт обычная навигация Android
        }

        boolean vertical = direction == View.FOCUS_UP || direction == View.FOCUS_DOWN;
        int sign = direction == View.FOCUS_DOWN || direction == View.FOCUS_RIGHT ? 1 : -1;

        if (direction == View.FOCUS_LEFT) {
            // Карусель внутри экрана прокручиваем, а с края экрана переходим на панель вкладок.
            View carousel = scrollableAncestor(focused, false, sign, root.getWidth() * 0.9f);
            if (carousel != null) return scroll(carousel, false, sign);
            if (focusTabBar(root, focused)) return true;
        }

        View target = scrollableAncestor(focused, vertical, sign, Float.MAX_VALUE);
        if (target == null) target = largestScrollable(root, vertical, sign);
        if (target != null) return scroll(target, vertical, sign);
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
        long now = SystemClock.uptimeMillis();
        MotionEvent down = MotionEvent.obtain(now, now, MotionEvent.ACTION_DOWN, x, y, 0);
        MotionEvent up = MotionEvent.obtain(now, now + 50, MotionEvent.ACTION_UP, x, y, 0);
        down.setSource(InputDevice.SOURCE_TOUCHSCREEN);
        up.setSource(InputDevice.SOURCE_TOUCHSCREEN);
        root.dispatchTouchEvent(down);
        root.dispatchTouchEvent(up);
        down.recycle();
        up.recycle();
    }

    /** Переход на нижнюю панель вкладок (tab_bar_container), если она есть и фокус не в ней. */
    private static boolean focusTabBar(View root, View focused) {
        if (TvMode.tabBarId == 0) return false;
        View bar = root.findViewById(TvMode.tabBarId);
        if (bar == null || !bar.isShown() || isDescendant(focused, bar)) return false;
        return bar.requestFocus(View.FOCUS_LEFT);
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

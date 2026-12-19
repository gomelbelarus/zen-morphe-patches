package app.zen.extension.tv;

import android.app.Activity;
import android.content.ActivityNotFoundException;
import android.content.Intent;
import android.content.res.Configuration;
import android.graphics.Canvas;
import android.graphics.ColorFilter;
import android.graphics.Paint;
import android.graphics.PixelFormat;
import android.graphics.Rect;
import android.graphics.RectF;
import android.graphics.drawable.Drawable;
import android.net.Uri;
import android.os.Handler;
import android.os.Looper;
import android.os.SystemClock;
import android.util.Log;
import android.view.KeyEvent;
import android.view.SurfaceView;
import android.view.TextureView;
import android.view.View;
import android.view.ViewGroup;
import android.widget.Toast;

import java.lang.ref.WeakReference;
import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.lang.reflect.Modifier;
import java.util.Locale;

/**
 * Видео на телевизоре.
 *
 * Патч вызывает {@link #onPlayWhenReady(Object, boolean)} из ExoPlayerImpl.setPlayWhenReady, так что
 * здесь известен плеер, который сейчас играет. Методы плеера (seekTo, getCurrentMediaItem) в приложении
 * переименованы обфускатором, поэтому ищутся по сигнатуре в BasePlayer (классе, где объявлены play()/pause()).
 *
 * <ul>
 *   <li>Сторонний плеер (по умолчанию): когда начинается воспроизведение видео со звуком (не «Ролики»),
 *       встроенный плеер ставится на паузу, ссылка на поток открывается в выбранном приложении,
 *       а экран видео в «Дзене» закрывается.</li>
 *   <li>Встроенный плеер: при открытии — во весь экран; ←/→ перемотка, ↑/↓ показать интерфейс плеера,
 *       ОК пауза/воспроизведение, «Назад» закрывает плеер.</li>
 * </ul>
 */
@SuppressWarnings("unused")
public final class TvPlayer {
    private static final String SHORTS_VIEWER =
            "com.yandex.zenkit.shortvideo.base.presentation.viewer.ViewerRecyclerView";
    private static final String VIDEO_COMPONENT = "com.yandex.zenkit.component.video.VideoLayeredComponentView";
    private static final long SEEK_STEP_MS = 10_000;
    private static final long SEEK_FAST_STEP_MS = 30_000;

    private static WeakReference<Object> active = new WeakReference<>(null);
    private static Handler playerHandler;
    private static volatile boolean playWhenReady;
    private static volatile float volume = 1f;
    private static volatile long position;
    private static volatile long duration;
    private static volatile long lastPlayAt;

    private static Method seekTo;
    private static Method currentMediaItem;
    private static Method getVolume, getPosition, getDuration, pauseMethod, playMethod;
    private static Class<?> reflectedClass;

    private static String lastExternalUri;
    /** Ссылки, которые сторонний плеер не смог открыть (вернулся сразу): для них — встроенный плеер. */
    private static final java.util.Set<String> failedExternal = new java.util.HashSet<>();
    private static long suppressExternalUntil;
    private static boolean closeViewerOnReturn;
    private static Object fullscreenDoneFor;
    private static long lastSeekAt;
    private static long pendingSeekTarget = -1;

    private TvPlayer() {}

    // ---------- вызывается из байткода ExoPlayerImpl ----------

    public static boolean onPlayWhenReady(Object player, boolean play) {
        try {
            if (!TvMode.isTvDevice()) return play;
            if (play && closeViewerOnReturn && active.get() == player) {
                // Видео открыто в стороннем плеере: встроенный не играет параллельно (в том числе в мини-окне).
                TvLog.add("Плеер: встроенный плеер не запускаю — видео в стороннем плеере");
                playWhenReady = false;
                return false;
            }
            if (play) {
                active = new WeakReference<>(player);
                Looper looper = Looper.myLooper();
                if (looper != null && (playerHandler == null || playerHandler.getLooper() != looper)) {
                    playerHandler = new Handler(looper);
                }
                lastPlayAt = SystemClock.uptimeMillis();
                pendingSeekTarget = -1;
                scheduleExternalCheck(player);
            }
            if (active.get() == player) playWhenReady = play;
        } catch (Throwable t) {
            Log.e(TvMode.TAG, "player hook", t);
        }
        return play;
    }

    // ---------- рефлексия ----------

    private static synchronized void reflect(Class<?> playerClass) {
        if (reflectedClass == playerClass) return;
        reflectedClass = playerClass;
        seekTo = currentMediaItem = null;
        getVolume = method(playerClass, "getVolume");
        getPosition = method(playerClass, "getCurrentPosition");
        getDuration = method(playerClass, "getDuration");
        pauseMethod = method(playerClass, "pause");
        playMethod = method(playerClass, "play");
        for (Class<?> c = playerClass; c != null && c != Object.class; c = c.getSuperclass()) {
            if (!declares(c, "play") || !declares(c, "pause")) continue;
            for (Method m : c.getDeclaredMethods()) {
                if (Modifier.isAbstract(m.getModifiers()) || Modifier.isStatic(m.getModifiers())) continue;
                Class<?>[] p = m.getParameterTypes();
                if (seekTo == null && p.length == 1 && p[0] == long.class && m.getReturnType() == void.class) {
                    m.setAccessible(true);
                    seekTo = m;
                }
                if (currentMediaItem == null && p.length == 0 && !m.getReturnType().isPrimitive()
                        && !m.getReturnType().getName().startsWith("java.")) {
                    m.setAccessible(true);
                    currentMediaItem = m;
                }
            }
            break;
        }
        Log.i(TvMode.TAG, "player methods: seek=" + seekTo + " item=" + currentMediaItem);
    }

    private static boolean declares(Class<?> c, String name) {
        try {
            c.getDeclaredMethod(name);
            return true;
        } catch (NoSuchMethodException e) {
            return false;
        }
    }

    private static Method method(Class<?> c, String name) {
        try {
            Method m = c.getMethod(name);
            m.setAccessible(true);
            return m;
        } catch (Throwable t) {
            return null;
        }
    }

    /** Ссылка на поток: Uri внутри MediaItem (localConfiguration.uri) на глубине до двух полей. */
    /** Все ссылки http(s) на поток в MediaItem (uri, localConfiguration, метаданные, tag). */
    private static void collectUris(Object o, int depth, java.util.List<String> out, java.util.Set<Object> seen) {
        if (o == null || out.size() > 40) return;
        if (o instanceof Uri || o instanceof String) {
            String s = String.valueOf(o);
            if ((s.startsWith("http://") || s.startsWith("https://")) && !out.contains(s)) out.add(s);
            return;
        }
        if (depth == 0 || o instanceof Number || o instanceof Boolean || o.getClass().isArray() || !seen.add(o)) return;
        if (o instanceof java.util.Collection) {
            for (Object e : (java.util.Collection<?>) o) collectUris(e, depth - 1, out, seen);
            return;
        }
        if (o instanceof java.util.Map) {
            for (Object e : ((java.util.Map<?, ?>) o).values()) collectUris(e, depth - 1, out, seen);
            return;
        }
        String cn = o.getClass().getName();
        if (cn.startsWith("java.") || cn.startsWith("android.") || cn.startsWith("kotlin.")) return;
        for (Class<?> c = o.getClass(); c != null && c != Object.class; c = c.getSuperclass()) {
            for (Field f : c.getDeclaredFields()) {
                if (Modifier.isStatic(f.getModifiers()) || f.getType().isPrimitive()) continue;
                try {
                    f.setAccessible(true);
                    collectUris(f.get(o), depth - 1, out, seen);
                } catch (Throwable ignored) {
                }
            }
        }
    }

    /**
     * Какая ссылка лучше подходит стороннему плееру: HLS (.m3u8) и MP4 понимают все плееры, DASH (.mpd) —
     * немногие; картинки, субтитры, статистика и служебные адреса не подходят вовсе.
     */
    static int streamRank(String s) {
        String l = s.toLowerCase(Locale.ROOT);
        if (l.matches(".*\\.(jpe?g|png|webp|gif|vtt|srt|js|json|css|html?)(\\?.*)?$")) return -1;
        if (l.contains("/stat") || l.contains("loguv") || l.contains("avatars.") || l.contains("/get-zen_doc")
                || l.contains("pixel") || l.contains("/thumb") || l.contains("preview")) return -1;
        if (l.contains(".m3u8") || l.contains("m3u8-aapl") || l.contains("type=hls") || l.contains("/hls")) return 50;
        if (l.contains(".mp4")) return 40;
        if (l.contains("okcdn.ru") || l.contains("odkl.ru") || l.contains("vod-content") || l.contains("vh-")) return 30;
        if (l.contains(".mpd") || l.contains("type=dash") || l.contains("/dash")) return 10;
        return 20;
    }

    private static Uri findUri(Object o, int depth) {
        if (o == null) return null;
        if (o instanceof Uri) return (Uri) o;
        if (depth == 0 || o instanceof String || o instanceof Number || o.getClass().isArray()) return null;
        for (Class<?> c = o.getClass(); c != null && c != Object.class; c = c.getSuperclass()) {
            for (Field f : c.getDeclaredFields()) {
                if (Modifier.isStatic(f.getModifiers()) || f.getType().isPrimitive()) continue;
                try {
                    f.setAccessible(true);
                    Object v = f.get(o);
                    if (v instanceof Uri) {
                        String s = String.valueOf(v);
                        if (s.startsWith("http")) return (Uri) v;
                    } else if (v != null && !(v instanceof String) && !v.getClass().getName().startsWith("java.")) {
                        Uri u = findUri(v, depth - 1);
                        if (u != null) return u;
                    }
                } catch (Throwable ignored) {
                }
            }
        }
        return null;
    }

    /** Обновляет volume/position/duration на потоке плеера. */
    private static void refreshOnPlayerThread(Object player) {
        try {
            reflect(player.getClass());
            if (getVolume != null) volume = (Float) getVolume.invoke(player);
            if (getPosition != null) position = (Long) getPosition.invoke(player);
            if (getDuration != null) duration = (Long) getDuration.invoke(player);
        } catch (Throwable t) {
            Log.w(TvMode.TAG, "player refresh", t);
        }
    }

    /** Если плеер живёт на главном потоке — свежие позиция и длительность сразу; иначе — по кэшу. */
    private static void syncRefresh(final Object player) {
        Handler h = playerHandler;
        if (h != null && Looper.myLooper() == h.getLooper()) {
            refreshOnPlayerThread(player);
        } else if (h != null) {
            h.post(new Runnable() {
                @Override public void run() { refreshOnPlayerThread(player); }
            });
        }
    }

    private static void onPlayer(final Runnable r) {
        Handler h = playerHandler;
        if (h == null) return;
        if (Looper.myLooper() == h.getLooper()) r.run(); else h.post(r);
    }

    // ---------- сторонний плеер ----------

    private static void scheduleExternalCheck(final Object player) {
        if (playerHandler == null) return;
        playerHandler.postDelayed(new Runnable() {
            @Override public void run() {
                try {
                    if (active.get() != player || !playWhenReady) return;
                    refreshOnPlayerThread(player);
                    if (!TvSettings.useExternalPlayer(TvMode.app())) {
                        TvMode.MAIN.post(new Runnable() {
                            @Override public void run() {
                            try {
                                maybeFullscreen(player);
                            } catch (Throwable t) {
                                Log.e(TvMode.TAG, "fullscreen", t);
                            }
                        }
                        });
                        return;
                    }
                    resolveAndOpen(player, "play");
                } catch (Throwable t) {
                    Log.e(TvMode.TAG, "external check", t);
                }
            }
        }, 700);
    }

    /** На потоке плеера: ссылка на поток из MediaItem → открыть в стороннем плеере (на главном потоке). */
    private static void resolveAndOpen(final Object player, final String why) {
        try {
            if (currentMediaItem == null) {
                TvLog.add("Плеер (" + why + "): не найден метод MediaItem");
                return;
            }
            Object item = currentMediaItem.invoke(player);
            Uri main = findUri(item, 3);
            java.util.List<String> all = new java.util.ArrayList<>();
            if (main != null) all.add(main.toString());
            collectUris(item, 5, all, java.util.Collections.newSetFromMap(new java.util.IdentityHashMap<Object, Boolean>()));
            String best = null;
            int bestRank = -1;
            for (String c : all) {
                int r = streamRank(c);
                if (r > bestRank) { bestRank = r; best = c; }
            }
            final Uri uri = best != null ? Uri.parse(best) : main;
            String foundMime = findMime(item, 3);
            if (uri != null && main != null && !uri.equals(main)) {
                foundMime = null; // MIME относится к основной ссылке
                TvLog.add("Плеер: вместо " + cut(main.toString()) + " выбрана " + cut(uri.toString()));
            }
            if (all.size() > 1) TvLog.add("Плеер: ссылок в MediaItem — " + all.size());
            final String mime = foundMime;
            if (uri == null) {
                TvLog.add("Плеер (" + why + "): нет ссылки на поток в " + (item == null ? "null" : item.getClass().getName()));
                return;
            }
            TvMode.MAIN.post(new Runnable() {
                @Override public void run() {
                    try {
                        openExternal(player, uri, mime, why);
                    } catch (Throwable t) {
                        Log.e(TvMode.TAG, "external", t);
                        TvLog.add("Плеер: ошибка " + t);
                    }
                }
            });
        } catch (Throwable t) {
            TvLog.add("Плеер (" + why + "): ошибка " + t);
        }
    }

    /** MIME-тип потока (localConfiguration.mimeType): строка вида application/… или video/…. */
    private static String findMime(Object o, int depth) {
        if (o == null || depth == 0 || o instanceof String || o.getClass().isArray()) return null;
        for (Class<?> c = o.getClass(); c != null && c != Object.class; c = c.getSuperclass()) {
            for (Field f : c.getDeclaredFields()) {
                if (Modifier.isStatic(f.getModifiers()) || f.getType().isPrimitive()) continue;
                try {
                    f.setAccessible(true);
                    Object v = f.get(o);
                    if (v instanceof String) {
                        String str = (String) v;
                        if (str.startsWith("application/") || str.startsWith("video/")) return str;
                    } else if (v != null && !(v instanceof Uri) && !v.getClass().getName().startsWith("java.")
                            && !v.getClass().getName().startsWith("android.")) {
                        String m = findMime(v, depth - 1);
                        if (m != null) return m;
                    }
                } catch (Throwable ignored) {
                }
            }
        }
        return null;
    }

    private static String cut(String s) {
        return s.length() > 90 ? s.substring(0, 90) + "…" : s;
    }

    /** Время запуска стороннего плеера: в эти секунды «Дзен» не уходит в «картинку в картинке». */
    private static long externalLaunchAt;
    private static long externalPosition;

    static boolean externalLaunchRecent() {
        return externalLaunchAt != 0 && SystemClock.uptimeMillis() - externalLaunchAt < 6000;
    }

    private static void openExternal(final Object player, Uri uri, String mime, String why) {
        Activity activity = TvMode.resumedActivity();
        if (activity == null) return;
        View decor = activity.getWindow().peekDecorView();
        if (decor == null) return;
        // Экран видео «Дзена» (слот поверх вкладок) или — как раньше — крупное видео со звуком вне лент.
        boolean viewer = largestVideo(decor, null) >= 0.2f;
        boolean loud = volume > 0.01f && shareOf(decor, largestVideoView(decor)) >= 0.2f
                && shortsOnScreen(decor) == null && !insideTabs(decor, largestVideoView(decor));
        if (viewer && shortsIn(videoScope(decor)) != null) {
            TvLog.add("Плеер (" + why + "): «Ролики» — встроенный плеер");
            return;
        }
        if (!viewer && !loud) {
            TvLog.add("Плеер (" + why + "): видео не открыто (громкость " + Math.round(volume * 100) + "%)");
            return;
        }
        String s = uri.toString();
        long now = SystemClock.uptimeMillis();
        if (now < suppressExternalUntil && s.equals(lastExternalUri)) return;

        if (failedExternal.contains(s)) {
            TvLog.add("Плеер (" + why + "): сторонний плеер уже не смог открыть это видео — встроенный");
            return;
        }
        Intent intent = TvSettings.playerIntent(activity, uri, mime, position);
        if (intent == null) return; // выбран встроенный плеер
        TvLog.add("Плеер (" + why + "): открываю " + describe(intent) + ", " + (mime == null ? "" : mime + ", ")
                + cut(s));
        onPlayer(new Runnable() {
            @Override public void run() { invoke(pauseMethod, player); }
        });
        try {
            externalLaunchAt = SystemClock.uptimeMillis();
            externalPosition = position;
            activity.startActivity(intent);
            lastExternalUri = s;
            suppressExternalUntil = now + 15_000;
            closeViewerOnReturn = true;
        } catch (ActivityNotFoundException e) {
            TvLog.add("Плеер: приложение не найдено — " + e.getMessage());
            Toast.makeText(activity, "Нет приложения для воспроизведения видео — используется встроенный плеер",
                    Toast.LENGTH_LONG).show();
            onPlayer(new Runnable() {
                @Override public void run() { invoke(playMethod, player); }
            });
        } catch (Throwable t) {
            Log.e(TvMode.TAG, "external start", t);
            TvLog.add("Плеер: не запустился — " + t);
        }
    }

    private static String describe(Intent intent) {
        if (intent.getComponent() != null) return intent.getComponent().getPackageName();
        return Intent.ACTION_CHOOSER.equals(intent.getAction()) ? "выбор приложения" : "приложение по умолчанию";
    }

    // ---------- экран видео открылся ----------

    private static boolean viewerWasOpen;

    /**
     * Из слушателя разметки окна. «Дзен» может перенести видео из ленты на экран видео, не начиная
     * воспроизведение заново (setPlayWhenReady не вызывается), поэтому открытие экрана видео
     * отслеживается и по разметке.
     */
    static void onLayout(final View decor) {
        if (TvMode.videoViewerId == 0) return;
        View slot = decor.findViewById(TvMode.videoViewerId);
        boolean open = false;
        if (slot instanceof ViewGroup && ((ViewGroup) slot).getChildCount() > 0 && slot.isShown()) {
            open = largestVideo(decor, null) >= 0.2f;
        }
        if (open == viewerWasOpen) return;
        viewerWasOpen = open;
        if (!open) return;
        TvMode.MAIN.postDelayed(new Runnable() {
            @Override public void run() {
                try {
                    if (!viewerWasOpen) return;
                    final Object player = active.get();
                    if (player == null) {
                        TvLog.add("Экран видео открыт, плеер ещё не известен");
                        return;
                    }
                    if (shortsIn(videoScope(decor)) != null) return;
                    if (!TvSettings.useExternalPlayer(TvMode.app())) {
                        maybeFullscreen(player);
                        return;
                    }
                    onPlayer(new Runnable() {
                        @Override public void run() {
                            refreshOnPlayerThread(player);
                            resolveAndOpen(player, "экран видео");
                        }
                    });
                } catch (Throwable t) {
                    Log.e(TvMode.TAG, "viewer open", t);
                }
            }
        }, 900);
    }

    /** Возврат из стороннего плеера: закрыть экран видео в «Дзене», если он ещё открыт. */
    static void onActivityResumed(final Activity activity) {
        if (!closeViewerOnReturn) return;
        closeViewerOnReturn = false;
        suppressExternalUntil = SystemClock.uptimeMillis() + 3000;
        long away = SystemClock.uptimeMillis() - externalLaunchAt;
        if (away < 7000 && lastExternalUri != null) {
            // Сторонний плеер закрылся почти сразу — видео он открыть не смог. Продолжаем во встроенном.
            failedExternal.add(lastExternalUri);
            TvLog.add("Плеер: сторонний плеер вернулся через " + away / 1000 + " с — продолжаю во встроенном");
            Toast.makeText(activity, "Сторонний плеер не открыл видео — включён встроенный плеер", Toast.LENGTH_LONG).show();
            final Object p = active.get();
            if (p != null) onPlayer(new Runnable() {
                @Override public void run() { invoke(playMethod, p); }
            });
            return;
        }
        TvMode.MAIN.postDelayed(new Runnable() {
            @Override public void run() {
                try {
                    Object p = active.get();
                    if (p != null) onPlayer(new Runnable() {
                        @Override public void run() { Object q = active.get(); if (q != null) invoke(pauseMethod, q); }
                    });
                    View decor = activity.getWindow().peekDecorView();
                    if (decor != null && largestVideo(decor, null) >= 0.3f && !activity.isFinishing()) {
                        activity.onBackPressed();
                    }
                } catch (Throwable t) {
                    Log.e(TvMode.TAG, "close viewer", t);
                }
            }
        }, 400);
    }

    private static void invoke(Method m, Object target, Object... args) {
        if (m == null || target == null) return;
        try {
            m.invoke(target, args);
        } catch (Throwable t) {
            Log.w(TvMode.TAG, "invoke " + m.getName(), t);
        }
    }

    // ---------- встроенный плеер ----------

    /** На телевизоре ориентация не меняется, поэтому «Дзен» не переключает видео во весь экран сам. */
    private static void maybeFullscreen(Object player) {
        if (fullscreenDoneFor == player) return;
        Activity activity = TvMode.resumedActivity();
        if (activity == null) return;
        View decor = activity.getWindow().peekDecorView();
        if (decor == null || largestVideo(decor, null) < 0.2f || shortsIn(videoScope(decor)) != null) return;
        fullscreenDoneFor = player;
        Configuration cfg = new Configuration(activity.getResources().getConfiguration());
        cfg.orientation = Configuration.ORIENTATION_LANDSCAPE;
        dispatchOrientation(decor, cfg, decor.getWidth() * decor.getHeight());
    }

    private static void dispatchOrientation(View v, Configuration cfg, int windowArea) {
        if (!v.isShown()) return;
        if (VIDEO_COMPONENT.equals(v.getClass().getName())) {
            if ((long) v.getWidth() * v.getHeight() >= windowArea * 0.3f) {
                try {
                    v.dispatchConfigurationChanged(cfg);
                } catch (Throwable t) {
                    Log.w(TvMode.TAG, "fullscreen", t);
                }
            }
            return;
        }
        if (v instanceof ViewGroup) {
            ViewGroup g = (ViewGroup) v;
            for (int i = 0; i < g.getChildCount(); i++) dispatchOrientation(g.getChildAt(i), cfg, windowArea);
        }
    }

    /** Открыт плеер: видео со звуком занимает большую часть окна и это не «Ролики». */
    static boolean isPlayerMode(View root) {
        Object player = active.get();
        if (player == null) return false;
        syncRefresh(player);
        if (!playWhenReady && SystemClock.uptimeMillis() - lastPlayAt > 30 * 60_000L) return false;
        if (largestVideo(root, null) < 0.45f) return false;
        return shortsIn(videoScope(root)) == null;
    }

    /** Кнопки пульта в открытом плеере. Возвращает true, если кнопка обработана. */
    static boolean onKey(Activity activity, View root, KeyEvent event) {
        int code = event.getKeyCode();
        boolean down = event.getAction() == KeyEvent.ACTION_DOWN;
        final Object player = active.get();
        if (player == null) return false;
        switch (code) {
            case KeyEvent.KEYCODE_DPAD_LEFT:
            case KeyEvent.KEYCODE_DPAD_RIGHT:
            case KeyEvent.KEYCODE_MEDIA_REWIND:
            case KeyEvent.KEYCODE_MEDIA_FAST_FORWARD: {
                if (!down) return true;
                boolean forward = code == KeyEvent.KEYCODE_DPAD_RIGHT || code == KeyEvent.KEYCODE_MEDIA_FAST_FORWARD;
                long now = SystemClock.uptimeMillis();
                long since = now - lastSeekAt;
                if (event.getRepeatCount() > 0 && since < 200) return true;
                syncRefresh(player);
                long step = event.getRepeatCount() > 3 ? SEEK_FAST_STEP_MS : SEEK_STEP_MS;
                long base = pendingSeekTarget >= 0 && since < 1500 ? pendingSeekTarget : position;
                lastSeekAt = now;
                long target = Math.max(0, base + (forward ? step : -step));
                if (duration > 0) target = Math.min(target, Math.max(0, duration - 1000));
                pendingSeekTarget = target;
                final long seek = target;
                onPlayer(new Runnable() {
                    @Override public void run() {
                        refreshOnPlayerThread(player);
                        invoke(seekTo, player, seek);
                        position = seek;
                    }
                });
                Osd.show(root, (forward ? "\u23E9 " : "\u23EA ") + time(target) + (duration > 0 ? " / " + time(duration) : ""));
                return true;
            }
            case KeyEvent.KEYCODE_DPAD_UP:
            case KeyEvent.KEYCODE_DPAD_DOWN: {
                if (down && event.getRepeatCount() == 0) {
                    // Касание по видео (не в центре, где кнопка паузы) показывает/скрывает интерфейс плеера.
                    Rect r = new Rect();
                    View scope = videoScope(root);
                    View video = scope == null ? null : largestVideoView(scope);
                    if (video != null && video.getGlobalVisibleRect(r)) {
                        // getGlobalVisibleRect — координаты окна, у корневого view они совпадают с локальными.
                        SideRail.tap(root, r.left + r.width() * 0.5f, r.top + r.height() * 0.22f);
                    }
                }
                return true;
            }
            case KeyEvent.KEYCODE_DPAD_CENTER:
            case KeyEvent.KEYCODE_ENTER:
            case KeyEvent.KEYCODE_NUMPAD_ENTER:
            case KeyEvent.KEYCODE_MEDIA_PLAY_PAUSE: {
                if (event.getAction() == KeyEvent.ACTION_UP) {
                    syncRefresh(player);
                    final boolean pause = playWhenReady;
                    onPlayer(new Runnable() {
                        @Override public void run() {
                            refreshOnPlayerThread(player);
                            invoke(pause ? pauseMethod : playMethod, player);
                        }
                    });
                    Osd.show(root, (pause ? "\u23F8 " : "\u25B6 ") + time(position) + (duration > 0 ? " / " + time(duration) : ""));
                }
                return true;
            }
            case KeyEvent.KEYCODE_BACK: {
                if (event.getAction() != KeyEvent.ACTION_UP) return false;
                // Сначала «Назад» обрабатывает приложение (выход из полного экрана), затем, если
                // плеер ещё открыт, — ещё раз, чтобы закрыть его.
                closeAfterBack(activity, 2);
                return false;
            }
            default:
                return false;
        }
    }

    private static void closeAfterBack(final Activity activity, final int attempts) {
        if (attempts <= 0) return;
        TvMode.MAIN.postDelayed(new Runnable() {
            @Override public void run() {
                try {
                    if (activity.isFinishing() || TvMode.resumedActivity() != activity) return;
                    View root = activity.getWindow().peekDecorView();
                    if (root == null || !isPlayerMode(root) || !playWhenReady) return;
                    activity.onBackPressed();
                    closeAfterBack(activity, attempts - 1);
                } catch (Throwable t) {
                    Log.w(TvMode.TAG, "back", t);
                }
            }
        }, 650);
    }

    // ---------- поиск view ----------

    static View findShown(View v, String className) {
        if (!v.isShown()) return null;
        if (className.equals(v.getClass().getName())) return v;
        if (v instanceof ViewGroup) {
            ViewGroup g = (ViewGroup) v;
            for (int i = 0; i < g.getChildCount(); i++) {
                View f = findShown(g.getChildAt(i), className);
                if (f != null) return f;
            }
        }
        return null;
    }

    /** «Ролики» внутри view (null — нет). */
    static View shortsIn(View scope) {
        return scope == null ? null : findShown(scope, SHORTS_VIEWER);
    }

    /** «Ролики» видны на экране (вкладка «Ролики» может оставаться в иерархии за другими вкладками). */
    static View shortsOnScreen(View root) {
        View v = findShown(root, SHORTS_VIEWER);
        return v != null && shareOf(root, v) >= 0.3f ? v : null;
    }

    /** Видео внутри вкладок (лента), а не на экране видео. */
    private static boolean insideTabs(View root, View video) {
        if (video == null || TvMode.tabNavContainerId == 0) return false;
        View tabs = root.findViewById(TvMode.tabNavContainerId);
        for (View v = video; v != null; v = v.getParent() instanceof View ? (View) v.getParent() : null) {
            if (v == tabs) return true;
        }
        return false;
    }

    /** Доля окна, которую занимает видимая часть view. */
    static float shareOf(View root, View v) {
        if (v == null) return 0f;
        Rect r = new Rect();
        if (!v.getGlobalVisibleRect(r)) return 0f;
        float area = (float) root.getWidth() * root.getHeight();
        return area <= 0 ? 0f : r.width() * (float) r.height() / area;
    }

    /**
     * Где искать открытый плеер: экран видео «Дзена» открывается в слоте video_viewer_container поверх
     * вкладок. Видео в лентах (внутри вкладок) плеером не считаются. В других активити — всё окно.
     */
    static View videoScope(View root) {
        if (TvMode.videoViewerId != 0) {
            View v = root.findViewById(TvMode.videoViewerId);
            if (v != null) return v;
        }
        if (TvMode.tabNavContainerId != 0 && root.findViewById(TvMode.tabNavContainerId) != null) return null;
        return root;
    }

    /** Доля окна, которую занимает самый большой видимый SurfaceView/TextureView открытого плеера. */
    static float largestVideo(View root, View[] out) {
        View scope = videoScope(root);
        if (scope == null) return 0f;
        return shareOf(root, largestVideoView(scope));
    }

    static View largestVideoView(View root) {
        View[] best = new View[1];
        long[] bestArea = new long[1];
        findVideo(root, best, bestArea, new Rect());
        return best[0];
    }

    private static void findVideo(View v, View[] best, long[] bestArea, Rect r) {
        if (!v.isShown()) return;
        if ((v instanceof SurfaceView || v instanceof TextureView) && v.getGlobalVisibleRect(r)) {
            long a = (long) r.width() * r.height();
            if (a > bestArea[0]) {
                bestArea[0] = a;
                best[0] = v;
            }
        }
        if (v instanceof ViewGroup) {
            ViewGroup g = (ViewGroup) v;
            for (int i = 0; i < g.getChildCount(); i++) findVideo(g.getChildAt(i), best, bestArea, r);
        }
    }

    static String time(long ms) {
        long s = Math.max(0, ms / 1000);
        long h = s / 3600, m = (s % 3600) / 60, sec = s % 60;
        return h > 0 ? String.format(Locale.US, "%d:%02d:%02d", h, m, sec) : String.format(Locale.US, "%d:%02d", m, sec);
    }

    /** Подсказка поверх видео: время после перемотки, пауза. */
    static final class Osd extends Drawable {
        private static WeakReference<View> shownOn = new WeakReference<>(null);
        private static Osd current;
        private final Paint bg = new Paint(Paint.ANTI_ALIAS_FLAG);
        private final Paint fg = new Paint(Paint.ANTI_ALIAS_FLAG);
        private final float density;
        private String label = "";
        private final Runnable hide = new Runnable() {
            @Override public void run() {
                View v = shownOn.get();
                if (v instanceof ViewGroup && current != null) ((ViewGroup) v).getOverlay().remove(current);
                current = null;
            }
        };

        private Osd(float density) {
            this.density = density;
            bg.setColor(0xB0000000);
            fg.setColor(0xFFFFFFFF);
            fg.setTextSize(22 * density);
            fg.setTextAlign(Paint.Align.CENTER);
        }

        static void show(View root, String text) {
            if (!(root instanceof ViewGroup)) return;
            ViewGroup g = (ViewGroup) root;
            if (current == null || shownOn.get() != root) {
                current = new Osd(root.getResources().getDisplayMetrics().density);
                g.getOverlay().add(current);
                shownOn = new WeakReference<View>(root);
            }
            current.label = text;
            float w = current.fg.measureText(text) + 48 * current.density;
            float h = 52 * current.density;
            int cx = root.getWidth() / 2;
            int top = Math.round(root.getHeight() * 0.12f);
            current.setBounds(Math.round(cx - w / 2), top, Math.round(cx + w / 2), Math.round(top + h));
            current.invalidateSelf();
            root.invalidate();
            TvMode.MAIN.removeCallbacks(current.hide);
            TvMode.MAIN.postDelayed(current.hide, 1800);
        }

        @Override public void draw(Canvas canvas) {
            RectF r = new RectF(getBounds());
            float rad = r.height() / 2;
            canvas.drawRoundRect(r, rad, rad, bg);
            Paint.FontMetrics fm = fg.getFontMetrics();
            canvas.drawText(label, r.centerX(), r.centerY() - (fm.ascent + fm.descent) / 2, fg);
        }

        @Override public void setAlpha(int alpha) {}
        @Override public void setColorFilter(ColorFilter colorFilter) {}
        @Override public int getOpacity() { return PixelFormat.TRANSLUCENT; }
    }
}

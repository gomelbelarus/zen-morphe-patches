package app.zen.extension.tv;

import android.app.Activity;
import android.app.AlertDialog;
import android.content.ComponentName;
import android.content.Context;
import android.content.DialogInterface;
import android.content.Intent;
import android.content.SharedPreferences;
import android.content.pm.PackageManager;
import android.content.pm.ResolveInfo;
import android.net.Uri;
import android.os.Build;
import android.os.SystemClock;
import android.provider.Settings;
import android.util.Log;
import android.widget.Toast;

import java.util.ArrayList;
import java.util.Collections;
import java.util.Comparator;
import java.util.List;

/**
 * «Настройки TV» (последний пункт бокового столбца вкладок):
 * <ul>
 *   <li>плеер для видео — встроенный, «спрашивать каждый раз» или конкретное приложение (VLC, MX Player…);</li>
 *   <li>системные настройки приложения (разрешения);</li>
 *   <li>журнал TV mode — для отчёта, если что-то не работает.</li>
 * </ul>
 * Разрешения запрашиваются сами при первом запуске (см. {@link #onFirstResume(Activity)}).
 */
final class TvSettings {
    private static final String PREFS = "zen_tv_mode";
    private static final String KEY_PLAYER = "player";
    private static final String KEY_PERMISSIONS_DONE = "permissions_done";
    private static final String KEY_PERMISSIONS_ATTEMPTS = "permissions_attempts";
    private static final String KEY_PERMISSIONS_UI_SEEN = "permissions_ui_seen";
    private static final int MAX_ATTEMPTS = 3;
    static final String PLAYER_INTERNAL = "internal";
    static final String PLAYER_ASK = "ask";
    private static final int PERMISSION_REQUEST = 0x5A7;

    private static long permissionRequestAt;
    private static boolean pausedSinceRequest;
    private static boolean firstResumeScheduled;
    private static String[] lastRequested;

    private TvSettings() {}

    static SharedPreferences prefs(Context c) {
        return c.getApplicationContext().getSharedPreferences(PREFS, Context.MODE_PRIVATE);
    }

    static String player(Context c) {
        return prefs(c).getString(KEY_PLAYER, PLAYER_ASK);
    }

    static boolean useExternalPlayer(Context c) {
        return c != null && !PLAYER_INTERNAL.equals(player(c));
    }

    /** Intent для стороннего плеера или null, если выбран встроенный. */
    static Intent playerIntent(Context c, Uri uri, String mimeType, long positionMs) {
        String choice = player(c);
        if (PLAYER_INTERNAL.equals(choice)) return null;
        Intent view = new Intent(Intent.ACTION_VIEW);
        view.setDataAndType(uri, mimeType != null ? mimeType : mime(uri));
        view.putExtra("title", "Дзен");
        // Заголовки запроса, как у встроенного плеера (MX Player, Just Player, mpv, Kodi их понимают).
        String ua = System.getProperty("http.agent");
        if (ua == null || ua.isEmpty()) ua = "Mozilla/5.0 (Linux; Android " + android.os.Build.VERSION.RELEASE + ")";
        view.putExtra("headers", new String[]{"User-Agent", ua, "Referer", "https://dzen.ru/", "Origin", "https://dzen.ru"});
        android.os.Bundle h = new android.os.Bundle();
        h.putString("User-Agent", ua);
        h.putString("Referer", "https://dzen.ru/");
        view.putExtra(android.provider.Browser.EXTRA_HEADERS, h);
        view.putExtra("http-user-agent", ua);
        // Продолжить с того же места (MX Player / Just Player: position, VLC: from_start=false + position).
        if (positionMs > 3000) {
            view.putExtra("position", (int) Math.min(Integer.MAX_VALUE, positionMs));
            view.putExtra("from_start", false);
        }
        view.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
        if (!PLAYER_ASK.equals(choice)) {
            ComponentName cn = ComponentName.unflattenFromString(choice);
            if (cn != null) {
                Intent direct = new Intent(view).setComponent(cn);
                if (c.getPackageManager().resolveActivity(direct, 0) != null) return direct;
                // Плеер не принимает такой тип — пробуем общий video/*, затем без типа.
                Intent generic = new Intent(direct).setDataAndType(uri, "video/*");
                if (c.getPackageManager().resolveActivity(generic, 0) != null) return generic;
                TvLog.add("Выбранный плеер " + cn.getPackageName() + " недоступен — показываю выбор");
            }
        }
        Intent chooser = Intent.createChooser(view, "Открыть видео в…");
        chooser.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
        return chooser;
    }

    private static String mime(Uri uri) {
        String s = uri.toString().toLowerCase();
        if (s.contains(".m3u8") || s.contains("type=hls") || s.contains("/hls")) return "application/x-mpegURL";
        if (s.contains(".mpd") || s.contains("type=dash") || s.contains("/dash")) return "application/dash+xml";
        return "video/*";
    }

    /** Установленные приложения, которые умеют открывать видео по ссылке. */
    private static List<ResolveInfo> players(Context c) {
        PackageManager pm = c.getPackageManager();
        Intent probe = new Intent(Intent.ACTION_VIEW);
        probe.setDataAndType(Uri.parse("https://example.com/video.mp4"), "video/*");
        List<ResolveInfo> list = new ArrayList<>(pm.queryIntentActivities(probe, 0));
        Intent hls = new Intent(Intent.ACTION_VIEW);
        hls.setDataAndType(Uri.parse("https://example.com/video.m3u8"), "application/x-mpegURL");
        for (ResolveInfo r : pm.queryIntentActivities(hls, 0)) {
            boolean dup = false;
            for (ResolveInfo e : list) {
                if (e.activityInfo.packageName.equals(r.activityInfo.packageName)
                        && e.activityInfo.name.equals(r.activityInfo.name)) dup = true;
            }
            if (!dup) list.add(r);
        }
        String self = c.getPackageName();
        List<ResolveInfo> out = new ArrayList<>();
        for (ResolveInfo r : list) if (!self.equals(r.activityInfo.packageName)) out.add(r);
        final PackageManager fpm = pm;
        Collections.sort(out, new Comparator<ResolveInfo>() {
            @Override public int compare(ResolveInfo a, ResolveInfo b) {
                return String.valueOf(a.loadLabel(fpm)).compareToIgnoreCase(String.valueOf(b.loadLabel(fpm)));
            }
        });
        return out;
    }

    private static String playerLabel(Context c) {
        String choice = player(c);
        if (PLAYER_INTERNAL.equals(choice)) return "встроенный";
        if (PLAYER_ASK.equals(choice)) return "спрашивать каждый раз";
        ComponentName cn = ComponentName.unflattenFromString(choice);
        if (cn != null) {
            try {
                PackageManager pm = c.getPackageManager();
                return String.valueOf(pm.getActivityInfo(cn, 0).loadLabel(pm));
            } catch (Throwable ignored) {
            }
        }
        return "спрашивать каждый раз";
    }

    static void show(final Context context) {
        final Activity activity = TvMode.resumedActivity();
        if (activity == null) return;
        try {
            String[] items = {
                    "Плеер для видео: " + playerLabel(activity),
                    "Разрешения в настройках Android",
                    "Журнал TV mode (для отчёта об ошибке)",
            };
            new AlertDialog.Builder(activity, android.R.style.Theme_DeviceDefault_Dialog_Alert)
                    .setTitle("Настройки TV")
                    .setItems(items, new DialogInterface.OnClickListener() {
                        @Override public void onClick(DialogInterface dialog, int which) {
                            try {
                                if (which == 0) choosePlayer(activity);
                                else if (which == 1) openAppSettings(activity);
                                else showLog(activity);
                            } catch (Throwable t) {
                                Log.e(TvMode.TAG, "settings action", t);
                            }
                        }
                    })
                    .setNegativeButton("Закрыть", null)
                    .show();
        } catch (Throwable t) {
            Log.e(TvMode.TAG, "settings", t);
        }
    }

    private static void choosePlayer(final Activity activity) {
        final List<ResolveInfo> apps = players(activity);
        final PackageManager pm = activity.getPackageManager();
        final List<String> values = new ArrayList<>();
        List<String> labels = new ArrayList<>();
        values.add(PLAYER_ASK);
        labels.add("Спрашивать каждый раз");
        values.add(PLAYER_INTERNAL);
        labels.add("Встроенный плеер «Дзена»");
        for (ResolveInfo r : apps) {
            values.add(new ComponentName(r.activityInfo.packageName, r.activityInfo.name).flattenToString());
            labels.add(String.valueOf(r.loadLabel(pm)));
        }
        int checked = values.indexOf(player(activity));
        if (checked < 0) checked = 0;
        new AlertDialog.Builder(activity, android.R.style.Theme_DeviceDefault_Dialog_Alert)
                .setTitle(apps.isEmpty() ? "Плеер для видео (сторонние плееры не найдены)" : "Плеер для видео")
                .setSingleChoiceItems(labels.toArray(new CharSequence[0]), checked, new DialogInterface.OnClickListener() {
                    @Override public void onClick(DialogInterface dialog, int which) {
                        prefs(activity).edit().putString(KEY_PLAYER, values.get(which)).apply();
                        TvLog.add("Плеер выбран: " + values.get(which));
                        dialog.dismiss();
                    }
                })
                .setNegativeButton("Отмена", null)
                .show();
    }

    /** Опасные разрешения из манифеста «Дзена», которые ещё не выданы. */
    private static String[] missingPermissions(Activity a, boolean all) {
        List<String> wanted = new ArrayList<>();
        if (Build.VERSION.SDK_INT >= 33) {
            wanted.add("android.permission.POST_NOTIFICATIONS");
            wanted.add("android.permission.READ_MEDIA_IMAGES");
            wanted.add("android.permission.READ_MEDIA_VIDEO");
        } else {
            wanted.add("android.permission.READ_EXTERNAL_STORAGE");
        }
        wanted.add("android.permission.ACCESS_COARSE_LOCATION");
        if (all) {
            if (Build.VERSION.SDK_INT >= 33) wanted.add("android.permission.READ_MEDIA_AUDIO");
            wanted.add("android.permission.CAMERA");
            wanted.add("android.permission.RECORD_AUDIO");
        }
        List<String> declared = new ArrayList<>();
        try {
            String[] req = a.getPackageManager().getPackageInfo(a.getPackageName(), PackageManager.GET_PERMISSIONS)
                    .requestedPermissions;
            if (req != null) Collections.addAll(declared, req);
        } catch (Throwable ignored) {
        }
        List<String> missing = new ArrayList<>();
        for (String p : wanted) {
            if (!declared.isEmpty() && !declared.contains(p)) continue; // нет в манифесте — система откажет молча
            if (a.checkSelfPermission(p) != PackageManager.PERMISSION_GRANTED) missing.add(p);
        }
        return missing.toArray(new String[0]);
    }

    private static void showLog(Activity activity) {
        new AlertDialog.Builder(activity, android.R.style.Theme_DeviceDefault_Dialog_Alert)
                .setTitle("Журнал TV mode")
                .setMessage(TvLog.dump())
                .setPositiveButton("Закрыть", null)
                .show();
    }

    /**
     * Первый запуск на телевизоре: запросить разрешения (геолокация, медиа, уведомления, камера, микрофон).
     * Если запрос не дошёл до пользователя (например, «Дзен» в тот же момент показал свой запрос), он
     * повторяется при следующих запусках, но не больше {@link #MAX_ATTEMPTS} раз. Если телевизор вообще
     * не показывает окно разрешений — предлагается открыть настройки приложения.
     */
    static void onFirstResume(final Activity activity) {
        final SharedPreferences p = prefs(activity);
        if (p.getBoolean(KEY_PERMISSIONS_DONE, false)) return;
        // Итог прошлого запроса: каждое разрешение выдано или пользователь его видел и отказал.
        if (lastRequested != null && pausedSinceRequest) {
            p.edit().putBoolean(KEY_PERMISSIONS_UI_SEEN, true).apply();
            boolean answered = true;
            for (String perm : lastRequested) {
                if (activity.checkSelfPermission(perm) != PackageManager.PERMISSION_GRANTED
                        && !activity.shouldShowRequestPermissionRationale(perm)) answered = false;
            }
            lastRequested = null;
            if (answered) {
                p.edit().putBoolean(KEY_PERMISSIONS_DONE, true).apply();
                TvLog.add("Разрешения: запрос показан");
                return;
            }
        }
        if (firstResumeScheduled || lastRequested != null) return;
        firstResumeScheduled = true;
        TvMode.MAIN.postDelayed(new Runnable() {
            @Override public void run() {
                firstResumeScheduled = false;
                try {
                    if (activity.isFinishing() || TvMode.resumedActivity() != activity) return;
                    String[] missing = missingPermissions(activity, true);
                    int attempts = p.getInt(KEY_PERMISSIONS_ATTEMPTS, 0);
                    if (missing.length == 0 || attempts >= MAX_ATTEMPTS) {
                        p.edit().putBoolean(KEY_PERMISSIONS_DONE, true).apply();
                        return;
                    }
                    p.edit().putInt(KEY_PERMISSIONS_ATTEMPTS, attempts + 1).apply();
                    request(activity, missing, attempts + 1 >= 2 && !p.getBoolean(KEY_PERMISSIONS_UI_SEEN, false));
                } catch (Throwable t) {
                    Log.e(TvMode.TAG, "permissions", t);
                }
            }
        }, 3000);
    }

    private static void request(final Activity activity, String[] missing, final boolean offerSettings) {
        permissionRequestAt = SystemClock.uptimeMillis();
        pausedSinceRequest = false;
        lastRequested = missing;
        TvLog.add("Разрешения: запрашиваю " + missing.length);
        activity.requestPermissions(missing, PERMISSION_REQUEST);
        // Некоторые телевизоры не показывают системное окно разрешений: активити не уходит на паузу.
        TvMode.MAIN.postDelayed(new Runnable() {
            @Override public void run() {
                try {
                    if (pausedSinceRequest || activity.isFinishing()) return;
                    lastRequested = null; // окно не появилось — повторим при следующем запуске
                    TvLog.add("Разрешения: окно не появилось");
                    if (!offerSettings) return;
                    prefs(activity).edit().putBoolean(KEY_PERMISSIONS_DONE, true).apply();
                    new AlertDialog.Builder(activity, android.R.style.Theme_DeviceDefault_Dialog_Alert)
                            .setTitle("Разрешения")
                            .setMessage("Телевизор не показал окно разрешений. Разрешения (геолокация, медиа, "
                                    + "уведомления) можно выдать в настройках приложения.")
                            .setPositiveButton("Открыть настройки", new DialogInterface.OnClickListener() {
                                @Override public void onClick(DialogInterface dialog, int which) {
                                    openAppSettings(activity);
                                }
                            })
                            .setNegativeButton("Не сейчас", null)
                            .show();
                } catch (Throwable t) {
                    Log.e(TvMode.TAG, "permissions check", t);
                }
            }
        }, 1500);
    }

    static void onActivityPaused() {
        if (permissionRequestAt != 0 && SystemClock.uptimeMillis() - permissionRequestAt < 1500) pausedSinceRequest = true;
    }

    static void openAppSettings(Activity a) {
        try {
            Intent i = new Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS,
                    Uri.fromParts("package", a.getPackageName(), null));
            i.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
            a.startActivity(i);
        } catch (Throwable t) {
            Toast.makeText(a, "Не удалось открыть настройки приложения", Toast.LENGTH_LONG).show();
        }
    }
}

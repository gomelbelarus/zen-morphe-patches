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
 *   <li>запрос разрешений (геолокация, медиа, уведомления, камера, микрофон);</li>
 *   <li>системные настройки приложения — если телевизор не показывает окно разрешений.</li>
 * </ul>
 */
final class TvSettings {
    private static final String PREFS = "zen_tv_mode";
    private static final String KEY_PLAYER = "player";
    private static final String KEY_PERMISSIONS_ASKED = "permissions_asked";
    static final String PLAYER_INTERNAL = "internal";
    static final String PLAYER_ASK = "ask";
    private static final int PERMISSION_REQUEST = 0x5A7;

    private static long permissionRequestAt;
    private static boolean pausedSinceRequest;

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
    static Intent playerIntent(Context c, Uri uri) {
        String choice = player(c);
        if (PLAYER_INTERNAL.equals(choice)) return null;
        Intent view = new Intent(Intent.ACTION_VIEW);
        view.setDataAndType(uri, mime(uri));
        view.putExtra("title", "Дзен");
        view.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
        if (!PLAYER_ASK.equals(choice)) {
            ComponentName cn = ComponentName.unflattenFromString(choice);
            if (cn != null) {
                Intent direct = new Intent(view).setComponent(cn);
                if (c.getPackageManager().resolveActivity(direct, 0) != null) return direct;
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
                    "Запросить разрешения (геолокация, медиа, уведомления…)",
                    "Разрешения в настройках Android",
            };
            new AlertDialog.Builder(activity, android.R.style.Theme_DeviceDefault_Dialog_Alert)
                    .setTitle("Настройки TV")
                    .setItems(items, new DialogInterface.OnClickListener() {
                        @Override public void onClick(DialogInterface dialog, int which) {
                            try {
                                if (which == 0) choosePlayer(activity);
                                else if (which == 1) requestPermissions(activity, true);
                                else openAppSettings(activity);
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
        List<String> missing = new ArrayList<>();
        for (String p : wanted) {
            if (a.checkSelfPermission(p) != PackageManager.PERMISSION_GRANTED) missing.add(p);
        }
        return missing.toArray(new String[0]);
    }

    static void requestPermissions(Activity activity, boolean all) {
        String[] missing = missingPermissions(activity, all);
        if (missing.length == 0) {
            if (all) Toast.makeText(activity, "Все разрешения уже выданы", Toast.LENGTH_SHORT).show();
            return;
        }
        permissionRequestAt = SystemClock.uptimeMillis();
        pausedSinceRequest = false;
        activity.requestPermissions(missing, PERMISSION_REQUEST);
        // Некоторые телевизоры не показывают системное окно разрешений: тогда активити не уходит
        // на паузу, и мы открываем системные настройки приложения.
        final Activity a = activity;
        final boolean explicit = all;
        TvMode.MAIN.postDelayed(new Runnable() {
            @Override public void run() {
                try {
                    if (pausedSinceRequest || a.isFinishing()) return;
                    if (missingPermissions(a, explicit).length == 0) return;
                    if (explicit) {
                        Toast.makeText(a, "Телевизор не показал окно разрешений — откройте «Разрешения» в настройках",
                                Toast.LENGTH_LONG).show();
                        openAppSettings(a);
                    }
                } catch (Throwable t) {
                    Log.e(TvMode.TAG, "permissions check", t);
                }
            }
        }, 1500);
    }

    /** Первый запуск на телевизоре: один раз спросить основные разрешения. */
    static void onFirstResume(final Activity activity) {
        final SharedPreferences p = prefs(activity);
        if (p.getBoolean(KEY_PERMISSIONS_ASKED, false)) return;
        TvMode.MAIN.postDelayed(new Runnable() {
            @Override public void run() {
                if (activity.isFinishing() || TvMode.resumedActivity() != activity) return;
                p.edit().putBoolean(KEY_PERMISSIONS_ASKED, true).apply();
                try {
                    requestPermissions(activity, false);
                } catch (Throwable t) {
                    Log.e(TvMode.TAG, "permissions", t);
                }
            }
        }, 4000);
    }

    static void onActivityPaused() {
        if (permissionRequestAt != 0) pausedSinceRequest = true;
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

// SPDX-License-Identifier: GPL-3.0-or-later

package dev.idroid.panel;

import android.content.Context;
import android.content.SharedPreferences;
import android.os.Handler;
import android.os.Looper;
import android.os.Process;
import android.util.Log;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.function.Consumer;

/**
 * Optional root (su) tweaks for Samsung Exynos / Xclipse devices and immersive full-screen:
 * hiding Android status/navigation bars, disabling edge back gestures while iDroid is in the
 * foreground, and boosting Xclipse GPU clocks / gpu-host thread priorities.
 *
 * <p>Original system and sysfs values are saved in {@link #STATE_PREFS} before modification and
 * restored when leaving iDroid or turning a tweak off.
 */
final class RootTweaks {
    private static final String TAG = "iDroidRoot";

    static final String PREF_HIDE_BARS = "root_hide_bars";
    static final String PREF_BLOCK_GESTURES = "root_block_gestures";
    static final String PREF_GPU_BOOST = "root_xclipse_gpu_boost";

    private static final String STATE_PREFS = "root_tweaks_state";
    private static final String ACTIVE_BARS = "active_bars";
    private static final String ORIG_POLICY_CONTROL = "orig_policy_control";
    private static final String ORIG_GESTURE_HINT = "orig_gesture_hint";

    private static final String ACTIVE_GESTURES = "active_gestures";
    private static final String ORIG_BACK_LEFT = "orig_back_left";
    private static final String ORIG_BACK_RIGHT = "orig_back_right";

    private static final String ACTIVE_GPU = "active_gpu";
    private static final String ORIG_GPU_MIN_CLOCK = "orig_gpu_min_clock";
    private static final String ORIG_SGPU_IFPO = "orig_sgpu_ifpo";

    private static final long SU_TIMEOUT_MS = 4000L;

    private static final ExecutorService EXEC = Executors.newSingleThreadExecutor(r -> {
        Thread t = new Thread(r, "idroid-root-tweaks");
        t.setDaemon(true);
        return t;
    });

    private RootTweaks() {}

    static boolean isHideBars(Context c) {
        return panelPrefs(c).getBoolean(PREF_HIDE_BARS, false);
    }

    static boolean isBlockGestures(Context c) {
        return panelPrefs(c).getBoolean(PREF_BLOCK_GESTURES, false);
    }

    static boolean isGpuBoost(Context c) {
        return panelPrefs(c).getBoolean(PREF_GPU_BOOST, false);
    }

    static void setHideBars(Context c, boolean enabled) {
        panelPrefs(c).edit().putBoolean(PREF_HIDE_BARS, enabled).apply();
        if (!enabled) {
            Context app = c.getApplicationContext();
            EXEC.execute(() -> restoreBars(app));
        }
    }

    static void setBlockGestures(Context c, boolean enabled) {
        panelPrefs(c).edit().putBoolean(PREF_BLOCK_GESTURES, enabled).apply();
        if (!enabled) {
            Context app = c.getApplicationContext();
            EXEC.execute(() -> restoreGestures(app));
        }
    }

    static void setGpuBoost(Context c, boolean enabled) {
        panelPrefs(c).edit().putBoolean(PREF_GPU_BOOST, enabled).apply();
        if (!enabled) {
            Context app = c.getApplicationContext();
            EXEC.execute(() -> restoreGpu(app));
        }
    }

    static void checkRootAsync(Context c, Consumer<Boolean> callback) {
        Handler main = new Handler(Looper.getMainLooper());
        EXEC.execute(() -> {
            String out = su("id");
            boolean granted = out != null && out.contains("uid=0");
            main.post(() -> callback.accept(granted));
        });
    }

    static void onForeground(Context c) {
        final boolean hideBars = isHideBars(c);
        final boolean blockGestures = isBlockGestures(c);
        final boolean gpuBoost = isGpuBoost(c);
        if (!hideBars && !blockGestures && !gpuBoost) return;
        final Context app = c.getApplicationContext();
        final String pkg = app.getPackageName();
        final int uid = Process.myUid();
        EXEC.execute(() -> {
            if (hideBars) applyBars(app, pkg);
            if (blockGestures) applyGestures(app);
            if (gpuBoost) applyGpu(app, uid);
        });
    }

    static void onBackground(Context c) {
        final Context app = c.getApplicationContext();
        final SharedPreferences state = statePrefs(app);
        if (!state.getBoolean(ACTIVE_BARS, false)
                && !state.getBoolean(ACTIVE_GESTURES, false)
                && !state.getBoolean(ACTIVE_GPU, false)) {
            return;
        }
        EXEC.execute(() -> {
            restoreGpu(app);
            restoreGestures(app);
            restoreBars(app);
        });
    }

    private static SharedPreferences panelPrefs(Context c) {
        return c.getSharedPreferences("panel", Context.MODE_PRIVATE);
    }

    private static SharedPreferences statePrefs(Context c) {
        return c.getSharedPreferences(STATE_PREFS, Context.MODE_PRIVATE);
    }

    private static void applyBars(Context app, String pkg) {
        SharedPreferences state = statePrefs(app);
        if (!state.getBoolean(ACTIVE_BARS, false)) {
            String policy = su("settings get global policy_control");
            String hint = su("settings get global navigation_bar_gesture_hint");
            if (policy == null && hint == null) return;
            state.edit()
                    .putBoolean(ACTIVE_BARS, true)
                    .putString(ORIG_POLICY_CONTROL, normalizeSetting(policy))
                    .putString(ORIG_GESTURE_HINT, normalizeSetting(hint))
                    .apply();
        }
        su("settings put global policy_control " + shellQuote("immersive.full=" + pkg)
                + "; settings put global navigation_bar_gesture_hint 0");
    }

    private static void restoreBars(Context app) {
        SharedPreferences state = statePrefs(app);
        if (!state.getBoolean(ACTIVE_BARS, false)) return;
        String policy = state.getString(ORIG_POLICY_CONTROL, "");
        String hint = state.getString(ORIG_GESTURE_HINT, "");
        String cmd = restoreSettingCmd("global", "policy_control", policy)
                + "; " + restoreSettingCmd("global", "navigation_bar_gesture_hint", hint);
        if (su(cmd) != null) {
            state.edit()
                    .remove(ACTIVE_BARS)
                    .remove(ORIG_POLICY_CONTROL)
                    .remove(ORIG_GESTURE_HINT)
                    .apply();
        }
    }

    private static void applyGestures(Context app) {
        SharedPreferences state = statePrefs(app);
        if (!state.getBoolean(ACTIVE_GESTURES, false)) {
            String left = su("settings get secure back_gesture_inset_scale_left");
            String right = su("settings get secure back_gesture_inset_scale_right");
            if (left == null && right == null) return;
            state.edit()
                    .putBoolean(ACTIVE_GESTURES, true)
                    .putString(ORIG_BACK_LEFT, normalizeSetting(left))
                    .putString(ORIG_BACK_RIGHT, normalizeSetting(right))
                    .apply();
        }
        su("settings put secure back_gesture_inset_scale_left 0"
                + "; settings put secure back_gesture_inset_scale_right 0");
    }

    private static void restoreGestures(Context app) {
        SharedPreferences state = statePrefs(app);
        if (!state.getBoolean(ACTIVE_GESTURES, false)) return;
        String left = state.getString(ORIG_BACK_LEFT, "");
        String right = state.getString(ORIG_BACK_RIGHT, "");
        String cmd = restoreSettingCmd("secure", "back_gesture_inset_scale_left", left)
                + "; " + restoreSettingCmd("secure", "back_gesture_inset_scale_right", right);
        if (su(cmd) != null) {
            state.edit()
                    .remove(ACTIVE_GESTURES)
                    .remove(ORIG_BACK_LEFT)
                    .remove(ORIG_BACK_RIGHT)
                    .apply();
        }
    }

    private static void applyGpu(Context app, int uid) {
        SharedPreferences state = statePrefs(app);
        if (!state.getBoolean(ACTIVE_GPU, false)) {
            String orig = su("if [ -r /sys/kernel/gpu/gpu_min_clock ]; then cat /sys/kernel/gpu/gpu_min_clock; fi; "
                    + "echo ---; "
                    + "if [ -r /sys/kernel/gpu/sgpu_ifpo_disable ]; then cat /sys/kernel/gpu/sgpu_ifpo_disable; fi");
            if (orig == null) return;
            String[] parts = orig.split("---", -1);
            String origMin = parts.length > 0 ? parts[0].trim() : "";
            String origIfpo = parts.length > 1 ? parts[1].trim() : "";
            state.edit()
                    .putBoolean(ACTIVE_GPU, true)
                    .putString(ORIG_GPU_MIN_CLOCK, origMin)
                    .putString(ORIG_SGPU_IFPO, origIfpo)
                    .apply();
        }
        String script = ""
                + "if [ -w /sys/kernel/gpu/sgpu_ifpo_disable ]; then echo 1 > /sys/kernel/gpu/sgpu_ifpo_disable 2>/dev/null; fi; "
                + "if [ -w /sys/kernel/gpu/gpu_min_clock ] && [ -r /sys/kernel/gpu/gpu_max_clock ]; then "
                + "  max=$(cat /sys/kernel/gpu/gpu_max_clock 2>/dev/null); "
                + "  if [ -n \"$max\" ] && [ \"$max\" -gt 0 ] 2>/dev/null; then "
                + "    target=$((max * 3 / 4)); "
                + "    best=0; "
                + "    if [ -r /sys/kernel/gpu/gpu_freq_table ]; then "
                + "      for f in $(cat /sys/kernel/gpu/gpu_freq_table 2>/dev/null); do "
                + "        if [ \"$f\" -le \"$target\" ] 2>/dev/null && [ \"$f\" -gt \"$best\" ] 2>/dev/null; then best=$f; fi; "
                + "      done; "
                + "    fi; "
                + "    if [ \"$best\" -gt 0 ] 2>/dev/null; then target=$best; fi; "
                + "    echo \"$target\" > /sys/kernel/gpu/gpu_min_clock 2>/dev/null; "
                + "  fi; "
                + "fi; "
                + "for p in /proc/[0-9]*; do "
                + "  [ -r \"$p/cmdline\" ] || continue; "
                + "  u=$(stat -c %u \"$p\" 2>/dev/null); "
                + "  [ \"$u\" = \"" + uid + "\" ] || continue; "
                + "  case \"$(tr '\\0' ' ' < \"$p/cmdline\" 2>/dev/null)\" in *libgpuhost.so*) "
                + "    for t in \"$p/task\"/*; do "
                + "      c=$(cat \"$t/comm\" 2>/dev/null); "
                + "      case \"$c\" in m2v-submit*|m2v-complete*|gpu-service*|display-link*|reims-vgpu.wind*) "
                + "        tid=${t##*/}; renice -n -16 -p \"$tid\" >/dev/null 2>&1 || true;; "
                + "      esac; "
                + "    done;; "
                + "  esac; "
                + "done";
        su(script);
    }

    private static void restoreGpu(Context app) {
        SharedPreferences state = statePrefs(app);
        if (!state.getBoolean(ACTIVE_GPU, false)) return;
        String origMin = state.getString(ORIG_GPU_MIN_CLOCK, "");
        String origIfpo = state.getString(ORIG_SGPU_IFPO, "");
        StringBuilder cmd = new StringBuilder();
        if (!origMin.isEmpty()) {
            cmd.append("if [ -w /sys/kernel/gpu/gpu_min_clock ]; then echo ")
                    .append(shellQuote(origMin))
                    .append(" > /sys/kernel/gpu/gpu_min_clock 2>/dev/null; fi; ");
        }
        if (!origIfpo.isEmpty()) {
            cmd.append("if [ -w /sys/kernel/gpu/sgpu_ifpo_disable ]; then echo ")
                    .append(shellQuote(origIfpo))
                    .append(" > /sys/kernel/gpu/sgpu_ifpo_disable 2>/dev/null; fi");
        }
        boolean ok = cmd.length() == 0 || su(cmd.toString()) != null;
        if (ok) {
            state.edit()
                    .remove(ACTIVE_GPU)
                    .remove(ORIG_GPU_MIN_CLOCK)
                    .remove(ORIG_SGPU_IFPO)
                    .apply();
        }
    }

    private static String normalizeSetting(String raw) {
        if (raw == null) return "";
        String t = raw.trim();
        return "null".equals(t) ? "" : t;
    }

    private static String restoreSettingCmd(String namespace, String key, String orig) {
        if (orig == null || orig.isEmpty()) {
            return "settings delete " + namespace + " " + key;
        }
        return "settings put " + namespace + " " + key + " " + shellQuote(orig);
    }

    private static String shellQuote(String s) {
        return "'" + s.replace("'", "'\\''") + "'";
    }

    private static String su(String script) {
        Process proc = null;
        try {
            proc = new ProcessBuilder("su", "-c", script)
                    .redirectErrorStream(true)
                    .start();
            ByteArrayOutputStream out = new ByteArrayOutputStream();
            byte[] buf = new byte[1024];
            try (InputStream in = proc.getInputStream()) {
                int n;
                while ((n = in.read(buf)) != -1) {
                    out.write(buf, 0, n);
                }
            }
            if (!proc.waitFor(SU_TIMEOUT_MS, TimeUnit.MILLISECONDS)) {
                proc.destroyForcibly();
                return null;
            }
            if (proc.exitValue() != 0) {
                return null;
            }
            return out.toString(StandardCharsets.UTF_8.name()).trim();
        } catch (IOException e) {
            Log.w(TAG, "su failed", e);
            return null;
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            return null;
        } finally {
            if (proc != null) proc.destroy();
        }
    }
}

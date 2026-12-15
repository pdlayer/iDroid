// SPDX-License-Identifier: GPL-3.0-or-later

package dev.idroid.panel;

import android.app.Activity;
import android.app.ActivityManager;
import android.content.Context;
import android.content.SharedPreferences;
import android.os.Handler;
import android.os.Looper;
import android.util.Log;

import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.TimeUnit;
import java.util.function.Consumer;

/**
 * Optional root (su) tweaks for Samsung One UI (Android 15-17) and Exynos / Xclipse GPUs:
 * - Hiding Samsung's gesture hint pill via One UI RRO overlay + navigation_bar_gesture_hint
 * - Disabling left/right Android back edge gestures (-1 inset scale) while iDroid is active
 * - App Pinning (Lock Task Mode) to block notification shade pull-down & system nav gestures
 * - Exynos / Xclipse sgpu boost (disable IFPO, raise gpu_min_clock, renice gpu-host threads)
 *
 * <p>Original system and sysfs values are saved in {@link #STATE_PREFS} before modification and
 * restored when leaving iDroid or turning a tweak off.
 */
final class RootTweaks {
    private static final String TAG = "iDroidRoot";

    static final String PREF_HIDE_BARS = "root_hide_bars";
    static final String PREF_BLOCK_GESTURES = "root_block_gestures";
    static final String PREF_LOCK_TASK = "root_lock_task";
    static final String PREF_GPU_BOOST = "root_xclipse_gpu_boost";

    private static final String STATE_PREFS = "root_tweaks_state";
    private static final String ACTIVE_BARS = "active_bars";
    private static final String ORIG_GESTURE_HINT = "orig_gesture_hint";
    private static final String ORIG_GESTURE_WHILE_HIDDEN = "orig_gesture_while_hidden";
    private static final String ORIG_BOTTOM_INSET = "orig_bottom_inset";

    private static final String ACTIVE_GESTURES = "active_gestures";
    private static final String ORIG_BACK_LEFT = "orig_back_left";
    private static final String ORIG_BACK_RIGHT = "orig_back_right";
    private static final String ORIG_GAME_EDGESCREEN = "orig_game_edgescreen";

    private static final String ACTIVE_LOCK_TASK = "active_lock_task";
    private static final String ORIG_LOCK_TO_APP = "orig_lock_to_app";
    private static final String ORIG_LOCK_TO_APP_EXIT = "orig_lock_to_app_exit";

    private static final String ACTIVE_GPU = "active_gpu";
    private static final String ORIG_GPU_MIN_CLOCK = "orig_gpu_min_clock";
    private static final String ORIG_SGPU_IFPO = "orig_sgpu_ifpo";
    private static final String ORIG_GPU_GOVERNOR = "orig_gpu_governor";
    private static final String ORIG_CPU_MAX_FREQS = "orig_cpu_max_freqs";

    private static final long SU_TIMEOUT_MS = 4000L;
    private static final long HEARTBEAT_SEC = 4L;

    private static final ScheduledExecutorService EXEC = Executors.newSingleThreadScheduledExecutor(r -> {
        Thread t = new Thread(r, "idroid-root-tweaks");
        t.setDaemon(true);
        return t;
    });

    private static volatile String lastStatus = "Not checked";
    private static volatile String lastGpuDiag = "";
    private static volatile boolean lockTaskAttemptedThisSession = false;
    private static ScheduledFuture<?> gpuHeartbeat = null;

    private RootTweaks() {}

    static boolean isHideBars(Context c) {
        return panelPrefs(c).getBoolean(PREF_HIDE_BARS, false);
    }

    static boolean isBlockGestures(Context c) {
        return panelPrefs(c).getBoolean(PREF_BLOCK_GESTURES, false);
    }

    static boolean isLockTask(Context c) {
        return panelPrefs(c).getBoolean(PREF_LOCK_TASK, false);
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

    static void setLockTask(Context c, boolean enabled) {
        panelPrefs(c).edit().putBoolean(PREF_LOCK_TASK, enabled).apply();
        lockTaskAttemptedThisSession = false;
        if (!enabled) {
            Context app = c.getApplicationContext();
            EXEC.execute(() -> restoreLockTask(app));
        }
    }

    static void setGpuBoost(Context c, boolean enabled) {
        panelPrefs(c).edit().putBoolean(PREF_GPU_BOOST, enabled).apply();
        if (!enabled) {
            lastGpuDiag = "";
            Context app = c.getApplicationContext();
            EXEC.execute(() -> {
                cancelHeartbeatLocked();
                restoreGpu(app);
            });
        }
    }

    static void resetLockTaskSession() {
        lockTaskAttemptedThisSession = false;
    }

    static String getStatusSummary(Context c) {
        String base = lastStatus;
        String gpu = lastGpuDiag;
        if (gpu != null && !gpu.isEmpty()) {
            return base + "\n" + gpu;
        }
        return base;
    }

    static void checkRootAsync(Context c, Consumer<Boolean> callback) {
        Handler main = new Handler(Looper.getMainLooper());
        EXEC.execute(() -> {
            String bin = findSuBinary();
            SuResult res = runSu(bin, "id");
            boolean granted = res.ok && res.output.contains("uid=0");
            if (granted) {
                lastStatus = "Granted (uid=0, " + bin + ")";
            } else if (res.error != null) {
                lastStatus = "Denied (" + bin + ": " + res.error + ")";
            } else {
                lastStatus = "Denied (" + bin + " exit=" + res.exitCode + ")";
            }
            main.post(() -> callback.accept(granted));
        });
    }

    static void checkStatusAsync(Context c, Consumer<String> callback) {
        final Context app = c.getApplicationContext();
        Handler main = new Handler(Looper.getMainLooper());
        EXEC.execute(() -> {
            String bin = findSuBinary();
            SuResult res = runSu(bin, "id");
            if (res.ok && res.output.contains("uid=0")) {
                lastStatus = "Granted (uid=0, " + bin + ")";
            } else if (res.error != null) {
                lastStatus = "Unavailable (" + bin + ": " + res.error + ")";
            } else {
                lastStatus = "Denied (" + bin + " exit=" + res.exitCode + ")";
            }
            String summary = getStatusSummary(app);
            main.post(() -> callback.accept(summary));
        });
    }

    static void maybeStartLockTask(Activity activity) {
        if (!isLockTask(activity) || lockTaskAttemptedThisSession) return;
        ActivityManager am = activity.getSystemService(ActivityManager.class);
        if (am != null && am.getLockTaskModeState() != ActivityManager.LOCK_TASK_MODE_NONE) {
            return;
        }
        lockTaskAttemptedThisSession = true;
        final Context app = activity.getApplicationContext();
        Handler main = new Handler(Looper.getMainLooper());
        EXEC.execute(() -> {
            applyLockTaskSetting(app);
            main.post(() -> {
                if (!activity.isFinishing() && !activity.isDestroyed() && isLockTask(activity)) {
                    try {
                        activity.startLockTask();
                    } catch (Throwable t) {
                        Log.w(TAG, "startLockTask failed", t);
                    }
                }
            });
        });
    }

    static void stopLockTaskIfNeeded(Activity activity) {
        ActivityManager am = activity.getSystemService(ActivityManager.class);
        if (am == null || am.getLockTaskModeState() == ActivityManager.LOCK_TASK_MODE_NONE) {
            return;
        }
        try {
            activity.stopLockTask();
        } catch (Throwable t) {
            Log.w(TAG, "stopLockTask failed", t);
        }
    }

    static void onForeground(Context c) {
        final boolean hideBars = isHideBars(c);
        final boolean blockGestures = isBlockGestures(c);
        final boolean lockTask = isLockTask(c);
        final boolean gpuBoost = isGpuBoost(c);
        if (!hideBars && !blockGestures && !lockTask && !gpuBoost) return;
        final Context app = c.getApplicationContext();
        final int uid = android.os.Process.myUid();
        EXEC.execute(() -> {
            if (hideBars) applyBars(app);
            if (blockGestures) applyGestures(app);
            if (lockTask) applyLockTaskSetting(app);
            if (gpuBoost) {
                applyGpu(app, uid);
                startHeartbeatLocked(app, uid);
            }
        });
    }

    static void onBackground(Context c) {
        final Context app = c.getApplicationContext();
        final SharedPreferences state = statePrefs(app);
        EXEC.execute(() -> {
            cancelHeartbeatLocked();
            if (!state.getBoolean(ACTIVE_BARS, false)
                    && !state.getBoolean(ACTIVE_GESTURES, false)
                    && !state.getBoolean(ACTIVE_LOCK_TASK, false)
                    && !state.getBoolean(ACTIVE_GPU, false)) {
                return;
            }
            restoreGpu(app);
            restoreLockTask(app);
            restoreGestures(app);
            restoreBars(app);
        });
    }

    private static void startHeartbeatLocked(Context app, int uid) {
        if (gpuHeartbeat != null && !gpuHeartbeat.isDone()) return;
        gpuHeartbeat = EXEC.scheduleWithFixedDelay(() -> {
            if (!isGpuBoost(app)) {
                cancelHeartbeatLocked();
                return;
            }
            applyGpu(app, uid);
        }, HEARTBEAT_SEC, HEARTBEAT_SEC, TimeUnit.SECONDS);
    }

    private static void cancelHeartbeatLocked() {
        if (gpuHeartbeat != null) {
            gpuHeartbeat.cancel(false);
            gpuHeartbeat = null;
        }
    }

    private static SharedPreferences panelPrefs(Context c) {
        return c.getSharedPreferences("panel", Context.MODE_PRIVATE);
    }

    private static SharedPreferences statePrefs(Context c) {
        return c.getSharedPreferences(STATE_PREFS, Context.MODE_PRIVATE);
    }

    private static void applyBars(Context app) {
        SharedPreferences state = statePrefs(app);
        if (!state.getBoolean(ACTIVE_BARS, false)) {
            String hint = su("settings get global navigation_bar_gesture_hint");
            String whileHidden = su("settings get global navigation_bar_gesture_while_hidden");
            String bottomScale = su("settings get global bottom_gesture_inset_scale");
            if (hint == null && whileHidden == null && bottomScale == null) return;
            state.edit()
                    .putBoolean(ACTIVE_BARS, true)
                    .putString(ORIG_GESTURE_HINT, normalizeSetting(hint))
                    .putString(ORIG_GESTURE_WHILE_HIDDEN, normalizeSetting(whileHidden))
                    .putString(ORIG_BOTTOM_INSET, normalizeSetting(bottomScale))
                    .apply();
        }
        su("settings put global navigation_bar_gesture_hint 0"
                + "; settings put global navigation_bar_gesture_while_hidden 0"
                + "; settings put global bottom_gesture_inset_scale 0.0");
    }

    private static void restoreBars(Context app) {
        SharedPreferences state = statePrefs(app);
        if (!state.getBoolean(ACTIVE_BARS, false)) return;
        String hint = state.getString(ORIG_GESTURE_HINT, "");
        String whileHidden = state.getString(ORIG_GESTURE_WHILE_HIDDEN, "");
        String bottomScale = state.getString(ORIG_BOTTOM_INSET, "");
        String cmd = restoreSettingCmd("global", "navigation_bar_gesture_hint", hint)
                + "; " + restoreSettingCmd("global", "navigation_bar_gesture_while_hidden", whileHidden)
                + "; " + restoreSettingCmd("global", "bottom_gesture_inset_scale", bottomScale);
        if (su(cmd) != null) {
            state.edit()
                    .remove(ACTIVE_BARS)
                    .remove(ORIG_GESTURE_HINT)
                    .remove(ORIG_GESTURE_WHILE_HIDDEN)
                    .remove(ORIG_BOTTOM_INSET)
                    .apply();
        }
    }

    private static void applyGestures(Context app) {
        SharedPreferences state = statePrefs(app);
        if (!state.getBoolean(ACTIVE_GESTURES, false)) {
            String left = su("settings get secure back_gesture_inset_scale_left");
            String right = su("settings get secure back_gesture_inset_scale_right");
            String gameLock = su("settings get secure game_edgescreen_touch_lock");
            if (left == null && right == null && gameLock == null) return;
            state.edit()
                    .putBoolean(ACTIVE_GESTURES, true)
                    .putString(ORIG_BACK_LEFT, normalizeSetting(left))
                    .putString(ORIG_BACK_RIGHT, normalizeSetting(right))
                    .putString(ORIG_GAME_EDGESCREEN, normalizeSetting(gameLock))
                    .apply();
        }
        su("settings put secure back_gesture_inset_scale_left -1"
                + "; settings put secure back_gesture_inset_scale_right -1"
                + "; settings put secure game_edgescreen_touch_lock 1");
    }

    private static void restoreGestures(Context app) {
        SharedPreferences state = statePrefs(app);
        if (!state.getBoolean(ACTIVE_GESTURES, false)) return;
        String left = state.getString(ORIG_BACK_LEFT, "");
        String right = state.getString(ORIG_BACK_RIGHT, "");
        String gameLock = state.getString(ORIG_GAME_EDGESCREEN, "");
        String cmd = restoreSettingCmd("secure", "back_gesture_inset_scale_left", left)
                + "; " + restoreSettingCmd("secure", "back_gesture_inset_scale_right", right)
                + "; " + restoreSettingCmd("secure", "game_edgescreen_touch_lock", gameLock);
        if (su(cmd) != null) {
            state.edit()
                    .remove(ACTIVE_GESTURES)
                    .remove(ORIG_BACK_LEFT)
                    .remove(ORIG_BACK_RIGHT)
                    .remove(ORIG_GAME_EDGESCREEN)
                    .apply();
        }
    }

    private static void applyLockTaskSetting(Context app) {
        SharedPreferences state = statePrefs(app);
        if (!state.getBoolean(ACTIVE_LOCK_TASK, false)) {
            String enabled = su("settings get secure lock_to_app_enabled");
            String exitLocked = su("settings get secure lock_to_app_exit_locked");
            if (enabled == null && exitLocked == null) return;
            state.edit()
                    .putBoolean(ACTIVE_LOCK_TASK, true)
                    .putString(ORIG_LOCK_TO_APP, normalizeSetting(enabled))
                    .putString(ORIG_LOCK_TO_APP_EXIT, normalizeSetting(exitLocked))
                    .apply();
        }
        su("settings put secure lock_to_app_enabled 1; settings put secure lock_to_app_exit_locked 0");
    }

    private static void restoreLockTask(Context app) {
        SharedPreferences state = statePrefs(app);
        if (!state.getBoolean(ACTIVE_LOCK_TASK, false)) return;
        String enabled = state.getString(ORIG_LOCK_TO_APP, "");
        String exitLocked = state.getString(ORIG_LOCK_TO_APP_EXIT, "");
        String cmd = restoreSettingCmd("secure", "lock_to_app_enabled", enabled)
                + "; " + restoreSettingCmd("secure", "lock_to_app_exit_locked", exitLocked);
        if (su(cmd) != null) {
            state.edit()
                    .remove(ACTIVE_LOCK_TASK)
                    .remove(ORIG_LOCK_TO_APP)
                    .remove(ORIG_LOCK_TO_APP_EXIT)
                    .apply();
        }
    }

    private static void applyGpu(Context app, int uid) {
        SharedPreferences state = statePrefs(app);
        if (!state.getBoolean(ACTIVE_GPU, false)) {
            String orig = su("if [ -r /sys/kernel/gpu/gpu_min_clock ]; then cat /sys/kernel/gpu/gpu_min_clock; fi; "
                    + "echo ---; "
                    + "if [ -r /sys/kernel/gpu/sgpu_ifpo_disable ]; then cat /sys/kernel/gpu/sgpu_ifpo_disable; fi; "
                    + "echo ---; "
                    + "if [ -r /sys/kernel/gpu/gpu_governor ]; then cat /sys/kernel/gpu/gpu_governor; fi; "
                    + "echo ---; "
                    + "for p in /sys/devices/system/cpu/cpufreq/policy*; do "
                    + "  [ -r \"$p/scaling_max_freq\" ] && printf '%s:%s;' \"${p##*/}\" \"$(cat \"$p/scaling_max_freq\" 2>/dev/null)\"; "
                    + "done");
            if (orig == null) return;
            String[] parts = orig.split("---", -1);
            String origMin = parts.length > 0 ? parts[0].trim() : "";
            String origIfpo = parts.length > 1 ? parts[1].trim() : "";
            String origGov = parts.length > 2 ? parts[2].trim() : "";
            String origCpuMax = parts.length > 3 ? parts[3].trim() : "";
            state.edit()
                    .putBoolean(ACTIVE_GPU, true)
                    .putString(ORIG_GPU_MIN_CLOCK, origMin)
                    .putString(ORIG_SGPU_IFPO, origIfpo)
                    .putString(ORIG_GPU_GOVERNOR, origGov)
                    .putString(ORIG_CPU_MAX_FREQS, origCpuMax)
                    .apply();
        }
        String script = ""
                + "for p in /sys/devices/system/cpu/cpufreq/policy*; do "
                + "  if [ -w \"$p/scaling_max_freq\" ] && [ -r \"$p/cpuinfo_max_freq\" ]; then "
                + "    cat \"$p/cpuinfo_max_freq\" > \"$p/scaling_max_freq\" 2>/dev/null || true; "
                + "  fi; "
                + "done; "
                + "if [ -w /sys/kernel/gpu/gpu_governor ] && [ -r /sys/kernel/gpu/gpu_available_governor ]; then "
                + "  case \" $(cat /sys/kernel/gpu/gpu_available_governor 2>/dev/null) \" in "
                + "    *\" interactive \"*) echo interactive > /sys/kernel/gpu/gpu_governor 2>/dev/null;; "
                + "  esac; "
                + "fi; "
                + "if [ -w /sys/kernel/gpu/sgpu_ifpo_disable ]; then echo 1 > /sys/kernel/gpu/sgpu_ifpo_disable 2>/dev/null; fi; "
                + "if [ -w /sys/kernel/gpu/gpu_min_clock ] && [ -r /sys/kernel/gpu/gpu_max_clock ]; then "
                + "  max=$(cat /sys/kernel/gpu/gpu_max_clock 2>/dev/null); "
                + "  if [ -n \"$max\" ] && [ \"$max\" -gt 0 ] 2>/dev/null; then "
                + "    target=$((max * 4 / 5)); "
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
                + "boosted=0; "
                + "for p in /proc/[0-9]*; do "
                + "  [ -r \"$p/cmdline\" ] || continue; "
                + "  u=$(stat -c %u \"$p\" 2>/dev/null); "
                + "  [ \"$u\" = \"" + uid + "\" ] || continue; "
                + "  case \"$(tr '\\0' ' ' < \"$p/cmdline\" 2>/dev/null)\" in *libgpuhost.so*) "
                + "    for t in \"$p/task\"/*; do "
                + "      c=$(cat \"$t/comm\" 2>/dev/null); "
                + "      case \"$c\" in m2v-submit*|m2v-complete*|gpu-service*|display-link*|reims-vgpu.wind*) "
                + "        tid=${t##*/}; if renice -n -16 -p \"$tid\" >/dev/null 2>&1; then boosted=$((boosted + 1)); fi;; "
                + "      esac; "
                + "    done;; "
                + "  esac; "
                + "done; "
                + "cur_gov=$(cat /sys/kernel/gpu/gpu_governor 2>/dev/null || echo '?'); "
                + "cur_min=$(cat /sys/kernel/gpu/gpu_min_clock 2>/dev/null || echo '?'); "
                + "cur_ifpo=$(cat /sys/kernel/gpu/sgpu_ifpo_disable 2>/dev/null || echo '?'); "
                + "cpu_max=$(for p in /sys/devices/system/cpu/cpufreq/policy*; do printf '%s ' \"$(cat \"$p/scaling_max_freq\" 2>/dev/null)\"; done); "
                + "echo \"GPU: gov=${cur_gov}, min=${cur_min}, ifpo=${cur_ifpo}, boosted=${boosted} | CPU max: ${cpu_max}\"";
        String out = su(script);
        if (out != null && !out.isEmpty()) {
            lastGpuDiag = out;
        }
    }

    private static void restoreGpu(Context app) {
        SharedPreferences state = statePrefs(app);
        if (!state.getBoolean(ACTIVE_GPU, false)) return;
        String origMin = state.getString(ORIG_GPU_MIN_CLOCK, "");
        String origIfpo = state.getString(ORIG_SGPU_IFPO, "");
        String origGov = state.getString(ORIG_GPU_GOVERNOR, "");
        String origCpuMax = state.getString(ORIG_CPU_MAX_FREQS, "");
        StringBuilder cmd = new StringBuilder();
        if (!origMin.isEmpty()) {
            cmd.append("if [ -w /sys/kernel/gpu/gpu_min_clock ]; then echo ")
                    .append(shellQuote(origMin))
                    .append(" > /sys/kernel/gpu/gpu_min_clock 2>/dev/null; fi; ");
        }
        if (!origIfpo.isEmpty()) {
            cmd.append("if [ -w /sys/kernel/gpu/sgpu_ifpo_disable ]; then echo ")
                    .append(shellQuote(origIfpo))
                    .append(" > /sys/kernel/gpu/sgpu_ifpo_disable 2>/dev/null; fi; ");
        }
        if (!origGov.isEmpty()) {
            cmd.append("if [ -w /sys/kernel/gpu/gpu_governor ]; then echo ")
                    .append(shellQuote(origGov))
                    .append(" > /sys/kernel/gpu/gpu_governor 2>/dev/null; fi; ");
        }
        if (!origCpuMax.isEmpty()) {
            for (String entry : origCpuMax.split(";")) {
                int colon = entry.indexOf(':');
                if (colon <= 0) continue;
                String pol = entry.substring(0, colon).trim();
                String val = entry.substring(colon + 1).trim();
                if (pol.startsWith("policy") && !val.isEmpty()) {
                    cmd.append("if [ -w /sys/devices/system/cpu/cpufreq/")
                            .append(pol)
                            .append("/scaling_max_freq ]; then echo ")
                            .append(shellQuote(val))
                            .append(" > /sys/devices/system/cpu/cpufreq/")
                            .append(pol)
                            .append("/scaling_max_freq 2>/dev/null; fi; ");
                }
            }
        }
        boolean ok = cmd.length() == 0 || su(cmd.toString()) != null;
        if (ok) {
            state.edit()
                    .remove(ACTIVE_GPU)
                    .remove(ORIG_GPU_MIN_CLOCK)
                    .remove(ORIG_SGPU_IFPO)
                    .remove(ORIG_GPU_GOVERNOR)
                    .remove(ORIG_CPU_MAX_FREQS)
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

    private static String findSuBinary() {
        String[] candidates = {
                "/system/bin/su",
                "/system/xbin/su",
                "/sbin/su",
                "/debug_ramdisk/su",
                "/su/bin/su"
        };
        for (String path : candidates) {
            File f = new File(path);
            if (f.exists() && f.canExecute()) return path;
        }
        return "su";
    }

    private static final class SuResult {
        final boolean ok;
        final int exitCode;
        final String output;
        final String error;

        SuResult(boolean ok, int exitCode, String output, String error) {
            this.ok = ok;
            this.exitCode = exitCode;
            this.output = output;
            this.error = error;
        }
    }

    private static String su(String script) {
        SuResult res = runSu(findSuBinary(), script);
        return res.ok ? res.output : null;
    }

    private static SuResult runSu(String suBin, String script) {
        Process proc = null;
        try {
            proc = new ProcessBuilder(suBin, "-c", script)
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
                return new SuResult(false, -1, "", "timeout");
            }
            int code = proc.exitValue();
            String text = out.toString(StandardCharsets.UTF_8.name()).trim();
            return new SuResult(code == 0, code, text, code == 0 ? null : text);
        } catch (IOException e) {
            Log.w(TAG, "su failed", e);
            return new SuResult(false, -1, "", e.getMessage());
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            return new SuResult(false, -1, "", "interrupted");
        } finally {
            if (proc != null) proc.destroy();
        }
    }
}

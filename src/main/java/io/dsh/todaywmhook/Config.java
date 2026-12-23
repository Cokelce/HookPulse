package io.dsh.todaywmhook;

import android.content.SharedPreferences;
import android.content.Context;
import android.net.Uri;
import android.os.Bundle;

import io.github.libxposed.api.XposedInterface;

/**
 * 跨进程配置读取（按目标应用分文件存储）。
 * <p>优先通过模块 ContentProvider 读取（不依赖 /data/data 权限），
 * 失败时回退到 XSharedPreferences。
 * <p>每个应用有一个总开关 master_enabled，关闭后该应用所有功能都视为关闭。
 */
public final class Config {

    /** 反射拿目标进程 Application，避免依赖 framework 隐藏类（编译期不可见）。 */
    private static Context currentApp() {
        try {
            Class<?> at = Class.forName("android.app.ActivityThread");
            Object thread = at.getMethod("currentActivityThread").invoke(null);
            if (thread == null) return null;
            Object app = at.getMethod("currentApplication").invoke(thread);
            return app instanceof Context ? (Context) app : null;
        } catch (Throwable t) {
            return null;
        }
    }

    public static final String MODULE_PKG = "io.dsh.todaywmhook";
    public static final String MASTER = "master_enabled";

    private static final Uri PROVIDER_URI = Uri.parse("content://" + MODULE_PKG + ".config");

    private static final long TTL_MS = 500L;
    private static long lastClear = 0L;
    private static final java.util.HashMap<String, Boolean> CACHE = new java.util.HashMap<String, Boolean>();
    private static final java.util.HashSet<String> REPORTED = new java.util.HashSet<String>();
    private static volatile XposedInterface XI;

    /** 由模块入口在 onModuleLoaded 后注入，用于读取框架提供的远程配置。 */
    public static void attach(XposedInterface xi) {
        XI = xi;
    }

    private Config() {}

    /** 目标进程内读取某功能开关（受总开关约束）。 */
    public static boolean on(String pkg, String key, boolean def) {
        if (!getRaw(pkg, MASTER, false)) return false;
        return getRaw(pkg, key, def);
    }

    /** 目标进程内读取原始值（不受总开关约束）。 */
    public static synchronized boolean getRaw(String pkg, String key, boolean def) {
        long now = System.currentTimeMillis();
        if (now - lastClear > TTL_MS) {
            CACHE.clear();
            lastClear = now;
        }
        String ck = pkg + "/" + key;
        Boolean cached = CACHE.get(ck);
        if (cached != null) return cached.booleanValue();

        boolean resolved = false;
        boolean value = def;

        // 1) 框架远程配置（libxposed 推荐方式，模块 App 侧用同一个 group 读写）
        try {
            XposedInterface xi = XI;
            if (xi != null) {
                SharedPreferences p = xi.getRemotePreferences("cfg_" + pkg.replace('.', '_'));
                value = p.getBoolean(key, def);
                resolved = true;
            }
        } catch (Throwable ignored) {
        }

        // 2) 兜底：模块的 ContentProvider（部分框架不支持远程配置时）
        if (!resolved) {
            try {
                Context ctx = currentApp();
                if (ctx != null) {
                    Bundle in = new Bundle();
                    in.putString("key", key);
                    in.putBoolean("def", def);
                    Bundle out = ctx.getContentResolver().call(PROVIDER_URI, "get", pkg, in);
                    if (out != null && out.containsKey("value")) {
                        value = out.getBoolean("value", def);
                        resolved = true;
                    }
                }
            } catch (Throwable ignored) {
            }
        }

        // 应用已起来：补一次“已注入”上报
        if (REPORTED.add(pkg)) {
            try {
                XposedInterface xi = XI;
                if (xi != null) {
                    xi.getRemotePreferences("status")
                            .edit()
                            .putLong("last_" + pkg.replace('.', '_'), System.currentTimeMillis())
                            .apply();
                } else {
                    Context ctx = currentApp();
                    if (ctx != null) {
                        ctx.getContentResolver().call(PROVIDER_URI, "report", pkg, null);
                    }
                }
            } catch (Throwable ignored) {
            }
        }

        CACHE.put(ck, Boolean.valueOf(value));
        return value;
    }

    /** 目标进程启动时上报“已注入”，供模块首页显示状态。 */
    public static void report(String pkg) {
        try {
            Context ctx = currentApp();
            if (ctx == null) {
                // 早期阶段拿不到 Application，交给第一次 Config.on 时再补报
                REPORTED.remove(pkg);
                return;
            }
            if (REPORTED.add(pkg)) {
                ctx.getContentResolver().call(PROVIDER_URI, "report", pkg, null);
            }
        } catch (Throwable ignored) {
        }
    }
}

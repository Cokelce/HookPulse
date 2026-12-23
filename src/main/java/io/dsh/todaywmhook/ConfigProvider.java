package io.dsh.todaywmhook;

import android.content.ContentProvider;
import android.content.ContentValues;
import android.content.Context;
import android.content.SharedPreferences;
import android.database.Cursor;
import android.database.MatrixCursor;
import android.net.Uri;
import android.os.Bundle;

import java.io.File;
import java.util.List;

/**
 * 模块配置提供者：
 *  - call("get", pkg, {key, def})  目标进程读取自己的功能开关
 *  - call("report", pkg, null)     目标进程上报“已注入”
 *  - call("status", pkg, null)     查询某应用最近注入时间
 */
public class ConfigProvider extends ContentProvider {
    public static final String AUTHORITY = "io.dsh.todaywmhook.config";

    private static final String STATUS_PREFS = "hook_status";

    @Override
    public boolean onCreate() {
        Context ctx = getContext();
        if (ctx != null) {
            relax(ctx);
        }
        return true;
    }

    static void relax(Context ctx) {
        try {
            File dataDir = new File(ctx.getApplicationInfo().dataDir);
            File dir = new File(dataDir, "shared_prefs");
            dataDir.setExecutable(true, false);
            dataDir.setReadable(true, false);
            dir.setExecutable(true, false);
            dir.setReadable(true, false);
        } catch (Throwable ignored) {
        }
    }

    private SharedPreferences prefs(String pkg) {
        Context ctx = getContext();
        if (ctx == null || pkg == null) return null;
        return ctx.getSharedPreferences("cfg_" + pkg.replace('.', '_'), Context.MODE_PRIVATE);
    }

    @Override
    public Bundle call(String method, String arg, Bundle extras) {
        Bundle out = new Bundle();
        Context ctx = getContext();
        if (ctx == null) return out;

        if ("get".equals(method) && arg != null) {
            SharedPreferences p = prefs(arg);
            String key = extras == null ? null : extras.getString("key");
            boolean def = extras == null || !extras.containsKey("def") || extras.getBoolean("def", true);
            boolean v = def;
            if (p != null && key != null) {
                try {
                    v = p.getBoolean(key, def);
                } catch (Throwable ignored) {
                }
            }
            out.putBoolean("value", v);
        } else if ("report".equals(method) && arg != null) {
            SharedPreferences st = ctx.getSharedPreferences(STATUS_PREFS, Context.MODE_PRIVATE);
            st.edit().putLong("last_" + arg.replace('.', '_'), System.currentTimeMillis()).apply();
            relax(ctx);
        } else if ("status".equals(method) && arg != null) {
            SharedPreferences st = ctx.getSharedPreferences(STATUS_PREFS, Context.MODE_PRIVATE);
            out.putLong("last_active", st.getLong("last_" + arg.replace('.', '_'), 0L));
        } else if ("all".equals(method)) {
            // 返回所有目标的 master 与功能开关状态（供 UI 调试）
            List<HookTarget> all = HookRegistry.ALL;
            for (HookTarget t : all) {
                SharedPreferences p = prefs(t.pkg);
                out.putBoolean(t.pkg + "/" + Config.MASTER,
                        p == null || p.getBoolean(Config.MASTER, false));
                for (HookFeature f : t.features) {
                    out.putBoolean(t.pkg + "/" + f.key,
                            p == null || p.getBoolean(f.key, f.defOn));
                }
            }
        }
        return out;
    }

    @Override
    public Cursor query(Uri uri, String[] projection, String selection, String[] selectionArgs, String sortOrder) {
        MatrixCursor c = new MatrixCursor(new String[]{"key", "value"});
        SharedPreferences st = getContext() == null ? null
                : getContext().getSharedPreferences(STATUS_PREFS, Context.MODE_PRIVATE);
        for (HookTarget t : HookRegistry.ALL) {
            long v = st == null ? 0L : st.getLong("last_" + t.pkg.replace('.', '_'), 0L);
            c.addRow(new Object[]{t.pkg, v});
        }
        return c;
    }

    @Override public String getType(Uri uri) { return "vnd.android.cursor.item/vnd.hookpulse.config"; }
    @Override public Uri insert(Uri uri, ContentValues values) { return null; }
    @Override public int delete(Uri uri, String selection, String[] selectionArgs) { return 0; }
    @Override public int update(Uri uri, ContentValues values, String selection, String[] selectionArgs) { return 0; }
}

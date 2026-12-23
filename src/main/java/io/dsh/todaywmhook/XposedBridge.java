package io.dsh.todaywmhook;

import android.app.Application;
import android.content.SharedPreferences;
import android.os.Handler;
import android.os.Looper;

import io.github.libxposed.service.XposedService;
import io.github.libxposed.service.XposedServiceHelper;

import java.util.List;

/**
 * 模块 App 侧与 LSPosed 框架的通信桥。
 * 通过 libxposed/service 拿到：激活状态、作用域、正在被 Hook 的进程、远程配置。
 */
public final class XposedBridge {
    public static volatile XposedService service;
    private static final Handler MAIN = new Handler(Looper.getMainLooper());
    private static final java.util.concurrent.CopyOnWriteArrayList<Runnable> LISTENERS =
            new java.util.concurrent.CopyOnWriteArrayList<Runnable>();

    /** UI 侧注册回调：服务连接/断开、状态变化时触发（主线程）。 */
    public static void addListener(Runnable r) { LISTENERS.add(r); }
    public static void removeListener(Runnable r) { LISTENERS.remove(r); }
    private static void notifyUi() {
        MAIN.post(() -> { for (Runnable r : LISTENERS) try { r.run(); } catch (Throwable ignored) {} });
    }

    private XposedBridge() {}

    /** 在 Application/Activity 里注册一次；框架会在模块 App 启动时把 service 发过来。 */
    public static void register(final Application app) {
        XposedServiceHelper.registerListener(new XposedServiceHelper.OnServiceListener() {
            @Override public void onServiceBind(XposedService s) {
                service = s;
                notifyUi();
            }

            @Override public void onServiceDied(XposedService s) {
                if (service == s) service = null;
                notifyUi();
            }
        });
    }

    public static boolean active() {
        return service != null;
    }

    public static String frameworkLabel() {
        XposedService s = service;
        if (s == null) return "未连接 LSPosed 服务";
        try {
            return safeName(s) + " · API " + s.getApiVersion();
        } catch (Throwable t) {
            return "LSPosed 已激活";
        }
    }

    private static String safeName(XposedService s) {
        try {
            String n = s.getFrameworkName();
            return n == null ? "LSPosed" : n;
        } catch (Throwable t) {
            return "LSPosed";
        }
    }

    /** 作用域里是否包含某包名；未连接服务时返回 null（未知）。 */
    public static Boolean inScope(String pkg) {
        XposedService s = service;
        if (s == null) return null;
        try {
            List<String> scope = s.getScope();
            return scope != null && scope.contains(pkg);
        } catch (Throwable t) {
            return null;
        }
    }

    /** 某包名的进程当前是否正在被本模块 Hook。 */
    public static boolean running(String pkg) {
        XposedService s = service;
        if (s == null) return false;
        try {
            for (io.github.libxposed.service.HookedTarget t : s.getRunningTargets()) {
                String p = t.getProcessName();
                if (p != null && (p.equals(pkg) || p.startsWith(pkg + ":"))) return true;
            }
        } catch (Throwable ignored) {
        }
        return false;
    }

    /** 申请把包名加入作用域；回调在主线程。 */
    public static void requestScope(String pkg, final Runnable onOk, final java.util.function.Consumer<String> onFail) {
        XposedService s = service;
        if (s == null) {
            if (onFail != null) onFail.accept("未连接 LSPosed 服务，请先在 LSPosed 中启用本模块");
            return;
        }
        try {
            s.requestScope(java.util.Collections.singletonList(pkg), new XposedService.OnScopeEventListener() {
                @Override public void onScopeRequestApproved(List<String> approved) {
                    MAIN.post(() -> { if (onOk != null) onOk.run(); });
                }

                @Override public void onScopeRequestFailed(String message) {
                    MAIN.post(() -> { if (onFail != null) onFail.accept(message); });
                }
            });
        } catch (Throwable t) {
            if (onFail != null) onFail.accept(String.valueOf(t));
        }
    }

    /** 模块 App 侧读取/写入远程配置（与目标进程通过框架共享）。 */
    public static SharedPreferences remotePrefs(String pkg) {
        XposedService s = service;
        if (s == null) return null;
        try {
            return s.getRemotePreferences("cfg_" + pkg.replace('.', '_'));
        } catch (Throwable t) {
            return null;
        }
    }
}

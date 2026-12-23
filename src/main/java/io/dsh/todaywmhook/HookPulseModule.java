package io.dsh.todaywmhook;

import io.github.libxposed.api.XposedModule;
import io.github.libxposed.api.XposedModuleInterface.ModuleLoadedParam;
import io.github.libxposed.api.XposedModuleInterface.PackageLoadedParam;

/**
 * HookPulse 入口（libxposed API 102）。
 * 注册在 META-INF/xposed/java_init.list，作用域在 META-INF/xposed/scope.list。
 */
public final class HookPulseModule extends XposedModule {

    public HookPulseModule() {
        super();
    }

    @Override
    public void onModuleLoaded(ModuleLoadedParam param) {
        Config.attach(this);
    }

    @Override
    public void onPackageLoaded(PackageLoadedParam param) {
        HookTarget target = HookRegistry.find(param.getPackageName());
        if (target == null) return;

        log(android.util.Log.INFO, "[HookPulse]", "inject " + target.pkg + " (pid " + android.os.Process.myPid() + ")");
        try {
            Config.report(target.pkg);
        } catch (Throwable ignored) {
        }
        try {
            target.installer.install(this, param.getDefaultClassLoader());
        } catch (Throwable t) {
            log(android.util.Log.ERROR, "[HookPulse]", "install failed for " + target.pkg, t);
        }
    }
}

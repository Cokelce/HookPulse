package io.dsh.todaywmhook;

import android.app.Application;

/** 提前注册 Xposed service 监听，框架在模块 App 启动时会把 service 发过来。 */
public final class HookPulseApp extends Application {
    @Override
    public void onCreate() {
        super.onCreate();
        XposedBridge.register(this);
    }
}

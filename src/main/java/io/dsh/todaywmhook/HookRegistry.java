package io.dsh.todaywmhook;

import java.util.ArrayList;
import java.util.List;

/**
 * 目标应用注册表。新增 App 时在这里 add 一条即可。
 */
public final class HookRegistry {

    public static final List<HookTarget> ALL = new ArrayList<HookTarget>();

    static {
        ALL.add(new HookTarget(
                "今日水印相机",
                "com.xhey.xcamera",
                "v3.0.515.8",
                0xFF4F46E5,
                XcameraHooks.FEATURES,
                new HookTarget.Installer() {
                    @Override public void install(io.github.libxposed.api.XposedInterface xi, ClassLoader cl) {
                        XcameraHooks.install(xi, cl);
                    }
                }
        ));
        ALL.add(new HookTarget(
                "biubiu加速器",
                "com.njh.biubiu",
                "5.11.1",
                0xFF2563EB,
                BiubiuHooks.FEATURES,
                new HookTarget.Installer() {
                    @Override public void install(io.github.libxposed.api.XposedInterface xi, ClassLoader cl) {
                        BiubiuHooks.install(xi, cl);
                    }
                }
        ));
        ALL.add(new HookTarget(
                "搜图神器",
                "com.example.administrator.searchpicturetool",
                "爱加密壳·运行时hook",
                0xFF0EA5E9,
                SoutuHooks.FEATURES,
                new HookTarget.Installer() {
                    @Override public void install(io.github.libxposed.api.XposedInterface xi, ClassLoader cl) {
                        SoutuHooks.install(xi, cl);
                    }
                }
        ));
    }

    public static HookTarget find(String pkg) {
        if (pkg == null) return null;
        for (int i = 0; i < ALL.size(); i++) {
            HookTarget t = ALL.get(i);
            if (pkg.equals(t.pkg)) return t;
        }
        return null;
    }

    private HookRegistry() {}
}

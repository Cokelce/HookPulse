package io.dsh.todaywmhook;

import io.github.libxposed.api.XposedInterface;

import java.util.List;

/**
 * 一个可被 Hook 的目标应用。以后适配新 App 时，
 * 只需新建一个 Installer 并在 HookRegistry 里注册一条。
 */
public final class HookTarget {

    /** 真正执行 hook 安装的回调（在目标进程内调用）。 */
    public interface Installer {
        void install(XposedInterface xi, ClassLoader cl);
    }

    public final String name;
    public final String pkg;
    public final String versionLabel;
    public final int color;
    public final List<HookFeature> features;
    public final Installer installer;

    public HookTarget(String name, String pkg, String versionLabel, int color,
                      List<HookFeature> features, Installer installer) {
        this.name = name;
        this.pkg = pkg;
        this.versionLabel = versionLabel;
        this.color = color;
        this.features = features;
        this.installer = installer;
    }

    public String prefsName() {
        return "cfg_" + pkg.replace('.', '_');
    }
}

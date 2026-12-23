package io.dsh.todaywmhook;

/**
 * 单个 Hook 功能项（对应设置页里的一个开关）。
 */
public final class HookFeature {
    public final String key;
    public final String title;
    public final String desc;
    public final String category;
    public final boolean restartRequired;
    public final boolean defOn;

    public HookFeature(String key, String title, String desc, String category,
                       boolean restartRequired, boolean defOn) {
        this.key = key;
        this.title = title;
        this.desc = desc;
        this.category = category;
        this.restartRequired = restartRequired;
        this.defOn = defOn;
    }
}

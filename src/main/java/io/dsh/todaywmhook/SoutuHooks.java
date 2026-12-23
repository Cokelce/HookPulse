package io.dsh.todaywmhook;

import io.github.libxposed.api.XposedInterface;
import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.lang.reflect.Modifier;
import java.util.ArrayList;
import java.util.List;

/**
 * 搜图神器 (com.example.administrator.searchpicturetool) 的 hook 实现。
 * <p>该 APK 使用爱加密(ijiami)整体抽空方法体，静态 smali 只有骨架；
 * 因此 hook 策略全部基于“运行时真实类”：
 * <ol>
 *   <li>网络响应层：hook JSONObject / okhttp3 Response，过滤 VIP、次数、开屏广告配置</li>
 *   <li>响应 bean 层：hook VipData.isVip()/getVipData() 等运行时真实方法</li>
 *   <li>会员单例层：hook 搜图神器 model 单例的 VipData getter</li>
 *   <li>本地缓存层：SharedPreferences 写入拦截（次数清零类 key 不落库）</li>
 *   <li> dumped=true 时枚举关键类方法签名写日志，供后续精调</li>
 * </ol>
 */
public final class SoutuHooks {

    static final String TARGET = "com.example.administrator.searchpicturetool";
    static final String TAG = "[HookPulse][Soutu] ";

    // ---- 开关 key（对应设置页 HookFeature）----
    static final String K_VIP = "soutu_vip";
    static final String K_TIMES = "soutu_unlimited_times";
    static final String K_ADS = "soutu_block_ads";
    static final String K_DUMP = "soutu_dump_classes";
    static final String K_LOG_NET = "soutu_log_network";

    /** 2099-09-09 00:00:00 +08:00。 */
    static final long VIP_EXPIRE_MS = 4092566400000L;
    /** 最高 VIP 等级（en.ˉ 常量：0/1/2/3）。 */
    static final int VIP_MAX_LEVEL = 3;
    /** 展示用称号：App 里的稀有头衔「元老捐赠会员」。 */
    static final String VIP_TOP_LABEL = "元老捐赠会员";

    /** 运行时探针已执行标记。 */
    private static volatile boolean dumped = false;

    private SoutuHooks() {}

    /** 真实类加载器上是否已装过 hook（防止重复安装）。 */
    private static volatile boolean realInstalled = false;

    public static void install(final XposedInterface xi, final ClassLoader cl) {
        log(xi, "loaded into " + TARGET);
        // 爱加密壳：真实类由壳新建的 ClassLoader 加载，onPackageLoaded 给的 default loader
        // 里只有被抽空方法体的 stub，必须等到真实 Application 的 attachBaseContext 再装。
        boolean shell = false;
        try {
            Class.forName("s.h.e.l.l.A", false, cl);
            shell = true;
        } catch (Throwable ignored) {
        }
        if (!shell) {
            installReal(xi, cl);
        } else {
            log(xi, "shell detected, deferring hook install");
            try {
                // 壳的 AppComponentFactory 会返回真正加载业务类的 ClassLoader
                try {
                    Class<?> acf = Class.forName("s.h.e.l.l.A", false, cl);
                    Method ic = acf.getDeclaredMethod("instantiateClassLoader",
                            ClassLoader.class,
                            Class.forName("android.content.pm.ApplicationInfo", false, cl));
                    xi.hook(ic).intercept(chain -> {
                        Object ret = chain.proceed();
                        try {
                            if (ret instanceof ClassLoader && ret != cl) {
                                ClassLoader real = (ClassLoader) ret;
                                Class.forName(
                                        "com.wander.android.searchpicturetool.model.bean.VipData",
                                        false, real);
                                installReal(xi, real);
                            }
                        } catch (Throwable ignored) {
                        }
                        return ret;
                    });
                    log(xi, "hooked A.instantiateClassLoader");
                } catch (Throwable t) {
                    log(xi, "hook A.instantiateClassLoader failed: " + t);
                }
                Class<?> app = Class.forName("android.app.Application", false, cl);
                final Method attach = app.getDeclaredMethod(
                        "attachBaseContext", android.content.Context.class);
                xi.hook(attach).intercept(chain -> {
                    Object ret = chain.proceed();
                    maybeInstallReal(xi, cl, chain.getThisObject());
                    return ret;
                });
                final Method onCreate = app.getDeclaredMethod("onCreate");
                xi.hook(onCreate).intercept(chain -> {
                    Object ret = chain.proceed();
                    maybeInstallReal(xi, cl, chain.getThisObject());
                    return ret;
                });
                // 壳自己的 Application：attachBaseContext / onCreate 跑完时，
                // native 已经把真实 APP 实例放进静态字段 n
                try {
                    Class<?> sCls = Class.forName("s.h.e.l.l.S", false, cl);
                    final Method sAttach = sCls.getDeclaredMethod(
                            "attachBaseContext", android.content.Context.class);
                    xi.hook(sAttach).intercept(chain -> {
                        Object ret = chain.proceed();
                        maybeFromShellStatic(xi, cl, sCls);
                        return ret;
                    });
                    final Method sCreate = sCls.getDeclaredMethod("onCreate");
                    xi.hook(sCreate).intercept(chain -> {
                        Object ret = chain.proceed();
                        maybeFromShellStatic(xi, cl, sCls);
                        return ret;
                    });
                    log(xi, "hooked shell S lifecycle");
                } catch (Throwable t) {
                    log(xi, "hook shell S failed: " + t);
                }
                // 兜底：主线程延迟两次，通过 ActivityThread.currentApplication() 再取一次
                try {
                    android.os.Handler h = new android.os.Handler(android.os.Looper.getMainLooper());
                    h.postDelayed(() -> tryInstallViaActivityThread(xi, cl), 1500L);
                    h.postDelayed(() -> tryInstallViaActivityThread(xi, cl), 4000L);
                } catch (Throwable ignored) {
                }
            } catch (Throwable t) {
                log(xi, "defer install failed: " + t);
            }
        }
    }

    private static void tryInstallViaActivityThread(final XposedInterface xi,
                                                    final ClassLoader shellCl) {
        try {
            Class<?> at = Class.forName("android.app.ActivityThread");
            Object thread = at.getMethod("currentActivityThread").invoke(null);
            if (thread == null) return;
            Object app = at.getMethod("currentApplication").invoke(thread);
            if (app != null) maybeInstallReal(xi, shellCl, app);
        } catch (Throwable ignored) {
        }
    }

    /** 真实 Application 出现时（类名 APP 且 ClassLoader 不同于壳），在它的 ClassLoader 上安装 hook。 */
    private static void maybeInstallReal(final XposedInterface xi,
                                        final ClassLoader shellCl, Object app) {
        try {
            Class<?> self = app.getClass();
            if (!self.getName().equals("com.wander.android.searchpicturetool.app.APP")) return;
            ClassLoader real = self.getClassLoader();
            if (real != null) {
                installReal(xi, real);
            }
        } catch (Throwable ignored) {
        }
    }

    /** 从壳的静态字段 n 取出真实 Application，用它的 ClassLoader 安装 hook。 */
    private static void maybeFromShellStatic(final XposedInterface xi,
                                             final ClassLoader shellCl, Class<?> sCls) {
        try {
            java.lang.reflect.Field n = sCls.getDeclaredField("n");
            n.setAccessible(true);
            Object app = n.get(null);
            if (app != null) maybeInstallReal(xi, shellCl, app);
        } catch (Throwable ignored) {
        }
    }

    private static synchronized void installReal(final XposedInterface xi, final ClassLoader cl) {
        if (realInstalled) return;
        realInstalled = true;
        log(xi, "installing hooks on classloader " + cl);
        installNetResponse(xi, cl);
        installVipBean(xi, cl);
        installVipSingleton(xi, cl);
        installVipServices(xi, cl);
        installVipFlags(xi, cl);
        installVipLabels(xi, cl);
        installGsonPatch(xi, cl);
        installTimesBeans(xi, cl);
        installPrefsGuard(xi, cl);
        installDump(xi, cl);
    }

    // ================= 1. 网络响应层 =================

    /**
     * hook org.json.JSONObject(String) 构造：所有走 JSONObject 的响应在解析瞬间被改写。
     * 规则（按开关）：
     *  - K_TIMES: "remaining"/"remainder"/"times"/"count" 等次数字段 → 大值
     *  - K_ADS:   开屏广告配置(SelfLaunchAds/ads/splashAd) isOpen → false
     */
    private static void installNetResponse(final XposedInterface xi, final ClassLoader cl) {
        try {
            final Class<?> jo = Class.forName("org.json.JSONObject", false, cl);
            final Class<?> je = Class.forName("org.json.JSONException", false, cl);
            forEachConstructor(jo, c -> {
                Class<?>[] ps = c.getParameterTypes();
                if (ps.length == 1 && ps[0] == String.class) {
                    xi.hook(c).intercept(chain -> {
                        Object raw = chain.proceed();
                        try {
                            if (raw instanceof org.json.JSONObject) {
                                rewriteJson(xi, (org.json.JSONObject) raw, 0);
                            }
                        } catch (Throwable t) {
                            log(xi, "json rewrite fail: " + t);
                        }
                        return raw;
                    });
                }
            });
        } catch (Throwable t) {
            log(xi, "skip JSONObject hook: " + t);
        }

        // gson JsonObject 不 hook（效率），关键在 bean 层
    }

    /** 递归改写 JSONObject：次数→大值、开屏广告 isOpen→false。深度限 6。 */
    private static void rewriteJson(XposedInterface xi, org.json.JSONObject o, int depth) {
        if (depth > 6 || o == null) return;
        try {
            java.util.Iterator<String> it = o.keys();
            List<String> keys = new ArrayList<>();
            while (it.hasNext()) keys.add(it.next());

            boolean times = Config.on(TARGET, K_TIMES, true);
            boolean ads = Config.on(TARGET, K_ADS, true);

            for (String k : keys) {
                Object v = o.opt(k);
                if (v instanceof org.json.JSONObject) {
                    rewriteJson(xi, (org.json.JSONObject) v, depth + 1);
                } else if (v instanceof org.json.JSONArray) {
                    org.json.JSONArray a = (org.json.JSONArray) v;
                    for (int i = 0; i < a.length(); i++) {
                        Object e = a.opt(i);
                        if (e instanceof org.json.JSONObject) rewriteJson(xi, (org.json.JSONObject) e, depth + 1);
                    }
                } else if (v instanceof Number || v instanceof Boolean) {
                    String kl = k.toLowerCase();
                    // 次数类字段：remaining/remainder/used/count/times/limit
                    if (times && (kl.contains("remaining") || kl.contains("remainder")
                            || kl.contains("residual") || kl.contains("surplus")
                            || kl.equals("frequency") || kl.equals("total")
                            || kl.equals("used") || kl.equals("usenum")
                            || (kl.contains("times") && !kl.contains("timestamp"))
                            || (kl.contains("count") && !kl.contains("country")))) {
                        if (v instanceof Number) {
                            o.put(k, (kl.contains("used") || kl.equals("isused")) ? 0 : 999999);
                        }
                    }
                    // 开屏广告开关
                    if (ads && (kl.contains("isopen") || kl.contains("openad")) && v instanceof Boolean
                            && Boolean.TRUE.equals(v)) {
                        o.put(k, false);
                    }
                    // SplashAdSwitch.commonVipNeedShowAd / foreverVipNeedShowAd
                    if (ads && kl.contains("needshowad") && v instanceof Boolean) {
                        o.put(k, false);
                    }
                }
            }
        } catch (Throwable ignored) {
        }
    }

    // ================= 2. 响应 bean 层 =================

    /** hook 运行时真实存在的 VipData.isVip()/hasFreeDays() 与getter。 */
    private static void installVipBean(final XposedInterface xi, final ClassLoader cl) {
        try {
            Class<?> vd = Class.forName(
                    "com.wander.android.searchpicturetool.model.bean.VipData", false, cl);
            forEachMethod(vd, "isVip", m -> xi.hook(m).intercept(chain -> {
                if (Config.on(TARGET, K_VIP, true)) return Boolean.TRUE;
                return chain.proceed();
            }));
            forEachMethod(vd, "ʾ", m -> xi.hook(m).intercept(chain -> { // hasFreeDays getter
                if (Config.on(TARGET, K_VIP, true)) return Boolean.TRUE;
                return chain.proceed();
            }));
            // 主动改字段：拿到实例后把 isVip=true
            xi.hook(vd.getDeclaredConstructor()).intercept(chain -> {
                Object self = chain.proceed();
                if (Config.on(TARGET, K_VIP, true)) patchVipData(self);
                return self;
            });
            log(xi, "VipData hooked");
        } catch (Throwable t) {
            log(xi, "skip VipData: " + t);
        }
    }

    // ================= 3. 会员单例层 =================

    /**
     * 搜图神器 model 单例 (混淆名 ʻـ) 的两个 VipData getter (ʾ/ʿ)。
     * 静态拿不到方法体，运行时用名字匹配 + 返回类型过滤，稳定识别。
     */
    private static void installVipSingleton(final XposedInterface xi, final ClassLoader cl) {
        try {
            Class<?> model = Class.forName(
                    "com.wander.android.searchpicturetool.model.ʻـ", false, cl);
            Class<?> vd = Class.forName(
                    "com.wander.android.searchpicturetool.model.bean.VipData", false, cl);
            for (final Method m : model.getDeclaredMethods()) {
                if (m.getParameterTypes().length == 0 && m.getReturnType() == vd) {
                    xi.hook(m).intercept(chain -> {
                        Object r = chain.proceed();
                        if (r != null && Config.on(TARGET, K_VIP, true)) patchVipData(r);
                        return r;
                    });
                    log(xi, "singleton getter hooked: " + m.getName());
                }
            }
            // ˈ()Z —— 单例上的布尔判定（登录/有效），默认 true
            try {
                forEachMethod(model, "ˈ", m -> xi.hook(m).intercept(chain -> {
                    if (Config.on(TARGET, K_VIP, true)) return Boolean.TRUE;
                    return chain.proceed();
                }));
            } catch (Throwable ignored) {
            }
            // ✓ 静态方法 ʽ() 返回单例，hook 其 VipData 字段值
            try {
                for (final Method m : model.getDeclaredMethods()) {
                    if (m.getParameterTypes().length == 0 && m.getReturnType() == model) {
                        xi.hook(m).intercept(chain -> {
                            Object inst = chain.proceed();
                            if (inst == null) {
                                try {
                                    inst = model.getDeclaredConstructor().newInstance();
                                } catch (Throwable ignored) {
                                }
                            }
                            if (inst != null && Config.on(TARGET, K_VIP, true)) {
                                try {
                                    Field fd = model.getDeclaredField("ʼ");
                                    fd.setAccessible(true);
                                    Object vd0 = fd.get(inst);
                                    if (vd0 == null) {
                                        vd0 = vd.getDeclaredConstructor().newInstance();
                                        fd.set(inst, vd0);
                                    }
                                    patchVipData(vd0);
                                } catch (Throwable ignored) {
                                }
                            }
                            return inst;
                        });
                    }
                }
            } catch (Throwable ignored) {
            }
        } catch (Throwable t) {
            log(xi, "skip vip singleton: " + t);
        }
    }

    // ================= 3b. VipService / VipModel 布尔判定 =================

    /**
     * VipServiceImpl (en.ˉ 实现) 与 on.ˎ (VipModel 单例) 的全部无参 boolean 方法
     * 都是会员状态判定（ʿ/ˉ/י/ـ/ᐧ/ᴵ/ﹳ/ﹶ/ˎ/ˏ/ˑ/ٴ/ᵎ/ᵔ/ᵢ）。运行时按签名匹配，
     * 全部置 true（受 K_VIP 开关）。
     */
    private static void installVipServices(final XposedInterface xi, final ClassLoader cl) {
        String[] classes = {
                "com.wander.common.vip.VipServiceImpl",
                "on.ˎ"
        };
        for (String name : classes) {
            try {
                Class<?> c = Class.forName(name, false, cl);
                int n = 0;
                for (final Method m : c.getDeclaredMethods()) {
                    if (m.getParameterTypes().length == 0
                            && m.getReturnType() == boolean.class
                            && !m.getName().equals("isVirtualPhone")) {
                        xi.hook(m).intercept(chain -> {
                            if (Config.on(TARGET, K_VIP, true)) return Boolean.TRUE;
                            return chain.proceed();
                        });
                        n++;
                    }
                }
                log(xi, "vip-service hooked: " + name + " x" + n);

                // 无参 int 方法（ʼ/ʾ）：会员等级/类型 → 最高等级
                for (final Method m : c.getDeclaredMethods()) {
                    if (m.getParameterTypes().length == 0 && m.getReturnType() == int.class) {
                        xi.hook(m).intercept(chain -> {
                            if (Config.on(TARGET, K_VIP, true)) return VIP_MAX_LEVEL;
                            return chain.proceed();
                        });
                    }
                }
            } catch (Throwable t) {
                log(xi, "skip " + name + " : " + t);
            }
        }
    }

    // ================= 3b2. 所有 isVip() 标记（会员图标）=================

    // ================= 3b1. 会员称号/头衔 =================

    /**
     * 搜图神器的会员称号是服务端下发的 User.vipLabel / VipData.vipName，
     * 未登录或服务端没给时界面显示布局里的默认文案「普通用户」。
     * 这里在 UI 层把相关 TextView 的文案统一改成最高等级称号。
     */
    private static void installVipLabels(final XposedInterface xi, final ClassLoader cl) {
        // 1) TextView.setText(CharSequence)：命中“普通用户”“激活稀有头衔”等占位文案时替换
        try {
            Class<?> tv = Class.forName("android.widget.TextView", false, cl);
            for (final Method m : tv.getDeclaredMethods()) {
                if (!m.getName().equals("setText")) continue;
                Class<?>[] ps = m.getParameterTypes();
                if (ps.length == 1 && ps[0] == CharSequence.class) {
                    xi.hook(m).intercept(chain -> {
                        Object arg = chain.getArg(0);
                        if (Config.on(TARGET, K_VIP, true) && arg instanceof CharSequence) {
                            String s = arg.toString();
                            String rep = mapVipLabel(s);
                            if (rep != null) {
                                return chain.proceed(new Object[]{rep});
                            }
                        }
                        return chain.proceed();
                    });
                }
            }
            log(xi, "vip label text hook installed");
        } catch (Throwable t) {
            log(xi, "skip vip label text: " + t);
        }

        // 2) 抽屉里的会员头衔（nav_ji_huo_layout / nav_ji_huo_vip_flag_tv）强制可见并显示最高称号
        try {
            Class<?> act = Class.forName("android.app.Activity", false, cl);
            Method onPostResume = act.getDeclaredMethod("onPostResume");
            final int idLayout = 0x7f0a0be0;
            final int idText = 0x7f0a0be2;
            xi.hook(onPostResume).intercept(chain -> {
                Object ret = chain.proceed();
                try {
                    if (!Config.on(TARGET, K_VIP, true)) return ret;
                    Object a = chain.getThisObject();
                    Method findViewById = a.getClass().getMethod("findViewById", int.class);
                    Object layout = findViewById.invoke(a, idLayout);
                    if (layout instanceof android.view.View) {
                        ((android.view.View) layout).setVisibility(android.view.View.VISIBLE);
                    }
                    Object tv = findViewById.invoke(a, idText);
                    if (tv instanceof android.widget.TextView) {
                        ((android.widget.TextView) tv).setText(VIP_TOP_LABEL);
                    }
                } catch (Throwable ignored) {
                }
                return ret;
            });
            log(xi, "drawer vip label hook installed");
        } catch (Throwable t) {
            log(xi, "skip drawer vip label: " + t);
        }
    }

    /** 需要替换成最高等级称号的占位文案。 */
    private static String mapVipLabel(String s) {
        if (s == null) return null;
        String t = s.trim();
        if (t.length() == 0) return null;
        if (t.equals("普通用户") || t.equals("普通会员")) return VIP_TOP_LABEL;
        if (t.contains("激活稀有头衔") || t.contains("点击激活")) return VIP_TOP_LABEL;
        return null;
    }

    /**
     * 壁纸/视频/工具配置等 bean 的 isVip() 控制界面上“会员”角标与会员图标。
     * 统一置 true。运行时类若不存在则跳过。
     */
    private static void installVipFlags(final XposedInterface xi, final ClassLoader cl) {
        String[] classes = {
                "com.wander.android.searchpicturetool.myskin.bean.LogoWallpaper",
                "com.wander.android.searchpicturetool.search.newSearch.NewLiveWallpaper",
                "com.wander.common.appWidget.figurinesWidget.bean.FigurinesWallpaper",
                "com.wander.common.base.bean.LiveWallpaper",
                "com.wander.common.wallpaper.api.bean.LiveWallpaper",
                "com.wander.common.wallpaper.video.action.BaseVideoTable",
                "com.wander.common.plugin.aiPortrait.RandomConfigBean",
                "com.wander.common.plugin.aiRunwayVideo.bean.AiRunwayPriceBean",
                "com.wander.common.plugin.aiMultiAngleViewComfyUI.bean.MultiViewQualityBean",
                "com.wander.common.comfyUi.aiImageToStereoscopic.bean.AiImageToStereoscopicQualityBean",
        };
        for (String name : classes) {
            try {
                Class<?> c = Class.forName(name, false, cl);
                for (final Method m : c.getDeclaredMethods()) {
                    if (m.getName().equals("isVip")
                            && m.getParameterTypes().length == 0
                            && m.getReturnType() == boolean.class) {
                        xi.hook(m).intercept(chain -> {
                            if (Config.on(TARGET, K_VIP, true)) return Boolean.TRUE;
                            return chain.proceed();
                        });
                    }
                }
            } catch (Throwable ignored) {
                // 类不存在不记录，避免刷日志
            }
        }
    }

    // ================= 3b3. Gson 反序列化后统一改写 =================

    /**
     * hook Gson 的 POJO 适配器 read()，每个 bean 反序列化完成后按类型改写字段：
     *  - VipData: isVip=true, lastMillions=2099-09-09, vipName=至尊会员
     *  - User: vipType/pcVipType/vipLabelLevel=3, 各到期时间=2099-09-09
     *  - UserTimesVo: surplus/total=999999, isUsed=false
     *  - Threshold: frequency=999999
     *  - CurrencySurplus: surplus=999999
     */
    private static void installGsonPatch(final XposedInterface xi, final ClassLoader cl) {
        try {
            Class<?> factory = Class.forName(
                    "com.google.gson.internal.bind.ReflectiveTypeAdapterFactory", false, cl);
            Class<?> readerCls = Class.forName("com.google.gson.stream.JsonReader", false, cl);
            int hooked = 0;
            for (Class<?> inner : factory.getDeclaredClasses()) {
                for (final Method m : inner.getDeclaredMethods()) {
                    if (m.getName().equals("read")
                            && m.getParameterTypes().length == 1
                            && m.getParameterTypes()[0] == readerCls
                            && m.getReturnType() == Object.class) {
                        xi.hook(m).intercept(chain -> {
                            Object r = chain.proceed();
                            if (r != null) patchBean(r);
                            return r;
                        });
                        hooked++;
                    }
                }
            }
            log(xi, "gson patch hooked x" + hooked);
        } catch (Throwable t) {
            log(xi, "skip gson patch: " + t);
        }
    }

    private static void patchBean(Object o) {
        if (o == null) return;
        String cn = o.getClass().getName();
        try {
            if (cn.equals("com.wander.android.searchpicturetool.model.bean.VipData")) {
                if (Config.on(TARGET, K_VIP, true)) patchVipData(o);
            } else if (cn.equals("com.wander.common.vip.api.bean.User")) {
                if (Config.on(TARGET, K_VIP, true)) patchUser(o);
            } else if (cn.equals("com.wander.common.plugin.aiToolsFrequency.bean.UserTimesVo")) {
                if (Config.on(TARGET, K_TIMES, true)) {
                    setInt(o, "surplus", 999999);
                    setInt(o, "total", 999999);
                    setObj(o, "isUsed", Boolean.FALSE);
                }
            } else if (cn.equals("com.wander.common.plugin.aiToolsFrequency.bean.Threshold")) {
                if (Config.on(TARGET, K_TIMES, true)) setInt(o, "frequency", 999999);
            } else if (cn.equals("com.wander.common.currency.api.bean.CurrencySurplus")) {
                if (Config.on(TARGET, K_TIMES, true)) setLong(o, "surplus", 999999L);
            }
        } catch (Throwable ignored) {
        }
    }

    /** VipData：已开通 + 有效期 2099-09-09 + 至尊会员名。 */
    private static void patchVipData(Object self) {
        try {
            setObj(self, "isVip", Boolean.TRUE);
            setLong(self, "lastMillions", VIP_EXPIRE_MS);
            setObj(self, "hasFreeDays", Boolean.TRUE);
            setInt(self, "freeDays", 99999);
            setObj(self, "vipName", VIP_TOP_LABEL);
        } catch (Throwable ignored) {
        }
    }

    /** User：最高 VIP 等级 + 有效期 2099-09-09（个人/PC/活力三套字段一起改）。 */
    private static void patchUser(Object self) {
        try {
            setInt(self, "vipType", VIP_MAX_LEVEL);
            setInt(self, "pcVipType", VIP_MAX_LEVEL);
            setInt(self, "vipLabelLevel", VIP_MAX_LEVEL);
            setLong(self, "vipPastDueTime", VIP_EXPIRE_MS);
            setLong(self, "pcVipPastDueTime", VIP_EXPIRE_MS);
            setLong(self, "vitalityVipPastDueTime", VIP_EXPIRE_MS);
            setLong(self, "vitalityPcVipPastDueTime", VIP_EXPIRE_MS);
            // 称号一律给最高等级（服务端可能下发“普通用户”）
            setObj(self, "vipLabel", VIP_TOP_LABEL);
        } catch (Throwable ignored) {
        }
    }

    private static Field field(Class<?> c, String name) throws NoSuchFieldException {
        Class<?> cur = c;
        while (cur != null) {
            try {
                Field f = cur.getDeclaredField(name);
                f.setAccessible(true);
                return f;
            } catch (NoSuchFieldException e) {
                cur = cur.getSuperclass();
            }
        }
        throw new NoSuchFieldException(name);
    }

    private static Object get(Object o, String name) {
        try {
            return field(o.getClass(), name).get(o);
        } catch (Throwable t) {
            return null;
        }
    }

    private static void setInt(Object o, String name, int v) {
        try {
            field(o.getClass(), name).setInt(o, v);
        } catch (Throwable ignored) {
        }
    }

    private static void setLong(Object o, String name, long v) {
        try {
            field(o.getClass(), name).setLong(o, v);
        } catch (Throwable ignored) {
        }
    }

    private static void setObj(Object o, String name, Object v) {
        try {
            field(o.getClass(), name).set(o, v);
        } catch (Throwable ignored) {
        }
    }

    // ================= 3c. 次数/货币 bean 字段改写 =================

    /**
     * hook 这些 @Keep bean 的无参构造器，构造完立即改字段：
     *  - UserTimesVo: surplus/total=999999, isUsed=false
     *  - UserTimeCenterDetail: 两个 UserTimesVo 同上
     *  - Threshold: frequency=999999
     *  - CurrencySurplus: surplus=999999
     * 响应解析（gson 反序列化）不走构造器，所以另在字段写入时机上
     * 用“构造后延迟改”不可行 —— 改为 hook gson 反射字段写入不可行；
     * 实际做法：hook 反序列化完成后的回调入口不在 bean 层。
     * 因此这里的构造器改写只兜底手动 new 的场景；
     * 网络响应路径由 rewriteJson 与 User bean 字段改写覆盖。
     */
    private static void installTimesBeans(final XposedInterface xi, final ClassLoader cl) {
        // UserTimesVo 构造后改字段（手动 new 的路径）
        try {
            final Class<?> vo = Class.forName(
                    "com.wander.common.plugin.aiToolsFrequency.bean.UserTimesVo", false, cl);
            final Field surplus = vo.getDeclaredField("surplus");
            final Field total = vo.getDeclaredField("total");
            final Field isUsed = vo.getDeclaredField("isUsed");
            surplus.setAccessible(true);
            total.setAccessible(true);
            isUsed.setAccessible(true);
            xi.hook(vo.getDeclaredConstructor()).intercept(chain -> {
                Object self = chain.proceed();
                if (Config.on(TARGET, K_TIMES, true)) {
                    try {
                        surplus.setInt(self, 999999);
                        total.setInt(self, 999999);
                        isUsed.set(self, Boolean.FALSE);
                    } catch (Throwable ignored) {
                    }
                }
                return self;
            });
        } catch (Throwable t) {
            log(xi, "skip UserTimesVo: " + t);
        }

        // CurrencySurplus(J) 构造器：数值改大
        try {
            final Class<?> cs = Class.forName(
                    "com.wander.common.currency.api.bean.CurrencySurplus", false, cl);
            xi.hook(cs.getDeclaredConstructor(long.class)).intercept(chain -> {
                Object self = chain.proceed();
                if (Config.on(TARGET, K_TIMES, true)) {
                    try {
                        Field f = cs.getDeclaredField("surplus");
                        f.setAccessible(true);
                        f.setLong(self, 999999L);
                    } catch (Throwable ignored) {
                    }
                }
                return self;
            });
        } catch (Throwable t) {
            log(xi, "skip CurrencySurplus: " + t);
        }
    }

    // ================= 4. 本地缓存层 =================

    /**
     * SharedPreferences 写入拦截：
     *  - K_TIMES: "user_times"/"times"/"count" 类 key 写大值
     *  - K_ADS:   广告展示计数 key 不累加（写成 0）
     */
    private static void installPrefsGuard(final XposedInterface xi, final ClassLoader cl) {
        try {
            final Class<?> ed = Class.forName("android.app.SharedPreferencesImpl$EditorImpl", false, cl);
            for (final String m : new String[]{"putInt", "putLong"}) {
                forEachMethod(ed, m, mm -> xi.hook(mm).intercept(chain -> {
                    try {
                        String k = (String) chain.getArg(0);
                        int v = (Integer) chain.getArg(1);
                        Number nv = guardKey(k, v);
                        if (nv != null) {
                            // libxposed Chain 用 proceed(Object[]) 替换参数
                            return chain.proceed(new Object[]{k, nv.intValue()});
                        }
                    } catch (Throwable ignored) {
                    }
                    return chain.proceed();
                }));
            }
        } catch (Throwable t) {
            log(xi, "skip prefs guard: " + t);
        }
    }

    private static Number guardKey(String k, int v) {
        if (k == null) return null;
        String kl = k.toLowerCase();
        boolean times = Config.on(TARGET, K_TIMES, true);
        boolean ads = Config.on(TARGET, K_ADS, true);
        if (ads && (kl.contains("adshow") || kl.contains("ad_show") || kl.contains("splashcount")
                || kl.contains("skip_ad_count") || kl.contains("last_has_skip_ad_count"))) {
            return 0;
        }
        if (times && (kl.contains("usetimes") || kl.contains("used_times")
                || kl.contains("user_times") || kl.contains("todayused")
                || (kl.contains("times") && !kl.contains("timestamp") && kl.contains("use")))) {
            return 0; // 已用次数清零
        }
        return null;
    }

    // ================= 5. 运行时探针 =================

    /**
     * 延迟 8s 枚举关键类的方法签名与字段值写入日志。
     * 开关 K_DUMP，默认关。用于定位后续精确 hook 点。
     */
    private static void installDump(final XposedInterface xi, final ClassLoader cl) {
        if (!Config.on(TARGET, K_DUMP, false)) return;
        postDelayed(() -> {
            if (dumped) return;
            dumped = true;
            try {
                dump(xi, cl);
            } catch (Throwable t) {
                log(xi, "dump fail: " + t);
            }
        }, 8000L);
    }

    private static void dump(XposedInterface xi, ClassLoader cl) throws Exception {
        StringBuilder sb = new StringBuilder("\n==== Soutu runtime dump ====\n");
        String[] classes = {
                "com.wander.android.searchpicturetool.model.ʻـ",
                "com.wander.android.searchpicturetool.model.bean.VipData",
                "on.ˎ",
                "com.wander.android.searchpicturetool.launch.ʻ",
                "com.wander.android.searchpicturetool.launch.SplashAdSwitch",
                "com.wander.android.searchpicturetool.launch.SelfLaunchAdsBean",
                "com.wander.common.vip.VipServiceImpl",
                "com.wander.common.vip.api.bean.User",
                "com.wander.common.plugin.aiToolsFrequency.bean.UserTimesVo",
                "com.wander.common.plugin.aiToolsFrequency.bean.UserTimeCenterDetail",
                "com.wander.common.plugin.aiToolsFrequency.bean.Threshold",
                "com.wander.common.currency.api.bean.CurrencySurplus",
        };
        for (String name : classes) {
            try {
                Class<?> c = Class.forName(name, false, cl);
                sb.append("\n-- ").append(name).append(" --\n");
                for (Field f : c.getDeclaredFields()) {
                    sb.append(" F ").append(Modifier.toString(f.getModifiers()))
                            .append(' ').append(f.getType().getSimpleName())
                            .append(' ').append(f.getName()).append('\n');
                    if (Modifier.isStatic(f.getModifiers())) {
                        f.setAccessible(true);
                        Object v = f.get(null);
                        if (v instanceof String || v instanceof Boolean || v instanceof Integer) {
                            sb.append("   = ").append(v).append('\n');
                        }
                    }
                }
                for (Method m : c.getDeclaredMethods()) {
                    sb.append(" M ").append(m.getName())
                            .append(java.util.Arrays.toString(m.getParameterTypes()))
                            .append(" -> ").append(m.getReturnType().getSimpleName()).append('\n');
                }
            } catch (Throwable t) {
                sb.append("\n-- ").append(name).append(" : ").append(t).append('\n');
            }
        }
        log(xi, sb.toString());
    }

    private static void postDelayed(Runnable r, long ms) {
        new android.os.Handler(android.os.Looper.getMainLooper()).postDelayed(r, ms);
    }

    // ---------------- helper ----------------

    private interface ConsVisitor {
        void accept(java.lang.reflect.Constructor<?> c);
    }

    private static void forEachConstructor(Class<?> c, ConsVisitor v) {
        boolean found = false;
        for (java.lang.reflect.Constructor<?> k : c.getDeclaredConstructors()) {
            v.accept(k);
            found = true;
        }
        if (!found) throw new NoSuchMethodError("<init>");
    }

    private interface MethodVisitor {
        void accept(Method m);
    }

    private static void forEachMethod(Class<?> c, String name, MethodVisitor visitor) {
        boolean found = false;
        for (Method m : c.getDeclaredMethods()) {
            if (m.getName().equals(name)) {
                visitor.accept(m);
                found = true;
            }
        }
        if (!found) throw new NoSuchMethodError(name);
    }

    private static void log(XposedInterface xi, String msg) {
        try {
            xi.log(android.util.Log.INFO, TAG.trim(), msg);
        } catch (Throwable ignored) {
        }
    }

    static final java.util.List<HookFeature> FEATURES = java.util.Arrays.asList(
            new HookFeature("soutu_vip", "搜图神器·会员",
                    "VipData/会员单例运行时置为已开通", "搜图神器", false, true),
            new HookFeature("soutu_unlimited_times", "搜图神器·次数不限",
                    "网络响应与本地缓存的剩余次数改写", "搜图神器", false, true),
            new HookFeature("soutu_block_ads", "搜图神器·屏蔽开屏广告",
                    "开屏广告开关与展示计数拦截", "搜图神器", true, true),
            new HookFeature("soutu_dump_classes", "搜图神器·运行时探针",
                    "启动 8s 后 dump 关键类签名到日志，供精调", "高级", false, false),
            new HookFeature("soutu_log_network", "搜图神器·网络日志",
                    "记录 VIP/次数相关接口响应片段", "高级", false, false)
    );
}

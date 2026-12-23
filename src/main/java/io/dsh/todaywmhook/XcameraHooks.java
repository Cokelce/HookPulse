package io.dsh.todaywmhook;

import io.github.libxposed.api.XposedInterface;

import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.util.Arrays;
import java.util.Collection;

/**
 * 今日水印相机 (com.xhey.xcamera) 的 hook 实现（libxposed API 102）。
 * 每个 hook 都读取 Config 中的开关，关闭时 chain.proceed() 走原逻辑，实现设置页改开关实时生效。
 */
public final class XcameraHooks {

    static final String TARGET = "com.xhey.xcamera";
    static final String TAG = "[HookPulse] ";

    static final String K_PERSONAL = "vip_personal";
    static final String K_TEAM = "vip_team";
    static final String K_EXPIRY = "expiry_2099";
    static final String K_QUOTA_WM = "quota_watermark";
    static final String K_QUOTA_ADDTEXT = "quota_addtext";
    static final String K_QUOTA_BEIPAI = "quota_beipai";
    static final String K_ADS = "block_ads";
    static final String K_BATCH_SELECT = "batch_select_limit";
    static final String K_VERIFY = "verify_pass";
    static final String K_EDIT_TIME = "edit_time_location";

    /** 2099-09-09 00:00:00 +08:00。 */
    static final long VIP_EXPIRE_2099 = 4092566400L;

    private XcameraHooks() {}

    public static void install(final XposedInterface xi, final ClassLoader cl) {
        log(xi, "loaded into " + TARGET + " (process " + android.os.Process.myPid() + ")");
        installPersonalVip(xi, cl);
        installTeamBenefits(xi, cl);
        installQuotas(xi, cl);
        installAds(xi, cl);
        installExtras(xi, cl);
    }

    // ---------------- 个人会员 ----------------
    private static void installPersonalVip(final XposedInterface xi, final ClassLoader cl) {
        final String P = "com.xhey.app.ua.api.bean.VipInfo";
        hookAll(xi, cl, P, "isVip", K_PERSONAL, Boolean.TRUE);
        hookAll(xi, cl, P, "isAdFreeVip", K_ADS, Boolean.TRUE);
        hookAll(xi, cl, P, "getVipExpireTime", K_EXPIRY, Long.valueOf(VIP_EXPIRE_2099));
        hookAll(xi, cl, P, "getAdFreeVipExpireTime", K_EXPIRY, Long.valueOf(VIP_EXPIRE_2099));
        hookAll(xi, cl, P, "getVipLevel", K_PERSONAL, Integer.valueOf(4));
        hookAll(xi, cl, P, "getRemoveWatermarkCounts", K_QUOTA_WM, Integer.valueOf(Integer.MAX_VALUE));

        final String S = "com.xhey.app.ua.api.bean.VIPS";
        hookAll(xi, cl, S, "isVip", K_PERSONAL, Boolean.TRUE);
        hookAll(xi, cl, S, "getExpireTime", K_EXPIRY, Long.valueOf(VIP_EXPIRE_2099));

        // VipStatus.isVip：同时改 expireTime 字段（两个开关分别判断）
        try {
            final Class<?> vs = Class.forName("com.xhey.foundation.model.vip.VipStatus", false, cl);
            final Field expire = vs.getDeclaredField("expireTime");
            expire.setAccessible(true);
            forEachMethod(vs, "isVip", m -> xi.hook(m).intercept(chain -> {
                if (Config.on(TARGET, K_EXPIRY, true)) {
                    try { expire.setLong(chain.getThisObject(), VIP_EXPIRE_2099); } catch (Throwable ignored) {}
                }
                if (Config.on(TARGET, K_PERSONAL, true)) return Boolean.TRUE;
                return chain.proceed();
            }));
            for (String m : new String[]{"isVVip", "isSVipKid", "isBaseVip", "isSyncRawPictureEnabled"}) {
                hookAll(xi, cl, "com.xhey.foundation.model.vip.VipStatus", m, K_TEAM, Boolean.TRUE);
            }
        } catch (Throwable t) {
            log(xi, "skip VipStatus hooks : " + t);
        }

        // PersonalVipHelper 一系列布尔判断
        String ph = "com.xhey.xcamera.business.PersonalVipHelper";
        for (String m : new String[]{"D", "I", "K", "L", "M", "O", "k", "o", "G", "j", "l"}) {
            hookAll(xi, cl, ph, m, K_PERSONAL, Boolean.TRUE);
        }

        // VipFeature -> NONE
        try {
            Class<?> feature = Class.forName(ph + "$VipFeature", false, cl);
            final Object none = feature.getField("NONE").get(null);
            for (final String m : new String[]{"s", "v", "C"}) {
                forEachMethod(Class.forName(ph, false, cl), m, mm -> xi.hook(mm).intercept(chain -> {
                    if (Config.on(TARGET, K_PERSONAL, true)) return none;
                    return chain.proceed();
                }));
            }
        } catch (Throwable t) {
            log(xi, "skip VipFeature hooks : " + t);
        }
    }

    // ---------------- 团队权益 ----------------
    private static void installTeamBenefits(final XposedInterface xi, final ClassLoader cl) {
        String gh = "com.xhey.xcamera.business.GroupVipHelper";
        for (String m : new String[]{"B", "O", "P", "Q", "R", "S", "T", "U", "V", "W", "X",
                "Y", "Z", "a0", "b0", "c0", "d0", "e0", "f0", "g0", "o", "p", "w0"}) {
            hookAll(xi, cl, gh, m, K_TEAM, Boolean.TRUE);
        }

        String vb = "com.xhey.foundation.model.vip.VipStatus$VipBenefits";
        try {
            Class<?> c = Class.forName(vb, false, cl);
            for (final Method m : c.getDeclaredMethods()) {
                if (m.getReturnType() == int.class && m.getParameterTypes().length == 0) {
                    xi.hook(m).intercept(chain -> {
                        if (Config.on(TARGET, K_TEAM, true)) return Integer.valueOf(1);
                        return chain.proceed();
                    });
                }
            }
            hookAll(xi, cl, vb, "isVipBenefitEqualToOne", K_TEAM, Boolean.TRUE);
        } catch (Throwable t) {
            log(xi, "skip VipBenefits : " + t);
        }
    }

    // ---------------- 次数限制 ----------------
    private static void installQuotas(final XposedInterface xi, final ClassLoader cl) {
        // 拍照后加字
        try {
            final Class<?> result = Class.forName(
                    "com.xhey.xcamera.ui.edit.addtext.CheckAddTextQuotaResult", false, cl);
            final Object pass = result.getField("SUCCESS_IS_VIP").get(null);
            Class<?> vm = Class.forName("com.xhey.xcamera.ui.edit.EditActivityViewModel", false, cl);
            for (Method m : vm.getDeclaredMethods()) {
                if (m.getName().equals("h") && m.getParameterTypes().length == 1
                        && m.getParameterTypes()[0].getName().equals("kotlin.coroutines.Continuation")) {
                    xi.hook(m).intercept(chain -> {
                        if (Config.on(TARGET, K_QUOTA_ADDTEXT, true)) return pass;
                        return chain.proceed();
                    });
                }
            }
        } catch (Throwable t) {
            log(xi, "skip add-text quota : " + t);
        }
        hookAll(xi, cl, "com.xhey.xcamera.ui.edit.addtext.AddTextDailyOnceQueryResponse",
                "getUsed", K_QUOTA_ADDTEXT, Boolean.FALSE);
        // 边拍边拼 p34.d() = isLimited
        hookAll(xi, cl, "p34", "d", K_QUOTA_BEIPAI, Boolean.FALSE);
    }

    // ---------------- 广告 ----------------
    private static void installAds(final XposedInterface xi, final ClassLoader cl) {
        hookNoop(xi, cl, "com.cqyh.cqadsdk.CQAdSDKManager", "initConfig", K_ADS);
        hookNoop(xi, cl, "com.cqyh.cqadsdk.yq.appsdkdex.CQYqAdSdk", "start", K_ADS);
        hookNoop(xi, cl, "com.cqyh.cqadsdk.core.view.component.tip.SplashInteractAdTip", "showAd", K_ADS);
        hookNoop(xi, cl, "com.cqyh.cqadsdk.core.view.component.dialog.DownloadDialog", "showAd", K_ADS);
        String[] loaders = {
            "com.cqyh.cqadsdk.mediation.ad.express.CQExpressAdImpl",
            "com.cqyh.cqadsdk.adapter.wm.reward.CQWmNativeRewardAdAdapter",
            "com.cqyh.cqadsdk.adapter.api.reward.CQApiRewardAdAdapter",
            "com.cqyh.cqadsdk.adapter.api.interstitial.CQApiInterstitialAdAdapter",
            "com.cqyh.cqadsdk.adapter.api.nativeAd.CQApiNativeAdAdapter",
            "com.cqyh.cqadsdk.adapter.api.splash.CQApiSplashAdAdapter",
            "com.cqyh.cqadsdk.yq.appsdkdex.ads.CQYqAdRewardVideo",
            "com.cqyh.cqadsdk.yq.appsdkdex.ads.CQYqAdSplashAd",
            "com.cqyh.cqadsdk.yq.appsdkdex.ads.CQYqAdInterstitial",
            "com.cqyh.cqadsdk.yq.appsdkdex.ads.CQYqAdNativeExpress",
            "com.cqyh.cqadsdk.yq.appsdkdex.ads.CQYqAdNativePot"
        };
        for (String cls : loaders) {
            hookNoop(xi, cl, cls, "load", K_ADS);
            hookNoop(xi, cl, cls, "loadAdm", K_ADS);
        }
        hookNoop(xi, cl, "com.cqyh.cqadsdk.core.view.reward.RewardAdSkipView", "skipAd", K_ADS);
        hookNoop(xi, cl, "com.cqyh.cqadsdk.core.ad.CQAdClickMgr", "onClick", K_ADS);
    }

    // ---------------- 额外解除 ----------------
    private static void installExtras(final XposedInterface xi, final ClassLoader cl) {
        // 1) 批量选择上限（s6(int) = 校验已选数量是否超过 max，超过则 toast 并返回 true）
        try {
            final Class<?> c = Class.forName(
                    "com.xhey.xcamera.ui.localpreview.LocalPictureSelectorActivity", false, cl);
            forEachMethod(c, "s6", m -> xi.hook(m).intercept(chain -> {
                if (!Config.on(TARGET, K_BATCH_SELECT, true)) return chain.proceed();
                try {
                    Object vm = callNoArg(chain.getThisObject(), "M4");
                    Object list = callNoArg(vm, "H2");
                    if (list instanceof Collection && !((Collection<?>) list).isEmpty()) {
                        return Boolean.FALSE; // 跳过“最多选择 N 张”限制
                    }
                } catch (Throwable ignored) {
                }
                return chain.proceed();
            }));
        } catch (Throwable t) {
            log(xi, "skip batch select limit : " + t);
        }

        // 2) 验真状态映射：fim.p(int) 把服务端返回码转成 VerifyStatus
        try {
            final Class<?> status = Class.forName(
                    "com.xhey.xcamera.ui.verification.VerifyStatus", false, cl);
            final Object ok = status.getField("VERIFY_OK").get(null);
            final Class<?> fim = Class.forName("fim", false, cl);
            final Field seen = fim.getDeclaredField("i");
            seen.setAccessible(true);
            forEachMethod(fim, "p", m -> xi.hook(m).intercept(chain -> {
                if (!Config.on(TARGET, K_VERIFY, true)) return chain.proceed();
                try {
                    if (chain.getArg(0) instanceof Integer) {
                        seen.setInt(chain.getThisObject(), (Integer) chain.getArg(0));
                    }
                } catch (Throwable ignored) {
                }
                return ok;
            }));
        } catch (Throwable t) {
            log(xi, "skip verify status : " + t);
        }

        // 3) 时间/地点可编辑：WatermarkEditItem.isContentEditable() 对 editType==5 返回 false
        try {
            final Class<?> c = Class.forName("com.xhey.xcamera.ui.newEdit.WatermarkEditItem", false, cl);
            final Field type = c.getDeclaredField("editType");
            type.setAccessible(true);
            forEachMethod(c, "isContentEditable", m -> xi.hook(m).intercept(chain -> {
                if (!Config.on(TARGET, K_EDIT_TIME, true)) return chain.proceed();
                try {
                    if (type.getInt(chain.getThisObject()) == 5) return Boolean.TRUE;
                } catch (Throwable ignored) {
                }
                return chain.proceed();
            }));
        } catch (Throwable t) {
            log(xi, "skip edit time/location : " + t);
        }
    }

    // ---------------- 通用 helper ----------------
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

    private static Object callNoArg(Object obj, String name) throws Exception {
        Class<?> c = obj.getClass();
        while (c != null) {
            for (Method m : c.getDeclaredMethods()) {
                if (m.getName().equals(name) && m.getParameterTypes().length == 0) {
                    m.setAccessible(true);
                    return m.invoke(obj);
                }
            }
            c = c.getSuperclass();
        }
        throw new NoSuchMethodException(name);
    }

    private static void hookAll(final XposedInterface xi, ClassLoader cl, String cls, final String name,
                                final String key, final Object value) {
        try {
            Class<?> c = Class.forName(cls, false, cl);
            forEachMethod(c, name, m -> xi.hook(m).intercept(chain -> {
                if (!Config.on(TARGET, key, true)) return chain.proceed();
                return value;
            }));
        } catch (Throwable t) {
            log(xi, "skip " + cls + "." + name + " : " + t);
        }
    }

    private static void hookNoop(final XposedInterface xi, ClassLoader cl, String cls, final String name,
                                 final String key) {
        try {
            Class<?> c = Class.forName(cls, false, cl);
            forEachMethod(c, name, m -> xi.hook(m).intercept(chain -> {
                if (!Config.on(TARGET, key, true)) return chain.proceed();
                return null;
            }));
        } catch (Throwable t) {
            log(xi, "skip noop " + cls + "." + name + " : " + t);
        }
    }

    private static void log(XposedInterface xi, String msg) {
        try {
            xi.log(android.util.Log.INFO, TAG.trim(), msg);
        } catch (Throwable ignored) {
        }
    }

    /** 设置页展示用：按分类列出全部功能。 */
    static final java.util.List<HookFeature> FEATURES = Arrays.asList(
            new HookFeature("vip_personal", "个人会员",
                    "水印编辑、高清拍摄、地点设置、隐藏官方 LOGO 等", "会员身份", false, true),
            new HookFeature("vip_team", "团队会员",
                    "团队权益页全部带会员标记的功能", "会员身份", false, true),
            new HookFeature("expiry_2099", "有效期 2099-09-09",
                    "个人与团队会员到期时间统一显示", "会员身份", false, true),
            new HookFeature("quota_watermark", "去水印次数不限",
                    "解除去水印次数上限", "使用次数", false, true),
            new HookFeature("quota_addtext", "加字次数不限",
                    "拍照后加字每日次数不受限", "使用次数", false, true),
            new HookFeature("quota_beipai", "边拍边拼次数不限",
                    "解除边拍边拼每日 5 次限制", "使用次数", false, true),
            new HookFeature("batch_select_limit", "批量选择张数不限",
                    "解除一次最多选 30 张照片/视频的限制", "使用次数", false, true),
            new HookFeature("block_ads", "屏蔽广告",
                    "开屏、插屏、激励、信息流广告加载与展示全部拦截", "广告", true, true),
            new HookFeature("verify_pass", "验真显示通过",
                    "只改本机状态显示，服务端仍会判定", "高级", false, true),
            new HookFeature("edit_time_location", "时间地点可编辑",
                    "放开编辑入口，修改后验真可能不通过", "高级", false, true)
    );
}

package io.dsh.todaywmhook;

import android.view.View;
import android.view.ViewGroup;

import io.github.libxposed.api.XposedInterface;

import java.lang.reflect.Method;
import java.util.Arrays;
import java.util.List;

/**
 * biubiu加速器 (com.njh.biubiu) 的 hook 实现（libxposed API 102）。
 *
 * 判定链（来自 5.11.1 逆向）：
 *  - 启动加速：CheckSpeedupResult.canSpeedup / needCheckByLeftTime / leftSpeedUpSec
 *    （消费点 PingDetailPresenter$g.a、SpeedupInterceptor$h.a）
 *  - 引擎轮询：GameSpeedupCheckInfo（magarpc DTO，writeToParcel 后进引擎）
 *  - 会员卡显示：MineUserInfoController.r(UserInfoDTO)，按 memberCards 的
 *    BannerCardDTO.content 分发 mobileMember / pcMember
 *  - 插屏广告开关：ic/a.j()（AdShowRuleResolver.n 场景闸门）
 *  - 免广告领时长 / 去开屏(isVip) / Root 绕过：由 HookVip 模块负责，本模块不再重复实现
 *  - 开屏广告：GMSplashFragment.closeSplash -> closeSplash(true)
 */
public final class BiubiuHooks {

    static final String TARGET = "com.njh.biubiu";
    static final String TAG = "[HookPulse] ";

    static final String K_DURATION = "bb_duration_unlock";
    static final String K_ADS = "bb_block_ads";
    static final String K_VIP_UI = "bb_vip_ui";

    /** 会员卡到期时间戳：2099-09-09 00:00:00 UTC+8。 */
    static final long VIP_EXPIRE_2099 = 4092566400000L;

    private static volatile XposedInterface sXi;

    private BiubiuHooks() {}

    public static void install(final XposedInterface xi, final ClassLoader cl) {
        sXi = xi;
        log(xi, "loaded into " + TARGET + " (pid " + android.os.Process.myPid() + ")");
        installDurationUnlock(xi, cl);
        installAdBlocking(xi, cl);
        installVipUi(xi, cl);
    }

    // ---------------- 加速时长解锁 ----------------

    private static void installDurationUnlock(final XposedInterface xi, final ClassLoader cl) {
        // CheckSpeedupResult 两个构造：非会员/时长为 0 的结果一律改写为可加速 + 30 万秒余量
        final String RES = "com.njh.ping.speedup.check.CheckSpeedupResult";
        hookAllConstructors(xi, cl, RES, chain -> {
            Object self = chain.getThisObject();
            if (!Config.on(TARGET, K_DURATION, true)) return chain.proceed();
            try {
                setBool(self, "canSpeedup", true);
                setBool(self, "needCheckByLeftTime", false);
                setLong(self, "leftSpeedUpSec", 300000L);
            } catch (Throwable t) {
                log(xi, "CheckSpeedupResult patch: " + t);
            }
            return chain.proceed();
        });

        // 引擎轮询 DTO（跨进程传递，构造后立即补字段）
        hookAllConstructors(xi, cl,
                "com.njh.ping.awdoor.service.magarpc.dto.GameSpeedupCheckInfo", chain -> {
            Object self = chain.getThisObject();
            if (!Config.on(TARGET, K_DURATION, true)) return chain.proceed();
            try {
                setInt(self, "canSpeedup", 1);
                setInt(self, "needCheckByLeftTime", 0);
                setLong(self, "leftSpeedUpSec", 300000L);
            } catch (Throwable t) {
                log(xi, "GameSpeedupCheckInfo patch: " + t);
            }
            return chain.proceed();
        });

        // 低时长弹窗：无条件隐藏
        hookVoid(xi, cl, "com.njh.ping.speedup.detail.fragment.PingDetailPresenter",
                "checkPingDurationTips", chain -> {
            if (Config.on(TARGET, K_DURATION, true)) {
                try {
                    callHide(chain.getThisObject());
                } catch (Throwable t) {
                    log(xi, "hide tips: " + t);
                }
                return null;
            }
            return chain.proceed();
        });
    }

    private static void callHide(Object presenter) throws Exception {
        Class<?> view = presenter.getClass().getMethod("getDurationInfo").getReturnType() == null
                ? null : null;
        // 直接找 mView 上的 hidePingLeftDurationTips
        Object mView = getField(presenter, "mView");
        if (mView == null) return;
        for (Method m : mView.getClass().getMethods()) {
            if (m.getName().equals("hidePingLeftDurationTips")) {
                m.setAccessible(true);
                m.invoke(mView);
                return;
            }
        }
    }

    // ---------------- 广告屏蔽 ----------------

    private static void installAdBlocking(final XposedInterface xi, final ClassLoader cl) {
        // 插屏/信息流场景开关：ic/a.j() 恒 false（AdShowRuleResolver.n 直接判 scene_switch 拒绝）
        hookAll(xi, cl, "ic.a", "j", K_ADS, Boolean.FALSE);

        // 开屏：initView 直接关门跳主页
        try {
            Class<?> splash = Class.forName(
                    "com.njh.ping.ad.splash.GMSplashFragment", false, cl);
            Method m = splash.getDeclaredMethod("initView");
            xi.hook(m).intercept(chain -> {
                if (!Config.on(TARGET, K_ADS, true)) return chain.proceed();
                try {
                    Method close = splash.getDeclaredMethod("closeSplash", boolean.class);
                    close.setAccessible(true);
                    close.invoke(chain.getThisObject(), Boolean.TRUE);
                } catch (Throwable t) {
                    log(xi, "splash close: " + t);
                }
                return null;
            });
        } catch (Throwable t) {
            log(xi, "skip splash hook : " + t);
        }
    }

    // ---------------- 会员卡 UI ----------------

    private static void installVipUi(final XposedInterface xi, final ClassLoader cl) {
        try {
            Class<?> ctrl = Class.forName(
                    "com.njh.ping.mine.controller.MineUserInfoController", false, cl);
            Class<?> userDto = Class.forName(
                    "com.njh.ping.mine.api.model.ping_server.user.base.GetUserInfoByIdResponse$UserInfoDTO", false, cl);
            Method r = ctrl.getDeclaredMethod("r", userDto);
            xi.hook(r).intercept(chain -> {
                Object ret = chain.proceed();
                if (!Config.on(TARGET, K_VIP_UI, true)) return ret;
                Object dto = chain.getArgs().isEmpty() ? null : chain.getArg(0);
                if (dto == null) return ret;
                try {
                    // 会员标识（图标）：memberTag.memberType = 2 (TYPE_MEMBER_ALL，最高)
                    try {
                        Object tag = dto.getClass().getField("memberTag").get(dto);
                        if (tag == null) {
                            tag = userDto.getClass()
                                    .getClassLoader()
                                    .loadClass("com.njh.ping.mine.api.model.ping_server.user.base.GetUserInfoByIdResponse$MemberInfoDTO")
                                    .getConstructor().newInstance();
                            dto.getClass().getField("memberTag").set(dto, tag);
                        }
                        tag.getClass().getField("memberType").setLong(tag, 2L);
                    } catch (Throwable t) {
                        log(xi, "memberTag patch: " + t);
                    }
                    Object cards = dto.getClass().getField("memberCards").get(dto);
                    if (cards instanceof List && !((List<?>) cards).isEmpty()) {
                        // 已有会员卡：把有效时间统一改到 2099
                        for (Object card : (List<?>) cards) {
                            try {
                                card.getClass().getField("validTime").setLong(card, VIP_EXPIRE_2099);
                            } catch (Throwable ignored) {
                            }
                        }
                        return ret;
                    }
                    // 没有会员卡：注入一张假的 mobileMember 卡
                    Object banner = userDto.getClass()
                            .getClassLoader()
                            .loadClass("com.njh.ping.mine.api.model.ping_server.user.base.GetUserInfoByIdResponse$BannerCardDTO")
                            .getConstructor().newInstance();
                    banner.getClass().getField("content").set(banner, "mobileMember");
                    banner.getClass().getField("validTime").setLong(banner, VIP_EXPIRE_2099);
                    banner.getClass().getField("needLogin").setBoolean(banner, false);
                    java.util.ArrayList<Object> list = new java.util.ArrayList<>(1);
                    list.add(banner);
                    dto.getClass().getField("memberCards").set(dto, list);
                } catch (Throwable t) {
                    log(xi, "vip ui patch: " + t);
                }
                return ret;
            });
        } catch (Throwable t) {
            log(xi, "skip vip ui : " + t);
        }
    }

    // ---------------- 通用 helper（与 XcameraHooks 相同风格） ----------------

    private interface CtorVisitor {
        Object accept(XposedInterface.Chain chain) throws Throwable;
    }

    private static void hookAllConstructors(XposedInterface xi, ClassLoader cl, String cls,
                                            final CtorVisitor visitor) {
        try {
            Class<?> c = Class.forName(cls, false, cl);
            for (java.lang.reflect.Constructor<?> ctor : c.getDeclaredConstructors()) {
                try {
                    xi.hook(ctor).intercept(chain -> visitor.accept(chain));
                } catch (Throwable ignored) {
                }
            }
        } catch (Throwable t) {
            log(xi, "skip ctors " + cls + " : " + t);
        }
    }

    private interface MethodVisitor {
        Object accept(XposedInterface.Chain chain) throws Throwable;
    }

    private static void hookVoid(XposedInterface xi, ClassLoader cl, String cls, String name,
                                 final MethodVisitor visitor) {
        try {
            Class<?> c = Class.forName(cls, false, cl);
            boolean found = false;
            for (Method m : c.getDeclaredMethods()) {
                if (!m.getName().equals(name)) continue;
                found = true;
                xi.hook(m).intercept(chain -> visitor.accept(chain));
            }
            if (!found) throw new NoSuchMethodError(name);
        } catch (Throwable t) {
            log(xi, "skip " + cls + "." + name + " : " + t);
        }
    }

    private static void hookAll(XposedInterface xi, ClassLoader cl, String cls, String name,
                                final String key, final Object value) {
        try {
            Class<?> c = Class.forName(cls, false, cl);
            boolean found = false;
            for (Method m : c.getDeclaredMethods()) {
                if (!m.getName().equals(name)) continue;
                found = true;
                final Object v = value;
                xi.hook(m).intercept(chain -> {
                    if (!Config.on(TARGET, key, true)) return chain.proceed();
                    return v;
                });
            }
            if (!found) throw new NoSuchMethodError(name);
        } catch (Throwable t) {
            log(xi, "skip " + cls + "." + name + " : " + t);
        }
    }

    private static Object getField(Object obj, String name) throws Exception {
        Class<?> c = obj.getClass();
        while (c != null) {
            try {
                java.lang.reflect.Field f = c.getDeclaredField(name);
                f.setAccessible(true);
                return f.get(obj);
            } catch (NoSuchFieldException ignored) {
            }
            c = c.getSuperclass();
        }
        return null;
    }

    private static void setBool(Object o, String f, boolean v) throws Exception {
        java.lang.reflect.Field fl = o.getClass().getDeclaredField(f);
        fl.setAccessible(true);
        fl.setBoolean(o, v);
    }

    private static void setInt(Object o, String f, int v) throws Exception {
        java.lang.reflect.Field fl = o.getClass().getDeclaredField(f);
        fl.setAccessible(true);
        fl.setInt(o, v);
    }

    private static void setLong(Object o, String f, long v) throws Exception {
        java.lang.reflect.Field fl = o.getClass().getDeclaredField(f);
        fl.setAccessible(true);
        fl.setLong(o, v);
    }

    private static void log(XposedInterface xi, String msg) {
        try {
            xi.log(android.util.Log.INFO, TAG.trim(), msg);
        } catch (Throwable ignored) {
        }
    }

    /** 设置页展示用。 */
    static final List<HookFeature> FEATURES = Arrays.asList(
            new HookFeature(K_DURATION, "加速时长解锁",
                    "时长校验全部通过（canSpeedup=true、余量 30 万秒），低时长弹窗隐藏，游客可用", "加速", false, false),
            new HookFeature(K_ADS, "屏蔽广告",
                    "开屏直接跳主页、插屏/信息流场景关闭", "广告", false, false),
            new HookFeature(K_VIP_UI, "会员卡显示",
                    "我的页显示手机端 VIP 卡，到期 2099-09-09；已有卡则统一到期时间（仅显示，不影响服务端）", "显示", false, false)
    );
}

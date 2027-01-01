package io.github.yangyh02.aja;

import android.content.Context;
import android.content.pm.PackageManager;
import android.hardware.display.DisplayManager;
import android.hardware.display.VirtualDisplay;
import android.os.Build;
import android.os.IBinder;
import android.view.Display;
import android.view.Surface;

/** One output-only game display. All remote operations are serialized by GameLauncher. */
final class SessionDisplay {
    // AOSP android-15.0.0_r1 DisplayManager.java. These extra bits are not
    // public SDK contracts. Ask only on supported releases, then read Display.
    private static final int TOUCH = 1 << 6, DESTROY_ON_REMOVAL = 1 << 8;
    private static final int TRUSTED = 1 << 10, OWN_FOCUS = 1 << 14, KEEP_TOP_FOCUS = 1 << 16;
    // Android 15 DisplayManager: these concern only a newly created secondary
    // display group. Never request dismissal or modification of the phone keyguard.
    private static final int OWN_GROUP = 1 << 11, INDEPENDENT_KEYGUARD = 1 << 12;
    static final int BASE = DisplayManager.VIRTUAL_DISPLAY_FLAG_PUBLIC
            | DisplayManager.VIRTUAL_DISPLAY_FLAG_OWN_CONTENT_ONLY | TOUCH | DESTROY_ON_REMOVAL;

    // Display.java uses a different namespace for effective flags.
    private static final int IS_TRUSTED = 1 << 7, HAS_FOCUS = 1 << 11, KEEPS_TOP = 1 << 12;
    private static final int INDEPENDENT_FLAGS = IS_TRUSTED | (1 << 8) | (1 << 9) | HAS_FOCUS | KEEPS_TOP;

    static boolean independent(Display d) {
        return Build.VERSION.SDK_INT >= 35 && d != null && d.getDisplayId() > 0 && d.isValid()
                && (d.getFlags() & INDEPENDENT_FLAGS) == INDEPENDENT_FLAGS;
    }

    static String capabilities(Display d) {
        int f = d.getFlags();
        boolean trusted = (f & IS_TRUSTED) != 0;
        boolean own = Build.VERSION.SDK_INT >= 34 && trusted && (f & HAS_FOCUS) != 0;
        return "实际独立焦点 " + (own ? "已启用" : "未启用") + " · 受信显示 " + (trusted ? "是" : "否")
                + (Build.VERSION.SDK_INT >= 35 ? " · 保留主屏焦点 " + (own && (f & KEEPS_TOP) != 0 ? "是" : "否") : "");
    }

    private VirtualDisplay display;
    private Surface surface;
    private IBinder token;
    private IBinder.DeathRecipient death;
    private int owner = -1, id = -1;

    boolean allocated() { return display != null; }
    boolean matches(int caller, int number) { return allocated() && caller == owner && number > 0 && number == id; }
    boolean valid() {
        return allocated() && display.getDisplay() != null && display.getDisplay().isValid()
                && display.getDisplay().getDisplayId() == id && id > 0;
    }
    int number() { return id; }

    static VirtualDisplay create(DisplayManager dm, Surface output, int flags) {
        return dm.createVirtualDisplay("AJA-game", VirtualPolicy.WIDTH, VirtualPolicy.HEIGHT,
                VirtualPolicy.DPI, output, flags);
    }

    // The UserService Context belongs to AJA, not to the shell UID. Use only a
    // package belonging to this process, never request grants or alter global settings.
    private static DisplayManager authorizedManager(Context app, int caller, boolean independent) throws Exception {
        if (Build.VERSION.SDK_INT < 34) throw new IllegalStateException("Android 14 以下不支持独立焦点");
        if (app == null) throw new IllegalStateException("Shizuku 未提供服务上下文");
        if (app.getApplicationInfo().uid != caller) throw new SecurityException("无法核对 AJA 调用方");
        int uid = android.os.Process.myUid();
        if (uid != 2000) throw new IllegalStateException("当前服务不是 shell 模式");
        Context shell = app.createPackageContext("com.android.shell", 0);
        if (!"com.android.shell".equals(shell.getPackageName()) || shell.getApplicationInfo().uid != uid)
            throw new SecurityException("系统 shell 归属不匹配");
        if (shell.checkPermission("android.permission.ADD_TRUSTED_DISPLAY",
                android.os.Process.myPid(), uid) != PackageManager.PERMISSION_GRANTED)
            throw new SecurityException("系统未授予 ADD_TRUSTED_DISPLAY");
        if (independent && (Build.VERSION.SDK_INT < 35
                || shell.checkPermission("android.permission.ADD_ALWAYS_UNLOCKED_DISPLAY",
                        android.os.Process.myPid(), uid) != PackageManager.PERMISSION_GRANTED))
            throw new SecurityException("系统不支持独立屏锁屏运行或未授予 ADD_ALWAYS_UNLOCKED_DISPLAY");
        return shell.getSystemService(DisplayManager.class);
    }

    // Takes ownership of the parcelled Surface, even on failure.
    VirtualCommand open(Context app, int caller, IBinder lease, IBinder.DeathRecipient onDeath,
                        Surface output, boolean independent) {
        if (allocated()) {
            output.release();
            return VirtualCommand.failed("已有虚拟屏");
        }
        surface = output;
        boolean ready = false;
        try {
            if (lease == null || !output.isValid()) return VirtualCommand.failed("会话或取图通道无效");
            DisplayManager manager = authorizedManager(app, caller, independent);
            lease.linkToDeath(onDeath, 0);
            token = lease;
            death = onDeath;
            int flags = BASE | TRUSTED | OWN_FOCUS;
            if (independent) flags |= OWN_GROUP | INDEPENDENT_KEYGUARD;
            display = create(manager, output, flags | (Build.VERSION.SDK_INT >= 35 ? KEEP_TOP_FOCUS : 0));
            if (display == null || display.getDisplay() == null) return VirtualCommand.failed("系统未返回独立屏");
            owner = caller;
            id = display.getDisplay().getDisplayId();
            if (!valid()) return VirtualCommand.failed("独立屏无效");
            if (independent && !independent(display.getDisplay()))
                return VirtualCommand.failed("系统未保留独立显示组、独立锁屏或焦点标志");
            ready = true;
            return new VirtualCommand(true, "Shizuku 建屏");
        } catch (Exception | LinkageError e) {
            return VirtualCommand.failed(VirtualCommand.exception(e));
        } finally {
            if (!ready) close();
        }
    }

    void replace(Surface next) {
        try {
            if (!valid() || !next.isValid()) throw new IllegalStateException("取图通道无效");
            display.setSurface(next);
            Surface old = surface;
            surface = next;
            old.release();
        } finally {
            if (surface != next) next.release();
        }
    }

    void close() {
        if (token != null) {
            try { token.unlinkToDeath(death, 0); } catch (RuntimeException ignored) { }
            token = null;
            death = null;
        }
        try {
            if (display != null) display.release();
        } finally {
            display = null;
            owner = id = -1;
            if (surface != null) surface.release();
            surface = null;
        }
    }
}

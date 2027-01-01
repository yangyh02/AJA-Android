package io.github.yangyh02.aja;

import android.content.ComponentName;
import android.content.Intent;
import android.content.ServiceConnection;
import android.content.pm.PackageManager;
import android.graphics.PixelFormat;
import android.graphics.Point;
import android.hardware.display.DisplayManager;
import android.hardware.display.VirtualDisplay;
import android.media.ImageReader;
import android.os.Binder;
import android.os.Build;
import android.os.Handler;
import android.os.IBinder;
import android.os.Looper;
import android.os.Parcel;
import android.os.SystemClock;
import android.view.Display;
import android.view.Surface;
import rikka.shizuku.Shizuku;

/** One virtual screen per user-confirmed queue. Never attach to the default display. */
final class VirtualGame implements ServiceConnection {
    // Main thread only. The service can be restarted while the worker of
    // its predecessor is still detaching a Surface or stopping a launch.
    private static int releasing, unresolvedId = -1;
    private final Handler main = new Handler(Looper.getMainLooper());
    private final CaptureService owner;
    private final Handler worker;
    final String game;
    private final Shizuku.UserServiceArgs args;
    private final IBinder lease = new Binder();
    private final DisplayManager displays;
    private volatile IBinder server;
    private volatile boolean closed;
    private volatile VirtualDisplay screen;
    private volatile boolean remote;
    private final boolean requestIndependent;
    private volatile boolean isolated;
    private volatile int id = -1;
    private boolean bound;
    private ImageReader reader;
    private long missingSince;
    private volatile boolean playing;
    private boolean checkedRoute;
    private String activity;
    private boolean infoCategory;
    volatile int windowId = -1;
    private volatile String windowState = "窗口未确认";
    private volatile long lastArrival;
    private volatile long arrivals;
    private boolean renewed;
    private long nextDiagnosis;

    VirtualGame(CaptureService context, Handler background, String pkg) {
        this(context, background, pkg, false);
    }

    VirtualGame(CaptureService context, Handler background, String pkg, boolean requestIndependent) {
        owner = context;
        this.requestIndependent = requestIndependent && Build.VERSION.SDK_INT >= 35;
        displays = context.getSystemService(DisplayManager.class);
        worker = background;
        game = pkg;
        args = new Shizuku.UserServiceArgs(new ComponentName(context, GameLauncher.class))
                .daemon(false).tag("aja-virtual-" + java.util.UUID.randomUUID())
                .processNameSuffix("aja_virtual").version(15);
    }

    static boolean available() {
        try {
            return Shizuku.pingBinder() && Shizuku.getVersion() >= 13 &&
                    Shizuku.checkSelfPermission() == PackageManager.PERMISSION_GRANTED;
        } catch (RuntimeException e) { return false; }
    }

    void start() {
        if (releasing != 0) owner.taskStatus("正在等待上次虚拟屏释放");
        startWhenReleased(SystemClock.elapsedRealtime() + 12000);
    }

    private void startWhenReleased(long deadline) {
        if (closed) return;
        if (releasing != 0) {
            if (SystemClock.elapsedRealtime() >= deadline) owner.complete("上次虚拟屏仍在关闭，请稍后重试");
            else main.postDelayed(() -> startWhenReleased(deadline), 150);
            return;
        }
        if (unresolvedId > 0) {
            try {
                Display old = displays.getDisplay(unresolvedId);
                if (old == null || !old.isValid()) unresolvedId = -1;
            } catch (RuntimeException ignored) { }
            if (unresolvedId > 0) {
                owner.complete("未确认旧虚拟屏 " + unresolvedId + " 已释放，未启动新任务");
                return;
            }
        }
        if (!available() || !VirtualPolicy.game(game)) {
            owner.complete("请先启动 Shizuku 13 或以上版本并授权 AJA");
            return;
        }
        main.postDelayed(() -> {
            if (!closed && server == null) owner.complete("连接 Shizuku 超时，请检查授权和后台限制");
        }, 12000);
        try {
            bound = true;
            Shizuku.bindUserService(args, this);
        } catch (RuntimeException ex) {
            owner.complete("Shizuku 服务未连接，已停止");
        }
    }

    @Override public void onServiceConnected(ComponentName name, IBinder binder) {
        if (closed || server != null) return;
        server = binder;
        worker.post(this::createScreen);
    }
    @Override public void onServiceDisconnected(ComponentName name) {
        server = null;
        if (!closed) owner.complete("Shizuku 连接中断，已停止虚拟屏");
    }

    private void createScreen() {
        if (closed) return;
        if (CaptureService.paused) {
            worker.postDelayed(this::createScreen, 250);
            return;
        }
        try {
            reader = makeReader();
            if (!available() || closed) throw new IllegalStateException("Shizuku 不可用");
            if (requestIndependent) {
                String reason = displayRequest(GameLauncher.CREATE_INDEPENDENT, reader.getSurface());
                isolated = remote;
                if (!remote) owner.taskStatus("锁屏运行不可用，退回亮屏模式 · " + reason);
            }
            if (!remote && !closed && Build.VERSION.SDK_INT >= 34) {
                String reason = displayRequest(GameLauncher.CREATE, reader.getSurface());
                if (!remote) owner.taskStatus("改用兼容屏 · " + reason);
            }
            if (closed) return;
            if (!remote) {
                screen = SessionDisplay.create(displays, reader.getSurface(), SessionDisplay.BASE);
                if (screen == null || screen.getDisplay() == null) throw new IllegalStateException("系统未返回兼容屏");
                id = screen.getDisplay().getDisplayId();
            }
            awaitDisplay(0);
        } catch (Exception | LinkageError | OutOfMemoryError error) {
            if (!closed) owner.complete("无法创建独立游戏屏 · " + VirtualCommand.exception(error));
        }
    }

    // Surface ownership remains in the reader. Only a parcelled copy crosses
    // processes. A transport error is ambiguous: stop instead of creating two displays.
    private String displayRequest(int code, Surface output) throws Exception {
        IBinder connection = server;
        if (connection == null || !connection.isBinderAlive()) throw new IllegalStateException("建屏服务已断开");
        Parcel data = Parcel.obtain(), reply = Parcel.obtain();
        try {
            data.writeInterfaceToken(GameLauncher.DESCRIPTOR);
            data.writeInt(id);
            boolean creating = code == GameLauncher.CREATE || code == GameLauncher.CREATE_INDEPENDENT;
            if (creating) data.writeStrongBinder(lease);
            if (output != null) output.writeToParcel(data, 0);
            if (!connection.transact(code, data, reply, 0)) throw new IllegalStateException("请重新启动 Shizuku");
            reply.readException();
            if (reply.dataAvail() < 4) throw new IllegalStateException("建屏响应不完整");
            int result = reply.readInt();
            String detail = reply.readString();
            if (creating) {
                if (result > 0) {
                    id = result;
                    remote = true;
                }
            } else if (result != 1) throw new IllegalStateException(detail);
            return detail;
        } finally {
            data.recycle();
            reply.recycle();
        }
    }

    private void awaitDisplay(int attempt) {
        if (closed) return;
        try {
            Display d = id > 0 ? displays.getDisplay(id) : null;
            if (d == null || !live()) {
                if (attempt < 10 && id > 0) worker.postDelayed(() -> awaitDisplay(attempt + 1), 100);
                else owner.complete("无法核对虚拟屏编号或尺寸，已停止");
                return;
            }
            owner.taskStatus("虚拟屏 " + id + " · 720×1280 · " + (remote ? "Shizuku 建屏" : "AJA 兼容屏"));
            owner.taskStatus(SessionDisplay.capabilities(d));
            if (isolated && !SessionDisplay.independent(d)) {
                owner.complete("无法复核独立屏状态，已停止。请关闭锁屏选项后重试");
                return;
            }
            // Keep draining the ImageReader while the window manager registers this display.
            worker.postDelayed(() -> {
                if (!closed) new Thread(this::launch, "aja-display-launch").start();
            }, 300);
        } catch (RuntimeException error) {
            owner.complete("无法核对独立游戏屏 · " + VirtualCommand.exception(error));
        }
    }

    private ImageReader makeReader() {
        ImageReader next = ImageReader.newInstance(VirtualPolicy.WIDTH, VirtualPolicy.HEIGHT,
                PixelFormat.RGBA_8888, 3);
        // Drain even during startup and pause so the renderer cannot stall.
        next.setOnImageAvailableListener(r -> {
            if (!closed && r == reader) owner.sampleVirtual(r);
        }, worker);
        return next;
    }

    void received(long now) { lastArrival = now; arrivals++; }

    synchronized void window(int number, boolean focused, boolean active) {
        String state = "游戏窗口 " + number + " · 焦点 " + (focused ? "有" : "无")
                + " · 无障碍活动窗口 " + (active ? "是" : "否");
        windowId = number;
        if (!state.equals(windowState)) {
            windowState = state;
            if (!closed) owner.taskStatus(state);
        }
    }

    String status(long now) {
        long last = lastArrival;
        return windowState + " · 共收 " + arrivals + " 帧"
                + (last > 0 ? " · 最近一帧 " + Math.max(0, now-last) + " ms 前" : "");
    }

    void diagnose(long now) {
        if (closed || now < nextDiagnosis || CaptureService.paused) return;
        nextDiagnosis = now + 18000;
        new Thread(() -> {
            if (closed || !GameAccess.gameVisible(id, null, this)) return;
            VirtualCommand state = call(GameLauncher.ACTIVITY, null, 0);
            if (!closed && !CaptureService.paused) {
                owner.taskStatus("虚拟屏游戏页面 · " + state.detail);
                if (GameAccess.gameOnPhone(game)) owner.taskStatus("手机主屏也检测到该游戏，未向主屏发送操作");
            }
        }, "aja-game-status").start();
    }

    void renewReader() {
        worker.post(() -> {
            if (closed || renewed || CaptureService.paused || !live()
                    || !GameAccess.gameVisible(id, null, this)) return;
            renewed = true;
            ImageReader previous = reader, next = null;
            try {
                next = makeReader();
                if (remote) displayRequest(GameLauncher.REBIND, next.getSurface());
                else screen.setSurface(next.getSurface());
                reader = next;
                previous.close();
                owner.taskStatus("已重新连接虚拟屏取图，保留当前游戏和屏号 " + id);
            } catch (Exception | OutOfMemoryError e) {
                if (next != null && next != reader) next.close();
                owner.taskStatus("无法重连取图 · " + e.getClass().getSimpleName());
            }
        });
    }

    private String serviceInfo() {
        try {
            int uid = Shizuku.getUid();
            boolean allowed = Shizuku.checkRemotePermission("android.permission.INTERNAL_SYSTEM_WINDOW")
                    == PackageManager.PERMISSION_GRANTED;
            boolean trusted = Build.VERSION.SDK_INT >= 34
                    && Shizuku.checkRemotePermission("android.permission.ADD_TRUSTED_DISPLAY")
                    == PackageManager.PERMISSION_GRANTED;
            return "Shizuku " + (uid == 0 ? "root" : uid == 2000 ? "shell" : "其他")
                    + (Build.VERSION.SDK_INT >= 34 ? " · ADD_TRUSTED_DISPLAY " + (trusted ? "已授予" : "未授予") : "")
                    + " · INTERNAL_SYSTEM_WINDOW " + (allowed ? "已授予" : "未授予");
        } catch (RuntimeException ignored) { return "Shizuku 远程权限状态未知"; }
    }

    private void launch() {
        try {
            PackageManager pm = owner.getPackageManager();
            Intent intent = pm.getLaunchIntentForPackage(game);
            ComponentName component = intent == null ? null : intent.getComponent();
            if (component == null || !game.equals(component.getPackageName())) {
                owner.complete("无法确认游戏启动入口 · " + game);
                return;
            }
            activity = component.getClassName();
            infoCategory = intent.hasCategory(Intent.CATEGORY_INFO);
            owner.taskStatus(serviceInfo());
            owner.taskStatus("游戏入口 · " + component.flattenToShortString()
                    + " · 系统声明支持副屏 " + (pm.hasSystemFeature(
                            PackageManager.FEATURE_ACTIVITIES_ON_SECONDARY_DISPLAYS) ? "是" : "否"));
            for (int attempt = 0; attempt < 2; attempt++) {
                while (!closed && CaptureService.paused) SystemClock.sleep(150);
                if (closed || !CaptureService.running) return;
                VirtualCommand result = call(GameLauncher.START, null, 0);
                if (closed) return;
                if (result.ok) {
                    owner.taskStatus("系统已接收启动请求，等待虚拟屏 " + id + " 中的游戏窗口"
                            + (result.detail.isEmpty() ? "" : " · " + result.detail));
                    missingSince = SystemClock.elapsedRealtime();
                    worker.post(this::watch);
                    return;
                }
                if (attempt == 0 && result.displayNotReady() && live()) {
                    owner.taskStatus("系统尚未识别该屏，稍后重试一次 · " + result.detail);
                    SystemClock.sleep(800);
                    continue;
                }
                owner.complete("虚拟屏 " + id + " 启动请求失败 · " + result.detail);
                return;
            }
        } catch (RuntimeException | LinkageError error) {
            if (!closed) owner.complete("检查游戏启动入口失败 · " + VirtualCommand.exception(error));
        }
    }

    boolean owns(int displayId) { return id == displayId && id > 0 && !closed; }

    boolean independentReady() { return independent(id); }

    // Never applies to the main display, a shared screen, or a game started
    // after the phone locked. The game must first be verified while unlocked.
    boolean independent(int displayId) {
        if (!requestIndependent || !isolated || !remote || !playing || !owns(displayId)) return false;
        try {
            return live() && SessionDisplay.independent(displays.getDisplay(displayId));
        } catch (RuntimeException unavailable) { return false; }
    }

    @SuppressWarnings("deprecation")
    private boolean live() {
        VirtualDisplay current = screen;
        IBinder connection = server;
        if (closed || id <= 0 || connection == null || !connection.isBinderAlive()) return false;
        Display display = remote ? displays.getDisplay(id) : current != null ? current.getDisplay() : null;
        if (display == null || !display.isValid() || display.getDisplayId() != id) return false;
        Point size = new Point();
        display.getRealSize(size);
        return size.x == VirtualPolicy.WIDTH && size.y == VirtualPolicy.HEIGHT;
    }

    private void watch() {
        if (closed) return;
        if (!live() || !available()) {
            owner.complete("虚拟屏失效或 Shizuku 授权中断，已停止");
            return;
        }
        long now = SystemClock.elapsedRealtime();
        if (CaptureService.paused) {
            missingSince = 0;
        } else if (GameAccess.gameVisible(id, null, this)) {
            missingSince = 0;
            if (!playing) {
                playing = true;
                if (independent(id)) owner.taskStatus("锁屏运行已就绪 · 仅限虚拟屏 " + id + " 内的游戏");
                owner.virtualReady(this, id);
            }
        } else {
            if (missingSince == 0) missingSince = now;
            if (!playing && !checkedRoute && now - missingSince > 3800) {
                checkedRoute = true;
                owner.taskStatus(GameAccess.gameOnPhone(game)
                        ? "游戏出现在手机主屏，正在等待虚拟屏窗口。不会操作主屏"
                        : "虚拟屏暂未确认游戏窗口，正在等待游戏启动");
            }
            if (now - missingSince > (playing ? 12000 : 35000)) {
                owner.complete(!GameAccess.enabled() ? "无障碍服务已断开，无法核对游戏窗口"
                        : GameAccess.gameOnPhone(game) ? "游戏停在手机主屏，已停止。请先退出主屏游戏再试"
                        : "未能在虚拟屏 " + id + " 核对游戏窗口，已停止。请检查游戏是否支持副屏");
                return;
            }
        }
        worker.postDelayed(this::watch, 850);
    }

    boolean send(int displayId, float[] points, int duration) {
        if (!owns(displayId) || CaptureService.paused) return false;
        VirtualCommand result = call(GameLauncher.INPUT, points, duration);
        if (!result.ok && !closed && !CaptureService.paused)
            owner.taskStatus("虚拟屏输入未提交 · " + result.detail);
        return result.ok;
    }

    private VirtualCommand call(int operation, float[] points, int duration) {
        Parcel data = Parcel.obtain(), reply = Parcel.obtain();
        try {
            IBinder connection = server;
            if (connection == null || !connection.isBinderAlive()) return VirtualCommand.failed("Shizuku 服务断开");
            if (!live()) return VirtualCommand.failed("虚拟屏已失效或尺寸改变");
            if (!available()) return VirtualCommand.failed("Shizuku 未运行或授权失效");
            if (!CaptureService.running) return VirtualCommand.failed("任务已结束");
            data.writeInterfaceToken(GameLauncher.DESCRIPTOR);
            data.writeInt(id);
            if (operation == GameLauncher.START) {
                data.writeString(game);
                data.writeString(activity);
                data.writeInt(infoCategory ? 1 : 0);
            } else if (operation == GameLauncher.INPUT) {
                if (points == null || points.length != 4) return VirtualCommand.failed("手势参数无效");
                for (float p : points) data.writeInt((int)p);
                data.writeInt(duration);
            }
            if (closed || CaptureService.paused) return VirtualCommand.failed("任务已停止或暂停");
            if (!connection.transact(operation, data, reply, 0)) return VirtualCommand.failed("Shizuku 未处理请求");
            reply.readException();
            boolean ok = reply.readInt() == 1;
            if (reply.dataAvail() == 0) return VirtualCommand.failed("服务版本过旧，请重新启动 Shizuku");
            String detail = reply.readString();
            return new VirtualCommand(ok, detail == null ? "" : detail);
        } catch (Exception | LinkageError error) {
            return VirtualCommand.failed("Shizuku 通信异常 · " + VirtualCommand.exception(error));
        } finally {
            data.recycle();
            reply.recycle();
        }
    }

    void close() {
        if (closed) return;
        closed = true;
        main.removeCallbacksAndMessages(null);
        if (!bound && server == null && id <= 0) return;
        releasing++;
        // CaptureService immediately calls quitSafely. Post teardown now, not
        // through another delayed callback, and unbind only after release.
        if (!worker.post(this::releaseOnWorker)) new Thread(this::releaseOnWorker, "aja-display-stop").start();
    }

    private void releaseOnWorker() {
        try {
            if (remote) displayRequest(GameLauncher.RELEASE, null);
            else if (screen != null) screen.release();
        } catch (Exception | LinkageError e) {
            CaptureService.record("虚拟屏 " + id + " 释放请求异常 · " + e.getClass().getSimpleName());
        } finally {
            try { if (reader != null) reader.close(); }
            finally { main.post(this::disconnect); }
        }
    }

    private void disconnect() {
        if (bound) {
            try { Shizuku.unbindUserService(args, this, true); }
            catch (RuntimeException ignored) { }
            bound = false;
        }
        server = null;
        if (id > 0) main.postDelayed(() -> verifyRemoval(0), 350);
        else releasing--;
    }

    private void verifyRemoval(int attempt) {
        try {
            Display old = displays.getDisplay(id);
            if (old == null || !old.isValid()) {
                releasing--;
                CaptureService.record("已确认虚拟屏 " + id + " 已释放");
                return;
            }
        } catch (RuntimeException unavailable) { /* A failed query is not proof of removal. */ }
        if (attempt < 3) main.postDelayed(() -> verifyRemoval(attempt + 1), 600);
        else {
            unresolvedId = id;
            releasing--;
            CaptureService.record("暂未确认虚拟屏 " + id + " 已释放");
        }
    }
}

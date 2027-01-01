package io.github.yangyh02.aja;

import android.content.Context;
import android.graphics.Rect;
import android.hardware.display.DisplayManager;
import android.media.Image;
import android.os.SystemClock;
import android.util.DisplayMetrics;
import android.view.Display;
import com.chaquo.python.PyObject;
import com.chaquo.python.Python;
import com.chaquo.python.android.AndroidPlatform;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;

/** One engine per projection. Never forward a queued input into the next session. */
public final class TaskEngine {
    private final CaptureService owner;
    private volatile boolean stopped;
    private volatile boolean waiting;
    private volatile long generation;
    private volatile boolean outside = true;
    private long checked;
    private int rejected;
    private int expired;
    private static final int FRAME_LIMIT_MS = 2500;
    private static final int REJECTION_LIMIT = 4;
    private byte[] delivered;
    // Each request is synchronous. Python copies the bytes before requesting
    // another image. A separate session always owns a separate buffer.
    static final class FrameBuffer {
        private byte[] data;
        ByteBuffer prepare(int w, int h, long token) {
            if (w <= 0 || h <= 0 || (long)w * h > 2160L * 4800)
                throw new IllegalStateException("画面尺寸超出支持范围");
            int length = 16 + 4*w*h;
            if (data == null || data.length != length) data = new byte[length];
            ByteBuffer dst = ByteBuffer.wrap(data).order(ByteOrder.LITTLE_ENDIAN);
            dst.putInt(w).putInt(h).putLong(token);
            return dst;
        }
    }
    private final FrameBuffer pixels = new FrameBuffer();
    // Independent buffers keep late system screenshot callbacks away from ImageReader frames.
    private FrameBuffer alternate = new FrameBuffer();
    private volatile VirtualFrameCheck.Result darkFrame;
    private volatile long darkAt, request;
    private long nextWindowShot;
    private boolean windowPath;
    private int frameId = -1;
    private long frameTime;
    private int sourceWidth, sourceHeight;
    private Rect frameWindow;
    private String lastGeometry = "";
    private final Object lock = new Object();
    static final Object pythonLock = new Object();

    private final int displayId;
    private long previousRequest;
    private int emptyCount;
    private int blank;
    private final VirtualGame virtual;
    TaskEngine(CaptureService owner, int displayId) { this(owner, displayId, null); }
    TaskEngine(CaptureService owner, int displayId, VirtualGame virtual) {
        this.owner = owner;
        this.displayId = displayId;
        this.virtual = virtual;
    }

    static PyObject load(Context ctx, String... candidate) {
        return loadModules(ctx, false, candidate);
    }

    private static PyObject loadModules(Context ctx, boolean fresh, String... candidate) {
        if (!Python.isStarted()) Python.start(new AndroidPlatform(ctx));
        return Python.getInstance().getModule("mobile_runtime").callAttr("load",
                ctx.getFilesDir().getAbsolutePath(), ctx.getApplicationInfo().sourceDir,
                candidate.length == 0 ? null : candidate[0], fresh, ResourceStore.activeTasks(ctx));
    }

    static void checkTasks(Context ctx, byte[] tasks) {
        if (!Python.isStarted()) Python.start(new AndroidPlatform(ctx));
        Python.getInstance().getModule("mobile_runtime").callAttr("load",
                ctx.getFilesDir().getAbsolutePath(), ctx.getApplicationInfo().sourceDir,
                null, true, tasks, true).callAttr("selftest");
    }

    public static String selfTest(Context ctx) {
        synchronized (pythonLock) {
            try { return load(ctx).callAttr("selftest").toString(); }
            finally { NativeOrt.release(); }
        }
    }

    void start(String settings) {
        new Thread(() -> {
            synchronized (pythonLock) {
                if (ended()) return;
                try {
                    PyObject tasks = loadModules(owner, true);
                    if (ended()) return;
                    report("新清单已就绪 · 已重置识别与任务状态");
                    PyObject result=tasks.callAttr("run", this, settings);
                    if (!ended()) owner.complete(result==null ? "清单已完成" : result.toString());
                } catch (RuntimeException | LinkageError | OutOfMemoryError ex) {
                    if (!ended()) owner.complete("任务中止 · " + ex);
                } finally {
                    NativeOrt.release();
                }
            }
        }, "aja-scheduler").start();
    }

    public void pauseForEvent() {
        new android.os.Handler(android.os.Looper.getMainLooper()).post(() -> {
            if (!ended() && !CaptureService.paused) CaptureService.togglePause(owner);
        });
    }

    public void report(String message) {
        if (!ended()) owner.taskStatus(message);
    }

    public void progress(String title, String stage, String detail, String completed, int done, int total) {
        if (!ended() && virtual != null)
            owner.progress(this, title, stage, detail, completed, done, total);
    }

    @SuppressWarnings("deprecation")
    private void describeWindow(Rect window, int width, int height) {
        Display display = owner.getSystemService(DisplayManager.class).getDisplay(displayId);
        if (display == null) return;
        DisplayMetrics metrics = new DisplayMetrics();
        display.getRealMetrics(metrics);
        // Logical density is diagnostic only. The game's rendering scale is
        // estimated from the current pixels and must not be applied twice.
        String info = "屏幕 " + metrics.widthPixels + "×" + metrics.heightPixels
                + " · 显示密度 " + metrics.densityDpi + " dpi · 游戏窗口 "
                + window.width() + "×" + window.height() + " 起点 (" + window.left + "," + window.top + ")"
                + (displayId > 0 ? " · 独立屏" : " · 共享 " + width + "×" + height);
        if (!info.equals(lastGeometry)) {
            lastGeometry = info;
            report(info);
        }
    }

    void invalidate() {
        synchronized (lock) {
            generation++;
            waiting = false;
            delivered = null;
            lock.notifyAll();
        }
    }

    void stop() {
        stopped = true;
        invalidate();
    }

    public boolean ended() { return stopped || !CaptureService.running; }

    public boolean isVirtualScreen() { return virtual != null; }

    public boolean suspended() {
        if (ended() || CaptureService.paused) return true;
        long now = SystemClock.elapsedRealtime();
        if (now - checked >= 200) {
            checked = now;
            if (!GameAccess.enabled()) {
                owner.complete("游戏操作服务已关闭");
                stopped = true;
                return true;
            }
            boolean hidden = !GameAccess.gameVisible(displayId, null, virtual);
            if (hidden != outside) {
                outside = hidden;
                invalidate();
                report(hidden ? (virtual != null ? "等待虚拟屏恢复游戏" : "等待游戏回到前台")
                        : virtual != null ? "正在识别虚拟屏游戏画面" : "已进入游戏，正在识别");
            }
        }
        return outside;
    }

    /** Pace normal reads from the previous capture, including recognition time.
     * invalidate() wakes this wait on pause, stop and window changes. The fresh
     * pixel check before an overdue gesture always uses frame() directly. */
    public boolean awaitSample(long token, int intervalMs) {
        long due = frameTime + Math.max(200, Math.min(1500, intervalMs));
        synchronized (lock) {
            while (token == generation && !ended() && !CaptureService.paused) {
                long remaining = due - SystemClock.elapsedRealtime();
                if (remaining <= 0) break;
                try { lock.wait(remaining); }
                catch (InterruptedException ex) {
                    Thread.currentThread().interrupt();
                    throw new IllegalStateException("等待取图已中断", ex);
                }
            }
            return !ended() && !CaptureService.paused;
        }
    }

    /** Called on the scheduler thread. Only request a new frame on demand. */
    public byte[] frame() {
        if (suspended()) return null;
        if (virtual != null) return readVirtual();
        if (displayId > 0 && virtual == null) {
            long token = generation;
            long delay = 420 - (SystemClock.elapsedRealtime() - previousRequest);
            if (delay > 0) SystemClock.sleep(delay);
            if (token != generation || suspended()) return null;
            previousRequest = SystemClock.elapsedRealtime();
            byte[] shot = GameAccess.externalFrame(displayId, token, pixels);
            Rect window = new Rect();
            if (token != generation || suspended() || !GameAccess.gameVisible(displayId, window)) return null;
            if (shot == null) {
                if (++emptyCount > 8) throw new IllegalStateException("无法读取独立游戏屏");
                return null;
            }
            emptyCount = 0;
            boolean black = true;
            for (int k=16; k+3<shot.length; k+=1036) {
                if (((shot[k]|shot[k+1]|shot[k+2]) & 255) > 10) { black=false; break; }
            }
            if (black) {
                blank++;
                if (blank == 3 || blank == 12)
                    report("独立屏返回黑帧 · " + GameAccess.method + "，请保持游戏可见");
                if (blank > 26) throw new IllegalStateException("模拟器持续返回黑屏，已停止操作");
                return null;
            }
            blank = 0;
            frameWindow = window;
            describeWindow(window, 0, 0);
            frameTime = SystemClock.elapsedRealtime();
            return shot;
        }
        return waitForReader(generation, 6000);
    }

    private byte[] waitForReader(long token, long timeout) {
        long start = SystemClock.elapsedRealtime();
        synchronized (lock) {
            if (ended() || CaptureService.paused || token != generation) return null;
            request++;
            waiting = true;
            delivered = null;
            while (waiting && !ended() && !CaptureService.paused) {
                try { lock.wait(200); }
                catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                    throw new IllegalStateException("等待画面已中断");
                }
                if (waiting && suspended()) { waiting = false; return null; }
                if (waiting && SystemClock.elapsedRealtime() - start >= timeout) {
                    waiting = false;
                    if (virtual != null) return null;
                    throw new IllegalStateException("未收到画面，请确认共享的是当前游戏");
                }
            }
            byte[] data = delivered;
            delivered = null;
            return ended() || CaptureService.paused || token != generation ? null : data;
        }
    }

    /** The compositor may stop producing frames when the game goes static. Ask
     *  for a fresh snapshot of the same game window, never replay a cached tap. */
    private byte[] readVirtual() {
        long token = generation, start = SystemClock.elapsedRealtime();
        long logAfter = 0;
        boolean reconnected = false, loggedFailure = false;
        while (!suspended() && token == generation) {
            if (!windowPath) {
                byte[] direct = waitForReader(token, 1600);
                if (direct != null) return direct;
            }
            if (suspended() || token != generation) return null;
            long now = SystemClock.elapsedRealtime();
            if (now - start >= 60000) {
                stopped = true;
                owner.complete("虚拟屏连续 60 秒未取得可用游戏画面，已停止。请查看运行记录");
                return null;
            }
            if (!windowPath && now >= logAfter) {
                VirtualFrameCheck.Result last = darkFrame;
                String issue = last != null && darkAt >= start
                        ? last.describe() : "等待新画面";
                report(issue + " · " + virtual.status(now));
                virtual.diagnose(now);
                logAfter = now + 10000;
            }
            if (windowPath && now < nextWindowShot) {
                SystemClock.sleep(Math.min(100, nextWindowShot-now));
                continue;
            }
            if (now >= nextWindowShot) {
                int id = virtual.windowId;
                long before = SystemClock.elapsedRealtime();
                byte[] snapshot = null;
                try {
                    snapshot = GameAccess.virtualFrame(virtual, displayId, id, token, alternate);
                } catch (GameAccess.ProtectedWindow e) {
                    stopped = true;
                    owner.complete(e.getMessage());
                    return null;
                } catch (RuntimeException failure) {
                    alternate = new FrameBuffer();
                    if (!loggedFailure) report("同屏复核暂不可用 · " + failure.getMessage());
                    loggedFailure = true;
                }
                if (suspended() || token != generation) return null;
                nextWindowShot = SystemClock.elapsedRealtime() + 3000;
                if (snapshot != null && id == virtual.windowId) {
                    ByteBuffer header = ByteBuffer.wrap(snapshot).order(ByteOrder.LITTLE_ENDIAN);
                    if (header.getInt() == VirtualPolicy.WIDTH && header.getInt() == VirtualPolicy.HEIGHT
                            && header.getLong() == token) {
                        VirtualFrameCheck.Result result = VirtualFrameCheck.inspect(snapshot);
                        long shotAge = SystemClock.elapsedRealtime() - before;
                        if (!result.blank && shotAge < 2100) {
                            if (!windowPath) report("同屏复核获得游戏画面，改用按需截图");
                            darkFrame = null;
                            windowPath = true;
                            frameTime = before;
                            frameId = id;
                            sourceWidth = VirtualPolicy.WIDTH;
                            sourceHeight = VirtualPolicy.HEIGHT;
                            frameWindow = new Rect(0, 0, sourceWidth, sourceHeight);
                            describeWindow(frameWindow, sourceWidth, sourceHeight);
                            nextWindowShot = before + 500;
                            owner.preview(snapshot);
                            return snapshot;
                        }
                        if (!loggedFailure) report(result.blank ? "同屏复核 · " + result.describe()
                                : "同屏复核耗时 " + shotAge + " ms，已丢弃过期画面");
                        loggedFailure = true;
                    } else if (!loggedFailure) {
                        report("同屏复核尺寸不符，跳过");
                        loggedFailure = true;
                    }
                }
                if (windowPath) report("按需截图暂不可用，恢复虚拟屏直接取图");
                windowPath = false;
            }
            if (!reconnected && now - start >= 8000) {
                reconnected = true;
                virtual.renewReader();
            }
        }
        return null;
    }

    boolean wantsFrame() { return waiting && !stopped && !CaptureService.paused; }

    /** Keep only the frame being processed, in RGBA byte order. */
    void supply(Image image, int width, int height) {
        final long token = generation, serial = request;
        Rect window = new Rect();
        if (!wantsFrame() || !GameAccess.gameVisible(displayId, window, virtual)) return;
        int id = virtual == null ? -1 : virtual.windowId;
        describeWindow(window, width, height);
        int w = image.getWidth(), h = image.getHeight();
        if (virtual != null && (w != VirtualPolicy.WIDTH || h != VirtualPolicy.HEIGHT)) return;
        Image.Plane plane = image.getPlanes()[0];
        int stride = plane.getRowStride();
        if (plane.getPixelStride() != 4 || stride < 4*w) throw new IllegalStateException();
        ByteBuffer src = plane.getBuffer();
        ByteBuffer dst = pixels.prepare(w, h, token);
        int origin = src.position();
        for (int y=0; y<h; y++) {
            src.position(origin + y*stride);
            src.get(dst.array(), 16 + 4*y*w, 4*w);
        }
        if (virtual != null) {
            byte[] data = dst.array();
            if (token != generation || serial != request || !wantsFrame()) return;
            owner.preview(data);
            VirtualFrameCheck.Result quality = VirtualFrameCheck.inspect(data);
            if (quality.blank) {
                darkFrame = quality;
                darkAt = SystemClock.elapsedRealtime();
                return;
            }
            darkFrame = null;
        }
        synchronized (lock) {
            if (token != generation || serial != request || !wantsFrame()) return;
            frameId = id;
            frameTime = SystemClock.elapsedRealtime();
            frameWindow = window;
            sourceWidth = width;
            sourceHeight = height;
            delivered = dst.array();
            waiting = false;
            lock.notifyAll();
        }
    }

    /** Include capture transfer and image preparation, not just matching time. */
    public long frameAge(long token) {
        if (token != generation || ended() || CaptureService.paused || frameWindow == null) return -1;
        if (virtual != null && virtual.windowId != frameId) return -1;
        return SystemClock.elapsedRealtime() - frameTime;
    }

    /** One additional capture, only when recognition exhausted the frame budget.
     *  The caller must verify its pixels before any gesture can be submitted.
     */
    public byte[] refreshFrame(long token) {
        if (frameAge(token) < 0 || suspended()) return null;
        Rect window = frameWindow;
        int priorId = frameId;
        int width = sourceWidth, height = sourceHeight;
        byte[] fresh = frame();
        if (fresh == null || frameAge(token) < 0 || priorId != frameId || !window.equals(frameWindow)
                || width != sourceWidth || height != sourceHeight) return null;
        return fresh;
    }

    public void resetRejections() {
        rejected = expired = 0;
    }

    public boolean gesture(long token, double x, double y, double u, double v, int ms, String label) {
        if (suspended() || ended() || token != generation) {
            if (!ended() && !CaptureService.paused) report("未提交 · " + label + " · 画面已切换");
            return false;
        }
        long age = SystemClock.elapsedRealtime() - frameTime;
        boolean stale = age > FRAME_LIMIT_MS;
        if (stale || !GameAccess.send(displayId, (float)x, (float)y, (float)u, (float)v, ms,
                sourceWidth, sourceHeight, frameWindow, virtual, frameId, label.startsWith("光环助手 · "))) {
            if (ended() || CaptureService.paused) return false;
            if (!GameAccess.gameVisible(displayId, null, virtual)) {
                report("未提交 · " + label + " · 游戏不在前台或窗口被遮挡");
                return false;
            }
            rejected++;
            if (stale) expired++;
            String cause = stale ? "画面已过期，未发送手势" : "位置检查未通过或系统拒绝手势";
            report("未提交 · " + label + " · " + cause + " · 画面已获取 " + age
                    + " ms · " + rejected + "/" + REJECTION_LIMIT);
            if (rejected >= REJECTION_LIMIT) {
                throw new IllegalStateException("连续 " + rejected + " 次未提交，画面过期 "
                        + expired + " 次，手势被拒 " + (rejected - expired) + " 次");
            }
            return false;
        }
        rejected = expired = 0;
        // dispatchGesture accepted this request. The next frame verifies its effect.
        report("已提交 · " + label);
        // input -d waits for its own swipe to complete.
        SystemClock.sleep(virtual == null ? Math.max(ms, 65) + 100 : 100);
        return true;
    }
}

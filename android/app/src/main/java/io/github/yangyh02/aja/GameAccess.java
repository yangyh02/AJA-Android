package io.github.yangyh02.aja;

import android.accessibilityservice.AccessibilityService;
import android.accessibilityservice.GestureDescription;
import android.app.KeyguardManager;
import android.content.Intent;
import android.graphics.Path;
import android.graphics.Point;
import android.graphics.Rect;
import android.graphics.Bitmap;
import android.hardware.HardwareBuffer;
import android.util.SparseArray;
import java.nio.ByteBuffer;
import java.nio.IntBuffer;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;
import android.hardware.display.DisplayManager;
import android.os.Build;
import android.os.PowerManager;
import android.view.Display;
import android.view.accessibility.AccessibilityEvent;
import android.view.accessibility.AccessibilityNodeInfo;
import android.view.accessibility.AccessibilityWindowInfo;

import java.util.List;

/** No event history, UI text, key handling or system actions. Check each gesture afresh. */
public final class GameAccess extends AccessibilityService {
    private static volatile GameAccess connected;

    @Override protected void onServiceConnected() { connected = this; }

    @Override public boolean onUnbind(Intent intent) {
        if (connected == this) connected = null;
        return super.onUnbind(intent);
    }

    @Override public void onDestroy() {
        if (connected == this) connected = null;
        super.onDestroy();
    }

    @Override public void onAccessibilityEvent(AccessibilityEvent event) { }
    @Override public void onInterrupt() { }

    public static boolean enabled() { return connected != null; }

    private boolean permitted() {
        return connected == this && CaptureService.running
                && CaptureService.automatic && !CaptureService.paused;
    }

    public static boolean gameVisible(int displayId) {
        return gameVisible(displayId, null);
    }

    static boolean gameVisible(int displayId, Rect snapshot) {
        return gameVisible(displayId, snapshot, null);
    }

    static boolean gameVisible(int displayId, Rect snapshot, VirtualGame virtual) {
        return visible(displayId, snapshot, virtual, virtual == null ? null : virtual.game);
    }

    // Diagnose a game routed to the phone. This path never captures pixels or sends input.
    static boolean gameOnPhone(String expected) {
        return VirtualPolicy.game(expected) && visible(Display.DEFAULT_DISPLAY, null, null, expected);
    }

    private static boolean visible(int displayId, Rect snapshot, VirtualGame virtual, String expected) {
        GameAccess service = connected;
        if (service == null) return false;
        try {
            if (virtual != null && !virtual.owns(displayId)) return false;
            return service.checkWindow(displayId, null, 0, 0, snapshot, expected, virtual, false) && connected == service;
        } catch (RuntimeException unavailable) {
            return false;
        }
    }

    /** Do not choose between two separate game instances. */
    static int externalGame() {
        GameAccess service = connected;
        if (Build.VERSION.SDK_INT < 30 || service == null) return -1;
        int candidate = -1;
        for (Display d : service.getSystemService(DisplayManager.class).getDisplays()) {
            int id = d.getDisplayId();
            if (id <= 0 || !gameVisible(id)) continue;
            if (candidate > 0) return -2;
            candidate = id;
        }
        return candidate;
    }

    /** Only available for a separately confirmed, non-default game display. */
    static byte[] externalFrame(int id, long generation, TaskEngine.FrameBuffer pixels) {
        GameAccess service = connected;
        if (id <= 0 || Build.VERSION.SDK_INT < 30 || service == null
                || !service.permitted() || !gameVisible(id)) return null;
        return Secondary.capture(service, id, generation, pixels, -1);
    }

    static final class ProtectedWindow extends IllegalStateException {
        ProtectedWindow() { super("系统标记游戏画面受保护，已停止读取"); }
    }

    /** Only the selected game's verified 720x1280 window on our own non-default display. */
    static byte[] virtualFrame(VirtualGame session, int id, int expectedWindow, long token,
                               TaskEngine.FrameBuffer buffer) {
        GameAccess service = connected;
        if (service == null || Build.VERSION.SDK_INT < 30 || !service.permitted() ||
                !session.owns(id) || expectedWindow < 0) return null;
        Rect bounds = new Rect();
        if (!gameVisible(id, bounds, session) || session.windowId != expectedWindow
                || !bounds.equals(new Rect(0, 0, VirtualPolicy.WIDTH, VirtualPolicy.HEIGHT))) return null;
        byte[] shot = Secondary.capture(service, id, token, buffer, expectedWindow);
        Rect after = new Rect();
        return shot != null && service.permitted() && gameVisible(id, after, session)
                && session.windowId == expectedWindow && bounds.equals(after) ? shot : null;
    }

    private static native boolean copyRgba(HardwareBuffer source, byte[] bytes, int w, int h);
    static volatile String method = "";
    private static final class Secondary implements TakeScreenshotCallback {
        private static final boolean cpu;
        static {
            boolean ok = false;
            try { System.loadLibrary("ajaframe"); ok = true; }
            catch (LinkageError unavailable) { /* Bitmap readback on other builds. */ }
            cpu = ok;
        }
        final CompletableFuture<byte[]> result = new CompletableFuture<>();
        final int id;
        final long token;
        final TaskEngine.FrameBuffer pixels;
        Secondary(int display, long generation, TaskEngine.FrameBuffer storage) {
            id = display; token = generation; pixels = storage;
        }
        static byte[] capture(GameAccess service, int id, long token, TaskEngine.FrameBuffer pixels,
                              int gameWindow) {
            Secondary s = new Secondary(id, token, pixels);
            try {
                if (Build.VERSION.SDK_INT >= 34 && gameWindow >= 0)
                    service.takeScreenshotOfWindow(gameWindow, Runnable::run, s);
                else service.takeScreenshot(id, Runnable::run, s);
                return s.result.get(3, TimeUnit.SECONDS);
            } catch (Exception e) {
                if (e.getCause() instanceof ProtectedWindow) throw (ProtectedWindow)e.getCause();
                throw new IllegalStateException("独立游戏屏读取失败 · " + e.getMessage());
            }
        }
        @Override public void onFailure(int error) {
            if (error == ERROR_TAKE_SCREENSHOT_INTERVAL_TIME_SHORT) result.complete(null);
            else if (error == ERROR_TAKE_SCREENSHOT_SECURE_WINDOW) result.completeExceptionally(new ProtectedWindow());
            else result.completeExceptionally(new IllegalStateException("系统拒绝截图 " + error));
        }
        @Override public void onSuccess(ScreenshotResult shot) {
            try (HardwareBuffer buffer = shot.getHardwareBuffer()) {
                int width = buffer.getWidth(), height = buffer.getHeight();
                if ((buffer.getUsage() & HardwareBuffer.USAGE_PROTECTED_CONTENT) != 0) throw new ProtectedWindow();
                if (width < 540 || height <= width || width > 2160 || height > 4800)
                    throw new IllegalStateException("游戏屏不支持读取");
                method = "系统图像 " + buffer.getFormat() + "/" + (buffer.getUsage() & 15);
                if (cpu && (buffer.getUsage() & 15) != 0) {
                    ByteBuffer data = pixels.prepare(width, height, token);
                    if (copyRgba(buffer, data.array(), width, height)) {
                        method = "像素缓冲";
                        result.complete(data.array());
                        return;
                    }
                }
                Bitmap raw = Bitmap.wrapHardwareBuffer(buffer, shot.getColorSpace());
                if (raw == null) throw new IllegalStateException("游戏屏未提供图像");
                Bitmap bitmap;
                try { bitmap = raw.copy(Bitmap.Config.ARGB_8888, false); }
                finally { raw.recycle(); }
                try {
                    int w = bitmap.getWidth(), h = bitmap.getHeight();
                    if (w < 540 || h <= w || w > 2160 || h > 4800 || bitmap.getRowBytes() != w*4)
                        throw new IllegalStateException("请使用竖屏全屏游戏");
                    ByteBuffer bytes = pixels.prepare(w, h, token);
                    IntBuffer output = bytes.asIntBuffer();
                    int[] stripe = new int[w*32];
                    for (int y=0; y<h; y+=32) {
                        int rows = Math.min(32, h-y);
                        bitmap.getPixels(stripe, 0, w, 0, y, w, rows);
                        for (int i=0; i<w*rows; i++) {
                            int p = stripe[i];
                            stripe[i] = (p & 0xff00ff00) | ((p & 255) << 16) | ((p >>> 16 & 255));
                        }
                        output.put(stripe, 0, w*rows);
                    }
                    result.complete(bytes.array());
                } finally { bitmap.recycle(); }
            } catch (RuntimeException | OutOfMemoryError e) {
                // The callback runs on a binder thread, outside the scheduler.
                result.completeExceptionally(e);
            }
        }
    }

    /** Endpoints are normalized to the same display as the verified frame. */
    public static boolean send(int displayId, float x, float y, float endX, float endY, int duration,
                               int sourceWidth, int sourceHeight, Rect snapshot, VirtualGame virtual, int expectedId, boolean halo) {
        GameAccess service = connected;
        if (service == null || !service.permitted() || duration < 0 || duration > 3000)
            return false;
        float[] points = {x, y, duration == 0 ? x : endX, duration == 0 ? y : endY};
        for (float value : points) if (!(value > 0 && value < 1)) return false;
        try {
            if (virtual != null && !virtual.owns(displayId)) return false;
            if (!service.checkWindow(displayId, points, sourceWidth, sourceHeight, snapshot,
                    virtual == null ? null : virtual.game, virtual, halo)) return false;
            if (virtual != null)
                return service.permitted() && expectedId >= 0 && virtual.windowId == expectedId
                        && virtual.send(displayId, points, duration);
            Path path = new Path();
            path.moveTo(points[0], points[1]);
            if (duration > 0) path.lineTo(points[2], points[3]);
            GestureDescription.Builder builder = new GestureDescription.Builder();
            if (Build.VERSION.SDK_INT >= 30) builder.setDisplayId(displayId);
            GestureDescription gesture = builder
                    .addStroke(new GestureDescription.StrokeDescription(
                            path, 0, duration == 0 ? 65 : duration))
                    .build();
            return service.permitted() && service.dispatchGesture(gesture, null, null);
        } catch (RuntimeException unavailable) {
            return false;
        }
    }

    @SuppressWarnings("deprecation")
    private static boolean gameLayer(AccessibilityWindowInfo window, String expected) {
        if (window.getType() != AccessibilityWindowInfo.TYPE_APPLICATION || expected == null) return false;
        AccessibilityNodeInfo node = window.getRoot();
        if (node == null) return false;
        try {
            return node.getWindowId() == window.getId() && VirtualPolicy.matches(expected,node.getPackageName());
        } finally {
            if (Build.VERSION.SDK_INT < 33) node.recycle();
        }
    }

    private boolean checkWindow(int displayId, float[] points, int sourceWidth, int sourceHeight,
                                Rect snapshot, String expected, VirtualGame session, boolean halo) {
        // A phone lock never authorizes a new window or main-display action.
        // Only an independently powered and verified secondary game session
        // can remain interactive under its own system-granted display policy.
        if ((!getSystemService(PowerManager.class).isInteractive()
                || getSystemService(KeyguardManager.class).isKeyguardLocked())
                && (session == null || !session.independent(displayId))) return false;
        Display display = getSystemService(DisplayManager.class).getDisplay(displayId);
        if (display == null || display.getState() != Display.STATE_ON) return false;
        Point size = new Point();
        display.getRealSize(size);
        int width = size.x, height = size.y;
        if (width < 320 || height <= width) return false;
        SparseArray<List<AccessibilityWindowInfo>> screens = displayId != 0 && Build.VERSION.SDK_INT >= 30
                ? getWindowsOnAllDisplays() : null;
        List<AccessibilityWindowInfo> windows = screens == null ? getWindows() : screens.get(displayId);
        try {
            if (windows == null || windows.isEmpty()) return false;
            AccessibilityWindowInfo game = null;
            for (AccessibilityWindowInfo window : windows) {
                if (window.getType() == AccessibilityWindowInfo.TYPE_SPLIT_SCREEN_DIVIDER)
                    return false;
                if (window.getType() != AccessibilityWindowInfo.TYPE_APPLICATION) continue;
                if (displayId == 0 && !(window.isActive() && window.isFocused())) continue;
                Rect test = new Rect();
                window.getBoundsInScreen(test);
                if (test.contains(width / 2, height / 2)) {
                    if (session != null && test.height() < height*3/4 && gameLayer(window, expected)) continue;
                    game = window;
                    break;
                }
            }
            if (game == null || game.getType() != AccessibilityWindowInfo.TYPE_APPLICATION
                    || game.isInPictureInPictureMode()
                    || (Build.VERSION.SDK_INT >= 30 && game.getDisplayId() != displayId))
                return false;
            Rect bounds = new Rect();
            game.getBoundsInScreen(bounds);
            if (points != null && !bounds.equals(snapshot)) return false;
            if (points == null && snapshot != null) snapshot.set(bounds);
            Rect path = null;
            if (points != null) {
                // The external-display transport always captures its entire display.
                if (!CaptureCoordinates.map(points, width, height,
                        displayId > 0 ? width : sourceWidth, displayId > 0 ? height : sourceHeight,
                        Build.VERSION.SDK_INT >= 34, bounds.left, bounds.top, bounds.right, bounds.bottom))
                    return false;
                path = new Rect((int) Math.min(points[0], points[2]), (int) Math.min(points[1], points[3]),
                        (int) Math.max(points[0], points[2]) + 1, (int) Math.max(points[1], points[3]) + 1);
            }
            // Exclude freeform and split-screen apps, allowing status/navigation insets.
            Rect center = new Rect(width / 50, height / 15, width - width / 50, height - height / 15);
            if (!bounds.contains(center) || (path != null && !bounds.contains(path))) return false;
            for (AccessibilityWindowInfo window : windows) {
                if (window == game || window.getLayer() < game.getLayer()) continue;
                window.getBoundsInScreen(bounds);
                // Only a child application surface belonging to the same game on
                // the verified virtual display may receive a Halo gesture.
                if (session != null && (path == null || halo)
                        && bounds.height() < height*3/4 && gameLayer(window, expected)) continue;
                // System bars may remain visible, but never gesture through them.
                if (path != null && Rect.intersects(bounds, path)) return false;
                // A small in-game account bubble must not block the entire game.
                if (Rect.intersects(bounds, center) && (bounds.width() > width / 4
                        || bounds.height() > height / 5 || window.isFocused())) return false;
            }
            // Request the root only, with no descendant prefetch where supported.
            AccessibilityNodeInfo root = Build.VERSION.SDK_INT >= 33 ? game.getRoot(0) : game.getRoot();
            if (root == null) return false;
            try {
                if (root.getWindowId() != game.getId()) return false;
                CharSequence pkg = root.getPackageName();
                if (!VirtualPolicy.matches(expected, pkg)) return false;
                if (session != null) session.window(game.getId(), game.isFocused(), game.isActive());
                return true;
            } finally {
                if (Build.VERSION.SDK_INT < 33) root.recycle();
            }
        } finally {
            if (Build.VERSION.SDK_INT < 33) {
                if (screens != null) {
                    for (int i=0; i<screens.size(); i++)
                        for (AccessibilityWindowInfo window : screens.valueAt(i)) window.recycle();
                } else if (windows != null) for (AccessibilityWindowInfo window : windows) window.recycle();
            }
        }
    }
}

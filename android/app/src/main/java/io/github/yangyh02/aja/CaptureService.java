package io.github.yangyh02.aja;

import android.app.Activity;
import android.app.KeyguardManager;
import android.app.Notification;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.app.PendingIntent;
import android.app.Service;
import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;
import android.content.IntentFilter;
import android.content.pm.ServiceInfo;
import android.content.res.Configuration;
import android.graphics.PixelFormat;
import android.graphics.Bitmap;
import android.graphics.Point;
import android.graphics.Rect;
import android.hardware.display.DisplayManager;
import android.hardware.display.VirtualDisplay;
import android.media.Image;
import android.media.ImageReader;
import android.media.projection.MediaProjection;
import android.media.projection.MediaProjectionManager;
import android.os.Build;
import android.os.Handler;
import android.os.HandlerThread;
import android.os.IBinder;
import android.os.Looper;
import android.os.PowerManager;
import android.os.SystemClock;
import android.view.Display;
import android.view.WindowManager;

import java.io.IOException;
import java.io.InputStream;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.IntBuffer;
import java.util.Arrays;

/** One explicit projection grant for either a 60 s viewer or a user-started queue. */
public final class CaptureService extends Service {
    private static final String CHANNEL = "aja_capture";
    private static final int NOTICE = 102;
    private static final long LIMIT_MS = 60_000;
    public static volatile boolean running;
    public static volatile SceneMatcher.Result latest;
    public static volatile String status = "待机";
    public static volatile boolean automatic, paused;
    private static volatile CaptureService current;
    private static final java.util.ArrayDeque<String> logs = new java.util.ArrayDeque<>();
    // Keep this run's skipped items available even during a long push.
    private static final java.util.ArrayDeque<String> skipped = new java.util.ArrayDeque<>();
    private volatile TaskEngine engine;
    private volatile VirtualGame virtual;
    private volatile boolean previewOpen;
    private volatile Bitmap preview;
    private long previewAt;
    private String virtualSettings;
    private int sourceWidth, sourceHeight;
    private static int visibleActivities;
    static volatile String progressText = "";
    private ProgressOrb orb;
    private boolean orbDismissed, screenOffNow, orbWarning;
    private String title = "正在启动游戏", stage = "", detail = "等待游戏画面", completed = "";
    private int done, total;

    static boolean orbEnabled(Context c) {
        return c.getSharedPreferences("progress-orb", MODE_PRIVATE).getBoolean("enabled", true);
    }

    static void setOrbEnabled(Context c, boolean enabled) {
        c.getSharedPreferences("progress-orb", MODE_PRIVATE).edit().putBoolean("enabled", enabled).apply();
        CaptureService owner = current;
        if (owner != null) {
            owner.orbDismissed = false;
            owner.refreshOrb();
        }
    }

    static void dashboardVisible(boolean visible) {
        visibleActivities = Math.max(0, visibleActivities + (visible ? 1 : -1));
        CaptureService owner = current;
        if (owner != null) owner.refreshOrb();
    }

    void progress(TaskEngine sender, String job, String level, String note, String history, int count, int size) {
        main.post(() -> {
            if (closed || current != this || sender != engine || virtual == null) return;
            title = job;
            stage = level;
            detail = note;
            if (!completed.equals(history)) record("已完成 · " + history.substring(history.lastIndexOf('\n') + 1));
            completed = history;
            done = count;
            total = size;
            String active = count == size ? "" : "  ·  " + title
                    + (stage.isEmpty() ? "" : "\n" + stage + "  ·  " + detail);
            progressText = "已完成 " + count + " / " + size + active
                    + (history.isEmpty() ? "" : "\n✓  " + history.replace("\n", "   ✓  "));
            refreshOrb();
        });
    }

    /** UI-only. Never attach the orb to a game, projection or locked display. */
    private void refreshOrb() {
        try {
            if (closed || current != this || virtual == null || !running || visibleActivities > 0
                    || screenOffNow || orbDismissed || !orbEnabled(this)
                    || !getSystemService(PowerManager.class).isInteractive()
                    || getSystemService(KeyguardManager.class).isKeyguardLocked()) {
                if (orb != null) orb.hide();
                return;
            }
            if (orb == null) orb = new ProgressOrb(this, () -> orbDismissed = true);
            orb.render(paused ? "已暂停" : "运行中", title, stage, detail, completed, done, total, paused);
            if (orb.isShowing() || orbWarning) return;
        } catch (RuntimeException ignored) {
            if (orb != null) orb.hide();
            if (orbWarning) return;
        }
        record("悬浮球未显示，请检查「显示在其他应用上层」权限。任务继续运行");
        orbWarning = true;
    }

    static synchronized void record(String line) {
        if (logs.size() >= 180) logs.removeFirst();
        String entry = android.text.format.DateFormat.format("HH:mm:ss", System.currentTimeMillis())
                + "  " + line;
        logs.addLast(entry);
        if (line.startsWith("已跳过 · ")) {
            if (skipped.size() >= QueueCatalog.KEYS.length) skipped.removeFirst();
            skipped.addLast(entry);
        }
    }

    private static synchronized void beginProgress() {
        progressText = "";
        skipped.clear();
    }

    public static synchronized String logText() {
        StringBuilder text = new StringBuilder();
        for (String item : skipped) {
            if (!logs.contains(item)) text.append(item).append('\n');
        }
        return text.append(String.join("\n", logs)).toString();
    }

    static boolean virtualActive() {
        CaptureService service = current;
        return service != null && !service.closed && service.virtual != null;
    }

    static Bitmap viewVirtual(boolean enable) {
        CaptureService service = current;
        if (service == null || service.virtual == null || service.closed) return null;
        service.previewOpen = enable;
        if (!enable) service.preview = null;
        return service.preview;
    }

    // Only sample frames already accepted by the task engine. No extra captures or input.
    void preview(byte[] data) {
        if (!previewOpen || closed || virtual == null) return;
        long now = SystemClock.elapsedRealtime();
        if (now - previewAt < 900) return;
        previewAt = now;
        try {
            int w = VirtualPolicy.WIDTH / 2, h = VirtualPolicy.HEIGHT / 2;
            int[] pixels = new int[w*h];
            for (int y=0; y<h; y++) for (int x=0; x<w; x++) {
                int i = 16 + 8 * (y * VirtualPolicy.WIDTH + x);
                pixels[y*w+x] = 0xff000000 | ((data[i]&255)<<16) | ((data[i+1]&255)<<8) | (data[i+2]&255);
            }
            if (previewOpen && !closed) preview = Bitmap.createBitmap(pixels, w, h, Bitmap.Config.ARGB_8888);
        } catch (OutOfMemoryError error) { preview = null; }
    }

    public static void togglePause(Context c) {
        CaptureService service = current;
        if (service == null || service.closed || !automatic || !running) return;
        paused = !paused;
        service.refreshOrb();
        if (service.engine != null) service.engine.invalidate();
        service.taskStatus(paused ? "已暂停" : service.virtual != null ? "继续虚拟屏任务" : "继续任务，请切回游戏");
    }

    void taskStatus(String line) {
        main.post(() -> {
            if (closed || current != this) return;
            record(line);
            status = paused ? "已暂停" : line;
            NotificationManager manager = getSystemService(NotificationManager.class);
            if (!canNotify(manager)) finish("通知不可用，已停止");
            else manager.notify(NOTICE, notification(status));
        });
    }
    void complete(String line) { main.post(() -> { if (!closed) finish(line); }); }

    public static void start(Context c, int resultCode, Intent data) {
        startTasks(c, resultCode, data, null);
    }

    public static void startTasks(Context c, int resultCode, Intent data, String settings) {
        if (running) return;
        if (resultCode != Activity.RESULT_OK || data == null) {
            status = "未授权屏幕共享";
            return;
        }
        try {
            NotificationManager notices = c.getSystemService(NotificationManager.class);
            notices.createNotificationChannel(new NotificationChannel(
                    CHANNEL, "临时场景识别", NotificationManager.IMPORTANCE_LOW));
            if (!canNotify(notices)) {
                status = "请先允许场景识别通知，以便随时停止";
                return;
            }
            Point size = screenSize(c);
            automatic = settings != null;
            paused = false;
            if (automatic && !GameAccess.enabled()) {
                status = "请先启用游戏操作服务";
                automatic = false;
                return;
            }
            latest = null;
            beginProgress();
            running = true;
            status = automatic ? "正在准备任务，请切回游戏" : "正在准备场景识别";
            record(status);
            c.startForegroundService(new Intent(c, CaptureService.class)
                    .putExtra("settings", settings)
                    .putExtra("grant", data).putExtra("width", size.x).putExtra("height", size.y));
        } catch (RuntimeException e) {
            automatic = running = false;
            status = "无法启动识别，请回到助手重新授权";
        }
    }

    static void startVirtual(Context c, String settings, String game) {
        if (running || settings == null || !VirtualPolicy.game(game) || Build.VERSION.SDK_INT < 30) return;
        NotificationManager manager = c.getSystemService(NotificationManager.class);
        manager.createNotificationChannel(new NotificationChannel(CHANNEL, "AJA 运行状态", NotificationManager.IMPORTANCE_LOW));
        if (!canNotify(manager) || !GameAccess.enabled() || !VirtualGame.available()) {
            status = "请先确认通知、无障碍和 Shizuku 已就绪";
            return;
        }
        running = automatic = true;
        paused = false;
        latest = null;
        beginProgress();
        status = "正在连接 Shizuku，准备独立游戏屏";
        record(status);
        try {
            c.startForegroundService(new Intent(c, CaptureService.class)
                    .putExtra("virtualGame", game).putExtra("settings", settings));
        } catch (RuntimeException e) {
            running = automatic = false;
            status = "无法启动虚拟屏，请在 AJA 内启动任务";
        }
    }

    void virtualReady(VirtualGame session, int displayId) {
        main.post(() -> {
            if (closed || session != virtual || displayId <= 0 || engine != null) return;
            taskStatus("已确认游戏在虚拟屏 " + displayId + "，等待登录画面");
            engine = new TaskEngine(this, displayId, session);
            engine.start(virtualSettings);
        });
    }

    void sampleVirtual(ImageReader source) {
        if (virtual != null && !closed) sample(source);
    }

    static void startSeparate(Context c, String settings, int displayId) {
        if (running || settings == null || displayId <= 0) return;
        NotificationManager manager = c.getSystemService(NotificationManager.class);
        manager.createNotificationChannel(new NotificationChannel(CHANNEL, "AJA 运行状态", NotificationManager.IMPORTANCE_LOW));
        if (!canNotify(manager) || !GameAccess.gameVisible(displayId)) {
            status = "请确认通知权限和独立游戏窗口，再启动清单";
            return;
        }
        running = automatic = true;
        paused = false;
        latest = null;
        beginProgress();
        status = "正在连接独立游戏屏 " + displayId;
        record(status);
        try {
            c.startService(new Intent(c, CaptureService.class).putExtra("gameDisplay", displayId)
                    .putExtra("settings", settings));
        } catch (RuntimeException ex) {
            automatic = running = false;
            status = "无法连接游戏屏，请在 AJA 内重新启动清单";
        }
    }

    public static void stop(Context c) {
        CaptureService service = current;
        if (service != null) service.finish("已停止");
        else {
            running = automatic = paused = false;
            c.stopService(new Intent(c, CaptureService.class));
        }
    }

    private static boolean canNotify(NotificationManager manager) {
        NotificationChannel channel = manager.getNotificationChannel(CHANNEL);
        return manager.areNotificationsEnabled() && channel != null
                && channel.getImportance() != NotificationManager.IMPORTANCE_NONE;
    }

    @SuppressWarnings("deprecation")
    private static Point screenSize(Context c) {
        if (Build.VERSION.SDK_INT >= 30 && c instanceof Activity) {
            Rect bounds = c.getSystemService(WindowManager.class).getMaximumWindowMetrics().getBounds();
            return new Point(bounds.width(), bounds.height());
        }
        Point size = new Point();
        c.getSystemService(DisplayManager.class).getDisplay(Display.DEFAULT_DISPLAY).getRealSize(size);
        return size;
    }

    private final Handler main = new Handler(Looper.getMainLooper());
    private final HandlerThread thread = new HandlerThread("aja-read-only");
    private Handler worker;
    private MediaProjection projection;
    private boolean receiverRegistered;
    private volatile boolean closed;
    private long deadline;

    // Only the worker thread owns the reader, virtual display and matcher. It
    // always closes acquired images before handling resize or teardown.
    private ImageReader reader;
    private VirtualDisplay display;
    private SceneMatcher matcher;
    private long nextSample;

    private final BroadcastReceiver screenOff = new BroadcastReceiver() {
        @Override public void onReceive(Context c, Intent intent) {
            if (closed || current != CaptureService.this) return;
            screenOffNow = Intent.ACTION_SCREEN_OFF.equals(intent.getAction());
            refreshOrb();
            if (Intent.ACTION_USER_PRESENT.equals(intent.getAction())) return;
            if (!Intent.ACTION_SCREEN_OFF.equals(intent.getAction())) return;
            finish("屏幕已关闭，识别已停止");
        }
    };

    private final MediaProjection.Callback projectionEvents = new MediaProjection.Callback() {
        @Override public void onStop() {
            finish("屏幕共享已结束");
        }

        @Override public void onCapturedContentResize(int width, int height) {
            if (!closed) worker.post(() -> resize(width, height));
        }
    };

    @Override public IBinder onBind(Intent intent) { return null; }

    @SuppressWarnings("deprecation")
    @Override public int onStartCommand(Intent intent, int flags, int id) {
        if (intent != null && "pause".equals(intent.getAction())) {
            if (projection != null || engine != null || virtual != null) togglePause(this);
            else stopSelf();
            return START_NOT_STICKY;
        }
        if (intent == null || "stop".equals(intent.getAction())) {
            finish("识别已停止");
            return START_NOT_STICKY;
        }
        if (projection != null || engine != null || virtual != null || closed) return START_NOT_STICKY;
        try {
            current = this;
            String settings = intent.getStringExtra("settings");
            if (!running || (settings != null) != automatic) {
                finish("启动已取消");
                return START_NOT_STICKY;
            }
            int screen = intent.getIntExtra("gameDisplay", 0);
            String game = intent.getStringExtra("virtualGame");
            if (automatic && game != null) {
                if (Build.VERSION.SDK_INT < 30 || !VirtualPolicy.game(game)) {
                    finish("当前手机或游戏版本不支持虚拟屏");
                    return START_NOT_STICKY;
                }
                if (Build.VERSION.SDK_INT >= 34)
                    startForeground(NOTICE, notification(status), ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE);
                else startForeground(NOTICE, notification(status), 0);
                IntentFilter off = new IntentFilter(Intent.ACTION_SCREEN_OFF);
                if (Build.VERSION.SDK_INT >= 33) registerReceiver(screenOff, off, Context.RECEIVER_NOT_EXPORTED);
                else registerReceiver(screenOff, off);
                receiverRegistered = true;
                deadline = Long.MAX_VALUE;
                sourceWidth = VirtualPolicy.WIDTH;
                sourceHeight = VirtualPolicy.HEIGHT;
                virtualSettings = settings;
                thread.start();
                worker = new Handler(thread.getLooper());
                virtual = new VirtualGame(this, worker, game, false);
                try {
                    total = new org.json.JSONObject(settings).getJSONArray("queue").length();
                } catch (org.json.JSONException ignored) { total = 0; }
                refreshOrb();
                virtual.start();
                return START_NOT_STICKY;
            }
            if (automatic && screen > 0) {
                if (!GameAccess.gameVisible(screen)) {
                    finish("未确认独立游戏窗口");
                    return START_NOT_STICKY;
                }
                IntentFilter off = new IntentFilter(Intent.ACTION_SCREEN_OFF);
                if (Build.VERSION.SDK_INT >= 33) registerReceiver(screenOff, off, Context.RECEIVER_NOT_EXPORTED);
                else registerReceiver(screenOff, off);
                receiverRegistered = true;
                getSystemService(NotificationManager.class).notify(NOTICE, notification(status));
                engine = new TaskEngine(this, screen);
                engine.start(settings);
                return START_NOT_STICKY;
            }
            deadline = automatic ? Long.MAX_VALUE : SystemClock.elapsedRealtime() + LIMIT_MS;
            if (!automatic) main.postDelayed(() -> finish("已满 60 秒，识别已停止"), LIMIT_MS);
            Notification notice = notification(automatic ? "准备任务，请切换到游戏" : "请切换到游戏，最长识别 60 秒");
            if (Build.VERSION.SDK_INT >= 29) {
                startForeground(NOTICE, notice, ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PROJECTION);
            } else {
                startForeground(NOTICE, notice);
            }
            Intent grant = intent.getParcelableExtra("grant");
            if (grant == null || !canNotify(getSystemService(NotificationManager.class))) {
                finish("授权或通知不可用，已停止");
                return START_NOT_STICKY;
            }
            projection = getSystemService(MediaProjectionManager.class)
                    .getMediaProjection(Activity.RESULT_OK, grant);
            if (projection == null) throw new IllegalStateException();
            thread.start();
            worker = new Handler(thread.getLooper());
            projection.registerCallback(projectionEvents, main);
            IntentFilter filter = new IntentFilter(Intent.ACTION_SCREEN_OFF);
            if (Build.VERSION.SDK_INT >= 33) {
                registerReceiver(screenOff, filter, Context.RECEIVER_NOT_EXPORTED);
            } else {
                registerReceiver(screenOff, filter);
            }
            receiverRegistered = true;
            running = true;
            status = "请切换到游戏";
            int width = intent.getIntExtra("width", 0), height = intent.getIntExtra("height", 0);
            if (automatic) engine = new TaskEngine(this, 0);
            worker.post(() -> resize(width, height));
            if (engine != null) engine.start(settings);
        } catch (RuntimeException e) {
            finish(intent.hasExtra("virtualGame") ? "启动虚拟屏失败，请检查后台运行权限" : "无法开始屏幕共享，请重新授权");
        }
        return START_NOT_STICKY;
    }

    private Notification notification(String text) {
        PendingIntent stop = PendingIntent.getService(this, 0,
                new Intent(this, CaptureService.class).setAction("stop"), PendingIntent.FLAG_IMMUTABLE);
        Notification.Builder builder = new Notification.Builder(this, CHANNEL)
                .setSmallIcon(R.drawable.ic_status)
                .setContentTitle(automatic ? "AJA · 任务清单" : "AJA · 本地场景识别")
                .setContentText(text).setOngoing(true).setOnlyAlertOnce(true)
                .setVisibility(Notification.VISIBILITY_SECRET)
                .setDeleteIntent(stop)
                .addAction(new Notification.Action.Builder(
                        android.graphics.drawable.Icon.createWithResource(this, R.drawable.ic_status),
                        automatic ? "停止任务" : "停止识别", stop).build());
        if (automatic) {
            PendingIntent toggle = PendingIntent.getService(this, 1,
                    new Intent(this, CaptureService.class).setAction("pause"), PendingIntent.FLAG_IMMUTABLE);
            builder.addAction(new Notification.Action.Builder(
                    android.graphics.drawable.Icon.createWithResource(this, R.drawable.ic_status),
                    paused ? "继续" : "暂停", toggle).build());
        }
        builder.setContentIntent(PendingIntent.getActivity(this, 2, new Intent(this, MainActivity.class)
                .addFlags(Intent.FLAG_ACTIVITY_SINGLE_TOP | Intent.FLAG_ACTIVITY_CLEAR_TOP), PendingIntent.FLAG_IMMUTABLE));
        if (Build.VERSION.SDK_INT >= 31) {
            builder.setForegroundServiceBehavior(Notification.FOREGROUND_SERVICE_IMMEDIATE);
        }
        return builder.build();
    }

    @Override public void onConfigurationChanged(Configuration config) {
        super.onConfigurationChanged(config);
        // API 34+ supplies the selected app's own bounds through projectionEvents.
        if (Build.VERSION.SDK_INT < 34 && worker != null && !closed && projection != null) {
            Point size = screenSize(this);
            worker.post(() -> resize(size.x, size.y));
        }
    }

    private void resize(int width, int height) {
        if (closed || width <= 0 || height <= 0) return;
        double ratio = Math.min(1, Math.min(720.0 / Math.min(width, height),
                1600.0 / Math.max(width, height)));
        int w = Math.max(1, (int) Math.round(width * ratio));
        int h = Math.max(1, (int) Math.round(height * ratio));
        // Different source windows can round to the same downsampled image.
        // Don't let an in-flight decision use the previous window's coordinates.
        if (reader != null && sourceWidth == width && sourceHeight == height) return;
        if (engine != null) engine.invalidate();
        sourceWidth = width;
        sourceHeight = height;
        try {
            if (display != null) display.setSurface(null);
            if (reader != null) reader.close();
            reader = ImageReader.newInstance(w, h, PixelFormat.RGBA_8888, 2);
            reader.setOnImageAvailableListener(this::sample, worker);
            int dpi = getResources().getConfiguration().densityDpi;
            if (display == null) {
                display = projection.createVirtualDisplay("AJA", w, h, dpi,
                        DisplayManager.VIRTUAL_DISPLAY_FLAG_AUTO_MIRROR,
                        reader.getSurface(), null, worker);
                if (display == null) throw new IllegalStateException();
            } else {
                display.resize(w, h, dpi);
                display.setSurface(reader.getSurface());
            }
        } catch (RuntimeException e) {
            main.post(() -> finish("无法读取共享画面，已停止"));
        }
    }

    private void sample(ImageReader source) {
        if (closed || (reader != source && virtual == null)) return;
        try (Image image = source.acquireLatestImage()) {
            long now = SystemClock.elapsedRealtime();
            if (now >= deadline) {
                main.post(() -> finish("已满 60 秒，识别已停止"));
                return;
            }
            if (image == null) return;
            if (virtual != null) virtual.received(now);
            if (now < nextSample) return;
            if (virtual != null && engine == null) return;
            if (engine != null) {
                if (!engine.wantsFrame()) return;
                double aspect = (double) sourceHeight / sourceWidth;
                if (Math.abs((double) image.getHeight() / image.getWidth() / aspect - 1) > 0.018) {
                    complete("共享尺寸与屏幕不符，请用全屏竖屏游戏并重新授权");
                    return;
                }
                // Hard floor including discarded black frames. The task thread
                // independently paces requests according to the current scene.
                nextSample = now + 200;
                engine.supply(image, sourceWidth, sourceHeight);
                return;
            }
            nextSample = now + 1000;
            if (matcher == null) {
                try (InputStream bank = getAssets().open("scenes.bin")) {
                    matcher = new SceneMatcher(bank);
                }
            }
            int w = image.getWidth(), h = image.getHeight();
            int[] pixels = new int[w * h];
            try {
                copyPixels(image.getPlanes()[0], w, h, pixels);
                SceneMatcher.Result result = matcher.match(pixels, w, h);
                main.post(() -> report(result));
            } finally {
                Arrays.fill(pixels, 0);
            }
        } catch (IOException | RuntimeException | OutOfMemoryError e) {
            main.post(() -> finish("无法识别共享画面，已停止"));
        }
    }

    private static void copyPixels(Image.Plane plane, int w, int h, int[] pixels) {
        ByteBuffer bytes = plane.getBuffer();
        int row = plane.getRowStride(), step = plane.getPixelStride();
        if (step < 4 || row < step * w) throw new IllegalArgumentException();
        if (step == 4 && row % 4 == 0) {
            IntBuffer rgba = bytes.order(ByteOrder.LITTLE_ENDIAN).asIntBuffer();
            for (int y = 0; y < h; y++) {
                rgba.position(y * (row / 4));
                rgba.get(pixels, y * w, w);
            }
            for (int i = 0; i < pixels.length; i++) {
                int p = pixels[i];
                pixels[i] = (p & 0xff00ff00) | ((p & 255) << 16) | ((p >>> 16) & 255);
            }
        } else {
            for (int y = 0; y < h; y++) {
                for (int x = 0; x < w; x++) {
                    int i = bytes.position() + y * row + x * step;
                    pixels[y*w+x] = 0xff000000 | ((bytes.get(i) & 255) << 16)
                            | ((bytes.get(i+1) & 255) << 8) | (bytes.get(i+2) & 255);
                }
            }
        }
    }

    private void report(SceneMatcher.Result result) {
        if (closed) return;
        NotificationManager manager = getSystemService(NotificationManager.class);
        if (!canNotify(manager)) {
            finish("通知已关闭，识别已停止");
            return;
        }
        if (!result.scene.isEmpty()) latest = result;
        String text = result.scene.isEmpty() ? result.evidence
                : result.scene + " · 匹配度 " + Math.round(100 * result.score) + "%";
        if (!text.equals(status)) {
            status = text;
            manager.notify(NOTICE, notification(text));
        }
    }

    @Override public void onTaskRemoved(Intent rootIntent) {
        finish("助手已关闭，识别已停止");
    }

    private void finish(String reason) {
        if (closed) return;
        record(reason);
        status = reason;
        release();
        stopSelf();
    }

    private void release() {
        closed = true;
        if (orb != null) {
            orb.hide();
            orb = null;
        }
        previewOpen = false;
        preview = null;
        if (engine != null) engine.stop();
        if (virtual != null) virtual.close();
        if (current == this || current == null) {
            current = null;
            running = automatic = paused = false;
        }
        main.removeCallbacksAndMessages(null);
        if (receiverRegistered) unregisterReceiver(screenOff);
        if (projection != null) {
            projection.unregisterCallback(projectionEvents);
            projection.stop();
        }
        if (worker != null) {
            worker.post(() -> {
                if (display != null) display.release();
                if (reader != null) reader.close();
            });
            thread.quitSafely();
        }
        stopForeground(STOP_FOREGROUND_REMOVE);
        getSystemService(NotificationManager.class).cancel(NOTICE);
    }

    @Override public void onDestroy() {
        if (!closed) {
            status = "识别已停止";
            release();
        }
        super.onDestroy();
    }
}

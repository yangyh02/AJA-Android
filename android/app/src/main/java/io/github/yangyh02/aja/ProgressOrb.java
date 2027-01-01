package io.github.yangyh02.aja;

import android.content.Context;
import android.content.SharedPreferences;
import android.content.res.Configuration;
import android.graphics.Canvas;
import android.graphics.Insets;
import android.graphics.Paint;
import android.graphics.Path;
import android.graphics.PixelFormat;
import android.graphics.Rect;
import android.graphics.Typeface;
import android.graphics.drawable.GradientDrawable;
import android.hardware.display.DisplayManager;
import android.os.Build;
import android.provider.Settings;
import android.text.TextUtils;
import android.util.Log;
import android.view.Display;
import android.view.Gravity;
import android.view.MotionEvent;
import android.view.View;
import android.view.ViewConfiguration;
import android.view.WindowInsets;
import android.view.WindowManager;
import android.view.WindowManager.LayoutParams;
import android.view.WindowMetrics;
import android.widget.FrameLayout;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.TextView;

/** Read-only progress on the phone display. Owned by one CaptureService, main thread only. */
final class ProgressOrb {
    private static final int WINE = 0xff542925, GOLD = 0xffffd68f, PAPER = 0xfffff2d8;
    private static final int INK = 0xff482e26, MUTED = 0xff795840, GREEN = 0xff315847;
    private final Context service;
    private final Runnable onDismiss;
    private Context ui;
    private WindowManager windows;
    private LayoutParams params;
    private SharedPreferences prefs;
    private FrameLayout root;
    private Seal seal;
    private LinearLayout panel;
    private TextView status, task, level, note, count, history;
    private View bar;
    private boolean attached, open, right, dragging;
    private float position, downX, downY;
    private int startX, startY, areaWidth, areaHeight, slop;
    private String previous;

    ProgressOrb(Context service, Runnable onDismiss) {
        this.service = service;
        this.onDismiss = onDismiss;
    }

    boolean isShowing() { return attached; }

    void render(String state, String current, String stage, String detail, String completed,
                int done, int total, boolean paused) {
        try {
            if (Build.VERSION.SDK_INT < 30 || !Settings.canDrawOverlays(service)) {
                hide();
                return;
            }
            if (root == null) create();
            float ratio = total > 0 ? Math.min(1f, Math.max(0f, (float) done / total)) : 0;
            String title = TextUtils.isEmpty(current) ? "准备任务" : current;
            String progress = done + " / " + total;
            seal.update(ratio, paused);
            seal.setContentDescription("展开 AJA 任务进度，" + state + "，" + title + "，已完成 " + progress);
            set(status, "AJA  ·  " + state);
            set(task, title);
            set(level, stage);
            set(note, detail);
            set(count, progress);
            bar.setScaleX(ratio);
            if (!TextUtils.equals(previous, completed) || previous == null) {
                set(history, TextUtils.isEmpty(completed) ? "尚无已完成任务"
                        : "✓   " + completed.replace("\n", "\n✓   "));
                previous = completed;
            }
            if (!attached || (open && root.isLayoutRequested())) place();
        } catch (RuntimeException error) {
            unavailable(error);
        }
    }

    void hide() {
        if (!attached) return;
        attached = false;
        dragging = false;
        open = false;
        try {
            windows.removeViewImmediate(root);
        } catch (RuntimeException error) {
            Log.w("AJA", "悬浮球已被系统移除", error);
        }
    }

    private void unavailable(RuntimeException error) {
        Log.w("AJA", "悬浮球暂时不可用", error);
        hide();
    }

    private int dp(int value) {
        return Math.round(value * ui.getResources().getDisplayMetrics().density);
    }

    private void create() {
        Display phone = service.getSystemService(DisplayManager.class).getDisplay(Display.DEFAULT_DISPLAY);
        ui = service.createDisplayContext(phone).createWindowContext(LayoutParams.TYPE_APPLICATION_OVERLAY, null);
        windows = ui.getSystemService(WindowManager.class);
        prefs = service.getSharedPreferences("progress-orb", Context.MODE_PRIVATE);
        right = prefs.getBoolean("right", true);
        position = prefs.getFloat("position", .35f);
        slop = ViewConfiguration.get(ui).getScaledTouchSlop();
        // Only the visible control occupies a window. No focus or outside touch monitoring.
        params = new LayoutParams(0, 0, LayoutParams.TYPE_APPLICATION_OVERLAY,
                LayoutParams.FLAG_NOT_FOCUSABLE | LayoutParams.FLAG_NOT_TOUCH_MODAL,
                PixelFormat.TRANSLUCENT);
        params.gravity = Gravity.LEFT | Gravity.TOP;
        params.setTitle("AJA 任务进度");
        root = new FrameLayout(ui) {
            @Override protected void onConfigurationChanged(Configuration configuration) {
                super.onConfigurationChanged(configuration);
                post(() -> {
                    if (attached) {
                        dragging = false;
                        place();
                    }
                });
            }
        };
        root.setLayoutDirection(View.LAYOUT_DIRECTION_LTR);
        seal = new Seal(ui);
        root.addView(seal, -1, -1);
        seal.setOnClickListener(v -> toggle());
        seal.setOnTouchListener(this::drag);

        panel = new LinearLayout(ui);
        panel.setOrientation(LinearLayout.VERTICAL);
        panel.setBackground(fill(WINE, 17));
        panel.setClipToOutline(true);
        root.addView(panel, -1, -2);

        LinearLayout head = new LinearLayout(ui);
        head.setGravity(Gravity.CENTER_VERTICAL);
        head.setPadding(dp(14), 0, dp(2), 0);
        panel.addView(head, -1, dp(44));
        status = label(14, GOLD, true);
        status.setSingleLine();
        status.setEllipsize(TextUtils.TruncateAt.END);
        head.addView(status, new LinearLayout.LayoutParams(0, -2, 1));
        action(head, "−", "收起任务进度", this::toggle);
        action(head, "×", "本次隐藏悬浮球，继续任务", () -> {
            hide();
            onDismiss.run();
        });

        ScrollView scroll = new ScrollView(ui);
        scroll.setBackgroundColor(PAPER);
        scroll.setVerticalScrollBarEnabled(true);
        panel.addView(scroll, -1, -2);
        LinearLayout body = new LinearLayout(ui);
        body.setOrientation(LinearLayout.VERTICAL);
        body.setPadding(dp(16), dp(12), dp(16), dp(14));
        scroll.addView(body, -1, -2);
        task = label(19, INK, true);
        body.addView(task);
        level = label(16, GREEN, true);
        body.addView(level);
        note = label(14, MUTED, false);
        body.addView(note);
        LinearLayout summary = new LinearLayout(ui);
        summary.setPadding(0, dp(12), 0, dp(6));
        body.addView(summary, -1, -2);
        TextView heading = label(13, MUTED, true);
        heading.setText("已完成");
        summary.addView(heading, new LinearLayout.LayoutParams(0, -2, 1));
        count = label(13, GREEN, true);
        summary.addView(count);
        FrameLayout track = new FrameLayout(ui);
        track.setBackground(fill(0xffe6d4b4, 2));
        bar = new View(ui);
        bar.setBackground(fill(GREEN, 2));
        bar.setPivotX(0);
        track.addView(bar, -1, -1);
        body.addView(track, -1, dp(4));
        history = label(14, GREEN, false);
        history.setLineSpacing(dp(5), 1);
        history.setPadding(0, dp(8), 0, 0);
        body.addView(history);
    }

    private GradientDrawable fill(int color, int radius) {
        GradientDrawable d = new GradientDrawable();
        d.setColor(color);
        d.setCornerRadius(dp(radius));
        return d;
    }

    private TextView label(int size, int color, boolean bold) {
        TextView text = new TextView(ui);
        text.setTextColor(color);
        text.setTextSize(size);
        if (bold) text.setTypeface(Typeface.DEFAULT_BOLD);
        return text;
    }

    private static void set(TextView view, String value) {
        view.setVisibility(TextUtils.isEmpty(value) ? View.GONE : View.VISIBLE);
        if (!TextUtils.equals(view.getText(), value)) view.setText(value);
    }

    private void action(LinearLayout head, String symbol, String description, Runnable run) {
        TextView action = label(22, PAPER, false);
        action.setText(symbol);
        action.setGravity(Gravity.CENTER);
        action.setContentDescription(description);
        action.setOnClickListener(v -> { if (attached) run.run(); });
        head.addView(action, dp(44), -1);
    }

    private void toggle() {
        if (!attached) return;
        open = !open;
        place();
    }

    private void place() {
        try {
            WindowMetrics metrics = windows.getCurrentWindowMetrics();
            Rect bounds = metrics.getBounds();
            Insets bars = metrics.getWindowInsets().getInsetsIgnoringVisibility(
                    WindowInsets.Type.systemBars() | WindowInsets.Type.displayCutout());
            areaWidth = Math.max(1, bounds.width() - bars.left - bars.right);
            areaHeight = Math.max(1, bounds.height() - bars.top - bars.bottom);
            seal.setVisibility(open ? View.GONE : View.VISIBLE);
            panel.setVisibility(open ? View.VISIBLE : View.GONE);
            int size = Math.min(dp(48), Math.min(areaWidth, areaHeight));
            int margin = dp(open ? 8 : 3);
            params.width = open ? Math.max(size, Math.min(dp(268), areaWidth - 2 * margin)) : size;
            if (open) {
                int limit = Math.max(size, Math.min(dp(344), areaHeight - 2 * margin));
                panel.measure(View.MeasureSpec.makeMeasureSpec(params.width, View.MeasureSpec.EXACTLY),
                        View.MeasureSpec.makeMeasureSpec(limit, View.MeasureSpec.AT_MOST));
                params.height = panel.getMeasuredHeight();
            } else params.height = size;
            params.x = clamp(right ? areaWidth - params.width - margin : margin, areaWidth - params.width);
            params.y = clamp(Math.round(position * (areaHeight - size)), areaHeight - params.height);
            if (!attached) {
                windows.addView(root, params);
                attached = true;
            } else windows.updateViewLayout(root, params);
        } catch (RuntimeException error) {
            unavailable(error);
        }
    }

    private static int clamp(int value, int max) { return Math.max(0, Math.min(max, value)); }

    private boolean drag(View view, MotionEvent event) {
        if (!attached || open) return false;
        switch (event.getActionMasked()) {
            case MotionEvent.ACTION_DOWN:
                dragging = false;
                downX = event.getRawX();
                downY = event.getRawY();
                startX = params.x;
                startY = params.y;
                break;
            case MotionEvent.ACTION_MOVE:
                int dx = Math.round(event.getRawX() - downX);
                int dy = Math.round(event.getRawY() - downY);
                if (!dragging && Math.abs(dx) <= slop && Math.abs(dy) <= slop) break;
                dragging = true;
                params.x = clamp(startX + dx, areaWidth - params.width);
                params.y = clamp(startY + dy, areaHeight - params.height);
                try { windows.updateViewLayout(root, params); }
                catch (RuntimeException error) { unavailable(error); }
                break;
            case MotionEvent.ACTION_UP:
                if (!dragging) return view.performClick();
                right = params.x + params.width / 2 >= areaWidth / 2;
                position = params.y / (float) Math.max(1, areaHeight - params.height);
                prefs.edit().putBoolean("right", right).putFloat("position", position).apply();
                dragging = false;
                place();
                break;
            case MotionEvent.ACTION_CANCEL:
                dragging = false;
                place();
                break;
        }
        return true;
    }

    /** Launcher compass and a quiet progress ring. No animation while the phone is in use. */
    private static final class Seal extends View {
        private final Paint pen = new Paint(Paint.ANTI_ALIAS_FLAG);
        private final Path compass = new Path();
        private float ratio;
        private boolean paused;

        Seal(Context context) {
            super(context);
            compass.moveTo(24, 8);
            compass.lineTo(27, 20);
            compass.lineTo(40, 24);
            compass.lineTo(27, 28);
            compass.lineTo(24, 40);
            compass.lineTo(21, 28);
            compass.lineTo(8, 24);
            compass.lineTo(21, 20);
            compass.close();
        }

        void update(float completed, boolean stopped) {
            if (completed == ratio && stopped == paused) return;
            ratio = completed;
            paused = stopped;
            invalidate();
        }

        @Override protected void onDraw(Canvas c) {
            c.scale(getWidth() / 48f, getHeight() / 48f);
            pen.setStyle(Paint.Style.FILL);
            pen.setColor(WINE);
            c.drawCircle(24, 24, 23, pen);
            pen.setStyle(Paint.Style.STROKE);
            pen.setStrokeWidth(2);
            pen.setColor(0xff986a49);
            c.drawCircle(24, 24, 20, pen);
            pen.setColor(0xff92e1bc);
            c.drawArc(4, 4, 44, 44, -90, ratio * 360, false, pen);
            pen.setColor(GOLD);
            pen.setStyle(Paint.Style.FILL);
            if (paused) {
                c.drawRoundRect(17, 15, 22, 33, 1, 1, pen);
                c.drawRoundRect(26, 15, 31, 33, 1, 1, pen);
            } else {
                c.drawPath(compass, pen);
                pen.setColor(WINE);
                c.drawCircle(24, 24, 3, pen);
            }
        }
    }
}

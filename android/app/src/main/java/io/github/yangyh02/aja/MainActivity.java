package io.github.yangyh02.aja;

import android.Manifest;
import android.app.Activity;
import android.app.AlertDialog;
import android.app.Dialog;
import android.app.NotificationManager;
import android.content.Intent;
import android.content.pm.PackageManager;
import android.graphics.Bitmap;
import android.graphics.BitmapFactory;
import android.graphics.Color;
import android.graphics.Typeface;
import android.graphics.drawable.GradientDrawable;
import android.media.projection.MediaProjectionManager;
import android.net.Uri;
import android.os.Build;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.view.Gravity;
import android.view.View;
import android.view.Window;
import android.view.WindowInsets;
import android.view.WindowInsetsController;
import android.view.WindowManager;
import android.widget.*;
import rikka.shizuku.Shizuku;
import org.json.JSONObject;

import java.io.*;
import java.nio.charset.StandardCharsets;
import java.util.Iterator;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

/** User-controlled task dashboard, settings and local logs. */
public final class MainActivity extends Activity {
    private static final int SHARE = 11, NOTIFY = 12;
    private static final int SAVE_SPONSOR = 13, SAVE_AND_WECHAT = 14;
    static final int PAPER = 0xffeddfc5, CREAM = 0xfffff2d8, INK = 0xff482e26;
    static final int ACCENT = 0xff8b3e2d, GOLD = 0xffffd68f, GREEN = 0xff315847, MUTED = 0xff795840;
    private final ExecutorService worker = Executors.newSingleThreadExecutor();
    private final Handler ui = new Handler(Looper.getMainLooper());
    private TextView status, logBody, diagnostics, resourceStatus;
    private Button start, pause, stop, check, orbGrant;
    private UpdatePanel updates;
    private LinearLayout dashboard;
    private boolean resourcesBusy;
    private boolean savingSponsor;
    private final Button[] tabs = new Button[4];
    private final ScrollView[] pages = new ScrollView[4];
    private TaskBoard board;
    private boolean loading, requesting;
    private int selected;
    private String pending;
    private int separateDisplay = -1;
    private static final int VIRTUAL_PERMISSION = 21, SETUP_PERMISSION = 22;
    private static final String SHIZUKU = "moe.shizuku.privileged.api";
    private static final String STARTUP_ASKED = "shizukuInitialRequest";
    private Button grantShizuku;
    private boolean setupPending;
    private CheckBox virtualMode;
    private CheckBox showPreview;
    private CheckBox showOrb;
    private TextView progress;
    private boolean awaitingOrbPermission;
    private ImageView preview;
    private Button dimButton;
    private Dialog dimScreen;
    private boolean foreground;
    private String pendingGame;
    private TextView virtualHint;
    private final Runnable grantTimeout = () -> {
        if (requesting && pendingGame != null && !isDestroyed())
            cancelRequest("Shizuku 授权已超时，请重新启动任务");
    };
    private final Runnable setupTimeout = () -> {
        setupPending = false;
        if (foreground) updateVirtualHint();
    };
    private final Shizuku.OnBinderReceivedListener onConnected = () -> ui.post(() -> {
        if (foreground && !isDestroyed()) checkStartupPermission();
    });
    private final Shizuku.OnBinderDeadListener onDisconnected = () -> ui.post(() -> {
        if (!isDestroyed()) setupTimeout.run();
    });
    private final Shizuku.OnRequestPermissionResultListener onVirtualGrant = (request, grant) -> {
        if (request == SETUP_PERMISSION) {
            ui.post(() -> {
                if (isDestroyed()) return;
                ui.removeCallbacks(setupTimeout);
                setupPending = false;
                updateVirtualHint();
                if (foreground && grant != PackageManager.PERMISSION_GRANTED)
                    note("尚未授权 AJA。可在「软件设置」重试，或到 Shizuku 的授权应用中开启。");
            });
            return;
        }
        if (request != VIRTUAL_PERMISSION) return;
        ui.post(() -> {
            if (!requesting || pendingGame == null || isDestroyed()) return;
            if (grant == PackageManager.PERMISSION_GRANTED && VirtualGame.available()) requestProjection();
            else cancelRequest("Shizuku 未授权，虚拟屏任务未启动");
        });
    };

    private final Runnable refresh = new Runnable() {
        @Override public void run() {
            if (!foreground || isFinishing() || isDestroyed()) return;
            boolean active = CaptureService.running;
            boolean runningTasks = active && CaptureService.automatic;
            boolean visible = runningTasks && CaptureService.virtualActive();
            boolean canDim = visible && !CaptureService.paused;
            if (dimScreen != null) {
                if (canDim) {
                    // Keep watching for pause or termination, without drawing the hidden task UI.
                    updateDimMessage(dimScreen.findViewById(android.R.id.message));
                    ui.postDelayed(this, 600);
                    return;
                }
                leaveDimScreen();
            }
            dimButton.setVisibility(canDim ? View.VISIBLE : View.GONE);
            boolean busy = ResourceStore.busy.get();
            if (resourcesBusy && !busy) resourceStatus.setText(ResourceStore.describe(MainActivity.this));
            resourcesBusy = busy;
            boolean ready = !loading && !requesting && !busy;
            updates.refresh();
            virtualMode.setEnabled(ready && !active && Build.VERSION.SDK_INT >= 30);
            showPreview.setVisibility((visible || virtualMode.isChecked()) ? View.VISIBLE : View.GONE);
            showOrb.setVisibility(visible || (!active && virtualMode.isChecked()) ? View.VISIBLE : View.GONE);
            showOrb.setEnabled(!requesting);
            String summary = CaptureService.progressText;
            progress.setVisibility(summary.isEmpty() || !virtualMode.isChecked() ? View.GONE : View.VISIBLE);
            if (!summary.contentEquals(progress.getText())) progress.setText(summary);
            updatePreview();
            board.refresh(active || !ready);
            status.setText(CaptureService.status);
            start.setVisibility(active ? View.GONE : View.VISIBLE);
            start.setEnabled(ready);
            pause.setVisibility(runningTasks ? View.VISIBLE : View.GONE);
            pause.setText(CaptureService.paused ? "继续" : "暂停");
            stop.setVisibility(active ? View.VISIBLE : View.GONE);
            check.setEnabled(ready && !active);
            dashboard.setVisibility(visible ? View.VISIBLE : View.GONE);
            if (selected==3) refreshLogs(false);
            if (!isFinishing() && !isDestroyed()) ui.postDelayed(this, active ? 600 : 1200);
        }
    };

    @Override protected void onCreate(Bundle state) {
        super.onCreate(state);
        LinearLayout shell = new LinearLayout(this);
        shell.setOrientation(LinearLayout.VERTICAL);
        shell.setBackgroundColor(PAPER);
        shell.setOnApplyWindowInsetsListener((v, insets) -> {
            v.setPadding(insets.getSystemWindowInsetLeft(), insets.getSystemWindowInsetTop(),
                    insets.getSystemWindowInsetRight(), insets.getSystemWindowInsetBottom());
            return insets;
        });
        setContentView(shell);
        LinearLayout top = new LinearLayout(this);
        top.setOrientation(LinearLayout.VERTICAL);
        top.setPadding(dp(16), dp(10), dp(16), dp(10));
        top.setBackgroundColor(0xff542925);
        shell.addView(top);
        LinearLayout brand = new LinearLayout(this);
        brand.setGravity(Gravity.CENTER_VERTICAL);
        top.addView(brand);
        TextView title = text(brand, "✦   A J A   启程助手", 21, GOLD, true);
        title.setLayoutParams(new LinearLayout.LayoutParams(0,-2,1));
        Button support=button(brand, "♡  赞助", v -> sponsor());
        support.setLayoutParams(new LinearLayout.LayoutParams(dp(86),dp(46)));
        tint(support,0xff784438);
        support.setTextColor(GOLD);
        status = text(top, "待机", 14, CREAM, false);
        status.setMaxLines(3);
        LinearLayout controls = new LinearLayout(this);
        top.addView(controls);
        start = button(controls, "启动清单", v -> beginTasks(-1));
        tint(start, GREEN);
        pause = button(controls, "暂停", v -> CaptureService.togglePause(this));
        tint(pause, GREEN);
        stop = button(controls, "停止", v -> CaptureService.stop(this));
        LinearLayout bar = new LinearLayout(this);
        bar.setPadding(dp(10), dp(6), dp(10), 0);
        shell.addView(bar);
        String[] titles = {"任务清单", "任务设置", "软件设置", "运行记录"};
        LinearLayout[] bodies = new LinearLayout[4];
        for (int i = 0; i < titles.length; i++) {
            int target = i;
            tabs[i] = button(bar, titles[i], v -> selectTab(target));
            ScrollView page = pages[i] = new ScrollView(this);
            LinearLayout column = bodies[i] = new LinearLayout(this);
            column.setOrientation(LinearLayout.VERTICAL);
            column.setPadding(dp(12), 0, dp(12), dp(24));
            page.addView(column);
            shell.addView(page, new LinearLayout.LayoutParams(-1, 0, 1));
        }
        LinearLayout mode = card(bodies[2], CREAM);
        text(mode,"运行方式",17,INK,true);
        virtualMode = new CheckBox(this);
        virtualMode.setText("Shizuku 虚拟屏  ·  720 × 1280");
        virtualMode.setTextSize(16);
        virtualMode.setTextColor(INK);
        mode.addView(virtualMode);
        virtualHint = text(mode, "", 14, MUTED, false);
        LinearLayout grant = new LinearLayout(this);
        mode.addView(grant);
        grantShizuku = button(grant, "申请 Shizuku 授权", v -> requestSetupPermission(true));
        tint(grantShizuku, GREEN);
        showPreview = new CheckBox(this);
        showPreview.setText("虚拟屏预览 · 仅在此页显示");
        showPreview.setChecked(getPreferences(MODE_PRIVATE).getBoolean("virtualPreview", false));
        showPreview.setOnCheckedChangeListener((v, on) -> {
            getPreferences(MODE_PRIVATE).edit().putBoolean("virtualPreview", on).apply();
            updatePreview();
        });
        showPreview.setTextColor(INK);
        showPreview.setVisibility(View.GONE);
        mode.addView(showPreview);
        preview = new ImageView(this);
        preview.setScaleType(ImageView.ScaleType.FIT_CENTER);
        preview.setVisibility(View.GONE);
        preview.setContentDescription("虚拟屏游戏画面，只读");
        mode.addView(preview, new LinearLayout.LayoutParams(-1, dp(328)));
        showOrb = new CheckBox(this);
        showOrb.setText("切到其他应用时显示进度悬浮球");
        showOrb.setTextColor(INK);
        showOrb.setSaveEnabled(false);
        showOrb.setOnClickListener(v -> chooseOrb());
        mode.addView(showOrb);
        LinearLayout grantRow=new LinearLayout(this);
        mode.addView(grantRow);
        orbGrant=button(grantRow,"允许显示悬浮球",v -> chooseOrb());
        tint(orbGrant,GREEN);
        batteryHelp(bodies[2]);
        board = new TaskBoard(this, bodies[0], bodies[1], bodies[2]);
        dashboard=card(bodies[0],CREAM);
        bodies[0].removeView(dashboard);
        bodies[0].addView(dashboard,1);
        dashboard.setVisibility(View.GONE);
        progress = text(dashboard, "", 14, GREEN, true);
        progress.setMaxLines(5);
        LinearLayout dimActions = new LinearLayout(this);
        dashboard.addView(dimActions);
        dimButton = button(dimActions, "暗屏运行", v -> showDimScreen());
        tint(dimButton, 0xff40383c);
        dimButton.setVisibility(View.GONE);
        virtualMode.setChecked(Build.VERSION.SDK_INT >= 30 &&
                getPreferences(MODE_PRIVATE).getBoolean("virtual", hasShizuku()));
        virtualMode.setOnCheckedChangeListener((v, on) -> {
            getPreferences(MODE_PRIVATE).edit().putBoolean("virtual", on).apply();
            updateVirtualHint();
            if (on && foreground) requestSetupPermission(false);
        });
        Shizuku.addRequestPermissionResultListener(onVirtualGrant);
        Shizuku.addBinderReceivedListenerSticky(onConnected);
        Shizuku.addBinderDeadListener(onDisconnected);
        updateVirtualHint();
        LinearLayout health = card(bodies[2], CREAM);
        text(health, "设备自检", 17, INK, true);
        text(health, "遇到资源加载问题时可手动检查。无需授权，也不会启动游戏。", 14, MUTED, false);
        LinearLayout checkRow = new LinearLayout(this);
        health.addView(checkRow);
        check = button(checkRow, "运行自检", v -> runDiagnostics());
        diagnostics = text(health, "", 14, INK, false);
        diagnostics.setTextIsSelectable(true);
        diagnostics.setVisibility(View.GONE);
        LinearLayout assets = card(bodies[2], CREAM);
        text(assets, "更新管理", 17, INK, true);
        resourceStatus = text(assets, ResourceStore.describe(this), 14, GREEN, true);
        updates = new UpdatePanel(this, assets, resourceStatus);
        about(bodies[2]);
        LinearLayout history=card(bodies[3],CREAM);
        LinearLayout logActions=new LinearLayout(this);
        history.addView(logActions);
        tint(button(logActions,"复制运行记录",v->copyText("运行记录",CaptureService.logText())),GREEN);
        button(logActions,"最新记录 ↓",v->refreshLogs(true));
        logBody=text(history,"",14,INK,false);
        logBody.setTextIsSelectable(true);
        if (state != null) {
            awaitingOrbPermission = state.getBoolean("awaitingOrbPermission");
            requesting = state.getBoolean("requesting");
            separateDisplay = state.getInt("separateDisplay", -1);
            pendingGame = state.getString("pendingGame");
            if (requesting) pending = state.getString("pending");
            if (requesting && pendingGame != null) {
                // A recreated process must ask again. Only an in-flight permission
                // request in this same process survives a configuration change.
                Object choice = getLastNonConfigurationInstance();
                if (choice instanceof Boolean && pending != null && !CaptureService.running) {
                    ui.postDelayed(grantTimeout, 60000);
                } else {
                    requesting = false;
                    pending = pendingGame = null;
                }
            }
        }
        selectTab(state == null ? 0 : state.getInt("tab", 0));
    }

    private void updateDimMessage(TextView message) {
        if (message != null) message.setText("暗屏运行中 · 轻触恢复\n\n请保持亮屏，按电源键熄屏会停止任务。");
    }

    private void updatePreview() {
        boolean show = foreground && selected == 2 && showPreview.isChecked()
                && dimScreen == null && CaptureService.running && CaptureService.automatic
                && CaptureService.virtualActive();
        Bitmap latest = CaptureService.viewVirtual(show);
        preview.setImageBitmap(show ? latest : null);
        preview.setVisibility(show && latest != null ? View.VISIBLE : View.GONE);
    }

    private void showDimScreen() {
        if (dimScreen != null || !foreground || isFinishing() || isDestroyed()
                || !CaptureService.running || !CaptureService.automatic
                || !CaptureService.virtualActive() || CaptureService.paused) return;

        // The dialog owns both temporary overrides. Its removal restores the Activity's
        // original brightness and keep-awake behavior, including system auto-brightness.
        Dialog dialog = new Dialog(this, android.R.style.Theme_Material_NoActionBar_Fullscreen) {
            @Override public void onWindowFocusChanged(boolean hasFocus) {
                super.onWindowFocusChanged(hasFocus);
                if (!hasFocus && isShowing()) ui.post(() -> {
                    if (dimScreen == this && isShowing()) dismiss();
                });
            }
        };
        dialog.setCancelable(true);
        TextView message = new TextView(this);
        message.setBackgroundColor(Color.BLACK);
        message.setGravity(Gravity.CENTER);
        message.setPadding(dp(20), dp(20), dp(20), dp(20));
        message.setTextColor(0xffc1beba);
        message.setTextSize(16);
        message.setId(android.R.id.message);
        updateDimMessage(message);
        message.setOnClickListener(v -> dialog.dismiss());
        dialog.setContentView(message, new FrameLayout.LayoutParams(-1, -1));
        Window window = dialog.getWindow();
        if (window == null) return;
        WindowManager.LayoutParams attrs = window.getAttributes();
        attrs.width = attrs.height = WindowManager.LayoutParams.MATCH_PARENT;
        attrs.screenBrightness = 0.025f;
        attrs.flags |= WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON;
        window.setAttributes(attrs);
        dialog.setOnDismissListener(d -> {
            if (dimScreen != dialog) return;
            dimScreen = null;
            ui.removeCallbacks(refresh);
            refresh.run();
        });
        dimScreen = dialog;
        CaptureService.viewVirtual(false);
        preview.setImageDrawable(null);
        try {
            dialog.show();
            if (Build.VERSION.SDK_INT >= 30) {
                WindowInsetsController bars = window.getInsetsController();
                if (bars != null) {
                    bars.setSystemBarsBehavior(WindowInsetsController.BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE);
                    bars.hide(WindowInsets.Type.systemBars());
                }
            }
        } catch (RuntimeException error) {
            leaveDimScreen();
            ui.removeCallbacks(refresh);
            refresh.run();
            note("暂时无法进入暗屏，任务仍在运行。");
        }
    }

    private void leaveDimScreen() {
        Dialog dialog = dimScreen;
        dimScreen = null;
        if (dialog != null) dialog.dismiss();
    }

    private void selectTab(int index) {
        selected = index;
        updatePreview();
        if (index==3) refreshLogs(true);
        View focused = getCurrentFocus();
        if (focused instanceof EditText) {
            focused.clearFocus();
            getSystemService(android.view.inputmethod.InputMethodManager.class)
                    .hideSoftInputFromWindow(focused.getWindowToken(), 0);
        }
        for (int i = 0; i < tabs.length; i++) {
            boolean current = index == i;
            pages[i].setVisibility(current ? View.VISIBLE : View.GONE);
            tabs[i].setSelected(current);
            tabs[i].setTextColor(current ? Color.WHITE : INK);
            tabs[i].setTypeface(Typeface.DEFAULT, current ? Typeface.BOLD : Typeface.NORMAL);
            tint(tabs[i], current ? ACCENT : CREAM);
        }
    }

    private void refreshLogs(boolean first) {
        String value=CaptureService.logText();
        if (value==null || value.trim().isEmpty()) value="暂无运行记录。";
        ScrollView page=pages[3];
        boolean follow=first || !page.canScrollVertically(1);
        if (!value.contentEquals(logBody.getText())) logBody.setText(value);
        else if (!first) return;
        if (follow) page.post(() -> page.fullScroll(View.FOCUS_DOWN));
    }

    private void copyText(String title, String value) {
        getSystemService(android.content.ClipboardManager.class).setPrimaryClip(
                android.content.ClipData.newPlainText(title,value));
        if (Build.VERSION.SDK_INT < 33) Toast.makeText(this,"已复制"+title,Toast.LENGTH_SHORT).show();
    }

    private void sponsor() {
        if (savingSponsor) {
            Toast.makeText(this,"正在保存赞助码…",Toast.LENGTH_SHORT).show();
            return;
        }
        try (InputStream input=getAssets().open(SponsorImage.ASSET)) {
            Bitmap qr=BitmapFactory.decodeStream(input);
            if (qr==null) throw new IOException();
            ScrollView scroll=new ScrollView(this);
            ImageView image=new ImageView(this);
            image.setAdjustViewBounds(true);
            image.setPadding(dp(18),dp(10),dp(18),dp(10));
            image.setImageBitmap(qr);
            image.setContentDescription("作者赞助收款码");
            scroll.addView(image,new ScrollView.LayoutParams(-1,-2));
            new AlertDialog.Builder(this).setTitle("赞助启程助手")
                    .setMessage("AJA 免费开源。赞助完全自愿，感谢你的支持。\n保存后，在微信「扫一扫」中点「相册」，选择赞助码。")
                    .setView(scroll)
                    .setNeutralButton(Build.VERSION.SDK_INT >= 29 ? "保存到相册" : "保存图片",
                            (d,which) -> saveSponsor(false))
                    .setNegativeButton("关闭",null)
                    .setPositiveButton("保存并打开微信",(d,which) -> saveSponsor(true)).show();
        } catch(IOException e) { note("赞助图片加载失败"); }
    }

    private void saveSponsor(boolean openWechat) {
        if (Build.VERSION.SDK_INT >= 29) {
            writeSponsor(null,openWechat);
            return;
        }
        Intent picker=new Intent(Intent.ACTION_CREATE_DOCUMENT).addCategory(Intent.CATEGORY_OPENABLE)
                .setType("image/png").putExtra(Intent.EXTRA_TITLE,SponsorImage.NAME);
        try { startActivityForResult(picker,openWechat ? SAVE_AND_WECHAT : SAVE_SPONSOR); }
        catch (android.content.ActivityNotFoundException | SecurityException e) {
            note("无法打开文件选择器，请截图保存赞助码。");
        }
    }

    private void writeSponsor(Uri destination, boolean openWechat) {
        savingSponsor=true;
        worker.execute(() -> {
            try {
                SponsorImage.write(getApplicationContext(),destination);
            } catch (IOException | RuntimeException error) {
                ui.post(() -> sponsorResult("保存失败，请检查可用空间或截图保存赞助码。",false));
                return;
            }
            String message=destination==null ? "赞助码已保存到相册「AJA」" : "赞助码已保存";
            ui.post(() -> sponsorResult(message,openWechat));
        });
    }

    private void sponsorResult(String message, boolean openWechat) {
        savingSponsor=false;
        if (isFinishing() || isDestroyed()) return;
        if (openWechat && foreground) {
            try {
                Intent wechat=getPackageManager().getLaunchIntentForPackage("com.tencent.mm");
                if (wechat!=null) {
                    startActivity(wechat);
                    message="已保存，请在微信「扫一扫」中点「相册」";
                } else message+="，未找到微信。";
            } catch (android.content.ActivityNotFoundException | SecurityException e) {
                message+="，请手动打开微信。";
            }
        }
        Toast.makeText(getApplicationContext(),message,Toast.LENGTH_LONG).show();
    }

    private void about(LinearLayout page) {
        LinearLayout box=card(page,CREAM);
        String version="";
        try { version=getPackageManager().getPackageInfo(getPackageName(),0).versionName; }
        catch(PackageManager.NameNotFoundException ignored) {}
        text(box,"关于 AJA   ·   "+version,17,INK,true);
        text(box,"AJA 免费开源，自有代码采用 AGPL-3.0。自动操作存在账号被封禁的风险，作者不保证账号安全。请自行决定是否使用，并承担由此产生的后果。",14,INK,false);
        text(box,"如果遇到倒卖本软件的情况，请通过项目仓库或 QQ 群联系作者。",14,MUTED,false);
        String url="https://github.com/"+GithubUpdates.REPO;
        text(box,url,13,GREEN,false).setTextIsSelectable(true);
        text(box,"交流 QQ 群   1139977816",15,INK,true);
        LinearLayout actions=new LinearLayout(this);
        box.addView(actions);
        tint(button(actions,"项目仓库",v->{
            try { startActivity(new Intent(Intent.ACTION_VIEW,Uri.parse(url))); }
            catch(android.content.ActivityNotFoundException e) { copyText("仓库地址",url); }
        }),GREEN);
        button(actions,"复制群号",v->copyText("群号","1139977816"));
        LinearLayout license=new LinearLayout(this);
        box.addView(license);
        tint(button(license,"开源许可与第三方声明",v->{
            String link=url+"/blob/main/NOTICE.md";
            try { startActivity(new Intent(Intent.ACTION_VIEW,Uri.parse(link))); }
            catch(android.content.ActivityNotFoundException e) { copyText("许可声明",link); }
        }),MUTED);
    }

    boolean updateIdle() {
        return foreground && !isFinishing() && !isDestroyed() && !loading && !requesting
                && !CaptureService.running && !ResourceStore.busy.get();
    }

    private void runDiagnostics() {
        if (loading || requesting || CaptureService.running || ResourceStore.busy.get()) return;
        loading = true;
        diagnostics.setVisibility(View.VISIBLE);
        diagnostics.setText("正在检查，请稍候…");
        ui.removeCallbacks(refresh);
        refresh.run();
        worker.execute(() -> {
            String result;
            try {
                result = TaskEngine.selfTest(getApplicationContext());
            } catch (Exception | LinkageError | OutOfMemoryError error) {
                result = "自检失败\n" + error;
            }
            String report = result;
            ui.post(() -> {
                if (isDestroyed()) return;
                diagnostics.setText(report);
                loaded();
                new AlertDialog.Builder(this).setTitle("自检结果").setMessage(report)
                        .setPositiveButton("完成", null).show();
            });
        });
    }

    int dp(int n) { return Math.round(n * getResources().getDisplayMetrics().density); }

    LinearLayout card(LinearLayout parent, int color) {
        LinearLayout box = new LinearLayout(this);
        box.setOrientation(LinearLayout.VERTICAL);
        box.setPadding(dp(16),dp(12),dp(16),dp(12));
        GradientDrawable background = new GradientDrawable();
        background.setColor(color);
        background.setCornerRadius(dp(12));
        background.setStroke(dp(1),0xffc79f66);
        box.setBackground(background);
        LinearLayout.LayoutParams params = new LinearLayout.LayoutParams(-1,-2);
        params.topMargin = dp(10);
        parent.addView(box, params);
        return box;
    }

    TextView text(LinearLayout parent, String value, int size, int color, boolean bold) {
        TextView t = new TextView(this);
        t.setText(value);
        t.setTextSize(size);
        t.setTextColor(color);
        t.setPadding(0,dp(3),0,dp(3));
        if (bold) t.setTypeface(Typeface.DEFAULT, Typeface.BOLD);
        parent.addView(t);
        return t;
    }

    void tint(Button b, int color) {
        b.setBackgroundTintList(android.content.res.ColorStateList.valueOf(color));
    }

    Button button(LinearLayout row, String value, View.OnClickListener action) {
        Button b = new Button(this);
        b.setText(value);
        b.setGravity(Gravity.CENTER);
        b.setTextColor(Color.WHITE);
        b.setTextSize(14);
        b.setPadding(dp(3), 0, dp(3), 0);
        b.setSingleLine();
        b.setAutoSizeTextTypeUniformWithConfiguration(10, 15, 1, android.util.TypedValue.COMPLEX_UNIT_SP);
        tint(b, ACCENT);
        b.setOnClickListener(action);
        row.addView(b, new LinearLayout.LayoutParams(0, dp(52), 1));
        return b;
    }

    private void loaded() {
        loading = false;
        ui.removeCallbacks(refresh);
        refresh.run();
    }

    void explainAccess() {
        new AlertDialog.Builder(this).setTitle("允许 AJA 在游戏内操作")
                .setMessage("AJA 使用无障碍服务核对游戏窗口。虚拟屏模式优先通过 Shizuku 建屏、启动游戏和发送操作，取图异常时会用无障碍复核该屏上的游戏画面。普通模式通过系统共享或已确认的模拟器独立屏取图，由无障碍服务发送操作。画面只在本机处理。\n\n启用服务不会启动任务。回到这里再点「启动清单」。可随时在系统设置中关闭服务。")
                .setNegativeButton("取消", null)
                .setPositiveButton("打开系统设置", (dialog, which) -> {
                    try {
                        startActivity(new Intent(android.provider.Settings.ACTION_ACCESSIBILITY_SETTINGS));
                    } catch (RuntimeException e) {
                        note("请在手机设置中搜索「无障碍」，打开 AJA 服务。");
                    }
                }).show();
    }

    private void chooseOrb() {
        if (!showOrb.isChecked() || android.provider.Settings.canDrawOverlays(this)) {
            CaptureService.setOrbEnabled(this, showOrb.isChecked());
            updateVirtualHint();
            return;
        }
        showOrb.setChecked(CaptureService.orbEnabled(this));
        new AlertDialog.Builder(this).setTitle("显示任务进度悬浮球")
                .setMessage("在系统设置里选择「AJA 启程助手」，允许显示在其他应用上层。只在虚拟屏任务运行并离开 AJA 后显示。轻点展开，拖动贴边，点 × 本次隐藏。不给权限也能正常执行任务。")
                .setNegativeButton("暂不开启", null)
                .setPositiveButton("去设置", (d, which) -> {
                    try {
                        awaitingOrbPermission = true;
                        startActivity(new Intent(android.provider.Settings.ACTION_MANAGE_OVERLAY_PERMISSION,
                                Uri.parse("package:" + getPackageName())));
                    } catch (RuntimeException error) {
                        awaitingOrbPermission = false;
                        note("请在系统设置里允许 AJA 显示悬浮窗，然后回来重新勾选。");
                    }
                }).show();
    }

    private boolean hasShizuku() {
        try {
            return getPackageManager().getLaunchIntentForPackage(SHIZUKU) != null || Shizuku.pingBinder();
        } catch (RuntimeException e) { return false; }
    }

    private SetupPermission setupState() {
        try {
            if (!Shizuku.pingBinder()) return SetupPermission.OFFLINE;
            int version = Shizuku.getVersion();
            if (version < 13) return SetupPermission.OUTDATED;
            boolean allowed = Shizuku.checkSelfPermission() == PackageManager.PERMISSION_GRANTED;
            return SetupPermission.connected(version, allowed,
                    !allowed && Shizuku.shouldShowRequestPermissionRationale());
        } catch (RuntimeException e) { return SetupPermission.OFFLINE; }
    }

    private void checkStartupPermission() {
        if (!foreground || isFinishing() || isDestroyed()) return;
        // The binder may arrive after onResume. Respect an explicit choice of
        // screen sharing, including when the user switches back from Shizuku.
        if (Build.VERSION.SDK_INT >= 30 && !virtualMode.isChecked() && !CaptureService.running
                && !requesting && !getPreferences(MODE_PRIVATE).contains("virtual") && hasShizuku())
            virtualMode.setChecked(true);
        if (setupPending && setupState() == SetupPermission.READY) {
            ui.removeCallbacks(setupTimeout);
            setupPending = false;
        }
        updateVirtualHint();
        requestSetupPermission(false);
    }

    private void requestSetupPermission(boolean manual) {
        if (Build.VERSION.SDK_INT < 30 || !virtualMode.isChecked() || !foreground
                || setupPending || requesting || CaptureService.running || loading) return;
        SetupPermission state = setupState();
        if (manual && state != SetupPermission.NEEDS_GRANT && state != SetupPermission.READY) {
            try {
                Intent intent = getPackageManager().getLaunchIntentForPackage(SHIZUKU);
                if (intent == null) note("请先安装并启动 Shizuku 13 或更高版本。");
                else startActivity(intent);
            } catch (RuntimeException e) { note("请在桌面打开 Shizuku，检查服务和 AJA 授权。"); }
            return;
        }
        android.content.SharedPreferences prefs = getPreferences(MODE_PRIVATE);
        if (!state.canAsk(virtualMode.isChecked(), !isFinishing() && !isDestroyed(),
                prefs.getBoolean(STARTUP_ASKED, false), manual)) return;
        // This code never sets a pending game or forwards setup consent to a queue.
        prefs.edit().putBoolean(STARTUP_ASKED, true).apply();
        setupPending = true;
        ui.postDelayed(setupTimeout, 45000);
        updateVirtualHint();
        try { Shizuku.requestPermission(SETUP_PERMISSION); }
        catch (RuntimeException e) {
            ui.removeCallbacks(setupTimeout);
            setupPending = false;
            prefs.edit().remove(STARTUP_ASKED).apply();
            updateVirtualHint();
            note("未能发起申请，请在 Shizuku 的授权应用中开启 AJA。");
        }
    }

    private void batteryHelp(LinearLayout page) {
        LinearLayout box = card(page, CREAM);
        text(box, "后台耗电管理", 17, INK, true);
        text(box, "使用虚拟屏时，请分别打开 AJA 和 Shizuku 的应用信息，在「电池」或「耗电管理」中选「允许后台运行」或「不受限制」。部分手机还需在系统设置搜索「后台耗电管理」。", 14, INK, false);
        LinearLayout line = new LinearLayout(this);
        box.addView(line);
        tint(button(line, "AJA 应用信息", v -> appDetails(getPackageName())), GREEN);
        tint(button(line, "Shizuku 应用信息", v -> appDetails(SHIZUKU)), GREEN);
        text(box, "允许后台运行可能增加耗电。请保持亮屏，熄屏会结束任务。", 13, MUTED, false);
    }

    private void appDetails(String pkg) {
        try {
            startActivity(new Intent(android.provider.Settings.ACTION_APPLICATION_DETAILS_SETTINGS,
                    Uri.fromParts("package", pkg, null)));
        } catch (RuntimeException e) {
            note("请长按桌面上的应用图标，打开「应用信息」查看电池设置。");
        }
    }

    private void updateVirtualHint() {
        boolean virtual = virtualMode.isChecked() && Build.VERSION.SDK_INT >= 30;
        orbGrant.setVisibility(virtual && showOrb.isChecked() && !android.provider.Settings.canDrawOverlays(this) ? View.VISIBLE : View.GONE);
        showOrb.setVisibility(virtual ? View.VISIBLE : View.GONE);
        SetupPermission state = virtual ? setupState() : SetupPermission.OFFLINE;
        grantShizuku.setVisibility(virtual && state != SetupPermission.READY ? View.VISIBLE : View.GONE);
        grantShizuku.setEnabled(!setupPending);
        grantShizuku.setText(setupPending ? "等待授权…" : state == SetupPermission.NEEDS_GRANT
                ? "申请 Shizuku 授权" : "打开 Shizuku");
        if (Build.VERSION.SDK_INT < 30) virtualHint.setText("虚拟屏需要 Android 11 或更高版本。当前使用屏幕共享。");
        else if (!virtual) virtualHint.setText("屏幕共享需要游戏保持在前台。勾选虚拟屏后可使用 Shizuku 后台运行。");
        else if (state == SetupPermission.READY) virtualHint.setText("Shizuku 已授权 AJA。启动清单后，虚拟屏可在后台运行。");
        else if (state == SetupPermission.OFFLINE) virtualHint.setText("未连接 Shizuku。启动服务后回到 AJA，首次会自动申请授权。");
        else if (state == SetupPermission.OUTDATED) virtualHint.setText("请将 Shizuku 升级到 13 或更高版本。");
        else virtualHint.setText("Shizuku 已运行，尚未授权 AJA。若没有弹窗，请在 Shizuku 的「已授权的应用」里打开 AJA 启程助手。授权不会启动游戏。");
    }

    private void chooseGame(String snapshot, int single) {
        try {
            if (!Shizuku.pingBinder() || Shizuku.getVersion() < 13) {
                note("请先启动 Shizuku 13 或更高版本，再返回 AJA 启动任务。");
                return;
            }
        } catch (RuntimeException unavailable) {
            note("未连接到 Shizuku，请确认服务已启动。");
            return;
        }
        boolean cn = getPackageManager().getLaunchIntentForPackage(VirtualPolicy.CN) != null;
        boolean global = getPackageManager().getLaunchIntentForPackage(VirtualPolicy.GLOBAL) != null;
        if (!cn && !global) {
            note("未找到国服或国际服游戏，请检查安装渠道。");
        } else if (cn && global) {
            new AlertDialog.Builder(this).setTitle("选择要启动的游戏")
                    .setItems(new String[]{"国服", "国际服"}, (d,i) ->
                            confirmVirtual(snapshot, single, i == 0 ? VirtualPolicy.CN : VirtualPolicy.GLOBAL))
                    .setNegativeButton("取消", null).show();
        } else confirmVirtual(snapshot, single, cn ? VirtualPolicy.CN : VirtualPolicy.GLOBAL);
    }

    private void confirmVirtual(String snapshot, int single, String game) {
        String region = VirtualPolicy.CN.equals(game) ? "国服" : "国际服";
        String choice = "请保持亮屏，熄屏会停止任务。";
        new AlertDialog.Builder(this).setTitle("在虚拟屏运行 · " + region)
                .setMessage(choice + "\n\n" + board.summary(single)
                        + "\n\n请先登录并退出主屏游戏。AJA 优先通过 Shizuku 创建有独立焦点的虚拟屏，不支持时尝试兼容模式。无障碍用于核对窗口和复核游戏画面，不共享主屏。"
                        + "任务可能消耗次数或道具。"
                        + "可从通知栏暂停或停止。结束时会释放虚拟屏并请求关闭屏内游戏。")
                .setNegativeButton("取消", null)
                .setPositiveButton("允许本次任务", (d,w) -> {
                    if (requesting || CaptureService.running || ResourceStore.busy.get()) return;
                    pending = snapshot;
                    pendingGame = game;
                    separateDisplay = -1;
                    requesting = true;
                    if (Build.VERSION.SDK_INT >= 33 && checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS)
                            != PackageManager.PERMISSION_GRANTED)
                        requestPermissions(new String[]{Manifest.permission.POST_NOTIFICATIONS}, NOTIFY);
                    else requestProjection();
                }).show();
    }

    void beginTasks(int single) {
        if (CaptureService.running || requesting || loading || ResourceStore.busy.get()) return;
        if (setupPending && virtualMode.isChecked() && !VirtualGame.available()) {
            note("请先完成 Shizuku 授权，若没弹窗可在 Shizuku 的授权应用中开启 AJA。");
            return;
        }
        EditText invalid = board.invalidNumber();
        if (invalid != null) {
            selectTab(1);
            invalid.requestFocus();
            note("请检查标记的任务参数。");
            return;
        }
        selectTab(0);
        String snapshot = board.snapshot(single);
        if (snapshot == null) {
            note("请先选择任务。");
        } else if (!GameAccess.enabled()) {
            explainAccess();
        } else if (virtualMode.isChecked()) {
            chooseGame(snapshot, single);
        } else {
            explainCapture(snapshot, single);
        }
    }

    private void note(String message) {
        status.setText(message);
        Toast.makeText(this, message, Toast.LENGTH_LONG).show();
    }

    private void explainCapture(String snapshot, int single) {
        if (CaptureService.running || requesting || ResourceStore.busy.get()) return;
        final int displayId = GameAccess.externalGame();
        if (displayId == -2) { note("检测到多个游戏窗口，请只保留一个"); return; }
        String operation = board.summary(single) + "\n\nAJA 会根据游戏画面自动点击和滑动。任务可能消耗游戏内次数或道具，请确认清单和设置。授权后请切回游戏。";
        if (displayId > 0) operation = board.summary(single) + "\n\n检测到独立游戏屏 " + displayId
                + "。确认后仅在这次清单运行期间，使用无障碍服务对该屏截图、点击和滑动。游戏可能消耗次数或道具。画面只在本机处理，不存储、不上传。可在 AJA 或通知栏停止。";
        else operation += "\n\n请优先只分享游戏。共享整个屏幕时，其他应用和通知也可能被读取。画面只在本机处理。需允许通知以查看状态和停止。";
        new AlertDialog.Builder(this).setTitle(displayId > 0 ? "使用独立游戏屏？" : "启动这些任务？")
                .setMessage(operation)
                .setNegativeButton("取消", null)
                .setPositiveButton(displayId > 0 ? "允许本次任务" : "授权并启动", (dialog, which) -> {
                    if (requesting || CaptureService.running) return;
                    pending = snapshot;
                    pendingGame = null;
                    separateDisplay = displayId;
                    requesting = true;
                    if (Build.VERSION.SDK_INT >= 33 && checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS)
                            != PackageManager.PERMISSION_GRANTED) {
                        requestPermissions(new String[]{Manifest.permission.POST_NOTIFICATIONS}, NOTIFY);
                    } else requestProjection();
                }).show();
    }

    private void cancelRequest(String reason) {
        ui.removeCallbacks(grantTimeout);
        pending = null;
        pendingGame = null;
        requesting = false;
        ui.removeCallbacks(refresh);
        refresh.run();
        note(reason);
    }

    private void requestProjection() {
        if (!getSystemService(NotificationManager.class).areNotificationsEnabled()) {
            cancelRequest("请先在系统设置中允许 AJA 发送通知。");
            return;
        }
        if (pendingGame != null && pending != null) {
            ui.removeCallbacks(grantTimeout);
            try {
                if (!VirtualGame.available()) {
                    if (setupState() != SetupPermission.NEEDS_GRANT) {
                        cancelRequest("请先启动 Shizuku，并在「已授权的应用」中允许 AJA");
                        return;
                    }
                    getPreferences(MODE_PRIVATE).edit().putBoolean(STARTUP_ASKED, true).apply();
                    ui.postDelayed(grantTimeout, 60000);
                    Shizuku.requestPermission(VIRTUAL_PERMISSION);
                    return;
                }
                CaptureService.startVirtual(this, pending, pendingGame);
            } catch (RuntimeException error) {
                cancelRequest("请检查 Shizuku 授权后再试");
                return;
            }
            requesting = false;
            pending = pendingGame = null;
            updateVirtualHint();
            ui.removeCallbacks(refresh);
            refresh.run();
            return;
        }
        if (separateDisplay > 0 && pending != null) {
            CaptureService.startSeparate(this, pending, separateDisplay);
            separateDisplay = -1;
            requesting = false;
            pending = null;
            ui.removeCallbacks(refresh);
            refresh.run();
            return;
        }
        try {
            startActivityForResult(getSystemService(MediaProjectionManager.class)
                    .createScreenCaptureIntent(), SHARE);
        } catch (RuntimeException error) {
            cancelRequest("系统未能启动屏幕共享，任务未启动。");
        }
    }

    @Override public void onRequestPermissionsResult(int request, String[] permissions, int[] grants) {
        super.onRequestPermissionsResult(request, permissions, grants);
        if (request != NOTIFY || !requesting) return;
        if (grants.length > 0 && grants[0] == PackageManager.PERMISSION_GRANTED) requestProjection();
        else cancelRequest("未授权通知，任务未启动。");
    }

    @Override protected void onActivityResult(int request, int code, Intent data) {
        super.onActivityResult(request, code, data);
        if (request == SAVE_SPONSOR || request == SAVE_AND_WECHAT) {
            if (code == RESULT_OK) {
                Uri uri=data==null ? null : data.getData();
                if (uri!=null && "content".equals(uri.getScheme())) writeSponsor(uri,request==SAVE_AND_WECHAT);
                else note("未获得可用的保存位置。");
            }
            return;
        }
        if (code != RESULT_OK || data == null) {
            if (request == SHARE) cancelRequest("已取消屏幕共享。");
            return;
        }
        if (request == SHARE && requesting) {
            String settings = pending;
            pending = null;
            requesting = false;
            if (CaptureService.running) return;
            if (settings != null) {
                if (!GameAccess.enabled()) {
                    note("游戏操作服务未连接，任务未启动。");
                    return;
                }
                CaptureService.startTasks(this, code, data, settings);
            }
        }
    }

    @Override public Object onRetainNonConfigurationInstance() {
        // Keep consent in memory during a permission prompt, never in saved state or preferences.
        return requesting && pendingGame != null ? Boolean.TRUE : null;
    }

    @Override protected void onSaveInstanceState(Bundle state) {
        state.putBoolean("awaitingOrbPermission", awaitingOrbPermission);
        state.putInt("tab", selected);
        state.putBoolean("requesting", requesting);
        state.putInt("separateDisplay", separateDisplay);
        if (requesting && pendingGame != null) state.putString("pendingGame", pendingGame);
        if (requesting && pending != null) state.putString("pending", pending);
        super.onSaveInstanceState(state);
    }

    @Override protected void onStart() {
        super.onStart();
        board.onOpen(requesting || CaptureService.running);
        CaptureService.dashboardVisible(true);
    }

    @Override protected void onStop() {
        CaptureService.dashboardVisible(false);
        super.onStop();
    }

    @Override protected void onResume() {
        super.onResume();
        foreground = true;
        if (awaitingOrbPermission && android.provider.Settings.canDrawOverlays(this))
            CaptureService.setOrbEnabled(this,true);
        awaitingOrbPermission = false;
        showOrb.setChecked(CaptureService.orbEnabled(this));
        // Shizuku's result can arrive between the old listener being detached
        // and the new Activity registering after a configuration change.
        if (requesting && pendingGame != null && pending != null && !CaptureService.running
                && VirtualGame.available() && getSystemService(NotificationManager.class).areNotificationsEnabled()
                && (Build.VERSION.SDK_INT < 33 || checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS)
                == PackageManager.PERMISSION_GRANTED)) {
            requestProjection();
        }
        checkStartupPermission();
        ui.removeCallbacks(refresh);
        refresh.run();
    }

    @Override protected void onPause() {
        foreground = false;
        leaveDimScreen();
        ui.removeCallbacks(refresh);
        CaptureService.viewVirtual(false);
        preview.setImageDrawable(null);
        super.onPause();
    }

    @Override protected void onDestroy() {
        foreground = false;
        leaveDimScreen();
        Shizuku.removeRequestPermissionResultListener(onVirtualGrant);
        Shizuku.removeBinderReceivedListener(onConnected);
        Shizuku.removeBinderDeadListener(onDisconnected);
        updates.close();
        worker.shutdownNow();
        ui.removeCallbacksAndMessages(null);
        super.onDestroy();
    }
}

package io.github.yangyh02.aja;

import android.app.AlertDialog;
import android.content.*;
import android.net.Uri;
import android.os.SystemClock;
import android.widget.*;
import java.io.*;
import java.util.*;
import java.util.concurrent.*;

/** Network work never holds the game lock. Only commit verified releases while idle. */
final class UpdatePanel {
    private final MainActivity ui;
    private final TextView message, versions;
    private final CheckBox auto;
    private final Button check, apk;
    private final ExecutorService network = Executors.newSingleThreadExecutor();
    private long due;
    private boolean checking;
    private int generation;
    private GithubUpdates.AppRelease available;

    UpdatePanel(MainActivity ui, LinearLayout box, TextView versions) {
        this.ui = ui;
        this.versions = versions;
        SharedPreferences prefs = ui.getSharedPreferences("aja_updates", Context.MODE_PRIVATE);
        auto = new CheckBox(ui);
        auto.setSaveEnabled(false);
        auto.setTextColor(MainActivity.INK);
        auto.setText("空闲时自动更新任务与识别资源");
        auto.setChecked(prefs.getBoolean("auto", true));
        box.addView(auto);
        message = ui.text(box, "从 GitHub 获取签名更新。离线时仍可使用本地版本。", 14, MainActivity.MUTED, false);
        LinearLayout row = new LinearLayout(ui);
        box.addView(row);
        check = ui.button(row, "检查并更新", v -> start(true));
        apk = ui.button(row, "下载新版应用", v -> chooseDownload());
        apk.setVisibility(android.view.View.GONE);
        auto.setOnCheckedChangeListener((button, on) -> {
            prefs.edit().putBoolean("auto", on).apply();
            due = 0;
            generation++;
            if (!on) message.setText("自动更新已关闭，可手动检查。");
            refresh();
        });
    }

    private void chooseDownload() {
        GithubUpdates.AppRelease release = available;
        if (release == null) {
            openPage(GithubUpdates.RELEASES + "/latest");
        } else if (release.mirrorPage == null) {
            openPage(release.githubPage);
        } else {
            new AlertDialog.Builder(ui)
                    .setTitle("下载 AJA " + release.version)
                    .setItems(new String[]{"GitHub 免费下载", "Mirror 酱高速下载（需订阅）"},
                            (dialog, index) -> openPage(index == 0 ? release.githubPage : release.mirrorPage))
                    .setNegativeButton("取消", null).show();
        }
    }

    private void openPage(String page) {
        try { ui.startActivity(new Intent(Intent.ACTION_VIEW, Uri.parse(page))); }
        catch (ActivityNotFoundException e) {
            message.setText("请在浏览器打开 " + page);
            message.setTextIsSelectable(true);
        }
    }

    private void showRelease(int ticket, GithubUpdates.AppRelease release) {
        if (ticket != generation || ui.isDestroyed() || ui.isFinishing()) return;
        available = release;
        apk.setText(release == null ? "查看正式版" : "下载 " + release.version);
        apk.setVisibility(android.view.View.VISIBLE);
    }

    void restored() {
        auto.setChecked(false);
        message.setText("已暂停自动更新。如需接收新版本，请重新勾选。");
    }

    void refresh() {
        boolean idle = ui.updateIdle();
        auto.setEnabled(!ResourceStore.busy.get());
        check.setEnabled(idle && !checking);
        if (idle && !checking && auto.isChecked() && SystemClock.elapsedRealtime() >= due) start(false);
    }

    private void start(boolean manual) {
        if (checking || !ui.updateIdle()) return;
        checking = true;
        check.setEnabled(false);
        int ticket = generation;
        message.setText("正在检查 GitHub…");
        network.execute(() -> {
            List<File> files = new ArrayList<>();
            try {
                ResourceStore store = new ResourceStore(ui.getApplicationContext());
                GithubUpdates plan = store.plan(GithubUpdates.index());
                // A failed component download must not hide a new application release.
                ui.runOnUiThread(() -> showRelease(ticket, plan.apk));
                for (GithubUpdates.Pack pack : plan.packs) {
                    if (Thread.currentThread().isInterrupted()) throw new InterruptedIOException();
                    ui.runOnUiThread(() -> {
                        if (ticket == generation && !ui.isDestroyed()) message.setText("正在下载" + pack.label() + "…");
                    });
                    File file = File.createTempFile("aja-update-", ".tmp", ui.getCacheDir());
                    files.add(file);
                    GithubUpdates.download(pack, file);
                }
                ui.runOnUiThread(() -> ready(ticket, manual, store, plan, files));
            } catch (Exception | LinkageError | OutOfMemoryError e) {
                remove(files);
                ui.runOnUiThread(() -> {
                    showRelease(ticket, available);
                    finish(ticket, "更新检查或下载失败，继续使用当前版本。可手动查看正式版。", 120);
                });
            }
        });
    }

    private void ready(int ticket, boolean manual, ResourceStore store, GithubUpdates plan, List<File> files) {
        if (ticket != generation || ui.isDestroyed() || ui.isFinishing()) {
            remove(files);
            checking = false;
            return;
        }
        String hint = plan.apk == null ? "\n应用已是最新正式版。" : "\n发现新版应用 " + plan.apk.version + "，请手动安装。";
        if (files.isEmpty()) {
            finish(ticket, "任务和识别资源已是最新。" + hint, 900);
            return;
        }
        if (!ui.updateIdle() || !ResourceStore.busy.compareAndSet(false, true)) {
            remove(files);
            finish(ticket, (manual && !auto.isChecked() ? "请在空闲时重新检查。" : "空闲后将重新检查更新。") + hint, 10);
            return;
        }
        refresh();
        message.setText("正在验证签名并运行自检…");
        network.execute(() -> {
            StringBuilder result = new StringBuilder();
            try {
                for (int i = 0; i < files.size(); i++) {
                    GithubUpdates.Pack pack = plan.packs.get(i);
                    store.apply(pack, files.get(i));
                    result.append("已更新").append(pack.label()).append("。");
                }
            } catch (Exception | LinkageError | OutOfMemoryError e) {
                result.append("未通过校验或自检，未完成的组件保留原版。");
            } finally {
                remove(files);
                ResourceStore.busy.set(false);
            }
            ui.runOnUiThread(() -> finish(ticket, result + hint, 900));
        });
    }

    private void finish(int ticket, String status, int seconds) {
        checking = false;
        if (ticket != generation || ui.isDestroyed() || ui.isFinishing()) return;
        due = SystemClock.elapsedRealtime() + seconds * 1000L;
        versions.setText(ResourceStore.describe(ui));
        message.setText(status);
        refresh();
    }

    private static void remove(List<File> files) {
        for (File file : files) file.delete();
    }

    void close() {
        generation++;
        // Do not remove queued commit work that owns the cross-activity busy flag.
        network.shutdown();
    }
}

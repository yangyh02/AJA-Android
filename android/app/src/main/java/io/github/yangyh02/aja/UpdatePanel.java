package io.github.yangyh02.aja;

import android.app.AlertDialog;
import android.content.*;
import android.net.Uri;
import android.view.View;
import android.widget.*;
import java.io.*;
import java.util.*;
import java.util.concurrent.*;

/** Network work never holds the game lock. Only commit verified releases while idle. */
final class UpdatePanel {
    private final MainActivity ui;
    private final TextView message, versions;
    private final Button check, apk, install;
    private GithubUpdates offered;
    private final ExecutorService network = Executors.newSingleThreadExecutor();
    private boolean checking;
    private int generation;
    private GithubUpdates.AppRelease available;

    UpdatePanel(MainActivity ui, LinearLayout box, TextView versions) {
        this.ui = ui;
        this.versions = versions;
        message = ui.text(box, "点「检查更新」查看可用版本，确认后再下载。", 14, MainActivity.MUTED, false);
        LinearLayout row = new LinearLayout(ui);
        box.addView(row);
        check = ui.button(row, "检查更新", v -> checkVersions());
        apk = ui.button(row, "下载新版应用", v -> chooseDownload());
        apk.setVisibility(View.GONE);
        LinearLayout components = new LinearLayout(ui);
        box.addView(components);
        install = ui.button(components, "下载并安装所列组件", v -> installPacks());
        install.setVisibility(View.GONE);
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
        apk.setVisibility(View.VISIBLE);
    }

    void refresh() {
        boolean idle = ui.updateIdle() && !checking;
        check.setEnabled(idle);
        install.setEnabled(idle && offered != null);
    }

    private String appHint(GithubUpdates plan) {
        return plan.apk == null ? "\n应用已是最新正式版。" : "\n发现新版应用 " + plan.apk.version + "，请手动安装。";
    }

    private void checkVersions() {
        if (checking || !ui.updateIdle()) return;
        checking = true;
        offered = null;
        install.setVisibility(View.GONE);
        apk.setVisibility(View.GONE);
        refresh();
        int ticket = ++generation;
        message.setText("正在检查 GitHub…");
        network.execute(() -> {
            try {
                ResourceStore store = new ResourceStore(ui.getApplicationContext());
                GithubUpdates plan = store.plan(GithubUpdates.index());
                ui.runOnUiThread(() -> {
                    if (ticket != generation || ui.isDestroyed() || ui.isFinishing()) return;
                    showRelease(ticket, plan.apk);
                    StringBuilder text = new StringBuilder();
                    if (plan.packs.isEmpty()) text.append("任务和识别资源已是最新。");
                    else {
                        offered = plan;
                        long bytes = 0;
                        for (GithubUpdates.Pack pack : plan.packs) {
                            text.append(pack.label()).append('\n');
                            bytes += pack.size;
                        }
                        text.append(String.format(Locale.CHINA, "下载大小约 %.2f MB", bytes / 1048576.0));
                        install.setVisibility(View.VISIBLE);
                    }
                    finish(ticket, text + appHint(plan));
                });
            } catch (Exception | LinkageError | OutOfMemoryError e) {
                ui.runOnUiThread(() -> {
                    showRelease(ticket, null);
                    finish(ticket, "检查失败，仍可使用当前版本或手动查看正式版。");
                });
            }
        });
    }

    private void installPacks() {
        if (checking || !ui.updateIdle() || offered == null) return;
        GithubUpdates plan = offered;
        offered = null;
        install.setVisibility(View.GONE);
        checking = true;
        refresh();
        int ticket = ++generation;
        network.execute(() -> {
            List<File> files = new ArrayList<>();
            try {
                ResourceStore store = new ResourceStore(ui.getApplicationContext());
                for (GithubUpdates.Pack pack : plan.packs) {
                    if (Thread.currentThread().isInterrupted()) throw new InterruptedIOException();
                    ui.runOnUiThread(() -> {
                        if (ticket == generation && !ui.isDestroyed()) message.setText("正在下载" + pack.label() + "…");
                    });
                    File file = File.createTempFile("aja-update-", ".tmp", ui.getCacheDir());
                    files.add(file);
                    GithubUpdates.download(pack, file);
                }
                ui.runOnUiThread(() -> ready(ticket, store, plan, files));
            } catch (Exception | LinkageError | OutOfMemoryError e) {
                remove(files);
                ui.runOnUiThread(() -> finish(ticket, "下载失败，保留当前版本。请重新检查更新。"));
            }
        });
    }

    private void ready(int ticket, ResourceStore store, GithubUpdates plan, List<File> files) {
        if (ticket != generation || ui.isDestroyed() || ui.isFinishing()) {
            remove(files);
            checking = false;
            return;
        }
        String hint = appHint(plan);
        if (!ui.updateIdle() || !ResourceStore.busy.compareAndSet(false, true)) {
            remove(files);
            finish(ticket, "任务或自检正在运行，请在空闲时重新检查。" + hint);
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
            ui.runOnUiThread(() -> finish(ticket, result + hint));
        });
    }

    private void finish(int ticket, String status) {
        if (ticket != generation || ui.isDestroyed() || ui.isFinishing()) return;
        checking = false;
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

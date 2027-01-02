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
    // The share opens in the user's browser or Quark. Never use it as a trusted APK feed.
    private static final String QUARK_CODE = "idYj";
    private static final String QUARK_FOLDER = "https://pan.quark.cn/s/3e3d301ded61?pwd=" + QUARK_CODE;
    private final MainActivity ui;
    private final TextView message, versions, manualHint;
    private final Button check, apk, install;
    private final ExecutorService network = Executors.newSingleThreadExecutor();
    private boolean checking;
    private volatile boolean closed;
    private GithubUpdates.AppRelease available;
    private File installer;
    private Runnable pending;
    private List<File> staged;

    UpdatePanel(MainActivity ui, LinearLayout box, TextView versions) {
        this.ui = ui;
        this.versions = versions;
        message = ui.text(box, "点「检查更新」从 GitHub 检查并下载新版。任务和资源在空闲时生效，应用安装需你确认。", 14, MainActivity.MUTED, false);
        LinearLayout row = new LinearLayout(ui);
        box.addView(row);
        check = ui.button(row, "检查更新", v -> checkVersions());
        apk = ui.button(row, "下载新版应用", v -> chooseDownload());
        apk.setVisibility(View.GONE);
        LinearLayout components = new LinearLayout(ui);
        box.addView(components);
        install = ui.button(components, "安装新版", v -> installApk());
        install.setVisibility(View.GONE);

        manualHint = ui.text(box, quarkHint(null), 14, MainActivity.MUTED, false);
        LinearLayout fallback = new LinearLayout(ui);
        box.addView(fallback);
        ui.button(fallback, "打开夸克网盘", v -> openPage(QUARK_FOLDER));
        ui.button(fallback, "复制分享链接", v -> ui.copyText("夸克分享链接", QUARK_FOLDER));
    }

    private static String quarkHint(GithubUpdates.AppRelease release) {
        String file = release == null ? "版本号更高的正式版 APK" : "AJA-" + release.version + ".apk";
        return "夸克备用下载 · 提取码 " + QUARK_CODE + "\n在「启程助手」中手动选择" + file
                + "。网盘可能稍后更新。";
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
        catch (ActivityNotFoundException | SecurityException e) {
            if (QUARK_FOLDER.equals(page)) {
                manualHint.setText("无法打开夸克网盘，请复制分享链接到浏览器。提取码 " + QUARK_CODE);
                return;
            }
            message.setText("请在浏览器打开 " + page);
            message.setTextIsSelectable(true);
        }
    }

    private void installApk() {
        if (checking || !ui.updateIdle() || installer == null) return;
        if (!installer.isFile()) {
            install.setVisibility(View.GONE);
            message.setText("下载缓存已清理，请重新检查更新。");
            return;
        }
        try { ui.startActivity(ApkProvider.install(installer)); }
        catch (ActivityNotFoundException | SecurityException e) {
            message.setText("无法打开系统安装器。请允许 AJA 安装应用，或点「手动下载」使用浏览器。");
        }
    }

    private void showRelease(GithubUpdates.AppRelease release) {
        available = release;
        manualHint.setText(quarkHint(release));
        apk.setText(release == null ? "查看正式版" : "手动下载");
        apk.setVisibility(View.VISIBLE);
    }

    void refresh() {
        boolean idle = ui.updateIdle();
        check.setEnabled(idle && !checking);
        install.setEnabled(idle && !checking && installer != null);
        // Only a user-initiated download can stage local files. A refresh
        // never queries an index, starts a download, or opens the installer.
        if (idle && pending != null && ResourceStore.busy.compareAndSet(false, true)) {
            Runnable apply = pending;
            pending = null;
            staged = null;
            message.setText("正在验证任务和资源签名并运行自检…");
            network.execute(apply);
        }
    }

    private void checkVersions() {
        if (closed || checking || !ui.updateIdle()) return;
        checking = true;
        manualHint.setText(quarkHint(null));
        installer = null;
        install.setVisibility(View.GONE);
        apk.setVisibility(View.GONE);
        refresh();
        message.setText("正在检查 GitHub…");
        network.execute(() -> {
            ResourceStore store;
            GithubUpdates plan;
            try {
                store = new ResourceStore(ui.getApplicationContext());
                plan = store.plan(GithubUpdates.index());
            } catch (Exception | LinkageError | OutOfMemoryError e) {
                ui.runOnUiThread(() -> {
                    if (closed) return;
                    showRelease(null);
                    finish("暂时无法连接 GitHub，可使用下方夸克网盘手动查看版本。");
                });
                return;
            }
            if (closed) return;
            ui.runOnUiThread(() -> { if (!closed) showRelease(plan.apk); });
            String hint = "\n" + downloadApp(plan.apk);
            if (plan.packs.isEmpty()) {
                ui.runOnUiThread(() -> finish("任务和识别资源已是最新。" + hint));
                return;
            }
            List<File> files = new ArrayList<>();
            try {
                for (GithubUpdates.Pack pack : plan.packs) {
                    if (closed) throw new InterruptedIOException();
                    progress("正在下载" + pack.label() + "…");
                    File file = File.createTempFile("aja-update-", ".tmp", ui.getCacheDir());
                    files.add(file);
                    GithubUpdates.download(pack, file);
                }
                ui.runOnUiThread(() -> ready(store, plan, files, hint));
            } catch (Exception | LinkageError | OutOfMemoryError e) {
                remove(files);
                ui.runOnUiThread(() -> finish("组件下载失败，保留原版。请重新检查更新。" + hint));
            }
        });
    }

    private void progress(String text) {
        ui.runOnUiThread(() -> { if (!closed) message.setText(text); });
    }

    private String downloadApp(GithubUpdates.AppRelease release) {
        if (release == null) return "应用已是最新正式版。";
        String name = "AJA " + release.version;
        if (release.installer == null) return name + " 缺少有效校验信息，请手动下载。";
        try {
            progress("正在获取 " + name + "…");
            File file = ApkProvider.prepare(ui.getApplicationContext(), release.installer,
                    n -> progress(n == 100 ? "正在核对安装包签名…" : "正在下载 " + name + "  " + n + "%"));
            ui.runOnUiThread(() -> {
                if (closed) return;
                installer = file;
                install.setText("安装 " + name);
                install.setVisibility(View.VISIBLE);
            });
            return name + " 已下载并通过校验，请点安装按钮确认。";
        } catch (Exception | LinkageError | OutOfMemoryError e) {
            return name + " 下载或校验失败，可重试或从夸克网盘手动下载。";
        }
    }

    private void ready(ResourceStore store, GithubUpdates plan, List<File> files, String hint) {
        if (closed || ui.isDestroyed() || ui.isFinishing()) {
            remove(files);
            return;
        }
        staged = files;
        pending = () -> {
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
            ui.runOnUiThread(() -> finish(result + hint));
        };
        message.setText("组件已下载，回到 AJA 且空闲时自动应用。" + hint);
        refresh();
    }

    private void finish(String status) {
        if (closed || ui.isDestroyed() || ui.isFinishing()) return;
        checking = false;
        versions.setText(ResourceStore.describe(ui));
        message.setText(status);
        refresh();
    }

    private static void remove(List<File> files) {
        for (File file : files) file.delete();
    }

    void close() {
        closed = true;
        if (staged != null) remove(staged);
        pending = null;
        staged = null;
        // Do not remove queued commit work that owns the cross-activity busy flag.
        network.shutdown();
    }
}

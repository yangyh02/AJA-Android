package io.github.yangyh02.aja;

import android.content.Context;
import android.content.pm.PackageManager;
import android.content.pm.Signature;
import android.net.Uri;
import android.os.Build;

import java.io.*;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.StandardCopyOption;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicBoolean;
import static io.github.yangyh02.aja.GithubUpdates.older;

/** Private, transactional resource selection. A task always sees a complete generation. */
final class ResourceStore {
    static final AtomicBoolean busy = new AtomicBoolean();
    private final Context app;
    private final File dir, active;
    private final String bundled;
    private final File tasks;
    private final String taskBase;
    private static final String KEY = "(?:full|scenes)_(" + ResourcePack.VERSION + ")_[0-9a-f-]{36}\\.zip";

    ResourceStore(Context app) throws IOException {
        this.app = app;
        dir = new File(app.getFilesDir(), "aja-data");
        active = new File(dir, "current");
        tasks = new File(dir, "tasks.ajatask");
        try (InputStream input = app.getAssets().open("version.txt")) {
            bundled = new ResourcePack(read(input)).version;
        }
        try (InputStream input = app.getAssets().open("task-version.txt")) {
            taskBase = read(input).trim();
            ResourcePack.require(taskBase.matches(ResourcePack.VERSION), "内置任务版本异常");
        }
    }

    private static String read(InputStream input) throws IOException {
        ByteArrayOutputStream bytes = new ByteArrayOutputStream();
        ResourcePack.copy(input, bytes, 512, new byte[512]);
        return new String(bytes.toByteArray(), StandardCharsets.UTF_8);
    }

    private String[] current() throws IOException {
        if (!active.isFile()) return new String[]{"-", "-"};
        String[] keys;
        try (FileInputStream input = new FileInputStream(active)) { keys = read(input).split("\\n"); }
        ResourcePack.require(keys.length == 2, "资源配置异常，请恢复内置");
        for (int i = 0; i < keys.length; i++) {
            if (keys[i].equals("-")) continue;
            ResourcePack.require(keys[i].startsWith(i == 0 ? "full_" : "scenes_")
                    && keys[i].matches(KEY) && new File(dir, keys[i]).isFile(), "外部资源缺失，请恢复内置");
        }
        return keys;
    }

    private String version(String key) {
        return "-".equals(key) ? bundled : key.split("_")[1];
    }

    static String describe(Context app) {
        try {
            ResourceStore store = new ResourceStore(app);
            String[] keys = store.current();
            String scenes = store.version(keys[1].equals("-") ? keys[0] : keys[1]);
            String policy = app.getSharedPreferences("aja_tasks", 0).getString("version", store.taskBase);
            String label = store.tasks.isFile() && !older(policy, store.taskBase) ? "任务包 " + policy : "内置任务 " + store.taskBase;
            return label + "\n场景模板 " + scenes + "　·　模型 " + store.version(keys[0]);
        } catch (IOException | RuntimeException bad) {
            return "无法读取当前版本，请恢复内置资源";
        }
    }

    GithubUpdates plan(String index) throws Exception {
        String[] keys = current();
        String full = version(keys[0]), scenes = "-".equals(keys[1]) ? full : version(keys[1]);
        String task = tasks.isFile() ? TaskPack.verify(tasks, ownCertificate()).version : taskBase;
        String apk = app.getPackageManager().getPackageInfo(app.getPackageName(), 0).versionName.split("-")[0];
        return GithubUpdates.parse(index, apk, older(task, taskBase) ? taskBase : task, scenes, full);
    }

    private interface Source { InputStream open() throws IOException; }

    private Source local(Uri uri) throws IOException {
        if (uri == null) return null;
        ResourcePack.require("content".equals(uri.getScheme()), "请使用系统文件选择器");
        return () -> app.getContentResolver().openInputStream(uri);
    }

    void apply(GithubUpdates.Pack pack, File file) throws Exception {
        Source input = () -> new FileInputStream(file);
        if ("tasks".equals(pack.kind)) changeTasks(input, pack);
        else change(input, pack);
    }

    @SuppressWarnings("deprecation")
    private byte[] ownCertificate() throws Exception {
        PackageManager pm = app.getPackageManager();
        Signature[] certs = Build.VERSION.SDK_INT >= 28
                ? pm.getPackageInfo(app.getPackageName(), PackageManager.GET_SIGNING_CERTIFICATES)
                    .signingInfo.getApkContentsSigners()
                : pm.getPackageInfo(app.getPackageName(), PackageManager.GET_SIGNATURES).signatures;
        ResourcePack.require(certs != null && certs.length == 1, "无法识别本机签名");
        return certs[0].toByteArray();
    }

    static byte[] activeTasks(Context context) {
        try {
            ResourceStore s = new ResourceStore(context);
            if (!s.tasks.isFile()) return null;
            TaskPack pack = TaskPack.verify(s.tasks, s.ownCertificate());
            return older(pack.version, s.taskBase) ? null : pack.modules;
        } catch (Exception e) {
            throw new IllegalStateException("任务包无法验证，请恢复内置任务", e);
        }
    }

    void changeTasks(Uri uri) throws Exception {
        changeTasks(local(uri), null);
    }

    private void changeTasks(Source source, GithubUpdates.Pack expected) throws Exception {
        synchronized (TaskEngine.pythonLock) {
            ResourcePack.require(!CaptureService.running, "请先停止任务或画面识别");
            ResourcePack.require(dir.isDirectory() || dir.mkdirs(), "无法创建任务目录");
            File pending = new File(dir, "tasks.tmp");
            try {
                TaskPack next = null;
                if (source != null) {
                    try (InputStream input = source.open();
                         FileOutputStream out = new FileOutputStream(pending)) {
                        ResourcePack.require(input != null, "无法读取任务包");
                        ResourcePack.copy(input, out, TaskPack.MAX, new byte[16384]);
                        out.getFD().sync();
                    }
                    byte[] cert = ownCertificate();
                    next = TaskPack.verify(pending, cert);
                    ResourcePack.require(expected == null || expected.version.equals(next.version), "任务版本与发布信息不符");
                    ResourcePack.require(!older(next.version, taskBase) &&
                            (!tasks.exists() || !older(next.version, TaskPack.verify(tasks, cert).version)),
                            "任务版本过旧");
                }
                try {
                    TaskEngine.checkTasks(app, next == null ? null : next.modules);
                } finally {
                    NativeOrt.release();
                }
                ResourcePack.require(!CaptureService.running && !Thread.currentThread().isInterrupted(), "请先停止任务");
                if (next == null) Files.deleteIfExists(tasks.toPath());
                else Files.move(pending.toPath(), tasks.toPath(), StandardCopyOption.ATOMIC_MOVE,
                        StandardCopyOption.REPLACE_EXISTING);
                app.getSharedPreferences("aja_tasks", 0).edit()
                        .putString("version", next == null ? taskBase : next.version).apply();
            } finally { pending.delete(); }
        }
    }

    private String install(Source source, String[] keys, GithubUpdates.Pack expected) throws Exception {
        File raw = new File(dir, "incoming.tmp"), normalized = new File(dir, "verified.tmp");
        try {
            try (InputStream in = source.open();
                 OutputStream output = new FileOutputStream(raw)) {
                ResourcePack.require(in != null, "无法读取所选文件");
                ResourcePack.copy(in, output, ResourcePack.MAX_BYTES, new byte[32768]);
            }
            ResourcePack data = ResourcePack.verify(raw, normalized, ownCertificate());
            ResourcePack.require(expected == null || (expected.kind.equals(data.kind) &&
                    expected.version.equals(data.version)), "资源与发布信息不符");
            boolean full = "full".equals(data.kind);
            String base = full || keys[1].equals("-") ? keys[0] : keys[1];
            ResourcePack.require(!older(data.version, version(base)) && !older(data.version, bundled),
                    "资源版本低于当前版本");
            String key = data.kind + "_" + data.version + "_" + UUID.randomUUID() + ".zip";
            if (full && !older(data.version, version(keys[1]))) keys[1] = "-";
            keys[full ? 0 : 1] = key;
            Files.move(normalized.toPath(), new File(dir, key).toPath(), StandardCopyOption.ATOMIC_MOVE);
            return key;
        } finally {
            raw.delete();
            normalized.delete();
        }
    }

    void change(Uri uri) throws Exception {
        change(local(uri), null);
    }

    private void change(Source source, GithubUpdates.Pack expected) throws Exception {
        synchronized (TaskEngine.pythonLock) {
            ResourcePack.require(!CaptureService.running, "请先停止当前任务或画面识别");
            ResourcePack.require(dir.isDirectory() || dir.mkdirs(), "无法创建资源目录");
            String[] keys = source == null ? new String[]{"-", "-"} : current();
            String added = source == null ? null : install(source, keys, expected);
            String next = keys[0] + "\n" + keys[1];
            File temp = new File(dir, "current.tmp");
            try {
                // The existing selector is untouched until the complete prospective
                // generation has passed the real model, OCR and navigation checks.
                try {
                    TaskEngine.load(app, next).callAttr("selftest");
                } finally {
                    NativeOrt.release();
                }
                ResourcePack.require(!CaptureService.running && !Thread.currentThread().isInterrupted(),
                        "任务正在运行或更新已取消");
                try (FileOutputStream out = new FileOutputStream(temp)) {
                    out.write(next.getBytes(StandardCharsets.UTF_8));
                    out.getFD().sync();
                }
                Files.move(temp.toPath(), active.toPath(), StandardCopyOption.ATOMIC_MOVE,
                        StandardCopyOption.REPLACE_EXISTING);
                added = null;
            } finally {
                temp.delete();
                if (added != null) new File(dir, added).delete();
            }
            File[] files = dir.listFiles();
            if (files != null) for (File file : files) {
                String name = file.getName();
                if (file.isFile() && name.matches(KEY) && !name.equals(keys[0]) && !name.equals(keys[1]))
                    file.delete();
            }
        }
    }
}

package io.github.yangyh02.aja;

import android.content.*;
import android.content.pm.PackageInfo;
import android.content.pm.PackageManager;
import android.content.pm.Signature;
import android.database.Cursor;
import android.database.MatrixCursor;
import android.net.Uri;
import android.os.Build;
import android.os.ParcelFileDescriptor;
import android.provider.OpenableColumns;
import java.io.*;
import java.nio.file.Files;
import java.nio.file.StandardCopyOption;
import java.util.regex.Pattern;

/** Private cache. Only the system installer receives a temporary read grant on a verified APK. */
public final class ApkProvider extends ContentProvider {
    private static final String AUTHORITY = "io.github.yangyh02.aja.updates";
    private static final String TYPE = "application/vnd.android.package-archive";
    private static final Pattern NAME = Pattern.compile("AJA-[0-9]{1,6}\\.[0-9]{1,6}\\.[0-9]{1,6}\\.apk");

    private static File directory(Context app) {
        return new File(app.getCacheDir(), "aja-installer");
    }

    private static Uri uri(String filename) {
        return new Uri.Builder().scheme("content").authority(AUTHORITY).appendPath(filename).build();
    }

    @SuppressWarnings("deprecation")
    private static Signature signer(PackageInfo info) throws IOException {
        Signature[] keys = Build.VERSION.SDK_INT >= 28
                ? (info.signingInfo == null ? null : info.signingInfo.getApkContentsSigners())
                : info.signatures;
        ResourcePack.require(keys != null && keys.length == 1 && keys[0] != null, "无法识别应用签名");
        return keys[0];
    }

    @SuppressWarnings("deprecation")
    private static void verify(Context app, File file, String version) throws Exception {
        PackageManager pm = app.getPackageManager();
        int flags = Build.VERSION.SDK_INT >= 28 ? PackageManager.GET_SIGNING_CERTIFICATES : PackageManager.GET_SIGNATURES;
        PackageInfo current = pm.getPackageInfo(app.getPackageName(), flags);
        PackageInfo next = pm.getPackageArchiveInfo(file.getAbsolutePath(), flags);
        ResourcePack.require(next != null && app.getPackageName().equals(next.packageName)
                && version.equals(next.versionName) && signer(current).equals(signer(next)), "安装包版本或签名不符");
        ResourcePack.require(Build.VERSION.SDK_INT >= 28
                ? next.getLongVersionCode() > current.getLongVersionCode()
                : next.versionCode > current.versionCode, "仅允许安装更高版本");
    }

    // Serialize cache writes across Activity recreation. No game lock is held.
    static synchronized File prepare(Context app, GithubUpdates.Pack apk, GithubUpdates.Progress progress)
            throws Exception {
        File dir = directory(app);
        ResourcePack.require(dir.isDirectory() || dir.mkdirs(), "无法创建下载目录");
        File ready = new File(dir, "AJA-" + apk.version + ".apk");
        File part = new File(dir, "pending.apk");
        if (GithubUpdates.matches(apk, ready)) {
            verify(app, ready, apk.version);
            return ready;
        }
        try {
            GithubUpdates.download(apk, part, progress);
            verify(app, part, apk.version);
            Files.move(part.toPath(), ready.toPath(), StandardCopyOption.ATOMIC_MOVE,
                    StandardCopyOption.REPLACE_EXISTING);
        } finally {
            part.delete();
        }
        File[] old = dir.listFiles();
        if (old != null) for (File file : old) {
            if (!ready.equals(file) && NAME.matcher(file.getName()).matches()) file.delete();
        }
        return ready;
    }

    static Intent install(File file) {
        return new Intent(Intent.ACTION_VIEW).setDataAndType(uri(file.getName()), TYPE)
                .addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION);
    }

    private File lookup(Uri requested) {
        String name = requested.getLastPathSegment();
        if (name == null || !NAME.matcher(name).matches() || !requested.equals(uri(name))) return null;
        File file = new File(directory(getContext()), name);
        return file.isFile() ? file : null;
    }

    @Override public boolean onCreate() { return true; }
    @Override public String getType(Uri uri) { return lookup(uri) == null ? null : TYPE; }
    @Override public ParcelFileDescriptor openFile(Uri uri, String mode) throws FileNotFoundException {
        File file = lookup(uri);
        if (file == null || !"r".equals(mode)) throw new FileNotFoundException();
        return ParcelFileDescriptor.open(file, ParcelFileDescriptor.MODE_READ_ONLY);
    }
    @Override public Cursor query(Uri uri, String[] cols, String selection, String[] args, String order) {
        File file = lookup(uri);
        if (file == null) return null;
        if (cols == null) cols = new String[]{OpenableColumns.DISPLAY_NAME, OpenableColumns.SIZE};
        MatrixCursor cursor = new MatrixCursor(cols, 1);
        MatrixCursor.RowBuilder row = cursor.newRow();
        for (String col : cols) {
            if (OpenableColumns.DISPLAY_NAME.equals(col)) row.add(file.getName());
            else if (OpenableColumns.SIZE.equals(col)) row.add(file.length());
            else row.add(null);
        }
        return cursor;
    }
    @Override public Uri insert(Uri u, ContentValues v) { throw new UnsupportedOperationException(); }
    @Override public int delete(Uri u, String s, String[] a) { throw new UnsupportedOperationException(); }
    @Override public int update(Uri u, ContentValues v, String s, String[] a) { throw new UnsupportedOperationException(); }
}

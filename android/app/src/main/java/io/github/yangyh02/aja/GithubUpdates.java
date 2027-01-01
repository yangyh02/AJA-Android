package io.github.yangyh02.aja;

import org.json.JSONArray;
import org.json.JSONObject;
import java.io.*;
import java.net.*;
import java.nio.charset.StandardCharsets;
import java.security.*;
import java.util.*;
import java.util.regex.*;

/** Only public release assets. Never execute a branch checkout or accept an arbitrary download URL. */
final class GithubUpdates {
    static final String REPO = "yangyh02/AJA-Android";
    static final String RELEASES = "https://github.com/" + REPO + "/releases";
    static final String INDEX = "https://api.github.com/repos/" + REPO + "/releases?per_page=100";
    private static final Pattern NAME = Pattern.compile("AJA-(tasks|scenes|full)-(" +
            ResourcePack.VERSION + ")\\.(ajatask|ajares)");
    private static final Pattern APK = Pattern.compile("AJA-([0-9]{1,6}\\.[0-9]{1,6}\\.[0-9]{1,6})\\.apk");

    /** A stable release may advertise the official project page after MirrorChyan syncs it.
     * Extract only the resource ID. Never open a URL supplied verbatim by release notes. */
    static final class AppRelease {
        private static final Pattern MIRROR = Pattern.compile(
                "(?m)^\\[Mirror 酱高速下载\\]\\(https://mirrorchyan\\.com/zh/projects\\?rid="
                + "([A-Za-z0-9][A-Za-z0-9._-]{0,99})(?:&source=[A-Za-z0-9_-]{1,64})?\\)[ \\t]*$");
        final String version, githubPage, mirrorPage;

        AppRelease(String version, String notes) {
            this.version = version;
            githubPage = RELEASES + "/tag/v" + version;
            Matcher match = MIRROR.matcher(notes);
            mirrorPage = match.find() ? "https://mirrorchyan.com/zh/projects?rid="
                    + match.group(1) + "&source=aja_android_update" : null;
        }
    }

    static final class Pack {
        final String kind, version, url, digest;
        final long size;
        Pack(String kind, String version, String url, String digest, long size) {
            this.kind = kind; this.version = version; this.url = url; this.digest = digest; this.size = size;
        }
        String label() { return ("tasks".equals(kind) ? "任务" : "full".equals(kind) ? "模型和场景" : "场景") + " " + version; }
    }

    final List<Pack> packs = new ArrayList<>();
    AppRelease apk;
    static boolean older(String before, String after) {
        String[] a = before.split("\\."), b = after.split("\\.");
        for (int i = 0; i < Math.max(a.length, b.length); i++) {
            long x = i < a.length ? Long.parseLong(a[i]) : 0, y = i < b.length ? Long.parseLong(b[i]) : 0;
            if (x != y) return x < y;
        }
        return false;
    }

    static GithubUpdates parse(String text, String app, String tasks, String scenes, String full) throws Exception {
        JSONArray releases = new JSONArray(text);
        GithubUpdates plan = new GithubUpdates();
        Map<String,Pack> newest = new HashMap<>();
        for (int i = 0; i < releases.length(); i++) {
            JSONObject release = releases.getJSONObject(i);
            if (release.optBoolean("draft", true)) continue;
            String tag = release.getString("tag_name");
            boolean channel = tag.equals("packs-v1");
            // packs-v1 deliberately uses a prerelease. APKs always follow stable tags.
            if (!channel && release.optBoolean("prerelease", true)) continue;
            JSONArray assets = release.getJSONArray("assets");
            for (int k = 0; k < assets.length(); k++) {
                JSONObject asset = assets.getJSONObject(k);
                if (!"uploaded".equals(asset.optString("state"))) continue;
                String name = asset.getString("name");
                if (!channel) {
                    Matcher m = APK.matcher(name);
                    if (m.matches() && tag.equals("v" + m.group(1)) && asset.optLong("size") > 0
                            && older(plan.apk == null ? app : plan.apk.version, m.group(1))) {
                        plan.apk = new AppRelease(m.group(1), release.optString("body", ""));
                    }
                    continue;
                }
                Matcher m = NAME.matcher(name);
                if (!m.matches()) continue;
                String kind = m.group(1), version = m.group(2);
                boolean task = kind.equals("tasks");
                if (task != m.group(3).equals("ajatask")) continue;
                String current = task ? tasks : kind.equals("full") ? full : scenes;
                if (!older(current, version)) continue;
                Pack previous = newest.get(kind);
                if (previous != null && !older(previous.version, version)) continue;
                long size = asset.getLong("size");
                String digest = asset.optString("digest", "");
                ResourcePack.require(size > 0 && size <= (task ? TaskPack.MAX : ResourcePack.MAX_BYTES)
                        && digest.matches("sha256:[0-9a-f]{64}"), "更新文件信息不完整");
                newest.put(kind, new Pack(kind, version, RELEASES + "/download/packs-v1/" + name, digest, size));
            }
        }
        Pack base = newest.get("full"), overlay = newest.get("scenes");
        if (base != null) plan.packs.add(base);
        if (overlay != null && (base == null || older(base.version, overlay.version))) plan.packs.add(overlay);
        if (newest.containsKey("tasks")) plan.packs.add(newest.get("tasks"));
        return plan;
    }

    static boolean trusted(URL url) {
        String host = url.getHost();
        return "https".equals(url.getProtocol()) && url.getUserInfo() == null &&
                (url.getPort() == -1 || url.getPort() == 443) &&
                (host.equals("github.com") || host.equals("api.github.com")
                 || host.equals("release-assets.githubusercontent.com") || host.equals("objects.githubusercontent.com"));
    }

    private static void fetch(String address, OutputStream to, long limit) throws IOException {
        URL url = new URL(address);
        for (int i = 0; i < 5; i++) {
            ResourcePack.require(trusted(url), "更新地址异常");
            HttpURLConnection c = (HttpURLConnection)url.openConnection();
            try {
                c.setInstanceFollowRedirects(false);
                c.setUseCaches(false);
                c.setConnectTimeout(6500);
                c.setReadTimeout(14000);
                c.setRequestProperty("User-Agent", "AJA-Android");
                c.setRequestProperty("Accept-Encoding", "identity");
                int code = c.getResponseCode();
                if (code == 301 || code == 302 || code == 303 || code == 307 || code == 308) {
                    String location = c.getHeaderField("Location");
                    ResourcePack.require(location != null, "下载地址不可用");
                    url = new URL(url, location);
                    continue;
                }
                ResourcePack.require(code == 200, "GitHub 响应 " + code + "，请稍后再试");
                try (InputStream in = new BufferedInputStream(c.getInputStream())) {
                    ResourcePack.copy(in, to, limit, new byte[32768]);
                }
                return;
            } finally { c.disconnect(); }
        }
        throw new IOException("下载重定向过多");
    }

    static String index() throws IOException {
        ByteArrayOutputStream data = new ByteArrayOutputStream();
        fetch(INDEX, data, 2L << 20);
        return data.toString(StandardCharsets.UTF_8.name());
    }

    static void download(Pack pack, File dest) throws Exception {
        MessageDigest sha = MessageDigest.getInstance("SHA-256");
        try (OutputStream out = new DigestOutputStream(new FileOutputStream(dest), sha)) {
            fetch(pack.url, out, pack.size);
        }
        StringBuilder hex = new StringBuilder("sha256:");
        for (byte b : sha.digest()) hex.append(String.format(Locale.ROOT, "%02x", b & 255));
        ResourcePack.require(dest.length() == pack.size && pack.digest.contentEquals(hex), "下载不完整或摘要不符");
    }
}

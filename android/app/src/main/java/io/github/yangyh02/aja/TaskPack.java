package io.github.yangyh02.aja;

import java.io.*;
import java.nio.charset.StandardCharsets;
import java.security.cert.Certificate;
import java.util.*;
import java.util.jar.*;
import java.util.zip.*;

/** Task code is publisher software, never accepted from the visual data importer. */
final class TaskPack {
    static final int MAX = 2 << 20;
    private static final Set<String> FILES = new HashSet<>(Arrays.asList(
            "version.txt", "navigation.json", "scene_outcomes.json", "navigation.py",
            "merlin/tasks/arena.py", "merlin/tasks/daily.py", "merlin/tasks/guild.py",
            "merlin/tasks/push.py", "merlin/tasks/roster_scan.py", "merlin/tasks/routine.py"));
    final String version;
    final byte[] modules;

    private TaskPack(String version, byte[] modules) {
        this.version = version;
        this.modules = modules;
    }

    static TaskPack verify(File source, byte[] certificate) throws IOException {
        ResourcePack.require(source.length() > 0 && source.length() <= MAX, "任务包大小异常");
        Set<String> seen = new HashSet<>();
        String version = null;
        byte[] buf = new byte[16384];
        int left = MAX;
        ByteArrayOutputStream data = new ByteArrayOutputStream();
        try (JarFile jar = new JarFile(source, true); ZipOutputStream out = new ZipOutputStream(data)) {
            ResourcePack.require(jar.size() <= FILES.size()+5, "任务包文件过多");
            Enumeration<JarEntry> entries = jar.entries();
            while (entries.hasMoreElements()) {
                JarEntry e = entries.nextElement();
                String name = e.getName();
                ResourcePack.require(seen.add(name) && e.getSize() > 0 &&
                        e.getSize() <= Math.min(left, 512*1024), "任务包内容异常");
                left -= (int)e.getSize();
                if (name.matches("META-INF/(?:MANIFEST\\.MF|[A-Za-z0-9_-]{1,16}\\.(?:SF|RSA|DSA|EC))")) continue;
                ResourcePack.require(FILES.contains(name), "不支持的任务模块");
                ByteArrayOutputStream content = new ByteArrayOutputStream();
                try (InputStream in = jar.getInputStream(e)) {
                    ResourcePack.require(ResourcePack.copy(in, content, e.getSize(), buf) == e.getSize(),
                            "任务模块不完整");
                }
                Certificate[] chain = e.getCertificates();
                ResourcePack.require(chain != null && chain.length > 0 &&
                        Arrays.equals(certificate, chain[0].getEncoded()), "任务包签名与应用不一致");
                if (name.equals("version.txt")) {
                    String[] rows = new String(content.toByteArray(), StandardCharsets.UTF_8).trim().split("\\r?\\n");
                    ResourcePack.require(rows.length == 2 && rows[0].equals("AJA-TASK-1")
                            && rows[1].matches(ResourcePack.VERSION), "任务接口不兼容，请更新 AJA");
                    version = rows[1];
                } else {
                    ZipEntry clean = new ZipEntry(name);
                    clean.setTime(946684800000L);
                    out.putNextEntry(clean);
                    content.writeTo(out);
                    out.closeEntry();
                }
            }
        } catch (SecurityException | java.security.cert.CertificateEncodingException ex) {
            throw new IOException("任务包签名无效", ex);
        }
        ResourcePack.require(version != null && seen.containsAll(FILES), "任务包不完整");
        return new TaskPack(version, data.toByteArray());
    }
}

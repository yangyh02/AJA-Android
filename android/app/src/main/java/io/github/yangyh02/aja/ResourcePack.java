package io.github.yangyh02.aja;

import java.io.*;
import java.nio.charset.StandardCharsets;
import java.security.cert.Certificate;
import java.util.*;
import java.util.jar.*;
import java.util.regex.Pattern;
import java.util.zip.*;

/** Verify the publisher of every payload entry. Only re-encoded data reaches Python. */
final class ResourcePack {
    static final long MAX_BYTES = 128L << 20;
    private static final Pattern VISUAL = Pattern.compile(
            "(?:templates/[a-zA-Z0-9_-]{1,96}\\.png|resources/scenes/[0-9a-f]{32}/"
                    + "(?:labels\\.json|[a-zA-Z0-9_-]{1,96}\\.png))");
    private static final Pattern SIGNATURE = Pattern.compile(
            "META-INF/(?:MANIFEST\\.MF|[A-Za-z0-9_-]{1,16}\\.(?:SF|RSA|EC|DSA))");
    private static final List<String> MODELS = Arrays.asList(
            "resources/hero_live.npz", "merlin/models/arena_price.npz",
            "merlin/models/warehouse_layout.npz", "merlin/models/hero_encoder.onnx",
            "merlin/models/warehouse_rim.onnx", "merlin/models/ch_PP-OCRv3_rec_infer.onnx");
    static final String VERSION = "[0-9]{1,12}(?:\\.[0-9]{1,9}){1,3}";
    final String version, kind;

    ResourcePack(String descriptor) throws IOException {
        String[] rows = descriptor.trim().split("\\r?\\n");
        require(rows.length == 3 && "AJA-RES-1".equals(rows[0])
                && rows[1].matches(VERSION) && ("full".equals(rows[2]) || "scenes".equals(rows[2])),
                "资源格式不兼容，请检查 AJA 版本");
        version = rows[1];
        kind = rows[2];
    }

    static void require(boolean value, String reason) throws IOException {
        if (!value) throw new IOException(reason);
    }

    static long copy(InputStream in, OutputStream out, long limit, byte[] buffer) throws IOException {
        long size = 0;
        int n;
        while ((n = in.read(buffer)) != -1) {
            if (Thread.currentThread().isInterrupted()) throw new IOException("已取消导入");
            size += n;
            require(size <= limit, "资源包超出大小限制");
            out.write(buffer, 0, n);
        }
        return size;
    }

    private static void preflight(File source) throws IOException {
        require(source.length() > 0 && source.length() <= MAX_BYTES, "资源包大小异常");
        HashSet<String> names = new HashSet<>();
        long total = 0;
        boolean scenes = false, templates = false;
        try (ZipFile zip = new ZipFile(source)) {
            require(zip.size() <= 4096, "资源条目过多");
            Enumeration<? extends ZipEntry> it = zip.entries();
            while (it.hasMoreElements()) {
                ZipEntry entry = it.nextElement();
                String name = entry.getName();
                boolean meta = SIGNATURE.matcher(name).matches();
                require(name.length() <= 180 && (meta || "version.txt".equals(name)
                        || VISUAL.matcher(name).matches() || MODELS.contains(name)), "资源中有不支持的文件");
                require(names.add(name.toLowerCase(Locale.ROOT)), "资源条目重复");
                long size = entry.getSize();
                long limit = meta ? 2L << 20 : name.equals("version.txt") ? 128 :
                        MODELS.contains(name) ? 80L << 20 : 4L << 20;
                require(size > 0 && size <= limit && (total += size) <= MAX_BYTES, "资源解压大小异常");
                scenes |= name.endsWith("/labels.json");
                templates |= name.startsWith("templates/");
            }
        }
        require(scenes && templates && names.contains("version.txt"), "场景或模板不完整");
    }

    static ResourcePack verify(File source, File normalized, byte[] appCert) throws IOException {
        preflight(source);
        ResourcePack descriptor = null;
        byte[] buffer = new byte[32768];
        int models = 0;
        try (JarFile jar = new JarFile(source, true);
             ZipOutputStream out = new ZipOutputStream(new BufferedOutputStream(new FileOutputStream(normalized)))) {
            out.setLevel(1);
            Enumeration<JarEntry> entries = jar.entries();
            while (entries.hasMoreElements()) {
                JarEntry entry = entries.nextElement();
                String name = entry.getName();
                if (SIGNATURE.matcher(name).matches()) continue;
                out.putNextEntry(new ZipEntry(name));
                try (InputStream in = jar.getInputStream(entry)) {
                    if ("version.txt".equals(name)) {
                        ByteArrayOutputStream text = new ByteArrayOutputStream();
                        copy(in, text, 128, buffer);
                        descriptor = new ResourcePack(new String(text.toByteArray(), StandardCharsets.UTF_8));
                        text.writeTo(out);
                    } else {
                        require(copy(in, out, entry.getSize(), buffer) == entry.getSize(), "文件内容不完整");
                    }
                }
                // JarFile authenticates the entry only once its stream is exhausted.
                Certificate[] chain = entry.getCertificates();
                try {
                    require(chain != null && chain.length > 0 && Arrays.equals(appCert, chain[0].getEncoded()),
                            "资源未签名或签名与当前 AJA 不一致");
                } catch (java.security.cert.CertificateEncodingException e) {
                    throw new IOException("无法核对资源签名", e);
                }
                out.closeEntry();
                if (MODELS.contains(name)) models++;
            }
        } catch (SecurityException e) {
            throw new IOException("资源签名验证失败", e);
        }
        require(descriptor != null && models == ("full".equals(descriptor.kind) ? MODELS.size() : 0),
                "资源类型与模型文件不符");
        return descriptor;
    }
}

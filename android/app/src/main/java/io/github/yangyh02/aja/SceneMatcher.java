package io.github.yangyh02.aja;

import java.io.BufferedInputStream;
import java.io.DataInputStream;
import java.io.IOException;
import java.io.InputStream;

/** Stateless, read-only scene classification. Scores are template similarities. */
public final class SceneMatcher {
    private static final int WIDTH = 360, HEIGHT = 640;
    private final Page[] pages;

    public static final class Result {
        public final String scene;
        public final double score;
        public final String evidence;

        private Result(String scene, double score, String evidence) {
            this.scene = scene;
            this.score = score;
            this.evidence = evidence;
        }
    }

    public SceneMatcher(InputStream in) throws IOException {
        DataInputStream data = new DataInputStream(new BufferedInputStream(in));
        if (data.readInt() != 0x414a4131) throw new IOException("场景库版本不匹配");
        pages = new Page[count(data.readUnsignedShort(), 256)];
        for (int i = 0; i < pages.length; i++) pages[i] = new Page(data);
        if (data.read() != -1) throw new IOException("场景库长度异常");
    }

    private static int count(int n, int limit) throws IOException {
        if (n < 1 || n > limit) throw new IOException("场景库数据异常");
        return n;
    }

    public Result match(int[] pixels, int width, int height) {
        if (pixels == null || width < 320 || height <= width || height > width * 3L
                || (long) width * height > pixels.length) {
            return new Result("", 0, "请使用竖屏游戏截图");
        }
        // Try proportional content and centered or edge-pinned HUDs on tall screens.
        int contentWidth = Math.min(width, (int) Math.round(height * 9.0 / 16));
        int scaledHeight = (int) Math.round((double) height * WIDTH / contentWidth);
        Frame full = new Frame(pixels, width, height, width, HEIGHT);
        Frame alternate = Math.abs(scaledHeight - HEIGHT) < 2 && width == contentWidth
                ? null : new Frame(pixels, width, height, contentWidth, Math.max(HEIGHT, scaledHeight));
        Result best = null;
        double next = 0;
        for (Page page : pages) {
            Result hit = page.check(full);
            if (alternate != null && (hit == null || hit.score < .98)) {
                Result other = page.check(alternate);
                if (other != null && (hit == null || other.score > hit.score)) hit = other;
            }
            if (hit == null) continue;
            if (best == null || hit.score > best.score) {
                if (best != null) next = best.score;
                best = hit;
            } else {
                next = Math.max(next, hit.score);
            }
        }
        if (best == null) return new Result("", 0, "未找到足够的场景标识");
        if (best.score - next < .035) return new Result("", 0, "多个场景相似，请等待画面稳定");
        return best;
    }

    private static final class Page {
        final String scene;
        final Marker[][] groups;

        Page(DataInputStream data) throws IOException {
            scene = data.readUTF();
            groups = new Marker[count(data.readUnsignedByte(), 8)][];
            for (int i = 0; i < groups.length; i++) {
                Marker[] choices = new Marker[count(data.readUnsignedByte(), 16)];
                for (int j = 0; j < choices.length; j++) choices[j] = new Marker(data);
                groups[i] = choices;
            }
        }

        Result check(Frame frame) {
            double total = 0;
            StringBuilder evidence = new StringBuilder();
            for (Marker[] group : groups) {
                double best = 0;
                String name = "";
                for (Marker marker : group) {
                    double score = marker.find(frame);
                    if (score > best) {
                        best = score;
                        name = marker.name;
                    }
                    if (best >= .99) break;
                }
                if (best < (groups.length == 1 ? .91 : .84)) return null;
                if (evidence.length() != 0) evidence.append(" · ");
                evidence.append(name);
                total += best;
            }
            return new Result(scene, total / groups.length, evidence.toString());
        }
    }

    /** Four pixel-center samples reproduce the exporter's 2x2 luminance averages. */
    private static final class Frame {
        final int[] gray;
        final int rows;

        Frame(int[] pixels, int width, int height, int contentWidth, int rows) {
            this.rows = rows;
            gray = new int[WIDTH * rows];
            int[] xs = new int[2 * WIDTH];
            for (int i = 0; i < xs.length; i++) {
                xs[i] = (width - contentWidth) / 2 + (int) ((i + .5) * contentWidth / xs.length);
            }
            for (int y = 0; y < rows; y++) {
                int a = width * (int) ((y + .25) * height / rows);
                int b = width * (int) ((y + .75) * height / rows);
                for (int x = 0; x < WIDTH; x++) {
                    int left = xs[2 * x], right = xs[2 * x + 1];
                    gray[y * WIDTH + x] = (luma(pixels[a + left]) + luma(pixels[a + right])
                            + luma(pixels[b + left]) + luma(pixels[b + right])) >> 10;
                }
            }
        }

        static int luma(int pixel) {
            return 77 * ((pixel >> 16) & 255) + 150 * ((pixel >> 8) & 255) + 29 * (pixel & 255);
        }
    }

    private static final class Marker {
        final String name;
        final int x, y, w, h, stride;
        final int[] values;
        final int sum;
        final double energy;

        Marker(DataInputStream data) throws IOException {
            name = data.readUTF();
            x = data.readUnsignedShort();
            y = data.readUnsignedShort();
            w = count(data.readUnsignedShort(), WIDTH);
            h = count(data.readUnsignedShort(), HEIGHT);
            stride = count(data.readUnsignedByte(), 32);
            if (x + (w - 1) * stride >= WIDTH || y + (h - 1) * stride >= HEIGHT) {
                throw new IOException("模板越界");
            }
            values = new int[count(w * h, 1024)];
            int s = 0, sq = 0;
            for (int i = 0; i < values.length; i++) {
                int value = values[i] = data.readUnsignedByte();
                s += value;
                sq += value * value;
            }
            sum = s;
            energy = sq - (double) s * s / values.length;
            if (energy <= 0) throw new IOException("模板缺少可识别细节");
        }

        double find(Frame frame) {
            int extra = frame.rows - HEIGHT;
            double score = search(frame, y + extra / 2);
            if (extra > 0 && score < .98 && (y < 145 || y > 450)) {
                score = Math.max(score, search(frame, y < 145 ? y : y + extra));
            }
            return score;
        }

        double search(Frame frame, int row) {
            double best = similarity(frame.gray, x, row);
            if (best >= .98) return best;
            int left = Math.max(0, x - 12);
            int right = Math.min(WIDTH - 1 - (w - 1) * stride, x + 12);
            int top = Math.max(0, row - 12);
            int bottom = Math.min(frame.rows - 1 - (h - 1) * stride, row + 12);
            int bx = x, by = row;
            for (int v = top; v <= bottom; v += 2) {
                for (int u = left; u <= right; u += 2) {
                    double score = similarity(frame.gray, u, v);
                    if (score > best) { best = score; bx = u; by = v; }
                }
            }
            if (best < .32 || best >= .98) return best;
            for (int v = Math.max(top, by - 1); v <= Math.min(bottom, by + 1); v++) {
                for (int u = Math.max(left, bx - 1); u <= Math.min(right, bx + 1); u++) {
                    best = Math.max(best, similarity(frame.gray, u, v));
                }
            }
            return best;
        }

        // Zero-mean normalized cross-correlation. Reject dimmed controls under a modal.
        double similarity(int[] gray, int left, int top) {
            int s = 0, sq = 0, dot = 0, i = 0;
            for (int v = 0; v < h; v++) {
                int offset = (top + v * stride) * WIDTH + left;
                for (int u = 0; u < w; u++) {
                    int value = gray[offset + u * stride];
                    s += value;
                    sq += value * value;
                    dot += value * values[i++];
                }
            }
            int n = values.length;
            if (Math.abs(s - sum) > 42 * n) return 0;
            double variance = sq - (double) s * s / n;
            if (variance < .25 * energy) return 0;
            return Math.min(1, (dot - (double) s * sum / n) / Math.sqrt(variance * energy));
        }
    }
}

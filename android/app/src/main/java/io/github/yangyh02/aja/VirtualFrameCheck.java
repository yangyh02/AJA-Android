package io.github.yangyh02.aja;

/** Pixel-only diagnostic for a 720 x 1280 AJA virtual display. Never authorizes input. */
final class VirtualFrameCheck {
    private static final int WIDTH = 720, HEIGHT = 1280, HEADER = 16;
    private static final int TILE = 80, STEP = 8;
    private static final int SAMPLES = WIDTH / STEP * (HEIGHT / STEP);

    private VirtualFrameCheck() {}

    static final class Result {
        final boolean blank, edgeOnly;
        final int mean, deviation, visible, tiles, centralTiles;

        private Result(boolean blank, boolean edgeOnly, long sum, long squares,
                       int visible, int tiles, int centralTiles) {
            this.blank = blank;
            this.edgeOnly = edgeOnly;
            this.visible = visible;
            this.tiles = tiles;
            this.centralTiles = centralTiles;
            double y = sum / (double) SAMPLES;
            mean = (int) Math.round(y);
            deviation = (int) Math.round(Math.sqrt(Math.max(0, squares / (double) SAMPLES - y * y)));
        }

        String describe() {
            String kind = edgeOnly ? "黑底仅有边缘小块，可能是悬浮球" :
                    (blank ? "画面近黑" : "画面有内容");
            return kind + " · 亮度 " + mean + " ± " + deviation
                    + " · 非黑采样 " + visible + "/" + SAMPLES
                    + " · 有内容分区 " + tiles + "/144 · 中区 " + centralTiles + "/24";
        }
    }

    static Result inspect(byte[] data) {
        if (data == null || data.length != HEADER + WIDTH * HEIGHT * 4)
            throw new IllegalArgumentException("虚拟屏画面应为 720×1280 RGBA");
        int visible = 0, tiles = 0, central = 0;
        int left = WIDTH, right = -1, top = HEIGHT, bottom = -1;
        long sum = 0, squares = 0;
        for (int ty = 0; ty < HEIGHT; ty += TILE) {
            for (int tx = 0; tx < WIDTH; tx += TILE) {
                int n = 0, l = WIDTH, r = -1, t = HEIGHT, b = -1;
                for (int y = ty + STEP / 2; y < ty + TILE; y += STEP) {
                    // Stagger samples so thin horizontal loading bars are visible.
                    for (int x = tx + STEP / 2; x < tx + TILE; x += STEP) {
                        int row = y - STEP / 2 + ((x / STEP + 3) % STEP);
                        int pos = HEADER + 4 * (row * WIDTH + x);
                        int red = data[pos] & 255, green = data[pos+1] & 255, blue = data[pos+2] & 255;
                        int value = (77 * red + 150 * green + 29 * blue + 128) >> 8;
                        sum += value;
                        squares += value * value;
                        // Preserve dark blue backgrounds. Only almost-black pixels
                        // in all three channels count as black. Alpha is not luma.
                        if (red <= 6 && green <= 6 && blue <= 6) continue;
                        n++;
                        l = Math.min(l, x);
                        r = Math.max(r, x);
                        t = Math.min(t, row);
                        b = Math.max(b, row);
                    }
                }
                visible += n;
                if (n < 2) continue;  // Isolated noise is not a whole panel.
                tiles++;
                if (tx >= 240 && tx < 480 && ty >= 320 && ty < 960) central++;
                left = Math.min(left, l);
                right = Math.max(right, r);
                top = Math.min(top, t);
                bottom = Math.max(bottom, b);
            }
        }
        // A normal loading indicator often lives at the bottom center. Preserve
        // central marks, bars, separated controls and anything larger than an orb.
        boolean localized = tiles > 0 && central == 0 && visible <= SAMPLES * 3 / 100
                && right - left < 176 && bottom - top < 176;
        boolean edge = localized && (right < 176 || left >= WIDTH-176
                || ((top >= HEIGHT-272 || bottom < 272)
                && (left + right < WIDTH * 4 / 5 || left + right > WIDTH * 6 / 5)));
        return new Result((tiles == 0 && visible < 4) || edge, edge, sum, squares, visible, tiles, central);
    }
}

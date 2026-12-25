package com.enderx.quizes;

import java.nio.charset.StandardCharsets;

/** Draws the QR code with the game's address: always version 3, level L, up to 53 bytes of text. */
final class QrCode {
    private static final int SIZE = 29;
    private static final int DATA = 55;
    private static final int CHECK = 15;

    private final boolean[][] dark = new boolean[SIZE][SIZE];
    private final boolean[][] fixed = new boolean[SIZE][SIZE];

    private QrCode(String text) {
        drawPatterns();
        drawData(addCheck(encode(text.getBytes(StandardCharsets.UTF_8))));
        drawFormat();
    }

    static String svg(String text) {
        QrCode code = new QrCode(text);
        StringBuilder path = new StringBuilder();
        for (int y = 0; y < SIZE; y++) {
            for (int x = 0; x < SIZE; x++) {
                if (code.dark[y][x]) path.append('M').append(x + 2).append(' ').append(y + 2).append("h1v1h-1z");
            }
        }
        int full = SIZE + 4;
        return "<svg xmlns=\"http://www.w3.org/2000/svg\" viewBox=\"0 0 " + full + " " + full
                + "\" shape-rendering=\"crispEdges\"><path fill=\"#fff\" d=\"M0 0h" + full + "v" + full
                + "h-" + full + "z\"/><path fill=\"#000\" d=\"" + path + "\"/></svg>";
    }

    private static int[] encode(byte[] text) {
        if (text.length > DATA - 2) throw new IllegalArgumentException("text too long for the QR code");
        int[] out = new int[DATA];
        // 4 bits of mode (bytes) and 8 bits of length shift everything by half a byte.
        out[0] = 0x40 | text.length >> 4;
        out[1] = (text.length & 15) << 4;
        for (int i = 0; i < text.length; i++) {
            int b = text[i] & 255;
            out[i + 1] |= b >> 4;
            out[i + 2] = (b & 15) << 4;
        }
        for (int i = text.length + 2, n = 0; i < DATA; i++, n++) out[i] = n % 2 == 0 ? 0xEC : 0x11;
        return out;
    }

    private static int multiply(int a, int b) {
        int result = 0;
        for (int i = 7; i >= 0; i--) {
            result = result << 1 ^ (result >> 7) * 0x11D;
            if ((b >> i & 1) == 1) result ^= a;
        }
        return result;
    }

    /** Appends Reed-Solomon error correction. */
    private static int[] addCheck(int[] data) {
        int[] divisor = new int[CHECK];
        divisor[CHECK - 1] = 1;
        for (int i = 0, root = 1; i < CHECK; i++, root = multiply(root, 2)) {
            for (int j = 0; j < CHECK; j++) {
                divisor[j] = multiply(divisor[j], root) ^ (j + 1 < CHECK ? divisor[j + 1] : 0);
            }
        }
        int[] rest = new int[CHECK];
        for (int value : data) {
            int factor = value ^ rest[0];
            for (int j = 0; j < CHECK; j++) {
                rest[j] = (j + 1 < CHECK ? rest[j + 1] : 0) ^ multiply(divisor[j], factor);
            }
        }
        int[] all = new int[DATA + CHECK];
        System.arraycopy(data, 0, all, 0, DATA);
        System.arraycopy(rest, 0, all, DATA, CHECK);
        return all;
    }

    private void set(int y, int x, boolean value) {
        if (y < 0 || x < 0 || y >= SIZE || x >= SIZE) return;
        dark[y][x] = value;
        fixed[y][x] = true;
    }

    private void drawPatterns() {
        for (int i = 0; i < SIZE; i++) {
            set(6, i, i % 2 == 0);
            set(i, 6, i % 2 == 0);
        }
        for (int[] corner : new int[][]{{3, 3}, {3, SIZE - 4}, {SIZE - 4, 3}}) {
            for (int dy = -4; dy <= 4; dy++) {
                for (int dx = -4; dx <= 4; dx++) {
                    int ring = Math.max(Math.abs(dx), Math.abs(dy));
                    set(corner[0] + dy, corner[1] + dx, ring != 2 && ring != 4);
                }
            }
        }
        for (int dy = -2; dy <= 2; dy++) {
            for (int dx = -2; dx <= 2; dx++) {
                set(SIZE - 7 + dy, SIZE - 7 + dx, Math.max(Math.abs(dx), Math.abs(dy)) != 1);
            }
        }
        drawFormat();   // reserves the place
    }

    private void drawFormat() {
        int data = 1 << 3;      // level L, mask 0
        int rest = data;
        for (int i = 0; i < 10; i++) rest = rest << 1 ^ (rest >> 9) * 0x537;
        int bits = (data << 10 | rest) ^ 0x5412;
        for (int i = 0; i < 15; i++) {
            boolean on = (bits >> i & 1) == 1;
            if (i < 6) set(i, 8, on);
            else if (i < 8) set(i + 1, 8, on);
            else if (i == 8) set(8, 7, on);
            else set(8, 14 - i, on);
            if (i < 8) set(8, SIZE - 1 - i, on);
            else set(SIZE - 15 + i, 8, on);
        }
        set(SIZE - 8, 8, true);
    }

    private void drawData(int[] bytes) {
        int bit = 0;
        for (int right = SIZE - 1; right >= 1; right -= 2) {
            if (right == 6) right = 5;
            boolean up = (right + 1 & 2) == 0;
            for (int step = 0; step < SIZE; step++) {
                int y = up ? SIZE - 1 - step : step;
                for (int x = right; x > right - 2; x--) {
                    if (fixed[y][x]) continue;
                    boolean on = bit < bytes.length * 8 && (bytes[bit >> 3] >> (7 - (bit & 7)) & 1) == 1;
                    bit++;
                    dark[y][x] = on ^ (y + x) % 2 == 0;
                }
            }
        }
    }
}

package com.cleantube.tv;

import android.graphics.Bitmap;
import android.graphics.Color;

/**
 * Draws the phone remote's address as a QR code. Handles only what an address needs:
 * up to 47 characters out of 0-9, A-Z and " $%*+-./:". Capitals keep the code small, and
 * phones read HTTP:// the same as http://.
 */
final class QrCode {
    private static final String CHARS = "0123456789ABCDEFGHIJKLMNOPQRSTUVWXYZ $%*+-./:";
    /** White modules around the code, as the standard asks. Less is hard to scan over videos. */
    private static final int MARGIN = 4;
    /** Format bits for error correction level L with mask 0, the only pair used here. */
    private static final int FORMAT = 0x77C4;

    private QrCode() {}

    static Bitmap bitmap(String text, int modulePx) {
        boolean[][] dark = encode(text);
        int side = (dark.length + 2 * MARGIN) * modulePx;
        int[] px = new int[side * side];
        for (int y = 0; y < side; y++) {
            for (int x = 0; x < side; x++) {
                int row = y / modulePx - MARGIN, col = x / modulePx - MARGIN;
                boolean on = row >= 0 && col >= 0 && row < dark.length && col < dark.length && dark[row][col];
                px[y * side + x] = on ? Color.BLACK : Color.WHITE;
            }
        }
        return Bitmap.createBitmap(px, side, side, Bitmap.Config.ARGB_8888);
    }

    /** The code's modules as [row][column], true for black. */
    static boolean[][] encode(String text) {
        if (text.length() > 47) throw new IllegalArgumentException("Too long for a QR code: " + text);
        boolean small = text.length() <= 25;   // version 1, else version 2
        int size = small ? 21 : 25;
        byte[] bytes = codewords(text, small ? 19 : 34, small ? 7 : 10);

        boolean[][] dark = new boolean[size][size];
        boolean[][] fixed = new boolean[size][size];   // not available for data
        for (int i = 0; i < size; i++) {
            set(dark, fixed, 6, i, i % 2 == 0);
            set(dark, fixed, i, 6, i % 2 == 0);
        }
        square(dark, fixed, 3, 3, 4);
        square(dark, fixed, 3, size - 4, 4);
        square(dark, fixed, size - 4, 3, 4);
        if (!small) square(dark, fixed, 18, 18, 2);
        format(dark, fixed);

        // Data goes up and down in columns two wide, from the bottom right corner.
        int bit = 0;
        boolean up = true;
        for (int right = size - 1; right > 0; right -= 2) {
            if (right == 6) right--;   // the timing column
            for (int i = 0; i < size; i++) {
                int row = up ? size - 1 - i : i;
                for (int col = right; col > right - 2; col--) {
                    if (fixed[row][col]) continue;
                    boolean on = bit < bytes.length * 8 && (bytes[bit / 8] >> (7 - bit % 8) & 1) == 1;
                    dark[row][col] = on ^ (row + col) % 2 == 0;   // mask 0
                    bit++;
                }
            }
            up = !up;
        }
        return dark;
    }

    private static void set(boolean[][] dark, boolean[][] fixed, int row, int col, boolean on) {
        dark[row][col] = on;
        fixed[row][col] = true;
    }

    /** A corner square (reach 4, with its white edge) or the small alignment square (reach 2). */
    private static void square(boolean[][] dark, boolean[][] fixed, int row, int col, int reach) {
        for (int r = -reach; r <= reach; r++) {
            for (int c = -reach; c <= reach; c++) {
                if (row + r < 0 || col + c < 0 || row + r >= dark.length || col + c >= dark.length) continue;
                int ring = Math.max(Math.abs(r), Math.abs(c));
                set(dark, fixed, row + r, col + c, reach == 4 ? ring != 2 && ring != 4 : ring != 1);
            }
        }
    }

    private static void format(boolean[][] dark, boolean[][] fixed) {
        int size = dark.length;
        for (int i = 0; i < 15; i++) {
            boolean on = (FORMAT >> i & 1) == 1;
            // Around the top left corner, skipping the timing row and column.
            if (i < 8) set(dark, fixed, i < 6 ? i : i + 1, 8, on);
            else set(dark, fixed, 8, i == 8 ? 7 : 14 - i, on);
            // The second copy, split over the other two corners.
            if (i < 8) set(dark, fixed, 8, size - 1 - i, on);
            else set(dark, fixed, size - 15 + i, 8, on);
        }
        set(dark, fixed, size - 8, 8, true);
    }

    /** The text packed into dataLen bytes, followed by eccLen error correction bytes. */
    private static byte[] codewords(String text, int dataLen, int eccLen) {
        StringBuilder bits = new StringBuilder("0010");   // alphanumeric mode
        append(bits, text.length(), 9);
        for (int i = 0; i < text.length(); i += 2) {
            int a = value(text.charAt(i));
            if (i + 1 < text.length()) append(bits, a * 45 + value(text.charAt(i + 1)), 11);
            else append(bits, a, 6);
        }
        for (int i = 0; i < 4 && bits.length() < dataLen * 8; i++) bits.append('0');
        while (bits.length() % 8 != 0) bits.append('0');
        for (int pad = 0xEC; bits.length() < dataLen * 8; pad ^= 0xEC ^ 0x11) append(bits, pad, 8);

        byte[] out = new byte[dataLen + eccLen];
        for (int i = 0; i < dataLen; i++) out[i] = (byte) Integer.parseInt(bits.substring(i * 8, i * 8 + 8), 2);

        // Reed-Solomon: the generator polynomial, then the remainder of data / generator.
        int[] gen = new int[eccLen];
        gen[eccLen - 1] = 1;
        for (int i = 0, root = 1; i < eccLen; i++, root = times(root, 2)) {
            for (int j = 0; j < eccLen; j++) {
                gen[j] = times(gen[j], root) ^ (j + 1 < eccLen ? gen[j + 1] : 0);
            }
        }
        int[] rem = new int[eccLen];
        for (int i = 0; i < dataLen; i++) {
            int factor = (out[i] & 0xFF) ^ rem[0];
            for (int j = 0; j < eccLen; j++) {
                rem[j] = (j + 1 < eccLen ? rem[j + 1] : 0) ^ times(gen[j], factor);
            }
        }
        for (int i = 0; i < eccLen; i++) out[dataLen + i] = (byte) rem[i];
        return out;
    }

    private static int value(char c) {
        int v = CHARS.indexOf(c);
        if (v < 0) throw new IllegalArgumentException("Not allowed in this QR code: " + c);
        return v;
    }

    private static void append(StringBuilder bits, int value, int count) {
        for (int i = count - 1; i >= 0; i--) bits.append((char) ('0' + (value >> i & 1)));
    }

    /** Multiplies in the QR code's number field, GF(256) with polynomial 0x11D. */
    private static int times(int a, int b) {
        int out = 0;
        for (; b > 0; b >>= 1) {
            if ((b & 1) == 1) out ^= a;
            a = a << 1 ^ (a >> 7) * 0x11D;
        }
        return out;
    }
}

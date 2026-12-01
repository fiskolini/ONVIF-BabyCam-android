package com.babycam;

/** G.711 u-law / A-law codec (ITU-T reference algorithm). */
public final class G711 {
    private G711() {}

    public static short ulaw2linear(byte b) {
        int u = ~b & 0xff;
        int t = ((u & 0x0f) << 3) + 0x84;
        t <<= (u & 0x70) >> 4;
        return (short) ((u & 0x80) != 0 ? (0x84 - t) : (t - 0x84));
    }

    public static short alaw2linear(byte b) {
        int a = (b ^ 0x55) & 0xff;
        int t = (a & 0x0f) << 4;
        int seg = (a & 0x70) >> 4;
        switch (seg) {
            case 0: t += 8; break;
            case 1: t += 0x108; break;
            default: t += 0x108; t <<= seg - 1;
        }
        return (short) ((a & 0x80) != 0 ? t : -t);
    }

    private static final int[] SEG_AEND = {0x1F, 0x3F, 0x7F, 0xFF, 0x1FF, 0x3FF, 0x7FF, 0xFFF};
    private static final int[] SEG_UEND = {0x3F, 0x7F, 0xFF, 0x1FF, 0x3FF, 0x7FF, 0xFFF, 0x1FFF};

    private static int seg(int val, int[] table) {
        for (int i = 0; i < 8; i++) if (val <= table[i]) return i;
        return 8;
    }

    public static byte linear2ulaw(short pcm) {
        int val = pcm;
        int mask;
        val = val >> 2; // 14-bit
        if (val < 0) { val = -val; mask = 0x7F; } else { mask = 0xFF; }
        if (val > 8159) val = 8159;
        val += 0x21; // BIAS >> 2
        int s = seg(val, SEG_UEND);
        if (s >= 8) return (byte) (0x7F ^ mask);
        int uval = (s << 4) | ((val >> (s + 1)) & 0xF);
        return (byte) (uval ^ mask);
    }

    public static byte linear2alaw(short pcm) {
        int val = pcm >> 3; // 13-bit
        int mask;
        if (val >= 0) { mask = 0xD5; } else { mask = 0x55; val = -val - 1; }
        int s = seg(val, SEG_AEND);
        if (s >= 8) return (byte) (0x7F ^ mask);
        int aval = s << 4;
        if (s < 2) aval |= (val >> 1) & 0xF; else aval |= (val >> s) & 0xF;
        return (byte) (aval ^ mask);
    }
}

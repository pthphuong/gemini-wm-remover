package com.geminiclean.app;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.List;

/**
 * Xóa biểu tượng ngôi sao (watermark hiển thị) ở góc phải dưới của ảnh do Gemini tạo.
 * Bản chuyển sang Java thuần của remove-gemini-watermark.js (không phụ thuộc Android),
 * làm việc trên mảng byte RGB (3 kênh, mỗi kênh 0..255).
 * Lưu ý: KHÔNG xóa được watermark ẩn SynthID.
 */
public final class WatermarkRemover {
    private WatermarkRemover() {}

    // ---------- Tham số dò tìm ----------
    static final double REGION_RATIO = 0.32;     // vùng góc phải dưới được quét
    static final double MATCH_THRESHOLD = 0.66;  // độ khớp tối thiểu của ngôi sao chính
    static final double MIN_CONTRAST = 6;        // ngôi sao chính phải sáng hơn nền ít nhất bấy nhiêu mức
    static final double SECOND_THRESHOLD = 0.45; // ngôi sao phụ được chấp nhận với độ khớp thấp hơn...
    static final double SECOND_CONTRAST = 10;    // ...nhưng phải sáng rõ hơn nền
    static final double ALPHA_MIN = 0.12;        // độ đục tối thiểu của lớp phủ ngôi sao
    static final double ALPHA_CONSISTENCY = 0.5; // tỉ lệ điểm mép có độ đục nhất quán
    static final int C = 3;                      // số kênh màu của mảng px

    /** Một vùng watermark tìm thấy. */
    public static final class Found {
        byte[] mask;               // W*H, 1 = thuộc watermark
        int x0, y0, x1, y1, size;
        // chỉ dùng cho kết quả dò theo độ đục
        boolean byAlpha;
        int cx, cy;
        double sc;
        String label;

        public String describe() {
            return "x=" + x0 + "-" + x1 + ", y=" + y0 + "-" + y1 + " (" + label + ")";
        }
    }

    /** Kết quả xử lý một ảnh. */
    public static final class Result {
        public final List<Found> found = new ArrayList<>();
        public int fixed;
        public boolean hasWatermark() { return !found.isEmpty(); }
    }

    /** Bộ kiểm tra hủy (vd. người dùng thoát app). */
    public interface Cancel { boolean isCancelled(); }

    // ---------- Tiện ích ----------
    private static int u(byte[] px, int i) { return px[i] & 0xFF; }

    static byte[] dilate(byte[] bin, int w, int h, int r) {
        byte[] tmp = new byte[w * h], out = new byte[w * h];
        for (int y = 0; y < h; y++) {               // ngang
            int cnt = 0;
            int row = y * w;
            for (int x = -r; x < w; x++) {
                int add = x + r, rem = x - r - 1;
                if (add < w && bin[row + add] != 0) cnt++;
                if (rem >= 0 && bin[row + rem] != 0) cnt--;
                if (x >= 0) tmp[row + x] = (byte) (cnt > 0 ? 1 : 0);
            }
        }
        for (int x = 0; x < w; x++) {               // dọc
            int cnt = 0;
            for (int y = -r; y < h; y++) {
                int add = y + r, rem = y - r - 1;
                if (add < h && tmp[add * w + x] != 0) cnt++;
                if (rem >= 0 && tmp[rem * w + x] != 0) cnt--;
                if (y >= 0) out[y * w + x] = (byte) (cnt > 0 ? 1 : 0);
            }
        }
        return out;
    }

    static byte[] invert(byte[] b) {
        byte[] o = new byte[b.length];
        for (int i = 0; i < b.length; i++) o[i] = (byte) (b[i] != 0 ? 0 : 1);
        return o;
    }

    static byte[] erode(byte[] b, int w, int h, int r) { return invert(dilate(invert(b), w, h, r)); }

    // Lọc max/min xám theo cửa sổ vuông bán kính r
    static float[] grayFilter(float[] a, int w, int h, int r, boolean useMax) {
        float[] t = new float[w * h], o = new float[w * h];
        for (int y = 0; y < h; y++)
            for (int x = 0; x < w; x++) {
                float v = a[y * w + x];
                for (int k = Math.max(0, x - r); k <= Math.min(w - 1, x + r); k++) {
                    float q = a[y * w + k];
                    v = useMax ? Math.max(v, q) : Math.min(v, q);
                }
                t[y * w + x] = v;
            }
        for (int y = 0; y < h; y++)
            for (int x = 0; x < w; x++) {
                float v = t[y * w + x];
                for (int k = Math.max(0, y - r); k <= Math.min(h - 1, y + r); k++) {
                    float q = t[k * w + x];
                    v = useMax ? Math.max(v, q) : Math.min(v, q);
                }
                o[y * w + x] = v;
            }
        return o;
    }

    static float[] grayClose(float[] a, int w, int h, int r) {
        return grayFilter(grayFilter(a, w, h, r, true), w, h, r, false);
    }

    static byte[] fillHoles(byte[] bin, int w, int h) {
        byte[] reach = new byte[w * h];
        int[] stack = new int[w * h];
        int sp = 0;
        // đẩy các điểm nền ở biên
        for (int pass = 0; pass < 2; pass++) {
            int lim = pass == 0 ? w : h;
            for (int t = 0; t < lim; t++) {
                int a = pass == 0 ? t : t * w;
                int b = pass == 0 ? (h - 1) * w + t : t * w + w - 1;
                if (bin[a] == 0 && reach[a] == 0) { reach[a] = 1; stack[sp++] = a; }
                if (bin[b] == 0 && reach[b] == 0) { reach[b] = 1; stack[sp++] = b; }
            }
        }
        while (sp > 0) {
            int i = stack[--sp], x = i % w, y = i / w;
            int[] nb = { x > 0 ? i - 1 : -1, x < w - 1 ? i + 1 : -1, y > 0 ? i - w : -1, y < h - 1 ? i + w : -1 };
            for (int j : nb)
                if (j >= 0 && bin[j] == 0 && reach[j] == 0) { reach[j] = 1; stack[sp++] = j; }
        }
        byte[] out = new byte[w * h];
        for (int i = 0; i < w * h; i++) out[i] = (byte) (bin[i] != 0 || reach[i] == 0 ? 1 : 0);
        return out;
    }

    static float[] boxBlur(float[] a, int w, int h, int r) {
        float[] t = new float[w * h], o = new float[w * h];
        for (int y = 0; y < h; y++)
            for (int x = 0; x < w; x++) {
                double s = 0; int n = 0;
                for (int k = -r; k <= r; k++) { int xx = x + k; if (xx >= 0 && xx < w) { s += a[y * w + xx]; n++; } }
                t[y * w + x] = (float) (s / n);
            }
        for (int y = 0; y < h; y++)
            for (int x = 0; x < w; x++) {
                double s = 0; int n = 0;
                for (int k = -r; k <= r; k++) { int yy = y + k; if (yy >= 0 && yy < h) { s += t[yy * w + x]; n++; } }
                o[y * w + x] = (float) (s / n);
            }
        return o;
    }

    static float[] luminance(byte[] px, int W, int x0, int y0, int w, int h) {
        float[] l = new float[w * h];
        for (int y = 0; y < h; y++)
            for (int x = 0; x < w; x++) {
                int i = ((y0 + y) * W + x0 + x) * C;
                l[y * w + x] = (float) (0.299 * u(px, i) + 0.587 * u(px, i + 1) + 0.114 * u(px, i + 2));
            }
        return l;
    }

    /** Ảnh tích phân; sum(x0,y0,x1,y1) là tổng trên [x0,x1) x [y0,y1). */
    static final class Integral {
        final double[] I; final int w1;
        Integral(float[] a, int w, int h) {
            w1 = w + 1;
            I = new double[w1 * (h + 1)];
            for (int y = 0; y < h; y++)
                for (int x = 0; x < w; x++)
                    I[(y + 1) * w1 + x + 1] = a[y * w + x] + I[y * w1 + x + 1] + I[(y + 1) * w1 + x] - I[y * w1 + x];
        }
        double sum(int x0, int y0, int x1, int y1) {
            return I[y1 * w1 + x1] - I[y0 * w1 + x1] - I[y1 * w1 + x0] + I[y0 * w1 + x0];
        }
    }

    // ---------- Dò watermark theo hình dạng ----------
    // Ngôi sao 4 cánh được mô hình hóa bằng |x/r|^p + |y/r|^p <= 1
    static final double STAR_P = 0.8;

    static int halfWidth(double dy, double r) { return halfWidth(dy, r, STAR_P); }

    static int halfWidth(double dy, double r, double p) {
        double t = Math.abs(dy) / r;
        return t > 1 ? -1 : (int) Math.floor(r * Math.pow(1 - Math.pow(t, p), 1 / p));
    }

    private static final class Cand {
        double score, contrast;
        final List<int[]> centers = new ArrayList<>();
        int r;
    }

    private static final class ShapeScorer {
        final int s;
        final Integral box, box2;
        final double[] row;
        ShapeScorer(float[] ls, int s) {
            this.s = s;
            float[] sq = new float[ls.length];
            for (int i = 0; i < ls.length; i++) sq[i] = ls[i] * ls[i];
            box = new Integral(ls, s, s);
            box2 = new Integral(sq, s, s);
            row = new double[s * (s + 1)];
            for (int y = 0; y < s; y++)
                for (int x = 0; x < s; x++) row[y * (s + 1) + x + 1] = row[y * (s + 1) + x] + ls[y * s + x];
        }
        double rowSum(int y, int a, int b) { return row[y * (s + 1) + b + 1] - row[y * (s + 1) + a]; }

        /** Trả về {độ khớp, độ tương phản}; độ khớp = -1 nếu không hợp lệ. */
        double[] score(List<int[]> centers, int r) {
            int hs = (int) Math.round(r * 1.35);
            int wx0 = s, wy0 = s, wx1 = -1, wy1 = -1;
            for (int[] c : centers) {
                wx0 = Math.min(wx0, c[0] - hs); wy0 = Math.min(wy0, c[1] - hs);
                wx1 = Math.max(wx1, c[0] + hs); wy1 = Math.max(wy1, c[1] + hs);
            }
            double[] none = { -1, 0 };
            if (wx0 < 0 || wy0 < 0 || wx1 >= s || wy1 >= s) return none;
            int n = (wx1 - wx0 + 1) * (wy1 - wy0 + 1);
            double all = box.sum(wx0, wy0, wx1 + 1, wy1 + 1);
            double varI = box2.sum(wx0, wy0, wx1 + 1, wy1 + 1) - (all * all) / n;
            if (varI < 1e-3 * n) return none;
            double inS = 0; int nIn = 0;
            int nc = centers.size();
            int[][] iv = new int[nc][2];
            for (int y = wy0; y <= wy1; y++) {
                int cnt = 0;
                for (int[] c : centers) {
                    int v = halfWidth(y - c[1], r);
                    if (v >= 0) { iv[cnt][0] = c[0] - v; iv[cnt][1] = c[0] + v; cnt++; }
                }
                if (cnt == 0) continue;
                if (cnt > 1) Arrays.sort(iv, 0, cnt, (p, q) -> Integer.compare(p[0], q[0]));
                int a = iv[0][0], b = iv[0][1];
                for (int i = 1; i <= cnt; i++) {
                    if (i < cnt && iv[i][0] <= b + 1) { b = Math.max(b, iv[i][1]); continue; }
                    inS += rowSum(y, a, b); nIn += b - a + 1;
                    if (i < cnt) { a = iv[i][0]; b = iv[i][1]; }
                }
            }
            double contrast = inS / nIn - (all - inS) / (n - nIn);   // lớp phủ phải sáng hơn nền
            if (contrast < Math.min(MIN_CONTRAST, SECOND_CONTRAST)) return none;
            double m = (2.0 * nIn - n) / n;
            double sc = (2 * inS - all * (1 + m)) / (Math.sqrt(n * (1 - m * m)) * Math.sqrt(varI));
            return new double[] { sc, contrast };
        }
    }

    private static boolean near(int[] a, int[] b, double d) {
        double dx = a[0] - b[0], dy = a[1] - b[1];
        return dx * dx + dy * dy <= d * d;
    }

    private static boolean free(Cand c, List<Cand> keep) {
        for (Cand q : keep)
            for (int[] p : q.centers)
                if (near(p, c.centers.get(0), Math.max(c.r, q.r) * 0.8)) return false;
        return true;
    }

    static List<Found> detect(byte[] px, int W, int H, Cancel cancel) {
        int S = Math.min((int) Math.round(Math.min(W, H) * REGION_RATIO), Math.min(W, H));
        int rx = W - S, ry = H - S;
        List<Found> found = new ArrayList<>();
        if (S < 16) return found;
        // Lấp các chấm tối nhỏ để chúng không làm nhiễu việc so mẫu
        float[] L = grayClose(luminance(px, W, rx, ry, S, S), S, S, 3);

        // Thu nhỏ vùng quét về ~128px để so mẫu nhanh
        int k = Math.max(1, S / 128), s = S / k;
        float[] ls = new float[s * s];
        for (int y = 0; y < s; y++)
            for (int x = 0; x < s; x++) {
                double sum = 0;
                for (int j = 0; j < k; j++) for (int i = 0; i < k; i++) sum += L[(y * k + j) * S + x * k + i];
                ls[y * s + x] = (float) (sum / (k * k));
            }
        ShapeScorer sco = new ShapeScorer(ls, s);

        // Quét mọi vị trí và kích thước
        List<Cand> cands = new ArrayList<>();
        int rMin = Math.max(3, (int) Math.round(s * 0.045)), rMax = (int) Math.round(s * 0.13);
        List<int[]> one = new ArrayList<>(1);
        one.add(new int[2]);
        for (int r = rMin; r <= rMax; r++) {
            if (cancel != null && cancel.isCancelled()) return found;
            int hs = (int) Math.round(r * 1.35);
            for (int cy = hs; cy < s - hs; cy++)
                for (int cx = hs; cx < s - hs; cx++) {
                    one.get(0)[0] = cx; one.get(0)[1] = cy;
                    double[] res = sco.score(one, r);
                    if (res[0] > SECOND_THRESHOLD) {
                        Cand c = new Cand();
                        c.score = res[0]; c.contrast = res[1]; c.r = r;
                        c.centers.add(new int[] { cx, cy });
                        cands.add(c);
                    }
                }
        }
        Collections.sort(cands, (a, b) -> Double.compare(b.score, a.score));

        // Ngôi sao chính: khớp rõ, đủ sáng, đủ lớn
        List<Cand> keep = new ArrayList<>();
        for (Cand c : cands)
            if (c.score >= MATCH_THRESHOLD && c.contrast >= MIN_CONTRAST && c.r >= s * 0.055 && free(c, keep)) keep.add(c);
        // Ngôi sao phụ: mờ hơn, cỡ tương tự và nằm sát ngôi sao chính
        List<Cand> primaries = new ArrayList<>(keep);
        for (Cand c : cands) {
            if (c.contrast < SECOND_CONTRAST || !free(c, keep)) continue;
            for (Cand q : primaries)
                if (c.r >= q.r * 0.8 && c.r <= q.r * 1.25 && near(c.centers.get(0), q.centers.get(0), q.r * 3.2)) {
                    keep.add(c);
                    break;
                }
        }

        // Gemini đôi khi chèn 2 ngôi sao chồng lên nhau: thử thêm ngôi sao thứ hai sát bên
        for (Cand c : keep) {
            int cx = c.centers.get(0)[0], cy = c.centers.get(0)[1];
            double bestSc = 0; int[] bestP = null;
            List<int[]> two = new ArrayList<>(2);
            two.add(new int[] { cx, cy });
            two.add(new int[2]);
            for (int dy = -c.r; dy <= c.r; dy++)
                for (int dx = -c.r; dx <= c.r; dx++) {
                    if (dx * dx + dy * dy < (0.25 * c.r) * (0.25 * c.r)) continue;
                    two.get(1)[0] = cx + dx; two.get(1)[1] = cy + dy;
                    double sc = sco.score(two, c.r)[0];
                    if (bestP == null || sc > bestSc) { bestSc = sc; bestP = new int[] { cx + dx, cy + dy }; }
                }
            if (bestP != null && bestSc > c.score + 0.03) { c.centers.add(bestP); c.score = bestSc; }
        }

        // Tạo mặt nạ độ phân giải gốc cho từng ngôi sao
        for (Cand c : keep) {
            int np = c.centers.size();
            int[][] pts = new int[np][2];
            for (int i = 0; i < np; i++) {
                pts[i][0] = (int) Math.round(rx + (c.centers.get(i)[0] + 0.5) * k);
                pts[i][1] = (int) Math.round(ry + (c.centers.get(i)[1] + 0.5) * k);
            }
            int R = c.r * k, half = (int) Math.round(R * 1.9);
            double cx = 0, cy = 0;
            for (int[] p : pts) { cx += p[0]; cy += p[1]; }
            cx /= np; cy /= np;
            double spread = 0;
            for (int[] p : pts) spread = Math.max(spread, Math.hypot(p[0] - cx, p[1] - cy));
            int x0 = Math.max(0, (int) Math.round(cx - half - spread)), y0 = Math.max(0, (int) Math.round(cy - half - spread));
            int x1 = Math.min(W - 1, (int) Math.round(cx + half + spread)), y1 = Math.min(H - 1, (int) Math.round(cy + half + spread));
            int w = x1 - x0 + 1, h = y1 - y0 + 1;

            byte[] shape = new byte[w * h];
            // Mẫu dò khớp thân ngôi sao; mặt nạ thêm một hình mảnh hơn, dài hơn để phủ hết đầu cánh
            for (int[] p : pts)
                for (int y = 0; y < h; y++) {
                    int dyy = y0 + y - p[1];
                    int v = Math.max(halfWidth(dyy, R * 1.1), halfWidth(dyy, R * 1.4, 0.55));
                    if (v < 0) continue;
                    for (int x = 0; x < w; x++) {
                        int dx = Math.abs(x0 + x - p[0]);
                        int uu = Math.max(halfWidth(dx, R * 1.1), halfWidth(dx, R * 1.4, 0.55));
                        if (dx <= v && Math.abs(dyy) <= uu) shape[y * w + x] = 1;
                    }
                }
            // Mở rộng thêm các điểm sáng dính liền (vd. ngôi sao chồng lên nhau)
            float[] lw = luminance(px, W, x0, y0, w, h);
            Integral b = new Integral(lw, w, h);
            int br = (int) Math.round(R * 1.5);
            byte[] bright = new byte[w * h];
            for (int y = 0; y < h; y++)
                for (int x = 0; x < w; x++) {
                    int xa = Math.max(0, x - br), xb = Math.min(w, x + br + 1), ya = Math.max(0, y - br), yb = Math.min(h, y + br + 1);
                    bright[y * w + x] = (byte) (lw[y * w + x] - b.sum(xa, ya, xb, yb) / ((xb - xa) * (yb - ya)) > 10 ? 1 : 0);
                }
            byte[] grown = shape.clone();
            int[] stack = new int[w * h];
            int sp = 0;
            for (int i = 0; i < w * h; i++) if (shape[i] != 0) stack[sp++] = i;
            double limit = (R * 1.6 + spread) * (R * 1.6 + spread);
            while (sp > 0) {
                int i = stack[--sp], x = i % w, y = i / w;
                int[] nb = { x > 0 ? i - 1 : -1, x < w - 1 ? i + 1 : -1, y > 0 ? i - w : -1, y < h - 1 ? i + w : -1 };
                for (int j : nb) {
                    if (j < 0 || grown[j] != 0 || bright[j] == 0) continue;
                    double jx = x0 + (j % w) - cx, jy = y0 + (j / w) - cy;
                    if (jx * jx + jy * jy > limit) continue;
                    grown[j] = 1; stack[sp++] = j;
                }
            }
            byte[] fin = fillHoles(erode(dilate(grown, w, h, 3), w, h, 3), w, h);

            byte[] mask = new byte[W * H];
            int mx0 = W, my0 = H, mx1 = 0, my1 = 0;
            for (int y = 0; y < h; y++)
                for (int x = 0; x < w; x++)
                    if (fin[y * w + x] != 0) {
                        mask[(y0 + y) * W + x0 + x] = 1;
                        mx0 = Math.min(mx0, x0 + x); mx1 = Math.max(mx1, x0 + x);
                        my0 = Math.min(my0, y0 + y); my1 = Math.max(my1, y0 + y);
                    }
            if (mx1 < mx0) continue;
            Found f = new Found();
            f.mask = mask; f.x0 = mx0; f.y0 = my0; f.x1 = mx1; f.y1 = my1;
            f.size = Math.max(mx1 - mx0, my1 - my0) + 1;
            f.label = String.format(java.util.Locale.US, "độ khớp %.2f", c.score);
            found.add(f);
        }
        return found;
    }

    // ---------- Dò watermark theo độ đục ----------
    // Logo Gemini là ngôi sao trắng bán trong suốt, cỡ chuẩn 96px. Nửa bề rộng theo từng hàng (đo từ ảnh thật):
    static final double[] PROFILE_96 = { 47.82, 47.58, 46.23, 42.98, 40.52, 38.04, 35.86, 33.75, 31.98, 30.14, 28.52, 26.92, 25.51,
        24.15, 22.91, 21.7, 20.59, 19.54, 18.45, 17.51, 16.56, 15.62, 14.74, 13.92, 13.13, 12.38, 11.64, 10.94, 10.34,
        9.71, 9.09, 8.53, 7.99, 7.47, 6.85, 6.4, 5.94, 5.47, 5.02, 4.59, 4.22, 3.8, 3.35, 2.99, 2.65, 2.32, 2.09, 1.66, 1.2 };

    static double starHalf(double d, double sc) {
        double t = Math.abs(d) / sc;
        if (t > 48) return -1;
        int i = (int) Math.floor(t);
        double f = t - i;
        return (i >= 48 ? PROFILE_96[48] : PROFILE_96[i] * (1 - f) + PROFILE_96[i + 1] * f) * sc;
    }

    static final class Pairs { int h; int[] pairs; }

    // Các cặp điểm (ngay trong mép / ngay ngoài mép) của ngôi sao ở tỉ lệ sc
    static Pairs starPairs(double sc, double dIn, double dOut) {
        int h = (int) Math.ceil(48 * sc) + 6, n = 2 * h + 1;
        float[] m = new float[n * n];
        for (int y = 0; y < n; y++) {
            double v = starHalf(y - h, sc);
            if (v >= 0) for (int x = 0; x < n; x++) if (Math.abs(x - h) <= v) m[y * n + x] = 1;
        }
        float[] b = boxBlur(boxBlur(m, n, n, 1), n, n, 1);
        int[] out = new int[16 * n];
        int cnt = 0;
        for (int y = 1; y < n - 1; y++)
            for (int x = 1; x < n - 1; x++) {
                int i = y * n + x;
                if (m[i] == 0 || (m[i - 1] != 0 && m[i + 1] != 0 && m[i - n] != 0 && m[i + n] != 0)) continue;
                double gx = b[i + 1] - b[i - 1], gy = b[i + n] - b[i - n], g = Math.hypot(gx, gy);
                if (g < 1e-4) continue;
                double nx = -gx / g, ny = -gy / g;
                if (cnt + 4 > out.length) out = Arrays.copyOf(out, out.length * 2);
                out[cnt++] = (int) Math.round(x - dIn * nx) - h;
                out[cnt++] = (int) Math.round(y - dIn * ny) - h;
                out[cnt++] = (int) Math.round(x + dOut * nx) - h;
                out[cnt++] = (int) Math.round(y + dOut * ny) - h;
            }
        Pairs p = new Pairs();
        p.h = h;
        p.pairs = Arrays.copyOf(out, cnt);
        return p;
    }

    private static final class AlphaCand { double alpha, frac, sc; int cx, cy; }

    static final double[] ALPHA_SCALES = { 0.5, 0.55, 0.6, 0.85, 0.92, 1.0, 1.08 };

    static List<Found> detectAlpha(byte[] px, int W, int H, Cancel cancel) {
        int S = Math.min((int) Math.round(Math.min(W, H) * REGION_RATIO), Math.min(W, H));
        int rx = W - S, ry = H - S;
        List<Found> result = new ArrayList<>();
        if (S < 16) return result;
        float[] L = luminance(px, W, rx, ry, S, S);
        int[] hist = new int[160];
        double[] ev = new double[2];

        List<AlphaCand> cands = new ArrayList<>();
        for (double sc : ALPHA_SCALES) {
            if (cancel != null && cancel.isCancelled()) return result;
            Pairs sp = starPairs(sc, 1.5, 2.5);
            int h = sp.h;
            int[] P = sp.pairs;
            if (2 * h + 4 >= S) continue;
            for (int cy = h + 1; cy < S - h - 1; cy += 2)
                for (int cx = h + 1; cx < S - h - 1; cx += 2) {
                    evalAt(L, S, hist, cx, cy, P, ev);
                    if (ev[0] < ALPHA_MIN || ev[1] < ALPHA_CONSISTENCY - 0.15) continue;
                    double bA = ev[0], bF = ev[1];
                    int bx = cx, by = cy;
                    for (int dy = -1; dy <= 1; dy++)
                        for (int dx = -1; dx <= 1; dx++) {
                            if (dx == 0 && dy == 0) continue;
                            evalAt(L, S, hist, cx + dx, cy + dy, P, ev);
                            if (ev[1] > bF) { bA = ev[0]; bF = ev[1]; bx = cx + dx; by = cy + dy; }
                        }
                    if (bA >= ALPHA_MIN && bF >= ALPHA_CONSISTENCY) {
                        AlphaCand c = new AlphaCand();
                        c.alpha = bA; c.frac = bF; c.cx = bx; c.cy = by; c.sc = sc;
                        cands.add(c);
                    }
                }
        }
        Collections.sort(cands, (a, b) -> Double.compare(b.frac, a.frac));
        List<AlphaCand> keep = new ArrayList<>();
        for (AlphaCand c : cands) {
            boolean ok = true;
            for (AlphaCand q : keep)
                if (!(Math.hypot(c.cx - q.cx, c.cy - q.cy) > 15 * Math.max(c.sc, q.sc))) { ok = false; break; }
            if (ok) keep.add(c);
        }

        for (AlphaCand c : keep) {
            int cx = rx + c.cx, cy = ry + c.cy, h = (int) Math.ceil(48 * c.sc) + 4;
            byte[] mask = new byte[W * H];
            int x0 = W, y0 = H, x1 = 0, y1 = 0;
            for (int dy = -h; dy <= h; dy++)
                for (int dx = -h; dx <= h; dx++) {
                    int X = cx + dx, Y = cy + dy;
                    if (X < 0 || Y < 0 || X >= W || Y >= H) continue;
                    double vx = starHalf(dy, c.sc * 1.04), vy = starHalf(dx, c.sc * 1.04);
                    if (vx < 0 || vy < 0 || Math.abs(dx) > vx + 2 || Math.abs(dy) > vy + 2) continue;
                    mask[Y * W + X] = 1;
                    x0 = Math.min(x0, X); x1 = Math.max(x1, X); y0 = Math.min(y0, Y); y1 = Math.max(y1, Y);
                }
            Found f = new Found();
            f.mask = mask; f.x0 = x0; f.y0 = y0; f.x1 = x1; f.y1 = y1;
            f.byAlpha = true; f.cx = cx; f.cy = cy; f.sc = c.sc;
            f.size = Math.max(x1 - x0, y1 - y0) + 1;
            f.label = String.format(java.util.Locale.US, "độ đục %.2f, nhất quán %.2f", c.alpha, c.frac);
            result.add(f);
        }
        return result;
    }

    // Với lớp phủ trắng độ đục a: trong = ngoài + a*(255 - ngoài). Ước lượng a ở từng cặp điểm mép;
    // watermark thật cho giá trị a gần như giống nhau trên toàn bộ mép, nền ngẫu nhiên thì không.
    private static void evalAt(float[] L, int S, int[] hist, int cx, int cy, int[] P, double[] out) {
        Arrays.fill(hist, 0);
        int n = P.length / 4;
        for (int k = 0; k < P.length; k += 4) {
            double iin = L[(cy + P[k + 1]) * S + cx + P[k]], iout = L[(cy + P[k + 3]) * S + cx + P[k + 2]];
            double a = (iin - iout) / Math.max(255 - iout, 20);
            hist[Math.min(159, Math.max(0, (int) Math.floor((a + 1) * 50)))]++;
        }
        int acc = 0, mb = 0;
        for (; mb < 160; mb++) { acc += hist[mb]; if (acc * 2 >= n) break; }
        int fr = 0;
        for (int b = Math.max(0, mb - 3); b <= Math.min(159, mb + 3); b++) fr += hist[b];
        out[0] = (mb + 0.5) / 50 - 1;
        out[1] = n == 0 ? 0 : (double) fr / n;
    }

    // ---------- Xóa bằng cách đảo ngược lớp phủ ----------
    // Ảnh có watermark: I = B*(1 - a*m) + 255*a*m  =>  B = (I - 255*a*m) / (1 - a*m).
    static boolean insideStar(int dx, int dy, double sc, double off) {
        double t = 48 * sc;
        double vx = starHalf(Math.min(Math.abs(dy), t), sc), vy = starHalf(Math.min(Math.abs(dx), t), sc);
        return Math.abs(dx) <= vx + off && Math.abs(dy) <= vy + off;
    }

    static double coverage(int dx, int dy, double sc) {
        double vx = starHalf(dy, sc), vy = starHalf(dx, sc);
        if (vx < 0 || vy < 0) return 0;
        return Math.max(0, Math.min(1, Math.min(vx - Math.abs(dx) + 0.5, vy - Math.abs(dy) + 0.5)));
    }

    static boolean repairAlpha(byte[] px, int W, int H, Found d) {
        int cx = d.cx, cy = d.cy;
        double sc = d.sc;
        int h = (int) Math.ceil(48 * sc) + 5;
        if (cx - h < 0 || cy - h < 0 || cx + h >= W || cy + h >= H) return false;

        // Ước lượng độ đục từ các cặp điểm cách mép 4px (tránh vùng mép bị khử răng cưa)
        int[] P = starPairs(sc, 4, 4).pairs;
        int na = P.length / 4;
        if (na == 0) return false;
        double[] al = new double[na];
        for (int k = 0, j = 0; k < P.length; k += 4, j++) {
            double iin = lum(px, W, cx + P[k], cy + P[k + 1]), iout = lum(px, W, cx + P[k + 2], cy + P[k + 3]);
            al[j] = (iin - iout) / Math.max(255 - iout, 20);
        }
        Arrays.sort(al);
        double alpha = al[na >> 1];
        if (!(alpha > 0.05 && alpha < 0.95)) return false;

        int n = 2 * h + 1;
        float[] buf = new float[n * n * 3];
        int[] band = new int[n * n];
        int nb = 0;
        for (int dy = -h; dy <= h; dy++)
            for (int dx = -h; dx <= h; dx++) {
                int i = (dy + h) * n + dx + h, q = ((cy + dy) * W + cx + dx) * C;
                double am = alpha * coverage(dx, dy, sc);
                for (int c = 0; c < 3; c++)
                    buf[i * 3 + c] = (float) Math.max(0, Math.min(255, (u(px, q + c) - 255 * am) / (1 - am)));
                if (Math.abs(dx) < h && Math.abs(dy) < h && insideStar(dx, dy, sc, 2.5) && !insideStar(dx, dy, sc, -2.5)) band[nb++] = i;
            }
        // Làm mượt dải mép mỏng (nơi khử răng cưa khiến phép đảo không chính xác)
        for (int it = 0; it < 60; it++)
            for (int t = 0; t < nb; t++) {
                int i = band[t];
                for (int c = 0; c < 3; c++)
                    buf[i * 3 + c] = (buf[(i - 1) * 3 + c] + buf[(i + 1) * 3 + c] + buf[(i - n) * 3 + c] + buf[(i + n) * 3 + c]) / 4;
            }

        for (int dy = -h; dy <= h; dy++)
            for (int dx = -h; dx <= h; dx++) {
                int i = (dy + h) * n + dx + h, q = ((cy + dy) * W + cx + dx) * C;
                for (int c = 0; c < 3; c++) px[q + c] = (byte) Math.round(buf[i * 3 + c]);
            }
        return true;
    }

    private static double lum(byte[] px, int W, int x, int y) {
        int q = (y * W + x) * C;
        return 0.299 * u(px, q) + 0.587 * u(px, q + 1) + 0.114 * u(px, q + 2);
    }

    // ---------- Vá vùng watermark bằng kết cấu lân cận ----------
    static byte[] dilateWindow(byte[] mask, int W, int bx0, int by0, int bx1, int by1, int r) {
        int w = bx1 - bx0 + 1, h = by1 - by0 + 1;
        byte[] sub = new byte[w * h];
        for (int y = 0; y < h; y++) System.arraycopy(mask, (by0 + y) * W + bx0, sub, y * w, w);
        return dilate(sub, w, h, r);
    }

    static boolean repair(byte[] px, int W, int H, Found wm, byte[] avoid) {
        int grow = (int) Math.round(wm.size * 0.08) + 3, ringW = 6, pad = grow + ringW + 1;
        int bx0 = Math.max(0, wm.x0 - pad), by0 = Math.max(0, wm.y0 - pad);
        int bx1 = Math.min(W - 1, wm.x1 + pad), by1 = Math.min(H - 1, wm.y1 + pad);
        int w = bx1 - bx0 + 1, h = by1 - by0 + 1;

        byte[] area = dilateWindow(wm.mask, W, bx0, by0, bx1, by1, grow);   // vùng sẽ thay
        byte[] outer = dilate(area, w, h, ringW);
        int nRing = 0, nInner = 0;
        for (int i = 0; i < w * h; i++) { if (outer[i] != 0 && area[i] == 0) nRing++; if (area[i] != 0) nInner++; }
        if (nRing == 0 || nInner == 0) return false;
        int[] ring = new int[nRing], inner = new int[nInner];
        for (int i = 0, a = 0, b = 0; i < w * h; i++) {
            if (outer[i] != 0 && area[i] == 0) ring[a++] = i;
            if (area[i] != 0) inner[b++] = i;
        }
        double[] mu = new double[3];
        for (int i : ring) {
            int q = ((by0 + i / w) * W + bx0 + (i % w)) * C;
            for (int c = 0; c < 3; c++) mu[c] += (double) u(px, q + c) / nRing;
        }
        double v2 = 0;
        for (int i : ring) { double d = dist(px, ((by0 + i / w) * W + bx0 + (i % w)) * C, mu); v2 += d * d; }
        double tol = 3 * Math.sqrt(v2 / nRing) + 12;

        // Thử nhiều hướng/khoảng dịch, chọn chỗ có viền khớp nhất với xung quanh
        boolean have = false;
        int bestDx = 0, bestDy = 0;
        double bestCost = 0;
        double[] fs = { 1.05, 1.25, 1.5, 1.8 };
        for (int a = 0; a < 360; a += 10) {
            for (double f : fs) {
                int dx = (int) Math.round(Math.cos((a * Math.PI) / 180) * wm.size * f);
                int dy = (int) Math.round(Math.sin((a * Math.PI) / 180) * wm.size * f);
                if (bx0 + dx < 0 || by0 + dy < 0 || bx1 + dx >= W || by1 + dy >= H) continue;
                boolean bad = false;
                for (int y = 0; y < h && !bad; y += 2)
                    for (int x = 0; x < w; x += 2)
                        if (outer[y * w + x] != 0 && avoid[(by0 + y + dy) * W + bx0 + x + dx] != 0) { bad = true; break; }
                if (bad) continue;
                // (1) viền quanh chỗ lấy mẫu phải giống viền quanh watermark
                double ssd = 0;
                for (int i : ring) {
                    int x = bx0 + (i % w), y = by0 + i / w;
                    int p = (y * W + x) * C, q = ((y + dy) * W + x + dx) * C;
                    for (int c = 0; c < 3; c++) { int d = u(px, p + c) - u(px, q + c); ssd += d * d; }
                }
                // (2) bên trong mảnh vá không được chứa chi tiết lạ so với viền
                int out = 0;
                for (int i : inner) {
                    int x = bx0 + (i % w) + dx, y = by0 + i / w + dy, q = (y * W + x) * C;
                    if (dist(px, q, mu) > tol) out++;
                }
                double cost = (ssd / nRing) * (1 + 80 * ((double) out / nInner));
                if (!have || cost < bestCost) { have = true; bestCost = cost; bestDx = dx; bestDy = dy; }
            }
        }
        if (!have) return false;

        // Trộn mềm mép
        int fr = Math.max(1, grow / 2);
        float[] af = new float[w * h];
        for (int i = 0; i < w * h; i++) af[i] = area[i];
        float[] alpha = boxBlur(boxBlur(af, w, h, fr), w, h, fr);
        byte[] src = px.clone();
        for (int y = 0; y < h; y++)
            for (int x = 0; x < w; x++) {
                int X = bx0 + x, Y = by0 + y;
                double al = Math.min(1, alpha[y * w + x] * 1.5);
                if (wm.mask[Y * W + X] != 0) al = 1;
                if (al <= 0) continue;
                int p = (Y * W + X) * C, q = ((Y + bestDy) * W + X + bestDx) * C;
                for (int c = 0; c < 3; c++) px[p + c] = (byte) Math.round(u(src, q + c) * al + u(src, p + c) * (1 - al));
            }
        return true;
    }

    private static double dist(byte[] px, int q, double[] mu) {
        double a = u(px, q) - mu[0], b = u(px, q + 1) - mu[1], c = u(px, q + 2) - mu[2];
        return Math.sqrt(a * a + b * b + c * c);
    }

    // ---------- Chương trình chính ----------

    /** Chỉ dò, không sửa ảnh. */
    public static Result detectAll(byte[] px, int W, int H, Cancel cancel) {
        Result res = new Result();
        // Hai cách dò: theo độ đục lớp phủ (chính xác, giữ chi tiết nền) và theo hình dạng (dự phòng)
        List<Found> byAlpha = detectAlpha(px, W, H, cancel);
        byte[] covered = new byte[W * H];
        for (Found d : byAlpha)
            for (int y = d.y0; y <= d.y1; y++) for (int x = d.x0; x <= d.x1; x++) if (d.mask[y * W + x] != 0) covered[y * W + x] = 1;
        res.found.addAll(byAlpha);
        for (Found f : detect(px, W, H, cancel)) {
            int tot = 0, cov = 0;
            for (int y = f.y0; y <= f.y1; y++) for (int x = f.x0; x <= f.x1; x++) if (f.mask[y * W + x] != 0) { tot++; cov += covered[y * W + x]; }
            if (cov < tot * 0.5) res.found.add(f);   // bỏ nếu đã được cách dò theo độ đục bao phủ
        }
        return res;
    }

    /** Dò rồi xóa watermark trực tiếp trên mảng px (RGB). */
    public static Result process(byte[] px, int W, int H, Cancel cancel) {
        Result res = detectAll(px, W, H, cancel);
        if (!res.hasWatermark()) return res;
        List<Found> toPatch = new ArrayList<>();
        for (Found f : res.found) if (!f.byAlpha) toPatch.add(f);
        for (Found d : res.found) {
            if (!d.byAlpha) continue;
            if (repairAlpha(px, W, H, d)) res.fixed++; else toPatch.add(d);
        }
        byte[] avoid = new byte[W * H];
        for (Found f : toPatch) {
            byte[] grown = dilateWindow(f.mask, W, 0, 0, W - 1, H - 1, (int) Math.round(f.size * 0.08) + 3);
            for (int i = 0; i < W * H; i++) if (grown[i] != 0) avoid[i] = 1;
        }
        for (Found f : toPatch) if (repair(px, W, H, f, avoid)) res.fixed++;
        return res;
    }
}

package com.geminiclean.app;

import android.graphics.Bitmap;
import android.graphics.BitmapFactory;
import android.graphics.ColorSpace;
import android.media.ExifInterface;

import java.io.ByteArrayInputStream;
import java.io.File;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.OutputStream;

/** Giải mã ảnh thành mảng RGB cho WatermarkRemover và mã hóa lại đúng định dạng gốc. */
final class ImageCodec {
    private ImageCodec() {}

    enum Fmt {
        JPEG("image/jpeg", ".jpg"), PNG("image/png", ".png"), WEBP("image/webp", ".webp");
        final String mime, ext;
        Fmt(String mime, String ext) { this.mime = mime; this.ext = ext; }
    }

    static final class Decoded {
        int width, height;
        int[] argb;   // giữ kênh alpha gốc
        byte[] px;    // RGB, 3 byte mỗi điểm
        Fmt fmt;
    }

    /** Nhận dạng định dạng theo chữ ký đầu file; null nếu không hỗ trợ ghi lại. */
    static Fmt sniff(byte[] b) {
        if (b.length > 3 && (b[0] & 0xFF) == 0xFF && (b[1] & 0xFF) == 0xD8 && (b[2] & 0xFF) == 0xFF) return Fmt.JPEG;
        if (b.length > 8 && (b[0] & 0xFF) == 0x89 && b[1] == 'P' && b[2] == 'N' && b[3] == 'G') return Fmt.PNG;
        if (b.length > 12 && b[0] == 'R' && b[1] == 'I' && b[2] == 'F' && b[3] == 'F'
                && b[8] == 'W' && b[9] == 'E' && b[10] == 'B' && b[11] == 'P') return Fmt.WEBP;
        return null;
    }

    static Decoded decode(byte[] data, Fmt fmt) throws IOException {
        BitmapFactory.Options o = new BitmapFactory.Options();
        o.inPreferredConfig = Bitmap.Config.ARGB_8888;
        o.inPreferredColorSpace = ColorSpace.get(ColorSpace.Named.SRGB);
        o.inScaled = false;
        Bitmap bmp = BitmapFactory.decodeByteArray(data, 0, data.length, o);
        if (bmp == null) throw new IOException("không đọc được ảnh");
        Decoded d = new Decoded();
        d.fmt = fmt;
        d.width = bmp.getWidth();
        d.height = bmp.getHeight();
        int n = d.width * d.height;
        d.argb = new int[n];
        bmp.getPixels(d.argb, 0, d.width, 0, 0, d.width, d.height);
        bmp.recycle();
        d.px = new byte[n * 3];
        for (int i = 0; i < n; i++) {
            int c = d.argb[i];
            d.px[i * 3] = (byte) (c >> 16);
            d.px[i * 3 + 1] = (byte) (c >> 8);
            d.px[i * 3 + 2] = (byte) c;
        }
        return d;
    }

    /** Ghi ảnh đã sửa ra file, cùng định dạng với ảnh gốc (JPEG/WebP chất lượng 95, PNG không mất dữ liệu). */
    static void encode(Decoded d, File out) throws IOException {
        int n = d.width * d.height;
        boolean hasAlpha = false;
        for (int i = 0; i < n; i++) {
            int a = d.argb[i] & 0xFF000000;
            if (a != 0xFF000000) hasAlpha = true;
            d.argb[i] = a | ((d.px[i * 3] & 0xFF) << 16) | ((d.px[i * 3 + 1] & 0xFF) << 8) | (d.px[i * 3 + 2] & 0xFF);
        }
        d.px = null; // giải phóng bộ nhớ sớm
        Bitmap bmp = Bitmap.createBitmap(d.argb, d.width, d.height, Bitmap.Config.ARGB_8888);
        bmp.setHasAlpha(hasAlpha);
        Bitmap.CompressFormat cf;
        int q;
        switch (d.fmt) {
            case JPEG: cf = Bitmap.CompressFormat.JPEG; q = 95; break;
            case WEBP: cf = Bitmap.CompressFormat.WEBP_LOSSY; q = 95; break;
            default: cf = Bitmap.CompressFormat.PNG; q = 100; break;
        }
        try (OutputStream os = new FileOutputStream(out)) {
            if (!bmp.compress(cf, q, os)) throw new IOException("không mã hóa được ảnh");
        } finally {
            bmp.recycle();
        }
    }

    private static final String[] EXIF_TAGS = {
        "Orientation", "DateTime", "DateTimeOriginal", "DateTimeDigitized",
        "OffsetTime", "OffsetTimeOriginal", "OffsetTimeDigitized",
        "SubSecTime", "SubSecTimeOriginal", "SubSecTimeDigitized",
        "Make", "Model", "Software", "Artist", "Copyright", "ImageDescription", "UserComment",
        "GPSLatitude", "GPSLatitudeRef", "GPSLongitude", "GPSLongitudeRef",
        "GPSAltitude", "GPSAltitudeRef", "GPSTimeStamp", "GPSDateStamp",
    };

    /** Chép các thẻ EXIF chính (ngày chụp, hướng xoay, GPS...) từ ảnh JPEG gốc sang file mới. */
    static void copyExif(byte[] original, File out) {
        try {
            ExifInterface src = new ExifInterface(new ByteArrayInputStream(original));
            ExifInterface dst = new ExifInterface(out.getAbsolutePath());
            boolean any = false;
            for (String t : EXIF_TAGS) {
                String v = src.getAttribute(t);
                if (v != null) { dst.setAttribute(t, v); any = true; }
            }
            if (any) dst.saveAttributes();
        } catch (Exception ignored) {
            // EXIF chỉ là phụ; lỗi ở đây không ảnh hưởng việc xóa watermark
        }
    }
}

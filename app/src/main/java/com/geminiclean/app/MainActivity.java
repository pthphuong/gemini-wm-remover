package com.geminiclean.app;

import android.app.Activity;
import android.app.PendingIntent;
import android.content.ContentResolver;
import android.content.ContentUris;
import android.content.ContentValues;
import android.content.Intent;
import android.content.pm.PackageManager;
import android.content.res.Configuration;
import android.database.Cursor;
import android.graphics.Bitmap;
import android.graphics.Color;
import android.graphics.Insets;
import android.graphics.Typeface;
import android.graphics.drawable.GradientDrawable;
import android.net.Uri;
import android.os.Build;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.os.SystemClock;
import android.provider.MediaStore;
import android.provider.OpenableColumns;
import android.util.LruCache;
import android.util.Size;
import android.view.Gravity;
import android.view.View;
import android.view.ViewGroup;
import android.view.Window;
import android.view.WindowInsets;
import android.view.WindowInsetsController;
import android.widget.BaseAdapter;
import android.widget.Button;
import android.widget.FrameLayout;
import android.widget.GridView;
import android.widget.ImageView;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.Switch;
import android.widget.TextView;

import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.FileInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

public class MainActivity extends Activity {
    private static final int REQ_PERM = 1, REQ_WRITE = 2;
    private static final String P_IMAGES = "android.permission.READ_MEDIA_IMAGES";
    private static final String P_PARTIAL = "android.permission.READ_MEDIA_VISUAL_USER_SELECTED";
    private static final String P_LEGACY = "android.permission.READ_EXTERNAL_STORAGE";
    private static final String COPY_DIR = "Pictures/GeminiClean";

    /** Một ảnh trong kho ảnh. */
    private static final class Item {
        final Uri uri;
        final String name;
        Item(Uri uri, String name) { this.uri = uri; this.name = name; }
    }

    /** Một ảnh đã xử lý xong, đang chờ ghi. */
    private static final class Job {
        Uri uri;
        String name;
        File out;
        String mime;
        boolean mediaStore;
    }

    private final Handler main = new Handler(Looper.getMainLooper());
    private final ExecutorService worker = Executors.newSingleThreadExecutor();
    private final ExecutorService io = Executors.newSingleThreadExecutor();
    private final ExecutorService thumbPool = Executors.newFixedThreadPool(3);
    private LruCache<Uri, Bitmap> thumbs;

    private final List<Item> items = new ArrayList<>();
    private final LinkedHashSet<Uri> selected = new LinkedHashSet<>();
    private final List<Job> pending = new ArrayList<>();
    private volatile boolean destroyed;
    private boolean busy, onlyGemini;
    private String lastSummary;
    private float density;
    private int thumbPx;

    private TextView status, logView, emptyView, partialNote;
    private ScrollView logScroll;
    private Button btnProcess, btnClear, btnAll, btnPerm, btnMore;
    private LinearLayout permPanel;
    private GridView grid;
    private Adapter adapter;
    private final StringBuilder logText = new StringBuilder();

    // ---------------------------------------------------------------- vòng đời

    @Override
    protected void onCreate(Bundle state) {
        super.onCreate(state);
        requestWindowFeature(Window.FEATURE_NO_TITLE);
        density = getResources().getDisplayMetrics().density;
        thumbPx = dp(160);
        int cacheKb = (int) (Runtime.getRuntime().maxMemory() / 1024 / 8);
        thumbs = new LruCache<Uri, Bitmap>(cacheKb) {
            @Override protected int sizeOf(Uri key, Bitmap value) { return value.getByteCount() / 1024; }
        };
        buildUi();
        setupSystemBars();

        if (state == null && isShareIntent(getIntent())) handleShare(getIntent());
        if (hasAnyAccess()) loadImages(); else showPermissionPanel();
    }

    @Override
    protected void onNewIntent(Intent intent) {
        super.onNewIntent(intent);
        if (isShareIntent(intent)) handleShare(intent);
    }

    @Override
    protected void onResume() {
        super.onResume();
        // Người dùng có thể đã đổi quyền hoặc chọn thêm ảnh trong Cài đặt
        if (!busy && hasAnyAccess()) loadImages();
    }

    @Override
    public void onConfigurationChanged(Configuration c) {
        super.onConfigurationChanged(c);
        // Gập/mở máy: lưới tự chia lại số cột. Chỉ dựng lại giao diện khi mật độ điểm ảnh thay đổi.
        float d = getResources().getDisplayMetrics().density;
        if (d != density && !busy && pending.isEmpty()) recreate();
    }

    @Override
    protected void onDestroy() {
        destroyed = true;
        worker.shutdownNow();
        io.shutdownNow();
        thumbPool.shutdownNow();
        File[] old = new File(getCacheDir(), "out").listFiles();
        if (old != null && pending.isEmpty()) for (File f : old) f.delete();
        super.onDestroy();
    }

    // ---------------------------------------------------------------- giao diện

    private int dp(float v) { return Math.round(v * density); }

    private void buildUi() {
        LinearLayout root = new LinearLayout(this);
        root.setOrientation(LinearLayout.VERTICAL);

        LinearLayout header = new LinearLayout(this);
        header.setOrientation(LinearLayout.VERTICAL);
        header.setPadding(dp(16), dp(12), dp(16), dp(4));
        TextView title = new TextView(this);
        title.setText("Xóa watermark Gemini");
        title.setTextSize(22);
        title.setTypeface(Typeface.DEFAULT_BOLD);
        header.addView(title);
        status = new TextView(this);
        status.setTextSize(14);
        status.setAlpha(0.75f);
        status.setPadding(0, dp(4), 0, 0);
        header.addView(status);

        Switch filter = new Switch(this);
        filter.setText("Chỉ hiện ảnh có tên Gemini_…");
        filter.setTextSize(14);
        filter.setPadding(0, dp(6), 0, dp(2));
        filter.setOnCheckedChangeListener((b, on) -> { onlyGemini = on; loadImages(); });
        header.addView(filter);
        root.addView(header);

        LinearLayout bar = new LinearLayout(this);
        bar.setOrientation(LinearLayout.HORIZONTAL);
        bar.setPadding(dp(12), 0, dp(12), dp(6));
        btnAll = button("Chọn hết", v -> {
            for (Item it : items) selected.add(it.uri);
            refreshGrid();
        });
        btnClear = button("Bỏ chọn", v -> { selected.clear(); refreshGrid(); });
        btnProcess = button("Xóa watermark", v -> process(new ArrayList<>(selected)));
        bar.addView(btnAll, new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));
        bar.addView(btnClear, new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));
        bar.addView(btnProcess, new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1.6f));
        root.addView(bar);

        permPanel = new LinearLayout(this);
        permPanel.setOrientation(LinearLayout.VERTICAL);
        permPanel.setPadding(dp(16), dp(24), dp(16), dp(24));
        permPanel.setGravity(Gravity.CENTER_HORIZONTAL);
        TextView pt = new TextView(this);
        pt.setText("Ứng dụng cần quyền xem ảnh để hiện kho ảnh của bạn.\n"
                + "Bạn cũng có thể mở Samsung Gallery, chọn ảnh rồi bấm Chia sẻ → \"Xóa WM Gemini\".");
        pt.setGravity(Gravity.CENTER);
        pt.setTextSize(15);
        permPanel.addView(pt);
        btnPerm = button("Cấp quyền truy cập ảnh", v -> requestPhotoPermission());
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        lp.topMargin = dp(12);
        permPanel.addView(btnPerm, lp);
        permPanel.setVisibility(View.GONE);
        root.addView(permPanel);

        LinearLayout partial = new LinearLayout(this);
        partial.setOrientation(LinearLayout.HORIZONTAL);
        partial.setGravity(Gravity.CENTER_VERTICAL);
        partial.setPadding(dp(16), 0, dp(12), dp(4));
        partialNote = new TextView(this);
        partialNote.setText("Bạn mới cho phép xem một số ảnh.");
        partialNote.setTextSize(13);
        partial.addView(partialNote, new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));
        btnMore = button("Chọn thêm ảnh", v -> requestPhotoPermission());
        partial.addView(btnMore);
        partial.setVisibility(View.GONE);
        partialNote.setTag(partial);
        root.addView(partial);

        FrameLayout gridBox = new FrameLayout(this);
        grid = new GridView(this);
        grid.setNumColumns(GridView.AUTO_FIT);
        grid.setColumnWidth(dp(108));
        grid.setStretchMode(GridView.STRETCH_COLUMN_WIDTH);
        grid.setHorizontalSpacing(dp(3));
        grid.setVerticalSpacing(dp(3));
        grid.setPadding(dp(3), 0, dp(3), dp(3));
        grid.setClipToPadding(false);
        adapter = new Adapter();
        grid.setAdapter(adapter);
        grid.setOnItemClickListener((p, v, pos, id) -> {
            if (busy) return;
            Uri u = items.get(pos).uri;
            if (!selected.remove(u)) selected.add(u);
            refreshGrid();
        });
        gridBox.addView(grid);
        emptyView = new TextView(this);
        emptyView.setGravity(Gravity.CENTER);
        emptyView.setTextSize(15);
        emptyView.setPadding(dp(24), dp(24), dp(24), dp(24));
        gridBox.addView(emptyView, new FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT));
        grid.setEmptyView(emptyView);
        root.addView(gridBox, new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f));

        logScroll = new ScrollView(this);
        logView = new TextView(this);
        logView.setTypeface(Typeface.MONOSPACE);
        logView.setTextSize(12);
        logView.setPadding(dp(16), dp(8), dp(16), dp(8));
        logView.setTextIsSelectable(true);
        logScroll.addView(logView);
        GradientDrawable logBg = new GradientDrawable();
        logBg.setColor(0x1A808080);
        logScroll.setBackground(logBg);
        logScroll.setVisibility(View.GONE);
        root.addView(logScroll, new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, dp(150)));

        setContentView(root);
        root.setOnApplyWindowInsetsListener((v, insets) -> {
            Insets i = insets.getInsets(WindowInsets.Type.systemBars() | WindowInsets.Type.displayCutout());
            v.setPadding(i.left, i.top, i.right, i.bottom);
            return WindowInsets.CONSUMED;
        });
        updateUi();
    }

    private Button button(String text, View.OnClickListener l) {
        Button b = new Button(this);
        b.setText(text);
        b.setAllCaps(false);
        b.setOnClickListener(l);
        return b;
    }

    private void setupSystemBars() {
        boolean night = (getResources().getConfiguration().uiMode & Configuration.UI_MODE_NIGHT_MASK)
                == Configuration.UI_MODE_NIGHT_YES;
        WindowInsetsController c = getWindow().getInsetsController();
        if (c != null) {
            int mask = WindowInsetsController.APPEARANCE_LIGHT_STATUS_BARS
                    | WindowInsetsController.APPEARANCE_LIGHT_NAVIGATION_BARS;
            c.setSystemBarsAppearance(night ? 0 : mask, mask);
        }
    }

    private void refreshGrid() {
        adapter.notifyDataSetChanged();
        updateUi();
    }

    private void updateUi() {
        int n = selected.size();
        btnProcess.setText(n > 0 ? "Xóa watermark (" + n + ")" : "Xóa watermark");
        btnProcess.setEnabled(!busy && n > 0);
        btnClear.setEnabled(!busy && n > 0);
        btnAll.setEnabled(!busy && !items.isEmpty());
        if (!busy) {
            if (n > 0) lastSummary = null;
            status.setText(n > 0 ? "Đã chọn " + n + " ảnh. Chỉ ảnh có watermark mới bị ghi đè."
                    : lastSummary != null ? lastSummary
                    : "Chạm vào ảnh để chọn (" + items.size() + " ảnh).");
        }
    }

    private void setBusy(boolean b) {
        busy = b;
        grid.setAlpha(b ? 0.6f : 1f);
        updateUi();
    }

    private void setStatus(final String s) { main.post(() -> status.setText(s)); }

    private void log(final String s) {
        main.post(() -> {
            if (logText.length() > 0) logText.append('\n');
            logText.append(s);
            logView.setText(logText);
            logScroll.setVisibility(View.VISIBLE);
            logScroll.post(() -> logScroll.fullScroll(View.FOCUS_DOWN));
        });
    }

    /** Ô vuông trong lưới. */
    private static final class SquareFrame extends FrameLayout {
        SquareFrame(Activity a) { super(a); }
        @Override protected void onMeasure(int w, int h) { super.onMeasure(w, w); }
    }

    private static final class Holder {
        ImageView image;
        View overlay;
        TextView badge;
    }

    private final class Adapter extends BaseAdapter {
        @Override public int getCount() { return items.size(); }
        @Override public Object getItem(int p) { return items.get(p); }
        @Override public long getItemId(int p) { return p; }

        @Override
        public View getView(int pos, View convert, ViewGroup parent) {
            Holder h;
            View cell = convert;
            if (cell == null) {
                SquareFrame f = new SquareFrame(MainActivity.this);
                h = new Holder();
                h.image = new ImageView(MainActivity.this);
                h.image.setScaleType(ImageView.ScaleType.CENTER_CROP);
                h.image.setBackgroundColor(0x22808080);
                f.addView(h.image, new FrameLayout.LayoutParams(
                        ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT));
                h.overlay = new View(MainActivity.this);
                GradientDrawable ov = new GradientDrawable();
                ov.setColor(0x551A73E8);
                ov.setStroke(dp(3), 0xFF1A73E8);
                h.overlay.setBackground(ov);
                f.addView(h.overlay, new FrameLayout.LayoutParams(
                        ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT));
                h.badge = new TextView(MainActivity.this);
                h.badge.setText("✓");
                h.badge.setTextColor(Color.WHITE);
                h.badge.setTextSize(14);
                h.badge.setTypeface(Typeface.DEFAULT_BOLD);
                h.badge.setGravity(Gravity.CENTER);
                GradientDrawable bg = new GradientDrawable();
                bg.setShape(GradientDrawable.OVAL);
                bg.setColor(0xFF1A73E8);
                bg.setStroke(dp(2), Color.WHITE);
                h.badge.setBackground(bg);
                FrameLayout.LayoutParams blp = new FrameLayout.LayoutParams(dp(26), dp(26), Gravity.TOP | Gravity.END);
                blp.setMargins(dp(6), dp(6), dp(6), dp(6));
                f.addView(h.badge, blp);
                f.setTag(h);
                cell = f;
            } else {
                h = (Holder) cell.getTag();
            }
            Item it = items.get(pos);
            bindThumb(h.image, it.uri);
            boolean sel = selected.contains(it.uri);
            h.overlay.setVisibility(sel ? View.VISIBLE : View.GONE);
            h.badge.setVisibility(sel ? View.VISIBLE : View.GONE);
            return cell;
        }
    }

    private void bindThumb(final ImageView iv, final Uri uri) {
        iv.setTag(uri);
        Bitmap b = thumbs.get(uri);
        if (b != null) { iv.setImageBitmap(b); return; }
        iv.setImageDrawable(null);
        final ContentResolver cr = getContentResolver();
        final int sz = thumbPx;
        thumbPool.execute(() -> {
            if (destroyed || !uri.equals(iv.getTag())) return;
            Bitmap bm;
            try { bm = cr.loadThumbnail(uri, new Size(sz, sz), null); } catch (Exception e) { return; }
            final Bitmap fb = bm;
            main.post(() -> {
                if (destroyed) return;
                thumbs.put(uri, fb);
                if (uri.equals(iv.getTag())) iv.setImageBitmap(fb);
            });
        });
    }

    // ---------------------------------------------------------------- quyền & kho ảnh

    private boolean granted(String p) { return checkSelfPermission(p) == PackageManager.PERMISSION_GRANTED; }

    private boolean hasFullAccess() {
        return Build.VERSION.SDK_INT >= 33 ? granted(P_IMAGES) : granted(P_LEGACY);
    }

    private boolean hasAnyAccess() {
        return hasFullAccess() || (Build.VERSION.SDK_INT >= 34 && granted(P_PARTIAL));
    }

    private void requestPhotoPermission() {
        String[] perms;
        if (Build.VERSION.SDK_INT >= 34) perms = new String[] { P_IMAGES, P_PARTIAL };
        else if (Build.VERSION.SDK_INT >= 33) perms = new String[] { P_IMAGES };
        else perms = new String[] { P_LEGACY };
        requestPermissions(perms, REQ_PERM);
    }

    @Override
    public void onRequestPermissionsResult(int code, String[] perms, int[] results) {
        super.onRequestPermissionsResult(code, perms, results);
        if (code != REQ_PERM) return;
        if (hasAnyAccess()) loadImages(); else showPermissionPanel();
    }

    private void showPermissionPanel() {
        permPanel.setVisibility(View.VISIBLE);
        ((View) partialNote.getTag()).setVisibility(View.GONE);
        emptyView.setText("");
        status.setText("Chưa có quyền xem ảnh.");
    }

    private void loadImages() {
        permPanel.setVisibility(View.GONE);
        ((View) partialNote.getTag()).setVisibility(hasFullAccess() ? View.GONE : View.VISIBLE);
        emptyView.setText("Đang tải ảnh…");
        final boolean gem = onlyGemini;
        final ContentResolver cr = getContentResolver();
        io.execute(() -> {
            final List<Item> list = new ArrayList<>();
            Uri coll = MediaStore.Images.Media.EXTERNAL_CONTENT_URI;
            String[] proj = { MediaStore.Images.Media._ID, MediaStore.Images.Media.DISPLAY_NAME };
            String sel = gem ? MediaStore.Images.Media.DISPLAY_NAME + " LIKE ?" : null;
            String[] args = gem ? new String[] { "Gemini%" } : null;
            try (Cursor c = cr.query(coll, proj, sel, args, MediaStore.Images.Media.DATE_ADDED + " DESC")) {
                if (c != null) {
                    int ci = c.getColumnIndexOrThrow(MediaStore.Images.Media._ID);
                    int cn = c.getColumnIndexOrThrow(MediaStore.Images.Media.DISPLAY_NAME);
                    while (c.moveToNext()) {
                        long id = c.getLong(ci);
                        list.add(new Item(ContentUris.withAppendedId(coll, id), c.getString(cn)));
                    }
                }
            } catch (Exception e) {
                log("Lỗi đọc kho ảnh: " + e.getMessage());
            }
            main.post(() -> {
                if (destroyed) return;
                items.clear();
                items.addAll(list);
                Set<Uri> visible = new HashSet<>();
                for (Item it : list) visible.add(it.uri);
                selected.retainAll(visible);
                emptyView.setText(gem ? "Không có ảnh nào tên bắt đầu bằng \"Gemini\"." : "Không có ảnh nào.");
                refreshGrid();
            });
        });
    }

    // ---------------------------------------------------------------- nhận ảnh qua Chia sẻ

    private static boolean isShareIntent(Intent i) {
        return i != null && (Intent.ACTION_SEND.equals(i.getAction()) || Intent.ACTION_SEND_MULTIPLE.equals(i.getAction()));
    }

    @SuppressWarnings("deprecation")
    private void handleShare(Intent intent) {
        List<Uri> uris = new ArrayList<>();
        if (Intent.ACTION_SEND.equals(intent.getAction())) {
            Uri u = Build.VERSION.SDK_INT >= 33
                    ? intent.getParcelableExtra(Intent.EXTRA_STREAM, Uri.class)
                    : (Uri) intent.getParcelableExtra(Intent.EXTRA_STREAM);
            if (u != null) uris.add(u);
        } else {
            ArrayList<Uri> list = Build.VERSION.SDK_INT >= 33
                    ? intent.getParcelableArrayListExtra(Intent.EXTRA_STREAM, Uri.class)
                    : intent.<Uri>getParcelableArrayListExtra(Intent.EXTRA_STREAM);
            if (list != null) uris.addAll(list);
        }
        if (uris.isEmpty()) return;
        log("Nhận " + uris.size() + " ảnh được chia sẻ.");
        process(uris);
    }

    // ---------------------------------------------------------------- xử lý

    private static boolean isMediaStoreUri(Uri u) {
        return MediaStore.AUTHORITY.equals(u.getAuthority()) && !u.getPathSegments().contains("picker");
    }

    private static String displayName(ContentResolver cr, Uri uri) {
        try (Cursor c = cr.query(uri, new String[] { OpenableColumns.DISPLAY_NAME }, null, null, null)) {
            if (c != null && c.moveToFirst() && !c.isNull(0)) return c.getString(0);
        } catch (Exception ignored) { }
        String s = uri.getLastPathSegment();
        return s != null ? s : "ảnh";
    }

    private static byte[] readAll(ContentResolver cr, Uri uri) throws IOException {
        try (InputStream in = cr.openInputStream(uri)) {
            if (in == null) throw new IOException("không mở được ảnh");
            ByteArrayOutputStream bo = new ByteArrayOutputStream();
            byte[] buf = new byte[1 << 16];
            int r;
            while ((r = in.read(buf)) > 0) bo.write(buf, 0, r);
            return bo.toByteArray();
        }
    }

    /** Bước 1: dò và xóa watermark, lưu kết quả tạm. Chưa đụng tới file gốc. */
    private void process(final List<Uri> uris) {
        if (busy || uris.isEmpty()) return;
        setBusy(true);
        pending.clear();
        final ContentResolver cr = getContentResolver();
        final File dir = new File(getCacheDir(), "out");
        dir.mkdirs();
        final int n = uris.size();
        log("— Kiểm tra " + n + " ảnh —");
        worker.execute(() -> {
            final List<Job> jobs = new ArrayList<>();
            int idx = 0;
            for (Uri uri : uris) {
                if (destroyed) return;
                idx++;
                final String name = displayName(cr, uri);
                setStatus("Đang kiểm tra " + idx + "/" + n + ": " + name);
                try {
                    byte[] data = readAll(cr, uri);
                    ImageCodec.Fmt fmt = ImageCodec.sniff(data);
                    if (fmt == null) { log(name + ": định dạng không hỗ trợ (chỉ JPG/PNG/WebP), bỏ qua."); continue; }
                    ImageCodec.Decoded d = ImageCodec.decode(data, fmt);
                    long t0 = SystemClock.uptimeMillis();
                    WatermarkRemover.Result r = WatermarkRemover.process(d.px, d.width, d.height, () -> destroyed);
                    long ms = SystemClock.uptimeMillis() - t0;
                    if (destroyed) return;
                    if (!r.hasWatermark()) { log(name + ": không có watermark, giữ nguyên."); continue; }
                    File out = new File(dir, "job_" + idx + fmt.ext);
                    ImageCodec.encode(d, out);
                    if (fmt == ImageCodec.Fmt.JPEG) ImageCodec.copyExif(data, out);
                    Job j = new Job();
                    j.uri = uri; j.name = name; j.out = out; j.mime = fmt.mime; j.mediaStore = isMediaStoreUri(uri);
                    jobs.add(j);
                    log(String.format(Locale.US, "%s: thấy %d vùng watermark, đã xóa %d (%.1f s).",
                            name, r.found.size(), r.fixed, ms / 1000.0));
                } catch (OutOfMemoryError e) {
                    log(name + ": ảnh quá lớn, không đủ bộ nhớ.");
                } catch (Exception e) {
                    log(name + ": lỗi - " + e.getMessage());
                }
            }
            main.post(() -> afterDetect(jobs));
        });
    }

    /** Bước 2: xin quyền ghi đè (Android hiện hộp thoại xác nhận) cho các ảnh có watermark. */
    private void afterDetect(List<Job> jobs) {
        if (destroyed) return;
        if (jobs.isEmpty()) { finishRun("Xong. Không có ảnh nào cần ghi đè."); return; }
        pending.clear();
        pending.addAll(jobs);
        List<Uri> media = new ArrayList<>();
        for (Job j : jobs) if (j.mediaStore) media.add(j.uri);
        if (media.isEmpty()) { writePending(false); return; }
        try {
            PendingIntent pi = MediaStore.createWriteRequest(getContentResolver(), media);
            status.setText("Đang chờ bạn cho phép sửa " + media.size() + " ảnh…");
            startIntentSenderForResult(pi.getIntentSender(), REQ_WRITE, null, 0, 0, 0);
        } catch (Exception e) {
            log("Không xin được quyền ghi đè (" + e.getMessage() + "), sẽ lưu bản sao.");
            for (Job j : pending) j.mediaStore = false;
            writePending(false);
        }
    }

    @Override
    protected void onActivityResult(int code, int result, Intent data) {
        super.onActivityResult(code, result, data);
        if (code != REQ_WRITE) return;
        if (pending.isEmpty()) {
            finishRun("Phiên xử lý bị gián đoạn, hãy thử lại.");
            return;
        }
        writePending(result == RESULT_OK);
    }

    /** Bước 3: ghi kết quả đè lên file gốc (hoặc lưu bản sao nếu nguồn không cho ghi). */
    private void writePending(final boolean granted) {
        final List<Job> jobs = new ArrayList<>(pending);
        pending.clear();
        final ContentResolver cr = getContentResolver();
        worker.execute(() -> {
            int ok = 0, copies = 0, refused = 0, fail = 0;
            for (Job j : jobs) {
                try {
                    if (j.mediaStore && granted) {
                        overwrite(cr, j);
                        ok++;
                        log(j.name + ": đã ghi đè.");
                    } else if (j.mediaStore) {
                        refused++;
                        log(j.name + ": bạn không cho phép, giữ nguyên file gốc.");
                    } else {
                        saveCopy(cr, j);
                        copies++;
                        log(j.name + ": nguồn này không cho ghi đè, đã lưu bản sao vào " + COPY_DIR + ".");
                    }
                } catch (Exception e) {
                    fail++;
                    log(j.name + ": ghi thất bại - " + e.getMessage());
                } finally {
                    j.out.delete();
                }
            }
            StringBuilder s = new StringBuilder("Xong.");
            if (ok > 0) s.append(" Đã ghi đè ").append(ok).append(" ảnh.");
            if (copies > 0) s.append(" Lưu bản sao ").append(copies).append(" ảnh.");
            if (refused > 0) s.append(" Bỏ qua ").append(refused).append(" ảnh.");
            if (fail > 0) s.append(" Lỗi ").append(fail).append(" ảnh.");
            final String summary = s.toString();
            main.post(() -> {
                for (Job j : jobs) thumbs.remove(j.uri);
                finishRun(summary);
            });
        });
    }

    private static void overwrite(ContentResolver cr, Job j) throws IOException {
        try (InputStream in = new FileInputStream(j.out); OutputStream os = cr.openOutputStream(j.uri, "wt")) {
            if (os == null) throw new IOException("không mở được file để ghi");
            copy(in, os);
        }
    }

    private static void saveCopy(ContentResolver cr, Job j) throws IOException {
        ContentValues v = new ContentValues();
        v.put(MediaStore.MediaColumns.DISPLAY_NAME, j.name);
        v.put(MediaStore.MediaColumns.MIME_TYPE, j.mime);
        v.put(MediaStore.MediaColumns.RELATIVE_PATH, COPY_DIR);
        v.put(MediaStore.MediaColumns.IS_PENDING, 1);
        Uri dst = cr.insert(MediaStore.Images.Media.getContentUri(MediaStore.VOLUME_EXTERNAL_PRIMARY), v);
        if (dst == null) throw new IOException("không tạo được file mới");
        try (InputStream in = new FileInputStream(j.out); OutputStream os = cr.openOutputStream(dst, "w")) {
            if (os == null) throw new IOException("không mở được file để ghi");
            copy(in, os);
        } catch (IOException e) {
            cr.delete(dst, null, null);
            throw e;
        }
        v.clear();
        v.put(MediaStore.MediaColumns.IS_PENDING, 0);
        cr.update(dst, v, null, null);
    }

    private static void copy(InputStream in, OutputStream os) throws IOException {
        byte[] buf = new byte[1 << 16];
        int r;
        while ((r = in.read(buf)) > 0) os.write(buf, 0, r);
    }

    private void finishRun(String summary) {
        log(summary);
        lastSummary = summary;
        selected.clear();
        setBusy(false);
        status.setText(summary);
        if (hasAnyAccess()) loadImages();
    }
}

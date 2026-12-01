package com.exifcopy.mobile;

import android.Manifest;
import android.app.Activity;
import android.app.AlertDialog;
import android.content.ActivityNotFoundException;
import android.content.ClipData;
import android.content.ContentResolver;
import android.content.ContentValues;
import android.content.Intent;
import android.content.pm.PackageManager;
import android.content.res.ColorStateList;
import android.database.Cursor;
import android.graphics.Typeface;
import android.graphics.drawable.GradientDrawable;
import android.net.Uri;
import android.os.Bundle;
import android.os.Build;
import android.os.Environment;
import android.os.ext.SdkExtensions;
import android.provider.MediaStore;
import android.provider.OpenableColumns;
import android.view.Gravity;
import android.view.View;
import android.widget.Button;
import android.widget.LinearLayout;
import android.widget.PopupMenu;
import android.widget.ProgressBar;
import android.widget.RadioButton;
import android.widget.RadioGroup;
import android.widget.ScrollView;
import android.widget.TextView;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.atomic.AtomicBoolean;

public final class MainActivity extends Activity {
    private static final int SOURCE_PICKER = 1;
    private static final int TARGET_PICKER = 2;
    private static final int ORIGINAL_GALLERY = 3;
    private static final int MANUAL_PAIRS = 4;
    private static final int MAX_IMAGE_BYTES = (int) Math.min(128L << 20, Runtime.getRuntime().maxMemory() / 3);
    private static final String ALBUM = "EXIF Copy";

    private static final int BACKGROUND = 0xff101d18;
    private static final int SURFACE = 0xff1a2b23;
    private static final int OUTLINE = 0xff40574a;
    private static final int TEXT = 0xffedf6ef;
    private static final int MUTED = 0xffb5c9bc;
    private static final int ACCENT = 0xffbdf2ce;
    private static final int ON_ACCENT = 0xff173628;
    private static final int ERROR = 0xffffd3bd;

    private record Selection(Uri uri, String name, long size) {}
    private record Exported(Uri uri, String name, String mime, ExifCodec.Metadata metadata) {}
    private record Job(int row, BatchPlan.Pair<Selection> pair) {}
    private record Batch(List<Job> jobs, boolean common, boolean jpeg, boolean originalsFromGallery) {}
    private record Saved(int row, Exported photo) {}
    private record Result(List<Saved> saved, int attempted, List<Job> failed, List<String> issues) {}

    private final ExecutorService worker = Executors.newSingleThreadExecutor();
    private final AtomicBoolean cancel = new AtomicBoolean();
    private List<Selection> sources = List.of();
    private List<Selection> targets = List.of();
    private boolean sourcesFromGallery;
    private boolean paired;
    private boolean galleryJpeg = true;
    private boolean running;
    private List<Saved> receipts = List.of();
    private Batch retryBatch;
    private RadioButton commonMode, pairedMode;
    private RadioButton jpgMode, nativeMode;
    private TextView modeDescription, sourceCount, targetCount, planText, resultText, issueText;
    private Button sourceButton, targetButton, filesButton, detailsButton, retryButton, action;
    private ProgressBar progress;

    @Override
    public void onCreate(Bundle state) {
        super.onCreate(state);
        getWindow().setStatusBarColor(BACKGROUND);
        getWindow().setNavigationBarColor(BACKGROUND);
        galleryJpeg = getPreferences(MODE_PRIVATE).getBoolean("galleryJpeg", true);
        if (state != null) {
            paired = state.getBoolean("paired");
            sourcesFromGallery = state.getBoolean("sourcesFromGallery");
            sources = restore(state.getStringArrayList("sources"));
            targets = restore(state.getStringArrayList("targets"));
        }
        buildView();
        refresh();
    }

    @Override
    public void onSaveInstanceState(Bundle state) {
        super.onSaveInstanceState(state);
        state.putBoolean("paired", paired);
        state.putBoolean("sourcesFromGallery", sourcesFromGallery);
        state.putStringArrayList("sources", uriStrings(sources));
        state.putStringArrayList("targets", uriStrings(targets));
    }

    @Override
    protected void onDestroy() {
        cancel.set(true);
        worker.shutdown();
        super.onDestroy();
    }

    private void buildView() {
        LinearLayout page = column();
        page.setBackgroundColor(BACKGROUND);
        setContentView(page);

        ScrollView scroll = new ScrollView(this);
        scroll.setFillViewport(false);
        scroll.setClipToPadding(false);
        page.addView(scroll, new LinearLayout.LayoutParams(-1, 0, 1));
        LinearLayout content = column();
        content.setPadding(px(18), px(23), px(18), px(9));
        scroll.addView(content, new ScrollView.LayoutParams(-1, -2));

        add(content, text("EXIF 批量复制", 33, TEXT, true), 0);
        add(content, text("把原照的拍摄信息写入成品。处理在本机完成。", 15, MUTED, false), 5);

        LinearLayout modes = card();
        add(content, modes, 20);
        add(modes, text("复制方式", 18, TEXT, true), 0);
        RadioGroup group = new RadioGroup(this);
        commonMode = radio("一张原照写入多张");
        pairedMode = radio("多张照片手动配对");
        group.addView(commonMode);
        group.addView(pairedMode);
        group.check(paired ? pairedMode.getId() : commonMode.getId());
        add(modes, group, 3);
        modeDescription = text("", 14, MUTED, false);
        add(modes, modeDescription, 3);
        group.setOnCheckedChangeListener((unused, checked) -> {
            paired = checked == pairedMode.getId();
            clearResult();
            refresh();
        });

        LinearLayout inputs = card();
        add(content, inputs, 12);
        sourceCount = text("", 15, MUTED, false);
        targetCount = text("", 15, MUTED, false);
        sourceButton = outlineButton("选来源图");
        sourceButton.setOnClickListener(view -> openOriginalGallery());
        targetButton = outlineButton("多选目标图");
        targetButton.setOnClickListener(view -> openPicker(TARGET_PICKER, true, false));
        add(inputs, pickerRow("来源图", sourceCount, sourceButton), 0);
        View divider = new View(this);
        divider.setBackgroundColor(OUTLINE);
        LinearLayout.LayoutParams line = new LinearLayout.LayoutParams(-1, px(1));
        line.topMargin = px(10);
        inputs.addView(divider, line);
        add(inputs, pickerRow("目标图", targetCount, targetButton), 10);
        add(inputs, text("来源 JPG、PNG、WebP、HEIC。目标 JPG、PNG、WebP。", 13, MUTED, false), 9);
        filesButton = outlineButton("从文件选图");
        filesButton.setOnClickListener(view -> {
            PopupMenu choices = new PopupMenu(this, view);
            choices.getMenu().add("从文件选来源图").setOnMenuItemClickListener(item -> {
                openPicker(SOURCE_PICKER, paired, true);
                return true;
            });
            choices.getMenu().add("从文件选目标图").setOnMenuItemClickListener(item -> {
                openPicker(TARGET_PICKER, true, true);
                return true;
            });
            choices.show();
        });
        add(inputs, filesButton, 8);

        LinearLayout output = card();
        add(content, output, 12);
        add(output, text("导出格式", 18, TEXT, true), 0);
        RadioGroup formats = new RadioGroup(this);
        jpgMode = radio("相册兼容 JPG");
        nativeMode = radio("保持原格式");
        formats.addView(jpgMode);
        formats.addView(nativeMode);
        formats.check(galleryJpeg ? jpgMode.getId() : nativeMode.getId());
        TextView formatHint = text("", 13, MUTED, false);
        String jpgHint = "JPG 保留原画质。PNG 和 WebP 会重新编码为高质量 JPG，透明区域填白。";
        String nativeHint = "保留目标图的格式和像素。";
        formatHint.setText(galleryJpeg ? jpgHint : nativeHint);
        formats.setOnCheckedChangeListener((unused, checked) -> {
            galleryJpeg = checked == jpgMode.getId();
            formatHint.setText(galleryJpeg ? jpgHint : nativeHint);
            getPreferences(MODE_PRIVATE).edit().putBoolean("galleryJpeg", galleryJpeg).apply();
        });
        add(output, formats, 3);
        add(output, formatHint, 3);

        planText = text("", 14, MUTED, false);
        add(content, planText, 11);
        resultText = text("", 16, ACCENT, true);
        add(content, resultText, 9);
        issueText = text("", 14, ERROR, false);
        issueText.setTextIsSelectable(true);
        add(content, issueText, 5);
        detailsButton = outlineButton("查看成品 EXIF");
        detailsButton.setOnClickListener(view -> showReceipts());
        add(content, detailsButton, 9);
        retryButton = outlineButton("重试失败组");
        retryButton.setOnClickListener(view -> {
            if (!running && retryBatch != null) runBatch(retryBatch, receipts);
        });
        add(content, retryButton, 9);
        resultText.setAccessibilityLiveRegion(View.ACCESSIBILITY_LIVE_REGION_POLITE);
        issueText.setAccessibilityLiveRegion(View.ACCESSIBILITY_LIVE_REGION_POLITE);
        clearResult();

        LinearLayout footer = column();
        footer.setPadding(px(18), px(7), px(18), px(13));
        page.addView(footer, new LinearLayout.LayoutParams(-1, -2));
        progress = new ProgressBar(this, null, android.R.attr.progressBarStyleHorizontal);
        progress.setProgressTintList(ColorStateList.valueOf(ACCENT));
        progress.setVisibility(View.GONE);
        add(footer, progress, 0);
        action = new Button(this);
        action.setAllCaps(false);
        action.setTextSize(17);
        action.setTypeface(Typeface.create("sans-serif-medium", Typeface.NORMAL));
        action.setMinHeight(px(52));
        action.setOnClickListener(view -> {
            if (running) {
                cancel.set(true);
                action.setText("正在停止…");
                action.setEnabled(false);
            } else if (paired) {
                openManualPairs();
            } else startBatch(BatchPlan.oneToMany(sources, targets), true);
        });
        add(footer, action, 5);
        add(footer, text("另存到相册 EXIF Copy。拍摄位置需要单独授权读取。", 13, MUTED, false), 6);
    }

    private LinearLayout pickerRow(String title, TextView subtitle, Button button) {
        LinearLayout row = new LinearLayout(this);
        row.setGravity(Gravity.CENTER_VERTICAL);
        LinearLayout names = column();
        add(names, text(title, 17, TEXT, true), 0);
        subtitle.setMaxLines(3);
        subtitle.setEllipsize(android.text.TextUtils.TruncateAt.END);
        add(names, subtitle, 2);
        LinearLayout.LayoutParams fill = new LinearLayout.LayoutParams(0, -2, 1);
        fill.rightMargin = px(7);
        row.addView(names, fill);
        row.addView(button, new LinearLayout.LayoutParams(-2, -2));
        return row;
    }

    private void openPicker(int request, boolean multiple, boolean filesOnly) {
        if (!filesOnly && (Build.VERSION.SDK_INT >= 33 || SdkExtensions.getExtensionVersion(30) >= 2)) {
            try {
                Intent photos = new Intent(MediaStore.ACTION_PICK_IMAGES).setType("image/*");
                if (multiple) photos.putExtra(MediaStore.EXTRA_PICK_IMAGES_MAX, MediaStore.getPickImagesMaxLimit());
                startActivityForResult(photos, request);
                return;
            } catch (ActivityNotFoundException ignored) {
                // Some Android builds do not provide the system photo picker.
            }
        }
        Intent intent = new Intent(Intent.ACTION_OPEN_DOCUMENT)
            .addCategory(Intent.CATEGORY_OPENABLE)
            .setType("image/*")
            .putExtra(Intent.EXTRA_ALLOW_MULTIPLE, multiple)
            .addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION);
        try {
            startActivityForResult(intent, request);
        } catch (ActivityNotFoundException e) {
            showResult("无法打开文件选择器。", "");
        }
    }

    private void openOriginalGallery() {
        Intent gallery = new Intent(this, OriginalGalleryActivity.class)
            .putExtra(Intent.EXTRA_ALLOW_MULTIPLE, paired);
        startActivityForResult(gallery, ORIGINAL_GALLERY);
    }

    private void openManualPairs() {
        Intent edit = new Intent(this, ManualPairActivity.class)
            .putStringArrayListExtra(ManualPairActivity.SOURCES, uriStrings(sources))
            .putStringArrayListExtra(ManualPairActivity.TARGETS, uriStrings(targets));
        startActivityForResult(edit, MANUAL_PAIRS);
    }

    @Override
    protected void onActivityResult(int request, int result, Intent intent) {
        super.onActivityResult(request, result, intent);
        if (request == MANUAL_PAIRS && result == RESULT_OK && intent != null) {
            List<Selection> editedSources = applyOrder(sources, intent.getStringArrayListExtra(ManualPairActivity.SOURCES));
            List<Selection> editedTargets = applyOrder(targets, intent.getStringArrayListExtra(ManualPairActivity.TARGETS));
            boolean execute = intent.getBooleanExtra(ManualPairActivity.EXECUTE, false);
            if (!execute && sources.equals(editedSources) && targets.equals(editedTargets)) return;
            sources = editedSources;
            targets = editedTargets;
            clearResult();
            refresh();
            if (execute) startBatch(BatchPlan.byRow(sources, targets), false);
            return;
        }
        if (result != RESULT_OK || intent == null ||
            (request != SOURCE_PICKER && request != TARGET_PICKER && request != ORIGINAL_GALLERY)) return;
        LinkedHashSet<Uri> uris = new LinkedHashSet<>();
        ClipData clip = intent.getClipData();
        if (clip != null) {
            for (int i = 0; i < clip.getItemCount(); i++) {
                Uri uri = clip.getItemAt(i).getUri();
                if (uri != null) uris.add(uri);
            }
        }
        if (intent.getData() != null) uris.add(intent.getData());
        if (uris.isEmpty()) return;
        List<Selection> picked = new ArrayList<>();
        for (Uri uri : uris) picked.add(describe(uri));
        if (request == TARGET_PICKER) targets = picked;
        else {
            sources = picked;
            sourcesFromGallery = request == ORIGINAL_GALLERY;
        }
        clearResult();
        refresh();
    }

    private Selection describe(Uri uri) {
        String name = null;
        long size = -1;
        try (Cursor cursor = getContentResolver().query(uri,
            new String[]{OpenableColumns.DISPLAY_NAME, OpenableColumns.SIZE}, null, null, null)) {
            if (cursor != null && cursor.moveToFirst()) {
                int nameIndex = cursor.getColumnIndex(OpenableColumns.DISPLAY_NAME);
                int sizeIndex = cursor.getColumnIndex(OpenableColumns.SIZE);
                if (nameIndex >= 0) name = cursor.getString(nameIndex);
                if (sizeIndex >= 0 && !cursor.isNull(sizeIndex)) size = cursor.getLong(sizeIndex);
            }
        } catch (RuntimeException ignored) {
            // Some providers allow reading a document without exposing its metadata.
        }
        return new Selection(uri, name == null || name.trim().isEmpty() ? "图片" : name, size);
    }

    private List<Selection> restore(ArrayList<String> uris) {
        List<Selection> result = new ArrayList<>();
        if (uris != null) for (String uri : uris) result.add(describe(Uri.parse(uri)));
        return result;
    }

    private ArrayList<String> uriStrings(List<Selection> selections) {
        ArrayList<String> uris = new ArrayList<>();
        for (Selection file : selections) uris.add(file.uri.toString());
        return uris;
    }

    private List<Selection> applyOrder(List<Selection> previous, ArrayList<String> ordered) {
        if (ordered == null) return previous;
        Map<String, Selection> byUri = new HashMap<>();
        for (Selection file : previous) byUri.put(file.uri.toString(), file);
        List<Selection> selections = new ArrayList<>(ordered.size());
        for (String uri : ordered) {
            Selection found = byUri.remove(uri);
            if (found != null) selections.add(found);
        }
        return selections;
    }

    private void refresh() {
        modeDescription.setText(paired
            ? "把同一次拍摄的原照和成品排在同一行。"
            : "从同一张原照复制 EXIF，写入每张目标图。");
        sourceButton.setText("相册原图");
        targetButton.setText("相册多选");
        sourceCount.setText(selectionLabel(sources, "尚未选择"));
        targetCount.setText(selectionLabel(targets, "尚未选择"));
        commonMode.setEnabled(!running);
        pairedMode.setEnabled(!running);
        sourceButton.setEnabled(!running);
        targetButton.setEnabled(!running);
        filesButton.setEnabled(!running);
        jpgMode.setEnabled(!running);
        nativeMode.setEnabled(!running);
        boolean anyImages = !sources.isEmpty() || !targets.isEmpty();
        int count = sources.size() == 1 ? targets.size() : 0;
        if (paired && anyImages) {
            planText.setText("原照 " + sources.size() + " 张 · 成品 " + targets.size() + " 张");
        } else if (!targets.isEmpty() && sources.size() > 1) {
            planText.setText("请选择一张来源图。");
        } else if (count > 0) {
            planText.setText("可处理 " + count + " 张");
        } else planText.setText("请选择来源图和目标图。");
        action.setEnabled(running || (paired ? anyImages : count > 0));
        action.setText(running ? "停止批处理" : paired ? "核对配对"
            : "复制 EXIF" + (count > 0 ? " · " + count + " 张" : ""));
        action.setTextColor(action.isEnabled() ? ON_ACCENT : MUTED);
        action.setBackground(shape(action.isEnabled() ? ACCENT : SURFACE, 0, 14));
    }

    private static String selectionLabel(List<Selection> files, String empty) {
        if (files.isEmpty()) return empty;
        if (files.size() == 1) return files.get(0).name;
        return "已选 " + files.size() + " 张";
    }

    private void startBatch(List<BatchPlan.Pair<Selection>> pairs, boolean common) {
        if (pairs.isEmpty()) {
            showResult("请先选图并核对每一组配对。", "");
            return;
        }
        List<Job> jobs = new ArrayList<>(pairs.size());
        for (int i = 0; i < pairs.size(); i++) jobs.add(new Job(i + 1, pairs.get(i)));
        runBatch(new Batch(jobs, common, galleryJpeg, sourcesFromGallery), List.of());
    }

    private void runBatch(Batch batch, List<Saved> previous) {
        running = true;
        cancel.set(false);
        clearResult();
        int total = batch.jobs.size();
        progress.setVisibility(View.VISIBLE);
        progress.setMax(total);
        progress.setProgress(0);
        showResult("正在处理 0 / " + total, "");
        refresh();
        worker.execute(() -> {
            Result result = process(batch);
            runOnUiThread(() -> finishBatch(batch, result, previous));
        });
    }

    private Result process(Batch batch) {
        List<String> issues = new ArrayList<>();
        List<Job> failed = new ArrayList<>();
        byte[] shared = null;
        if (batch.common) {
            Selection source = batch.jobs.get(0).pair.source();
            try {
                shared = readSource(source, batch.originalsFromGallery);
            } catch (Exception e) {
                issues.add("来源图 " + source.name + " · " + errorLabel(e));
                return new Result(List.of(), batch.jobs.size(), batch.jobs, issues);
            }
        }
        int done = 0;
        List<Saved> saved = new ArrayList<>();
        for (Job job : batch.jobs) {
            if (cancel.get()) break;
            BatchPlan.Pair<Selection> pair = job.pair;
            try {
                byte[] exif = batch.common ? shared : readSource(pair.source(), batch.originalsFromGallery);
                saved.add(new Saved(job.row, export(pair.target(), exif, batch.jpeg)));
            } catch (Exception e) {
                failed.add(job);
                issues.add("第 " + job.row + " 组 · " + pair.target().name + " · " + errorLabel(e));
            }
            int completed = ++done;
            runOnUiThread(() -> {
                if (isDestroyed()) return;
                progress.setProgress(completed);
                resultText.setText("正在处理 " + completed + " / " + batch.jobs.size());
            });
        }
        return new Result(saved, done, failed, issues);
    }

    private byte[] readSource(Selection file, boolean fromGallery) throws IOException {
        if (!fromGallery) return ExifCodec.source(read(file));
        if (checkSelfPermission(Manifest.permission.ACCESS_MEDIA_LOCATION) == PackageManager.PERMISSION_GRANTED) {
            try {
                Uri original = MediaStore.setRequireOriginal(file.uri);
                return ExifCodec.source(read(new Selection(original, file.name, file.size)));
            } catch (UnsupportedOperationException | SecurityException e) {
                throw new IOException("无法读取相册原件。请检查照片和拍摄位置授权，或从文件选相机原图。", e);
            }
        }
        return ExifCodec.source(read(file));
    }

    private void finishBatch(Batch batch, Result result, List<Saved> previous) {
        if (isDestroyed()) return;
        running = false;
        progress.setVisibility(View.GONE);
        boolean stopped = cancel.get() && result.attempted < batch.jobs.size();
        receipts = new ArrayList<>(previous);
        receipts.addAll(result.saved);
        receipts.sort(java.util.Comparator.comparingInt(Saved::row));
        int successful = receipts.size();
        String summary = "已保存并验证 " + successful + " 张";
        int failed = result.failed.size();
        if (failed > 0) summary += " · 失败 " + failed + " 张";
        if (stopped) summary += " · 已停止";
        if (successful > 0) summary += "，已另存到相册 EXIF Copy。";
        detailsButton.setVisibility(successful > 0 ? View.VISIBLE : View.GONE);
        retryBatch = failed == 0 ? null : new Batch(result.failed, batch.common, batch.jpeg, batch.originalsFromGallery);
        retryButton.setVisibility(failed > 0 ? View.VISIBLE : View.GONE);
        retryButton.setText("仅重试失败的 " + failed + " 组");
        showResult(summary, String.join("\n", result.issues));
        refresh();
    }

    private byte[] read(Selection file) throws IOException {
        if (file.size > MAX_IMAGE_BYTES) throw tooLarge();
        try (InputStream input = getContentResolver().openInputStream(file.uri)) {
            if (input == null) throw new IOException("无法打开文件。");
            if (file.size > 0) {
                byte[] data = new byte[(int) file.size];
                int read = 0;
                while (read < data.length) {
                    int count = input.read(data, read, data.length - read);
                    if (count < 0) return Arrays.copyOf(data, read);
                    read += count;
                }
                int next = input.read();
                if (next < 0) return data;
                if (data.length == MAX_IMAGE_BYTES) throw tooLarge();
                ByteArrayOutputStream output = new ByteArrayOutputStream(data.length);
                output.write(data);
                output.write(next);
                return readMore(input, output);
            }
            return readMore(input, new ByteArrayOutputStream());
        }
    }

    private static byte[] readMore(InputStream input, ByteArrayOutputStream output) throws IOException {
        byte[] buffer = new byte[32768];
        for (int size; (size = input.read(buffer)) != -1;) {
            if (size > MAX_IMAGE_BYTES - output.size()) throw tooLarge();
            output.write(buffer, 0, size);
        }
        return output.toByteArray();
    }

    private static IOException tooLarge() {
        return new IOException("文件超出单张 " + (MAX_IMAGE_BYTES >> 20) + " MB 的内存处理上限。");
    }

    private Exported export(Selection file, byte[] source, boolean convertToJpg) throws IOException {
        byte[] bytes = read(file);
        ExifCodec.Image target = ExifCodec.target(bytes);
        int orientation = ExifCodec.orientation(target);
        if (convertToJpg && target.format() != ExifCodec.Format.JPG) {
            bytes = JpegExport.encode(bytes, target);
            target = ExifCodec.target(bytes);
            if (target.format() != ExifCodec.Format.JPG) throw new IOException("转换后的文件不是 JPG。");
        }
        byte[] prepared = ExifCodec.prepare(source, target, orientation);
        ContentResolver resolver = getContentResolver();
        ContentValues values = new ContentValues();
        String name = BatchPlan.base(file.name).replaceAll("[/\\\\]", "_");
        values.put(MediaStore.Images.Media.DISPLAY_NAME, name + "-exif." + target.format().extension);
        values.put(MediaStore.Images.Media.MIME_TYPE, target.format().mime);
        values.put(MediaStore.Images.Media.RELATIVE_PATH, Environment.DIRECTORY_PICTURES + "/" + ALBUM);
        values.put(MediaStore.Images.Media.IS_PENDING, 1);
        Uri uri = resolver.insert(MediaStore.Images.Media.getContentUri(MediaStore.VOLUME_EXTERNAL_PRIMARY), values);
        if (uri == null) throw new IOException("无法创建相册文件。");
        boolean verified = false;
        try {
            long exifOffset;
            try (OutputStream output = resolver.openOutputStream(uri, "w")) {
                if (output == null) throw new IOException("无法写入相册。");
                exifOffset = ExifCodec.write(output, bytes, target, prepared);
            }
            ContentValues ready = new ContentValues();
            ready.put(MediaStore.Images.Media.IS_PENDING, 0);
            if (resolver.update(uri, ready, null, null) != 1) throw new IOException("无法保存到相册。");
            try (InputStream input = resolver.openInputStream(uri)) {
                if (input == null) throw new IOException("无法打开导出的照片以验证 EXIF。");
                ExifCodec.Metadata metadata = ExifCodec.verify(input, exifOffset, prepared);
                verified = true;
                return new Exported(uri, describe(uri).name, target.format().mime, metadata);
            }
        } finally {
            if (!verified) {
                try { resolver.delete(uri, null, null); }
                catch (RuntimeException ignored) { /* Preserve the original failure. */ }
            }
        }
    }

    private static String errorLabel(Exception e) {
        if (e instanceof SecurityException) return "无法访问文件，请重新选择。";
        if (e instanceof IOException && e.getMessage() != null) return e.getMessage();
        return "读取或保存失败。";
    }

    private void clearResult() {
        receipts = List.of();
        retryBatch = null;
        detailsButton.setVisibility(View.GONE);
        retryButton.setVisibility(View.GONE);
        showResult("", "");
    }

    private void showReceipts() {
        List<Saved> exports = receipts;
        if (exports.isEmpty()) return;
        String[] rows = new String[exports.size()];
        for (int i = 0; i < exports.size(); i++) {
            Saved saved = exports.get(i);
            rows[i] = "第 " + saved.row + " 组 · " + saved.photo.name + "\n" + saved.photo.metadata.summary();
        }
        new AlertDialog.Builder(this)
            .setTitle("已回读验证的 EXIF")
            .setItems(rows, (dialog, position) -> openExport(exports.get(position).photo))
            .setNegativeButton("关闭", null)
            .show();
    }

    private void openExport(Exported photo) {
        Intent view = new Intent(Intent.ACTION_VIEW)
            .setDataAndType(photo.uri, photo.mime)
            .addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION);
        try {
            startActivity(view);
        } catch (ActivityNotFoundException e) {
            new AlertDialog.Builder(this)
                .setTitle(photo.name)
                .setMessage(photo.metadata.summary())
                .setPositiveButton("关闭", null)
                .show();
        }
    }

    private void showResult(String summary, String issues) {
        resultText.setText(summary);
        resultText.setVisibility(summary.isEmpty() ? View.GONE : View.VISIBLE);
        issueText.setText(issues);
        issueText.setVisibility(issues.isEmpty() ? View.GONE : View.VISIBLE);
    }

    private int px(float dp) {
        return Math.round(dp * getResources().getDisplayMetrics().density);
    }

    private LinearLayout column() {
        LinearLayout layout = new LinearLayout(this);
        layout.setOrientation(LinearLayout.VERTICAL);
        return layout;
    }

    private LinearLayout card() {
        LinearLayout layout = column();
        layout.setPadding(px(15), px(13), px(15), px(13));
        layout.setBackground(shape(SURFACE, OUTLINE, 17));
        return layout;
    }

    private TextView text(String value, int size, int color, boolean bold) {
        TextView view = new TextView(this);
        view.setText(value);
        view.setTextSize(size);
        view.setTextColor(color);
        if (bold) view.setTypeface(Typeface.create("sans-serif-medium", Typeface.NORMAL));
        return view;
    }

    private RadioButton radio(String value) {
        RadioButton button = new RadioButton(this);
        button.setId(View.generateViewId());
        button.setText(value);
        button.setTextSize(16);
        button.setTextColor(TEXT);
        button.setButtonTintList(ColorStateList.valueOf(ACCENT));
        button.setMinHeight(px(44));
        return button;
    }

    private Button outlineButton(String value) {
        Button button = new Button(this);
        button.setAllCaps(false);
        button.setText(value);
        button.setTextSize(14);
        button.setTextColor(ACCENT);
        button.setMinWidth(px(84));
        button.setMinHeight(px(44));
        button.setPadding(px(10), 0, px(10), 0);
        button.setBackground(shape(SURFACE, OUTLINE, 10));
        return button;
    }

    private GradientDrawable shape(int fill, int stroke, int radius) {
        GradientDrawable drawable = new GradientDrawable();
        drawable.setColor(fill);
        if (stroke != 0) drawable.setStroke(px(1), stroke);
        drawable.setCornerRadius(px(radius));
        return drawable;
    }

    private void add(LinearLayout parent, View child, int margin) {
        LinearLayout.LayoutParams parameters = new LinearLayout.LayoutParams(-1, -2);
        parameters.topMargin = px(margin);
        parent.addView(child, parameters);
    }
}

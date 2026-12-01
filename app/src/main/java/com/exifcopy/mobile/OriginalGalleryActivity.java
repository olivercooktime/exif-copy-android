package com.exifcopy.mobile;

import android.Manifest;
import android.app.Activity;
import android.content.ClipData;
import android.content.ContentUris;
import android.content.Intent;
import android.content.pm.PackageManager;
import android.database.Cursor;
import android.graphics.Bitmap;
import android.graphics.Typeface;
import android.graphics.drawable.GradientDrawable;
import android.net.Uri;
import android.os.Build;
import android.os.Bundle;
import android.provider.MediaStore;
import android.util.LruCache;
import android.util.Size;
import android.view.Gravity;
import android.view.View;
import android.view.ViewGroup;
import android.widget.AdapterView;
import android.widget.ArrayAdapter;
import android.widget.BaseAdapter;
import android.widget.Button;
import android.widget.FrameLayout;
import android.widget.GridView;
import android.widget.ImageView;
import android.widget.LinearLayout;
import android.widget.Spinner;
import android.widget.TextView;

import java.io.IOException;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.RejectedExecutionException;

public final class OriginalGalleryActivity extends Activity {
    private static final int PHOTO_PERMISSION = 1;
    private static final int LOCATION_PERMISSION = 2;
    private static final int PAGE = 0xff101d18;
    private static final int PANEL = 0xff20352b;
    private static final int TEXT = 0xffedf6ef;
    private static final int MUTED = 0xffb5c9bc;
    private static final int ACCENT = 0xffbdf2ce;
    private static final int INK = 0xff173628;
    private static final String CAMERA = "camera";

    private record Photo(Uri uri, String name, String albumId, String albumName) {}
    private record Album(String key, String name) {}

    private final ExecutorService library = Executors.newSingleThreadExecutor();
    private final ExecutorService images = Executors.newFixedThreadPool(2);
    private final LruCache<Uri, Bitmap> thumbnails = new LruCache<>(12 * 1024 * 1024) {
        @Override protected int sizeOf(Uri key, Bitmap bitmap) { return bitmap.getAllocationByteCount(); }
    };
    private final LinkedHashSet<Uri> selected = new LinkedHashSet<>();
    private List<Photo> all = List.of();
    private List<Photo> visible = List.of();
    private List<Album> albumChoices = List.of();
    private String chosenAlbum;
    private boolean multiple;
    private GridView grid;
    private Spinner albums;
    private TextView message, locationStatus;
    private Button photosButton, locationButton, done;
    private PhotoAdapter adapter;
    private int queryGeneration;
    private boolean requestingPermission;

    @Override
    public void onCreate(Bundle state) {
        super.onCreate(state);
        getWindow().setStatusBarColor(PAGE);
        getWindow().setNavigationBarColor(PAGE);
        multiple = getIntent().getBooleanExtra(Intent.EXTRA_ALLOW_MULTIPLE, false);
        if (state != null) {
            chosenAlbum = state.getString("album");
            ArrayList<String> uris = state.getStringArrayList("selected");
            if (uris != null) for (String uri : uris) selected.add(Uri.parse(uri));
        }
        buildView();
    }

    @Override
    protected void onResume() {
        super.onResume();
        if (!requestingPermission) refresh();
    }

    @Override
    protected void onSaveInstanceState(Bundle state) {
        super.onSaveInstanceState(state);
        state.putString("album", chosenAlbum);
        ArrayList<String> uris = new ArrayList<>();
        for (Uri uri : selected) uris.add(uri.toString());
        state.putStringArrayList("selected", uris);
    }

    @Override
    protected void onDestroy() {
        queryGeneration++;
        library.shutdownNow();
        images.shutdownNow();
        thumbnails.evictAll();
        super.onDestroy();
    }

    private void buildView() {
        LinearLayout page = column();
        page.setBackgroundColor(PAGE);
        setContentView(page);

        LinearLayout header = column();
        header.setPadding(dp(16), dp(12), dp(16), dp(8));
        page.addView(header, new LinearLayout.LayoutParams(-1, -2));
        LinearLayout top = new LinearLayout(this);
        top.setGravity(Gravity.CENTER_VERTICAL);
        TextView title = text("选择相册原图", 24, TEXT);
        title.setTypeface(Typeface.create("sans-serif-medium", Typeface.NORMAL));
        top.addView(title, new LinearLayout.LayoutParams(0, -2, 1));
        Button back = button("取消", false);
        back.setOnClickListener(view -> finish());
        top.addView(back, new LinearLayout.LayoutParams(-2, -2));
        header.addView(top, new LinearLayout.LayoutParams(-1, -2));

        locationStatus = text("", 13, MUTED);
        header.addView(locationStatus, new LinearLayout.LayoutParams(-1, -2));
        LinearLayout permissions = new LinearLayout(this);
        photosButton = button("授权相册", false);
        locationButton = button("允许读取拍摄地点", false);
        photosButton.setOnClickListener(view -> requestPhotos());
        locationButton.setOnClickListener(view -> requestLocation());
        permissions.addView(photosButton, new LinearLayout.LayoutParams(-2, -2));
        LinearLayout.LayoutParams locationLayout = new LinearLayout.LayoutParams(-2, -2);
        locationLayout.leftMargin = dp(6);
        permissions.addView(locationButton, locationLayout);
        header.addView(permissions, new LinearLayout.LayoutParams(-1, -2));

        albums = new Spinner(this);
        albums.setContentDescription("切换相册");
        albums.setMinimumHeight(dp(46));
        albums.setOnItemSelectedListener(new AdapterView.OnItemSelectedListener() {
            @Override public void onItemSelected(AdapterView<?> parent, View view, int position, long id) {
                if (position < albumChoices.size()) selectAlbum(albumChoices.get(position).key);
            }
            @Override public void onNothingSelected(AdapterView<?> parent) {}
        });
        header.addView(albums, new LinearLayout.LayoutParams(-1, -2));

        FrameLayout middle = new FrameLayout(this);
        page.addView(middle, new LinearLayout.LayoutParams(-1, 0, 1));
        grid = new GridView(this);
        grid.setPadding(dp(12), 0, dp(12), dp(10));
        grid.setClipToPadding(false);
        grid.setNumColumns(3);
        grid.setHorizontalSpacing(dp(3));
        grid.setVerticalSpacing(dp(3));
        grid.setStretchMode(GridView.STRETCH_COLUMN_WIDTH);
        grid.setSelector(android.R.color.transparent);
        adapter = new PhotoAdapter();
        grid.setAdapter(adapter);
        grid.setOnItemClickListener((parent, tile, position, id) -> toggle(visible.get(position).uri));
        middle.addView(grid, new FrameLayout.LayoutParams(-1, -1));

        message = text("", 15, MUTED);
        message.setGravity(Gravity.CENTER);
        message.setPadding(dp(22), dp(12), dp(22), dp(12));
        message.setAccessibilityLiveRegion(View.ACCESSIBILITY_LIVE_REGION_POLITE);
        middle.addView(message, new FrameLayout.LayoutParams(-1, -1));

        done = button("使用照片", true);
        done.setOnClickListener(view -> accept());
        LinearLayout.LayoutParams bottom = new LinearLayout.LayoutParams(-1, dp(52));
        bottom.setMargins(dp(16), dp(5), dp(16), dp(14));
        page.addView(done, bottom);
        updateDone();
    }

    private void refresh() {
        boolean full = fullPhotoAccess();
        boolean permitted = full || limitedPhotoAccess();
        boolean location = granted(Manifest.permission.ACCESS_MEDIA_LOCATION);
        photosButton.setVisibility(full ? View.GONE : View.VISIBLE);
        photosButton.setText(permitted ? "管理可见照片" : "授权相册");
        locationButton.setVisibility(permitted && !location ? View.VISIBLE : View.GONE);
        locationStatus.setText(!permitted
            ? "可仅授权要用的照片，也可一并授权读取照片里已有的拍摄地点。"
            : location
                ? "可读取所选原图中已有的拍摄参数和 GPS。"
                : "可读取拍摄参数。复制照片里已有的 GPS 需要授权。");
        int generation = ++queryGeneration;
        if (!permitted) {
            updatePhotos(List.of(), "尚未获得相册访问权限。");
            return;
        }
        if (all.isEmpty()) showMessage("正在读取相册…");
        library.execute(() -> {
            List<Photo> photos;
            String status = "";
            try {
                photos = readPhotos();
            } catch (RuntimeException error) {
                photos = List.of();
                status = "无法读取相册。请检查照片授权。";
            }
            List<Photo> found = photos;
            String note = status;
            runOnUiThread(() -> {
                if (!isDestroyed() && generation == queryGeneration) updatePhotos(found, note);
            });
        });
    }

    private List<Photo> readPhotos() {
        final String id = MediaStore.Images.Media._ID;
        final String name = MediaStore.Images.Media.DISPLAY_NAME;
        final String volume = MediaStore.Images.Media.VOLUME_NAME;
        final String folder = MediaStore.Images.Media.RELATIVE_PATH;
        final String bucket = MediaStore.Images.Media.BUCKET_DISPLAY_NAME;
        Uri collection = MediaStore.Images.Media.getContentUri(MediaStore.VOLUME_EXTERNAL);
        String sort = MediaStore.Images.Media.DATE_TAKEN + " DESC, " +
            MediaStore.Images.Media.DATE_ADDED + " DESC, " + id + " DESC";
        List<Photo> photos = new ArrayList<>();
        try (Cursor cursor = getContentResolver().query(collection, new String[]{id, name, volume, folder, bucket},
                null, null, sort)) {
            if (cursor == null) return photos;
            while (cursor.moveToNext()) {
                String volumeName = cursor.getString(2);
                Uri uri = ContentUris.withAppendedId(
                    MediaStore.Images.Media.getContentUri(volumeName == null ? MediaStore.VOLUME_EXTERNAL : volumeName),
                    cursor.getLong(0));
                String filename = cursor.getString(1);
                String path = cursor.getString(3);
                String bucketName = cursor.getString(4);
                boolean camera = path != null && path.toLowerCase(Locale.ROOT).startsWith("dcim/camera/");
                photos.add(new Photo(uri, filename == null ? "图片" : filename,
                    camera ? CAMERA : volumeName + "/" + (path == null ? bucketName : path),
                    camera ? "相机" : bucketName == null ? "其他照片" : bucketName));
            }
        }
        return photos;
    }

    private void updatePhotos(List<Photo> photos, String status) {
        all = photos;
        LinkedHashMap<String, String> knownAlbums = new LinkedHashMap<>();
        HashSet<Uri> available = new HashSet<>();
        for (Photo photo : photos) {
            knownAlbums.putIfAbsent(photo.albumId, photo.albumName);
            if (!selected.isEmpty()) available.add(photo.uri);
        }
        selected.retainAll(available);

        List<Album> choices = new ArrayList<>();
        choices.add(new Album("", "全部照片"));
        if (knownAlbums.containsKey(CAMERA)) choices.add(new Album(CAMERA, "相机"));
        knownAlbums.forEach((key, name) -> {
            if (!key.equals(CAMERA)) choices.add(new Album(key, name));
        });
        albumChoices = choices;

        int index = 0;
        if (chosenAlbum == null && knownAlbums.containsKey(CAMERA)) chosenAlbum = CAMERA;
        for (int i = 0; i < choices.size(); i++) {
            if (choices.get(i).key.equals(chosenAlbum)) { index = i; break; }
        }
        List<String> labels = new ArrayList<>();
        for (Album album : choices) labels.add(album.name);
        ArrayAdapter<String> names = new ArrayAdapter<>(this, android.R.layout.simple_spinner_item, labels);
        names.setDropDownViewResource(android.R.layout.simple_spinner_dropdown_item);
        albums.setAdapter(names);
        albums.setSelection(index);
        albums.setVisibility(photos.isEmpty() ? View.GONE : View.VISIBLE);
        selectAlbum(choices.get(index).key);
        if (!status.isEmpty()) showMessage(status);
    }

    private void selectAlbum(String album) {
        chosenAlbum = album;
        if (album.isEmpty()) visible = all;
        else {
            List<Photo> filtered = new ArrayList<>();
            for (Photo photo : all) if (photo.albumId.equals(album)) filtered.add(photo);
            visible = filtered;
        }
        adapter.notifyDataSetChanged();
        showMessage(visible.isEmpty() ? "没有可用照片。部分授权时，可以点「管理可见照片」。" : "");
        updateDone();
    }

    private void showMessage(String value) {
        message.setText(value);
        message.setVisibility(value.isEmpty() ? View.GONE : View.VISIBLE);
    }

    private void toggle(Uri uri) {
        if (selected.contains(uri)) selected.remove(uri);
        else {
            if (!multiple) selected.clear();
            selected.add(uri);
        }
        adapter.notifyDataSetChanged();
        updateDone();
    }

    private void updateDone() {
        done.setEnabled(!selected.isEmpty());
        done.setText(selected.isEmpty() ? "使用照片" : "使用 " + selected.size() + " 张");
        done.setAlpha(selected.isEmpty() ? 0.45f : 1f);
    }

    private void accept() {
        if (selected.isEmpty()) return;
        Uri first = selected.iterator().next();
        Intent result = new Intent().setData(first);
        if (selected.size() > 1) {
            ClipData photos = ClipData.newRawUri("来源照片", first);
            for (Uri item : selected) {
                if (!item.equals(first)) photos.addItem(new ClipData.Item(item));
            }
            result.setClipData(photos);
        }
        setResult(RESULT_OK, result);
        finish();
    }

    private boolean granted(String permission) {
        return checkSelfPermission(permission) == PackageManager.PERMISSION_GRANTED;
    }

    private boolean fullPhotoAccess() {
        return granted(Build.VERSION.SDK_INT >= 33
            ? Manifest.permission.READ_MEDIA_IMAGES : Manifest.permission.READ_EXTERNAL_STORAGE);
    }

    private boolean limitedPhotoAccess() {
        return Build.VERSION.SDK_INT >= 34 && granted(Manifest.permission.READ_MEDIA_VISUAL_USER_SELECTED);
    }

    private void requestPhotos() {
        if (requestingPermission) return;
        requestingPermission = true;
        List<String> permissions = new ArrayList<>();
        permissions.add(Build.VERSION.SDK_INT >= 33
            ? Manifest.permission.READ_MEDIA_IMAGES : Manifest.permission.READ_EXTERNAL_STORAGE);
        if (Build.VERSION.SDK_INT >= 34) {
            permissions.add(Manifest.permission.READ_MEDIA_VISUAL_USER_SELECTED);
        }
        if (!fullPhotoAccess() && !limitedPhotoAccess() && !granted(Manifest.permission.ACCESS_MEDIA_LOCATION)) {
            permissions.add(Manifest.permission.ACCESS_MEDIA_LOCATION);
        }
        requestPermissions(permissions.toArray(new String[0]), PHOTO_PERMISSION);
    }

    private void requestLocation() {
        if (requestingPermission) return;
        requestingPermission = true;
        requestPermissions(new String[]{Manifest.permission.ACCESS_MEDIA_LOCATION}, LOCATION_PERMISSION);
    }

    @Override
    public void onRequestPermissionsResult(int request, String[] permissions, int[] grants) {
        super.onRequestPermissionsResult(request, permissions, grants);
        if (request != PHOTO_PERMISSION && request != LOCATION_PERMISSION) return;
        requestingPermission = false;
        refresh();
    }

    private final class PhotoAdapter extends BaseAdapter {
        @Override public int getCount() { return visible.size(); }
        @Override public Photo getItem(int position) { return visible.get(position); }
        @Override public long getItemId(int position) { return position; }

        @Override public View getView(int position, View convert, ViewGroup parent) {
            Photo photo = getItem(position);
            Tile tile = convert instanceof Tile ? (Tile) convert : new Tile();
            tile.bind(photo, selected.contains(photo.uri));
            return tile;
        }
    }

    private final class Tile extends FrameLayout {
        final ImageView image;
        final TextView badge;
        volatile Uri current;
        Future<?> loading;

        Tile() {
            super(OriginalGalleryActivity.this);
            setBackgroundColor(PANEL);
            int height = Math.max(dp(88), (getResources().getDisplayMetrics().widthPixels - dp(30)) / 3);
            setLayoutParams(new android.widget.AbsListView.LayoutParams(-1, height));
            image = new ImageView(OriginalGalleryActivity.this);
            image.setScaleType(ImageView.ScaleType.CENTER_CROP);
            image.setImportantForAccessibility(View.IMPORTANT_FOR_ACCESSIBILITY_NO);
            addView(image, new FrameLayout.LayoutParams(-1, -1));
            badge = text("✓", 18, INK);
            badge.setGravity(Gravity.CENTER);
            badge.setBackground(rounded(ACCENT, 20));
            badge.setImportantForAccessibility(View.IMPORTANT_FOR_ACCESSIBILITY_NO);
            FrameLayout.LayoutParams corner = new FrameLayout.LayoutParams(dp(29), dp(29), Gravity.TOP | Gravity.END);
            corner.setMargins(0, dp(6), dp(6), 0);
            addView(badge, corner);
        }

        void bind(Photo photo, boolean chosen) {
            setContentDescription(photo.name + (chosen ? "，已选" : ""));
            badge.setVisibility(chosen ? View.VISIBLE : View.GONE);
            if (photo.uri.equals(current) && image.getDrawable() != null) return;
            if (loading != null) loading.cancel(false);
            current = photo.uri;
            Bitmap cached = thumbnails.get(photo.uri);
            image.setImageBitmap(cached);
            if (cached != null) return;
            Uri wanted = photo.uri;
            try {
                loading = images.submit(() -> {
                    if (!wanted.equals(current)) return;
                    try {
                        Bitmap bitmap = getContentResolver().loadThumbnail(wanted, new Size(360, 360), null);
                        if (bitmap == null) return;
                        thumbnails.put(wanted, bitmap);
                        runOnUiThread(() -> {
                            if (!isDestroyed() && wanted.equals(current)) image.setImageBitmap(bitmap);
                        });
                    } catch (IOException | RuntimeException ignored) {
                        // A thumbnail can be unavailable when a photo was moved or permission was revoked.
                    }
                });
            } catch (RejectedExecutionException ignored) {
                // The gallery is closing.
            }
        }
    }

    private LinearLayout column() {
        LinearLayout layout = new LinearLayout(this);
        layout.setOrientation(LinearLayout.VERTICAL);
        return layout;
    }

    private TextView text(String label, int size, int color) {
        TextView view = new TextView(this);
        view.setText(label);
        view.setTextSize(size);
        view.setTextColor(color);
        return view;
    }

    private Button button(String label, boolean main) {
        Button button = new Button(this);
        button.setAllCaps(false);
        button.setText(label);
        button.setTextColor(main ? INK : ACCENT);
        button.setTextSize(main ? 17 : 14);
        button.setPadding(dp(10), 0, dp(10), 0);
        button.setMinHeight(dp(42));
        button.setBackground(rounded(main ? ACCENT : PANEL, 11));
        return button;
    }

    private GradientDrawable rounded(int fill, int radius) {
        GradientDrawable background = new GradientDrawable();
        background.setColor(fill);
        background.setCornerRadius(dp(radius));
        return background;
    }

    private int dp(float size) {
        return Math.round(size * getResources().getDisplayMetrics().density);
    }
}

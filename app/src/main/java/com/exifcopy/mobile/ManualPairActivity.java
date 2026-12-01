package com.exifcopy.mobile;

import android.app.Activity;
import android.app.AlertDialog;
import android.content.ClipData;
import android.content.Intent;
import android.graphics.Bitmap;
import android.graphics.Color;
import android.graphics.ImageDecoder;
import android.graphics.Typeface;
import android.graphics.drawable.GradientDrawable;
import android.net.Uri;
import android.os.Bundle;
import android.util.LruCache;
import android.util.Size;
import android.view.DragEvent;
import android.view.Gravity;
import android.view.View;
import android.view.ViewGroup;
import android.widget.BaseAdapter;
import android.widget.Button;
import android.widget.FrameLayout;
import android.widget.ImageView;
import android.widget.LinearLayout;
import android.widget.ListView;
import android.widget.TextView;

import java.io.IOException;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;

import static com.exifcopy.mobile.PairDraft.Side.SOURCE;
import static com.exifcopy.mobile.PairDraft.Side.TARGET;

public final class ManualPairActivity extends Activity {
    static final String SOURCES = "pair.sources";
    static final String TARGETS = "pair.targets";
    static final String EXECUTE = "pair.execute";

    private static final int PAGE = 0xff101d18;
    private static final int PANEL = 0xff1a2b23;
    private static final int INSET = 0xff132019;
    private static final int EDGE = 0xff3d5649;
    private static final int TEXT = 0xffedf6ef;
    private static final int MUTED = 0xffb5c9bc;
    private static final int ACCENT = 0xffbdf2ce;
    private static final int INK = 0xff173628;
    private static final int ATTENTION = 0xffffd3bd;

    private record SlotPosition(PairDraft.Side side, int row) {}

    private final ExecutorService thumbnails = Executors.newFixedThreadPool(2);
    private final LruCache<String, Bitmap> cache = new LruCache<>(16 * 1024 * 1024) {
        @Override protected int sizeOf(String key, Bitmap bitmap) {
            return bitmap.getAllocationByteCount();
        }
    };

    private PairDraft<Uri> draft;
    private ListView list;
    private PairAdapter adapter;
    private Button execute, undo, swap;
    private TextView leftHeading, rightHeading, status, instructions;
    private boolean swapping;
    private SlotPosition swapFirst;
    private SlotPosition dragging;
    private int dropRow = -1;
    private float dragY;

    private final Runnable autoScroll = new Runnable() {
        @Override public void run() {
            if (dragging == null || list.getHeight() == 0) return;
            int edge = dp(54);
            int distance = dragY < edge ? -dp(14) : dragY > list.getHeight() - edge ? dp(14) : 0;
            if (distance != 0) {
                list.scrollListBy(distance);
                updateDrop(dragY);
                list.postDelayed(this, 32);
            }
        }
    };

    @Override public void onCreate(Bundle state) {
        super.onCreate(state);
        getWindow().setStatusBarColor(PAGE);
        getWindow().setNavigationBarColor(PAGE);
        draft = state == null
            ? new PairDraft<>(uris(getIntent().getStringArrayListExtra(SOURCES)), uris(getIntent().getStringArrayListExtra(TARGETS)))
            : new PairDraft<>(uris(state.getStringArrayList(SOURCES)), uris(state.getStringArrayList(TARGETS)));
        buildView();
        refresh();
        if (state != null) list.setSelectionFromTop(state.getInt("scroll"), state.getInt("top"));
    }

    @Override protected void onSaveInstanceState(Bundle state) {
        super.onSaveInstanceState(state);
        state.putStringArrayList(SOURCES, ordered(SOURCE));
        state.putStringArrayList(TARGETS, ordered(TARGET));
        state.putInt("scroll", list.getFirstVisiblePosition());
        View first = list.getChildAt(0);
        state.putInt("top", first == null ? 0 : first.getTop());
    }

    @Override protected void onDestroy() {
        list.removeCallbacks(autoScroll);
        thumbnails.shutdownNow();
        cache.evictAll();
        super.onDestroy();
    }

    @Override public void onBackPressed() {
        finishDraft(false);
    }

    private void buildView() {
        LinearLayout page = column();
        page.setBackgroundColor(PAGE);
        setContentView(page);

        LinearLayout header = column();
        header.setPadding(dp(16), dp(10), dp(16), dp(8));
        page.addView(header, new LinearLayout.LayoutParams(-1, -2));
        LinearLayout navigation = new LinearLayout(this);
        navigation.setGravity(Gravity.CENTER_VERTICAL);
        Button back = button("返回选图", false);
        back.setOnClickListener(view -> finishDraft(false));
        navigation.addView(back, new LinearLayout.LayoutParams(-2, -2));
        TextView title = text("手动配对", 22, TEXT, true);
        title.setGravity(Gravity.CENTER);
        navigation.addView(title, new LinearLayout.LayoutParams(0, -2, 1));
        undo = button("撤销", false);
        undo.setOnClickListener(view -> edit(draft::undo));
        navigation.addView(undo, new LinearLayout.LayoutParams(-2, -2));
        header.addView(navigation);

        instructions = text("", 14, MUTED, false);
        instructions.setPadding(0, dp(9), dp(7), dp(9));
        header.addView(instructions, new LinearLayout.LayoutParams(-1, -2));

        LinearLayout headings = new LinearLayout(this);
        leftHeading = text("", 15, TEXT, true);
        rightHeading = text("", 15, TEXT, true);
        headings.addView(leftHeading, new LinearLayout.LayoutParams(0, -2, 1));
        headings.addView(rightHeading, new LinearLayout.LayoutParams(0, -2, 1));
        header.addView(headings, new LinearLayout.LayoutParams(-1, -2));

        list = new ListView(this);
        list.setPadding(dp(10), 0, dp(10), dp(6));
        list.setClipToPadding(false);
        list.setDivider(null);
        list.setSelector(android.R.color.transparent);
        adapter = new PairAdapter();
        list.setAdapter(adapter);
        list.setOnDragListener((view, event) -> drag(event));
        page.addView(list, new LinearLayout.LayoutParams(-1, 0, 1));

        LinearLayout footer = column();
        footer.setPadding(dp(16), dp(5), dp(16), dp(14));
        status = text("", 14, MUTED, false);
        status.setAccessibilityLiveRegion(View.ACCESSIBILITY_LIVE_REGION_POLITE);
        footer.addView(status, new LinearLayout.LayoutParams(-1, -2));
        LinearLayout actions = new LinearLayout(this);
        swap = button("互换位置", false);
        swap.setOnClickListener(view -> {
            swapping = !swapping;
            swapFirst = null;
            refresh();
        });
        actions.addView(swap, new LinearLayout.LayoutParams(-2, dp(50)));
        execute = button("批量执行", true);
        execute.setOnClickListener(view -> finishDraft(true));
        LinearLayout.LayoutParams action = new LinearLayout.LayoutParams(0, dp(50), 1);
        action.leftMargin = dp(7);
        actions.addView(execute, action);
        LinearLayout.LayoutParams actionRow = new LinearLayout.LayoutParams(-1, -2);
        actionRow.topMargin = dp(7);
        footer.addView(actions, actionRow);
        page.addView(footer, new LinearLayout.LayoutParams(-1, -2));
    }

    private void refresh() {
        int left = draft.count(SOURCE);
        int right = draft.count(TARGET);
        int difference = left - right;
        leftHeading.setText("原照 · " + left + " 张");
        rightHeading.setText("成品 · " + right + " 张");
        undo.setEnabled(draft.canUndo());
        undo.setAlpha(draft.canUndo() ? 1f : 0.45f);
        swap.setEnabled(left > 1 || right > 1 || swapping);
        swap.setText(swapping ? "取消互换" : "互换位置");
        instructions.setText(swapping
            ? swapFirst == null ? "点任一列中要互换的第一张照片。"
                : "再点同一列中的另一张，即可互换。"
            : "长按「排序」上下拖动。点照片可放大对照。");
        execute.setEnabled(draft.ready());
        execute.setAlpha(draft.ready() ? 1f : 0.5f);
        execute.setText(draft.ready() ? "批量执行 · " + left + " 组" : "批量执行");
        status.setTextColor(difference == 0 ? MUTED : ATTENTION);
        if (difference > 0) status.setText("原照多 " + difference + " 张。可移除多选的原照，或返回选图。");
        else if (difference < 0) status.setText("成品多 " + -difference + " 张。可移除多选的成品，或返回选图。");
        else if (left == 0) status.setText("返回选择原照和成品。");
        else status.setText("按当前行顺序逐组复制 EXIF，另存成品副本。");
        adapter.notifyDataSetChanged();
    }

    private void edit(Runnable change) {
        change.run();
        swapping = false;
        swapFirst = null;
        refresh();
    }

    private void choose(SlotPosition slot) {
        if (!swapping) {
            showComparison(slot.row);
            return;
        }
        if (swapFirst == null || swapFirst.side != slot.side) {
            swapFirst = slot;
            refresh();
        } else if (swapFirst.equals(slot)) {
            swapFirst = null;
            refresh();
        } else {
            SlotPosition first = swapFirst;
            edit(() -> draft.swap(slot.side, first.row, slot.row));
        }
    }

    private void moveOptions(SlotPosition slot, View anchor) {
        android.widget.PopupMenu menu = new android.widget.PopupMenu(this, anchor);
        menu.getMenu().add("上移一行").setEnabled(slot.row > 0).setOnMenuItemClickListener(item -> {
            edit(() -> draft.move(slot.side, slot.row, slot.row - 1));
            return true;
        });
        menu.getMenu().add("下移一行").setEnabled(slot.row + 1 < draft.count(slot.side)).setOnMenuItemClickListener(item -> {
            edit(() -> draft.move(slot.side, slot.row, slot.row + 1));
            return true;
        });
        menu.show();
    }

    private boolean drag(DragEvent event) {
        if (!(event.getLocalState() instanceof SlotPosition)) return false;
        SlotPosition slot = (SlotPosition) event.getLocalState();
        switch (event.getAction()) {
            case DragEvent.ACTION_DRAG_STARTED -> {
                dragging = slot;
                dropRow = slot.row;
                repaintDrop();
                return true;
            }
            case DragEvent.ACTION_DRAG_LOCATION -> {
                dragY = event.getY();
                updateDrop(dragY);
                list.removeCallbacks(autoScroll);
                list.postDelayed(autoScroll, 32);
            }
            case DragEvent.ACTION_DRAG_EXITED -> {
                list.removeCallbacks(autoScroll);
                dropRow = -1;
                repaintDrop();
            }
            case DragEvent.ACTION_DROP -> {
                list.removeCallbacks(autoScroll);
                updateDrop(event.getY());
                int destination = dropRow;
                if (destination >= 0) edit(() -> draft.move(slot.side, slot.row, destination));
            }
            case DragEvent.ACTION_DRAG_ENDED -> {
                list.removeCallbacks(autoScroll);
                dragging = null;
                dropRow = -1;
                repaintDrop();
            }
        }
        return true;
    }

    private void updateDrop(float y) {
        int position = list.pointToPosition(list.getWidth() / 2, (int) y);
        if (position == ListView.INVALID_POSITION && list.getChildCount() != 0) {
            View top = list.getChildAt(0);
            View bottom = list.getChildAt(list.getChildCount() - 1);
            if (y < top.getTop()) position = list.getFirstVisiblePosition();
            else if (y >= bottom.getBottom()) position = list.getLastVisiblePosition();
        }
        int candidate = position < 0 ? -1 : Math.min(position, draft.count(dragging.side) - 1);
        if (candidate != dropRow) {
            dropRow = candidate;
            repaintDrop();
        }
    }

    private void repaintDrop() {
        int first = list.getFirstVisiblePosition();
        for (int i = 0; i < list.getChildCount(); i++) {
            View view = list.getChildAt(i);
            if (view instanceof PairRow row) row.paint(first + i);
        }
    }

    private void showComparison(int row) {
        LinearLayout photos = new LinearLayout(this);
        photos.setPadding(dp(12), dp(8), dp(12), dp(8));
        for (PairDraft.Side side : PairDraft.Side.values()) {
            LinearLayout panel = column();
            TextView label = text(side == SOURCE ? "原照" : "成品", 14, TEXT, true);
            label.setGravity(Gravity.CENTER);
            panel.addView(label);
            Uri uri = draft.at(side, row);
            if (uri == null) {
                TextView empty = text("待补选", 14, ATTENTION, false);
                empty.setGravity(Gravity.CENTER);
                panel.addView(empty, new LinearLayout.LayoutParams(-1, dp(280)));
            } else {
                ImageView photo = preview();
                photo.setOnClickListener(view -> showSingle(uri, side == SOURCE ? "原照" : "成品"));
                panel.addView(photo, new LinearLayout.LayoutParams(-1, dp(280)));
                requestImage(photo, uri, 900);
            }
            photos.addView(panel, new LinearLayout.LayoutParams(0, -2, 1));
        }
        new AlertDialog.Builder(this).setTitle("第 " + (row + 1) + " 组")
            .setView(photos).setPositiveButton("关闭", null).show();
    }

    private void showSingle(Uri uri, String title) {
        ImageView photo = preview();
        FrameLayout frame = new FrameLayout(this);
        int height = (int) (getResources().getDisplayMetrics().heightPixels * 0.68);
        frame.addView(photo, new FrameLayout.LayoutParams(-1, height));
        requestImage(photo, uri, 1200);
        new AlertDialog.Builder(this).setTitle(title)
            .setView(frame).setPositiveButton("关闭", null).show();
    }

    private Future<?> requestImage(ImageView view, Uri uri, int pixels) {
        String key = uri + "#" + pixels;
        view.setTag(key);
        Bitmap stored = cache.get(key);
        view.setImageBitmap(stored);
        if (stored != null) return null;
        return thumbnails.submit(() -> {
            Bitmap bitmap;
            try {
                bitmap = getContentResolver().loadThumbnail(uri, new Size(pixels, pixels), null);
            } catch (IOException | RuntimeException e) {
                bitmap = decodePreview(uri, pixels);
            }
            if (bitmap == null) return;
            cache.put(key, bitmap);
            Bitmap loaded = bitmap;
            runOnUiThread(() -> {
                if (!isDestroyed() && key.equals(view.getTag())) view.setImageBitmap(loaded);
            });
        });
    }

    private Bitmap decodePreview(Uri uri, int maximum) {
        try {
            ImageDecoder.Source source = ImageDecoder.createSource(getContentResolver(), uri);
            return ImageDecoder.decodeBitmap(source, (decoder, info, ignored) -> {
                Size size = info.getSize();
                double scale = Math.min(1d, maximum / (double) Math.max(size.getWidth(), size.getHeight()));
                decoder.setTargetSize(Math.max(1, (int) (size.getWidth() * scale)),
                    Math.max(1, (int) (size.getHeight() * scale)));
                decoder.setAllocator(ImageDecoder.ALLOCATOR_SOFTWARE);
            });
        } catch (IOException | RuntimeException e) {
            return null;
        }
    }

    private void finishDraft(boolean run) {
        if (run && !draft.ready()) return;
        setResult(RESULT_OK, new Intent()
            .putStringArrayListExtra(SOURCES, ordered(SOURCE))
            .putStringArrayListExtra(TARGETS, ordered(TARGET))
            .putExtra(EXECUTE, run));
        finish();
    }

    private ArrayList<String> ordered(PairDraft.Side side) {
        ArrayList<String> result = new ArrayList<>();
        for (Uri uri : draft.items(side)) result.add(uri.toString());
        return result;
    }

    private static List<Uri> uris(ArrayList<String> values) {
        List<Uri> result = new ArrayList<>();
        if (values != null) for (String value : values) result.add(Uri.parse(value));
        return result;
    }

    private final class PairAdapter extends BaseAdapter {
        @Override public int getCount() { return draft.rows(); }
        @Override public Integer getItem(int position) { return position; }
        @Override public long getItemId(int position) { return position; }

        @Override public View getView(int position, View convert, ViewGroup parent) {
            PairRow row = convert instanceof PairRow ? (PairRow) convert : new PairRow();
            row.bind(position);
            return row;
        }
    }

    private final class PairRow extends LinearLayout {
        final Slot left;
        final Slot right;

        PairRow() {
            super(ManualPairActivity.this);
            setPadding(dp(4), dp(3), dp(4), dp(4));
            left = new Slot(SOURCE);
            right = new Slot(TARGET);
            addView(left, new LinearLayout.LayoutParams(0, -2, 1));
            LinearLayout.LayoutParams second = new LinearLayout.LayoutParams(0, -2, 1);
            second.leftMargin = dp(6);
            addView(right, second);
        }

        void bind(int row) {
            left.bind(row);
            right.bind(row);
            paint(row);
        }

        void paint(int row) {
            boolean drop = dragging != null && row == dropRow;
            left.paint(drop && dragging.side == SOURCE);
            right.paint(drop && dragging.side == TARGET);
        }
    }

    private final class Slot extends LinearLayout {
        final PairDraft.Side side;
        final ImageView photo;
        final TextView empty;
        final TextView number;
        final Button remove;
        final Button handle;
        Uri uri;
        Future<?> pending;
        SlotPosition position;

        Slot(PairDraft.Side side) {
            super(ManualPairActivity.this);
            this.side = side;
            setOrientation(VERTICAL);
            setPadding(dp(4), dp(4), dp(4), dp(2));
            FrameLayout stage = new FrameLayout(ManualPairActivity.this);
            photo = preview();
            stage.addView(photo, new FrameLayout.LayoutParams(-1, -1));
            empty = text(side == SOURCE ? "缺少原照" : "缺少成品", 14, ATTENTION, false);
            empty.setGravity(Gravity.CENTER);
            stage.addView(empty, new FrameLayout.LayoutParams(-1, -1));
            number = text("", 12, TEXT, true);
            number.setGravity(Gravity.CENTER);
            number.setBackground(rounded(PAGE, EDGE, 1, 7));
            number.setImportantForAccessibility(View.IMPORTANT_FOR_ACCESSIBILITY_NO);
            if (side == SOURCE) {
                FrameLayout.LayoutParams index = new FrameLayout.LayoutParams(dp(28), dp(23), Gravity.TOP | Gravity.START);
                index.setMargins(dp(4), dp(4), 0, 0);
                stage.addView(number, index);
            }
            addView(stage, new LinearLayout.LayoutParams(-1, dp(112)));

            LinearLayout controls = new LinearLayout(ManualPairActivity.this);
            remove = button("移除", false);
            handle = button("排序", false);
            controls.addView(remove, new LinearLayout.LayoutParams(0, dp(48), 1));
            controls.addView(handle, new LinearLayout.LayoutParams(0, dp(48), 1));
            addView(controls, new LinearLayout.LayoutParams(-1, dp(48)));
            photo.setOnClickListener(view -> choose(position));
            remove.setOnClickListener(view -> edit(() -> draft.remove(side, position.row)));
            handle.setOnClickListener(view -> moveOptions(position, view));
            handle.setOnLongClickListener(view -> {
                SlotPosition item = position;
                return photo.startDragAndDrop(ClipData.newPlainText("", ""), new View.DragShadowBuilder(photo), item, 0);
            });
        }

        void bind(int row) {
            position = new SlotPosition(side, row);
            Uri next = draft.at(side, row);
            boolean present = next != null;
            number.setText(String.valueOf(row + 1));
            empty.setVisibility(present ? View.GONE : View.VISIBLE);
            photo.setVisibility(present ? View.VISIBLE : View.INVISIBLE);
            remove.setVisibility(present ? View.VISIBLE : View.INVISIBLE);
            handle.setVisibility(present ? View.VISIBLE : View.INVISIBLE);
            String context = "第 " + (row + 1) + " 行" + (side == SOURCE ? "原照" : "成品");
            photo.setContentDescription(context);
            remove.setContentDescription("从本次选择移除" + context);
            handle.setContentDescription("调整" + context + "的顺序");
            if (!java.util.Objects.equals(uri, next)) {
                uri = next;
                if (pending != null) pending.cancel(false);
                if (present) pending = requestImage(photo, next, 340);
                else {
                    photo.setTag(null);
                    photo.setImageDrawable(null);
                }
            }
        }

        void paint(boolean drop) {
            boolean active = position.equals(swapFirst);
            int stroke = drop || active ? ACCENT : uri == null ? ATTENTION : EDGE;
            setBackground(rounded(PANEL, stroke, drop || active ? 2 : 1, 9));
        }
    }

    private LinearLayout column() {
        LinearLayout view = new LinearLayout(this);
        view.setOrientation(LinearLayout.VERTICAL);
        return view;
    }

    private ImageView preview() {
        ImageView image = new ImageView(this);
        image.setBackgroundColor(INSET);
        image.setScaleType(ImageView.ScaleType.FIT_CENTER);
        return image;
    }

    private TextView text(String value, int size, int color, boolean bold) {
        TextView view = new TextView(this);
        view.setText(value);
        view.setTextSize(size);
        view.setTextColor(color);
        if (bold) view.setTypeface(Typeface.create("sans-serif-medium", Typeface.NORMAL));
        return view;
    }

    private Button button(String label, boolean primary) {
        Button button = new Button(this);
        button.setAllCaps(false);
        button.setText(label);
        button.setTextColor(primary ? INK : ACCENT);
        button.setTextSize(primary ? 16 : 14);
        button.setMinHeight(dp(38));
        button.setMinimumHeight(0);
        button.setMinWidth(0);
        button.setMinimumWidth(0);
        button.setPadding(dp(8), 0, dp(8), 0);
        button.setBackground(primary ? rounded(ACCENT, Color.TRANSPARENT, 0, 11) :
            rounded(PANEL, Color.TRANSPARENT, 0, 9));
        return button;
    }

    private GradientDrawable rounded(int color, int stroke, int width, int radius) {
        GradientDrawable background = new GradientDrawable();
        background.setColor(color);
        background.setCornerRadius(dp(radius));
        if (width > 0) background.setStroke(dp(width), stroke);
        return background;
    }

    private int dp(float size) {
        return Math.round(size * getResources().getDisplayMetrics().density);
    }
}

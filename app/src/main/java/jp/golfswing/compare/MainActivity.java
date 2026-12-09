package jp.golfswing.compare;

import android.app.Activity;
import android.app.DatePickerDialog;
import android.content.ActivityNotFoundException;
import android.content.Intent;
import android.content.SharedPreferences;
import android.content.res.ColorStateList;
import android.database.Cursor;
import android.graphics.Bitmap;
import android.graphics.Color;
import android.graphics.Typeface;
import android.graphics.drawable.GradientDrawable;
import android.media.MediaMetadataRetriever;
import android.net.Uri;
import android.os.Build;
import android.os.Bundle;
import android.provider.MediaStore;
import android.provider.OpenableColumns;
import android.text.Editable;
import android.text.InputFilter;
import android.text.TextWatcher;
import android.util.LruCache;
import android.view.Gravity;
import android.view.View;
import android.view.ViewGroup;
import android.widget.AdapterView;
import android.widget.ArrayAdapter;
import android.widget.Button;
import android.widget.CheckBox;
import android.widget.CompoundButton;
import android.widget.EditText;
import android.widget.FrameLayout;
import android.widget.ImageView;
import android.widget.LinearLayout;
import android.widget.MediaController;
import android.widget.ProgressBar;
import android.widget.RadioButton;
import android.widget.RadioGroup;
import android.widget.ScrollView;
import android.widget.SeekBar;
import android.widget.Spinner;
import android.widget.Switch;
import android.widget.TextView;
import android.widget.Toast;
import android.widget.VideoView;
import java.io.File;
import java.io.FileOutputStream;
import java.io.InputStream;
import java.io.OutputStream;
import java.util.Calendar;
import java.util.Locale;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.function.IntConsumer;
import java.util.function.IntFunction;
import org.json.JSONArray;
import org.json.JSONObject;

public final class MainActivity extends Activity {
    static final String[] POINTS = {
            "アドレス", "テークバック（シャフト水平）", "バックスイング（リード腕水平）",
            "トップ", "ダウンスイング（リード腕水平）", "ダウンスイング（シャフト水平）",
            "インパクト", "フォロー（シャフト水平）", "フォロー（リード腕水平）", "フィニッシュ",
    };
    static final String[] SIDES = {"レッスン前", "レッスン後"};
    static final double[] SPEEDS = {0.25, 0.5, 0.75, 1.0};
    static final int[][] QUALITY_LIMITS = {{640, 540}, {960, 960}};
    static final int[] PREVIEW_SIZES = {35, 50, 70};
    static final long MAX_IMPORT_BYTES = 500L * 1024 * 1024;

    static final int BG = Color.parseColor("#101C21");
    static final int CARD = Color.parseColor("#161E24");
    static final int BORDER = Color.parseColor("#2A3340");
    static final int ACCENT = Color.parseColor("#4FD9C2");
    static final int TEXT = Color.parseColor("#F0F4F8");
    static final int MUTED = Color.parseColor("#9AA5B1");
    static final int WARN = Color.parseColor("#FFB454");
    static final int BUTTON = Color.parseColor("#23383B");
    static final int RED = Color.parseColor("#E5484D");

    /** Everything that belongs to one of the two videos. */
    static final class Side {
        VideoClip clip;
        int generation;
        int[] positions = new int[10];
        int trimFirst, trimLast;
        int zoom = 100, x, y;
        String date = "", comment = "";

        void reset() {
            for (int i = 0; i < 10; i++) positions[i] = (int) Math.rint((clip.frames - 1) * i / 9.0);
            trimFirst = 0;
            trimLast = clip.frames - 1;
        }

        void clamp() {
            int last = clip.frames - 1;
            for (int i = 0; i < 10; i++) positions[i] = Math.max(0, Math.min(last, positions[i]));
            trimFirst = Math.max(0, Math.min(last, trimFirst));
            trimLast = Math.max(trimFirst, Math.min(last, trimLast));
        }

        Composer.Layout layout() { return new Composer.Layout(zoom / 100.0, x, y, date, comment); }
    }

    private final Side[] sides = {new Side(), new Side()};
    private final ExecutorService work = Executors.newSingleThreadExecutor();
    private final ExecutorService previewWorker = Executors.newSingleThreadExecutor();
    private final MediaMetadataRetriever[] retrievers = new MediaMetadataRetriever[2];
    private final int[] retrieverGeneration = {-1, -1};
    private LruCache<String, Bitmap> frameCache;
    private volatile int previewSerial;
    private boolean busy;
    private int generationCounter;

    // Settings
    private boolean rear, leftHanded, caption, loop = true;
    private int point, zoomSide, previewSize = 1;
    private int modeIndex = 2, speedIndex = 3, qualityIndex, repeatIndex, pauseIndex, holdIndex = 1;

    // Views
    private TextView[] sideInfo = new TextView[2];
    private View workArea;
    private TextView waitingHint;
    private ImageView preview;
    private TextView pointName;
    private final Button[] pointButtons = new Button[10];
    private final Stepper[] frameSteppers = new Stepper[2];
    private final Stepper[] trimStart = new Stepper[2], trimEnd = new Stepper[2];
    private final Button[] dateButtons = new Button[2];
    private final EditText[] commentFields = new EditText[2];
    private Stepper zoomStepper, xStepper, yStepper;
    private ProgressBar progress;
    private TextView status;
    private FrameLayout videoBox;
    private VideoView videoView;
    private View resultButtons;
    private File exported;
    private Uri savedVideo;
    private final java.util.List<View> actionButtons = new java.util.ArrayList<>();
    private boolean restoring;

    @Override protected void onCreate(Bundle state) {
        super.onCreate(state);
        int cacheBytes = (int) Math.min(Integer.MAX_VALUE, Runtime.getRuntime().maxMemory() / 8);
        frameCache = new LruCache<String, Bitmap>(cacheBytes) {
            @Override protected int sizeOf(String key, Bitmap value) { return value.getByteCount(); }
        };
        loadSettings();
        setContentView(buildUi());
        restoreClips();
    }

    @Override protected void onPause() {
        super.onPause();
        saveState();
    }

    @Override protected void onDestroy() {
        super.onDestroy();
        work.shutdownNow();
        previewWorker.execute(() -> {
            for (MediaMetadataRetriever retriever : retrievers) {
                if (retriever != null) {
                    try { retriever.close(); } catch (Exception ignored) { }
                }
            }
        });
        previewWorker.shutdown();
    }

    // ---------------------------------------------------------------- UI construction

    private int dp(float value) { return Math.round(value * getResources().getDisplayMetrics().density); }

    private TextView label(String text, float size, int color) {
        TextView view = new TextView(this);
        view.setText(text);
        view.setTextSize(size);
        view.setTextColor(color);
        return view;
    }

    private TextView heading(String text) {
        TextView view = label(text, 18, TEXT);
        view.setTypeface(Typeface.DEFAULT_BOLD);
        view.setPadding(0, dp(18), 0, dp(6));
        return view;
    }

    private GradientDrawable rounded(int fill, int stroke, float radius) {
        GradientDrawable drawable = new GradientDrawable();
        drawable.setColor(fill);
        drawable.setCornerRadius(dp(radius));
        if (stroke != 0) drawable.setStroke(dp(1), stroke);
        return drawable;
    }

    private Button button(String text, boolean primary) {
        Button view = new Button(this);
        view.setText(text);
        view.setAllCaps(false);
        view.setTextSize(15);
        view.setTextColor(primary ? Color.parseColor("#0B1F1C") : TEXT);
        view.setBackground(rounded(primary ? ACCENT : BUTTON, primary ? 0 : Color.parseColor("#335356"), 10));
        view.setMinHeight(dp(46));
        view.setPadding(dp(10), 0, dp(10), 0);
        return view;
    }

    private Button action(String text, boolean primary) {
        Button view = button(text, primary);
        actionButtons.add(view);
        return view;
    }

    private LinearLayout card() {
        LinearLayout view = new LinearLayout(this);
        view.setOrientation(LinearLayout.VERTICAL);
        view.setBackground(rounded(CARD, BORDER, 12));
        view.setPadding(dp(12), dp(10), dp(12), dp(12));
        return view;
    }

    private LinearLayout row() {
        LinearLayout view = new LinearLayout(this);
        view.setOrientation(LinearLayout.HORIZONTAL);
        view.setGravity(Gravity.CENTER_VERTICAL);
        return view;
    }

    private LinearLayout.LayoutParams weight(float weight) {
        LinearLayout.LayoutParams params = new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, weight);
        params.setMargins(dp(3), dp(3), dp(3), dp(3));
        return params;
    }

    private LinearLayout.LayoutParams spaced() {
        LinearLayout.LayoutParams params = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        params.topMargin = dp(8);
        return params;
    }

    private RadioGroup choice(String[] options, int selected, IntConsumer changed) {
        RadioGroup group = new RadioGroup(this);
        group.setOrientation(RadioGroup.HORIZONTAL);
        ColorStateList tint = new ColorStateList(new int[][]{{android.R.attr.state_checked}, {}},
                new int[]{RED, MUTED});
        for (int i = 0; i < options.length; i++) {
            RadioButton option = new RadioButton(this);
            option.setId(View.generateViewId());
            option.setText(options[i]);
            option.setTextColor(TEXT);
            option.setButtonTintList(tint);
            option.setPadding(dp(2), 0, dp(14), 0);
            group.addView(option);
            if (i == selected) option.setChecked(true);
            int index = i;
            option.setOnCheckedChangeListener((view, checked) -> { if (checked) changed.accept(index); });
        }
        return group;
    }

    private Spinner spinner(String[] options, int selected, IntConsumer changed) {
        Spinner view = new Spinner(this);
        ArrayAdapter<String> adapter = new ArrayAdapter<>(this, android.R.layout.simple_spinner_item, options);
        adapter.setDropDownViewResource(android.R.layout.simple_spinner_dropdown_item);
        view.setAdapter(adapter);
        view.setSelection(selected);
        view.setBackground(rounded(BUTTON, Color.parseColor("#335356"), 10));
        view.setMinimumHeight(dp(44));
        view.setOnItemSelectedListener(new AdapterView.OnItemSelectedListener() {
            @Override public void onItemSelected(AdapterView<?> parent, View child, int position, long id) {
                changed.accept(position);
            }
            @Override public void onNothingSelected(AdapterView<?> parent) { }
        });
        return view;
    }

    private void labeled(LinearLayout parent, String title, View control) {
        LinearLayout box = new LinearLayout(this);
        box.setOrientation(LinearLayout.VERTICAL);
        box.addView(label(title, 13, MUTED));
        box.addView(control, new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));
        parent.addView(box, spaced());
    }

    /** "◀ slider ▶" with the current value in the caption, like the web version. */
    final class Stepper {
        final LinearLayout view;
        private final TextView title;
        private final SeekBar bar;
        private final Button back, forward;
        private final IntFunction<String> caption;
        private final IntConsumer changed;
        private int min, max, value, step = 1;

        Stepper(IntFunction<String> caption, IntConsumer changed) {
            this.caption = caption;
            this.changed = changed;
            view = new LinearLayout(MainActivity.this);
            view.setOrientation(LinearLayout.VERTICAL);
            view.setBackground(rounded(Color.parseColor("#161B22"), BORDER, 12));
            view.setPadding(dp(8), dp(4), dp(8), dp(6));
            title = label("", 13, TEXT);
            view.addView(title);
            LinearLayout line = row();
            back = button("◀", false);
            forward = button("▶", false);
            bar = new SeekBar(MainActivity.this);
            bar.setProgressTintList(ColorStateList.valueOf(ACCENT));
            bar.setThumbTintList(ColorStateList.valueOf(ACCENT));
            line.addView(back, new LinearLayout.LayoutParams(dp(48), dp(44)));
            line.addView(bar, new LinearLayout.LayoutParams(0, dp(44), 1));
            line.addView(forward, new LinearLayout.LayoutParams(dp(48), dp(44)));
            view.addView(line);
            back.setOnClickListener(v -> set(value - step, true));
            forward.setOnClickListener(v -> set(value + step, true));
            bar.setOnSeekBarChangeListener(new SeekBar.OnSeekBarChangeListener() {
                @Override public void onProgressChanged(SeekBar seekBar, int progress, boolean fromUser) {
                    if (fromUser) set(min + progress, true);
                }
                @Override public void onStartTrackingTouch(SeekBar seekBar) { }
                @Override public void onStopTrackingTouch(SeekBar seekBar) { }
            });
        }

        Stepper step(int step) { this.step = step; return this; }

        void range(int min, int max, int value) {
            this.min = min;
            this.max = Math.max(min, max);
            bar.setMax(this.max - min);
            set(value, false);
        }

        void set(int requested, boolean notify) {
            int next = Math.max(min, Math.min(max, requested));
            boolean differs = next != value;
            value = next;
            bar.setProgress(value - min);
            refresh();
            if (notify && differs) changed.accept(value);
        }

        void refresh() {
            title.setText(caption.apply(value));
            back.setEnabled(value > min);
            forward.setEnabled(value < max);
            back.setAlpha(value > min ? 1f : .35f);
            forward.setAlpha(value < max ? 1f : .35f);
        }
    }

    private View buildUi() {
        ScrollView scroll = new ScrollView(this);
        scroll.setBackgroundColor(BG);
        scroll.setFillViewport(true);
        LinearLayout root = new LinearLayout(this);
        root.setOrientation(LinearLayout.VERTICAL);
        root.setPadding(dp(14), dp(18), dp(14), dp(40));
        scroll.addView(root);

        TextView title = label("Golf Swing Compare", 24, TEXT);
        title.setTypeface(Typeface.DEFAULT_BOLD);
        root.addView(title);
        root.addView(label("レッスン前後のスイングを、同じポジションで比較。", 14, MUTED));

        // Import
        root.addView(heading("動画の取り込み"));
        LinearLayout importCard = card();
        root.addView(importCard);
        for (int side = 0; side < 2; side++) {
            int s = side;
            LinearLayout box = new LinearLayout(this);
            box.setOrientation(LinearLayout.VERTICAL);
            TextView name = label(SIDES[side] + "の動画", 15, TEXT);
            name.setTypeface(Typeface.DEFAULT_BOLD);
            box.addView(name);
            LinearLayout buttons = row();
            Button files = action("ファイルから選ぶ", false);
            Button photos = action("フォトから選ぶ", false);
            files.setOnClickListener(v -> pickFile(s));
            photos.setOnClickListener(v -> pickPhoto(s));
            buttons.addView(files, weight(1));
            buttons.addView(photos, weight(1));
            box.addView(buttons);
            sideInfo[side] = label("未選択", 13, MUTED);
            box.addView(sideInfo[side]);
            importCard.addView(box, spaced());
        }
        labeled(importCard, "撮影方向", choice(new String[]{"正面", "後方"}, rear ? 1 : 0, i -> rear = i == 1));
        labeled(importCard, "打ち方", choice(new String[]{"右打ち", "左打ち"}, leftHanded ? 1 : 0, i -> leftHanded = i == 1));

        waitingHint = label("レッスン前と後の動画を選んでください。MP4・MOVなど、各動画は30秒までです。", 14, MUTED);
        waitingHint.setPadding(0, dp(14), 0, 0);
        root.addView(waitingHint);

        LinearLayout area = new LinearLayout(this);
        area.setOrientation(LinearLayout.VERTICAL);
        workArea = area;
        root.addView(area);

        buildTrimSection(area);
        buildPositionSection(area);
        buildZoomSection(area);
        buildAutoSection(area);
        buildExportSection(area);
        area.setVisibility(View.GONE);
        return scroll;
    }

    private void buildTrimSection(LinearLayout area) {
        Button toggle = button("トリミング・撮影情報 ▼", false);
        LinearLayout.LayoutParams params = spaced();
        params.topMargin = dp(18);
        area.addView(toggle, params);
        LinearLayout body = card();
        body.setVisibility(View.GONE);
        area.addView(body, spaced());
        toggle.setOnClickListener(v -> {
            boolean open = body.getVisibility() != View.VISIBLE;
            body.setVisibility(open ? View.VISIBLE : View.GONE);
            toggle.setText("トリミング・撮影情報 " + (open ? "▲" : "▼"));
        });
        Switch captionSwitch = new Switch(this);
        captionSwitch.setText("動画の下に説明欄（レッスン前・後、撮影日、コメント）を入れる");
        captionSwitch.setTextColor(TEXT);
        captionSwitch.setChecked(caption);
        captionSwitch.setOnCheckedChangeListener((CompoundButton view, boolean checked) -> {
            caption = checked;
            for (int side = 0; side < 2; side++) {
                dateButtons[side].setEnabled(checked);
                commentFields[side].setEnabled(checked);
            }
            requestPreview();
        });
        body.addView(captionSwitch, spaced());
        for (int side = 0; side < 2; side++) {
            int s = side;
            TextView name = label(SIDES[side], 15, TEXT);
            name.setTypeface(Typeface.DEFAULT_BOLD);
            name.setPadding(0, dp(12), 0, 0);
            body.addView(name);
            trimStart[side] = new Stepper(v -> "使用範囲の開始　" + (v + 1) + " コマ", v -> {
                sides[s].trimFirst = v;
                if (sides[s].trimLast < v) trimEnd[s].set(v, true);
                refreshFrameCaptions();
            });
            trimEnd[side] = new Stepper(v -> "使用範囲の終了　" + (v + 1) + " コマ", v -> {
                sides[s].trimLast = v;
                if (sides[s].trimFirst > v) trimStart[s].set(v, true);
                refreshFrameCaptions();
            });
            body.addView(trimStart[side].view, spaced());
            body.addView(trimEnd[side].view, spaced());
            LinearLayout dateRow = row();
            dateButtons[side] = button("撮影日：未設定", false);
            dateButtons[side].setOnClickListener(v -> pickDate(s));
            Button clear = button("消す", false);
            clear.setOnClickListener(v -> {
                sides[s].date = "";
                refreshDate(s);
                requestPreview();
            });
            dateRow.addView(dateButtons[side], weight(3));
            dateRow.addView(clear, weight(1));
            body.addView(dateRow, spaced());
            EditText comment = new EditText(this);
            comment.setHint("コメント（72文字まで）");
            comment.setHintTextColor(MUTED);
            comment.setTextColor(TEXT);
            comment.setFilters(new InputFilter[]{new InputFilter.LengthFilter(72)});
            comment.addTextChangedListener(new TextWatcher() {
                @Override public void beforeTextChanged(CharSequence text, int start, int count, int after) { }
                @Override public void onTextChanged(CharSequence text, int start, int before, int count) { }
                @Override public void afterTextChanged(Editable text) {
                    if (restoring) return;
                    sides[s].comment = text.toString();
                    requestPreview();
                }
            });
            commentFields[side] = comment;
            body.addView(comment, spaced());
            dateButtons[side].setEnabled(caption);
            comment.setEnabled(caption);
        }
    }

    private void buildPositionSection(LinearLayout area) {
        area.addView(heading("ポジション調整"));
        labeled(area, "プレビューの大きさ", choice(new String[]{"小", "中", "大"}, previewSize, i -> {
            previewSize = i;
            applyPreviewSize();
        }));
        preview = new ImageView(this);
        preview.setAdjustViewBounds(true);
        preview.setScaleType(ImageView.ScaleType.FIT_CENTER);
        preview.setBackgroundColor(Color.BLACK);
        area.addView(preview, spaced());
        applyPreviewSize();

        for (int rowIndex = 0; rowIndex < 2; rowIndex++) {
            LinearLayout line = row();
            for (int i = rowIndex * 5; i < rowIndex * 5 + 5; i++) {
                int index = i;
                Button pointButton = button("P" + (i + 1), false);
                pointButton.setOnClickListener(v -> selectPoint(index));
                pointButtons[i] = pointButton;
                line.addView(pointButton, weight(1));
            }
            area.addView(line, spaced());
        }
        pointName = label("", 14, ACCENT);
        area.addView(pointName, spaced());
        for (int side = 0; side < 2; side++) {
            int s = side;
            frameSteppers[side] = new Stepper(v -> frameCaption(s, v), v -> {
                sides[s].positions[point] = v;
                requestPreview();
            });
            area.addView(frameSteppers[side].view, spaced());
        }
    }

    private void buildZoomSection(LinearLayout area) {
        area.addView(heading("拡大・位置"));
        labeled(area, "拡大・位置を調整する動画", choice(SIDES, zoomSide, i -> {
            zoomSide = i;
            refreshZoom();
        }));
        zoomStepper = new Stepper(v -> String.format(Locale.US, "拡大　%.2f倍", v / 100.0), v -> {
            sides[zoomSide].zoom = v;
            requestPreview();
        });
        xStepper = new Stepper(v -> "左右　" + v, v -> {
            sides[zoomSide].x = v;
            requestPreview();
        });
        yStepper = new Stepper(v -> "上下　" + v, v -> {
            sides[zoomSide].y = v;
            requestPreview();
        });
        area.addView(zoomStepper.view, spaced());
        area.addView(xStepper.view, spaced());
        area.addView(yStepper.view, spaced());
        area.addView(label("左右・上下で、枠の中の動画の位置を動かせます（＋で右・下へ）。2本の立ち位置や高さをそろえるのに使います。", 13, MUTED), spaced());
    }

    private void buildAutoSection(LinearLayout area) {
        area.addView(heading("自動抽出"));
        area.addView(label("骨格から10点を推定します。自動抽出後は、各ポジションをコマ送りで確認して調整してください。", 13, MUTED));
        LinearLayout line = row();
        for (int side = 0; side < 2; side++) {
            int s = side;
            Button auto = action(SIDES[side] + "を自動抽出", false);
            auto.setOnClickListener(v -> autoExtract(s));
            line.addView(auto, weight(1));
        }
        area.addView(line, spaced());
    }

    private void buildExportSection(LinearLayout area) {
        area.addView(heading("同期・書き出し"));
        LinearLayout settings = card();
        area.addView(settings);
        labeled(settings, "同期ポイント", spinner(Timeline.MODE_LABELS, modeIndex, i -> modeIndex = i));
        labeled(settings, "再生速度", spinner(new String[]{"0.25倍", "0.5倍", "0.75倍", "1倍"}, speedIndex, i -> speedIndex = i));
        labeled(settings, "出力画質", spinner(new String[]{"標準（640×540以内）", "高画質（960×960以内）"}, qualityIndex,
                i -> qualityIndex = i));
        labeled(settings, "動画の繰り返し回数", spinner(new String[]{"1回", "2回", "3回", "4回", "5回"}, repeatIndex,
                i -> repeatIndex = i));
        String[] pauses = new String[11];
        pauses[0] = "指定なし";
        for (int i = 0; i < 10; i++) pauses[i + 1] = "P" + (i + 1);
        Spinner hold = spinner(new String[]{"1秒", "2秒", "3秒", "4秒", "5秒"}, holdIndex, i -> holdIndex = i);
        labeled(settings, "静止するポジション", spinner(pauses, pauseIndex, i -> {
            pauseIndex = i;
            hold.setEnabled(i > 0);
        }));
        labeled(settings, "静止時間", hold);
        hold.setEnabled(pauseIndex > 0);
        CheckBox loopBox = new CheckBox(this);
        loopBox.setText("画面のプレビューを繰り返し再生");
        loopBox.setTextColor(TEXT);
        loopBox.setChecked(loop);
        loopBox.setOnCheckedChangeListener((view, checked) -> loop = checked);
        settings.addView(loopBox, spaced());
        settings.addView(label("書き出しは無音です。同期対象外の位置で静止するときは、左動画のポジションを基準にします。", 13, MUTED), spaced());

        LinearLayout buttons = row();
        Button create = action("比較動画を作成", true);
        create.setOnClickListener(v -> exportVideo());
        buttons.addView(create, weight(1));
        LinearLayout.LayoutParams params = spaced();
        params.topMargin = dp(14);
        area.addView(buttons, params);

        progress = new ProgressBar(this, null, android.R.attr.progressBarStyleHorizontal);
        progress.setMax(100);
        progress.setProgressTintList(ColorStateList.valueOf(ACCENT));
        progress.setVisibility(View.GONE);
        area.addView(progress, spaced());
        status = label("", 14, MUTED);
        area.addView(status, spaced());

        videoBox = new FrameLayout(this);
        videoBox.setBackgroundColor(Color.BLACK);
        videoBox.setVisibility(View.GONE);
        int height = (int) (getResources().getDisplayMetrics().heightPixels * 0.45);
        area.addView(videoBox, new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, height));

        LinearLayout results = row();
        Button save = action("比較MP4を保存", false);
        save.setOnClickListener(v -> saveVideo(false));
        Button share = action("共有", false);
        share.setOnClickListener(v -> saveVideo(true));
        results.addView(save, weight(1));
        results.addView(share, weight(1));
        results.setVisibility(View.GONE);
        resultButtons = results;
        area.addView(results, spaced());

        area.addView(heading("静止画"));
        LinearLayout stills = row();
        Button all = action("P1〜P10を保存", false);
        all.setOnClickListener(v -> saveStills(true));
        Button one = action("表示中のPを保存", false);
        one.setOnClickListener(v -> saveStills(false));
        stills.addView(all, weight(1));
        stills.addView(one, weight(1));
        area.addView(stills, spaced());
        area.addView(label("静止画は「出力画質」の大きさで、端末の「Pictures/" + Exporter.FOLDER + "」に保存します。", 13, MUTED), spaced());
    }

    private void applyPreviewSize() {
        preview.setMaxHeight(getResources().getDisplayMetrics().heightPixels * PREVIEW_SIZES[previewSize] / 100);
        preview.requestLayout();
    }

    // ---------------------------------------------------------------- State <-> views

    private boolean ready() { return sides[0].clip != null && sides[1].clip != null; }

    private void refreshAll() {
        for (int side = 0; side < 2; side++) {
            Side state = sides[side];
            if (state.clip == null) {
                sideInfo[side].setText("未選択");
                continue;
            }
            VideoClip clip = state.clip;
            sideInfo[side].setText(String.format(Locale.JAPAN, "%s\n%d×%d・%.1f fps・%d コマ・%.1f 秒",
                    clip.name.isEmpty() ? "選択済み" : clip.name, clip.originalWidth, clip.originalHeight,
                    clip.fps, clip.frames, clip.durationUs / 1e6));
        }
        boolean ready = ready();
        workArea.setVisibility(ready ? View.VISIBLE : View.GONE);
        waitingHint.setVisibility(ready ? View.GONE : View.VISIBLE);
        if (!ready) return;
        restoring = true;
        for (int side = 0; side < 2; side++) {
            Side state = sides[side];
            int last = state.clip.frames - 1;
            trimStart[side].range(0, last, state.trimFirst);
            trimEnd[side].range(0, last, state.trimLast);
            refreshDate(side);
            if (!commentFields[side].getText().toString().equals(state.comment)) commentFields[side].setText(state.comment);
        }
        restoring = false;
        selectPoint(point);
        refreshZoom();
    }

    private void selectPoint(int index) {
        point = index;
        for (int i = 0; i < 10; i++) {
            boolean selected = i == index;
            pointButtons[i].setBackground(rounded(selected ? ACCENT : BUTTON, selected ? 0 : Color.parseColor("#335356"), 10));
            pointButtons[i].setTextColor(selected ? Color.parseColor("#0B1F1C") : TEXT);
        }
        pointName.setText("P" + (index + 1) + "　" + POINTS[index]);
        for (int side = 0; side < 2; side++) {
            Side state = sides[side];
            if (state.clip == null) continue;
            frameSteppers[side].range(0, state.clip.frames - 1, state.positions[index]);
        }
        requestPreview();
    }

    private String frameCaption(int side, int frame) {
        Side state = sides[side];
        if (state.clip == null) return SIDES[side];
        boolean outside = frame < state.trimFirst || frame > state.trimLast;
        return String.format(Locale.JAPAN, "%s　%d / %d コマ　%.3f秒%s", SIDES[side], frame + 1, state.clip.frames,
                frame / state.clip.fps, outside ? "　⚠ 使用範囲の外" : "");
    }

    private void refreshFrameCaptions() {
        for (Stepper stepper : frameSteppers) stepper.refresh();
    }

    private void refreshZoom() {
        Side state = sides[zoomSide];
        zoomStepper.range(50, 150, state.zoom);
        xStepper.range(-100, 100, state.x);
        yStepper.range(-100, 100, state.y);
        requestPreview();
    }

    private void refreshDate(int side) {
        String date = sides[side].date;
        dateButtons[side].setText("撮影日：" + (date.isEmpty() ? "未設定" : date));
    }

    private void pickDate(int side) {
        Calendar calendar = Calendar.getInstance();
        String date = sides[side].date;
        if (date.matches("\\d{4}-\\d{2}-\\d{2}")) {
            calendar.set(Integer.parseInt(date.substring(0, 4)), Integer.parseInt(date.substring(5, 7)) - 1,
                    Integer.parseInt(date.substring(8, 10)));
        }
        new DatePickerDialog(this, (view, year, month, day) -> {
            sides[side].date = String.format(Locale.US, "%04d-%02d-%02d", year, month + 1, day);
            refreshDate(side);
            requestPreview();
        }, calendar.get(Calendar.YEAR), calendar.get(Calendar.MONTH), calendar.get(Calendar.DAY_OF_MONTH)).show();
    }

    // ---------------------------------------------------------------- Preview

    private Composer.Layout[] layouts() {
        return new Composer.Layout[]{sides[0].layout(), sides[1].layout()};
    }

    private void requestPreview() {
        if (!ready() || preview == null) return;
        int serial = ++previewSerial;
        VideoClip[] clips = {sides[0].clip, sides[1].clip};
        int[] generations = {sides[0].generation, sides[1].generation};
        int[] frames = {sides[0].positions[point], sides[1].positions[point]};
        Composer composer = new Composer(clips, QUALITY_LIMITS[0], layouts(), caption);
        previewWorker.execute(() -> {
            if (serial != previewSerial) return;
            try {
                Bitmap[] pictures = new Bitmap[2];
                for (int side = 0; side < 2; side++) pictures[side] = cachedFrame(side, clips[side], generations[side], frames[side]);
                Bitmap image = composer.compose(pictures);
                runOnUiThread(() -> {
                    if (serial == previewSerial && !isDestroyed()) preview.setImageBitmap(image);
                });
            } catch (Exception | OutOfMemoryError error) {
                runOnUiThread(() -> showStatus("プレビューを表示できませんでした。" + message(error)));
            }
        });
    }

    /** Runs on the preview thread. */
    private Bitmap cachedFrame(int side, VideoClip clip, int generation, int frame) {
        String key = generation + ":" + frame;
        Bitmap cached = frameCache.get(key);
        if (cached != null) return cached;
        if (retrievers[side] == null || retrieverGeneration[side] != generation) {
            if (retrievers[side] != null) {
                try { retrievers[side].close(); } catch (Exception ignored) { }
            }
            retrievers[side] = clip.open();
            retrieverGeneration[side] = generation;
        }
        Bitmap bitmap = clip.frame(retrievers[side], frame);
        frameCache.put(key, bitmap);
        return bitmap;
    }

    // ---------------------------------------------------------------- Background work

    interface Task<T> { T run(IntConsumer progress) throws Exception; }

    interface Done<T> { void accept(T value) throws Exception; }

    private <T> void run(String description, Task<T> task, Done<T> done) {
        if (busy) {
            Toast.makeText(this, "処理中です。終わるまでお待ちください。", Toast.LENGTH_SHORT).show();
            return;
        }
        setBusy(true);
        showStatus(description + "…");
        work.execute(() -> {
            try {
                T result = task.run(value -> runOnUiThread(() -> {
                    if (isDestroyed()) return;
                    if (value < 0) {
                        showStatus(description + "（互換モードに切り替えています）…");
                    } else {
                        progress.setIndeterminate(false);
                        progress.setProgress(value);
                        showStatus(description + "…　" + value + "%");
                    }
                }));
                runOnUiThread(() -> {
                    if (isDestroyed()) return;
                    setBusy(false);
                    try {
                        done.accept(result);
                    } catch (Exception error) {
                        showStatus(message(error));
                    }
                });
            } catch (Exception | OutOfMemoryError | LinkageError error) {
                runOnUiThread(() -> {
                    if (isDestroyed()) return;
                    setBusy(false);
                    showStatus(message(error));
                });
            }
        });
    }

    private void setBusy(boolean value) {
        busy = value;
        for (View view : actionButtons) {
            view.setEnabled(!value);
            view.setAlpha(value ? .5f : 1f);
        }
        if (progress != null) {
            progress.setVisibility(value ? View.VISIBLE : View.GONE);
            progress.setIndeterminate(true);
            progress.setProgress(0);
        }
    }

    private void showStatus(String text) {
        if (status != null) {
            status.setText(text);
            if (!ready() && !text.isEmpty() && !text.endsWith("…")) Toast.makeText(this, text, Toast.LENGTH_LONG).show();
        }
    }

    private static String message(Throwable error) {
        if (error instanceof OutOfMemoryError) return "メモリが足りませんでした。出力画質を「標準」にするか、短い動画でお試しください。";
        String text = error.getMessage();
        if (text != null && text.matches(".*[\\u3040-\\u30ff\\u4e00-\\u9fff].*")) return text;
        return "処理できませんでした。" + (text == null ? error.getClass().getSimpleName() : text);
    }

    // ---------------------------------------------------------------- Import

    private static final int PICK_FILE = 100, PICK_PHOTO = 200;

    private void pickFile(int side) {
        Intent intent = new Intent(Intent.ACTION_OPEN_DOCUMENT).setType("video/*").addCategory(Intent.CATEGORY_OPENABLE);
        try {
            startActivityForResult(intent, PICK_FILE + side);
        } catch (ActivityNotFoundException error) {
            showStatus("ファイルを選ぶ画面を開けませんでした。");
        }
    }

    private void pickPhoto(int side) {
        Intent photos = new Intent(Intent.ACTION_GET_CONTENT).setType("video/*")
                .addCategory(Intent.CATEGORY_OPENABLE).setPackage("com.google.android.apps.photos");
        try {
            startActivityForResult(photos, PICK_PHOTO + side);
            return;
        } catch (ActivityNotFoundException | SecurityException ignored) { }
        if (Build.VERSION.SDK_INT >= 33) {
            try {
                startActivityForResult(new Intent(MediaStore.ACTION_PICK_IMAGES).setType("video/*"), PICK_PHOTO + side);
                return;
            } catch (ActivityNotFoundException | SecurityException ignored) { }
        }
        try {
            startActivityForResult(new Intent(Intent.ACTION_GET_CONTENT).setType("video/*")
                    .addCategory(Intent.CATEGORY_OPENABLE), PICK_PHOTO + side);
        } catch (ActivityNotFoundException | SecurityException ignored) {
            showStatus("フォトを開けませんでした。「ファイルから選ぶ」をお試しください。");
        }
    }

    @Override protected void onActivityResult(int request, int result, Intent data) {
        super.onActivityResult(request, result, data);
        Uri uri = data == null ? null : data.getData();
        if (result != RESULT_OK || uri == null) return;
        int side = request % 100;
        if ((request == PICK_FILE + side || request == PICK_PHOTO + side) && side < 2) importClip(side, uri);
    }

    private void importClip(int side, Uri uri) {
        run(SIDES[side] + "の動画を読み込み中", progressValue -> {
            String name = "";
            long size = -1;
            try (Cursor cursor = getContentResolver().query(uri,
                    new String[]{OpenableColumns.DISPLAY_NAME, OpenableColumns.SIZE}, null, null, null)) {
                if (cursor != null && cursor.moveToFirst()) {
                    int nameIndex = cursor.getColumnIndex(OpenableColumns.DISPLAY_NAME);
                    int sizeIndex = cursor.getColumnIndex(OpenableColumns.SIZE);
                    if (nameIndex >= 0 && !cursor.isNull(nameIndex)) name = cursor.getString(nameIndex);
                    if (sizeIndex >= 0 && !cursor.isNull(sizeIndex)) size = cursor.getLong(sizeIndex);
                }
            } catch (Exception ignored) {
                // The name is only shown to the person.
            }
            if (size > MAX_IMPORT_BYTES) throw new IllegalArgumentException("動画が大きすぎます（500MBまで）。");
            File target = new File(getFilesDir(), "clip-" + side + "-" + System.currentTimeMillis() + ".mp4");
            try {
                try (InputStream input = getContentResolver().openInputStream(uri);
                     OutputStream output = new FileOutputStream(target)) {
                    if (input == null) throw new IllegalArgumentException("動画を開けませんでした。");
                    byte[] buffer = new byte[1 << 16];
                    long copied = 0;
                    for (int read; (read = input.read(buffer)) > 0; ) {
                        if (Thread.currentThread().isInterrupted()) throw new InterruptedException();
                        output.write(buffer, 0, read);
                        copied += read;
                        if (copied > MAX_IMPORT_BYTES) throw new IllegalArgumentException("動画が大きすぎます（500MBまで）。");
                        if (size > 0) progressValue.accept((int) (copied * 100 / size));
                    }
                }
                return new VideoClip(this, target, name);
            } catch (Exception error) {
                if (!target.delete()) target.deleteOnExit();
                throw error;
            }
        }, clip -> {
            Side state = sides[side];
            File old = state.clip == null ? null : state.clip.file;
            state.clip = clip;
            state.generation = ++generationCounter;
            state.reset();
            if (old != null && !old.equals(clip.file) && !old.delete()) old.deleteOnExit();
            clearExport();
            refreshAll();
            showStatus(SIDES[side] + "の動画を読み込みました。");
            saveState();
        });
    }

    // ---------------------------------------------------------------- Actions

    private void autoExtract(int side) {
        if (!ready()) return;
        Side state = sides[side];
        VideoClip clip = state.clip;
        int first = state.trimFirst, last = state.trimLast;
        boolean isRear = rear, left = leftHanded;
        run(SIDES[side] + "の骨格を解析中", value -> PoseTracker.estimate(clip, first, last, isRear, left, value), positions -> {
            if (state.clip != clip) return;
            System.arraycopy(positions, 0, state.positions, 0, 10);
            selectPoint(point);
            showStatus(SIDES[side] + "のP1〜P10を自動抽出しました。各ポジションを確認して調整してください。");
            saveState();
        });
    }

    private Timeline timeline() {
        int[][] positions = {sides[0].positions.clone(), sides[1].positions.clone()};
        double[] rates = {sides[0].clip.fps, sides[1].clip.fps};
        int[][] bounds = {{sides[0].trimFirst, sides[0].trimLast}, {sides[1].trimFirst, sides[1].trimLast}};
        return Timeline.build(positions, rates, bounds, Timeline.MODES[modeIndex], SPEEDS[speedIndex],
                pauseIndex - 1, holdIndex + 1);
    }

    private void exportVideo() {
        if (!ready()) return;
        Timeline timeline;
        try {
            timeline = timeline();
        } catch (IllegalArgumentException error) {
            showStatus(error.getMessage());
            return;
        }
        VideoClip[] clips = {sides[0].clip, sides[1].clip};
        Composer composer = new Composer(clips, QUALITY_LIMITS[qualityIndex], layouts(), caption);
        int repeat = repeatIndex + 1;
        clearExport();
        run("比較MP4を書き出しています", value -> Exporter.renderMp4(this, clips, composer, timeline, repeat, value),
                file -> {
                    exported = file;
                    savedVideo = null;
                    showVideo(file);
                    showStatus(String.format(Locale.JAPAN, "比較動画を作成しました（%d×%d・%.1f秒）。保存または共有できます。",
                            composer.width, composer.height, timeline.length() * repeat / (double) Timeline.FPS));
                });
    }

    private void showVideo(File file) {
        videoBox.removeAllViews();
        videoView = new VideoView(this);
        FrameLayout.LayoutParams params = new FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.MATCH_PARENT, Gravity.CENTER);
        videoBox.addView(videoView, params);
        videoBox.setVisibility(View.VISIBLE);
        resultButtons.setVisibility(View.VISIBLE);
        MediaController controller = new MediaController(this);
        controller.setAnchorView(videoView);
        videoView.setMediaController(controller);
        boolean repeat = loop;
        videoView.setOnPreparedListener(player -> {
            player.setLooping(repeat);
            player.setVolume(0, 0);
            videoView.start();
        });
        videoView.setVideoURI(Uri.fromFile(file));
    }

    private void clearExport() {
        if (videoView != null) videoView.stopPlayback();
        if (videoBox != null) {
            videoBox.removeAllViews();
            videoBox.setVisibility(View.GONE);
        }
        if (resultButtons != null) resultButtons.setVisibility(View.GONE);
        videoView = null;
        if (exported != null && !exported.delete()) exported.deleteOnExit();
        exported = null;
        savedVideo = null;
    }

    private void saveVideo(boolean share) {
        File file = exported;
        if (file == null) return;
        if (savedVideo != null) {
            if (share) share(savedVideo);
            else showStatus("保存済みです（Movies/" + Exporter.FOLDER + "）。");
            return;
        }
        run("比較MP4を保存しています", value -> Exporter.saveVideo(this, file), uri -> {
            savedVideo = uri;
            showStatus("比較MP4を保存しました（Movies/" + Exporter.FOLDER + "）。");
            if (share) share(uri);
        });
    }

    private void share(Uri uri) {
        Intent intent = new Intent(Intent.ACTION_SEND).setType("video/mp4")
                .putExtra(Intent.EXTRA_STREAM, uri).addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION);
        try {
            startActivity(Intent.createChooser(intent, "比較動画を共有"));
        } catch (ActivityNotFoundException error) {
            showStatus("共有できるアプリが見つかりませんでした。");
        }
    }

    private void saveStills(boolean all) {
        if (!ready()) return;
        VideoClip[] clips = {sides[0].clip, sides[1].clip};
        Composer composer = new Composer(clips, QUALITY_LIMITS[qualityIndex], layouts(), caption);
        int[][] positions = {sides[0].positions.clone(), sides[1].positions.clone()};
        int current = point;
        run("比較静止画を書き出しています", value -> {
            String stamp = Exporter.timestamp();
            int first = all ? 0 : current, last = all ? 9 : current;
            for (int p = first; p <= last; p++) {
                if (Thread.currentThread().isInterrupted()) throw new InterruptedException();
                Bitmap image = Exporter.still(clips, composer, new int[]{positions[0][p], positions[1][p]});
                try {
                    String name = String.format(Locale.US, "P%02d", p + 1);
                    if (all) Exporter.savePng(this, image, name, "golf-positions_" + stamp);
                    else Exporter.savePng(this, image, name + "_" + stamp, null);
                } finally {
                    image.recycle();
                }
                value.accept((p - first + 1) * 100 / (last - first + 1));
            }
            return all ? "P1〜P10の静止画を保存しました（Pictures/" + Exporter.FOLDER + "/golf-positions_" + stamp + "）。"
                    : "P" + (current + 1) + "の静止画を保存しました（Pictures/" + Exporter.FOLDER + "）。";
        }, this::showStatus);
    }

    // ---------------------------------------------------------------- Persistence

    private SharedPreferences preferences() { return getSharedPreferences("state", MODE_PRIVATE); }

    private void loadSettings() {
        SharedPreferences prefs = preferences();
        rear = prefs.getBoolean("rear", false);
        leftHanded = prefs.getBoolean("left", false);
        caption = prefs.getBoolean("caption", false);
        loop = prefs.getBoolean("loop", true);
        point = clamp(prefs.getInt("point", 0), 0, 9);
        zoomSide = clamp(prefs.getInt("zoomSide", 0), 0, 1);
        previewSize = clamp(prefs.getInt("previewSize", 1), 0, 2);
        modeIndex = clamp(prefs.getInt("mode", 2), 0, 3);
        speedIndex = clamp(prefs.getInt("speed", 3), 0, 3);
        qualityIndex = clamp(prefs.getInt("quality", 0), 0, 1);
        repeatIndex = clamp(prefs.getInt("repeat", 0), 0, 4);
        pauseIndex = clamp(prefs.getInt("pause", 0), 0, 10);
        holdIndex = clamp(prefs.getInt("hold", 1), 0, 4);
    }

    private static int clamp(int value, int low, int high) { return Math.max(low, Math.min(high, value)); }

    private void saveState() {
        SharedPreferences.Editor editor = preferences().edit()
                .putBoolean("rear", rear).putBoolean("left", leftHanded).putBoolean("caption", caption)
                .putBoolean("loop", loop).putInt("point", point).putInt("zoomSide", zoomSide)
                .putInt("previewSize", previewSize).putInt("mode", modeIndex).putInt("speed", speedIndex)
                .putInt("quality", qualityIndex).putInt("repeat", repeatIndex).putInt("pause", pauseIndex)
                .putInt("hold", holdIndex);
        for (int side = 0; side < 2; side++) {
            Side state = sides[side];
            if (state.clip == null) continue;
            try {
                JSONObject json = new JSONObject();
                json.put("file", state.clip.file.getName());
                json.put("name", state.clip.name);
                JSONArray positions = new JSONArray();
                for (int value : state.positions) positions.put(value);
                json.put("positions", positions);
                json.put("trimFirst", state.trimFirst).put("trimLast", state.trimLast);
                json.put("zoom", state.zoom).put("x", state.x).put("y", state.y);
                json.put("date", state.date).put("comment", state.comment);
                editor.putString("side" + side, json.toString());
            } catch (Exception ignored) {
                // Saving is a convenience; the app keeps working without it.
            }
        }
        editor.apply();
    }

    /** Reopen the videos and positions from last time, so an accidental close does not lose the work. */
    private void restoreClips() {
        SharedPreferences prefs = preferences();
        String[] saved = {prefs.getString("side0", null), prefs.getString("side1", null)};
        if (saved[0] == null && saved[1] == null) return;
        setBusy(true);
        showStatus("前回の動画を復元しています…");
        work.execute(() -> {
            Side[] restored = new Side[2];
            for (int side = 0; side < 2; side++) {
                if (saved[side] == null) continue;
                try {
                    JSONObject json = new JSONObject(saved[side]);
                    File file = new File(getFilesDir(), json.getString("file"));
                    if (!file.exists()) continue;
                    Side state = new Side();
                    state.clip = new VideoClip(this, file, json.optString("name", ""));
                    state.reset();
                    JSONArray positions = json.getJSONArray("positions");
                    for (int i = 0; i < 10 && i < positions.length(); i++) state.positions[i] = positions.getInt(i);
                    state.trimFirst = json.optInt("trimFirst", 0);
                    state.trimLast = json.optInt("trimLast", state.clip.frames - 1);
                    state.zoom = clamp(json.optInt("zoom", 100), 50, 150);
                    state.x = clamp(json.optInt("x", 0), -100, 100);
                    state.y = clamp(json.optInt("y", 0), -100, 100);
                    state.date = json.optString("date", "");
                    state.comment = json.optString("comment", "");
                    state.clamp();
                    restored[side] = state;
                } catch (Exception ignored) {
                    // A missing or damaged file just means choosing the video again.
                }
            }
            runOnUiThread(() -> {
                if (isDestroyed()) return;
                setBusy(false);
                showStatus("");
                for (int side = 0; side < 2; side++) {
                    if (restored[side] == null || sides[side].clip != null) continue;
                    restored[side].generation = ++generationCounter;
                    sides[side] = restored[side];
                }
                cleanupFiles();
                refreshAll();
            });
        });
    }

    /** Remove copied videos that are no longer used. */
    private void cleanupFiles() {
        File[] files = getFilesDir().listFiles((dir, name) -> name.startsWith("clip-") && name.endsWith(".mp4"));
        if (files == null) return;
        for (File file : files) {
            boolean used = false;
            for (Side state : sides) used |= state.clip != null && state.clip.file.equals(file);
            if (!used && !file.delete()) file.deleteOnExit();
        }
        File[] cached = getCacheDir().listFiles((dir, name) -> name.startsWith("comparison-"));
        if (cached != null) for (File file : cached) if (!file.equals(exported) && !file.delete()) file.deleteOnExit();
    }
}

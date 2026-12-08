package cn.mirage.scene;

import android.app.Activity;
import android.app.AlertDialog;
import android.content.Context;
import android.graphics.Color;
import android.graphics.Typeface;
import android.os.Handler;
import android.os.Looper;
import android.os.SystemClock;
import android.util.TypedValue;
import android.view.Gravity;
import android.view.View;
import android.view.ViewGroup;
import android.view.Window;
import android.view.WindowManager;
import android.view.inputmethod.EditorInfo;
import android.widget.AdapterView;
import android.widget.ArrayAdapter;
import android.widget.CheckBox;
import android.widget.EditText;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.SeekBar;
import android.widget.Spinner;
import android.widget.TextView;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * Package-private interactive dialog builder for scene {@code user_properties}.
 */
final class ScenePropertiesDialog {
    static final long LIVE_UPDATE_INTERVAL_MS = 33L;
    private static final int COLOR_GROUP_DIVIDER = 0x33FFFFFF;
    private static final int COLOR_GROUP_TITLE = 0xFF90CAF9;
    private static final int COLOR_HINT_TEXT = 0x88FFFFFF;
    private static final int WIDE_PANEL_MIN_DP = 300;
    private static final int WIDE_PANEL_MAX_DP = 380;
    private static final int WIDE_PANEL_MARGIN_END_DP = 16;
    private static final float WIDE_PANEL_WIDTH_FRACTION = 0.42f;
    private static final float WIDE_PANEL_DIM_AMOUNT = 0.14f;
    private static final int COMPACT_PANEL_MAX_DP = 420;
    private static final float COMPACT_PANEL_WIDTH_FRACTION = 0.90f;
    private static final float COMPACT_PANEL_DIM_AMOUNT = 0.50f;

    interface Callbacks {
        void onPropertyChanged(ScenePropertySpec spec, String value, boolean persist);

        void onResetAll();
    }

    private static final class RowBinding {
        final ScenePropertySpec              spec;
        final View                           row;
        final ScenePropertyCondition.Compiled compiled;

        RowBinding(ScenePropertySpec spec, View row, ScenePropertyCondition.Compiled compiled) {
            this.spec = spec;
            this.row = row;
            this.compiled = compiled;
        }
    }

    private final Activity                  activity;
    private final Map<String, String>       effectiveValues   = new LinkedHashMap<>();
    private final Set<String>               conditionKeys     = new HashSet<>();
    private final List<RowBinding>          bindings          = new ArrayList<>();
    private final List<Runnable>            pendingTextCommits = new ArrayList<>();
    private final Handler                   handler           = new Handler(Looper.getMainLooper());
    private final Map<String, Runnable>     pendingThrottled  = new HashMap<>();
    private final Map<String, Long>         lastDispatchMs    = new HashMap<>();
    private final Map<String, ScenePropertySpec> dirtySeekSpecs = new LinkedHashMap<>();
    private final Map<String, String>       dirtySeekValues   = new LinkedHashMap<>();
    private final Callbacks                 callbacks;
    private boolean                         dialogResetting   = false;

    private ScenePropertiesDialog(
            Activity activity,
            List<ScenePropertySpec> specs,
            Map<String, String> overrides,
            Callbacks callbacks) {
        this.activity = activity;
        this.callbacks = callbacks;
        for (ScenePropertySpec s : specs) {
            if (s.isEditable()) {
                effectiveValues.put(s.getKey(), s.getDefaultValue());
            }
        }
        if (overrides != null && !overrides.isEmpty()) {
            effectiveValues.putAll(overrides);
        }
    }

    static AlertDialog show(
            Activity activity,
            List<ScenePropertySpec> specs,
            Map<String, String> overrides,
            Callbacks callbacks) {
        return show(activity, specs, overrides, callbacks, null);
    }

    static AlertDialog show(
            Activity activity,
            List<ScenePropertySpec> specs,
            Map<String, String> overrides,
            Callbacks callbacks,
            Runnable onDismiss) {
        final ScenePropertiesDialog controller =
                new ScenePropertiesDialog(activity, specs, overrides, callbacks);
        return controller.buildAndShow(specs, onDismiss);
    }

    private AlertDialog buildAndShow(List<ScenePropertySpec> specs, Runnable onDismiss) {
        final ScrollView scroll = new ScrollView(activity);
        final LinearLayout list = new LinearLayout(activity);
        list.setOrientation(LinearLayout.VERTICAL);
        list.setPadding(dp(16), dp(12), dp(16), dp(8));
        scroll.addView(list);

        for (int i = 0; i < specs.size(); i++) {
            addPropertyRow(list, specs.get(i), i == 0);
        }
        updateConditionVisibility();

        final AlertDialog dialog = new AlertDialog.Builder(
                activity, android.R.style.Theme_DeviceDefault_Dialog_Alert)
                .setTitle(R.string.mirage_scene_props_title)
                .setView(scroll)
                .setPositiveButton(R.string.mirage_scene_props_close, (d, which) -> {
                    flushDirtySeekValues();
                    flushTextCommits();
                })
                .setNeutralButton(R.string.mirage_scene_props_reset, (d, which) -> {
                    dialogResetting = true;
                    cancelPendingThrottles();
                    dirtySeekSpecs.clear();
                    dirtySeekValues.clear();
                    if (callbacks != null) {
                        callbacks.onResetAll();
                    }
                })
                .create();
        dialog.setOnDismissListener(d -> {
            cancelPendingThrottles();
            if (!dialogResetting) {
                flushDirtySeekValues();
                flushTextCommits();
            }
            if (onDismiss != null) {
                onDismiss.run();
            }
        });
        dialog.show();
        final Window win = dialog.getWindow();
        if (win != null) {
            win.clearFlags(WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE
                    | WindowManager.LayoutParams.FLAG_ALT_FOCUSABLE_IM);
            applyWindowLayout(activity, dialog);
        }
        return dialog;
    }

    /** Docks the properties dialog as a right-hand live-tweak panel on tablet/wide windows. */
    static void applyWindowLayout(Activity activity, AlertDialog dialog) {
        if (activity == null || dialog == null) {
            return;
        }
        final Window win = dialog.getWindow();
        if (win == null) {
            return;
        }
        final int screenWidthDp = activity.getResources().getConfiguration().screenWidthDp;
        final int widthPx = screenWidthDp > 0
                ? dp(activity, screenWidthDp)
                : activity.getResources().getDisplayMetrics().widthPixels;
        final WindowManager.LayoutParams attrs = win.getAttributes();
        if (screenWidthDp >= ScenePreviewActivity.WIDE_LAYOUT_MIN_WIDTH_DP && widthPx > 0) {
            final int desiredW = Math.max(
                    dp(activity, WIDE_PANEL_MIN_DP), Math.round(widthPx * WIDE_PANEL_WIDTH_FRACTION));
            final int panelW = Math.min(dp(activity, WIDE_PANEL_MAX_DP), desiredW);
            attrs.gravity = Gravity.END | Gravity.CENTER_VERTICAL;
            attrs.x = dp(activity, WIDE_PANEL_MARGIN_END_DP);
            attrs.width = panelW;
            attrs.height = WindowManager.LayoutParams.WRAP_CONTENT;
            attrs.dimAmount = WIDE_PANEL_DIM_AMOUNT;
        } else {
            attrs.gravity = Gravity.CENTER;
            attrs.x = 0;
            attrs.width = widthPx > 0
                    ? Math.min(dp(activity, COMPACT_PANEL_MAX_DP), Math.round(widthPx * COMPACT_PANEL_WIDTH_FRACTION))
                    : WindowManager.LayoutParams.MATCH_PARENT;
            attrs.height = WindowManager.LayoutParams.WRAP_CONTENT;
            attrs.dimAmount = COMPACT_PANEL_DIM_AMOUNT;
        }
        win.setAttributes(attrs);
    }

    private void addPropertyRow(LinearLayout container, ScenePropertySpec spec, boolean isFirst) {
        final String currentRaw = effectiveValues.containsKey(spec.getKey())
                ? effectiveValues.get(spec.getKey())
                : spec.getDefaultValue();

        final LinearLayout row = new LinearLayout(activity);
        row.setOrientation(LinearLayout.VERTICAL);
        final String type = spec.getType();
        if (ScenePropertySpec.TYPE_GROUP.equals(type)) {
            buildGroupRow(row, spec, isFirst);
        } else {
            row.setPadding(0, dp(6), 0, dp(10));
            if (ScenePropertySpec.TYPE_BOOL.equals(type)) {
                buildBoolRow(row, spec, currentRaw);
            } else if (ScenePropertySpec.TYPE_SLIDER.equals(type)) {
                buildSliderRow(row, spec, currentRaw);
            } else if (ScenePropertySpec.TYPE_COMBO.equals(type)) {
                buildComboRow(row, spec, currentRaw);
            } else if (ScenePropertySpec.TYPE_TEXT_INPUT.equals(type)) {
                buildTextInputRow(row, spec, currentRaw);
            } else if (ScenePropertySpec.TYPE_COLOR.equals(type)) {
                buildColorRow(row, spec, currentRaw);
            }
        }

        container.addView(row);
        final ScenePropertyCondition.Compiled compiled =
                ScenePropertyCondition.compile(spec.getCondition());
        conditionKeys.addAll(compiled.getReferencedKeys());
        bindings.add(new RowBinding(spec, row, compiled));
    }

    private void buildGroupRow(LinearLayout row, ScenePropertySpec spec, boolean isFirst) {
        row.setPadding(0, isFirst ? dp(2) : dp(12), 0, dp(4));
        if (!isFirst) {
            final View divider = new View(activity);
            divider.setBackgroundColor(COLOR_GROUP_DIVIDER);
            final LinearLayout.LayoutParams dlp = new LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT, dp(1));
            dlp.bottomMargin = dp(8);
            row.addView(divider, dlp);
        }
        final TextView groupTitle = new TextView(activity);
        groupTitle.setText(spec.getLabel());
        groupTitle.setTextColor(COLOR_GROUP_TITLE);
        groupTitle.setTypeface(Typeface.DEFAULT_BOLD);
        groupTitle.setTextSize(TypedValue.COMPLEX_UNIT_SP, 13);
        row.addView(groupTitle);
    }

    private void buildBoolRow(LinearLayout row, ScenePropertySpec spec, String currentRaw) {
        final CheckBox check = new CheckBox(activity);
        check.setText(spec.getLabel());
        check.setTextColor(Color.WHITE);
        check.setChecked(ScenePropertySpec.parseBool(currentRaw, false));
        check.setOnCheckedChangeListener((buttonView, isChecked) ->
                notifyPropertyChanged(spec, isChecked ? "true" : "false", true));
        row.addView(check);
    }

    private void buildSliderRow(LinearLayout row, ScenePropertySpec spec, String currentRaw) {
        final double min = spec.getMin();
        final double max = spec.getMax();
        final double step = spec.getStep();
        final int totalSteps = Math.max(1, (int) Math.min(1000L, Math.round((max - min) / step)));
        final double actualStep = (max - min) / totalSteps;
        final double curVal = Math.max(min, Math.min(max,
                ScenePropertySpec.parseDouble(currentRaw, min)));
        final int initialProgress = Math.max(0, Math.min(totalSteps,
                (int) Math.round((curVal - min) / actualStep)));

        final TextView labelView = createLabelView(activity.getString(
                R.string.mirage_scene_props_slider_fmt,
                spec.getLabel(),
                ScenePropertySpec.formatSliderValue(curVal, spec.isIntegerOnly())));

        final SeekBar seek = new SeekBar(activity);
        seek.setMax(totalSteps);
        seek.setProgress(initialProgress);
        seek.setOnSeekBarChangeListener(new SeekBar.OnSeekBarChangeListener() {
            @Override
            public void onProgressChanged(SeekBar seekBar, int progress, boolean fromUser) {
                final double v = min + progress * actualStep;
                final String formatted = ScenePropertySpec.formatSliderValue(v, spec.isIntegerOnly());
                labelView.setText(activity.getString(
                        R.string.mirage_scene_props_slider_fmt, spec.getLabel(), formatted));
                if (fromUser) {
                    dispatchThrottledLiveChange(spec, formatted);
                }
            }

            @Override
            public void onStartTrackingTouch(SeekBar seekBar) {}

            @Override
            public void onStopTrackingTouch(SeekBar seekBar) {
                final double v = min + seekBar.getProgress() * actualStep;
                flushSeekFinalValue(spec, ScenePropertySpec.formatSliderValue(v, spec.isIntegerOnly()));
            }
        });
        row.addView(labelView);
        row.addView(seek);
    }

    private void buildComboRow(LinearLayout row, ScenePropertySpec spec, String currentRaw) {
        row.addView(createLabelView(spec.getLabel()));

        final List<ScenePropertySpec.Option> opts = spec.getOptions();
        final String[] names = new String[opts.size()];
        int initialIdx = 0;
        for (int i = 0; i < opts.size(); i++) {
            names[i] = opts.get(i).label;
            if (opts.get(i).value.equals(currentRaw)) {
                initialIdx = i;
            }
        }
        final Spinner spinner = new Spinner(activity);
        final ArrayAdapter<String> adapter = new ArrayAdapter<>(
                activity, android.R.layout.simple_spinner_item, names);
        adapter.setDropDownViewResource(android.R.layout.simple_spinner_dropdown_item);
        spinner.setAdapter(adapter);
        spinner.setSelection(initialIdx, false);
        final int[] lastSelectedPos = {initialIdx};
        spinner.setOnItemSelectedListener(new AdapterView.OnItemSelectedListener() {
            @Override
            public void onItemSelected(AdapterView<?> parent, View view, int pos, long id) {
                if (pos < 0 || pos >= opts.size() || pos == lastSelectedPos[0]) {
                    return;
                }
                lastSelectedPos[0] = pos;
                notifyPropertyChanged(spec, opts.get(pos).value, true);
            }

            @Override
            public void onNothingSelected(AdapterView<?> parent) {}
        });
        row.addView(spinner);
    }

    private void buildTextInputRow(LinearLayout row, ScenePropertySpec spec, String currentRaw) {
        row.addView(createLabelView(spec.getLabel()));

        final EditText edit = new EditText(activity);
        edit.setText(currentRaw);
        edit.setHint(R.string.mirage_scene_props_text_hint);
        edit.setHintTextColor(COLOR_HINT_TEXT);
        edit.setTextColor(Color.WHITE);
        edit.setSingleLine(true);
        edit.setImeOptions(EditorInfo.IME_ACTION_DONE);
        final String[] lastCommitted = {currentRaw};
        final Runnable commitText = () -> {
            final String next = edit.getText().toString();
            if (!next.equals(lastCommitted[0])) {
                lastCommitted[0] = next;
                notifyPropertyChanged(spec, next, true);
            }
        };
        edit.setOnEditorActionListener((v, actionId, event) -> {
            if (actionId == EditorInfo.IME_ACTION_DONE || actionId == EditorInfo.IME_NULL) {
                if (!dialogResetting) {
                    commitText.run();
                }
                return true;
            }
            return false;
        });
        edit.setOnFocusChangeListener((v, hasFocus) -> {
            if (!hasFocus && !dialogResetting) {
                commitText.run();
            }
        });
        pendingTextCommits.add(commitText);
        row.addView(edit);
    }

    private void buildColorRow(LinearLayout row, ScenePropertySpec spec, String currentRaw) {
        final int[] rgb = ScenePropertySpec.parseColorRgb(currentRaw);

        final LinearLayout header = new LinearLayout(activity);
        header.setOrientation(LinearLayout.HORIZONTAL);
        header.setGravity(Gravity.CENTER_VERTICAL);

        final View swatch = new View(activity);
        swatch.setBackgroundColor(Color.rgb(rgb[0], rgb[1], rgb[2]));
        final LinearLayout.LayoutParams swatchLp = new LinearLayout.LayoutParams(dp(22), dp(22));
        swatchLp.rightMargin = dp(8);
        header.addView(swatch, swatchLp);

        final TextView labelView = createLabelView(activity.getString(
                R.string.mirage_scene_props_color_fmt,
                spec.getLabel(), rgb[0], rgb[1], rgb[2]));
        header.addView(labelView);
        row.addView(header);

        for (int ch = 0; ch < 3; ch++) {
            final int channel = ch;
            final SeekBar bar = new SeekBar(activity);
            bar.setMax(255);
            bar.setProgress(rgb[ch]);
            bar.setOnSeekBarChangeListener(new SeekBar.OnSeekBarChangeListener() {
                @Override
                public void onProgressChanged(SeekBar seekBar, int progress, boolean fromUser) {
                    rgb[channel] = progress;
                    swatch.setBackgroundColor(Color.rgb(rgb[0], rgb[1], rgb[2]));
                    labelView.setText(activity.getString(
                            R.string.mirage_scene_props_color_fmt,
                            spec.getLabel(), rgb[0], rgb[1], rgb[2]));
                    if (fromUser) {
                        dispatchThrottledLiveChange(
                                spec, ScenePropertySpec.formatColorRgb(rgb[0], rgb[1], rgb[2]));
                    }
                }

                @Override
                public void onStartTrackingTouch(SeekBar seekBar) {}

                @Override
                public void onStopTrackingTouch(SeekBar seekBar) {
                    flushSeekFinalValue(
                            spec, ScenePropertySpec.formatColorRgb(rgb[0], rgb[1], rgb[2]));
                }
            });
            row.addView(bar);
        }
    }

    private TextView createLabelView(String text) {
        final TextView labelView = new TextView(activity);
        labelView.setTextColor(Color.WHITE);
        labelView.setTextSize(TypedValue.COMPLEX_UNIT_SP, 14);
        labelView.setText(text);
        return labelView;
    }

    private void dispatchThrottledLiveChange(ScenePropertySpec spec, String value) {
        final String key = spec.getKey();
        dirtySeekSpecs.put(key, spec);
        dirtySeekValues.put(key, value);
        cancelPendingThrottleForKey(key);
        final long now = SystemClock.uptimeMillis();
        final Long last = lastDispatchMs.get(key);
        if (last == null || (now - last) >= LIVE_UPDATE_INTERVAL_MS) {
            lastDispatchMs.put(key, now);
            notifyPropertyChanged(spec, value, false);
            return;
        }
        final long delay = Math.max(1L, LIVE_UPDATE_INTERVAL_MS - (now - last));
        final Runnable deferred = () -> {
            pendingThrottled.remove(key);
            if (!dialogResetting) {
                lastDispatchMs.put(key, SystemClock.uptimeMillis());
                notifyPropertyChanged(spec, value, false);
            }
        };
        pendingThrottled.put(key, deferred);
        handler.postDelayed(deferred, delay);
    }

    private void flushSeekFinalValue(ScenePropertySpec spec, String finalValue) {
        final String key = spec.getKey();
        dirtySeekSpecs.remove(key);
        dirtySeekValues.remove(key);
        cancelPendingThrottleForKey(key);
        lastDispatchMs.put(key, SystemClock.uptimeMillis());
        notifyPropertyChanged(spec, finalValue, true);
    }

    private void flushDirtySeekValues() {
        if (dirtySeekSpecs.isEmpty()) {
            return;
        }
        final List<String> keys = new ArrayList<>(dirtySeekSpecs.keySet());
        for (String key : keys) {
            final ScenePropertySpec spec = dirtySeekSpecs.remove(key);
            final String val = dirtySeekValues.remove(key);
            if (spec != null && val != null) {
                notifyPropertyChanged(spec, val, true);
            }
        }
    }

    private void cancelPendingThrottleForKey(String key) {
        final Runnable existing = pendingThrottled.remove(key);
        if (existing != null) {
            handler.removeCallbacks(existing);
        }
    }

    private void cancelPendingThrottles() {
        for (Runnable r : pendingThrottled.values()) {
            handler.removeCallbacks(r);
        }
        pendingThrottled.clear();
    }

    private void flushTextCommits() {
        for (Runnable commit : pendingTextCommits) {
            commit.run();
        }
    }

    private void notifyPropertyChanged(ScenePropertySpec spec, String value, boolean persist) {
        effectiveValues.put(spec.getKey(), value);
        if (callbacks != null) {
            callbacks.onPropertyChanged(spec, value, persist);
        }
        if (conditionKeys.contains(spec.getKey())) {
            updateConditionVisibility();
        }
    }

    private void updateConditionVisibility() {
        final int count = bindings.size();
        final boolean[] visible = new boolean[count];
        for (int i = 0; i < count; i++) {
            visible[i] = bindings.get(i).compiled.evaluate(effectiveValues);
        }
        for (int i = 0; i < count; i++) {
            if (!bindings.get(i).spec.isEditable()) {
                boolean anyChildVisible = false;
                for (int j = i + 1; j < count; j++) {
                    if (!bindings.get(j).spec.isEditable()) {
                        break;
                    }
                    if (visible[j]) {
                        anyChildVisible = true;
                        break;
                    }
                }
                visible[i] = visible[i] && anyChildVisible;
            }
            bindings.get(i).row.setVisibility(visible[i] ? View.VISIBLE : View.GONE);
        }
    }

    private int dp(int value) {
        return dp(activity, value);
    }

    static int dp(Context context, int value) {
        return Math.round(TypedValue.applyDimension(
                TypedValue.COMPLEX_UNIT_DIP, value, context.getResources().getDisplayMetrics()));
    }
}

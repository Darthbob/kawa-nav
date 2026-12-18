package io.github.darthbob.kawanav;

import android.Manifest;
import android.app.Activity;
import android.app.AlertDialog;
import android.content.Intent;
import android.content.SharedPreferences;
import android.content.pm.PackageManager;
import android.content.res.ColorStateList;
import android.graphics.Typeface;
import android.graphics.drawable.GradientDrawable;
import android.graphics.drawable.RippleDrawable;
import android.provider.Settings;
import android.view.Gravity;
import android.view.View;
import android.view.ViewGroup;
import android.widget.AdapterView;
import android.widget.ArrayAdapter;
import android.widget.Button;
import android.widget.EditText;
import android.widget.FrameLayout;
import android.widget.ImageView;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.Spinner;
import android.widget.Switch;
import android.widget.TextView;

import android.text.InputType;
import java.util.ArrayList;
import java.util.Locale;
import java.util.List;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Base of KawaNav's screens: the shared look and the bottom tab bar. The look follows Rideology's
 * (see {@link Ui}): calm surfaces, values in big condensed figures in the accent colour, grouped rows
 * with hairline dividers, Kawasaki-green icons, and a tab bar with a round record button in the
 * middle. Everything is built with framework views only (no AndroidX, no Material, no XML layouts),
 * with targets big enough for gloves and text readable in sunlight.
 */
public abstract class KawaActivity extends Activity {

    /** The tabs of the bottom bar. */
    protected static final int TAB_HOME = 0, TAB_BIKE = 1, TAB_RIDES = 2, TAB_SETTINGS = 3;
    /** Extra for a tab: the section to scroll to (see {@link SettingsActivity}). */
    public static final String EXTRA_SECTION = "section";

    protected static final int REQ_PERMS = 1;
    protected static final int REQ_BG_LOCATION = 3;

    protected SharedPreferences prefs;
    /** Dark theme; set by each screen's onCreate from the current configuration. */
    protected boolean night;
    /** The scrolling content of a tab page (for scrolling to a section). */
    protected ScrollView pageScroll;

    private FrameLayout recordButton;
    private ImageView recordIcon;
    private boolean backRegistered;

    /** True while the system is in dark mode. */
    protected boolean isNight() {
        return Ui.night(this);
    }

    /**
     * The scrolling page around a screen's content: page background, and the content kept out of the
     * status and navigation bar (clipped at the padding, so nothing scrolls underneath the status bar),
     * also above the keyboard. For screens without the tab bar (one ride, the first-start help).
     */
    protected ScrollView page(View content) {
        systemBarsFollowTheme();
        ScrollView scroll = new ScrollView(this);
        scroll.setId(R.id.page_scroll); // keeps its position when the screen is recreated
        scroll.setBackgroundColor(Ui.bg(night));
        scroll.addView(content);
        scroll.setClipToPadding(true);
        scroll.setOnApplyWindowInsetsListener((v, insets) -> {
            android.graphics.Insets bars = insets.getInsets(android.view.WindowInsets.Type.systemBars()
                    | android.view.WindowInsets.Type.displayCutout() | android.view.WindowInsets.Type.ime());
            v.setPadding(bars.left, bars.top, bars.right, bars.bottom);
            return android.view.WindowInsets.CONSUMED;
        });
        return scroll;
    }

    /** Dark status and navigation bar icons on the light theme, light ones on the dark theme. */
    private void systemBarsFollowTheme() {
        int light = android.view.WindowInsetsController.APPEARANCE_LIGHT_STATUS_BARS
                | android.view.WindowInsetsController.APPEARANCE_LIGHT_NAVIGATION_BARS;
        android.view.WindowInsetsController c = getWindow().getDecorView().getWindowInsetsController();
        if (c != null) c.setSystemBarsAppearance(night ? 0 : light, light);
    }

    // ------------------------------------------------------------------ tab bar

    /**
     * A page of one of the tabs: the scrolling content and the tab bar under it. The status bar's room
     * goes to the content, the navigation bar's to the tab bar; with the keyboard open the bar hides.
     */
    protected View tabPage(int tab, View content) {
        systemBarsFollowTheme();
        ScrollView scroll = new ScrollView(this);
        scroll.setId(R.id.page_scroll); // keeps its position when the screen is recreated
        scroll.addView(content);
        scroll.setClipToPadding(true);
        pageScroll = scroll;
        LinearLayout root = column();
        root.setBackgroundColor(Ui.bg(night));
        root.setClipChildren(false);
        root.addView(scroll, new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f));
        View bar = tabBar(tab);
        root.addView(bar, matchWrap());
        root.setOnApplyWindowInsetsListener((v, insets) -> {
            android.graphics.Insets bars = insets.getInsets(android.view.WindowInsets.Type.systemBars()
                    | android.view.WindowInsets.Type.displayCutout());
            android.graphics.Insets ime = insets.getInsets(android.view.WindowInsets.Type.ime());
            boolean keyboard = ime.bottom > bars.bottom;
            // the record button stands out above the bar: keep the last row clear of it
            scroll.setPadding(bars.left, bars.top, bars.right, dp(Ui.SPACE4));
            bar.setVisibility(keyboard ? View.GONE : View.VISIBLE);
            bar.setPadding(bars.left, 0, bars.right, bars.bottom);
            v.setPadding(0, 0, 0, keyboard ? ime.bottom : 0);
            return android.view.WindowInsets.CONSUMED;
        });
        registerTabBack(tab);
        updateTabBar();
        return root;
    }

    /** Home, Bike, the record button, Rides, Settings. */
    private View tabBar(int current) {
        LinearLayout bar = row();
        bar.setGravity(Gravity.CENTER_VERTICAL);
        bar.setClipChildren(false);
        bar.setClipToPadding(false);
        GradientDrawable bg = new GradientDrawable();
        bg.setColor(Ui.tabBar(night));
        bar.setBackground(new android.graphics.drawable.LayerDrawable(new android.graphics.drawable.Drawable[]{
                bg, hairlineTop()}));
        bar.addView(tabItem(TAB_HOME, R.drawable.ic_home, Lang.t(R.string.tab_home), current), tabWeight());
        bar.addView(tabItem(TAB_BIKE, R.drawable.ic_moto, Lang.t(R.string.tab_bike), current), tabWeight());
        bar.addView(recordSlot(), tabWeight());
        bar.addView(tabItem(TAB_RIDES, R.drawable.ic_list, Lang.t(R.string.tab_rides), current), tabWeight());
        bar.addView(tabItem(TAB_SETTINGS, R.drawable.ic_settings, Lang.t(R.string.settings_title), current), tabWeight());
        return bar;
    }

    private android.graphics.drawable.Drawable hairlineTop() {
        android.graphics.drawable.ShapeDrawable line = new android.graphics.drawable.ShapeDrawable();
        line.getPaint().setColor(Ui.divider(night));
        android.graphics.drawable.InsetDrawable d = new android.graphics.drawable.InsetDrawable(line, 0);
        android.graphics.drawable.LayerDrawable layer = new android.graphics.drawable.LayerDrawable(
                new android.graphics.drawable.Drawable[]{d});
        layer.setLayerHeight(0, Math.max(1, dp(1)));
        layer.setLayerGravity(0, Gravity.TOP | Gravity.FILL_HORIZONTAL);
        return layer;
    }

    private LinearLayout.LayoutParams tabWeight() {
        return new LinearLayout.LayoutParams(0, dp(Ui.TAB_BAR), 1f);
    }

    private View tabItem(int tab, int drawable, String label, int current) {
        boolean on = tab == current;
        int color = on ? Ui.accentText(night) : Ui.inkSecondary(night);
        LinearLayout item = column();
        item.setGravity(Gravity.CENTER);
        ImageView icon = new ImageView(this);
        icon.setImageResource(drawable);
        icon.setColorFilter(color);
        icon.setImportantForAccessibility(View.IMPORTANT_FOR_ACCESSIBILITY_NO);
        item.addView(icon, new LinearLayout.LayoutParams(dp(24), dp(24)));
        TextView t = text(11, on);
        t.setText(label);
        t.setTextColor(color);
        t.setGravity(Gravity.CENTER);
        t.setMaxLines(1);
        t.setPadding(0, dp(2), 0, 0);
        item.addView(t, new LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT,
                ViewGroup.LayoutParams.WRAP_CONTENT));
        item.setContentDescription(on ? Lang.t(R.string.tab_selected, label) : label);
        item.setBackground(new RippleDrawable(ColorStateList.valueOf(Ui.rippleOnPlain(night)), null, null));
        item.setOnClickListener(v -> {
            if (tab == current) {
                if (pageScroll != null) pageScroll.smoothScrollTo(0, 0);
            } else {
                openTab(tab, null);
            }
        });
        return item;
    }

    /** The round record button in the middle of the bar, standing out above it. */
    private View recordSlot() {
        FrameLayout slot = new FrameLayout(this);
        slot.setClipChildren(false);
        recordButton = new FrameLayout(this);
        recordIcon = new ImageView(this);
        recordIcon.setImportantForAccessibility(View.IMPORTANT_FOR_ACCESSIBILITY_NO);
        FrameLayout.LayoutParams ilp = new FrameLayout.LayoutParams(dp(26), dp(26), Gravity.CENTER);
        recordButton.addView(recordIcon, ilp);
        FrameLayout.LayoutParams lp = new FrameLayout.LayoutParams(dp(Ui.RECORD_BUTTON), dp(Ui.RECORD_BUTTON),
                Gravity.CENTER_HORIZONTAL | Gravity.TOP);
        lp.topMargin = -dp(18);
        slot.addView(recordButton, lp);
        recordButton.setOnClickListener(v -> onRecordTapped());
        return slot;
    }

    /** Colours the record button for the recorder's state: green idle, red recording, amber paused. */
    protected void updateTabBar() {
        if (recordButton == null) return;
        int state = Hub.rideState;
        int fill = state == RideRecorder.RECORDING ? Ui.recording()
                : state == RideRecorder.PAUSED ? Ui.recordPaused() : Ui.recordIdle();
        if (Integer.valueOf(fill).equals(recordButton.getTag())) return;
        recordButton.setTag(fill);
        GradientDrawable circle = new GradientDrawable();
        circle.setShape(GradientDrawable.OVAL);
        circle.setColor(fill);
        circle.setStroke(dp(4), Ui.tabBar(night));
        recordButton.setBackground(new RippleDrawable(ColorStateList.valueOf(Ui.rippleOnFill()), circle, null));
        recordIcon.setImageResource(state == RideRecorder.RECORDING ? R.drawable.ic_stop
                : state == RideRecorder.PAUSED ? R.drawable.ic_pause : R.drawable.ic_record);
        recordIcon.setColorFilter(state == RideRecorder.PAUSED ? Ui.bannerInk() : 0xFFFFFFFF);
        recordButton.setContentDescription(state == RideRecorder.IDLE ? Lang.t(R.string.record_idle)
                : state == RideRecorder.PAUSED ? Lang.t(R.string.record_paused) : Lang.t(R.string.record_recording));
    }

    /** Idle: starts recording (and KawaNav, if needed). Recording or paused: pause, continue or stop. */
    protected void onRecordTapped() {
        if (Hub.rideState == RideRecorder.IDLE) {
            boolean running = Hub.serviceRunning;
            String problem = BridgeService.startRide(this);
            android.widget.Toast.makeText(this, problem != null ? Lang.t(R.string.record_not_started, problem)
                    : running ? Lang.t(R.string.main_ride_recording_plain) : Lang.t(R.string.record_starting),
                    problem != null ? android.widget.Toast.LENGTH_LONG : android.widget.Toast.LENGTH_SHORT).show();
        } else {
            boolean paused = Hub.rideState == RideRecorder.PAUSED;
            new AlertDialog.Builder(this)
                    .setTitle(paused ? Lang.t(R.string.record_paused_title) : Lang.t(R.string.main_ride_recording_plain))
                    .setMessage(Hub.rideText)
                    .setPositiveButton(Lang.t(R.string.main_stop_ride), (d, w) -> {
                        BridgeService.stopRide();
                        recordButton.postDelayed(this::updateTabBar, 300);
                    })
                    .setNeutralButton(paused ? Lang.t(R.string.common_continue) : Lang.t(R.string.main_pause), (d, w) -> {
                        BridgeService.toggleRidePause();
                        recordButton.postDelayed(this::updateTabBar, 300);
                    })
                    .setNegativeButton(Lang.t(R.string.common_cancel), null)
                    .show();
        }
        recordButton.postDelayed(this::updateTabBar, 300);
    }

    /**
     * Opens a tab: the screen already open is brought back as it was, fading in over the one before.
     * The animation goes with the start itself: Android plays its own one for a reorder, also with
     * FLAG_ACTIVITY_NO_ANIMATION, and a tab's overrideActivityTransition only counts when it is created.
     */
    protected void openTab(int tab, String section) {
        Class<?> target = tab == TAB_BIKE ? BikeActivity.class : tab == TAB_RIDES ? RidesActivity.class
                : tab == TAB_SETTINGS ? SettingsActivity.class : MainActivity.class;
        Intent i = new Intent(this, target).addFlags(Intent.FLAG_ACTIVITY_REORDER_TO_FRONT);
        if (section != null) i.putExtra(EXTRA_SECTION, section);
        startActivity(i, android.app.ActivityOptions.makeCustomAnimation(this,
                R.anim.tab_enter, R.anim.tab_hold).toBundle());
    }

    /** Back on a tab goes to Home; on Home it leaves the app (the tabs stay as they are). */
    private void registerTabBack(int tab) {
        if (backRegistered) return;
        backRegistered = true;
        getOnBackInvokedDispatcher().registerOnBackInvokedCallback(
                android.window.OnBackInvokedDispatcher.PRIORITY_DEFAULT, () -> {
                    if (tab == TAB_HOME) moveTaskToBack(true);
                    else openTab(TAB_HOME, null);
                });
    }

    /**
     * The bar on top of a tab or screen: the title in the middle, a back arrow on the left when
     * {@code back} is given, and room for an action on the right.
     */
    /** A header with two actions on the right (the title stays in the middle). */
    protected LinearLayout headerBar(String title, View.OnClickListener back, View action, View second) {
        LinearLayout r = headerBar(title, back, action);
        // room for the second on the left as well, so the title keeps the middle
        r.getChildAt(0).setLayoutParams(new LinearLayout.LayoutParams(dp(Ui.TOUCH_MIN) * 2, dp(Ui.TOUCH_MIN)));
        r.addView(second, r.getChildCount() - 1, new LinearLayout.LayoutParams(dp(Ui.TOUCH_MIN), dp(Ui.TOUCH_MIN)));
        return r;
    }

    protected LinearLayout headerBar(String title, View.OnClickListener back, View action) {
        LinearLayout r = row();
        r.setPadding(0, dp(Ui.SPACE2), 0, dp(Ui.SPACE2));
        r.setMinimumHeight(dp(56));
        View left;
        if (back != null) {
            ImageView arrow = new ImageView(this);
            arrow.setImageResource(R.drawable.ic_back);
            arrow.setColorFilter(Ui.ink(night));
            arrow.setScaleType(ImageView.ScaleType.CENTER);
            arrow.setContentDescription(Lang.t(R.string.common_back));
            arrow.setBackground(new RippleDrawable(ColorStateList.valueOf(Ui.rippleOnPlain(night)), null, null));
            arrow.setOnClickListener(back);
            left = arrow;
        } else {
            left = new View(this);
        }
        r.addView(left, new LinearLayout.LayoutParams(dp(Ui.TOUCH_MIN), dp(Ui.TOUCH_MIN)));
        TextView t = text(18, false);
        t.setTypeface(Ui.titles());
        t.setText(title);
        t.setGravity(Gravity.CENTER);
        t.setMaxLines(1);
        t.setEllipsize(android.text.TextUtils.TruncateAt.END);
        t.setTag("title");
        r.addView(t, weight());
        View right = action != null ? action : new View(this);
        r.addView(right, new LinearLayout.LayoutParams(dp(Ui.TOUCH_MIN), dp(Ui.TOUCH_MIN)));
        return r;
    }

    /** A small round icon button (refresh, edit) for the right of a header. */
    protected ImageView headerAction(int drawable, String description, View.OnClickListener l) {
        ImageView v = new ImageView(this);
        v.setImageResource(drawable);
        v.setColorFilter(Ui.accentText(night));
        v.setScaleType(ImageView.ScaleType.CENTER);
        v.setContentDescription(description);
        v.setBackground(new RippleDrawable(ColorStateList.valueOf(Ui.rippleOnPlain(night)), null, null));
        v.setOnClickListener(l);
        return v;
    }

    // ------------------------------------------------------------------ text

    protected TextView text(int size, boolean bold) {
        TextView t = new TextView(this);
        t.setTextSize(size);
        if (bold) t.setTypeface(Typeface.DEFAULT_BOLD);
        t.setTextColor(Ui.ink(night));
        return t;
    }

    /** The screen's name, at the top of a page. */
    protected TextView display(String s) {
        TextView t = text(24, false);
        t.setTypeface(Ui.titles());
        t.setText(s);
        return t;
    }

    /** The small line under the title, and the one under a section header. */
    protected TextView secondary(String s) {
        TextView t = text(13, false);
        t.setText(s);
        t.setTextColor(Ui.inkSecondary(night));
        return t;
    }

    /** Fine print: legal notes, captions under charts. */
    protected TextView note(String s) {
        TextView t = text(12, false);
        t.setText(s);
        t.setTextColor(Ui.inkMuted(night));
        return t;
    }

    /** A figure in the instrument face and the accent colour. */
    protected TextView number(int size) {
        TextView t = text(size, false);
        t.setTypeface(Ui.numbers());
        t.setTextColor(Ui.accentText(night));
        t.setFontFeatureSettings("tnum");
        t.setIncludeFontPadding(false);
        return t;
    }

    /** A small icon: quiet grey, or Kawasaki green with {@code accent}. */
    protected ImageView icon(int drawable, boolean accent) {
        ImageView v = new ImageView(this);
        v.setImageResource(drawable);
        int size = dp(20);
        v.setLayoutParams(new LinearLayout.LayoutParams(size, size));
        v.setColorFilter(accent ? Ui.brand(night) : Ui.inkSecondary(night));
        v.setImportantForAccessibility(View.IMPORTANT_FOR_ACCESSIBILITY_NO);
        return v;
    }

    /** An icon followed by a gap, to put in front of a title. */
    protected LinearLayout iconTitle(int drawable, TextView title) {
        LinearLayout r = row();
        r.addView(icon(drawable, true));
        LinearLayout.LayoutParams lp = weight();
        lp.leftMargin = dp(Ui.SPACE2);
        r.addView(title, lp);
        return r;
    }

    /** The name of a row or of a value's label. */
    protected TextView itemTitle(String s) {
        TextView t = text(15, false);
        t.setText(s);
        return t;
    }

    /** A value on the right of a row. */
    protected TextView value(String s) {
        TextView t = text(15, true);
        t.setText(s);
        t.setGravity(Gravity.END);
        return t;
    }

    /** The header of a card: the title of a group of rows. */
    protected TextView cardTitle(String s) {
        TextView t = text(16, false);
        t.setTypeface(Ui.titles());
        t.setText(s);
        t.setPadding(0, dp(2), 0, dp(4));
        return t;
    }

    /** A header above a group of rows, on the page background: short, in sentence case, like Rideology's. */
    protected TextView sectionHeader(String s) {
        TextView t = text(15, false);
        t.setTypeface(Ui.titles());
        t.setText(s);
        return t;
    }

    /** A section header with its green icon. */
    protected LinearLayout sectionHeader(int drawable, String s) {
        LinearLayout r = row();
        r.setPadding(dp(Ui.SPACE1), dp(Ui.SPACE5), dp(Ui.SPACE1), dp(Ui.SPACE2));
        if (drawable != 0) r.addView(icon(drawable, true), iconGap());
        r.addView(sectionHeader(s), weight());
        return r;
    }

    /** The room a small icon takes in front of a label (20 dp + a gap). */
    protected LinearLayout.LayoutParams iconGap() {
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(dp(20), dp(20));
        lp.rightMargin = dp(Ui.SPACE2);
        return lp;
    }

    // ------------------------------------------------------------------ containers

    protected LinearLayout row() {
        LinearLayout r = new LinearLayout(this);
        r.setOrientation(LinearLayout.HORIZONTAL);
        r.setGravity(Gravity.CENTER_VERTICAL);
        return r;
    }

    protected LinearLayout column() {
        LinearLayout c = new LinearLayout(this);
        c.setOrientation(LinearLayout.VERTICAL);
        return c;
    }

    /** A group of rows on a rounded surface, no border, no shadow. */
    protected LinearLayout group() {
        LinearLayout c = column();
        c.setPadding(dp(Ui.CARD_PAD_H), dp(2), dp(Ui.CARD_PAD_H), dp(2));
        GradientDrawable bg = new GradientDrawable();
        bg.setColor(Ui.surface(night));
        bg.setCornerRadius(dp(Ui.RADIUS_GROUP));
        c.setBackground(bg);
        LinearLayout.LayoutParams lp = matchWrap();
        lp.setMargins(0, 0, 0, dp(Ui.CARD_GAP));
        c.setLayoutParams(lp);
        return c;
    }

    /** A card with room for content (hero blocks, charts, debug text). */
    protected LinearLayout card() {
        LinearLayout c = column();
        c.setPadding(dp(Ui.CARD_PAD_H), dp(Ui.CARD_PAD_V), dp(Ui.CARD_PAD_H), dp(Ui.CARD_PAD_V));
        GradientDrawable bg = new GradientDrawable();
        bg.setColor(Ui.surface(night));
        bg.setCornerRadius(dp(Ui.RADIUS_GROUP));
        c.setBackground(bg);
        LinearLayout.LayoutParams lp = matchWrap();
        lp.setMargins(0, dp(Ui.CARD_GAP), 0, dp(Ui.CARD_GAP));
        c.setLayoutParams(lp);
        return c;
    }

    /** The dark well of a "panel": the dash preview, black in the dark theme with a thin outline. */
    protected LinearLayout panel() {
        LinearLayout c = column();
        c.setPadding(dp(Ui.CARD_PAD_H), dp(Ui.CARD_PAD_V), dp(Ui.CARD_PAD_H), dp(Ui.CARD_PAD_V));
        GradientDrawable bg = new GradientDrawable();
        bg.setColor(night ? Ui.surfaceSunken(true) : Ui.surface(false));
        bg.setStroke(Math.max(1, dp(1)), night ? Ui.divider(true) : Ui.outline(false));
        bg.setCornerRadius(dp(Ui.RADIUS_GROUP));
        c.setBackground(bg);
        LinearLayout.LayoutParams lp = matchWrap();
        lp.setMargins(0, dp(Ui.CARD_GAP), 0, dp(Ui.CARD_GAP));
        c.setLayoutParams(lp);
        return c;
    }

    /** A row of a group: text on the left, a control on the right. */
    protected LinearLayout settingRow() {
        LinearLayout r = row();
        r.setPadding(0, dp(Ui.ROW_PAD_V), 0, dp(Ui.ROW_PAD_V));
        r.setMinimumHeight(dp(Ui.TOUCH_MIN));
        return r;
    }

    /** A tappable row: title, up to two lines under it, and a chevron when it opens something. */
    protected View listRow(String title, String line1, String line2, boolean chevron, View.OnClickListener l) {
        return listRow(0, title, line1, line2, chevron, l);
    }

    /** @param drawable a leading icon, or 0 for none */
    protected View listRow(int drawable, String title, String line1, String line2, boolean chevron, View.OnClickListener l) {
        LinearLayout r = row();
        r.setPadding(0, dp(Ui.ROW_PAD_V), 0, dp(Ui.ROW_PAD_V));
        r.setMinimumHeight(dp(Ui.TOUCH_MIN));
        if (drawable != 0) {
            LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(dp(20), dp(20));
            lp.rightMargin = dp(Ui.SPACE3);
            r.addView(icon(drawable, true), lp);
        }
        LinearLayout t = column();
        t.addView(itemTitle(title));
        if (line1 != null && !line1.isEmpty()) t.addView(secondary(line1));
        if (line2 != null && !line2.isEmpty()) t.addView(secondary(line2));
        r.addView(t, weight());
        if (chevron) r.addView(chevron());
        if (l != null) r.setOnClickListener(l);
        return r;
    }

    protected TextView chevron() {
        TextView c = text(22, false);
        c.setText("›");
        c.setTextColor(Ui.inkMuted(night));
        c.setPadding(dp(Ui.SPACE2), 0, 0, 0);
        return c;
    }

    /** Adds a row to a group with a hairline under it (except after the last one). */
    protected void addRow(LinearLayout group, View row) {
        boolean first = group.getChildCount() == 0;
        if (!first) {
            View d = new View(this);
            d.setBackgroundColor(Ui.divider(night));
            LinearLayout.LayoutParams lp = matchWrap();
            lp.height = Math.max(1, dp(1));
            group.addView(d, lp);
        }
        group.addView(row);
    }

    /** A small rounded tag: "DEBUG", "Connected", "Paused". */
    protected TextView pill(String text, int fill, int inkColor) {
        TextView t = text(12, true);
        t.setText(text);
        t.setTextColor(inkColor);
        t.setPadding(dp(8), dp(3), dp(8), dp(3));
        GradientDrawable bg = new GradientDrawable();
        bg.setColor(fill);
        bg.setCornerRadius(dp(9));
        t.setBackground(bg);
        return t;
    }

    /** The "DEBUG" tag of the test tools. */
    protected TextView debugPill() {
        return pill("DEBUG", (Ui.accent(night) & 0x00FFFFFF) | 0x33000000, Ui.accentText(night));
    }

    // ------------------------------------------------------------------ numbers

    /** A figure with its unit, as two views: the figure in the instrument face, the unit small and quiet. */
    protected final class Figure {
        public final LinearLayout view;
        public final TextView number;
        public final TextView unit;
        private final int bigSize;

        Figure(int size, int gravity) {
            bigSize = size;
            view = row();
            view.setGravity(gravity | Gravity.BOTTOM);
            number = number(size);
            unit = text(Math.max(12, size / 3), false);
            unit.setTextColor(Ui.inkSecondary(night));
            unit.setPadding(dp(4), 0, 0, Math.max(0, dp(size / 12)));
            view.addView(number);
            view.addView(unit);
        }

        /**
         * "12,345 km" becomes the figure 12,345 and the unit km; "1 h 05 min" or "35° / 31°" stay one
         * figure; anything that does not start with a number is shown as plain text.
         */
        public void set(String value) {
            String[] p = splitFigure(value);
            if (p != null && p[1].matches(".*[0-9].*")) {
                if (!value.contentEquals(number.getText())) number.setText(value);
                number.setTypeface(Ui.numbers());
                number.setTextSize(bigSize);
                unit.setVisibility(View.GONE);
            } else if (p != null) {
                if (!p[0].contentEquals(number.getText())) number.setText(p[0]);
                if (!p[1].contentEquals(unit.getText())) unit.setText(p[1]);
                number.setTypeface(Ui.numbers());
                number.setTextSize(bigSize);
                unit.setVisibility(p[1].isEmpty() ? View.GONE : View.VISIBLE);
            } else {
                if (!value.contentEquals(number.getText())) number.setText(value);
                number.setTypeface(Typeface.DEFAULT_BOLD);
                number.setTextSize(15);
                unit.setVisibility(View.GONE);
            }
        }

        public void color(int c) {
            number.setTextColor(c);
        }
    }

    private static final Pattern FIGURE = Pattern.compile("^([-+−]?[0-9][0-9,.]*)\\s*(.*)$");

    /** {figure, unit} of a value like "12,345 km" or "85 °C", null if it does not start with a number. */
    static String[] splitFigure(String value) {
        if (value == null) return null;
        Matcher m = FIGURE.matcher(value.trim());
        if (!m.matches()) return null;
        return new String[]{m.group(1), m.group(2) == null ? "" : m.group(2).trim()};
    }

    protected Figure figure(int size, int gravity) {
        return new Figure(size, gravity);
    }

    /** The big value of a screen: figure and unit in the middle, what it is under it (Rideology's "Remaining range"). */
    protected final class Hero {
        public final LinearLayout view;
        public final Figure figure;
        public final TextView caption;

        Hero(int size) {
            view = column();
            view.setGravity(Gravity.CENTER_HORIZONTAL);
            figure = new Figure(size, Gravity.CENTER_HORIZONTAL);
            view.addView(figure.view);
            caption = secondary("");
            caption.setGravity(Gravity.CENTER);
            caption.setPadding(0, dp(Ui.SPACE1), 0, 0);
            view.addView(caption);
        }
    }

    protected Hero hero(int size) {
        return new Hero(size);
    }

    /**
     * A group of rows with a title that folds it away. The header is the tap target (the section header
     * itself is about 48 dp tall); when folded, a one-line preview takes the place of the rows so the
     * screen still says something about what is inside. Used where a page has more numbers than a rider
     * wants to look at at once.
     */
    protected final class Section {
        public final LinearLayout view, body;
        private final TextView preview, arrow;
        private final String title;
        private boolean open;

        Section(int drawable, String title, boolean open) {
            this.title = title;
            view = column();
            LinearLayout head = row();
            head.addView(sectionHeader(drawable, title), weight());
            arrow = chevron();
            head.addView(arrow);
            head.setOnClickListener(v -> setOpen(!this.open));
            view.addView(head);
            preview = secondary("");
            preview.setPadding(dp(Ui.SPACE1), 0, dp(Ui.SPACE1), dp(Ui.SPACE2));
            view.addView(preview);
            body = column();
            view.addView(body);
            setOpen(open);
        }

        /** The line shown while folded: what the rider would see if they opened it. */
        public void setPreview(String text) {
            preview.setText(text);
            preview.setVisibility(open || text.isEmpty() ? View.GONE : View.VISIBLE);
        }

        public void setOpen(boolean nowOpen) {
            open = nowOpen;
            body.setVisibility(nowOpen ? View.VISIBLE : View.GONE);
            preview.setVisibility(nowOpen || preview.getText().length() == 0 ? View.GONE : View.VISIBLE);
            arrow.setRotation(nowOpen ? 90 : 0);
            view.setContentDescription(Lang.t(nowOpen ? R.string.section_open : R.string.section_closed, title));
        }

        public boolean isOpen() {
            return open;
        }
    }

    protected Section section(int drawable, String title, boolean open) {
        return new Section(drawable, title, open);
    }

    /** A row of a value list: icon and label on the left, the figure on the right. */
    protected final class ValueRow {
        public final LinearLayout view;
        public final TextView label;
        public final Figure figure;

        ValueRow(int drawable, String labelText) {
            view = row();
            view.setPadding(0, dp(10), 0, dp(10));
            view.setMinimumHeight(dp(Ui.TOUCH_MIN));
            if (drawable != 0) view.addView(icon(drawable, false), iconGap());
            label = itemTitle(labelText);
            view.addView(label, weight());
            figure = new Figure(22, Gravity.END);
            // a long value wraps instead of taking the whole row: the label would get no width at all and
            // grow one letter per line
            figure.number.setMaxWidth(getResources().getDisplayMetrics().widthPixels / 2);
            LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT,
                    ViewGroup.LayoutParams.WRAP_CONTENT);
            lp.leftMargin = dp(Ui.SPACE2);
            view.addView(figure.view, lp);
        }
    }

    protected ValueRow valueRow(int drawable, String label, String value) {
        ValueRow r = new ValueRow(drawable, label);
        r.figure.set(value);
        return r;
    }

    /** One number a rider glances at: the figure big in the accent colour, what it is under it. */
    protected View statTile(String label, String value) {
        LinearLayout c = column();
        c.setPadding(dp(Ui.SPACE3), dp(10), dp(Ui.SPACE3), dp(10));
        c.setMinimumHeight(dp(Ui.TOUCH_MIN));
        GradientDrawable bg = new GradientDrawable();
        bg.setColor(Ui.surfaceSunken(night));
        bg.setCornerRadius(dp(Ui.RADIUS_TILE));
        c.setBackground(bg);
        Figure f = new Figure(22, Gravity.START);
        f.set(value);
        TextView l = text(12, false);
        l.setText(label);
        l.setTextColor(Ui.inkSecondary(night));
        l.setPadding(0, dp(2), 0, 0);
        c.addView(f.view);
        c.addView(l);
        return c;
    }

    /** Rows of equal tiles with 8 dp gaps; null tiles (no value) are left out, the last row is padded. */
    protected LinearLayout statGrid(int cols, View... all) {
        List<View> shown = new ArrayList<>();
        for (View t : all) if (t != null) shown.add(t);
        View[] tiles = shown.toArray(new View[0]);
        LinearLayout grid = column();
        for (int i = 0; i < tiles.length; i += cols) {
            LinearLayout r = row();
            r.setGravity(Gravity.TOP);
            if (i > 0) r.setPadding(0, dp(Ui.SPACE2), 0, 0);
            for (int j = 0; j < cols; j++) {
                int k = i + j;
                if (j > 0) {
                    View gap = new View(this);
                    gap.setLayoutParams(new LinearLayout.LayoutParams(dp(Ui.SPACE2), 1));
                    r.addView(gap);
                }
                if (k < tiles.length) r.addView(tiles[k], weight());
                else r.addView(new View(this), weight());
            }
            grid.addView(r);
        }
        return grid;
    }

    /** A menu tile, like Rideology's "Vehicle menu": a green icon over a short label. */
    protected View menuTile(int drawable, String label, View.OnClickListener l) {
        LinearLayout c = column();
        c.setGravity(Gravity.CENTER);
        c.setPadding(dp(Ui.SPACE2), dp(14), dp(Ui.SPACE2), dp(12));
        c.setMinimumHeight(dp(104)); // room for a two-line label: all tiles of a row the same height
        GradientDrawable bg = new GradientDrawable();
        bg.setColor(Ui.surface(night));
        bg.setCornerRadius(dp(Ui.RADIUS_TILE));
        c.setBackground(new RippleDrawable(ColorStateList.valueOf(Ui.rippleOnPlain(night)), bg, null));
        ImageView i = new ImageView(this);
        i.setImageResource(drawable);
        i.setColorFilter(Ui.brand(night));
        i.setImportantForAccessibility(View.IMPORTANT_FOR_ACCESSIBILITY_NO);
        c.addView(i, new LinearLayout.LayoutParams(dp(28), dp(28)));
        TextView t = text(13, false);
        t.setText(label);
        t.setGravity(Gravity.CENTER);
        t.setMaxLines(2);
        t.setPadding(0, dp(Ui.SPACE2), 0, 0);
        c.addView(t);
        c.setContentDescription(label);
        c.setOnClickListener(l);
        return c;
    }

    // ------------------------------------------------------------------ controls

    protected interface OnPos {
        void on(int pos);
    }

    protected interface OnNumber {
        void on(double value);
    }

    /**
     * A row showing a date, opening the phone's date picker on tap and writing the day chosen (midday, so
     * time zones cannot move it) into {@code day}. For entries about something that happened before the
     * rider got round to writing it down.
     */
    protected View dateRow(long[] day) {
        Button b = neutralButton("", null);
        java.text.DateFormat df = java.text.DateFormat.getDateInstance(java.text.DateFormat.MEDIUM);
        b.setText(df.format(new java.util.Date(day[0])));
        b.setOnClickListener(v -> {
            java.util.Calendar c = java.util.Calendar.getInstance();
            c.setTimeInMillis(day[0]);
            new android.app.DatePickerDialog(this, (view, year, month, dayOfMonth) -> {
                java.util.Calendar picked = java.util.Calendar.getInstance();
                picked.clear();
                picked.set(year, month, dayOfMonth, 12, 0, 0);
                day[0] = picked.getTimeInMillis();
                b.setText(df.format(new java.util.Date(day[0])));
            }, c.get(java.util.Calendar.YEAR), c.get(java.util.Calendar.MONTH),
                    c.get(java.util.Calendar.DAY_OF_MONTH)).show();
        });
        return b;
    }

    /**
     * Asks for a number, with the phone's keyboard (a typed value wins over the spinner's choices). The
     * field starts on {@code before} and is checked against the range; an empty field calls
     * {@code ok} with {@code before}.
     */
    protected void askNumber(String title, double before, double min, double max, String fmt, OnNumber ok) {
        EditText input = new EditText(this);
        input.setInputType(InputType.TYPE_CLASS_NUMBER | InputType.TYPE_NUMBER_FLAG_DECIMAL);
        input.setSingleLine(true);
        if (before == before) input.setText(String.format(Locale.ROOT, fmt, before));
        android.widget.LinearLayout box = column();
        box.setPadding(dp(Ui.SPACE4), dp(Ui.SPACE2), dp(Ui.SPACE4), 0);
        box.addView(input);
        new AlertDialog.Builder(this)
                .setTitle(title)
                .setView(box)
                .setPositiveButton(Lang.t(R.string.planner_save), (d, w) -> {
                    double v = before;
                    try {
                        v = Double.parseDouble(input.getText().toString().trim().replace(',', '.'));
                    } catch (NumberFormatException ignored) {
                    }
                    ok.on(Math.max(min, Math.min(max, v)));
                })
                .setNegativeButton(Lang.t(R.string.common_cancel), null)
                .show();
    }

    protected AdapterView.OnItemSelectedListener onSelect(OnPos f) {
        return new AdapterView.OnItemSelectedListener() {
            @Override
            public void onItemSelected(AdapterView<?> parent, View view, int position, long id) {
                f.on(position);
            }

            @Override
            public void onNothingSelected(AdapterView<?> parent) {}
        };
    }

    /** A plain button: the caller gives it a look (see {@link #tint}). */
    protected Button button(String text, View.OnClickListener l) {
        Button b = new Button(this);
        b.setText(text);
        b.setAllCaps(false);
        b.setTextSize(15);
        b.setMinimumHeight(dp(Ui.TOUCH_MIN));
        b.setStateListAnimator(null);
        b.setOnClickListener(l);
        return b;
    }

    /** The main action of a screen or card: lime fill with dark text, 56 dp tall. */
    protected Button primaryButton(String text, View.OnClickListener l) {
        Button b = button(text, l);
        b.setTextColor(Ui.onAccent(night));
        b.setTextSize(16);
        b.setTypeface(Typeface.DEFAULT_BOLD);
        b.setMinHeight(dp(Ui.TOUCH_PRIMARY));
        tint(b, Ui.accent(night));
        return b;
    }

    /** Puts a button back to the primary look (after it was made neutral). */
    protected void primary(Button b) {
        b.setTextColor(Ui.onAccent(night));
        tint(b, Ui.accent(night));
    }

    /** The other choice: outline, accent text, quieter than the primary action. */
    protected Button secondaryButton(String text, View.OnClickListener l) {
        Button b = button(text, l);
        b.setTextColor(Ui.accentText(night));
        outline(b);
        return b;
    }

    /** "Stop", "Cancel": filled neutral grey, white text. */
    protected Button neutralButton(String text, View.OnClickListener l) {
        Button b = button(text, l);
        b.setTextColor(0xFFFFFFFF);
        b.setTextSize(16);
        b.setTypeface(Typeface.DEFAULT_BOLD);
        b.setMinHeight(dp(Ui.TOUCH_PRIMARY));
        tint(b, Ui.solidNeutral(night));
        return b;
    }

    /** Puts a button to the neutral look. */
    protected void neutral(Button b) {
        b.setTextColor(0xFFFFFFFF);
        tint(b, Ui.solidNeutral(night));
    }

    /** Something that throws data away: red, and never the first thing in a row. */
    protected Button destructiveButton(String text, View.OnClickListener l) {
        Button b = button(text, l);
        b.setTextColor(0xFFFFFFFF);
        b.setTextSize(16);
        b.setTypeface(Typeface.DEFAULT_BOLD);
        b.setMinHeight(dp(Ui.TOUCH_PRIMARY));
        tint(b, Ui.dangerFill(night));
        return b;
    }

    /** A button with a small icon in front of its label. */
    protected Button iconButton(Button b, int drawable) {
        android.graphics.drawable.Drawable icon = getDrawable(drawable);
        if (icon != null) {
            int size = dp(18);
            icon.setBounds(0, 0, size, size);
            icon.setTint(b.getCurrentTextColor());
            b.setCompoundDrawablesRelative(icon, null, null, null);
            b.setCompoundDrawablePadding(dp(Ui.SPACE2));
        }
        return b;
    }

    /** Gives a button the rounded filled look; cached in the tag because refresh runs often. */
    protected void tint(Button b, int color) {
        if (Integer.valueOf(color).equals(b.getTag())) return; // called on every refresh
        b.setTag(color);
        GradientDrawable bg = new GradientDrawable();
        bg.setColor(color);
        bg.setCornerRadius(dp(Ui.RADIUS_BUTTON));
        b.setBackground(new RippleDrawable(ColorStateList.valueOf(Ui.rippleOnFill()), bg, null));
    }

    /** A filled button with a quiet grey ink: used when it is not the main action of the screen. */
    protected void quiet(Button b) {
        if (Integer.valueOf(Ui.surfaceSunken(night)).equals(b.getTag())) return; // already quiet
        b.setTag(Ui.surfaceSunken(night));
        GradientDrawable bg = new GradientDrawable();
        bg.setColor(Ui.surfaceSunken(night));
        bg.setCornerRadius(dp(Ui.RADIUS_BUTTON));
        b.setTextColor(Ui.ink(night));
        b.setBackground(new RippleDrawable(ColorStateList.valueOf(Ui.rippleOnPlain(night)), bg, null));
    }

    /** The outlined look of {@link #secondaryButton}. */
    protected void outline(Button b) {
        GradientDrawable bg = new GradientDrawable();
        bg.setColor(0x00000000);
        bg.setStroke(Math.max(1, dp(1)), Ui.outline(night));
        bg.setCornerRadius(dp(Ui.RADIUS_BUTTON));
        b.setBackground(new RippleDrawable(ColorStateList.valueOf(Ui.rippleOnPlain(night)), bg, null));
    }

    /** A switch in the accent colour. */
    protected Switch accentSwitch(boolean checked) {
        Switch s = new Switch(this);
        s.setChecked(checked);
        s.setMinimumHeight(dp(Ui.TOUCH_MIN));
        int[][] states = {{android.R.attr.state_checked}, {}};
        int accent = Ui.accent(night);
        s.setThumbTintList(new ColorStateList(states, new int[]{accent, Ui.outline(night)}));
        s.setTrackTintList(new ColorStateList(states,
                new int[]{(accent & 0x00FFFFFF) | 0x66000000, night ? 0x33545454 : 0x33D9D9D9}));
        return s;
    }

    /** A row with a switch: any change is stored and the bridge is told. */
    protected View switchRow(String title, String sub, String key, boolean byDefault) {
        return switchRow(title, sub, null, key, byDefault, null, null);
    }

    /** @param after run after the setting was stored (e.g. to tell the listener about a dash-icon change) */
    protected View switchRow(String title, String sub, String key, boolean byDefault, java.util.function.Consumer<Boolean> after) {
        return switchRow(title, sub, null, key, byDefault, after, null);
    }

    /** @param help what the "?" after the title explains, or null for none */
    protected View switchRow(String title, String sub, String key, boolean byDefault, java.util.function.Consumer<Boolean> after,
                             Help help) {
        return switchRow(title, sub, null, key, byDefault, after, help);
    }

    /**
     * A setting that is on or off: its name (with the "?" of its help), a short line under it, the switch
     * at the end. A tap anywhere on the row flips it.
     *
     * @param under a line under the text that the caller keeps up to date (a status), or null
     */
    protected View switchRow(String title, String sub, View under, String key, boolean byDefault,
                             java.util.function.Consumer<Boolean> after, Help help) {
        LinearLayout r = settingRow();
        r.addView(rowText(r, title, sub, under, help), weight());
        Switch s = accentSwitch(prefs.getBoolean(key, byDefault));
        s.setOnCheckedChangeListener((b, on) -> {
            prefs.edit().putBoolean(key, on).apply();
            BridgeService.settingsChanged();
            if (after != null) after.accept(on);
        });
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        lp.leftMargin = dp(Ui.SPACE3);
        r.addView(s, lp);
        tappable(r, v -> s.toggle());
        return r;
    }

    protected View choiceRow(String title, String sub, String[] items, int selected, OnPos f) {
        return choiceRow(title, sub, null, null, items, selected, f);
    }

    /** @param help what the "?" after the title explains, or null for none */
    protected View choiceRow(String title, String sub, Help help, String[] items, int selected, OnPos f) {
        return choiceRow(title, sub, help, null, items, selected, f);
    }

    /**
     * A setting with a few choices: its name (with the "?" of its help) and a short line on the left, the
     * chosen one on the right in the accent colour. A tap on the row opens the choices ({@link Sheet#choose}).
     *
     * @param under a line under the text that the caller keeps up to date (a status), or null
     */
    protected View choiceRow(String title, String sub, Help help, View under, String[] items, int selected, OnPos f) {
        LinearLayout r = settingRow();
        r.addView(rowText(r, title, sub, under, help), weight());
        int[] chosen = {Math.max(0, Math.min(items.length - 1, selected))};
        TextView value = text(15, false);
        value.setText(items[chosen[0]]);
        value.setTextColor(Ui.accentText(night));
        value.setGravity(Gravity.END);
        value.setMaxWidth(dp(140));
        value.setMaxLines(2);
        value.setEllipsize(android.text.TextUtils.TruncateAt.END);
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        lp.leftMargin = dp(Ui.SPACE3);
        r.addView(value, lp);
        TextView more = chevron();
        r.addView(more);
        tappable(r, v -> Sheet.choose(this, value, title, items, chosen[0], pos -> {
            if (pos == chosen[0]) return;
            chosen[0] = pos;
            value.setText(items[pos]);
            f.on(pos);
        }));
        return r;
    }

    /** The text of a settings row: its name with the "?" of its help, a short line, and a status line. */
    private LinearLayout rowText(View row, String title, String sub, View under, Help help) {
        LinearLayout t = column();
        t.addView(rowTitle(row, title, help));
        if (sub != null && !sub.isEmpty()) {
            TextView s = secondary(sub);
            s.setPadding(0, dp(2), 0, 0);
            t.addView(s);
        }
        if (under != null) t.addView(under);
        return t;
    }

    /** Makes a whole row react to a tap, with the ripple of a plain surface. */
    protected void tappable(View row, View.OnClickListener l) {
        row.setOnClickListener(l);
        row.setBackground(new RippleDrawable(ColorStateList.valueOf(Ui.rippleOnPlain(night)), null,
                new android.graphics.drawable.ColorDrawable(0xFFFFFFFF)));
    }

    /**
     * What the "?" of a setting explains: a picture drawn for the help sheet's dark panel
     * ({@code R.drawable.help_…}, 0 for none) and the text under it.
     */
    protected record Help(int picture, String text) {}

    /** A setting's help: its picture and its text. */
    protected static Help help(int picture, int text) {
        return new Help(picture, Lang.t(text));
    }

    /**
     * The name of a settings row. With help, a "?" follows the last word (it wraps with it): a tap on it, or
     * near it, opens the help sheet out of it; a tap anywhere else is the row's. Screen readers get it as
     * an action of the row.
     */
    protected TextView rowTitle(View row, String title, Help help) {
        if (help == null) return itemTitle(title);
        int size = dp(18), gap = dp(6);
        float slop = dp(Ui.SPACE3);
        android.text.SpannableStringBuilder s = new android.text.SpannableStringBuilder(title).append('\u00A0');
        int at = s.length();
        s.append('?');
        // the title's own touch: a tap on the "?" (or near it) is its click, anything else goes to the row
        TextView t = new TextView(this) {
            private final android.graphics.RectF mark = new android.graphics.RectF();

            private boolean onMark(float x, float y) {
                android.text.Layout l = getLayout();
                if (l == null) return false;
                int line = l.getLineForOffset(at);
                float left = l.getPrimaryHorizontal(at) + getTotalPaddingLeft() + gap;
                mark.set(left, l.getLineTop(line) + getTotalPaddingTop(), left + size, l.getLineBottom(line) + getTotalPaddingTop());
                return x >= mark.left - slop && x <= mark.right + slop && y >= mark.top - slop && y <= mark.bottom + slop;
            }

            @Override
            public boolean onTouchEvent(android.view.MotionEvent e) {
                if (!onMark(e.getX(), e.getY())) return super.onTouchEvent(e);
                if (e.getAction() == android.view.MotionEvent.ACTION_UP) performClick();
                return true;
            }

            @Override
            public boolean performClick() {
                super.performClick();
                int[] on = new int[2];
                getLocationOnScreen(on);
                if (mark.isEmpty()) onMark(0, 0);
                Sheet.help(KawaActivity.this, on[0] + mark.centerX(), on[1] + mark.centerY(), title, help);
                return true;
            }
        };
        t.setTextSize(15);
        t.setTextColor(Ui.ink(night));
        android.graphics.drawable.Drawable q = getDrawable(R.drawable.ic_help);
        if (q == null) {
            t.setText(title);
            return t;
        }
        q = q.mutate();
        q.setTint(Ui.ink(night)); // the title's colour: white in the dark theme, near black in the light one
        android.graphics.drawable.InsetDrawable icon = new android.graphics.drawable.InsetDrawable(q, gap, 0, 0, 0);
        icon.setBounds(0, 0, size + gap, size);
        s.setSpan(new android.text.style.ImageSpan(icon, android.text.style.DynamicDrawableSpan.ALIGN_CENTER), at, at + 1,
                android.text.Spanned.SPAN_EXCLUSIVE_EXCLUSIVE);
        t.setText(s);
        t.setContentDescription(title); // the "?" is the row's action for a screen reader, not a word to read
        String label = Lang.t(R.string.help_explain, title);
        row.setAccessibilityDelegate(new View.AccessibilityDelegate() {
            @Override
            public void onInitializeAccessibilityNodeInfo(View host, android.view.accessibility.AccessibilityNodeInfo info) {
                super.onInitializeAccessibilityNodeInfo(host, info);
                info.addAction(new android.view.accessibility.AccessibilityNodeInfo.AccessibilityAction(R.id.action_explain, label));
            }

            @Override
            public boolean performAccessibilityAction(View host, int action, android.os.Bundle args) {
                if (action != R.id.action_explain) return super.performAccessibilityAction(host, action, args);
                int[] at2 = new int[2];
                t.getLocationOnScreen(at2);
                Sheet.help(KawaActivity.this, at2[0] + t.getWidth() / 2f, at2[1] + t.getHeight() / 2f, title, help);
                return true;
            }
        });
        return t;
    }

    /**
     * Settings that only matter while another one is on: indented under it with a thin line, and folded
     * away while it is off. Add the rows to {@link #rows} with {@link #addRow}, the {@link #box} to the
     * group right after the setting they depend on.
     */
    protected final class Dependents {
        final LinearLayout rows;
        final LinearLayout box;

        Dependents(boolean shown) {
            box = column();
            View d = new View(KawaActivity.this);
            d.setBackgroundColor(Ui.divider(night));
            LinearLayout.LayoutParams dl = matchWrap();
            dl.height = Math.max(1, dp(1));
            box.addView(d, dl);
            LinearLayout indent = row();
            indent.setGravity(Gravity.NO_GRAVITY);
            View line = new View(KawaActivity.this);
            GradientDrawable lb = new GradientDrawable();
            lb.setColor(Ui.brand(night));
            lb.setAlpha(110);
            lb.setCornerRadius(dp(1));
            line.setBackground(lb);
            LinearLayout.LayoutParams ll = new LinearLayout.LayoutParams(dp(2), ViewGroup.LayoutParams.MATCH_PARENT);
            ll.setMargins(dp(Ui.SPACE1), dp(Ui.SPACE3), dp(Ui.SPACE3), dp(Ui.SPACE3));
            indent.addView(line, ll);
            rows = column();
            indent.addView(rows, weight());
            box.addView(indent, matchWrap());
            show(shown);
        }

        void show(boolean on) {
            box.setVisibility(on ? View.VISIBLE : View.GONE);
        }
    }

    /** A group whose rows fold and unfold smoothly (see {@link Dependents}). */
    protected LinearLayout foldingGroup() {
        LinearLayout c = group();
        android.animation.LayoutTransition t = new android.animation.LayoutTransition();
        t.enableTransitionType(android.animation.LayoutTransition.CHANGING);
        t.setDuration(220);
        c.setLayoutTransition(t);
        return c;
    }

    /** A drop-down: the closed view is a quiet value, the open list has full-height rows. */
    protected Spinner spinner(String[] items, int selected) {
        Spinner s = new Spinner(this);
        ArrayAdapter<String> a = new ArrayAdapter<String>(this, android.R.layout.simple_spinner_item, items) {
            @Override
            public View getView(int position, View convertView, ViewGroup parent) {
                TextView t = (TextView) super.getView(position, convertView, parent);
                t.setTextColor(Ui.accentText(night));
                t.setTextSize(15);
                t.setPadding(0, dp(Ui.SPACE3), 0, dp(Ui.SPACE3));
                t.setMinimumHeight(dp(Ui.TOUCH_MIN));
                return t;
            }

            @Override
            public View getDropDownView(int position, View convertView, ViewGroup parent) {
                TextView t = (TextView) super.getDropDownView(position, convertView, parent);
                t.setTextColor(Ui.ink(night));
                t.setTextSize(16);
                t.setPadding(dp(Ui.SPACE4), dp(14), dp(Ui.SPACE4), dp(14));
                // the row's own height: Android's row is a fixed 48 dp, too low for this padding, and it cut
                // off the bottom of g, p and y (more so with a larger font in the phone's settings)
                t.setLayoutParams(new android.widget.AbsListView.LayoutParams(
                        ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));
                t.setMinimumHeight(dp(Ui.TOUCH_MIN));
                return t;
            }
        };
        a.setDropDownViewResource(android.R.layout.simple_spinner_dropdown_item);
        s.setAdapter(a);
        s.setSelection(selected);
        return s;
    }

    /** A card that only says that there is nothing (yet). */
    protected LinearLayout emptyState(String title, String body) {
        LinearLayout c = card();
        c.addView(cardTitle(title));
        c.addView(secondary(body));
        return c;
    }

    // ------------------------------------------------------------------ permissions

    protected List<String> missingPermissions() {
        List<String> need = new ArrayList<>();
        for (String p : new String[]{Manifest.permission.BLUETOOTH_CONNECT,
                Manifest.permission.ACCESS_FINE_LOCATION, Manifest.permission.POST_NOTIFICATIONS}) {
            if (checkSelfPermission(p) != PackageManager.PERMISSION_GRANTED) need.add(p);
        }
        return need;
    }

    protected void requestMissingPermissions() {
        List<String> need = missingPermissions();
        if (!need.isEmpty()) requestPermissions(need.toArray(new String[0]), REQ_PERMS);
    }

    protected void openAppSettings() {
        startActivity(new Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS,
                android.net.Uri.parse("package:" + getPackageName())));
    }

    protected boolean hasBackgroundLocation() {
        return checkSelfPermission(Manifest.permission.ACCESS_BACKGROUND_LOCATION) == PackageManager.PERMISSION_GRANTED;
    }

    /**
     * Autostart begins in the background, where GPS needs location "Allow all the time". Android only
     * offers that on its settings page, so explain first what to pick there. No-op when granted.
     */
    protected void askBackgroundLocation() {
        askBackgroundLocation(null, null);
    }

    /**
     * @param onContinue run before Android's request opens (null: nothing)
     * @param onSkip     run when the user picks "Not now" (null: nothing)
     */
    protected void askBackgroundLocation(Runnable onContinue, Runnable onSkip) {
        if (hasBackgroundLocation()) return;
        new AlertDialog.Builder(this)
                .setTitle(Lang.t(R.string.bg_location_title))
                .setMessage(Lang.t(R.string.bg_location_message))
                .setPositiveButton(Lang.t(R.string.common_continue), (d, w) -> {
                    if (onContinue != null) onContinue.run();
                    if (checkSelfPermission(Manifest.permission.ACCESS_FINE_LOCATION) != PackageManager.PERMISSION_GRANTED) {
                        requestMissingPermissions(); // "all the time" can only follow "while using"
                    } else {
                        requestPermissions(new String[]{Manifest.permission.ACCESS_BACKGROUND_LOCATION}, REQ_BG_LOCATION);
                    }
                })
                .setNegativeButton(Lang.t(R.string.main_not_now), (d, w) -> {
                    if (onSkip != null) onSkip.run();
                })
                .setCancelable(false)
                .show();
    }

    /**
     * Asked before OpenStreetMap's map is loaded: this panel stands in for the map until the rider decides,
     * the answer is kept in {@link Hub#KEY_RIDE_MAP} (and can be changed in the settings), and
     * {@code decided} gets true for the map, false for a plain background. The caller gives the panel its
     * background. Null when the rider already decided (here or with the switch in the settings).
     */
    protected LinearLayout mapConsent(java.util.function.Consumer<Boolean> decided) {
        if (prefs.contains(Hub.KEY_RIDE_MAP)) return null;
        LinearLayout c = column();
        c.setPadding(dp(Ui.CARD_PAD_H), dp(Ui.CARD_PAD_V), dp(Ui.CARD_PAD_H), dp(Ui.CARD_PAD_V));
        c.addView(cardTitle(Lang.t(R.string.map_consent_title)));
        TextView t = text(14, false);
        t.setText(Lang.t(R.string.map_consent_message, Lang.t(R.string.settings_section_recording),
                Lang.t(R.string.settings_ride_map)));
        t.setPadding(0, dp(Ui.SPACE1), 0, dp(Ui.SPACE3));
        c.addView(t);
        LinearLayout buttons = row();
        View.OnClickListener answer = v -> {
            boolean yes = v.getTag() == Boolean.TRUE;
            prefs.edit().putBoolean(Hub.KEY_RIDE_MAP, yes).apply();
            c.setVisibility(View.GONE);
            decided.accept(yes);
        };
        Button no = secondaryButton(Lang.t(R.string.map_consent_decline), answer);
        no.setTag(Boolean.FALSE);
        Button yes = primaryButton(Lang.t(R.string.map_consent_accept), answer);
        yes.setTag(Boolean.TRUE);
        LinearLayout.LayoutParams gap = weight();
        gap.rightMargin = dp(Ui.SPACE2);
        buttons.addView(no, gap);
        buttons.addView(yes, weight());
        c.addView(buttons);
        return c;
    }

    // ------------------------------------------------------------------ layout params

    protected int dp(int v) {
        return Ui.dp(this, v);
    }

    protected LinearLayout.LayoutParams weight() {
        return new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f);
    }

    /** Drop-downs next to a setting's text: fixed width, so the text keeps its room. */
    protected LinearLayout.LayoutParams controlWidth() {
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(dp(150), ViewGroup.LayoutParams.WRAP_CONTENT);
        lp.setMargins(dp(Ui.SPACE2), 0, 0, 0);
        return lp;
    }

    protected LinearLayout.LayoutParams matchWrap() {
        return new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
    }

    /** KawaNav's store page: the Play Store opens it, or the browser on a phone without it. */
    void openPlayPage() {
        try {
            startActivity(new Intent(Intent.ACTION_VIEW,
                    android.net.Uri.parse("https://play.google.com/store/apps/details?id=" + getPackageName())));
        } catch (android.content.ActivityNotFoundException e) {
            Logger.log("No app for the Play Store page: " + e);
        }
    }

    // ------------------------------------------------------------------ files

    /** Files bigger than this are not read (a GPX of a very long ride is a few MB). */
    protected static final int MAX_IMPORT_BYTES = 64 * 1024 * 1024;

    /** The answer of Android's "save as" screen: where {@link #pendingExport} goes. */
    private static final int SAVE_FILE = 49;
    /** The file waiting for the rider to choose where it goes. */
    private byte[] pendingExport;

    /**
     * Exports a file where the rider chooses: into a folder they pick (Android's "save as" screen: the phone,
     * a memory card, a cloud drive), or to another app (share). The folder picked last opens next time.
     */
    protected void export(String name, String mime, byte[] bytes) {
        new AlertDialog.Builder(this)
                .setTitle(name)
                .setItems(new String[]{Lang.t(R.string.export_save_to), Lang.t(R.string.export_share)}, (d, which) -> {
                    if (which == 0) {
                        saveAs(name, mime, bytes);
                    } else if (saveAndShare(name, mime, bytes) == null) {
                        android.widget.Toast.makeText(this, Lang.t(R.string.ride_export_failed), android.widget.Toast.LENGTH_LONG).show();
                    }
                })
                .setNegativeButton(Lang.t(R.string.common_cancel), null)
                .show();
    }

    private void saveAs(String name, String mime, byte[] bytes) {
        Intent i = new Intent(Intent.ACTION_CREATE_DOCUMENT).addCategory(Intent.CATEGORY_OPENABLE)
                .setType(mime).putExtra(Intent.EXTRA_TITLE, name);
        String last = Hub.prefs(this).getString(Hub.KEY_EXPORT_FOLDER, null);
        if (last != null) i.putExtra(android.provider.DocumentsContract.EXTRA_INITIAL_URI, android.net.Uri.parse(last));
        pendingExport = bytes;
        try {
            startActivityForResult(i, SAVE_FILE);
        } catch (android.content.ActivityNotFoundException e) {
            // no "save as" screen on this phone: Download/KawaNav and the share menu, as before
            Logger.log("No save-as screen: " + e);
            pendingExport = null;
            if (saveAndShare(name, mime, bytes) == null) {
                android.widget.Toast.makeText(this, Lang.t(R.string.ride_export_failed), android.widget.Toast.LENGTH_LONG).show();
            }
        }
    }

    @Override
    protected void onActivityResult(int request, int result, Intent data) {
        super.onActivityResult(request, result, data);
        if (request != SAVE_FILE) return;
        byte[] bytes = pendingExport;
        pendingExport = null;
        if (result != RESULT_OK || data == null || data.getData() == null || bytes == null) return;
        android.net.Uri uri = data.getData();
        new Thread(() -> {
            String name = pickedName(uri);
            boolean ok;
            // "wt": an existing file the rider chose to replace is written anew, not over its start
            try (java.io.OutputStream out = getContentResolver().openOutputStream(uri, "wt")) {
                if (out == null) throw new java.io.IOException("no stream");
                out.write(bytes);
                ok = true;
                Logger.log("Exported " + name + " (" + bytes.length + " bytes) to a chosen folder");
            } catch (java.io.IOException | RuntimeException e) {
                Logger.log("Export to a chosen folder failed: " + e);
                ok = false;
            }
            boolean saved = ok;
            runOnUiThread(() -> {
                if (saved) Hub.prefs(this).edit().putString(Hub.KEY_EXPORT_FOLDER, uri.toString()).apply();
                android.widget.Toast.makeText(this, saved ? Lang.t(R.string.export_saved, name)
                        : Lang.t(R.string.ride_export_failed), android.widget.Toast.LENGTH_LONG).show();
            });
        }, "export").start();
    }

    /** The bike's parked place as a geo: link, with "My motorcycle" as its name; null when none is known. */
    static android.net.Uri parkedPlace() {
        BikeData.Place p = Hub.bike.parked;
        if (p == null) return null;
        String at = String.format(java.util.Locale.ROOT, "%.6f,%.6f", p.lat, p.lon);
        return android.net.Uri.parse("geo:" + at + "?q=" + at
                + "(" + android.net.Uri.encode(Lang.t(R.string.bike_parked_pin)) + ")");
    }

    /** The apps that can show a place, by name. */
    protected List<android.content.pm.ResolveInfo> mapsApps() {
        android.content.pm.PackageManager pm = getPackageManager();
        List<android.content.pm.ResolveInfo> apps = new ArrayList<>(pm.queryIntentActivities(
                new Intent(Intent.ACTION_VIEW, android.net.Uri.parse("geo:0,0?q=0,0")), 0));
        apps.removeIf(r -> getPackageName().equals(r.activityInfo.packageName));
        apps.sort((x, y) -> String.valueOf(x.loadLabel(pm)).compareToIgnoreCase(String.valueOf(y.loadLabel(pm))));
        return apps;
    }

    static String component(android.content.pm.ResolveInfo r) {
        return new android.content.ComponentName(r.activityInfo.packageName, r.activityInfo.name).flattenToString();
    }

    /**
     * Where the bike was parked, in a maps app: the one chosen to always open it, the only one there is, or
     * the one the rider picks in a card (which can make it the one to always use). A toast when no place
     * is known yet.
     */
    protected void walkToBike() {
        android.net.Uri geo = parkedPlace();
        if (geo == null) {
            android.widget.Toast.makeText(this, Lang.t(R.string.main_no_parked), android.widget.Toast.LENGTH_LONG).show();
            return;
        }
        List<android.content.pm.ResolveInfo> apps = mapsApps();
        String always = prefs.getString(Hub.KEY_MAPS_APP, null);
        for (android.content.pm.ResolveInfo r : apps) {
            if (component(r).equals(always)) {
                openIn(r, geo);
                return;
            }
        }
        if (always != null) prefs.edit().remove(Hub.KEY_MAPS_APP).apply(); // that app is gone
        if (apps.isEmpty()) {
            android.widget.Toast.makeText(this, Lang.t(R.string.main_no_maps_app), android.widget.Toast.LENGTH_SHORT).show();
        } else if (apps.size() == 1) {
            openIn(apps.get(0), geo);
        } else {
            Sheet.apps(this, Lang.t(R.string.bike_parked_open_with), apps, (r, keep) -> {
                if (keep) prefs.edit().putString(Hub.KEY_MAPS_APP, component(r)).apply();
                openIn(r, geo);
            });
        }
    }

    private void openIn(android.content.pm.ResolveInfo r, android.net.Uri geo) {
        try {
            startActivity(new Intent(Intent.ACTION_VIEW, geo)
                    .setComponent(new android.content.ComponentName(r.activityInfo.packageName, r.activityInfo.name)));
        } catch (RuntimeException e) {
            Logger.log("Maps app failed: " + e);
            android.widget.Toast.makeText(this, Lang.t(R.string.main_no_maps_app), android.widget.Toast.LENGTH_SHORT).show();
        }
    }

    /**
     * Writes the file into Download/KawaNav and offers to share it. Returns its name as saved, or null
     * when it could not be written.
     */
    protected String saveAndShare(String name, String mime, byte[] bytes) {
        android.content.ContentValues v = new android.content.ContentValues();
        v.put(android.provider.MediaStore.Downloads.DISPLAY_NAME, name);
        v.put(android.provider.MediaStore.Downloads.MIME_TYPE, mime);
        v.put(android.provider.MediaStore.Downloads.RELATIVE_PATH, "Download/KawaNav");
        android.net.Uri uri = getContentResolver().insert(android.provider.MediaStore.Downloads.EXTERNAL_CONTENT_URI, v);
        if (uri == null) return null;
        try (java.io.OutputStream out = getContentResolver().openOutputStream(uri)) {
            if (out == null) throw new java.io.IOException("no stream");
            out.write(bytes);
        } catch (java.io.IOException e) {
            Logger.log("Export failed: " + e);
            getContentResolver().delete(uri, null, null);
            return null;
        }
        Logger.log("Exported " + name + " (" + bytes.length + " bytes)");
        Intent share = new Intent(Intent.ACTION_SEND).setType(mime)
                .putExtra(Intent.EXTRA_STREAM, uri).addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION);
        try {
            startActivity(Intent.createChooser(share, Lang.t(R.string.planner_share, name)));
        } catch (android.content.ActivityNotFoundException e) {
            android.widget.Toast.makeText(this, Lang.t(R.string.planner_gpx_saved, name), android.widget.Toast.LENGTH_LONG).show();
        }
        return name;
    }

    /** Asks the rider for a file (any type: phones do not agree on one for GPX); the answer comes to onActivityResult. */
    protected void pickFile(int request) {
        Intent pick = new Intent(Intent.ACTION_OPEN_DOCUMENT).addCategory(Intent.CATEGORY_OPENABLE).setType("*/*");
        try {
            startActivityForResult(pick, request);
        } catch (android.content.ActivityNotFoundException e) {
            Logger.log("No file picker: " + e);
        }
    }

    /** The picked file's text (UTF-8). Blocks: not on the main thread. */
    protected String readPicked(android.net.Uri uri) throws java.io.IOException {
        try (java.io.InputStream in = getContentResolver().openInputStream(uri)) {
            if (in == null) throw new java.io.IOException("no stream");
            java.io.ByteArrayOutputStream out = new java.io.ByteArrayOutputStream();
            byte[] buf = new byte[65536];
            for (int n; (n = in.read(buf)) > 0; ) {
                out.write(buf, 0, n);
                if (out.size() > MAX_IMPORT_BYTES) throw new java.io.IOException("file too big");
            }
            byte[] b = out.toByteArray();
            // a gzipped file (a ride's own file as kept on the phone) is read as its content
            if (b.length > 2 && (b[0] & 0xFF) == 0x1F && (b[1] & 0xFF) == 0x8B) {
                try (java.io.InputStream z = new java.util.zip.GZIPInputStream(new java.io.ByteArrayInputStream(b))) {
                    java.io.ByteArrayOutputStream un = new java.io.ByteArrayOutputStream();
                    for (int n; (n = z.read(buf)) > 0; ) {
                        un.write(buf, 0, n);
                        if (un.size() > MAX_IMPORT_BYTES) throw new java.io.IOException("file too big");
                    }
                    b = un.toByteArray();
                }
            }
            return new String(b, java.nio.charset.StandardCharsets.UTF_8);
        }
    }

    /** The picked file's name as the rider sees it, or "". */
    protected String pickedName(android.net.Uri uri) {
        try (android.database.Cursor c = getContentResolver().query(uri,
                new String[]{android.provider.OpenableColumns.DISPLAY_NAME}, null, null, null)) {
            if (c != null && c.moveToFirst()) {
                String n = c.getString(0);
                return n == null ? "" : n;
            }
        } catch (RuntimeException e) {
            Logger.log("No name for the picked file: " + e);
        }
        return "";
    }
}

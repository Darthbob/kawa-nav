package io.github.darthbob.kawanav;

import android.animation.Animator;
import android.animation.AnimatorListenerAdapter;
import android.app.Dialog;
import android.graphics.drawable.ColorDrawable;
import android.graphics.drawable.GradientDrawable;
import android.graphics.drawable.RippleDrawable;
import android.content.res.ColorStateList;
import android.view.Gravity;
import android.view.KeyEvent;
import android.view.View;
import android.view.ViewGroup;
import android.view.Window;
import android.view.WindowManager;
import android.view.animation.DecelerateInterpolator;
import android.view.animation.OvershootInterpolator;
import android.view.animation.PathInterpolator;
import android.widget.Button;
import android.widget.FrameLayout;
import android.widget.ImageView;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.TextView;
import android.window.OnBackInvokedDispatcher;

import java.util.ArrayList;
import java.util.List;
import java.util.function.IntConsumer;

/**
 * A card over the dimmed screen, for the settings: the help of a setting ({@link #help}: its picture on a
 * dark panel, its name and its explanation) and the choices of a setting ({@link #choose}). The card grows
 * out of the point that was tapped (the "?", the chosen value), then its content comes in piece by piece;
 * closing (a choice, the button, a tap beside the card, Back) shrinks it back there. With the phone's
 * animations off it simply appears and goes.
 */
final class Sheet {

    /** The panel behind the help pictures, the colour they are drawn on (in both themes). */
    static final int PANEL = 0xFF0E100E;
    private static final long OPEN_MS = 420, CLOSE_MS = 200;
    /** The card's widest: on a tablet or in landscape it stays a card, not a banner. */
    private static final int MAX_WIDTH_DP = 440;

    private final KawaActivity a;
    private final float originX, originY;
    private final Dialog dialog;
    private final FrameLayout room;
    private final View scrim;
    private final LinearLayout card;
    /** What comes in one after the other once the card is there. */
    private final List<View> parts = new ArrayList<>();
    private boolean closing;

    /** The help of a setting, out of the point (on the screen) that was tapped. */
    static void help(KawaActivity a, float x, float y, String title, KawaActivity.Help help) {
        Sheet s = new Sheet(a, x, y);
        if (help.picture() != 0) s.picture(help.picture());
        LinearLayout words = s.words(title);
        TextView body = a.text(15, false);
        body.setText(help.text());
        body.setTextColor(Ui.inkSecondary(a.night));
        body.setLineSpacing(0, 1.2f);
        body.setPadding(0, a.dp(Ui.SPACE2), 0, 0);
        words.addView(body);
        s.parts.add(body);
        Button ok = a.primaryButton(Lang.t(R.string.common_ok), v -> s.close());
        LinearLayout.LayoutParams lp = a.matchWrap();
        lp.topMargin = a.dp(Ui.SPACE2);
        s.card.addView(ok, lp);
        s.parts.add(ok);
        s.open();
    }

    /** The choices of a setting, out of {@code from} (the chosen value); {@code pick} gets the one tapped. */
    static void choose(KawaActivity a, View from, String title, String[] items, int selected, IntConsumer pick) {
        int[] at = new int[2];
        from.getLocationOnScreen(at);
        Sheet s = new Sheet(a, at[0] + from.getWidth() / 2f, at[1] + from.getHeight() / 2f);
        LinearLayout words = s.words(title);
        boolean night = a.night;
        LinearLayout list = a.column();
        list.setPadding(0, a.dp(Ui.SPACE2), 0, 0);
        List<View> marks = new ArrayList<>();
        for (int i = 0; i < items.length; i++) {
            int pos = i;
            LinearLayout r = a.row();
            r.setMinimumHeight(a.dp(52));
            r.setPadding(a.dp(Ui.SPACE2), a.dp(Ui.SPACE2), a.dp(Ui.SPACE2), a.dp(Ui.SPACE2));
            View mark = new View(a);
            mark.setBackground(radio(a, i == selected));
            marks.add(mark);
            LinearLayout.LayoutParams ml = new LinearLayout.LayoutParams(a.dp(20), a.dp(20));
            ml.rightMargin = a.dp(Ui.SPACE4);
            r.addView(mark, ml);
            TextView t = a.text(16, i == selected);
            t.setText(items[i]);
            if (i == selected) t.setTextColor(Ui.accentText(night));
            r.addView(t, a.weight());
            GradientDrawable shape = new GradientDrawable();
            shape.setColor(0xFFFFFFFF);
            shape.setCornerRadius(a.dp(Ui.RADIUS_TILE));
            r.setBackground(new RippleDrawable(ColorStateList.valueOf(Ui.rippleOnPlain(night)), null, shape));
            r.setOnClickListener(v -> {
                if (s.closing) return;
                for (int k = 0; k < marks.size(); k++) marks.get(k).setBackground(radio(a, k == pos));
                pick.accept(pos);
                v.postDelayed(s::close, 120); // the new mark is seen before the card goes
            });
            list.addView(r, a.matchWrap());
        }
        words.addView(list);
        s.parts.add(list);
        s.open();
    }

    /**
     * The apps that can open something, with their icons, and a switch to always use the one tapped:
     * {@code pick} gets the app and whether it is to be kept. Grows out of the middle of the screen.
     */
    static void apps(KawaActivity a, String title, List<android.content.pm.ResolveInfo> apps,
                     java.util.function.BiConsumer<android.content.pm.ResolveInfo, Boolean> pick) {
        android.util.DisplayMetrics m = a.getResources().getDisplayMetrics();
        Sheet s = new Sheet(a, m.widthPixels / 2f, m.heightPixels / 2f);
        LinearLayout words = s.words(title);
        boolean night = a.night;
        android.content.pm.PackageManager pm = a.getPackageManager();
        LinearLayout list = a.column();
        list.setPadding(0, a.dp(Ui.SPACE2), 0, 0);
        android.widget.Switch keep = a.accentSwitch(false);
        for (android.content.pm.ResolveInfo r : apps) {
            LinearLayout row = a.row();
            row.setMinimumHeight(a.dp(56));
            row.setPadding(a.dp(Ui.SPACE2), a.dp(Ui.SPACE2), a.dp(Ui.SPACE2), a.dp(Ui.SPACE2));
            ImageView icon = new ImageView(a);
            icon.setImageDrawable(r.loadIcon(pm));
            icon.setImportantForAccessibility(View.IMPORTANT_FOR_ACCESSIBILITY_NO);
            LinearLayout.LayoutParams il = new LinearLayout.LayoutParams(a.dp(36), a.dp(36));
            il.rightMargin = a.dp(Ui.SPACE4);
            row.addView(icon, il);
            TextView t = a.text(16, false);
            t.setText(r.loadLabel(pm));
            row.addView(t, a.weight());
            GradientDrawable shape = new GradientDrawable();
            shape.setColor(0xFFFFFFFF);
            shape.setCornerRadius(a.dp(Ui.RADIUS_TILE));
            row.setBackground(new RippleDrawable(ColorStateList.valueOf(Ui.rippleOnPlain(night)), null, shape));
            row.setOnClickListener(v -> {
                if (s.closing) return;
                s.close();
                pick.accept(r, keep.isChecked());
            });
            list.addView(row, a.matchWrap());
        }
        words.addView(list);
        s.parts.add(list);
        // under the list: make the one tapped the app that always opens it (changed again in the settings)
        LinearLayout always = a.row();
        always.setGravity(Gravity.CENTER_VERTICAL);
        always.setPadding(a.dp(Ui.SPACE2), a.dp(Ui.SPACE2), 0, 0);
        TextView label = a.text(15, false);
        label.setText(Lang.t(R.string.maps_app_always));
        always.addView(label, a.weight());
        always.addView(keep);
        always.setOnClickListener(v -> keep.toggle());
        s.card.addView(always, a.matchWrap());
        s.parts.add(always);
        s.open();
    }

    /** The round mark in front of a choice: a ring, with an accent dot in it when it is the chosen one. */
    private static android.graphics.drawable.Drawable radio(KawaActivity a, boolean on) {
        GradientDrawable ring = new GradientDrawable();
        ring.setShape(GradientDrawable.OVAL);
        ring.setColor(0);
        ring.setStroke(a.dp(2), on ? Ui.accentText(a.night) : Ui.outline(a.night));
        if (!on) return ring;
        GradientDrawable dot = new GradientDrawable();
        dot.setShape(GradientDrawable.OVAL);
        dot.setColor(Ui.accentText(a.night));
        android.graphics.drawable.LayerDrawable both = new android.graphics.drawable.LayerDrawable(
                new android.graphics.drawable.Drawable[]{ring, dot});
        int in = a.dp(5);
        both.setLayerInset(1, in, in, in, in);
        return both;
    }

    private Sheet(KawaActivity a, float x, float y) {
        this.a = a;
        originX = x;
        originY = y;
        dialog = new Dialog(a, android.R.style.Theme_Translucent_NoTitleBar);
        FrameLayout root = new FrameLayout(a);
        scrim = new View(a);
        scrim.setBackgroundColor(0x99000000);
        scrim.setOnClickListener(v -> close());
        scrim.setImportantForAccessibility(View.IMPORTANT_FOR_ACCESSIBILITY_NO);
        root.addView(scrim, new FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT));
        // the room for the card: inside the system bars, with a margin all round
        room = new FrameLayout(a);
        root.addView(room, new FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT));
        room.setOnApplyWindowInsetsListener((v, insets) -> {
            android.graphics.Insets bars = insets.getInsets(android.view.WindowInsets.Type.systemBars()
                    | android.view.WindowInsets.Type.displayCutout());
            int m = a.dp(Ui.SPACE4);
            v.setPadding(bars.left + m, bars.top + m, bars.right + m, bars.bottom + m);
            return android.view.WindowInsets.CONSUMED;
        });
        card = a.column();
        GradientDrawable bg = new GradientDrawable();
        bg.setColor(Ui.surface(a.night));
        bg.setCornerRadius(a.dp(20));
        card.setBackground(bg);
        card.setElevation(a.dp(24));
        card.setClickable(true); // a tap on the card does not reach the scrim
        int pad = a.dp(Ui.SPACE3);
        card.setPadding(pad, pad, pad, pad);
        int widest = a.getResources().getConfiguration().screenWidthDp - 2 * Ui.SPACE4 > MAX_WIDTH_DP
                ? a.dp(MAX_WIDTH_DP) : ViewGroup.LayoutParams.MATCH_PARENT;
        room.addView(card, new FrameLayout.LayoutParams(widest, ViewGroup.LayoutParams.WRAP_CONTENT, Gravity.CENTER));
        dialog.setContentView(root);
    }

    /** The help picture, on its dark panel at the top of the card. */
    private void picture(int drawable) {
        FrameLayout well = new FrameLayout(a);
        GradientDrawable wb = new GradientDrawable();
        wb.setColor(PANEL);
        wb.setCornerRadius(a.dp(14));
        well.setBackground(wb);
        well.setClipToOutline(true);
        ImageView img = new ImageView(a);
        img.setImageResource(drawable);
        img.setAdjustViewBounds(true);
        img.setScaleType(ImageView.ScaleType.FIT_CENTER);
        img.setImportantForAccessibility(View.IMPORTANT_FOR_ACCESSIBILITY_NO);
        well.addView(img, new FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));
        card.addView(well, a.matchWrap());
        parts.add(img);
    }

    /**
     * The scrolling part of the card, with the title on top: it takes what is left, so a long text or list
     * scrolls while the picture and the button stay.
     */
    private LinearLayout words(String title) {
        LinearLayout words = a.column();
        words.setPadding(a.dp(Ui.SPACE2), a.dp(Ui.SPACE4), a.dp(Ui.SPACE2), a.dp(Ui.SPACE2));
        TextView t = a.text(20, false);
        t.setTypeface(Ui.titles());
        t.setText(title);
        t.setAccessibilityHeading(true);
        words.addView(t);
        parts.add(t);
        ScrollView scroll = new ScrollView(a);
        scroll.setFadingEdgeLength(a.dp(Ui.SPACE5));
        scroll.setVerticalFadingEdgeEnabled(true);
        scroll.addView(words);
        card.addView(scroll, new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f));
        return words;
    }

    private void open() {
        dialog.setCancelable(false); // Back closes it with the animation, see below
        Window w = dialog.getWindow();
        if (w != null) {
            w.setLayout(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT);
            w.setBackgroundDrawable(new ColorDrawable(0));
            w.clearFlags(WindowManager.LayoutParams.FLAG_DIM_BEHIND);
            w.setWindowAnimations(0); // the sheet animates itself
            w.setDecorFitsSystemWindows(false);
        }
        dialog.getOnBackInvokedDispatcher().registerOnBackInvokedCallback(OnBackInvokedDispatcher.PRIORITY_DEFAULT, this::close);
        dialog.setOnKeyListener((d, code, e) -> {
            if (code != KeyEvent.KEYCODE_BACK) return false;
            if (e.getAction() == KeyEvent.ACTION_UP) close();
            return true;
        });
        // hidden until it is laid out: the card grows out of the tapped point, wherever that is
        scrim.setAlpha(0f);
        card.setAlpha(0f);
        for (View p : parts) p.setAlpha(0f);
        card.getViewTreeObserver().addOnPreDrawListener(new android.view.ViewTreeObserver.OnPreDrawListener() {
            @Override
            public boolean onPreDraw() {
                card.getViewTreeObserver().removeOnPreDrawListener(this);
                animateIn();
                return true;
            }
        });
        dialog.show();
    }

    private void animateIn() {
        int[] cardAt = new int[2];
        card.getLocationOnScreen(cardAt);
        card.setPivotX(originX - cardAt[0]);
        card.setPivotY(originY - cardAt[1]);
        scrim.animate().alpha(1f).setDuration(240).setInterpolator(new DecelerateInterpolator()).start();
        card.setScaleX(0.2f);
        card.setScaleY(0.2f);
        card.animate().alpha(1f).scaleX(1f).scaleY(1f).setDuration(OPEN_MS)
                .setInterpolator(new OvershootInterpolator(0.8f)).start();
        // then the content, one after the other, rising into place
        PathInterpolator settle = new PathInterpolator(0.2f, 0f, 0f, 1f);
        float rise = a.dp(Ui.SPACE3);
        long delay = 140;
        for (View p : parts) {
            boolean picture = p instanceof ImageView;
            p.setTranslationY(rise);
            if (picture) {
                p.setScaleX(0.92f);
                p.setScaleY(0.92f);
            }
            p.animate().alpha(1f).translationY(0f).scaleX(1f).scaleY(1f).setStartDelay(delay)
                    .setDuration(picture ? 460 : 320).setInterpolator(settle).start();
            delay += picture ? 90 : 60;
        }
    }

    private void close() {
        if (closing) return;
        closing = true; // the pivot stays where opening set it: back into the tapped point
        scrim.animate().cancel();
        card.animate().cancel();
        scrim.animate().alpha(0f).setStartDelay(0).setDuration(CLOSE_MS).setInterpolator(new DecelerateInterpolator()).start();
        card.animate().alpha(0f).scaleX(0.3f).scaleY(0.3f).setStartDelay(0).setDuration(CLOSE_MS)
                .setInterpolator(new PathInterpolator(0.4f, 0f, 1f, 1f))
                .setListener(new AnimatorListenerAdapter() {
                    @Override
                    public void onAnimationEnd(Animator animation) {
                        if (dialog.isShowing() && !a.isFinishing() && !a.isDestroyed()) dialog.dismiss();
                    }
                }).start();
    }
}

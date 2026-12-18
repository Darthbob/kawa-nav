package io.github.darthbob.kawanav;

import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.view.View;
import android.widget.ImageView;
import android.widget.LinearLayout;
import android.widget.TextView;

import java.util.Calendar;
import java.util.List;
import java.util.Locale;

/**
 * The Rides tab, the riding log: the distance of this week, month and year on top, then the rides, grouped
 * by day (each day framed, with its date and totals, and a button to look at all its rides as one) or one
 * card per ride, as the filter in the header sets it. Tapping a ride opens it. A ride from a file
 * (KawaNav's own or a GPX track) comes in with the button in the header ({@link RideImport}).
 */
public class RidesActivity extends KawaActivity {

    /** The file picker's answer: a ride to import. */
    private static final int PICK_RIDE = 42;
    /** When the ride being recorded was last read again for the list. */
    private long lastLiveRefresh;
    private final Handler handler = new Handler(Looper.getMainLooper());
    private RideStore store;
    private TextView totals;
    private LinearLayout totalsTiles;
    private LinearLayout list;
    private LinearLayout empty;
    private boolean loading;
    private int lastRideState = -1;

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        requestWindowFeature(android.view.Window.FEATURE_NO_TITLE);
        Logger.init(this);
        prefs = Hub.prefs(this);
        store = new RideStore(this);
        night = isNight();

        LinearLayout root = column();
        root.setPadding(dp(Ui.SPACE4), 0, dp(Ui.SPACE4), dp(Ui.SPACE6));
        root.addView(headerBar(Lang.t(R.string.rides_title), null,
                headerAction(R.drawable.ic_upload, Lang.t(R.string.rides_import), v -> pickFile(PICK_RIDE)),
                headerAction(R.drawable.ic_filter, Lang.t(R.string.rides_filter), v -> chooseFilter())));
        totals = secondary("");
        totals.setGravity(android.view.Gravity.CENTER);
        totals.setPadding(0, 0, 0, dp(Ui.SPACE2));
        root.addView(totals);
        totalsTiles = column();
        root.addView(totalsTiles);
        empty = column();
        root.addView(empty);
        list = column();
        root.addView(list);
        TextView note = note(Lang.t(R.string.rides_note));
        note.setPadding(dp(Ui.SPACE1), dp(Ui.SPACE5), dp(Ui.SPACE1), dp(Ui.SPACE2));
        root.addView(note);
        setContentView(tabPage(TAB_RIDES, root));
        refresh();
    }

    @Override
    protected void onResume() {
        super.onResume();
        refresh(); // a ride may have been exported, renamed or deleted in the ride screen
        handler.post(tick);
    }

    @Override
    protected void onPause() {
        handler.removeCallbacks(tick);
        super.onPause();
    }

    /**
     * A ride from a file: KawaNav's own ride file or a GPX track with times. Read, summed up and kept in
     * the background; the list shows it once it is there.
     */
    @Override
    protected void onActivityResult(int request, int result, android.content.Intent data) {
        super.onActivityResult(request, result, data);
        if (request != PICK_RIDE || result != RESULT_OK || data == null || data.getData() == null) return;
        android.net.Uri uri = data.getData();
        android.widget.Toast.makeText(this, Lang.t(R.string.planner_importing), android.widget.Toast.LENGTH_SHORT).show();
        new Thread(() -> {
            String fileName = pickedName(uri);
            String message;
            try {
                List<RideTsv.Sample> samples = new java.util.ArrayList<>();
                Ride r = RideImport.read(readPicked(uri), fileName, samples);
                if (r == null) message = Lang.t(R.string.rides_import_none);
                else if (!store.add(r, samples)) message = Lang.t(R.string.rides_import_twice);
                else message = Lang.t(R.string.rides_imported, r.name.isEmpty() ? Ride.defaultName(r.start) : r.name);
                Logger.log("Rides: import of " + fileName + ": " + (r == null ? "no ride" : samples.size() + " samples"));
            } catch (RideImport.NoTimesException e) {
                message = Lang.t(R.string.rides_import_no_times);
            } catch (java.io.IOException | RuntimeException e) {
                Logger.log("Rides: import of " + fileName + " failed: " + e);
                message = Lang.t(R.string.common_file_unreadable, String.valueOf(e.getMessage()));
            }
            String m = message;
            runOnUiThread(() -> {
                if (isFinishing()) return;
                new android.app.AlertDialog.Builder(this)
                        .setTitle(Lang.t(R.string.rides_import))
                        .setMessage(m)
                        .setPositiveButton(Lang.t(R.string.common_ok), null)
                        .show();
                refresh();
            });
        }, "ride-import").start();
    }

    /** Keeps the record button current, and lists a ride as soon as its recording ends. */
    private final Runnable tick = new Runnable() {
        @Override
        public void run() {
            updateTabBar();
            int state = Hub.rideState;
            if (lastRideState != -1 && state != lastRideState) refresh();
            lastRideState = state;
            // the ride being recorded grows: its card is read again (its summary is saved every 10 s)
            long now = System.currentTimeMillis();
            if (Hub.rideId != null && now - lastLiveRefresh >= 10_000) {
                lastLiveRefresh = now;
                refresh();
            }
            handler.postDelayed(this, 1000);
        }
    };

    private void refresh() {
        if (loading) return;
        loading = true;
        new Thread(() -> {
            List<Ride> rides = store.list();
            // rides saved before 0.9 get their numbers added here, a few per visit, so the records above
            // fill in without opening every ride
            store.summariseOutdated(rides, 5);
            runOnUiThread(() -> show(rides));
        }, "rides-list").start();
    }

    private void show(List<Ride> rides) {
        loading = false;
        if (isFinishing()) return;
        list.removeAllViews();
        long now = System.currentTimeMillis();
        double week = 0, month = 0, year = 0, all = 0;
        long weekMs = 0, monthMs = 0;
        Calendar c = Calendar.getInstance();
        c.set(Calendar.HOUR_OF_DAY, 0);
        c.set(Calendar.MINUTE, 0);
        c.set(Calendar.SECOND, 0);
        c.set(Calendar.MILLISECOND, 0);
        long today = c.getTimeInMillis();
        c.add(Calendar.DAY_OF_MONTH, -6);
        long weekFrom = c.getTimeInMillis();
        c.add(Calendar.DAY_OF_MONTH, 6 - c.get(Calendar.DAY_OF_MONTH) + 1);
        long monthFrom = c.getTimeInMillis();
        c.add(Calendar.MONTH, -c.get(Calendar.MONTH));
        c.set(Calendar.DAY_OF_MONTH, 1);
        long yearFrom = c.getTimeInMillis();

        for (Ride r : rides) {
            double km = r.km();
            all += km;
            if (r.start >= yearFrom) year += km;
            if (r.start >= monthFrom) {
                month += km;
                monthMs += r.activeMs;
            }
            if (r.start >= weekFrom) {
                week += km;
                weekMs += r.activeMs;
            }
        }
        totalsTiles.removeAllViews();
        if (!rides.isEmpty()) {
            LinearLayout tiles = statGrid(3,
                    statTile(Lang.t(R.string.rides_this_week), String.format(Locale.ROOT, "%.0f km", week)),
                    statTile(Lang.t(R.string.rides_this_month), String.format(Locale.ROOT, "%.0f km", month)),
                    statTile(Lang.t(R.string.rides_this_year), String.format(Locale.ROOT, "%.0f km", year)));
            LinearLayout.LayoutParams lp = matchWrap();
            lp.setMargins(0, dp(Ui.SPACE3), 0, dp(Ui.SPACE2));
            totalsTiles.addView(tiles, lp);
            totalsTiles.addView(records(rides), lp);
        }
        totals.setText(rides.isEmpty() ? ""
                : Lang.plural(R.plurals.rides_totals, rides.size(), rides.size(), minutes(weekMs), all));
        empty.setVisibility(rides.isEmpty() ? View.VISIBLE : View.GONE);
        empty.removeAllViews();
        if (rides.isEmpty()) {
            LinearLayout card = emptyState(Lang.t(R.string.rides_first),
                    Lang.t(R.string.rides_first_sub));
            empty.addView(card);
        }
        if (prefs.getBoolean(Hub.KEY_RIDES_BY_DAY, true)) {
            // a day with one ride is that ride's card as always; only days with more are framed together
            for (List<Ride> day : RideDay.byDay(rides, java.util.TimeZone.getDefault())) {
                list.addView(day.size() > 1 ? day(day, today) : row(day.get(0), today, false));
            }
        } else {
            for (Ride r : rides) list.addView(row(r, today, false));
        }
    }

    /** By day, or every ride on its own: the list's filter. */
    private void chooseFilter() {
        boolean byDay = prefs.getBoolean(Hub.KEY_RIDES_BY_DAY, true);
        new android.app.AlertDialog.Builder(this)
                .setTitle(Lang.t(R.string.rides_filter))
                .setSingleChoiceItems(new String[]{Lang.t(R.string.rides_by_day), Lang.t(R.string.rides_every_ride)},
                        byDay ? 0 : 1, (d, which) -> {
                            prefs.edit().putBoolean(Hub.KEY_RIDES_BY_DAY, which == 0).apply();
                            d.dismiss();
                            refresh();
                        })
                .setNegativeButton(Lang.t(R.string.common_cancel), null)
                .show();
    }

    /**
     * A day with more than one ride: framed by an outline, its date and totals on top beside the merge icon
     * that shows them all as one ({@link RideDay#merge}), then its rides (newest first, each with its time).
     */
    private View day(List<Ride> rides, long today) {
        LinearLayout box = column();
        android.graphics.drawable.GradientDrawable frame = new android.graphics.drawable.GradientDrawable();
        frame.setColor(0);
        frame.setStroke(Math.max(1, dp(1)), Ui.outline(night));
        frame.setCornerRadius(dp(Ui.RADIUS_GROUP));
        box.setBackground(frame);
        box.setPadding(dp(Ui.SPACE2), dp(Ui.SPACE3), dp(Ui.SPACE2), dp(Ui.SPACE2));
        LinearLayout.LayoutParams lp = matchWrap();
        lp.setMargins(0, dp(Ui.CARD_GAP), 0, dp(Ui.CARD_GAP));
        box.setLayoutParams(lp);

        long start = rides.get(0).start;
        long day = RideDay.dayOf(start, java.util.TimeZone.getDefault());
        String date = java.text.DateFormat.getDateInstance(java.text.DateFormat.FULL).format(new java.util.Date(start));
        String title = day == today ? Lang.t(R.string.rides_today) + ", " + date
                : day == RideDay.dayOf(today - 12 * 3_600_000L, java.util.TimeZone.getDefault())
                ? Lang.t(R.string.rides_yesterday) + ", " + date : date;
        LinearLayout headRow = row();
        headRow.setPadding(dp(Ui.SPACE2), 0, 0, dp(Ui.SPACE1));
        LinearLayout head = column();
        headRow.addView(head, weight());
        head.addView(cardTitle(title));
        double km = 0;
        long ms = 0;
        for (Ride r : rides) {
            km += r.km();
            ms += r.activeMs;
        }
        head.addView(secondary(Lang.plural(R.plurals.rides_day_summary, rides.size(), rides.size(),
                String.format(Locale.ROOT, km >= 1 ? "%.1f km" : "%.0f m", km >= 1 ? km : km * 1000), minutes(ms))));
        String[] ids = new String[rides.size()];
        for (int i = 0; i < ids.length; i++) ids[i] = rides.get(i).id;
        View.OnClickListener whole = v -> {
            android.content.Intent i = new android.content.Intent(this, RideActivity.class);
            i.putExtra(RideActivity.EXTRA_DAY, ids);
            startActivity(i);
        };
        ImageView merge = headerAction(R.drawable.ic_merge, Lang.t(R.string.rides_view_day), whole);
        // the icon's ripple is the head's: tapping anywhere on the date shows the icon was meant
        merge.setBackground(null);
        merge.setImportantForAccessibility(View.IMPORTANT_FOR_ACCESSIBILITY_NO);
        merge.setClickable(false);
        headRow.addView(merge, new LinearLayout.LayoutParams(dp(Ui.TOUCH_MIN), dp(Ui.TOUCH_MIN)));
        // the whole head (date, totals, icon) opens the day as one
        android.graphics.drawable.GradientDrawable mask = new android.graphics.drawable.GradientDrawable();
        mask.setColor(0xFFFFFFFF);
        mask.setCornerRadius(dp(Ui.RADIUS_GROUP));
        headRow.setBackground(new android.graphics.drawable.RippleDrawable(
                android.content.res.ColorStateList.valueOf(Ui.rippleOnPlain(night)), null, mask));
        headRow.setOnClickListener(whole);
        headRow.setContentDescription(title + ". " + Lang.t(R.string.rides_view_day));
        box.addView(headRow);
        for (Ride r : rides) box.addView(row(r, today, true));
        return box;
    }

    /** When a ride ran, "09:12 – 10:40"; one being recorded has no end yet. */
    private static String times(Ride r) {
        java.text.DateFormat f = java.text.DateFormat.getTimeInstance(java.text.DateFormat.SHORT);
        String from = f.format(new java.util.Date(r.start));
        if (r.id.equals(Hub.rideId) || r.end <= r.start) return from + " –";
        return from + " – " + f.format(new java.util.Date(r.end));
    }

    /** The best of what has been recorded, and the distance per year. */
    private View records(List<Ride> rides) {
        RideStats stats = RideStats.of(rides);
        LinearLayout c = card();
        c.addView(iconTitle(R.drawable.ic_speed, cardTitle(Lang.t(R.string.rides_records))));
        if (stats.fastest.known()) {
            c.addView(secondary(Lang.t(R.string.rides_fastest, stats.fastest.value, when(stats.fastest.ride))));
        }
        if (stats.maxLeanLeft.known() || stats.maxLeanRight.known()) {
            double l = stats.maxLeanLeft.value, r = stats.maxLeanRight.value;
            c.addView(secondary(Lang.t(R.string.rides_most_lean, l, r,
                    when(l >= r ? stats.maxLeanLeft.ride : stats.maxLeanRight.ride))));
        }
        if (stats.longest.known()) {
            c.addView(secondary(Lang.t(R.string.rides_longest, stats.longest.value, when(stats.longest.ride))));
        }
        // what only the rides opened since 0.9 know about themselves
        if (stats.hottest.known()) {
            c.addView(secondary(Lang.t(R.string.rides_hottest, stats.hottest.value, when(stats.hottest.ride))));
        }
        if (stats.hardestBraking.known()) {
            c.addView(secondary(Lang.t(R.string.rides_hardest_braking, stats.hardestBraking.value, when(stats.hardestBraking.ride))));
        }
        if (stats.mostSuspension.known()) {
            c.addView(secondary(Lang.t(R.string.rides_most_suspension, stats.mostSuspension.value, when(stats.mostSuspension.ride))));
        }
        // the same wording the totals use: "48 min", not "0 h", when the log is young
        StringBuilder total = new StringBuilder(Lang.t(R.string.rides_altogether,
                stats.totalKm, minutes((long) (stats.totalHours * 3_600_000))));
        if (stats.fuelL > 0 && stats.fuelKm > 0) {
            total.append(String.format(Locale.ROOT, stats.fuelEstimated ? " · ≈ %,.1f L · %.1f L/100 km"
                    : " · %,.1f L · %.1f L/100 km", stats.fuelL, stats.fuelL / stats.fuelKm * 100));
        }
        c.addView(secondary(total.toString()));
        // how much the electronics worked over the whole log
        StringBuilder work = new StringBuilder();
        if (stats.tcsSeconds > 0) work.append(Lang.t(R.string.rides_in_tcs, minutes((long) (stats.tcsSeconds * 1000))));
        if (stats.absSeconds > 0) {
            if (work.length() > 0) work.append(" · ");
            work.append(Lang.t(R.string.rides_in_abs, minutes((long) (stats.absSeconds * 1000))));
        }
        if (stats.wheelieSeconds > 0) {
            if (work.length() > 0) work.append(" · ");
            work.append(Lang.t(R.string.rides_wheel_up, minutes((long) (stats.wheelieSeconds * 1000))));
        }
        if (work.length() > 0) c.addView(secondary(work.toString()));
        List<RideStats.Year> years = RideStats.byYear(rides);
        if (years.size() > 1) {
            for (RideStats.Year y : years) {
                c.addView(secondary(Lang.plural(R.plurals.rides_year, y.rides, y.year, y.km, y.rides)));
            }
        }
        return c;
    }

    private static String when(Ride r) {
        return java.text.DateFormat.getDateInstance(java.text.DateFormat.MEDIUM)
                .format(new java.util.Date(r.start));
    }

    private static String minutes(long ms) {
        long min = ms / 60_000;
        return min >= 60 ? min / 60 + " h " + String.format(Locale.ROOT, "%02d", min % 60) : min + " min";
    }

    /** One ride as a card: a route icon, its name and when (the time only under its day), and its distance big. */
    private View row(Ride r, long today, boolean timeOnly) {
        LinearLayout card = card();
        card.setPadding(dp(Ui.SPACE3), dp(Ui.SPACE3), dp(Ui.SPACE3), dp(Ui.SPACE3));
        LinearLayout line = row();
        android.widget.FrameLayout badge = new android.widget.FrameLayout(this);
        android.graphics.drawable.GradientDrawable bg = new android.graphics.drawable.GradientDrawable();
        bg.setColor(Ui.surfaceSunken(night));
        bg.setCornerRadius(dp(Ui.RADIUS_TILE));
        badge.setBackground(bg);
        android.widget.ImageView route = icon(R.drawable.ic_route, true);
        boolean live = r.id.equals(Hub.rideId);
        boolean paused = live && Hub.rideState == RideRecorder.PAUSED;
        if (live) {
            // the ride being recorded: the record button's red dot, or its orange pause sign while paused
            route.setImageResource(paused ? R.drawable.ic_pause : R.drawable.ic_record);
            route.setColorFilter(paused ? Ui.recordPaused() : Ui.recording());
            route.setContentDescription(paused ? Lang.t(R.string.rides_paused_now) : Lang.t(R.string.rides_recording_now));
        }
        badge.addView(route, new android.widget.FrameLayout.LayoutParams(dp(26), dp(26), android.view.Gravity.CENTER));
        LinearLayout.LayoutParams blp = new LinearLayout.LayoutParams(dp(52), dp(52));
        blp.rightMargin = dp(Ui.SPACE3);
        line.addView(badge, blp);

        LinearLayout t = column();
        // the title says what the line under it does not: a ride on its own its date, one under its day its
        // times; a name the rider gave goes first, the times then under it
        String times = times(r);
        String title = !r.name.isEmpty() ? r.name : timeOnly ? times
                : java.text.DateFormat.getDateInstance(java.text.DateFormat.MEDIUM).format(new java.util.Date(r.start));
        String when = !r.name.isEmpty() && !timeOnly
                ? java.text.DateFormat.getDateInstance(java.text.DateFormat.MEDIUM).format(new java.util.Date(r.start)) + ", " + times
                : !r.name.isEmpty() || !timeOnly ? times : "";
        TextView name = itemTitle(title);
        name.setTypeface(Ui.titles());
        name.setMaxLines(1);
        name.setEllipsize(android.text.TextUtils.TruncateAt.END);
        t.addView(name);
        String state = paused ? Lang.t(R.string.rides_paused_now)
                : live ? Lang.t(R.string.rides_recording_now)
                : "recovered".equals(r.state) ? Lang.t(R.string.rides_recovered)
                : "incomplete".equals(r.state) ? Lang.t(R.string.rides_track_lost)
                : "";
        String sub = when.isEmpty() ? state : state.isEmpty() ? when : when + " · " + state;
        if (!sub.isEmpty()) t.addView(secondary(sub));
        Figure distance = figure(24, android.view.Gravity.START);
        distance.set(r.distance());
        distance.view.setPadding(0, dp(Ui.SPACE1), 0, 0);
        t.addView(distance.view);
        String detail = r.duration()
                + (r.maxKmh > 0 ? " · " + Lang.t(R.string.rides_max_speed, r.maxKmh) : "")
                + (r.hasGps ? "" : " · " + Lang.t(R.string.rides_no_gps));
        t.addView(note(detail));
        line.addView(t, weight());
        line.addView(chevron());
        card.addView(line);
        card.setOnClickListener(v -> {
            android.content.Intent i = new android.content.Intent(this, RideActivity.class);
            i.putExtra(RideActivity.EXTRA_ID, r.id);
            startActivity(i);
        });
        return card;
    }
}

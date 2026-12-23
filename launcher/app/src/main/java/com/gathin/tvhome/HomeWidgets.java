package com.gathin.tvhome;

import android.app.Activity;
import android.content.Context;
import android.content.SharedPreferences;
import android.content.res.Resources;
import android.graphics.Bitmap;
import android.graphics.RectF;
import android.graphics.drawable.Drawable;
import android.view.ViewGroup;
import android.os.Handler;
import android.os.Looper;
import android.text.SpannableStringBuilder;
import android.text.Spanned;
import android.text.style.ForegroundColorSpan;
import android.view.Gravity;
import android.view.View;
import android.widget.TextView;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.ByteArrayOutputStream;
import java.io.InputStream;
import java.net.HttpURLConnection;
import java.net.URL;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.time.Instant;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.LocalTime;
import java.time.ZoneId;
import java.time.ZoneOffset;
import java.time.ZonedDateTime;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Locale;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

/**
 * The row of three widgets above the dock: the next prayer, an iOS-style month calendar with the Hijri
 * date, and the favourite football team's next match. Prayer times and the calendar are computed on the
 * TV; only the match list is fetched (TheSportsDB, a few times a day, while Home is in front).
 */
final class HomeWidgets {

    // Prayer location, chosen in Launcher settings (PrayerLocationPicker). Default: Belian, Batam.
    static final String PREF_LAT = "prayer_lat";
    static final String PREF_LON = "prayer_lon";
    static final String PREF_ELEV = "prayer_elev";
    static final String PREF_NAME = "prayer_name";
    static final double DEFAULT_LAT = 1.1317969;
    static final double DEFAULT_LON = 104.0740846;
    static final double DEFAULT_ELEV = 0;
    static final String DEFAULT_NAME = "Belian, Batam";

    private static final Locale ID = new Locale("id", "ID");
    private static final String[] HIJRI_MONTHS = {"Muharram", "Safar", "Rabiul Awal", "Rabiul Akhir",
            "Jumadil Awal", "Jumadil Akhir", "Rajab", "Sya'ban", "Ramadhan", "Syawal", "Dzulqa'dah", "Dzulhijjah"};
    private static final String[] DAYS = {"SENIN", "SELASA", "RABU", "KAMIS", "JUMAT", "SABTU", "MINGGU"};

    private final Activity activity;
    private final View row;
    private final SharedPreferences prefs;
    private final float density;
    private final Handler main = new Handler(Looper.getMainLooper());
    private final ExecutorService io = Executors.newSingleThreadExecutor(r -> {
        Thread t = new Thread(r, "home-widgets");
        t.setDaemon(true);
        return t;
    });
    private volatile boolean fetching;
    private boolean faded;

    private final TextView prayerPlace, prayerDate, prayerCountdown;
    private final View[] prayerCols = new View[5];
    private final android.widget.ImageView[] prayerIcons = new android.widget.ImageView[5];
    private final TextView[] prayerNames = new TextView[5];
    private final TextView[] prayerTimes = new TextView[5];
    private final TextView calWeekday, calDay, calHijri;
    private final MonthView calMonth;
    private final TextView ballKicker, ballEmpty;
    private final android.widget.ImageView ballTeamLogo;
    private final View[] ballRows = new View[4];
    private final TextView[] ballDates = new TextView[4], ballOpponents = new TextView[4], ballTags = new TextView[4];
    private final android.widget.ImageView[] ballLogos = new android.widget.ImageView[4];
    private final View calCard, prayerCard, ballCard;
    /** Compact BitChord control under the CCTV card; null when BitChord is not installed. */
    private final BitchordWidget music;
    /** Reception camera preview beside the football card; null when the layout has no CCTV card. */
    private final CctvWidget cctv;

    /** The widget row, or null when home_widgets is off. */
    static HomeWidgets create(Activity activity) {
        Resources res = activity.getResources();
        View row = activity.findViewById(R.id.widgetRow);
        if (row == null) return null;
        SharedPreferences p = activity.getSharedPreferences(Config.SETTINGS_NAME, Context.MODE_PRIVATE);
        boolean any = p.getBoolean(PREF_SHOW_PRAYER, true) || p.getBoolean(PREF_SHOW_CALENDAR, false)
                || p.getBoolean(PREF_SHOW_FOOTBALL, true) || p.getBoolean(PREF_SHOW_CCTV, true);
        if (!res.getBoolean(R.bool.home_widgets) || !any) {
            // Every card switched off: no row at all, and the dock sits where the original launcher has it.
            row.setVisibility(View.GONE);
            View bar = activity.findViewById(R.id.bitchordBar);
            if (bar != null) bar.setVisibility(View.GONE);
            View cctvCard = activity.findViewById(R.id.cctvCard);
            if (cctvCard != null) cctvCard.setVisibility(View.GONE);
            return null;
        }
        return new HomeWidgets(activity, row);
    }

    private HomeWidgets(Activity activity, View row) {
        this.activity = activity;
        this.row = row;
        Resources res = activity.getResources();
        this.prefs = activity.getSharedPreferences(Config.SETTINGS_NAME, Context.MODE_PRIVATE);
        this.density = res.getDisplayMetrics().density;
        prayerPlace = row.findViewById(R.id.prayerPlace);
        prayerDate = row.findViewById(R.id.prayerDate);
        prayerCountdown = row.findViewById(R.id.prayerCountdown);
        int[] cols = {R.id.prayerCol0, R.id.prayerCol1, R.id.prayerCol2, R.id.prayerCol3, R.id.prayerCol4};
        int[] icons = {R.id.prayerIcon0, R.id.prayerIcon1, R.id.prayerIcon2, R.id.prayerIcon3, R.id.prayerIcon4};
        int[] names = {R.id.prayerName0, R.id.prayerName1, R.id.prayerName2, R.id.prayerName3, R.id.prayerName4};
        int[] times = {R.id.prayerTime0, R.id.prayerTime1, R.id.prayerTime2, R.id.prayerTime3, R.id.prayerTime4};
        for (int i = 0; i < 5; i++) {
            prayerCols[i] = row.findViewById(cols[i]);
            prayerIcons[i] = row.findViewById(icons[i]);
            prayerNames[i] = row.findViewById(names[i]);
            prayerTimes[i] = row.findViewById(times[i]);
        }
        calWeekday = row.findViewById(R.id.calWeekday);
        calDay = row.findViewById(R.id.calDay);
        calHijri = row.findViewById(R.id.calHijri);
        calMonth = row.findViewById(R.id.calMonth);
        ballKicker = row.findViewById(R.id.ballKicker);
        ballEmpty = row.findViewById(R.id.ballEmpty);
        ballTeamLogo = row.findViewById(R.id.ballTeamLogo);
        int[][] ids = {{R.id.ballRow0, R.id.ballDate0, R.id.ballLogo0, R.id.ballOpponent0, R.id.ballTag0},
                {R.id.ballRow1, R.id.ballDate1, R.id.ballLogo1, R.id.ballOpponent1, R.id.ballTag1},
                {R.id.ballRow2, R.id.ballDate2, R.id.ballLogo2, R.id.ballOpponent2, R.id.ballTag2},
                {R.id.ballRow3, R.id.ballDate3, R.id.ballLogo3, R.id.ballOpponent3, R.id.ballTag3}};
        for (int i = 0; i < 4; i++) {
            ballRows[i] = row.findViewById(ids[i][0]);
            ballDates[i] = row.findViewById(ids[i][1]);
            ballLogos[i] = row.findViewById(ids[i][2]);
            ballOpponents[i] = row.findViewById(ids[i][3]);
            ballTags[i] = row.findViewById(ids[i][4]);
        }
        calCard = row.findViewById(R.id.calCard);
        prayerCard = row.findViewById(R.id.prayerCard);
        ballCard = row.findViewById(R.id.ballCard);
        shadowTexts(row, density);
        // Glass from the very first frame: the wallpaper snapshot, once it reads, only sets its tone.
        String style = prefs.getString(WidgetStyle.PREF_STYLE, WidgetStyle.BLUR);
        int shade = prefs.getInt(WidgetStyle.PREF_SHADE, 1);
        if (WidgetStyle.BLUR.equals(style) || WidgetStyle.AUTO.equals(style)) {
            for (View card : new View[]{prayerCard, calCard, ballCard}) {
                card.setBackground(WidgetStyle.plainGlass(card, shade));
            }
        }
        row.setVisibility(View.VISIBLE);
        music = BitchordWidget.create(activity);
        if (music != null) {
            View bar = music.view();
            if (WidgetStyle.BLUR.equals(style) || WidgetStyle.AUTO.equals(style)) {
                bar.setBackground(WidgetStyle.plainGlass(bar, shade));
            }
            markBitchordFocus(bar);
        }
        cctv = CctvWidget.create(activity);
    }

    /**
     * The BitChord card is a remote target, so its glass needs a visible focused state. A plain
     * selector misses the moment focus moves between the card and its child buttons; watching all
     * five views keeps the whole card bright while the remote is anywhere on the player.
     */
    private static void markBitchordFocus(View bar) {
        final Drawable normal = bar.getBackground();
        final Drawable focused = bar.getResources().getDrawable(R.drawable.bitchord_bar_focused, null);
        View.OnFocusChangeListener listener = (v, hasFocus) -> bar.setBackground(hasFocus ? focused : normal);
        bar.setOnFocusChangeListener(listener);
        for (int id : new int[]{R.id.bitchordLyrics, R.id.bitchordPrev, R.id.bitchordPlay,
                R.id.bitchordNext}) {
            View button = bar.findViewById(id);
            if (button != null) button.setOnFocusChangeListener(listener);
        }
    }

    /** Called on every return to Home and once a minute with the clock. */
    void update() {
        ZonedDateTime now = ZonedDateTime.now();
        boolean prayer = prefs.getBoolean(PREF_SHOW_PRAYER, true);
        boolean football = prefs.getBoolean(PREF_SHOW_FOOTBALL, true);
        boolean cctvOn = prefs.getBoolean(PREF_SHOW_CCTV, true);
        prayerCard.setVisibility(prayer ? View.VISIBLE : View.GONE);
        ballCard.setVisibility(football ? View.VISIBLE : View.GONE);
        if (cctv != null) cctv.setVisible(cctvOn);
        if (prayer) {
            try {
                updatePrayer(now);
            } catch (RuntimeException e) {
                prayerCountdown.setText("Jadwal sholat");
            }
        }
        updateCalendar(now);
        if (football) {
            updateFootball(now.toInstant());
            maybeFetch(now.toInstant());   // a hidden card fetches nothing
        }
        arrangeCards();
        Adzan.schedule(activity);          // reminders run whether or not the prayer card shows
        // The look is read after this layout; the late pass catches a wallpaper or glow still fading in.
        row.post(this::styleCards);
        row.postDelayed(this::styleCards, 1500);
    }

    // ---- look -------------------------------------------------------------------------------------

    static final String PREF_SHOW_PRAYER = "widget_prayer";
    static final String PREF_SHOW_FOOTBALL = "widget_football";
    static final String PREF_SHOW_CCTV = "widget_cctv";

    static final String PREF_STRETCH = "widget_stretch";
    static final String PREF_ALIGN = "widget_align";
    static final String PREF_ORDER = "widget_order";

    /** Kiri, tengah, kanan: where the cards sit when they are not stretched. */
    static final String[] ALIGN_NAMES = {"Kiri", "Tengah", "Kanan"};
    /** Every order of the three cards: p = jadwal sholat, k = kalender, b = jadwal bola. */
    static final String[] ORDERS = {"pkb", "pbk", "kpb", "kbp", "bpk", "bkp"};
    static final String DEFAULT_ORDER = "pkb";

    static String orderOf(SharedPreferences prefs) {
        String o = prefs.getString(PREF_ORDER, DEFAULT_ORDER);
        for (String known : ORDERS) if (known.equals(o)) return o;
        return DEFAULT_ORDER;
    }

    static String orderLabel(String order) {
        StringBuilder b = new StringBuilder();
        for (char c : order.toCharArray()) {
            if (b.length() > 0) b.append(" \u00B7 ");
            b.append(c == 'p' ? "Sholat" : c == 'k' ? "Kalender" : "Bola");
        }
        return b.toString();
    }

    /**
     * Puts the cards in the chosen order, then either stretches them over the row (the first visible one
     * at the row's edge, a gap before the others) or keeps each a third of the row wide, as if all three
     * showed, and slides the group left, to the middle or right.
     */
    private void arrangeCards() {
        android.widget.LinearLayout r = (android.widget.LinearLayout) row;
        String order = orderOf(prefs);
        View[] cards = new View[3];
        for (int i = 0; i < 3; i++) {
            char c = order.charAt(i);
            cards[i] = c == 'p' ? prayerCard : c == 'k' ? calCard : ballCard;
        }
        for (int i = 0; i < 3; i++) {
            if (r.getChildAt(i) != cards[i]) {
                r.removeView(cards[i]);
                r.addView(cards[i], i);
            }
        }
        boolean stretch = prefs.getBoolean(PREF_STRETCH, true);
        int align = Math.max(0, Math.min(2, prefs.getInt(PREF_ALIGN, 0)));
        int gap = (int) (14 * density);
        int rowWidth = r.getWidth() > 0 ? r.getWidth()
                : activity.getResources().getDisplayMetrics().widthPixels - (int) (132 * density);
        int third = Math.max(0, (rowWidth - 2 * gap) / 3);
        // The CCTV card lives in the right-hand slot of the row. Reserve that slot so the schedule
        // cards never stretch underneath it, even when one of them is switched off.
        int reserve = cctv != null && cctv.view().getVisibility() == View.VISIBLE ? third + gap : 0;
        if (r.getPaddingRight() != reserve) r.setPadding(0, 0, reserve, 0);
        boolean first = true;
        for (View card : cards) {
            if (card.getVisibility() != View.VISIBLE) continue;
            android.widget.LinearLayout.LayoutParams lp = (android.widget.LinearLayout.LayoutParams) card.getLayoutParams();
            int start = first ? 0 : gap;
            int width = stretch ? 0 : third;
            float weight = stretch ? 1f : 0f;
            if (lp.getMarginStart() != start || lp.width != width || lp.weight != weight) {
                lp.setMarginStart(start);
                lp.width = width;
                lp.weight = weight;
                card.setLayoutParams(lp);
            }
            first = false;
        }
        int gravity = stretch || align == 0 ? android.view.Gravity.START
                : align == 1 ? android.view.Gravity.CENTER_HORIZONTAL : android.view.Gravity.END;
        if (r.getGravity() != (gravity | android.view.Gravity.TOP)) r.setGravity(gravity | android.view.Gravity.TOP);
    }

    /** The wallpaper on screen, so the glass follows a rotation but is never re-sampled for the same picture. */
    private String wallpaperKey() {
        SharedPreferences w = activity.getSharedPreferences("wallpaper_rotation", Context.MODE_PRIVATE);
        return w.getString("image", "") + '/' + w.getLong("changed", 0L);
    }

    /** What the cards currently wear, so an unchanged look is left alone (no flicker, no re-blur). */
    private String styled = "";

    /**
     * Puts each visible card's background on: frosted glass, dark, light or chosen by the wallpaper.
     * Kaca buram is glass always: a snapshot that cannot be read yet keeps the previous glass (or the
     * plain one) instead of dropping to a dark card, it is read twice at startup and then frozen, so the
     * cards never shift their look on their own.
     */
    private void styleCards() {
        if (row.getWidth() == 0 || activity.isFinishing()) return;
        String style = prefs.getString(WidgetStyle.PREF_STYLE, WidgetStyle.BLUR);
        int shade = prefs.getInt(WidgetStyle.PREF_SHADE, 1);
        boolean glass = WidgetStyle.BLUR.equals(style) || WidgetStyle.AUTO.equals(style);
        ViewGroup root = (ViewGroup) row.getParent();
        if (glass) {
            String key = wallpaperKey();
            if (!key.equals(backdropKey)) capturePass = 0;   // a new wallpaper reads its glass afresh
            if (capturePass < 2) {
                Bitmap fresh = WidgetStyle.backdrop(root, row);
                if (fresh != null) {
                    backdropBitmap = fresh;   // the shaders keep it alive; the previous one is dropped
                    backdropKey = key;
                    backdropVersion++;
                    capturePass++;             // the second, late read catches a glow still fading in
                }
            }
        }
        Bitmap backdrop = glass ? backdropBitmap : null;   // a failed read keeps the last glass
        int[] rootAt = new int[2];
        root.getLocationInWindow(rootAt);
        View[] cards = music == null ? new View[]{prayerCard, calCard, ballCard}
                : new View[]{prayerCard, calCard, ballCard, music.view()};
        RectF[] where = new RectF[cards.length];
        StringBuilder key = new StringBuilder(style).append('|').append(shade)
                .append('|').append(glass ? backdropKey : "-").append('|').append(backdropVersion);
        for (int i = 0; i < cards.length; i++) {
            View card = cards[i];
            int[] at = new int[2];
            card.getLocationInWindow(at);
            float x = at[0] - rootAt[0], y = at[1] - rootAt[1];
            // Where the card sits, in root coordinates (the row's fade does not move it).
            where[i] = new RectF(x, y, x + card.getWidth(), y + card.getHeight());
            key.append('|').append(card.getVisibility()).append(',').append((int) x).append(',')
                    .append((int) y).append(',').append(card.getWidth()).append(',').append(card.getHeight());
        }
        if (key.toString().equals(styled)) return;
        styled = key.toString();
        for (int i = 0; i < cards.length; i++) {
            if (cards[i].getVisibility() != View.VISIBLE || cards[i].getWidth() == 0) continue;
            cards[i].setBackground(WidgetStyle.background(cards[i], style, shade, backdrop, where[i]));
        }
    }

    private Bitmap backdropBitmap;
    private String backdropKey = "";
    private int backdropVersion;
    /** Two reads at startup, then the glass stays; reset when the wallpaper changes. */
    private int capturePass;

    /** A soft shadow under every text on the cards, so they read on any wallpaper. */
    private static void shadowTexts(View v, float density) {
        if (v instanceof TextView) {
            ((TextView) v).setShadowLayer(4 * density, 0, 1.2f * density, 0xB3000000);
        } else if (v instanceof ViewGroup) {
            ViewGroup g = (ViewGroup) v;
            for (int i = 0; i < g.getChildCount(); i++) shadowTexts(g.getChildAt(i), density);
        }
    }

    boolean anyVisible() {
        return row.getVisibility() == View.VISIBLE;
    }

    /**
     * Fades the row out only once the tiles actually reach it, so tiles never sit over it. The grid's scroll
     * offset is not used: laying the grid out (its top padding grows to clear the widgets) can report a large
     * offset for a frame and then settle back, which left the row faded for good.
     */
    void onGridScrolled(androidx.recyclerview.widget.RecyclerView grid) {
        View first = grid.getChildAt(0);
        if (first == null) return;
        int[] r = new int[2];
        int[] f = new int[2];
        row.getLocationInWindow(r);
        first.getLocationInWindow(f);
        boolean away = f[1] < r[1] + row.getHeight();
        if (away == faded) return;
        faded = away;
        row.animate().cancel();
        row.animate().alpha(away ? 0f : 1f).setDuration(160).start();
        if (music != null) {
            music.view().animate().cancel();
            music.view().animate().alpha(away ? 0f : 1f).setDuration(160).start();
        }
        if (cctv != null) {
            cctv.view().animate().cancel();
            cctv.view().animate().alpha(away ? 0f : 1f).setDuration(160).start();
        }
    }

    /** Where the row's bottom edge sits, in root coordinates, once it is placed under the header. */
    int bottomInRoot() {
        return row.getVisibility() == View.VISIBLE ? (int) (row.getY() + row.getHeight()) : 0;
    }

    /** Places the row a little under the header (clock and top buttons). */
    void placeUnder(View header, View root) {
        int[] r = new int[2];
        int[] h = new int[2];
        root.getLocationInWindow(r);
        header.getLocationInWindow(h);
        float y = h[1] - r[1] + header.getHeight() + 14 * density;
        if (Math.abs(row.getY() - y) > 0.5f) row.setY(y);
        if (cctv != null) {
            cctv.placeInSlot(row, root);
            row.post(() -> cctv.placeInSlot(row, root));
        }
        if (music != null) {
            // The CCTV card gets its final width one layout pass after the row is moved.
            music.placeUnder(row, cctv == null ? prayerCard : cctv.view(), root);
            row.post(() -> music.placeUnder(row, cctv == null ? prayerCard : cctv.view(), root));
        }
    }

    /** The row's height in px, for the grid's top padding before it is laid out. */
    int heightPx() {
        return row.getLayoutParams().height > 0 ? row.getLayoutParams().height : row.getHeight();
    }

    void shutdown() {
        io.shutdownNow();
        main.removeCallbacksAndMessages(null);
        if (music != null) music.shutdown();
        if (cctv != null) cctv.shutdown();
    }

    // ---- prayer -----------------------------------------------------------------------------------

    private static final int[] PRAYER_ICONS = {R.drawable.ic_prayer_sunrise, R.drawable.ic_prayer_sun,
            R.drawable.ic_prayer_sun, R.drawable.ic_prayer_moon, R.drawable.ic_prayer_moon};
    private static final int[] PRAYER_TINTS = {0xFFE6E6EA, 0xFFFFC83D, 0xFFFF9A3C, 0xFFFF5A5A, 0xFF7C86FF};

    private void updatePrayer(ZonedDateTime now) {
        double lat = Double.longBitsToDouble(prefs.getLong(PREF_LAT, Double.doubleToLongBits(DEFAULT_LAT)));
        double lon = Double.longBitsToDouble(prefs.getLong(PREF_LON, Double.doubleToLongBits(DEFAULT_LON)));
        double elev = Double.longBitsToDouble(prefs.getLong(PREF_ELEV, Double.doubleToLongBits(DEFAULT_ELEV)));
        String place = prefs.getString(PREF_NAME, DEFAULT_NAME);
        LocalDate today = now.toLocalDate();
        double tz = now.getOffset().getTotalSeconds() / 3600.0;
        int[] times = PrayerTimes.compute(today, lat, lon, elev, tz);
        int nowMin = now.getHour() * 60 + now.getMinute();

        int next = -1;
        for (int p : PrayerTimes.PRAYERS) {
            if (times[p] > nowMin) {
                next = p;
                break;
            }
        }
        int nextMinute;
        String nextName;
        if (next >= 0) {
            nextMinute = times[next];
            nextName = PrayerTimes.NAMES[next];
        } else {
            int[] tomorrow = PrayerTimes.compute(today.plusDays(1), lat, lon, elev, tz);
            nextMinute = tomorrow[PrayerTimes.SUBUH] + 1440;
            nextName = PrayerTimes.NAMES[PrayerTimes.SUBUH];
        }
        // The prayer whose time began most recently, for the "telah masuk" line.
        int current = -1;
        for (int p : PrayerTimes.PRAYERS) if (times[p] <= nowMin) current = p;

        prayerPlace.setText(place);
        prayerDate.setText(today.format(DateTimeFormatter.ofPattern("d MMM yyyy", ID)) + "  ·  " + hijriText(now, false));
        if (current >= 0 && nowMin - times[current] < 15) {
            prayerCountdown.setText("Telah masuk waktu " + PrayerTimes.NAMES[current]);
            prayerCountdown.setTextColor(0xFF8CF0B4);
        } else {
            SpannableStringBuilder line = new SpannableStringBuilder(nextName);
            line.setSpan(new ForegroundColorSpan(0xFFFFFFFF), 0, line.length(), Spanned.SPAN_EXCLUSIVE_EXCLUSIVE);
            int s = line.length();
            line.append(" dalam ").append(duration(nextMinute - nowMin));
            line.setSpan(new ForegroundColorSpan(0xE6FFFFFF), s, line.length(), Spanned.SPAN_EXCLUSIVE_EXCLUSIVE);
            prayerCountdown.setText(line);
            prayerCountdown.setTextColor(0xFFFFFFFF);
        }

        // After Isya the next prayer is tomorrow's Subuh: highlight the Subuh column then.
        int highlight = next >= 0 ? next : PrayerTimes.SUBUH;
        for (int i = 0; i < PrayerTimes.PRAYERS.length; i++) {
            int p = PrayerTimes.PRAYERS[i];
            boolean isNext = p == highlight;
            boolean past = next >= 0 && times[p] <= nowMin;
            float alpha = isNext ? 1f : past ? 0.6f : 0.92f;
            prayerCols[i].setBackgroundResource(isNext ? R.drawable.prayer_next_bg : 0);
            prayerIcons[i].setImageResource(PRAYER_ICONS[i]);
            prayerIcons[i].setColorFilter(PRAYER_TINTS[i]);
            prayerIcons[i].setAlpha(alpha);
            prayerNames[i].setText(PrayerTimes.NAMES[p]);
            prayerNames[i].setAlpha(alpha);
            prayerTimes[i].setText(hhmm(times[p]));
            prayerTimes[i].setAlpha(alpha);
        }
    }

    /** "17 Jumadil Awal 1448 H", the day as the TV's clock reads it (Umm al-Qura). */
    private static String hijriText(ZonedDateTime now, boolean twoLines) {
        try {
            android.icu.util.IslamicCalendar hijri = new android.icu.util.IslamicCalendar();
            hijri.setCalculationType(android.icu.util.IslamicCalendar.CalculationType.ISLAMIC_UMALQURA);
            hijri.setTime(java.util.Date.from(now.toLocalDate().atTime(LocalTime.NOON).atZone(now.getZone()).toInstant()));
            int d = hijri.get(android.icu.util.Calendar.DAY_OF_MONTH);
            int m = hijri.get(android.icu.util.Calendar.MONTH);
            int y = hijri.get(android.icu.util.Calendar.YEAR);
            return d + " " + HIJRI_MONTHS[Math.max(0, Math.min(11, m))] + (twoLines ? "\n" : " ") + y + " H";
        } catch (RuntimeException e) {
            return "";
        }
    }

    // ---- calendar ---------------------------------------------------------------------------------

    /** Launcher settings: show or hide the calendar card. */
    static final String PREF_SHOW_CALENDAR = "widget_calendar";

    private void updateCalendar(ZonedDateTime now) {
        boolean show = prefs.getBoolean(PREF_SHOW_CALENDAR, false);
        calCard.setVisibility(show ? View.VISIBLE : View.GONE);
        if (!show) return;
        LocalDate today = now.toLocalDate();
        calWeekday.setText(DAYS[today.getDayOfWeek().getValue() - 1]);
        calDay.setText(String.valueOf(today.getDayOfMonth()));
        calMonth.setDate(today);
        calHijri.setText(hijriText(now, true));
    }

    // ---- football ---------------------------------------------------------------------------------

    private static final String PREF_MATCHES = "football_events_v2";
    private static final String PREF_MATCHES_KEY = "football_events_key";
    private static final String PREF_FETCHED_AT = "football_fetched_v2";
    private static final String PREF_TRIED_AT = "football_tried_v2";
    /** ESPN/FotMob: every 6 hours; every 5 minutes while a match is being played, 15 in the hours before one. */
    private static final long DEFAULT_EVERY_MS = 6 * 3600_000L;
    private static final long NEAR_MATCH_MS = 15 * 60_000L;
    private static final long LIVE_EVERY_MS = 5 * 60_000L;
    /** Gemini: once a day, and once after each match has ended (to pick up the result and what is next). */
    private static final long GEMINI_EVERY_MS = 24 * 3600_000L;
    private static final long RETRY_MS = 30 * 60_000L;
    private static final Duration LIVE = Duration.ofMinutes(115);
    /** How many lines the fixture list shows. */
    private static final int ROWS = 4;

    private static final class Match {
        final Instant start;
        final boolean home;          // the favourite team plays at home
        final boolean noTime;        // Gemini found the date but not the kick-off time
        final String homeName, awayName, homeBadge, awayBadge;
        final String league;
        final String score;
        /** The live clock ("67'") while the match is being played; empty when unknown. */
        final String minute;
        /** FotMob's finished flag (extra time included); null when the source cannot tell, as with Gemini. */
        final Boolean finished;

        Match(Instant start, boolean home, boolean noTime, String homeName, String awayName, String homeBadge,
              String awayBadge, String league, String score, String minute, Boolean finished) {
            this.start = start;
            this.home = home;
            this.noTime = noTime;
            this.homeName = homeName;
            this.awayName = awayName;
            this.homeBadge = homeBadge;
            this.awayBadge = awayBadge;
            this.league = league;
            this.score = score;
            this.minute = minute;
            this.finished = finished;
        }

        /** True once the final whistle has gone, by the source's own flag when it has one. */
        boolean ended(Instant now) {
            if (finished != null) return finished && !now.isBefore(start);
            return !start.plus(LIVE).isAfter(now);
        }

        /** True while the ball is rolling: kick-off has passed and the match has not ended. */
        boolean live(Instant now) {
            return !noTime && !now.isBefore(start) && !ended(now);
        }

        String opponent() {
            return home ? awayName : homeName;
        }
    }

    /** Source and team the cache belongs to: a different pair means fetch again. */
    private String cacheKey() {
        return FootballSource.source(activity) + ":" + FootballSource.teamId(activity);
    }

    private List<Match> cachedMatches() {
        if (!cacheKey().equals(prefs.getString(PREF_MATCHES_KEY, ""))) return Collections.emptyList();
        return parse(prefs.getString(PREF_MATCHES, ""), FootballSource.teamId(activity));
    }

    /** Drops the cached fixtures; the next update fetches them again (team, source or key changed). */
    static void forgetMatches(Context context) {
        context.getSharedPreferences(Config.SETTINGS_NAME, Context.MODE_PRIVATE).edit()
                .remove(PREF_MATCHES).remove(PREF_MATCHES_KEY).remove(PREF_FETCHED_AT).remove(PREF_TRIED_AT)
                .remove(FootballSource.PREF_ERROR).apply();
    }

    /** When the fixtures were last fetched, for the settings screen (0: never). */
    static long fetchedAt(Context context) {
        return context.getSharedPreferences(Config.SETTINGS_NAME, Context.MODE_PRIVATE).getLong(PREF_FETCHED_AT, 0);
    }

    /** Shorter names for the competitions the card shows most. */
    static String shortLeague(String league) {
        String l = league.toLowerCase(Locale.ROOT);
        if (l.contains("super league") && !l.contains("chinese") || l.equals("liga 1") || l.contains("bri liga")
                || l.contains("liga super")) return "Super League";
        if (l.contains("champions league two")) return "ACL Two";
        if (l.contains("champions league elite")) return "ACL Elite";
        if (l.contains("asean club championship") || l.contains("shopee cup")) return "Shopee Cup";
        return league;
    }

    /** A finished match stays listed, with its score, until midnight after the day it ended. */
    private static boolean stillListed(Match m, Instant now) {
        if (!now.isBefore(m.start) && !m.ended(now)) return true;   // still being played (extra time included)
        Instant end = m.start.plus(LIVE);
        if (end.isAfter(now)) return true;
        java.time.ZonedDateTime midnight = end.atZone(ZoneId.systemDefault()).toLocalDate().plusDays(1)
                .atStartOfDay(ZoneId.systemDefault());
        return midnight.toInstant().isAfter(now);
    }

    private void updateFootball(Instant now) {
        String teamId = FootballSource.teamId(activity);
        ballKicker.setText("JADWAL " + FootballSource.teamName(activity).toUpperCase(ID));
        Badges.show(ballTeamLogo, FootballSource.badge(activity), io, main, false);
        List<Match> list = new ArrayList<>();
        for (Match m : cachedMatches()) {
            if (stillListed(m, now)) list.add(m);
        }
        if (list.isEmpty()) {
            boolean never = !cacheKey().equals(prefs.getString(PREF_MATCHES_KEY, ""));
            String error = prefs.getString(FootballSource.PREF_ERROR, "");
            for (View r : ballRows) r.setVisibility(View.GONE);
            ballEmpty.setVisibility(View.VISIBLE);
            ballEmpty.setText(!error.isEmpty() && never ? error : never ? "Memuat jadwal…" : "Jadwal berikutnya belum rilis");
            return;
        }
        ballEmpty.setVisibility(View.GONE);
        DateTimeFormatter withTime = DateTimeFormatter.ofPattern("EEE d/M HH.mm", ID);
        DateTimeFormatter dateOnly = DateTimeFormatter.ofPattern("EEE d/M", ID);
        // The first match that has not kicked off yet carries the countdown in its tag, so the card
        // answers "how long now?" at a glance; once it starts, the live score takes that place.
        int next = -1;
        for (int i = 0; i < list.size(); i++) {
            Match m = list.get(i);
            if (!m.noTime && m.start.isAfter(now)) {
                next = i;
                break;
            }
        }
        for (int i = 0; i < ROWS; i++) {
            if (i >= list.size()) {
                ballRows[i].setVisibility(View.GONE);
                continue;
            }
            Match m = list.get(i);
            ballRows[i].setVisibility(View.VISIBLE);
            java.time.ZonedDateTime local = m.start.atZone(ZoneId.systemDefault());
            ballDates[i].setText(m.noTime ? local.format(dateOnly) + " –" : local.format(withTime));
            ballOpponents[i].setText((m.home ? "vs " : "@ ") + m.opponent());
            Badges.show(ballLogos[i], m.home ? m.awayBadge : m.homeBadge, io, main, true);
            boolean over = m.ended(now);
            boolean live = m.live(now);
            if (over && !m.score.isEmpty()) {
                setBallTagStyle(ballTags[i], false);
                ballTags[i].setText(m.score);
                ballTags[i].setTextColor(0xFF8CF0B4);
                WidgetStyle.autoSize(ballTags[i], 6f, 13f);
            } else if (live) {
                // The score is the point of the line while the match runs: "● 67'  2 - 1", a step up in size.
                setBallTagStyle(ballTags[i], false);
                String clock = m.minute.isEmpty() ? "LIVE" : m.minute;
                ballTags[i].setText(m.score.isEmpty() ? "● " + clock : "● " + clock + "  " + m.score);
                ballTags[i].setTextColor(MonthView.RED);
                WidgetStyle.autoSize(ballTags[i], 6f, 15f);
            } else if (i == next) {
                // The nearest kick-off is the yellow callout: one line, wider and centred so it reads at a glance.
                setBallTagStyle(ballTags[i], true);
                ballTags[i].setText(countdown(m.start, now));
                ballTags[i].setTextColor(0xFFFFCF6B);
                WidgetStyle.autoSize(ballTags[i], 8f, 12.5f);
            } else {
                setBallTagStyle(ballTags[i], false);
                ballTags[i].setText(tag(m.league));
                ballTags[i].setTextColor(0xD9FFFFFF);
                WidgetStyle.autoSize(ballTags[i], 6f, 11.5f);
            }
            // Played matches step back a little; the eye goes to what is next.
            float alpha = over ? 0.7f : 1f;
            ballDates[i].setAlpha(alpha);
            ballOpponents[i].setAlpha(alpha);
            ballLogos[i].setAlpha(alpha);
        }
    }

    /** The competition as a short tag at the end of a line: SL, ACL2, Shopee, or the name's initials. */
    static String tag(String league) {
        String s = shortLeague(league);
        if (s.equals("Super League")) return "SL";
        if (s.equals("ACL Two")) return "ACL2";
        if (s.equals("ACL Elite")) return "ACLE";
        if (s.equals("Shopee Cup")) return "SHOPEE";
        StringBuilder initials = new StringBuilder();
        for (String w : s.split("\\s+")) if (!w.isEmpty() && initials.length() < 5) initials.append(Character.toUpperCase(w.charAt(0)));
        return initials.toString();
    }

    /**
     * Time left to kick-off, short enough for the tag at the end of a fixture line:
     * "9 HARI 6 JAM", "2 HARI LAGI", "5 JAM 12 MNT", "38 MNT LAGI" or "SEGERA".
     */
    static String countdown(Instant start, Instant now) {
        long minutes = Math.max(0, Duration.between(now, start).toMinutes());
        if (minutes >= 24 * 60) {
            long days = minutes / (24 * 60);
            long hours = minutes % (24 * 60) / 60;
            return hours == 0 ? days + " HARI LAGI" : days + " HARI " + hours + " JAM";
        }
        if (minutes >= 60) return minutes / 60 + " JAM " + minutes % 60 + " MNT";
        if (minutes >= 1) return minutes + " MNT LAGI";
        return "SEGERA";
    }

    /** Gives the yellow countdown a wider, centred slot; league/score tags keep the compact right slot. */
    private void setBallTagStyle(TextView view, boolean countdown) {
        ViewGroup.LayoutParams params = view.getLayoutParams();
        if (params != null) {
            params.width = Math.round((countdown ? 78 : 52) * activity.getResources().getDisplayMetrics().density);
            view.setLayoutParams(params);
        }
        view.setGravity(countdown ? Gravity.CENTER : Gravity.END | Gravity.CENTER_VERTICAL);
        view.setLetterSpacing(countdown ? 0f : 0.06f);
        view.setMaxLines(1);
    }

    private void maybeFetch(Instant now) {
        if (fetching) return;
        String key = cacheKey();
        String source = FootballSource.source(activity);
        long t = now.toEpochMilli();
        boolean ours = key.equals(prefs.getString(PREF_MATCHES_KEY, ""));
        long fetchedAt = ours ? prefs.getLong(PREF_FETCHED_AT, 0) : 0;
        long triedAt = prefs.getLong(PREF_TRIED_AT, 0);
        if (!ours) prefs.edit().remove(FootballSource.PREF_ERROR).apply();
        if (ours && t - triedAt < RETRY_MS && triedAt > fetchedAt) return;   // the last attempt failed: back off
        boolean due;
        if (fetchedAt == 0) {
            due = true;
        } else if (FootballSource.GEMINI.equals(source)) {
            due = t - fetchedAt >= GEMINI_EVERY_MS;
            for (Match m : cachedMatches()) {
                // Half an hour after a match ends, ask once more for its result and what comes next.
                long after = m.start.plus(LIVE).plusSeconds(1800).toEpochMilli();
                if (after <= t && after > fetchedAt) due = true;
            }
        } else {
            long every = DEFAULT_EVERY_MS;
            for (Match m : cachedMatches()) {
                if (m.live(now)) {
                    every = LIVE_EVERY_MS;   // keep the score and the clock moving
                } else if (m.start.isBefore(now.plus(Duration.ofHours(3))) && m.start.plus(LIVE).isAfter(now)) {
                    every = Math.min(every, NEAR_MATCH_MS);
                }
            }
            due = t - fetchedAt >= every;
        }
        if (!due) return;
        fetching = true;
        prefs.edit().putLong(PREF_TRIED_AT, t).apply();
        String teamId = FootballSource.teamId(activity);
        String teamName = FootballSource.teamName(activity);
        Context app = activity.getApplicationContext();
        io.execute(() -> {
            String body = null;
            String error = null;
            try {
                body = FootballSource.fetch(app, source, teamId, teamName);
            } catch (Exception e) {
                error = e.getMessage() == null ? "Gagal memuat jadwal" : e.getMessage();
            }
            final String result = body;
            final String message = error;
            main.post(() -> {
                fetching = false;
                if (!key.equals(cacheKey())) return;   // team or source changed meanwhile
                if (result != null) {
                    prefs.edit().putString(PREF_MATCHES, result).putString(PREF_MATCHES_KEY, key)
                            .putLong(PREF_FETCHED_AT, System.currentTimeMillis())
                            .remove(FootballSource.PREF_ERROR).apply();
                } else {
                    prefs.edit().putString(FootballSource.PREF_ERROR, message).apply();
                }
                if (!activity.isFinishing()) updateFootball(Instant.now());
            });
        });
    }

    private static List<Match> parse(String json, String teamId) {
        if (json == null || json.isEmpty()) return Collections.emptyList();
        List<Match> out = new ArrayList<>();
        try {
            JSONArray events = new JSONObject(json).optJSONArray("events");
            if (events == null) return out;
            for (int i = 0; i < events.length(); i++) {
                JSONObject e = events.getJSONObject(i);
                Instant start = instant(e);
                if (start == null) continue;
                boolean home = teamId.equals(e.optString("idHomeTeam"));
                String hs = clean(e.optString("intHomeScore"));
                String as = clean(e.optString("intAwayScore"));
                String score = hs.isEmpty() || as.isEmpty() ? "" : hs + " - " + as;
                String minute = clean(e.optString("strLiveMinute"));
                Boolean finished = e.has("boolFinished") ? Boolean.valueOf(e.optBoolean("boolFinished")) : null;
                out.add(new Match(start, home, e.optBoolean("noTime"), clean(e.optString("strHomeTeam")),
                        clean(e.optString("strAwayTeam")), clean(e.optString("strHomeTeamBadge")),
                        clean(e.optString("strAwayTeamBadge")), clean(e.optString("strLeague")), score,
                        minute, finished));
            }
        } catch (Exception ignored) {
            // A malformed cache shows as "no schedule" until the next fetch replaces it.
        }
        Collections.sort(out, (a, b) -> a.start.compareTo(b.start));
        return out;
    }

    private static Instant instant(JSONObject e) {
        try {
            String ts = clean(e.optString("strTimestamp"));
            if (!ts.isEmpty()) {
                if (ts.endsWith("Z")) return Instant.parse(ts);
                if (ts.contains("+")) return java.time.OffsetDateTime.parse(ts).toInstant();
                return LocalDateTime.parse(ts).toInstant(ZoneOffset.UTC);
            }
            String date = clean(e.optString("dateEvent"));
            String time = clean(e.optString("strTime"));
            if (date.isEmpty()) return null;
            if (time.isEmpty()) time = "00:00:00";
            if (time.length() > 8) time = time.substring(0, 8);
            return LocalDateTime.parse(date + "T" + time).toInstant(ZoneOffset.UTC);
        } catch (RuntimeException ex) {
            return null;
        }
    }

    static String clean(String s) {
        return s == null || s.equals("null") ? "" : s.trim();
    }

    static String get(String url) throws Exception {
        HttpURLConnection c = (HttpURLConnection) new URL(url).openConnection();
        c.setConnectTimeout(10_000);
        c.setReadTimeout(15_000);
        c.setRequestProperty("User-Agent", "cleanyourtv-home-widgets");
        try {
            if (c.getResponseCode() != 200) throw new java.io.IOException("HTTP " + c.getResponseCode());
            try (InputStream in = c.getInputStream()) {
                ByteArrayOutputStream buf = new ByteArrayOutputStream();
                byte[] b = new byte[8192];
                int n;
                while ((n = in.read(b)) > 0) {
                    buf.write(b, 0, n);
                    if (buf.size() > 2 * 1024 * 1024) throw new java.io.IOException("reply too large");
                }
                return new String(buf.toByteArray(), StandardCharsets.UTF_8);
            }
        } finally {
            c.disconnect();
        }
    }

    // ---- text -------------------------------------------------------------------------------------

    private static String hhmm(int minutes) {
        return String.format(Locale.ROOT, "%02d.%02d", minutes / 60, minutes % 60);
    }

    private static String duration(int minutes) {
        if (minutes < 60) return minutes + " menit";
        int h = minutes / 60;
        int m = minutes % 60;
        return m == 0 ? h + " jam" : h + " jam " + m + " menit";
    }
}

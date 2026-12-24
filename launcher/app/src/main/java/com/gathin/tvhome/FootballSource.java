package com.gathin.tvhome;

import android.content.Context;
import android.content.SharedPreferences;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.ByteArrayOutputStream;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.HttpURLConnection;
import java.net.URL;
import java.net.URLEncoder;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.time.Instant;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.LocalTime;
import java.time.ZoneId;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Locale;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Where the football card's fixtures come from (Launcher settings → Sumber jadwal):
 * <ul>
 * <li>ESPN (default): the team's next fixture plus its recent results, with live scores and badges, from
 *     ESPN's public web API; TheSportsDB is the fallback if ESPN cannot be reached. No API key needed.</li>
 * <li>FotMob: the team's whole season in one request to FotMob's public web API.</li>
 * <li>Gemini: a question to Google's Gemini with Google Search, using the owner's own free API key;
 *     the answer is checked before it is kept.</li>
 * </ul>
 * All produce the same small JSON ({"events": [...]}, TheSportsDB-style field names) that HomeWidgets
 * caches and draws. Everything here runs off the UI thread.
 */
final class FootballSource {

    static final String ESPN = "espn";
    static final String FOTMOB = "fotmob";
    static final String GEMINI = "gemini";

    static final String PREF_SOURCE = "football_source";
    static final String PREF_ESPN_ID = "football_espn_id";
    static final String PREF_TEAM_ID = "football_fm_id";
    static final String PREF_TEAM_NAME = "football_fm_name";
    static final String PREF_TEAM_LEAGUE = "football_fm_league";
    static final String PREF_GEMINI_KEY = "gemini_key";
    static final String PREF_GEMINI_MODEL = "gemini_model";
    static final String PREF_ERROR = "football_error";
    private static final String PREF_LOGOS = "football_logos";

    private static final ZoneId WIB = ZoneId.of("Asia/Jakarta");
    private static final String ESPN_API = "https://site.api.espn.com/apis/site/v2/sports/soccer/";
    private static final String ESPN_SEARCH = "https://site.web.api.espn.com/apis/search/v2?";
    private static final String TSDB_API = "https://www.thesportsdb.com/api/v1/json/123/";
    private static final String FOTMOB_API = "https://www.fotmob.com/api/data/";
    private static final String GEMINI_API = "https://generativelanguage.googleapis.com/v1beta/";
    static final String DEFAULT_MODEL = "gemini-2.5-flash";

    private FootballSource() {
    }

    static SharedPreferences prefs(Context c) {
        return c.getSharedPreferences(Config.SETTINGS_NAME, Context.MODE_PRIVATE);
    }

    static String source(Context c) {
        String s = prefs(c).getString(PREF_SOURCE, ESPN);
        return GEMINI.equals(s) || FOTMOB.equals(s) ? s : ESPN;
    }

    static String teamId(Context c) {
        boolean espn = ESPN.equals(source(c));
        String id = prefs(c).getString(espn ? PREF_ESPN_ID : PREF_TEAM_ID, "");
        return id.isEmpty() ? c.getString(espn ? R.string.football_espn_id : R.string.football_team_id).trim() : id;
    }

    static String teamName(Context c) {
        String name = prefs(c).getString(PREF_TEAM_NAME, "");
        return name.isEmpty() ? c.getString(R.string.football_team_name).trim() : name;
    }

    static String teamLeague(Context c) {
        String league = prefs(c).getString(PREF_TEAM_LEAGUE, "");
        return league.isEmpty() && prefs(c).getString(PREF_TEAM_ID, "").isEmpty()
                ? c.getString(R.string.football_team_league).trim() : league;
    }

    static String badge(String fotmobTeamId) {
        return fotmobTeamId == null || !fotmobTeamId.matches("\\d+") ? ""
                : "https://images.fotmob.com/image_resources/logo/teamlogo/" + fotmobTeamId + "_small.png";
    }

    /** The favourite team's badge in the format used by the current source. */
    static String badge(Context c) {
        return ESPN.equals(source(c)) ? espnBadge(teamId(c)) : badge(teamId(c));
    }

    private static String espnBadge(String id) {
        return id == null || !id.matches("\\d+") ? ""
                : "https://a.espncdn.com/i/teamlogos/soccer/500/" + id + ".png";
    }

    /** The fixtures for the chosen source, or an exception with a message fit for the settings screen. */
    static String fetch(Context c, String source, String teamId, String teamName) throws Exception {
        if (ESPN.equals(source)) {
            try {
                return espn(teamId);
            } catch (Exception e) {
                return sportsDb(c, teamName);
            }
        }
        return GEMINI.equals(source) ? gemini(c, teamId, teamName) : fotmob(teamId);
    }

    // ---- ESPN (default) ---------------------------------------------------------------------------

    /**
     * ESPN's team page carries the next fixture; its season schedule carries recent results, scores and
     * live clocks. Both use the same event shape, so they merge into one chronological list.
     */
    private static String espn(String teamId) throws Exception {
        JSONObject team = new JSONObject(get(ESPN_API + "all/teams/" + teamId, null, 2 << 20));
        JSONObject info = team.optJSONObject("team");
        String ourName = info == null ? "" : HomeWidgets.clean(info.optString("displayName"));
        String ourBadge = espnBadge(teamId);
        java.util.LinkedHashMap<String, JSONObject> byId = new java.util.LinkedHashMap<>();
        if (info != null) addEspn(info.optJSONArray("nextEvent"), byId, teamId, ourBadge, ourName);
        JSONObject sched = new JSONObject(get(ESPN_API + "all/teams/" + teamId + "/schedule?region=us&lang=en",
                null, 4 << 20));
        addEspn(sched.optJSONArray("events"), byId, teamId, ourBadge, ourName);
        // The team endpoint exposes only one nextEvent; scan the daily scoreboard (all competitions)
        // until the card has a few upcoming fixtures. Stop early on the first days that fill the rows.
        Instant now = Instant.now();
        LocalDate day = LocalDate.now(java.time.ZoneOffset.UTC);
        for (int d = 0; d <= 21 && upcoming(byId, now) < 4; d++) {
            try {
                JSONObject board = new JSONObject(get(ESPN_API + "all/scoreboard?dates="
                        + day.plusDays(d).format(DateTimeFormatter.BASIC_ISO_DATE), null, 2 << 20));
                addEspn(board.optJSONArray("events"), byId, teamId, ourBadge, ourName);
            } catch (Exception ignored) {
                // one day missing still leaves the rest
            }
        }
        if (byId.isEmpty()) throw new Exception("ESPN tidak memberi jadwal untuk tim ini");

        List<JSONObject> played = new ArrayList<>();
        List<JSONObject> ahead = new ArrayList<>();
        for (JSONObject e : byId.values()) {
            Instant start;
            try {
                start = Instant.parse(e.optString("strTimestamp"));
            } catch (RuntimeException ex) {
                continue;
            }
            if (e.optBoolean("boolFinished")) {
                if (start.plus(Duration.ofHours(30)).isAfter(now)) played.add(e);
            } else if (start.plus(Duration.ofHours(5)).isAfter(now.minus(Duration.ofHours(2)))) {
                ahead.add(e);
            }
        }
        Collections.sort(played, BY_START);
        Collections.sort(ahead, BY_START);
        List<JSONObject> out = new ArrayList<>();
        for (int i = Math.max(0, played.size() - 2); i < played.size(); i++) out.add(played.get(i));
        for (int i = 0; i < ahead.size() && out.size() < 8; i++) out.add(ahead.get(i));
        if (out.isEmpty()) throw new Exception("ESPN tidak memberi jadwal untuk tim ini");
        return wrap(out);
    }

    private static final java.util.Comparator<JSONObject> BY_START =
            (a, b) -> a.optString("strTimestamp").compareTo(b.optString("strTimestamp"));

    private static int upcoming(java.util.Map<String, JSONObject> events, Instant now) {
        int n = 0;
        for (JSONObject e : events.values()) {
            if (e.optBoolean("boolFinished")) continue;
            try {
                if (Instant.parse(e.optString("strTimestamp")).isAfter(now)) n++;
            } catch (RuntimeException ignored) {
            }
        }
        return n;
    }

    private static void addEspn(JSONArray list, java.util.Map<String, JSONObject> out, String teamId,
                                String ourBadge, String ourName) throws Exception {
        for (int i = 0; list != null && i < list.length(); i++) {
            JSONObject ev = list.optJSONObject(i);
            if (ev == null) continue;
            JSONArray comps = ev.optJSONArray("competitions");
            JSONObject comp = comps == null ? null : comps.optJSONObject(0);
            if (comp == null) continue;
            String start;
            try {
                // ESPN omits seconds ("2026-12-27T16:30Z"); Android's Instant.parse needs them.
                String raw = HomeWidgets.clean(ev.optString("date"));
                if (raw.matches("\\d{4}-\\d{2}-\\d{2}T\\d{2}:\\d{2}Z")) raw = raw.substring(0, 16) + ":00Z";
                start = Instant.parse(raw).toString();
            } catch (RuntimeException ex) {
                continue;
            }
            JSONObject st = comp.optJSONObject("status");
            JSONObject type = st == null ? null : st.optJSONObject("type");
            String state = type == null ? "" : type.optString("state");
            String detail = type == null ? "" : type.optString("shortDetail");
            String low = detail.toLowerCase(Locale.ROOT);
            if (low.contains("cancel") || low.contains("postpon")) continue;
            boolean finished = "post".equals(state) || type != null && type.optBoolean("completed")
                    || detail.matches("FT.*|AET|PEN.*");
            boolean started = !"pre".equals(state) && !detail.equals("Scheduled");
            JSONObject home = null, away = null;
            JSONArray competitors = comp.optJSONArray("competitors");
            for (int j = 0; competitors != null && j < competitors.length(); j++) {
                JSONObject c = competitors.getJSONObject(j);
                if ("home".equals(c.optString("homeAway"))) home = c;
                else if ("away".equals(c.optString("homeAway"))) away = c;
            }
            if (home == null || away == null) continue;
            JSONObject ht = home.optJSONObject("team"), at = away.optJSONObject("team");
            if (ht == null || at == null) continue;
            String hid = ht.optString("id"), aid = at.optString("id");
            String hName = HomeWidgets.clean(ht.optString("displayName"));
            String aName = HomeWidgets.clean(at.optString("displayName"));
            boolean oursHome = teamId.equals(hid) || !ourName.isEmpty() && ourName.equalsIgnoreCase(hName);
            boolean oursAway = teamId.equals(aid) || !ourName.isEmpty() && ourName.equalsIgnoreCase(aName);
            if (oursHome == oursAway) continue;   // our club must be on exactly one side
            JSONObject e = new JSONObject();
            e.put("idEvent", "espn-" + ev.optString("id"));
            e.put("strTimestamp", start);
            e.put("idHomeTeam", oursHome ? teamId : "espn-" + hid);
            e.put("idAwayTeam", oursAway ? teamId : "espn-" + aid);
            e.put("strHomeTeam", hName.isEmpty() ? ourName : hName);
            e.put("strAwayTeam", aName.isEmpty() ? ourName : aName);
            e.put("strHomeTeamBadge", oursHome ? ourBadge : badgeOf(ht));
            e.put("strAwayTeamBadge", oursAway ? ourBadge : badgeOf(at));
            e.put("strLeague", leagueOf(ev));
            e.put("boolFinished", finished);
            if (started) {
                String hs = score(home), as = score(away);
                if (!hs.isEmpty() && !as.isEmpty()) {
                    e.put("intHomeScore", hs);
                    e.put("intAwayScore", as);
                }
                if (!finished) {
                    String clock = liveClock(st);
                    if (!clock.isEmpty()) e.put("strLiveMinute", clock);
                }
            }
            out.put(e.optString("idEvent"), e);
        }
    }

    /** Competition name: on the team endpoints each event has "league"; the daily scoreboard has a season slug. */
    private static String leagueOf(JSONObject ev) {
        JSONObject league = ev.optJSONObject("league");
        String name = league == null ? "" : HomeWidgets.clean(league.optString("name"));
        if (!name.isEmpty()) return name;
        JSONObject season = ev.optJSONObject("season");
        Matcher m = Pattern.compile("^\\d{4}-\\d{2,4}-(.*)$").matcher(season == null ? ""
                : season.optString("slug"));
        if (!m.find()) return "";
        String[] words = m.group(1).split("-");
        StringBuilder out = new StringBuilder();
        for (String w : words) {
            if (w.isEmpty()) continue;
            if (out.length() > 0) out.append(' ');
            out.append(Character.toUpperCase(w.charAt(0))).append(w.substring(1));
        }
        return out.toString();
    }

    private static String badgeOf(JSONObject team) {
        String url = HomeWidgets.clean(team.optString("logo"));
        if (url.isEmpty()) {
            JSONArray logos = team.optJSONArray("logos");
            if (logos != null && logos.length() > 0) url = HomeWidgets.clean(logos.optJSONObject(0).optString("href"));
        }
        return url.startsWith("https://a.espncdn.com/") ? url : "";
    }

    private static String score(JSONObject competitor) {
        JSONObject s = competitor.optJSONObject("score");
        if (s == null) return "";
        String v = HomeWidgets.clean(s.optString("displayValue"));
        return v.isEmpty() ? HomeWidgets.clean(s.optString("value")) : v;
    }

    private static String liveClock(JSONObject status) {
        if (status == null) return "";
        Matcher m = Pattern.compile("(\\d+)").matcher(HomeWidgets.clean(status.optString("displayClock")));
        if (m.find()) {
            int min = Integer.parseInt(m.group(1));
            if (min > 0 && min < 200) return min + "'";
        }
        JSONObject type = status.optJSONObject("type");
        return type == null ? "" : HomeWidgets.clean(type.optString("shortDetail"));
    }

    /** Fallback when ESPN is unreachable: TheSportsDB's next and last match for this club. */
    private static String sportsDb(Context c, String teamName) throws Exception {
        JSONArray teams = new JSONObject(get(TSDB_API + "searchteams.php?t="
                + URLEncoder.encode(teamName.replace(' ', '_'), "UTF-8"), null, 1 << 20)).optJSONArray("teams");
        String id = "";
        for (int i = 0; teams != null && i < teams.length(); i++) {
            JSONObject t = teams.getJSONObject(i);
            if ("Soccer".equalsIgnoreCase(t.optString("strSport")) && t.optString("idTeam").matches("\\d+")) {
                id = t.optString("idTeam");
                break;
            }
        }
        if (id.isEmpty()) throw new Exception("Jadwal tidak bisa diambil");
        JSONArray next = new JSONObject(get(TSDB_API + "eventsnext.php?id=" + id, null, 1 << 20)).optJSONArray("events");
        JSONArray last = new JSONObject(get(TSDB_API + "eventslast.php?id=" + id, null, 1 << 20)).optJSONArray("results");
        List<JSONObject> out = new ArrayList<>();
        for (JSONArray list : new JSONArray[]{last, next}) {
            for (int i = 0; list != null && i < list.length(); i++) {
                JSONObject m = list.getJSONObject(i);
                Instant start = tsdbStart(m);
                if (start == null) continue;
                boolean home = id.equals(m.optString("idHomeTeam"));
                String state = HomeWidgets.clean(m.optString("strStatus"));
                boolean finished = state.equals("FT") || state.equals("AET") || state.equals("PEN")
                        || state.equalsIgnoreCase("Match Finished");
                JSONObject e = new JSONObject();
                e.put("idEvent", "tsdb-" + m.optString("idEvent"));
                e.put("strTimestamp", start.toString());
                e.put("idHomeTeam", home ? teamId(c) : "tsdb-" + m.optString("idHomeTeam"));
                e.put("idAwayTeam", home ? "tsdb-" + m.optString("idAwayTeam") : teamId(c));
                e.put("strHomeTeam", HomeWidgets.clean(m.optString("strHomeTeam")));
                e.put("strAwayTeam", HomeWidgets.clean(m.optString("strAwayTeam")));
                e.put("strHomeTeamBadge", HomeWidgets.clean(m.optString("strHomeTeamBadge")));
                e.put("strAwayTeamBadge", HomeWidgets.clean(m.optString("strAwayTeamBadge")));
                e.put("strLeague", HomeWidgets.clean(m.optString("strLeague")));
                e.put("boolFinished", finished);
                if (finished) {
                    e.put("intHomeScore", HomeWidgets.clean(m.optString("intHomeScore")));
                    e.put("intAwayScore", HomeWidgets.clean(m.optString("intAwayScore")));
                }
                out.add(e);
            }
        }
        if (out.isEmpty()) throw new Exception("Jadwal tidak bisa diambil");
        return wrap(out);
    }

    /** TheSportsDB's kick-off, in UTC. */
    private static Instant tsdbStart(JSONObject e) {
        try {
            String ts = HomeWidgets.clean(e.optString("strTimestamp"));
            if (!ts.isEmpty()) {
                if (ts.endsWith("Z")) return Instant.parse(ts);
                if (ts.contains("+")) return java.time.OffsetDateTime.parse(ts).toInstant();
                return LocalDateTime.parse(ts).toInstant(java.time.ZoneOffset.UTC);
            }
            String date = HomeWidgets.clean(e.optString("dateEvent"));
            String time = HomeWidgets.clean(e.optString("strTime"));
            if (date.isEmpty() || time.isEmpty()) return null;
            return LocalDateTime.parse(date + "T" + (time.length() > 8 ? time.substring(0, 8) : time))
                    .toInstant(java.time.ZoneOffset.UTC);
        } catch (RuntimeException ex) {
            return null;
        }
    }

    // ---- FotMob -----------------------------------------------------------------------------------

    private static String fotmob(String teamId) throws Exception {
        JSONObject team;
        try {
            team = new JSONObject(get(FOTMOB_API + "teams?id=" + teamId + "&ccode3=IDN", null, 4 << 20));
        } catch (Exception e) {
            throw new Exception("FotMob tidak bisa dihubungi");
        }
        JSONObject fixtures = team.optJSONObject("fixtures");
        JSONObject all = fixtures == null ? null : fixtures.optJSONObject("allFixtures");
        JSONArray list = all == null ? null : all.optJSONArray("fixtures");
        if (list == null) throw new Exception("FotMob tidak memberi jadwal untuk tim ini");
        Instant since = Instant.now().minus(Duration.ofHours(36));
        List<JSONObject> out = new ArrayList<>();
        for (int i = 0; i < list.length(); i++) {
            JSONObject m = list.getJSONObject(i);
            JSONObject status = m.optJSONObject("status");
            JSONObject home = m.optJSONObject("home");
            JSONObject away = m.optJSONObject("away");
            if (status == null || home == null || away == null || status.optBoolean("cancelled")) continue;
            Instant start;
            try {
                start = Instant.parse(status.optString("utcTime"));
            } catch (RuntimeException e) {
                continue;
            }
            if (start.isBefore(since)) continue;
            JSONObject e = new JSONObject();
            e.put("idEvent", "fm-" + m.optString("id"));
            e.put("strTimestamp", start.toString());
            String homeId = home.optString("id");
            String awayId = away.optString("id");
            e.put("idHomeTeam", homeId.equals(teamId) ? teamId : "fm-" + homeId);
            e.put("idAwayTeam", awayId.equals(teamId) ? teamId : "fm-" + awayId);
            e.put("strHomeTeam", home.optString("name"));
            e.put("strAwayTeam", away.optString("name"));
            e.put("strHomeTeamBadge", badge(homeId));
            e.put("strAwayTeamBadge", badge(awayId));
            JSONObject tournament = m.optJSONObject("tournament");
            e.put("strLeague", tournament == null ? "" : tournament.optString("name"));
            if (status.optBoolean("started")) {
                String[] score = status.optString("scoreStr").split("-");
                if (score.length == 2) {
                    e.put("intHomeScore", score[0].trim());
                    e.put("intAwayScore", score[1].trim());
                } else {
                    e.put("intHomeScore", home.optString("score"));
                    e.put("intAwayScore", away.optString("score"));
                }
                // The score card shows the clock next to the score, and trusts FotMob's own finished flag
                // so a match in extra time is still followed rather than frozen an hour and a half in.
                JSONObject liveTime = status.optJSONObject("liveTime");
                String minute = liveTime == null ? "" : liveTime.optString("short").trim();
                if (!minute.isEmpty()) e.put("strLiveMinute", minute);
                e.put("boolFinished", status.optBoolean("finished"));
            }
            out.add(e);
            if (out.size() >= 12) break;
        }
        return wrap(out);
    }

    /** Teams whose name matches {@code term} on the chosen source: {id, name, league} each. */
    static List<String[]> searchTeams(Context c, String term) throws Exception {
        return ESPN.equals(source(c)) ? searchEspn(term) : searchTeams(term);
    }

    /** Teams whose name matches {@code term} on ESPN: {id, name, league} each. */
    private static List<String[]> searchEspn(String term) throws Exception {
        String url = ESPN_SEARCH + "query=" + URLEncoder.encode(term, "UTF-8").replace("+", "%20")
                + "&limit=20&region=us&lang=en&contentorigin=espn&sport=soccer";
        JSONArray results = new JSONObject(get(url, null, 2 << 20)).optJSONArray("results");
        List<String[]> out = new ArrayList<>();
        for (int g = 0; results != null && g < results.length(); g++) {
            JSONObject group = results.getJSONObject(g);
            if (!"team".equals(group.optString("type"))) continue;
            JSONArray contents = group.optJSONArray("contents");
            for (int i = 0; contents != null && i < contents.length() && out.size() < 12; i++) {
                JSONObject t = contents.getJSONObject(i);
                Matcher id = Pattern.compile("t:(\\d+)$").matcher(t.optString("uid"));
                if (!id.find()) continue;
                String name = HomeWidgets.clean(t.optString("displayName"));
                boolean seen = false;
                for (String[] row : out) seen |= row[0].equals(id.group(1));
                if (!seen && !name.isEmpty()) {
                    out.add(new String[]{id.group(1), name, HomeWidgets.clean(t.optString("subtitle"))});
                }
            }
        }
        if (out.isEmpty()) throw new Exception("ESPN tidak menemukan tim");
        return out;
    }

    /** Teams whose name matches {@code term} on FotMob: {id, name, league} each. */
    static List<String[]> searchTeams(String term) throws Exception {
        String url = FOTMOB_API + "search/suggest?term=" + URLEncoder.encode(term, "UTF-8").replace("+", "%20");
        JSONArray groups = new JSONArray(get(url, null, 1 << 20));
        List<String[]> out = new ArrayList<>();
        for (int g = 0; g < groups.length(); g++) {
            JSONArray suggestions = groups.getJSONObject(g).optJSONArray("suggestions");
            for (int i = 0; suggestions != null && i < suggestions.length(); i++) {
                JSONObject s = suggestions.getJSONObject(i);
                if (!"team".equals(s.optString("type"))) continue;
                String id = s.optString("id");
                boolean seen = false;
                for (String[] t : out) seen |= t[0].equals(id);
                if (!seen && id.matches("\\d+")) out.add(new String[]{id, s.optString("name"), s.optString("leagueName")});
            }
        }
        return out;
    }

    // ---- Gemini -----------------------------------------------------------------------------------

    private static String gemini(Context c, String teamId, String teamName) throws Exception {
        SharedPreferences p = prefs(c);
        String key = p.getString(PREF_GEMINI_KEY, "");
        if (key.isEmpty()) throw new Exception("Key Gemini belum dimasukkan");
        String model = p.getString(PREF_GEMINI_MODEL, DEFAULT_MODEL);
        LocalDate today = LocalDate.now(WIB);
        String league = teamLeague(c);
        String prompt = "You are a football fixtures lookup. Use Google Search to find the official schedule.\n"
                + "Club: \"" + teamName + "\"" + (league.isEmpty() ? "" : " (" + league + ")") + ".\n"
                + "Today in Indonesia (Asia/Jakarta, WIB) is "
                + today.format(DateTimeFormatter.ofPattern("yyyy-MM-dd, EEEE", Locale.ENGLISH)) + ".\n"
                + "Task: list this club's next 5 official matches from today onward, in all competitions "
                + "(league, domestic cup, AFC competitions, ASEAN Club Championship / Shopee Cup). "
                + "Also include a match played today, if any, with its final score.\n"
                + "Rules:\n"
                + "- Only include matches you found in the search results with a confirmed date. Never guess or invent.\n"
                + "- Kick-off time in WIB (UTC+7), 24-hour \"HH:MM\"; use \"\" if it is not announced yet.\n"
                + "- Reply with ONLY a JSON array, no markdown and no other text. Each item:\n"
                + "{\"date\":\"YYYY-MM-DD\",\"time\":\"HH:MM\",\"competition\":\"...\",\"home\":\"...\",\"away\":\"...\",\"score\":\"\"}\n"
                + "- \"score\" only for a finished match, as \"home-away\" like \"2-0\"; otherwise \"\".\n"
                + "- If you cannot find reliable fixtures, reply [].";
        JSONObject body = new JSONObject()
                .put("contents", new JSONArray().put(new JSONObject().put("role", "user")
                        .put("parts", new JSONArray().put(new JSONObject().put("text", prompt)))))
                .put("tools", new JSONArray().put(new JSONObject().put("google_search", new JSONObject())))
                .put("generationConfig", new JSONObject().put("temperature", 0));
        String reply;
        try {
            reply = post(GEMINI_API + "models/" + model + ":generateContent", body.toString(), key);
        } catch (HttpError e) {
            throw new Exception(geminiError(e.code));
        } catch (Exception e) {
            throw new Exception("Gemini tidak bisa dihubungi");
        }
        StringBuilder text = new StringBuilder();
        JSONArray candidates = new JSONObject(reply).optJSONArray("candidates");
        if (candidates != null && candidates.length() > 0) {
            JSONObject content = candidates.getJSONObject(0).optJSONObject("content");
            JSONArray parts = content == null ? null : content.optJSONArray("parts");
            for (int i = 0; parts != null && i < parts.length(); i++) text.append(parts.getJSONObject(i).optString("text"));
        }
        JSONArray items = jsonArray(text.toString());
        if (items == null) throw new Exception("Jawaban Gemini tidak terbaca");

        // Check every line before it is kept: a real date in range, the club on one side.
        String token = keyWord(teamName);
        List<JSONObject> out = new ArrayList<>();
        for (int i = 0; i < items.length() && out.size() < 6; i++) {
            JSONObject it = items.optJSONObject(i);
            if (it == null) continue;
            LocalDate date;
            try {
                date = LocalDate.parse(it.optString("date").trim());
            } catch (RuntimeException e) {
                continue;
            }
            if (date.isBefore(today.minusDays(1)) || date.isAfter(today.plusDays(120))) continue;
            String home = HomeWidgets.clean(it.optString("home"));
            String away = HomeWidgets.clean(it.optString("away"));
            boolean ourHome = plain(home).contains(token);
            boolean ourAway = plain(away).contains(token);
            if (ourHome == ourAway || home.isEmpty() || away.isEmpty()) continue;   // the club must be on exactly one side
            String time = it.optString("time").trim();
            boolean noTime = !time.matches("\\d{1,2}[:.]\\d{2}");
            LocalTime t = noTime ? LocalTime.NOON : LocalTime.parse(pad(time.replace('.', ':')));
            Instant start = LocalDateTime.of(date, t).atZone(WIB).toInstant();
            JSONObject e = new JSONObject();
            e.put("idEvent", "ai-" + date + "-" + plain(ourHome ? away : home));
            e.put("strTimestamp", start.toString());
            e.put("noTime", noTime);
            e.put("idHomeTeam", ourHome ? teamId : "ai-home");
            e.put("idAwayTeam", ourAway ? teamId : "ai-away");
            e.put("strHomeTeam", ourHome ? teamName : home);
            e.put("strAwayTeam", ourAway ? teamName : away);
            e.put("strHomeTeamBadge", ourHome ? badge(teamId) : logoFor(c, home));
            e.put("strAwayTeamBadge", ourAway ? badge(teamId) : logoFor(c, away));
            e.put("strLeague", HomeWidgets.clean(it.optString("competition")));
            Matcher score = Pattern.compile("^\\s*(\\d+)\\s*[-:]\\s*(\\d+)\\s*$").matcher(it.optString("score"));
            if (score.matches()) {
                e.put("intHomeScore", score.group(1));
                e.put("intAwayScore", score.group(2));
            }
            out.add(e);
        }
        Collections.sort(out, (a, b) -> a.optString("strTimestamp").compareTo(b.optString("strTimestamp")));
        return wrap(out);
    }

    private static String pad(String hhmm) {
        return hhmm.length() == 4 ? "0" + hhmm : hhmm;
    }

    private static String geminiError(int code) {
        if (code == 400 || code == 401 || code == 403) return "Key Gemini ditolak (salah atau dicabut)";
        if (code == 404) return "Model Gemini tidak tersedia; masukkan ulang key";
        if (code == 429) return "Kuota gratis Gemini habis, dicoba lagi nanti";
        return "Gemini error " + code;
    }

    /**
     * Checks a key and picks the newest Flash model it may use. Returns the model name, or throws with a
     * message for the person.
     */
    static String checkKey(String key) throws Exception {
        String reply;
        try {
            reply = get(GEMINI_API + "models?pageSize=200", key, 2 << 20);
        } catch (HttpError e) {
            throw new Exception(geminiError(e.code));
        } catch (Exception e) {
            throw new Exception("Gemini tidak bisa dihubungi. Cek internet.");
        }
        JSONArray models = new JSONObject(reply).optJSONArray("models");
        String best = null;
        double bestVersion = -1;
        Pattern version = Pattern.compile("gemini-(\\d+(?:\\.\\d+)?)-flash$");
        for (int i = 0; models != null && i < models.length(); i++) {
            JSONObject m = models.getJSONObject(i);
            String name = m.optString("name").replace("models/", "");
            JSONArray methods = m.optJSONArray("supportedGenerationMethods");
            if (methods == null || !methods.toString().contains("generateContent")) continue;
            Matcher v = version.matcher(name);
            if (!v.find()) continue;
            double ver = Double.parseDouble(v.group(1));
            if (ver > bestVersion) {
                bestVersion = ver;
                best = name;
            }
        }
        return best != null ? best : DEFAULT_MODEL;
    }

    /** An opponent's badge for the Gemini source, looked up once per name on FotMob and remembered. */
    private static String logoFor(Context c, String name) {
        SharedPreferences p = prefs(c);
        String k = plain(name);
        try {
            JSONObject cache = new JSONObject(p.getString(PREF_LOGOS, "{}"));
            if (cache.has(k)) return cache.optString(k);
            String logo = "";
            try {
                List<String[]> teams = searchTeams(name);
                if (!teams.isEmpty()) logo = badge(teams.get(0)[0]);
            } catch (Exception ignored) {
                return "";   // try again next time
            }
            cache.put(k, logo);
            p.edit().putString(PREF_LOGOS, cache.toString()).apply();
            return logo;
        } catch (Exception e) {
            return "";
        }
    }

    // ---- helpers ----------------------------------------------------------------------------------

    private static String wrap(List<JSONObject> events) throws Exception {
        JSONArray a = new JSONArray();
        for (JSONObject e : events) a.put(e);
        return new JSONObject().put("events", a).toString();
    }

    /** The first JSON array in a model's reply (it may come wrapped in a code fence or a sentence). */
    private static JSONArray jsonArray(String text) {
        int start = text.indexOf('[');
        int end = text.lastIndexOf(']');
        if (start < 0 || end <= start) return null;
        try {
            return new JSONArray(text.substring(start, end + 1));
        } catch (Exception e) {
            return null;
        }
    }

    static String plain(String s) {
        return java.text.Normalizer.normalize(s == null ? "" : s, java.text.Normalizer.Form.NFD)
                .replaceAll("\\p{M}", "").toLowerCase(Locale.ROOT).replaceAll("[^a-z0-9]", "");
    }

    /** The word of a club's name most likely to appear in any spelling of it: its longest word. */
    private static String keyWord(String team) {
        String best = "";
        for (String w : team.split("[^\\p{L}\\p{N}]+")) {
            String p = plain(w);
            if (p.equals("fc") || p.equals("club") || p.equals("united")) continue;
            if (p.length() > best.length()) best = p;
        }
        return best.isEmpty() ? plain(team) : best;
    }

    static final class HttpError extends Exception {
        final int code;

        HttpError(int code) {
            super("HTTP " + code);
            this.code = code;
        }
    }

    private static String get(String url, String geminiKey, int limit) throws Exception {
        HttpURLConnection c = (HttpURLConnection) new URL(url).openConnection();
        c.setConnectTimeout(10_000);
        c.setReadTimeout(30_000);
        c.setRequestProperty("User-Agent", "Mozilla/5.0 (Linux; Android 12) cleanyourtv-home-widgets");
        if (geminiKey != null) c.setRequestProperty("x-goog-api-key", geminiKey);
        return read(c, limit);
    }

    private static String post(String url, String body, String geminiKey) throws Exception {
        HttpURLConnection c = (HttpURLConnection) new URL(url).openConnection();
        c.setConnectTimeout(10_000);
        c.setReadTimeout(90_000);   // a search-grounded answer can take a while
        c.setRequestMethod("POST");
        c.setDoOutput(true);
        c.setRequestProperty("Content-Type", "application/json");
        c.setRequestProperty("x-goog-api-key", geminiKey);
        try (OutputStream out = c.getOutputStream()) {
            out.write(body.getBytes(StandardCharsets.UTF_8));
        }
        return read(c, 2 << 20);
    }

    private static String read(HttpURLConnection c, int limit) throws Exception {
        try {
            int code = c.getResponseCode();
            if (code != 200) throw new HttpError(code);
            try (InputStream in = c.getInputStream()) {
                ByteArrayOutputStream buf = new ByteArrayOutputStream();
                byte[] b = new byte[16384];
                int n;
                while ((n = in.read(b)) > 0) {
                    buf.write(b, 0, n);
                    if (buf.size() > limit) throw new java.io.IOException("reply too large");
                }
                return new String(buf.toByteArray(), StandardCharsets.UTF_8);
            }
        } finally {
            c.disconnect();
        }
    }
}

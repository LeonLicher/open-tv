package tv.fred.smart;

import java.time.*;
import java.time.format.DateTimeFormatter;
import java.util.*;
import java.util.concurrent.*;
import org.json.*;
import static tv.fred.smart.Library.*;

final class Fixtures {
    static final String[] FILTERS = {"All sports", "Bundesliga", "2. Bundesliga", "Champions League",
        "DFB-Pokal", "Premier League", "Darts"};
    private static final String[] CODES = {"ger.1", "ger.2", "uefa.champions", "ger.dfb_pokal", "eng.1"};
    private record Day(long fetched, List<Game> games) {}
    record Result(List<Game> games, int failures) {}
    private final Map<String,Day> days = new HashMap<>();

    private static Team team(JSONArray teams, String side) throws JSONException {
        for (int i=0; i<teams.length(); i++) {
            JSONObject t = teams.getJSONObject(i);
            if (!side.equals(t.optString("homeAway"))) continue;
            JSONObject c = t.getJSONObject("team");
            String name = c.getString("displayName").trim(), logo = c.optString("logo");
            if (name.isEmpty() || name.equals("TBD")) return null;
            return Team.make(name, c.optString("shortDisplayName", name),
                logo.startsWith("https://a.espncdn.com/i/teamlogos/") ? logo : "");
        }
        return null;
    }

    static List<Game> parse(JSONObject data, String league) throws JSONException {
        JSONArray events = data.getJSONArray("events");
        List<Game> games = new ArrayList<>();
        for (int i=0; i<events.length(); i++) {
            try {
                JSONObject event = events.getJSONObject(i);
                JSONObject status = event.getJSONObject("status").getJSONObject("type");
                boolean live = "in".equals(status.optString("state"));
                if (!live && !("pre".equals(status.optString("state")) &&
                        "STATUS_SCHEDULED".equals(status.optString("name")))) continue;
                long start = OffsetDateTime.parse(event.getString("date")).toEpochSecond();
                JSONObject competition = event.getJSONArray("competitions").getJSONObject(0);
                JSONObject venue = competition.optJSONObject("venue");
                JSONArray teams = competition.getJSONArray("competitors");
                Team home = team(teams, "home"), away = team(teams, "away");
                if (home != null && away != null)
                    games.add(new Game(event.getString("id"),league,start,live,home,away,
                        venue == null ? "" : venue.optString("fullName")));
            } catch (JSONException | DateTimeException ignored) { /* skip incomplete fixtures */ }
        }
        return games;
    }

    Result fetch(ExecutorService pool, boolean force) {
        long now = Instant.now().getEpochSecond();
        LocalDate today = LocalDate.now(ZoneId.of("Europe/Berlin"));
        Set<String> keys = new HashSet<>();
        Map<String,Future<Day>> pending = new HashMap<>();
        for (int d=0; d<3; d++) {
            String date = today.plusDays(d).format(DateTimeFormatter.BASIC_ISO_DATE);
            for (int i=0; i<CODES.length; i++) {
                String key = CODES[i] + "/scoreboard?dates=" + date;
                keys.add(key);
                Day day = days.get(key);
                boolean active = day != null && day.games.stream().anyMatch(g ->
                    g.live() || (g.start() > now-10800 && g.start() <= now+600));
                if (day != null && now-day.fetched < (force ? 15 : active ? 50 : 900)) continue;
                String league = FILTERS[i+1];
                pending.put(key,pool.submit(() -> new Day(now, parse(Feeds.object(
                    "https://site.api.espn.com/apis/site/v2/sports/soccer/" + key),league))));
            }
        }
        int failures = 0;
        days.keySet().retainAll(keys);
        for (String key : pending.keySet()) {
            try { days.put(key,pending.get(key).get()); }
            catch (InterruptedException stopped) { Thread.currentThread().interrupt(); break; }
            catch (ExecutionException unavailable) { failures++; }
        }
        Map<String,Game> games = new HashMap<>();
        for (Day d : days.values()) for (Game g : d.games) {
            if (g.start() > now-(g.live() ? 14400 : 600)) games.put(g.id(),g);
        }
        return new Result(new ArrayList<>(games.values()), failures);
    }
}

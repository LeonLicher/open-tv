package tv.fred.smart;

import android.util.JsonReader;
import android.util.JsonToken;
import android.util.Xml;
import java.io.*;
import java.net.*;
import java.nio.charset.StandardCharsets;
import java.util.*;
import java.util.regex.*;
import java.util.zip.GZIPInputStream;
import org.json.*;
import static tv.fred.smart.Library.*;

final class Feeds {
    record Source(String id, String label, String url, String user, String pass, String xml) {
        Source {
            // Apply this on both form submission and reloading older saved sources.
            if (!user.isEmpty()) url = xtreamBase(url);
        }

        boolean xtream() { return !user.isEmpty(); }
        String api(String action) {
            return url + (action.equals("xml") ? "/xmltv.php" : "/player_api.php") +
                "?username=" + encode(user) + "&password=" + encode(pass) +
                (action.equals("xml") ? "" : "&action=" + action);
        }
        String stream(String id) { return url + "/live/" + encode(user) + "/" + encode(pass) + "/" + id + ".ts"; }
        String guide() { return xtream() ? api("xml") : xml; }
        JSONObject json() throws JSONException {
            return new JSONObject().put("id",id).put("name",label).put("url",url)
                .put("user",user).put("pass",pass).put("xml",xml);
        }
        static Source read(JSONObject o) throws JSONException {
            return new Source(o.getString("id"), o.getString("name"), o.getString("url"),
                o.getString("user"), o.getString("pass"), o.getString("xml"));
        }
    }

    static String xtreamBase(String address) {
        // Credentials come from the separate login fields. Leave any subdirectory intact.
        return address.trim().split("[?#]",2)[0].replaceFirst("/+$","")
            .replaceFirst("(?i)/player_api\\.php$","").replaceFirst("/+$","");
    }

    static final class HttpError extends IOException {
        final int status;
        HttpError(int status) { this.status=status; }
    }

    // Never display raw network exceptions, which may contain a login URL.
    static String failure(Exception error) {
        if (error instanceof HttpError response) {
            return switch (response.status) {
                case 401,403 -> "Access denied. Check login or provider restrictions.";
                case 404 -> "Address not found. Check the server URL.";
                case 429 -> "Too many requests. Try again later.";
                default -> "Server returned HTTP " + response.status + ".";
            };
        }
        if (error instanceof UnknownHostException) return "Server name not found. Check the address and network.";
        if (error instanceof SocketTimeoutException) return "Server timed out. Try refreshing.";
        if (error instanceof ConnectException) return "Cannot connect. Check the server and port.";
        if (error instanceof javax.net.ssl.SSLException) return "Secure connection failed. Check HTTPS and the box clock.";
        if (error instanceof IllegalStateException || error instanceof android.util.MalformedJsonException)
            return "Unexpected reply. Check source type, address and login.";
        if (error instanceof NoSuchElementException) return "No live channels returned. Check the source and login.";
        return "Could not read the source. Check your connection and refresh.";
    }

    static String encode(String text) {
        try { return URLEncoder.encode(text, "UTF-8").replace("+", "%20"); }
        catch (UnsupportedEncodingException impossible) { throw new AssertionError(impossible); }
    }

    static boolean http(String url) {
        try {
            URL parsed = new URL(url);
            return !parsed.getHost().isEmpty() && parsed.getProtocol().matches("https?");
        } catch (MalformedURLException e) { return false; }
    }

    static InputStream open(String url) throws IOException { return open(url, 8000, 15000); }

    // HttpURLConnection requests gzip and unpacks it transparently.
    static InputStream open(String url, int connect, int read) throws IOException {
        if (!http(url)) throw new IOException();
        HttpURLConnection conn = (HttpURLConnection) new URL(url).openConnection();
        conn.setConnectTimeout(connect);
        conn.setReadTimeout(read);
        conn.setRequestProperty("User-Agent","Fred TV");
        int status = conn.getResponseCode();
        if (status < 200 || status >= 300) {
            conn.disconnect();
            throw new HttpError(status);
        }
        BufferedInputStream in = new BufferedInputStream(conn.getInputStream());
        in.mark(2);
        boolean gz = in.read() == 31 && in.read() == 139;
        in.reset();
        return gz ? new GZIPInputStream(in) : in;
    }

    static byte[] read(String url, int limit) throws IOException { return read(open(url), limit); }

    static byte[] read(InputStream input, int limit) throws IOException {
        try (InputStream in = input; ByteArrayOutputStream data = new ByteArrayOutputStream()) {
            byte[] buf = new byte[8192];
            int n;
            while ((n = in.read(buf)) != -1) {
                if (data.size() + n > limit) throw new IOException();
                data.write(buf, 0, n);
            }
            return data.toByteArray();
        }
    }

    static JSONObject object(String url) throws Exception {
        return new JSONObject(new String(read(url, 4_000_000), StandardCharsets.UTF_8));
    }

    // Stream the array to keep large providers within the TV's heap budget.
    interface Row { void accept(Map<String,String> values); }
    private static void rows(String url, Row row) throws IOException {
        try (JsonReader r = new JsonReader(new InputStreamReader(open(url), StandardCharsets.UTF_8))) {
            r.beginArray();
            while (r.hasNext()) {
                if (Thread.currentThread().isInterrupted()) throw new InterruptedIOException();
                r.beginObject();
                Map<String,String> fields = new HashMap<>();
                while (r.hasNext()) {
                    String name = r.nextName();
                    if (r.peek() == JsonToken.STRING || r.peek() == JsonToken.NUMBER)
                        fields.put(name, r.nextString());
                    else r.skipValue();
                }
                r.endObject();
                row.accept(fields);
            }
            r.endArray();
        }
    }

    static List<Channel> channels(Source s) throws IOException {
        if (!s.xtream()) return playlist(s, open(s.url));
        List<Channel> list = new ArrayList<>();
        Map<String,String> categories = new HashMap<>();
        try {
            rows(s.api("get_live_categories"), r -> categories.put(r.get("category_id"), r.get("category_name")));
        } catch (IOException | IllegalStateException ignored) { /* categories are optional */ }
        rows(s.api("get_live_streams"), r -> {
            String id = r.get("stream_id"), name = r.get("name");
            if (id != null && id.matches("[0-9]+") && name != null && !name.isEmpty())
                list.add(Channel.create(s.id, id, name, Objects.toString(categories.get(r.get("category_id")), "Other"),
                    s.stream(id), r.getOrDefault("epg_channel_id",""), "1".equals(r.get("tv_archive"))));
        });
        return list;
    }

    private static final Pattern ATTR = Pattern.compile("([\\w-]+)=\"([^\"]*)\"");
    static List<Channel> playlist(Source s, InputStream input) throws IOException {
        List<Channel> result = new ArrayList<>();
        try (BufferedReader r = new BufferedReader(new InputStreamReader(input, StandardCharsets.UTF_8))) {
            String name = "", id = "", category = "Other", line;
            while ((line = r.readLine()) != null) {
                line = line.trim();
                if (line.startsWith("#EXTINF")) {
                    int comma = line.indexOf(',');
                    Matcher attributes = ATTR.matcher(line);
                    while (attributes.find()) {
                        if (attributes.group(1).equals("tvg-id")) id = attributes.group(2);
                        if (attributes.group(1).equals("group-title")) category = attributes.group(2);
                        if (attributes.group(1).equals("tvg-name")) name = attributes.group(2);
                        if (comma >= attributes.start() && comma < attributes.end()) comma = line.indexOf(',',attributes.end());
                    }
                    if (comma >= 0 && comma < line.length()-1) name = line.substring(comma+1).trim();
                } else if (line.startsWith("#EXTGRP:")) category = line.substring(8).trim();
                else if (http(line)) {
                    String key = UUID.nameUUIDFromBytes(line.getBytes(StandardCharsets.UTF_8)).toString();
                    result.add(Channel.create(s.id, key, name.isEmpty() ? "Stream " + (result.size()+1) : name,
                        category, line, id, false));
                    name = id = "";
                    category = "Other";
                }
            }
        }
        return result;
    }

    static Map<String,List<Show>> guide(Source s, List<Channel> channels) throws Exception {
        Set<String> ids = new HashSet<>();
        for (Channel c : channels) if (!c.guide().isEmpty()) ids.add(c.guide());
        if (ids.isEmpty() || s.guide().isEmpty()) return Collections.emptyMap();
        try (InputStream in = open(s.guide())) {
            return Guide.map(channels, Guide.parse(Xml.newPullParser(), in, ids, System.currentTimeMillis()/1000));
        }
    }

    static Show shortGuide(Source source, Channel channel, long now) throws Exception {
        JSONArray items = object(source.api("get_short_epg") + "&stream_id=" + channel.id()).optJSONArray("epg_listings");
        if (items == null) return null;
        for (int i=0; i<items.length(); i++) {
            JSONObject item = items.getJSONObject(i);
            long start = item.optLong("start_timestamp"), end = item.optLong("stop_timestamp");
            if (start <= now && end > now) {
                String title = new String(Base64.getDecoder().decode(item.getString("title")), StandardCharsets.UTF_8);
                return new Show(title, lower(title), start, end);
            }
        }
        return null;
    }

    private static final Pattern SPORTS = Pattern.compile(
        "^(?:DE\\s*[:|]|\\[(?:[^\\]]+ )?DE\\])[^-]*\\b(?:SKY SPORT|DAZN|SPORT ?1|EUROSPORT|MAGENTA SPORT|RTL\\+? SPORT|DYN|SPORTDIGITAL)\\b",
        Pattern.CASE_INSENSITIVE);
    private static final Pattern TAGS = Pattern.compile("\\b(?:VIP|\\|?WOW\\|?)\\s*", Pattern.CASE_INSENSITIVE);

    /**
     * Schedules of German sports channels straight from the Xtream API, one request per
     * channel; quality variants share a schedule. Variants carry schedules of different
     * lengths (one to seven days): stop trying once one reaches {@code reach} seconds ahead.
     */
    static Map<String,List<Show>> sports(Source s, List<Channel> channels, long reach) throws InterruptedException {
        if (!s.xtream()) return Collections.emptyMap();
        Map<String,List<Channel>> groups = new LinkedHashMap<>();
        for (Channel c : channels) if (SPORTS.matcher(c.name()).find())
            groups.computeIfAbsent(lower(TAGS.matcher(c.base()).replaceAll("")).trim(), k -> new ArrayList<>()).add(c);
        long now = System.currentTimeMillis() / 1000;
        int tries = reach > 86400 ? 12 : 3;
        List<List<Channel>> todo = new ArrayList<>(groups.values()).subList(0, Math.min(300, groups.size()));
        java.util.concurrent.ExecutorService pool = java.util.concurrent.Executors.newFixedThreadPool(8);
        try {
            List<java.util.concurrent.Future<List<Show>>> jobs = new ArrayList<>();
            for (List<Channel> group : todo) jobs.add(pool.submit(() -> {
                List<Show> best = Collections.emptyList();
                long reached = 0;
                for (Channel c : group.subList(0, Math.min(tries, group.size()))) {
                    List<Show> shows;
                    try {
                        String url = s.api("get_simple_data_table") + "&stream_id=" + encode(c.id());
                        shows = listings(new JSONObject(new String(read(open(url, 4000, 4000), 4_000_000), StandardCharsets.UTF_8)), now);
                    } catch (Exception unavailable) { continue; }
                    long last = shows.isEmpty() ? 0 : shows.get(shows.size() - 1).stop();
                    if (last > reached) { reached = last; best = shows; }
                    if (last >= now + reach) break;
                }
                return best;
            }));
            Map<String,List<Show>> result = new HashMap<>();
            for (int i = 0; i < jobs.size(); i++) {
                List<Show> shows;
                try { shows = jobs.get(i).get(); }
                catch (java.util.concurrent.ExecutionException failed) { continue; }
                if (!shows.isEmpty()) for (Channel c : todo.get(i)) result.put(c.key(), shows);
            }
            return result;
        } finally { pool.shutdownNow(); }
    }

    static List<Show> listings(JSONObject body, long now) {
        JSONArray items = body.optJSONArray("epg_listings");
        List<Show> shows = new ArrayList<>();
        if (items == null) return shows;
        for (int i = 0; i < items.length(); i++) {
            JSONObject item = items.optJSONObject(i);
            if (item == null) continue;
            String title = decode(item.optString("title")).trim(), text = decode(item.optString("description"));
            long start = item.optLong("start_timestamp"), stop = item.optLong("stop_timestamp");
            if (title.isEmpty() || start <= 0 || stop <= now || start >= now + 8 * 86400) continue;
            shows.add(new Show(title, lower(title + " " + text.substring(0, Math.min(1024, text.length()))), start, stop));
        }
        shows.sort(Comparator.comparingLong(Show::start));
        return shows;
    }

    private static String decode(String text) {
        try { return new String(Base64.getDecoder().decode(text.trim()), StandardCharsets.UTF_8); }
        catch (IllegalArgumentException plain) { return text; }
    }
}

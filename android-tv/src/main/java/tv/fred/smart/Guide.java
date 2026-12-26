package tv.fred.smart;

import java.io.*;
import java.time.*;
import java.time.format.DateTimeFormatter;
import java.util.*;
import org.xmlpull.v1.*;
import static tv.fred.smart.Library.*;

final class Guide {
    private static final DateTimeFormatter DATE = DateTimeFormatter.ofPattern("uuuuMMddHHmmss", Locale.ROOT);
    static long timestamp(String value) {
        try {
            String[] parts = value.trim().split("\\s+");
            ZoneOffset zone = parts.length == 1 ? ZoneOffset.UTC : ZoneOffset.of(parts[1]);
            return LocalDateTime.parse(parts[0], DATE).toEpochSecond(zone);
        } catch (RuntimeException invalid) { return 0; }
    }

    // One listing per guide ID, even when dozens of streams share the same schedule.
    static Map<String,List<Show>> parse(XmlPullParser xml, InputStream input, Set<String> ids, long now)
            throws IOException, XmlPullParserException {
        if (xml.getFeature(XmlPullParser.FEATURE_PROCESS_DOCDECL))
            xml.setFeature(XmlPullParser.FEATURE_PROCESS_DOCDECL, false);
        xml.setInput(input, null);
        Map<String,List<Show>> shows = new HashMap<>();
        String id = null, title = "", sub = "", desc = "";
        long start = 0, stop = 0;
        for (int type = xml.next(); type != XmlPullParser.END_DOCUMENT; type = xml.next()) {
            if (Thread.currentThread().isInterrupted()) throw new InterruptedIOException();
            String tag = xml.getName();
            if (type == XmlPullParser.START_TAG) {
                if ("programme".equals(tag)) {
                    String channel = xml.getAttributeValue(null, "channel");
                    if (!ids.contains(channel)) continue;
                    start = timestamp(xml.getAttributeValue(null, "start"));
                    stop = timestamp(xml.getAttributeValue(null, "stop"));
                    if (start > 0 && start < stop && stop > now && start <= now + 72*3600) {
                        id = channel;
                        title = sub = desc = "";
                    }
                } else if (id != null) {
                    if ("title".equals(tag) && title.isEmpty()) title = xml.nextText().trim();
                    if ("sub-title".equals(tag) && sub.isEmpty()) sub = xml.nextText().trim();
                    if ("desc".equals(tag) && desc.isEmpty() &&
                        (start <= now + 7200 || (start <= now + LOOKAHEAD && football(title)))) {
                        String text = xml.nextText();
                        desc = text.substring(0, Math.min(1024, text.length()));
                    }
                }
            } else if (type == XmlPullParser.END_TAG && "programme".equals(tag) && id != null) {
                if (!title.isEmpty()) {
                    if (!sub.isEmpty() && !title.contains(sub)) title += " – " + sub;
                    // Keep the longer schedule only for darts and football, without loading days of descriptions.
                    if (start <= now + 7200 || darts(title) || (start <= now + LOOKAHEAD && football(title))) {
                        shows.computeIfAbsent(id, k -> new ArrayList<>())
                            .add(new Show(title, lower(title + " " + desc), start, stop));
                    }
                }
                id = null;
            }
        }
        return shows;
    }

    private static final java.util.regex.Pattern FOOTBALL = java.util.regex.Pattern.compile(
        "\\b(?:pl|bl|bundesliga|konferenz|fu(?:ß|ss)ball|football|soccer|champions league|ucl|dfb-pokal|premier league)\\b",
        java.util.regex.Pattern.CASE_INSENSITIVE | java.util.regex.Pattern.UNICODE_CASE);
    static boolean football(String title) { return FOOTBALL.matcher(title).find(); }

    static Map<String,List<Show>> map(List<Channel> channels, Map<String,List<Show>> shows) {
        Map<String,List<Show>> result = new HashMap<>(), siblings = new HashMap<>();
        for (Channel c : channels) {
            List<Show> schedule = shows.get(c.guide());
            if (schedule != null) {
                result.put(c.key(), schedule);
                siblings.putIfAbsent(c.group(), schedule);
            }
        }
        for (Channel c : channels) {
            // An explicit guide ID with no coverage may be a different regional feed.
            if (c.guide().isEmpty() && siblings.containsKey(c.group()))
                result.putIfAbsent(c.key(), siblings.get(c.group()));
        }
        return result;
    }
}

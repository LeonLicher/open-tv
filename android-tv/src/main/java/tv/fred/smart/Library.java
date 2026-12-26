package tv.fred.smart;

import java.text.Normalizer;
import java.util.*;
import java.util.regex.*;

final class Library {
    private static final Pattern SUFFIX = Pattern.compile(
        "(?:\\s+|\\s*[-_|/]\\s*|\\s*[\\[(]\\s*)(2160p?|4k|uhd|1440p?|qhd|1080[pi]?|fhd\\+{0,2}|fh\\+\\+|spielzeit|full\\s*hd|hd\\+\\+|hd\\+|720p?|hd|576[pi]?|480p?|sd|hevc|avc|[hx]\\.?26[45]|(?:24|25|30|50|60)\\s*fps)\\s*[\\])]?$", Pattern.CASE_INSENSITIVE);

    record Channel(String source, String id, String name, String category, String url,
                   String guide, boolean archive, String base, int quality) {
        static Channel create(String source, String id, String name, String category,
                              String url, String guide, boolean archive) {
            String base = name.trim();
            int score = 0;
            Matcher suffix = SUFFIX.matcher(base);
            while (suffix.find() && suffix.start() > 0) {
                int rank = switch (suffix.group(1).toUpperCase(Locale.ROOT).replace(" ", "")) {
                    case "2160P","2160","4K","UHD" -> 80;
                    case "1440P","1440","QHD" -> 70;
                    case "FHD++","FH++" -> 66;
                    case "FHD+" -> 63;
                    case "1080","1080P","1080I","FHD","FULLHD" -> 60;
                    case "HD++" -> 50;
                    case "HD+" -> 40;
                    case "HD","720","720P" -> 30;
                    case "SD","576","576P","576I","480","480P" -> 10;
                    default -> 0;
                };
                score = Math.max(score, rank);
                base = base.substring(0, suffix.start()).trim();
                suffix.reset(base);
            }
            return new Channel(source, id, name, category, url, guide.trim(), archive, base, score == 0 ? 20 : score);
        }

        String key() { return source + ":" + id; }
        String group() { return source + ":" + lower(base); }
    }

    record Show(String title, String text, long start, long stop) {
        boolean now(long time) { return start <= time && stop > time; }
    }

    static String lower(String s) { return s.toLowerCase(Locale.ROOT); }
    static void rank(List<Channel> channels, Set<String> stars, boolean sport) {
        channels.sort(Comparator.comparing((Channel c) -> sport && german(c))
            .thenComparingInt(Channel::quality).thenComparing(c -> stars.contains(c.key()))
            .thenComparing(Channel::archive).reversed());
    }

    private static final Pattern DARTS = Pattern.compile(
        "\\b(darts(wm|weltmeisterschaft)?|darts?[- ](wm|weltmeisterschaft)|pdc|steeldarts|softdarts)\\b");
    private static final Pattern REPLAY = Pattern.compile(
        "\\b(highlights?|replay|repeat|rerun|wiederholung|wdh|zusammenfassung|rückblick|preview|vorschau|documentary|doku|magazin)\\b");
    private static final Pattern OTHER = Pattern.compile(
        "\\b(alle spiele alle tore|multiview|multifeed|simulcast|classic|women|frauen|u19|youth)\\b");

    static boolean darts(String title) {
        String s = lower(title);
        return DARTS.matcher(s).find() && !REPLAY.matcher(s).find();
    }

    private static final Pattern ACCENTS=Pattern.compile("\\p{M}+");
    private static final Pattern SEPARATORS=Pattern.compile("[^\\p{L}\\p{N}]+");
    static String normalize(String s) {
        String text=Normalizer.normalize(lower(s), Normalizer.Form.NFD);
        text=ACCENTS.matcher(text).replaceAll("").replace("ß","ss");
        return " "+SEPARATORS.matcher(text).replaceAll(" ").trim()+" ";
    }

    private static final String[][] ALIASES = {
        {"hannover","hannover"}, {"heidenheim","heidenheim"}, {"darmstadt","darmstadt"},
        {"bayern munich","bayern munchen"}, {"dortmund","bvb"}, {"cologne","koln"},
        {"monchengladbach","gladbach"}, {"hamburg","hsv"}, {"schalke","s04"},
        {"manchester united","man utd"}, {"manchester city","man city"},
        {"paris saint germain","psg"}, {"internazionale","inter mailand"},
        {"tottenham","spurs"}, {"atletico madrid","atletico"}
    };

    private static final Set<String> PREFIXES = Set.of(
        "1","sc","sv","vfb","vfl","tsg","fsv","rb","bv","tsv","spvgg","ssv","fc");

    record Team(String name, String logo, Set<String> aliases) {
        static Team make(String name, String shortName, String logo) {
            String full = normalize(name);
            Set<String> labels = new HashSet<>(Arrays.asList(full, normalize(shortName)));
            for (String[] pair : ALIASES) if (full.contains(pair[0])) labels.add(normalize(pair[1]));
            // "SC Freiburg" -> "freiburg", so venue descriptions ("in Freiburg") match.
            String[] words = full.trim().split(" ");
            int skip = 0;
            while (skip < words.length && PREFIXES.contains(words[skip])) skip++;
            String rest = String.join(" ", Arrays.copyOfRange(words, skip, words.length));
            if (rest.length() >= 4 && !rest.equals(full.trim())) labels.add(normalize(rest));
            int fc = full.indexOf(" fc ");
            if (fc >= 0) labels.add(normalize(full.substring(fc + 4)));
            labels.removeIf(s -> s.trim().length() < 3 || s.trim().matches("united|city|real|borussia"));
            return new Team(name, logo, labels);
        }
        boolean found(String text) { return aliases.stream().anyMatch(text::contains); }
    }

    /** How far ahead the guide is searched, so upcoming games can be tuned early. */
    static final long LOOKAHEAD = 24 * 3600;

    record Game(String id, String league, long start, boolean live, Team home, Team away, String venue) {
        Game(String id, String league, long start, boolean live, Team home, Team away) {
            this(id,league,start,live,home,away,"");
        }
        Game {
            venue=normalize(venue).replace(" stadium "," stadion ");
            if (venue.trim().length()<4 || Set.of(" stadion "," arena "," park ").contains(venue)) venue="";
        }
    }

    private static final Pattern DE = Pattern.compile("^(?:DE\\s*[:|]|\\[(?:[^\\]]+ )?DE\\])", Pattern.CASE_INSENSITIVE);
    static boolean german(Channel c) { return DE.matcher(c.name.trim()).find(); }

    private static String league(String s) {
        if (s.contains(" 2 bl ") || s.contains(" 2 bundesliga ") || s.contains(" zweite bundesliga ")) return "2. Bundesliga";
        if (s.contains(" bundesliga ") || s.contains(" bl ")) return "Bundesliga";
        if (s.contains(" champions league ") || s.contains(" ucl ")) return "Champions League";
        if (s.contains(" dfb pokal ")) return "DFB-Pokal";
        if (s.contains(" premier league ") || s.startsWith(" pl ")) return "Premier League";
        return null;
    }

    record Broadcast(Game game, boolean conference, boolean unassigned) {
        String key() { return conference ? "conference:"+game.league+":"+game.start : game.id; }
    }

    static Broadcast match(Show show, List<Game> candidates) {
        if (candidates.isEmpty() || REPLAY.matcher(lower(show.title)).find()) return null;
        String title=normalize(show.title);
        if (OTHER.matcher(title).find()) return null;
        String league=league(title);
        boolean conference=title.contains(" konferenz ") || title.contains(" conference ") || title.contains(" konferenzschaltung ");
        if (conference && league==null) return null;
        String details=league==null || conference ? "" : normalize(show.text);
        boolean venue=("Bundesliga".equals(league) || "2. Bundesliga".equals(league)) && details.contains(" aus ");
        boolean premier="Premier League".equals(league);
        String stadiumText=premier ? details.replace(" stadium "," stadion ") : "";
        Game result=null;
        if (premier && !conference) {
            // Use the full ground name, since multiple clubs can share a city.
            for (Game g : candidates) {
                if (!league.equals(g.league) || show.start>g.start+1800 || show.stop<g.start-5400) continue;
                if (g.venue.isEmpty() || !stadiumText.contains(g.venue)) continue;
                if (result!=null) return null;
                result=g;
            }
            if (result!=null) return new Broadcast(result,false,false);
        }
        for (Game g : candidates) {
            // Later slots on the same day are replays, not the live broadcast.
            if ((league!=null && !league.equals(g.league)) || show.start>g.start+1800 || show.stop<g.start-5400) continue;
            if (conference) {
                if (result==null || Math.abs(g.start-show.start)<Math.abs(result.start-show.start)) result=g;
            } else if ((g.home.found(title) && g.away.found(title)) ||
                       (league!=null && g.home.found(details) && g.away.found(details)) ||
                       (venue && g.home.aliases.stream().anyMatch(a -> details.contains(" in"+a)))) {
                if (result!=null) return null;
                result=g;
            }
        }
        boolean unassigned=false;
        // Generic slots such as "Bundesliga 26/27" name no teams. Accept one only when it
        // spans a whole match and exactly one fixture of that league kicks off inside it.
        if (result==null && !conference && league!=null && show.stop-show.start>=105*60
            && !title.contains(" alle tore ") && !details.contains(" stadion") && !details.contains(" stadium ") && !details.contains(" arena")) {
            for (Game g : candidates) {
                if (!league.equals(g.league) || show.start>g.start || show.stop<g.start+105*60) continue;
                if (result!=null) {
                    if (!premier || result.start!=g.start || !Set.of("pl","premier league",
                            "fussball premier league","fussball england premier league").contains(title.trim())) return null;
                    unassigned=true;
                }
                result=g;
            }
        }
        return result==null ? null : new Broadcast(result,conference,unassigned);
    }
}

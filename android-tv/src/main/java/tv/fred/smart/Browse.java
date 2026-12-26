package tv.fred.smart;

import java.util.*;
import java.time.*;
import static tv.fred.smart.Library.*;

final class Browse {
    static final class Item {
        final String key, title, label;
        final List<Channel> streams = new ArrayList<>();
        // Unconfirmed league listings are manual choices only, never automatic retries.
        final List<Channel> unassigned = new ArrayList<>();
        Game game;
        Show show;
        long start;
        boolean live, conference, deOnly;
        long coverage;
        final Map<Channel,Long> later = new HashMap<>();
        /** Channels that will carry the event later, earliest first. */
        final List<Channel> upcoming = new ArrayList<>();
        boolean active() { return live || (game!=null && !streams.isEmpty()); }
        /** Live streams first; otherwise the channels to tune in early. */
        List<Channel> choices() { return !streams.isEmpty() || game==null ? streams : upcoming; }
        String findQuery() { return game==null ? "Darts" : conference ? "Konferenz" : game.home().name(); }
        int relevance;
        Item(String key, String title, String label) {
            this.key = key;
            this.title = title;
            this.label = label;
        }
        Channel first() { return streams.get(0); }
    }

    private static final java.util.regex.Pattern SKY = java.util.regex.Pattern.compile(
        "(?i)^DE: (?:VIP )?SKY SPORT BUNDESLIGA [0-9]+\\b");

    private static String feed(Channel c) {
        java.util.regex.Matcher m=SKY.matcher(c.name());
        return m.find() ? c.source()+":"+lower(m.group()) : null;
    }

    private record Slot(String event,long coverage) {}

    record Data(List<Channel> channels, Map<String,List<Show>> guide, Set<String> stars,
                List<String> history, Set<String> hidden, long now) {
        Show current(Channel c) {
            List<Show> slots = guide.get(c.key());
            if (slots != null) for (Show show : slots) if (show.now(now)) return show;
            return null;
        }

        List<Item> sports(List<Game> games, String filter, boolean deOnly) {
            Map<String,Item> items = new LinkedHashMap<>();
            List<Game> candidates = new ArrayList<>();
            for (Game g : games) {
                Item item = new Item(g.id(),g.home().name()+"   vs   "+g.away().name(),g.league());
                item.game=g;
                item.start=g.start();
                item.live=g.live();
                if (g.live() || (g.start()>=now-600 && g.start()<=now+LOOKAHEAD)) candidates.add(g);
                items.put(item.key,item);
            }
            long limit=Instant.ofEpochSecond(now).atZone(ZoneId.systemDefault()).toLocalDate()
                .plusDays(3).atStartOfDay(ZoneId.systemDefault()).toEpochSecond();
            Map<Long,Map<Channel,Long>> unassigned=new HashMap<>();
            Map<Show,Broadcast> matches=new HashMap<>();
            Map<Channel,Set<Slot>> assigned=new LinkedHashMap<>();
            Map<String,Set<Slot>> feeds=new HashMap<>();
            for (Channel c : channels) {
                List<Show> slots=guide.get(c.key());
                if (slots==null || hidden.contains(c.key())) continue;
                // A channel may carry one event now and others later today.
                String current=null;
                Map<String,Long> later=new HashMap<>();
                for (Show p : slots) {
                    if (p.stop()<=now || p.start()>=limit) continue;
                    if (darts(p.title())) {
                        String key="darts:"+p.start()+lower(p.title());
                        Item item=items.computeIfAbsent(key,k -> new Item(k,p.title(),"Darts"));
                        item.show=p;
                        item.start=p.start();
                        item.live=p.now(now);
                        if ((!deOnly || german(c)) && !item.streams.contains(c)) item.streams.add(c);
                        continue;
                    }
                    if (candidates.isEmpty() || p.start()>now+LOOKAHEAD) continue;
                    if (!matches.containsKey(p)) matches.put(p,match(p,candidates));
                    Broadcast b=matches.get(p);
                    if (b==null) continue;
                    if (b.unassigned()) {
                        if (!deOnly || german(c)) unassigned.computeIfAbsent(b.game().start(),k -> new HashMap<>())
                            .merge(c,p.start(),Math::min);
                        continue;
                    }
                    if (b.conference()) {
                        Item item=items.computeIfAbsent(b.key(),k -> new Item(k,"Konferenz · Alle Spiele",b.game().league()));
                        item.conference=true;
                        item.game=b.game();
                        item.start=b.game().start();
                        item.live=b.game().live();
                    }
                    if (p.start()<=now) current=b.key();
                    else later.merge(b.key(),p.start(),Math::min);
                }
                if (current==null && later.isEmpty()) continue;
                Set<Slot> mine=new LinkedHashSet<>();
                if (current!=null) mine.add(new Slot(current,0));
                for (Map.Entry<String,Long> e : later.entrySet())
                    if (!e.getKey().equals(current)) mine.add(new Slot(e.getKey(),e.getValue()));
                assigned.put(c,mine);
                String feed=feed(c);
                // Live and upcoming events share a feed independently.
                if (feed!=null) for (Slot slot : mine)
                    feeds.computeIfAbsent(feed+"|"+(slot.coverage()>0),k -> new HashSet<>()).add(slot);
            }
            // Only share an unambiguous numbered feed within one provider.
            for (Channel c : feeds.isEmpty() ? assigned.keySet() : channels) {
                if (hidden.contains(c.key()) || (deOnly && !german(c))) continue;
                Set<Slot> mine=assigned.get(c);
                if (mine==null) {
                    String feed=feed(c);
                    if (feed==null) continue;
                    mine=new HashSet<>();
                    for (String kind : new String[]{"|false","|true"}) {
                        Set<Slot> options=feeds.get(feed+kind);
                        if (options!=null && options.size()==1) mine.addAll(options);
                    }
                }
                for (Slot slot : mine) {
                    Item item=items.get(slot.event());
                    if (slot.coverage()==0) { if (!item.streams.contains(c)) item.streams.add(c); }
                    else item.later.merge(c,slot.coverage(),Math::min);
                }
            }
            mergeDarts(items);
            List<Item> result=new ArrayList<>();
            for (Item item : items.values()) {
                if (!filter.equals("All sports") && !item.label.equals(filter)) continue;
                rank(item.streams,stars,true);
                item.upcoming.addAll(item.later.keySet());
                rank(item.upcoming,stars,true);
                item.upcoming.sort(Comparator.comparingLong(item.later::get));
                item.coverage=item.upcoming.isEmpty() ? 0 : item.later.get(item.upcoming.get(0));
                if (item.conference && item.streams.isEmpty() && item.coverage==0) continue;
                if (!item.conference && "Premier League".equals(item.label)) {
                    Map<Channel,Long> slot=unassigned.get(item.start);
                    if (slot!=null) {
                        boolean onAir=slot.values().stream().anyMatch(start -> start<=now);
                        slot.forEach((channel,start) -> {
                            if (!onAir || start<=now) item.unassigned.add(channel);
                        });
                        rank(item.unassigned,stars,true);
                    }
                }
                item.deOnly=deOnly;
                result.add(item);
            }
            result.sort(Comparator.comparing((Item i) -> !i.active()).thenComparingLong(i -> i.start)
                .thenComparing(i -> !i.conference).thenComparing(i -> i.title));
            return result;
        }

        /**
         * Channels in different countries title the same darts session differently.
         * Overlapping broadcasts are one session: one row, German channels first.
         */
        private void mergeDarts(Map<String,Item> items) {
            List<Item> darts=new ArrayList<>();
            for (Item item : items.values()) if (item.game==null && item.show!=null) darts.add(item);
            darts.sort(Comparator.comparingLong(i -> i.show.start()));
            List<List<Item>> sessions=new ArrayList<>();
            long stop=Long.MIN_VALUE;
            for (Item item : darts) {
                if (item.show.start()<stop) {
                    sessions.get(sessions.size()-1).add(item);
                    stop=Math.max(stop,item.show.stop());
                } else {
                    sessions.add(new ArrayList<>(List.of(item)));
                    stop=item.show.stop();
                }
            }
            for (List<Item> session : sessions) {
                if (session.size()<2) continue;
                List<Item> ordered=new ArrayList<>();
                for (Item i : session) if (i.streams.stream().anyMatch(Library::german)) ordered.add(i);
                for (Item i : session) if (!ordered.contains(i)) ordered.add(i);
                Item primary=ordered.get(0);
                long first=Long.MAX_VALUE, last=Long.MIN_VALUE;
                for (Item i : ordered) {
                    first=Math.min(first,i.show.start());
                    last=Math.max(last,i.show.stop());
                    if (i==primary) continue;
                    for (Channel c : i.streams) if (!primary.streams.contains(c)) primary.streams.add(c);
                    items.remove(i.key);
                }
                primary.show=new Show(primary.show.title(),primary.show.text(),first,last);
                primary.start=first;
                primary.live=primary.show.now(now);
            }
        }

        List<Item> channels(String section, String category, String query, boolean auto) {
            boolean recent = section.equals("History"), favorites = section.equals("Favorites");
            boolean showHidden = section.equals("Hidden");
            boolean grouped = auto && !recent && !showHidden;
            String[] words = lower(query.trim()).split("\\s+");
            Map<String,Item> items = new LinkedHashMap<>();
            for (Channel c : channels) {
                if (hidden.contains(c.key()) != showHidden || (favorites && !stars.contains(c.key()))
                    || (recent && !history.contains(c.key())) || (!category.isEmpty() && !category.equals(c.category()))) continue;
                String key = grouped ? c.group() : c.key();
                Item item = items.computeIfAbsent(key, k -> new Item(k, grouped ? c.base() : c.name(), c.category()));
                item.streams.add(c);
                Show show = current(c);
                if (show != null && item.show == null) item.show = show;
                if (query.isEmpty() || containsAll(lower(c.name()),words)) item.relevance = Math.max(1,item.relevance);
                if (query.length() >= 2 && show != null && containsAll(show.text(),words)) {
                    item.relevance = Math.max(item.relevance, containsAll(lower(show.title()),words) ? 3 : 2);
                }
            }
            List<Item> result = new ArrayList<>();
            for (Item item : items.values()) {
                if (item.relevance == 0) continue;
                rank(item.streams,stars,false);
                Show show = current(item.first());
                if (show != null) item.show = show;
                result.add(item);
            }
            if (recent) result.sort(Comparator.comparingInt(i -> history.indexOf(i.first().key())));
            else if (!query.isEmpty()) result.sort(Comparator.comparingInt(i -> -i.relevance));
            return result;
        }
    }

    private static boolean containsAll(String text, String[] words) {
        for (String word : words) if (!text.contains(word)) return false;
        return true;
    }
}

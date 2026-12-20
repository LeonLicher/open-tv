package tv.fred.smart;

import android.content.SharedPreferences;
import android.os.*;
import java.io.*;
import java.util.*;
import java.util.concurrent.*;
import java.util.concurrent.atomic.AtomicBoolean;
import org.json.*;
import static tv.fred.smart.Library.*;
import static tv.fred.smart.Feeds.Source;

// State is published on the main thread. A removed provider can't reappear after a slow download.
final class Sources {
    final Map<String,Source> sources = new LinkedHashMap<>();
    private final Map<String,List<Channel>> lists = new HashMap<>();
    private final Map<String,Map<String,List<Show>>> guides = new HashMap<>();
    private final Map<String,Long> fetched = new HashMap<>(), checked = new HashMap<>(), listed = new HashMap<>(), guided = new HashMap<>();
    private final Set<String> busy = new HashSet<>(), failed = new HashSet<>(), noGuide = new HashSet<>(), restored = new HashSet<>();
    private static final long GUIDE_TTL = 3600000, LIST_TTL = 12*3600000L;
    /** Guides older than this no longer cover today: fetch the sports channels' schedules directly first. */
    private static final long QUICK_AFTER = 6*3600000L;
    private final ExecutorService side = Executors.newCachedThreadPool();
    private final File cache;
    private final ExecutorService pool = Executors.newFixedThreadPool(3);
    private final Handler ui = new Handler(Looper.getMainLooper());
    private final SharedPreferences prefs;
    private final MainActivity host;
    List<Channel> channels = Collections.emptyList();
    Map<String,List<Show>> guide = Collections.emptyMap();
    private boolean closed;

    Sources(MainActivity activity, SharedPreferences prefs) {
        this.prefs = prefs;
        host = activity;
        cache = activity.getCacheDir();
        try {
            JSONArray array = new JSONArray(prefs.getString("sources","[]"));
            for (int i=0; i<array.length(); i++) {
                Source s = Source.read(array.getJSONObject(i));
                sources.put(s.id(),s);
            }
        } catch (JSONException e) { host.message("Could not read the saved sources."); }
        importPersonalSources();
    }

    // Seed once, including upgrades. Subsequent edits and removals belong to the user.
    private void importPersonalSources() {
        if (prefs.getBoolean("personalSourcesImported",false)) return;
        try (InputStream input=host.getAssets().open("sources.json");
             Scanner scanner=new Scanner(input,"UTF-8").useDelimiter("\\A")) {
            JSONArray bundled=new JSONArray(scanner.next());
            for (int i=0; i<bundled.length(); i++) {
                Source incoming=Source.read(bundled.getJSONObject(i));
                Source current=sources.values().stream().filter(s -> s.xtream() &&
                    s.url().equals(incoming.url()) && s.user().equals(incoming.user()))
                    .findFirst().orElse(null);
                if (current!=null) {
                    sources.put(current.id(),new Source(current.id(),current.label(),incoming.url(),
                        incoming.user(),incoming.pass(),""));
                } else sources.put(incoming.id(),incoming);
            }
            save();
            prefs.edit().putBoolean("personalSourcesImported",true).apply();
        } catch (FileNotFoundException absent) {
            // Standard builds do not bundle accounts.
        } catch (IOException | JSONException | NoSuchElementException e) {
            host.message("Could not import the bundled sources.");
        }
    }

    boolean enabled(Source s) { return prefs.getBoolean("on."+s.id(),true); }

    void save() {
        JSONArray array = new JSONArray();
        try { for (Source s : sources.values()) array.put(s.json()); }
        catch (JSONException e) { throw new IllegalStateException(e); }
        prefs.edit().putString("sources",array.toString()).apply();
    }

    void put(Source s) {
        Source previous = sources.put(s.id(),s);
        // Callbacks compare source identity, so jobs for the old login cannot
        // overwrite the new list or release its busy flag.
        if (previous != null) clearCache(s.id());
        save();
        publish();
        refresh(s,true);
    }

    private void clearCache(String id) {
        fetched.remove(id);
        checked.keySet().removeIf(key -> key.startsWith(id + ":"));
        lists.remove(id);
        guides.remove(id);
        failed.remove(id);
        noGuide.remove(id);
        busy.remove(id);
        listed.remove(id);
        guided.remove(id);
        restored.remove(id);
        File dir = cache;
        pool.execute(() -> Cache.delete(dir,id));
    }

    void remove(Source s) {
        String id = s.id();
        sources.remove(id);
        clearCache(id);
        prefs.edit().remove("on."+id).apply();
        save();
        publish();
    }

    void toggle(Source s) {
        prefs.edit().putBoolean("on."+s.id(),!enabled(s)).apply();
        publish();
        if (enabled(s)) refresh(s,true);
    }

    String status() {
        if (sources.isEmpty()) return "Add a source to watch live TV";
        if (!busy.isEmpty()) return channels.isEmpty() ? "Loading channels…" : "Updating TV guide…";
        if (!failed.isEmpty()) return "Source failed  ·  Check Settings";
        if (!noGuide.isEmpty()) return "Some TV listings unavailable";
        return channels.size() + " streams";
    }

    private void publish() {
        List<Channel> all = new ArrayList<>();
        Map<String,List<Show>> shows = new HashMap<>();
        for (Source s : sources.values()) if (enabled(s)) {
            all.addAll(lists.getOrDefault(s.id(),Collections.emptyList()));
            shows.putAll(guides.getOrDefault(s.id(),Collections.emptyMap()));
        }
        channels = all;
        guide = shows;
        host.render();
    }

    void refresh(boolean force) {
        for (Source s : sources.values()) refresh(s,force);
    }

    void refresh(Source s, boolean force) {
        String id = s.id();
        long now = System.currentTimeMillis();
        if (!enabled(s) || busy.contains(id) ||
            (!force && now - fetched.getOrDefault(id,0L) < (failed.contains(id) ? 300000 : GUIDE_TTL))) return;
        busy.add(id);
        fetched.put(id,now);
        host.render();
        List<Channel> old = lists.get(id);
        long oldTime = listed.getOrDefault(id,0L), oldGuide = guided.getOrDefault(id,0L);
        // The saved copy is shown at once; a stale one is refreshed in the background.
        boolean restore = old == null && restored.add(id);
        AtomicBoolean complete = new AtomicBoolean();
        pool.execute(() -> {
            List<Channel> base = old;
            long baseTime = oldTime, guideTime = oldGuide;
            if (restore) {
                Cache.Entry saved = Cache.load(cache,s,now/1000);
                if (saved != null) {
                    base = saved.channels();
                    baseTime = saved.listed();
                    guideTime = saved.saved();
                    boolean fresh = !force && now - saved.saved() < GUIDE_TTL;
                    ui.post(() -> {
                        if (closed || sources.get(id) != s) return;
                        lists.putIfAbsent(id,saved.channels());
                        guides.putIfAbsent(id,saved.guide());
                        listed.putIfAbsent(id,saved.listed());
                        guided.putIfAbsent(id,saved.saved());
                        if (fresh) {
                            busy.remove(id);
                            fetched.put(id,saved.saved());
                        }
                        publish();
                    });
                    if (fresh) return;
                }
            }
            // A guide saved days ago has none of today's games. The sports channels' own
            // schedules arrive within a second or two; the full guide follows.
            boolean quick = s.xtream() && now - guideTime >= QUICK_AFTER;
            if (quick && base != null) quickSports(s,base,complete);
            // Channel IDs rarely change: start the guide with the known list right away.
            List<Channel> known = base;
            Future<Map<String,List<Show>>> guideJob = known == null ? null : side.submit(() -> Feeds.guide(s,known));
            List<Channel> list;
            long listTime;
            try {
                if (force || base == null || now - baseTime > LIST_TTL) {
                    list = Feeds.channels(s);
                    listTime = now;
                } else {
                    list = base;
                    listTime = baseTime;
                }
                if (list.isEmpty()) throw new NoSuchElementException();
            } catch (Exception error) {
                if (guideJob != null) guideJob.cancel(true);
                ui.post(() -> {
                    if (closed || sources.get(id) != s) return;
                    busy.remove(id);
                    failed.add(id);
                    host.message(s.label() + " · " + Feeds.failure(error));
                    publish();
                });
                return;
            }
            ui.post(() -> {
                if (closed || sources.get(id) != s) return;
                lists.put(id,list);
                listed.put(id,listTime);
                failed.remove(id);
                publish();
            });
            if (quick && base == null) quickSports(s,list,complete);
            // Longer sports schedules, so a guide saved days earlier still lists the weekend.
            Future<Map<String,List<Show>>> sportsJob = s.xtream() ?
                side.submit(() -> Feeds.sports(s,list,5*86400)) : null;
            Map<String,List<Show>> result = new HashMap<>();
            try { result.putAll(guideJob != null ? guideJob.get() : Feeds.guide(s,list)); }
            catch (Exception ignored) { /* live channels remain available */ }
            if (sportsJob != null) {
                if (result.isEmpty()) sportsJob.cancel(true);
                else try { result.putAll(sportsJob.get()); }
                catch (Exception ignored) { /* the full guide still covers about a day */ }
            }
            // Keep serving the old guide when the download fails.
            long done = System.currentTimeMillis();
            if (!result.isEmpty()) Cache.save(cache,s,listTime,done,list,result);
            ui.post(() -> {
                if (closed || sources.get(id) != s) return;
                busy.remove(id);
                if (result.isEmpty() && !s.guide().isEmpty()) {
                    noGuide.add(id);
                    // Try again shortly instead of waiting a full hour.
                    fetched.put(id,System.currentTimeMillis()-GUIDE_TTL+300000);
                } else {
                    complete.set(true);
                    noGuide.remove(id);
                    guides.put(id,result);
                    guided.put(id,done);
                }
                publish();
            });
        });
    }

    private void quickSports(Source s, List<Channel> list, AtomicBoolean complete) {
        side.execute(() -> {
            Map<String,List<Show>> found;
            try { found = Feeds.sports(s,list,12*3600); }
            catch (InterruptedException stopped) { return; }
            if (found.isEmpty()) return;
            ui.post(() -> {
                // A finished full guide already includes these schedules.
                if (closed || sources.get(s.id()) != s || complete.get()) return;
                Map<String,List<Show>> merged = new HashMap<>(guides.getOrDefault(s.id(),Collections.emptyMap()));
                merged.putAll(found);
                guides.put(s.id(),merged);
                publish();
            });
        });
    }

    void lookup(Channel c) {
        Source s = sources.get(c.source());
        long now = System.currentTimeMillis()/1000;
        if (s == null || !s.xtream() || busy.contains(c.source()) ||
            now - checked.getOrDefault(c.key(),0L) < 300) return;
        checked.put(c.key(),now);
        pool.execute(() -> {
            try {
                Show p = Feeds.shortGuide(s,c,now);
                if (p == null) return;
                ui.post(() -> {
                    if (closed || sources.get(c.source()) != s) return;
                    Map<String,List<Show>> map = guides.computeIfAbsent(c.source(),k -> new HashMap<>());
                    List<Show> slots = new ArrayList<>(map.getOrDefault(c.key(),Collections.emptyList()));
                    slots.add(0,p);
                    map.put(c.key(),slots);
                    publish();
                });
            } catch (Exception ignored) { /* optional individual channel guide */ }
        });
    }

    void close() {
        closed = true;
        pool.shutdownNow();
        side.shutdownNow();
        ui.removeCallbacksAndMessages(null);
    }
}

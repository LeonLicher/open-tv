package tv.fred.smart;

import java.io.*;
import java.nio.charset.StandardCharsets;
import java.util.*;
import java.util.zip.*;
import static tv.fred.smart.Library.*;

/**
 * Channels and TV guide per source on disk, so Matchday fills in at once after a restart.
 * Only a cache: a failed read or write just means a slower start.
 */
final class Cache {
    private static final int VERSION = 1;

    record Entry(long listed, long saved, List<Channel> channels, Map<String,List<Show>> guide) {}

    private static File file(File dir, String id) {
        return new File(dir, "source-" + UUID.nameUUIDFromBytes(id.getBytes(StandardCharsets.UTF_8)) + ".bin");
    }

    // An edited login must never be served the previous account's channels.
    private static String fingerprint(Feeds.Source s) {
        String login = s.url() + "\n" + s.user() + "\n" + s.pass() + "\n" + s.guide();
        return UUID.nameUUIDFromBytes(login.getBytes(StandardCharsets.UTF_8)).toString();
    }

    static void delete(File dir, String id) {
        //noinspection ResultOfMethodCallIgnored
        file(dir, id).delete();
    }

    static Entry load(File dir, Feeds.Source s, long now) {
        try (DataInputStream in = new DataInputStream(new BufferedInputStream(
                new GZIPInputStream(new FileInputStream(file(dir, s.id())))))) {
            if (in.readInt() != VERSION || !in.readUTF().equals(fingerprint(s))) return null;
            long listed = in.readLong(), saved = in.readLong();
            int count = in.readInt();
            List<Channel> channels = new ArrayList<>(count);
            for (int i = 0; i < count; i++) {
                String id = in.readUTF(), name = in.readUTF(), category = in.readUTF(), url = in.readUTF(), guide = in.readUTF();
                channels.add(Channel.create(s.id(), id, name, category, url, guide, in.readBoolean()));
            }
            List<List<Show>> lists = new ArrayList<>();
            for (int i = in.readInt(); i > 0; i--) {
                List<Show> shows = new ArrayList<>();
                for (int n = in.readInt(); n > 0; n--) {
                    Show show = new Show(in.readUTF(), in.readUTF(), in.readLong(), in.readLong());
                    if (show.stop() > now) shows.add(show);
                }
                lists.add(shows);
            }
            Map<String,List<Show>> guide = new HashMap<>();
            for (int i = in.readInt(); i > 0; i--) {
                String key = in.readUTF();
                List<Show> shows = lists.get(in.readInt());
                if (!shows.isEmpty()) guide.put(key, shows);
            }
            return channels.isEmpty() ? null : new Entry(listed, saved, channels, guide);
        } catch (IOException | RuntimeException unreadable) {
            return null;
        }
    }

    static void save(File dir, Feeds.Source s, long listed, long saved, List<Channel> channels, Map<String,List<Show>> guide) {
        File target = file(dir, s.id()), tmp = new File(dir, target.getName() + ".tmp");
        try (DataOutputStream out = new DataOutputStream(new BufferedOutputStream(
                new GZIPOutputStream(new FileOutputStream(tmp))))) {
            out.writeInt(VERSION);
            out.writeUTF(fingerprint(s));
            out.writeLong(listed);
            out.writeLong(saved);
            out.writeInt(channels.size());
            for (Channel c : channels) {
                for (String text : new String[]{c.id(), c.name(), c.category(), c.url(), c.guide()}) out.writeUTF(text == null ? "" : text);
                out.writeBoolean(c.archive());
            }
            // Many streams share one schedule: store each list once.
            Map<List<Show>,Integer> index = new IdentityHashMap<>();
            List<List<Show>> lists = new ArrayList<>();
            for (List<Show> shows : guide.values()) if (!index.containsKey(shows)) {
                index.put(shows, lists.size());
                lists.add(shows);
            }
            out.writeInt(lists.size());
            for (List<Show> shows : lists) {
                out.writeInt(shows.size());
                for (Show show : shows) {
                    out.writeUTF(show.title());
                    out.writeUTF(show.text());
                    out.writeLong(show.start());
                    out.writeLong(show.stop());
                }
            }
            out.writeInt(guide.size());
            for (Map.Entry<String,List<Show>> e : guide.entrySet()) {
                out.writeUTF(e.getKey());
                out.writeInt(index.get(e.getValue()));
            }
        } catch (IOException | RuntimeException failed) {
            //noinspection ResultOfMethodCallIgnored
            tmp.delete();
            return;
        }
        if (!tmp.renameTo(target)) {
            //noinspection ResultOfMethodCallIgnored
            tmp.delete();
        }
    }
}

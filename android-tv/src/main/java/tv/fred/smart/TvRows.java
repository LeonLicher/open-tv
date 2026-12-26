package tv.fred.smart;

import android.content.res.ColorStateList;
import android.graphics.*;
import android.graphics.drawable.*;
import android.util.LruCache;
import android.view.*;
import android.widget.*;
import java.util.*;
import java.util.concurrent.*;
import java.time.*;
import java.time.format.DateTimeFormatter;
import static tv.fred.smart.Browse.*;
import static tv.fred.smart.Library.*;

final class TvRows extends BaseAdapter {
    static final int MINT=0xff62efc6, WHITE=0xfff3f7ff, SUB=0xffacbed4, NAVY=0xff091121;
    private static final DateTimeFormatter TIME = DateTimeFormatter.ofPattern("HH:mm");
    private static final DateTimeFormatter DAY = DateTimeFormatter.ofPattern("EEE, d MMM   HH:mm",Locale.ENGLISH);
    private final MainActivity host;
    private final LruCache<String,Bitmap> logos = new LruCache<>(48);
    private final Set<String> requested = new HashSet<>();
    private final ExecutorService images = Executors.newFixedThreadPool(2);
    List<Item> items = Collections.emptyList();
    boolean sports;

    TvRows(MainActivity host) { this.host = host; }

    static String time(long seconds, boolean date) {
        return Instant.ofEpochSecond(seconds).atZone(ZoneId.systemDefault()).format(date ? DAY : TIME);
    }

    static GradientDrawable bg(int color, int radius, int stroke, int border) {
        GradientDrawable shape = new GradientDrawable();
        shape.setCornerRadius(radius);
        shape.setColor(color);
        shape.setStroke(stroke,border);
        return shape;
    }

    int dp(int value) { return host.dp(value); }

    TextView text(int size, int color, boolean bold) {
        TextView t = new TextView(host);
        t.setTextSize(size);
        t.setTextColor(color);
        t.setGravity(Gravity.CENTER_VERTICAL);
        t.setSingleLine();
        t.setEllipsize(android.text.TextUtils.TruncateAt.END);
        if (bold) t.setTypeface(Typeface.DEFAULT_BOLD);
        return t;
    }

    private void logo(ImageView image, String url) {
        image.setTag(url);
        image.setVisibility(url.isEmpty() ? View.GONE : View.VISIBLE);
        image.setImageBitmap(logos.get(url));
        if (url.isEmpty() || logos.get(url) != null || !requested.add(url)) return;
        images.execute(() -> {
            try {
                byte[] bytes = Feeds.read(url,500000);
                BitmapFactory.Options opts = new BitmapFactory.Options();
                opts.inJustDecodeBounds = true;
                opts.inSampleSize = 1;
                BitmapFactory.decodeByteArray(bytes,0,bytes.length,opts);
                while (Math.max(opts.outWidth,opts.outHeight)/opts.inSampleSize > 144) opts.inSampleSize *= 2;
                opts.inJustDecodeBounds = false;
                Bitmap b = BitmapFactory.decodeByteArray(bytes,0,bytes.length,opts);
                if (b != null) host.runOnUiThread(() -> {
                    logos.put(url,b);
                    requested.remove(url);
                    if (url.equals(image.getTag())) image.setImageBitmap(b);
                });
            } catch (Exception ignored) { /* team names remain visible */ }
        });
    }

    final class Holder extends LinearLayout {
        final TextView label=text(12,MINT,true), when=text(12,SUB,false), title=text(18,WHITE,true);
        final TextView detail=text(14,SUB,false), action=text(13,MINT,true);
        final ImageView home = new ImageView(host), away = new ImageView(host);
        final ProgressBar progress=new ProgressBar(host,null,android.R.attr.progressBarStyleHorizontal);
        Holder() {
            super(host);
            setGravity(Gravity.CENTER_VERTICAL);
            setPadding(dp(18),dp(10),dp(18),dp(10));
            setMinimumHeight(dp(82));
            StateListDrawable states = new StateListDrawable();
            states.addState(new int[]{android.R.attr.state_selected},bg(0xff183c46,dp(12),dp(2),MINT));
            states.addState(new int[]{},bg(0xff142237,dp(12),0,0));
            setBackground(states);
            LinearLayout meta=new LinearLayout(host);
            meta.setOrientation(VERTICAL);
            meta.addView(label);
            meta.addView(when);
            addView(meta,dp(150),-2);
            for (ImageView icon : new ImageView[]{home,away}) {
                icon.setPadding(0,0,dp(6),0);
                addView(icon,dp(38),dp(36));
            }
            LinearLayout body = new LinearLayout(host);
            body.setOrientation(VERTICAL);
            body.setPadding(dp(6),0,dp(8),0);
            body.addView(title);
            body.addView(detail);
            progress.setProgressTintList(ColorStateList.valueOf(MINT));
            body.addView(progress,-1,dp(7));
            addView(body,new LayoutParams(0,-2,1));
            action.setGravity(Gravity.END|Gravity.CENTER_VERTICAL);
            addView(action,dp(120),-2);
        }

        void bind(Item item) {
            Show p = item.show;
            Game g = item.conference ? null : item.game;
            logo(home,g == null ? "" : g.home().logo());
            logo(away,g == null ? "" : g.away().logo());
            label.setText(item.label);
            title.setText(item.title);
            boolean onAir = p != null && p.now(System.currentTimeMillis()/1000);
            progress.setVisibility(onAir ? VISIBLE : GONE);
            if (onAir) progress.setProgress((int)(100*(System.currentTimeMillis()/1000-p.start())/(p.stop()-p.start())));
            if (sports) {
                when.setText(item.live ? (p!=null ? "ON AIR" : "LIVE") :
                    item.active() ? "VORBERICHTE" : time(item.start,true));
                when.setTextColor(item.active() ? 0xffff967e : SUB);
                int count=item.streams.size(), later=item.upcoming.size();
                String prefix=p!=null ? time(p.start(),false)+" – "+time(p.stop(),false)+"   ·   " :
                    item.active() && !item.live ? "Kickoff "+time(item.start,false)+"   ·   " : "";
                String summary=item.active() ? (count==0 ? (item.deOnly ? "No DE stream matched" : "No stream matched")
                    : count+(count==1 ? " stream" : " streams")+"   ·   "+item.first().name()) :
                    later>0 ? "Coverage from "+time(item.coverage,false)+"   ·   "+later+(later==1 ? " channel" : " channels") :
                    p==null ? "Not in TV guide yet" : count>0 ? item.first().name() : "No DE stream matched";
                boolean browse=item.choices().isEmpty() && !item.unassigned.isEmpty();
                detail.setText(prefix+(browse ? "Premier League channels · Match unspecified" : summary));
                action.setText(browse ? "Browse channels" : item.active() ? (count==0 ? "Find channel" : "Choose quality") :
                    item.choices().isEmpty() ? "Details" : "Tune in");
            } else {
                Channel c = item.first();
                when.setText(p == null ? host.sourceName(c) : time(p.start(),false)+" – "+time(p.stop(),false));
                when.setTextColor(SUB);
                detail.setText(p == null ? (item.streams.size()>1 ? c.name() : "No programme listed") : "NOW    " + p.title());
                action.setText((host.stars.contains(c.key()) ? "★  " : "") +
                    (item.streams.size()>1 ? "Auto ×"+item.streams.size() : "▶   Play"));
            }
        }
    }

    @Override public int getCount() { return items.size(); }
    @Override public Item getItem(int i) { return items.get(i); }
    @Override public long getItemId(int i) { return i; }
    @Override public View getView(int i, View convert, ViewGroup parent) {
        Holder holder = convert instanceof Holder ? (Holder)convert : new Holder();
        holder.bind(items.get(i));
        return holder;
    }
    void close() { images.shutdownNow(); }
}

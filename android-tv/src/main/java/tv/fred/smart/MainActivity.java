package tv.fred.smart;

import android.app.*;
import android.content.*;
import android.graphics.drawable.*;
import android.os.*;
import android.view.*;
import android.widget.*;
import java.util.*;
import java.util.concurrent.*;
import org.json.*;
import static tv.fred.smart.Library.*;
import static tv.fred.smart.Browse.*;
import static tv.fred.smart.TvRows.*;

public final class MainActivity extends Activity {
    static final String[] TABS = {"Sports","Live TV","Favorites","History","Search","Settings"};
    final Handler ui = new Handler(Looper.getMainLooper());
    final Set<String> stars = new HashSet<>(), hidden = new HashSet<>();
    final List<String> history = new ArrayList<>();
    private final ExecutorService work = Executors.newSingleThreadExecutor();
    private final ExecutorService matches = Executors.newSingleThreadExecutor();
    private final ExecutorService network = Executors.newFixedThreadPool(5);
    private final Fixtures fixtures = new Fixtures();
    private List<Game> games = Collections.emptyList();
    private String fixtureState = "Loading fixtures…";
    private boolean fetching, active;
    SharedPreferences prefs;
    Sources sources;
    private Options options;
    private TvRows rows;
    private LinearLayout tabs;
    private ListView list;
    private TextView heading, status, filter, empty, hint, dartsSearch, germanOnly;
    private String section, competition=Fixtures.FILTERS[0], category="", query="";
    private Playback playback;
    private Toast toast;
    private int generation;
    private Future<?> rendering;

    int dp(int size) { return Math.round(size*getResources().getDisplayMetrics().density); }
    String sourceName(Channel c) {
        Feeds.Source s = sources.sources.get(c.source());
        return s == null ? "" : s.label();
    }
    void message(String text) {
        if (toast != null) toast.cancel();
        toast = Toast.makeText(this,text,Toast.LENGTH_SHORT);
        toast.show();
    }

    @Override public void onCreate(Bundle state) {
        super.onCreate(state);
        prefs = getSharedPreferences("library",MODE_PRIVATE);
        stars.addAll(prefs.getStringSet("stars",Collections.emptySet()));
        hidden.addAll(prefs.getStringSet("hidden",Collections.emptySet()));
        try {
            JSONArray array = new JSONArray(prefs.getString("history","[]"));
            for (int i=0; i<array.length(); i++) history.add(array.getString(i));
        } catch (JSONException ignored) {}
        section = prefs.getString("start","Sports");
        sources = new Sources(this,prefs);
        options = new Options(this);
        rows = new TvRows(this);
        build();
        navigate(section,"");
    }

    private TextView button(String title, Runnable click) {
        TextView t = rows.text(14,WHITE,true);
        t.setText(title);
        t.setFocusable(true);
        t.setGravity(Gravity.CENTER);
        t.setPadding(dp(13),0,dp(13),0);
        StateListDrawable style = new StateListDrawable();
        style.addState(new int[]{android.R.attr.state_focused},bg(MINT,dp(9),0,0));
        style.addState(new int[]{android.R.attr.state_activated},bg(0xff214455,dp(9),0,0));
        style.addState(new int[]{},bg(0xff142237,dp(9),0,0));
        t.setBackground(style);
        t.setOnFocusChangeListener((v,focus) -> t.setTextColor(focus ? NAVY : WHITE));
        t.setOnClickListener(v -> click.run());
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(-2,dp(38));
        lp.leftMargin = dp(5);
        t.setLayoutParams(lp);
        return t;
    }

    private void build() {
        LinearLayout root = new LinearLayout(this);
        root.setOrientation(LinearLayout.VERTICAL);
        root.setBackground(new GradientDrawable(GradientDrawable.Orientation.TL_BR,new int[]{0xff12233b,NAVY,0xff081421}));
        root.setPadding(dp(34),dp(22),dp(34),dp(12));
        tabs = new LinearLayout(this);
        tabs.setGravity(Gravity.CENTER_VERTICAL);
        TextView brand = rows.text(19,MINT,true);
        brand.setText("FRED  TV");
        brand.setLetterSpacing(0.09f);
        tabs.addView(brand,new LinearLayout.LayoutParams(0,-2,1));
        for (String tab : TABS) tabs.addView(button(tab,() -> {
            switch(tab) {
                case "Settings" -> options.settings();
                case "Search" -> options.search(query);
                default -> navigate(tab,"");
            }
        }));
        root.addView(tabs);
        LinearLayout bar = new LinearLayout(this);
        bar.setGravity(Gravity.CENTER_VERTICAL);
        heading = rows.text(23,WHITE,true);
        bar.addView(heading,new LinearLayout.LayoutParams(0,-2,1));
        status = rows.text(12,SUB,false);
        status.setMaxWidth(dp(230));
        status.setPadding(0,0,dp(10),0);
        bar.addView(status);
        germanOnly=button("",() -> {
            prefs.edit().putBoolean("matchdayDE",!prefs.getBoolean("matchdayDE",true)).apply();
            render();
        });
        bar.addView(germanOnly);
        filter = button("",this::filter);
        bar.addView(filter);
        dartsSearch = button("Find darts channels",() -> navigate("Search","darts"));
        bar.addView(dartsSearch);
        bar.addView(button("Refresh",() -> {
            sources.refresh(true);
            fetchGames(true);
            message("Refreshing schedules and channels");
        }));
        bar.addView(button("+ Source",options::add));
        root.addView(bar,-1,dp(68));
        list = new ListView(this);
        list.setSelector(new ColorDrawable(0x00000000));
        list.setDivider(new ColorDrawable(0x00000000));
        list.setDividerHeight(dp(7));
        list.setAdapter(rows);
        list.setOnItemClickListener((parent,v,i,id) -> select(rows.getItem(i)));
        list.setOnItemLongClickListener((parent,v,i,id) -> {
            Item item = rows.getItem(i);
            if (!item.streams.isEmpty()) channelOptions(item);
            else select(item);
            return true;
        });
        list.setOnItemSelectedListener(new AdapterView.OnItemSelectedListener() {
            @Override public void onNothingSelected(AdapterView<?> parent) {}
            @Override public void onItemSelected(AdapterView<?> parent,View view,int i,long id) {
                ui.removeCallbacks(lookup);
                ui.postDelayed(lookup,650);
            }
        });
        empty = rows.text(16,SUB,false);
        empty.setSingleLine(false);
        empty.setGravity(Gravity.CENTER);
        empty.setPadding(dp(20),0,dp(20),0);
        list.setEmptyView(empty);
        root.addView(list,new LinearLayout.LayoutParams(-1,0,1));
        root.addView(empty,new LinearLayout.LayoutParams(-1,0,1));
        hint = rows.text(12,SUB,false);
        root.addView(hint,-1,dp(32));
        setContentView(root);
    }

    private final Runnable lookup = () -> {
        Item selected = (Item)list.getSelectedItem();
        if (active && playback == null && list.hasFocus() && selected != null &&
            !rows.sports && selected.show == null) sources.lookup(selected.first());
    };

    void navigate(String tab, String search) {
        section = tab;
        category = "";
        query = search;
        if (tab.equals("Sports")) competition = Fixtures.FILTERS[0];
        for (int i=1; i<tabs.getChildCount(); i++) {
            View button = tabs.getChildAt(i);
            boolean selected = TABS[i-1].equals(tab);
            button.setActivated(selected);
            if (selected) button.requestFocus();
        }
        rows.items = Collections.emptyList();
        rows.notifyDataSetChanged();
        render();
    }

    private void filter() {
        if (section.equals("Sports")) {
            options.pick("Competition",Fixtures.FILTERS,i -> { competition=Fixtures.FILTERS[i]; render(); });
        } else {
            Set<String> categories = new TreeSet<>(String.CASE_INSENSITIVE_ORDER);
            for (Channel c : sources.channels) categories.add(c.category());
            List<String> values = new ArrayList<>(categories);
            values.add(0,"All categories");
            options.pick("Category",values.toArray(new String[0]),i -> { category=i==0 ? "" : values.get(i); render(); });
        }
    }

    void render() {
        if (isDestroyed()) return;
        boolean sport = section.equals("Sports");
        heading.setText(sport ? "Matchday" : query.isEmpty() ? section : "“"+query+"”");
        status.setText(sources.status());
        boolean deOnly=prefs.getBoolean("matchdayDE",true);
        germanOnly.setVisibility(sport ? View.VISIBLE : View.GONE);
        germanOnly.setText(deOnly ? "✓ DE only" : "DE only · Off");
        germanOnly.setActivated(deOnly);
        boolean dartsOnly = sport && competition.equals("Darts");
        status.setVisibility(dartsOnly ? View.GONE : View.VISIBLE);
        dartsSearch.setVisibility(dartsOnly ? View.VISIBLE : View.GONE);
        filter.setMaxWidth(dp(180));
        filter.setText((sport ? competition : category.isEmpty() ? "All categories" : category)+"  ▾");
        hint.setText(sport ? "Football by ESPN   ·   Darts from TV guide   ·   Local times       "+fixtureState :
            "OK   Play       Right or hold OK   Channel options       Back   Return       "+ (prefs.getBoolean("auto",true) ? "Auto quality on" : "Auto quality off"));
        int token = ++generation;
        Data data = new Data(sources.channels,sources.guide,new HashSet<>(stars),new ArrayList<>(history),
            new HashSet<>(hidden),System.currentTimeMillis()/1000);
        String tab=section, group=category, search=query, league=competition;
        List<Game> calendar=games;
        boolean auto=prefs.getBoolean("auto",true);
        if (rendering != null) rendering.cancel(false);
        rendering = work.submit(() -> {
            List<Item> result = sport ? data.sports(calendar,league,deOnly) : data.channels(tab,group,search,auto);
            ui.post(() -> {
                if (token != generation || isDestroyed()) return;
                Item previous = (Item)list.getSelectedItem();
                int top = list.getSelectedView()==null ? 0 : list.getSelectedView().getTop();
                boolean focused = list.hasFocus();
                rows.items=result;
                rows.sports=sport;
                rows.notifyDataSetChanged();
                if (previous != null && focused) {
                    for (int i=0; i<result.size(); i++) if (result.get(i).key.equals(previous.key)) {
                        list.setSelectionFromTop(i,top);
                        break;
                    }
                }
                empty.setText(league.equals("Darts") && sport ? "No darts broadcasts in your guide. Try Find darts channels." :
                    sport ? (fetching ? "Checking fixtures…" : "No fixtures listed for the next three days. Try another competition or refresh.") :
                    sources.sources.isEmpty() ? "Choose + Source to connect your Xtream account or M3U playlist." :
                    tab.equals("Favorites") ? "Hold OK on a live channel to add a favorite." :
                    tab.equals("History") ? "Channels you watch will appear here." : "No matching channels. Try a different search or category.");
            });
        });
    }

    private void fetchGames(boolean manual) {
        if (fetching) return;
        fetching=true;
        matches.execute(() -> {
            Fixtures.Result result = fixtures.fetch(network,manual);
            ui.post(() -> {
                if (isDestroyed()) return;
                fetching=false;
                games=result.games();
                fixtureState=result.failures()==15 ? "Fixtures unavailable" : result.failures()>0 ?
                    "Some fixtures unavailable" : "Updated "+time(System.currentTimeMillis()/1000,false);
                if (section.equals("Sports")) render();
            });
        });
    }

    private final Runnable tick = new Runnable() {
        public void run() {
            if (!active) return;
            if (playback == null) {
                sources.refresh(false);
                if (section.equals("Sports")) fetchGames(false);
                render();
            }
            ui.postDelayed(this,60000);
        }
    };

    private void select(Item item) {
        if (!rows.sports) {
            if (section.equals("Hidden")) channelOptions(item);
            else play(item.streams);
            return;
        }
        List<Channel> choices=item.choices();
        if (choices.isEmpty() && !item.unassigned.isEmpty()) browsePremier(item);
        else if (choices.isEmpty() && item.active()) navigate("Search",item.findQuery());
        else if (choices.isEmpty()) {
            AlertDialog.Builder dialog=new AlertDialog.Builder(this).setTitle(item.title)
                .setMessage(item.label+"   ·   "+time(item.start,true)+(item.show == null ?
                    "\nNot in the TV guide yet. Channels are matched up to 24 hours before kickoff." :
                    " – "+time(item.show.stop(),false)+"\nNo DE stream matched"))
                .setPositiveButton("OK",null);
            if (item.game != null) dialog.setNeutralButton("Find channel",(d,w) -> navigate("Search",item.findQuery()));
            dialog.show();
        } else {
            String[] names=new String[choices.size()+1+(item.unassigned.isEmpty()?0:1)];
            if (!item.unassigned.isEmpty()) names[names.length-1]="Browse other Premier League channels";
            names[0]="Auto   ·   Best available, retry on failure";
            for (int i=0; i<choices.size(); i++) {
                Channel c=choices.get(i);
                names[i+1]=c.name()+"   ·   "+sourceName(c);
            }
            boolean early=choices==item.upcoming;
            // Until coverage starts the channel shows its current programme.
            String title=early ? "Tune in · broadcast starts "+time(item.coverage,false)+" · "+item.title :
                "Choose quality · "+item.title;
            options.pick(title,names,i -> {
                if (i>choices.size()) browsePremier(item);
                else play(i==0 ? choices : Collections.singletonList(choices.get(i-1)));
            });
        }
    }

    private void browsePremier(Item item) {
        String[] names=new String[item.unassigned.size()];
        for (int i=0; i<names.length; i++) {
            Channel c=item.unassigned.get(i);
            names[i]=c.name()+"   ·   "+sourceName(c);
        }
        options.pick("Premier League · Match unspecified in TV guide",names,
            i -> play(Collections.singletonList(item.unassigned.get(i))));
    }

    private void channelOptions(Item item) {
        Channel c=item.first();
        options.pick(c.name(),new String[]{stars.contains(c.key()) ? "Remove favorite" : "Add favorite",
            "Choose stream",hidden.contains(c.key()) ? "Unhide channel" : "Hide channel","Remove from history"},i -> {
            if (i==1) {
                String[] names=new String[item.streams.size()];
                for (int n=0; n<names.length; n++) names[n]=item.streams.get(n).name();
                options.pick("Choose stream",names,n -> play(Collections.singletonList(item.streams.get(n))));
                return;
            }
            if (i==3) { history.remove(c.key()); saveHistory(); }
            else {
                Set<String> set=i==0 ? stars : hidden;
                if (!set.add(c.key())) set.remove(c.key());
                prefs.edit().putStringSet(i==0 ? "stars" : "hidden",new HashSet<>(set)).apply();
            }
            render();
        });
    }

    void watched(Channel c) {
        history.remove(c.key());
        history.add(0,c.key());
        if (history.size()>100) history.remove(history.size()-1);
        saveHistory();
    }

    void saveHistory() { prefs.edit().putString("history",new JSONArray(history).toString()).apply(); }

    private void play(List<Channel> streams) {
        if (playback == null) playback = new Playback(this,streams);
    }

    void stopPlayback() {
        if (playback == null) return;
        playback.close();
        playback=null;
        list.requestFocus();
        render();
    }

    @Override public boolean dispatchKeyEvent(KeyEvent event) {
        if (playback == null && list.hasFocus() && event.getAction() == KeyEvent.ACTION_DOWN) {
            int key = event.getKeyCode();
            boolean hold = (key == KeyEvent.KEYCODE_DPAD_CENTER || key == KeyEvent.KEYCODE_ENTER)
                && event.isLongPress();
            if (hold || key == KeyEvent.KEYCODE_MENU || key == KeyEvent.KEYCODE_DPAD_RIGHT) {
                Item item = (Item)list.getSelectedItem();
                if (item != null && !item.streams.isEmpty() && (!rows.sports || item.active())) {
                    list.cancelLongPress();
                    list.setPressed(false);
                    channelOptions(item);
                    return true;
                }
            }
        }
        return super.dispatchKeyEvent(event);
    }

    @Override public void onBackPressed() {
        if (playback != null) stopPlayback();
        else if (list.hasFocus()) tabs.getChildAt(Math.max(1,Arrays.asList(TABS).indexOf(section)+1)).requestFocus();
        else if (!section.equals("Sports") || !competition.equals(Fixtures.FILTERS[0])) navigate("Sports","");
        else super.onBackPressed();
    }

    @Override public void onWindowFocusChanged(boolean focus) {
        super.onWindowFocusChanged(focus);
        if (focus) getWindow().getDecorView().setSystemUiVisibility(
            View.SYSTEM_UI_FLAG_IMMERSIVE_STICKY | View.SYSTEM_UI_FLAG_HIDE_NAVIGATION |
            View.SYSTEM_UI_FLAG_FULLSCREEN | View.SYSTEM_UI_FLAG_LAYOUT_STABLE |
            View.SYSTEM_UI_FLAG_LAYOUT_FULLSCREEN | View.SYSTEM_UI_FLAG_LAYOUT_HIDE_NAVIGATION);
    }

    @Override protected void onStart() { super.onStart(); active=true; tick.run(); }
    @Override protected void onStop() {
        active=false;
        ui.removeCallbacks(tick);
        stopPlayback();
        super.onStop();
    }

    @Override protected void onDestroy() {
        sources.close();
        rows.close();
        matches.shutdownNow();
        network.shutdownNow();
        work.shutdownNow();
        ui.removeCallbacksAndMessages(null);
        super.onDestroy();
    }
}

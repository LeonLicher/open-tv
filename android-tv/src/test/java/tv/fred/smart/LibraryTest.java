package tv.fred.smart;

import org.junit.Test;
import org.json.JSONObject;
import org.kxml2.io.KXmlParser;
import java.io.*;
import java.nio.charset.StandardCharsets;
import java.util.*;

import static org.junit.Assert.*;
import static tv.fred.smart.Library.*;
import static tv.fred.smart.Browse.*;

public class LibraryTest {
    @Test public void desktopXtreamAddressesWorkOnFirstSaveAndUpgrade() throws Exception {
        String base="http://example.org:8080/subdir";
        for (String suffix : List.of("", "/", "/player_api.php", "/player_api.php/",
                "/PLAYER_API.PHP?username=old&password=old#fragment")) {
            String url=base+suffix;
            Feeds.Source s=new Feeds.Source("id","Test",url,"someone","pass","");
            Feeds.Source saved=Feeds.Source.read(s.json().put("url",url));
            assertEquals(s,saved);
            assertEquals(base+"/player_api.php?username=someone&password=pass&action=get_live_streams",s.api("get_live_streams"));
            assertEquals(base+"/xmltv.php?username=someone&password=pass",s.guide());
            assertEquals(base+"/live/someone/pass/123.ts",s.stream("123"));
        }
        String playlist=base+"/get.php?username=user&password=pass&type=m3u_plus";
        assertEquals(playlist,new Feeds.Source("id","Test",playlist,"","","").url());
    }

    @Test public void failuresDoNotExposeCredentials() {
        assertTrue(Feeds.failure(new Feeds.HttpError(404)).contains("Address"));
        assertTrue(Feeds.failure(new Feeds.HttpError(403)).contains("Access denied"));
        assertFalse(Feeds.failure(new IOException("http://server/?password=secret")).contains("secret"));
    }

    @Test public void keyboardCoversGermanAndUrlCharacters() {
        assertEquals(44,GermanKeyboard.LETTERS.length());
        assertEquals(44,GermanKeyboard.SYMBOLS.length());
        assertTrue(GermanKeyboard.LETTERS.contains("qwertzuiopü"));
        String keys=GermanKeyboard.LETTERS+GermanKeyboard.SYMBOLS;
        for (char c : "äöüß:/?#@&=+%.-_".toCharArray()) assertTrue(keys.indexOf(c)>=0);
    }

    @Test public void editedSourcesKeepTheirIdAndTypeAcrossRestarts() throws Exception {
        for (Feeds.Source source : Arrays.asList(
            new Feeds.Source("saved","Köln","https://example.org","user","päss",""),
            new Feeds.Source("saved","Köln","https://example.org/list","","","https://example.org/xml"))) {
            Feeds.Source reloaded=Feeds.Source.read(source.json());
            assertEquals(source,reloaded);
            assertEquals(source.xtream(),reloaded.xtream());
        }
    }

    private final Channel hd = channel("a","1","DE: DAZN 1 HD","x");
    private final Channel uhd = channel("a","2","DE: DAZN 1 UHD [HEVC] 50fps","");
    private final Channel other = channel("b","1","DE: DAZN 1 FHD","y");
    private final Channel english = channel("b","2","UK: Stadium 4K","z");
    private final List<Channel> channels = Arrays.asList(hd,uhd,other,english);
    private final Game game = new Game("g","Bundesliga",100,true,
        Team.make("Bayern Munich","Bayern",""),Team.make("Borussia Dortmund","Dortmund",""));

    private static Channel channel(String src,String id,String name,String guide) {
        return Channel.create(src,id,name,"Sport","https://example.org/"+id,guide,false);
    }

    private Data data(Map<String,List<Show>> guide) {
        return new Data(channels,guide,Set.of(hd.key()),List.of(uhd.key(),hd.key()),Set.of(),120);
    }

    @Test public void preMatchAndConferenceAreSeparate() {
        Game upcoming=new Game("7","2. Bundesliga",3600,false,Team.make("Hannover 96","Hannover 96",""),
            Team.make("Kaiserslautern","Kaiserslautern",""));
        Show venue=new Show("2. BL","Aus der Arena in Hannover, Deutschland",100,5000);
        Show conference=new Show("2. BL: Sonntags-Konferenz","",100,5000);
        Data source=data(Map.of(hd.key(),List.of(venue),uhd.key(),List.of(conference),english.key(),List.of(venue)));
        List<Item> result=source.sports(List.of(upcoming),"2. Bundesliga",true);
        assertEquals(2,result.size());
        assertTrue(result.get(0).conference);
        assertEquals(List.of(uhd),result.get(0).streams);
        assertTrue(result.get(1).active());
        assertFalse(result.get(1).live);
        assertEquals(List.of(hd),result.get(1).streams);
        assertEquals(2,source.sports(List.of(upcoming),"All sports",false).get(1).streams.size());
        for (String title : List.of("Bundesliga","2. BL: Highlights","2. BL Multiview","Konferenz"))
            assertNull(match(new Show(title,venue.text(),100,5000),List.of(upcoming)));
    }

    @Test public void upcomingCoverageRequiresTheRightTimeAndLeague() {
        Game next=new Game("8","Bundesliga",4500,false,game.home(),game.away());
        Show early=new Show("BL","Bayern BVB",500,6000);
        Show later=new Show("Bundesliga","Bayern BVB",700,6000);
        Data source=data(Map.of(hd.key(),List.of(later),english.key(),List.of(early)));
        Item item=source.sports(List.of(next),"All sports",true).get(0);
        assertFalse(item.active());
        assertEquals(700,item.coverage);
        assertEquals(500,source.sports(List.of(next),"All sports",false).get(0).coverage);
        assertNull(match(new Show("Premier League","Bayern BVB",100,6000),List.of(next)));
        Game distant=new Game("9","Bundesliga",200000,false,game.home(),game.away());
        assertEquals(0,source.sports(List.of(distant),"All sports",false).get(0).coverage);
    }

    @Test public void clubPrefixesAndGenericSlotsMatchButReplaysDoNot() {
        Game freiburg=new Game("1","Bundesliga",10000,false,Team.make("SC Freiburg","Freiburg",""),
            Team.make("VfB Stuttgart","Stuttgart",""));
        Game union=new Game("2","Bundesliga",17200,false,Team.make("Union Berlin","Union",""),
            Team.make("VfB Stuttgart","Stuttgart",""));
        List<Game> games=List.of(freiburg,union);
        assertSame(freiburg,match(new Show("Bundesliga 26/27","",7300,16300),games).game());
        assertNull(match(new Show("Bundesliga 26/27","",7300,8800),games));
        assertNull(match(new Show("Frauen Bundesliga 26/27","",7300,16300),games));
        String venue="bl aus dem europa-park stadion in freiburg.";
        assertNull(match(new Show("BL",venue,17200,24400),games));
        assertSame(freiburg,match(new Show("BL",venue,7300,16300),games).game());
    }

    @Test public void premierLeagueUsesStadiumEvenInAdvance() throws Exception {
        Game spurs=Fixtures.parse(new JSONObject("""
            {"events":[{"id":"spurs","date":"2026-12-26T15:00Z","status":{"type":{"state":"pre","name":"STATUS_SCHEDULED"}},
            "competitions":[{"venue":{"fullName":"Tottenham Hotspur Stadium"},"competitors":[
            {"homeAway":"home","team":{"displayName":"Tottenham Hotspur"}},
            {"homeAway":"away","team":{"displayName":"Bournemouth"}}]}]}]}"""),"Premier League").get(0);
        Game everton=new Game("everton","Premier League",spurs.start(),false,
            Team.make("Everton","Everton",""),Team.make("Sunderland","Sunderland",""),"Hill Dickinson Stadium");
        List<Game> games=List.of(spurs,everton);
        long now=spurs.start()-4*3600;
        String xml="""
            <tv><programme channel="x" start="20261226145000 +0000" stop="20261226170000 +0000">
            <title>PL</title><desc>Aus dem Tottenham Hotspur Stadion in London.</desc></programme></tv>""";
        Show listing=Guide.parse(new KXmlParser(),new ByteArrayInputStream(xml.getBytes(StandardCharsets.UTF_8)),
            Set.of("x"),now).get("x").get(0);
        assertSame(spurs,match(listing,games).game());
        assertSame(everton,match(new Show("PL","Aus dem Hill Dickinson Stadium in Liverpool.",
            listing.start(),listing.stop()),games).game());
        assertNull(match(new Show("PL","Aus einem anderen Stadion in London.",listing.start(),listing.stop()),games));
        assertNull(match(new Show("PL: Highlights",listing.text(),listing.start(),listing.stop()),games));
    }

    @Test public void unnamedPremierLeagueChannelsAreManualOnly() {
        Game spurs=new Game("1","Premier League",100,true,game.home(),game.away(),"Tottenham Hotspur Stadium");
        Game fulham=new Game("2","Premier League",100,true,game.home(),game.away(),"Craven Cottage");
        Show named=new Show("PL","Aus dem Tottenham Hotspur Stadion in London.",90,7200);
        Show generic=new Show("Fußball: England, Premier League","",90,7200);
        Data source=data(Map.of(hd.key(),List.of(named),uhd.key(),List.of(generic),english.key(),List.of(generic)));
        List<Game> games=List.of(spurs,fulham);
        List<Item> rows=source.sports(games,"Premier League",true);
        assertEquals(2,rows.size());
        for (Item row : rows) {
            assertEquals(List.of(uhd),row.unassigned);
            assertEquals(row.game==spurs ? List.of(hd) : List.of(),row.choices());
        }
        assertEquals(2,source.sports(games,"Premier League",false).get(0).unassigned.size());
        Item only=source.sports(List.of(fulham),"Premier League",true).get(0);
        assertEquals(List.of(uhd),only.choices());
        assertTrue(only.unassigned.isEmpty());
    }

    @Test public void upcomingGamesCanBeTunedEarly() {
        Game later=new Game("8","Bundesliga",20000,false,game.home(),game.away());
        Show now=new Show("Bayern vs BVB","",100,200), next=new Show("Bundesliga: Bayern - BVB","",19000,26000);
        Item item=data(Map.of(hd.key(),List.of(next),uhd.key(),List.of(now,next))).sports(List.of(later),"All sports",false).get(0);
        assertFalse(item.active());
        assertEquals(19000,item.coverage);
        assertEquals(List.of(uhd,hd),item.upcoming);
        assertSame(item.upcoming,item.choices());
    }

    @Test public void overlappingDartsSessionsAreOneRow() {
        Show german=new Show("Darts-WM","",100,300), uk=new Show("PDC World Championship","",150,400);
        List<Item> rows=data(Map.of(hd.key(),List.of(german),english.key(),List.of(uk))).sports(List.of(),"Darts",false);
        assertEquals(1,rows.size());
        assertEquals("Darts-WM",rows.get(0).title);
        assertEquals(400,rows.get(0).show.stop());
        assertEquals(List.of(hd,english),rows.get(0).streams);
    }

    @Test public void sportsSchedulesDecodeAndDropExpiredListings() throws Exception {
        java.util.function.Function<String,String> b64=t -> Base64.getEncoder().encodeToString(t.getBytes(StandardCharsets.UTF_8));
        JSONObject body=new JSONObject().put("epg_listings",new org.json.JSONArray()
            .put(new JSONObject().put("title",b64.apply("Bundesliga")).put("description",b64.apply("SC Freiburg - VfB Stuttgart"))
                .put("start_timestamp","2000").put("stop_timestamp","9000"))
            .put(new JSONObject().put("title",b64.apply("Vorher")).put("start_timestamp",100).put("stop_timestamp",500)));
        List<Show> shows=Feeds.listings(body,1000);
        assertEquals(1,shows.size());
        assertEquals("Bundesliga",shows.get(0).title());
        assertEquals("bundesliga sc freiburg - vfb stuttgart",shows.get(0).text());
        assertEquals(2000,shows.get(0).start());
    }

    @Test public void numberedFeedsShareOnlyUniqueMatches() {
        String feed="DE: Sky Sport Bundesliga 2 ";
        Channel a=channel("a","1",feed+"HD","x"), b=channel("a","2",feed+"Future++","y");
        Channel alt=channel("a","3",feed+"FHD+ (SPIELZEIT)","z");
        Channel other=channel("b","4",feed+"4K","x");
        Channel ten=channel("a","5","DE: Sky Sport Bundesliga 20 HD","x");
        Show match=new Show("Bayern vs BVB","",100,200);
        Map<String,List<Show>> guide=new HashMap<>();
        guide.put(a.key(),List.of(match));
        Data source=new Data(List.of(a,b,alt,other,ten),guide,Set.of(),List.of(),Set.of(),120);
        assertEquals(List.of(alt,a,b),source.sports(List.of(game),"All sports",true).get(0).streams);
        guide.put(b.key(),List.of(new Show("Bundesliga Konferenz","",100,200)));
        for (Item row : source.sports(List.of(game),"All sports",true)) assertEquals(1,row.streams.size());
        assertEquals(63,alt.quality());
        assertEquals("DE: Sky Sport Bundesliga 2",alt.base());
        assertEquals(66,channel("a","1","Sky FH++","").quality());
        assertEquals(66,channel("a","1","Sky FHD++","").quality());
    }

    @Test public void germanFilterRecognizesDifferentPrefixesAndDarts() {
        for (String name : List.of("de: Test","DE | Test","[VIP DE] Test","[DE] Test"))
            assertTrue(german(channel("a","1",name,"")));
        Show darts=new Show("PDC Darts","",100,200);
        Item row=data(Map.of(english.key(),List.of(darts))).sports(List.of(),"Darts",true).get(0);
        assertTrue(row.streams.isEmpty());
        assertEquals("Darts",row.findQuery());
    }

    @Test public void qualityAndGrouping() {
        assertEquals("DE: DAZN 1",uhd.base());
        assertEquals("Sport+",channel("a","1","Sport+ (H.265)","").base());
        int previous = 100;
        for (String token : List.of("4K","1440p","Full HD","HD++","HD+","720p","AVC","576i")) {
            int rank = channel("a","0","TV "+token,"").quality();
            assertTrue(rank < previous);
            previous = rank;
        }
        List<Item> items = data(Map.of()).channels("Live TV","","",true);
        assertEquals(3,items.size());
        assertEquals(List.of(uhd,hd),items.get(0).streams);
        assertEquals(4,data(Map.of()).channels("Live TV","","",false).size());
        assertEquals(List.of(hd),data(Map.of()).channels("Favorites","","",true).get(0).streams);
        assertEquals(2,data(Map.of()).channels("History","","",true).size());
        assertEquals(uhd,data(Map.of()).channels("History","","",true).get(0).first());
    }

    @Test public void matchRequiresTwoClubsAndUniqueLiveEvent() {
        assertSame(game,match(new Show("Bayern München gegen BVB","",100,200),List.of(game)).game());
        for (String s : List.of("Bayern", "Bayern BVB highlights","Bayern BVB Frauen","Bayern BVB Konferenz","Bayern BVB2"))
            assertNull(match(new Show(s,"",100,200),List.of(game)));
        assertNull(match(new Show("Bayern BVB","",100,200),List.of(game,game)));
    }

    @Test public void matchUsesGermanFirstAndOmitsHiddenStreams() {
        Show p = new Show("Bayern vs BVB","",100,200);
        Map<String,List<Show>> guide=Map.of(hd.key(),List.of(p),english.key(),List.of(p));
        assertEquals(List.of(hd,english),data(guide).sports(List.of(game),"All sports",false).get(0).streams);
        Data hidden=new Data(channels,guide,Set.of(),List.of(),Set.of(hd.key()),120);
        assertEquals(List.of(english),hidden.sports(List.of(game),"Bundesliga",false).get(0).streams);
    }

    @Test public void parseXmlAndSearchDescriptions() throws Exception {
        String xml = """
            <tv>
            <programme channel="x" start="20261218190000 +0100" stop="20261218210000 +0100">
            <title>PDC Darts</title><sub-title>Final</sub-title><desc>Winter tournament</desc></programme>
            <programme channel="x" start="20261218210000 +0100" stop="20261218220000 +0100">
            <title>Darts Highlights</title></programme></tv>""";
        long now=Guide.timestamp("20261218183000 +0000");
        Map<String,List<Show>> guide=Guide.map(channels,Guide.parse(new KXmlParser(),
            new ByteArrayInputStream(xml.getBytes(StandardCharsets.UTF_8)),Set.of("x"),now));
        assertEquals(guide.get(hd.key()),guide.get(uhd.key()));
        Data data=new Data(channels,guide,Set.of(),List.of(),Set.of(),now);
        List<Item> items=data.sports(List.of(),"Darts",false);
        assertEquals(1,items.size());
        assertTrue(items.get(0).live);
        assertEquals("PDC Darts – Final",items.get(0).title);
        assertEquals(List.of(uhd,hd),items.get(0).streams);
        assertEquals(1,data.channels("Search","","tournament winter",true).size());
        assertEquals(0,data.channels("Search","","highlights",true).size());
    }

    @Test public void onlyFillMissingGuideIdsFromSameSource() {
        Channel regional=channel("a","4","DE: DAZN 1 SD","local");
        Channel foreign=channel("b","5","DE: DAZN 1 SD","");
        List<Show> slots=List.of(new Show("PDC Darts","",100,200));
        Map<String,List<Show>> guide=Guide.map(List.of(hd,uhd,regional,foreign),Map.of("x",slots));
        assertEquals(slots,guide.get(uhd.key()));
        assertFalse(guide.containsKey(regional.key()));
        assertFalse(guide.containsKey(foreign.key()));
    }

    @Test public void parsePlaylist() throws Exception {
        String list="#EXTM3U\n#EXTINF:-1 tvg-id=\"x\" group-title=\"Live, UK\",Sport 1 HD\nhttps://example.org/tv.m3u8\n";
        Feeds.Source s=new Feeds.Source("a","Test","https://example.org/list","","","");
        Channel c=Feeds.playlist(s,new ByteArrayInputStream(list.getBytes(StandardCharsets.UTF_8))).get(0);
        assertEquals("Sport 1",c.base());
        assertEquals("Live, UK",c.category());
        assertEquals("x",c.guide());
    }

    @Test public void xtreamEscapesLogin() {
        Feeds.Source s=new Feeds.Source("a","Test","https://example.org","user name","a+b/?","");
        assertEquals("https://example.org/live/user%20name/a%2Bb%2F%3F/1.ts",s.stream("1"));
        assertTrue(s.guide().endsWith("username=user%20name&password=a%2Bb%2F%3F"));
    }

    @Test public void fixturesNeverExposeScores() throws Exception {
        List<Game> games=Fixtures.parse(new JSONObject("""
            {"events":[{"id":"91","date":"2026-03-10T17:45Z","status":{"type":{"state":"in"}},
            "competitions":[{"competitors":[{"homeAway":"away","team":{"displayName":"Bremen"},"score":"secret"},
            {"homeAway":"home","team":{"displayName":"Mainz"}}]}]}]}"""),"Bundesliga");
        assertEquals(1,games.size());
        assertEquals("Mainz",games.get(0).home().name());
        assertFalse(games.toString().contains("secret"));
    }
}

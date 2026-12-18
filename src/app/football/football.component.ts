import { Component, EventEmitter, OnDestroy, OnInit, Output } from "@angular/core";
import { invoke } from "@tauri-apps/api/core";
import { ToastrService } from "ngx-toastr";
import { ErrorService } from "../error.service";
import { Channel } from "../models/channel";
import { StreamPlayer } from "../stream-player";

const leagues = {
  "ger.1": "Bundesliga",
  "ger.2": "2. Bundesliga",
  "uefa.champions": "Champions League",
  "ger.dfb_pokal": "DFB-Pokal",
  "eng.1": "Premier League",
  darts: "Darts",
};
type League = keyof typeof leagues;
interface Team { name: string; short: string; logo?: string }
interface Fixture {
  id: string;
  kickoff: number;
  league: Exclude<League, "darts">;
  live: boolean;
  home: Team;
  away: Team;
}
interface Schedule { fixtures: Fixture[]; unavailable: League[] }
type Broadcast = Channel & { programme: NonNullable<Channel["programme"]> };
interface Darts {
  id: string;
  league: "darts";
  kickoff: number;
  live: boolean;
  channel: Broadcast;
}
type SportsEvent = Fixture | Darts;
interface Group { date: number; games: SportsEvent[] }

@Component({
  selector: "app-football",
  templateUrl: "./football.component.html",
  styleUrl: "./football.component.css",
})
export class FootballComponent implements OnInit, OnDestroy {
  @Output() find = new EventEmitter<string>();
  readonly leagues = leagues;
  readonly competitions = Object.keys(leagues) as League[];
  selected?: League;
  live: SportsEvent[] = [];
  dartsReady = false;
  dartsUnavailable = false;
  private dartsLoading = false;
  private broadcasts: Broadcast[] = [];
  days: Group[] = [];
  streams: Record<string, Channel> = {};
  players = new Map<string, StreamPlayer>();
  unavailable: string[] = [];
  loading = false;
  matching = false;
  updated?: number;
  private fixtures: Fixture[] = [];
  private timer?: ReturnType<typeof setTimeout>;
  private destroyed = false;
  private lookup = 0;

  constructor(private toast: ToastrService, private error: ErrorService) {}

  ngOnInit() {
    void this.refresh();
  }

  select(league?: League) {
    this.selected = league;
    const now = Date.now() / 1000;
    const end = new Date();
    end.setHours(0, 0, 0, 0);
    end.setDate(end.getDate() + 3);
    const darts = this.broadcasts
      .filter(({ programme: p }) => p.stop > now && p.start < end.getTime() / 1000)
      .map((channel): Darts => ({
        id: "darts-" + channel.programme.start + "-" + channel.programme.title.toLowerCase(),
        league: "darts",
        kickoff: channel.programme.start,
        live: channel.programme.start <= now,
        channel,
      }));
    const visible = [...this.fixtures, ...darts]
      .filter(game => !league || game.league === league)
      .sort((a, b) => a.kickoff - b.kickoff);
    this.live = visible.filter(game => game.live);
    const groups = new Map<string, Group>();
    for (const game of visible) {
      if (game.live) continue;
      const date = game.kickoff * 1000;
      const key = new Date(date).toDateString();
      if (!groups.has(key)) groups.set(key, { date, games: [] });
      groups.get(key)!.games.push(game);
    }
    this.days = [...groups.values()];
  }

  get offline() {
    return this.unavailable.length === this.competitions.length - 1 && !this.fixtures.length;
  }

  get ready() {
    if (this.selected === "darts") return this.dartsReady && !this.dartsUnavailable;
    return (!!this.updated && !this.offline) || (!this.selected && !!(this.live.length || this.days.length));
  }

  private async refreshDarts() {
    if (this.dartsLoading) return;
    this.dartsLoading = true;
    try {
      this.broadcasts = await invoke<Broadcast[]>("darts_schedule");
      this.dartsUnavailable = false;
    } catch {
      this.broadcasts = [];
      this.dartsUnavailable = true;
    } finally {
      this.dartsLoading = false;
      this.dartsReady = true;
      if (!this.destroyed) this.select(this.selected);
    }
  }

  async refresh(manual = false) {
    if (this.loading || this.destroyed) return;
    clearTimeout(this.timer);
    this.loading = true;
    void this.refreshDarts();
    try {
      const result = await invoke<Schedule>("football_schedule", { manual });
      if (this.destroyed) return;
      this.fixtures = result.fixtures;
      this.unavailable = result.unavailable.map(key => leagues[key]);
      this.updated = Date.now();
      this.select(this.selected);
      if (this.fixtures.some(game => game.live)) {
        if (!this.matching) void this.matchStreams();
      } else {
        this.lookup++;
        this.matching = false;
        this.streams = {};
      }
    } catch {
      this.fixtures = [];
      this.select(this.selected);
      this.unavailable = this.competitions.filter(key => key !== "darts").map(key => leagues[key]);
    } finally {
      this.loading = false;
      if (!this.destroyed) this.timer = setTimeout(() => this.refresh(), 60000);
    }
  }

  private async matchStreams() {
    const request = ++this.lookup;
    this.matching = true;
    try {
      const streams = await invoke<Record<string, Channel>>("football_streams");
      if (request === this.lookup) this.streams = streams;
    } catch {
      if (request === this.lookup) this.streams = {};
    } finally {
      if (request === this.lookup) this.matching = false;
    }
  }

  streamFor(game: SportsEvent) {
    return game.league === "darts" ? game.channel : this.streams[game.id];
  }

  async watch(game: SportsEvent) {
    const player = this.players.get(game.id);
    if (player) return player.stop();
    const channel = this.streamFor(game);
    if (!channel) {
      this.find.emit(game.league === "darts" ? "Darts" : game.home.short);
      return;
    }
    const session = new StreamPlayer(this.toast, this.error);
    this.players.set(game.id, session);
    try {
      await session.play(channel);
    } finally {
      this.players.delete(game.id);
    }
  }

  ngOnDestroy() {
    this.destroyed = true;
    this.lookup++;
    clearTimeout(this.timer);
    this.players.forEach(player => player.destroy());
  }
}

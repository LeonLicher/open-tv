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
};
type League = keyof typeof leagues;
interface Team { name: string; short: string; logo?: string }
interface Fixture {
  id: string;
  kickoff: number;
  league: League;
  live: boolean;
  home: Team;
  away: Team;
}
interface Schedule { fixtures: Fixture[]; unavailable: League[] }
interface Group { date: number; games: Fixture[] }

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
  live: Fixture[] = [];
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
    const visible = this.fixtures.filter(game => !league || game.league === league);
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
    return this.unavailable.length === this.competitions.length && !this.fixtures.length;
  }

  async refresh(manual = false) {
    if (this.loading || this.destroyed) return;
    clearTimeout(this.timer);
    this.loading = true;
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
      this.unavailable = Object.values(leagues);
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

  async watch(game: Fixture) {
    const player = this.players.get(game.id);
    if (player) return player.stop();
    const channel = this.streams[game.id];
    if (!channel) {
      this.find.emit(game.home.short);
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

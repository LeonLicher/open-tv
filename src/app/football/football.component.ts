import { Component, EventEmitter, OnDestroy, OnInit, Output } from "@angular/core";
import { invoke } from "@tauri-apps/api/core";
import { listen, UnlistenFn } from "@tauri-apps/api/event";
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
  conference?: boolean;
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
  deOnly = localStorage.getItem("matchdayDE") !== "false";
  picker?: { game: SportsEvent; channels: Channel[]; unassigned: Channel[] };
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
  private unlisten?: UnlistenFn;

  constructor(private toast: ToastrService, private error: ErrorService) {}

  ngOnInit() {
    void this.refresh();
    void this.watchGuide();
  }

  /** The backend refreshes the TV guide in the background; show it as soon as it lands. */
  private async watchGuide() {
    try {
      const unlisten = await listen("guide-updated", () => {
        void this.refreshDarts();
        if (!this.matching && this.fixtures.length) void this.matchStreams();
      });
      if (this.destroyed) unlisten();
      else this.unlisten = unlisten;
    } catch {
      // Without events the regular one-minute refresh still picks the guide up.
    }
  }

  select(league?: League) {
    this.selected = league;
    const now = Date.now() / 1000;
    const end = new Date();
    end.setHours(0, 0, 0, 0);
    end.setDate(end.getDate() + 3);
    const darts = this.sessions(this.broadcasts
      .filter(({ programme: p }) => p.stop > now && p.start < end.getTime() / 1000))
      .map((channel): Darts => ({
        id: "darts-" + channel.programme.start + "-" + channel.programme.title.toLowerCase(),
        league: "darts",
        kickoff: channel.programme.start,
        live: channel.programme.start <= now,
        channel,
      }));
    const conferences = new Map<string, Fixture>();
    for (const game of this.fixtures) {
      const id = "conference:" + game.league + ":" + game.kickoff;
      if ((this.streams[id] || this.coverage({ ...game, id })) && !conferences.has(id)) {
        conferences.set(id, { ...game, id, conference: true });
      }
    }
    const visible = [...conferences.values(), ...this.fixtures, ...darts]
      .filter(game => !league || game.league === league)
      .sort((a, b) => a.kickoff - b.kickoff);
    this.live = visible.filter(game => game.live || (game.league !== "darts" && this.options(game).length > 0));
    const groups = new Map<string, Group>();
    for (const game of visible) {
      if (this.live.includes(game)) continue;
      const date = game.kickoff * 1000;
      const key = new Date(date).toDateString();
      if (!groups.has(key)) groups.set(key, { date, games: [] });
      groups.get(key)!.games.push(game);
    }
    this.days = [...groups.values()];
  }

  /**
   * Channels in different countries title the same darts session differently.
   * Overlapping broadcasts are one session: one card, German channels first.
   */
  private sessions(broadcasts: Broadcast[]): Broadcast[] {
    const clusters: Broadcast[][] = [];
    let stop = -Infinity;
    for (const hit of [...broadcasts].sort((a, b) => a.programme.start - b.programme.start)) {
      if (hit.programme.start < stop) clusters[clusters.length - 1].push(hit);
      else clusters.push([hit]);
      stop = Math.max(hit.programme.start < stop ? stop : -Infinity, hit.programme.stop);
    }
    return clusters.map(hits => {
      const ordered = [...hits.filter(h => this.isDE(h)), ...hits.filter(h => !this.isDE(h))];
      const [primary, ...rest] = ordered;
      if (!rest.length) return primary;
      const channels = ordered.flatMap(({ alternatives, ...first }) => [first, ...(alternatives ?? [])]);
      const start = Math.min(...hits.map(h => h.programme.start));
      const seen = new Set<number | undefined>();
      const unique = channels.filter(c => !seen.has(c.id) && !!seen.add(c.id));
      return {
        ...unique[0],
        programme: { ...primary.programme, start, stop: Math.max(...hits.map(h => h.programme.stop)) },
        alternatives: unique.slice(1),
      } as Broadcast;
    });
  }

  private isDE(channel: Channel) {
    return /^(?:DE\s*[:|]|\[(?:[^\]]+ )?DE\])/i.test(channel.name?.trim() ?? "");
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
      if (this.fixtures.some(game => game.live || game.kickoff <= Date.now() / 1000 + 24 * 3600)) {
        if (!this.matching) void this.matchStreams();
      } else {
        this.lookup++;
        this.matching = false;
        this.streams = {};
        this.select(this.selected);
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
      if (request === this.lookup) {
        this.matching = false;
        this.select(this.selected);
      }
    }
  }

  coverage(game: SportsEvent) {
    return Object.keys(this.streams)
      .filter(key => key.startsWith("upcoming:") &&
        key.split(":").slice(2).join(":") === game.id && this.filtered(this.streams[key]).length)
      .map(key => Number(key.split(":")[1])).sort((a, b) => a - b)[0];
  }

  toggleDE() {
    this.deOnly = !this.deOnly;
    localStorage.setItem("matchdayDE", String(this.deOnly));
    this.select(this.selected);
  }

  options(game: SportsEvent): Channel[] {
    const hit = game.league === "darts" ? game.channel : this.streams[game.id];
    return this.filtered(hit);
  }

  /** Live streams first; otherwise the channels that will carry the event later. */
  choices(game: SportsEvent): Channel[] {
    const now = this.options(game);
    if (now.length || game.league === "darts") return now;
    const seen = new Set<number | undefined>();
    return Object.keys(this.streams)
      .filter(key => key.startsWith("upcoming:") && key.split(":").slice(2).join(":") === game.id)
      .sort((a, b) => Number(a.split(":")[1]) - Number(b.split(":")[1]))
      .flatMap(key => this.filtered(this.streams[key]))
      .filter(channel => !seen.has(channel.id) && !!seen.add(channel.id));
  }

  private filtered(hit?: Channel): Channel[] {
    if (!hit) return [];
    const { alternatives, ...first } = hit;
    const channels = [first, ...(alternatives ?? [])];
    return this.deOnly ? channels.filter(c => this.isDE(c)) : channels;
  }

  // These listings identify the league and time slot only. Never pass them to Auto.
  unassigned(game: SportsEvent): Channel[] {
    if (game.league !== "eng.1" || game.conference) return [];
    return this.choices({ ...game, id: "unassigned:" + game.league + ":" + game.kickoff });
  }

  choose(game: SportsEvent, dialog: HTMLDialogElement) {
    if (this.players.has(game.id)) return;
    const channels = this.choices(game);
    const unassigned = this.unassigned(game);
    if (!channels.length && !unassigned.length) {
      this.find.emit(game.league === "darts" ? "Darts" : game.conference ? "Konferenz" : game.home.short);
      return;
    }
    this.picker = { game, channels, unassigned };
    dialog.showModal();
  }

  async play(dialog: HTMLDialogElement, selected?: Channel) {
    if (!this.picker || (!selected && !this.picker.channels.length)) return;
    const { game, channels } = this.picker;
    dialog.close();
    this.picker = undefined;
    const channel = selected ?? { ...channels[0], alternatives: channels.slice(1) };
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
    this.unlisten?.();
    this.lookup++;
    clearTimeout(this.timer);
    this.players.forEach(player => player.destroy());
  }
}

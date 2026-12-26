import { CommonModule } from "@angular/common";
import { TestBed, fakeAsync, tick } from "@angular/core/testing";
import { clearMocks, mockIPC } from "@tauri-apps/api/mocks";
import { ToastrService } from "ngx-toastr";
import { ErrorService } from "../error.service";
import { HomeComponent } from "../home/home.component";
import { MemoryService } from "../memory.service";
import { MediaType } from "../models/mediaType";
import { startupView, ViewMode } from "../models/viewMode";
import { FootballComponent } from "./football.component";

describe("Football dashboard", () => {
  const toast = jasmine.createSpyObj<ToastrService>("toast", ["info"]);
  const errors = jasmine.createSpyObj<ErrorService>("errors", ["handleError"]);
  const match = {
    id: "11", league: "ger.1", kickoff: 1800000000, live: true,
    home: { name: "Bayern Munich", short: "Bayern" },
    away: { name: "Werder Bremen", short: "Bremen" },
  };
  const later = { ...match, id: "12", league: "ger.2", live: false, kickoff: 1800003600,
    home: { name: "Darmstadt", short: "Darmstadt" } };

  beforeEach(() => {
    TestBed.configureTestingModule({
      imports: [CommonModule],
      declarations: [FootballComponent],
      providers: [
        { provide: ToastrService, useValue: toast },
        { provide: ErrorService, useValue: errors },
      ],
    });
  });
  afterEach(() => clearMocks());

  it("starts on Football without fetching hundreds of channels and respects opt-out", async () => {
    const saved = localStorage.getItem("footballOnStart");
    try {
      localStorage.removeItem("footballOnStart");
      expect(startupView(ViewMode.Favorites)).toBe(ViewMode.Football);
      localStorage.setItem("footballOnStart", "false");
      expect(startupView(ViewMode.Favorites)).toBe(ViewMode.Favorites);
      spyOn(HomeComponent.prototype, "getSources");
      const memory = { Sources: new Map() } as MemoryService;
      const home = new HomeComponent(null!, memory, toast, errors, null!);
      home.filters = { source_ids: [1], media_types: [MediaType.livestream], view_type: ViewMode.Football,
        page: 1, use_keywords: false };
      const commands: string[] = [];
      mockIPC(async cmd => { commands.push(cmd); return []; });
      await home.load();
      expect(commands).toEqual([]);
      home.search = { nativeElement: document.createElement("input") };
      await home.findChannel("Bayern");
      expect(commands).toEqual(["search"]);
      expect(home.filters.query).toBe("Bayern");
      expect(home.footballOpen).toBeFalse();
      home.ngOnDestroy();
    } finally {
      if (saved == null) localStorage.removeItem("footballOnStart");
      else localStorage.setItem("footballOnStart", saved);
    }
  });

  it("renders fixtures, filters competitions and retries failed playback", fakeAsync(() => {
    const calls: string[] = [];
    mockIPC(async (cmd, args: any) => {
      if (cmd === "football_schedule") return { fixtures: [match, later], unavailable: [] };
      if (cmd === "darts_schedule") return [];
      if (cmd === "football_streams") return { "11": {
        id: 2, name: "DE: DAZN 1 QHD", alternatives: [{ id: 3, name: "UK: Sport UHD" }, { id: 1, name: "DE: DAZN 1 HD" }],
      }};
      if (cmd.startsWith("plugin:event|")) return 1;
      calls.push(cmd + "-" + (args.channel?.id ?? args.id));
      if (cmd === "play" && args.channel.id === 2) throw Error("offline");
      return undefined;
    });
    const fixture = TestBed.createComponent(FootballComponent);
    const el: HTMLElement = fixture.nativeElement;
    el.style.cssText = "width: 350px; display: block";
    fixture.detectChanges();
    tick();
    fixture.detectChanges();
    expect(el.querySelectorAll(".competitions button").length).toBe(7);
    expect(el.querySelector(".live")?.textContent).toContain("Werder Bremen");
    expect(el.querySelector(".day")?.textContent).toContain("Darmstadt");
    expect(el.scrollWidth).toBeLessThanOrEqual(350);
    el.querySelector<HTMLButtonElement>(".watch")!.click();
    fixture.detectChanges();
    expect(el.querySelector("dialog")?.open).toBeTrue();
    el.querySelector<HTMLButtonElement>(".auto")!.click();
    tick();
    expect(calls).toEqual(["play-2","play-1","add_last_watched-1"]);
    el.querySelectorAll<HTMLButtonElement>(".competitions button")[2].click();
    fixture.detectChanges();
    expect(el.querySelector(".live")).toBeNull();
    expect(el.querySelector(".day")?.textContent).toContain("Darmstadt");
    fixture.destroy();
  }));

  it("keeps ambiguous Premier League channels selectable but out of Auto", fakeAsync(() => {
    const played: number[] = [];
    const game = { ...match, league: "eng.1" };
    mockIPC(async (cmd, args: any) => {
      if (cmd === "football_schedule") return { fixtures: [game], unavailable: [] };
      if (cmd === "darts_schedule") return [];
      if (cmd === "football_streams") return {
        ["unassigned:eng.1:" + game.kickoff]: {
          id: 8, name: "DE: Sky Sport Mix HD", alternatives: [{ id: 9, name: "UK: Sport" }]
        }
      };
      if (cmd === "play") played.push(args.channel.id);
      return undefined;
    });
    const fixture = TestBed.createComponent(FootballComponent);
    const el: HTMLElement = fixture.nativeElement;
    fixture.detectChanges();
    tick();
    fixture.detectChanges();
    el.querySelector<HTMLButtonElement>(".browse-pl")!.click();
    fixture.detectChanges();
    expect(el.querySelector(".auto")).toBeNull();
    expect(el.querySelectorAll(".unassigned").length).toBe(1);
    el.querySelector<HTMLButtonElement>(".unassigned")!.click();
    tick();
    expect(played).toEqual([8]);
    fixture.destroy();
  }));

  it("offers unknown qualities manually during pre-match coverage and separates Konferenz", fakeAsync(() => {
    const kickoff = Math.floor(Date.now() / 1000) + 3600;
    const played: number[] = [];
    mockIPC(async (cmd, args: any) => {
      if (cmd === "football_schedule") return { fixtures: [{ ...later, kickoff }], unavailable: [] };
      if (cmd === "darts_schedule") return [];
      if (cmd === "football_streams") return {
        ["conference:ger.2:" + kickoff]: { id: 5, name: "DE: Sky UHD" },
        "12": { id: 2, name: "DE: Sky HD", alternatives: [
          { id: 7, name: "DE: Sky Future++" }, { id: 9, name: "FR: Sky UHD" }
        ] }
      };
      if (cmd === "play") played.push(args.channel.id);
      return undefined;
    });
    const fixture = TestBed.createComponent(FootballComponent);
    const el: HTMLElement = fixture.nativeElement;
    fixture.detectChanges();
    tick();
    fixture.detectChanges();
    const cards = el.querySelectorAll<HTMLElement>(".live");
    expect(cards[0].textContent).toContain("Konferenz");
    expect(cards[1].textContent).toContain("VORBERICHTE");
    cards[1].click();
    fixture.detectChanges();
    expect(played).toEqual([]);
    const manual = el.querySelectorAll<HTMLButtonElement>(".manual");
    expect(manual.length).toBe(2);
    expect(manual[1].textContent).toContain("Future++");
    manual[1].click();
    tick();
    expect(played).toEqual([7]);
    el.querySelector<HTMLInputElement>(".de-filter input")!.click();
    fixture.detectChanges();
    expect(cards[1].textContent).toContain("3 streams");
    localStorage.removeItem("matchdayDE");
    fixture.destroy();
  }));

  it("tunes an upcoming game to the channel that will carry it", fakeAsync(() => {
    const kickoff = Math.floor(Date.now() / 1000) + 4 * 3600;
    const played: number[] = [];
    mockIPC(async (cmd, args: any) => {
      if (cmd === "football_schedule") return { fixtures: [{ ...later, kickoff }], unavailable: [] };
      if (cmd === "darts_schedule") return [];
      if (cmd === "football_streams") return {
        ["upcoming:" + (kickoff - 1800) + ":12"]: { id: 4, name: "DE: Sky Bundesliga 1 HD" }
      };
      if (cmd === "play") played.push(args.channel.id);
      return undefined;
    });
    const fixture = TestBed.createComponent(FootballComponent);
    const el: HTMLElement = fixture.nativeElement;
    fixture.detectChanges();
    tick();
    fixture.detectChanges();
    expect(el.querySelector(".live")).toBeNull();
    const card = el.querySelector<HTMLElement>(".day .card-row")!;
    expect(card.textContent).toContain("1 channel");
    card.click();
    fixture.detectChanges();
    expect(el.textContent).toContain("Broadcast starts");
    el.querySelectorAll<HTMLButtonElement>(".manual")[0].click();
    tick();
    expect(played).toEqual([4]);
    fixture.destroy();
  }));

  it("keeps games without a stream, offers search and updates at kickoff", fakeAsync(() => {
    let count = 0;
    mockIPC(async cmd => {
      if (cmd === "darts_schedule") return [];
      if (cmd === "football_streams") return {};
      if (cmd.startsWith("plugin:event|")) return 1;
      return { fixtures: [{ ...later, live: count++ > 0 }], unavailable: ["eng.1"] };
    });
    const fixture = TestBed.createComponent(FootballComponent);
    const find = spyOn(fixture.componentInstance.find, "emit");
    fixture.detectChanges();
    tick();
    fixture.detectChanges();
    expect(fixture.nativeElement.textContent).toContain("unavailable for Premier League");
    expect(fixture.nativeElement.querySelector(".live")).toBeNull();
    tick(60000);
    fixture.detectChanges();
    fixture.nativeElement.querySelector(".live button").click();
    expect(find).toHaveBeenCalledWith("Darmstadt");
    fixture.destroy();
    tick(60000);
    expect(count).toBe(2);
  }));

  it("shows darts even when football is offline and switches sessions on time", fakeAsync(() => {
    const now = Math.floor(Date.now() / 1000);
    const played: number[] = [];
    mockIPC(async (cmd, args: any) => {
      if (cmd === "football_schedule") throw Error("offline");
      if (cmd === "darts_schedule") return [
        { id: 8, name: "DE: Sport FHD", programme: { title: "Darts-WM", start: now - 60, stop: now + 60 } },
        { id: 9, name: "DE: Sport HD", programme: { title: "PDC evening", start: now + 60, stop: now + 180 } },
      ];
      if (cmd === "play") played.push(args.channel.id);
      return undefined;
    });
    const fixture = TestBed.createComponent(FootballComponent);
    const el: HTMLElement = fixture.nativeElement;
    fixture.detectChanges();
    tick();
    fixture.detectChanges();
    expect(el.querySelector(".live")?.textContent).toContain("Darts-WM");
    el.querySelector<HTMLButtonElement>(".competitions button:last-child")!.click();
    fixture.detectChanges();
    expect(el.textContent).not.toContain("Football fixtures unavailable");
    expect(el.querySelector(".day")?.textContent).toContain("PDC evening");
    el.querySelector<HTMLButtonElement>(".watch")!.click();
    fixture.detectChanges();
    expect(el.querySelector("dialog")?.open).toBeTrue();
    el.querySelector<HTMLButtonElement>(".auto")!.click();
    tick();
    expect(played).toEqual([8]);
    tick(60000);
    fixture.detectChanges();
    expect(el.querySelector(".live")?.textContent).toContain("PDC evening");
    expect(el.textContent).not.toContain("Darts-WM");
    fixture.destroy();
  }));

  it("merges overlapping darts listings into one session with German channels first", fakeAsync(() => {
    const now = Math.floor(Date.now() / 1000);
    mockIPC(async cmd => {
      if (cmd === "football_schedule") return { fixtures: [], unavailable: [] };
      if (cmd === "football_streams") return {};
      if (cmd === "darts_schedule") return [
        { id: 1, name: "UK: Sky Darts", programme: { title: "World Darts Championship", start: now - 600, stop: now + 600 } },
        { id: 2, name: "DE: Sport1 HD", programme: { title: "Darts Live - WM", start: now - 300, stop: now + 900 },
          alternatives: [{ id: 3, name: "DE: Sport1 FHD" }] },
        { id: 4, name: "NL: Ziggo", programme: { title: "WK Darts 2027", start: now - 600, stop: now + 600 } },
        { id: 5, name: "DE: Sport1 HD", programme: { title: "Darts Abend", start: now + 3600, stop: now + 7200 } },
      ];
      return undefined;
    });
    const fixture = TestBed.createComponent(FootballComponent);
    const el: HTMLElement = fixture.nativeElement;
    fixture.detectChanges();
    tick();
    fixture.detectChanges();
    const live = el.querySelectorAll<HTMLElement>(".live");
    expect(live.length).toBe(1);
    expect(live[0].textContent).toContain("Darts Live - WM");
    expect(live[0].textContent).toContain("2 streams");
    expect(el.querySelector(".day")?.textContent).toContain("Darts Abend");
    fixture.destroy();
  }));

  it("shows football while the darts guide is still loading", fakeAsync(() => {
    mockIPC(cmd => {
      if (cmd === "darts_schedule" || cmd === "football_streams") return new Promise(() => {});
      return Promise.resolve({ fixtures: [later], unavailable: [] });
    });
    const fixture = TestBed.createComponent(FootballComponent);
    const el: HTMLElement = fixture.nativeElement;
    fixture.detectChanges();
    tick();
    fixture.detectChanges();
    expect(el.textContent).toContain("Checking your TV guide for darts");
    expect(el.querySelector(".day")?.textContent).toContain("Darmstadt");
    fixture.destroy();
  }));

  it("reloads darts and streams when the background guide refresh lands", fakeAsync(() => {
    let darts = 0;
    let streams = 0;
    let handler: number | undefined;
    mockIPC((cmd, args: any) => {
      if (cmd === "plugin:event|listen") { handler = args.handler; return Promise.resolve(1); }
      if (cmd === "darts_schedule") { darts++; return Promise.resolve([]); }
      if (cmd === "football_streams") { streams++; return Promise.resolve({}); }
      if (cmd === "football_schedule") return Promise.resolve({
        fixtures: [{ ...later, kickoff: Math.floor(Date.now() / 1000) + 3600 }], unavailable: [],
      });
      return Promise.resolve(undefined);
    });
    const fixture = TestBed.createComponent(FootballComponent);
    fixture.detectChanges();
    tick();
    expect([darts, streams]).toEqual([1, 1]);
    expect(handler).toBeDefined();
    (window as any).__TAURI_INTERNALS__.runCallback(handler, { event: "guide-updated", id: 1, payload: null });
    tick();
    expect([darts, streams]).toEqual([2, 2]);
    fixture.destroy();
  }));

  it("distinguishes an offline feed from no matches", fakeAsync(() => {
    mockIPC(async () => { throw Error("offline"); });
    const fixture = TestBed.createComponent(FootballComponent);
    fixture.detectChanges();
    tick();
    fixture.detectChanges();
    expect(fixture.nativeElement.textContent).toContain("Football fixtures unavailable");
    expect(fixture.nativeElement.textContent).not.toContain("No live events");
    fixture.destroy();
  }));
});

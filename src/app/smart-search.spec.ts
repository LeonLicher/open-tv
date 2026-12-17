import { CommonModule } from "@angular/common";
import { TestBed, fakeAsync, tick } from "@angular/core/testing";
import { MatMenuModule } from "@angular/material/menu";
import { NgbModal, NgbTooltipModule } from "@ng-bootstrap/ng-bootstrap";
import { DownloadService } from "./download.service";
import { clearMocks, mockIPC } from "@tauri-apps/api/mocks";
import { ChannelTileComponent } from "./channel-tile/channel-tile.component";
import { HomeComponent } from "./home/home.component";
import { MemoryService } from "./memory.service";
import { Channel } from "./models/channel";
import { MediaType } from "./models/mediaType";
import { ViewMode } from "./models/viewMode";
import { SourceType } from "./models/sourceType";
import { ToastrService } from "ngx-toastr";
import { ErrorService } from "./error.service";

class MemoryServiceStub {
  SetFocus = { next: () => {} };
  CustomSourceIds = new Set<number>();
  XtreamSourceIds = new Set([1]);
  Sources = new Map([[1, { source_type: SourceType.Xtream }]]);
}

describe("Live TV search and playback", () => {
  const high: Channel = {
    id: 2, source_id: 1, name: "Sport QHD", media_type: MediaType.livestream,
    alternatives: [{ id: 1, name: "Sport FHD", source_id: 1 }, { id: 3, name: "Sport HD", source_id: 1 }],
  };
  const error = jasmine.createSpyObj<ErrorService>("errors", ["handleError"]);
  const toast = jasmine.createSpyObj<ToastrService>("toast", ["info"]);
  const memory = new MemoryServiceStub();
  let tile: ChannelTileComponent;

  beforeEach(() => {
    error.handleError.calls.reset();
    tile = new ChannelTileComponent(memory as unknown as MemoryService, toast, error,
      null!, null!, null!, null!);
    tile.channel = high;
  });
  afterEach(() => clearMocks());

  it("tries the next ranked stream on failure and records only that stream", async () => {
    const calls: string[] = [];
    mockIPC(async (cmd, args: any) => {
      calls.push(cmd + "-" + (args.channel?.id ?? args.id));
      if (cmd === "play" && args.channel.id === 2) throw Error("offline");
    });
    await tile.click();
    expect(calls).toEqual(["play-2", "play-1", "add_last_watched-1"]);
    expect(tile.starting).toBeFalse();
    expect(error.handleError).not.toHaveBeenCalled();
  });

  it("never switches streams during a recording", async () => {
    let calls = 0;
    mockIPC(async () => { calls++; throw Error("offline"); });
    await tile.click(true);
    expect(calls).toBe(1);
    expect(error.handleError).toHaveBeenCalledTimes(1);
  });

  it("cancels the active fallback without starting another stream", async () => {
    const calls: number[] = [];
    let stop!: () => void;
    let started!: () => void;
    const fallback = new Promise<void>(resolve => started = resolve);
    mockIPC(async (cmd, args: any) => {
      if (cmd === "play") {
        calls.push(args.channel.id);
        if (args.channel.id === 2) throw Error("offline");
        started();
        await new Promise<void>(resolve => stop = resolve);
      }
      if (cmd === "cancel_play") {
        expect(args.channelId).toBe(1);
        stop();
      }
    });
    const playing = tile.click();
    await fallback;
    await tile.click();
    await playing;
    expect(calls).toEqual([2, 1]);
  });

  it("loads visible favourites in one batch without a search and updates in place", fakeAsync(() => {
    spyOn(HomeComponent.prototype, "getSources");
    const home = new HomeComponent(null!, memory as unknown as MemoryService, toast, error, null!);
    home.filters = { source_ids: [1], media_types: [MediaType.livestream],
      page: 1, use_keywords: false, view_type: ViewMode.Favorites };
    const sport = { ...high, stream_id: 91, alternatives: [{ stream_id: 92 }] };
    const other = { id: 8, media_type: MediaType.livestream, source_id: 1, stream_id: 81 };
    const now = Date.now() / 1000;
    let requests = 0;
    mockIPC(async (cmd, args: any) => {
      if (cmd === "search") return [other, sport, { id: 9, media_type: MediaType.movie }];
      expect(cmd).toBe("search_programmes");
      expect(args.query).toBe("");
      expect(args.tiles).toEqual([
        { id: 8, source_id: 1, stream_ids: [81] },
        { id: 2, source_id: 1, stream_ids: [91, 92] },
      ]);
      requests++;
      return { channels: [], unavailable: false, now_playing: requests === 1 ?
        { 2: { title: "Football", start: now - 60, stop: now + 5 } } : {} };
    });
    home.load();
    tick();
    expect(requests).toBe(1);
    expect(home.channels[1]).toBe(sport);
    expect(home.channels[1].programme?.title).toBe("Football");
    expect(home.channels[0].programme).toBeUndefined();
    expect(home.hasProgrammeMatches).toBeFalse();
    tick(5000);
    expect(requests).toBe(2);
    expect(home.channels[1]).toBe(sport);
    expect(home.channels[1].programme).toBeUndefined();
    home.ngOnDestroy();
    tick(60000);
    expect(requests).toBe(2);
  }));

  it("only requests missing channel listings after sustained hover or focus", fakeAsync(() => {
    tile.channel = { ...high, stream_id: 91 };
    tile.guideTime = 500;
    let requests = 0;
    mockIPC(async cmd => {
      expect(cmd).toBe("get_epg");
      requests++;
      return [
        { title: "Earlier", start_timestamp: 0, stop_timestamp: 400 },
        { title: "Match", start_timestamp: 400, stop_timestamp: 600 },
        { title: "Studio", start_timestamp: 600, stop_timestamp: 700 },
      ];
    });
    tile.checkGuide();
    tick(200);
    tile.cancelGuideCheck();
    tick(1000);
    expect(requests).toBe(0);
    tile.checkGuide();
    tick(750);
    expect(tile.currentProgramme?.title).toBe("Match");
    expect(tile.programmeProgress).toBe(50);
    tile.guideTime = 600;
    expect(tile.currentProgramme?.title).toBe("Studio");
    tile.checkGuide();
    tick(1000);
    expect(requests).toBe(1);
    tile.ngOnDestroy();
  }));

  it("renders a readable schedule on a narrow tile and removes it when expired", () => {
    TestBed.configureTestingModule({
      imports: [CommonModule, MatMenuModule, NgbTooltipModule],
      declarations: [ChannelTileComponent],
      providers: [
        { provide: MemoryService, useValue: memory }, { provide: ToastrService, useValue: toast },
        { provide: ErrorService, useValue: error }, { provide: NgbModal, useValue: {} },
        { provide: DownloadService, useValue: { Downloads: new Map() } },
      ],
    });
    const fixture = TestBed.createComponent(ChannelTileComponent);
    const el: HTMLElement = fixture.nativeElement;
    el.style.cssText = "width: 235px; display: block";
    fixture.componentInstance.channel = { ...high, base_name: "DE: DAZN 1", favorite: true,
      programme: { title: "Bundesliga - Munich vs Dortmund", start: 3600, stop: 7200 } };
    fixture.componentInstance.guideTime = 5400;
    fixture.detectChanges();
    expect(el.querySelector(".channel-title")?.textContent).toContain("DAZN 1");
    expect(el.querySelector(".programme-title")?.textContent).toContain("Dortmund");
    expect(el.querySelector(".programme-time")?.textContent).toMatch(/NOW.*\d\d:\d\d.*\d\d:\d\d/);
    const progress = el.querySelector<HTMLElement>(".programme-track > div")!;
    expect(progress.style.width).toBe("50%");
    expect(progress.getBoundingClientRect().bottom).toBeLessThanOrEqual(
      el.querySelector(".channel")!.getBoundingClientRect().bottom);
    fixture.componentInstance.guideTime = 7200;
    fixture.detectChanges();
    expect(el.querySelector(".programme")).toBeNull();
    fixture.destroy();
  });

  it("puts live matches first, deduplicates variants and ignores stale searches", async () => {
    spyOn(HomeComponent.prototype, "getSources");
    const home = new HomeComponent(null!, memory as unknown as MemoryService, toast, error, null!);
    home.filters = { source_ids: [1], media_types: [MediaType.livestream],
      page: 1, use_keywords: false, view_type: ViewMode.All, query: "old" };
    let finish!: (value: unknown) => void;
    mockIPC(async (cmd, args: any) => {
      if (cmd === "search") return [{ id: 8 }, { id: 1 }];
      if (args.query === "old") return new Promise(resolve => finish = resolve);
      return { channels: [high], now_playing: {}, unavailable: false };
    });
    try {
      await home.load();
      home.filters.query = "new";
      await home.load();
      finish({ channels: [{ id: 7 }] });
      await new Promise(resolve => setTimeout(resolve, 0));
      expect(home.channels.map(c => c.id)).toEqual([2, 8]);
    } finally {
      home.ngOnDestroy();
    }
  });

  it("pages broad programme searches even when no channel names match", async () => {
    spyOn(HomeComponent.prototype, "getSources");
    const home = new HomeComponent(null!, memory as unknown as MemoryService, toast, error, null!);
    home.filters = { source_ids: [1], media_types: [MediaType.livestream],
      page: 1, use_keywords: false, view_type: ViewMode.All, query: "news" };
    mockIPC(async cmd => cmd === "search" ? [] : {
      channels: Array.from({ length: 41 }, (_, id) => ({ id })), now_playing: {}, unavailable: false,
    });
    try {
      await home.load();
      expect(home.channels.length).toBe(36);
      expect(home.reachedMax).toBeFalse();
      await home.loadMore();
      expect(home.channels.length).toBe(41);
      expect(home.reachedMax).toBeTrue();
    } finally {
      home.ngOnDestroy();
    }
  });
});

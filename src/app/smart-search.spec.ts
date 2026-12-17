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

  it("puts live matches first, deduplicates variants and ignores stale searches", async () => {
    spyOn(HomeComponent.prototype, "getSources");
    const home = new HomeComponent(null!, memory as unknown as MemoryService, toast, error, null!);
    home.filters = { source_ids: [1], media_types: [MediaType.livestream],
      page: 1, use_keywords: false, view_type: ViewMode.All, query: "old" };
    let finish!: (value: unknown) => void;
    mockIPC(async (cmd, args: any) => {
      if (cmd === "search") return [{ id: 8 }, { id: 1 }];
      if (args.query === "old") return new Promise(resolve => finish = resolve);
      return { channels: [high], unavailable: false };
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
      channels: Array.from({ length: 41 }, (_, id) => ({ id })), unavailable: false,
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

import {
  AfterViewInit,
  Component,
  ElementRef,
  HostListener,
  OnDestroy,
  ViewChild,
} from "@angular/core";
import { Router } from "@angular/router";
import { AllowIn, ShortcutInput } from "ng-keyboard-shortcuts";
import {
  Subscription,
  debounceTime,
  fromEvent,
  map,
  skip,
} from "rxjs";
import { MemoryService } from "../memory.service";
import { Channel } from "../models/channel";
import { startupView, ViewMode } from "../models/viewMode";
import { MediaType } from "../models/mediaType";
import { ToastrService } from "ngx-toastr";
import { FocusArea, FocusAreaPrefix } from "../models/focusArea";
import { invoke } from "@tauri-apps/api/core";
import { Source } from "../models/source";
import { Filters } from "../models/filters";
import { SourceType } from "../models/sourceType";
import { animate, state, style, transition, trigger } from "@angular/animations";
import { ErrorService } from "../error.service";
import { Settings } from "../models/settings";
import { getCurrentWebview } from "@tauri-apps/api/webview";
import { SortType } from "../models/sortType";
import { getVersion } from "@tauri-apps/api/app";
import { NgbModal } from "@ng-bootstrap/ng-bootstrap";
import { WhatsNewModalComponent } from "../whats-new-modal/whats-new-modal.component";
import { LAST_SEEN_VERSION } from "../models/localStorage";
import { isInputFocused } from "../utils";
import { Node } from "../models/node";
import { NodeType } from "../models/nodeType";
import { Stack } from "../models/stack";

import { BulkActionType } from '../models/bulkActionType';

@Component({
  selector: "app-home",
  templateUrl: "./home.component.html",
  styleUrl: "./home.component.css",
  animations: [
    trigger("fadeInOut", [
      transition(":enter", [
        style({ opacity: 0, height: 0, padding: "0", margin: "0" }),
        animate("250ms", style({ opacity: 1, height: "*", padding: "*", margin: "*" })),
      ]),
      transition(":leave", [
        style({ opacity: 1, height: "*", padding: "*", margin: "*" }),
        animate("250ms", style({ opacity: 0, height: 0, padding: "0", margin: "0" })),
      ]),
    ]),
    trigger("fade", [
      state(
        "visible",
        style({
          opacity: 1,
        }),
      ),
      state(
        "hidden",
        style({
          opacity: 0,
        }),
      ),
      transition("visible => hidden", [animate("250ms ease-out")]),
      transition("hidden => visible", [animate("250ms ease-in")]),
    ]),
  ],
})
export class HomeComponent implements AfterViewInit, OnDestroy {
  channels: Channel[] = [];
  private catalogue: Channel[] = [];
  private live: Channel[] = [];
  private catalogueDone = false;
  readonly PAGE_SIZE = 36;
  private visibleLimit = this.PAGE_SIZE;
  private generation = 0;
  guideTime = Date.now() / 1000;
  private guideRequest = 0;
  private guideTimer?: ReturnType<typeof setTimeout>;
  guideLoading = false;
  guideUnavailable = false;
  groupStreams = localStorage.getItem("groupStreams") !== "false";
  readonly viewModeEnum = ViewMode;
  bulkActionType = BulkActionType;
  readonly mediaTypeEnum = MediaType;
  @ViewChild("search") search!: ElementRef;
  shortcuts: ShortcutInput[] = [];
  focus: number = 0;
  focusArea = FocusArea.Tiles;
  viewType = ViewMode.All;
  currentWindowSize: number = window.innerWidth;
  subscriptions: Subscription[] = [];
  filters?: Filters;
  chkLiveStream = true;
  chkMovie = true;
  chkSerie = true;
  reachedMax = false;
  channelsVisible = true;
  prevSearchValue: String = "";
  loading = false;
  nodeStack: Stack = new Stack();
  showScrollTop = false;

  scrollToTop() {
    window.scrollTo({ top: 0, behavior: "smooth" });
  }

  constructor(
    private router: Router,
    public memory: MemoryService,
    public toast: ToastrService,
    private error: ErrorService,
    private modal: NgbModal,
  ) {
    this.getSources();
  }

  getSources() {
    let get_settings = invoke("get_settings");
    let get_sources = invoke("get_sources");
    Promise.all([get_settings, get_sources])
      .then((data) => {
        let settings = data[0] as Settings;
        let sources = data[1] as Source[];
        if (settings.zoom) getCurrentWebview().setZoom(Math.trunc(settings.zoom! * 100) / 10000);
        this.memory.trayEnabled = settings.enable_tray_icon ?? true;
        this.memory.AlwaysAskSave = settings.always_ask_save ?? false;
        this.memory.Sources = new Map(sources.filter((x) => x.enabled).map(s => [s.id!, s]));
        if (sources.length == 0) this.reset();
        else {
          getVersion().then((version) => {
            if (localStorage.getItem(LAST_SEEN_VERSION) != version) {
              this.memory.AppVersion = version;
              this.memory.ModalRef = this.modal.open(WhatsNewModalComponent, {
                backdrop: "static",
                size: "xl",
                keyboard: false,
              });
              this.memory.ModalRef.componentInstance.name = "WhatsNewModal";
            }
          });
          sources
            .filter((x) => x.source_type == SourceType.Custom)
            .map((x) => x.id!)
            .forEach((x) => this.memory.CustomSourceIds?.add(x));
          sources
            .filter((x) => x.source_type == SourceType.Xtream)
            .map((x) => x.id!)
            .forEach((x) => this.memory.XtreamSourceIds.add(x));
          if (
            this.memory.XtreamSourceIds.size > 0 &&
            !sessionStorage.getItem("epgCheckedOnStart")
          ) {
            sessionStorage.setItem("epgCheckedOnStart", "true");
            invoke("on_start_check_epg");
          }
          this.filters = {
            source_ids: Array.from(this.memory.Sources.keys()),
            view_type: startupView(settings.default_view),
            media_types: [MediaType.livestream, MediaType.movie, MediaType.serie],
            page: 1,
            use_keywords: false,
            group_streams: this.groupStreams,
            sort: SortType.provider,
          };
          if (settings.default_sort != undefined && settings.default_sort != SortType.provider) {
            this.memory.Sort.next([settings.default_sort, false]);
            this.filters.sort = settings.default_sort;
          }
          this.chkSerie = this.anyXtream();
          if (settings.refresh_on_start === true && !sessionStorage.getItem("refreshedOnStart")) {
            sessionStorage.setItem("refreshedOnStart", "true");
            this.refreshOnStart().then((_) => _);
          }
          this.load().then((_) => _);
        }
      })
      .catch((e) => {
        this.error.handleError(e);
        this.reset();
      });
  }

  async refreshOnStart() {
    this.toast.info("Refreshing all sources... (refresh on start enabled)");
    await this.memory.tryIPC(
      "Successfully refreshed all sources (refresh on start enabled)",
      "Failed to refresh all sources (refresh on start enabled)",
      async () => {
        await invoke("refresh_all");
      },
    );
  }

  async reload() {
    await this.load();
  }

  reset() {
    this.router.navigateByUrl("setup");
  }

  async addEvents() {
    this.subscriptions.push(
      this.memory.HideChannels.subscribe((val) => {
        this.channelsVisible = val;
      }),
    );
    this.subscriptions.push(
      this.memory.SetFocus.subscribe((focus) => {
        this.focus = focus;
      }),
    );
    this.subscriptions.push(
      this.memory.SetNode.subscribe(async (dto) => {
        this.nodeStack.add(
          new Node(
            dto.id,
            dto.name,
            dto.type,
            this.filters?.query,
            this.filters?.view_type,
          ),
        );
        if (dto.type == NodeType.Category) this.filters!.group_id = dto.id;
        else if (dto.type == NodeType.Series) {
          this.filters!.series_id = dto.id;
          this.filters!.source_ids = [dto.sourceId!];
        } else if (dto.type == NodeType.Season) this.filters!.season = dto.id;

        if (this.filters!.view_type == ViewMode.Hidden) {
          this.filters!.view_type = ViewMode.Categories;
        }

        this.clearSearch();
        await this.load();
        if (this.focusArea == FocusArea.Tiles) this.selectFirstChannelDelayed(100);
      }),
    );
    this.subscriptions.push(
      this.memory.Refresh.subscribe((scroll) => {
        this.load();
        if(scroll)
          window.scrollTo({ top: 0, behavior: "instant" });
      }),
    );
    this.subscriptions.push(
      this.memory.Sort.pipe(skip(1)).subscribe(async ([sort, load]) => {
        if (!this.filters || !load) return;
        this.filters!.sort = sort;
        await this.load();
      }),
    );
  }

  clearSearch() {
    this.search.nativeElement.value = "";
    this.prevSearchValue = "";
    this.filters!.query = "";
  }

  async loadMore() {
    if (!this.channelsVisible || this.loading || this.reachedMax) return;
    this.visibleLimit += this.PAGE_SIZE;
    if (this.catalogueDone || this.visibleLimit <= this.live.length) {
      this.mergeResults();
      return;
    }
    await this.load(true);
  }

  toggleGrouping() {
    localStorage.setItem("groupStreams", String(this.groupStreams));
    this.filters!.group_streams = this.groupStreams;
    this.load();
  }

  private mergeResults() {
    const ids = new Set(this.live.flatMap(c => [c.id, ...(c.alternatives ?? []).map(a => a.id)]));
    const remaining = this.catalogue.filter(c => !ids.has(c.id));
    const results = [...this.live, ...remaining];
    this.channels = results.slice(0, this.visibleLimit);
    this.reachedMax = this.catalogueDone && results.length <= this.visibleLimit;
  }

  private async refreshGuide(initial = false) {
    const filters = this.filters;
    if (!filters || filters.series_id || filters.view_type === ViewMode.Hidden ||
        !this.chkLiveStream || !this.anyXtream()) return;

    const term = filters.query?.trim() ?? "";
    const query = filters.view_type === ViewMode.All && term.length >= 2 ? term : "";
    const tiles = this.catalogue.flatMap(channel => {
      if (channel.media_type !== MediaType.livestream || channel.id == null ||
          channel.source_id == null ||
          this.memory.Sources.get(channel.source_id)?.source_type !== SourceType.Xtream) return [];
      const stream_ids = [channel, ...(channel.alternatives ?? [])]
        .flatMap(c => c.stream_id == null ? [] : [c.stream_id]);
      return stream_ids.length ? [{ id: channel.id, source_id: channel.source_id, stream_ids }] : [];
    });
    if (!query && !tiles.length) return;

    clearTimeout(this.guideTimer);
    this.guideTime = Date.now() / 1000;
    const generation = this.generation;
    const request = ++this.guideRequest;
    const isCurrent = () => generation === this.generation && request === this.guideRequest;
    this.guideLoading = !!query && (initial || this.guideLoading);
    try {
      const result = await invoke<{
        channels: Channel[];
        now_playing: Record<number, Channel["programme"]>;
        unavailable: boolean;
      }>("search_programmes", { query, groupStreams: this.groupStreams, tiles });
      if (!isCurrent()) return;

      // Update in place so the tile keeps its focus, player and stop button.
      for (const channel of this.catalogue) {
        if (channel.id != null && channel.media_type === MediaType.livestream) {
          channel.programme = result.now_playing[channel.id];
        }
      }
      const previous = new Map(this.live.map(c => [c.id, c]));
      this.live = result.channels.map(c => {
        const old = previous.get(c.id);
        if (!old || old.name !== c.name) return c;
        old.programme = c.programme;
        return old;
      });
      this.guideUnavailable = !!query && result.unavailable;
      this.mergeResults();
    } catch {
      if (isCurrent()) this.guideUnavailable = !!query;
    } finally {
      if (isCurrent()) {
        this.guideLoading = false;
        // Recheck the cached guide each minute, or just as a programme ends.
        const now = Date.now();
        this.guideTime = now / 1000;
        let delay = 60000;
        for (const channel of this.channels) {
          if (channel.programme && channel.programme.stop > this.guideTime) {
            delay = Math.min(delay, Math.max(1000, channel.programme.stop * 1000 - now));
          }
        }
        this.guideTimer = setTimeout(() => this.refreshGuide(), delay);
      }
    }
  }

  get footballOpen() {
    return this.filters?.view_type === ViewMode.Football;
  }

  async findChannel(term: string) {
    if (!this.filters) return;
    this.filters.view_type = ViewMode.All;
    this.filters.query = term;
    this.search.nativeElement.value = term;
    this.prevSearchValue = term;
    this.focus = 0;
    this.focusArea = FocusArea.Tiles;
    if (!this.chkLiveStream) {
      this.filters.media_types.push(MediaType.livestream);
      this.chkLiveStream = true;
    }
    await this.load();
    this.search.nativeElement.select();
  }

  async load(more = false) {
    const filters = this.filters;
    if (!filters || (more && (this.loading || this.reachedMax))) return;
    this.loading = true;
    if (!more) {
      this.generation++;
      clearTimeout(this.guideTimer);
      this.guideLoading = this.guideUnavailable = false;
      this.live = [];
      this.catalogue = [];
      this.catalogueDone = false;
      this.visibleLimit = this.PAGE_SIZE;
    }
    if (this.footballOpen) {
      this.channels = [];
      this.channelsVisible = true;
      this.loading = false;
      this.reachedMax = true;
      return;
    }
    const generation = this.generation;
    const page = more ? filters.page + 1 : 1;
    try {
      const channels = await invoke<Channel[]>("search", { filters: { ...filters, page } });
      if (generation !== this.generation) return;
      filters.page = page;
      this.catalogueDone = channels.length < this.PAGE_SIZE;
      this.catalogue = more ? this.catalogue.concat(channels) : channels;
      this.mergeResults();
      this.channelsVisible = true;
      this.viewType = filters.view_type;
      void this.refreshGuide(!more);
    } catch (e) {
      if (generation === this.generation) {
        this.channelsVisible = true;
        this.error.handleError(e);
      }
    } finally {
      if (generation === this.generation) this.loading = false;
    }
  }

  checkScrollTop() {
    const scrollPosition =
      window.pageYOffset || document.documentElement.scrollTop || document.body.scrollTop || 0;
    this.showScrollTop = scrollPosition > 300;
  }

  async checkScrollEnd() {
    if (this.reachedMax === true || this.loading === true) return;
    const scrollHeight = document.documentElement.scrollHeight;
    const scrollTop = window.scrollY || document.documentElement.scrollTop;
    const clientHeight = window.innerHeight || document.documentElement.clientHeight;
    if (scrollTop + clientHeight >= scrollHeight * 0.75) {
      await this.loadMore();
    }
  }

  @HostListener("window:scroll", ["$event"])
  async scroll(event: any) {
    this.checkScrollTop();
    await this.checkScrollEnd();
  }

  ngAfterViewInit(): void {
    this.addEvents().then((_) => _);
    this.subscriptions.push(
      fromEvent(this.search.nativeElement, "input")
        .pipe(
          map((event: any) => {
            this.focus = 0;
            this.focusArea = FocusArea.Tiles;
            this.generation++;
            clearTimeout(this.guideTimer);
            if (this.channelsVisible && event.target.value != this.prevSearchValue)
              this.channelsVisible = false;
            this.prevSearchValue = event.target.value;
            return event.target.value;
          }),
          debounceTime(300),
        )
        .subscribe(async (term: string) => {
          if (!this.filters || term !== this.search.nativeElement.value) return;
          if (this.footballOpen) this.filters.view_type = ViewMode.All;
          this.filters.query = term;
          await this.load();
        }),
    );

    this.shortcuts.push(
      {
        key: ["ctrl + f", "ctrl + space", "cmd + f"],
        label: "Search",
        description: "Go to search",
        preventDefault: true,
        allowIn: [AllowIn.Input],
        command: (_) => this.focusSearch(),
      },
      {
        key: ["ctrl + a", "cmd + a"],
        label: "Switching modes",
        description: "Selects the all channels view",
        preventDefault: true,
        command: async (_) => await this.switchMode(this.viewModeEnum.All),
      },
      {
        key: ["ctrl + s", "cmd + s"],
        label: "Switching modes",
        description: "Selects the categories view",
        command: async (_) => await this.switchMode(this.viewModeEnum.Categories),
      },
      {
        key: ["ctrl + d", "cmd + d"],
        label: "Switching modes",
        description: "Selects the history view",
        command: async (_) => await this.switchMode(this.viewModeEnum.History),
      },
      {
        key: ["ctrl + r", "cmd + r"],
        label: "Switching modes",
        description: "Selects the favorites view",
        command: async (_) => await this.switchMode(this.viewModeEnum.Favorites),
      },
      {
        key: "ctrl + q",
        label: "Media Type Filters",
        description: "Enable/Disable livestreams",
        preventDefault: true,
        allowIn: [AllowIn.Input],
        command: async (_) => {
          this.chkLiveStream = !this.chkLiveStream;
          this.updateMediaTypes(MediaType.livestream);
        },
      },
      {
        key: "ctrl + w",
        label: "Media Type Filters",
        description: "Enable/Disable movies",
        preventDefault: true,
        allowIn: [AllowIn.Input],
        command: async (_) => {
          this.chkMovie = !this.chkMovie;
          this.updateMediaTypes(MediaType.movie);
        },
      },
      {
        key: "ctrl + e",
        label: "Media Type Filters",
        description: "Enable/Disable series",
        preventDefault: true,
        allowIn: [AllowIn.Input],
        command: async (_) => {
          this.chkSerie = !this.chkSerie;
          this.updateMediaTypes(MediaType.serie);
        },
      },
      {
        key: "left",
        label: "Navigation",
        description: "Go left",
        allowIn: [AllowIn.Input],
        command: async (_) => await this.nav("ArrowLeft"),
      },
      {
        key: "right",
        label: "Navigation",
        description: "Go right",
        allowIn: [AllowIn.Input],
        command: async (_) => await this.nav("ArrowRight"),
      },
      {
        key: "up",
        label: "Navigation",
        description: "Go up",
        allowIn: [AllowIn.Input],
        preventDefault: true,
        command: async (_) => await this.nav("ArrowUp"),
      },
      {
        key: "down",
        label: "Navigation",
        description: "Go down",
        allowIn: [AllowIn.Input],
        preventDefault: true,
        command: async (_) => await this.nav("ArrowDown"),
      },
    );
  }

  updateMediaTypes(mediaType: MediaType) {
    let index = this.filters!.media_types.indexOf(mediaType);
    if (index == -1) this.filters!.media_types.push(mediaType);
    else this.filters!.media_types.splice(index, 1);
    this.load();
  }

  filtersVisible() {
    return !!this.filters && !this.footballOpen && !this.filters.series_id;
  }

  async switchMode(viewMode: ViewMode) {
    if (!this.filters || viewMode == this.filters.view_type) return;
    this.filters.source_ids = Array.from(this.memory.Sources.keys());
    this.filters!.series_id = undefined;
    this.filters!.group_id = undefined;
    this.filters!.view_type = viewMode;
    this.filters!.season = undefined;
    this.clearSearch();
    this.nodeStack.clear();
    await this.load();
  }

  searchFocused(): boolean {
    return document.activeElement?.id == "search";
  }

  focusSearch() {
    if (this.searchFocused()) {
      this.selectFirstChannel();
      return;
    } else {
      this.focus = 0;
      this.focusArea = FocusArea.Tiles;
    }
    window.scrollTo({ top: 0, behavior: "smooth" });
    this.search.nativeElement.focus({
      preventScroll: true,
    });
  }

  async goBackHotkey() {
    if (this.memory.ModalRef) {
      if (
        this.memory.ModalRef.componentInstance.name != "RestreamModalComponent" ||
        !this.memory.ModalRef.componentInstance.started
      )
        this.memory.ModalRef.close("close");
      return;
    } else if (this.memory.currentContextMenu?.menuOpen) {
      this.closeContextMenu();
    } else if (this.searchFocused()) {
      this.selectFirstChannel();
    } else if (this.filters?.query) {
      if (this.filters?.query) {
        this.clearSearch();
        await this.load();
      }
      this.selectFirstChannelDelayed(100);
    } else if (this.nodeStack.hasNodes()) {
      await this.goBack();
      this.selectFirstChannelDelayed(100);
    } else {
      this.selectFirstChannel();
    }
  }

  selectFirstChannelDelayed(milliseconds: number) {
    setTimeout(() => this.selectFirstChannel(), milliseconds);
  }

  async goBack() {
    var node = this.nodeStack.pop();
    if (node.type == NodeType.Category) this.filters!.group_id = undefined;
    else if (node.type == NodeType.Series) {
      this.filters!.series_id = undefined;
      this.filters!.source_ids = Array.from(this.memory.Sources.keys());
    } else if (node.type == NodeType.Season) {
      this.filters!.season = undefined;
    }
    if (node.query) {
      this.search.nativeElement.value = node.query;
      this.filters!.query = node.query;
    }
    if (node.fromViewType && this.filters!.view_type !== node.fromViewType) {
      this.filters!.view_type = node.fromViewType;
    }
    await this.load();
  }

  openSettings() {
    this.router.navigateByUrl("settings");
  }

  async nav(key: string) {
    if (this.searchFocused()) return;
    let lowSize = this.currentWindowSize < 768;
    if (this.memory.currentContextMenu?.menuOpen || this.memory.ModalRef) {
      return;
    }
    if (this.footballOpen) {
      const buttons = Array.from(document.querySelectorAll<HTMLButtonElement>(
        ".views button, app-football button:not(:disabled)",
      ));
      const index = buttons.findIndex(b => b === document.activeElement);
      const step = key === "ArrowUp" || key === "ArrowLeft" ? -1 : 1;
      buttons[Math.max(0, Math.min(index + step, buttons.length - 1))]?.focus();
      return;
    }
    let tmpFocus = 0;
    switch (key) {
      case "ArrowUp":
        tmpFocus -= 3;
        break;
      case "ArrowDown":
        tmpFocus += 3;
        break;
      case "ShiftTab":
      case "ArrowLeft":
        tmpFocus -= 1;
        break;
      case "Tab":
      case "ArrowRight":
        tmpFocus += 1;
        break;
    }
    let goOverSize = this.lastFilter();
    if (lowSize && tmpFocus % 3 == 0 && this.focusArea == FocusArea.Tiles) tmpFocus / 3;
    tmpFocus += this.focus;
    if (tmpFocus < 0) {
      this.changeFocusArea(false);
    } else if (tmpFocus > goOverSize && this.focusArea == FocusArea.Filters) {
      this.changeFocusArea(true);
    } else if (tmpFocus > 5 && this.focusArea == FocusArea.ViewMode) {
      this.changeFocusArea(true);
    } else if (
      this.focusArea == FocusArea.Tiles &&
      tmpFocus >= this.channels.length &&
      !this.reachedMax
    )
      await this.loadMore();
    else {
      if (tmpFocus >= this.channels.length && this.focusArea == FocusArea.Tiles)
        tmpFocus = (this.channels.length == 0 ? 1 : this.channels.length) - 1;
      this.focus = tmpFocus;
      setTimeout(() => {
        document.getElementById(`${FocusAreaPrefix[this.focusArea]}${this.focus}`)?.focus();
      }, 0);
    }
  }

  canGroup() {
    return this.filters && this.filters.view_type !== ViewMode.Hidden &&
      this.filters.view_type !== ViewMode.History &&
      (this.filters.view_type !== ViewMode.Categories || !!this.filters.group_id);
  }

  lastFilter() {
    return (this.shortFiltersMode() ? 1 : 2) + (this.canGroup() ? 1 : 0);
  }

  shortFiltersMode() {
    return this.filters?.source_ids.findIndex((x) => this.memory.XtreamSourceIds.has(x)) == -1;
  }

  anyXtream() {
    return Array.from(this.memory.Sources.values()).findIndex((x) => x.source_type == SourceType.Xtream) != -1;
  }

  changeFocusArea(down: boolean) {
    let increment = down ? 1 : -1;
    this.focusArea += increment;
    if (this.focusArea == FocusArea.Filters && !this.filtersVisible()) this.focusArea += increment;
    if (this.focusArea < 0) this.focusArea = 0;
    this.applyFocusArea(down);
  }

  applyFocusArea(down: boolean) {
    this.focus = down
      ? 0
      : this.focusArea == FocusArea.Filters
        ? this.lastFilter()
        : 5;
    let id = FocusAreaPrefix[this.focusArea] + this.focus;
    document.getElementById(id)?.focus();
  }

  //Temporary solution because the ng-keyboard-shortcuts library doesn't seem to support ESC
  @HostListener("document:keydown", ["$event"])
  onKeyDown(event: KeyboardEvent) {
    if (
      event.key == "Escape" ||
      event.key == "BrowserBack" ||
      (event.key == "Backspace" && !isInputFocused())
    ) {
      this.goBackHotkey();
      event.preventDefault();
    }
    if (event.key == "Tab" && !this.footballOpen && !this.memory.ModalRef) {
      event.preventDefault();
      this.nav(event.shiftKey ? "ShiftTab" : "Tab");
    }
    if (event.key == "Enter" && !this.footballOpen && this.focusArea == FocusArea.Filters)
      (document.activeElement as any).click();
  }

  selectFirstChannel() {
    if (!this.channelsVisible) return;
    this.focusArea = FocusArea.Tiles;
    this.focus = 0;
    if (this.footballOpen) document.querySelector<HTMLElement>("app-football button")?.focus();
    else document.getElementById("tile-0")?.focus();
  }

  closeContextMenu() {
    if (this.memory.currentContextMenu?.menuOpen) {
      this.memory.currentContextMenu?.closeMenu();
    }
  }

  ngOnDestroy() {
    this.generation++;
    clearTimeout(this.guideTimer);
    this.subscriptions.forEach((x) => x.unsubscribe());
  }

  async toggleKeywords() {
    this.filters!.use_keywords = !this.filters!.use_keywords;
    await this.load();
  }

  get hasProgrammeMatches() {
    return this.live.length > 0;
  }

  async bulkAction(action: BulkActionType) {
    // Bulk operations in SQLite only match names, never programme text.
    if (this.footballOpen || this.hasProgrammeMatches || this.guideLoading) return;
    if (this.filters?.series_id && !this.filters?.season) {
      return;
    }
    const actionName = BulkActionType[action].toLowerCase();
    try {
      await invoke("bulk_update", { filters: this.filters, action: action });
      await this.load();
      this.toast.success(`Successfully executed bulk update: ${actionName}`);
    } catch (e) {
      this.error.handleError(e);
    }
  }
}

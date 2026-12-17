import { invoke } from "@tauri-apps/api/core";
import { ToastrService } from "ngx-toastr";
import { Channel } from "./models/channel";
import { ErrorService } from "./error.service";

// One playback session per tile or match. The active stream may change after a retry.
export class StreamPlayer {
  starting = false;
  activeStream?: Channel;
  private cancelled = false;
  private destroyed = false;

  constructor(private toastr: ToastrService, private error: ErrorService) {}

  destroy() {
    this.destroyed = true;
  }

  async stop() {
    if (this.starting === true) {
      try {
        this.cancelled = true;
        await invoke("cancel_play", { sourceId: this.activeStream?.source_id, channelId: this.activeStream?.id });
      } catch (e) {
        this.error.handleError(e);
      }
    }
  }

  async play(selected: Channel, record = false, file?: string | null) {
    if (this.starting || this.destroyed) return;
    this.starting = true;
    this.cancelled = false;
    // Keep recordings on one stream and never retry after a normal player exit.
    const { alternatives, base_name, programme, ...primary } = selected;
    const streams = record ? [primary] : [primary, ...(alternatives ?? [])];
    try {
      for (const [index, channel] of streams.entries()) {
        this.activeStream = channel;
        try {
          await invoke("play", { channel, record, recordPath: file });
        } catch (e) {
          if (this.cancelled || this.destroyed) return;
          if (index + 1 === streams.length) {
            this.error.handleError(e);
            return;
          }
          this.toastr.info("Trying " + streams[index + 1].name);
          continue;
        }
        await invoke("add_last_watched", { id: channel.id });
        break;
      }
    } catch (e) {
      this.error.handleError(e);
    } finally {
      this.activeStream = undefined;
      this.starting = false;
    }
  }
}

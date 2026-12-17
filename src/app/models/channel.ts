import { MediaType } from "./mediaType";

export class Channel {
  id?: number;
  name?: string;
  base_name?: string;
  alternatives?: Channel[];
  programme?: { title: string; start: number; stop: number };
  group_id?: number;
  image?: string;
  url?: string;
  media_type?: MediaType;
  source_id?: number;
  favorite?: boolean;
  stream_id?: number;
  tv_archive?: boolean;
  hidden?: boolean;
}

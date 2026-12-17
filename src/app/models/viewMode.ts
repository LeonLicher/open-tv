export enum ViewMode {
  All,
  Favorites,
  Categories,
  History,
  Hidden,
  Football,
}

// Keep the fork-only view out of the database shared with the original app.
export function startupView(defaultView?: ViewMode): ViewMode {
  return localStorage.getItem("footballOnStart") === "false"
    ? defaultView ?? ViewMode.All
    : ViewMode.Football;
}

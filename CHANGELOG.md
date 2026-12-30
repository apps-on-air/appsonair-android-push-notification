# Changelog

## Unreleased

### Added

- **In-app messages.** HTML messages from the AppsOnAir console shown inside the app: banners,
  modals, full-screen pages and carousels. New `PushInAppMessages` API: `paused`, triggers,
  lifecycle and click listeners, `setUrlHandler`, `setLocationPermissionHandler`.
  `preventDefault()` on the will-display event keeps a message from showing.
- New `PushError.Code` values: `IAM_FETCH_FAILED`, `IAM_RENDER_TIMEOUT`, `IAM_RENDER_FAILED`,
  `IAM_ACTION_REJECTED`, `IAM_UNSUPPORTED_MESSAGE`.
- New dependency: `androidx.webkit:webkit`.
- In-app message pages get the safe area as CSS variables on `<html>`: `--aoa-safe-top`,
  `--aoa-safe-right`, `--aoa-safe-bottom` and `--aoa-safe-left` (px, kept current on rotation
  and resize), so a full-screen page can pad itself with `calc(var(--aoa-safe-right) + 8px)` and
  no script.
- In dark mode, an in-app page that doesn't handle themes keeps light defaults, so its text stays
  readable. A page that uses `data-aoa-theme`, `prefers-color-scheme` or `color-scheme` follows dark.
- In-app messages show faster: the WebView is kept after a message closes and reused for the
  next one (on low-RAM devices only when more are queued), and it is warmed up whenever IAM is
  on, not only when a message is eligible. An app that adds an in-app lifecycle or click
  listener gets the warm WebView too, even before the backend turns IAM on.

### Changed

These affect apps that only use push notifications:

- The device registers even when no push token is available (Firebase missing, token fetch failed).
  The token is attached when it arrives. `enabled` is now reported `false` while there is no token.
- Registration that fails with a network error, `5xx`, `408`, `425` or `429` is retried in the same
  app run (5 s, 15 s, 45 s, or the server's `Retry-After`), at most 3 times.
- Push events refused with `429` are kept and sent later instead of being dropped.
- The tags returned by registration replace the tags cached on the device (as `getTags()` already
  did), unless the app changed tags while registration was in flight.
- Listener and observer lists are thread-safe.

### Migration notes

- No code change is needed to receive in-app messages.
- `LOCATION_PROMPT` actions need `ACCESS_COARSE_LOCATION` (and `ACCESS_FINE_LOCATION` for precise)
  in your manifest; the SDK does not declare them.
- Custom Tabs for in-app message links need `androidx.browser` in your app; without it links open
  in the browser.
- Minified apps: the SDK's consumer ProGuard rules keep the in-app message JavaScript bridge, so
  no extra rules are needed.

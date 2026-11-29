# Per-platform source gating

Every client shows the same catalogue minus the rows it genuinely cannot serve. The decision lives in
one place, `src/main/kotlin/app/nyora/data/catalogue/CatalogueGate.kt`, and every host loader asks it
for a verdict per row instead of filtering on its own. The gate also produces a `CatalogueAudit`:
how many rows are visible, how many are hidden for each reason, and which engine keys the running
build has no engine for. A host publishes that audit (the iOS engine returns it from
`sources/catalog` and `sources/audit`) so a missing engine is a number, never a silent gap.

## Row signals

| field | meaning | verdict |
|---|---|---|
| id on the dead list (`blocked-sources.json`, generated from `patches.json`) | retired or canonically dead | `HIDDEN_DEAD` everywhere |
| `broken: true` | dead upstream, kotatsu `@Broken`, or no working route | `HIDDEN_BROKEN` everywhere |
| `engine` not in the build's `EngineRegistry` | the catalogue is newer than the compiled engine set | `UNSUPPORTED` — reported in the audit, the build is incomplete |
| `antiBot: "cloudflare"` + `cfWall: "A"` | fingerprint-only wall; OkHttp clears it | `VISIBLE` everywhere |
| `antiBot: "cloudflare"` + `cfWall: "B"` | Cloudflare JavaScript interstitial; needs a per-user `cf_clearance` | `HIDDEN_WALL_B` on platforms without a solver, `VISIBLE` elsewhere |

Rules are applied in that order. A broken row with an unknown engine is just broken; the audit only
blames the registry for live rows.

## Two client tiers

**Apps solve Cloudflare on the device, so they show everything except dead and broken rows.**

- `nyora-desktop` (Electron on macOS, Windows, Linux): fetches run through a Chromium session
  (`electron/challenges.cjs`, `browser-transport.cjs`) that clears the interstitial.
- `nyora-android`: `CloudflareInterceptor` opens a WebView, stores the clearance, retries.
- `nyora-ios`: the engine runs on the device as `NyoraEngine.xcframework`; on a challenge response
  `NyoraLocalEngine` runs `NyoraCloudflareSolver` (hidden `WKWebView`, interactive sheet when a
  Turnstile needs a human) and retries with the earned cookie and the same User-Agent.

**The web app cannot, so it hides `cfWall: "B"`.** `nyora-web` reads through the shared cloud helper
(`api.nyora.xyz`). A `cf_clearance` cookie is bound to the IP, TLS fingerprint and User-Agent of one
solver, so the helper cannot mint one per visitor; a Wall-B source would show an empty shelf there.
The helper detects a browser caller (it sends `Origin`) and serves the web tier automatically.
`NYORA_WEB_CF_SOURCES=1` overrides that for a deployment that runs its own solver. The Aidoku
extension is in the same tier.

Wall-A was validated by re-probing every A domain through the helper's own OkHttp client: 74 of 99
returned real manga, 8 were reachable but keyword-free (kept A), and the 17 that still got a
Cloudflare page were moved to B.

## Reference

```kotlin
val audit = CatalogueGate.audit(catalogueJson, ClientPlatform.IOS, GatePolicy(deadIds = blockedIds))
audit.isComplete        // false when the catalogue names an engine this build lacks
audit.unsupported       // engine key -> row ids, for the audit screen and the build log
audit.hiddenWallB       // always 0 on DESKTOP / ANDROID / IOS, > 0 on WEB / AIDOKU
```

`ClientPlatform` carries the only per-platform fact, `solvesCloudflare`. Adding a client means adding
one enum entry, not another filter.

## Build-time guarantees

`EngineRegistryCoverageTest` fails the engine build when any of these drift:

- an `*EngineFactory` declared under `engine/` is not registered in `EngineRegistry.kt`;
- a live row in `repo/*.json` names an engine the registry lacks (`mangafire` is the one exception:
  the helper and Android serve it with a native adapter);
- a registered engine has no row at all, so it could never be reached;
- the generated `catalogue.json` is incomplete for any platform, or hides Wall-B anywhere but the web.

The same suite runs inside `nyora-ios-engine` CI, which compiles these sources, so an iOS framework
can no longer ship with fewer engines than the catalogue needs.

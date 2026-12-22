[简体中文](RELEASES.md) | English

# Release notes (for users)

> One section per version, explaining **"what changes for you in this build"**. GitHub Release bodies
> are taken from here. Newest first.
>
> **There is exactly one source of truth for the version number**: `dshVersion` in `gradle.properties`
> at the repository root. The newest version number in this file must match it.

> How to write these: **one `##` per version → a one-sentence summary → category sections → upgrade
> notes**. Categories are Keep a Changelog's six (Added / Changed / Deprecated / Removed / Fixed /
> Security) plus `Known limitations` and `Upgrade notes`.
> Hard rules: `Fixed` appears only once per version (use list items for several fixes); no
> parentheses or technical nouns in headings; describe what the user experiences rather than which
> line changed; unsolved problems go under `Known limitations`, never hidden.

> ⚠️ **Known inaccuracies in the historical sections**: the upgrade notes of the early builds (fix1 – fix7)
> say "the first launch re-extracts the scripts (a few MB)", but the size measures at only **about 34 KB**
> (the `scripts` subdirectory totals 34 013 B), and it does not even happen automatically for users who
> already installed the app (real script-version comparison on startup only landed in fix10). Those sections
> are kept verbatim as a historical record; **the newest section wins**. Do not estimate upgrade time from them.
>
> ⚠️ **Scope note for the English version**: only the newest sections are translated in full. Older
> historical sections are summarized in a table further down; their full text lives in the Chinese
> original [`RELEASES.md`](RELEASES.md). Historical details are rarely what you need — if you are
> chasing a specific old build, read the Chinese file (or ask in an Issue).

---

## 0.1.6-SNAPSHOT-fix23

> **Phones with an older WebView can use the in-app UI again, and phones without a sandbox can run
> commands once you allow it.** Startup logs no longer contain access credentials, and config files
> can be edited inside the app.

### Fixed

- **The in-app UI no longer opens to a blank page on older WebViews.** Phones whose system WebView is
  older than 119 (many Huawei and Honor devices ship with a 114-era engine) only showed the "WebView
  is too old" gate; forcing past it gave a blank page and messages could not be sent.

  The app now fills in the eight APIs the dsh front end needs (`Promise.withResolvers`, `Promise.try`,
  `AbortSignal.any`, `AbortSignal.timeout`, `Object.groupBy`, `Map.groupBy`, `URL.parse`,
  `URL.canParse`) before page scripts run. WebView 100–118 with the layer injected is let through;
  below 100, or if injection fails, the old gate still applies. On a real device (Android 10,
  WebView 114.0.5.302) the workspace loads and the model replies. 119+ needs no layer and was not
  part of this test.

- **Sessions can send messages again.** Every session, new or old, failed on the first message with
  `session "…" is already owned by an active write handle`. Under proot the inode dsh's session lock
  saw through the fd and through the path did not match, and it gave up after three retries. A
  preloaded `inode-shim.cjs` makes the two agree; on device the model replies normally.

  The trade-off: a genuine "session owned by another process" is now also treated as fine, so that
  check is effectively off. The root cause is still undetermined (proot faking inodes has been ruled
  out) — see [#14](https://github.com/sqkl520/dsh-fcl-android-launcher/issues/14).

- **The no-sandbox banner no longer covers dsh's top bar.** It used to float over the WebView and hide
  buttons such as "More actions". It now takes its own row above the WebView. Tapping it opens the
  running instance's config page; once the switch is on its text reads "Running without a sandbox…".

- **The plugin installer can find pnpm.** The rootfs has no global `pnpm`, so installing from the
  plugin page failed with command-not-found. The startup script adds corepack's bundled shims to
  PATH and keeps the cache in the instance's private directory. On device `pnpm --version` returned
  `11.24.0`; installing an actual plugin from the marketplace has not been exercised yet — see
  [#15](https://github.com/sqkl520/dsh-fcl-android-launcher/issues/15).

- **Logs no longer grow to hundreds of KB without rotating.** The threshold went from 1 MiB to
  256 KiB, keeping the last ~128 KiB. Before the fix runtime.log had reached 845 KB and the instance
  log 775 KB; afterwards they measured 170923 B and 163053 B.

- **The inode warning printed on every start is gone.** It is printed only when
  `DSH_PROOT_SHIM_DEBUG` is explicitly set (non-empty, not 0). On device the new startup log has 0
  occurrences of `ProotCompat`.

- **A batch of silently swallowed failures is now visible.** An aborted delete transaction puts the
  instance back and rolls back the pending-delete record; signal-send failures on stop, backup
  failures in atomic writes, log rotation write-back failures and a missing `probe.sh` are no longer
  silent; a failed log rotation shows a banner on the logs page.

- **Text on light cards is readable again.** The automatic text colour now uses the WCAG contrast
  crossing point, fixing white text on the default primary #7797CF at 2.95:1.

- **Deleting an instance no longer leaves residue.** The delete wait budget shares one 13-second
  constant with the stop chain; previously deleting after 8 seconds left a 300 MB residue behind.

### Added

- **On phones without a sandbox, commands can run once you allow it.** Such devices (no Landlock, no
  bubblewrap, no user namespaces) have no usable sandbox backend for dsh's default `workspace-write`,
  so every bash call failed. Each instance's config page now has a "No sandbox run
  (danger-full-access)" switch: off by default; turning it on shows a confirmation explaining that
  commands will run as this app with no isolation and can read and write the app's private files
  (including the token and API keys); it can only be turned on when the sandbox probe verdict is
  "none". Once on, starting that instance passes `DSH_PERMISSION_MODE=danger-full-access`.

  The switch is stored per instance. On device: after enabling it and restarting the instance the
  process environment contained the variable, and the model ran bash in the WebView and returned
  output. In one app restart during acceptance the switch went back to off; the cause is unknown —
  see [#13](https://github.com/sqkl520/dsh-fcl-android-launcher/issues/13).

- **Config files can be edited inside the app.** dsh's own "Open config file" always fails on Android
  (no `xdg-open`). The instance config page's "Maintenance" section has a new "Edit config file"
  entry for `launcher.patch.yml`, `home/.credentials.yaml` and `home/profiles/web/cordis.patch.yml`.
  Editing while running asks you to stop first; credential files get no `.bak` (a second plaintext
  key); clearing `launcher.patch.yml` asks for confirmation.

- **The sandbox isolation level is visible.** The instance detail page has a "Sandbox isolation" row
  (full / partial / none / no data), and "none" explains the risk. Settings has "Sandbox and
  isolation → Re-probe sandbox": it clears the probe cache so the next start re-probes (clearing the
  cache does not restore a sandbox).

### Changed

- **WebView compatibility dialog text.** No gate when the compatibility layer was injected; on
  failure it names the missing APIs.

### Security

- **Access credentials are no longer written to startup logs.** dsh's token URL used to be written
  verbatim to `/tmp/dsh-start-<pid>.log` for the whole run. Every line written to the log now has the
  `token=` value replaced with `***`; the raw line only goes through the in-memory pipe to the
  launcher and is stored in a private 0600 file in the instance directory (`dsh-token-url.script`)
  for adopting the instance after the app is killed. On device the new log was 0 bytes; plaintext logs
  left by the old script are pruned at the next start by pid (only dead pids).

- **Subresources may come only from the same origin or loopback on the expected port.** A remote
  image rendered by the front end could send the session cookie to another port on the same host
  (cookies are not port-scoped); other ports are now refused.

- **Narrower external intents and clipboard.** Token-bearing links open through a narrowed intent
  (`CATEGORY_BROWSABLE`) and are marked sensitive when copied; the WebView cookie store is excluded
  from cloud backup and device transfer.

- **More redaction.** Dotted `sk-proj-…`, `AIza…`, and JSON fields `apiKey` / `api_key` /
  `access_token` / `secret` are now redacted; `portOf` reads only the URL authority's port, so a
  port in the query such as `?u=http://x:3080` no longer counts as the request port.

### Upgrade notes

- **Over-the-top install works** (fix22 → fix23 needs no uninstall).
- **Scripts updated (13 → 27)**: the first start after upgrading goes through the preparation page and
  re-extracts `scripts` (about 93 KB, seconds, rootfs and sessions untouched).
- **To run bash on a sandbox-less device, turn the switch on yourself**: Instances → Config → "No
  sandbox run (danger-full-access)", confirm, then **restart that instance**.
- **The first start after upgrading removes startup logs left by the old script**: dead-pid
  `/tmp/dsh-start-<pid>.log` files are deleted; logs of instances still running are left alone.

Still open in this build: [#13 no-sandbox switch showed off after one restart](https://github.com/sqkl520/dsh-fcl-android-launcher/issues/13), [#14 session-lock inode projection disables write-lock conflict detection](https://github.com/sqkl520/dsh-fcl-android-launcher/issues/14), [#15 pnpm plugin install not exercised on device](https://github.com/sqkl520/dsh-fcl-android-launcher/issues/15).

---

## 0.1.6-SNAPSHOT-fix22
> **The model provider you add no longer disappears.** Previously one restart wiped the provider you
> configured, with no warning at all.

### Fixed

- **Custom model providers now survive a restart.** The launcher used to rewrite the instance's config
  file on every startup — and that is exactly where dsh reads your custom model providers from, so a
  provider configured following the dsh docs was gone on the next launch. The launcher now maintains
  only its own two entries and leaves everything else untouched.

  `writeLauncherPatchOverlay` used to overwrite the whole file; it now merges: it claims `client-hmr`
  and `launcher-assets` by id, keeps the remaining entries and appends them after (dsh's patch
  semantics are "the later one wins"). On a real device `grep -c mygateway launcher.patch.yml` was 0
  after a restart before the fix and is always 1 after it. `R45LauncherPatchMergeTest` has 9 cases,
  one of which asserts the production call site actually calls the merge function — reverting to
  overwrite turns it red. Unit tests 1060/1060.

### Upgrade notes

- **Over-the-top install works** (fix21 → fix22 needs no uninstall).

---

## 0.1.6-SNAPSHOT-fix21
> **Risk warnings are no longer cut off when you increase the system font size.** The gate dialog
> body used to break off mid-sentence.

### Fixed

- **The gate dialog body is no longer clipped and can be scrolled.** At 1.3× system font size the
  dialog's body broke off mid-sentence, and what got cut was precisely "tapping 'Continue anyway' on
  this device will not restore these features" — the most important risk warning simply did not exist
  on a "small screen + large text" device. Height is now computed from the content's actual measured
  size, and any body length can be scrolled to the end.
- **The root cause was one layer deeper than the ledger recorded.** The layout already **had** a scroll
  container, but two things together defeated it: ① it used `0dp` + `weight`, and weight only
  distributes leftover space when the parent has a definite height, while the dialog root is
  `wrap_content`, so there was never any scroll budget; ② the height check compared the parent's
  measured height against the limit, and since the parent is also `wrap_content` that condition is
  almost always true, so long bodies were silently clipped.

### Upgrade notes

- **Over-the-top install works** (fix20 → fix21 needs no uninstall).

---

## 0.1.6-SNAPSHOT-fix20
> **A "failures must be visible" pass.** Several error paths used to swallow the failure silently, so
> you could never find out what happened.

### Fixed

- **Failures that used to be swallowed now surface.** Log rotation failing, the log write failing,
  instance deletion partially failing, the overlay write failing — each of these used to leave no trace
  at all. They now leave a visible record instead of a silent no-op.

### Upgrade notes

- **Over-the-top install works** (fix19 → fix20 needs no uninstall).

---

## 0.1.6-SNAPSHOT-fix19
> **A security hardening: nobody can steer your UI to another site any more.** Plus a batch of
> stability fixes.

### Fixed

- **The WebView can no longer be navigated to an arbitrary site.** A page could steer the in-app UI
  elsewhere. Navigation is now restricted to the expected origin
  (`127.0.0.1: expectedPort` or the page's own origin).
- **Stability fixes** to the launcher's session and instance handling.

### Upgrade notes

- **Over-the-top install works** (fix18 → fix19 needs no uninstall).
- **Scripts updated (11 → 13)**: adds the front-end asset caching plugin (`launcher-assets.mjs`,
  so opening the UI in an external browser no longer re-downloads ~2 MB of front-end files on every
  load) and bumps the scripts marker. The **first launch after upgrading goes through the
  "Preparing runtime" screen once** to re-extract the scripts (sub-second, rootfs and instance data
  untouched), and not again afterwards. If a `--patch` launch exits before becoming ready, the
  script automatically retries without `--patch`.

---

## 0.1.6-SNAPSHOT-fix18
> **The same dialog no longer reappears after you copy the access link.** And opening the UI in an
> external browser no longer re-downloads the front-end files every time.

### Fixed

- **After a successful copy, the same dialog no longer comes back.** Previously you tapped "Copy
  link", the link went to the clipboard, and two seconds later the UI showed "Continue anyway / Copy
  link / Open in external browser" again — asking about a choice you had just made. Now, after a
  **successful** copy, it stays dismissed.
- **Front-end assets carry a cache header**, so opening the UI in an external browser no longer
  re-downloads the same files on every page load.

> **Erratum (2026-12-11)**: the shipped fix18 APK (verified against the published asset) has
> `scripts/version` = 11 and contains no `launcher-assets.mjs` — **fix18 did not change the
> scripts**. The cache plugin actually shipped with **fix19** (scripts 11 → 13). Upgrading to
> fix18 does not trigger a script re-extraction; see the fix19 section.

### Upgrade notes

- **Over-the-top install works** (fix17 → fix18 needs no uninstall).

---

## 0.1.6-SNAPSHOT-fix17
> **Correcting three things the previous build stated wrongly**, and a real fix for the empty
> "choose workspace directory" dialog.

### Fixed

- **Correcting three things the previous build got wrong:**
  - **"The front-end bundle is not compressed" was wrong.** dsh's front-end bundle **is** gzip-compressed
    (level 1, only above 1 KB). The uncompressed size had been mistaken for the actual transfer size.
  - **"WebView being old explains the slowness" was wrong.** You were operating in an **external
    browser**, and that client does not use the system WebView at all. That point only explains "the
    in-app UI may crash on old devices" — unrelated to "the external browser is slow".
  - **"1.35 MB re-downloaded every time" was not the actual transfer size.** That was the uncompressed
    size. The conclusion "everything is re-sent on every refresh" still holds, but the number is much
    smaller.
- **The directory picker now starts somewhere that actually has content.** The dialog used to open
  empty, so you could not navigate anywhere. It now starts at the instance directory, where
  `workspace`, `home` and `node_modules` live.

### Upgrade notes

- **Over-the-top install works** (fix16 → fix17 needs no uninstall).

---

## Historical builds (summarized)

The full text of each of these lives in the Chinese original [`RELEASES.md`](RELEASES.md). Only builds whose
upgrade notes matter to you today are called out in the notes column.

| Version | Headline | Notes |
|---|---|---|
| `0.1.6-SNAPSHOT` (fix16) | API key exposure surface warning + diagnosable empty-directory typo | — |
| `0.1.6-SNAPSHOT` (fix15) | Ghost-instance protection + call-site contract tests | — |
| `0.1.6-SNAPSHOT` (fix14) | Comment corrections + reject `..` + auto-create custom directories | — |
| `0.1.6-SNAPSHOT` (fix13) | `HOME` points at the instance directory + customisable start directory | — |
| `0.1.6-SNAPSHOT` (fix12) | Open in browser + stable ports, so an external browser can stay authenticated | — |
| `0.1.6-SNAPSHOT` (fix11) | External browser could not pick a workspace — `HOME` now points at the instance workspace | — |
| `0.1.6-SNAPSHOT` (fix10) | Cross-implementation consistency tests drop the mirrored implementation; mutation verification added | — |
| `0.1.6-SNAPSHOT` (fix09) | Tests upgraded from "pinning implementation" to "contract + pipeline" | — |
| `0.1.6-SNAPSHOT` (fix08) | One definition of "is it installed"; failures are no longer swallowed | — |
| `0.1.6-SNAPSHOT` (fix07) | Startup retry and stop reliability | — |
| `0.1.6-SNAPSHOT` (fix06) | **Merges the former fix6~fix10**: new app identity, install progress, external-browser 401, gate-dialog dead ends | **Package name changes to `com.dsh.fcl.androidlauncher` with a dedicated key (not debuggable). Earlier `.debug` builds can coexist** |
| `0.1.6-SNAPSHOT` (fix05) | Install progress visible; external-browser 401 and dead-end buttons handled | — |
| `0.1.6-SNAPSHOT` (fix04) | — | Package names carry a `.debug` suffix with the public debug key |
| `0.1.6-SNAPSHOT` (fix03) | — | — |
| `0.1.6-SNAPSHOT` (fix02) | — | — |
| `0.1.6-SNAPSHOT` (fix01) | — | — |
| `0.1.6-SNAPSHOT` | Base 0.1.6 build | — |
| `0.1.5-SNAPSHOT` | Task area, setup page and right panel polished | — |
| `0.1.4-SNAPSHOT` | Instance management and version download reworked | — |
| `0.1.3-SNAPSHOT` | Slimmed rootfs (314 MB → 149 MB) | — |
| `0.1.2-SNAPSHOT` | Setup page and a task area; fixed duplicate installs | — |
| `0.1.1-SNAPSHOT` | **The APK bundles the full rootfs** — no manual setup | 1.4 GB free space for first extraction |
| `0.1.0` | First installable version | First release; rootfs had to be prepared manually |

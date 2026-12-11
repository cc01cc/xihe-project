---
title: DEV-011 - UI Visual Checklist
category: dev-guide
lang: en
sidebar_group: "Developer Guide"
sidebar_order: 11
created: 2026-05-31
updated: 2026-11-22
status: active
---

# UI Visual Checklist

> PRs involving UI changes must verify each item in this checklist. Issues found are from actual E2E screenshot reviews.

## 0.1 Checklist map (two columns)

<svg viewBox="0 0 660 308" width="100%" role="img" aria-labelledby="dev011-overview-en">
  <title id="dev011-overview-en">DEV-011 checklist map: §1–§9 item by item, §10–§18 criteria families</title>
  <rect x="16" y="16" width="312" height="276" fill="#f9fafb" stroke="#d1d5db"/>
  <rect x="332" y="16" width="312" height="276" fill="#f9fafb" stroke="#d1d5db"/>
  <text x="32" y="42" font-size="12" fill="#374151">Checklist §1–§9</text>
  <text x="348" y="42" font-size="12" fill="#374151">Criteria §10–§18</text>
  <rect x="336" y="50" width="304" height="22" fill="#eef2ff"/>
  <text x="32" y="68" font-size="12" fill="#374151">§1　Page render</text>
  <text x="32" y="90" font-size="12" fill="#374151">§2　Icon render</text>
  <text x="32" y="112" font-size="12" fill="#374151">§3　Theme switch</text>
  <text x="32" y="134" font-size="12" fill="#374151">§4　Sign-in page</text>
  <text x="32" y="156" font-size="12" fill="#374151">§5　Chat view</text>
  <text x="32" y="178" font-size="12" fill="#374151">§6　Sidebar</text>
  <text x="32" y="200" font-size="12" fill="#374151">§7　Dark mode</text>
  <text x="32" y="222" font-size="12" fill="#374151">§8　i18n</text>
  <text x="32" y="244" font-size="12" fill="#374151">§9　E2E baseline</text>
  <text x="348" y="68" font-size="12" fill="#312e81">§10　Attention</text>
  <text x="630" y="68" font-size="10" fill="#4f46e5" text-anchor="end">L0–L4</text>
  <text x="348" y="96" font-size="12" fill="#374151">§11　UI review</text>
  <text x="348" y="124" font-size="12" fill="#374151">§12　Motion</text>
  <text x="630" y="124" font-size="10" fill="#4f46e5" text-anchor="end">M0–M3</text>
  <text x="348" y="152" font-size="12" fill="#374151">§13　Top bar</text>
  <text x="348" y="180" font-size="12" fill="#374151">§14　Copy wording</text>
  <text x="348" y="208" font-size="12" fill="#374151">§15　Landmark</text>
  <text x="348" y="236" font-size="12" fill="#374151">§16　Nesting</text>
  <text x="348" y="264" font-size="12" fill="#374151">§17　Form design</text>
  <text x="348" y="288" font-size="12" fill="#374151">§18　Four dimensions</text>
</svg>

> Caption: the left column is the item-by-item checklist (§1–§9, page rendering → E2E baselines); the right column is the criteria families readable by a gate (§10–§18). Two ladders live
    only in the right column: §10 uses L0–L4 (layer ladder), §12 uses M0–M3 (motion budget, read alongside §10, see §12.2). Anchors are the H2 titles of each section.

## 1. Page Rendering

- [ ] Page has no blank/white screen (Vue inline template not rendering → must use SFC)
- [ ] Title and subtitle text display correctly
- [ ] Form field labels align with input boxes
- [ ] Button text/icons are fully readable
- [ ] **Two-surface check (light)**: rail / navigation panel / file tree / dock = canvas `#f7f7f8`, main content and cards = content `#ffffff`; mean channel delta **3.01%** (algorithm in
  §7.1), inside the 2–4% target
- [ ] **Two-surface check (dark)**: canvas `oklch(0.185 0 0)` (≈ `rgb(19,19,19)`) vs content `oklch(0.145 0 0)` (≈ `rgb(10,10,10)`); mean channel delta **3.53%**, also inside 2–4%
- [ ] **No horizontal overflow at the four breakpoints**: test 1800 / 1440 / 1280 / 1024 (with dock open and file tree expanded), `document.documentElement.scrollWidth <= clientWidth`
- [ ] **Dock mode follows the breakpoint**: ≥1800 derives `pinned`, <1800 derives `floating`; a manual switch survives reload (`dockModeManual`) and the UI shows a manual marker

## 2. Icon Rendering

- [ ] All icons use `@lucide/vue` components (**prohibit** `i-lucide-*` CSS classes in dynamic components)
- [ ] Theme settings page icons (Sun/Moon/Monitor) display correctly
- [ ] Send button paper plane icon displays correctly
- [ ] Message bubble bot/user avatar icons display correctly

> **Root Cause**: `i-lucide-*` CSS classes are unreliable in Tailwind v4 dynamic rendering scenarios. All icons must use `@lucide/vue` Vue components.

## 3. Theme Switching

- [ ] Light mode: white background, dark text, visible buttons
- [ ] Dark mode: sidebar and chat area have distinguishable color difference (`--sidebar-background` and `--background` difference ≥ 4%)
- [ ] Dark mode form input borders are visible
- [ ] No flickering/ghosting after theme switch
- [ ] Theme settings page three buttons (light/dark/system) all render icons

## 4. Login/Register Page

- [ ] Login page: title "Login", username/password fields, login button, "Don't have an account? Register" link
- [ ] Register page: title "Register", username/password/confirm password fields, register button, "Already have an account? Login" link
- [ ] Bottom link text is not redundant (should not show "Login Login")
- [ ] Form fields have correct `name` attributes (E2E selectors depend on them)

## 5. Chat Interface

- [ ] Empty state: displays "No conversations" text
- [ ] Message bubbles: user messages right-aligned with dark background, assistant messages left-aligned with white background
- [ ] Assistant message avatar has bot icon, user message avatar has person icon
- [ ] Timestamp displayed below message
- [ ] Input box placeholder text is correct
- [ ] Send button disabled when input is empty (semi-transparent)

## 6. Sidebar

- [ ] Conversation list grouped by time (Today/Yesterday/Earlier)
- [ ] Search box filters conversation list on input
- [ ] "No conversations" displayed when search has no matches
- [ ] Clicking conversation item highlights current selected state
- [ ] Navigation panel collapse/expand animation is smooth; when collapsed the rail exposes an explicit expand entry (no hidden shortcut)

### 6.1 rail (`GlobalRail`, dual state: 56px icon-only collapsed ↔ icon + label expanded)

- [ ] **Dual state** (`GlobalRail.vue:187`: `--sidebar-width-icon: 3.5rem` = 56px collapsed, `--sidebar-width: 12rem` = expanded, `collapsible="icon"`): icon-only with no text labels when
  collapsed, icon + label when expanded; every icon has an `aria-label` and a hover tooltip
- [ ] Collapse/expand affordances live **neither only in the navigation panel header nor behind a shortcut**: the global rail ships its own `SidebarRail` hover toggle (`GlobalRail.vue:398`)
  plus `⌘/Ctrl+B` (`SidebarProvider`); the navigation panel additionally renders a 56px collapsed strip (`Sidebar.vue:284-288`, `sidebar-collapsed-strip`, expand control only); below `1024`
  the whole global rail is hidden (`App.vue:29-36`)

### 6.2 Three column widths and viewport clamping (PLAN-0582)

- [ ] Navigation panel **220–360** (default 280), file tree **200–320** (default 240, collapsed 40), dock **320–480** (default 360)
- [ ] **Assert widths rail-vs-rail, or with a tolerance — never an exact integer on a rendered width**: `store px → rendered px error ≤1%+1px; collapsed ≤2.5%`. Why: reka drives the layout
  in **percent** (inline `flex: <p> 1 0px`), so px→% quantizes, and the resize handle's `-ml-1` takes part in grow distribution; the **collapsed tier is a different source of error**
  (`data-state=collapsed` ⇒ layout is 4.44%, so the same absolute error is ~2.4% of 40px) — do not merge the two tiers into one number. Five-tier readings and the three falsified
  hypotheses: this task <!-- task-28 -->
- [ ] Separator semantics: `role="separator"` + `aria-valuenow/min/max`; arrow keys ±16, `Home`/`End` jump to bounds; **double-click restores the default width**; a live width bubble is
  shown while dragging
- [ ] **Viewport clamping never writes back**: the panel renders 260 at 1280–1439 and 240 at 1024–1279; returning to a wide viewport restores the user's value — prove it by comparing
  `localStorage` `xihe-layout-global.navWidth` before and after
- [ ] **Anti-squeeze** (spec §1.5-C; the main column is the protected quantity; shipped with S3b + S5-W2): ① hard floor **640** (`MAIN_MIN_WIDTH`) outranks everything, **including a manual
  expansion preference**; ② **720 comfort line** (only while a pinned dock squeezes the row): the **file tree** yields first → if still <720 the **navigation panel** yields next — the order
  is fixed (`file tree → navigation panel`, `navYielded` collapses the panel to the rail); ③ if still under **640**, the dock **renders** as `floating` (the dock is **not closed**, the
  user's pinned choice is kept) with a one-shot notice (`workspace.squeezeFloatingNotice`) — never silently; ④ if still under 640 after floating, the file tree then the navigation panel
  yield in turn (the nav panel is the last lever and yields even if the user re-opened it) — the floor is never breached

## 7. Dark Mode Contrast

| Element | Expected |
|---------|----------|
| Sidebar background | 2-4% brighter than chat area (to distinguish levels) |
| Chat area background | No less than 6% brightness (avoid pure black) |
| Card/bubble background | 2% brighter than chat area (highlight content) |
| Borders | Still visible in dark mode |

### 7.1 Light-mode layering (PLAN-0582 new criterion)

The page canvas token `--background` = `oklch(0.985 0 0)` ≈ `rgb(250,250,250)` (DSD-1521 option B, decided by the user on 2026-11-21) is a separate channel from
    `--surface-canvas = var(--sidebar)` in the table below; do not back-derive `--background` from the hex values in this table.

| Element | Expected |
|---------|----------|
| canvas (rail / navigation panel / file tree / dock) | `--surface-canvas` = `#f7f7f8` |
| content (main content / cards / inputs) | `--surface-content` = `#ffffff` |
| Mean channel delta between the two layers | **3.01%** (inside the 2–4% target) |
| Borders | `--border-subtle` = `#e5e7eb`, 1px single line; never double lines between the two layers |
| Dark-mode counterpart | canvas `oklch(0.185 0 0)` (≈ `rgb(19,19,19)`) vs content `oklch(0.145 0 0)` (≈ `rgb(10,10,10)`), mean channel delta **3.53%** |

**Algorithm (reproducible; "looks about right" is not acceptable)**: mean channel delta = Σ|per-channel delta| ÷ 3 ÷ 255 × 100. Light = (8+8+7)/3/255 = **3.0065% → 3.01%**; dark converts
    the achromatic oklch values (`Y = L³` for zero chroma, then sRGB-encode) to `rgb(19,19,19)` vs `rgb(10,10,10)` = 9/255 = **3.53%**. Reference WCAG contrast: light **1.07:1**, dark
    **1.06:1** — this is a **layering metric**, not a readability criterion (text contrast is judged by the table above).

## 8. i18n

- [ ] All user-visible text uses `t()` internationalization function
- [ ] Both zh-Hans and en locales have corresponding keys
- [ ] Link text does not show raw keys (e.g., `login.login`)
- [ ] Form validation error messages have corresponding translations
- [ ] Zero key-set difference between locales (measured 2026-11-10: `packages/ui/src/i18n/index.ts` zh 2307 / en 2307) — machine check: `xhkit gate run check:ui-hygiene` (a standing gate since this
  task; read-only, silent on success) <!-- task-96 -->
- [ ] A key's `{placeholder}` set is identical on both sides (drift renders "undefined" at runtime)
- **Known trap (measured 2026-11-10)**: a wrong prefix inside a same-named family only shows up at runtime — the second line of `ApprovalModal.vue`'s "handled in another window" notice used
  `chat.approvalResolvedElsewhereDraftKept` while the key lives under `workspace.*`, so users saw the bare key (fixed in `efa527a0`). Scan recipe: key diff + placeholder drift + static
  `t("…")` references; the scanner is now a standing repo gate: `xhkit gate run check:ui-hygiene` (`A03-xihe/scripts/i18n-scan.mjs`, this task). <!-- task-96 -->
- **Known trap (measured 2026-11-10) | ellipsis glyph**: a hand-written `Loading...` (three ASCII dots) and the actual i18n value `common.loading` = `加载中…` (**single U+2026 character**)
  are different strings ⇒ a `text=Loading...` / `textContent` assertion fails even though the page renders it (this task: the product was already fixed and the test still failed).
  **Rules**: ① assert on structural anchors first (`data-testid`, role, `aria-*`); ② when text must be asserted, take the value from the i18n source instead of a literal; ③ if a literal is
  unavoidable, match only a punctuation-free stable prefix. Same family of character diffs: full-width vs half-width brackets, `：`vs`:`, `·`vs`-`, and non-breaking spaces (U+00A0). <!--
  task-112 -->
- **New-gate first-day false-positive audit (measured 2026-11-10, this task)**: on day one `xhkit gate run check:ui-hygiene` **false-positived 3 times** under its `literal-brace` rule — the vue-i18n
  literal interpolation `{'@'}` in `chat.delivery.mentioned`, and the mcpServers JSON sample in `settings.jsonPlaceholder` (one per locale); it only became usable after "allow when the
  brace content is an identifier / a `'…'` literal / contains a quote". Three requirements: ① **audit for false positives on day one** — run the gate on the real repo and classify every hit
  as a real defect or a rule false positive; **shipping with un-triaged noise means nobody reads it later** (a gate nobody reads is not a gate); ② **false-positive criteria** — a real
  leftover placeholder is a non-identifier brace (`{...}`, `{ … }`, `${x}`); legitimate braces are declared interpolation params `{name}`, vue-i18n literals `{'@'}`, and JSON samples (a
  quote inside the braces); ③ **every allow-rule needs a positive unit test** — here `legitimate braces (vue-i18n literals, JSON samples) are not false positives` exists alongside the
  negative case asserting `{...}` still fails; **changing the rule means changing both**. <!-- task-96 task-148 -->

## 9. E2E Screenshot Baselines

- [ ] `login-page` — Login page full render
- [ ] `register-page` — Register page full render
- [ ] `chat-empty` — Empty session page + sidebar
- [ ] `chat-with-messages` — Session page with messages
- [ ] `theme-default-light` — Light theme page
- [ ] `theme-dark-persisted-chat` — Dark-mode session page
- [ ] `workspace-3col-1920` — Workbench three columns (rail + panel + tree/main/dock) @1920
- [ ] `workspace-dock-overlay-1440` — Dock overlay mode @1440 (shadow, main column not part of flex)
- [ ] `workspace-rail-collapsed` — Rail state after the navigation panel is collapsed
- [ ] `workspace-tree-empty` — File tree empty state (primary create-file + secondary upload + drag hint)

> **Platform limitation (do not misread as a regression)**: baseline comparison **only runs on Linux** (`packages/ui/e2e/helpers/visual.ts:16-26`: on non-Linux it attaches a
    `visual-baseline-platform` annotation and returns). A "pass" on Windows means **not compared** — it can only be reviewed manually via actual/diff, and the record must state "Linux lane
    not run".

> **Assertion trap (measured 2026-11-10) | redirects drop the query string**: since `6002ea60` (PLAN-0752 M1) `/settings/config` is `redirect: () => defaultLayerPath("instance")`, which
    **does not carry the query** ⇒ `goto("/settings/config?tab=tool-faces")` silently loses its parameter, so a test can **land on the right page while asserting a different state** (an old
    read-only view vs the domain page's default tab). **Rules**: ① before asserting, check whether the path is a component route or a redirect in `router/index.ts`, and whether the redirect
    forwards `query`/`params`; ② for tests aimed at legacy entries, also assert the landed URL (`page.url()`) or the target page testid instead of content alone; ③ during migration, point
    tests straight at the final address (and in new code never push a legacy literal — reuse the SSOT helper from `lib/settingsIa`).

> **Assertion trap (measured 2026-11-10) | Vue boolean attributes bound as `:attr="cond"`**: Vue has two attribute paths — a name that exists as a DOM property (`key in el`) goes through
    `patchDOMProp`, which coerces booleans correctly; everything else goes through `patchAttr`, whose boolean check is the **seven-name** `isSpecialBooleanAttr` list
    (`itemscope,allowfullscreen,formnovalidate,ismap,nomodule,novalidate,readonly`, `@vue/shared` 3.5.44) — **not** `isBooleanAttr`. A boolean attribute outside that list receives `false`
    and is rendered as `attr="false"`, and HTML only checks a boolean attribute's **presence** ⇒ the control stays disabled forever while looking "set to false". **Measured in this repo's
    jsdom**: `inert: false` ⇒ `inert="false"` (attribute still present; this task failed with `expected 'false' to be undefined`); `disabled` / `hidden` / `readonly` / `required` /
    `multiple: false` ⇒ attribute correctly removed (they are DOM properties and take the other path). **Executable rules**: ① always bind `:attr="cond || undefined"` (or
    `cond ? '' : undefined`) — never bet on whether a given attribute has a DOM implementation in the current environment; ② the unit test must assert the attribute is **absent** in the
    false state — `expect(el.hasAttribute("inert")).toBe(false)`; `toHaveAttribute` alone passes on `attr="false"` because the attribute really is there; ③ for new HTML attributes (`inert`
    / `popover` / `commandfor` / `anchor`) write rule-① style instead of copying today's browser behaviour — "does it have a DOM property" shifts with browser and jsdom versions. <!--
    task-122 -->

> **Interaction trap (measured 2026-11-12) | `AlertDialogAction` closes first and wipes the pending decision**: `AlertDialogAction` wraps reka-ui's `DialogClose` and closes
    **unconditionally** on click; the close synchronously fires `@update:open` first, so a "payload to submit on confirm" held in a ref is cleared by that handler before **your own click
    handler** runs — it then reads `null`, the confirm dialog is already gone, and **no request is ever sent** (this task). **How to recognise it**: all copy assertions pass while the
    request never fires — the dialog did open and the wording did match, yet the call count stays 0 (`expected "vi.fn()" to be called 1 times, but got 0 times`). That red is routinely
    misread as "the mock isn't wired", because nothing on screen looks wrong, so the fix people reach for is a more realistic mock — which cannot help. **First check**: log the payload
    inside the click handler; `null` means this trap. **Fix**: never let `AlertDialogAction` carry an action with a side effect — use a plain `Button` and control the close order yourself
    (grab payload → close → submit); measured in `components/settings/PersonalSkillCreateDialog.vue`. <!-- task-312 -->


## 10. Attention budget and the danger-red two-stage criterion (user ruling 2026-11-03; probe 2026-11-17）
> 依据：task-109

> **This section exists on the zh-Hans side as well; the two sides are structurally divergent.** The zh-Hans file numbers it
> `## 10. 注意力预算` — do not translate an English section number back into a zh-Hans one, or you will edit the wrong section.

**Principle**: visual weight (colour, contrast, fill) is allocated by **what attention is for**, not by element identity.
Before colouring a new element, ask three questions: how often is it used, how irreversible is it, how hard is it to find?
**Only actions where a mistake is likely deserve colour**; frequent-but-harmless or low-frequency-but-obvious actions stay neutral.

### Ladder (L0–L4)

| Level | Purpose | Allowed treatment | Per-screen budget |
| --- | --- | --- | --- |
| L0 Surface | page/card background | white / near-white / light grey | unlimited |
| L1 Content | body text, headings | dark grey text; hierarchy carried by size and weight | unlimited |
| L2 Actionable | buttons, borders, icons, hover | mid-grey border + text; hover adds a light wash only | unlimited |
| L3 Emphasis | primary CTA, selection indicator, focus ring | may take colour, but **1–2 places only** | ≤ 2 |
| L4 Danger | delete, overwrite, irreversible | **red, and only at the confirmation step** | ≤ 1 |

Decision question: **if this element disappeared, would the user take a wrong action?** Yes → L3/L4; no → L2, no colour.

### State matrix (each state may use only its channel — never express a state by recolouring)

| State | Correct treatment | Forbidden |
|---|---|---|
| hover | add a very light wash only (one step darker than the surface); text and border unchanged | hover turning brand colour / turning blue |
| **focus (keyboard)** | ring outline (2px ring + offset), **visually distinguishable from hover** | the same background change as hover (keyboard users cannot tell where focus is) |
| active/pressed | a slight sink or one more step of background | filling with brand colour |
| selected | **2px left indicator bar + light background**, text one weight heavier | filling the whole row with brand colour |
| disabled | lower contrast but **≥3:1** readable + `cursor: not-allowed` | so faint it looks like a rendering bug |
| danger | red **only on the element that is actually dangerous**, never the whole block | a full-width red background |

### Discoverability exception

All-neutral does not mean nothing can be found. Low-frequency actions stay discoverable through **a fixed position + a text label + empty-state guidance**, not through colour; once colour
    is gone those channels must still be there.

### Focus-state evidence discipline (2026-11-15, ; measured in )
> 依据：D-1435 · task-40

When capturing an acceptance shot of a focus ring, **use only the keyboard path (Tab / `tab=<n>`); never scripted `focus()`, and never a mouse-driven step inside the same shot**. This is
    not a preference — it is what was measured:

| preceding action | path | `:focus` | `:focus-visible` | ring visible in the image |
|---|---|---|---|---|
| none | scripted `focus()` | true | **true** | yes |
| **click a button first** | scripted `focus()` | true | **false** | **no** |
| click first | Tab to the target | true | true | yes |

⇒ what decides `:focus-visible` is **whether a pointer interaction happened before**, not "scripted versus keyboard". The `expand`/`hover` steps of a screenshot script are themselves
    pointer operations, so taking the focus shot after a panel-revealing step **reliably produces an image without a ring**.

**Two hard constraints**: (1) a focus image must go through `tab`; (2) `focus=` is allowed only when the target sits behind dozens of tab stops (measured: 53 Tab presses on one page), and
    it **must not share a shot with `expand`/`hover`** (the script hard-blocks this). **A fake focus image is the worst class of evidence: `:focus=true`, an activeElement present, a PNG
    written — it looks entirely normal.**

### Danger red: two orthogonal axes, judged separately (2026-11-17, judgement + historical `check-danger-entry` probe)
> 依据：task-109

The ladder's "red only at the confirmation step" (axis B) and "only mistakes deserve colour" (axis A) are **independent**.
Collapsing them into one judgement produces the classic error: reading "this should have had a confirmation" as "this should not be red".

| Axis | Question | If yes | Who judges |
| --- | --- | --- | --- |
| **A — should it be red at all** | If this element disappeared, would the user take a wrong action? | Yes ⇒ L3/L4; no ⇒ L2, no colour | **Human** (needs business semantics: reversibility, uncommitted state, rollback surface) |
| **B — which stage carries the red** | Is the red present **only at the confirmation step**? | No ⇒ violation | **Machine** (static scan, below) |

**The order cannot be reversed.** Decide A, then B. If A says "a mistake is likely" while the confirmation surface **does not exist yet**,
the finding is **missing confirmation**, not "should not be red". Recolouring at that point **hides** the dangerous action
(neutral colour plus a one-click irreversible delete) and is worse than the status quo. Correct order: **build the confirmation surface first, so the red has a place to land**.

#### Axis B: four states, machine-checkable

The unit of judgement is **an element in a stage** — not a component, not an action. The entry control and the confirm control of one action
are two separate judgements with different verdicts.

| State | Meaning | Verdict | Typical form |
| --- | --- | --- | --- |
| `ENTRY_STATIC` | red is present in the static face and not inside a confirm surface | **violation** | `class="text-destructive"` |
| `CONFIRM_SURFACE` | element sits inside a confirm container | compliant | `bg-destructive` inside `BaseModal` / `ConfirmModal` / `AlertDialogContent` |
| `HOVER_ONLY` | the only red token is in an interaction segment (`hover:` / `focus:` / `active:` / `peer-*:` …) | compliant | `text-muted-foreground hover:text-destructive` |
| `STATE_GATED` | red appears only in a dynamic conditional branch | compliant | `:class="pending ? 'text-destructive' : 'text-muted-foreground'"` |

#### Three boundaries that are easy to get wrong (each pinned by a counter-fixture)

1. **Visibility gating is not colour gating.** `opacity-0 group-hover:opacity-100` only makes the control *visible* on hover; the colour itself is still a static red ⇒ `ENTRY_STATIC`. The
    criterion is **which body the colour token sits in**, not when it becomes visible.
2. **A red confirmation surface does not excuse a red entry.** If one action has both, the entry still violates.
3. **A conditional branch must be reachable both ways.** An object-literal `:class` key whose value is the **literal `true`** (`{ 'text-destructive': true }`) is not a branch ⇒
    `ENTRY_STATIC`; only a ternary or a variable-keyed object with **both branches reachable** counts as `STATE_GATED`.

#### Executable criterion (`check-danger-entry`, historical probe)

The criterion text is the script's exported `CRITERION` constant, kept word-for-word identical to this section (this ruling: only document what a machine can check). <!-- D-1767 -->
> This probe was removed in the `xhkit`/`mise` migration and has no current executor. The criterion and readings below are kept as a dated record, not as a runnable command.
**Verbatim source (do not reword the punctuation or arrows — these lines *are* the machine criterion)**:

```js
CRITERION = {
    id: "DEV-011:155",
    question: "这个元素如果消失，用户会误操作吗？",
    answerYes: "会 -> L3/L4；L4 危险红按 :153 只在确认时出现",
    answerNo: "不会 -> L2，不许上色",
    ladder: "DEV-011:153 L4 危险 = 红，只在【确认时】出现，每屏 <= 1",
}
```

> The values are **intentionally kept in Chinese**: `CRITERION` is a machine-readable constant whose source of truth is the script,
> and the zh-Hans document quotes it verbatim. Translating them here would create a second wording that no tool compares against.

```bash
# historical probe (removed in xhkit/mise migration; no current executor)
check-danger-entry --selftest   # fixtures + bidirectional mutation; exit 0 means the criterion itself is trustworthy
check-danger-entry              # full-repo scan, compares against baseline; exit 1 = new violations
check-danger-entry --raw        # full table of every reading as state × rawState (= --readings)
check-danger-entry --json       # baseline document + a raw-shape section (raw never enters the baseline file)
check-danger-entry --write-baseline    # accept current state (idempotent: two writes on one tree share a sha)
check-danger-entry --migrate-baseline  # rekey a baseline (boundary-checked, see below)
```

**The criterion must be able to go red**: `--selftest` runs a **bidirectional mutation** — moving the confirm-surface red onto the entry must flip to `RED`;
moving the entry red back onto the confirm surface must flip to `GREEN`. A criterion that only verifies one direction is a biased instrument, and the next defect passes through it.

#### Two readings: public bucket vs shape reading （2026-11-17）
> 依据：task-142

Every reading carries two numbers. They have **different jobs and are never merged**:

| Reading | What it is | Used for judgement |
| --- | --- | --- |
| `state` | **Compliance verdict.** Container recognition overrides it: anything inside a confirm surface is recorded as `CONFIRM_SURFACE`, no matter whether its own red is static or branch-gated | **Yes** — the only driver of the exit code |
| `rawState` | **Shape reading.** The classifier's raw verdict on *the red of that element itself* (static / interaction-gated / dynamic branch / disabled segment) | No — never enters the public buckets |

A mismatch between the two is **expected** (a `CONFIRM_SURFACE` entry usually has `rawState = ENTRY_STATIC`; static red inside a confirm surface is legal by definition).
What you watch is the **change** in shape readings: ① a `rawState` downgrade; ② the number of dangerous readings dropping while no bucket grew — the element became `NONE` (it vanished from
    the reading table).
The report prints the shape section by default; `--raw` prints the whole table; `--json` carries a `raw` section.

**Why it has to be printed** (this task measurement): after fixing the bundled foreground literal in `ConfirmModal`, `rawState = STATE_GATED` went 5 → 6, <!-- task-137 -->
while the public buckets only recorded `CONFIRM_SURFACE` 17 → 18 — a reader could see the latter and nothing printed the former.

#### Baseline and keys
> 依据：task-143

The baseline key is `file:(id||tag)`; `id` is the **verbatim** `data-testid` (template literals keep their interpolation, e.g.
`provider-connection-delete-${defaultConnection.id}`). When two entries share a key base, `#1/#2` is appended by line order and the collision is printed (never silent).

- **Never key by line number**: 3 of the 8 baseline lines drifted within one working session (1340→1347 / 1921→1928 / 2256→2335+). Inserting one import creates a paired "gone + added" false red.
- **Accepting and rekeying are separate operations**: `--write-baseline` accepts the current state (no boundary check); `--migrate-baseline` rekeys it and refuses to write unless the
  content multiset `file+tokens+conditional` still matches the old baseline **entry for entry** (**exit 3**). Rekeying is fine; smuggling in new entries is not.

#### Three ways a confirm surface is recognised （2026-11-17）
> 依据：task-149

| Source | Rule | Why it is needed |
| --- | --- | --- |
| Name allowlist | `BaseModal` / `ConfirmModal` / `AlertDialogContent` / `DialogContent` / `RevertPreviewDialog` | Vendor and in-house confirm shells that already existed |
| Hand-written semantics | `role="alertdialog"` **and** `aria-modal="true"` | A hand-written confirm box has no component name (case `ProviderHub:1934`). `aria-modal` is required: plenty of always-mounted blocks carry a bare `role`, and whitelisting those would hide real violations |
| Derived from source (modal shell) | **every** `<slot>` of the component renders inside a modal primitive (`DialogContent`/`SheetContent`/`AlertDialogContent`/`BaseModal`/`ConfirmModal`) | The allowlist is maintained by hand, so its gaps surface as false positives (case `CheckpointDialogShell` ⇒ `RevertPreviewDialog:427`) |

**`role="dialog"` is deliberately excluded**: a generic dialog is not the confirmation stage (navigation sheets and import forms are dialogs too), and none of the four hand-written
    `role="dialog"` sites contains a dangerous action element (measured 2026-11-17).
**The derivation rule is "every slot exit is inside a modal", not "the template mentions a modal primitive"**: the latter pulls in `Sidebar.vue` (desktop slot in a plain div, only the
    mobile branch goes into `SheetContent`) and `FileNodeMenu.vue` (slot in a plain element, the `BaseModal`s are siblings).
Measured on fixtures (`fixture-m-not-shell` + `fixture-n-not-shell-user`): under the loose rule the host's **entry red reads as `CONFIRM_SURFACE`**, `--selftest` fails both anchors and
    exits 1 — **a false compliant is worse than a false positive, and it is silent** (the report only shows "fewer violations"). Derived names are printed in the report
    (`推导出的模态外壳：…`) so they cannot become a second invisible allowlist.

#### The `cn('…')` fallback must gate per token ( ③)
> 依据：task-149

When a `:class` expression has no object, no ternary and no array (the common vendor form `cn('…default classes…', props.class)`), the old code judged the whole literal "always on",
so every per-token gate inside the literal was lost: `data-[variant=destructive]:text-destructive` means "red only under the destructive variant" but was read as red at the entry
(`DropdownMenuItem:27`, a vendor default class — changing it means editing code that is already correct).
Now each token is gated (variant / interaction / disabled) and the **worst** verdict wins; if any single token is bare, the result is still `ENTRY_STATIC` (counter-fixture
    `fixture-j2-cn-bare` pins this, so the rule cannot degrade into "always `STATE_GATED`").
The variant anchor was also widened to `(?:^|[\s:])` because `dark:data-[variant=destructive]:focus:bg-destructive/20` (modifier first) used to read as ungated;
**only structural variants are widened (`data-`/`aria-`/`has-`/`[&…]`), not `dark:`/`sm:` themselves** — `dark:bg-destructive` is still static red to a dark-mode user.

**Known limitations** (state them, or the next reader treats them as bugs):
1. The confirm arm of an inline two-stage confirmation (the second button rendered by a `v-if` on the same row) is not inside a confirm container and is reported as `ENTRY_STATIC`;
   the scan annotates it with the `<v-if condition>` so a human can judge. It deliberately does **not** treat every conditional branch as compliant — that would remove the bite from the
   entire "red at the entry" category.
2. A hand-written confirm box using `role="dialog"` is not whitelisted (a generic dialog is not the confirmation stage); use `role="alertdialog"` + `aria-modal` instead.
## 11. UI review dimensions (screenshot review, user ruling 2026-11-11, / )
> 依据：D-926 · D-927

> The user's words: after UI work is done, review it from screenshots first — "button layout and whether each button means something; fonts, icons, overall interaction and static elements".
> This section expands that into **six checkable dimensions**; only judgements decidable from a screenshot are listed — anything else belongs to E2E/unit tests.

**Preconditions**: shoot from a committed tree (never a dirty one) · fixed viewports (1600×1000 primary, plus one pass each at 1920×1080 and 390×844) · real data (the mock must round-trip
    reads/writes first).

| Dim | What to look at | Source | Checkable criterion | Typical failure |
| --- | --- | --- | --- | --- |
| **A Feedback** | Does every clickable element produce an observable result; are loading/disabled/error states present | Nielsen H1/H3/H9; WCAG 4.1.3 | state changes within a frame (spinner/label/navigation); disabled looks disabled and is really inert; error copy says what to do | click does nothing; enabled but broken; "an error occurred" |
| **B Consistency** | Same semantics → same icon/control/format | Nielsen H4; design tokens (Carbon/Material) | same action, same icon and size; spacing/radius/border come from tokens; one date/number/unit format | two icons for one action; 8px here, 10px there |
| **C Hierarchy & typography** | Type scale, line height, long values, CJK+Latin | Refactoring UI (size+weight+colour); 8pt grid | three visually distinct steps (e.g. 24/16/14); body line-height ≥1.5; digits/code monospaced; long values truncate or wrap | four heading levels at one size; a long id breaks the card; baselines jump |
| **D Accessibility** | Contrast, focus, keyboard, target size, accessible name | WCAG 2.2 AA: 1.4.3 (4.5:1) / 1.4.11 (3:1) / 2.4.7 / 2.5.8 (≥24×24) / 4.1.2 | sane tab order with visible focus ring; icon buttons carry aria-label; status never colour-only | pale grey small text; unlabeled icon button; invisible focus |
| **E Content & truth** | Copy, counts, empty states, i18n | Nielsen H2/H10 | counts/badges match visible data; empty states offer an exit; no hardcoded strings; sample values have real shapes | "8 settings in this domain" with zero fields; empty state with no action |
| **F Layout & adaptivity** | Overflow, scrolling, collapsed states, breakpoints | Apple HIG (44pt) / Material (48dp) targets | **page-level** horizontal overflow at 1280/1600/1920: `documentElement.scrollWidth ≤ innerWidth` at all three (criterion + exemptions: see "F criterion, made checkable" at the end of this section); scrollbars do not cover content; collapsed panel keeps a readable entry; mobile targets ≥44px | overflow at 320px; no way back after collapsing; stacked mobile buttons; **treating a long line inside `PRE.shiki` as "overflow"** |

### F criterion, made checkable (2026-11-17, measurements + probe)
> 依据：task-90 · task-100

**The criterion is page-level only — not "no element may ever cross the viewport edge."** The original wording "no horizontal overflow" never said which of the two it meant; this fills that gap.

```js
// Criterion (1): does a page-level horizontal scrollbar exist?
document.documentElement.scrollWidth <= window.innerWidth
// and scrollWidth <= document.documentElement.clientWidth
// (a classic vertical scrollbar eats clientWidth; judging innerWidth alone goes falsely green in the
//  "content 1275 < winW 1280 but usable width 1270" band)
```

**Criterion (2), parallel to (1), either failing ⇒ red: the count of out-of-viewport elements with no clipping ancestor must be 0.**
Criterion (1) alone misses the `position: fixed` family: it does not grow `documentElement.scrollWidth`, yet the viewport still cuts it.

**The two axes are not the same thing** (this task, 1280×800 mock session page): <!-- task-90 -->

| Axis | Reading | Verdict |
| --- | --- | --- |
| page-level `documentElement.scrollWidth` | 1270 ≤ `innerWidth` 1280 | **no horizontal overflow, criterion met** |
| single element `getBoundingClientRect().right` | max 3059 (inside `PRE.shiki`: `code`/`span.line`) | element is past the viewport edge, but a **clipping ancestor absorbs it** — it never becomes page overflow |

All three viewports have this shape: page-level overflow **false everywhere**, while out-of-viewport elements number 53–77. **The same reading can be read either as "no defect" or as "77
    overflows"; the only difference is the criterion.**

**Exemption channels (recorded as "already clipped", not as overflow)**:

| Channel | Criterion | Note |
| --- | --- | --- |
| inside `PRE.shiki` (`code` / `span.line`) | an ancestor with `overflow-x: auto` exists and that ancestor has `scrollWidth > clientWidth` | code-block horizontal scrolling is standard interaction (same shape as GitHub / IDEs); `white-space: pre` is a code-semantics requirement — **never** switch it to `pre-wrap` just to silence "overflow" (line numbers and wrapping would misalign = broken semantics) |
| children of any `overflow-x: auto / hidden / scroll` container | same | tables, long paths and timelines all follow the same shape |

**Probe (the criterion's executor, not an optional extra)**: `check-ui-overflow` (historical probe; removed in the `xhkit`/`mise` migration, no current executor)

```bash
# historical probe: one command that proved the criterion reads both ways; starts no server
check-ui-overflow --fixtures
```

It must report three things — **reporting only the element count turns designed behaviour into a defect**:

1. `docW` / `winW` (raw reading for criterion (1))
2. the **nearest clipping ancestor** of every out-of-viewport element (tag + computed `overflow-x` + whether that ancestor can actually scroll)
3. **the count of elements with no clipping ancestor** (**only this number is a defect candidate**)

Four fixtures, two counter-paired sets, proving the exemption really applies rather than waving everything through:

| Fixture | Expected | What it proves | Measured (1280×800) |
| --- | --- | --- | --- |
| `fixture-a-unclipped` (`w-[2000px]` block + no overflow container) | **RED** | the probe **does go red** | docW 2000 > winW 1280; unclipped 1; exit 1 |
| `fixture-b-clipped` (same block inside `overflow-x:auto`) | **GREEN** | the exemption **really applies** | docW 1280; still 1 out-of-viewport element, absorbed by `DIV[auto]` ⇒ unclipped 0; exit 0 |
| `fixture-c-shiki-like` (`PRE.shiki` + a 314-char line) | **GREEN** | designed behaviour is not misjudged | docW 1280; both out-of-viewport elements sit under `PRE.shiki[auto]` ⇒ unclipped 0 |
| `fixture-d-shiki-plus-unclipped` (shiki **present** + a separate 2000px unclipped block) | **RED** | the exemption **is not a blanket pass** | docW 2000; unclipped 1 ⇒ "there is a PRE on the page, so let it go" is caught by this fixture |

**The probe is mutation-checked too**: delete `overflow-x: auto` from `fixture-b`'s container (a single-line `edit`), and the same fixture flips from GREEN to **RED** (exit 1); after
    restoring, sha256 is byte-for-byte identical — i.e. "green" is not vacuously true. That is exactly what this ruling asks for: **only criteria with a machine judge earn a place in the
    doc; a criterion without a probe becomes "the doc says no overflow, nobody actually measures" a year later.** <!-- D-1767 -->

### 11.1 Live evidence must pass review in the same batch (register §4 item 5）
> 依据：task-24

**Constituting boundary**: "live evidence" means any artifact used as proof that something is verified — E2E screenshots, real-run screenshots, probe reading reports, delivered images.
    "Passed review" means that **in the same batch** the screenshots got at least **four of the six dimensions** (A–F) of this section, each with a dimension name, the criterion sentence,
    the reading or screenshot path, and a severity (P0/P1/P2/OK). **Does not count as evidence**: a screenshot directory with no conclusions, a `probe-readings.json` with no verdict, green
    UI unit tests (a unit test is not a real browser), reusing a previous batch review verdict, or one sentence saying it looks fixed.

**Measurement (runnable)**: every piece of live evidence drops a `README.md` in its own evidence directory whose review conclusions are **row-level records** — each row carries a dimension
    (one or more of A–F), the observed phenomenon with its criterion, the reading (screenshot or probe path) and a severity token (P0/P1/P2/OK), with **at least 4 rows**. Re-run:

```bash
# review rows (expect >= 4); each row must carry a severity token
grep -cE "^\|.*\| (P0|P1|P2|OK) \|" internal/A03-xihe/evidence/<batch>/README.md
```

**Counter-example anchor (the criterion must be able to go red, otherwise it is decoration)**: shipping only a `shots/` directory whose `README.md` has no severity-carrying review rows ⇒
    **red (evidence incomplete)**; review rows whose screenshot paths belong to another batch ⇒ red. A correct sample: `internal/A03-xihe/evidence/2026-11-19-ui-live-review/README.md` —
    every row of the §1 defect table carries severity + dimension + page + phenomenon + reading (8 rows match the expression above), §2 gives per-defect readings, `probe.mjs` recomputes,
    screenshots live in `shots/`. The counter-lesson: the batches before this task shipped screenshots that **never went through review**, and the four defects (two-row top bar, one row per
    hint, cc unfindable, a second box around the field) were all reported by the user looking at a screenshot — that is why this item exists. <!-- task-38 -->

**Severity**: **P0 blocker** (inert control / contradictory data / unreachable path) · **P1 obvious** (hierarchy, consistency, WCAG AA violation) · **P2 polish** (spacing, weight, minor
    differences). P0/P1 become tasks; P2 accumulates.

**Experience loop (the reason this section exists)**: route findings two ways —
```
1. the criterion was unclear => write it back here (criterion + counter-example) so the next batch cannot repeat it;
2. the implementation deviated => file a task; writing it in a doc is not a fix.
Keep only new criteria and counter-examples in the doc; screenshots stay as evidence under .tmp/<batch>/ and are reported by path.
```

**Sources (checked 2026-11-11)**: Nielsen Norman Group "10 Usability Heuristics" (headings verified by fetch) · W3C WCAG 2.2 Quick Reference · Apple Human Interface Guidelines · Material 3
    · IBM Carbon · Refactoring UI. See the standards table above (zh source list: `DEV-012-ui-ux-references`, zh-only).

## 12. Motion criteria (user ruling 2026-11-18, built the same way as §10)

> **This section exists on both sides; zh-Hans is the source and this is the derived English copy.** Unlike §10, the two sides now agree on the number (`## 12`) — do not renumber when editing.
>
> **Why this section exists**: the user asked "is the UI all static, and should something like 'running' have motion?" The measured answer is "**not static** (88 animation application
    sites), but **no criterion governs them**" — this file previously matched `动效|动画|transition` only once (§6, navigation panel collapse), while colour already had the full L0–L4 budget
    ⇒ **88 sites written by whoever needed them**. This section follows the structure of §10: purpose first, then the budget ladder and the state matrix, then the machine criterion and
    known limitations.
>
> Per-site audit (**A keep 77 / B change 4 / C delete 1 / D inconsistent 6 = 88**) lives in `internal/A03-xihe/evidence/2026-11-18-motion-audit/README.md` (**cross-repo path**: ONE
    workspace private layer, not linked from this repo); re-run with `node internal/A03-xihe/evidence/2026-11-18-motion-audit/motion-inventory.mjs` (exit code 0 means the four classes sum
    to the measured total).

### 12.1 Motion may express exactly two things (purpose)

| Purpose | Examples | Criterion (after the motion stops) |
| --- | --- | --- |
| **State change** | loading, submitting, in progress, open/closed, uploading | the user **misses "still going"** |
| **Attention guidance** | new content entering, scroll-edge fade, focus moving | the user **misses "appeared / moved"** |

**Decorative motion is forbidden outright** — glow, decorative breathing borders, endlessly rotating icons, cards rising on hover. Decision question: **when this motion stops, what does the
    user miss? No answer ⇒ delete it** (same form as §10's "only mistakes deserve colour").

### 12.2 Motion budget ladder (M0–M3, read alongside §10's L0–L4)

| Level | Purpose | Allowed treatment | Per-screen budget |
| --- | --- | --- | --- |
| **M0 Static** | elements with no state change | **no motion**; hover/focus use §10's channels only (light wash / 2px focus ring) | unlimited |
| **M1 State** | loading, submitting, in progress | the only allowed **looping** motion: spinner / skeleton / row-level breathing (one carrier per screen per meaning) | unlimited, but **≤ 3 concurrent looping motions per screen** |
| **M2 Guidance** | content entering, drawer/menu open-close, scroll edge | **one-shot** transition (≤250ms) or a scroll-driven mask | ≤ 1 |
| **M3 Emphasis** | irreversible confirmation, a transfer the user must see | one-shot emphasis, **at most 2 cycles then still** | ≤ 1 |

Decision question: **when this motion disappears, what does the user miss?** "Still going" ⇒ M1; "appeared / moved" ⇒ M2; "this will destroy something" ⇒ M3; **no answer ⇒ M0 (do not add it)**.

### 12.3 State matrix (each state may use only its channel; motion must never be the only carrier)

| State | Allowed motion | Forbidden |
| --- | --- | --- |
| First load | shape **unknown** ⇒ skeleton pulse; shape **known** ⇒ spinner + label | shaking the whole block, cycling text colours |
| Submitting | 14–16px spinner inside the button + button disabled; the label may switch ("Save" → "Saving") | button size/position change, label disappearing, whole-button opacity breathing |
| In progress (>1s) | **low-frequency row-level breathing**, carried only by a **non-text, non-icon** surface (border / background) + **keep the spinner** | enlarging the icon instead of adding weight, opacity breathing over text, fast whole-row flicker |
| Completed / failed | **0ms switch**: text + icon + colour land at once | adding a transition, fading residue, a completion highlight pulse |
| hover / focus | §10 only (wash / focus ring), **no motion** | hover-triggered scaling, translation, glow |
| Empty / error | no motion | endless pulse as decoration (**an empty-state pulse reads as "still loading"**) |
| Completed history | no motion | scroll-driven entrances **replaying** when scrolling back |

**Two hard rules**:

1. **State tiers must be carried by text + icon + colour; motion is only an amplifier**. Motion-only ⇒ users with colour-vision deficiency or motion sensitivity cannot read the state (WCAG
    1.4.1 / 2.3.3).
2. **Under `prefers-reduced-motion` the state must still be readable** — when motion is switched off, the state face must not degrade into "indistinguishable from the neighbouring state" (§12.7).

### 12.4 Only these 5 duration/easing tiers (arbitrary values forbidden)

| Tier | Value | Easing | Used for | Where today's values come from (measured 2026-11-18) |
| --- | --- | --- | --- | --- |
| **T0 instant** | 80–120ms | `ease` / `ease-out` | overlay, menu, tooltip in/out | of the 15 vendor `animate-in/out` sites, **12 set `duration-100` explicitly** (overriding the 150ms default); `SheetContent` and `DialogScrollContent` use `duration-200` (that is T1 — a drawer is a structural change); `TooltipContent` keeps the 150ms default (**unclassified, existing deviation**, see audit report §7) |
| **T1 structural** | 180–250ms | `ease-out` | drawer, accordion, panel open-close | `animate-accordion-down/up` = **0.2s** (`--animate-accordion-*` in `tw-animate-css`); `BaseModal` 0.2s |
| **T2 emphasis** | 300–400ms | `ease-out` | one-shot notices (**must be registered in this table when added**) | **0 sites** today |
| **R1 loop · spinner** | 1s | `linear` | loading / submitting (`animate-spin`) | Tailwind default 1s |
| **R2 loop · breathing** | 1.6–2.4s | `ease-in-out` | row-level breathing while in progress (§12.3) | **no implementation yet**; new ones must land here — `animate-pulse` (2s / opacity 0.5) **does not qualify**, see §12.5 |

**Forbidden in new code (existing instances are registered in the audit report §7)**:

- **Arbitrary values** `duration-[…]` / `ease-[…]` / `animate-[…]`: measured `duration-[` **0**, `animate-[` **0**, `ease-[` **2** (one vendor line, `MessageScrollerButton.vue:61`) ⇒ **the
  product surface must stay at 0**.
- **`transition: all` / `transition-all`**: named properties only (`transition-colors` / `transition-[opacity,transform]`). Measured 9 instances (mostly vendor) + 1 in CSS
  (`BaseModal.vue:186-190`), registered as existing.
- **Durations and easings do not live inside components**: changing a tier means editing this table first, then the code.

**Machine criterion (runnable; the 2026-11-18 readings are the baseline; the counting unit was corrected on 2026-11-19, the rule itself was not relaxed)**:

```bash
cd A03-xihe/packages/ui/src
grep -ro 'duration-\[[^]]*\]' --include=*.vue --include=*.css . | wc -l   # baseline 0
grep -ro 'animate-\[[^]]*\]'  --include=*.vue --include=*.css . | wc -l   # baseline 0
grep -ro 'ease-\[[^]]*\]'     --include=*.vue --include=*.css . | wc -l   # baseline 2 (two occurrences on one vendor line, registered individually)
```

Unit: **occurrences, not lines** — `grep -o` puts every match on its own line, so `wc -l` counts occurrences.
The previous `grep -rn … | wc -l` counted **lines**, which reads two arbitrary values on one line as 1 and
contradicted "2 instances" in the prose above and in audit report §7 (corrected by this task after measuring). <!-- task-25 -->
Executor: `check-motion-arbitrary-values` (historical probe; removed in the `xhkit`/`mise` migration, no current executor; ONE repo, read-only, ~0.2 s) —
exits 1 on any hit and names `file:line`; its face additionally covers `.ts` and ignores comments; an exemption
must be **registered per token** and its family must be listed in the `VENDOR.md` family table (E1–E3, see the
script header). Blanket directory exemptions are not supported by design.

### 12.5 One channel, one meaning

§10's state matrix already assigns **left 2px indicator + light wash** to `selected` ⇒ **a left 2px bar must not also mean "running / loading / unread"**: the sidebar's selected row and the
    chat stream's running row appear on screen together, and the user can only read them as "both are selected".

Likewise **`opacity` breathing may only target non-text, non-icon surfaces** (`border` / `background`). Putting `animate-pulse` on a whole row or button that contains text compresses the
    text/icon to 50% opacity at the trough ⇒ **periodically harder to read** (the opposite of the intent), and 0.5 amplitude at a 2s period is already in the WCAG 2.3.1 "flash" concern zone.

### 12.6 Where motion is forbidden (hard list)

| # | Location | Why forbidden |
| --- | --- | --- |
| 1 | **Message bubble enter/exit** | High-frequency stream + virtual scrolling: the animation competes with scroll anchoring in the same frame, and a node inserted during scrolling is re-laid-out, swallowing the animation (visible as "a blink"); scrolling already communicates "position changed" |
| 2 | **The state text itself** ("running" → "completed") | Must switch in **0ms**. A transition makes users **think the transition has not finished** (worse when the state does not update at all, see §12.8); text is information, not decoration |
| 3 | **Anything that already has a hover wash** | §10 puts hover at L2 (wash only). Adding motion = a repaint on every pointer move, and it lifts L2 to L3 ⇒ both the budget and the channel are broken |
| 4 | **List row entrance / reordering** | Under virtual scrolling, "new row fades in" is indistinguishable from "row reused" — users see rows they already read fade in again |
| 5 | **Streaming output / logs / terminal append** | Animating every appended frame = a flicker source; the arrival rate itself is the motion |
| 6 | **Completed states and history** | A highlight/pulse after "done" suggests more is coming; scroll-driven animation replays when scrolling back through history |

> The three candidates on the task card (bubble enter/exit, state text, existing hover wash) are **all kept**; items 4–6 are the same criterion applied to virtual scrolling and streaming
    (the high-frequency surfaces such as `MessageItem` / `MessageScrollerViewport`).

### 12.7 prefers-reduced-motion is a hard requirement

**Requirement**: any new motion **must fall inside the existing media queries**; do not introduce a second switch.

| Existing implementation | Coverage |
| --- | --- |
| `styles/main.css:253` | `*, *::before, *::after` `animation-duration` / `transition-duration` forced to `0.01ms !important` (covers everything) |
| `styles/shadcn-vue-tailwind.css:569` | `.shimmer` explicitly `animation: none` + `-webkit-text-fill-color: currentColor` (text gradient falls back to solid) |

**Required checks on any motion PR**:

- [ ] Under `prefers-reduced-motion: reduce` **the state is still readable** (loading has a label, in-progress has a static marker, completed is distinguishable from in-progress)
- [ ] `animation` is not declared inline or in an `!important` rule later than `main.css` (that would bypass the global override)
- [ ] Looping motion is **still, not phase-jittering**, under reduce (see "known gap" below)

**Known gap (measured 2026-11-18, `[source]` fact)**: the global override only sets `animation-duration`; it **lacks `animation-iteration-count: 1`** (mainstream resets pair the two).
    Consequence: `infinite` animations keep looping with the period squashed to 0.01ms ⇒ the browser samples a near-random phase each frame, so the intended "still" may show up as
    **jitter**. Two fixes: add `animation-iteration-count: 1 !important`, or add `motion-reduce:animate-none` to the `animate-spin` family (63 sites ⇒ use a global rule). **The visual
    consequence still needs a browser measurement** (this section only records source readings).

### 12.8 Motion must not mask a bug (hard constraint; F1 / F2 evidence)

**Confirmed fact**: `F1` / `F2` are **states that simply never update** — `e2e-1` measured the running anchor unchanged for 25s (a state-fact defect, not a motion defect).

⇒ **Animating a state that never updates is using motion to hide the defect**: the spinner/breathing reads as "the system is progressing" while the UI has in fact stopped, and during triage
    such motion makes people misjudge "the link is alive".

**Fixed order, not negotiable**:

1. fix the **state fact** (state really goes running → completed / failed);
2. then discuss **motion expression** (whether it should breathe, at what weight).

**PR criterion**: a motion PR **must not** double as a workaround for "state does not update" — if review finds the motion exists to make the UI look alive, reject it and file a state defect instead.

### 12.9 Who executes the criterion, and known limitations

- **Executor**: `internal/A03-xihe/evidence/2026-11-18-motion-audit/motion-inventory.mjs` (enumerate → named rules → assert "four classes sum to the measured total"; **the exit code is the
  criterion**). **Changing this section's criteria means changing that script in the same batch**, otherwise this section becomes another unverified document (same as this ruling). <!--
  D-1767 -->
- **Known limitations (state them, or the next reader treats them as bugs)**:
  1. The counting unit is the **application site**, not "the number of visually distinct animations": element reuse in virtual scrolling makes one code site produce many visible animations.
  2. `transition` / `<Transition>` are only registered in the audit report's supporting layer, not classified site by site (larger surface, half of it vendor).
  3. Vendor (`src/components/ui/**`) is **judged but never edited**: its header requires byte-alignment with upstream ⇒ inconsistencies are resolved on the in-house side, or by a batch that
  edits vendor and records it.


## 13. Top-bar chrome and input-field visual weight (user ruling 2026-11-19）
> 依据：task-38

> Source: the user pointed at four defects on a real screenshot — the top bar is two rows, hint sentences each
> occupy a row, CC is impossible to find, and a second rectangle appears with the caret while typing.
> None of these were covered by any criterion (grepping `DEV-010`/`DEV-011` for "top bar / one row / two rows / nav"
> returned nothing), which is why self-reviews never caught them. This section turns them into criteria **with a
> measurement method** (this ruling: a criterion without a measurement method is not a criterion). <!-- D-1871 -->

### 13.1 The top bar is one row

**Constituting boundary (draw the boundary first — this matters more than any number; user ruling 2026-11-19)**:

- **The top bar = the single `workspace-secondary-nav` band**, carrying "page navigation + panel toggles".
- **`workspace-container-tabs` belongs to the container tab row** (the main container's own chrome) **and is explicitly NOT part of the top bar** (user: "the
  container tabs are still the container's, not a top-bar component"). The reason "one row" was said many times and
  never landed is exactly this undefined boundary: whoever read "one row" could not decide whether the container tabs
  had to move, so everyone stayed put.
- **`workspace-toolbar` is not part of the top bar**: it is the workbench (inside the main container) tool band, and on desktop it
  **must not form a band**.

**Criterion**: on desktop (≥ `md`) there is exactly **one** top bar — `workspace-secondary-nav` — and the six panel
toggles (files / code / changes / monitor / members / delegation) fall inside that band's x range.

**Measurement** (real browser at 1920×1080, `getBoundingClientRect()`; "it looks like one row" does not count):

| Element | Requirement |
| --- | --- |
| `[data-testid="workspace-secondary-nav"]` | `height == 32` (`h-8`); aligned to the page top |
| `[data-testid="workspace-secondary-nav-actions"]` | present, `width > 0`, and its x range **inside the nav band's x range** |
| `[data-testid="workspace-toolbar"]` | desktop: `height == 0` **or absent**; mobile still renders it (the only narrow-screen page entry — see the C3 guard comment in `WorkspaceToolbar.vue`, do not delete) |
| top-band count | in the region y < 40 there is exactly **one** band carrying navigation plus the panel toggles |

**Implementation constraint**: the toggle cluster moves via the Vue core `<Teleport to="#workspace-nav-actions">`;
**props / emits / testids stay identical**. Do not lift the workbench's 6 props and 6 emits into the shell to merge the
row — that turns a visual card into a structural refactor.

**Counter-example anchor (the criterion must be able to go red, otherwise it is decoration)**: put the panel toggles
back into the `workspace-toolbar` content band ⇒ both "nav-actions exists inside the nav band's x range" and
"toolbar forms no band on desktop" **must go red**.

Real reading: the §F-1 table in `internal/A03-xihe/evidence/2026-11-19-ui-live-review/README.md` — at 1366×768 the session page measured `workspace-secondary-nav` y0–32 (h=32) +
    `workspace-toolbar` y32–72 (**h=40**) + container tabs 32 = **3 bands / 104px**, while the other 5 pages show a single 32px band; re-run
    `node internal/A03-xihe/evidence/2026-11-19-ui-live-review/probe.mjs`, raw readings in `probe-readings.json` beside it.

**The static guard does not exist (stated as fact)**: the `packages/ui/src/features/workspace/__tests__/TopBarSingleRow.spec.ts` cited here previously is **not in the repo** — on 2026-11-19
    this task checked with `find A03-xihe/packages/ui/src -name "*TopBar*"` and a repo-wide grep, 0 hits; the mount point now lives in `WorkspaceWorkbench.vue:1228`
    (`id="workspace-nav-actions"`, inside the container-tab row's `#actions` slot at `:1209`), which this task (this ruling rev7) moved out of `WorkspaceSecondaryNav.vue:68` and
    `WorkspaceToolbar.vue:314` — both files now only carry the migration note (`WorkspaceSecondaryNav.vue:63-64`, `WorkspaceToolbar.vue:52`). ⇒ going red currently depends on a real-browser
    reading alone; do not cite a spec that does not exist. <!-- task-24 task-118 D-1907 -->

### 13.2 Three weight tiers for input fields

**Constituting boundary**: an "input field" here means a field surface the user can type into **on one screen** — the primary input container (the box around the composer textarea), the
    auxiliary field rows (Send (TO) / Cc (CC) / Send as), and inline affordances (chips, the `+ Cc` pill). **Not covered**: message bodies and sent history (read-only), dock-panel and
    settings-page forms (not on the composer screen; each is judged within its own screen), controls inside tooltip overlays (the overlay carries its own layering). "Three tiers" is judged
    as **relative weight on one screen**, not per-component styling: exactly **one** tier-1 box (the primary input), and no auxiliary row may be promoted to tier 1.

**Criterion**: input fields on one screen **must not all be fully boxed** — if everything is important, nothing is.

| Tier | Form | Applies to | Anchor |
| --- | --- | --- | --- |
| **1 · boxed** | full `border` + radius | the primary input (where the user actually types: the composer textarea container) | `InputArea.vue` composer container |
| **2 · light bottom rule** | `border-b` (muted), **no** side/top border, **no** rounded frame | auxiliary fields: Send (TO) / Cc (CC) / Send as | `RecipientField.vue` row container |
| **3 · shadow only** | no `border`; `shadow-*` establishes the clickable surface | inline affordances: chips, the `+ Cc` pill | `RecipientField` chip, `cc-expand` |

**Why the vendor default does not satisfy this** (the answer AGENTS demands before deviating): the base class of
`components/ui/input/Input.vue` is `rounded-lg border … h-8` ⇒ **the vendor field is already tier 1**. The composer's
auxiliary fields are an inline "label + chips + input" row; putting a vendor Input there inserts a 32px solid frame into
every row, **equal in weight to the primary input** — exactly what this section forbids. Tier 2 is therefore a **new**
form in this design system, implemented **locally on those composer fields only**. Adding a `secondary` variant to the
global `Input.vue` is **forbidden**: it becomes an unowned global switch.

**Basis**: information hierarchy — auxiliary fields must not weigh the same as the primary input. **Not** "it looks lighter".

**Measurement**: real-browser `getComputedStyle` at three places — primary container `borderTopWidth == 1px` and
`borderTopLeftRadius > 0`; TO/CC/Send-as row container `borderTopWidth == 0` and `borderBottomWidth >= 1px`;
chip `borderTopWidth == 0` and `boxShadow != "none"`.

**Counter-example anchor (the criterion must be able to go red, otherwise it is decoration)**: replace the TO / CC / Send-as rows with the vendor `components/ui/input/Input.vue` (base class
    `rounded-lg border … h-8`) ⇒ the reading "the TO/CC row container has `borderTopWidth == 0`" turns into `1px` and the inline affordances stop being the only tier-3 form ⇒ **must go
    red**. Real reading: §F-2 of `internal/A03-xihe/evidence/2026-11-19-ui-live-review/README.md` — before the fix the composer was **222px** tall with **88px** of four hint rows above the
    field; promoting an auxiliary row to a full box grows that footprint, so the two criteria are read as a pair.

### 13.3 Exactly one focus indicator

**Constituting boundary**: a focus indicator is **the visible ring after a keyboard Tab settles** on the element, and it has exactly two possible sources — the global
    `*:focus-visible { outline }` in `@layer base` (`main.css:247`) and the component own `focus-visible:ring-*` (including ring layers laid down by `shadow-*` utilities). **Not a focus
    indicator**: hover state, projection layers such as `shadow-sm`, fully transparent placeholder layers (alpha 0), and mouse `:focus` (`matches(":focus-visible")` is false, so that is not
    the keyboard state). "One set" means valid ring layers plus valid `outline` layers sum to **≤ 1**; inner vs outer is decided by **box ownership**: the outer element is the box that
    wraps the focusable child and draws the indicator, and the inner element must not draw its own.

**Criterion**: any focusable element may show **one** focus visual at a time. In nested forms (outer container +
inner `input`/`textarea`/contenteditable) the indicator is drawn **by the outer element**; the inner element must not
draw its own `box-shadow` ring and must not keep a UA / global `outline`.

**Root cause (measured — do not chase the wrong thing again)**: the composer's "rectangle that appears with the caret"
is **not** a UA outline: the inner `outline-style` already computes to `none`. The inner textarea draws
`box-shadow … oklab(0.205 0 0 / 0.5) 0 0 0 3px` while the outer container has a `1px oklch(0.922 0 0)` rule ⇒
**two frames, with different colour and width**. `--ring` / `--sidebar-ring` = `var(--primary)` is a **deliberate**
deviation from the official shadcn value (`m2-impl.md:26/48`); reverting those two lines to `oklch(0.708 0 0)` "for a
cleaner diff" is **a functional regression, not a cleanup**.

**Measurement** (keyboard path per the focus-evidence discipline; scripted `focus()` does not count): after Tab reaches
the target, **settle before reading**, then read `getComputedStyle`:

> **Settling is a hard precondition** (pitfall measured 2026-11-19): when the focus ring carries `transition-shadow`, reading
> `getComputedStyle` **immediately** after pressing Tab returns the **animation start value** — the ring layer still has alpha 0
> (same element, measured: `oklab(0 0 0 / 0) 0px 0px 0px 0px` immediately vs `oklab(0.205 0 0 / 0.5) 0px 0px 0px 2px` after 400 ms).
> The consequence is a **systematic false negative**: a ring that exists is read as absent, so a missing focus indicator goes undetected.
> ⇒ **Criterion**: any `doubles` reading (including `doubles = 0`) must also state the **per-stop settle duration**, otherwise that 0
> does not count; settle floor **220 ms** (longer than the vendor default 150 ms transition). This repo's measurement uses 220 ms.

> **Fifth required item: "which layer are you reading" (the cascade fills back in, this ruling②)** — any focus-visual change <!-- D-1880 -->
> **must measure the settled final `outline` / `box-shadow`**, never just the declaration you deleted. Two measured counter-examples:
>
> 1. **Deleting a utility lets `@layer base` take over**: removing only the vendor `TabsTrigger` declaration
>    `focus-visible:outline-1 outline-ring` made the global `*:focus-visible { outline: 2px solid var(--ring) }` fill back in,
>    so `workspace-container-tab-main-*` was still a true double indicator (`outline solid/2px` + 3px ring); only adding
>    `focus-visible:outline-none` brought it to zero.
> 2. **One and the same Δ stacks two layers**: the composer column vs the message column differed by 131 px — layer one was
>    `mx-auto max-w-4xl` centring ((1158−896)/2 = 131); after removing the centring **16 px remained** — layer two was the
>    composer frame `px-4` (the message scroller has `padding-left: 0`). Fixing one layer and calling it done turns that
>    16 px residue into noise.
>
> ⇒ **Criterion**: a reading must state **which element box it measures** (including `padding` and positioning context),
> and one quantity must come with **at least a two-layer comparison** (own layer plus parent or child), otherwise
> "fixed" cannot be told apart from "the cascade filled it back in".
>
> **Decide the drawing layer first and read both properties (this task, measured pitfall)**: a focus ring may be drawn by the global `@layer base` rule `*:focus-visible { outline }`
    (`main.css:247`) or by the component's own `focus-visible:ring-*` utility. A reading must give `outline` / `outlineStyle` **and** `boxShadow` / `--tw-ring-shadow` together, and state
    which rule draws it on that surface. <!-- task-75 -->
> Measured counter-example: the collapsed-region "technical details" trigger has **no** ring utility ⇒ `boxShadow` is always `none` and `--tw-ring-shadow` always `0 0 #0000`, while the ring
    really exists (`outline: 2px solid`). **Reading only `box-shadow` turns "ring present" into "ring absent"** — it already happened once: two delivered frames shipped with a
    `boxShadow=none` reading line.
> **The genuinely invisible sample is the double `none`**: `styles/dockview-theme.css:32` records `outline-style:none` **and** `box-shadow:none` inside dockview regions — that is what an
    invisible focus indicator looks like.

1. **inner**: `outlineStyle == "none"` **and** `boxShadow == "none"`;
2. **outer**: a ring in `boxShadow` **or** `outlineStyle != "none"` — never both;
3. **repo sweep**: walk every tab stop and **split `boxShadow` into layers** before judging —
   a **ring layer** ⇔ `inset == false && offsetX == 0 && offsetY == 0 && blur == 0 && spread > 0` **and its colour alpha > 0**;
   a **projection layer** ⇔ `blur > 0` or `offset ≠ 0`; layers with alpha 0 are **transparent placeholders**
   (vendor `shadow-*` utilities lay down 5 layers, most of them transparent) and must be discarded.
   **Double indicator ⇔ one valid ring layer exists AND `outlineStyle != "none" && parseFloat(outlineWidth) >= 1`.**
   The literal `boxShadow != "none"` is **not usable as the test** (independent re-run 2026-11-19:
   **2 false positives / 4 false negatives**) — it flagged `dock-tab-files` (5 fully transparent layers, in fact one outline)
   and `message-search-toggle` (a `shadow-sm` projection, not a focus language at all) while missing four real ones.
   **Inventory under the corrected test**: 4 `global-rail-menu-*` buttons (workbench / org-members / resources / settings —
   `outline 2px solid` plus a solid `ring 2px`) and the tab's `outline-1` + `ring-3` pair (vendor
   `components/ui/tabs/TabsTrigger.vue:20`). Both are fixed in this batch: the rail gains `focus-visible:outline-none`,
   the vendor trigger drops `focus-visible:outline-1 focus-visible:outline-ring` (keeping `border-ring + ring-3`,
   this repo's common focus language); the re-run after the fix measures 0.

**Counter-example anchor (the criterion must be able to go red, otherwise it is decoration)**: put back the inner textarea self-drawn `box-shadow … 0 0 0 3px` ring (the pre-fix 2026-11-19
    state) ⇒ a `1px` outer rule plus a `3px` inner ring = a double indicator, so item 1 (inner `boxShadow == "none"`) **must go red**. Real readings already exist: §F-4 of
    `internal/A03-xihe/evidence/2026-11-19-ui-live-review/README.md` — **4 focus languages and 4 double indicators on one screen** (`chat-input` inner ring 3px `oklab(0.205 0 0 / 0.5)`;
    `InputArea.vue:2176` uses `focus-visible:ring-3`, `RecipientField.vue:225` uses `focus-visible:ring-1`, plus two more on the rails and tabs). A second counter-example is **the criterion
    written wrong**: judging with the literal `boxShadow != "none"` yields 2 false positives and 4 false negatives (measured under the item above) ⇒ red does not prove a fix either.

### 13.4 Hint copy must not occupy a whole row

**Constituting boundary**: a full-row hint is **a permanent explanation paragraph in the chrome, one per field, occupying a whole row** (the `composer-*-hint` family) — all three features
    must hold at once: permanent, one per field, full width. **Not covered**: one-shot `role="status"` notices (dismissible, not permanent chrome), the explanation rendered when a control
    is missing (`composer-workspace-less-hint`, this task F-A: an independent session must say why two controls are absent), empty-state and error copy (§11 dimension A), and the tooltip
    overlay itself. **One change touches four surfaces**: moving a hint into a tooltip changes its copy source, keyboard path, motion tier and AT readability at the same time, so all four
    must be checked together. <!-- task-547 -->

**Criterion**: a field explanation rendered as a **permanent full-width row** is retired — it moves into a tooltip
(the in-stack `components/ui/tooltip/*`, reka-ui primitives; **no hand-rolled tooltip**), with all four holding:

1. **keyboard reachable**: shown on focus, not hover only;
2. **single source of copy**: still in `src/i18n/index.ts`, never hardcoded in the component;
3. **motion tier**: §12.4 **T0, 80–120ms, `ease`|`ease-out`** — no invented durations;
4. **AT-readable**: the text stays in the DOM permanently (`sr-only`), not only while the overlay is open.

**Exceptions (registered as facts, not as loosening)**: `composer-workspace-less-hint` (this task F-A: an independent <!-- task-547 -->
session must *say* why two controls are missing) and the one-shot `role="status"` notices
(`chat-to-empty-hint`, `compose-deeplink-unsat-hint`: dismissible, not permanent chrome) **stay as rows**.

**Measurement**: Tab to `composer-*-hint-trigger` in a real browser ⇒ `[data-testid="composer-*-hint"]` has
`getBoundingClientRect().height > 0`; and the count of permanent hint paragraphs in the composer region
(`[data-testid*="hint"]` `<p>` children of `.space-y-1.5`) is **0**.

**Counter-example anchor (the criterion must be able to go red, otherwise it is decoration)**: turn any `composer-*-hint` from a tooltip back into a permanent `<p>` (its wrapper still
    `.space-y-1.5`) ⇒ the count of permanent hint paragraphs in the composer region goes from **0** to **1** ⇒ **must go red**. Real readings: §F-2 of
    `internal/A03-xihe/evidence/2026-11-19-ui-live-review/README.md` (before the fix the composer was **222px** tall with four hint rows = **88px** above the field); §F-5
    (`/resources/knowledge` is a whole page of engineering work log) is the counter-example for **scope**: bound to `.space-y-1.5 > p[data-testid*="hint"]` this criterion only covers the
    composer and cannot see a full-row paragraph 40 lines away, so "not red" does not mean "fine".

## 14. User-facing copy must not contain reviewer-shaped strings

> Source: this ruling ruling 2 (2026-11-19, this task). **This is a criterion, not a style preference.** <!-- D-1879 task-47 -->

**Criterion**: text a user can read must not contain any of these **shapes**: class names, shell commands, contract/spec file names, `file:line`, endpoint paths, permission atoms or enum
    constants, internal ticket ids, or internal jargon (`读面` / "read face", `契约` / "contract") used as body copy.

**Why shapes rather than an enumerated word list**: earlier criteria enumerated known bad field names, while the actual leakage is a **shape**. This task measured one page leaking a class
    name, a `grep` command, `openapi.yaml`, `lib/legacyRoutes.ts:34` and `/api/v1/rag/*` at once — **none of them was on any pre-enumerated list** ⇒ **enumeration never catches up with new
    shapes** (the headline conclusion of this task). <!-- task-47 task-39 -->

**Category error (the real cause)**: **verifiability belongs to the test surface and the evidence pack, not to product copy.** Copy is read by users; "how to verify this claim" is read by
    reviewers. Writing the reviewer's verification duty into user body text forces every user-facing sentence to carry its own citation ⇒ **the output necessarily degenerates into an
    engineering work log**, and **the tests actively preserve that deformation** (this task's spec asserted `toContain("怎么核")` / `toContain("CP")`; changing the copy without the
    assertions invites the next person to change it back). <!-- task-47 -->

### 14.1 Measurement (five required fields; the fifth added by , on top of / ruling 3)
> 依据：D-1880 · D-1876 · D-1879

| Required field | Value for this criterion |
| --- | --- |
| **What to measure** | number of regex hits in rendered text, **naming both the matching shape and the offending string** |
| **Where to measure** | Two axes: (1) `document.querySelector("main").innerText` — the enforce axis, unchanged legacy ledger; (2) every direct child subtree of `document.body` that does **not** contain `main` (the portal family), read per block with **its identity attached** (report-only by default; `--portals-enforce` merges it into the ledger). Root priority `main` → the face's declared `container` → `body` fallback, and **which root was actually used must land in the reading**: `/members` had no `<main>` in the early version — this task later made the page root a `main` (`src/features/org-members/pages/OrgMembersView.vue:65`, with `:54-57` recording that the old sentence expired) — so the old version silently fell back to `body` and mixed the whole navigation chrome into the 2937 characters while the report only printed a character count. **Not `textContent`** — it swallows `sr-only`, `display:none` subtrees and script text ⇒ false positives  <!-- task-81 --> |
| **Which layers to read** | (1) **rendered-text layer = the only criterion layer**; (2) component source layer (`t()` key reference integrity, owned by `lint:i18n`); (3) i18n source layer (**for locating only, never a criterion**). **Every reading must state which layer it read** |
| **When to measure** | after route `networkidle` **plus expanding every `role=tab`**; one-shot `role="status"` notices and toasts **do not count** (transient by design) |
| **What red looks like** | name the surface / shape / offending string, e.g. `条目 noDocList 命中「类名」形态：RagProxyController`. **It must be able to go red**: this task ran the mutation test — injecting `RagProxyController` back into body copy turns 2 assertions red while the other 6 stay green. This task adds the **counter-example anchor** `--anchor`: inject one leak-shaped string visible only inside a portal subtree, with both sides pinned — before the change the `main` root must report 0 hits (proving the blind spot is real), after the change the portal axis must report it (proving convergence). **A 0-hit reading after the change is not a convergence proof**  <!-- task-47 task-75 --> |

The blind spot is conditioned by **viewport and interaction together** (this task, measured): the same code mounts in different places at 1920 vs 390 (the mobile changes Sheet hangs off
    `document.body`, the desktop dock lives inside `main`), and a portal **only exists once it has been opened**. Three optional matrix fields were added: <!-- task-75 -->

| Field | Purpose | Measured reading |
| --- | --- | --- |
| `viewport` | per-face viewport (the run default stays `1920x1080`) | `#mobile-changes-sheet` only appears at 390 |
| `open` | which selectors must be clicked before this face exists | without an `open` step both the 1920 and 390 surveys report portal block count **0** — the gate never opened the door; the surface was not absent |
| `container` | the face's own content root when there is no `main` (second root tier) | `/members` resolves to `[data-testid=`org-members-page`]` instead of swallowing navigation chrome |

⇒ **Criterion**: a new portal / overlay face must ship `viewport` + `open` (or `container`) together; adding only the root axis yields fake coverage with a count of 0.

### 14.2 Regex whitelist (the only allowed expression; no string enumeration)

```text
class name                    [A-Z][A-Za-z]*(Controller|Service|Repository|Middleware)\b
command                       \bgrep\b
contract/spec file name       \b(openapi|swagger)\.ya?ml\b
source file:line              \b[\w./-]+\.(ts|vue|java|yaml|yml|mjs|js|json):\d+
endpoint path                 \/api\/v1\/
permission atom/enum constant \b[A-Z][A-Z0-9]+(_[A-Z0-9]+)+\b
internal ticket id            \b[A-Z]-\d+\b
jargon: read face             读面 | \bread-face\b | \bread face\b   (i)
jargon: contract              契约 | \bcontracts?\b                  (i)
```

**The last two must cover both languages (added by this task)**: they originally matched only the Chinese terms, so the English run came back **all zeros** — <!-- task-57 -->
that was not cleanliness, it was a **false green caused by an incomplete criterion** (`The read face returned none of these fields` was on screen and the gate could not see it).
**General shape**: when the criterion is written per-language but the reading is taken per-language, a 0 reading must first raise suspicion about the criterion, not about the product.
The other half of the same lesson: `findLeaks()` used to add only the `g` flag and drop `i`, so case-insensitive English forms leaked through anyway.
Both copies (canonical `src/lib/copyLeakPatterns.ts` and the Node gate) are aligned item-by-item by `src/lib/__tests__/copyLeakPatterns.spec.ts` — **change one side and it goes red**.

**Implementation anchors**: `LEAK_PATTERNS` (9 shapes) plus the two negative assertions in `packages/ui/src/views/resources/__tests__/KnowledgeResourceView.spec.ts`; the machine gate
    `packages/ui/scripts/check-copy-leak.mjs` (`report-only`, see this task). <!-- task-51 -->

### 14.3 The scan matrix must be persisted

Scan surface = **`route × tab/layer`**; the grid list is **committed** (`matrix.json`). **Scanning only the route default state misses content**: this task measured that `/resources/skills`
    defaults to the "moved to workspace settings" notice (66 characters of rendered body) with the real panel behind `role=tab`, which produced the wrong conclusion "1 of 9 pages leaks";
    after expanding the tabs, **4 surfaces leak**. <!-- task-47 -->

### 14.4 Counter-example anchors (both directions pinned）
> 依据：D-1876

- **Scanning the i18n source gives false positives**: 66 source hits, mostly **comments** and **migrated/unmounted** surfaces. Measured: `MANAGE_PERSONAL_SKILLS` and internal ticket id
  `P-189-3` were identified from source but **never appeared on any rendered page** ⇒ **a source-level inventory is not render-level evidence**.
- **Scanning the default state gives false negatives**: see §14.3. **The instrument not seeing it is not the same as it not existing.**

### 14.5 Exception (registered as a fact, not as a loosening)

Technical detail the **user deliberately expands** is not a violation: diagnostic surfaces follow the existing ruling in `packages/ui/AGENTS.md` ("error surface: code → copy") by putting
    `technicalDetail` inside a **collapsed-by-default** control with a label saying it is technical detail. The criterion is the **body text the user reads**; collapsed content is not body
    text, but **it must be visibly identifiable as technical detail** and must never be mixed into body copy.

**The exception covers collapsed content only ⇒ an error code that stays on screen is a violation** (Lead ruling ②, 2026-11-19, ledger §14 `fc327a318`). First-hand evidence: this task's
    trigger judged the `session` cell red on its very first real run (shape 权限原子/枚举常量, sample `CHECKPOINT_UNAVAILABLE`, clean on the confirmation run) — that was the change panel's
    **always-on-screen** code, not build/HMR noise. <!-- task-58 -->
Current wording: **the two diagnostic shapes converge into one** — `code` and `technicalDetail` go into the same collapsed-by-default control (`packages/ui/AGENTS.md` §错误面). The rejected
    alternative was a DOM-surface allowlist for the gate: it would move §14.1's **single judgement layer from rendered text to the DOM axis**, i.e. dismantle the criterion to avoid editing
    a few specs.
Consequence on the copy side: once the code is collapsed, “visible and copyable” only holds **after expanding**, so any copy that asks the user to “provide the error code” must also name
    the action (expand Technical details). `errors.unknownCode` was changed in both locales in the same batch.

### 14.6 Some cells the gate cannot reach must be labelled, not skipped silently
> 依据：task-57

The copy under "resource detail › instance layer › fields the API did not return" renders **only when the wire is missing keys**. On the real stack every instance list is empty
    (`credentials` 0 rows, `agent-principals` 0 rows, `mcp` **404**), so the gate cannot reach that cell; it is covered by the mock-lane spec (`e2e/mock/resource-detail.spec.ts`).

Such cells carry `via: "mock"` in the matrix and the gate prints **`MOCK … (not scanned by the gate, covered by <spec>)`** and skips them:

- **never skip silently** — silence would make "12 surfaces covered" a false statement;
- **never print "0 hits / 0 chars"** — that reads like "scanned and clean". The gate did not scan it, so the reading must not be 0.

This is the **dual** of §14.4 ("the instrument not seeing it is not the same as it not existing"): **an instrument reporting 0 is not the same as an instrument having looked.**

### 14.7 Copy provenance must never come from the model's self-report (; Lead approved into the ledger as F-24, 2026-11-19）
> 依据：task-59

**Criterion**: any **factual claim** put into product copy (what the UI did, what it covers, why there was no result) must be sourced from an **instrument reading** — the CP log, an API
    response, rendered text or a durable record **from the same run**. It must **never** be sourced from the model describing its own behaviour.

This is not a metaphor for this ruling, it is a **new shape** of it: before, we inferred on the model's behalf; here somebody used **the model's word as an instrument reading**. First-hand
    evidence (same-run comparison, this task): the CP recorded **`tools=0`** for that run and its durable records contained only USER + ASSISTANT, while the model's `reasoning` listed a
    tool set — "workspace file tools, git, team tasks" — **that does not exist**. Writing from the self-report yields sentences like "retrieval found nothing in your workspace files":
    **something that never happened is reported as having happened, and the user is handed a wrong next step along with it**. <!-- D-1879 task-59 -->

**Operable criterion (three steps, reproducible by a second person)**:

1. Every **action / capability** noun in the copy ("retrieval", "reads your workspace", "calls a tool") must point at one instrument record **from the same run** (a CP log line, a response
    field, a `main.innerText` fragment). No record ⇒ **do not write it**; and do not write a half-guess like "it probably covers X and Y" — report only what was observed.
2. The provenance lives in the **evidence surface** (the "where measured" / "reading" columns of the five required fields), **never inside the user-facing copy** — that is §14's category
    error; do not push provenance back into body copy just to justify yourself.
3. "The UI has no such surface" and "this surface did not fire this run" are **two different claims**: the first needs the addressing evidence from §14.8, the second needs this run's
    records. Neither may be derived from a self-report.

**Counter-example anchor (must be able to go red, on an axis a second person can recompute)**: put the sentence "retrieval currently covers only this session and your workspace files" into
    any i18n key.

- **The honest half**: that sentence contains **none of the nine shapes** (clean prose ⇒ `check:copy-leak` stays green). Anyone claiming "the regex will catch self-report copy
  automatically" is selling a false green.
- **The half that does go red**: step 1 pins this criterion on the **capability axis**, not the text axis — that run's `tools=0` contradicts the sentence outright, so a review card **judges
  it red under this rule**, recomputed with the same read-only probe (list the run's durable records and tool count). Like §14.6, this rule **states out loud that the nine shapes do not
  cover it**, so the next person does not assume the regex has their back.

### 14.8 An instrument returning nothing is not the same as nothing being there — two addressing traps
> 依据：task-59 · task-64

Both bit during the same night, with the same symptom: the instrument reports empty or 404, and the next sentence concludes "this surface does not exist".

| Trap | Measured symptom | Operable criterion |
| --- | --- | --- |
| Missing `x-workspace-id` header | The CP answers **404, never 403** — it reports neither "no permission" nor "missing header" | Any conclusion built on "could not fetch" must **first prove the request matches the page's real request, header-for-header and parameter-for-parameter**: capture the request the UI itself sends and replay it with the same headers and query. **Control group**: hit a resource known to exist with those same parameters; only when that hits is the addressing usable |
| `branchId` is a required query parameter | Omitting it ⇒ **404** (not a full list) | Before writing a probe, check the operation's `required` in `spec/protocol/http/openapi.yaml` (here: `openapi.yaml:4109`). **The first candidate explanation for a 404 is "my addressing is incomplete", not "the resource does not exist"** |

**General shape**: a 404 or an empty result is **not** evidence that a product surface is missing. To write "there is none", you must show **complete addressing** — same headers and
    parameters, plus a known-existing control that hits.

P-9 in this task was corrected exactly this way: the 404s first read as "there is no knowledge-base surface"; after adding the header and `branchId` the surfaces were all there, and the
    real finding was that **retrieval never happened that run** (`tools=0`). The two conclusions produce different copy, and the wrong one sends users looking for an entry point that does
    not exist. <!-- task-59 -->

## 15. Four main-landmark criteria (measured in , 2026-11-19, ①)
> 依据：task-81 · D-1869

> Source: this task gave the native element to the 4 surfaces that lacked a main landmark (`/members`, `/login`, `/register`, `/onboarding`); the full table and the accessibility-tree
    readings live in `internal/A03-xihe/evidence/2026-11-19-task81-main-landmark/README.md` (A03 commit `c7092cc007`). Industry basis = W3C APG · Main Landmark, four rules: one main per
    page / main is a top-level landmark / if a page has more than one, each must carry a unique label / use the HTML `main` element. All four criteria below were hit first and pinned
    afterwards; a criterion without a measurement method equals no criterion (this ruling). <!-- D-1871 task-81 -->

### 15.1 Derive the inventory from the router, not from the directory

- **Boundary**: whether a surface has a main is decided by **which component the route renders**. `App.vue` mounts a single `<router-view>` into `ModuleStage`, and `ModuleStage` is a bare
  div (no main); the main comes either from the component itself or from an ancestor layout.
- **Measurement**: take the `routes` array through the AST (the repo pins `typescript` 6.0.3 — **not a hand-written brace matcher**) and classify every surface that really renders a
  component into three buckets, self-provided / ancestor-provided / missing; **the three buckets must sum to the number of real surfaces** (this round 28 = 9 + 19 + 4). Of 44 route nodes,
  16 are redirect or wildcard nodes that render no component and take no part in the judgement. The reading **must be recomputed on a commit** (`node scan-landmark.mjs --ref c7092cc007…` ⇒
  44 nodes / 0 missing) — a working-tree count only proves that moment.
- **Counter-example anchor**: walking `src/views/**` makes two mistakes at once — it drops module pages that live under `features/**` (`/members` really is
  `src/features/org-members/pages/OrgMembersView.vue`) and it misjudges children of layouts as missing. The false claim that 25 files under views lack a main came exactly from that; **the
  real count was 4 surfaces**.

### 15.2 A comment is not code

- **Boundary**: text inside template or line comments — including a self-description such as 「this page has no main」 — is evidence of nothing. It is prose, not a landmark.
- **Measurement**: strip comments **before** matching `<main` or `role="main"`; every claimed hit must cite `file:line + source text`, and **a hit without a line reference does not count**.
- **Counter-example anchor**: the first version of the scanner read the comment in `OrgMembersView.vue` stating that the page has no `<main>` as **proof that it has one** — a self-declared
  gap turned into an existence claim (**false green**). After stripping comments, all 9 hits carry a line number and the source text. **The same trap is still in the tree**:
  `src/views/auth/LoginView.vue:73`, `RegisterView.vue:79` and `OnboardingView.vue:63` each carry a **comment** saying they deliberately do not use `SidebarInset` (it has sidebar layout
  semantics and zero references in product code) ⇒ running `grep -rl SidebarInset` without stripping comments yields 4 hits (3 comments plus the `components/ui/sidebar/index.ts` barrel),
  which reads as **it is referenced**. Any counting criterion must strip comments before it counts.

### 15.3 The token `<main` may sit alone on its own line

- **Boundary**: markup may open `<main` on one line and put the attributes on the lines below — `src/layouts/AppLayout.vue:468` is written that way.
- **Measurement**: the set of characters allowed right after `<main` must include **end of line** (whitespace, `>`, `/` **or newline** — all four count); write one positive test using a
  bare `<main` line instead of testing only single-line tags.
- **Counter-example anchor**: a per-line matcher that required `<main` to be followed by whitespace / `>` / `/` read `AppLayout.vue:468` — **the site-wide layout that really does have a
  main** — as genuinely missing (**false red**). The two directions cost differently: a false green stops people from fixing, a false red sends them to fix something that already exists.

### 15.4 No blanket wrapper: putting main in the shared shell creates two nested mains

- **Boundary**: **never** place one shared `<main>` in `ModuleStage` (the container of every route); the main of a page must be unique and top-level, and if a page genuinely shows more than
  one, each must carry a unique accessible name.
- **Measurement**: count nodes in the **platform accessibility tree**, not in source — CDP `Accessibility.getFullAXTree`, counting **only nodes whose `ignored` is not `true`** (a hidden
  main does not exist for assistive tech and must not be counted). This round 5 surfaces each reported exactly 1, and `/workbench` served as the **control surface**, whose only purpose was
  to prove the change did not introduce a second main.
- **Counter-example anchor**: candidate A (a blanket main inside `ModuleStage`) would have produced **two nested mains on the 24 surfaces that already have one**, breaking APG rule three
  and the rule that no more than one visible main may exist — that is a **machine-checkable criterion, not a taste call**. Rejected in the same batch: B `SidebarInset` (it does carry a
  main, but it is a sidebar-semantic container, these 4 surfaces have no rail, and it measures zero references in product code — **the count is zero only after comments are stripped**; the
  remaining hits are the three explanatory comments listed in §15.2 plus the vendor barrel itself), C `role="main"` (APG says use the native element, which also gives one free checkable
  constraint: `<main>` must not sit inside sectioning content), D a third-party landmark library (paying coupling and exit cost for four tags is not defensible).

## 16. Four landmark-nesting, label-uniqueness and ablation criteria (measured in / , 2026-11-19, ①)
> 依据：task-84 · task-89 · D-1869

> Source: four criteria returned by this task (the rail got its `navigation` landmark plus a skip-link) and this task (three unnamed landmarks named plus two paired specs), recorded in
    `5c780b6f0` (§27). Tables and readings live in `internal/A03-xihe/evidence/2026-11-19-task89-landmark-labels/README.md` (A03 commit `79769f95a`). All four were hit first and pinned
    afterwards; a criterion without a measurement method equals no criterion (this ruling). <!-- D-1871 task-84 task-89 -->

### 16.1 The top-level four constrains `banner` / `main` / `complementary` / `contentinfo` itself, not `nav` nesting

- **Boundary**: APG says “banner, main, complementary and contentinfo landmarks should be top level landmarks” — the object is **those four roles** and whether they sit at the top level,
  **not** a rule forbidding a `nav` inside a banner; the same page of APG also says “Landmark roles can be nested to identify parent/child relationships”. So a **breadcrumb nested inside a
  `banner`, or navigation nested inside a `complementary`, is not a defect**; the only defects are an unnamed landmark and two landmarks of one role sharing a name. **A breadcrumb must be a
  labeled `nav`** (APG: “A nav element labeled Breadcrumb … makes it a navigation landmark”) ⇒ **demoting it to `region` is a violation**, while lifting it out of the `banner` means
  touching the sticky layout. Criterion = keep the nesting and give each landmark its own unique label, **neither move nor demote**.
- **Measurement**: count the **platform accessibility tree** (CDP `Accessibility.getFullAXTree`, counting only nodes whose `ignored` is not `true`), and per surface take each landmark's
  `role`, accessible name and **whether any landmark remains in its ancestor chain**; the test for “these four are top level” is **that their ancestor chain holds no landmark** (measured:
  the `banner` has no landmark ancestor). Which component renders whose DOM is **measured, never guessed**: node `backendNodeId` → `DOM.resolveNode` → climb `parentElement` and read
  `__vueParentComponent.type.__name` — that step is how this card measured that **the `/workbench` surface has no `banner` landmark at all** (the unnamed `banner` landmarks sit on
  `settings-group` and `resources`). **A card sentence saying “surface X has element Y” is a claim to verify**: measured treatment outranks transcribed treatment.
- **Counter-example anchor**: put a **labeled** `nav` inside `main` ⇒ the instrument must report “navigation nested inside main” (measured in this task); the mirror-image false defect is
  treating a `nav` inside a `banner` **as a violation to fix** — that path demotes the breadcrumb to `region` for a literal green and directly breaks the APG breadcrumb rule. <!-- task-84
  -->

### 16.2 Multiple `navigation` landmarks are legal, their labels must differ — never use “only one allowed” as the criterion

- **Boundary**: a page may carry several `navigation` landmarks and APG requires “If a page includes more than one navigation landmark, each should have a unique label”. **“Only one
  `navigation`” is not a criterion** — applying it demotes the primary navigation to `region` to buy a literal green, which is a **false green**. **A single `main` / `form` needs no name**:
  the labeling requirement only holds when one role is used more than once, and naming a lone landmark is noise.
- **Measurement**: a surface is green only when three things hold at once — the rail's `navigation` is **exactly 1 and carries a label**, `main` is **exactly 1**, and **the `navigation`
  labels on that page are all different**; the accessible name must be the i18n **resolved value** (not a bare key, not hard-coded Chinese), labels always go through `t()`, and zh/en land
  in the same batch.
- **Counter-example anchor**: **delete any one newly added `aria-label` ⇒ the instrument must report an unnamed landmark** (measured in this task: `settings-group` reported an unnamed
  `navigation`, exit 1). The other half is treating “more than one `navigation`” as a red flag ⇒ that would squash the 3 legal navigation landmarks on `settings-group` into 1. <!-- task-89
  -->

### 16.3 Ablation must happen after assembly: absence is not removal

- **Boundary**: “the label was absent in the before census” only proves **it was not installed then**, not that the instrument still catches it after the label is installed and then
  removed. **Absence is not removal** — the first is a baseline, only the second is a criterion, so the “must reproduce” half **may not be satisfied by the before baseline**.
- **Measurement**: delete that one line at source → run the instrument → it must exit 1 and name the landmark → **write the original bytes back in full from memory**, then
  `git diff --quiet` `<scope>` to prove the tree is **byte-identical** (not “looks the same”). DOM injection is banned for creating or deleting nodes: deletions and insertions made by
  `addInitScript` are patched away or re-created by re-render on surfaces the framework owns, which is why the first version of both anchors in this task **failed falsely**. <!-- task-84 -->
- **Counter-example anchor**: the first version of this task used the before census as its “must reproduce” half and was rejected, which is why the ledger now carries the sentence “ablation
  must happen after assembly; absence is not removal”. **The reworked measurement**: delete the `aria-label` line in `SettingsSidebar` ⇒ exit 1 with exactly 1 criterion red; after writing
  it back, `git diff --quiet` passes. <!-- task-89 -->

### 16.4 Reusing gate readings and their time axis: `lease` plus the recorded `HEAD`

- **Boundary**: the “before” reading of a gate **may be reused across cards**, but **both conditions must hold**: ① the same `lease` (`dev-stack.mjs status` reports an identical
  `startedAt`); ② `git diff --name-only <recorded-HEAD>..HEAD -- <scope>` **= 0**. Satisfying only one of them compares different bytes. **The `session` face cannot be compared across time
  even inside one window**: it drifts with server-side session data and has nothing to do with code (measured 464 / 430 / 430 / 464 across four points — it moved both across and within
  windows).
- **Measurement**: the report generator's diff basis **must be pinned to the `HEAD` recorded in the reading**; using the current `HEAD` as the basis means the criterion can never be
  reproduced once the card's own commit lands (this bit this task once on its own output, and the fix was to pin `census.A03HEAD`). The gate's other readings stay as they were: `findings`
  always 0, portal hits 0, `--portals-enforce` off. <!-- task-89 -->
- **Counter-example anchor**: treating “the same window” as “comparable” ⇒ this task reported 16/17 surfaces field-for-field identical with only the `session` face moving 464 → 430, and
  that noise was misread as a regression; treating cross-card reuse as unconditional ⇒ the earlier card's reading sits on an old `lease` and the comparison spans two different sets of
  bytes. <!-- task-89 -->

## 17. Form design standard (user ruling 2026-11-21）
> 依据：task-172

> Origin: four questions about the "agent configuration" dialog — is this new UI / does shadcn-vue ship a form recommendation / what does industry practice say / is this UI acceptable. This
    section only turns the *form* face into checkable items; colour, focus and motion still follow §10 / §12 / §13.
>
> All counterexamples come from `A03-xihe/packages/ui/src/components/settings/AgentPrincipalDetailDrawer.vue` (called `APD` below; line numbers measured 2026-11-21) and its sibling field
    components. Machine-checkable shapes and the draft gate rules live in `internal/A03-xihe/evidence/2026-11-21-form-design-standard/README.md`.

| Item | One-line criterion | State today |
| --- | --- | --- |
| 17.1 | Single column first: a label column is only for ≤3 read-only keys | six blocks use two columns, four of them editable |
| 17.2 | Label above the input; required/optional stated explicitly | some fields carry only one hint line; placeholder duplicates the label |
| 17.3 | One commit point per semantic group; plain booleans apply instantly | four save buttons in one dialog, the memory switch still needs saving |
| 17.4 | Unsaved changes need a dirty indicator + a leave policy | dirty is computed but never shown, never intercepted |
| 17.5 | Errors inline and per-block; an error block must be retryable | error is inline but not retryable, 404 does not fall back to empty state |
| 17.6 | Enum fields must be selectors, never raw text input | the hook advisor kind is free text plus a placeholder |
| 17.7 | "Blank means inherit" must be an explicit option | a blank layered select *is* the inherit state, with no explicit item |
| 17.8 | >6 semantic groups or cross-group validation ⇒ full page / sectioned navigation | one 768px dialog carries eight semantic groups |

### 17.1 Single column first

**Criteria**

- Editable surfaces are single column: a control owns its row (at most two short controls of the same group per row), with the label above it and the block title in an `<h3>`.
- A left label column is allowed only inside a read-only key block, and that block holds at most 3 keys.
- Machine shape: an editable `<section>` must not match a two-column grid template (today `.apd-two-col`).

**Counterexamples**

- `.apd-two-col` at `APD:1078-1083` is `grid-template-columns: 7.5rem minmax(0, 1fr)`; the comment at `APD:1075` records that this task introduced it for the 768px config dialog. It is
  applied to all six blocks — `apd-identity:646`, `apd-persona:685`, `apd-model:702`, `apd-delegation:827`, `apd-memory:862`, `apd-hooks:895` — four of which are editable. <!-- task-137 -->
- The read-only block adds a second label column of its own: `dt class="w-20"` (80px) at `APD:652` and `APD:676`. The block holds four keys — name, state badge `APD:660`, ownership badge
  `APD:664`, created at `APD:676` — one over the ≤3 line.

**Acceptance**

- The four editable blocks (model / delegation / memory / hooks) no longer match the two-column template; the read-only block may keep its label column but drops to ≤3 keys (for example
  state and ownership merged into one "state" key).
- A static gate can decide this: find `<section>` elements whose source combines `grid-template-columns` with an editable control (`Input` / `Select` / `Switch` / `Textarea`).

### 17.2 Label above, required/optional explicit

**Criteria**

- Every editable control has a visible label bound with `<Label :for>`; the label text must not be byte-identical to the placeholder.
- Required fields are marked explicitly; optional fields say "optional" (the i18n key `optional` exists at `i18n/index.ts:2828`).
- A placeholder is an example only and never the sole explanation; explanations live in hint text or `aria-describedby`.

**Counterexamples**

- `DelegationPolicyFields.vue:84` renders a single hint line and no field-level labels at all, so readers have to guess what each input means.
- `AgentModelBindingFields.vue` does have `<Label :for>` (`:200`, `:229`, `:260`), but the same text is also pushed into the `SelectValue` placeholder (`:214`, `:244`, `:277`), so an empty
  state looks already chosen (same family as this task D7). <!-- task-139 -->
- The hook kind is a `Select` over `ADVISOR_KINDS = ["guard"]` (`AgentPrincipalDetailDrawer.vue:174`) with a `__custom__` option (`:176`) that opens a custom-tag `Input`
  (`apd-hooks-custom-tag`, `:1087-1097`); the control's accessible name comes from `t(K + 'hooksKindLabel')` (`:1070`, text at `i18n/index.ts:8252`) and the custom option from
  `hooksKindCustom` (`:1083`, `i18n/index.ts:8253`). So the earlier "only a placeholder, no label" no longer holds — but the custom leg is still free text.

**Acceptance**

- Component unit test: every editable control resolves `label[for]`, and the placeholder differs from the label text; optional fields show the "optional" wording.

### 17.3 One commit point per change group

**Criteria**

- A semantic group has exactly one commit action: either the whole group saves, or the whole group applies instantly. One group must not hold both a toggle and a save button.
- Plain booleans (Switch / Checkbox) apply instantly and report errors instantly, without a save button.
- The criterion is static-checkable: if one `<section>` holds both `Switch|Checkbox` and a save button (a `data-testid` ending in `-save`), it is red.

**Counterexamples**

- One `APD` dialog ships four parallel save buttons — `apd-model-save:812`, `apd-delegation-save:847`, `apd-memory-save:880`, `apd-hooks-save:947` — so users must work out which one commits
  the field they just changed.
- Memory is a plain boolean yet needs a second click: `apd-memory-switch:867` (a `Switch`) sits next to `apd-memory-save:880` (whole block `APD:876-886`).

**Acceptance**

- Each editable block has at most one commit action; the block holding a `Switch` no longer renders a save testid.
- If split saving is kept, the same-line comment must state why instant application is impossible, so reviewers can read the reason.

### 17.4 Unsaved changes: dirty indicator + leave policy

**Criteria**

- When there are unsaved edits, the page or block shows a visible dirty indicator (wording or marker); a save button flipping from disabled to enabled is not enough.
- Leaving (closing the drawer, switching principal, changing route, reloading) is one of two things: intercepted with a confirmation, or clearly stated as "discard without saving".

**Counterexamples**

- `APD` computes `modelDirty` (`:302`) and `modelSaveBlocked` (`:304`) but uses them only to disable the save button; grep over the whole file finds no `beforeunload`, no
  `onBeforeRouteLeave` and no leave confirmation.
- Closing the drawer discards the draft (`resetDrafts` at `:221` recomputes on open change), so a model edit that was never saved vanishes silently when the overlay is clicked.

**Acceptance**

- A Playwright run against the real stack can decide it: change a field, assert the dirty indicator is visible, close the dialog, assert either an intercept prompt or the explicit "unsaved" wording.
- No static gate can decide this one; it needs the real stack.
- Executor = `xhkit e2e real-stack --specs ui-baseline` (`e2e-host` boots a throwaway native stack and runs the six `@host` cases this card adds to `e2e/real/ui-baseline.spec.ts`: beforeunload, the
  route-leave guard, the drawer close confirmation, one positive and one negative each, with the collected count pinned by `--expect-tests=6`; task block at `mise.toml:467-470`, aliases
  `e2e:ui-baseline` / `test:e2e:ui-baseline`). **Real-run readings (2026-11-21, two runs, both `exit 1`)**: the in-window run was `3 failed / 3 passed`, where 2152/2163 were invalid reds
  (landing path `/settings` renders zero `config-text-*` ⇒ the helper threw `NO_CONFIG_TEXT_MSG`, so the case body never ran); after this task moved the landing path to
  `/settings/instance/context-policy` and aligned the drawer save key with this task's single commit point (`apd-hooks-save` → `apd-save-all`), the rerun read
  **`2 failed / 4 passed (22.8s)`**: 2136 ✗ at assertion level (`fired` = 0, tracked as this task J7), 2152 ✗ at assertion level (url lands on `/login`, tracked as this task J1, **product
  gap: the 17.4 guard does not fire**) — **both reds are product gaps (J7 / J1), not executor or wiring problems**, 2145 ✓ / 2163 ✓ / 2171 ✓ (moved from helper-level red to green) / 2190 ✓.
  This card adds only those six; the three matrix cases above still run by hand or in preview per T-2318 and stay out of the host lane. The first half, a visible dirty indicator, has no
  object in the repository today: **it waits for this task to name the testid, then this card adds the assertion; until then that criterion is UNCOVERED (not PASS)**. <!-- task-190 task-151
  task-37 task-34 -->

### 17.5 Inline errors, per-block degradation

**Criteria**

- An error appears inside the failing block and does not block the other blocks; the error block must offer a retry action.
- 404 / empty data use empty-state copy ("nothing here", "not found") plus retry; raw error codes or backend messages must not be pasted as a red card into the middle of a form.
- Static-checkable: every `ErrorBlock` call site must also carry a retry callback or the word `retry`.

**Counterexamples**

- `apd-roles-error:973-977`: when the read-only capabilities block fails, the whole list is replaced by an `ErrorBlock` with no retry button. The loading (`:966-972`) and empty (`:978-983`)
  branches exist, but the error branch neither retries nor degrades.
- Section errors are produced by `sectionError(cause, t(K + "saveFailed"))` (`:499`, `:535`, `:560`, `:594`), so a backend code collapses into "save failed". The mapping table at `:420-449`
  is good; what is missing is the retry step.

**Acceptance**

- Every `ErrorBlock` call site has `@retry` or an adjacent retry button; the real stack can decide it end to end: cut the network, save, see retry, restore, retry succeeds.

### 17.6 Enums must be selectors

**Criteria**

- A field whose values come from a finite set uses a selector (`Select` / `RadioGroup` / `Combobox`) and never raw text input; the controlled vocabulary comes from a constant or i18n key,
  not from typing.
- Machine shape: the element behind the field testid is not an `INPUT` of `type=text`, and its options have a single source.

**Counterexamples**

- The hook advisor kind's custom leg is still free text: `apd-hooks-kind` is a `Select` (`ADVISOR_KINDS = ["guard"]`, `APD:174`) plus a `__custom__` option (`APD:176`) that opens
  `apd-hooks-custom-tag` (`APD:1087-1097`, placeholder `hooksCustomPlaceholder`), and the value is `trim()`-ed straight into the list (`APD:568-570`), so one misspelling becomes another
  "kind". The `on` whitelist is only `approval.ask` today (`ADVISOR_EVENTS`, `APD:175`, itself a `Select`), which shows the value set is finite to begin with.
- The bare machine enums in settings and the sidebar (domain slugs, English action names) are the mirror image of this rule; see this task D3 and the R rule family in `check-ui-rulings`.
  <!-- task-139 -->

**Acceptance**

- The field is no longer a text input, and its option source is enumerable (component constant / i18n array / server catalogue).
- Component unit test: the tagName behind that testid is not `INPUT`.

### 17.7 "Blank means inherit" must be explicit

**Criteria**

- In layered configuration, "this layer is unset, so inherit from above" must be an explicit option (for example "inherit (= X)" or "not set"); a blank value, blank placeholder or blank
  option must not imply it.
- The effective value is always visible even when not editable, and states which layer it comes from.

**Counterexamples**

- `ConfigDomainPanel.vue:786-798`, `:807`, `:817-819`: when a layer has no override, `entries` is empty, the selector renders blank, and there is neither an "inherit" item nor a
  placeholder; the `__unset__` fallback item only appears when `allowCustom` is set. Sixteen settings selects therefore open blank (this task D1, P0). <!-- task-139 -->
- A related symptom: the "not selected" text and the field label are byte-identical (`AgentModelBindingFields.vue:214` and siblings), so the empty state reads as already chosen.

**Acceptance**

- Every layered selector has an explicit inherit item and shows the effective value; at least five component unit tests (empty layer / inherited / overridden / cleared back to inherit /
  cross-layer source shown).

### 17.8 Complexity threshold

**Criteria**

- A single dialog or drawer carries at most six semantic groups; with more than six, or with cross-group validation, it must become a full page or use sectioned navigation.
- Static-checkable: more than six top-level `<section data-testid="...">` elements in one file whose container is a `Dialog` / `Sheet` is red.

**Counterexamples**

- One 768px `APD` dialog holds eight semantic groups — identity `:646`, persona `:685`, model `:702`, delegation `:827`, memory `:862`, hooks `:895`, capabilities `:962`, danger `:1011` —
  plus four save buttons and two second confirmations (`APD:1042`, `:1061`).

**Acceptance**

- The dialog is split into two or three surfaces ("principal overview / model / grants and hooks / danger zone") or becomes its own settings page; afterwards each surface holds at most six
  groups with no cross-group validation.

### 17.9 Industry references (only the entries the criteria rely on)

| System | Practice that maps here | Items |
| --- | --- | --- |
| GOV.UK Design System (question pages / error summary / check answers) | one question per page, labels above inputs, hint and error adjacent, check answers before submit | 17.1 / 17.2 / 17.8 |
| NN/g form usability (web form design) | single-column layout, visible labels instead of placeholders, errors beside the field | 17.1 / 17.2 / 17.5 |
| Material 3 text field (label / supporting text / error text) | three parts; the error replaces the supporting text instead of stacking under it | 17.2 / 17.5 |
| Atlassian Design System and Salesforce Lightning settings (section + autosave) | block-based pages that save instantly, without per-section save buttons | 17.3 / 17.8 |

> Sources are the public design-system documents of GOV.UK, NN/g, Material 3, Atlassian Design System and Lightning Design System; per-item links are listed in §3 of the evidence file. The
    wording here paraphrases their published guidance and reflects the versions as of 2026-11-21 (documented claim, not re-verified page by page).

### 17.10 Criteria status and executors

| Item | Machine-checkable today | Smallest executable shape | Proposed owner | Executor and measured reading (historical `check-form-contract` probe, 2026-11-21) |
| --- | --- | --- | --- | --- |
| 17.1 | yes (static) | `check-form-contract` rule A: an editable section matching a two-column grid | new gate draft | **landed** = `F1` 2 violations / 2 debt, `F2` 2 / 0 |
| 17.2 | yes (component test) | assert label[for] resolves and placeholder differs from label | component spec | static face = `F11` 11 / 0 (write controls without an associated label); component cases for a placeholder restating its label still missing |
| 17.3 | yes (static) | rule B: a Switch / Checkbox and a save testid inside one section | new gate draft | this family is `F7` and measured 0 (0 / 0): the rule needs the switch and the save button in one section without a form root, and real call sites are not shaped like that, so **the criterion is dead** — rule-1 must redo the shape test; never cite it as machine-checked |
| 17.4 | no, needs the real stack | Playwright: edit a field, dirty indicator, intercept on close | real-stack spec | **executor wired (2026-11-21)**: `xhkit e2e real-stack --specs ui-baseline` runs the six `@host` cases in this file. Adding the `⑥E1'` anchor cleared the old decision-to-test check. The six have now run twice on a real stack (2026-11-21, both `exit 1`): in-window `3 failed / 3 passed` (2152/2163 were invalid reds from the landing-path drift), then `2 failed / 4 passed (22.8s)` after the landing fix plus this task's commit-point alignment — 2136 ✗ (this task J7, `beforeunload` count 0), 2152 ✗ (this task J1 product gap: the route guard does not intercept, url lands on `/login`), 2145/2163/2171/2190 ✓. The visible dirty indicator is still **UNCOVERED (not PASS)**, pending the testid from this task  <!-- task-190 task-151 task-34 --> |
| 17.5 | partly (static + real stack) | rule C: an ErrorBlock call site without retry is red; offline retry on the real stack | new gate draft + real stack | static face landed = `F3` 10 / 2 and `F8` 3 / 0 (save button with no disabled guard); the offline-then-retry round trip still needs the real stack |
| 17.6 | yes (static) | rule D: an enum field whose testid lands on a text input is red | new gate draft | **landed** = `F4` 4 / 0, `F5` 4 / 0, `F6` 23 (20 enum roots + 3 length) / 32 |
| 17.7 | yes (component test) | layered selector must expose inherit plus effective value, at least five cases | component spec | static face = `F9` 0 / 10 (a bare input with no tier hint); component face is only the `lockLayered` case in `ConfigDomainPanel.spec.ts`, which pins that the locked tier renders no tier control; the effective-value and inherit-entry cases follow this task  <!-- task-155 --> |
| 17.8 | yes (static) | rule E: more than six top-level sections inside a dialog | new gate draft | the section count shares the `F7` shape test and likewise measures 0 ⇒ **not landed**, rule-1 must add the counting rule |

> Rule bodies, positive and negative self-tests and false-positive boundaries are in `internal/A03-xihe/evidence/2026-11-21-form-contract-gate/README.md`; this section only records who owns
    which item and what runs it today. Until a rule is landed, the reviewer runs the unlanded items by hand and writes the rule number into the review record.

> Reading convention for the executor column (measured 2026-11-21 04:1x): the gate was `check-form-contract`, report-only, wired as `check:form-contract` in
    `one/mise.toml`, not in the commit path; `--selftest` passes 42/42; the whole tree of 602 files reports 26 violations / 36 debt / 2 `NOT_STATIC`. The `F6` count moves with whatever
    files concurrent batches touch (rule-1 handed over at 27 violations and `F6` 24, this card re-measured 26 and `F6` 23; the difference sits in the length family, not in a changed
    criterion). The probe itself was removed in the `xhkit`/`mise` migration and has no current executor.
    **A zero from `F7` does not mean the repository is clean** — the shape never matched, which is how this table is worded.

## 18. P-3 four-dimension criteria (information density / layout / discoverability / focus consistency; registered by , 2026-11-22）
> 依据：task-736

> Background: MVP acceptance gap P-3 records that "information density / layout / discoverability / focus consistency were never registered". The product side has already fixed two spots
    (`e721fb469` replaced the domain-page blocking banner with the vendor Alert; `59b14f25b` moved the focus outline into the base layer and added missing rings), but the criteria side had
    only the four landmark items in §16, so a future round could not tell whether either fix regressed. This section writes each dimension in **three parts**: criterion (measurable) →
    counter-example (what must be judged red) → reading method (testid / command / viewport). Every threshold reuses an already-registered value; no new numbers are invented. Stored
    readings carry their measurement date and must not be quoted as readings of the current `HEAD` until they are re-run.

### 18.1 Information density: both the top bands and the composer have viewport caps

**Criterion**

- **Top bands**: on a 1920×1080 chat face, the `getBoundingClientRect().y` of `[data-testid="message-scroller-viewport"]` is **≤ 104px**, and the bands above it number **≤ 3** (a band
  counts only when it is ≥50% of the viewport wide and ≥20px high). The threshold reuses F-1 from `2026-11-19-ui-density-recheck`; it is not re-defined here.
- **Composer**: composer height / viewport height is **≤ 15%** (1920, 2560) or **≤ 22%** (1366), with **≤ 3 visible rows**. The threshold reuses F-2 from the same evidence.
- Both must hold for green; any exceedance is red. "It does not feel cramped overall" is not a substitute.

**Counter-example**

- Measured 2026-11-19 on the same chat face: content start **y=157** (14.5%), **5 bands / 157px** above it ⇒ top-band criterion red; composer **174.4px**, i.e. **16.1%** at 1920 and
  **22.7%** at 1366 ⇒ composer criterion red (2560 at 12.1% was the only passing tier). Readings and per-band detail are in
  `internal/A03-xihe/evidence/2026-11-19-ui-density-recheck/README.md` §1.2–§1.3.
- **Rejected wording**: "not enough whitespace" or "too crowded" — no threshold, no instrument, and a second person cannot recompute it; it must not be registered.

**Reading method**

- Fix the viewport at 1920×1080 / 1366×768 / 2560×1440 and run `node internal/A03-xihe/evidence/2026-11-19-ui-density-recheck/probe-density.mjs`; readings land in `readings.json`
  (`bandsAbove` plus the composer row detail) and screenshots in `shots/`.
- The stored reading date is **2026-11-19**. This card (2026-11-22) did not start a stack to re-run it; any report must state that date and, per §16.4, check `lease` and `HEAD` before
  deciding whether to re-run.

### 18.2 Layout: page-level horizontal overflow and unclipped out-of-viewport elements are both 0

**Criterion**

- **Page-level horizontal overflow = 0**: `document.documentElement.scrollWidth ≤ window.innerWidth` and `scrollWidth ≤ document.documentElement.clientWidth` (both must hold, so a classic
  vertical scrollbar eating `clientWidth` cannot produce a false green).
- **Unclipped out-of-viewport elements = 0**: `position: fixed` elements do not grow `scrollWidth`, so the first test alone would miss them; the criterion is the count of out-of-viewport
  elements with no clipping ancestor.
- **Settings content column**: `mx-auto w-full max-w-6xl px-6` (1152px + 24px padding), with no local literal width (such as `max-w-[920px]`) and no annotation line computed from 920/960/1010.

**Counter-example**

- `fixture-a-unclipped`: `docW=2000 > winW=1280` with 1 unclipped element ⇒ must be RED; `fixture-d-shiki-plus-unclipped` must stay RED even when a code block is present (the exception is
  not a blanket pass).
- Judging the inner long lines of `PRE.shiki` as page overflow ⇒ false red; horizontal scrolling inside a code block is standard interaction, see the §11 F exception channel.
- Using `max-w-[920px]` as the settings content width ⇒ red; the four settings containers in the current tree all use `max-w-6xl` (`SettingsLayout.vue:267`, `ConfigSettings.vue:131/134`,
  `SettingsLayerHeader.vue:81`, `WorkspaceSettingsView.vue:340/353`).

**Reading method**

- Fixture self-check: `node check-ui-overflow --fixtures`. Measured 2026-11-22: 4 fixtures, **RED 2 / GREEN 2** (a and d red; b and c green); the probe prints
  `docW`/`winW`/`clientW`, the nearest clipping-ancestor groups and the unclipped count per fixture.
- Per-face real-stack counting: point the same probe at the real page and treat only "unclipped out-of-viewport elements" as defect candidates; keep `docW`/`winW` in the reading so page
  overflow cannot be confused with intentional clipping.

### 18.3 Discoverability: the default layer needs an actionable exit, and migrated entries must fall back to a usable layer

**Criterion**

- **Default layer has ≥ 1 actionable exit**: for every resource face, the default layer renders at least one actionable control inside `main` (`button` / `a[href]` / `input` / `select` /
  `textarea`). A default layer that shows only explanatory text while the real panel sits behind a tab is red.
- **A migrated or removed entry still falls back to a usable layer**: after a layer moves elsewhere, a deep link must fall back silently to a layer that **has actionable controls**, and the
  retired pointer nodes must reverse-look-up to 0 (`workspace-layer-moved` and its action both absent). "Entry gone + blank page" is red.
- **The part that is not machine-checkable today**: there is no general probe for "the feature exists but the user cannot find it". Two things are missing: (1) a per-face
  `data-testid="<feature>-entry"` naming convention; (2) a map from conditionally hidden controls to their persistent entries. **This item is not measurable and needs testids from the
  product side.** Until then it is review-only, and every review record must name the persistent entry testid for each `v-if`-hidden action, or record "no entry".

**Counter-example**

- Measured 2026-11-19: `/resources/skills` rendered only the 66-character "moved to workspace settings" notice in its default state, with the real panel behind a tab (§14.3) ⇒ 0 actionable
  exits in the default layer, red. That shape was removed by this task; it stays here as a counter-example, not as a current defect. <!-- task-145 -->
- A deep-link fallback layer that is blank or is another notice card ⇒ red; a `workspace-layer-moved` node that reappears without a clickable action ⇒ red (the existing spec reverse-looks-up 0).
- **Rejected wording**: "users should be able to find it" or "the entry is not obvious enough" — not judgeable, must not be registered.

**Reading method**

- Component level: `pnpm exec vitest run src/views/resources/__tests__/SkillsResourceView.spec.ts` (cwd `packages/ui`). Measured 2026-11-22: **6 passed**; `SkillsResourceView.spec.ts:55`
  pins "`?layer=WORKSPACE` ⇒ falls back to USER, retired nodes reverse-look-up 0", and `:63` pins that the default USER layer renders `PersonalSkillsPanel`.
- Live: at 1920×1080, use the `data-testid` inventory in `2026-11-19-ui-density-recheck/discover-1920.json` to check each face's default-layer actionable-control count; that dump covers
  only one chat face and is **not a site-wide reading**, so full coverage still needs a probe.

### 18.4 Focus consistency: exactly one indicator per focus target

**Criterion**

- **Only one base focus treatment globally**: the `*:focus-visible` rule with `outline: 2px solid var(--ring)` must stay inside `@layer base` (`main.css:253`); moving it out turns
  `focus:outline-none` into a dud and is red.
- **A container that focuses on behalf of a child must not draw two edges**: any open tag whose class list contains `:focus-visible]:ring` must also carry `:focus-visible]:border-ring`, or
  an explicit `border-0` (with the resting edge drawn by `ring-1 ring-border`). Missing both ⇒ the permanent border and the focus ring are both drawn, red.
- **Vendor input family and separators keep their own rings**: vendor `Input`/`Textarea` must contain `focus-visible:ring-3` and `focus-visible:ring-ring/50`; both separators must contain
  `focus-visible:ring-2 focus-visible:ring-ring/50`, otherwise they lose their only indicator after the layer move.

**Counter-example**

- The pre-fix shape from 2026-11-19 (before `59b14f25b`): the base rule sat outside the layer, so vendor inputs relied on an outline that utility classes could override; after the move,
  failing to add their own ring is red. Evidence: `internal/A03-xihe/evidence/2026-11-19-ui-focus-token-specs/README.md` §4.
- One container with a permanent `border` and `:focus-visible]:ring` but no `border-ring`/`border-0` ⇒ double edge, red.
- Using `:focus` instead of `:focus-visible`, or replacing the focus ring with a colour change ⇒ red (§13.3 already registers "exactly one focus indicator").

**Reading method**

- Static structural gate: `pnpm exec vitest run src/styles/__tests__/focusRingLayer.spec.ts` (cwd `packages/ui`). Measured 2026-11-22: **6 passed**, covering base-layer membership,
  vendor-input rings, separator rings and B1 "focus ring and permanent border must not both be drawn".
- The allowed exception is explicit in the spec: the composer container `InputArea.vue:2176` uses `border-0` plus `ring-1 ring-border`, and focusing only deepens `ring-2` without adding a
  second border; `RecipientField.vue:217` and vendor `InputGroup.vue:16` use the compliant `border-ring` shape.
- Live counterpart: item ④ in `packages/ui/e2e/real/ui-baseline.spec.ts` asserts `borderWidthPx === 0` for the focused element (`ui-baseline.spec.ts:1324`), so the static gate and the
  real-stack check constrain each other.

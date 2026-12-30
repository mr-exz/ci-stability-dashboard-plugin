# Changelog

This file is the only place the version is written: the top `## x.y.z` heading is the version of every build.
Changes go under it; a new version is a new section on top. When it reaches main, it is released as `x.y.z` on
[GitHub Releases](https://github.com/mr-exz/ci-stability-dashboard-plugin/releases) with that section as the
notes. Versions 2 to 17 were `<commit count>.v<commit hash>`; 18.0.0 is newer than all of them.

## 18.11.0 (2026-12-30)

- Lifecycle, **when the pull request was merged**, in the pyramid (it was only in the *When* block): in the
  pull request's tier, on its line ("⇢ merged 28 Dec 14:05"), and next to the pull request a later step went
  through (the image's: "⇢ merged 15:40"). In the viewer's time zone, the whole moment on hover.
- Lifecycle, **a calmer page**: the pyramid is the builds and their stages only, in smaller boxes (a whole
  delivery fits a screen); what is about the change moved to the side panel: the pull requests with their
  branches and commits (were under the title), and the pull request before the merge, as what happened, under the tier's
  name ("PR Component · PR #75": opened, first green build, merged, each a moment with how long after the
  opening; its builds, what a green one takes, all of them together; were three big numbers in its tier: CI
  speed, CI total before merge, Pull request open) with the way to the *Pull requests* tab.
- Flows, **only its own runs** (`skipRunsOfOtherFlows: true`; System form: *Only its own runs*): a run of the
  flow's first step that continues a chain of another flow (it is a run of a later step of that flow, linked by
  that step's link kinds to a job of the step before) starts no chain of this one, and the pull request it
  merged is not one of the flow's. For a second flow of the changes made directly where the first one ends:

  ```yaml
  flows:
    - name: "Component to image"      # component build -> promote -> image-build on master
      steps: [...]
    - name: "Image change"            # the image's own pull requests: the master image builds no promotion merged
      skipRunsOfOtherFlows: true
      steps:
        - name: "Merged & built"
          jobs: "image-build"
          branches: "master"
  ```

  Both are in the Lifecycle list; the second has the image's pull request (its builds, when it was merged) above
  its master build.

## 18.10.0 (2026-12-29)

- Lifecycle, **when each block ended**: every box of the pyramid has, under its time, when it ended ("ended
  11:42"; with the date when that is not the day its build started); a tier's head has its build's start and end
  ("28 Dec 11:02 → 11:45"); the boxes of the pull request's builds too. In the viewer's time zone, UTC on hover,
  as the *When* block. A configured box ends when the last of its stages did.
- Lifecycle, **what a build produced** (packages, an image): listed under the boxes of its tier, a row per kind
  and block ("Produced rpm ×2 · by Publish RPM · the names", linked to where they are), and the search finds a
  process by such a name. Stored with the run (table `produced`; exports and imports carry it). From three
  sources, a name listed once:
  - the new Pipeline step `ciStabilityProduced kind: 'rpm', names: [...], url: '…'` (or `name:`): the build says
    it, the stage the step runs in is noted (that is the block it is listed "by"). It only notes names with the
    build and never fails it; a shared publish function is the one place to call it for every job;
  - a build's archived artifacts that are packages or images by their file name (`.rpm`, `.deb`, `.jar`, `.img`,
    `.qcow2`, …: the list is in the README), with nothing in the Jenkinsfile;
  - the console log, per flow step: `producedLog` (a regex looked for in each line; the name is its group
    `name`, else its first group, else the match) and `producedKind` (System form *Produced, from the log* and
    *Produced, kind*). Read once when the run ends; no stage, no link. Works for the builds Jenkins already has.
- Summary: **What was delivered**: the delivered changes of the period, newest first (15), each with what its
  builds produced, a column per kind. Shown when a delivered change recorded something.
- Lifecycle, *When*: each step also has when it ended (the last one's end is *Delivered* / *Ended*, as before).

  Runs recorded before have nothing until *Recalculate from Jenkins* (for the builds Jenkins still keeps).
- `stats.json`: a stage of a chain's run has `start_ms`; a run may have `produced` (`kind`, `name`, `url` when
  known: absolute, or `artifact/…` under the run; `stages`: the stages it was produced in, innermost first).

## 18.9.0 (2026-12-28)

- **Lifecycle, In queue**: a running process whose next build sits in the Jenkins queue is listed as *In queue*
  (a status of its own in the list, the filter, the counters and the pyramid), with how long it has waited, how
  many builds of that job are queued before it and Jenkins' reason. One whose next build runs shows that build,
  as a link. The store holds finished runs only, so this is read from Jenkins (its queue and the builds in
  progress of the next step's jobs) when the page is built, and tied to the chain by the step's links.
- Lifecycle, **statuses of a process that has not ended**: *Running* (a turning ring) only while its next build
  runs, *In queue* (an hourglass) while that build waits in the Jenkins queue, *Waiting* (a dotted ring) when
  there is no such build yet; before, all three read "Running". The counter of them together is *In progress*.
- Lifecycle, **easier to read**: the selected process is the title (with its status); under it one fact a line
  (the flow, when it started, who; each pull request with its branches). A tier's head has its builds and time
  on the right and the pull request it opened on a line of its own. The side panel lists the pull requests the
  same way, and *When* is in the order things happened. Links are underlined on hover only. The legend row is
  gone: every icon says what it means on hover. The queue and waiting icons are drawn (the hourglass character
  is an emoji in one font and an empty box in another).
- **Links to a tab and to a process**: the address follows the tab (`.../ci-stability/#tab=lifecycle`) and, in
  Lifecycle, the selected process (`#tab=lifecycle&process=api-78`: the row and the first build's number), so it
  can be sent to someone. Without it the tab this browser showed last opens, as before.
- Lifecycle: a build that did not end in SUCCESS has its result next to its link in the tier's head (its stages
  may all be green: it failed after them); a build that spans several tiers is linked in the first; the pull
  request's tier shows its last 3 builds; the list names a step's build as `Step #n`; the side panel keeps one
  button, *Process details* (the builds and pull requests are links where they are shown).
- `pullRequestTitle` on a flow (System form *Pull request tier*): the title of the tier with the builds of the
  chain's pull request, above the first step. Empty: "Pull request validation", as before.
- **Long waits** (`waitWarningMinutes` on a flow step; System form *Long wait, minutes*): a wait for the step
  of that long or more — after the previous step ended, or in the Jenkins queue — is orange and highlighted in
  Lifecycle (the "waited 6h 40m" between tiers, in the middle, and the queue time). 0, the default: never.
- Lifecycle, **the pull request of a later step**: a delivery that opens a pull request in another repository
  (the image's) shows it next to the component's own: in the pyramid tier of the step that opened it, the
  header, the side panel (link, its last build, opened and merged in *When*) and the search (`PR-<n>`, title,
  source branch). Wherever a pull request is named, its branches follow it (`dev/api-1.0.0-78.ab12cd3 → master`;
  its title when the branch is not known). Nothing is configured: it is the pull request whose merge commit a later step's run built, or
  whose build is linked with a run of the process (directly, or by a run that also links to that run).
- Lifecycle **search**: also by `PR-<n>` / `PR_<n>`, a pull request's title and source branch, and a commit;
  `a + b` finds what has `a` or `b`; a version that ends with a commit or a pull request (`1.4.0-12.ab12cd3`,
  `PR_7.9f8e7d6`) is found by that commit or pull request, so an id a chat message carries can be pasted whole.
- Lifecycle **times**: when a process started under its row in the list; when each step's build started in the
  pyramid and under *Process progress*; a *When* block (pull request opened and merged, each step started,
  delivered). These are in the viewer's own time zone (the browser's), with UTC on hover; the rest of the
  dashboard stays in UTC.
- Lifecycle **links**: the process id, the pull request, the current step's build, the steps under *Process
  progress* and every box of the pyramid (to the build it is a part of) are links.
- `stats.json`: a waiting chain may have `live` (`state` queued or running, `job`, `number`, `since_ms`, `why`,
  `ahead`, `running`) and `pulls` (the pull requests of its later steps:
  `project`, `id`, `step`, `title`, `url`, `state`, `from`, `to`, `created_ms`, `closed_ms`, `runs`); a flow has
  `wait_warning_ms` (per step, null: none).

## 18.8.0 (2026-12-27)

- **What a run's result means is set per flow** (`passed`, `failed`, `ignored`; System form *What a run's result
  means*). Defaults: SUCCESS passes; UNSTABLE and FAILURE fail; ABORTED and NOT_BUILT do not count. With
  `passed: "SUCCESS, UNSTABLE"` an unstable build still delivers its change.
  - **Changed**: an aborted or not built run no longer fails a chain. Such a first-step run starts no chain, and
    such a run of a later step is passed over (the chain waits for, or takes, another run). Delivery rates of
    flows with cancelled builds go up; `failed: "UNSTABLE, FAILURE, ABORTED, NOT_BUILT"` gives the old counting.
- **Lifecycle**: a build and a stage are drawn by their own result: *unstable* orange, *aborted* grey, next to
  passed and failed (they were all red). A delivered change with a build that is not SUCCESS is listed as
  *Unstable* (a status of its own in the filter and the counters). The line under the heading says what the
  results mean for the flow.
- **Statistics**, *Reliability by stage*: unstable executions are an orange part of the bar.
- `stats.json`: a flow has `results`; a run of a chain has `passed`; a report stage has `unstable`.

## 18.7.0 (2026-12-26)

- **Lifecycle tab** (with delivery flows): the recent chains of the flows as a list of processes (filters by
  component, status and author, a search, counters of the last 24 hours, *Live*: refreshed every 15 seconds).
  The selected one as a **pyramid**: a tier per step of its flow, a box per stage of the step's run (passed,
  failed, expected next, not reached; stages of a few seconds folded into one box), the wait between the tiers. A
  side panel: where the process is, its steps, links to its builds and pull request, its stage times against the
  median. **Process details**: every stage as a timeline, the failed build with links to its console log, and each
  stage against the period's median and p90.
- `pyramid:` on a flow (optional, System form *Pyramid (Lifecycle tab)*): the tiers of the pyramid and their boxes,
  each box the stages (a regex) of a step's run, `parallel` for one that runs beside the others, `planned` for a
  tier that does not run yet. *Process details* then shows those boxes as one timeline, with their statistics.
- *Process details* of a failed process shows the part of the failed build's console log around its last error
  (read from Jenkins when opened, so only while Jenkins keeps the build): `log.json?job=…&number=…`.
- Lifecycle, with `bitbucket:`: above the pyramid, the **pull request validation**: the pull request's own builds
  (`…/PR-<id>`) before the merge, as three times kept apart: *CI speed* (how long a build of it that passed
  took), *CI total before merge* (every build together, failed and repeated ones included) and *Pull request open*
  (from Bitbucket, grey, with the way to the Pull requests tab). The side panel lists the same, and the build time
  of the flow after the merge.
  `stats.json`: each feature has `validation`.
- **Statistics tab** (with delivery flows): per flow, tiles (time to the last step, success, failed changes, in
  progress) against the period before; *Stage duration distribution*: one row per stage, each step on its own
  scale: fastest to p90, the middle half (p25 to p75), median, p90, mean, and the slowest execution as a dot linked
  to its build; the time to the last step per day or week against the period's median; *Reliability by stage*;
  *Top failing stages*; *Queue: <step>*: for the step whose builds wait longest in the Jenkins queue (e.g. a job
  that runs one build at a time), what is queued now and the waits of the period by length.
- **Annotations**: a label that names a statistic (median, p90, mean, success rate, flaky) is underlined with dots
  and explains it in a hint as soon as the pointer is on it (or it has the keyboard focus): the metric tabs, the
  KPI tiles, table headers, chart legends. The note under a chart says the same for the metric shown.
- **Tabs renamed and reordered**: *Lifecycle, Statistics, Summary* (was Report), *Jobs* (was Builds), *Pull
  requests, Queue, Alerts, Activity* (was Log); the page opens on the first one. `tabs:` (optional, System form
  *Tab names and order*) gives each tab another name and sets their order.
- The page header is lighter: the administrator's buttons (Configure, Prometheus metrics, Export, Import,
  Recalculate, Rebuild store) are one **Manage ▾** menu, the period is a drop-down, the pages are underlined tabs.
- **Queue tab**: *How long builds waited for an agent*: the builds and node blocks that waited a minute or more, by
  their wait (1–2m, 2–5m, 5–15m, 15m+); the columns past the queue wait alert's levels are orange and red.
- `stats.json`: each run of a flow's recent chains has its `revision` and `stages`; a report step's stages have
  `n`, `min_ms`, `p25_ms`, `p75_ms`, `p90_ms`, `mean_ms`, `max_ms` (with the build), `executed` and `ok`; the queue
  has `wait_histogram`.
- Development: `make run DB=exported.db CASC=ci-stability.yml` starts the local Jenkins on the store and the
  configuration of a running instance (without its chat connections and notify targets); `make fetch` downloads a
  store; `DEBUG=1` shows what a build that seems to hang is doing.

## 18.6.0 (2026-12-17)

- **Report tab** (with delivery flows): each flow as one page for people outside the team. A verdict line, tiles
  (changes delivered, changes, time to the last step, build time spent on failed runs) against the period before,
  *Needs attention* findings, the steps with their pass rate and stages (median time, how often each was the
  first to fail), where the time of a delivered change goes, changes per day or week, where runs fail (the first
  failed stage, or *no failed stage* when every stage passed and the build failed), and per component every run
  as a dot linked to its build.
- `report:` (optional, System form *Report tab settings*): which flows the tab covers and the thresholds of its
  findings: pass rate warning / critical, minimum runs, failures in a row, never delivered, failures without a
  stage, falling periods. Without it: every flow, the defaults.
- The bundled SQLite driver (sqlite-jdbc) is 3.55.0.0, was 3.54.1.0. Existing stores and exports read as before.

## 18.5.0 (2026-12-05)

- Long running alerts name the build first (`Long running: #148 Create environment running 8m 05s`): two builds over the
  limit no longer give the same text, which the Log tab merged into one line ("×2").
- Queue tab: multibranch scans (branch indexing) are their own category, not builds: a *Scans* series in *Queued
  and started*, marked *scan* in *Longest waits*, left out of the label table and the agent-wait tiles. Scans
  recorded as builds by 18.3 / 18.4 are moved over once.
- `queue: ignoreJobs` (optional): a regex of jobs left out of the Queue tab and the queue alerts, e.g. a maintenance
  job that runs every minute. Not needed to see such jobs: they show, which is how you find them.

## 18.4.0 (2026-12-04)

- **Recalculate ▾** is a menu now, like *Export ▾*: *Recalculate from Jenkins* (as before) and **Rebuild store…**
  (administrators). A rebuild starts the store over, for a damaged file or one another tool made: the current file
  is kept next to it as `stats-before-rebuild-<UTC time>.db`, a new one gets only this plugin's tables, then the
  runs Jenkins keeps are read again, the pull requests after them, and the alerts are checked (silently once). A
  dialog says first what comes back and what does not: builds Jenkins already deleted, the queue and alert history
  start empty, unless the kept file is imported back (*Import…* merges it).

## 18.3.0 (2026-12-04)

- **Queue tab: why builds wait.** Each queued item is either *waiting for an agent* (ready to run, no free
  executor for its label: a capacity problem) or *blocked* (held by design: no concurrent builds, throttled).
  - Every item that leaves the queue is recorded: its job and build (a Pipeline's `node` block counts as its
    build), the label, the time blocked and the time waiting for an agent, started or cancelled, and Jenkins'
    last reason. Kept 400 days; included in export / import.
  - Tiles: most waiting for an agent, most in the queue, items that waited for an agent (1 minute or more), the
    p90 and longest agent wait, the total time spent waiting for agents; against the period before.
  - Charts: builds waiting and the longest wait, for an agent against any reason; *Queued and started* per
    hour (or day): how fast the queue is worked off.
  - *Agent waits by label*: per label how many waited, median / p90 / longest / total wait, and the busiest hour
    (UTC): where agents are short. *Longest waits*: the builds (linked), label, agent and blocked time, why.
- **Alerts tab**: each active alert shows what it measures over time (at least the last 7 days) against its
  warning (orange) and critical (red) thresholds; *Fired in the period* lists every alert message sent (warning,
  critical, recovered; the period selector applies), and a click on one shows its chart with the moment it fired.
  Recorded from this version on (measurements kept 90 days, messages 400).
- Job page: **By day / Each run** for the run and stage charts. *Each run* plots every build of the period (the
  newest 500) as a point: when it started, how long it (or the stage) took, colored by result; a click opens the
  build (its stages for a stage chart).
- Queue alerts count only waits for an agent by default (`reasons: "agent"`; `"agent, blocked"`: as before), so
  a job that runs one build at a time no longer alerts. Messages name the build and its label
  (`promote-component #12 on cloud`) and the busiest labels.
- Fix: alerts were not evaluated ("no such column: v") when the store's `meta` table had other columns; such a
  table is recreated when the store opens (it only holds the alert baseline).
- Fix: a pull request whose commits Bitbucket no longer has (HTTP 404, e.g. its branch was deleted) stopped the
  read of its whole repository on every refresh; it is now stored without commits.
- Tables (overview and job page): the date headers are right-aligned over their numbers (were centered, half
  a column off).

## 18.1.1 (2026-12-04)

- Fix: the overview failed to load ("Cannot load stats.json: metric.fmt is not a function"): the formatters
  shared with the job page were used before they were set.

## 18.1.0 (2026-12-04)

- New alert rule **Long running** (`longRunning` in a view's `alerts`, off by default): a build still running,
  or one stage of it (`stage`, a regex on the stage name), is past `warningMinutes` / `criticalMinutes`
  (0: no critical). Checked every minute on the running builds, so it alerts while a build is stuck, not after
  it ends. One alert per build, linking to the build; it recovers when the stage or the build ends, and the
  message says how long it took (or the build's result).

## 18.0.0 (2026-12-04)

- Versions are plain `x.y.z` now, taken from the top heading of this file (nowhere else); only a merge that adds
  a new version is released. The release notes are just that version's
  section of this file (no list of pull requests, no Release Drafter); nothing is committed back to main.
  (Were `<commit count>.v<commit hash>`, a release per merged pull request.)
- **Log** tab (administrators): what the plugin did, newest first: recalculations (start, end, jobs, runs,
  time, skipped runs), each read of pull requests (projects, changed PRs, time, per-project errors), alerts
  sent and failed sends, imports, configuration problems (a view or flow skipped). Repeats are counted on one
  line. Kept in memory (the newest 1000, since Jenkins started); the tab is marked when there were warnings
  or errors in the last 24 hours.
- Charts are clickable. On the job page a click on a day (or week) of the run chart lists that period's runs,
  and on a stage chart that stage's executions with their time; each links to the build, at its stages when
  Pipeline Graph View is installed (`<build>/pipeline-overview/`). Builds Jenkins already deleted are shown
  as *deleted*, without a link. On the overview, a click on a row's chart opens its job page with that
  period's runs. Stage cells of the *All runs* grid link to the build's stages too.
- Job page: the same period as the overview (this week … a year, one setting for every page) instead of its
  own *Days (30)* / *Weeks (26)*; its KPI tiles compare the period with the one before (were always 7 days).
  The periods, their labels and windows are defined once on the server and sent to the pages; both pages
  share one script for the period bar, formatting and tiles (`js/common.js`).
- Build queue alerts (`queue:`, *Manage Jenkins → System → CI Stability → Build queue alerts*), checked
  every minute: **Queue length** (warning over 10 builds waiting, critical over 30) and **Queue wait** (a build
  waiting over 5 minutes, critical over 15; the message names it and why it waits). Optional `jobs` regex;
  own `notify` targets (e.g. Mattermost). Shown on the Alerts tab and in the Prometheus `ci_stability_alert`.
- **Queue** tab: the build queue over the period, sampled every minute (kept 400 days; the queue alerts' `jobs`
  filter applies): charts of the builds waiting (most and average) and of the longest wait, with the alert
  thresholds as dashed lines, and tiles against the period before: most waiting, average, longest wait, time
  with over 10 waiting, time with a wait over 5 minutes. Sampled with or without queue alerts.
- *Export ▾* is a regular button now (was taller than the others) and closes on Escape.
- Pull requests: a column with when each was opened and merged (or how long it has been open), and the
  table says what it lists: merged in the period or still open, with the whole time from the first commit.

## 17.v96dfda_37cb_3e (2026-12-04)

- Dashboard header: one status line (runs stored, last update, last recalculation, last read of pull requests,
  last import), tabs **Builds**, **Pull requests** and **Alerts** (marked when alerts are active; they moved
  off the builds page), and one period for Builds and Pull requests: this week, this month, 7 days (default),
  2 weeks, 30 days, 3 months, 6 months, a year. Builds KPIs now compare the period with the one before (were
  always the last 7 days); the job page keeps *Days* / *Weeks*.
- *Export ▾* (configuration, database) is one menu; *Import…* opens a dialog with both imports (were panels
  on the page).
## 15.v2ce56c3587d6 (2026-12-03)

- Pull request statistics on their own **Pull requests** tab, with a period: this week, this month, 7 days,
  2 weeks, 30 days, 3 months, 6 months, a year; KPIs compare with the period before. Up to a year of history;
  Bitbucket is read 365 days back by default (was 90).
- Supports Jenkins 2.541.1 and newer (was 2.541.3): any 2.541 LTS.
- A delivery flow may have one step (e.g. a component's main build): with `bitbucket:`, its features go task →
  pull request → merged and built.

## 12.ve009de0d060e (2026-12-03)

- Supports Jenkins 2.541.3 and newer (was 2.580.3): the plugin builds against the 2.541.x baseline, so it can
  be installed on the 2.541 LTS line and its matching plugin versions.
- Delivery flows follow **features**: pull requests from Bitbucket Server / Data Center (`bitbucket:`) and their
  Jira issues (`jira:`, optional), phases *Backlog → Coding → Review →* the flow's steps.
  - Lead time from the first commit and from the task's creation; review time, coding time, branch lifetime.
  - *Where the time goes*: the median of each phase per component.
  - A searchable list of features with task, pull request, status and a timeline bar.
  - Branch runs record their changelog commits, to tie a merge (merge, squash, fast-forward) to its first build.

## 10.v4b_71d3fd5553 (2026-12-01)

- New connection type **HTTP POST** (`http`) for any service that takes `POST {"text": "…"}`: a relay or proxy in
  front of a chat service, a webhook receiver.
  - The URL may hold `{team}` and `{channel}`, filled from the connection's team and the target's channel.
  - Optional credential: *Username with password* is sent as HTTP Basic authentication, *Secret text* as a
    Bearer token.
  - The message field (`text`) can be renamed; **Send test message** checks the setup.

## 8.vda_a_5e0f45f73 (2026-12-01)

- New alert **Build time** (per view, `alerts.buildTime`): the newest finished run of a branch took longer than
  N minutes. Off by default.
- New alert **Lead time** (per delivery flow, `leadTime` + `notify`): the newest chain of a row took longer than
  N minutes, counting a chain still in progress, so a stuck one alerts before it ends. Off by default.
## 6.v4eb_cecd19a_c3 (2026-12-01)

- Every merged pull request is released as version `<commit count>.v<commit hash>` (the Jenkins version scheme),
  with release notes drafted from pull request titles; `chore` / `skip-release` pull requests are not released.
- `CHANGELOG.md` stays: its `## Unreleased` section goes on top of each release's notes and is renamed to the
  version after the release.
- Plugin description in the plugin manager updated.
- `Jenkinsfile` for ci.jenkins.io after hosting; Dependabot labels Maven updates `dependencies` (released) and
  GitHub Actions updates `chore` (not released).
- Release notes kept in a single draft named `next`, as in the jenkinsci organization; Release Drafter 7.

## 1.0.1

- sqlite-jdbc 3.54.1.0 (was 3.49.1.0).
- Jenkins plugin parent POM 6.2250.va_d01d559a_209.
- GitHub Actions: checkout v7, setup-java v6, upload-artifact v7.
- MIT `LICENSE` file added to the repository.

## 1.0.0

First release.

- **Store**: every finished run of the tracked jobs, with its Pipeline stages, in a local SQLite file
  (`$JENKINS_HOME/ci-stability/stats.db`); the history outlives the build discarder. *Recalculate from Jenkins*
  re-reads the runs Jenkins still keeps; *Export / Import database* move the store between instances.
- **Dashboard** `/ci-stability/`: views of multibranch projects or plain jobs (regex, row labels), lanes
  (Main, Release, PR, Dev — configurable), KPI tiles (last 7 days vs the 7 before), charts and tables of runs,
  success rate, durations (mean, median, p90) and flakiness. Period toggle: the last 30 days or 26 weeks.
- **Job page**: per lane run and stage trends, branches, and a stage grid of every stored run.
- **Delivery flows**: lead time across jobs (e.g. merged → verified → published), linking runs by upstream
  cause, a URL in a parameter, or a URL in a commit message; wait vs run time per step; chain status
  (delivered, failed, in progress, stopped).
- **Alerts**: red streak, success rate, duration regression and flakiness, with warning and critical
  thresholds per view and lane; a message to Mattermost only when the state changes, and on recovery.
  Credentials: username/password, token, or incoming webhook.
- **Prometheus** `/ci-stability/metrics`: run counters, success ratio, duration quantiles, stage metrics,
  alerts and flow lead times; only the jobs the scraping user can read.
- **Configuration**: Manage Jenkins → System, Configuration as Code (`unclassified: ciStability:`), and
  YAML export/import from the dashboard when the configuration-as-code plugin is installed.

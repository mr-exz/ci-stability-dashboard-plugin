# CI Stability Dashboard

How stable and how fast is your CI, week over week? This Jenkins plugin records every run of the jobs you
choose, with its Pipeline stages, into a local SQLite store, and turns them into:

- a **dashboard** of success rate, durations and flakiness per job and branch lane, over days or weeks;
- **delivery lead times** across jobs (*merged → verified → published*);
- **chat alerts** when a job turns red, slow or flaky, and when it recovers;
- **Prometheus metrics** for your own Grafana dashboards and alerting.

The plugin keeps its own history, so trends outlive the build discarder: months of statistics without
keeping months of builds.

## Contents

- [Features](#features)
- [Requirements](#requirements)
- [Getting started](#getting-started)
- [Configuration](#configuration)
- [Delivery flows](#delivery-flows)
- [Summary](#summary)
- [Pull requests and tasks](#pull-requests-and-tasks)
- [Alerts](#alerts)
- [Prometheus](#prometheus)
- [Store](#store)
- [Permissions](#permissions)
- [Development](#development)
- [CI and releases](#ci-and-releases)
- [Changelog and license](#changelog-and-license)

## Features

- **Overview** at `/ci-stability/` (*CI Stability* in the side panel). A header with one status line (runs
  stored, last update, last recalculation, last read of pull requests, last import), the period, and tabs:
  - **Jobs**: per view, KPI tiles for the period against the one before; per lane, charts with exact values
    (or a table): runs, success rate, mean / median / p90 duration, flaky revisions; delivery flows;
  - **Pull requests** (with `bitbucket:`): see [Pull requests and tasks](#pull-requests-and-tasks);
  - **Queue**: why builds wait: *for an agent* (ready, no free executor for the label: a capacity problem) or
    *blocked* (by design: no concurrent builds, throttled). Builds waiting and the longest wait per minute,
    queued against started (how fast the queue is worked off), how long builds waited for an agent (under 1m to
    15m and more), agent waits per label (median, p90, longest,
    total, busiest hour: where agents are short), and the longest waits with their build, label and reason.
  - **Alerts**: the active alerts, each with a chart of what it measures against its warning and critical
    thresholds; the alerts fired in the period (warning, critical, recovered), each with its chart. The tab is
    marked when any is active.
  - **Activity** (administrators): recalculations, reads of pull requests, alerts sent, imports and
    configuration problems, newest first; kept in memory since Jenkins started (the newest 1000).
  - **Lifecycle** (with delivery flows): the recent chains as a list of processes; the selected one as a
    [pyramid](#pyramid) (a tier per step, a box per stage of its run, or the tiers and boxes you configure), with
    its steps, links and stage times; *Process details*: its stages as a timeline, the failed build with the part
    of its console log around the last error (while Jenkins keeps the build), each stage against the period's
    median and p90. *Live* refreshes it. A running process whose next build sits in the Jenkins queue is listed
    as *In queue*, with how long and how many builds of that job are queued before it. Every build, pull request
    and step is a link; each step shows when its build started and ended, each box when it ended (in the viewer's
    time zone, UTC on hover); under a tier's boxes, [what its builds produced](#what-a-build-produced) (packages,
    an image); the search finds a process by component, build number, pull request, commit or a produced package.
  - **Statistics** (with delivery flows): per flow, tiles against the period before, how the time of each stage
    spreads (median, p90, mean, slowest), the time to the last step per day or week, how often each stage passes,
    the stages that fail most, and the queue of the step whose builds wait longest in the Jenkins queue (what
    waits now, and the waits of the period by length).
  - **Summary** (with delivery flows): a summary of each flow for people outside the team, see
    [Summary](#summary).
- **Period** (one setting for Builds, Pull requests and the job pages, remembered per browser): this week, this month, 7 days (default),
  2 weeks, 30 days (daily columns, UTC), 3 months, 6 months, a year (weekly columns, from Monday). KPIs compare
  it with the period before: the week, the month, the same number of days.
- **Job page** (click a row): per lane the run trend (by day, or *each run* as a point: start time, duration,
  result; a click opens the build), per-stage trends, the branches, and a stage grid of
  every stored run, runs Jenkins already deleted included, linking into Jenkins. Click a chart's day or week
  to list its runs (on a stage chart: that stage's executions and times), each linking to the build at its
  stages (Pipeline Graph View) or marked *deleted*. A click on an overview chart opens this page that way.
- **Job types**: multibranch projects, whose branches and pull requests split into lanes (Main, Release, PR,
  Dev by default), and plain jobs.
- **JSON**: `stats.json` and `job.json?project=…` serve the same models.

A label that names a statistic is underlined with dots and explains it on hover: *median* (half of the times are
shorter, half longer: the typical time), *p90* (9 of 10 are shorter: how slow the slow ones are), *mean* (the
average, pulled up by a few slow ones), *success rate*, *flaky*.

Durations count successful runs only (time to pass) and always show their `n`. `—` means no recorded history
for that period; *italic / faded* means a partial period (runs discarded before they were recorded).

## Requirements

- Jenkins 2.541.1 or newer.
- Pipeline jobs for stage data (through the Pipeline Stage View REST API); other jobs are recorded without
  stages.
- Optional: [Configuration as Code](https://plugins.jenkins.io/configuration-as-code/), for the YAML export
  and import on the dashboard.
- The store uses [sqlite-jdbc](https://github.com/xerial/sqlite-jdbc), bundled with the plugin, with native
  libraries for Linux, macOS and Windows on x86-64 and ARM64.

## Getting started

1. Install the plugin from Manage Jenkins → Plugins, or upload the `.hpi` of a
   [GitHub release](https://github.com/mr-exz/ci-stability-dashboard-plugin/releases) through Manage Jenkins →
   Plugins → Advanced settings → Deploy plugin.
2. In Manage Jenkins → System → **CI Stability**, add a **view**: a name and a regex of the jobs, for example
   `components/(?<name>.+)-build`. The named group `name` becomes the row label.
3. On the dashboard, choose **Manage ▾ → Recalculate from Jenkins** to load the runs Jenkins still keeps. From then on,
   every finished run is recorded when it completes.
4. Optional: add a Mattermost **connection** and a `notify` target to the view for alerts, and **delivery
   flows** for lead times.

The same with Configuration as Code:

```yaml
unclassified:
  ciStability:
    views:
      - name: "Components"
        jobs: 'components/(?<name>.+)-build'
```

A complete example with connections, lanes, alert rules and a flow:
[`docs/example-casc.yml`](docs/example-casc.yml).

## Configuration

Three interchangeable ways, all the same `unclassified: ciStability:` YAML:

- **UI**: Manage Jenkins → System → CI Stability (*Manage ▾ → Configure* on the dashboard).
- **Export / import on the dashboard** (administrators, needs configuration-as-code):
  - *Manage ▾ → Export → Configuration (YAML)* downloads `ci-stability.yml`;
  - *Manage ▾ → Import → Configuration (YAML)* takes a file or pasted text (the full form or just `ciStability:`),
    replaces this plugin's configuration and saves it.

  Nothing else in Jenkins is touched: a document with other settings is refused, and a broken one leaves the
  old configuration in place.
- **JCasC**: put the file among the instance's `CASC_JENKINS_CONFIG` files. It is applied at every startup, so
  it then wins over UI edits and imports.

What you configure:

- **Connections**: chat services, referred to by id: Mattermost, or a generic HTTP POST; other services can be
  added as further `Notifier` implementations. A Mattermost connection uses a Jenkins credential:
  - *Username with password*: logs in through the Mattermost API and posts as that user;
  - *Secret text* holding a token: a bot or personal access token;
  - *Secret text* holding a URL: an incoming webhook.

  **HTTP POST** (`http`) is a generic connection for anything that takes `POST {"text": "…"}`: a proxy or
  relay in front of a chat service, a webhook receiver. Its URL may hold `{team}` and `{channel}`; an optional
  credential is sent as HTTP Basic authentication (*Username with password*) or a Bearer token (*Secret text*),
  and the message field can be renamed.

  Vault-backed credentials work like any other. **Send test message** checks the setup.
- **Views**: one block on the dashboard each.
  - `jobs`: regex on the full name of multibranch projects or plain jobs; `(?<name>…)` gives the row label.
  - `lanes`: how branch runs split, first match wins. Default: Main `master|main`, Release
    `release/.*|releases/.*|support/.*`, PR, and Dev for the rest. A plain job has one lane, `all`.
  - `alerts`: which lanes are watched, and the [rules](#alerts).
  - `notify`: connection id and channel per target.
- **Delivery flows**: see below.

### Tabs

The tabs are *Lifecycle, Statistics, Summary, Jobs, Pull requests, Queue, Alerts, Activity*. `tabs:` (System form
*Tab names and order*) renames them and puts them in another order; a tab that has nothing to show (no delivery
flow, no pull requests, not an administrator) is left out whatever is set.

```yaml
unclassified:
  ciStability:
    tabs:
      lifecycle: "Pyramid"            # any of: lifecycle, statistics, summary, jobs, pullRequests, queue, alerts, activity
      summary: "Report"
      order: "jobs, lifecycle"        # these first; the ones not named follow in the default order
```

## Delivery flows

Lead time across jobs, for example *merged on main → verified on a test environment → image published*.

A flow is a list of ordered steps, each with:

- `jobs`: a regex;
- `branches`: for multibranch jobs (default `master|main`);
- `linkBy`: how a run of this step is tied to a run of the previous step, from what any Jenkins records:
  - `upstream`: started by it (`build job:`, *Build other projects*, parameterized trigger);
  - `parameter`: a string parameter holds its URL (e.g. `SOURCE_URL`);
  - `changelog`: a commit message in the run's changes mentions its URL (e.g. a bot that merges after a test
    run).

A chain starts at a first-step run. The lead time to a step runs from that run's start to the step's first
successful end; per step it splits into *wait* (queue, approvals) and *run*. A chain is delivered, failed at a
step, in progress, or stopped (nothing went on for a day). Chains are counted from the first one that ever got
linked, so history from before the later jobs existed is not reported as stopped.

The store holds finished runs only. For a chain in progress the Lifecycle tab also asks Jenkins what its next
step is doing now: a build of that step's jobs **in the queue** (a job that takes one build at a time works its
queue off one by one) or **running**, tied to the chain by the step's `upstream` / `parameter` links (a running
one also by `changelog`). In the queue: since when, how many builds of the job were queued before it, and
Jenkins' reason. Neither: *no build of this step is queued or running for it yet*. A build that has started and
waits inside its Pipeline (a `lock`, an `input`) is running for Jenkins, and is shown so.

### Links and search

The address follows what is shown: `.../ci-stability/#tab=lifecycle&process=api-78` opens the Lifecycle tab with
that process selected (the row and the number of its first build), so a process can be sent as a link.

The Lifecycle search takes a part of a component, a build (`api #78`), a pull request (`PR-7`, `PR_7`, its title
or source branch), a commit, or the name of something a build [produced](#what-a-build-produced) (an rpm, an
image). `a + b` finds what has `a` or `b`. A version that ends with a commit or a pull
request (`1.4.0-12.ab12cd3`, `PR_7.9f8e7d6`) is found by that commit or pull request, so an id a chat message
carries (`1.4.0-12.ab12cd3 + PR_7.9f8e7d6`) can be pasted whole.

### Long waits

A step can say how long a change may wait for it. A longer wait is orange and highlighted in the Lifecycle tab:
the "waited 6h 40m" between two tiers of the pyramid and the time in the Jenkins queue.

```yaml
          - name: "Verified"
            jobs: "promote-component"
            waitWarningMinutes: 120          # 2 hours or more waiting for this step: highlighted; 0 (default): never
```

The wait is from the end of the previous step's build to the start of this step's, or, for a process that
still waits, until now. The first step has no wait. It only colours the tab: no alert is sent.

### The pull request of a later step

A delivery may open a pull request of its own in another repository (a component release that updates the
image's package list) and merge it. With [pull requests](#pull-requests-and-tasks) collected for that repository's job, the
Lifecycle tab shows it next to the component's pull request: in the pyramid tier of the step that opened it, in
the header and the side panel, and the search finds it. A pull request is always followed by its branches
(`dev/api-1.0.0-78.ab12cd3 → master`), or its title when the branch is not known. Nothing is configured; it is the pull request

- whose merge commit a later step's run built, or
- whose build is linked with a run of the process: by it, to it, or by a run that also links to that run (a test
  run the step started, with the pull request's build as a parameter).

### Changes that do not come through the flow

A flow starts at its first step. What is changed directly where it ends (a pull request of the image itself,
not a component promoted into it) is a second flow whose first step is that job, with
`skipRunsOfOtherFlows: true` (*Only its own runs*): a run that continues a chain of another flow (a run of a
later step of that flow, linked to its step before) starts no chain of this one.

```yaml
- name: "Image change"
  skipRunsOfOtherFlows: true          # the master image builds a promotion merged stay in "Component to image"
  steps:
    - name: "Merged & built"
      jobs: "image-build"
      branches: "master"
```

Its processes are in the same Lifecycle list, with the image's pull request (its builds, when it was merged)
above the master build.

### What a build produced

The Lifecycle tab lists under a tier what its builds produced: `Produced rpm ×2 · by Publish RPM ·
api-1.4.0-12.ab12cd3.x86_64.rpm …`, and the search finds a process by such a name ("which build made this
image"). The Summary tab lists the delivered changes of the period with it (*What was delivered*). It is stored
with the run, so it stays after Jenkins deletes the build. Three sources, a name listed once:

- **The build says it**, with the `ciStabilityProduced` Pipeline step:

  ```groovy
  ciStabilityProduced kind: 'rpm', names: ['api-1.4.0-12.ab12cd3.x86_64.rpm', 'api-stand-1.4.0-12.ab12cd3.x86_64.rpm'],
                      url: 'https://artifactory.example.com/ui/repos/tree/General/rpm/main/x86_64/'
  ciStabilityProduced kind: 'image', name: 'os-1.4.0-212-x86_64.img', url: 'https://…/os-1.4.0-212-x86_64.img'
  ```

  `kind` is free text (the heading), `name` or `names` what was produced, `url` (optional, http or https) where
  it is: the names link there. The stage the step runs in is noted: the names are listed in the tier of the box
  that has that stage, "by" that box. The step only notes names with the build: it uploads nothing, and never
  fails the build (a call without a name is skipped with a line in the log). The same name twice (a retry) is
  kept once; a build keeps up to 200 names.

  Put it where the upload is, once: a shared library's publish function covers every job that calls it. For a
  library that must also work where this plugin is not installed (or is older than 18.10.0):

  ```groovy
  try {
      ciStabilityProduced kind: 'rpm', names: rpmFiles, url: repoUrl
  } catch (NoSuchMethodError e) {
      echo 'ciStabilityProduced: no such step here, skipped'
  }
  ```

- **Archived artifacts**, with nothing in the Jenkinsfile: the files a build archived (`archiveArtifacts`) that
  are packages or images by their name (`.rpm .deb .apk .jar .war .ear .hpi .whl .nupkg .gem`; `.img .qcow2 .iso
  .raw .vmdk .ova .vhd .vhdx` as *image*), linked to the archived file. Without a stage: listed in the first tier
  of their build.

- **The console log**, per flow step, with nothing in the Jenkinsfile either: a regex looked for in each line of
  the log of the step's runs. The name is its group `(?<name>…)`, else its first group, else the whole match.

  ```yaml
          - name: "Merged & built"
            jobs: 'components/(?<name>.+)-build'
            producedLog: 'upload \S*?(?<name>[^/\s]+\.rpm) ->'   # "[publish] upload a/b/api-1.4.0-12.x86_64.rpm -> repo/"
            producedKind: "rpm"                                  # the heading; empty: artifact
  ```

  The log is read once, when the run ends (the first 32 MB; a line is cut at 2000 characters). No stage and no
  link: listed in the first tier of the build. This is the way for builds Jenkins already has: after the regex
  is set, *Recalculate from Jenkins* reads their logs.

Runs recorded before 18.10.0 have nothing; *Manage ▾ → Recalculate from Jenkins* reads it from the builds
Jenkins still keeps (their archived artifacts and logs; a step they did not run says nothing).

### What a run's result means

A run ends with SUCCESS, UNSTABLE, FAILURE, NOT_BUILT or ABORTED. For a chain each of them means one of three
things, per flow:

| Meaning | The run… | Default |
|---|---|---|
| `passed` | passes its step: the chain goes on, the change can be delivered | SUCCESS |
| `failed` | fails its step: the change is not delivered | UNSTABLE, FAILURE |
| `ignored` | does not count, as if it had not run (a cancelled build is not a failed delivery) | ABORTED, NOT_BUILT |

```yaml
    flows:
      - name: "Component to image"
        passed: "SUCCESS, UNSTABLE"     # an unstable build still delivers
        failed: "FAILURE, ABORTED"      # here a cancelled build counts as failed
        ignored: "NOT_BUILT"
```

A result that is not named keeps its default; SUCCESS always passes; one named twice: `passed` wins, then
`failed`. The Lifecycle tab draws a build by its own result whatever it means: green passed, orange unstable, red
failed, grey aborted; a delivered change with an unstable build is listed as *Unstable*.

### Pyramid

Above the first step the tab draws a tier with the builds of the chain's pull request, "Pull request
validation"; `pullRequestTitle: "..."` on the flow gives it another title.

The **Lifecycle** tab draws a chain as a pyramid. Without configuration: a tier per step, a box per stage of the
step's run (stages of a few seconds folded into one box). With `pyramid:` on a flow you name the tiers and say
what each box stands for:

```yaml
    flows:
      - name: "Component to image"
        steps: [...]
        pyramid:
          - title: "PR checks"
            boxes:
              - name: "Build image"          # what the box says
                step: "Verified"             # the flow's step whose run it shows
                stages: "Build image|image-build"   # regex on the stage name: these stages are this box
              - name: "Container tests"
                step: "Verified"
                stages: "Container tests|Smoke tests"
                parallel: true               # drawn as running beside the boxes before it
          - title: "Regression"
            planned: true                    # drawn dashed: it does not run yet
            boxes:
              - name: "Hardware tests"       # no step: nothing behind it
```

- A box failed when one of its stages failed; its time is the sum of its stages; without `stages` it is the
  whole run of the step. A box whose stages did not run is *not reached*; one whose stages the run's pipeline does
  not have at all (the pipeline changed) is struck through and left out of the timeline.
- The same boxes are the timeline and the statistics (median, p90 of the box's time over the period) of
  *Process details*.

## Summary

The **Summary** tab turns each delivery flow into one page you can show to someone outside the team. It follows
the dashboard's period and compares it with the period before.

- **Verdict**: how many changes reached the last step, against the period before, and how long a delivered
  change takes (median).
- **Tiles**: changes delivered (share of the finished ones), changes, time to the last step (median, slowest
  10%), and build time spent on failed runs.
- **Needs attention**: findings written from the numbers, critical first (see the thresholds below).
- **The steps**: per step, how many of its runs passed and its median time; its stages in pipeline order, with
  their median time and how often each was the first to fail.
- **Where the time goes**: per step, the median wait before it and its run, over delivered changes.
- **Changes per day or week**: delivered, failed, in progress, and the share delivered.
- **Where runs fail**: per step, the first failed stage of each failed run. *No failed stage* means every stage
  passed and the build still failed, so the reason is only in the build log (a test report or a `post`
  step that set the result).
- **By component**: changes, delivered, runs passed, and every run as a dot (oldest first), linked to its build.

A *change* is one run of the flow's first step; it is *delivered* when every step after it passed. *Runs* are
every run of a step for those changes, retries included: a step tried three times for one change is three
runs, one change.

Thresholds (Manage Jenkins → System → CI Stability → *Summary tab settings*, or JCasC `report:`; without the
block every flow is covered with these defaults):

| Setting | Default | Finding |
| --- | --- | --- |
| `flows` | every flow | regex on the flow id: the flows the tab covers |
| `passWarningPercent` / `passCriticalPercent` | 80 / 50 | the flow's delivered share, or a step's passed runs, below this |
| `minRuns` | 5 | fewer runs (or finished changes) in the period: no pass rate finding |
| `streak` | 3 | a component whose last runs failed this many times in a row |
| `neverDelivered` | 3 | a component with this many changes and none delivered (critical) |
| `unexplainedPercent` | 30 | a step whose failed runs show no failed stage this often |
| `fallingPeriods` | 3 | the delivered share falling this many chart columns in a row |

`0` turns a finding off (`streak`, `neverDelivered`, `unexplainedPercent`, `fallingPeriods`).

## Pull requests and tasks

With `bitbucket:` set, a delivery flow also follows each **feature**: a pull request into a first-step project (a
multibranch job built from Bitbucket Server / Data Center), from its task to the flow's last step.

```yaml
unclassified:
  ciStability:
    bitbucket: {}                   # repository and credentials of each project's own Bitbucket branch source
    jira:                           # optional: lead time from the task's creation
      url: "https://jira.example.com"
      credentialsId: "jira-token"   # Secret text (personal access token) or username/password
      keyPattern: '\b(PROJ|TASK)-[1-9][0-9]*\b'
```

Phases of a feature:

| Phase | From → to | Source |
|---|---|---|
| Backlog | task created → first commit | Jira |
| Coding | first commit → pull request opened | Bitbucket |
| Review | opened → merged | Bitbucket |
| first step (e.g. *Merged & built*) | merged → end of the first branch run that built the merge commit | Jenkins |
| each next step | its wait and run in the chain | Jenkins |

- The pull requests of the tracked multibranch projects are read every `refreshMinutes` (15), as far back as
  `lookbackDays` (365); only changed ones are fetched in detail. *Recalculate* reads them again.
- The merge commit (merge, squash or fast-forward) is tied to the first run of the target branch whose revision
  or changelog has it, so builds that take several merges at once count for each of them.
- A pull request's issues are those Bitbucket's Jira integration links to it; without it, the keys in the branch
  name, title and commit messages (`keyPattern`). With `jira:`, keys Jira does not know are dropped.
- Lead time is from the first commit to the last step's success; *from task creation* starts at the task.
- `jira:` is optional. Without it nothing else changes: the Backlog phase and the lead time from the task are
  empty, issue keys are shown as plain text, and the dashboard says what configuring Jira adds.
- The dashboard's **Pull requests** tab shows, per flow, for the period (each compared with the one before): lead time, review,
  coding and branch lifetime KPIs; *where the time goes* (the median of each phase over the delivered features,
  per component); and every feature with its task, pull request, status (*In review · 2d*, *At Verified · 40m*,
  *Failed at Verified*) and a timeline bar, searchable by task, pull request, author, branch or component.
- Who can see a project on the dashboard sees its pull requests and the summaries of their Jira issues.

## Alerts

Six rules per view, and one per delivery flow, each with `enabled` and warning / critical thresholds:

| Rule | Measures |
|---|---|
| Red streak | failed runs in a row on a branch |
| Success rate | passed runs over 7 days, with a minimum number of runs |
| Duration regression | median or p90 of successful runs, last 7 days against the 7 before |
| Flakiness | runs in 7 days that passed on a revision that had failed |
| Build time (`buildTime`, off by default) | the newest finished run of a branch took longer than N minutes (aborted runs skipped) |
| Long running (`longRunning`, off by default) | a build still running, or its stage `stage` (a regex on the stage name), is past N minutes. Checked every minute, so it alerts while the build is stuck; one alert per build, linking to it. Recovers when the stage or build ends, with how long it took (or the build's result) |
| Lead time (`leadTime` on a flow, off by default) | the newest chain of a row took longer than N minutes to the last step; a chain still in progress counts its time so far, so a stuck one alerts before it ends |

A flow's lead time alerts go to the flow's own `notify` targets.

**Build queue** (`queue:`, optional, for the whole Jenkins): checked every minute, alerts go to its own `notify`
targets and show on the Alerts tab for everyone. `reasons` picks which waits count: `agent` (default: ready to
run, no free agent) and / or `blocked` (held by design, e.g. a job without concurrent builds waiting for its
previous build). Messages name the build, its label and the busiest labels.

| Rule | Measures |
|---|---|
| Queue length (`length`, warning 10, critical 30) | builds waiting in the queue |
| Queue wait (`wait`, warning 5, critical 15 minutes) | the longest wait of a queued build; the message names it and why it waits (e.g. no free executor on its label). The quiet period does not count |

`jobs` (a regex on the job full name; for a Pipeline waiting for an agent, its job) limits both to some jobs;
`ignoreJobs` leaves jobs out of the Queue tab and both alerts (noise such as a job started every minute);
`critical: 0` / `criticalMinutes: 0` turns the critical level off.

```yaml
unclassified:
  ciStability:
    queue:
      length: {warning: 10, critical: 30}
      wait: {warningMinutes: 5, criticalMinutes: 15}
      reasons: "agent"
      notify:
        - connection: "acme-mattermost"
          channel: "ci-alerts"
```

For example, a slow environment creation to the support channel of the platform it runs on:

```yaml
    views:
      - name: "Staging"
        jobs: "staging/vm-create"
        alerts:
          lanes: "all"
          redStreak: {enabled: false}
          successRate: {enabled: false}
          durationRegression: {enabled: false}
          flakiness: {enabled: false}
          longRunning: {enabled: true, stage: "Create environment", warningMinutes: 30, criticalMinutes: 60}
        notify:
          - connection: "acme-mattermost"
            channel: "ci-support"
```

Alerts are evaluated after every recorded run (debounced) and hourly. A message goes out only when an alert
changes state (OK → WARNING → CRITICAL, and RECOVERED), never again while it holds. The first evaluation on a
store records the states silently, so installing or importing does not flood the channel. Turning a rule off
clears its alerts silently.

## Prometheus

`/ci-stability/metrics` (the *Prometheus metrics* button). Scrape it with a user and an API token; it includes
only the jobs that user can read.

| Metric | Meaning |
|---|---|
| `ci_stability_runs_total` | recorded runs (counter) |
| `ci_stability_success_ratio` | success ratio, last 7 days |
| `ci_stability_duration_seconds{quantile}` | run duration, last 7 days |
| `ci_stability_flaky_revisions` | flaky revisions, last 7 days |
| `ci_stability_last_run_success` | 1 when the last run passed |
| `ci_stability_stage_duration_seconds{stage,quantile}` | stage duration |
| `ci_stability_stage_failures` | stage failures |
| `ci_stability_alert` | active alerts |
| `ci_stability_flow_lead_time_seconds{flow,step,quantile}` | delivery lead time |
| `ci_stability_flow_chains{status}` | chains per status |

Labels: `view`, `row`, `lane`, and `flow`, `step`, `stage`, `rule`, `level` where they apply.

```yaml
scrape_configs:
  - job_name: jenkins-ci-stability
    metrics_path: /ci-stability/metrics
    scheme: https
    basic_auth:
      username: prometheus
      password: <API token>
    static_configs:
      - targets: [jenkins.example.com]
```

## Store

`$JENKINS_HOME/ci-stability/stats.db` holds runs, stages, links between runs, pull requests, the queue history,
and alert state and history. sqlite-jdbc
unpacks its native library into `$JENKINS_HOME/ci-stability/native`.

- **Manage ▾ → Recalculate from Jenkins** re-reads every run Jenkins still keeps for the tracked jobs; stored
  runs that Jenkins already deleted are kept.
- **Manage ▾ → Rebuild store…** starts over with a new file (for a damaged store, or one another tool made):
  the current file is kept as `stats-before-rebuild-<UTC time>.db`, then runs are recalculated and pull requests
  read again. Builds Jenkins already deleted, the queue history and the alert history start empty; *Manage ▾ → Import* of
  the kept file merges them back.
- **Manage ▾ → Export → Database (SQLite)** downloads a consistent snapshot. **Manage ▾ → Import → Database** merges one in: each
  imported run replaces the same run here, and nothing is deleted. Use it to move the history to another
  instance or to a local development Jenkins (`make import DB=…`).

## Permissions

| Permission | Allows |
|---|---|
| Overall/Read | the dashboard, job pages, JSON and metrics, showing only the jobs the user can read |
| Overall/Administer | configuring, exporting and importing the configuration and the database, recalculating, rebuilding the store |

## Development

Everything runs in Docker, with no local Java or Maven needed:

```sh
make build    # format, compile, test, SpotBugs -> target/ci-stability-dashboard.hpi
make run      # local Jenkins: http://localhost:8080/jenkins/ci-stability/
make help     # all targets
```

To try a change on the data of a running instance, start the local Jenkins with that instance's store and
configuration:

```sh
JENKINS_USER=me JENKINS_TOKEN=... make fetch URL=https://jenkins.example.com   # or Manage ▾ → Export → Database (SQLite)
make run DB=ci-stability.db CASC=path/to/ci-stability.yml
```

- `DB`: the exported store; it replaces the local one (`work/ci-stability/stats.db`).
- `CASC`: the instance's `unclassified: ciStability:` YAML. The local Jenkins gets a copy without `connections:`
  and `notify:` (`work/casc/ci-stability.yml`), so it evaluates the alerts and posts them nowhere. It is used by
  every later `make run` until `make clean`.
- The jobs themselves do not exist locally: the dashboard shows their stored runs (as for jobs deleted from
  Jenkins), links to builds lead nowhere, and *Recalculate from Jenkins* has nothing to read.

## CI and releases

- **CI** (GitHub Actions, `ci.yml`): build, tests and SpotBugs on every push and pull request; the `.hpi` is
  attached to the run. The Jenkins security scan runs alongside.
  After hosting, ci.jenkins.io builds pull requests too (`Jenkinsfile`, Linux and Windows).
- **Releases**: versions are plain `x.y.z`, written only as the top `## x.y.z` heading of `CHANGELOG.md`
  (`make version` prints it; make and the workflows pass it to Maven as `-Drevision`). A push to main with a
  version that is not released yet is released on
  [GitHub Releases](https://github.com/mr-exz/ci-stability-dashboard-plugin/releases) (tag `x.y.z`, the `.hpi`
  attached); any other push does nothing.
  - Release notes are only the `## x.y.z` section of [`CHANGELOG.md`](CHANGELOG.md), up to the previous
    version's section. Nothing is committed back to main.
  - Until hosting, `release.yml` publishes to GitHub Releases with the `.hpi` attached.
  - After hosting in the `jenkinsci` organization, `cd.yaml` takes over and publishes to the Jenkins update
    center; `release.yml` turns itself off there. `cd.yaml` releases only pull requests with a label such as
    `enhancement`, `bug` or `dependencies`, so from then on pull requests need one. Note: `cd.yaml` needs the
    JEP-229 version scheme (`<commit count>.v<hash>`); with plain `x.y.z`, release to the update center the
    classic way instead (`mvn release:prepare release:perform`).
  - A plain `mvn` without `-Drevision` builds `0.0.0-SNAPSHOT`; `make` always passes the version.

## Changelog and license

Changes: [`CHANGELOG.md`](CHANGELOG.md) and
[GitHub Releases](https://github.com/mr-exz/ci-stability-dashboard-plugin/releases). Licensed under the [MIT License](LICENSE).

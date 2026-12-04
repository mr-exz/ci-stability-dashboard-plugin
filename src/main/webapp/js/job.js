/*
 * CI Stability job page: /ci-stability/job?project=<full name>. Renders job.json: per lane (Main, Release,
 * PR, Dev, or All runs for a plain job) the KPI tiles, run trend, per-stage trends (charts with exact values,
 * or a table), branches, and a stage grid of every stored run with links into Jenkins.
 * No inline script (CSP); text goes through textContent, tooltip HTML through esc().
 */
(function () {
  "use strict";

  var PAGE = 100; // runs shown per "show more"

  // --- formatting (same rules as the overview) ---------------------------

  function fmtInt(v) {
    return v == null ? "–" : String(v);
  }
  function fmtPct(v) {
    return v == null ? "–" : (v * 100).toFixed(v === 1 ? 0 : 1) + "%";
  }
  function fmtDur(ms) {
    if (ms == null) return "–";
    var s = Math.round(ms / 1000);
    if (s < 60) return s + "s";
    var m = Math.floor(s / 60);
    if (m < 60) return m + "m " + pad(s % 60) + "s";
    return Math.floor(m / 60) + "h " + pad(m % 60) + "m";
  }
  function pad(n) {
    return (n < 10 ? "0" : "") + n;
  }
  function fmtTime(ms) {
    if (ms == null) return "—";
    return new Date(ms).toISOString().replace("T", " ").replace(/:\d\d\.\d+Z$/, " UTC");
  }
  var WEEKDAY = ["Su", "Mo", "Tu", "We", "Th", "Fr", "Sa"];
  function colLabel(c) {
    var md = c.start.slice(5);
    if (!c.daily) return "W " + md;
    return WEEKDAY[new Date(c.start + "T00:00:00Z").getUTCDay()] + " " + md;
  }
  function colTitle(c) {
    return c.daily ? "Day " + c.start + " (UTC)" : "Week starting Monday " + c.start + " (UTC)";
  }
  function esc(s) {
    return String(s).replace(/[&<>"']/g, function (ch) {
      return { "&": "&amp;", "<": "&lt;", ">": "&gt;", '"': "&quot;", "'": "&#39;" }[ch];
    });
  }

  // --- DOM / prefs ------------------------------------------------------

  function el(tag, cls, text) {
    var e = document.createElement(tag);
    if (cls) e.className = cls;
    if (text != null) e.textContent = text;
    return e;
  }
  function cssVar(name, fallback) {
    var v = getComputedStyle(document.body).getPropertyValue(name);
    return v && v.trim() ? v.trim() : fallback;
  }
  function loadPref(key, fallback) {
    try {
      return window.localStorage.getItem("ci-stability." + key) || fallback;
    } catch (e) {
      return fallback;
    }
  }
  function savePref(key, value) {
    try {
      window.localStorage.setItem("ci-stability." + key, value);
    } catch (e) {
      /* not remembered */
    }
  }
  function tabs(bar, items, current, label, onPick) {
    bar.textContent = "";
    items.forEach(function (it) {
      var b = el("button", "jenkins-button jenkins-button--tertiary cis-tab", label(it));
      b.type = "button";
      if (it === current) b.classList.add("cis-tab--active");
      b.addEventListener("click", function () { onPick(it); });
      bar.appendChild(b);
    });
  }

  // --- Jenkins links ----------------------------------------------------

  /** Job URL from a full name: each segment as Jenkins encodes it (branch items are already %2F-encoded). */
  function jobUrl(root, fullName) {
    return root + "/job/" + fullName.split("/").map(encodeURIComponent).join("/job/") + "/";
  }

  // --- metrics ----------------------------------------------------------

  var RUN_METRICS = [
    { id: "runs", label: "Runs", fmt: fmtInt, chart: "bar", get: function (c) { return c.runs; } },
    { id: "rate", label: "Success rate", fmt: fmtPct, chart: "line", get: function (c) { return c.rate; } },
    { id: "median", label: "Median", fmt: fmtDur, chart: "line", get: function (c) { return c.median; } },
    { id: "p90", label: "p90", fmt: fmtDur, chart: "line", get: function (c) { return c.p90; } },
    { id: "flaky", label: "Flaky", fmt: fmtInt, chart: "bar", get: function (c) { return c.flaky; } },
  ];
  var STAGE_METRICS = [
    { id: "median", label: "Median", fmt: fmtDur, chart: "line", get: function (c) { return c.median; } },
    { id: "p90", label: "p90", fmt: fmtDur, chart: "line", get: function (c) { return c.p90; } },
    { id: "mean", label: "Mean", fmt: fmtDur, chart: "line", get: function (c) { return c.mean; } },
    { id: "failures", label: "Failures", fmt: fmtInt, chart: "bar", get: function (c) { return c.failed + c.unstable; } },
    { id: "rate", label: "Success rate", fmt: fmtPct, chart: "line", get: function (c) { return c.rate; } },
    { id: "runs", label: "Executions", fmt: fmtInt, chart: "bar", get: function (c) { return c.runs; } },
  ];

  function plotted(cell, metric) {
    if (!cell) return null;
    var v = metric.get(cell);
    if (v == null) return null;
    if (metric.fmt === fmtDur) return Math.round((v / 60000) * 100) / 100;
    if (metric.fmt === fmtPct) return Math.round(v * 1000) / 10;
    return v;
  }

  function cellTitle(cell) {
    if (!cell) return "No data: before the recorded history of this lane.";
    var t = cell.runs + " runs: " + cell.ok + " ok, " + cell.failed + " failed, " + cell.unstable +
      " unstable, " + cell.aborted + " aborted · durations over " + cell.n + " successful";
    if (cell.state === "partial") t += " · PARTIAL: some runs of this period were not recorded";
    return t;
  }

  // --- charts -----------------------------------------------------------

  /** Clicks anywhere in a chart's column: onPick(column index). */
  function onColumnClick(c, onPick) {
    if (!onPick) return;
    c.getZr().on("click", function (e) {
      var pt = [e.offsetX, e.offsetY];
      if (!c.containPixel("grid", pt)) return;
      var idx = c.convertFromPixel({ xAxisIndex: 0, yAxisIndex: 0 }, pt)[0];
      if (idx != null && idx >= 0) onPick(Math.round(idx));
    });
    c.getZr().on("mousemove", function (e) {
      c.getZr().setCursorStyle(c.containPixel("grid", [e.offsetX, e.offsetY]) ? "pointer" : "default");
    });
  }

  function chart(box, model, name, cells, metric, onPick) {
    var text = cssVar("--text-color", "#333");
    var grid = cssVar("--light-grey", "#ddd");
    var unit = metric.fmt === fmtDur ? "min" : metric.fmt === fmtPct ? "%" : "";
    var c = echarts.init(box);
    c.setOption({
      animation: false,
      textStyle: { color: text },
      tooltip: {
        trigger: "axis",
        confine: true,
        formatter: function (params) {
          if (!params.length) return "";
          var p = params[0];
          var cell = p.data && p.data.cell;
          var lines = ["<b>" + esc(colTitle(model.columns[p.dataIndex])) + "</b>"];
          lines.push(esc(name) + ": <b>" + esc(cell ? metric.fmt(metric.get(cell)) : "no data") + "</b>");
          if (cell) lines.push("<span style='opacity:.7'>" + esc(cellTitle(cell)) + "</span>");
          if (cell && onPick) lines.push("<span style='opacity:.7'>Click: the runs of this period</span>");
          return lines.join("<br/>");
        },
      },
      grid: { left: 44, right: 12, top: 22, bottom: 24 },
      xAxis: { type: "category", data: model.columns.map(colLabel), axisLabel: { color: text, hideOverlap: true, fontSize: 10 } },
      yAxis: {
        type: "value",
        name: unit,
        max: metric.fmt === fmtPct ? 100 : null,
        axisLabel: { color: text, fontSize: 10 },
        splitLine: { lineStyle: { color: grid } },
      },
      series: [{
        name: name,
        type: metric.chart,
        connectNulls: true, // a period without runs: the line goes on; the tooltip still says "no runs"
        symbolSize: 5,
        barMaxWidth: 28,
        data: cells.map(function (cell) {
          return { value: plotted(cell, metric), cell: cell, itemStyle: cell && cell.state === "partial" ? { opacity: 0.45 } : undefined };
        }),
        label: {
          show: true,
          position: "top",
          fontSize: 10,
          color: text,
          formatter: function (p) { return p.data && p.data.cell ? metric.fmt(metric.get(p.data.cell)) : ""; },
        },
        labelLayout: { hideOverlap: true },
      }],
    });
    onColumnClick(c, onPick);
    return c;
  }

  // --- the runs of one period (a click on a chart) ------------------------

  var DAY = 86400000;

  /** [from, to) of a column (UTC). */
  function colRange(c) {
    var from = Date.parse(c.start + "T00:00:00Z");
    return { from: from, to: from + (c.daily ? 1 : 7) * DAY };
  }

  function runUrl(root, r) {
    return jobUrl(root, r.job) + r.number + "/";
  }

  /** A link to the build (or its stages), or "deleted" when Jenkins no longer has it. */
  function runLink(root, model, r, stage) {
    if (r.kept === false) {
      var gone = el("span", "cis-muted", (r.branch ? r.branch + " " : "") + "#" + r.number + " (deleted)");
      gone.title = "Jenkins no longer keeps this build: only its stored numbers remain";
      return gone;
    }
    var a = el("a", "cis-job-link", (r.branch ? r.branch + " " : "") + "#" + r.number);
    a.href = runUrl(root, r) + (stage && model.stage_page ? model.stage_page : "");
    a.target = "_blank";
    a.rel = "noopener";
    a.title = stage
      ? (model.stage_page ? "Open the stages of this build (Pipeline Graph View): " + stage : "Open the build")
      : "Open the build";
    return a;
  }

  var dialog = null;

  function openDialog(title) {
    if (!dialog) {
      dialog = el("dialog", "cis-dialog cis-runs-dialog");
      dialog.addEventListener("click", function (e) { if (e.target === dialog) dialog.close(); });
      document.body.appendChild(dialog);
    }
    dialog.textContent = "";
    var head = el("div", "cis-dialog__head");
    head.appendChild(el("h2", null, title));
    var close = el("button", "jenkins-button jenkins-button--tertiary", "✕");
    close.type = "button";
    close.title = "Close";
    close.addEventListener("click", function () { dialog.close(); });
    head.appendChild(close);
    dialog.appendChild(head);
    var body = el("div", "cis-dialog__part");
    dialog.appendChild(body);
    if (!dialog.open) dialog.showModal();
    return body;
  }

  /** The lane's runs started in [from, to); with a stage, only the runs that ran it, with its time. */
  function showRuns(root, model, lane, range, label, stage) {
    var body = openDialog((stage ? stage : lane.name + " runs") + " · " + label);
    var runs = lane.runs.filter(function (r) { return r.started_ms >= range.from && r.started_ms < range.to; });
    var rows = [];
    runs.forEach(function (r) {
      if (!stage) {
        rows.push({ run: r, status: r.result, ms: r.duration_ms });
        return;
      }
      r.stages.forEach(function (s) {
        if (s.name === stage) rows.push({ run: r, status: s.status, ms: s.duration_ms });
      });
    });
    if (!rows.length) {
      body.appendChild(el("p", "cis-muted", "No listed runs in this period: the page lists the newest runs of the " +
        "period it shows (up to 500)."));
      return;
    }
    var wrap = el("div", "cis-table-wrap");
    var table = el("table", "jenkins-table jenkins-table--small cis-table");
    var hr = el("tr");
    [stage ? "Build (stages)" : "Build", "Started (UTC)", stage ? "Stage" : "Result", stage ? "Stage time" : "Duration"]
      .forEach(function (h) { hr.appendChild(el("th", null, h)); });
    var thead = el("thead");
    thead.appendChild(hr);
    table.appendChild(thead);
    var tbody = el("tbody");
    rows.forEach(function (x) {
      var tr = el("tr");
      var td = el("td");
      td.appendChild(runLink(root, model, x.run, stage));
      tr.appendChild(td);
      tr.appendChild(el("td", "cis-muted", fmtTime(x.run.started_ms)));
      tr.appendChild(el("td", statusClass(x.status), x.status === "NOT_EXECUTED" ? "skipped" : x.status));
      tr.appendChild(el("td", "cis-cell", fmtDur(x.ms)));
      tbody.appendChild(tr);
    });
    table.appendChild(tbody);
    wrap.appendChild(table);
    body.appendChild(wrap);
    var kept = rows.filter(function (x) { return x.run.kept !== false; }).length;
    body.appendChild(el("p", "cis-muted cis-note", rows.length + " " + (stage ? "executions" : "runs") +
      (kept < rows.length ? ", " + (rows.length - kept) + " of them deleted from Jenkins" : "") +
      (stage && !model.stage_page ? ". Install Pipeline Graph View to open a build at its stages." : ".")));
  }

  // --- blocks -----------------------------------------------------------

  function kpiTile(label, cur, prev, fmt, betterLower, note) {
    var tile = el("div", "cis-kpi");
    tile.appendChild(el("div", "cis-kpi__label", label));
    tile.appendChild(el("div", "cis-kpi__value", fmt(cur)));
    var d = el("div", "cis-kpi__delta");
    if (cur != null && prev != null && cur !== prev) {
      var up = cur > prev;
      d.textContent = (up ? "▲ " : "▼ ") + "from " + fmt(prev);
      d.classList.add((betterLower ? !up : up) ? "cis-good" : "cis-bad");
    } else {
      d.textContent = prev == null ? "no data the 7 days before" : "same as the 7 days before";
    }
    tile.appendChild(d);
    if (note) tile.appendChild(el("div", "cis-kpi__note", note));
    return tile;
  }

  function kpis(lane) {
    var c = lane.kpi.current, p = lane.kpi.previous;
    var box = el("div", "cis-kpis");
    box.appendChild(kpiTile("Runs, 7 days", c.runs, p.runs, fmtInt, false));
    box.appendChild(kpiTile("Success rate", c.rate, p.rate, fmtPct, false));
    box.appendChild(kpiTile("Median", c.median, p.median, fmtDur, true, "n=" + c.n + " successful"));
    box.appendChild(kpiTile("p90", c.p90, p.p90, fmtDur, true));
    if (c.flaky != null) box.appendChild(kpiTile("Flaky revisions", c.flaky, p.flaky, fmtInt, true));
    return box;
  }

  function periodTable(model, title, rows, metric) {
    var wrap = el("div", "cis-table-wrap");
    var table = el("table", "jenkins-table jenkins-table--small cis-table");
    var hr = el("tr");
    hr.appendChild(el("th", "cis-sticky", title));
    model.columns.forEach(function (c) {
      var th = el("th", c.daily ? "cis-day" : "cis-week", colLabel(c));
      th.title = colTitle(c);
      hr.appendChild(th);
    });
    var thead = el("thead");
    thead.appendChild(hr);
    table.appendChild(thead);
    var tbody = el("tbody");
    rows.forEach(function (r) {
      var tr = el("tr");
      tr.appendChild(el("th", "cis-sticky", r.name));
      r.cells.forEach(function (cell) {
        var td = el("td", "cis-cell");
        if (!cell) {
          td.textContent = "—";
          td.classList.add("cis-unknown");
        } else {
          td.textContent = metric.fmt(metric.get(cell));
          if (cell.state === "partial") td.classList.add("cis-partial");
          if (metric.id === "failures" && metric.get(cell) > 0) td.classList.add("cis-bad");
        }
        td.title = cellTitle(cell);
        tr.appendChild(td);
      });
      tbody.appendChild(tr);
    });
    table.appendChild(tbody);
    wrap.appendChild(table);
    return wrap;
  }

  function branchesTable(root, lane, onPick) {
    var wrap = el("div", "cis-table-wrap");
    var table = el("table", "jenkins-table jenkins-table--small cis-table");
    var hr = el("tr");
    ["Branch", "Runs", "OK", "Failed", "Success rate", "Median", "p90", "Last run"].forEach(function (h) {
      hr.appendChild(el("th", null, h));
    });
    var thead = el("thead");
    thead.appendChild(hr);
    table.appendChild(thead);
    var tbody = el("tbody");
    lane.branches.forEach(function (b) {
      var tr = el("tr");
      var th = el("th");
      var pick = el("a", "cis-job-link", b.branch || b.job);
      pick.href = "#";
      pick.title = "Show only the runs of this branch below";
      pick.addEventListener("click", function (e) { e.preventDefault(); onPick(b.job); });
      th.appendChild(pick);
      tr.appendChild(th);
      [fmtInt(b.runs), fmtInt(b.ok), fmtInt(b.failed + b.unstable), fmtPct(b.rate), fmtDur(b.median), fmtDur(b.p90)].forEach(function (v) {
        tr.appendChild(el("td", "cis-cell", v));
      });
      var last = el("td");
      var a = el("a", statusClass(b.last_result), "#" + b.last_number + " " + b.last_result);
      a.href = jobUrl(root, b.job) + b.last_number + "/";
      last.appendChild(a);
      last.appendChild(el("span", "cis-muted", " " + fmtTime(b.last_started_ms)));
      tr.appendChild(last);
      tbody.appendChild(tr);
    });
    table.appendChild(tbody);
    wrap.appendChild(table);
    return wrap;
  }

  function statusClass(status) {
    switch (status) {
      case "SUCCESS": return "cis-st cis-st--ok";
      case "FAILED":
      case "FAILURE": return "cis-st cis-st--fail";
      case "UNSTABLE": return "cis-st cis-st--unstable";
      case "ABORTED":
      case "NOT_BUILT": return "cis-st cis-st--aborted";
      default: return "cis-st cis-st--skip";
    }
  }

  /** Stage View across every stored run of the lane: one row per run, one column per stage. */
  function runsGrid(root, model, lane, filter) {
    var box = el("div");
    var names = lane.stages.map(function (s) { return s.name; });
    var runs = lane.runs.filter(function (r) {
      if (filter.job && r.job !== filter.job) return false;
      if (filter.result === "failed" && r.result === "SUCCESS") return false;
      return true;
    });
    if (!runs.length) {
      box.appendChild(el("p", "cis-muted", "No runs match."));
      return box;
    }
    var wrap = el("div", "cis-table-wrap");
    var table = el("table", "jenkins-table jenkins-table--small cis-table cis-runs");
    var hr = el("tr");
    ["Run", "Result", "Started (UTC)", "Duration"].forEach(function (h, i) {
      hr.appendChild(el("th", i === 0 ? "cis-sticky" : null, h));
    });
    names.forEach(function (n) { hr.appendChild(el("th", "cis-stage-head", n)); });
    var thead = el("thead");
    thead.appendChild(hr);
    table.appendChild(thead);
    var tbody = el("tbody");
    var shown = 0;
    function more() {
      runs.slice(shown, shown + PAGE).forEach(function (r) {
        var tr = el("tr");
        var th = el("th", "cis-sticky");
        th.appendChild(runLink(root, model, r, null));
        tr.appendChild(th);
        tr.appendChild(el("td", statusClass(r.result), r.result));
        tr.appendChild(el("td", "cis-muted", fmtTime(r.started_ms)));
        tr.appendChild(el("td", "cis-cell", fmtDur(r.duration_ms)));
        var byName = {};
        r.stages.forEach(function (s) { if (!byName[s.name]) byName[s.name] = s; });
        names.forEach(function (n) {
          var s = byName[n];
          var text = s ? (s.status === "NOT_EXECUTED" ? "skipped" : fmtDur(s.duration_ms)) : "";
          var td = el("td", "cis-cell " + (s ? statusClass(s.status) : "cis-unknown"));
          if (s && r.kept !== false) {
            var link = el("a", "cis-job-link", text);
            link.href = runUrl(root, r) + (model.stage_page || "");
            link.target = "_blank";
            link.rel = "noopener";
            td.appendChild(link);
          } else {
            td.textContent = text;
          }
          td.title = s ? n + ": " + s.status + " · " + fmtDur(s.duration_ms) + (r.kept === false ? " · build deleted from Jenkins" : "")
            : n + ": not in this run";
          tr.appendChild(td);
        });
        tbody.appendChild(tr);
      });
      shown = Math.min(runs.length, shown + PAGE);
      moreBtn.hidden = shown >= runs.length;
      count.textContent = "Showing " + shown + " of " + runs.length + " runs (newest first).";
    }
    table.appendChild(tbody);
    wrap.appendChild(table);
    var count = el("p", "cis-muted cis-note");
    var moreBtn = el("button", "jenkins-button", "Show more");
    moreBtn.type = "button";
    moreBtn.addEventListener("click", more);
    box.appendChild(count);
    box.appendChild(wrap);
    box.appendChild(moreBtn);
    more();
    return box;
  }

  // --- page -------------------------------------------------------------

  function render(rootEl, model, root) {
    rootEl.textContent = "";
    var head = el("div", "cis-section__head");
    head.appendChild(el("h1", null, model.row));
    head.appendChild(el("span", "cis-muted", model.view_title));
    var open = el("a", "jenkins-button", "Open in Jenkins");
    open.href = jobUrl(root, model.project);
    head.appendChild(open);
    rootEl.appendChild(head);
    rootEl.appendChild(el("p", "cis-muted", model.project + " · updated " + fmtTime(model.generated_ms)));
    var period = el("div", "cis-controls");
    period.appendChild(el("span", "cis-muted", "Period:"));
    var periodBar = el("div", "cis-tabs");
    ["days", "weeks"].forEach(function (k) {
      var b = el("button", "jenkins-button jenkins-button--tertiary cis-tab", k === "weeks" ? "Weeks (26)" : "Days (30)");
      b.type = "button";
      if ((model.schedule === "weeks" ? "weeks" : "days") === k) b.classList.add("cis-tab--active");
      b.addEventListener("click", function () {
        savePref("schedule", k);
        load(rootEl, model.project, root);
      });
      periodBar.appendChild(b);
    });
    period.appendChild(periodBar);
    rootEl.appendChild(period);

    if (!model.lanes.length) {
      rootEl.appendChild(el("p", "cis-muted", "No runs recorded for this job yet."));
      return;
    }

    var keys = model.lanes.map(function (l) { return l.key; });
    var state = {
      lane: keys.indexOf(loadPref("job-lane", keys[0])) >= 0 ? loadPref("job-lane", keys[0]) : keys[0],
      runMetric: RUN_METRICS[0],
      stageMetric: STAGE_METRICS[0],
      stageView: loadPref("job-stage-view", "charts"),
      filter: { job: null, result: "all" },
    };
    var laneBar = el("div", "cis-tabs");
    var body = el("div");
    rootEl.appendChild(laneBar);
    rootEl.appendChild(body);
    var charts = [];
    window.addEventListener("resize", function () { charts.forEach(function (c) { c.resize(); }); });

    function draw() {
      charts.forEach(function (c) { c.dispose(); });
      charts.length = 0;
      body.textContent = "";
      var lane = model.lanes.filter(function (l) { return l.key === state.lane; })[0];
      tabs(laneBar, keys, state.lane, function (k) {
        var l = model.lanes.filter(function (x) { return x.key === k; })[0];
        return l.name + " (" + l.runs.length + ")";
      }, function (k) {
        state.lane = k;
        state.filter = { job: null, result: "all" };
        savePref("job-lane", k);
        draw();
      });
      var hasEcharts = typeof echarts !== "undefined";

      body.appendChild(kpis(lane));

      // runs over time
      body.appendChild(el("h2", null, "Runs"));
      var runTabs = el("div", "cis-tabs");
      body.appendChild(runTabs);
      var runMetrics = RUN_METRICS.filter(function (m) { return m.id !== "flaky" || lane.cells.some(function (c) { return c && c.flaky != null; }); });
      tabs(runTabs, runMetrics, state.runMetric, function (m) { return m.label; }, function (m) { state.runMetric = m; draw(); });
      if (hasEcharts) {
        var rbox = el("div", "cis-chart");
        body.appendChild(rbox);
        charts.push(chart(rbox, model, lane.name, lane.cells, state.runMetric, function (i) {
          var c = model.columns[i];
          if (c) showRuns(root, model, lane, colRange(c), colTitle(c), null);
        }));
      } else {
        body.appendChild(periodTable(model, lane.name, [{ name: "Runs", cells: lane.cells }], state.runMetric));
      }

      // stages
      body.appendChild(el("h2", null, "Stages"));
      if (!lane.stages.length) {
        body.appendChild(el("p", "cis-muted",
          "No stage data: not a Pipeline job, or its runs were recorded before stages were collected (Recalculate on the overview reads them for the runs Jenkins still keeps)."));
      } else {
        var ctl = el("div", "cis-controls");
        var viewTabs = el("div", "cis-tabs");
        var stageTabs = el("div", "cis-tabs");
        ctl.appendChild(viewTabs);
        ctl.appendChild(stageTabs);
        body.appendChild(ctl);
        tabs(viewTabs, ["charts", "table"], state.stageView, function (v) { return v === "charts" ? "Charts" : "Table"; }, function (v) {
          state.stageView = v;
          savePref("job-stage-view", v);
          draw();
        });
        tabs(stageTabs, STAGE_METRICS, state.stageMetric, function (m) { return m.label; }, function (m) { state.stageMetric = m; draw(); });
        if (state.stageView === "charts" && hasEcharts) {
          var grid = el("div", "cis-multiples");
          body.appendChild(grid);
          lane.stages.forEach(function (s) {
            var card = el("div", "cis-mini");
            card.appendChild(el("div", "cis-mini__title", s.name));
            var box = el("div", "cis-mini__chart");
            card.appendChild(box);
            grid.appendChild(card);
            charts.push(chart(box, model, s.name, s.cells, state.stageMetric, function (i) {
              var c = model.columns[i];
              if (c) showRuns(root, model, lane, colRange(c), colTitle(c), s.name);
            }));
          });
        } else {
          body.appendChild(periodTable(model, "Stage", lane.stages, state.stageMetric));
        }
        body.appendChild(el("p", "cis-muted cis-note",
          "Stage durations are over successful executions of the stage; Failures counts failed and unstable executions. Faded points: partial period."));
      }

      // branches
      if (lane.branches.length > 1 || (lane.branches.length === 1 && lane.branches[0].branch)) {
        body.appendChild(el("h2", null, "Branches"));
        body.appendChild(branchesTable(root, lane, function (job) {
          state.filter.job = job;
          draw();
          var runsHead = document.getElementById("cis-runs-head");
          if (runsHead) runsHead.scrollIntoView({ behavior: "smooth" });
        }));
      }

      // every run, with its stages
      var runsHead = el("h2", null, "All runs");
      runsHead.id = "cis-runs-head";
      body.appendChild(runsHead);
      var filters = el("div", "cis-controls cis-filters");
      var branchSel = el("select", "jenkins-select__input");
      var optAll = el("option", null, "All branches");
      optAll.value = "";
      branchSel.appendChild(optAll);
      lane.branches.forEach(function (b) {
        var o = el("option", null, b.branch || b.job);
        o.value = b.job;
        if (b.job === state.filter.job) o.selected = true;
        branchSel.appendChild(o);
      });
      branchSel.addEventListener("change", function () { state.filter.job = branchSel.value || null; draw(); });
      var resultSel = el("select", "jenkins-select__input");
      [["all", "All results"], ["failed", "Not successful"]].forEach(function (p) {
        var o = el("option", null, p[1]);
        o.value = p[0];
        if (p[0] === state.filter.result) o.selected = true;
        resultSel.appendChild(o);
      });
      resultSel.addEventListener("change", function () { state.filter.result = resultSel.value; draw(); });
      if (lane.branches.length > 1) filters.appendChild(branchSel);
      filters.appendChild(resultSel);
      body.appendChild(filters);
      body.appendChild(runsGrid(root, model, lane, state.filter));
    }
    draw();
    // from the overview: job?project=...#lane=<key>&from=<ms>&to=<ms>&label=... opens those runs
    var h = new URLSearchParams(location.hash.substring(1));
    if (h.get("from")) {
      var want = model.lanes.filter(function (l) { return l.key === h.get("lane"); })[0];
      if (want && want.key !== state.lane) {
        state.lane = want.key;
        draw();
      }
      var lane = want || model.lanes.filter(function (l) { return l.key === state.lane; })[0];
      showRuns(root, model, lane, { from: +h.get("from"), to: +h.get("to") }, h.get("label") || "", null);
      history.replaceState(null, "", location.pathname + location.search);
    }
  }

  /** The time axis, shared with the overview: "days" (30) or "weeks" (26). */
  function schedulePref() {
    return loadPref("schedule", "days") === "weeks" ? "weeks" : "days";
  }

  function load(rootEl, project, root) {
    // opened from an overview chart at a period older than the 30 days: the 26 weeks list it
    var from = +new URLSearchParams(location.hash.substring(1)).get("from");
    var schedule = from && from < Date.now() - 29 * DAY ? "weeks" : schedulePref();
    fetch("job.json?project=" + encodeURIComponent(project) + "&schedule=" + schedule, { credentials: "same-origin", headers: { Accept: "application/json" } })
      .then(function (r) {
        if (r.status === 404) throw new Error("this job is not tracked, or you cannot see it");
        if (!r.ok) throw new Error("HTTP " + r.status);
        return r.json();
      })
      .then(function (model) { render(rootEl, model, root); })
      .catch(function (e) {
        rootEl.textContent = "";
        rootEl.appendChild(el("p", "cis-bad", "Cannot load the job: " + e.message));
      });
  }

  document.addEventListener("DOMContentLoaded", function () {
    var rootEl = document.getElementById("cis-job");
    if (!rootEl) return;
    var project = rootEl.getAttribute("data-project");
    var root = rootEl.getAttribute("data-root-url") || "";
    if (!project) {
      rootEl.textContent = "No job given: open this page from the CI Stability overview.";
      return;
    }
    load(rootEl, project, root);
  });
})();

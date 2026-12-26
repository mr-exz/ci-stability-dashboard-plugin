/*
 * CI Stability job page: /ci-stability/job?project=<full name>. Renders job.json: per lane (Main, Release,
 * PR, Dev, or All runs for a plain job) the KPI tiles, run trend, per-stage trends (charts with exact values,
 * or a table), branches, and a stage grid of every stored run with links into Jenkins.
 * No inline script (CSP); text goes through textContent, tooltip HTML through esc().
 */
(function () {
  "use strict";

  var PAGE = 100; // runs shown per "show more"

  // shared with the overview (common.js); the period is the overview's too
  var C = window.CiStability;
  var DAY = C.DAY, fmtInt = C.fmtInt, fmtPct = C.fmtPct, fmtDur = C.fmtDur, fmtTime = C.fmtTime;
  var colLabel = C.colLabel, colTitle = C.colTitle, colRange = C.colRange, esc = C.esc, el = C.el;
  var cssVar = C.cssVar, loadPref = C.loadPref, savePref = C.savePref, tabs = C.tabs;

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
    if (onPick) C.onColumnClick(c, onPick);
    return c;
  }

  // --- every run as a point ------------------------------------------------

  var POINT_MODES = ["day", "run"];

  /** Color of a run result or stage status. */
  function resultColor(status) {
    if (status === "SUCCESS") return cssVar("--success-color", "#1ea64b");
    if (status === "UNSTABLE") return cssVar("--warning-color", "#fe820a");
    if (status === "FAILURE" || status === "FAILED") return cssVar("--error-color", "#cc0003");
    return cssVar("--text-color-secondary", "#999"); // aborted, not built
  }

  /**
   * One point per execution: x when the run started, y how long it (or its stage) took, colored by result. A click
   * opens the build (its stages for a stage chart). {@code points}: [{run, ms, status}].
   */
  function scatter(box, root, model, points, stage) {
    var text = cssVar("--text-color", "#333");
    var grid = cssVar("--light-grey", "#ddd");
    var c = echarts.init(box);
    c.setOption({
      animation: false,
      textStyle: { color: text },
      tooltip: {
        trigger: "item",
        confine: true,
        formatter: function (p) {
          var x = p.data.pt;
          var r = x.run;
          return "<b>" + esc((r.branch ? r.branch + " " : "") + "#" + r.number) + "</b> " + esc(x.status) + "<br/>" +
            esc(fmtTime(r.started_ms)) + "<br/>" + (stage ? esc(stage) + ": " : "") + "<b>" + esc(fmtDur(x.ms)) + "</b>" +
            (r.kept === false ? "<br/>(deleted in Jenkins)" : "<br/>click: open the build");
        },
      },
      grid: { left: 48, right: 16, top: 12, bottom: 24 },
      xAxis: { type: "time", min: model.period.from, max: model.period.to,
        axisLabel: { color: text, fontSize: 10, hideOverlap: true } },
      yAxis: { type: "value", name: "min", axisLabel: { color: text, fontSize: 10 }, splitLine: { lineStyle: { color: grid } } },
      series: [{
        type: "scatter",
        symbolSize: 7,
        data: points.map(function (x) {
          return { value: [x.run.started_ms, Math.round(x.ms / 600) / 100], pt: x, itemStyle: { color: resultColor(x.status) } };
        }),
      }],
    });
    c.on("click", function (p) {
      var r = p.data && p.data.pt && p.data.pt.run;
      if (!r || r.kept === false) return;
      window.open(runUrl(root, r) + (stage && model.stage_page ? model.stage_page : ""), "_blank", "noopener");
    });
    return c;
  }

  // --- the runs of one period (a click on a chart) ------------------------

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

  /** KPI tiles: the period against the one before (the server's window, as on the overview). */
  function kpis(model, lane) {
    var c = lane.kpi.current, p = lane.kpi.previous, b = model.period.before;
    var box = el("div", "cis-kpis");
    box.appendChild(C.kpiTile("Runs", c.runs, p.runs, fmtInt, false, model.period.label, b));
    box.appendChild(C.kpiTile("Success rate", c.rate, p.rate, fmtPct, false, null, b));
    box.appendChild(C.kpiTile("Median", c.median, p.median, fmtDur, true, "n=" + c.n + " successful", b));
    box.appendChild(C.kpiTile("p90", c.p90, p.p90, fmtDur, true, null, b));
    if (c.flaky != null) box.appendChild(C.kpiTile("Flaky revisions", c.flaky, p.flaky, fmtInt, true, null, b));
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
      hr.appendChild(C.annotate(el("th", null, h)));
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
    var period = C.periodBar(model.period, function () { load(rootEl, model.project, root); });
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
      points: POINT_MODES.indexOf(loadPref("job-points", "day")) >= 0 ? loadPref("job-points", "day") : "day",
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

      body.appendChild(kpis(model, lane));

      // runs over time
      body.appendChild(el("h2", null, "Runs"));
      var eachRun = state.points === "run" && hasEcharts;
      var runCtl = el("div", "cis-controls");
      var pointTabs = el("div", "cis-tabs");
      var runTabs = el("div", "cis-tabs");
      runCtl.appendChild(pointTabs);
      runCtl.appendChild(runTabs);
      body.appendChild(runCtl);
      if (hasEcharts) {
        tabs(pointTabs, POINT_MODES, state.points, function (v) { return v === "run" ? "Each run" : "By day"; }, function (v) {
          state.points = v;
          savePref("job-points", v);
          draw();
        });
        pointTabs.title = "By day (or week): the period's numbers per column. Each run: one point per build, its duration, colored by result";
      }
      var runMetrics = RUN_METRICS.filter(function (m) { return m.id !== "flaky" || lane.cells.some(function (c) { return c && c.flaky != null; }); });
      if (!eachRun) {
        tabs(runTabs, runMetrics, state.runMetric, function (m) { return m.label; }, function (m) { state.runMetric = m; draw(); });
      }
      if (eachRun) {
        var ebox = el("div", "cis-chart");
        body.appendChild(ebox);
        charts.push(scatter(ebox, root, model, lane.runs.map(function (r) {
          return { run: r, ms: r.duration_ms, status: r.result };
        }), null));
        body.appendChild(el("p", "cis-muted cis-note", "Every run of the period (" + lane.runs.length +
          (lane.runs.length >= 500 ? ": the newest 500" : "") + "): when it started, how long it took; green passed, red " +
          "failed, orange unstable, grey aborted. Click a point to open the build."));
      } else if (hasEcharts) {
        var rbox = el("div", "cis-chart");
        body.appendChild(rbox);
        charts.push(chart(rbox, model, lane.name, lane.cells, state.runMetric, function (i) {
          var c = model.columns[i];
          if (c) showRuns(root, model, lane, colRange(c), colTitle(c), null);
        }));
      } else {
        body.appendChild(periodTable(model, lane.name, [{ name: "Runs", cells: lane.cells }], state.runMetric));
      }
      var runTerms = eachRun ? [] : C.explain(state.runMetric.label);
      if (runTerms.length) body.appendChild(el("p", "cis-muted cis-note", runTerms.join(" ")));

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
        if (!(eachRun && state.stageView === "charts")) {
          tabs(stageTabs, STAGE_METRICS, state.stageMetric, function (m) { return m.label; }, function (m) { state.stageMetric = m; draw(); });
        }
        if (state.stageView === "charts" && eachRun) {
          var egrid = el("div", "cis-multiples");
          body.appendChild(egrid);
          lane.stages.forEach(function (s) {
            var card = el("div", "cis-mini");
            card.appendChild(el("div", "cis-mini__title", s.name));
            var box = el("div", "cis-mini__chart");
            card.appendChild(box);
            egrid.appendChild(card);
            var pts = [];
            lane.runs.forEach(function (r) {
              r.stages.forEach(function (st) {
                if (st.name === s.name && st.status !== "NOT_EXECUTED") pts.push({ run: r, ms: st.duration_ms, status: st.status });
              });
            });
            charts.push(scatter(box, root, model, pts, s.name));
          });
        } else if (state.stageView === "charts" && hasEcharts) {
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
        var stageTerms = eachRun && state.stageView === "charts" ? [] : C.explain(state.stageMetric.label);
        body.appendChild(el("p", "cis-muted cis-note", stageTerms.concat([
          "Stage durations are over successful executions of the stage; Failures counts failed and unstable executions. Faded points: partial period."]).join(" ")));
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

  function load(rootEl, project, root) {
    fetch("job.json?project=" + encodeURIComponent(project) + "&schedule=" + encodeURIComponent(C.periodKey()), { credentials: "same-origin", headers: { Accept: "application/json" } })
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

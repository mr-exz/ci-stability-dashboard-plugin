/*
 * CI Stability dashboard: renders /ci-stability/stats.json (the server model) into KPI tiles and, per
 * section, either small-multiple charts with exact value labels (one per row) or an overview chart + table.
 * No inline script (CSP); text goes through textContent, tooltip HTML through esc().
 */
(function () {
  "use strict";

  // shared with the job page (common.js); before anything that uses them
  var C = window.CiStability;
  var DAY = C.DAY, fmtInt = C.fmtInt, fmtPct = C.fmtPct, fmtDur = C.fmtDur, fmtTime = C.fmtTime;
  var colLabel = C.colLabel, colTitle = C.colTitle, esc = C.esc, el = C.el, cssVar = C.cssVar;
  var loadPref = C.loadPref, savePref = C.savePref, tabs = C.tabs, onColumnClick = C.onColumnClick;

  var METRICS = [
    { key: "runs", label: "Runs", fmt: fmtInt, chart: "bar" },
    { key: "rate", label: "Success rate", fmt: fmtPct, chart: "line" },
    { key: "median", label: "Median", fmt: fmtDur, chart: "line", success: true },
    { key: "p90", label: "p90", fmt: fmtDur, chart: "line", success: true },
    { key: "mean", label: "Mean", fmt: fmtDur, chart: "line", success: true },
    { key: "flaky", label: "Flaky", fmt: fmtInt, chart: "bar" },
  ];
  var VIEWS = ["charts", "table"];
  var VIEW_LABEL = { charts: "Charts", table: "Table" };
  var WEEKDAY = ["Su", "Mo", "Tu", "We", "Th", "Fr", "Sa"];

  /** The loaded model's period (server: its key, labels, KPI window and the choices). */
  var period = null;

  // --- cells --------------------------------------------------------------

  function cellTitle(cell) {
    if (!cell) return "No data: this period is before the recorded history of the job.";
    if (cell.chains !== undefined) return flowCellTitle(cell);
    var t =
      cell.runs + " runs: " + cell.ok + " ok, " + cell.failed + " failed, " + cell.unstable + " unstable, " +
      cell.aborted + " aborted · durations over " + cell.n + " successful runs";
    if (cell.state === "partial") t += " · PARTIAL: some runs of this period were not recorded";
    return t;
  }

  /** The plotted number: durations in minutes, rates in percent; the label shows the exact formatted value. */
  function seriesValue(cell, metric) {
    if (!cell) return null;
    var v = cell[metric.key];
    if (v == null) return null;
    if (metric.fmt === fmtDur) return Math.round((v / 60000) * 100) / 100;
    if (metric.fmt === fmtPct) return Math.round(v * 1000) / 10;
    return v;
  }

  // --- KPI tiles ----------------------------------------------------------

  function kpiTile(label, cur, prev, fmt, betterLower, note, before) {
    return C.kpiTile(label, cur, prev, fmt, betterLower, note, before || (period && period.before));
  }

  function renderKpis(section) {
    var box = el("div", "cis-kpis");
    section.lanes.forEach(function (laneObj) {
      var k = section.kpi[laneObj.key];
      var c = k.current, p = k.previous;
      var pre = section.lanes.length > 1 ? laneObj.name + " " : "";
      box.appendChild(kpiTile(pre + "runs", c.runs, p.runs, fmtInt, false));
      box.appendChild(kpiTile(pre + "success rate", c.rate, p.rate, fmtPct, false));
      box.appendChild(kpiTile(pre + "median", c.median, p.median, fmtDur, true, "n=" + c.n + " successful"));
      box.appendChild(kpiTile(pre + "p90", c.p90, p.p90, fmtDur, true));
      if (c.flaky != null) box.appendChild(kpiTile(pre + "flaky revisions", c.flaky, p.flaky, fmtInt, true));
    });
    return box;
  }

  // --- charts -------------------------------------------------------------

  function makeSeries(name, cells, metric, opts) {
    var text = cssVar("--text-color", "#333");
    return {
      name: name,
      type: metric.chart,
      stack: opts.stack ? "rows" : undefined,
      connectNulls: true, // a period without runs: the line goes on; the tooltip still says "no runs"
      showSymbol: true,
      symbolSize: 5,
      barMaxWidth: 28,
      lineStyle: opts.bold ? { width: 3, type: "dashed" } : undefined,
      data: cells.map(function (c) {
        return {
          value: seriesValue(c, metric),
          cell: c,
          itemStyle: c && c.state === "partial" ? { opacity: 0.45 } : undefined,
        };
      }),
      label: {
        show: !!opts.labels,
        position: "top",
        fontSize: 10,
        color: text,
        formatter: function (p) {
          return p.data && p.data.cell ? metric.fmt(p.data.cell[metric.key]) : "";
        },
      },
      labelLayout: { hideOverlap: true },
    };
  }

  function tooltip(model, metric) {
    return {
      trigger: "axis",
      confine: true,
      formatter: function (params) {
        if (!params.length) return "";
        var col = model.columns[params[0].dataIndex];
        var lines = ["<b>" + esc(colTitle(col)) + "</b>"];
        params.forEach(function (p) {
          var c = p.data && p.data.cell;
          var v = c ? metric.fmt(c[metric.key]) : "no data";
          var extra = !c ? "" : c.chains !== undefined
            ? " <span style='opacity:.7'>(" + esc(flowCellTitle(c)) + ")</span>"
            : " <span style='opacity:.7'>(" + c.runs + " runs, " + c.ok + " ok, n=" + c.n +
              (c.state === "partial" ? ", partial" : "") + ")</span>";
          lines.push(p.marker + esc(p.seriesName) + ": <b>" + esc(v) + "</b>" + extra);
        });
        return lines.join("<br/>");
      },
    };
  }

  function chartOption(model, metric, series, opts) {
    var text = cssVar("--text-color", "#333");
    var grid = cssVar("--light-grey", "#ddd");
    var unit = metric.fmt === fmtDur ? "min" : metric.fmt === fmtPct ? "%" : "";
    return {
      animation: false,
      textStyle: { color: text },
      tooltip: tooltip(model, metric),
      legend: opts.legend ? { type: "scroll", top: 0, textStyle: { color: text } } : undefined,
      grid: { left: 44, right: 12, top: opts.legend ? 36 : 22, bottom: 24 },
      xAxis: {
        type: "category",
        data: model.columns.map(colLabel),
        axisLabel: { color: text, hideOverlap: true, fontSize: 10 },
      },
      yAxis: {
        type: "value",
        name: unit,
        max: metric.fmt === fmtPct ? 100 : null,
        axisLabel: { color: text, fontSize: 10 },
        splitLine: { lineStyle: { color: grid } },
      },
      series: series,
    };
  }

  /** The job page with the runs of column i open: job?project=...#lane=..&from=..&to=.. */
  function openRuns(model, project, lane, i) {
    var c = model.columns[i];
    if (!c || !project) return;
    var r = C.colRange(c);
    window.location.href = "job?project=" + encodeURIComponent(project) + "#" + new URLSearchParams({
      lane: lane, from: String(r.from), to: String(r.to), label: colTitle(c),
    }).toString();
  }

  /** Charts view: one chart per row (and "All"), every value labelled. */
  function renderMultiples(body, model, section, lane, metric, charts) {
    var grid = el("div", "cis-multiples");
    body.appendChild(grid);
    var items = section.rows.map(function (r) { return { label: r.label, project: r.project, cells: r[lane], bold: false }; });
    if (section.rows.length > 1) items.push({ label: "All", cells: section.total[lane], bold: true });
    items.forEach(function (it) {
      var card = el("div", "cis-mini" + (it.bold ? " cis-mini--total" : ""));
      var title = el("div", "cis-mini__title");
      title.appendChild(it.project ? jobLink(it.label, it.project) : document.createTextNode(it.label));
      card.appendChild(title);
      var box = el("div", "cis-mini__chart");
      card.appendChild(box);
      grid.appendChild(card); // in the DOM before init: echarts needs the size
      var chart = echarts.init(box);
      chart.setOption(chartOption(model, metric, [makeSeries(it.label, it.cells, metric, { labels: true })], {}));
      if (it.project && section.rows) {
        onColumnClick(chart, function (i) { openRuns(model, it.project, lane, i); });
      }
      charts.push(chart);
    });
  }

  /** Table view: overview chart of all rows (no labels: too dense), then the period table. */
  function renderOverview(body, model, section, lane, metric, charts) {
    var box = el("div", "cis-chart");
    body.appendChild(box);
    var series = section.rows.map(function (r) {
      return makeSeries(r.label, r[lane], metric, { stack: metric.chart === "bar", labels: section.rows.length === 1 });
    });
    if (metric.chart === "line" && section.rows.length > 1) {
      series.push(makeSeries("All", section.total[lane], metric, { bold: true }));
    }
    var chart = echarts.init(box);
    chart.setOption(chartOption(model, metric, series, { legend: true }));
    chart.on("click", function (p) { // a point or bar of a row
      var r = section.rows[p.seriesIndex];
      if (r && r.project) openRuns(model, r.project, lane, p.dataIndex);
    });
    charts.push(chart);
    body.appendChild(renderTable(model, section, lane, metric));
  }

  function renderTable(model, section, lane, metric) {
    var wrap = el("div", "cis-table-wrap");
    var table = el("table", "jenkins-table jenkins-table--small cis-table");
    var thead = el("thead");
    var hr = el("tr");
    hr.appendChild(el("th", "cis-sticky", section.title));
    model.columns.forEach(function (c) {
      var th = el("th", c.daily ? "cis-day" : "cis-week", colLabel(c));
      th.title = colTitle(c);
      hr.appendChild(th);
    });
    thead.appendChild(hr);
    table.appendChild(thead);

    var tbody = el("tbody");
    function addRow(label, cells, cls, project) {
      var tr = el("tr", cls);
      var th = el("th", "cis-sticky");
      th.appendChild(project ? jobLink(label, project) : document.createTextNode(label));
      tr.appendChild(th);
      cells.forEach(function (cell) {
        var td = el("td", "cis-cell");
        if (!cell) {
          td.textContent = "—";
          td.classList.add("cis-unknown");
        } else {
          td.textContent = metric.fmt(cell[metric.key]);
          if (cell.state === "partial") td.classList.add("cis-partial");
          if (metric.key === "rate" && cell.rate != null && cell.rate < 0.8) td.classList.add("cis-bad");
          if (metric.key === "flaky" && cell.flaky) td.classList.add("cis-bad");
        }
        td.title = cellTitle(cell);
        tr.appendChild(td);
      });
      tbody.appendChild(tr);
    }
    section.rows.forEach(function (row) { addRow(row.label, row[lane], null, row.project); });
    if (section.rows.length > 1) addRow("All", section.total[lane], "cis-total");
    table.appendChild(tbody);
    wrap.appendChild(table);
    return wrap;
  }

  // --- section ------------------------------------------------------------

  /** Link to the drill-down page of a job (stages, branches, all runs). */
  function jobLink(label, project) {
    var a = el("a", "cis-job-link", label);
    a.href = "job?project=" + encodeURIComponent(project);
    a.title = "Stages, branches and all runs of " + project;
    return a;
  }

  function hasFlaky(section, lane) {
    return section.rows.some(function (r) {
      return r[lane].some(function (c) { return c && c.flaky != null; });
    });
  }

  function renderSection(model, section) {
    var card = el("section", "cis-section");
    var head = el("div", "cis-section__head");
    head.appendChild(el("h2", null, section.title));
    var jobs = el("code", "cis-muted", section.jobs + (section.main_branch ? " · main: " + section.main_branch : ""));
    jobs.title = "Jobs of this section (regex on the job full name)";
    head.appendChild(jobs);
    card.appendChild(head);

    if (!section.rows.length) {
      card.appendChild(el("p", "cis-muted", "No runs recorded for these jobs yet."));
      return card;
    }
    card.appendChild(renderKpis(section));

    var state = {
      view: loadPref("view", "charts"),
      lane: section.lanes[0].key,
      metric: METRICS[0],
    };
    if (VIEWS.indexOf(state.view) < 0) state.view = "charts";
    var controls = el("div", "cis-controls");
    var viewBar = el("div", "cis-tabs");
    var laneBar = el("div", "cis-tabs");
    var metricBar = el("div", "cis-tabs");
    var body = el("div");
    var note = el("p", "cis-muted cis-note");
    var charts = [];

    function draw() {
      tabs(viewBar, VIEWS, state.view, function (v) { return VIEW_LABEL[v]; }, function (v) {
        state.view = v;
        savePref("view", v);
        draw();
      });
      if (section.lanes.length > 1) {
        var keys = section.lanes.map(function (l) { return l.key; });
        var names = {};
        section.lanes.forEach(function (l) { names[l.key] = l.name; });
        tabs(laneBar, keys, state.lane, function (k) { return names[k]; }, function (k) { state.lane = k; draw(); });
      }
      var metrics = METRICS.filter(function (m) { return m.key !== "flaky" || hasFlaky(section, state.lane); });
      if (metrics.indexOf(state.metric) < 0) state.metric = METRICS[0];
      tabs(metricBar, metrics, state.metric, function (m) { return m.label; }, function (m) { state.metric = m; draw(); });

      charts.forEach(function (c) { c.dispose(); });
      charts.length = 0;
      body.textContent = "";
      if (typeof echarts === "undefined") {
        body.appendChild(el("p", "cis-bad", "Charts unavailable (echarts-api not loaded)."));
        body.appendChild(renderTable(model, section, state.lane, state.metric));
      } else if (state.view === "charts") {
        renderMultiples(body, model, section, state.lane, state.metric, charts);
      } else {
        renderOverview(body, model, section, state.lane, state.metric, charts);
      }
      note.textContent =
        C.explain(state.metric.label).concat([
          (state.metric.success ? "Durations are over successful runs only (time to pass). " : "") +
          "Faded points: partial period. Hover for counts."]).join(" ");
    }
    controls.appendChild(viewBar);
    if (section.lanes.length > 1) controls.appendChild(laneBar);
    controls.appendChild(metricBar);
    card.appendChild(controls);
    card.appendChild(body);
    card.appendChild(note);
    // charts need the card in the document for their size: draw after the caller inserts it
    card.cisDraw = draw;
    window.addEventListener("resize", function () {
      charts.forEach(function (c) { c.resize(); });
    });
    return card;
  }

  // --- page ---------------------------------------------------------------

  /** One status line: the store, the last recalculation, the last read of pull requests, the last import. */
  function renderStatus(model) {
    var box = el("div", "cis-status");
    var parts = [];
    function part(text, cls, title) {
      var sp = el("span", cls || null, text);
      if (title) sp.title = title;
      parts.push(sp);
    }
    part(model.stored_runs + " runs stored", null, "Runs of the tracked jobs you can see");
    part("updated " + fmtTime(model.generated_ms));
    var r = model.rescan;
    if (r.running) {
      part("recalculating… " + r.jobs + " jobs, " + r.runs + " runs so far", "cis-warn");
    } else if (r.error) {
      part("recalculation failed: " + r.error, "cis-bad");
    } else if (r.finished_ms) {
      part("recalculated " + fmtTime(r.finished_ms), null, r.jobs + " jobs, " + r.runs + " runs");
    }
    var src = model.sources;
    if (src && src.enabled) {
      if (src.error) {
        part("pull requests: " + src.error, "cis-bad", "Last read from Bitbucket" + (src.jira ? " / Jira" : ""));
      } else if (src.finished_ms) {
        part("pull requests read " + fmtTime(src.finished_ms), null,
          src.projects + " projects, " + src.pull_requests + " changed pull requests" + (src.jira ? ", " + src.issues + " issues" : ""));
      } else {
        part("pull requests: first read pending");
      }
    }
    var imp = model["import"];
    if (imp && imp.message) part(imp.message + " (" + fmtTime(imp.at_ms) + ")", imp.error ? "cis-bad" : "cis-good");
    parts.forEach(function (p, i) {
      if (i) box.appendChild(el("span", "cis-status__sep", "·"));
      box.appendChild(p);
    });
    return box;
  }

  /** Columns and KPIs of the period, and the cell legend (Builds page). */
  function renderLegend(model) {
    var legend = el("p", "cis-muted cis-legend");
    var weekly = model.columns.length && !model.columns[0].daily;
    legend.appendChild(document.createTextNode(
      (weekly ? "Columns: weeks (from Monday, UTC)" : "Columns: days (UTC)") +
      "; KPI tiles: " + period.label.toLowerCase() + ", compared with " + period.before + ". "));
    legend.appendChild(el("span", "cis-unknown", "—"));
    legend.appendChild(document.createTextNode(" no recorded history · "));
    legend.appendChild(el("span", "cis-partial", "italic / faded"));
    legend.appendChild(document.createTextNode(" partial period (some runs were not recorded) · – no value (e.g. no successful run)."));
    return legend;
  }

  /** Active alerts (WARNING / CRITICAL), most recent first; each opens its job page. */
  /** Alerts: the active ones with what they measure against their thresholds, and the history of the period. */
  function renderAlerts(model) {
    var alerts = model.alerts || [];
    var hist = model.alert_history || { history: [], series: {} };
    var box = el("div", "cis-alerts");
    var draws = [];
    box.appendChild(el("h3", null, "Active"));
    if (!alerts.length) {
      box.appendChild(el("p", "cis-good cis-alerts__none", "✓ No active alerts."));
    }
    alerts.forEach(function (a) {
      var item = el("div", "cis-alert cis-alert--" + a.level.toLowerCase());
      item.appendChild(el("span", "cis-alert__level", a.level));
      var what = el("span", "cis-alert__what");
      what.appendChild(a.project ? jobLink(a.view + " / " + a.row, a.project) : document.createTextNode(a.view + " / " + a.row));
      what.appendChild(document.createTextNode(" · " + a.lane + " — " + a.rule + ": " + a.value));
      item.appendChild(what);
      item.appendChild(el("span", "cis-muted cis-alert__detail", a.detail + " · since " + fmtTime(a.since_ms)));
      var s = hist.series[a.key];
      if (s && s.points.length) {
        var chart = el("div", "cis-chart cis-alert__chart");
        item.appendChild(chart);
        draws.push(function () { return alertChart(chart, s, hist.from, hist.to); });
      }
      box.appendChild(item);
    });

    box.appendChild(el("h3", null, "Fired in the period"));
    box.appendChild(el("p", "cis-muted cis-note",
      "Every alert message sent: a level reached (warning, critical) or a recovery. Click a row for what the alert " +
      "measured, with its warning (orange) and critical (red) thresholds; recorded from 18.3.0 on."));
    if (!hist.history.length) {
      box.appendChild(el("p", "cis-muted", "No alert fired in this period."));
    } else {
      var wrap = el("div", "cis-table-wrap");
      var table = el("table", "jenkins-table jenkins-table--small cis-table cis-alert-history");
      var thead = el("thead");
      var hr = el("tr");
      ["Time (UTC)", "Change", "Alert", "Detail"].forEach(function (h) { hr.appendChild(el("th", null, h)); });
      thead.appendChild(hr);
      table.appendChild(thead);
      var tbody = el("tbody");
      hist.history.forEach(function (e) {
        var tr = el("tr", "cis-alert-history__row");
        tr.appendChild(el("td", "cis-muted cis-log__time", fmtTime(e.at_ms)));
        var ch = el("td", "cis-alert-history__kind cis-alert-history__kind--" + e.kind.toLowerCase(),
          e.previous + " → " + e.kind);
        tr.appendChild(ch);
        tr.appendChild(el("td", null, e.subject));
        tr.appendChild(el("td", "cis-muted", e.detail));
        tbody.appendChild(tr);
        var s = hist.series[e.key];
        if (!s || !s.points.length) return;
        tr.classList.add("cis-clickable");
        tr.title = "Show what it measured";
        var open = null;
        tr.addEventListener("click", function () {
          if (open) {
            open.remove();
            open = null;
            return;
          }
          open = el("tr", "cis-alert-history__chart");
          var td = el("td");
          td.colSpan = 4;
          var chart = el("div", "cis-chart cis-alert__chart");
          td.appendChild(chart);
          open.appendChild(td);
          tr.after(open);
          alertChart(chart, s, hist.from, hist.to, e.at_ms);
        });
      });
      table.appendChild(tbody);
      wrap.appendChild(table);
      box.appendChild(wrap);
    }
    var charts = [];
    box.cisDraw = function () {
      if (charts.length) {
        charts.forEach(function (c) { c.resize(); });
        return;
      }
      draws.forEach(function (d) {
        var c = d();
        if (c) charts.push(c);
      });
      window.addEventListener("resize", function () { charts.forEach(function (c) { c.resize(); }); });
    };
    return box;
  }

  /**
   * An alert's measurement over time ([t, value, warning, critical, level] points) with its thresholds as dashed
   * lines (they may change); the side past the warning line is shaded. {@code mark}: a moment to show (when it fired).
   */
  function alertChart(div, s, from, to, mark) {
    if (typeof echarts === "undefined") return null;
    var text = cssVar("--text-color", "#333");
    var grid = cssVar("--light-grey", "#ddd");
    var warn = cssVar("--warning-color", "#fe820a");
    var crit = cssVar("--error-color", "#cc0003");
    var ok = cssVar("--success-color", "#1ea64b");
    var ms = s.unit === "ms";
    function v(x) { return ms ? Math.round(x / 600) / 100 : x; }
    function fmt(x) {
      if (x == null) return "–";
      if (ms) return fmtDur(x * 60000);
      if (s.unit === "pct") return x.toFixed(1) + "%";
      if (s.unit === "change") return (x > 0 ? "+" : "") + Math.round(x) + "%";
      return String(Math.round(x * 100) / 100);
    }
    var levelColor = { OK: ok, WARNING: warn, CRITICAL: crit };
    var pts = s.points;
    var hasCrit = pts.some(function (p) { return p[3] != null; });
    var series = [
      { name: "Measured", type: "line", showSymbol: true, symbolSize: 5,
        data: pts.map(function (p) { return { value: [p[0], v(p[1])], itemStyle: { color: levelColor[p[4]] || ok } }; }),
        lineStyle: { color: text, width: 1.5 },
        markLine: mark ? { symbol: "none", silent: true, label: { show: false },
          lineStyle: { color: text, type: "solid", opacity: 0.4 }, data: [{ xAxis: mark }] } : undefined },
      { name: "Warning", type: "line", step: "end", showSymbol: false, lineStyle: { color: warn, type: "dashed" },
        itemStyle: { color: warn },
        areaStyle: s.below ? undefined : { color: warn, opacity: 0.06, origin: "end" },
        data: pts.map(function (p) { return [p[0], v(p[2])]; }) },
    ];
    if (hasCrit) {
      series.push({ name: "Critical", type: "line", step: "end", showSymbol: false,
        lineStyle: { color: crit, type: "dashed" }, itemStyle: { color: crit },
        data: pts.map(function (p) { return [p[0], p[3] == null ? null : v(p[3])]; }) });
    }
    var chart = echarts.init(div);
    chart.setOption({
      animation: false,
      textStyle: { color: text },
      legend: { top: 0, textStyle: { color: text } },
      tooltip: {
        trigger: "axis", confine: true,
        formatter: function (ps) {
          if (!ps.length) return "";
          var lines = ["<b>" + esc(fmtTime(ps[0].value[0])) + "</b>"];
          ps.forEach(function (x) { lines.push(x.marker + esc(x.seriesName) + ": <b>" + esc(fmt(x.value[1])) + "</b>"); });
          return lines.join("<br/>");
        },
      },
      grid: { left: 48, right: 16, top: 28, bottom: 24 },
      xAxis: { type: "time", min: from, max: to, axisLabel: { color: text, fontSize: 10, hideOverlap: true } },
      yAxis: { type: "value", name: ms ? "min" : s.unit === "count" ? "" : "%", scale: s.unit !== "count",
        axisLabel: { color: text, fontSize: 10 }, splitLine: { lineStyle: { color: grid } } },
      series: series,
    });
    return chart;
  }

  /** The tabs when the model does not say (model.tabs: their order and names, from the configuration). */
  var DEFAULT_TABS = [
    { key: "history", label: "Lifecycle" }, { key: "stats", label: "Statistics" }, { key: "report", label: "Summary" },
    { key: "builds", label: "Jobs" }, { key: "prs", label: "Pull requests" }, { key: "queue", label: "Queue" },
    { key: "alerts", label: "Alerts" }, { key: "log", label: "Activity" },
  ];

  /** Queue: the build queue over the period (sampled every minute), KPIs against the period before. */
  function renderQueue(model) {
    var q = model.queue;
    var box = el("div", "cis-queue");
    if (!q.first_ms) {
      box.appendChild(el("p", "cis-muted", "No samples yet: the build queue is sampled every minute from now on."));
      return box;
    }
    var t = q.thresholds, c = q.kpi.current, p = q.kpi.previous, before = period.before;
    var agentOnly = t.reasons.length === 1 && t.reasons[0] === "agent";
    var waitedMin = Math.round(q.waited_ms / 60000);
    var kpis = el("div", "cis-kpis");
    kpis.appendChild(C.kpiTile("Most waiting for an agent", c.agent_peak, p.agent_peak, fmtInt, true, "any minute", before));
    kpis.appendChild(C.kpiTile("Most in the queue", c.peak, p.peak, fmtInt, true, "agent + blocked, any minute", before));
    kpis.appendChild(C.kpiTile("Waited for an agent", c.waited, p.waited, fmtInt, true,
      waitedMin + "m or more, builds and node blocks", before));
    kpis.appendChild(C.kpiTile("Agent wait, p90", c.agent_p90, p.agent_p90, fmtDur, true,
      "median " + fmtDur(c.agent_median), before));
    kpis.appendChild(C.kpiTile("Longest agent wait", c.agent_max, p.agent_max, fmtDur, true, null, before));
    kpis.appendChild(C.kpiTile("Time spent waiting for agents", c.agent_total, p.agent_total, fmtDur, true,
      "sum of those waits", before));
    box.appendChild(kpis);

    var bucket = q.bucket_ms >= DAY ? "day" : q.bucket_ms >= 3600000 * 2 ? (q.bucket_ms / 3600000) + " hours" : "hour";
    box.appendChild(el("p", "cis-muted cis-note",
      "Why a build waits: for an agent (ready to run, no free executor for its label: a capacity problem) or blocked " +
      "(held by design: no concurrent builds, throttled). Sampled every minute" +
      (q.first_ms > q.from ? " since " + fmtTime(q.first_ms) : "") + "; each point is one " + bucket + " (UTC). " +
      (q.alerts ? "Dashed lines: the queue alert thresholds (they count " + t.reasons.join(" and ") + ")." :
        "Queue alerts are off (Manage Jenkins → System → CI Stability → Build queue alerts).")));

    var lenBox = el("div", "cis-chart");
    var waitBox = el("div", "cis-chart");
    var flowBox = el("div", "cis-chart");
    var histBox = el("div", "cis-chart cis-chart--short");
    var hist = q.wait_histogram || [];
    var histTotal = hist.reduce(function (n, b) { return n + b.count; }, 0);
    var histQuick = hist.length ? hist[0].count : 0; // the first class: no real wait
    var histBars = hist.slice(1);
    box.appendChild(el("h3", null, "Builds waiting"));
    box.appendChild(lenBox);
    box.appendChild(el("h3", null, "Longest wait (minutes)"));
    box.appendChild(waitBox);
    var hasItems = !!q.items_first_ms;
    if (hasItems) {
      box.appendChild(el("h3", null, "Queued and started"));
      box.appendChild(el("p", "cis-muted cis-note",
        "How fast the queue is worked off: builds and Pipeline node blocks that entered the queue and that left it to " +
        "run, per " + bucket + "; the line: how many of them waited " + waitedMin + "m or more for an agent. Scans: " +
        "multibranch branch scans (indexing), counted apart."));
      box.appendChild(flowBox);
      box.appendChild(el("h3", null, "How long builds waited for an agent"));
      box.appendChild(el("p", "cis-muted cis-note",
        "Of " + histTotal + " builds and Pipeline node blocks that left the queue in the period, " + histQuick +
        (histTotal ? " (" + pctShare(histQuick, histTotal) + ")" : "") + " got an agent in under a minute. " +
        (histTotal > histQuick ? "The chart: the " + (histTotal - histQuick) + " that waited longer, by their wait; " +
          "orange and red: the waits the queue wait alert warns about (from " + fmtDur(t.wait_ms) + ")." : "None waited longer.")));
      if (histTotal > histQuick) box.appendChild(histBox);
      box.appendChild(queueLabels(q, waitedMin));
      box.appendChild(queueLongest(q));
    } else {
      box.appendChild(el("p", "cis-muted", "Per-build waits (which build waited, for which label, how long) are recorded " +
        "from this version on: the first ones show here once builds have left the queue."));
    }

    var charts = [];
    box.cisDraw = function () {
      if (charts.length || typeof echarts === "undefined") {
        charts.forEach(function (ch) { ch.resize(); });
        return;
      }
      var text = cssVar("--text-color", "#333");
      var grid = cssVar("--light-grey", "#ddd");
      var muted = cssVar("--text-color-secondary", "#888");
      var warn = cssVar("--warning-color", "#fe820a");
      var crit = cssVar("--error-color", "#cc0003");
      function marks(warning, critical, show) {
        if (!show) return undefined;
        var data = [{ yAxis: warning, lineStyle: { color: warn } }];
        if (critical > 0) data.push({ yAxis: critical, lineStyle: { color: crit } });
        return { symbol: "none", silent: true, label: { color: text, fontSize: 10 }, lineStyle: { type: "dashed" }, data: data };
      }
      function option(series, unit, fmt) {
        return {
          animation: false,
          textStyle: { color: text },
          legend: { top: 0, textStyle: { color: text } },
          tooltip: {
            trigger: "axis",
            confine: true,
            formatter: function (ps) {
              if (!ps.length) return "";
              var lines = ["<b>" + esc(fmtTime(ps[0].value[0])) + "</b>"];
              ps.forEach(function (x) { lines.push(x.marker + esc(x.seriesName) + ": <b>" + esc(fmt(x.value[1])) + "</b>"); });
              return lines.join("<br/>");
            },
          },
          grid: { left: 44, right: 16, top: 30, bottom: 24 },
          xAxis: { type: "time", min: q.from, max: q.to, axisLabel: { color: text, fontSize: 10, hideOverlap: true } },
          yAxis: { type: "value", name: unit, minInterval: 1, axisLabel: { color: text, fontSize: 10 }, splitLine: { lineStyle: { color: grid } } },
          series: series,
        };
      }
      function step(name, data, extra) {
        var s = { name: name, type: "line", step: "end", showSymbol: false, data: data };
        Object.keys(extra || {}).forEach(function (k) { s[k] = extra[k]; });
        return s;
      }
      var lenMarks = marks(t.length, t.length_critical, t.length_alert);
      var lc = echarts.init(lenBox);
      lc.setOption(option([
        step("For an agent (most)", q.points.map(function (x) { return [x.t, x.agent_max]; }),
          { markLine: agentOnly ? lenMarks : undefined }),
        step("In the queue (most)", q.points.map(function (x) { return [x.t, x.max]; }),
          { lineStyle: { color: muted, type: "dotted" }, itemStyle: { color: muted }, markLine: agentOnly ? undefined : lenMarks }),
      ], "builds", function (v) { return String(v); }));
      var waitMarks = marks(t.wait_ms / 60000, t.wait_critical_ms / 60000, t.wait_alert);
      var wc = echarts.init(waitBox);
      function mins(ms) { return Math.round(ms / 600) / 100; }
      wc.setOption(option([
        step("For an agent", q.points.map(function (x) { return [x.t, mins(x.agent_wait_max)]; }),
          { markLine: agentOnly ? waitMarks : undefined }),
        step("Any reason", q.points.map(function (x) { return [x.t, mins(x.wait_max)]; }),
          { lineStyle: { color: muted, type: "dotted" }, itemStyle: { color: muted }, markLine: agentOnly ? undefined : waitMarks }),
      ], "min", function (v) { return fmtDur(v * 60000); }));
      charts.push(lc, wc);
      if (hasItems) {
        var fc = echarts.init(flowBox);
        fc.setOption(option([
          { name: "Queued", type: "bar", barMaxWidth: 14, data: q.flow.map(function (x) { return [x.t, x.entered]; }) },
          { name: "Started", type: "bar", barMaxWidth: 14, data: q.flow.map(function (x) { return [x.t, x.started]; }) },
          { name: "Scans", type: "bar", barMaxWidth: 8, itemStyle: { color: muted },
            data: q.flow.map(function (x) { return [x.t, x.scans]; }) },
          step("Waited " + waitedMin + "m+ for an agent", q.flow.map(function (x) { return [x.t, x.waited]; }),
            { lineStyle: { color: warn }, itemStyle: { color: warn } }),
        ], "items", function (v) { return String(v); }));
        charts.push(fc);
        if (histTotal > histQuick) charts.push(drawWaitHistogram(histBox, histBars, histTotal, q.thresholds));
      }
      window.addEventListener("resize", function () { charts.forEach(function (ch) { ch.resize(); }); });
    };
    return box;
  }

  /** "2.4%", "0.3%", "<0.1%": a share small enough that whole percents would say 0. */
  function pctShare(n, total) {
    var v = (n / total) * 100;
    if (n > 0 && v < 0.1) return "<0.1%";
    return (v >= 10 || v === 0 ? Math.round(v) : Math.round(v * 10) / 10) + "%";
  }

  /** Per label: how often items waited for an agent, how long, when: where agents are short. */
  function queueLabels(q, waitedMin) {
    var box = el("div");
    box.appendChild(el("h3", null, "Agent waits by label"));
    if (!q.labels.length) {
      box.appendChild(el("p", "cis-muted", "Nothing left the queue in this period."));
      return box;
    }
    box.appendChild(el("p", "cis-muted cis-note",
      "Label: what a build or a Pipeline node block asked for; (none): a build itself (a Pipeline starts without an agent); " +
      "multibranch scans are not counted here. " +
      "Waits of " + waitedMin + "m or more count; busiest hour: when most of that waiting happened (UTC)."));
    var wrap = el("div", "cis-table-wrap");
    var table = el("table", "jenkins-table jenkins-table--small cis-table");
    var thead = el("thead");
    var hr = el("tr");
    ["Label", "Queued", "Blocked", "Waited for an agent", "Median", "p90", "Longest", "Total", "Busiest hour"].forEach(function (h, i) {
      hr.appendChild(C.annotate(el("th", i ? "cis-num" : null, h)));
    });
    thead.appendChild(hr);
    table.appendChild(thead);
    var tbody = el("tbody");
    q.labels.forEach(function (r) {
      var tr = el("tr");
      tr.appendChild(el("td", null, r.label || "(none)"));
      [fmtInt(r.items), fmtInt(r.blocked), fmtInt(r.waited), fmtDur(r.median), fmtDur(r.p90), fmtDur(r.max),
        r.total ? fmtDur(r.total) : "–", r.busiest_hour == null ? "–" : (r.busiest_hour < 10 ? "0" : "") + r.busiest_hour + ":00"]
        .forEach(function (v) { tr.appendChild(el("td", "cis-cell", v)); });
      if (r.waited && r.p90 != null && r.p90 >= 5 * 60000) tr.classList.add("cis-queue__short");
      tbody.appendChild(tr);
    });
    table.appendChild(tbody);
    wrap.appendChild(table);
    box.appendChild(wrap);
    return box;
  }

  /** The longest waits of the period: which build, for which label, how long and why. */
  function queueLongest(q) {
    var box = el("div");
    box.appendChild(el("h3", null, "Longest waits"));
    if (!q.longest.length) {
      box.appendChild(el("p", "cis-muted", "No build waited in this period."));
      return box;
    }
    var wrap = el("div", "cis-table-wrap");
    var table = el("table", "jenkins-table jenkins-table--small cis-table");
    var thead = el("thead");
    var hr = el("tr");
    [["Build", null], ["Label", null], ["For an agent", "cis-num"], ["Blocked", "cis-num"], ["Queued at (UTC)", null],
      ["Then", null], ["Last reason", null]].forEach(function (h) { hr.appendChild(el("th", h[1], h[0])); });
    thead.appendChild(hr);
    table.appendChild(thead);
    var tbody = el("tbody");
    q.longest.forEach(function (r) {
      var tr = el("tr");
      var b = el("td");
      var name = r.job + (r.number != null ? " #" + r.number : "");
      if (r.url) {
        var a = el("a", null, name);
        a.href = r.url;
        b.appendChild(a);
      } else {
        b.textContent = name;
      }
      if (r.kind === "node") b.appendChild(el("span", "cis-muted", " · node block"));
      if (r.kind === "scan") b.appendChild(el("span", "cis-muted", " · scan"));
      tr.appendChild(b);
      tr.appendChild(el("td", null, r.label || "(none)"));
      tr.appendChild(el("td", "cis-cell", r.agent_ms ? fmtDur(r.agent_ms) : "–"));
      tr.appendChild(el("td", "cis-cell", r.blocked_ms ? fmtDur(r.blocked_ms) : "–"));
      tr.appendChild(el("td", "cis-muted", fmtTime(r.entered_ms)));
      tr.appendChild(el("td", r.started ? null : "cis-bad", r.started ? "started" : "cancelled"));
      tr.appendChild(el("td", "cis-muted cis-queue__why", r.why || ""));
      tbody.appendChild(tr);
    });
    table.appendChild(tbody);
    wrap.appendChild(table);
    box.appendChild(wrap);
    return box;
  }

  var LOG_FILTERS = ["all", "problems"];
  var LOG_FILTER_LABEL = { all: "All", problems: "Warnings and errors" };

  /** Log (administrators): what the plugin did, newest first, kept in memory since Jenkins started. */
  function renderLog(model) {
    var entries = model.log || [];
    var box = el("div", "cis-log");
    var controls = el("div", "cis-controls");
    var filterBar = el("div", "cis-tabs");
    var search = el("input", "jenkins-input cis-search");
    search.type = "search";
    search.placeholder = "Source or message…";
    var refresh = el("button", "jenkins-button", "Refresh");
    refresh.type = "button";
    refresh.addEventListener("click", function () { load(document.getElementById("cis-root"), false); });
    controls.appendChild(filterBar);
    controls.appendChild(search);
    controls.appendChild(refresh);
    box.appendChild(controls);
    box.appendChild(el("p", "cis-muted cis-note",
      "Recalculations, reads of pull requests, alerts sent, imports and configuration problems. Kept in memory: the newest " +
      "1000 entries since Jenkins started. Details (stack traces) are in the Jenkins log, logger io.github.mrexz.cistability."));
    var body = el("div");
    box.appendChild(body);
    var state = { filter: loadPref("logFilter", "all"), query: "" };
    if (LOG_FILTERS.indexOf(state.filter) < 0) state.filter = "all";

    function draw() {
      tabs(filterBar, LOG_FILTERS, state.filter, function (v) { return LOG_FILTER_LABEL[v]; },
        function (v) { state.filter = v; savePref("logFilter", v); draw(); });
      var q = state.query.trim().toLowerCase();
      var shown = entries.filter(function (e) {
        if (state.filter === "problems" && e.level === "INFO") return false;
        return !q || (e.source + " " + e.message).toLowerCase().indexOf(q) >= 0;
      });
      body.textContent = "";
      if (!shown.length) {
        body.appendChild(el("p", "cis-muted", entries.length ? "Nothing matches." : "Nothing logged since Jenkins started."));
        return;
      }
      var wrap = el("div", "cis-table-wrap");
      var table = el("table", "jenkins-table jenkins-table--small cis-table cis-log__table");
      var hr = el("tr");
      ["Time (UTC)", "Level", "Source", "Message"].forEach(function (h) { hr.appendChild(el("th", null, h)); });
      var thead = el("thead");
      thead.appendChild(hr);
      table.appendChild(thead);
      var tbody = el("tbody");
      shown.forEach(function (e) {
        var tr = el("tr", "cis-log__row--" + e.level.toLowerCase());
        tr.appendChild(el("td", "cis-muted cis-log__time", fmtTime(e.at_ms)));
        tr.appendChild(el("td", "cis-log__level", e.level));
        tr.appendChild(el("td", "cis-log__source", e.source));
        var msg = el("td", "cis-log__message", e.message);
        if (e.count > 1) {
          var rep = el("span", "cis-muted", " ×" + e.count);
          rep.title = e.count + " times since " + fmtTime(e.first_ms);
          msg.appendChild(rep);
        }
        tr.appendChild(msg);
        tbody.appendChild(tr);
      });
      table.appendChild(tbody);
      wrap.appendChild(table);
      body.appendChild(wrap);
    }
    var timer = null;
    search.addEventListener("input", function () {
      clearTimeout(timer);
      timer = setTimeout(function () { state.query = search.value; draw(); }, 150);
    });
    draw();
    return box;
  }

  function render(root, model) {
    root.textContent = "";
    period = model.period;
    var header = el("div", "cis-header");
    root.appendChild(header);
    // next to the page title when the page has the slot for it, else above the tabs
    var slot = document.getElementById("cis-status-slot");
    if (slot) {
      slot.textContent = "";
      slot.appendChild(renderStatus(model));
    } else {
      header.appendChild(renderStatus(model));
    }
    if (!model.sections.length && !(model.flows || []).length) {
      var hint = el("div", "cis-section");
      hint.appendChild(el("h2", null, "No views configured"));
      hint.appendChild(el("p", "cis-muted",
        "Add views in Manage Jenkins → System → CI Stability (or JCasC unclassified: ciStability: views:). " +
        "A view names its jobs (a regex on the job full name), how branches split into lanes, its alert rules and where alerts go."));
      var a = el("a", "jenkins-button", "Configure");
      a.href = (document.getElementById("cis-root").getAttribute("data-root-url") || "") + "/manage/configure#ci-stability-config";
      hint.appendChild(a);
      root.appendChild(hint);
      return;
    }
    var prFlows = (model.flows || []).filter(function (f) { return f.features; });
    var alerts = model.alerts || [];
    var critical = alerts.some(function (x) { return x.level === "CRITICAL"; });
    var tabList = model.tabs && model.tabs.length ? model.tabs : DEFAULT_TABS;
    var tabLabel = {};
    tabList.forEach(function (t) { tabLabel[t.key] = t.label; });
    C.tabLabel = function (k) { return tabLabel[k] || k; }; // for the pages that name another tab
    var pages = tabList.map(function (t) { return t.key; }).filter(function (k) {
      if (k === "prs") return prFlows.length > 0;
      if (k === "log") return !!model.log; // administrators only
      if (k === "report" || k === "stats") return !!(model.report && model.report.length); // with delivery flows
      if (k === "history") return !!(C.historyPage && (model.flows || []).length);
      return true;
    });
    var dayAgo = model.generated_ms - DAY;
    var logProblems = (model.log || []).filter(function (e) { return e.level !== "INFO" && e.at_ms >= dayAgo; });

    var nav = el("div", "cis-header__nav");
    var pageBar = el("div", "cis-tabs cis-page-tabs");
    var periodBox = C.periodBar(model.period, function () { load(document.getElementById("cis-root"), false); });
    nav.appendChild(pageBar);
    nav.appendChild(periodBox);
    header.appendChild(nav);

    var builds = el("div");
    builds.appendChild(renderLegend(model));
    root.appendChild(builds);
    (model.flows || []).forEach(function (f) {
      var card = renderFlow(model, f);
      builds.appendChild(card);
      if (card.cisDraw) card.cisDraw();
    });
    model.sections.forEach(function (s) {
      var card = renderSection(model, s);
      builds.appendChild(card);
      if (card.cisDraw) card.cisDraw();
    });
    // the charts are drawn while visible (echarts needs the size), then the remembered page is shown
    var content = { builds: builds, alerts: renderAlerts(model) };
    if (prFlows.length) content.prs = renderPrPage(model, prFlows);
    root.appendChild(content.alerts);
    if (content.prs) root.appendChild(content.prs);
    if (model.log) {
      content.log = renderLog(model);
      root.appendChild(content.log);
    }
    content.queue = renderQueue(model);
    root.appendChild(content.queue);
    if (model.report && model.report.length) {
      content.report = renderReport(model);
      root.appendChild(content.report);
      content.stats = renderStats(model);
      root.appendChild(content.stats);
    }
    if (pages.indexOf("history") >= 0) {
      content.history = C.historyPage(model, {
        root: document.getElementById("cis-root").getAttribute("data-root-url") || "",
        reload: function () { load(document.getElementById("cis-root"), false); },
      });
      root.appendChild(content.history);
    }

    // a link names the tab ("#tab=lifecycle"); else the one this browser showed last
    var linked = C.hashGet().tab;
    if (linked === "lifecycle") linked = "history";
    var page = linked && pages.indexOf(linked) >= 0 ? linked : loadPref("page", pages[0]);
    if (pages.indexOf(page) < 0) page = "builds";
    function label(k) {
      return tabLabel[k] + (k === "alerts" && alerts.length ? " (" + alerts.length + ")" : "");
    }
    function show() {
      tabs(pageBar, pages, page, label, function (v) {
        page = v;
        savePref("page", v);
        // the address follows the tab, so it can be sent to someone; a process belongs to Lifecycle only
        C.hashSet({ tab: v === "history" ? "lifecycle" : v, process: v === "history" ? C.hashGet().process : null });
        show();
      });
      var alertTab = pageBar.children[pages.indexOf("alerts")];
      if (alertTab && alerts.length) alertTab.classList.add(critical ? "cis-tab--critical" : "cis-tab--warning");
      var logTab = pageBar.children[pages.indexOf("log")];
      if (logTab && logProblems.length) {
        var err = logProblems.some(function (e) { return e.level === "ERROR"; });
        logTab.classList.add(err ? "cis-tab--critical" : "cis-tab--warning");
        logTab.title = logProblems.length + " warnings or errors in the last 24 hours";
      }
      pages.forEach(function (k) { content[k].hidden = k !== page; });
      periodBox.hidden = page === "log"; // the current state, no period
      if (page === "builds") window.dispatchEvent(new Event("resize"));
      if (page !== "builds" && content[page].cisDraw) content[page].cisDraw(); // echarts needs it visible
    }
    show();
  }

  // --- features: pull requests and tasks through the flow ------------------

  var PHASE_COLORS = ["#9b8fd9", "#4aa3df", "#e3a13b", "#3fb68b", "#2f8f9d", "#d36f9c", "#7a9a3a", "#c0623b"];
  var FEATURE_STATUS = {
    in_review: ["In review", "skip"],
    merged: ["Merged, not built yet", "skip"],
    delivered: ["Delivered", "ok"],
    failed: ["Failed", "fail"],
    waiting: ["In progress", "skip"],
    stopped: ["Stopped", "aborted"],
  };
  var FEATURE_FILTERS = ["all", "open", "delivered", "failed"];
  var FEATURE_FILTER_LABEL = { all: "All", open: "In progress", delivered: "Delivered", failed: "Failed / stopped" };
  var MAX_FEATURE_ROWS = 100;

  function phaseColor(k) {
    return PHASE_COLORS[k % PHASE_COLORS.length];
  }

  /** "In review · 2d 3h", "Waiting for Verified · 40m", "Failed at Verified", "Delivered". */
  function featureStatus(f, names) {
    var s = FEATURE_STATUS[f.status] || [f.status, "skip"];
    var text = s[0];
    if (f.status === "failed" && f.failed_step >= 0) {
      text += " at " + names[3 + f.failed_step];
    } else {
      f.phases.forEach(function (ph, k) {
        if (ph && ph.running) text = (k === 2 ? "In review" : "At " + names[k]) + " · " + fmtDur(ph.ms);
      });
    }
    return { text: text, cls: s[1] };
  }

  /** A stacked bar of phases, each segment as wide as its share; the backlog only with fromTask. */
  function phaseBar(values, names, fromTask, widthPct) {
    var bar = el("div", "cis-tl");
    if (widthPct != null) bar.style.width = Math.max(widthPct, 0.5) + "%";
    var total = 0;
    values.forEach(function (v, k) { if (v && (fromTask || k > 0)) total += v.ms; });
    values.forEach(function (v, k) {
      if (!v || !v.ms || (!fromTask && k === 0)) return;
      var seg = el("span", "cis-tl__seg" + (v.running ? " cis-tl__seg--running" : ""));
      seg.style.flexGrow = String(Math.max(1, Math.round((v.ms / total) * 1000)));
      seg.style.backgroundColor = phaseColor(k);
      seg.title = names[k] + ": " + fmtDur(v.ms) + (v.running ? " so far" : "");
      bar.appendChild(seg);
    });
    return bar;
  }

  function phaseLegend(names, fromTask) {
    var box = el("div", "cis-legend");
    names.forEach(function (n, k) {
      if (!fromTask && k === 0) return;
      var item = el("span", "cis-legend__item");
      var sw = el("span", "cis-legend__swatch");
      sw.style.backgroundColor = phaseColor(k);
      item.appendChild(sw);
      item.appendChild(document.createTextNode(n));
      box.appendChild(item);
    });
    return box;
  }

  /** Where the time goes: the median of each phase over delivered features, per component. */
  function renderBreakdown(rows, names, fromTask) {
    var box = el("div", "cis-breakdown");
    var sums = rows.map(function (b) {
      var t = 0;
      b.median.forEach(function (v, k) { if (v != null && (fromTask || k > 0)) t += v; });
      return t;
    });
    var max = Math.max.apply(null, sums.concat([1]));
    rows.forEach(function (b, i) {
      var row = el("div", "cis-breakdown__row" + (b.row === "All" ? " cis-breakdown__row--all" : ""));
      row.appendChild(el("div", "cis-breakdown__label", b.row));
      var track = el("div", "cis-breakdown__track");
      var values = b.median.map(function (v) { return v == null ? null : { ms: v, running: false }; });
      track.appendChild(phaseBar(values, names, fromTask, (sums[i] / max) * 100));
      row.appendChild(track);
      var tot = el("div", "cis-breakdown__total", fmtDur(sums[i]));
      tot.title = "Sum of the phase medians over " + b.n + " delivered features";
      row.appendChild(tot);
      box.appendChild(row);
    });
    return box;
  }

  function issueCell(f) {
    var td = el("td", "cis-feature__task");
    if (!f.issues.length) {
      td.appendChild(el("span", "cis-muted", "—"));
      return td;
    }
    f.issues.forEach(function (i, n) {
      if (n) td.appendChild(document.createTextNode(" "));
      var a = el(i.url ? "a" : "span", "cis-job-link", i.key);
      if (i.url) {
        a.href = i.url;
        a.target = "_blank";
        a.rel = "noopener";
      }
      a.title = [i.type, i.status, i.summary, i.created_ms ? "created " + fmtTime(i.created_ms) : null]
        .filter(Boolean).join(" · ");
      td.appendChild(a);
    });
    var first = f.issues[0];
    if (first.summary) td.appendChild(el("div", "cis-muted cis-feature__sub", first.summary));
    return td;
  }

  function prCell(f) {
    var td = el("td", "cis-feature__pr");
    var a = el(f.pr.url ? "a" : "span", "cis-job-link", "#" + f.pr.id + " " + f.pr.title);
    if (f.pr.url) {
      a.href = f.pr.url;
      a.target = "_blank";
      a.rel = "noopener";
    }
    a.title = f.pr.title;
    td.appendChild(a);
    var sub = [f.row, f.pr.author, f.pr.from ? f.pr.from + " → " + (f.pr.to || "") : null,
      f.pr.commits ? f.pr.commits + " commits" : null].filter(Boolean).join(" · ");
    td.appendChild(el("div", "cis-muted cis-feature__sub", sub));
    return td;
  }

  function fmtDate(ms) {
    return ms == null ? "—" : new Date(ms).toISOString().slice(0, 10);
  }

  /** When the PR was opened and merged (or declined), or how long it has been open. */
  function datesCell(f, now) {
    var pr = f.pr;
    var td = el("td", "cis-feature__dates");
    td.appendChild(document.createTextNode(fmtDate(pr.created_ms) + " → "));
    if (pr.closed_ms != null) {
      td.appendChild(document.createTextNode(pr.state === "MERGED" ? fmtDate(pr.closed_ms) : (pr.state || "closed").toLowerCase()));
    } else {
      td.appendChild(el("span", "cis-muted", "open " + fmtDur(now - pr.created_ms)));
    }
    var t = ["opened " + fmtTime(pr.created_ms)];
    if (pr.first_commit_ms != null) t.unshift("first commit " + fmtTime(pr.first_commit_ms));
    if (pr.closed_ms != null) t.push((pr.state === "MERGED" ? "merged " : "closed ") + fmtTime(pr.closed_ms));
    td.title = t.join(" · ");
    return td;
  }

  function featureMatches(f, q, filter) {
    if (filter === "open" && ["in_review", "merged", "waiting"].indexOf(f.status) < 0) return false;
    if (filter === "delivered" && f.status !== "delivered") return false;
    if (filter === "failed" && f.status !== "failed" && f.status !== "stopped") return false;
    if (!q) return true;
    var hay = [f.row, f.pr.title, f.pr.author, f.pr.from, "#" + f.pr.id].concat(
      f.issues.map(function (i) { return i.key + " " + (i.summary || ""); })).join(" ").toLowerCase();
    return hay.indexOf(q) >= 0;
  }

  function featuresTable(model, flow, fs, state, items) {
    var root = document.getElementById("cis-root").getAttribute("data-root-url") || "";
    var q = state.query.trim().toLowerCase();
    var shown = items.filter(function (f) { return featureMatches(f, q, state.filter); });
    var wrap = el("div", "cis-table-wrap");
    var table = el("table", "jenkins-table jenkins-table--small cis-table cis-features");
    var hr = el("tr");
    ["Task", "Pull request", "Opened → merged (UTC)", "Status", "Where the time went",
      state.fromTask ? "Task created → done" : "First commit → done"]
      .forEach(function (h) { hr.appendChild(el("th", null, h)); });
    var thead = el("thead");
    thead.appendChild(hr);
    table.appendChild(thead);
    var tbody = el("tbody");
    var now = Date.now();
    shown.slice(0, MAX_FEATURE_ROWS).forEach(function (f) {
      var tr = el("tr");
      tr.appendChild(issueCell(f));
      tr.appendChild(prCell(f));
      tr.appendChild(datesCell(f, now));
      var st = featureStatus(f, fs.phases);
      var std = el("td", "cis-st cis-st--" + st.cls, st.text);
      if (f.runs.length) {
        var last = f.runs[f.runs.length - 1];
        std.appendChild(document.createElement("br"));
        var a = el("a", "cis-job-link", last.job.split("/").slice(-2).join("/") + " #" + last.number);
        a.href = root + "/job/" + last.job.split("/").map(encodeURIComponent).join("/job/") + "/" + last.number + "/";
        std.appendChild(a);
      }
      tr.appendChild(std);
      var tl = el("td", "cis-feature__tl");
      tl.appendChild(phaseBar(f.phases, fs.phases, state.fromTask, null));
      tr.appendChild(tl);
      var lead = state.fromTask ? f.task_lead_ms : f.lead_ms;
      var td = el("td", "cis-cell");
      if (lead != null) {
        td.textContent = fmtDur(lead);
      } else {
        var start = state.fromTask ? f.start_ms : (f.pr.first_commit_ms != null ? Math.min(f.pr.first_commit_ms, f.pr.created_ms) : f.pr.created_ms);
        td.textContent = fmtDur(now - start);
        td.classList.add("cis-muted");
        td.title = "Not delivered: time so far";
      }
      tr.appendChild(td);
      tbody.appendChild(tr);
    });
    table.appendChild(tbody);
    wrap.appendChild(table);
    var note = shown.length + " of " + items.length + " pull requests merged in the period or still open" +
      " (the last column is the whole time, also before the period)";
    if (shown.length > MAX_FEATURE_ROWS) note += ", the newest " + MAX_FEATURE_ROWS + " shown: search to narrow";
    wrap.appendChild(el("p", "cis-muted cis-note", note));
    return wrap;
  }

  /** [from, to) of the period and of the one before it: the server's KPI window; open PRs count up to now. */
  function periodRange(p, now) {
    return { from: p.from, to: Math.max(p.to, now + 1), prevFrom: p.prev_from, prevTo: p.prev_to };
  }

  function median(a) {
    if (!a.length) return null;
    var v = a.slice().sort(function (x, y) { return x - y; });
    var m = Math.floor(v.length / 2);
    return v.length % 2 ? v[m] : Math.round((v[m - 1] + v[m]) / 2);
  }

  function mergedIn(f, from, to) {
    var c = f.pr.closed_ms;
    return f.pr.state === "MERGED" && c != null && c >= from && c < to;
  }

  /** In the period: merged in it, or still open (open ones are active now). */
  function activeIn(f, from, to, now) {
    var t = f.pr.closed_ms != null ? f.pr.closed_ms : now;
    return t >= from && t < to;
  }

  /** KPIs over the pull requests merged in [from, to). */
  function prStats(items, from, to) {
    var s = { merged: 0, delivered: 0, lead: [], task_lead: [], review: [], coding: [], life: [] };
    items.forEach(function (f) {
      if (!mergedIn(f, from, to)) return;
      var pr = f.pr, c = pr.closed_ms;
      s.merged++;
      if (f.status === "delivered") s.delivered++;
      if (f.lead_ms != null) s.lead.push(f.lead_ms);
      if (f.task_lead_ms != null) s.task_lead.push(f.task_lead_ms);
      s.review.push(c - pr.created_ms);
      if (pr.first_commit_ms != null) s.coding.push(Math.max(0, pr.created_ms - pr.first_commit_ms));
      s.life.push(c - (pr.first_commit_ms != null ? Math.min(pr.first_commit_ms, pr.created_ms) : pr.created_ms));
    });
    return s;
  }

  /** Where the time goes: median per phase over the delivered features merged in the period, all and per row. */
  function breakdownRows(items, phases, from, to) {
    var byRow = {}, all = [];
    items.forEach(function (f) {
      if (f.status !== "delivered" || !mergedIn(f, from, to)) return;
      (byRow[f.row] = byRow[f.row] || []).push(f);
      all.push(f);
    });
    if (!all.length) return [];
    var groups = [{ row: "All", list: all }];
    var keys = Object.keys(byRow).sort();
    if (keys.length > 1) keys.forEach(function (k) { groups.push({ row: k, list: byRow[k] }); });
    return groups.map(function (g) {
      var med = phases.map(function (_, k) {
        return median(g.list.filter(function (f) { return f.phases[k]; }).map(function (f) { return f.phases[k].ms; }));
      });
      return { row: g.row, n: g.list.length, median: med };
    });
  }

  /** The "Pull requests" page: one period for every flow, a card per flow. */
  function renderPrPage(model, flows) {
    var page = el("div", "cis-pr-page");
    var shared = { period: model.period };
    if (!flows[0].features.jira) {
      page.appendChild(el("p", "cis-muted cis-note",
        "Lead time starts at the first commit. Configure Jira (Manage Jenkins → System → CI Stability → Issues from Jira) " +
        "for the backlog phase, lead time from the task's creation, and task summaries and links."));
    }
    page.appendChild(el("p", "cis-muted cis-note",
      "History: up to a year, as far back as pull requests were read from Bitbucket (its look-back, in days)."));
    var cards = flows.map(function (f) {
      var card = renderFeatures(model, f, shared);
      page.appendChild(card);
      return card;
    });
    cards.forEach(function (c) { c.cisDraw(); });
    return page;
  }

  function renderFeatures(model, flow, shared) {
    var fs = flow.features;
    var last = flow.steps[flow.steps.length - 1];
    var card = el("section", "cis-section");
    var head = el("div", "cis-section__head");
    head.appendChild(el("h2", null, "Pull requests: " + flow.title));
    head.appendChild(el("span", "cis-muted", "task → PR → " + flow.steps.join(" → ")));
    card.appendChild(head);
    var kpis = el("div", "cis-kpis");
    card.appendChild(kpis);

    // without Jira there is no task creation time: lead time starts at the first commit
    var state = { fromTask: fs.jira && loadPref("fromTask", "0") === "1", query: "", filter: "all" };
    var controls = el("div", "cis-controls");
    var startBar = el("div", "cis-tabs");
    var filterBar = el("div", "cis-tabs");
    var search = el("input", "jenkins-input cis-search");
    search.type = "search";
    search.placeholder = "Task, PR, author, branch, component…";
    if (fs.jira) controls.appendChild(startBar);
    controls.appendChild(filterBar);
    controls.appendChild(search);
    card.appendChild(controls);
    var body = el("div");
    card.appendChild(body);

    function drawKpis(r) {
      var c = prStats(fs.items, r.from, r.to), p = prStats(fs.items, r.prevFrom, r.prevTo);
      var before = shared.period.before;
      var open = fs.items.filter(function (f) { return f.status === "in_review"; }).length;
      kpis.textContent = "";
      kpis.appendChild(kpiTile("First commit → " + last + ", median", median(c.lead), median(p.lead), fmtDur, true,
        "n=" + c.lead.length + " delivered", before));
      if (fs.jira) kpis.appendChild(kpiTile("Task created → " + last + ", median", median(c.task_lead), median(p.task_lead),
        fmtDur, true, "n=" + c.task_lead.length, before));
      kpis.appendChild(kpiTile("Review: PR opened → merged", median(c.review), median(p.review), fmtDur, true,
        "median, n=" + c.review.length, before));
      kpis.appendChild(kpiTile("Coding: first commit → PR", median(c.coding), median(p.coding), fmtDur, true, "median", before));
      kpis.appendChild(kpiTile("Branch lifetime", median(c.life), median(p.life), fmtDur, true, "first commit → merged, median", before));
      kpis.appendChild(kpiTile("Merged", c.merged, p.merged, fmtInt, false, shared.period.label, before));
      kpis.appendChild(kpiTile("Open pull requests", open, null, fmtInt, true, "now", before));
    }

    function draw() {
      var now = Date.now();
      var r = periodRange(shared.period, now);
      drawKpis(r);
      tabs(startBar, ["0", "1"], state.fromTask ? "1" : "0",
        function (v) { return v === "1" ? "From task creation" : "From first commit"; },
        function (v) { state.fromTask = v === "1"; savePref("fromTask", v); draw(); });
      tabs(filterBar, FEATURE_FILTERS, state.filter, function (v) { return FEATURE_FILTER_LABEL[v]; },
        function (v) { state.filter = v; draw(); });
      body.textContent = "";
      body.appendChild(phaseLegend(fs.phases, state.fromTask));
      var rows = breakdownRows(fs.items, fs.phases, r.from, r.to);
      if (rows.length) {
        body.appendChild(el("h4", null, "Where the time goes (median per phase, delivered features merged in the period)"));
        body.appendChild(renderBreakdown(rows, fs.phases, state.fromTask));
      }
      var items = fs.items.filter(function (f) { return activeIn(f, r.from, r.to, now); });
      body.appendChild(featuresTable(model, flow, fs, state, items));
    }
    var timer = null;
    search.addEventListener("input", function () {
      clearTimeout(timer);
      timer = setTimeout(function () { state.query = search.value; draw(); }, 150);
    });
    card.cisDraw = draw;
    return card;
  }

  // --- delivery flows -----------------------------------------------------

  function flowCellTitle(c) {
    return c.chains + " chains started: " + c.delivered + " delivered, " + c.failed + " failed, " +
      c.waiting + " waiting, " + c.stopped + " stopped · lead time over " + (c.lead_n || 0) + " delivered";
  }

  /** Metrics of a flow: lead time to the last step, time to each middle step, counts. */
  function flowMetrics(flow) {
    var last = flow.steps[flow.steps.length - 1];
    var m = [
      { key: "lead_median", label: "Lead time to " + last + " (median)", fmt: fmtDur, chart: "line", success: true },
      { key: "lead_p90", label: "p90", fmt: fmtDur, chart: "line", success: true },
    ];
    for (var k = 1; k < flow.steps.length - 1; k++) {
      m.push({ key: "reach_" + k + "_median", label: "Time to " + flow.steps[k], fmt: fmtDur, chart: "line", success: true });
    }
    m.push({ key: "delivered", label: "Delivered", fmt: fmtInt, chart: "bar" });
    m.push({ key: "failed", label: "Failed", fmt: fmtInt, chart: "bar" });
    m.push({ key: "delivery_rate", label: "Delivery rate", fmt: fmtPct, chart: "line" });
    return m;
  }

  var STATUS_TEXT = { delivered: "delivered", failed: "failed", waiting: "in progress", stopped: "stopped" };

  function chainsTable(model, flow) {
    var root = document.getElementById("cis-root").getAttribute("data-root-url") || "";
    var wrap = el("div", "cis-table-wrap");
    var table = el("table", "jenkins-table jenkins-table--small cis-table cis-runs");
    var hr = el("tr");
    ["Row", "Started (UTC)", "Status", "Lead time"].forEach(function (h, i) { hr.appendChild(el("th", i === 0 ? "cis-sticky" : null, h)); });
    flow.steps.forEach(function (s) { hr.appendChild(el("th", "cis-stage-head", s)); });
    var thead = el("thead");
    thead.appendChild(hr);
    table.appendChild(thead);
    var tbody = el("tbody");
    flow.chains.slice(0, 50).forEach(function (c) {
      var tr = el("tr");
      tr.appendChild(el("th", "cis-sticky", c.row));
      tr.appendChild(el("td", "cis-muted", fmtTime(c.start_ms)));
      var st = el("td", "cis-st cis-st--" + ({ delivered: "ok", failed: "fail", waiting: "skip", stopped: "aborted" }[c.status]),
        STATUS_TEXT[c.status] + (c.status === "failed" ? " at " + flow.steps[c.failed_step] : ""));
      tr.appendChild(st);
      tr.appendChild(el("td", "cis-cell", fmtDur(c.lead_ms)));
      flow.steps.forEach(function (name, k) {
        var h = c.hits[k];
        var td = el("td", "cis-cell " + (h ? (h.result === "SUCCESS" ? "cis-st--ok" : "cis-st--fail") : "cis-unknown"));
        if (h) {
          var a = el("a", "cis-job-link", "#" + h.number);
          a.href = root + "/job/" + h.job.split("/").map(encodeURIComponent).join("/job/") + "/" + h.number + "/";
          a.title = h.job + " #" + h.number + " " + h.result;
          td.appendChild(a);
          td.appendChild(document.createTextNode(" " + fmtDur(h.duration_ms) + (k > 0 ? " (+" + fmtDur(h.wait_ms) + " wait)" : "")));
          td.title = name + ": " + h.result + " · run " + fmtDur(h.duration_ms) + (k > 0 ? " · waited " + fmtDur(h.wait_ms) + " after the previous step" : "");
        }
        tr.appendChild(td);
      });
      tbody.appendChild(tr);
    });
    table.appendChild(tbody);
    wrap.appendChild(table);
    return wrap;
  }

  function renderFlow(model, flow) {
    var card = el("section", "cis-section");
    var head = el("div", "cis-section__head");
    head.appendChild(el("h2", null, "Delivery: " + flow.title));
    head.appendChild(el("span", "cis-muted", flow.steps.join(" → ")));
    card.appendChild(head);
    if (!flow.rows.length) {
      card.appendChild(el("p", "cis-muted", "No chains yet: no " + flow.steps[1 % flow.steps.length] +
        " run is linked to a " + flow.steps[0] + " run yet. The flow is measured from the first one that is " +
        "(after an upgrade: Recalculate from Jenkins records the links of the runs Jenkins keeps)."));
      return card;
    }
    var c = flow.kpi.current, p = flow.kpi.previous;
    var last = flow.steps[flow.steps.length - 1];
    var kpis = el("div", "cis-kpis");
    kpis.appendChild(kpiTile("Lead time to " + last + ", median", c.lead_median, p.lead_median, fmtDur, true, "n=" + (c.lead_n || 0) + " delivered"));
    kpis.appendChild(kpiTile("p90", c.lead_p90, p.lead_p90, fmtDur, true));
    kpis.appendChild(kpiTile("Delivered", c.delivered, p.delivered, fmtInt, false));
    kpis.appendChild(kpiTile("Failed", c.failed, p.failed, fmtInt, true));
    kpis.appendChild(kpiTile("In progress", c.waiting, null, fmtInt, true));
    card.appendChild(kpis);

    var metrics = flowMetrics(flow);
    var state = { view: loadPref("view", "charts"), metric: metrics[0] };
    if (VIEWS.indexOf(state.view) < 0) state.view = "charts";
    var controls = el("div", "cis-controls");
    var viewBar = el("div", "cis-tabs");
    var metricBar = el("div", "cis-tabs");
    var body = el("div");
    var charts = [];
    controls.appendChild(viewBar);
    controls.appendChild(metricBar);
    card.appendChild(controls);
    card.appendChild(body);
    var note = el("p", "cis-muted cis-note");
    card.appendChild(note);
    card.appendChild(el("h3", null, "Recent builds through the flow"));
    card.appendChild(chainsTable(model, flow));

    function draw() {
      tabs(viewBar, VIEWS, state.view, function (v) { return VIEW_LABEL[v]; }, function (v) { state.view = v; savePref("view", v); draw(); });
      tabs(metricBar, metrics, state.metric, function (m) { return m.label; }, function (m) { state.metric = m; draw(); });
      note.textContent = C.explain(state.metric.label).concat([
        "Lead time: from the start of the " + flow.steps[0] + " run to the successful end of the step; over delivered chains. Hover for counts."]).join(" ");
      charts.forEach(function (ch) { ch.dispose(); });
      charts.length = 0;
      body.textContent = "";
      if (typeof echarts === "undefined") {
        body.appendChild(renderTable(model, flow, "all", state.metric));
      } else if (state.view === "charts") {
        renderMultiples(body, model, flow, "all", state.metric, charts);
      } else {
        renderOverview(body, model, flow, "all", state.metric, charts);
      }
    }
    card.cisDraw = draw;
    window.addEventListener("resize", function () { charts.forEach(function (ch) { ch.resize(); }); });
    return card;
  }

  // --- Report: a summary of each delivery flow for people outside the team -----

  function jobRunHref(job, number) {
    var root = document.getElementById("cis-root").getAttribute("data-root-url") || "";
    return root + "/job/" + job.split("/").map(encodeURIComponent).join("/job/") + "/" + number + "/";
  }

  function pctOf(v) {
    return v == null ? "–" : Math.round(v * 100) + "%";
  }

  /** One sentence on the flow: how many changes got through, against the period before, and how fast. */
  function reportVerdict(r) {
    var c = r.current, p = r.previous;
    var last = r.steps[r.steps.length - 1].name;
    var ended = c.delivered + c.failed;
    if (!c.chains) return "No changes went into " + r.steps[0].name + " in this period.";
    if (!ended) return c.chains + " changes went into " + r.steps[0].name + "; none has finished yet.";
    var s = c.delivered + " of " + ended + " finished changes reached " + last;
    if (c.rate != null) s += " (" + pctOf(c.rate) + ")";
    if (p.rate != null && c.rate != null && Math.round(p.rate * 100) !== Math.round(c.rate * 100)) {
      s += ", " + (c.rate > p.rate ? "up" : "down") + " from " + pctOf(p.rate) + " " + period.before;
    }
    s += ".";
    if (c.open) s += " " + c.open + " still in progress or stopped.";
    if (c.lead_median != null) s += " A delivered change takes " + fmtDur(c.lead_median) + " (median).";
    return s;
  }

  function reportFindings(r) {
    var box = el("div", "cis-report__findings");
    box.appendChild(el("h3", null, "Needs attention"));
    if (!r.findings.length) {
      box.appendChild(el("p", "cis-good", "Nothing crossed the report thresholds in this period."));
      return box;
    }
    r.findings.forEach(function (f) {
      var row = el("div", "cis-alert" + (f.level === "critical" ? " cis-alert--critical" : ""));
      row.appendChild(el("span", "cis-alert__level", f.level === "critical" ? "CRITICAL" : "WARNING"));
      row.appendChild(el("span", null, f.text));
      box.appendChild(row);
    });
    return box;
  }

  /** The steps left to right: pass rate, median time, the stages with their median time and failures. */
  function reportSteps(r) {
    var box = el("div", "cis-report__steps");
    r.steps.forEach(function (s, k) {
      if (k) box.appendChild(el("div", "cis-report__arrow", "→"));
      var bad = s.rate != null && s.runs > 0 && s.rate < r.pass_warning;
      var card = el("div", "cis-report__step" + (bad ? " cis-report__step--bad" : ""));
      card.appendChild(el("div", "cis-report__step-name", s.name));
      card.appendChild(el("div", "cis-muted",
        s.runs ? s.passed + " of " + s.runs + " runs passed (" + pctOf(s.rate) + ")" : "no runs"));
      if (s.median_ms != null) card.appendChild(el("div", "cis-muted", "median " + fmtDur(s.median_ms)));
      if (s.stages.length) {
        var list = el("div", "cis-report__stages");
        s.stages.forEach(function (st) {
          var line = el("div");
          line.appendChild(el("span", null, st.name));
          var right = el("span");
          if (st.failed) right.appendChild(el("b", "cis-bad", st.failed + " failed "));
          right.appendChild(document.createTextNode(st.median_ms != null ? fmtDur(st.median_ms) : ""));
          line.appendChild(right);
          list.appendChild(line);
        });
        card.appendChild(list);
      }
      box.appendChild(card);
    });
    return box;
  }

  /** The steps that have stages matching {@code keep}, each with those stages. */
  function stageGroups(r, keep) {
    return r.steps.map(function (s) {
      return { name: s.name, stages: s.stages.filter(keep) };
    }).filter(function (g) { return g.stages.length; });
  }

  /** A stage whose p90 is under this is not drawn in "How long the stages take". */
  var QUICK_STAGE_MS = 10000;

  function legendItem(cls, text, help) {
    var item = el("span", "cis-legend__item");
    item.appendChild(el("span", "cis-dist__key " + cls));
    var label = el("span", null, text);
    if (help) {
      C.tip(label, help);
    } else {
      C.annotate(label);
    }
    item.appendChild(label);
    return item;
  }

  /**
   * How the time of each stage spreads, one row per stage on a common scale: fastest to p90 (line), the middle
   * half (box), median and p90 (ticks), mean (dot), the slowest execution (dot, linked to its build).
   */
  function reportStageTimes(r) {
    var groups = stageGroups(r, function (st) { return st.n > 0; });
    if (!groups.length) return null;
    var max = 1; // of the step being drawn: each step has its own scale
    function pct(ms) { return (ms / max) * 100 + "%"; }
    function mark(track, cls, from, to) {
      var m = el("span", cls);
      m.style.left = pct(from);
      if (to != null) m.style.width = pct(Math.max(to - from, 0));
      track.appendChild(m);
      return m;
    }
    var box = el("div", "cis-dist");
    var legend = el("div", "cis-legend");
    legend.appendChild(legendItem("cis-dist__key--median", "median"));
    legend.appendChild(legendItem("cis-dist__key--p90", "p90"));
    legend.appendChild(legendItem("cis-dist__key--mean", "mean"));
    legend.appendChild(legendItem("cis-dist__key--max", "slowest",
      "The slowest execution of the stage in the period: click its dot to open the build."));
    legend.appendChild(legendItem("cis-dist__key--box", "middle half",
      "The box: from p25 to p75, the middle half of the executions. A wide box: the stage's time varies a lot."));
    legend.appendChild(legendItem("cis-dist__key--line", "fastest to p90",
      "The line: from the fastest execution to p90, where 9 of 10 executions are."));
    box.appendChild(legend);
    groups.forEach(function (g) {
      if (r.steps.length > 1) box.appendChild(el("h4", null, g.name));
      // stages that take seconds would be a dot next to ones that take minutes: named in one line instead
      var shown = g.stages.filter(function (st) { return st.p90_ms >= QUICK_STAGE_MS; });
      var quick = g.stages.filter(function (st) { return st.p90_ms < QUICK_STAGE_MS; });
      max = 1;
      shown.forEach(function (st) { max = Math.max(max, st.max_ms); });
      shown.forEach(function (st) {
        var row = el("div", "cis-dist__row");
        row.title = st.name + ": " + st.n + " successful executions · fastest " + fmtDur(st.min_ms) +
          " · median " + fmtDur(st.median_ms) + " · mean " + fmtDur(st.mean_ms) + " · p90 " + fmtDur(st.p90_ms) +
          " · slowest " + fmtDur(st.max_ms);
        row.appendChild(el("span", "cis-dist__label", st.name));
        var track = el("div", "cis-dist__track");
        mark(track, "cis-dist__line", st.min_ms, st.p90_ms);
        mark(track, "cis-dist__box", st.p25_ms, st.p75_ms);
        mark(track, "cis-dist__tick cis-dist__key--median", st.median_ms);
        mark(track, "cis-dist__tick cis-dist__key--p90", st.p90_ms);
        mark(track, "cis-dist__dot cis-dist__key--mean", st.mean_ms);
        if (st.max_ms > st.p90_ms && st.max_job) {
          var slow = el("a", "cis-dist__dot cis-dist__key--max");
          slow.style.left = pct(st.max_ms);
          slow.href = jobRunHref(st.max_job, st.max_number);
          slow.title = "Slowest: " + fmtDur(st.max_ms) + " in " + st.max_job + " #" + st.max_number;
          slow.setAttribute("aria-label", slow.title);
          track.appendChild(slow);
        }
        row.appendChild(track);
        row.appendChild(el("span", "cis-report__num", fmtDur(st.median_ms) + " · " + fmtDur(st.p90_ms)));
        box.appendChild(row);
      });
      if (shown.length) {
        var axis = el("div", "cis-dist__row cis-dist__axis");
        axis.appendChild(el("span"));
        var scale = el("div", "cis-dist__scale");
        [0, 0.25, 0.5, 0.75, 1].forEach(function (f) { scale.appendChild(el("span", null, f ? fmtDur(max * f) : "0")); });
        axis.appendChild(scale);
        axis.appendChild(el("span", "cis-report__num", "median · p90"));
        box.appendChild(axis);
      }
      if (quick.length) {
        var q = el("p", "cis-muted cis-note cis-dist__quick",
          "Under " + fmtDur(QUICK_STAGE_MS) + " (p90): " + quick.map(function (st) { return st.name; }).join(", ") + ".");
        q.title = quick.map(function (st) { return st.name + ": median " + fmtDur(st.median_ms) + ", p90 " + fmtDur(st.p90_ms); }).join("\n");
        box.appendChild(q);
      }
    });
    box.appendChild(el("p", "cis-muted cis-note",
      "Over the stage's successful executions in runs that passed. " +
      (r.steps.length > 1 ? "Each step has its own scale. " : "") +
      "Hover a row for the numbers, a word of the legend for what it means."));
    return box;
  }

  /** Per stage: how often it passed when it ran (skipped executions are not counted). */
  function reportStageReliability(r) {
    var groups = stageGroups(r, function (st) { return st.executed > 0; });
    if (!groups.length) return null;
    var box = el("div", "cis-report__failures");
    groups.forEach(function (g) {
      var part = el("div", "cis-report__fail-step");
      if (r.steps.length > 1) part.appendChild(el("h4", null, g.name));
      g.stages.forEach(function (st) {
        var rate = st.ok / st.executed;
        var unstable = st.unstable || 0;
        var row = el("div", "cis-report__bar-row");
        row.title = st.name + ": passed " + st.ok + " of " + st.executed + " executions" +
          (unstable ? ", " + unstable + " unstable" : "") +
          (st.failed ? " · the first stage to fail in " + st.failed + " runs" : "");
        row.appendChild(el("span", null, st.name));
        // green: passed; orange: unstable; the rest of the bar (red): failed or aborted
        var bar = el("div", "cis-report__bar cis-report__bar--split" + (st.ok + unstable < st.executed ? " cis-report__bar--failed" : ""));
        var fill = el("i", "cis-report__fill--ok");
        fill.style.width = rate * 100 + "%";
        bar.appendChild(fill);
        if (unstable) {
          var warnFill = el("i", "cis-report__fill--warn");
          warnFill.style.width = (unstable / st.executed) * 100 + "%";
          bar.appendChild(warnFill);
        }
        row.appendChild(bar);
        row.appendChild(el("span", "cis-report__num" + (rate < r.pass_warning ? " cis-bad" : ""), pctOf(rate)));
        part.appendChild(row);
      });
      box.appendChild(part);
    });
    box.appendChild(el("p", "cis-muted cis-note",
      "Green: executions of the stage that passed; orange: unstable; red: failed or aborted. A stage that did not run " +
      "(an earlier one failed) is not counted. Hover a row for the counts."));
    return box;
  }

  /** Where the time of a delivered change goes: per step the wait before it and its run (medians). */
  function reportTime(r) {
    var c = r.current;
    var box = el("div", "cis-report__time");
    var parts = [];
    r.steps.forEach(function (s, k) {
      if (k && c.wait_median[k] != null) parts.push(["Wait for " + s.name, c.wait_median[k], true]);
      if (c.run_median[k] != null) parts.push([s.name, c.run_median[k], false]);
    });
    var max = Math.max.apply(null, parts.map(function (p) { return p[1]; }).concat([1]));
    parts.forEach(function (p) {
      var row = el("div", "cis-report__bar-row");
      row.appendChild(el("span", p[2] ? "cis-muted" : null, p[0]));
      var bar = el("div", "cis-report__bar");
      var fill = el("i", p[2] ? "cis-report__fill--wait" : null);
      fill.style.width = Math.max(1, (p[1] / max) * 100) + "%";
      bar.appendChild(fill);
      row.appendChild(bar);
      row.appendChild(el("span", "cis-report__num", fmtDur(p[1])));
      box.appendChild(row);
    });
    return box;
  }

  /** Per step with failures: the first failed stage of each failed run. */
  function reportFailures(r) {
    var box = el("div", "cis-report__failures");
    r.steps.forEach(function (s) {
      if (!s.failed_runs) return;
      var part = el("div", "cis-report__fail-step");
      part.appendChild(el("h4", null, s.name + ": " + s.failed_runs + " failed runs"));
      s.failures.forEach(function (f) {
        var label = f.kind === "stage" ? f.stage
          : f.kind === "none" ? "No failed stage (every stage passed, the build failed)"
          : "No stage data";
        var row = el("div", "cis-report__bar-row");
        row.appendChild(el("span", f.kind === "stage" ? null : "cis-muted", label));
        var bar = el("div", "cis-report__bar");
        var fill = el("i", "cis-report__fill--bad");
        fill.style.width = Math.max(1, (f.count / s.failed_runs) * 100) + "%";
        bar.appendChild(fill);
        row.appendChild(bar);
        row.appendChild(el("span", "cis-report__num", String(f.count)));
        part.appendChild(row);
      });
      box.appendChild(part);
    });
    if (!box.children.length) box.appendChild(el("p", "cis-good", "No failed runs in this period."));
    return box;
  }

  /** Per component: changes, delivered, and every attempt as a dot (oldest left), linked to its build. */
  function reportRows(r) {
    var wrap = el("div", "cis-table-wrap");
    var table = el("table", "jenkins-table jenkins-table--small cis-table");
    var hr = el("tr");
    ["Component", "Changes", "Delivered", "Runs passed", "Every run, oldest first"].forEach(function (h, i) {
      hr.appendChild(el("th", i && i < 4 ? "cis-num" : null, h));
    });
    var thead = el("thead");
    thead.appendChild(hr);
    table.appendChild(thead);
    var tbody = el("tbody");
    r.rows.forEach(function (row) {
      var tr = el("tr");
      tr.appendChild(el("td", null, row.label));
      tr.appendChild(el("td", "cis-cell", String(row.chains)));
      var d = el("td", "cis-cell" + (row.delivered === 0 && row.failed > 0 ? " cis-bad" : ""), String(row.delivered));
      tr.appendChild(d);
      var rate = row.attempts_n ? row.passed_n / row.attempts_n : null;
      tr.appendChild(el("td", "cis-cell" + (rate != null && rate < r.pass_critical ? " cis-bad" : ""),
        row.passed_n + " of " + row.attempts_n));
      var dots = el("td", "cis-report__dots");
      row.attempts.forEach(function (a) {
        var ok = a.result === "SUCCESS";
        var dot = el("a", "cis-report__dot " + (ok ? "cis-report__dot--ok" : "cis-report__dot--fail"), "●");
        dot.href = jobRunHref(a.job, a.number);
        dot.title = r.steps[a.step].name + " · " + a.job + " #" + a.number + " · " + a.result + " · " + fmtTime(a.start_ms);
        dots.appendChild(dot);
      });
      tr.appendChild(dots);
      tbody.appendChild(tr);
    });
    table.appendChild(tbody);
    wrap.appendChild(table);
    return wrap;
  }

  /** How many delivered changes the Summary lists with what they produced. */
  var DELIVERED_SHOWN = 15;

  /**
   * "What was delivered": the delivered changes of the period, newest first, each with what its builds produced
   * (packages, the image), by kind. null when none of them recorded anything (no ciStabilityProduced, no
   * archived package).
   */
  function reportProduced(r, model) {
    var flow = (model.flows || []).filter(function (f) { return f.id === r.id; })[0];
    if (!flow || !r.columns.length) return null;
    var from = r.columns[0].start_ms;
    var done = (flow.chains || []).filter(function (c) {
      return c.status === "delivered" && c.start_ms >= from &&
        c.hits.some(function (h) { return h.produced && h.produced.length; });
    }).sort(function (a, b) { return b.start_ms - a.start_ms; });
    if (!done.length) return null;
    var kinds = [];
    done.forEach(function (c) {
      c.hits.forEach(function (h) {
        (h.produced || []).forEach(function (x) { if (kinds.indexOf(x.kind) < 0) kinds.push(x.kind); });
      });
    });
    var wrap = el("div", "cis-table-wrap");
    var table = el("table", "jenkins-table jenkins-table--small cis-table");
    var hr = el("tr");
    ["Change", "Delivered"].concat(kinds).forEach(function (h) { hr.appendChild(el("th", null, h)); });
    var thead = el("thead");
    thead.appendChild(hr);
    table.appendChild(thead);
    var tbody = el("tbody");
    done.slice(0, DELIVERED_SHOWN).forEach(function (c) {
      var first = c.hits[0], last = c.hits[c.hits.length - 1];
      var tr = el("tr");
      var id = el("td");
      var a = el("a", null, c.row + " #" + first.number);
      a.href = jobRunHref(first.job, first.number);
      a.title = first.job + " #" + first.number + (first.revision ? " · " + String(first.revision).slice(0, 7) : "");
      id.appendChild(a);
      tr.appendChild(id);
      tr.appendChild(el("td", null, fmtTime(last.start_ms + last.duration_ms)));
      kinds.forEach(function (kind) {
        var td = el("td", "cis-report__made");
        c.hits.forEach(function (h) {
          (h.produced || []).forEach(function (x) {
            if (x.kind !== kind) return;
            var url = x.url || "";
            var e;
            if (/^https?:\/\//i.test(url)) {
              e = el("a", null, x.name);
              e.href = url;
              e.target = "_blank";
              e.rel = "noopener";
            } else if (/^artifact\//.test(url)) {
              e = el("a", null, x.name);
              e.href = jobRunHref(h.job, h.number) + url;
            } else {
              e = el("span", null, x.name);
            }
            e.title = "Produced by " + h.job + " #" + h.number + (x.stages && x.stages.length ? " · " + x.stages[0] : "");
            td.appendChild(el("div", null)).appendChild(e);
          });
        });
        tr.appendChild(td);
      });
      tbody.appendChild(tr);
    });
    table.appendChild(tbody);
    wrap.appendChild(table);
    if (done.length > DELIVERED_SHOWN) {
      wrap.appendChild(el("p", "cis-muted cis-note", "The newest " + DELIVERED_SHOWN + " of " + done.length + "."));
    }
    return wrap;
  }

  function renderReportFlow(r, model) {
    var card = el("section", "cis-section cis-report");
    var head = el("div", "cis-section__head");
    head.appendChild(el("h2", null, r.title));
    head.appendChild(el("span", "cis-muted", r.steps.map(function (s) { return s.name; }).join(" → ")));
    card.appendChild(head);
    card.appendChild(el("p", "cis-report__verdict", reportVerdict(r)));

    var c = r.current, p = r.previous;
    var last = r.steps[r.steps.length - 1].name;
    var kpis = el("div", "cis-kpis");
    kpis.appendChild(kpiTile("Changes delivered", c.rate, p.rate, pctOf, false,
      c.delivered + " of " + (c.delivered + c.failed) + " finished"));
    kpis.appendChild(kpiTile("Changes", c.chains, p.chains, fmtInt, false, c.attempts + " runs across the steps"));
    kpis.appendChild(kpiTile("Time to " + last + ", median", c.lead_median, p.lead_median, fmtDur, true,
      c.lead_p90 != null ? "slowest 10%: over " + fmtDur(c.lead_p90) : null));
    kpis.appendChild(kpiTile("Time spent on failed runs", c.lost_ms, p.lost_ms, fmtDur, true, "build time, all steps"));
    card.appendChild(kpis);

    card.appendChild(reportFindings(r));
    if (!c.chains) return card;

    card.appendChild(el("h3", null, "The steps"));
    card.appendChild(reportSteps(r));
    if (c.delivered) {
      card.appendChild(el("h3", null, "Where the time of a delivered change goes (median)"));
      card.appendChild(reportTime(r));
    }
    card.appendChild(el("h3", null, "Changes per " + (r.columns.length && r.columns[0].daily ? "day" : "week")));
    var chartBox = el("div", "cis-chart");
    card.appendChild(chartBox);
    card.appendChild(el("h3", null, "Where runs fail"));
    card.appendChild(reportFailures(r));
    card.appendChild(el("h3", null, "By component"));
    card.appendChild(reportRows(r));
    var made = reportProduced(r, model);
    if (made) {
      card.appendChild(el("h3", null, "What was delivered"));
      card.appendChild(made);
    }

    var chart = null;
    card.cisDraw = function () {
      if (typeof echarts === "undefined") return;
      if (chart) { chart.resize(); return; }
      var text = cssVar("--text-color", "#333");
      var grid = cssVar("--light-grey", "#ddd");
      var ok = cssVar("--success-color", "#138347");
      var bad = cssVar("--error-color", "#cc0003");
      var labels = r.columns.map(function (col) {
        return colLabel({ start: new Date(col.start_ms).toISOString().slice(0, 10), daily: col.daily });
      });
      chart = echarts.init(chartBox);
      chart.setOption({
        animation: false,
        textStyle: { color: text },
        legend: { top: 0, textStyle: { color: text } },
        tooltip: { trigger: "axis", confine: true },
        grid: { left: 40, right: 48, top: 30, bottom: 24 },
        xAxis: { type: "category", data: labels, axisLabel: { color: text, fontSize: 10 } },
        yAxis: [
          { type: "value", minInterval: 1, axisLabel: { color: text, fontSize: 10 }, splitLine: { lineStyle: { color: grid } } },
          { type: "value", min: 0, max: 100, axisLabel: { color: text, fontSize: 10, formatter: "{value}%" }, splitLine: { show: false } },
        ],
        series: [
          { name: "Delivered", type: "bar", stack: "c", itemStyle: { color: ok },
            data: r.columns.map(function (x) { return x.delivered; }) },
          { name: "Failed", type: "bar", stack: "c", itemStyle: { color: bad },
            data: r.columns.map(function (x) { return x.failed; }) },
          { name: "In progress / stopped", type: "bar", stack: "c", itemStyle: { color: grid },
            data: r.columns.map(function (x) { return x.chains - x.delivered - x.failed; }) },
          { name: "Delivered %", type: "line", yAxisIndex: 1, connectNulls: true, itemStyle: { color: text },
            label: { show: true, color: text, fontSize: 10, formatter: function (x) { return x.value == null ? "" : x.value + "%"; } },
            data: r.columns.map(function (x) { return x.rate == null ? null : Math.round(x.rate * 100); }) },
        ],
      });
      window.addEventListener("resize", function () { chart.resize(); });
    };
    return card;
  }

  // --- charts shared by the Queue and Statistics tabs ---------------------------

  /** Waits for an agent by class, as bars; the classes past the queue wait alert's levels in its colors. */
  function drawWaitHistogram(box, bars, total, t) {
    var text = cssVar("--text-color", "#333");
    var grid = cssVar("--light-grey", "#ddd");
    var warn = cssVar("--warning-color", "#fe820a");
    var crit = cssVar("--error-color", "#cc0003");
    var chart = echarts.init(box);
    chart.setOption({
      animation: false,
      textStyle: { color: text },
      tooltip: {
        trigger: "axis", confine: true,
        formatter: function (ps) {
          if (!ps.length) return "";
          return "<b>Waited " + esc(ps[0].name) + "</b><br/>" + ps[0].value + " of " + total +
            " (" + pctShare(ps[0].value, total) + ")";
        },
      },
      grid: { left: 40, right: 12, top: 24, bottom: 24 },
      xAxis: { type: "category", data: bars.map(function (b) { return b.label; }), axisLabel: { color: text, fontSize: 11 } },
      yAxis: { type: "value", minInterval: 1, axisLabel: { color: text, fontSize: 10 }, splitLine: { lineStyle: { color: grid } } },
      series: [{
        type: "bar", barMaxWidth: 64,
        label: { show: true, position: "top", color: text, fontSize: 11 },
        data: bars.map(function (b) {
          var over = !t ? null
            : t.wait_critical_ms > 0 && b.from_ms >= t.wait_critical_ms ? crit : b.from_ms >= t.wait_ms ? warn : null;
          return { value: b.count, itemStyle: over ? { color: over } : undefined };
        }),
      }],
    });
    return chart;
  }

  /** The step of a flow whose builds queue longest in Jenkins (by the p90), null when none queued. */
  function slowestQueue(r) {
    var out = null;
    r.steps.forEach(function (s) {
      if (!s.queue_n && !s.queued_now) return;
      if (!out || (s.queue_p90_ms || 0) > (out.queue_p90_ms || 0)) out = s;
    });
    return out;
  }

  /** A flow's time to its last step per day or week (median), the period's median as a dashed line. */
  function drawLeadTrend(box, r) {
    var text = cssVar("--text-color", "#333");
    var grid = cssVar("--light-grey", "#ddd");
    var c = r.current;
    var labels = r.columns.map(function (col) {
      return colLabel({ start: new Date(col.start_ms).toISOString().slice(0, 10), daily: col.daily });
    });
    function mins(ms) { return Math.round(ms / 600) / 100; }
    var chart = echarts.init(box);
    chart.setOption({
      animation: false,
      textStyle: { color: text },
      tooltip: {
        trigger: "axis", confine: true,
        formatter: function (ps) {
          if (!ps.length) return "";
          var col = r.columns[ps[0].dataIndex];
          return "<b>" + esc(ps[0].name) + "</b><br/>" +
            (col.lead_median == null ? "no change delivered" : "median " + esc(fmtDur(col.lead_median)) +
              " <span style='opacity:.7'>(" + col.delivered + " delivered)</span>");
        },
      },
      grid: { left: 44, right: 64, top: 32, bottom: 24 },
      xAxis: { type: "category", data: labels, axisLabel: { color: text, fontSize: 10 } },
      yAxis: { type: "value", name: "min", scale: true, axisLabel: { color: text, fontSize: 10 }, splitLine: { lineStyle: { color: grid } } },
      series: [{
        name: "Median", type: "line", connectNulls: true, symbolSize: 6,
        label: { show: true, position: "top", color: text, fontSize: 10,
          formatter: function (x) { return fmtDur(r.columns[x.dataIndex].lead_median); } },
        labelLayout: { hideOverlap: true },
        data: r.columns.map(function (x) { return x.lead_median == null ? null : mins(x.lead_median); }),
        markLine: c.lead_median == null ? undefined : {
          symbol: "none", silent: true,
          lineStyle: { type: "dashed", color: text, opacity: 0.6 },
          label: { color: text, fontSize: 10, formatter: fmtDur(c.lead_median) },
          data: [{ yAxis: mins(c.lead_median) }],
        },
      }],
    });
    return chart;
  }

  // --- Statistics: a flow at a glance (tiles, stage times, trend, reliability, failures, queue) ---

  function statCard(title, sub) {
    var card = el("div", "cis-card");
    card.appendChild(C.annotate(el("h3", "cis-card__title", title)));
    if (sub) card.appendChild(el("p", "cis-muted cis-card__sub", sub));
    return card;
  }

  /** The stages that were most often the first to fail, over every step of the flow. */
  function topFailingStages(r, limit) {
    var rows = [];
    r.steps.forEach(function (s) {
      s.failures.forEach(function (f) {
        if (f.kind === "stage") rows.push({ stage: f.stage, step: s.name, count: f.count });
      });
    });
    rows.sort(function (a, b) { return b.count - a.count; });
    return rows.slice(0, limit);
  }

  function renderStatsFlow(model, r) {
    var c = r.current, p = r.previous;
    var last = r.steps[r.steps.length - 1].name;
    var unit = r.columns.length && r.columns[0].daily ? "day" : "week";
    var sec = el("section", "cis-section cis-stats");
    var head = el("div", "cis-section__head");
    head.appendChild(el("h2", null, r.title));
    head.appendChild(el("span", "cis-muted", r.steps.map(function (s) { return s.name; }).join(" → ") + " · " + period.label));
    sec.appendChild(head);

    var kpis = el("div", "cis-kpis cis-stats__kpis");
    kpis.appendChild(kpiTile("Time to " + last + ", median", c.lead_median, p.lead_median, fmtDur, true,
      "n=" + c.lead_n + " delivered"));
    kpis.appendChild(kpiTile("Success", c.rate, p.rate, pctOf, false,
      c.delivered + " of " + (c.delivered + c.failed) + " finished changes"));
    kpis.appendChild(kpiTile("Failed changes", c.failed, p.failed, fmtInt, true, period.label.toLowerCase()));
    var slow = slowestQueue(r);
    if (slow) {
      // the step changes queue for: what waits for it now, and how long its builds usually queue
      var tile = kpiTile("Queue: " + slow.name, slow.queued_now, null, fmtInt, true,
        slow.queue_n ? "p90 wait " + fmtDur(slow.queue_p90_ms) + ", longest " + fmtDur(slow.queue_max_ms) : null, "now");
      tile.querySelector(".cis-kpi__delta").textContent = slow.queued_now
        ? "in the Jenkins queue now, longest " + fmtDur(slow.queued_longest_ms) : "nothing in the Jenkins queue now";
      kpis.appendChild(tile);
    } else {
      kpis.appendChild(kpiTile("In progress", c.open, null, fmtInt, true, "started in the period, not finished"));
    }
    sec.appendChild(kpis);

    var draws = [];
    var top = el("div", "cis-stats__row cis-stats__row--wide");
    var dist = statCard("Stage duration distribution", "Successful executions of each stage · each step on its own scale");
    dist.appendChild(reportStageTimes(r) || el("p", "cis-muted", "No stage data in this period."));
    top.appendChild(dist);
    var trend = statCard(r.steps[0].name + " → " + last + " (median)", "Per " + unit + " · dashed: the period's median");
    if (r.columns.some(function (x) { return x.lead_median != null; })) {
      var trendBox = el("div", "cis-chart cis-stats__chart");
      trend.appendChild(trendBox);
      draws.push(function () { return drawLeadTrend(trendBox, r); });
    } else {
      trend.appendChild(el("p", "cis-muted", "No change was delivered in this period."));
    }
    top.appendChild(trend);
    sec.appendChild(top);

    var bottom = el("div", "cis-stats__row");
    var rel = statCard("Reliability by stage", "Passed / failed · of the executions of each stage");
    rel.appendChild(reportStageReliability(r) || el("p", "cis-muted", "No stage data in this period."));
    bottom.appendChild(rel);

    var fail = statCard("Top failing stages", "The first stage to fail in a failed run");
    var failing = topFailingStages(r, 5);
    if (!failing.length) {
      fail.appendChild(el("p", "cis-good", "No stage failed in this period."));
    } else {
      var list = el("ol", "cis-toplist");
      failing.forEach(function (f, i) {
        var li = el("li");
        li.appendChild(el("span", "cis-toplist__rank", (i < 9 ? "0" : "") + (i + 1)));
        var name = el("span", "cis-toplist__name", f.stage);
        name.title = f.stage + " (" + f.step + ")";
        li.appendChild(name);
        li.appendChild(el("span", "cis-toplist__step cis-muted", f.step));
        li.appendChild(el("span", "cis-toplist__count", String(f.count)));
        list.appendChild(li);
      });
      fail.appendChild(list);
    }
    bottom.appendChild(fail);

    var queue;
    if (slow && slow.queue_n) {
      // how long the builds of that step's jobs were in the Jenkins queue (e.g. a job that runs one at a time)
      queue = statCard("Queue: " + slow.name, "Builds by their time in the Jenkins queue · median " +
        fmtDur(slow.queue_median_ms) + " · p90 " + fmtDur(slow.queue_p90_ms));
      C.annotate(queue.querySelector(".cis-card__sub"));
      var waitBox = el("div", "cis-chart cis-stats__chart");
      queue.appendChild(waitBox);
      queue.appendChild(el("p", "cis-muted cis-note", slow.queue_waited + " of " + slow.queue_n + " builds of the " +
        slow.name + " jobs waited a minute or more (blocked, e.g. one build at a time, or for an agent); the longest " +
        fmtDur(slow.queue_max_ms) + "." + (slow.prev_queue_p90_ms != null ? " p90 " + period.before + ": " +
        fmtDur(slow.prev_queue_p90_ms) + "." : "")));
      draws.push(function () { return drawWaitHistogram(waitBox, slow.queue_histogram, slow.queue_n, null); });
    } else {
      var q = model.queue;
      var hist = (q && q.wait_histogram) || [];
      var total = hist.reduce(function (n, b) { return n + b.count; }, 0);
      queue = statCard("Queue: waits for an agent", "Builds and node blocks by their wait · the whole Jenkins");
      if (!total) {
        queue.appendChild(el("p", "cis-muted", "Nothing left the queue in this period."));
      } else if (total === hist[0].count) {
        queue.appendChild(el("p", "cis-good", "All " + total + " got an agent in under a minute."));
      } else {
        var histBox = el("div", "cis-chart cis-stats__chart");
        queue.appendChild(histBox);
        queue.appendChild(el("p", "cis-muted cis-note", hist[0].count + " of " + total + " (" +
          pctShare(hist[0].count, total) + ") got an agent in under a minute; the chart: the rest."));
        draws.push(function () { return drawWaitHistogram(histBox, hist.slice(1), total, q.thresholds); });
      }
    }
    bottom.appendChild(queue);
    sec.appendChild(bottom);

    var charts = [];
    sec.cisDraw = function () {
      if (typeof echarts === "undefined") return;
      if (charts.length) { charts.forEach(function (ch) { ch.resize(); }); return; }
      draws.forEach(function (d) { charts.push(d()); });
      window.addEventListener("resize", function () { charts.forEach(function (ch) { ch.resize(); }); });
    };
    return sec;
  }

  function renderStats(model) {
    var box = el("div", "cis-stats-page");
    var draws = [];
    model.report.forEach(function (r) {
      var sec = renderStatsFlow(model, r);
      box.appendChild(sec);
      draws.push(sec.cisDraw);
    });
    box.cisDraw = function () { draws.forEach(function (d) { d(); }); };
    return box;
  }

  function renderReport(model) {
    var box = el("div", "cis-report-page");
    box.appendChild(el("p", "cis-muted cis-note",
      period.label + ", compared with " + period.before + ". A change is one run of a flow's first step; it is " +
      "delivered when every step after it passed. Runs: every run of a step for those changes, retries included. " +
      "Thresholds: Manage Jenkins → System → CI Stability → Summary tab settings."));
    var draws = [];
    model.report.forEach(function (r) {
      var card = renderReportFlow(r, model);
      box.appendChild(card);
      if (card.cisDraw) draws.push(card.cisDraw);
    });
    box.cisDraw = function () { draws.forEach(function (d) { d(); }); };
    return box;
  }

  function load(root, wasRunning) {
    var url = root.getAttribute("data-stats-url") + "?schedule=" + encodeURIComponent(C.periodKey());
    fetch(url, { credentials: "same-origin", headers: { Accept: "application/json" } })
      .then(function (r) {
        if (!r.ok) throw new Error("HTTP " + r.status);
        return r.json();
      })
      .then(function (model) {
        if (wasRunning && !model.rescan.running) {
          window.location.reload(); // re-enables the button and shows the new data
          return;
        }
        render(root, model);
        if (model.rescan.running) {
          setTimeout(function () { load(root, true); }, 3000);
        }
      })
      .catch(function (e) {
        root.textContent = "";
        root.appendChild(el("p", "cis-bad", "Cannot load stats.json: " + e.message));
      });
  }

  document.addEventListener("DOMContentLoaded", function () {
    var root = document.getElementById("cis-root");
    if (root) load(root, false);
    // Import…: a modal dialog; the System page's "Import YAML" links to #import-config and opens it
    document.querySelectorAll("[data-cis-dialog]").forEach(function (b) {
      b.addEventListener("click", function () {
        var d = document.getElementById(b.getAttribute("data-cis-dialog"));
        if (d && d.showModal) d.showModal();
      });
    });
    document.querySelectorAll("[data-cis-close]").forEach(function (b) {
      b.addEventListener("click", function () {
        var d = document.getElementById(b.getAttribute("data-cis-close"));
        if (d) d.close();
      });
    });
    document.querySelectorAll("dialog.cis-dialog").forEach(function (d) {
      d.addEventListener("click", function (e) { if (e.target === d) d.close(); }); // a click on the backdrop
    });
    var target = location.hash && document.getElementById(location.hash.substring(1));
    if (target) {
      var dlg = target.closest("dialog");
      if (dlg && dlg.showModal) dlg.showModal();
      target.scrollIntoView();
    }
    // Export ▾: a button that opens its menu; closes on a click elsewhere or Escape
    function closeMenus(except) {
      document.querySelectorAll("[data-cis-menu]").forEach(function (b) {
        var m = document.getElementById(b.getAttribute("data-cis-menu"));
        if (!m || m === except) return;
        m.hidden = true;
        b.setAttribute("aria-expanded", "false");
      });
    }
    document.querySelectorAll("[data-cis-menu]").forEach(function (b) {
      b.addEventListener("click", function (e) {
        e.stopPropagation();
        var m = document.getElementById(b.getAttribute("data-cis-menu"));
        if (!m) return;
        closeMenus(m);
        m.hidden = !m.hidden;
        b.setAttribute("aria-expanded", m.hidden ? "false" : "true");
      });
    });
    document.addEventListener("click", function (e) {
      if (!e.target.closest(".cis-menu__items")) closeMenus(null);
    });
    document.addEventListener("keydown", function (e) {
      if (e.key === "Escape") closeMenus(null);
    });
  });
})();

/*
 * CI Stability dashboard: renders /ci-stability/stats.json (the server model) into KPI tiles and, per
 * section, either small-multiple charts with exact value labels (one per row) or an overview chart + table.
 * No inline script (CSP); text goes through textContent, tooltip HTML through esc().
 */
(function () {
  "use strict";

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

  // --- formatting ---------------------------------------------------------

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
  function colLabel(c) {
    var md = c.start.slice(5);
    if (!c.daily) return "W " + md;
    var d = new Date(c.start + "T00:00:00Z");
    return WEEKDAY[d.getUTCDay()] + " " + md;
  }
  function colTitle(c) {
    return c.daily ? "Day " + c.start + " (UTC)" : "Week starting Monday " + c.start + " (UTC)";
  }
  function esc(s) {
    return String(s).replace(/[&<>"']/g, function (ch) {
      return { "&": "&amp;", "<": "&lt;", ">": "&gt;", '"': "&quot;", "'": "&#39;" }[ch];
    });
  }

  // --- DOM / prefs helpers ------------------------------------------------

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
  /** The time axis: "days" (30 daily columns) or "weeks" (26 weekly); shared with the job page. */
  function schedulePref() {
    return loadPref("schedule", "days") === "weeks" ? "weeks" : "days";
  }
  var SCHEDULES = ["days", "weeks"];
  var SCHEDULE_LABEL = { days: "Days (30)", weeks: "Weeks (26)" };

  function savePref(key, value) {
    try {
      window.localStorage.setItem("ci-stability." + key, value);
    } catch (e) {
      /* private mode, blocked storage: the choice just is not remembered */
    }
  }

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

  function kpiTile(label, cur, prev, fmt, betterLower, note) {
    var tile = el("div", "cis-kpi");
    tile.appendChild(el("div", "cis-kpi__label", label));
    tile.appendChild(el("div", "cis-kpi__value", fmt(cur)));
    var d = el("div", "cis-kpi__delta");
    if (cur != null && prev != null && cur !== prev) {
      var up = cur > prev;
      var good = betterLower ? !up : up;
      d.textContent = (up ? "▲ " : "▼ ") + "from " + fmt(prev);
      d.classList.add(good ? "cis-good" : "cis-bad");
    } else {
      d.textContent = prev == null ? "no data the 7 days before" : "same as the 7 days before";
    }
    tile.appendChild(d);
    if (note) tile.appendChild(el("div", "cis-kpi__note", note));
    return tile;
  }

  function renderKpis(section) {
    var box = el("div", "cis-kpis");
    section.lanes.forEach(function (laneObj) {
      var k = section.kpi[laneObj.key];
      var c = k.current, p = k.previous;
      var pre = section.lanes.length > 1 ? laneObj.name + " " : "";
      box.appendChild(kpiTile(pre + "runs, 7 days", c.runs, p.runs, fmtInt, false));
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
        (state.metric.success ? "Durations are over successful runs only (time to pass). " : "") +
        "Faded points: partial period. Hover for counts.";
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

  function renderStatus(model) {
    var box = el("div");
    var p = el("p", "cis-muted cis-status");
    var r = model.rescan;
    var parts = [model.stored_runs + " runs stored", "updated " + fmtTime(model.generated_ms)];
    if (r.running) {
      parts.push("recalculating… " + r.jobs + " jobs, " + r.runs + " runs so far");
    } else if (r.error) {
      parts.push("last recalculation failed: " + r.error);
    } else if (r.finished_ms) {
      parts.push("last recalculation " + fmtTime(r.finished_ms) + ": " + r.jobs + " jobs, " + r.runs + " runs");
    }
    p.textContent = parts.join(" · ");
    box.appendChild(p);

    var imp = model["import"];
    if (imp && imp.message) {
      box.appendChild(el("p", imp.error ? "cis-bad" : "cis-good", imp.message + " (" + fmtTime(imp.at_ms) + ")"));
    }

    var period = el("div", "cis-controls");
    period.appendChild(el("span", "cis-muted", "Period:"));
    var periodBar = el("div", "cis-tabs");
    tabs(periodBar, SCHEDULES, model.schedule === "weeks" ? "weeks" : "days",
      function (k) { return SCHEDULE_LABEL[k]; },
      function (k) {
        savePref("schedule", k);
        load(document.getElementById("cis-root"), false);
      });
    period.appendChild(periodBar);
    box.appendChild(period);

    var legend = el("p", "cis-muted cis-legend");
    legend.appendChild(document.createTextNode(model.schedule === "weeks"
      ? "Columns: weeks (from Monday, UTC), the last 26 up to this one; KPI tiles: the last 7 days. "
      : "Columns: days (UTC), the last 30 up to today; KPI tiles: the last 7 days. "));
    legend.appendChild(el("span", "cis-unknown", "—"));
    legend.appendChild(document.createTextNode(" no recorded history · "));
    legend.appendChild(el("span", "cis-partial", "italic / faded"));
    legend.appendChild(document.createTextNode(" partial period (some runs were not recorded) · – no value (e.g. no successful run)."));
    box.appendChild(legend);
    return box;
  }

  /** Active alerts (WARNING / CRITICAL), most recent first; each opens its job page. */
  function renderAlerts(model) {
    var alerts = model.alerts || [];
    var box = el("div", "cis-alerts");
    if (!alerts.length) {
      box.appendChild(el("p", "cis-good cis-alerts__none", "✓ No active alerts."));
      return box;
    }
    box.appendChild(el("h2", null, "Active alerts (" + alerts.length + ")"));
    alerts.forEach(function (a) {
      var item = el("div", "cis-alert cis-alert--" + a.level.toLowerCase());
      item.appendChild(el("span", "cis-alert__level", a.level));
      var what = el("span", "cis-alert__what");
      what.appendChild(jobLink(a.view + " / " + a.row, a.project));
      what.appendChild(document.createTextNode(" · " + a.lane + " — " + a.rule + ": " + a.value));
      item.appendChild(what);
      var more = el("span", "cis-muted cis-alert__detail", a.detail + " · since " + fmtTime(a.since_ms));
      item.appendChild(more);
      box.appendChild(item);
    });
    return box;
  }

  function render(root, model) {
    root.textContent = "";
    root.appendChild(renderStatus(model));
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
    root.appendChild(renderAlerts(model));
    (model.flows || []).forEach(function (f) {
      var card = renderFlow(model, f);
      root.appendChild(card);
      if (card.cisDraw) card.cisDraw();
    });
    model.sections.forEach(function (s) {
      var card = renderSection(model, s);
      root.appendChild(card);
      if (card.cisDraw) card.cisDraw();
    });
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
    kpis.appendChild(kpiTile("Lead time to " + last + ", median", c.lead_median, p.lead_median, fmtDur, true, "n=" + (c.lead_n || 0) + " delivered, 7 days"));
    kpis.appendChild(kpiTile("p90", c.lead_p90, p.lead_p90, fmtDur, true));
    kpis.appendChild(kpiTile("Delivered, 7 days", c.delivered, p.delivered, fmtInt, false));
    kpis.appendChild(kpiTile("Failed, 7 days", c.failed, p.failed, fmtInt, true));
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
    card.appendChild(el("p", "cis-muted cis-note",
      "Lead time: from the start of the " + flow.steps[0] + " run to the successful end of the step; over delivered chains. Hover for counts."));
    card.appendChild(el("h3", null, "Recent chains"));
    card.appendChild(chainsTable(model, flow));

    function draw() {
      tabs(viewBar, VIEWS, state.view, function (v) { return VIEW_LABEL[v]; }, function (v) { state.view = v; savePref("view", v); draw(); });
      tabs(metricBar, metrics, state.metric, function (m) { return m.label; }, function (m) { state.metric = m; draw(); });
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

  function load(root, wasRunning) {
    var url = root.getAttribute("data-stats-url") + "?schedule=" + schedulePref();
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
    // "Import YAML" on the System page links here: open that panel
    var target = location.hash && document.getElementById(location.hash.substring(1));
    if (target && target.tagName === "DETAILS") target.open = true;
  });
})();

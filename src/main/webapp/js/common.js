/*
 * CI Stability: what the overview (dashboard.js) and the job page (job.js) share. The period is one setting for
 * every page: its choices, labels and KPI window come from the server ("period" in stats.json / job.json,
 * DashboardModel.Schedule); this file only remembers the choice and draws the bar.
 * No inline script (CSP); text goes through textContent, tooltip HTML through esc().
 */
(function () {
  "use strict";

  var DAY = 86400000;
  var WEEKDAY = ["Su", "Mo", "Tu", "We", "Th", "Fr", "Sa"];

  // --- formatting ---------------------------------------------------------

  function pad(n) {
    return (n < 10 ? "0" : "") + n;
  }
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
    var h = Math.floor(m / 60);
    if (h < 48) return h + "h " + pad(m % 60) + "m";
    return Math.floor(h / 24) + "d " + (h % 24) + "h";
  }
  function fmtTime(ms) {
    if (ms == null) return "—";
    return new Date(ms).toISOString().replace("T", " ").replace(/:\d\d\.\d+Z$/, " UTC");
  }
  function colLabel(c) {
    var md = c.start.slice(5);
    if (!c.daily) return "W " + md;
    return WEEKDAY[new Date(c.start + "T00:00:00Z").getUTCDay()] + " " + md;
  }
  function colTitle(c) {
    return c.daily ? "Day " + c.start + " (UTC)" : "Week starting Monday " + c.start + " (UTC)";
  }
  /** [from, to) of a column (UTC). */
  function colRange(c) {
    var from = Date.parse(c.start + "T00:00:00Z");
    return { from: from, to: from + (c.daily ? 1 : 7) * DAY };
  }
  function esc(s) {
    return String(s).replace(/[&<>"']/g, function (ch) {
      return { "&": "&amp;", "<": "&lt;", ">": "&gt;", '"': "&quot;", "'": "&#39;" }[ch];
    });
  }

  // --- DOM / prefs --------------------------------------------------------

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
      /* private mode, blocked storage: the choice just is not remembered */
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

  // --- the period (one for every page) -----------------------------------

  /** The remembered period key, sent as ?schedule=; the server falls back to its default for an unknown one. */
  function periodKey() {
    return loadPref("period", "");
  }

  /** "Period [This week] [This month] [7 days] …" from the model's period; a pick is remembered, then onPick(). */
  function periodBar(period, onPick) {
    var box = el("div", "cis-controls cis-header__period");
    box.appendChild(el("span", "cis-muted", "Period"));
    var bar = el("div", "cis-tabs");
    box.appendChild(bar);
    var keys = period.options.map(function (o) { return o.key; });
    var labels = {};
    period.options.forEach(function (o) { labels[o.key] = o.label; });
    tabs(bar, keys, period.key, function (k) { return labels[k]; }, function (k) {
      savePref("period", k);
      onPick(k);
    });
    return box;
  }

  // --- KPI tiles ----------------------------------------------------------

  /** A tile: the value, the change against the period before ({@code before}: "the 7 days before"). */
  function kpiTile(label, cur, prev, fmt, betterLower, note, before) {
    var tile = el("div", "cis-kpi");
    tile.appendChild(el("div", "cis-kpi__label", label));
    tile.appendChild(el("div", "cis-kpi__value", fmt(cur)));
    var d = el("div", "cis-kpi__delta");
    if (cur != null && prev != null && cur !== prev) {
      var up = cur > prev;
      d.textContent = (up ? "▲ " : "▼ ") + "from " + fmt(prev);
      d.classList.add((betterLower ? !up : up) ? "cis-good" : "cis-bad");
    } else if (before) {
      d.textContent = prev == null ? "no data " + before : "same as " + before;
    }
    tile.appendChild(d);
    if (note) tile.appendChild(el("div", "cis-kpi__note", note));
    return tile;
  }

  // --- charts -------------------------------------------------------------

  /** A click anywhere in a chart's column: onPick(column index); the pointer shows it is clickable. */
  function onColumnClick(chart, onPick) {
    chart.getZr().on("click", function (e) {
      var pt = [e.offsetX, e.offsetY];
      if (!chart.containPixel("grid", pt)) return;
      var idx = chart.convertFromPixel({ xAxisIndex: 0, yAxisIndex: 0 }, pt)[0];
      if (idx != null && idx >= 0) onPick(Math.round(idx));
    });
    chart.getZr().on("mousemove", function (e) {
      chart.getZr().setCursorStyle(chart.containPixel("grid", [e.offsetX, e.offsetY]) ? "pointer" : "default");
    });
  }

  window.CiStability = {
    DAY: DAY,
    fmtInt: fmtInt,
    fmtPct: fmtPct,
    fmtDur: fmtDur,
    fmtTime: fmtTime,
    colLabel: colLabel,
    colTitle: colTitle,
    colRange: colRange,
    esc: esc,
    el: el,
    cssVar: cssVar,
    loadPref: loadPref,
    savePref: savePref,
    tabs: tabs,
    periodKey: periodKey,
    periodBar: periodBar,
    kpiTile: kpiTile,
    onColumnClick: onColumnClick,
  };
})();

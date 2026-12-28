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
  /**
   * What the address says after "#", as "tab=lifecycle&process=api-78": a link to a tab and what is selected in
   * it. {} when there is nothing, or the "#" names an element of the page.
   */
  function hashGet() {
    var out = {};
    try {
      var h = String(window.location.hash || "").replace(/^#/, "");
      if (h.indexOf("=") < 0) return out;
      new URLSearchParams(h).forEach(function (v, k) { out[k] = v; });
    } catch (e) {
      /* no address to read: nothing is linked to */
    }
    return out;
  }
  /** Writes values into the address after "#" (null removes one) without a reload or a history entry. */
  function hashSet(values) {
    try {
      var now = hashGet();
      Object.keys(values).forEach(function (k) {
        if (values[k] == null || values[k] === "") delete now[k];
        else now[k] = values[k];
      });
      var text = Object.keys(now).map(function (k) { return k + "=" + encodeURIComponent(now[k]); }).join("&");
      window.history.replaceState(null, "", window.location.pathname + window.location.search + (text ? "#" + text : ""));
    } catch (e) {
      /* the address cannot be changed here: the link is just not kept */
    }
  }
  // --- annotations: what the statistics mean -------------------------------

  /** The terms the pages use, each with the words that name it in a label and one plain explanation. */
  var TERMS = [
    { key: "median", match: /\bmedian\b|\bp50\b/i,
      text: "Median (p50): half of the times are shorter than this, half are longer. The typical time: a few very slow ones do not move it." },
    { key: "p90", match: /\bp90\b/i,
      text: "p90: 9 of 10 times are shorter than this, the slowest 10% are longer. How slow the slow ones are." },
    { key: "mean", match: /\bmean\b|\bavg\b|\baverage\b/i,
      text: "Mean (average): all the times added up, divided by how many there are. A few very slow ones pull it up, so it is often above the median." },
    { key: "rate", match: /\bsuccess rate\b/i,
      text: "Success rate: passed runs out of passed + unstable + failed. Aborted and not-built runs are not counted." },
    { key: "flaky", match: /\bflaky\b/i,
      text: "Flaky: revisions that failed and then passed with no change in the code, so the result did not depend on the code." },
  ];

  /** The explanations of the terms a label names ("Agent wait, p90" -> p90), in the order above. */
  function explain(label) {
    var out = [];
    TERMS.forEach(function (t) {
      if (t.match.test(label)) out.push(t.text);
    });
    return out;
  }

  /**
   * Gives an element an explanation shown at once while the pointer is on it or it has the keyboard focus (a
   * title would only show after a second, and not on focus): dotted underline, the text for screen readers.
   */
  function tip(e, text) {
    e.classList.add("cis-term");
    e.setAttribute("data-cis-tip", text);
    e.setAttribute("aria-description", text);
    return e;
  }

  /** Marks an element whose text names a term: its explanation as a tip. */
  function annotate(e, label) {
    var texts = explain(label == null ? e.textContent : label);
    return texts.length ? tip(e, texts.join("\n\n")) : e;
  }

  var tipBox = null;
  function showTip(target) {
    if (!tipBox) {
      tipBox = el("div", "cis-tip");
      tipBox.setAttribute("role", "tooltip");
      document.body.appendChild(tipBox);
    }
    tipBox.textContent = target.getAttribute("data-cis-tip");
    tipBox.hidden = false;
    // below the element, inside the window; above it when there is no room below
    var r = target.getBoundingClientRect();
    var w = tipBox.offsetWidth, h = tipBox.offsetHeight, gap = 6;
    var left = Math.min(Math.max(8, r.left), Math.max(8, window.innerWidth - w - 8));
    var top = r.bottom + gap + h > window.innerHeight && r.top - gap - h > 0 ? r.top - gap - h : r.bottom + gap;
    tipBox.style.left = left + "px";
    tipBox.style.top = top + "px";
  }
  function hideTip() {
    if (tipBox) tipBox.hidden = true;
  }
  function tipTarget(e) {
    return e.target && e.target.closest ? e.target.closest("[data-cis-tip]") : null;
  }
  document.addEventListener("mouseover", function (e) {
    var t = tipTarget(e);
    if (t) showTip(t);
  });
  document.addEventListener("mouseout", function (e) {
    var t = tipTarget(e);
    if (t && !t.contains(e.relatedTarget)) hideTip();
  });
  document.addEventListener("focusin", function (e) {
    var t = tipTarget(e);
    if (t) showTip(t);
  });
  document.addEventListener("focusout", hideTip);
  document.addEventListener("keydown", function (e) {
    if (e.key === "Escape") hideTip();
  });
  window.addEventListener("scroll", hideTip, true);

  function tabs(bar, items, current, label, onPick) {
    bar.textContent = "";
    items.forEach(function (it) {
      var b = el("button", "jenkins-button jenkins-button--tertiary cis-tab", label(it));
      b.type = "button";
      annotate(b);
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

  /** "Period [7 days ▾]": a drop-down of the model's period choices; a pick is remembered, then onPick(). */
  function periodBar(period, onPick) {
    var box = el("label", "cis-header__period");
    box.appendChild(el("span", "cis-muted", "Period"));
    var wrap = el("div", "jenkins-select");
    var sel = el("select", "jenkins-select__input");
    period.options.forEach(function (o) {
      var opt = el("option", null, o.label);
      opt.value = o.key;
      sel.appendChild(opt);
    });
    sel.value = period.key;
    sel.addEventListener("change", function () {
      savePref("period", sel.value);
      onPick(sel.value);
    });
    wrap.appendChild(sel);
    box.appendChild(wrap);
    return box;
  }

  // --- KPI tiles ----------------------------------------------------------

  /** A tile: the value, the change against the period before ({@code before}: "the 7 days before"). */
  function kpiTile(label, cur, prev, fmt, betterLower, note, before) {
    var tile = el("div", "cis-kpi");
    var name = el("span", null, label);
    var head = el("div", "cis-kpi__label");
    head.appendChild(annotate(name, label + " " + (note || "")));
    tile.appendChild(head);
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
    hashGet: hashGet,
    hashSet: hashSet,
    savePref: savePref,
    tabs: tabs,
    explain: explain,
    tip: tip,
    annotate: annotate,
    periodKey: periodKey,
    periodBar: periodBar,
    kpiTile: kpiTile,
    onColumnClick: onColumnClick,
  };
})();

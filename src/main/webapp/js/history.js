/*
 * CI Stability: the Lifecycle tab (page "history"). The recent chains of the delivery flows ("processes") as a list, the selected
 * one drawn as a pyramid (a tier per flow step, a box per stage of its run) with a side panel, and a detail view
 * of one process (its stages as a timeline, each against the period's median and p90).
 * Everything comes from stats.json: flows[].chains (runs with their stages and what they produced) and
 * report[].steps (stage statistics).
 * Loaded before dashboard.js, which adds the page when a flow is configured. No inline script; text through
 * textContent.
 */
(function () {
  "use strict";

  var C = window.CiStability;
  var el = C.el, fmtDur = C.fmtDur, fmtTime = C.fmtTime;

  /** A stage that passed and usually takes less than this is folded into "+N short stages". */
  var SHORT_MS = 10000;
  var LIVE_MS = 15000;
  var DAY = C.DAY;

  /** Kept while the page is open, across re-renders (Live reloads the model). */
  var state = { sel: null, detail: false, row: "", status: "", author: "", query: "", scroll: null };
  var liveTimer = null;

  var STATUS = {
    delivered: { text: "Success", cls: "ok", icon: "✓" },
    unstable: { text: "Unstable", cls: "warn", icon: "!" }, // delivered, with a run that did not end in SUCCESS
    failed: { text: "Failed", cls: "fail", icon: "✕" },
    // the three of a process that has not ended; their icons are drawn (drawn()), not characters of a font
    running: { text: "Running", cls: "run", icon: "" }, // its next build runs now: a turning ring
    waiting: { text: "Waiting", cls: "next", icon: "" }, // no build of its next step is queued or running yet: a dashed ring
    queued: { text: "In queue", cls: "queue", icon: "" }, // its next build sits in the Jenkins queue: an hourglass
    stopped: { text: "Stopped", cls: "stop", icon: "■" },
  };

  /** How a build's result or a stage's status is drawn: ok, warn (unstable), abort, run, none (did not run), fail. */
  function stateOf(result) {
    return result === "SUCCESS" ? "ok" : result === "UNSTABLE" ? "warn" : result === "ABORTED" ? "abort"
      : result === "NOT_EXECUTED" || result === "NOT_BUILT" ? "none"
      : result === "IN_PROGRESS" || result === "PAUSED_PENDING_INPUT" || result === "QUEUED" ? "run" : "fail";
  }
  /** The state of the step a process is at and has not passed: its build runs, is queued, or is not there yet. */
  function isOpen(st) { return st === "run" || st === "queue" || st === "next"; }
  /** Several states as one, the worst first: a tier of its boxes, a box of its stages. */
  function worst(states) {
    var order = ["fail", "warn", "abort", "run", "queue", "next", "ok"];
    for (var i = 0; i < order.length; i++) if (states.indexOf(order[i]) >= 0) return order[i];
    return "none";
  }
  /**
   * The status a process is listed with: the chain's; "unstable" for a delivered one with a run that is not
   * SUCCESS; for a waiting one "queued" when its next build is in the Jenkins queue, "running" when it runs.
   */
  function statusKey(p) {
    var c = p.chain;
    if (c.status === "waiting" && c.live) return c.live.state === "queued" ? "queued" : "running";
    if (c.status === "delivered" && c.hits.some(function (h) { return h.result !== "SUCCESS"; })) return "unstable";
    return c.status;
  }

  function runUrl(root, job, number) {
    return root + "/job/" + job.split("/").map(encodeURIComponent).join("/job/") + "/" + number + "/";
  }
  function initials(name) {
    var parts = String(name || "?").split(/[\s._-]+/).filter(Boolean);
    return ((parts[0] || "?").charAt(0) + (parts.length > 1 ? parts[1].charAt(0) : "")).toUpperCase();
  }
  function shortJob(job) {
    return job.split("/").slice(0, 2).join("/");
  }
  function link(text, href, cls) {
    var a = el("a", cls || null, text);
    a.href = href;
    return a;
  }
  function jobUrl(root, job) {
    return root + "/job/" + job.split("/").map(encodeURIComponent).join("/job/") + "/";
  }
  /** A link that leaves Jenkins (the pull request in Bitbucket). */
  function outLink(text, href, cls) {
    var a = link(text, href, cls);
    a.target = "_blank";
    a.rel = "noopener";
    return a;
  }
  var MONTH = ["Jan", "Feb", "Mar", "Apr", "May", "Jun", "Jul", "Aug", "Sep", "Oct", "Nov", "Dec"];
  /**
   * "28 Dec 11:02": a moment short, in the viewer's own time zone (the browser's); the year only when it is not this one.
   * With sameDayAs (a moment): "11:02" alone when it is on that day, the date is already written there.
   */
  function fmtClock(ms, sameDayAs) {
    var d = new Date(ms);
    function pad(n) { return (n < 10 ? "0" : "") + n; }
    if (sameDayAs != null && new Date(sameDayAs).toDateString() === d.toDateString()) {
      return pad(d.getHours()) + ":" + pad(d.getMinutes());
    }
    return d.getDate() + " " + MONTH[d.getMonth()] +
      (d.getFullYear() !== new Date().getFullYear() ? " " + d.getFullYear() : "") +
      " " + pad(d.getHours()) + ":" + pad(d.getMinutes());
  }
  /** "UTC+3", "UTC-3:30", "UTC": the zone fmtClock writes in (the browser's, at that moment). */
  function zoneName(ms) {
    var off = -new Date(ms).getTimezoneOffset();
    if (!off) return "UTC";
    var a = Math.abs(off), m = a % 60;
    return "UTC" + (off < 0 ? "-" : "+") + Math.floor(a / 60) + (m ? ":" + (m < 10 ? "0" : "") + m : "");
  }
  /** A moment as a short clock time, the whole of it on hover. */
  function clock(ms, cls, what) {
    var e = el("span", cls || "cis-h-mono", fmtClock(ms));
    e.title = (what ? what + " " : "") + fmtTime(ms);
    return e;
  }
  /** "in queue 12m · 2 ahead" / "running 12m": what a waiting process waits for (chain.live). */
  function liveText(model, live) {
    var t = fmtDur(Math.max(0, model.generated_ms - live.since_ms));
    if (live.state !== "queued") return "running " + t;
    return "in queue " + t + (live.ahead ? " · " + live.ahead + " ahead" : "");
  }
  function liveTitle(live) {
    if (live.state !== "queued") return live.job + " #" + live.number + " is running since " + fmtTime(live.since_ms);
    return live.job + ": in the Jenkins queue since " + fmtTime(live.since_ms) +
      (live.ahead ? " · " + live.ahead + " queued before it" : " · the next to start") +
      (live.running ? " · " + live.running + " running now" : "") + (live.why ? "\n" + live.why : "");
  }

  // --- the model: processes ----------------------------------------------

  /** Stage statistics of a flow's step from the report (median, p90 by stage name), {} without them. */
  function stageStats(model, flowId, k) {
    var out = {};
    (model.report || []).forEach(function (r) {
      if (r.id !== flowId || !r.steps[k]) return;
      r.steps[k].stages.forEach(function (s) { out[s.name] = s; });
    });
    return out;
  }

  /** Every recent chain of every flow, newest first, with its pull request when the flow has features. */
  function processes(model) {
    var out = [];
    (model.flows || []).forEach(function (flow) {
      var prOf = {};
      if (flow.features) {
        flow.features.items.forEach(function (f) {
          (f.runs || []).forEach(function (r) { prOf[r.job + "#" + r.number] = f; });
        });
      }
      (flow.chains || []).forEach(function (c) {
        var first = c.hits[0];
        var build = c.row + " #" + first.number + (first.revision ? " (" + String(first.revision).slice(0, 7) + ")" : "");
        var feature = null;
        c.hits.forEach(function (h) { feature = feature || prOf[h.job + "#" + h.number] || null; });
        out.push({
          key: flow.id + "|" + first.job + "#" + first.number,
          flow: flow, chain: c, feature: feature, pulls: c.pulls || [],
          slug: c.row + "-" + first.number, // in a link to the process: "#tab=lifecycle&process=api-78"
          author: feature && feature.pr.author ? feature.pr.author : "",
          id: build, // "api #78 (ab12cd3)": the row, the first build's number, its commit
        });
      });
    });
    out.sort(function (a, b) { return b.chain.start_ms - a.chain.start_ms; });
    return out;
  }

  /**
   * The steps of a process: for each flow step its run (or none), a state (ok, fail; of the step expected next:
   * run when its build runs, queue when it is queued, next when there is none yet; none: not reached) and its stages; a step without a run lists the stages its runs usually have.
   */
  function stepsOf(model, p) {
    var c = p.chain;
    return p.flow.steps.map(function (name, k) {
      var hit = c.hits[k] || null;
      var stats = stageStats(model, p.flow.id, k);
      var next = !hit && c.status === "waiting" && k === c.hits.length;
      var live = next && c.live ? c.live : null;
      var st = hit ? stateOf(hit.result) : next ? (!live ? "next" : live.state === "queued" ? "queue" : "run") : "none";
      var stages;
      if (hit && hit.stages && hit.stages.length) {
        stages = hit.stages.map(function (s) {
          var cls = stateOf(s.status);
          var ran = s.status !== "NOT_EXECUTED";
          return { name: s.name, state: cls, status: s.status, ms: ran ? s.duration_ms : null,
            end: ran && s.start_ms ? s.start_ms + s.duration_ms : null, stat: stats[s.name] || null };
        });
      } else {
        stages = Object.keys(stats).map(function (n) { return { name: n, state: hit ? st : "none", status: null, ms: null, stat: stats[n] }; });
      }
      return { name: name, index: k, hit: hit, state: st, stages: stages, live: live };
    });
  }

  /** A stage worth its own box: it failed or runs, or it takes a while (this time, or usually). */
  function isMain(s) {
    if (s.state !== "ok" && s.state !== "none") return true; // failed, unstable, aborted, running
    var usual = s.stat && s.stat.p90_ms != null ? s.stat.p90_ms : 0;
    return Math.max(s.ms || 0, usual) >= SHORT_MS;
  }

  /** The step a process is at: the failed one, the one expected next, else the last. */
  function currentStep(steps, p) {
    var c = p.chain;
    if (c.status === "failed" && c.failed_step >= 0 && steps[c.failed_step]) return steps[c.failed_step];
    var run = steps.filter(function (s) { return isOpen(s.state); })[0];
    if (run) return run;
    var done = steps.filter(function (s) { return s.hit; });
    return done[done.length - 1] || steps[0];
  }

  function elapsed(model, p) {
    var c = p.chain;
    if (c.lead_ms != null) return c.lead_ms;
    if (c.status === "waiting") return model.generated_ms - c.start_ms;
    var last = c.hits[c.hits.length - 1];
    return last.start_ms + last.duration_ms - c.start_ms;
  }

  // --- pieces --------------------------------------------------------------

  var SVG = "http://www.w3.org/2000/svg";
  /** An hourglass, drawn: the character is an emoji in one font and an empty box in another. */
  function hourglass() {
    var svg = document.createElementNS(SVG, "svg");
    svg.setAttribute("viewBox", "0 0 16 16");
    svg.setAttribute("class", "cis-h-glass");
    svg.setAttribute("aria-hidden", "true");
    var path = document.createElementNS(SVG, "path");
    path.setAttribute("d", "M4 1.5h8M4 14.5h8M5 1.5c0 3.5 3 4 3 6.5s-3 3-3 6.5M11 1.5c0 3.5-3 4-3 6.5s3 3 3 6.5");
    svg.appendChild(path);
    return svg;
  }
  /** The drawn icons: a turning ring (runs now), an hourglass (in the queue), a dashed ring (expected next). */
  function drawn(i, cls) {
    if (cls === "run") i.appendChild(el("span", "cis-h-spin"));
    else if (cls === "queue") i.appendChild(hourglass());
    else if (cls === "next") i.appendChild(el("span", "cis-h-ring"));
    return i;
  }
  function statusIcon(key, big) {
    var s = STATUS[key] || STATUS.stopped;
    var i = el("span", "cis-h-icon cis-h-icon--" + s.cls + (big ? " cis-h-icon--big" : ""), s.icon);
    i.title = s.text;
    return drawn(i, s.cls);
  }
  /** What each icon of a build, a step or a stage means: said on hover, there is no legend to look it up in. */
  var STATE_TEXT = { ok: "Success", warn: "Unstable", fail: "Failed", abort: "Aborted", run: "Running now",
    queue: "In queue: its build waits in the Jenkins queue", next: "Expected next: no build of it is queued or running yet",
    none: "Not reached", skip: "This run has no such stage" };
  function stateIcon(st) {
    var i = drawn(el("span", "cis-h-icon cis-h-icon--" + st,
      { ok: "✓", fail: "✕", warn: "!", abort: "■", run: "", queue: "", next: "", none: "○", skip: "–" }[st]), st);
    i.title = STATE_TEXT[st] || "";
    return i;
  }
  function badge(key, text) {
    var s = STATUS[key] || STATUS.stopped;
    var b = el("span", "cis-h-badge cis-h-badge--" + s.cls);
    b.appendChild(el("span", "cis-h-dot"));
    b.appendChild(document.createTextNode(text || s.text));
    return b;
  }

  /** "● Running 3  ● Failed 2  ● Success 41 in 24 h" over the processes started in the last day. */
  function counters(model, all) {
    var since = model.generated_ms - DAY;
    var n = { waiting: 0, failed: 0, delivered: 0, unstable: 0, queued: 0, running: 0 };
    all.forEach(function (p) {
      var s = p.chain.status;
      if (statusKey(p) === "queued") n.queued++;
      if (statusKey(p) === "running") n.running++;
      if (s === "waiting") n.waiting++;
      else if (p.chain.start_ms >= since && n[s] !== undefined) n[s]++;
      if (s === "delivered" && p.chain.start_ms >= since && statusKey(p) === "unstable") n.unstable++;
    });
    var box = el("div", "cis-h-counters");
    // now: what runs, what waits in the Jenkins queue, what has no build yet; then what ended in the last day
    [["running", n.running, "Processes whose next build runs now"],
      ["queued", n.queued, "Processes whose next build waits in the Jenkins queue"],
      ["waiting", n.waiting - n.running - n.queued, "Processes with no build of their next step queued or running yet"],
      ["failed", n.failed, "Failed, of the processes started in the last 24 h"],
      ["delivered", n.delivered, "Delivered, of the processes started in the last 24 h"]].forEach(function (x, k) {
      if (k === 3) box.appendChild(el("span", "cis-h-counters__sep"));
      var item = badge(x[0]);
      item.title = x[2];
      item.appendChild(el("b", "cis-h-count cis-h-count--" + STATUS[x[0]].cls, String(x[1])));
      box.appendChild(item);
    });
    if (n.unstable) {
      var u = el("span", "cis-h-badge cis-h-badge--warn");
      u.appendChild(el("span", "cis-h-dot"));
      u.appendChild(document.createTextNode("of them unstable"));
      u.appendChild(el("b", "cis-h-count cis-h-count--warn", String(n.unstable)));
      u.title = "Delivered, with a build that did not end in SUCCESS";
      box.appendChild(u);
    }
    box.appendChild(el("span", "cis-muted", "in the last 24 h"));
    return box;
  }

  function select(label, values, current, onPick) {
    var s = el("select", "cis-h-select");
    s.setAttribute("aria-label", label);
    var all = el("option", null, label);
    all.value = "";
    s.appendChild(all);
    values.forEach(function (v) {
      var o = el("option", null, v[1]);
      o.value = v[0];
      s.appendChild(o);
    });
    s.value = current;
    s.addEventListener("change", function () { onPick(s.value); });
    return s;
  }

  function matches(p) {
    if (state.row && p.chain.row !== state.row) return false;
    if (state.status && statusKey(p) !== state.status) return false;
    if (state.author && p.author !== state.author) return false;
    var q = state.query.trim().toLowerCase();
    if (!q) return true;
    var pr = p.feature ? p.feature.pr : null;
    var hay = [p.id, p.author, pr ? "#" + pr.id + " pr-" + pr.id + " pr_" + pr.id + " pr #" + pr.id + " " + pr.title +
        " " + (pr.from || "") : ""]
      .concat(p.chain.hits.map(function (h) {
        return h.job + " #" + h.number + " " + (h.revision || "") + " " +
          (h.produced || []).map(function (x) { return x.name; }).join(" ");
      }))
      .concat(p.pulls.map(function (x) {
        return "#" + x.id + " pr-" + x.id + " pr_" + x.id + " pr #" + x.id + " " + (x.title || "") + " " + (x.from || "");
      }))
      .join(" ").toLowerCase();
    // "1.4.0-12.ab12cd3 + PR_7.9f8e7d6" (an id as a message writes it): any of its parts; a part that is not
    // found whole is looked up by what it is made of: a commit ("ab12cd3") or a pull request ("PR_7")
    return q.split(/\s+\+\s+/).some(function (part) {
      if (!part) return false;
      if (hay.indexOf(part) >= 0) return true;
      return part.split(".").some(function (t) {
        return (/^[0-9a-f]{7,40}$/.test(t) || /^pr[-_ #]?\d+$/.test(t)) && hay.indexOf(t) >= 0;
      });
    });
  }

  /** The dark list of processes with its filters. */
  function sidebar(model, all, shown, redraw) {
    var side = el("aside", "cis-h-side");
    var head = el("div", "cis-h-side__head");
    head.appendChild(el("h2", null, "CI/CD History"));
    head.appendChild(el("span", "cis-h-pill", shown.length + (shown.length === 1 ? " process" : " processes")));
    side.appendChild(head);
    side.appendChild(el("p", "cis-h-side__sub", "Recent runs through the delivery flows"));

    function uniq(get) {
      var seen = {};
      all.forEach(function (p) { var v = get(p); if (v) seen[v] = true; });
      return Object.keys(seen).sort().map(function (v) { return [v, v]; });
    }
    var filters = el("div", "cis-h-filters");
    filters.appendChild(select("Component", uniq(function (p) { return p.chain.row; }), state.row,
      function (v) { state.row = v; redraw(); }));
    filters.appendChild(select("Status", Object.keys(STATUS).map(function (k) { return [k, STATUS[k].text]; }), state.status,
      function (v) { state.status = v; redraw(); }));
    var authors = uniq(function (p) { return p.author; });
    if (authors.length) {
      filters.appendChild(select("Author", authors, state.author, function (v) { state.author = v; redraw(); }));
    }
    side.appendChild(filters);

    var cols = el("div", "cis-h-side__cols");
    cols.appendChild(el("span", null, "Component / build"));
    var timeCol = el("span", null, "Time");
    timeCol.title = "How long the process took (so far, for a running one); under it, when it started (your time, " + zoneName(Date.now()) + "; UTC on hover)";
    cols.appendChild(timeCol);
    side.appendChild(cols);

    var list = el("div", "cis-h-list");
    shown.forEach(function (p) {
      var steps = stepsOf(model, p);
      var cur = currentStep(steps, p);
      var item = el("button", "cis-h-item" + (p.key === state.sel ? " cis-h-item--on" : ""));
      item.type = "button";
      var top = el("div", "cis-h-item__top");
      top.appendChild(el("span", "cis-h-item__id", p.id));
      top.appendChild(el("span", "cis-h-item__time", fmtDur(elapsed(model, p))));
      item.appendChild(top);
      var bottom = el("div", "cis-h-item__bottom");
      var who = el("span", "cis-h-avatar", initials(p.author || p.chain.row));
      who.title = p.author || p.chain.row;
      bottom.appendChild(who);
      var hit = cur.hit;
      var live = cur.live;
      var what = el("span", "cis-h-item__what", cur.name + (hit ? " #" + hit.number
        : live && live.state === "queued" ? " · in queue" + (live.ahead ? ", " + live.ahead + " ahead" : "")
        : live ? " · " + shortJob(live.job) + " #" + live.number + " running" : " · waiting"));
      bottom.appendChild(what);
      bottom.appendChild(statusIcon(statusKey(p)));
      item.appendChild(bottom);
      // when its first build started (the merge)
      var at = el("div", "cis-h-item__at");
      at.appendChild(el("span", null, fmtClock(p.chain.start_ms)));
      item.appendChild(at);
      item.title = STATUS[statusKey(p)].text + " · started " + fmtTime(p.chain.start_ms) +
        (live ? "\n" + liveTitle(live) : "");
      item.addEventListener("click", function () {
        state.sel = p.key;
        state.detail = false;
        C.hashSet({ tab: "lifecycle", process: p.slug });
        redraw();
      });
      list.appendChild(item);
    });
    if (!shown.length) list.appendChild(el("p", "cis-h-side__sub", "Nothing matches."));
    side.appendChild(list);
    side.appendChild(el("p", "cis-h-side__foot", shown.length + " of " + all.length + " shown · the newest " +
      "50 of each flow"));
    return side;
  }

  // --- the layout: tiers of boxes ------------------------------------------

  function fullMatch(pattern, text) {
    try {
      return new RegExp("^(?:" + pattern + ")$").test(text);
    } catch (e) {
      return false; // a regex Java takes and the browser does not: the box matches nothing
    }
  }

  /** The statistics of a configured box ([tier][box] of the report), null without them. */
  function boxStat(model, flowId, t, b) {
    var out = null;
    (model.report || []).forEach(function (r) {
      if (r.id === flowId && r.boxes && r.boxes[t] && r.boxes[t][b] && r.boxes[t][b].n) out = r.boxes[t][b];
    });
    return out;
  }

  /**
   * What is drawn for a process: tiers, each with its boxes. With a configured pyramid: its tiers, a box being
   * the stages it names of a step's run (failed when one failed, its time their sum). Without: a tier per step,
   * a box per stage that takes a while, the short ones folded.
   * A tier: no, title, state, planned, runs (the builds behind it), wait (before it), boxes, folded.
   */
  function layout(model, p, steps) {
    var conf = p.flow.pyramid;
    if (!conf || !conf.length) {
      return steps.map(function (s, k) {
        var main = s.stages.filter(isMain);
        if (!s.stages.length) {
          main = [{ name: s.hit ? shortJob(s.hit.job) : s.name, state: s.state, status: s.hit ? s.hit.result : null,
            ms: s.hit ? s.hit.duration_ms : null, end: s.hit ? s.hit.start_ms + s.hit.duration_ms : null,
            whole: true, stat: null }];
        }
        return { no: k + 1, title: s.name, state: s.state, planned: false, runs: s.hit ? [s.hit] : [],
          wait: k && s.hit ? s.hit.wait_ms : null, waitStep: k, liveStep: k, steps: [k],
          next: isOpen(s.state), live: s.live, boxes: main,
          folded: s.stages.filter(function (x) { return !isMain(x); }) };
      });
    }
    var lastStep = -1;
    var nextMarked = false;
    return conf.map(function (t, ti) {
      var runs = [];
      var wait = null;
      var waitStep = null;
      var live = null;
      var liveStep = null;
      var stepsIn = [];
      var boxes = t.boxes.map(function (b, bi) {
        var s = b.step >= 0 ? steps[b.step] : null;
        var box = { name: b.name, state: "none", status: null, ms: null, end: null, parallel: b.parallel,
          pattern: b.stages || null, stat: boxStat(model, p.flow.id, ti, bi) };
        if (!s) return box;
        if (stepsIn.indexOf(b.step) < 0) stepsIn.push(b.step);
        if (b.step !== lastStep) {
          if (s.hit && b.step > 0 && wait == null) {
            wait = s.hit.wait_ms;
            waitStep = b.step;
          }
          lastStep = b.step;
        }
        if (!s.hit) {
          if (isOpen(s.state) && !nextMarked) {
            box.state = s.state;
            live = s.live;
            liveStep = b.step;
            nextMarked = true;
          }
          return box;
        }
        box.hit = s.hit;
        if (runs.indexOf(s.hit) < 0) runs.push(s.hit);
        var real = s.stages.filter(function (x) { return x.status != null; });
        if (!b.stages || !real.length) { // the whole run, or a run without stage data
          box.state = s.state;
          box.status = s.hit.result;
          box.ms = s.hit.duration_ms;
          box.end = s.hit.start_ms + s.hit.duration_ms;
          box.whole = true;
          return box;
        }
        var mine = real.filter(function (x) { return fullMatch(b.stages, x.name); });
        if (!mine.length) { // this run's pipeline has no such stage (it changed): not a stage that was not reached
          box.state = "skip";
          return box;
        }
        var ran = mine.filter(function (x) { return x.state !== "none"; });
        if (!ran.length) return box;
        box.state = worst(ran.map(function (x) { return x.state; }));
        box.status = ran.map(function (x) { return x.name + " " + x.status; }).join(", ");
        box.ms = ran.reduce(function (n, x) { return n + (x.ms || 0); }, 0);
        // when the last of its stages ended
        box.end = ran.reduce(function (n, x) { return x.end != null && (n == null || x.end > n) ? x.end : n; }, null);
        return box;
      });
      var state = worst(boxes.map(function (b) { return b.state; }));
      // a box that runs beside the others does not add to the tier's time
      var timed = boxes.filter(function (b) { return b.ms != null && !b.parallel; });
      return { no: ti + 1, title: t.title, state: state, planned: t.planned, runs: runs, wait: wait,
        waitStep: waitStep, liveStep: liveStep, steps: stepsIn,
        next: isOpen(state) && !runs.length, live: live, boxes: boxes, folded: [], configured: true,
        ms: timed.length ? timed.reduce(function (n, b) { return n + b.ms; }, 0) : null };
    });
  }

  function allBoxes(tiers) {
    var out = [];
    tiers.forEach(function (t) {
      if (!t.planned) t.boxes.forEach(function (b) { if (b.state !== "skip") out.push(b); });
    });
    return out;
  }

  /** Whether a box is (a part of) the stage of that name: a configured box by its regex, a stage's box by its name. */
  function boxCovers(box, stage) {
    return box.pattern ? fullMatch(box.pattern, stage) : !box.whole && box.name === stage;
  }

  /**
   * Where what the builds produced (hit.produced) is listed: per tier, groups { hit, box, stage, kind, items }.
   * An item goes to the tier of the box that covers a stage it was produced in (the innermost first); one with
   * no such box (no stage known: an archived artifact; a short stage folded away) to the first tier of its build.
   */
  function placeProduced(tiers) {
    var out = tiers.map(function () { return []; });
    var seen = [];
    tiers.forEach(function (t, ti) {
      if (t.planned) return;
      t.runs.forEach(function (hit) {
        if (seen.indexOf(hit) >= 0 || !hit.produced || !hit.produced.length) return;
        seen.push(hit);
        hit.produced.forEach(function (item) {
          var at = ti, box = null;
          (item.stages || []).some(function (stage) {
            return tiers.some(function (t2, k2) {
              if (t2.planned || t2.runs.indexOf(hit) < 0) return false;
              var b = t2.boxes.filter(function (x) { return (x.hit || hit) === hit && boxCovers(x, stage); })[0];
              if (!b) return false;
              at = k2;
              box = b;
              return true;
            });
          });
          var stage = box ? box.name : (item.stages || [])[0] || "";
          var group = out[at].filter(function (g) { return g.hit === hit && g.stage === stage && g.kind === item.kind; })[0];
          if (!group) {
            group = { hit: hit, box: box, stage: stage, kind: item.kind, items: [] };
            out[at].push(group);
          }
          group.items.push(item);
        });
      });
    });
    return out;
  }

  /** How many names of a kind a tier lists; the rest is "+N more" (their names on hover). */
  var PRODUCED_SHOWN = 12;

  /** A produced thing: a link to where it is (an http(s) address, or a path under its build), else its name. */
  function producedItem(root, hit, item) {
    var url = item.url || "";
    var e;
    if (/^https?:\/\//i.test(url)) e = outLink(item.name, url, "cis-h-made__item");
    else if (/^artifact\//.test(url)) e = link(item.name, runUrl(root, hit.job, hit.number) + url, "cis-h-made__item");
    else e = el("span", "cis-h-made__item", item.name);
    e.title = item.name + (url ? "\nOpen where it is" : "");
    return e;
  }

  /**
   * "Produced  rpm · Publish RPM   api-1.4.0-12.ab12cd3.x86_64.rpm  api-stand-…": what the builds of a tier
   * produced, a row per kind and block. null: nothing.
   */
  function producedBlock(root, groups) {
    if (!groups || !groups.length) return null;
    var box = el("div", "cis-h-made");
    groups.forEach(function (g) {
      var row = el("div", "cis-h-made__row");
      var head = el("span", "cis-h-made__kind", "Produced " + g.kind + (g.items.length > 1 ? " ×" + g.items.length : ""));
      head.title = "What " + g.hit.job + " #" + g.hit.number + " produced" +
        (g.stage ? " in “" + g.stage + "”" : " (found among its archived artifacts or in its log: the stage is not known)");
      row.appendChild(head);
      if (g.stage) row.appendChild(el("span", "cis-h-made__by cis-muted", "by " + g.stage));
      var list = el("span", "cis-h-made__list");
      g.items.slice(0, PRODUCED_SHOWN).forEach(function (item) { list.appendChild(producedItem(root, g.hit, item)); });
      if (g.items.length > PRODUCED_SHOWN) {
        var more = el("span", "cis-h-made__item cis-muted", "+" + (g.items.length - PRODUCED_SHOWN) + " more");
        more.title = g.items.slice(PRODUCED_SHOWN).map(function (x) { return x.name; }).join("\n");
        list.appendChild(more);
      }
      row.appendChild(list);
      box.appendChild(row);
    });
    return box;
  }

  function runLink(root, hit, cls) {
    var a = link(shortJob(hit.job) + (hit.branch ? " · " + hit.branch : "") + " #" + hit.number,
      runUrl(root, hit.job, hit.number), cls);
    a.title = hit.job + " #" + hit.number + " " + hit.result;
    return a;
  }

  /**
   * A box; with href the whole of it is a link (to the build it is a part of). Under its time, when it ended
   * (s.end): the time alone when that is the day of dayOf (its build's start, written in the tier's head).
   */
  function stageBox(s, href, dayOf) {
    var b = el("div", "cis-h-box cis-h-box--" + s.state + (s.parallel ? " cis-h-box--parallel" : ""));
    b.appendChild(stateIcon(s.state));
    b.appendChild(el("span", "cis-h-box__name", s.name));
    // runs beside the boxes before it, not after them: said in the box, the arrow before it is replaced
    if (s.parallel) b.appendChild(el("span", "cis-h-box__par", "∥ parallel"));
    var ended = s.end != null && s.state !== "skip" && s.state !== "none";
    if (s.ms != null || ended) {
      var when = el("span", "cis-h-box__when");
      if (s.ms != null) when.appendChild(el("span", "cis-h-box__time", fmtDur(s.ms)));
      if (ended) when.appendChild(el("span", "cis-h-box__at", "ended " + fmtClock(s.end, dayOf)));
      b.appendChild(when);
    }
    var t = s.name + (s.state === "skip" ? ": this run has no such stage" : s.status ? ": " + s.status : ": not run");
    if (s.parallel) t += " · runs beside the boxes before it";
    if (s.ms != null) t += " · " + fmtDur(s.ms);
    if (ended) t += "\nEnded " + fmtClock(s.end) + " (your time, " + zoneName(s.end) + ") · " + fmtTime(s.end);
    if (s.stat && s.stat.median_ms != null) t += " · usually " + fmtDur(s.stat.median_ms) + " (median), p90 " + fmtDur(s.stat.p90_ms);
    // what the icon means first: the box's link covers the icon, so its own hover text is not reached
    if (STATE_TEXT[s.state] && s.state !== "skip") t = STATE_TEXT[s.state] + "\n" + t;
    b.title = t;
    if (href) {
      var a = link("", href, "cis-h-box__link");
      a.title = t + "\nOpen the build";
      a.setAttribute("aria-label", s.name + ": open the build");
      b.appendChild(a);
    }
    return b;
  }

  /** What a waiting process waits for, as a link: the build that runs, or the job whose queue it is in. */
  function liveLink(model, root, live, cls, flow, step) {
    var a = live.state === "queued"
      ? link(shortJob(live.job) + " · " + liveText(model, live), jobUrl(root, live.job), cls)
      : link(shortJob(live.job) + " #" + live.number + " · " + liveText(model, live), runUrl(root, live.job, live.number), cls);
    a.title = liveTitle(live);
    if (flow && longQueue(model, flow, step, live)) markLong(a, flow, step);
    return a;
  }
  /** Whether a wait for a step is one its flow calls long (the step's "Long wait, minutes"). */
  function longWait(flow, step, ms) {
    var lim = flow.wait_warning_ms && step != null ? flow.wait_warning_ms[step] : null;
    return lim != null && ms != null && ms >= lim;
  }
  /** Whether a build has been in the queue for its step that long. A running build does not wait. */
  function longQueue(model, flow, step, live) {
    return !!live && live.state === "queued" && longWait(flow, step, model.generated_ms - live.since_ms);
  }
  /** Highlights a long wait, and says on hover what makes it long. */
  function markLong(e, flow, step) {
    e.classList.add("cis-h-long");
    e.title = (e.title ? e.title + "\n" : "") + "A long wait: " + fmtDur(flow.wait_warning_ms[step]) +
      " or more before “" + flow.steps[step] + "” (the step's “Long wait, minutes”)";
    return e;
  }
  /** "waited 6h 40m" before a step, highlighted when its flow calls that long. */
  function waitedSpan(flow, step, ms, cls, text) {
    var e = el("span", cls, text || "waited " + fmtDur(ms));
    return longWait(flow, step, ms) ? markLong(e, flow, step) : e;
  }
  /**
   * What a pull request is about, next to its number: its branches ("dev/api-1.0.0-78.ab12cd3 → master"), or
   * its title when the branch is not known. null: neither is known.
   */
  function pullAbout(pr) {
    var text = pr.from ? pr.from + (pr.to ? " → " + pr.to : "") : pr.title;
    if (!text) return null;
    var e = el("span", "cis-h-branch", text);
    e.title = (pr.title || "") + (pr.from ? "\n" + pr.from + " → " + (pr.to || "") : "");
    return e;
  }
  function addAbout(parent, pr) {
    var e = pullAbout(pr);
    if (e) parent.appendChild(e);
  }
  /**
   * The pull requests of a process, a row each: whose it is (the component, then the job of a later step's
   * repository), the pull request, its branches, the commit it was merged with (the one the step's run built).
   * "api  PR #60 ↗  feature/login → master  ab12cd3". null: it has none.
   */
  function pullLines(p) {
    var rows = [];
    function commitOf(hit) { return hit && hit.revision ? String(hit.revision).slice(0, 7) : ""; }
    if (p.feature) {
      var pr = p.feature.pr;
      var own = pr.url ? outLink("PR #" + pr.id + " ↗", pr.url) : el("span", null, "PR #" + pr.id);
      own.title = (pr.title || "") + (pr.url ? "\nOpen the pull request" : "");
      rows.push([p.chain.row, own, pr, commitOf(p.chain.hits[0])]);
    }
    p.pulls.forEach(function (x) {
      var a = x.url ? outLink("PR #" + x.id + " ↗", x.url) : el("span", null, "PR #" + x.id);
      a.title = (x.title || pullName(x)) + (x.state ? "\n" + x.state : "") + (x.url ? "\nOpen the pull request" : "");
      // the run of the process that built the pull request's merge: a run of that project
      var built = p.chain.hits.filter(function (h, k) { return k > 0 && h.job.indexOf(x.project + "/") === 0; })[0];
      rows.push([shortJob(x.project), a, x, commitOf(built)]);
    });
    if (!rows.length) return null;
    var box = el("div", "cis-h-pulls");
    rows.forEach(function (r) {
      var line = el("div", "cis-h-pulls__row");
      line.appendChild(el("span", "cis-h-pulls__of", r[0]));
      r[1].classList.add("cis-h-pulls__pr");
      line.appendChild(r[1]);
      line.appendChild(pullAbout(r[2]) || el("span", "cis-h-branch", ""));
      var sha = el("span", "cis-h-pulls__sha", r[3]);
      if (r[3]) sha.title = "The commit it was merged with: the one the build of this process built";
      line.appendChild(sha);
      box.appendChild(line);
    });
    return box;
  }
  /** "image-build PR #306": a pull request the process went through after its first step (chain.pulls). */
  function pullName(x) { return shortJob(x.project) + " PR #" + x.id; }
  function pullLink(x, cls, arrow) {
    var e = x.url ? outLink(pullName(x) + (arrow ? " ↗" : ""), x.url, cls) : el("span", cls, pullName(x));
    e.title = (x.title || pullName(x)) + (x.from ? "\n" + x.from + " → " + (x.to || "") : "") +
      (x.state ? "\n" + x.state : "") + (x.url ? "\nOpen the pull request" : "");
    return e;
  }

  /**
   * "merged 14:05": when a pull request was merged, by whom on hover. null: not merged (or not known when).
   * sameDayAs: a moment whose date is already written nearby.
   */
  function mergedMark(pr, sameDayAs) {
    if (!pr || pr.state !== "MERGED" || pr.closed_ms == null) return null;
    var e = el("span", "cis-h-merged", "⇢ merged " + fmtClock(pr.closed_ms, sameDayAs));
    e.title = "The pull request was merged " + fmtTime(pr.closed_ms) +
      "\nShown in your time (" + zoneName(pr.closed_ms) + ")";
    return e;
  }

  /** How many of a pull request's own builds the pyramid draws as boxes. */
  var PR_BUILDS_SHOWN = 3;

  /** Jenkins' build time of a process: the pull request's own builds and the runs of the flow's steps. */
  function ciTime(p) {
    var v = p.feature && p.feature.validation;
    var chain = p.chain.hits.reduce(function (n, h) { return n + h.duration_ms; }, 0);
    return { validation: v && v.builds ? v.total_ms : 0, chain: chain, total: (v && v.builds ? v.total_ms : 0) + chain };
  }

  /**
   * The three times of a pull request, kept apart: how fast CI is (a build of it that passed), what CI spent on
   * it before the merge (every build together), and how long it was open (Bitbucket; so far when still open).
   */
  function prFacts(model, f) {
    var v = f.validation || { builds: 0, runs: [] };
    var last = v.runs[v.runs.length - 1] || null;
    var end = f.pr.closed_ms != null ? f.pr.closed_ms : model.generated_ms;
    return {
      v: v, last: last,
      speed: v.last_passed_ms != null ? v.last_passed_ms : last ? last.duration_ms : null,
      speedPassed: v.last_passed_ms != null,
      total: v.builds ? v.total_ms : null,
      open: Math.max(0, end - f.pr.created_ms), stillOpen: f.pr.closed_ms == null,
    };
  }

  /** "open 2d 4h (coding 6h, review 1d 22h)": the pull request's own time, in Bitbucket. */
  function prTimeText(f) {
    var ph = f.phases || [];
    var parts = [];
    if (ph[1]) parts.push("coding " + fmtDur(ph[1].ms));
    if (ph[2]) parts.push("review " + fmtDur(ph[2].ms) + (ph[2].running ? " so far" : ""));
    return parts.join(" · ");
  }

  /**
   * What happened before the chain: the pull request, with its validation by Jenkins (its own builds) as boxes.
   * Its times (CI speed, CI total, open in Bitbucket) are in the side panel (prTimes).
   */
  function prTier(model, p, root, opts) {
    var f = p.feature;
    if (!f) return null;
    var pf = prFacts(model, f);
    var v = pf.v, last = pf.last;
    var state = !v.builds ? "none" : stateOf(last.result);
    var tier = el("div", "cis-h-tier cis-h-tier--" + state + " cis-h-tier--pr");
    var th = el("div", "cis-h-tier__head");
    th.appendChild(el("span", "cis-h-tier__no", "PR"));
    th.appendChild(el("span", "cis-h-tier__sep", "/"));
    th.appendChild(el("span", "cis-h-tier__name", p.flow.pr_title || "Pull request validation"));
    var thMeta = el("span", "cis-h-tier__meta");
    if (last) {
      var a0 = link(shortJob(last.job).split("/").slice(0, 2).join("/") + " · PR-" + f.pr.id + " #" + last.number,
        runUrl(root, last.job, last.number), "cis-h-tier__run");
      a0.title = last.job + " #" + last.number + " " + last.result;
      var g0 = el("span", "cis-h-tier__build");
      g0.appendChild(a0);
      // when and how long, as one block: as the tiers of the flow's steps
      var lastEnd = last.start_ms + last.duration_ms;
      var when0 = el("span", "cis-h-tier__when");
      var at0 = el("span", "cis-h-tier__at", fmtClock(last.start_ms) + " → " + fmtClock(lastEnd, last.start_ms));
      at0.title = "The last build of the pull request started " + fmtTime(last.start_ms) + " · ended " + fmtTime(lastEnd) +
        "\nShown in your time (" + zoneName(last.start_ms) + ")";
      when0.appendChild(at0);
      when0.appendChild(el("span", "cis-h-tier__time", fmtDur(last.duration_ms)));
      g0.appendChild(when0);
      thMeta.appendChild(g0);
    }
    th.appendChild(thMeta);
    tier.appendChild(th);
    var prSub = el("div", "cis-h-tier__sub");
    var prl = f.pr.url ? outLink("PR #" + f.pr.id + " ↗", f.pr.url) : el("span", null, "PR #" + f.pr.id);
    prl.title = f.pr.title + (f.pr.url ? "\nOpen the pull request" : "");
    prSub.appendChild(prl);
    addAbout(prSub, f.pr);
    var prMerged = mergedMark(f.pr);
    if (prMerged) prSub.appendChild(prMerged);
    tier.appendChild(prSub);
    var row = el("div", "cis-h-boxes");
    if (!v.builds) {
      row.appendChild(stageBox({ name: "No build of PR #" + f.pr.id + " is stored", state: "none", status: null, ms: null }));
    }
    var shownRuns = v.runs.slice(-PR_BUILDS_SHOWN); // the newest: the ones that led to the merge
    shownRuns.forEach(function (r) {
      var box = stageBox({ name: "Build #" + r.number, state: stateOf(r.result),
        status: r.result, ms: r.duration_ms, end: r.start_ms != null ? r.start_ms + r.duration_ms : null },
        null, last ? last.start_ms : null);
      var a = link("", runUrl(root, r.job, r.number), "cis-h-box__link");
      a.title = r.job + " #" + r.number + " " + r.result + " · " + fmtTime(r.start_ms);
      a.setAttribute("aria-label", a.title);
      box.appendChild(a);
      row.appendChild(box);
    });
    if (v.builds > shownRuns.length) {
      row.insertBefore(el("div", "cis-h-box cis-h-box--more", "+" + (v.builds - shownRuns.length) + " earlier"), row.firstChild);
    }
    tier.appendChild(row);
    return tier;
  }

  /**
   * What a build's result means for a flow (its configuration: passed, failed, ignored), for the hover text of a
   * process's status: why an unstable build still passed its step, why an aborted one does not count.
   */
  function resultRule(flow) {
    var meaning = flow.results;
    if (!meaning) return "";
    var by = { passed: [], failed: [], ignored: [] };
    Object.keys(meaning).forEach(function (r) { (by[meaning[r]] || by.failed).push(r); });
    return "In this flow a build passes its step with " + (by.passed.join(", ") || "–") +
      "; fails it with " + (by.failed.join(", ") || "–") + "; not counted: " + (by.ignored.join(", ") || "–") +
      ".\nThe colours show each build's own result.";
  }

  /** The pyramid: the tiers top to bottom, their boxes left to right, the wait between the tiers. */
  function pyramid(model, p, tiers, root, opts) {
    var card = el("div", "cis-h-main");
    var head = el("div", "cis-h-main__head");
    var titles = el("div");
    var first = p.chain.hits[0];
    var h2 = el("h2", "cis-h-title");
    h2.appendChild(link(p.id, runUrl(root, first.job, first.number)));
    var st = badge(statusKey(p));
    st.title = resultRule(p.flow);
    h2.appendChild(st);
    // the flow, when it started and whose it is: on the title's line
    var sub = el("span", "cis-muted cis-h-sub", p.flow.title + " · started ");
    sub.appendChild(clock(p.chain.start_ms, "cis-h-mono", "The first build (" + p.flow.steps[0] + ") started"));
    if (p.author) sub.appendChild(document.createTextNode(" · " + p.author));
    h2.appendChild(sub);
    titles.appendChild(h2);
    head.appendChild(titles);
    card.appendChild(head);

    var before = prTier(model, p, root, opts);
    if (before) {
      card.appendChild(before);
      card.appendChild(el("div", "cis-h-join cis-h-join--ok"));
    }
    var pullShown = {};
    var runShown = {};
    var placed = placeProduced(tiers);
    tiers.forEach(function (t, k) {
      if (k) {
        var prev = tiers[k - 1];
        var join = el("div", "cis-h-join cis-h-join--" + (t.planned || !t.runs.length ? "none" : prev.state));
        if (t.wait != null && t.wait >= 1000) {
          var late = longWait(p.flow, t.waitStep, t.wait);
          // a long wait is what the reader should see first between two tiers: a warning, in the middle
          join.appendChild(waitedSpan(p.flow, t.waitStep, t.wait, "cis-h-join__wait",
            late ? "⚠ waited " + fmtDur(t.wait) : null));
          if (late) join.classList.add("cis-h-join--long");
        }
        card.appendChild(join);
      }
      var tier = el("div", "cis-h-tier cis-h-tier--" + (t.planned ? "none" : t.state));
      var th = el("div", "cis-h-tier__head");
      th.appendChild(el("span", "cis-h-tier__no", (t.no < 10 ? "0" : "") + t.no));
      th.appendChild(el("span", "cis-h-tier__sep", "/"));
      th.appendChild(el("span", "cis-h-tier__name", t.title));
      var meta = el("span", "cis-h-tier__meta");
      if (t.planned) {
        meta.appendChild(el("span", "cis-h-pill cis-h-pill--planned", "planned"));
      } else if (t.runs.length) {
        var lastWhen = null; // the block of the last build named here: the tier's own time goes into it
        t.runs.forEach(function (hit) {
          // a build that spans several tiers is named in the first of them: the same link twice reads as two builds
          var runKey = hit.job + "#" + hit.number;
          if (runShown[runKey]) return;
          runShown[runKey] = true;
          var g = el("span", "cis-h-tier__build");
          g.appendChild(runLink(root, hit, "cis-h-tier__run"));
          // a build that did not end in SUCCESS says so here: its stages may all be green (it failed after them)
          if (hit.result !== "SUCCESS") {
            var res = el("span", "cis-h-result cis-h-result--" + stateOf(hit.result), hit.result);
            res.title = "The build ended with " + hit.result + (t.state === "ok" ? "; none of its stages shows it: see its log" : "");
            g.appendChild(res);
          }
          var hitEnd = hit.start_ms + hit.duration_ms;
          var at = el("span", "cis-h-tier__at", fmtClock(hit.start_ms) + " → " + fmtClock(hitEnd, hit.start_ms));
          at.title = "The build started " + fmtTime(hit.start_ms) + " · ended " + fmtTime(hitEnd) +
            "\nShown in your time (" + zoneName(hit.start_ms) + ")";
          // when and how long, as one block: "30 Dec 15:25 → 15:28 · 2m 53s"
          var when = el("span", "cis-h-tier__when");
          when.appendChild(at);
          // a configured tier is a part of its builds: their whole time would read as the tier's
          if (!t.configured) when.appendChild(el("span", "cis-h-tier__time", fmtDur(hit.duration_ms)));
          g.appendChild(when);
          lastWhen = when;
          meta.appendChild(g);
        });
        if (t.configured && t.ms != null) {
          var sum = el("span", "cis-h-tier__time", fmtDur(t.ms));
          sum.title = "The time of this tier's boxes together (not the ones that run beside the others)";
          if (lastWhen) lastWhen.appendChild(sum);
          else {
            var own = el("span", "cis-h-tier__when");
            own.appendChild(sum);
            meta.appendChild(own);
          }
        }
      } else if (t.next && t.live) {
        meta.appendChild(liveLink(model, root, t.live, "cis-h-tier__run", p.flow, t.liveStep));
      } else if (t.next) {
        // nothing queued or running for it yet: how long the process has been waiting for this step
        var lastDone = p.chain.hits[p.chain.hits.length - 1];
        var idle = Math.max(0, model.generated_ms - lastDone.start_ms - lastDone.duration_ms);
        var nextStep = t.liveStep != null ? t.liveStep : p.chain.hits.length;
        var wn = el("span", "cis-h-tier__run cis-muted", "expected next · waiting " + fmtDur(idle));
        wn.title = "No build of this step is queued or running for it yet";
        if (longWait(p.flow, nextStep, idle)) markLong(wn, p.flow, nextStep);
        meta.appendChild(wn);
      } else {
        meta.appendChild(el("span", "cis-h-tier__run cis-muted", "not reached"));
      }
      th.appendChild(meta);
      tier.appendChild(th);
      // the pull request this tier's step opened in another repository (the image's): once, in its first tier
      if (!t.planned) {
        p.pulls.forEach(function (x) {
          if (pullShown[x.project + "#" + x.id] || (t.steps || []).indexOf(x.step) < 0) return;
          pullShown[x.project + "#" + x.id] = true;
          var ps = el("div", "cis-h-tier__sub");
          ps.appendChild(pullLink(x, null, true));
          addAbout(ps, x);
          var xm = mergedMark(x, t.runs.length ? t.runs[0].start_ms : null);
          if (xm) ps.appendChild(xm);
          tier.appendChild(ps);
        });
      }
      var row = el("div", "cis-h-boxes");
      t.boxes.forEach(function (x) {
        var of = x.hit || (t.runs.length === 1 ? t.runs[0] : null); // the build the box is a part of
        row.appendChild(stageBox(x, of && x.state !== "skip" ? runUrl(root, of.job, of.number) : null,
          of ? of.start_ms : null));
      });
      if (t.folded.length) {
        var more = el("div", "cis-h-box cis-h-box--more", "+" + t.folded.length + " short " + (t.folded.length === 1 ? "stage" : "stages"));
        more.title = t.folded.map(function (x) { return x.name + (x.ms != null ? " " + fmtDur(x.ms) : ""); }).join("\n");
        row.appendChild(more);
      }
      tier.appendChild(row);
      var made = producedBlock(root, placed[k]);
      if (made) tier.appendChild(made);
      card.appendChild(tier);
    });
    return card;
  }

  /** A bar: this run's time against the stage's median (tick) and p90 (tick), on a scale that fits all three. */
  function compareBar(s) {
    var stat = s.stat || {};
    var max = Math.max(s.ms || 0, stat.p90_ms || 0, stat.median_ms || 0, 1);
    var bar = el("div", "cis-h-cmp");
    if (s.ms != null) {
      var fill = el("i", "cis-h-cmp__fill cis-h-cmp__fill--" + s.state);
      fill.style.width = Math.max(1, (s.ms / max) * 100) + "%";
      bar.appendChild(fill);
    }
    [["median_ms", "median"], ["p90_ms", "p90"]].forEach(function (x) {
      if (stat[x[0]] == null) return;
      var tick = el("i", "cis-h-cmp__tick cis-h-cmp__tick--" + x[1]);
      tick.style.left = (stat[x[0]] / max) * 100 + "%";
      bar.appendChild(tick);
    });
    return bar;
  }

  /** The stage (or box) a failed process stopped at, null when none failed. */
  function failedBox(tiers) {
    var all = allBoxes(tiers);
    return all.filter(function (b) { return b.state === "fail"; })[0] ||
      all.filter(function (b) { return b.state === "warn" || b.state === "abort"; })[0] || null;
  }

  /**
   * The pull request before the merge, for the side panel, as what happened: opened, first green build, merged
   * (moments, with how long after the opening), then its builds: how many, what a green one takes, all together.
   */
  function prTimes(model, p, opts) {
    var f = p.feature, pf = prFacts(model, f), v = pf.v, pr = f.pr;
    var box = el("div", "cis-h-times cis-h-times--pr");
    function row(label, value, note, help) {
      var r = el("div", "cis-h-times__row");
      r.appendChild(el("span", null, label));
      r.appendChild(typeof value === "string" ? el("span", "cis-h-mono", value) : value);
      box.appendChild(r);
      var sub = note ? el("div", "cis-muted cis-h-times__sub", note) : null;
      if (sub) box.appendChild(sub);
      // what the row means, on hover: of the row and of the note under it
      if (help) { r.title = help; if (sub) sub.title = help; }
    }
    row("Opened", clock(pr.created_ms), null, "When the pull request was created in Bitbucket.");
    if (v.first_green_ms != null) {
      row("First green build", clock(pr.created_ms + v.first_green_ms), fmtDur(v.first_green_ms) + " after it was opened",
        "When the first build of the pull request that passed ended, and how long after the pull request was created.");
    }
    if (pf.stillOpen) {
      row("Still open", fmtDur(pf.open), null, "How long the pull request has existed in Bitbucket so far. Not build time.");
    } else {
      row(pr.state === "MERGED" ? "Merged" : "Closed", clock(pr.closed_ms), fmtDur(pf.open) + " after it was opened",
        "When the pull request was merged in Bitbucket, and how long it existed until then. Not build time.");
    }
    row("Builds", !v.builds ? "none stored" : v.builds + (v.failed ? " · " + v.failed + " failed" : ""), null,
      "How many builds of this pull request Jenkins ran (the boxes of its tier are the newest of them).");
    if (v.builds) {
      var many = pf.speedPassed && v.passed > 1;
      row(pf.speedPassed ? "A green build takes" : "The last build took",
        fmtDur(many ? v.passed_median_ms : pf.speed),
        many ? "median of its " + v.passed + " green builds; the last one " + fmtDur(pf.speed) : !pf.speedPassed ? "none of its builds passed" : null,
        "How long one build of this pull request runs.");
      if (v.builds > 1) {
        row("All builds, CI time", fmtDur(pf.total), null,
          "Every build of this pull request added up, failed and repeated ones included: what CI spent on it before the merge.");
      }
    }
    var go = el("a", "cis-h-times__sub", "Phases and review time: " + (C.tabLabel ? C.tabLabel("prs") : "Pull requests") + " tab →");
    go.href = "#";
    go.addEventListener("click", function (e) {
      e.preventDefault();
      C.savePref("page", "prs");
      opts.reload();
    });
    box.appendChild(go);
    return box;
  }

  /** The right panel: the selected process, where it is, its steps, links, and its stage times. */
  function panel(model, p, steps, tiers, root, redraw, opts) {
    var c = p.chain;
    var box = el("aside", "cis-h-panel");
    // the name, status and author of the process are the title beside this panel: not repeated
    var cur = currentStep(steps, p);
    var now = el("div", "cis-h-now cis-h-now--" + (STATUS[statusKey(p)] || STATUS.stopped).cls);
    var done = c.status === "delivered";
    now.appendChild(el("div", "cis-h-label", c.status === "failed" ? "Failed at" : c.status === "waiting" ? "Current step" : done ? "Delivered" : "Last step"));
    var line = el("div", "cis-h-now__line");
    // a delivered process: what it delivered (the image, else whatever its last build produced), not its last step's name
    var lastRun = c.hits[c.hits.length - 1];
    var made = done && lastRun.produced ? lastRun.produced : [];
    var images = made.filter(function (x) { return x.kind === "image"; });
    made = (images.length ? images : made).slice(0, 2);
    if (made.length) {
      made.forEach(function (item) {
        var m = el("div", "cis-h-now__made");
        m.appendChild(producedItem(root, lastRun, item));
        line.appendChild(m);
      });
    } else {
      line.appendChild(el("b", null, cur.name));
    }
    var prevEnd = c.hits.length ? c.hits[c.hits.length - 1].start_ms + c.hits[c.hits.length - 1].duration_ms : c.start_ms;
    var curTime = el("span", "cis-h-mono", cur.hit ? fmtDur(cur.hit.duration_ms)
      : cur.live ? liveText(model, cur.live) : "waiting " + fmtDur(Math.max(0, model.generated_ms - prevEnd)));
    if (!cur.hit && (cur.live ? longQueue(model, p.flow, cur.index, cur.live)
        : c.status === "waiting" && longWait(p.flow, cur.index, model.generated_ms - prevEnd))) {
      markLong(curTime, p.flow, cur.index);
    }
    now.appendChild(line);
    var curLine = el("div", "cis-h-now__time");
    if (done) {
      // when it was delivered and how long that took: what a delivered change is asked about
      curLine.appendChild(clock(lastRun.start_ms + lastRun.duration_ms, "cis-h-mono", "Delivered"));
      var took = el("span", null, " · " + fmtDur(elapsed(model, p)) + " after the merge");
      took.title = "From the start of the first step's build to the end of the last: build time and waits together.";
      curLine.appendChild(took);
    } else {
      curLine.appendChild(curTime);
    }
    now.appendChild(curLine);
    if (cur.hit) {
      now.appendChild(link(cur.hit.job + " #" + cur.hit.number, runUrl(root, cur.hit.job, cur.hit.number), "cis-h-mono cis-h-now__run"));
    } else if (cur.live) {
      var lv = cur.live;
      var where = lv.state === "queued" ? link(lv.job, jobUrl(root, lv.job), "cis-h-mono cis-h-now__run")
        : link(lv.job + " #" + lv.number, runUrl(root, lv.job, lv.number), "cis-h-mono cis-h-now__run");
      where.title = liveTitle(lv);
      now.appendChild(where);
      if (lv.state === "queued") {
        now.appendChild(el("div", "cis-muted cis-h-now__why", (lv.ahead ? lv.ahead + " queued before it" : "The next to start") +
          (lv.running ? " · " + lv.running + " running now" : "") + (lv.why ? " · " + lv.why : "")));
      }
    } else if (c.status === "waiting") {
      var none = el("div", "cis-muted cis-h-now__why", "No build of this step is queued or running for it yet.");
      none.title = "Jenkins has no build of this step's jobs, in its queue or in progress, that is linked to the previous step's build";
      now.appendChild(none);
    }
    var bad = failedBox(tiers);
    if (bad) now.appendChild(el("div", bad.state === "fail" ? "cis-bad" : "cis-warn", "Stage: " + bad.name + (bad.state === "warn" ? " (unstable)" : bad.state === "abort" ? " (aborted)" : "")));
    box.appendChild(now);

    var ci = ciTime(p);
    var times = el("div", "cis-h-times");
    function timeRow(label, value, cls, title) {
      var r = el("div", "cis-h-times__row" + (cls ? " " + cls : ""));
      r.appendChild(el("span", null, label));
      r.appendChild(el("span", "cis-h-mono", value));
      if (title) r.title = title;
      times.appendChild(r);
    }
    timeRow("Build time after the merge", fmtDur(ci.chain), "cis-h-times__row--main",
      "The build time of the runs of the flow's steps together; the waits between them are not counted.");
    // a delivered process says it in the box above
    if (!done) {
      timeRow(c.status === "waiting" ? "Since the merge, so far" : "From the merge to the end", fmtDur(elapsed(model, p)), null,
        "From the start of the first step's build: build time and waits together.");
    } else {
      timeRow("Waiting between the builds", fmtDur(Math.max(0, elapsed(model, p) - ci.chain)), null,
        "From the merge to the delivery, without the build time: queues and waits between the steps.");
    }
    box.appendChild(times);

    // the pull request's builds and time, before the merge: beside the times after it
    if (p.feature) {
      // named as its tier in the pyramid ("PR Component"): the same thing, its times
      box.appendChild(el("h3", null, (p.flow.pr_title || "Pull request") + " · PR #" + p.feature.pr.id));
      box.appendChild(prTimes(model, p, opts));
    }

    box.appendChild(el("h3", null, "Process progress"));
    var prog = el("div", "cis-h-progress");
    steps.forEach(function (s) {
      // outlined: the step a process waits at or failed at; a delivered one is at no step, all of them are done
      var row = el("div", "cis-h-progress__row" + (s === cur && c.status !== "delivered" ? " cis-h-progress__row--on" : ""));
      row.appendChild(stateIcon(s.state));
      var what = el("span", "cis-h-progress__what");
      what.appendChild(s.hit ? link(s.name, runUrl(root, s.hit.job, s.hit.number)) : el("span", null, s.name));
      // when the step's build started: what a change is looked up by ("when was it promoted")
      if (s.live) {
        var liveAt = el("span", "cis-muted cis-h-progress__at", s.live.state === "queued" ? "in queue" : "running");
        if (longQueue(model, p.flow, s.index, s.live)) markLong(liveAt, p.flow, s.index);
        what.appendChild(liveAt);
      }
      row.appendChild(what);
      row.appendChild(el("span", "cis-h-mono", s.hit ? fmtDur(s.hit.duration_ms)
        : s.live ? fmtDur(Math.max(0, model.generated_ms - s.live.since_ms)) : "–"));
      row.title = s.hit ? s.hit.job + " #" + s.hit.number + " " + s.hit.result + " · started " + fmtTime(s.hit.start_ms) +
          " · ended " + fmtTime(s.hit.start_ms + s.hit.duration_ms) +
          (s.index > 0 ? " · waited " + fmtDur(s.hit.wait_ms) + " after the previous step" : "")
        : s.live ? liveTitle(s.live) : "";
      prog.appendChild(row);
    });
    box.appendChild(prog);

    // what is about the change, not its builds: the pull requests
    var prs = pullLines(p);
    if (prs) {
      box.appendChild(el("h3", null, p.pulls.length + (p.feature ? 1 : 0) > 1 ? "Pull requests" : "Pull request"));
      box.appendChild(prs);
    }
    box.appendChild(el("h3", null, "When"));
    var when = el("div", "cis-h-times");
    var whenRows = [];
    function whenRow(label, ms, cls) {
      if (ms == null) return;
      whenRows.push({ label: label, ms: ms, cls: cls, k: whenRows.length });
    }
    if (p.feature) {
      whenRow("Pull request opened", p.feature.pr.created_ms, "cis-muted");
      if (p.feature.pr.state === "MERGED") whenRow("Pull request merged", p.feature.pr.closed_ms, "cis-muted");
    }
    var pullWhen = [];
    p.pulls.forEach(function (x) {
      if (x.created_ms != null) pullWhen.push([pullName(x) + " opened", x.created_ms]);
      if (x.state === "MERGED" && x.closed_ms != null) pullWhen.push([pullName(x) + " merged", x.closed_ms]);
    });
    steps.forEach(function (s) {
      if (s.hit) {
        whenRow(s.name + " started", s.hit.start_ms, s.index === 0 ? "cis-h-times__row--main" : null);
        // the last step's end is the row "Delivered" / "Ended" below
        if (s.hit !== c.hits[c.hits.length - 1] || c.status === "waiting") {
          whenRow(s.name + " ended", s.hit.start_ms + s.hit.duration_ms, "cis-muted");
        }
      } else if (s.live) whenRow(s.name + (s.live.state === "queued" ? " queued" : " started"), s.live.since_ms);
    });
    pullWhen.forEach(function (x) { whenRow(x[0], x[1], "cis-muted"); });
    var lastHit = c.hits[c.hits.length - 1];
    if (c.status !== "waiting") whenRow(c.status === "delivered" ? "Delivered" : "Ended", lastHit.start_ms + lastHit.duration_ms);
    // as it happened: the image's pull request is opened after the promote build starts, merged before the image is built
    whenRows.sort(function (a, b) { return a.ms - b.ms || a.k - b.k; }).forEach(function (x) {
      var r = el("div", "cis-h-times__row" + (x.cls ? " " + x.cls : ""));
      r.appendChild(el("span", null, x.label));
      r.appendChild(clock(x.ms));
      when.appendChild(r);
    });
    when.appendChild(el("div", "cis-muted cis-h-times__sub", "Your time (" + zoneName(c.start_ms) + "); UTC on hover"));
    box.appendChild(when);

    // every build and pull request is a link where it is shown; here only the way to the details
    var links = el("div", "cis-h-links");
    var details = el("button", "jenkins-button jenkins-button--primary", "Process details");
    details.type = "button";
    details.addEventListener("click", function () { state.detail = true; redraw(); });
    links.appendChild(details);
    box.appendChild(links);

    var timed = allBoxes(tiers).filter(function (s) { return s.ms != null && s.stat && s.stat.median_ms != null; })
      .sort(function (a, b) { return b.ms - a.ms; }).slice(0, 5);
    if (timed.length) {
      box.appendChild(el("h3", null, "Stage times"));
      box.appendChild(C.annotate(el("p", "cis-muted cis-note", "This run / median (p50)"), "median"));
      timed.forEach(function (s) {
        var row = el("div", "cis-h-time");
        var name = el("span", "cis-h-time__name", s.name);
        name.title = s.name;
        row.appendChild(name);
        row.appendChild(compareBar({ ms: s.ms, state: s.state, stat: { median_ms: s.stat.median_ms } }));
        row.appendChild(el("span", "cis-h-mono", fmtDur(s.ms) + " / " + fmtDur(s.stat.median_ms)));
        box.appendChild(row);
      });
    }
    return box;
  }

  /** Console log excerpts already read, by build URL (Live redraws the page every few seconds). */
  var logCache = {};

  /** The part of the failed build's console log that says why, read from Jenkins when the block is shown. */
  function logExcerpt(root, hit) {
    var box = el("div", "cis-h-log");
    var head = el("div", "cis-h-log__head", "Console output · excerpt");
    var pre = el("div", "cis-h-log__body");
    box.appendChild(head);
    box.appendChild(pre);
    var key = hit.job + "#" + hit.number;
    function show(data) {
      pre.textContent = "";
      if (!data) {
        box.classList.add("cis-h-log--gone");
        pre.appendChild(el("div", "cis-h-log__line", "Not available: Jenkins no longer keeps this build, or you may not read its job."));
        return;
      }
      if (!data.lines.length) {
        pre.appendChild(el("div", "cis-h-log__line", "The console log is empty."));
        return;
      }
      head.textContent = "Console output · " + (data.found ? "around the last error" : "the end of the log (no line looks like an error)");
      data.lines.forEach(function (l) {
        pre.appendChild(el("div", "cis-h-log__line" + (l.error ? " cis-h-log__line--error" : ""), l.text || " "));
      });
    }
    if (logCache[key] !== undefined) {
      show(logCache[key]);
      return box;
    }
    pre.appendChild(el("div", "cis-h-log__line", "Reading the console log…"));
    fetch("log.json?job=" + encodeURIComponent(hit.job) + "&number=" + hit.number,
      { credentials: "same-origin", headers: { Accept: "application/json" } })
      .then(function (r) { return r.ok ? r.json() : null; })
      .then(function (data) {
        logCache[key] = data && data.lines ? data : null;
        show(logCache[key]);
      })
      .catch(function () { show(null); });
    return box;
  }

  /** The detail view of one process: its stages as a timeline, the failure, each stage against median and p90. */
  function detail(model, p, steps, tiers, root, redraw) {
    var c = p.chain;
    var box = el("div", "cis-h-detail");
    var back = el("button", "jenkins-button cis-h-back", "← Back to history");
    back.type = "button";
    back.addEventListener("click", function () { state.detail = false; redraw(); });
    box.appendChild(back);

    var head = el("div", "cis-h-detail__head");
    var titles = el("div");
    var h = el("h2");
    h.appendChild(link(p.id, runUrl(root, c.hits[0].job, c.hits[0].number)));
    h.appendChild(document.createTextNode(" "));
    h.appendChild(badge(statusKey(p)));
    titles.appendChild(h);
    var cur = currentStep(steps, p);
    var bad = failedBox(tiers);
    titles.appendChild(el("p", "cis-muted", [c.row, p.feature ? "PR #" + p.feature.pr.id + " " + p.feature.pr.title : null,
      p.author || null, fmtDur(elapsed(model, p)), "started " + fmtTime(c.start_ms),
      c.status === "failed" ? "failed at " + cur.name + (bad ? ": " + bad.name : "")
        : bad ? "delivered, " + bad.name + (bad.state === "warn" ? " unstable" : " not clean") : null,
      cur.live ? cur.name + ": " + liveText(model, cur.live) : null].filter(Boolean).join("  ·  ")));
    head.appendChild(titles);
    if (p.feature && p.feature.pr.url) {
      var pr = link("Open PR #" + p.feature.pr.id, p.feature.pr.url, "jenkins-button");
      pr.target = "_blank";
      pr.rel = "noopener";
      head.appendChild(pr);
    }
    box.appendChild(head);

    var configured = !!(p.flow.pyramid && p.flow.pyramid.length);
    var grid = el("div", "cis-h-detail__grid");
    var left = el("div", "cis-card");
    left.appendChild(el("h3", "cis-card__title", "Run timeline"));
    var all = allBoxes(tiers);
    var doneCount = all.filter(function (s) { return s.state === "ok"; }).length;
    left.appendChild(el("p", "cis-muted cis-card__sub", (doneCount < 10 ? "0" : "") + doneCount + " / " +
      (all.length < 10 ? "0" : "") + all.length + (bad ? (c.status === "failed" ? " · stopped at " : " · not clean: ") + bad.name : "") +
      (configured ? "" : " · short stages are left out")));
    var n = 0;
    function tile(x) {
      n++;
      var t = el("div", "cis-h-tile cis-h-tile--" + x.state);
      var top = el("div", "cis-h-tile__top");
      top.appendChild(stateIcon(x.state));
      top.appendChild(el("span", "cis-h-mono cis-muted", (n < 10 ? "0" : "") + n));
      t.appendChild(top);
      t.appendChild(el("div", "cis-h-tile__name", x.name));
      t.appendChild(el("div", "cis-h-mono", x.ms != null ? fmtDur(x.ms) : "–"));
      t.title = x.name;
      return t;
    }
    if (configured) { // one row of the pyramid's boxes, as it is drawn
      var one = el("div", "cis-h-tiles cis-h-tiles--row");
      all.forEach(function (x) { one.appendChild(tile(x)); });
      left.appendChild(one);
    } else {
      tiers.forEach(function (t) {
        var group = el("div", "cis-h-tl");
        var gh = el("div", "cis-h-tl__step");
        gh.appendChild(stateIcon(t.state));
        gh.appendChild(el("b", null, t.title));
        if (t.runs.length) {
          gh.appendChild(runLink(root, t.runs[0], "cis-h-mono"));
          gh.appendChild(el("span", "cis-h-mono cis-muted", fmtDur(t.runs[0].duration_ms)));
          if (t.wait != null) gh.appendChild(waitedSpan(p.flow, t.waitStep, t.wait, "cis-h-mono cis-muted"));
        } else {
          gh.appendChild(el("span", "cis-muted", t.next ? "expected next" : "not reached"));
        }
        group.appendChild(gh);
        var tiles = el("div", "cis-h-tiles");
        t.boxes.forEach(function (x) { tiles.appendChild(tile(x)); });
        group.appendChild(tiles);
        left.appendChild(group);
      });
    }
    if (c.status === "failed" && cur.hit) {
      var fail = el("div", "cis-h-fail");
      var ft = el("div", "cis-h-fail__title");
      ft.appendChild(statusIcon("failed", true));
      var fb = el("b", null, "Failed: ");
      fb.appendChild(link(cur.hit.job + " #" + cur.hit.number, runUrl(root, cur.hit.job, cur.hit.number)));
      ft.appendChild(fb);
      fail.appendChild(ft);
      fail.appendChild(el("p", null, bad ? "The run stopped at “" + bad.name + "”" + (bad.ms != null ? " after " + fmtDur(bad.ms) : "") + "."
        : "No stage failed: the reason is in the build log."));
      fail.appendChild(logExcerpt(root, cur.hit));
      var acts = el("div", "cis-h-links");
      var url = runUrl(root, cur.hit.job, cur.hit.number);
      acts.appendChild(link("Open console log", url + "console", "jenkins-button jenkins-button--primary"));
      acts.appendChild(link("Open build", url, "jenkins-button"));
      fail.appendChild(acts);
      left.appendChild(fail);
    }
    grid.appendChild(left);

    var right = el("div", "cis-card");
    right.appendChild(el("h3", "cis-card__title", "Stage statistics"));
    right.appendChild(el("p", "cis-muted cis-card__sub", "This run against the period's median and p90"));
    var legend = el("div", "cis-legend");
    [["cis-h-cmp__fill--ok", "this run"], ["cis-h-cmp__tick--median", "median"], ["cis-h-cmp__tick--p90", "p90"]].forEach(function (x) {
      var item = el("span", "cis-legend__item");
      item.appendChild(el("span", "cis-h-key " + x[0]));
      item.appendChild(C.annotate(el("span", null, x[1])));
      legend.appendChild(item);
    });
    right.appendChild(legend);
    all.forEach(function (s) {
      var row = el("div", "cis-h-stat");
      var top = el("div", "cis-h-stat__top");
      top.appendChild(el("span", "cis-h-stat__name", s.name));
      top.appendChild(el("span", "cis-h-mono", (s.ms != null ? fmtDur(s.ms) : "–") +
        (s.stat && s.stat.p90_ms != null ? " · p90 " + fmtDur(s.stat.p90_ms) : "")));
      row.appendChild(top);
      row.appendChild(compareBar(s));
      row.appendChild(el("div", "cis-h-mono cis-muted", s.stat && s.stat.median_ms != null ? "median " + fmtDur(s.stat.median_ms) : "no statistics in the period"));
      right.appendChild(row);
    });
    right.appendChild(el("p", "cis-muted cis-note", "– the stage did not run. Statistics: successful executions in the period selected above."));
    grid.appendChild(right);
    box.appendChild(grid);
    return box;
  }

  // --- the page --------------------------------------------------------------

  /**
   * @param opts root: the Jenkins root URL; reload(): load the model again and render (Live)
   */
  C.historyPage = function (model, opts) {
    var all = processes(model);
    var page = el("div", "cis-h");
    var body = el("div");

    var bar = el("div", "cis-h-bar");
    bar.appendChild(counters(model, all));
    var tools = el("div", "cis-h-tools");
    var search = el("input", "jenkins-input cis-search");
    search.type = "search";
    search.placeholder = "Component, build, PR, commit or package…";
    search.title = "A part of any of them (a package or an image a build produced, too). “a + b” finds what has a or b; a version that ends with a commit or a pull request (1.4.0-12.ab12cd3, PR_7.9f8e7d6) is found by that commit or pull request.";
    search.value = state.query;
    tools.appendChild(search);
    var refresh = el("button", "jenkins-button", "↻");
    refresh.type = "button";
    refresh.title = "Refresh now";
    refresh.addEventListener("click", function () { opts.reload(); });
    tools.appendChild(refresh);
    var live = el("label", "cis-h-live");
    var box = el("input");
    box.type = "checkbox";
    box.checked = C.loadPref("history-live", "1") === "1";
    live.appendChild(box);
    live.appendChild(el("span", null, "Live"));
    live.title = "Refresh every " + LIVE_MS / 1000 + " s while this tab is shown";
    tools.appendChild(live);
    bar.appendChild(tools);
    page.appendChild(bar);
    page.appendChild(body);

    // a link names the process ("#tab=lifecycle&process=api-78"): it is the one selected when the page opens
    var linkedTo = C.hashGet().process;
    if (linkedTo) {
      var wanted = all.filter(function (p) { return p.slug === linkedTo; })[0];
      if (wanted && state.linked !== linkedTo) {
        state.sel = wanted.key;
        state.linked = linkedTo; // once: a later pick in the list is not overridden by a Live refresh
      }
    }
    function redraw() {
      var shown = all.filter(matches);
      if (!shown.some(function (p) { return p.key === state.sel; })) {
        state.sel = shown.length ? shown[0].key : null;
        state.detail = false;
      }
      var sel = shown.filter(function (p) { return p.key === state.sel; })[0] || null;
      body.textContent = "";
      if (!all.length) {
        body.appendChild(el("p", "cis-muted", "No chains yet: nothing has gone through a delivery flow."));
        return;
      }
      var steps = sel ? stepsOf(model, sel) : null;
      var tiers = sel ? layout(model, sel, steps) : null;
      if (sel && state.detail) {
        body.appendChild(detail(model, sel, steps, tiers, opts.root, redraw));
        return;
      }
      var grid = el("div", "cis-h-grid");
      grid.appendChild(sidebar(model, all, shown, redraw));
      if (sel) {
        grid.appendChild(pyramid(model, sel, tiers, opts.root, opts));
        grid.appendChild(panel(model, sel, steps, tiers, opts.root, redraw, opts));
      } else {
        grid.appendChild(el("p", "cis-muted cis-h-main", "Nothing matches the filters."));
      }
      body.appendChild(grid);
    }

    var timer = null;
    search.addEventListener("input", function () {
      clearTimeout(timer);
      timer = setTimeout(function () { state.query = search.value; redraw(); }, 150);
    });

    function schedule() {
      clearInterval(liveTimer);
      liveTimer = null;
      if (!box.checked) return;
      liveTimer = setInterval(function () {
        if (!page.isConnected) { clearInterval(liveTimer); return; }
        if (page.hidden || document.hidden || document.activeElement === search) return;
        state.scroll = window.scrollY;
        opts.reload();
      }, LIVE_MS);
    }
    box.addEventListener("change", function () {
      C.savePref("history-live", box.checked ? "1" : "0");
      schedule();
    });
    schedule();

    redraw();
    page.cisDraw = function () {
      if (state.scroll != null) {
        window.scrollTo(0, state.scroll);
        state.scroll = null;
      }
    };
    return page;
  };
})();

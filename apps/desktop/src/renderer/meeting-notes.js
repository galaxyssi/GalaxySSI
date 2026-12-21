// Index locally. Each heading, Q/A block or plain paragraph is an independent note.
(() => {
  const stop = new Set(("the a an this that you your i my our they their it to at on in with of about for " +
    "and or do did does is are have had what where which who how was were would could should can please " +
    "me we us tell give describe some example experience question answer discuss talk " +
    "from know more let these those been then if " +
    "可以 这个 那个 我们 你们 你的 什么 怎么 如何 有没有 一下 介绍 说说 经历 经验 分享 请问 问题 回答 有关").split(" "));

  function terms(text) {
    const result = new Set();
    for (const word of text.normalize("NFKC").toLowerCase().match(/\p{Script=Han}+|[a-z0-9][a-z0-9+#.-]*/gu) || []) {
      if (/\p{Script=Han}/u.test(word)) {
        for (let i = 1; i < word.length; i++) {
          const pair = word.slice(i - 1, i + 1);
          if (!stop.has(pair)) result.add(pair);
        }
      } else {
        const token = word.replace(/[.-]+$/, "").replace(/([a-z]{4,})s$/, "$1");
        if (token.length > 1 && !stop.has(token)) result.add(token);
      }
    }
    return result;
  }

  function questionKey(text) {
    return text.normalize("NFKC").trim().replace(/[?!.。]+$/, "").replace(/\s+/g, " ").trim().toLowerCase();
  }

  function index(text) {
    const clean = text.replace(/\r\n?/g, "\n").trim();
    const sections = clean.split(/(?=^#{1,6}\s+)|(?=^(?:Q|问|问题)[:：])/gim);
    const records = [], counts = new Map(), answers = new Map();
    for (const section of sections) {
      const blocks = /^(?:#{1,6}\s+|(?:Q|问|问题)[:：])/i.test(section) ? [section] : section.split(/\n\s*\n/);
      for (const block of blocks) {
        const value = block.replace(/^#{1,6}\s+/, "").trim();
        if (!value) continue;
        // Only explicit, unambiguous Q/A pairs are safe to present without synthesis.
        const pair = /^(?:Q|\u95ee|\u95ee\u9898)[:\uff1a][ \t]*(.+)\n\s*(?:A|\u7b54|\u56de\u7b54|\u7b54\u6848)[:\uff1a][ \t]*(.+)$/i.exec(value);
        if (pair) {
          const key = questionKey(pair[1]);
          const answer = pair[2].trim();
          answers.set(key, !answers.has(key) && answer.length <= 600 ? answer : "");
        }
        const heading = value.split("\n", 1)[0].slice(0, 110);
        for (let i = 0; i < value.length; i += 1120) {
          const excerpt = (i ? heading + "\n" : "") + value.slice(i, i + 1200);
          const tokens = terms(excerpt);
          if (!tokens.size) continue;
          records.push({ heading, excerpt, tokens, title: terms(heading) });
          for (const token of tokens) counts.set(token, (counts.get(token) || 0) + 1);
        }
      }
    }
    return { records, counts, answers };
  }

  function search(library, query) {
    const words = terms(query), results = [];
    for (const note of library.records) {
      let score = 0, hits = 0, titleHit = false;
      for (const term of words) {
        if (!note.tokens.has(term)) continue;
        const inTitle = note.title.has(term);
        hits++;
        titleHit ||= inTitle;
        score += (inTitle ? 2 : 1) * Math.log(1 + library.records.length / library.counts.get(term));
      }
      if (hits >= 2 || titleHit) results.push({ note, score });
    }
    results.sort((a, b) => b.score - a.score);
    return results.filter(({ score }) => score >= results[0].score * 0.55).slice(0, 2).map(({ note }) => note);
  }

  // Only a deliberate redraft can hold the next automatic question in the queue.
  function scheduler({ send, preview, show, fail, cancel = () => {} }) {
    let running, waiting, timer, latest, previous, pendingKey, pendingFinal, sent;
    function retire() {
      const old = running;
      running = null;
      if (old) cancel(old);
    }
    async function flush() {
      if (!waiting || running?.manual) return;
      retire();
      const task = running = waiting;
      waiting = null;
      try {
        preview(task);
        const result = await send(task.payload, task);
        if (running !== task) return;
        if (typeof result?.english !== "string" || typeof result.chinese !== "string") fail(task);
        else show(task, result);
      } catch {
        if (running === task) fail(task);
      } finally {
        if (running === task) {
          running = null;
          flush();
        }
      }
    }
    function taskFor(row, library, normalize, topic, context) {
      const notes = search(library, normalize(topic + " " + (row.translation || "").slice(-1600)));
      const payload = { topic, context, notes: notes.map(n => n.excerpt) };
      if (row.translationFinal && row.translation && row.translation.length <= 1600 && row.target === row.translatedTarget) {
        payload.topicTranslation = row.translation;
      }
      const exact = row.sourceFinal || /[?？]$/.test(topic) ? library.answers.get(questionKey(normalize(topic))) : "";
      return { row: { ordinal: row.ordinal, target: row.target, translation: row.translation,
        translationFinal: row.translationFinal, translatedTarget: row.translatedTarget }, notes, payload, exact };
    }
    // A deliberate retry targets the displayed question even when the next caption arrives.
    function redraft(task, answer, library, normalize = s => s) {
      if (running?.manual) return;
      waiting = taskFor(task.row, library, normalize, task.payload.topic, task.payload.context);
      waiting.manual = true;
      if (answer) waiting.payload.previousAnswer = answer;
      flush();
    }
    function observe(row, library, force = false, normalize = s => s) {
      if (row.who !== "system") return;
      if (latest && row.ordinal < latest.ordinal) return;
      if (latest?.ordinal !== row.ordinal) previous = latest;
      latest = row;
      const topic = row.text.trim().slice(-1600);
      const key = JSON.stringify([row.ordinal, topic]);
      // Translation deltas must not keep postponing a stable source question.
      if (!force && key === pendingKey && (!row.sourceFinal || pendingFinal)) return;
      clearTimeout(timer);
      pendingKey = null;
      if (!force && key === sent?.key && (sent.matched || !row.translation)) return;
      if (!force && (!/[\p{L}]/u.test(topic) || (topic.length < 4 && !/[?？]$/.test(topic)))) return;
      pendingKey = key;
      pendingFinal = row.sourceFinal;
      const finished = force || row.sourceFinal || /[?？]$/.test(topic);
      const question = /^(?:how|why|when|where|what|which|can|could|would|do|did|is|are|have)\b/i.test(topic);
      const delay = finished ? 0 : /[.!。！]$/.test(topic) ? 160 : question && topic.length >= 18 ? 260 : 420;
      timer = setTimeout(() => {
        pendingKey = null;
        const task = taskFor(row, library, normalize, topic, previous?.text.slice(-800) || "");
        if (!force && key === sent?.key && !task.notes.length) return;
        sent = { key, matched: Boolean(task.notes.length) };
        waiting = task;
        flush();
      }, delay);
    }
    return { observe, redraft, clear() {
      clearTimeout(timer);
      retire();
      waiting = latest = previous = sent = pendingKey = null;
    } };
  }

  const library = { index, search, scheduler };
  if (typeof module !== "undefined") module.exports = library;
  else window.galaxyssiMeetingNotes = library;
})();

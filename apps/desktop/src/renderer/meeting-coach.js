(() => {
  const notes = window.galaxyssiMeetingNotes;
  const get = name => document.getElementById("live" + name);
  const t = window.galaxyssiDesktopI18n.translate;
  const api = window.galaxyssi;

  function setupSplit() {
    const handle = get("Split"), workspace = handle.parentElement;
    const stacked = matchMedia("(max-width: 660px)");
    function orient() { handle.setAttribute("aria-orientation", stacked.matches ? "horizontal" : "vertical"); }
    stacked.addEventListener("change", orient);
    orient();
    function move(value) {
      const ratio = Math.max(30, Math.min(70, Math.round(value)));
      workspace.style.setProperty("--captions", ratio + "fr");
      workspace.style.setProperty("--drafts", (100 - ratio) + "fr");
      handle.setAttribute("aria-valuenow", ratio);
    }
    handle.onpointerdown = event => {
      if (event.isPrimary && event.button === 0) handle.setPointerCapture(event.pointerId);
    };
    handle.onpointermove = event => {
      if (!handle.hasPointerCapture(event.pointerId)) return;
      const box = workspace.getBoundingClientRect();
      const offset = stacked.matches ? event.clientY - box.top : event.clientX - box.left;
      const size = stacked.matches ? box.height : box.width;
      const grip = stacked.matches ? handle.offsetHeight : handle.offsetWidth;
      move(100 * (offset - grip / 2) / (size - grip));
    };
    handle.onkeydown = event => {
      const current = Number(handle.getAttribute("aria-valuenow"));
      const sizes = { Home: 30, End: 70, Enter: 50, ArrowLeft: current - 1, ArrowRight: current + 1,
        ArrowUp: current - 1, ArrowDown: current + 1 };
      if (!Object.hasOwn(sizes, event.key)) return;
      event.preventDefault();
      move(sizes[event.key]);
    };
    handle.ondblclick = () => move(50);
    return () => move(50);
  }

  window.createMeetingCoach = (simplified, lane) => {
    const toggle = get("Hints"), panel = get("Coach"), retry = get("Retry");
    const history = get("History"), draft = get("Draft"), center = setupSplit();
    let library = notes.index(""), raw = "", latest, current, pending, version = 0;
    let active = false, importing = false, epoch = 0, poll;
    const atBottom = () => draft.scrollHeight - draft.clientHeight - draft.scrollTop < 12;

    function progress(key) {
      const follow = atBottom();
      get("Progress").textContent = key ? t(key) : "";
      if (follow) draft.scrollTop = draft.scrollHeight;
    }
    function refreshRetry() {
      retry.disabled = !active || !!pending || !current;
    }
    function makeEntry(task, result) {
      const note = task.notes[result ? result.source - 1 : 0];
      const entry = get("Entry").content.firstElementChild.cloneNode(true);
      entry.querySelector(".lv-topic").textContent = simplified(task.payload.topic);
      entry.querySelector(".lv-translation").textContent = simplified(result?.topicTranslation || task.row.translation || "");
      if (note) {
        entry.querySelector("details").hidden = false;
        entry.querySelector("details").open = !result;
        entry.querySelector("summary").textContent = note.heading;
        entry.querySelector("details p").textContent = note.excerpt;
      }
      if (result) {
        const zhFirst = task.row.target === "en";
        entry.querySelector(".lv-answer").textContent = simplified(zhFirst ? result.chinese : result.english);
        entry.querySelector(".lv-gloss").textContent = simplified(zhFirst ? result.english : result.chinese);
        entry.querySelector(".lv-origin").textContent = t(note ? "From your notes" : "Model answer") +
          (version > 1 ? " · " + t("Draft version") + " " + version : "");
      }
      return entry;
    }

    const queue = notes.scheduler({
      send: payload => lane()?.send("suggest", payload),
      preview(task) {
        pending = task;
        refreshRetry();
        const follow = atBottom();
        get("Preview").replaceChildren();
        if (!task.manual && task.notes.length) get("Preview").append(makeEntry(task));
        progress("Preparing reply…");
        if (follow) draft.scrollTop = draft.scrollHeight;
      },
      show(task, result) {
        pending = null;
        const follow = task.manual || atBottom();
        get("Preview").replaceChildren();
        progress("");
        if (result.english) {
          const same = current?.task.row.ordinal === task.row.ordinal && current.task.payload.topic === task.payload.topic;
          version = same && current.answer ? version + 1 : 1;
          const entry = makeEntry(task, result);
          history.append(entry);
          current = { task, answer: result.english };
          if (follow) draft.scrollTop = entry.offsetTop - history.offsetTop;
        } else if (task.manual) progress("Draft unavailable. Captions continue.");
        else if (!current) progress("Waiting for a question or topic");
        refreshRetry();
      },
      fail(task) {
        pending = null;
        if (!task.manual) {
          get("Preview").replaceChildren(makeEntry(task));
          current = { task };
        }
        progress("Draft unavailable. Captions continue.");
        refreshRetry();
      }
    });

    function cancel() {
      queue.clear();
      pending = null;
      get("Preview").replaceChildren();
      progress(current ? "" : "Waiting for a question or topic");
      refreshRetry();
    }
    function reset() {
      current = latest = null;
      history.replaceChildren();
      cancel();
    }
    retry.onclick = () => {
      if (active && current && !pending) queue.redraft(current.task, current.answer, library, simplified);
    };

    function renderLibrary() {
      const count = library.records.length;
      get("Count").textContent = count ? t("Excerpts:") + " " + count : "MD / TXT";
      get("Forget").hidden = !count && !get("Path").textContent && !get("FileStatus").textContent;
      get("Import").disabled = get("Forget").disabled = importing;
    }
    function replace(text) {
      if (raw === text) return;
      raw = text;
      library = notes.index(simplified(text));
      cancel();
      if (active && latest && !panel.hidden) queue.observe(latest, library, true, simplified);
    }
    async function update(op) {
      const refresh = op === "refreshNotes";
      clearTimeout(poll);
      const revision = ++epoch;
      if (!refresh) {
        importing = true;
        renderLibrary();
      }
      try {
        const result = await api.desktopVoice({ op });
        if (revision !== epoch || result.canceled || result.unchanged) return;
        if (result.error === "invalid") {
          get("FileStatus").textContent = t("Choose a non-empty UTF-8 MD or TXT file up to 1 MB");
          return;
        }
        if (result.error && result.error !== "unavailable") throw new Error("storage");
        get("FileStatus").textContent = result.error ? t("Notes unavailable. Waiting for the file to recover.") : "";
        get("Path").textContent = get("Path").title = result.path || "";
        replace(result.text || "");
      } catch {
        if (revision === epoch) get("FileStatus").textContent = t("Could not access encrypted notes");
      } finally {
        if (revision === epoch) {
          importing = false;
          renderLibrary();
          if (get("Path").textContent) poll = setTimeout(() => update("refreshNotes"), 750);
        }
      }
    }
    get("Import").onclick = () => update("importNotes");
    get("Forget").onclick = () => update("forgetNotes");
    function open(value) {
      panel.hidden = get("Split").hidden = !value;
      toggle.setAttribute("aria-expanded", String(value));
      clearTimeout(poll);
      if (value) {
        center();
        update("loadNotes");
      } else {
        ++epoch;
        importing = false;
        cancel();
      }
    }
    toggle.onclick = () => open(panel.hidden);
    reset();
    renderLibrary();
    return {
      render(phone, ready) {
        toggle.hidden = !phone;
        if (!phone && !panel.hidden) open(false);
        if (active && !ready) cancel();
        active = ready;
        refreshRetry();
      },
      observe(row) {
        if (!active || panel.hidden || row.who !== "system" || (latest && latest.ordinal > row.ordinal)) return;
        latest = row;
        queue.observe(row, library, false, simplified);
      },
      reset,
      lock() {
        open(false);
        reset();
        raw = "";
        library = notes.index("");
        get("Path").textContent = get("Path").title = get("FileStatus").textContent = "";
        renderLibrary();
      }
    };
  };
})();

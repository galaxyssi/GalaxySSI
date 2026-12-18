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
    const history = get("History"), draft = get("Draft"), partial = get("Partial"), center = setupSplit();
    const files = get("Library"), path = get("Path"), filename = path.querySelector("bdi");
    let library = notes.index(""), raw = "", latest, current, pending;
    let active = false, importing = false, restoring = false, deferred = false, epoch = 0, poll;
    const atBottom = () => draft.scrollHeight - draft.clientHeight - draft.scrollTop < 12;

    function progress(key) {
      const follow = atBottom();
      get("Progress").textContent = key ? t(key) : "";
      if (follow) draft.scrollTop = draft.scrollHeight;
    }
    function refreshRetry() {
      retry.hidden = !current;
      retry.disabled = !active || !!pending || !current;
    }
    function sameQuestion(task) {
      return current && current.task.row.ordinal === task.row.ordinal && current.task.payload.topic === task.payload.topic;
    }
    function newEntry(task) {
      const entry = get("Entry").content.firstElementChild.cloneNode(true);
      entry.querySelector(".lv-topic").textContent = simplified(task.payload.topic);
      return entry;
    }
    function question(task, translation) {
      if (!sameQuestion(task)) {
        const entry = newEntry(task);
        entry.querySelector(".lv-question").append(retry);
        history.append(entry);
        current = { task, entry };
      }
      const subtitle = current.entry.querySelector(".lv-translation");
      if (!subtitle.textContent) subtitle.textContent = simplified(translation || task.row.translation || "");
      return current.entry;
    }
    function appendAnswer(task, result) {
      const entry = question(task, result.topicTranslation);
      if (current.answer === result.english && current.translation === result.chinese) return;
      const response = get("Response").content.firstElementChild.cloneNode(true);
      const zhFirst = task.row.target === "en";
      response.querySelector(".lv-answer").textContent = simplified(zhFirst ? result.chinese : result.english);
      response.querySelector(".lv-gloss").textContent = simplified(zhFirst ? result.english : result.chinese);
      entry.append(response);
      current.answer = result.english;
      current.translation = result.chinese;
    }

    // Provisional text never becomes history until the bilingual response is validated.
    function previewAnswer(task, text) {
      const follow = task.manual || atBottom();
      const entry = newEntry(task);
      if (sameQuestion(task)) entry.querySelector(".lv-question").remove();
      else entry.querySelector(".lv-translation").textContent = simplified(task.payload.topicTranslation || "");
      const response = get("Response").content.firstElementChild.cloneNode(true);
      response.querySelector(".lv-answer").textContent = simplified(text);
      entry.append(response);
      partial.replaceChildren(entry);
      progress("");
      if (follow) draft.scrollTop = draft.scrollHeight;
    }
    api.onDesktopDraft(({ key, sentence }) => {
      if (!active || panel.hidden || !pending || pending.key !== key || partial.childElementCount) return;
      previewAnswer(pending, sentence);
    });
    function warm() {
      if (active && !panel.hidden) lane()?.send("warmDraft", {})?.catch(() => {});
    }
    const queue = notes.scheduler({
      send: (payload, task) => lane()?.send("suggest", { ...payload, draftKey: task.key }),
      cancel(task) {
        partial.replaceChildren();
        lane()?.send("cancelDraft", { draftKey: task.key })?.catch(() => {});
      },
      preview(task) {
        task.key = crypto.randomUUID().replaceAll("-", "");
        pending = task;
        refreshRetry();
        if (!task.manual && task.exact) previewAnswer(task, task.exact);
        else progress("Preparing reply…");
      },
      show(task, result) {
        pending = null;
        const follow = task.manual || atBottom();
        partial.replaceChildren();
        progress("");
        if (result.english) {
          appendAnswer(task, result);
          if (follow) draft.scrollTop = draft.scrollHeight;
        } else if (task.manual) progress("Draft unavailable. Captions continue.");
        else if (!current) progress("Waiting for a question or topic");
        refreshRetry();
      },
      fail(task) {
        pending = null;
        partial.replaceChildren();
        if (!task.manual) question(task);
        progress("Draft unavailable. Captions continue.");
        refreshRetry();
      }
    });

    function cancel() {
      queue.clear();
      pending = null;
      progress(current ? "" : "Waiting for a question or topic");
      refreshRetry();
    }
    function reset() {
      current = latest = null;
      deferred = false;
      draft.prepend(retry);
      history.replaceChildren();
      cancel();
    }
    retry.onclick = () => {
      if (active && current && !pending) queue.redraft(current.task, current.answer, library, simplified);
    };

    function replace(text) {
      if (raw === text) return;
      raw = text;
      library = notes.index(simplified(text));
      cancel();
      if (active && latest && !panel.hidden) {
        deferred = false;
        queue.observe(latest, library, true, simplified);
      }
    }
    async function update(op) {
      const refresh = op === "refreshNotes";
      clearTimeout(poll);
      const revision = ++epoch;
      if (!refresh) {
        importing = true;
        restoring = op === "loadNotes";
        get("Import").disabled = true;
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
        filename.textContent = path.title = result.path || "";
        replace(result.text || "");
      } catch {
        if (revision === epoch) get("FileStatus").textContent = t("Could not access encrypted notes");
      } finally {
        if (revision === epoch) {
          importing = restoring = false;
          if (deferred && active && !panel.hidden && latest) queue.observe(latest, library, false, simplified);
          deferred = false;
          get("Import").disabled = false;
          if (!files.hidden && path.title) poll = setTimeout(() => update("refreshNotes"), 750);
        }
      }
    }
    get("Import").onclick = () => update("importNotes");
    function restore() {
      if (!importing) update("loadNotes");
    }
    function stopLibrary() {
      ++epoch;
      clearTimeout(poll);
      importing = restoring = deferred = get("Import").disabled = false;
    }
    function open(value) {
      panel.hidden = get("Split").hidden = !value;
      toggle.setAttribute("aria-expanded", String(value));
      if (value) {
        center();
        warm();
        restore();
      } else {
        cancel();
      }
    }
    toggle.onclick = () => open(panel.hidden);
    reset();
    return {
      render(phone, ready) {
        toggle.hidden = !phone;
        if (!phone && !files.hidden) stopLibrary();
        files.hidden = !phone;
        if (!phone && !panel.hidden) open(false);
        if (active && !ready) cancel();
        const connected = !active && ready;
        active = ready;
        if (connected) warm();
        refreshRetry();
      },
      observe(row) {
        if (!active || panel.hidden || row.who !== "system" || (latest && latest.ordinal > row.ordinal)) return;
        latest = row;
        // Do not draft the first question against an empty library during startup.
        if (restoring) { deferred = true; return; }
        queue.observe(row, library, false, simplified);
      },
      restore,
      reset,
      lock() {
        stopLibrary();
        open(false);
        reset();
        raw = "";
        library = notes.index("");
        filename.textContent = path.title = get("FileStatus").textContent = "";
      }
    };
  };
})();

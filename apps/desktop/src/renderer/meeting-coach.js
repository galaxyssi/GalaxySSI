(() => {
  const notes = window.galaxyssiMeetingNotes;
  const get = name => document.getElementById("live" + name);
  const t = window.galaxyssiDesktopI18n.translate;
  const api = window.galaxyssi;

  window.createMeetingCoach = (simplified, lane) => {
    const toggle = get("Hints"), panel = get("Coach"), file = get("File");
    const pin = get("Pin"), retry = get("Retry"), reference = get("Reference");
    const remember = get("Remember").querySelector("input");
    let library = notes.index(""), raw = "", latest, active = false, pinned = false;
    let loaded = false, importing = false, epoch = 0;

    function display(task, result) {
      const note = task?.notes[result ? result.source - 1 : 0];
      const zhFirst = task?.row.target === "en";
      get("Topic").textContent = simplified(task?.payload.topic || "");
      get("TopicTranslation").textContent = simplified(result?.topicTranslation || task?.row.translation || "");
      get("Answer").textContent = simplified((zhFirst ? result?.chinese : result?.english) || "");
      get("Gloss").textContent = simplified((zhFirst ? result?.english : result?.chinese) || "");
      get("Origin").textContent = !result ? "" : t(note ? "From your notes" : "Model answer");
      reference.hidden = !note;
      reference.open = false;
      reference.querySelector("summary").textContent = note?.heading || "";
      reference.querySelector("p").textContent = note?.excerpt || "";
      pin.disabled = !result && !note;
      get("Draft").scrollTop = 0;
    }

    function progress(key) { get("Progress").textContent = key ? t(key) : ""; }

    const queue = notes.scheduler({
      send: payload => lane()?.send("suggest", payload),
      preview(task) {
        progress("Preparing reply…");
        // The excerpt is available locally even while the separate text turn runs.
        display(task);
        reference.open = Boolean(task.notes.length);
      },
      show(task, result) {
        if (result.english) display(task, result);
        else display();
        progress(get("Answer").textContent ? "" : "Waiting for a question or topic");
      },
      fail(task) {
        display(task);
        reference.open = true;
        progress("Draft unavailable. Captions continue.");
      }
    });

    function freeze(value) {
      pinned = value;
      pin.setAttribute("aria-pressed", String(value));
      retry.disabled = pinned || !active || !latest;
      if (value) { queue.clear(); progress("Reply pinned"); }
    }
    function reset() {
      queue.clear();
      latest = null;
      freeze(false);
      display();
      progress("Waiting for a question or topic");
    }
    function redraft() {
      if (active && latest && !pinned) queue.observe(latest, library, true, simplified);
    }
    retry.onclick = redraft;
    pin.onclick = () => {
      freeze(!pinned);
      if (!pinned) { progress(""); redraft(); }
    };

    function renderLibrary() {
      const count = library.records.length;
      get("Count").textContent = count ? t("Excerpts:") + " " + count : "MD / TXT";
      get("Forget").hidden = !count && !get("FileStatus").textContent;
      get("Remember").hidden = !count;
      for (const button of [get("Import"), get("Forget"), remember]) button.disabled = importing;
    }
    function replace(text, saved, parsed = notes.index(simplified(text))) {
      raw = text;
      library = parsed;
      remember.checked = saved;
      loaded = true;
      queue.clear();
      freeze(false);
      display();
      progress("Waiting for a question or topic");
      redraft();
    }
    async function update(action) {
      if (importing) return;
      const current = epoch;
      importing = true;
      get("FileStatus").textContent = "";
      renderLibrary();
      try {
        await action(() => current === epoch);
      } catch {
        if (current === epoch) get("FileStatus").textContent = t("Could not access encrypted notes");
      } finally {
        if (current === epoch) { importing = false; renderLibrary(); }
      }
    }
    function load() {
      if (!loaded) update(async valid => {
        const result = await api.desktopVoice({ op: "loadNotes" });
        if (result.error) throw new Error("load");
        if (valid()) {
          loaded = true;
          if (result.text) replace(result.text, true);
        }
      });
    }
    get("Import").onclick = () => file.click();
    file.onchange = () => {
      const selected = file.files[0];
      file.value = "";
      if (!selected) return;
      update(async valid => {
        let text, parsed;
        try {
          if (selected.size > 1024 * 1024 || !/\.(?:txt|md)$/i.test(selected.name)) throw new Error();
          text = new TextDecoder("utf-8", { fatal: true }).decode(await selected.arrayBuffer());
          parsed = notes.index(simplified(text));
          if (!parsed.records.length || text.includes("\0")) throw new Error();
        } catch {
          if (valid()) get("FileStatus").textContent = t("Choose a non-empty UTF-8 MD or TXT file up to 1 MB");
          return;
        }
        if (!valid()) return;
        if (remember.checked && !(await api.desktopVoice({ op: "saveNotes", text })).ok) throw new Error("save");
        if (valid()) replace(text, remember.checked, parsed);
      });
    };
    remember.onchange = () => update(async valid => {
      const checked = remember.checked;
      try {
        const op = checked ? { op: "saveNotes", text: raw } : { op: "forgetNotes" };
        if (!(await api.desktopVoice(op)).ok) throw new Error("storage");
      } catch (error) {
        if (valid()) remember.checked = !checked;
        throw error;
      }
    });
    get("Forget").onclick = () => update(async valid => {
      if (!(await api.desktopVoice({ op: "forgetNotes" })).ok) throw new Error("remove");
      if (valid()) replace("", false);
    });
    function open(value) {
      panel.hidden = !value;
      toggle.setAttribute("aria-expanded", String(value));
      if (value) load();
      else reset();
    }
    toggle.onclick = () => open(panel.hidden);
    reset();
    renderLibrary();
    return {
      render(phone, ready) {
        toggle.hidden = !phone;
        if (!phone && !panel.hidden) open(false);
        if (active && !ready) {
          queue.clear();
          if (!pinned) progress("");
        }
        active = ready;
        retry.disabled = !active || pinned || !latest;
      },
      observe(row) {
        if (!active || panel.hidden || row.who !== "system" || (latest && latest.ordinal > row.ordinal)) return;
        latest = row;
        retry.disabled = pinned;
        if (!pinned) queue.observe(row, library, false, simplified);
      },
      reset,
      lock() {
        epoch++;
        importing = loaded = false;
        raw = "";
        library = notes.index("");
        remember.checked = false;
        get("FileStatus").textContent = "";
        renderLibrary();
        open(false);
      }
    };
  };
})();

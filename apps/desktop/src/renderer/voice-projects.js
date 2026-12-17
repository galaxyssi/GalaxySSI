(() => {
  const el = id => document.getElementById(id);
  const panel = el("voiceProjects");
  const status = el("voiceProjectStatus");
  const bound = el("voiceBoundProjects");
  const search = el("voiceProjectSearch");
  const find = el("voiceProjectFind");
  const choices = el("voiceProjectChoices");
  const phone = el("voiceProjectPhone");
  const folder = el("voiceProjectFolder");
  const thread = el("voiceProjectThread");
  const selected = el("voiceProjectSelection");
  const bind = el("voiceProjectBind");
  const documents = el("voiceProjectDocuments");
  let rows = [], generation = 0, timer, busy = false;

  function clearChoices() {
    rows = [];
    for (const select of [phone, folder, thread]) select.replaceChildren();
    selected.textContent = "";
    choices.hidden = bind.disabled = true;
    documents.checked = false;
    documents.disabled = true;
  }

  function close() {
    generation++;
    clearTimeout(timer);
    panel.open = false;
    busy = find.disabled = false;
    bound.replaceChildren();
    search.value = status.textContent = "";
    clearChoices();
  }
  window.GalaxySSIVoiceProjects = { close };

  function optionList(select, pairs) {
    select.replaceChildren(new Option(t("Choose…"), ""));
    for (const [key, label] of pairs) select.add(new Option(label, key));
  }

  function check() {
    selected.textContent = thread.value ? folder.value + " / " + thread.selectedOptions[0].text : "";
    bind.disabled = busy || !phone.value || !folder.value || !thread.value;
    documents.checked = false;
    documents.disabled = bind.disabled;
  }
  phone.onchange = thread.onchange = check;
  folder.onchange = () => {
    optionList(thread, rows.filter(row => row.cwd === folder.value).map(row => [
      row.choice, [row.title, row.updated && new Date(row.updated * 1000).toLocaleString(), row.suffix].filter(Boolean).join(" · ")
    ]));
    check();
  };

  function showBindings(bindings) {
    bound.replaceChildren();
    for (const row of bindings) {
      const section = document.createElement("section");
      const title = document.createElement("strong");
      title.textContent = [row.phone, row.title, row.suffix].filter(Boolean).join(" · ");
      const detail = document.createElement("small");
      detail.textContent = row.cwd;
      if (row.documents) detail.textContent += " · " + t("Document search enabled");
      const state = document.createElement("span");
      state.textContent = ({ running: t("Running"), waiting: t("Waiting for Codex to release the chat"),
        queued: t("Queued") })[row.state] || t("Linked");
      if (row.pending > 1) state.textContent += " · " + row.pending;
      const remove = document.createElement("button");
      remove.type = "button";
      remove.className = "secondary-button";
      remove.textContent = t("Unlink");
      remove.onclick = () => request("revoke", { target: row.id });
      section.append(title, detail, state, remove);
      bound.append(section);
    }
  }

  async function request(operation, params = {}) {
    if (!panel.open || (busy && operation !== "revoke")) return;
    clearTimeout(timer);
    const revision = ++generation;
    const listing = operation === "list";
    if (!listing) {
      busy = find.disabled = bind.disabled = true;
      status.textContent = t("Loading…");
      clearChoices();
    }
    let data;
    try { data = await window.galaxyssi.voiceProjects({ operation, ...params }); }
    catch { data = { error: "project_unavailable" }; }
    if (!panel.open || revision !== generation) return;
    busy = find.disabled = false;
    if (data.error) {
      status.textContent = ({
        project_no_phone: t("No active voice call on an authorized phone."),
        project_stale: t("Selection expired. Search again."),
        project_changed: t("The selected project or conversation has changed."),
        project_in_use: t("Already linked. Unlink the previous chat first.")
      })[data.error] || t("Codex conversations unavailable");
    } else if (operation === "choices") {
      rows = data.projects;
      optionList(phone, data.phones.map(p => [p.choice, p.label]));
      optionList(folder, [...new Set(rows.map(p => p.cwd))].map(cwd => [cwd, cwd]));
      optionList(thread, []);
      choices.hidden = !rows.length;
      status.textContent = !rows.length ? t("No matching Codex chats") :
        data.more ? t("Showing recent matches. Narrow the search by title.") : "";
    } else {
      if (!listing) status.textContent = "";
      // Keep the current keyboard focus intact when the state has not changed.
      const key = JSON.stringify(data.bindings);
      if (key !== bound.snapshot) {
        showBindings(data.bindings);
        bound.snapshot = key;
      }
    }
    if (bound.children.length || !listing) timer = setTimeout(() => request("list"), 5000);
  }
  panel.ontoggle = () => {
    bound.snapshot = null;
    if (panel.open) request("list");
    else close();
  };
  find.onclick = () => request("choices", { search: search.value.trim() });
  search.oninput = clearChoices;
  search.onkeydown = event => { if (event.key === "Enter") find.click(); };
  bind.onclick = () => request("bind", { target: thread.value, phone: phone.value, documents: documents.checked });
})();

(() => {
  const el = id => document.getElementById(id);
  const panel = el("voiceProjects");
  const status = el("voiceProjectStatus");
  const bound = el("voiceBoundProjects");
  let generation = 0;
  function close() {
    generation++;
    panel.open = false;
    panel.hidden = true;
    bound.replaceChildren();
    status.textContent = "";
  }

  async function refresh(target) {
    const current = ++generation;
    const operation = target ? "revoke" : "list";
    let data;
    try { data = await window.galaxyssi.voiceProjects({ operation, target }); }
    catch { data = null; }
    if (current !== generation) return;
    if (!data || data.error) {
      status.textContent = t("Document permissions unavailable");
      return;
    }
    status.textContent = "";
    bound.replaceChildren();
    for (const row of data.folders) {
      const section = document.createElement("section");
      const title = document.createElement("strong");
      title.textContent = row.phone;
      const detail = document.createElement("small");
      detail.textContent = row.cwd;
      const remove = document.createElement("button");
      remove.type = "button";
      remove.className = "secondary-button";
      remove.textContent = t("Revoke document search");
      remove.onclick = () => refresh(row.id);
      section.append(title, detail, remove);
      bound.append(section);
    }
    panel.hidden = !data.folders.length;
  }

  window.GalaxySSIVoiceProjects = { close, refresh };
})();

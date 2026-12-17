(() => {
  const api = window.galaxyssi;
  const t = window.galaxyssiDesktopI18n.translate;
  const get = name => document.getElementById("live" + name);
  const dialog = get("Voice"), launcher = get("VoiceButton"), scene = get("Scene"), language = get("Language");
  const scroll = get("Scroll"), rows = get("Rows"), empty = get("Empty"), status = get("Status");
  const start = get("Start"), stop = get("Stop"), notice = get("Notice");
  const sources = { mic: get("Mic"), system: get("System") };
  const mic = sources.mic.querySelector("select"), system = sources.system.querySelector("select");
  const volume = get("Volume").querySelector("input");
  const muted = { mic: false, system: false };
  const isChat = () => scene.value === "chat";
  const isPhone = () => scene.value === "phone";
  const clock = seconds => [Math.floor(seconds / 60), Math.floor(seconds % 60)]
    .map(n => String(n).padStart(2, "0")).join(":");
  let call, deviceScan = 0, scanning = false, paused = false, following = true;
  let closing = Promise.resolve(), scanError = "", noticeTimer;
  const entries = [], byId = new Map();

  function label(element, key) {
    element.title = t(key);
    element.setAttribute("aria-label", element.title);
  }
  function message(key, temporary = false) {
    clearTimeout(noticeTimer);
    notice.textContent = key ? t(key) : "";
    if (temporary) noticeTimer = setTimeout(() => { notice.textContent = ""; }, 3500);
  }
  function render() {
    const live = Boolean(call?.ready), connecting = call && !live;
    sources.system.hidden = !isPhone();
    mic.disabled = system.disabled = Boolean(call);
    get("Refresh").hidden = Boolean(call);
    get("Refresh").disabled = scanning;
    get("Volume").hidden = !isChat();
    get("Private").hidden = isChat();
    stop.hidden = !call;
    start.hidden = Boolean(connecting || (isChat() && call));
    start.disabled = scanning || (isPhone() && !system.value);
    start.textContent = t(call ? paused ? "Resume transcription" : "Pause"
      : isChat() ? "Start conversation" : "Start transcription");
    launcher.classList.toggle("active", Boolean(call));
    launcher.querySelector("span").hidden = !call;
    label(launcher, call ? scene.selectedOptions[0].dataset.i18n : "Live voice");
    for (const [name, section] of Object.entries(sources)) {
      const button = section.querySelector("button");
      button.setAttribute("aria-pressed", String(muted[name]));
      label(button, muted[name] ? "Resume capture" : button.dataset.label);
      button.disabled = paused;
    }
    status.textContent = t(connecting ? "Connecting" : paused ? "Paused"
      : live ? muted.mic && (!isPhone() || muted.system) ? "Microphone muted"
        : isChat() ? "Listening" : "Transcribing"
      : entries.length ? "Voice ended" : scene.selectedOptions[0].dataset.i18n);
    empty.querySelector("p").textContent = t(live ? "Waiting for speech"
      : isPhone() ? "With participants’ consent, microphone audio and all sound on the selected playback device go to Codex. Muting in the meeting app does not mute this microphone."
      : isChat() ? "Audio from your microphone goes to Codex for live conversation."
      : "With participants’ consent, microphone audio goes to Codex for captions.");
    get("Copy").disabled = !entries.length;
  }
  function selectDevices(select, options) {
    const chosen = select.value;
    select.replaceChildren(...options.map(({ name, id }) => new Option(name, id)));
    if (chosen && options.some(o => o.id === chosen)) select.value = chosen;
    else select.value = (options.find(o => o.default) || options[0])?.id || "";
  }
  async function scan() {
    if (call) return;
    scanning = true;
    const n = ++deviceScan;
    render();
    const [inputs, outputs] = await Promise.all([
      navigator.mediaDevices.enumerateDevices().catch(() => []),
      isPhone() ? api.desktopVoice({ op: "outputs" }).catch(() => null) : null
    ]);
    if (n !== deviceScan) return;
    const microphones = inputs.filter(d => d.kind === "audioinput" && d.deviceId)
      .map(d => ({ name: d.label || t("Default microphone"), id: d.deviceId, default: d.deviceId === "default" }));
    selectDevices(mic, microphones.length ? microphones : [{ name: t("Default microphone"), id: "default" }]);
    if (isPhone()) selectDevices(system, outputs?.devices || []);
    scanError = isPhone() && !system.value
      ? outputs?.error === "windows" ? "System audio requires Windows" : "Playback device unavailable" : "";
    scanning = false;
    message(scanError);
    render();
  }
  function follow() {
    if (following && dialog.open) scroll.scrollTop = scroll.scrollHeight;
  }
  scroll.addEventListener("scroll", () => {
    following = scroll.scrollHeight - scroll.clientHeight - scroll.scrollTop < 10;
    get("Latest").hidden = following;
  });
  get("Latest").onclick = () => { following = true; follow(); get("Latest").hidden = true; };
  new ResizeObserver(follow).observe(scroll);
  function updateRow(row) {
    const zh = (row.text.match(/\p{Script=Han}/gu) || []).length;
    row.target = zh && zh >= (row.text.match(/[a-z]+/gi) || []).length ? "en" : "zh";
    const both = language.value === "both";
    const show = both || (language.value === "zh" && row.target === "zh");
    const translated = show && row.target === row.translatedTarget && row.translation !== row.text
      ? row.translation : "";
    row.original.classList.toggle("secondary", both);
    row.original.hidden = !both && Boolean(translated);
    if (row.original.textContent !== row.text) row.original.textContent = row.text;
    if (row.second.textContent !== translated) row.second.textContent = translated;
    row.second.hidden = !translated;
    if (show && row.sourceText !== row.text && /[\p{L}]/u.test(row.text) && call) {
      call.pending.add(row);
    }
  }
  async function translate(session) {
    if (session.translating || session !== call || !session.ready || !session.pending.size) return;
    const batch = [];
    for (const row of session.pending) {
      session.pending.delete(row);
      if (language.value === "original" || (language.value === "zh" && row.target === "en")) continue;
      batch.push({ row, text: row.text, target: row.target });
      if (batch.length === 12) break;
    }
    if (!batch.length) return;
    session.translating = true;
    try {
      const { translations } = await session.tracks.mic.send("translate", {
        lines: batch.map(({ text, target }) => ({ text, target }))
      });
      if (call !== session) return;
      if (translations?.length !== batch.length) throw new Error("translation");
      batch.forEach(({ row, text, target }, i) => {
        if (row.target !== target || !row.text.startsWith(text)) return;
        row.sourceText = text;
        row.translatedTarget = target;
        row.translation = translations[i].trim();
        updateRow(row);
      });
      follow();
    } catch {
      if (call === session) message("Translation unavailable. Showing original captions.", true);
    } finally {
      session.translating = false;
    }
  }
  function append(session, source, item) {
    if (call !== session || !session.ready) return;
    const who = item.reply ? "assistant" : source;
    const key = item.id && who + ":" + item.id;
    const existing = key && byId.get(key);
    if (existing?.part.final) return;
    const now = performance.now() - session.started;
    let row = existing?.row;
    const last = entries.at(-1);
    // V3 can assign one ID per word, whereas ASR completion replaces a single item by ID.
    if (!row && item.fragment && !item.final && last?.who === who && !last.parts.at(-1).final &&
        last.text.length < 160 && !/[。！？?!]$|\.\s*$/.test(last.text) &&
        (item.start ?? now) - last.end < 900) row = last;
    if (!row) {
      if (!item.text.trim()) return;
      const article = document.createElement("article");
      const title = document.createElement("strong");
      const time = document.createElement("time");
      title.textContent = item.reply ? "GalaxySSI" : source === "system" ? t("System audio")
        : isChat() || isPhone() ? t("You") : t("Microphone");
      time.textContent = clock(now / 1000);
      row = { title: title.textContent, time: time.textContent, who, parts: [], text: "", original: document.createElement("p"),
        second: document.createElement("p") };
      article.className = who;
      article.append(title, time, row.original, row.second);
      rows.append(article);
      entries.push(row);
      empty.hidden = true;
      get("Copy").disabled = false;
    }
    const part = existing?.part || { text: "" };
    if (!existing) {
      row.parts.push(part);
      if (key) byId.set(key, { row, part });
    }
    part.text = item.delta ? part.text + item.text : item.text;
    part.final = item.final;
    row.end = item.end ?? now;
    const next = row.parts.map(p => p.text).join("").trimStart();
    if (row.text === next) return;
    if (row.sourceText && !next.startsWith(row.sourceText)) row.translation = "";
    row.text = next;
    updateRow(row);
    follow();
  }
  function reset() {
    entries.length = 0;
    byId.clear();
    rows.replaceChildren();
    following = true;
    get("Latest").hidden = true;
    empty.hidden = false;
    get("Time").textContent = "00:00";
    message("");
  }
  function end(reason) {
    const session = call;
    if (!session) return;
    call = null;
    paused = false;
    clearInterval(session.timer);
    clearInterval(session.translator);
    session.pending.clear();
    closing = Promise.allSettled(Object.values(session.tracks).map(track => track.stop()));
    render();
    if (reason) {
      const errors = { mic: "Allow microphone access or check the selected input", device: "Playback device unavailable",
        login: "Sign in to Codex to use live voice", closed: "Voice connection lost" };
      message(errors[reason] || "Voice service unavailable");
    }
  }
  async function begin() {
    if (call || scanning || scanError) return;
    reset();
    const session = call = { tracks: {}, pending: new Set() };
    launcher.querySelector("span").textContent = "00:00";
    render();
    await closing;
    if (session !== call) return;
    try {
      for (const source of isPhone() ? ["mic", "system"] : ["mic"]) {
        const panel = sources[source];
        const track = window.galaxyssiLiveAudio.createTrack({
          api, source, chat: isChat(), device: panel.querySelector("select").value,
          onText: item => append(session, source, item),
          onLevel: level => { panel.querySelector("meter").value = level; },
          onError: reason => { if (session === call) end(reason); }
        });
        session.tracks[source] = track;
        track.setVolume(volume.valueAsNumber / 100);
        track.setMuted(muted[source]);
      }
      await Promise.all(Object.values(session.tracks).map(track => track.start()));
      if (session !== call) return;
      session.ready = true;
      session.started = performance.now();
      for (const track of Object.values(session.tracks)) track.enable();
      session.timer = setInterval(() => {
        const text = clock((performance.now() - session.started) / 1000);
        get("Time").textContent = launcher.querySelector("span").textContent = text;
      }, 500);
      session.translator = setInterval(() => translate(session), 650);
      render();
    } catch { if (session === call) end("unavailable"); }
  }
  launcher.onclick = () => {
    dialog.querySelectorAll("[data-label]").forEach(node => label(node, node.dataset.label));
    dialog.showModal();
    if (!call) scan();
    render();
    follow();
  };
  get("Back").onclick = () => dialog.close();
  get("Refresh").onclick = scan;
  scene.onchange = () => {
    end();
    reset();
    muted.mic = muted.system = false;
    scan();
  };
  language.onchange = () => { entries.forEach(updateRow); follow(); };
  volume.oninput = () => call?.tracks.mic?.setVolume(volume.valueAsNumber / 100);
  for (const [name, panel] of Object.entries(sources)) {
    panel.querySelector("button").onclick = () => {
      muted[name] = !muted[name];
      call?.tracks[name]?.setMuted(muted[name]);
      render();
    };
  }
  start.onclick = () => {
    if (!call) return begin();
    paused = !paused;
    for (const [source, track] of Object.entries(call.tracks)) track.setMuted(paused || muted[source]);
    render();
  };
  stop.onclick = () => end();
  get("Copy").onclick = async () => {
    const text = entries.map(row => [row.time + " " + row.title, row.text,
      row.text === row.sourceText && !row.second.hidden ? row.translation : ""].filter(Boolean).join("\n")).join("\n\n");
    try { await navigator.clipboard.writeText(text); message("Transcript copied", true); }
    catch { message("Copy failed", true); }
  };
  api.onSensitiveStateClear(() => { end(); reset(); dialog.close(); });
  window.addEventListener("pagehide", () => end());
  new MutationObserver(render).observe(document.documentElement, { attributeFilter: ["lang"] });
  render();
})();

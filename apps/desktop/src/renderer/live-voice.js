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
  let call, deviceScan = 0, scanning = false, paused = false, following = true, locked = false;
  let closing = Promise.resolve(), scanError = "", noticeTimer;
  const entries = [], byId = new Map();
  const sceneKey = "galaxyssi.liveVoiceScene";
  let convert;
  function simplified(text) {
    if (!/\p{Script=Han}/u.test(text)) return text;
    convert ??= window.OpenCC.Converter({ from: "tw", to: "cn" });
    return convert(text);
  }
  try {
    const saved = localStorage.getItem(sceneKey);
    if ([...scene.options].some(option => option.value === saved)) scene.value = saved;
  } catch { /* Keep the default mode when storage is unavailable. */ }
  const fontKey = "galaxyssi.liveCaptionSize";
  const coach = window.createMeetingCoach(simplified, () => call?.tracks.system);
  let size = 18;
  function setSize(value) {
    size = Math.min(36, Math.max(12, Math.round(value)));
    rows.style.setProperty("--caption-size", size + "px");
    get("Coach").style.setProperty("--caption-size", size + "px");
    get("Size").value = String(size);
    get("Smaller").disabled = size <= 12;
    get("Larger").disabled = size >= 36;
    follow();
  }
  function adjustSize(delta) {
    setSize(size + delta);
    try { localStorage.setItem(fontKey, String(size)); } catch { /* session only */ }
  }
  get("Smaller").onclick = () => adjustSize(-1);
  get("Larger").onclick = () => adjustSize(1);
  try { setSize(Number(localStorage.getItem(fontKey)) || size); } catch { setSize(size); }

  function label(element, key) {
    element.title = t(key);
    element.setAttribute("aria-label", element.title);
  }
  function message(key, temporary = false) {
    clearTimeout(noticeTimer);
    notice.textContent = key ? t(key) : "";
    if (temporary) noticeTimer = setTimeout(() => { notice.textContent = t(notice.dataset.issue || ""); }, 3500);
  }
  function render() {
    const live = Boolean(call?.started), connecting = call && !live;
    const issues = Object.entries(call?.states || {}).filter(([, state]) => !["live", "connecting"].includes(state));
    const reconnecting = issues.length > 0 && !Object.values(call.states).includes("live");
    sources.system.hidden = !isPhone();
    coach.render(isPhone(), isPhone() && !locked && !paused && !muted.system && call?.states.system === "live");
    mic.disabled = scanning && !call;
    system.disabled = (scanning && !call) || !system.options.length;
    get("Volume").hidden = !isChat();
    get("Private").hidden = isChat();
    stop.hidden = !call;
    start.hidden = Boolean(connecting || (isChat() && call));
    start.disabled = !call && (scanning || (isPhone() && !system.value));
    start.textContent = t(call ? paused ? "Resume transcription" : "Pause"
      : isChat() ? "Start conversation" : isPhone() ? "Begin" : "Start transcription");
    launcher.classList.toggle("active", Boolean(call));
    launcher.querySelector("span").hidden = !call;
    label(launcher, call ? scene.selectedOptions[0].dataset.i18n : "Live voice");
    for (const [name, section] of Object.entries(sources)) {
      const button = section.querySelector("button");
      button.setAttribute("aria-pressed", String(muted[name]));
      label(button, muted[name] ? "Resume capture" : button.dataset.label);
      button.disabled = paused;
      section.classList.toggle("retry", issues.some(([source]) => source === name));
    }
    const problem = issues[0]?.[1];
    const hint = !call ? scanError
      : issues.some(([, reason]) => reason === "login") ? "Sign in to Codex to use live voice"
      : ["mic", "permission"].includes(problem) ? "Allow microphone access or check the selected input"
      : problem === "device" ? "Playback device unavailable"
      : issues.length > 1 ? ""
      : problem ? (issues[0][0] === "system" ? "Reconnecting system audio" : "Reconnecting microphone") : "";
    if (hint !== notice.dataset.issue) {
      notice.dataset.issue = hint;
      message(hint);
    }
    status.textContent = t(paused ? "Paused" : reconnecting ? "Reconnecting audio" : connecting ? "Connecting"
      : live ? muted.mic && (!isPhone() || muted.system) ? "Microphone muted"
        : isChat() ? "Listening" : "Transcribing"
      : entries.length ? "Voice ended" : scene.selectedOptions[0].dataset.i18n);
    empty.querySelector("p").textContent = t(live ? "Waiting for speech"
      : isPhone() ? "With participants’ consent, microphone audio and all sound on the selected playback device go to Codex. Muting in the meeting app does not mute this microphone."
      : isChat() ? "Audio from your microphone goes to Codex for live conversation."
      : "With participants’ consent, microphone audio goes to Codex for captions.");
    get("Copy").hidden = isPhone();
    get("Copy").disabled = !entries.length;
  }
  function selectDevices(select, options) {
    const chosen = select.value;
    if (call && chosen && !options.some(o => o.id === chosen)) {
      options.push({ name: t("Device disconnected"), id: chosen });
    }
    select.replaceChildren(...options.map(({ name, id }) => new Option(name, id)));
    if (chosen && options.some(o => o.id === chosen)) select.value = chosen;
    else select.value = (options.find(o => o.default) || options[0])?.id || "";
  }
  async function scan() {
    if (locked) return;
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
    render();
  }
  navigator.mediaDevices.addEventListener?.("devicechange", () => {
    if (dialog.open || call) scan();
  });
  function follow() {
    if (following && dialog.open) scroll.scrollTop = scroll.scrollHeight;
  }
  scroll.addEventListener("scroll", () => {
    following = scroll.scrollHeight - scroll.clientHeight - scroll.scrollTop < 10;
    get("Latest").hidden = isPhone() || following;
  });
  get("Latest").onclick = () => { following = true; follow(); get("Latest").hidden = true; };
  new ResizeObserver(follow).observe(scroll);
  function updateRow(row) {
    const zh = (row.text.match(/\p{Script=Han}/gu) || []).length;
    row.target = zh && zh >= (row.text.match(/[a-z]+/gi) || []).length ? "en" : "zh";
    const both = language.value === "both";
    const show = both || (language.value === "zh" && row.target === "zh");
    const original = simplified(row.text);
    const target = show && row.translation && row.target === row.translatedTarget ? simplified(row.translation) : "";
    const translated = target !== original ? target : "";
    row.original.classList.toggle("secondary", both);
    row.original.hidden = !both && Boolean(translated);
    if (row.original.textContent !== original) row.original.textContent = original;
    if (row.second.textContent !== translated) row.second.textContent = translated;
    row.second.hidden = !translated;
    if (isChat() && show && row.sourceText !== row.text && /[\p{L}]/u.test(row.text) && call) {
      call.pending.add(row);
    }
  }
  async function translate(session) {
    if (!isChat() || session.translating || session !== call || locked || !session.pending.size) return;
    const lane = Object.values(session.tracks).find(track => track.ready);
    if (!lane) return;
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
      const { translations } = await lane.send("translate", {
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
      if (call === session && !lane.ready) batch.forEach(({ row }) => session.pending.add(row));
      else if (call === session && !notice.dataset.issue) message("Translation unavailable. Showing original captions.", true);
    } finally {
      session.translating = false;
    }
  }
  function append(session, source, item, attempt) {
    if (call !== session || !session.started || locked) return;
    const who = item.reply ? "assistant" : source;
    const key = item.id && who + ":" + attempt + ":" + item.id;
    const existing = key && byId.get(key);
    if (existing?.part?.final) return;
    const now = performance.now() - session.started;
    let row = existing?.row;
    const last = entries.at(-1);
    // V3 can assign one ID per word, whereas ASR completion replaces a single item by ID.
    if (!row && item.fragment && !item.final && last?.who === who && last.attempt === attempt && !last.parts.at(-1).final &&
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
      row = { title: title.textContent, time: time.textContent, who, attempt, parts: [], text: "", original: document.createElement("p"),
        second: document.createElement("p") };
      article.className = who;
      article.append(title, time, row.original, row.second);
      rows.append(article);
      row.ordinal = entries.length;
      entries.push(row);
      empty.hidden = true;
      get("Copy").disabled = false;
    }
    if (item.pair) {
      if (key) byId.set(key, { row });
      row.sourceText = row.text = item.text;
      row.translation = item.translation;
      row.sourceFinal = item.sourceFinal;
      row.translationFinal = item.translationFinal;
      row.translatedTarget = /\p{Script=Han}/u.test(item.translation) ? "zh" : "en";
      updateRow(row);
      coach.observe(row);
      follow();
      return;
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
    coach.reset();
    entries.length = 0;
    byId.clear();
    rows.replaceChildren();
    following = true;
    get("Latest").hidden = true;
    empty.hidden = false;
    get("Time").textContent = "00:00";
    message("");
  }
  function end() {
    const session = call;
    if (!session) return;
    call = null;
    paused = false;
    clearInterval(session.timer);
    clearInterval(session.translator);
    session.pending.clear();
    closing = Promise.allSettled(Object.values(session.tracks).map(track => track.stop()));
    render();
  }
  async function begin() {
    if (call || scanning || scanError) return;
    reset();
    const session = call = { tracks: {}, states: {}, pending: new Set() };
    launcher.querySelector("span").textContent = "00:00";
    render();
    await closing;
    if (session !== call) return;
    for (const source of isPhone() ? ["mic", "system"] : ["mic"]) {
      const panel = sources[source];
      session.states[source] = "connecting";
      const lane = session.tracks[source] = window.galaxyssiLiveAudio.createLane({
        api, source, chat: isChat(), device: panel.querySelector("select").value,
        volume: volume.valueAsNumber / 100, muted: paused || muted[source],
        onText: (item, attempt) => append(session, source, item, attempt),
        onLevel: level => { if (session === call || !call) panel.querySelector("meter").value = level; },
        onState: state => {
          if (session !== call) return;
          session.states[source] = state;
          if (state === "live" && !session.started) {
            session.started = performance.now();
            session.timer = setInterval(() => {
              const text = clock((performance.now() - session.started) / 1000);
              get("Time").textContent = launcher.querySelector("span").textContent = text;
            }, 500);
            if (isChat()) session.translator = setInterval(() => translate(session), 650);
          }
          render();
        }
      });
      if (locked) lane.suspend();
      else lane.start();
    }
  }
  launcher.onclick = () => {
    dialog.querySelectorAll("[data-label]").forEach(node => label(node, node.dataset.label));
    dialog.showModal();
    if (isPhone()) coach.restore();
    if (!call) scan();
    render();
    follow();
  };
  get("Back").onclick = () => dialog.close();
  scene.onchange = () => {
    try { localStorage.setItem(sceneKey, scene.value); } catch { /* session only */ }
    end();
    reset();
    muted.mic = muted.system = false;
    if (isPhone()) coach.restore();
    scan();
  };
  language.onchange = () => { entries.forEach(updateRow); follow(); };
  volume.oninput = () => call?.tracks.mic?.setVolume(volume.valueAsNumber / 100);
  for (const [name, panel] of Object.entries(sources)) {
    panel.querySelector("select").onchange = event => call?.tracks[name]?.select(event.target.value);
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
    const text = entries.map(row => [row.time + " " + row.title, row.original.textContent,
      row.text === row.sourceText && !row.second.hidden ? row.second.textContent : ""].filter(Boolean).join("\n")).join("\n\n");
    try { await navigator.clipboard.writeText(text); message("Transcript copied", true); }
    catch { message("Copy failed", true); }
  };
  api.onSensitiveStateClear(() => {
    if (locked) return;
    locked = true;
    coach.lock();
    deviceScan++;
    if (call) call.reopen = dialog.open;
    dialog.close();
    if (!call) return reset();
    for (const track of Object.values(call.tracks)) track.suspend();
    rows.replaceChildren();
  });
  api.onSensitiveStateResume?.(() => {
    if (!locked) return;
    locked = false;
    if (!call) return;
    for (const row of entries) rows.append(row.original.parentElement);
    if (call.reopen && !dialog.open) dialog.showModal();
    for (const [source, track] of Object.entries(call.tracks)) {
      call.states[source] = "switching";
      track.resume();
    }
    scan();
    follow();
  });
  window.addEventListener("pagehide", () => end());
  new MutationObserver(render).observe(document.documentElement, { attributeFilter: ["lang"] });
  render();
})();

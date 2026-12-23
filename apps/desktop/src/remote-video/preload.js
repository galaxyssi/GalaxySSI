"use strict";
const { contextBridge, ipcRenderer } = require("electron");

contextBridge.exposeInMainWorld("displaySource", {
  start: callback => { ipcRenderer.once("display:start", (_, args) => callback(args)); },
  answer: sdp => ipcRenderer.send("display:answer", sdp),
  stats: data => ipcRenderer.send("display:stats", data),
  ended: () => ipcRenderer.send("display:ended")
});

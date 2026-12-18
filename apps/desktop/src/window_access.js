const { pathToFileURL } = require("node:url");

function desktopIpc(ipc, getWindow, entry) {
  const trustedPage = pathToFileURL(entry).href;
  function trusted(event) {
    const window = getWindow();
    return Boolean(window && !window.isDestroyed() && event.sender === window.webContents &&
      event.senderFrame && event.senderFrame === window.webContents.mainFrame &&
      event.senderFrame.url === trustedPage);
  }
  return {
    handle: (name, handler) => ipc.handle(name, (event, ...args) => {
      if (!trusted(event)) throw new Error("Desktop IPC requires the local main window");
      return handler(event, ...args);
    }),
    on: (name, handler) => ipc.on(name, (event, ...args) => {
      if (trusted(event)) handler(event, ...args);
    }),
    removeHandler: name => ipc.removeHandler(name)
  };
}

function externalLink(input) {
  if (typeof input !== "string") throw new Error("Invalid link");
  const url = new URL(input);
  if (!["https:", "http:"].includes(url.protocol) || url.username || url.password) {
    throw new Error("Only ordinary web links may open in the browser");
  }
  return url.href;
}

module.exports = { desktopIpc, externalLink };

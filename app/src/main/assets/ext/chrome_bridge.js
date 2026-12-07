(() => {
  if (typeof window === "undefined") return;

  window.importScripts = function () {};

  let nextReqId = 1;
  const pendingCalls = new Map();

  function makeReqId(prefix) {
    return `${prefix}_${Date.now()}_${nextReqId++}`;
  }

  window.__resolveBridgeCall = function (reqId, payloadJson, isError) {
    const entry = pendingCalls.get(reqId);
    if (!entry) return;
    pendingCalls.delete(reqId);
    try {
      const parsed = typeof payloadJson === "string" ? JSON.parse(payloadJson) : payloadJson;
      if (isError) {
        entry.reject(new Error((parsed && parsed.error) || String(parsed || "Bridge error")));
      } else {
        entry.resolve(parsed);
      }
    } catch (e) {
      if (isError) {
        entry.reject(new Error(String(payloadJson || e)));
      } else {
        entry.resolve(payloadJson);
      }
    }
  };

  function b64ToUint8Array(b64) {
    const bin = atob(b64 || "");
    const len = bin.length;
    const bytes = new Uint8Array(len);
    for (let i = 0; i < len; i++) {
      bytes[i] = bin.charCodeAt(i);
    }
    return bytes;
  }

  // Polyfill fetch through native OkHttp / Asset reader to avoid CORS in WebView controller
  window.fetch = function (input, init = {}) {
    const url = typeof input === "string" ? input : (input && input.url) || "";
    const method = (init && init.method) || "GET";
    const headers = (init && init.headers) || {};
    const body = (init && init.body) || null;
    const signal = init && init.signal;

    if (signal && signal.aborted) {
      return Promise.reject(new DOMException("Aborted", "AbortError"));
    }

    const reqId = makeReqId("fetch");
    return new Promise((resolve, reject) => {
      let aborted = false;
      const onAbort = () => {
        aborted = true;
        pendingCalls.delete(reqId);
        reject(new DOMException("Aborted", "AbortError"));
      };
      if (signal && typeof signal.addEventListener === "function") {
        signal.addEventListener("abort", onAbort, { once: true });
      }

      pendingCalls.set(reqId, {
        resolve: (res) => {
          if (signal && typeof signal.removeEventListener === "function") {
            signal.removeEventListener("abort", onAbort);
          }
          if (aborted) return;
          const bytes = b64ToUint8Array(res.bodyBase64 || "");
          const mimeType = res.mimeType || "application/octet-stream";
          const headerMap = new Map();
          if (res.headers && typeof res.headers === "object") {
            for (const [k, v] of Object.entries(res.headers)) {
              headerMap.set(String(k).toLowerCase(), String(v));
            }
          }
          resolve({
            ok: Boolean(res.ok),
            status: Number(res.status || 200),
            statusText: String(res.statusText || "OK"),
            headers: {
              get: (name) => headerMap.get(String(name || "").toLowerCase()) || null,
            },
            async arrayBuffer() {
              return bytes.buffer.slice(bytes.byteOffset, bytes.byteOffset + bytes.byteLength);
            },
            async blob() {
              return new Blob([bytes], { type: mimeType });
            },
            async text() {
              return new TextDecoder("utf-8").decode(bytes);
            },
            async json() {
              const txt = new TextDecoder("utf-8").decode(bytes);
              return JSON.parse(txt);
            },
          });
        },
        reject: (err) => {
          if (signal && typeof signal.removeEventListener === "function") {
            signal.removeEventListener("abort", onAbort);
          }
          if (!aborted) reject(err);
        },
      });

      try {
        AndroidBridge.httpFetch(
          reqId,
          url,
          method,
          JSON.stringify(headers || {}),
          body === null || body === undefined ? "" : String(body)
        );
      } catch (e) {
        pendingCalls.delete(reqId);
        reject(e);
      }
    });
  };

  const runtimeListeners = [];
  const storageChangeListeners = [];
  const tabUpdatedListeners = [];
  const alarmListeners = [];

  window.__dispatchChromeRuntimeMessage = function (msgJson, commandId) {
    let msg;
    try {
      msg = typeof msgJson === "string" ? JSON.parse(msgJson) : msgJson;
    } catch {
      msg = msgJson;
    }
    let responded = false;
    const sendResponse = (resp) => {
      if (responded) return;
      responded = true;
      try {
        AndroidBridge.onCommandResult(commandId || "", JSON.stringify(resp === undefined ? null : resp));
      } catch {}
    };
    for (const fn of runtimeListeners) {
      try {
        const asyncRet = fn(msg, {}, sendResponse);
        if (asyncRet === true) {
          return;
        }
      } catch {}
    }
    if (!responded) {
      sendResponse({ ok: false, error: "No listener handled message" });
    }
  };

  window.__dispatchTabUpdated = function (tabId, changeInfoJson, tabJson) {
    let changeInfo = {};
    let tab = {};
    try { changeInfo = JSON.parse(changeInfoJson || "{}"); } catch {}
    try { tab = JSON.parse(tabJson || "{}"); } catch {}
    for (const fn of tabUpdatedListeners) {
      try {
        fn(tabId, changeInfo, tab);
      } catch {}
    }
  };

  function wrapCallback(promise, cb) {
    if (typeof cb === "function") {
      promise.then(
        (res) => { try { cb(res); } catch {} },
        () => { try { cb(undefined); } catch {} }
      );
    }
    return promise;
  }

  window.chrome = {
    runtime: {
      lastError: null,
      getURL: (path) => {
        const clean = String(path || "").replace(/^\/+/, "");
        return `app-asset://${clean}`;
      },
      getPlatformInfo: (cb) => wrapCallback(Promise.resolve({ os: "android", arch: "arm" }), cb),
      sendMessage: (payload, cb) => {
        try {
          AndroidBridge.onRuntimeMessage(JSON.stringify(payload || {}));
        } catch {}
        return wrapCallback(Promise.resolve(undefined), cb);
      },
      onMessage: {
        addListener: (fn) => { if (typeof fn === "function") runtimeListeners.push(fn); },
      },
      onInstalled: { addListener: () => {} },
      onStartup: { addListener: () => {} },
      onConnect: { addListener: () => {} },
    },
    storage: {
      local: {
        get: (keys, cb) => {
          const p = new Promise((resolve) => {
            try {
              const raw = AndroidBridge.storageGet(JSON.stringify(keys === undefined ? null : keys));
              resolve(JSON.parse(raw || "{}"));
            } catch {
              resolve({});
            }
          });
          return wrapCallback(p, cb);
        },
        set: (items, cb) => {
          const p = new Promise((resolve) => {
            try {
              AndroidBridge.storageSet(JSON.stringify(items || {}));
            } catch {}
            resolve();
          });
          return wrapCallback(p, cb);
        },
        remove: (keys, cb) => {
          const p = new Promise((resolve) => {
            try {
              AndroidBridge.storageRemove(JSON.stringify(keys));
            } catch {}
            resolve();
          });
          return wrapCallback(p, cb);
        },
      },
      onChanged: {
        addListener: (fn) => { if (typeof fn === "function") storageChangeListeners.push(fn); },
      },
    },
    tabs: {
      get: (tabId, cb) => {
        const p = new Promise((resolve, reject) => {
          try {
            const raw = AndroidBridge.tabsGet(Number(tabId || 0));
            const obj = JSON.parse(raw || "null");
            if (!obj) reject(new Error("Tab not found"));
            else resolve(obj);
          } catch (e) {
            reject(e);
          }
        });
        return wrapCallback(p, cb);
      },
      query: (queryInfo, cb) => {
        const p = new Promise((resolve) => {
          try {
            const raw = AndroidBridge.tabsQuery(JSON.stringify(queryInfo || {}));
            resolve(JSON.parse(raw || "[]"));
          } catch {
            resolve([]);
          }
        });
        return wrapCallback(p, cb);
      },
      update: (tabId, props, cb) => {
        const reqId = makeReqId("tabupd");
        const p = new Promise((resolve) => {
          pendingCalls.set(reqId, { resolve, reject: () => resolve(null) });
          try {
            AndroidBridge.tabsUpdate(reqId, Number(tabId || 0), String((props && props.url) || ""));
          } catch {
            pendingCalls.delete(reqId);
            resolve(null);
          }
        });
        return wrapCallback(p, cb);
      },
      create: (props, cb) => {
        const reqId = makeReqId("tabcrt");
        const p = new Promise((resolve) => {
          pendingCalls.set(reqId, { resolve, reject: () => resolve(null) });
          try {
            AndroidBridge.tabsCreate(reqId, String((props && props.url) || "about:blank"));
          } catch {
            pendingCalls.delete(reqId);
            resolve(null);
          }
        });
        return wrapCallback(p, cb);
      },
      reload: (tabId, cb) => {
        const reqId = makeReqId("tabrel");
        const p = new Promise((resolve) => {
          pendingCalls.set(reqId, { resolve, reject: () => resolve(null) });
          try {
            AndroidBridge.tabsReload(reqId, Number(tabId || 0));
          } catch {
            pendingCalls.delete(reqId);
            resolve(null);
          }
        });
        return wrapCallback(p, cb);
      },
      remove: (tabId, cb) => {
        const p = new Promise((resolve) => {
          try { AndroidBridge.tabsRemove(Number(tabId || 0)); } catch {}
          resolve();
        });
        return wrapCallback(p, cb);
      },
      sendMessage: (tabId, payload, cb) => {
        try { AndroidBridge.onRuntimeMessage(JSON.stringify(payload || {})); } catch {}
        return wrapCallback(Promise.resolve(undefined), cb);
      },
      onUpdated: {
        addListener: (fn) => { if (typeof fn === "function") tabUpdatedListeners.push(fn); },
      },
    },
    scripting: {
      executeScript: (injection) => {
        const target = (injection && injection.target) || {};
        const func = injection && injection.func;
        const args = (injection && injection.args) || [];
        if (typeof func !== "function") {
          return Promise.resolve([]);
        }
        const reqId = makeReqId("exec");
        return new Promise((resolve, reject) => {
          pendingCalls.set(reqId, { resolve, reject });
          try {
            AndroidBridge.scriptingExecute(
              reqId,
              Number(target.tabId || 0),
              Boolean(target.allFrames),
              func.toString(),
              JSON.stringify(args)
            );
          } catch (e) {
            pendingCalls.delete(reqId);
            reject(e);
          }
        });
      },
    },
    cookies: {
      getAll: (details, cb) => {
        const p = new Promise((resolve) => {
          try {
            const raw = AndroidBridge.cookiesGetAll(JSON.stringify(details || {}));
            resolve(JSON.parse(raw || "[]"));
          } catch {
            resolve([]);
          }
        });
        return wrapCallback(p, cb);
      },
      remove: (details, cb) => {
        const reqId = makeReqId("ckrm");
        const p = new Promise((resolve) => {
          pendingCalls.set(reqId, { resolve, reject: () => resolve(null) });
          try {
            AndroidBridge.cookiesRemove(reqId, JSON.stringify(details || {}));
          } catch {
            pendingCalls.delete(reqId);
            resolve(null);
          }
        });
        return wrapCallback(p, cb);
      },
    },
    browsingData: {
      removeOrigins: (opts, dataToRemove, cb) => {
        const reqId = makeReqId("bdro");
        const p = new Promise((resolve) => {
          pendingCalls.set(reqId, { resolve, reject: () => resolve() });
          try {
            AndroidBridge.clearBrowsingData(reqId, JSON.stringify(dataToRemove || {}));
          } catch {
            pendingCalls.delete(reqId);
            resolve();
          }
        });
        return wrapCallback(p, cb);
      },
      remove: (opts, dataToRemove, cb) => {
        const reqId = makeReqId("bdr");
        const p = new Promise((resolve) => {
          pendingCalls.set(reqId, { resolve, reject: () => resolve() });
          try {
            AndroidBridge.clearBrowsingData(reqId, JSON.stringify(dataToRemove || {}));
          } catch {
            pendingCalls.delete(reqId);
            resolve();
          }
        });
        return wrapCallback(p, cb);
      },
    },
    downloads: {
      download: (opts, cb) => {
        const p = new Promise((resolve) => {
          try {
            const id = AndroidBridge.downloadsSave(
              String((opts && opts.url) || ""),
              String((opts && opts.filename) || "meta_vault.xlsx")
            );
            resolve(id);
          } catch {
            resolve(0);
          }
        });
        return wrapCallback(p, cb);
      },
    },
    alarms: {
      create: () => {},
      clear: () => Promise.resolve(true),
      onAlarm: {
        addListener: (fn) => { if (typeof fn === "function") alarmListeners.push(fn); },
      },
    },
    declarativeNetRequest: {
      updateSessionRules: (opts) => {
        try {
          const add = opts && Array.isArray(opts.addRules) ? opts.addRules : [];
          AndroidBridge.setMediaBlock(add.length > 0);
        } catch {}
        return Promise.resolve();
      },
    },
  };
})();

"use strict";

const $ = (selector) => document.querySelector(selector);
const fields = (form) => form.elements;
const text = (tag, value, css) => {
  const element = document.createElement(tag);
  element.textContent = value ?? "";
  if (css) element.className = css;
  return element;
};
const timestamp = new Intl.DateTimeFormat(undefined, { dateStyle: "medium", timeStyle: "medium" });
const date = (value) => (value ? timestamp.format(value) : "—");
const showValue = (value) => (typeof value === "object" ? JSON.stringify(value) : String(value));
let state,
  view = "login",
  stream,
  paused = false,
  editor,
  candidate,
  adminRevision;
let polling = false;
let overviewRequest;
const traffic = new Map();

async function api(path, body, signal) {
  const options =
    body === undefined
      ? {}
      : {
          method: "POST",
          headers: { "Content-Type": "application/json", "X-Admin-Request": "1" },
          body: JSON.stringify(body),
        };
  const response = await fetch("/api/" + path, { ...options, signal });
  const data = await response.json();
  if (!response.ok) {
    if (response.status === 401 && path !== "login") navigate("login");
    throw new Error(data.error);
  }
  return data;
}
function notice(message = "") {
  $("#message").textContent = message;
  $("#message").hidden = !message;
}
function button(label, fn) {
  const b = text("button", label);
  b.type = "button";
  b.onclick = () =>
    Promise.resolve()
      .then(fn)
      .catch((e) => notice(e.message));
  return b;
}
function navigate(next) {
  overviewRequest?.abort();
  if (stream) {
    stream.close();
    stream = null;
  }
  document.querySelectorAll("dialog[open]").forEach((d) => d.close());
  view = next;
  for (const id of ["login", "sensors", "traffic", "admin"]) $("#" + id).hidden = next !== id;
  $("nav").hidden = $("#logout").hidden = next === "login";
  document.querySelectorAll("[data-view]").forEach((b) => {
    if (b.dataset.view === next) b.setAttribute("aria-current", "page");
    else b.removeAttribute("aria-current");
  });
  notice();
  if (next === "sensors") {
    $("#overviewLive").checked = true;
    renderSensors();
    followOverview();
  }
  if (next === "admin") fillAdmin();
  if (next === "traffic") {
    traffic.clear();
    paused = false;
    renderTraffic();
    listen();
  }
  if (next === "login") $("#loginForm [name=password]").focus();
}
let previousSensors = "";
async function refresh(path = "state", signal) {
  const data = await api(path, undefined, signal);
  if (
    signal?.aborted ||
    (state && (data.revision < state.revision || data.readingVersion < state.readingVersion))
  )
    return;
  const registryChanged = data.revision !== state?.revision;
  state = data;
  if (view === "admin") renderStatus();
  if (view === "traffic" && registryChanged) renderTraffic();
  if (view === "sensors" && $("#overviewLive").checked) {
    const current = JSON.stringify(data);
    if (current !== previousSensors) renderSensors();
    previousSensors = current;
  }
}

async function followOverview() {
  overviewRequest?.abort();
  if (!$("#overviewLive").checked) return;
  overviewRequest = new AbortController();
  const { signal } = overviewRequest;
  let path = "state";
  while (!signal.aborted) {
    let delay = 100;
    try {
      await refresh(path, signal);
      if (signal.aborted) return;
      path = "state?after=" + state.readingVersion;
    } catch (e) {
      if (signal.aborted) return;
      notice(e.message);
      delay = 2000;
    }
    // Coalesce bursts while keeping at most one overview request in flight.
    await new Promise((resolve) => setTimeout(resolve, delay));
  }
}
$("#overviewLive").onchange = followOverview;
function submit(form, fn) {
  form.onsubmit = async (event) => {
    event.preventDefault();
    const modal = form.closest("dialog");
    if (modal) modal.querySelector(".formError").textContent = "";
    const action = event.submitter;
    if (action) action.disabled = true;
    try {
      await fn(form);
    } catch (e) {
      if (modal) modal.querySelector(".formError").textContent = e.message;
      else notice(e.message);
    } finally {
      if (action) action.disabled = false;
    }
  };
}
submit($("#loginForm"), async (form) => {
  await api("login", { password: fields(form).password.value });
  form.reset();
  state = null;
  await refresh();
  navigate("sensors");
});
$("#logout").onclick = async () => {
  try {
    await api("logout", {});
  } finally {
    navigate("login");
    state = null;
  }
};
$("nav").onclick = (e) => {
  if (e.target.dataset.view && e.target.dataset.view !== view) navigate(e.target.dataset.view);
};
document.querySelectorAll(".close").forEach((b) => (b.onclick = () => b.closest("dialog").close()));

function cells(row, n) {
  return Array.from({ length: n }, () => row.insertCell());
}
const qualityLabels = [
  "Below noise floor",
  "Poor reception",
  "Marginal reception",
  "Good reception",
  "Very good reception",
  "Excellent reception",
];
function renderSensors() {
  const tbody = $("#sensorRows");
  tbody.replaceChildren();
  $("#noDevices").hidden = state.devices.length > 0;
  $("#deviceCount").textContent = state.devices.length;
  $("#seenCount").textContent = state.devices.filter((d) => d.state?.at).length + " received";
  $("#summaryRadio").textContent = state.sourceStatus;
  $("#summaryMqtt").textContent = state.mqttStatus;
  $("#brokerHost").textContent = state.mqtt.host ? state.mqtt.host + ":" + state.mqtt.port : "";
  $("#brokerHost").hidden = !state.mqtt.host;
  state.devices.forEach((d, index) => {
    const [device, values, seen, radio, actions] = cells(tbody.insertRow(), 5);
    device.append(
      text("strong", d.name || d.model),
      text("small", d.model),
      text("small", "HA " + d.haId + " · Radio " + d.rtl433Id, "mono"),
    );
    const last = d.state || {};
    seen.textContent = last.at ? date(last.at) : "Never received";
    d.entities.forEach((entity) => {
      const reading = last.measurements?.[entity.key];
      const block = text("div", "", "reading");
      block.append(
        text("small", entity.name || entity.attribute),
        text("strong", reading ? [showValue(reading.value), entity.unit].filter(Boolean).join(" ") : "—"),
      );
      if (reading) {
        const push = text("span", "Push · " + reading.push, "push");
        push.dataset.status = reading.push;
        if (reading.reason) push.title = reading.reason;
        block.append(text("small", date(reading.at)), push);
        if (reading.reason) block.append(text("small", reading.reason));
        if (reading.okAt) block.append(text("small", "Last successful push " + date(reading.okAt)));
      }
      values.append(block);
    });
    const snr = last.snr == null ? NaN : Number(last.snr);
    if (Number.isFinite(snr)) {
      let q = [0, 5, 10, 20].findIndex((limit) => snr < limit);
      if (q < 0) q = snr <= 30 ? 4 : 5;
      const badge = text("span", qualityLabels[q], "quality q" + q);
      const bars = text("span", "", "signalBars");
      bars.setAttribute("aria-hidden", "true");
      for (let level = 0; level < 6; level++) {
        const bar = document.createElement("i");
        if (level <= q) bar.className = "lit";
        bars.append(bar);
      }
      badge.prepend(bars);
      radio.append(badge);
    }
    for (const [k, label] of [
      ["rssi", "RSSI"],
      ["snr", "SNR"],
      ["noise", "Noise"],
    ])
      radio.append(text("small", label + " " + (last[k] == null ? "unavailable" : last[k] + " dB")));
    if (["rssi", "snr", "noise"].some((k) => last[k] == null))
      radio.append(text("small", "Use rtl_433 -M level to include signal levels.", "hint"));
    actions.append(button("Edit sensor", () => openEditor(null, index)));
  });
}

function listen() {
  const source = new EventSource("/api/traffic");
  stream = source;
  $("#scanStatus").textContent = "Connecting…";
  source.onopen = () => {
    if (source === stream) $("#scanStatus").textContent = "Live";
  };
  source.onerror = () => {
    if (source === stream) $("#scanStatus").textContent = "Reconnecting…";
  };
  source.addEventListener("overflow", () => notice("Some frames were dropped during heavy traffic."));
  source.onmessage = (event) => {
    if (source !== stream || paused) return;
    const { at, frame } = JSON.parse(event.data);
    const key = JSON.stringify([String(frame.model).toLowerCase(), String(frame.id).toLowerCase()]);
    const previous = traffic.get(key);
    traffic.set(key, {
      at,
      frame: { ...previous?.frame, ...frame },
      count: (previous?.count ?? 0) + 1,
    });
    scheduleTraffic();
  };
}
let scheduled = false;
function scheduleTraffic() {
  if (scheduled) return;
  scheduled = true;
  requestAnimationFrame(() => {
    scheduled = false;
    if (view === "traffic") renderTraffic();
  });
}
function renderTraffic() {
  const tbody = $("#trafficRows");
  tbody.replaceChildren();
  $("#noTraffic").hidden = traffic.size > 0;
  $("#pause").textContent = paused ? "Resume" : "Pause";
  for (const item of traffic.values()) {
    const { frame, count, at } = item;
    const index = state.devices.findIndex(
      (d) =>
        d.model.toLowerCase() === String(frame.model).toLowerCase() &&
        d.rtl433Id.toLowerCase() === String(frame.id).toLowerCase(),
    );
    const known = state.devices[index];
    const [device, attributes, received, actions] = cells(tbody.insertRow(), 4);
    device.append(
      text("strong", known?.name || frame.model),
      text("small", frame.model + " · " + frame.id, "mono"),
    );
    attributes.append(
      text(
        "div",
        Object.entries(frame)
          .filter(([k]) => !["model", "id"].includes(k))
          .map(([k, v]) => k + " = " + showValue(v))
          .join(" · "),
        "frame mono",
      ),
    );
    received.append(text("strong", count), text("small", date(at)));
    const buttons = text("div", "", "actions");
    buttons.append(
      known
        ? button("Edit sensor", () => openEditor(frame, index))
        : button("Add to whitelist", () => openEditor(frame)),
      button("Replace ID", () => openReplacement(frame)),
    );
    actions.append(buttons);
  }
}
$("#openTraffic").onclick = () => navigate("traffic");
$("#pause").onclick = () => {
  paused = !paused;
  if (paused) {
    stream.close();
    stream = null;
    $("#scanStatus").textContent = "Paused";
  } else listen();
  renderTraffic();
};
$("#clear").onclick = () => {
  traffic.clear();
  if (!paused) {
    stream.close();
    listen();
  }
  renderTraffic();
};

const settingsTabs = [...document.querySelectorAll(".settingsTabs [role=tab]")];
function selectSettingsTab(selected) {
  for (const tab of settingsTabs) {
    const active = tab === selected;
    tab.setAttribute("aria-selected", String(active));
    tab.tabIndex = active ? 0 : -1;
    document.getElementById(tab.getAttribute("aria-controls")).hidden = !active;
  }
}
settingsTabs.forEach((tab, index) => {
  tab.onclick = () => selectSettingsTab(tab);
  tab.onkeydown = (event) => {
    const count = settingsTabs.length;
    const destinations = {
      ArrowRight: (index + 1) % count,
      ArrowLeft: (index + count - 1) % count,
      Home: 0,
      End: count - 1,
    };
    if (!Object.hasOwn(destinations, event.key)) return;
    event.preventDefault();
    const next = settingsTabs[destinations[event.key]];
    selectSettingsTab(next);
    next.focus();
  };
});

function fillAdmin() {
  adminRevision = state.revision;
  fields($("#sourceForm")).process.value = state.rtl433.process || "";
  const form = fields($("#mqttForm"));
  form.host.value = state.mqtt.host || "";
  form.port.value = state.mqtt.port;
  form.username.value = state.mqtt.username || "";
  form.password.value = "";
  form.removePassword.checked = false;
  $("#mode").checked = state.mqtt.reconfigExisting;
  fields($("#typesForm")).types.value = state.entityTypes.join("\n");
  const classType = fields($("#classesForm")).type;
  const previousType = classType.value;
  classType.replaceChildren(...state.entityTypes.map((type) => new Option(type, type)));
  if (state.entityTypes.includes(previousType)) classType.value = previousType;
  fillClassList();
  renderStatus();
}
function renderStatus() {
  $("#radioStatus").textContent = state.sourceStatus;
  $("#mqttStatus").textContent = state.mqttStatus;
  document.querySelectorAll(".controls").forEach((bar) => {
    const service = bar.dataset.service;
    const configured = service === "mqtt" ? !!state.mqtt.host : !!state.rtl433.process;
    for (const btn of bar.children) btn.disabled = !configured;
  });
}
async function adminSave(path, data) {
  await api(path, { ...data, revision: adminRevision });
  await refresh();
  fillAdmin();
  notice("Settings saved.");
}
document.querySelectorAll(".controls").forEach((bar) => {
  for (const [operation, label] of [
    ["start", "Start"],
    ["stop", "Stop"],
    ["restart", "Restart"],
  ])
    bar.append(button(label, () => adminSave("service", { service: bar.dataset.service, operation })));
});
submit($("#sourceForm"), (form) => adminSave("source", { process: fields(form).process.value }));
const listValues = (value) =>
  value
    .split("\n")
    .map((line) => line.trim())
    .filter(Boolean);
submit($("#typesForm"), (form) => adminSave("entity-types", { types: listValues(fields(form).types.value) }));

function classesFor(type) {
  const classes = state.entityClasses[type];
  return Array.isArray(classes) ? classes : [];
}
function fillClassList() {
  const form = $("#classesForm"),
    f = fields(form);
  f.classes.value = classesFor(f.type.value).join("\n");
  f.classes.disabled = form.querySelector("button").disabled = !f.type.value;
}
fields($("#classesForm")).type.onchange = fillClassList;
submit($("#classesForm"), (form) =>
  adminSave("entity-classes", {
    type: fields(form).type.value,
    classes: listValues(fields(form).classes.value),
  }),
);
submit($("#mqttForm"), (form) => {
  const f = fields(form),
    data = { host: f.host.value, port: Number(f.port.value), username: f.username.value };
  if (f.password.value || f.removePassword.checked)
    data.password = f.removePassword.checked ? "" : f.password.value;
  return adminSave("mqtt", data);
});
$("#mode").onchange = async (e) => {
  try {
    await adminSave("mode", { enabled: e.target.checked });
  } catch (err) {
    e.target.checked = state.mqtt.reconfigExisting;
    notice(err.message);
  }
};
submit($("#passwordForm"), async (form) => {
  await api("password", Object.fromEntries(new FormData(form)));
  form.reset();
  await refresh();
  fillAdmin();
  notice("Password updated.");
});

const entityFields = [
  ["attribute", "Attribute"],
  ["name", "Name"],
  ["type", "HA type"],
  ["rename", "Output key (rename)"],
  ["entityClass", "Device class"],
  ["unit", "Unit"],
  ["conversion", "Conversion"],
  ["valueTemplate", "HA template (value_template)"],
  ["onValue", "ON value"],
  ["offValue", "OFF value"],
];
function inputField(container, label, value = "", elementName = "input") {
  const wrapper = text("label", label),
    input = document.createElement(elementName);
  input.value = value ?? "";
  wrapper.append(input);
  container.append(wrapper);
  return input;
}
function declaredChoice(attribute, field, choices, type) {
  const matches = new Set(
    state.devices.flatMap((device) =>
      device.entities
        .filter((e) => e.attribute === attribute && (!type || e.type === type) && choices.includes(e[field]))
        .map((e) => e[field]),
    ),
  );
  return matches.size === 1 ? matches.values().next().value : "";
}
function suggestedType(attribute) {
  const choices = state.entityTypes;
  const declared = declaredChoice(attribute, "type", choices);
  if (declared) return declared;
  if (attribute === "battery_ok" && choices.includes("binary_sensor")) return "binary_sensor";
  return choices.includes("sensor") ? "sensor" : (choices[0] ?? "");
}
function suggestedClass(attribute, type) {
  const choices = classesFor(type);
  const declared = declaredChoice(attribute, "entityClass", choices, type);
  if (declared) return declared;
  let name = attribute;
  if (attribute === "temperature_F" || attribute === "temperature_C") name = "temperature";
  if (attribute === "battery_ok") name = "battery";
  return choices.includes(name) ? name : "";
}
function typed(value) {
  try {
    return JSON.parse(value);
  } catch {
    return value;
  }
}
function addEntity(entity, selected, existing = false) {
  const box = document.createElement(existing ? "details" : "fieldset");
  let check;
  if (existing) {
    box.className = "savedEntity";
    box.open = editor.entries.length === 0;
    const summary = text("summary", entity.name || entity.attribute);
    if (entity.name && entity.name !== entity.attribute) summary.append(text("code", entity.attribute));
    box.append(summary);
  } else {
    const legend = document.createElement("legend"),
      toggleLabel = text("label", "", "inline");
    check = document.createElement("input");
    check.type = "checkbox";
    check.checked = selected;
    toggleLabel.append(check, document.createTextNode(entity.attribute || "Manual attribute"));
    legend.append(toggleLabel);
    box.append(legend);
  }
  const included = () => existing || check.checked;
  const grid = text("div", "", "entityGrid");
  box.append(grid);
  grid.hidden = !selected;
  const inputs = {};
  for (const [key, label] of entityFields) {
    const value = entity[key];
    if (key === "type") {
      const select = inputField(grid, label, "", "select");
      const choices = existing ? [entity.type] : state.entityTypes;
      for (const type of choices) select.add(new Option(type, type));
      if (!choices.length) select.add(new Option("Add a type in Administration first", ""));
      select.value = existing ? entity.type : suggestedType(entity.attribute);
      select.disabled = existing;
      inputs.type = select;
      continue;
    }
    if (key === "entityClass") {
      inputs[key] = inputField(grid, label, "", "select");
      continue;
    }
    inputs[key] = inputField(
      grid,
      label,
      ["onValue", "offValue"].includes(key) && value != null ? JSON.stringify(value) : value,
    );
  }
  inputs.rename.parentElement.append(
    text(
      "small",
      existing
        ? "Changes the MQTT state topic. Leave blank to use the attribute. Your Home Assistant ID stays the same."
        : "Optional MQTT key and part of the HA unique ID. Defaults to the attribute.",
    ),
  );
  function fillClasses(preferred) {
    const choices = new Set(classesFor(inputs.type.value));
    if (existing && entity.entityClass) choices.add(entity.entityClass);
    inputs.entityClass.replaceChildren(
      new Option("None", ""),
      ...Array.from(choices, (c) => new Option(c, c)),
    );
    inputs.entityClass.value = choices.has(preferred) ? preferred : "";
  }
  fillClasses(existing ? entity.entityClass : suggestedClass(entity.attribute, inputs.type.value));
  if (existing && !entity.rename) {
    let outputEdited = false;
    inputs.rename.oninput = () => {
      outputEdited = true;
    };
    inputs.rename.placeholder = entity.attribute;
    inputs.attribute.oninput = () => {
      inputs.rename.placeholder = inputs.attribute.value.trim();
      if (!outputEdited) {
        inputs.rename.value = inputs.attribute.value.trim() === entity.attribute ? "" : entity.attribute;
      }
    };
  } else if (!existing) {
    let typeChosen = false;
    let classChosen = false;
    inputs.entityClass.onchange = () => {
      classChosen = true;
    };
    inputs.type.onchange = () => {
      typeChosen = true;
      classChosen = false;
      fillClasses(suggestedClass(inputs.attribute.value, inputs.type.value));
    };
    inputs.attribute.onchange = () => {
      const previousType = inputs.type.value;
      if (!typeChosen) inputs.type.value = suggestedType(inputs.attribute.value);
      if (!classChosen || previousType !== inputs.type.value) {
        classChosen = false;
        fillClasses(suggestedClass(inputs.attribute.value, inputs.type.value));
      }
    };
  }
  const trial = inputField(grid, "Test value", "");
  const frame = editor.frame;
  const raw = () =>
    frame && Object.hasOwn(frame, inputs.attribute.value) ? frame[inputs.attribute.value] : undefined;
  const result = text("output", "", "result");
  grid.append(result);
  let timer,
    counter = 0;
  async function preview() {
    const version = ++counter;
    const value = trial.value === "" ? raw() : typed(trial.value);
    if (value === undefined) {
      result.textContent = "Waiting for a value";
      return;
    }
    try {
      const reply = await api("preview", { conversion: inputs.conversion.value, value });
      if (version === counter)
        result.textContent = showValue(value) + " → " + showValue(reply.value) + " " + inputs.unit.value;
    } catch (e) {
      if (version === counter) result.textContent = e.message;
      throw e;
    }
  }
  function update() {
    grid.hidden = !included();
    for (const key of ["attribute", "type"]) inputs[key].required = included();
    clearTimeout(timer);
    if (included()) timer = setTimeout(() => preview().catch(() => {}), 250);
  }
  grid.addEventListener("input", update);
  if (check) check.onchange = update;
  $("#fields").append(box);
  update();
  editor.entries.push({
    included,
    preview,
    read() {
      const data = {};
      for (const [key, input] of Object.entries(inputs)) {
        const v = input.value.trim();
        data[key] = !v ? null : ["onValue", "offValue"].includes(key) ? typed(v) : v;
      }
      return data;
    },
  });
}
function openEditor(frame, index) {
  const device = index === undefined ? null : state.devices[index];
  const lastFrame = device?.state?.frame;
  if (!frame && lastFrame && String(lastFrame.id).toLowerCase() === device.rtl433Id.toLowerCase())
    frame = lastFrame;
  editor = { frame, index, revision: state.revision, entries: [] };
  const form = $("#deviceForm"),
    f = fields(form);
  form.reset();
  form.querySelector(".formError").textContent = "";
  $("#fields").replaceChildren();
  $("#editorTitle").textContent = device
    ? "Edit sensor · " + (device.name || device.model)
    : "Add to whitelist";
  f.model.value = device?.model ?? frame.model;
  f.rtl433Id.value = device?.rtl433Id ?? frame.id;
  f.haId.value = device?.haId ?? frame.id;
  f.haId.readOnly = !!device;
  f.name.value = device?.name || "";
  if (device) device.entities.forEach((entity) => addEntity(entity, true, true));
  const registered = new Set(device?.entities.map((entity) => entity.attribute));
  const available = Object.keys(frame || {}).filter(
    (key) => !["model", "id"].includes(key) && !registered.has(key),
  );
  if (device && available.length) $("#fields").append(text("h3", "Add observed attributes"));
  available.forEach((attribute) => addEntity({ attribute, name: attribute }, false));
  $("#editor").showModal();
}
$("#manual").onclick = () => addEntity({}, true);
submit($("#deviceForm"), async (form) => {
  const selected = editor.entries.filter((entry) => entry.included());
  for (const entry of selected) await entry.preview();
  const data = {
    ...Object.fromEntries(new FormData(form)),
    index: editor.index,
    revision: editor.revision,
    entities: selected.map((entry) => entry.read()),
  };
  await api("device", data);
  $("#editor").close();
  await refresh();
  if (view === "traffic") renderTraffic();
  notice("Sensor saved.");
});

function openReplacement(frame) {
  candidate = { frame, revision: state.revision };
  const form = $("#replaceForm"),
    select = fields(form).target;
  form.querySelector(".formError").textContent = "";
  $("#incoming").textContent = frame.model + " · ID " + frame.id;
  select.replaceChildren(new Option("Select a sensor…", "", true, true));
  for (const groupName of ["Suggested models/ids", "All models/ids"]) {
    const group = document.createElement("optgroup");
    group.label = groupName;
    state.devices.forEach((device, index) => {
      const compatible = device.model.toLowerCase() === String(frame.model).toLowerCase();
      if (!compatible && groupName.startsWith("Suggested")) return;
      const option = new Option(
        device.name +
          " · " +
          device.model +
          " / " +
          device.rtl433Id +
          (compatible ? "" : " — incompatible model"),
        String(index),
      );
      option.disabled = !compatible;
      group.append(option);
    });
    select.append(group);
  }
  $("#replacement").showModal();
}
submit($("#replaceForm"), async (form) => {
  const index = Number(fields(form).target.value),
    device = state.devices[index];
  await api("replace", {
    revision: candidate.revision,
    index,
    model: candidate.frame.model,
    rtl433Id: String(candidate.frame.id),
    haId: device.haId,
  });
  $("#replacement").close();
  await refresh();
  renderTraffic();
  notice("Radio ID replaced.");
});

(async () => {
  try {
    await refresh();
    navigate("sensors");
  } catch (e) {
    navigate("login");
    if (e.message !== "Sign in required") notice(e.message);
  }
  setInterval(async () => {
    if (view === "login" || view === "sensors" || polling) return;
    polling = true;
    try {
      await refresh();
    } catch (e) {
      notice(e.message);
    } finally {
      polling = false;
    }
  }, 2000);
})();

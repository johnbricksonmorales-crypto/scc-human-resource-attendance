// Page data, authentication controls, and active scanner state.
const state = { employees: [], events: [], attendance: [] };
const authForm = document.querySelector("#auth-form");
const authError = document.querySelector("#auth-error");
let toastTimer;
let scannerStream = null;
let scannerFrame = 0;
let scannerLastFrame = 0;
let scannerProcessing = false;
let scannerRequestId = 0;
let googleClientId = "";
let googleConfigLoaded = false;
let googleScriptPromise = null;
let googleInitializedClientId = "";
let calendarMonth = new Date(new Date().getFullYear(), new Date().getMonth(), 1);
let calendarSelection = "";

// API wrappers and small formatting helpers shared by the page.
async function api(path, options = {}) {
  const response = await fetch(path, options);
  if (path === "/api/export.csv") {
    if (!response.ok) throw new Error("Could not export attendance.");
    return response.blob();
  }
  const result = await response.json();
  if (!response.ok) throw new Error(result.error || "Something went wrong.");
  return result;
}

function formOptions(form) {
  return {
    method: "POST",
    headers: { "Content-Type": "application/x-www-form-urlencoded" },
    body: new URLSearchParams(new FormData(form))
  };
}

function escapeHtml(value) {
  return String(value ?? "").replace(/[&<>"']/g, character => ({
    "&": "&amp;", "<": "&lt;", ">": "&gt;", '"': "&quot;", "'": "&#39;"
  })[character]);
}

function initials(name) {
  return String(name).trim().split(/\s+/).slice(0, 2).map(part => part[0] || "").join("");
}

function localDate(date) {
  if (!date) return "—";
  return new Date(`${date}T12:00:00`).toLocaleDateString(undefined, {
    month: "short", day: "numeric", year: "numeric"
  });
}

function dateKey(date) {
  const month = String(date.getMonth() + 1).padStart(2, "0");
  const day = String(date.getDate()).padStart(2, "0");
  return `${date.getFullYear()}-${month}-${day}`;
}

function localTime(time) {
  if (!time) return "—";
  return new Date(time).toLocaleString(undefined, {
    month: "short", day: "numeric", hour: "numeric", minute: "2-digit"
  });
}

// Sign-in, account setup, password visibility, and Google authentication.
function resetPasswordVisibility() {
  document.querySelectorAll("[data-password-toggle]").forEach(button => {
    const input = document.getElementById(button.dataset.passwordToggle);
    const name = input.id === "confirm-password"
      ? "confirmation password"
      : input.id === "bootstrap-key" ? "deployment setup key" : "password";
    input.type = "password";
    button.setAttribute("aria-label", `Show ${name}`);
    button.setAttribute("aria-pressed", "false");
  });
}

function toast(message) {
  const element = document.querySelector("#toast");
  element.textContent = message;
  element.classList.add("visible");
  clearTimeout(toastTimer);
  toastTimer = setTimeout(() => element.classList.remove("visible"), 2800);
}

function setAuthMode(needsSetup, needsTermsAcceptance = false, bootstrapKeyRequired = false) {
  resetPasswordVisibility();
  const mustAcceptTerms = needsSetup || needsTermsAcceptance;
  document.querySelector("#bootstrap-key-wrap").classList.toggle("hidden", !needsSetup || !bootstrapKeyRequired);
  document.querySelector("#bootstrap-key").required = needsSetup && bootstrapKeyRequired;
  document.querySelector("#remember-session").checked = false;
  document.querySelector("#remember-session-wrap").classList.toggle("hidden", needsSetup);
  document.querySelector("#auth-title").textContent = needsSetup
    ? "HUMAN RESOURCE DEVELOPMENT OFFICE"
    : "Welcome back.";
  document.querySelector("#auth-copy").textContent = needsSetup
    ? "Create the office admin account with an email and a strong password."
    : "Sign in to your private HR workspace.";
  document.querySelector("#email-label").textContent = "Admin email";
  document.querySelector("#email").autocomplete = needsSetup ? "email" : "username";
  document.querySelector("#password-label").textContent = needsSetup ? "Create admin password" : "Admin password";
  document.querySelector("#password").autocomplete = needsSetup ? "new-password" : "current-password";
  document.querySelector("#confirm-wrap").classList.toggle("hidden", !needsSetup);
  document.querySelector("#confirm-password").required = needsSetup;
  document.querySelector("#terms-acceptance").classList.toggle("hidden", !mustAcceptTerms);
  document.querySelector("#terms-acceptance input").required = mustAcceptTerms;
  document.querySelector("#auth-submit").innerHTML = needsSetup
    ? "Create admin account <span>→</span>" : "Sign in <span>→</span>";
  document.querySelector("#auth-hint").textContent = needsSetup
    ? bootstrapKeyRequired
      ? "Enter the one-time setup key from your host before creating the first admin account."
      : "Use at least 8 characters, or create the first admin account with Google."
    : needsTermsAcceptance
      ? "Review and accept the current Terms of Service and Privacy Policy before signing in."
      : "Authorized HR administrators only.";
  authForm.dataset.mode = needsSetup ? "bootstrap" : "login";
  document.querySelector("#google-auth").classList.toggle("hidden", !googleClientId);
  document.querySelector("#google-config-note").classList.toggle(
    "hidden",
    !googleConfigLoaded || Boolean(googleClientId)
  );
  document.querySelector("#google-divider-label").textContent = needsSetup
    ? "or sign up with"
    : "or sign in with";
  document.querySelector("#google-auth-hint").textContent = needsSetup
    ? bootstrapKeyRequired
      ? "Enter the deployment setup key above before creating the first admin account with Google."
      : "Create the first admin account with Google, then use Google to sign in."
    : "Use the Google account registered as the admin email.";
}

document.querySelectorAll("[data-password-toggle]").forEach(button => {
  button.addEventListener("click", () => {
    const input = document.getElementById(button.dataset.passwordToggle);
    const visible = input.type === "password";
    const name = input.id === "confirm-password"
      ? "confirmation password"
      : input.id === "bootstrap-key" ? "deployment setup key" : "password";
    input.type = visible ? "text" : "password";
    button.setAttribute("aria-label", `${visible ? "Hide" : "Show"} ${name}`);
    button.setAttribute("aria-pressed", String(visible));
  });
});

// Switch between the public auth view and the protected admin workspace.
function showApp() {
  document.querySelector("#auth").classList.add("hidden");
  document.querySelector("#app").classList.remove("hidden");
  loadData();
}

function showAuth(needsSetup, needsTermsAcceptance = false, bootstrapKeyRequired = false) {
  stopScanner("Scanner closed.");
  document.querySelector("#app").classList.add("hidden");
  document.querySelector("#auth").classList.remove("hidden");
  setAuthMode(needsSetup, needsTermsAcceptance, bootstrapKeyRequired);
  configureGoogleSignIn(needsSetup);
}

async function start() {
  try {
    const session = await api("/api/session");
    googleClientId = session.googleClientId || "";
    googleConfigLoaded = true;
    if (session.authenticated) showApp();
    else showAuth(session.needsSetup, session.needsTermsAcceptance, session.bootstrapKeyRequired);
  } catch (error) {
    showAuth(false);
    authError.textContent = navigator.onLine
      ? "Could not connect to the HR server. Check your connection and try again."
      : "Offline sign-in is unavailable. Sign in while connected, then keep this page open to use QR tools offline.";
  }
}

authForm.addEventListener("submit", async event => {
  event.preventDefault();
  authError.textContent = "";
  const submit = document.querySelector("#auth-submit");
  submit.disabled = true;
  try {
    const endpoint = authForm.dataset.mode === "bootstrap" ? "/api/bootstrap" : "/api/login";
    await api(endpoint, formOptions(authForm));
    authForm.reset();
    showApp();
  } catch (error) {
    authError.textContent = error.message;
  } finally {
    submit.disabled = false;
  }
});

async function handleGoogleCredential(response) {
  authError.textContent = "";
  const termsAccepted = document.querySelector("#terms-acceptance input");
  if (termsAccepted.required && !termsAccepted.checked) {
    authError.textContent = "Review and accept the Terms of Service and Privacy Policy before signing in.";
    return;
  }
  if (!response?.credential) {
    authError.textContent = "Google did not return a sign-in credential. Please try again.";
    return;
  }
  try {
    const isSetup = authForm.dataset.mode === "bootstrap";
    await api(isSetup ? "/api/bootstrap/google" : "/api/login/google", {
      method: "POST",
      headers: { "Content-Type": "application/x-www-form-urlencoded" },
      body: new URLSearchParams({
        credential: response.credential,
        bootstrapKey: document.querySelector("#bootstrap-key").value,
        termsAccepted: termsAccepted.checked ? "true" : "false",
        rememberMe: document.querySelector("#remember-session").checked ? "true" : "false"
      })
    });
    showApp();
  } catch (error) {
    authError.textContent = error.message;
  }
}

function configureGoogleSignIn(needsSetup) {
  if (!googleClientId) return;
  const container = document.querySelector("#google-button");
  const renderButton = () => {
    if (!window.google?.accounts?.id) {
      throw new Error("Google Identity Services did not initialize.");
    }
    if (googleInitializedClientId !== googleClientId) {
      window.google.accounts.id.initialize({
        client_id: googleClientId,
        callback: handleGoogleCredential
      });
      googleInitializedClientId = googleClientId;
    }
    container.replaceChildren();
    window.google.accounts.id.renderButton(container, {
      theme: "outline",
      size: "large",
      text: needsSetup ? "signup_with" : "signin_with",
      shape: "rectangular",
      width: Math.min(320, container.clientWidth || 320)
    });
  };

  if (window.google?.accounts?.id) {
    try {
      renderButton();
    } catch (error) {
      showGoogleSignInError(error);
    }
    return;
  }
  if (!googleScriptPromise) {
    googleScriptPromise = new Promise((resolve, reject) => {
      const script = document.createElement("script");
      script.src = "https://accounts.google.com/gsi/client";
      script.async = true;
      script.defer = true;
      script.onload = resolve;
      script.onerror = () => reject(new Error("Google Identity Services could not be loaded."));
      document.head.appendChild(script);
    });
  }
  googleScriptPromise.then(renderButton).catch(showGoogleSignInError);
}

function showGoogleSignInError(error) {
  console.error("Google sign-in could not be enabled.", error);
  const note = document.querySelector("#google-config-note");
  note.textContent = "Google sign-in could not be loaded. Use your admin email and password.";
  note.classList.remove("hidden");
  document.querySelector("#google-auth").classList.add("hidden");
}

document.querySelector("#logout").addEventListener("click", async () => {
  try {
    await api("/api/logout", { method: "POST", headers: { "Content-Type": "application/x-www-form-urlencoded" }, body: "" });
    showAuth(false);
    toast("You have signed out.");
  } catch (error) {
    toast(error.message);
  }
});

document.querySelectorAll("[data-page]").forEach(button => button.addEventListener("click", () => showPage(button.dataset.page)));

document.querySelector("#open-qr-tools").addEventListener("click", () => {
  document.querySelector("#dashboard-qr-tools").scrollIntoView({ behavior: "smooth" });
});

// Navigation and dashboard rendering from the data loaded from the server.
function showPage(name) {
  if (name !== "dashboard") stopScanner("Scanner closed.");
  document.querySelectorAll(".page").forEach(page => page.classList.toggle("active", page.id === `page-${name}`));
  document.querySelectorAll(".nav-item").forEach(item => item.classList.toggle("active", item.dataset.page === name));
  const label = { dashboard: "DASHBOARD", employees: "EMPLOYEES", events: "EVENTS", attendance: "ATTENDANCE LOG" };
  document.querySelector("#page-crumb").textContent = label[name] || "DASHBOARD";
  if (name === "dashboard") {
    fillEmployeeSelect();
    fillScannerEventSelect();
  }
}

async function loadData() {
  try {
    Object.assign(state, await api("/api/admin/data"));
    renderDashboard();
    renderEmployees();
    renderEvents();
    renderAttendance();
    fillEmployeeSelect();
    fillScannerEventSelect();
  } catch (error) {
    toast(error.message);
    if (error.message.includes("sign-in")) showAuth(false);
  }
}

function renderDashboard() {
  document.querySelector("#stat-employees").textContent = state.employees.length;
  document.querySelector("#stat-events").textContent = state.events.length;
  document.querySelector("#stat-attendance").textContent = state.attendance.length;
  document.querySelector("#stat-open").textContent = state.events.filter(event => event.active === "true").length;
  const recent = state.attendance.slice(0, 5);
  document.querySelector("#recent-attendance").innerHTML = recent.length
    ? `<table><thead><tr><th>EMPLOYEE</th><th>EVENT</th><th>CHECK-IN</th></tr></thead><tbody>${recent.map(attendanceRow).join("")}</tbody></table>`
    : '<div class="empty-state">No check-ins yet. Share an employee QR to get started.</div>';
  const today = dateKey(new Date());
  const events = state.events
    .filter(event => event.date >= today)
    .sort((a, b) => a.date.localeCompare(b.date))
    .slice(0, 4);
  document.querySelector("#event-list").innerHTML = events.length
    ? events.map(event => `<div class="event-row"><div class="event-date"><b>${escapeHtml(new Date(`${event.date}T12:00:00`).getDate())}</b><small>${escapeHtml(new Date(`${event.date}T12:00:00`).toLocaleDateString(undefined, { month: "short" }))}</small></div><div class="event-info"><strong>${escapeHtml(event.name)}</strong><small>${escapeHtml(localDate(event.date))}</small></div><span class="status-dot ${event.active === "true" ? "" : "closed"}" title="${event.active === "true" ? "Open" : "Closed"}"></span></div>`).join("")
    : '<div class="empty-state">No upcoming events. Add one from the event calendar.</div>';
  renderAnalytics();
}

function renderAnalytics() {
  const checkInsByDate = new Map();
  for (const item of state.attendance) {
    const time = new Date(item.time);
    if (Number.isNaN(time.getTime())) continue;
    const key = dateKey(time);
    checkInsByDate.set(key, (checkInsByDate.get(key) || 0) + 1);
  }

  const now = new Date();
  const days = Array.from({ length: 7 }, (_, index) =>
    new Date(now.getFullYear(), now.getMonth(), now.getDate() - 6 + index, 12)
  );
  const dailyCounts = days.map(day => checkInsByDate.get(dateKey(day)) || 0);
  const highestDailyCount = Math.max(0, ...dailyCounts);
  const weeklyTotal = dailyCounts.reduce((sum, count) => sum + count, 0);
  document.querySelector("#analysis-week-count").textContent = weeklyTotal;
  document.querySelector("#analysis-average").textContent = state.events.length
    ? (state.attendance.length / state.events.length).toFixed(1)
    : "—";
  document.querySelector("#attendance-trend").innerHTML = days.map((day, index) => {
    const count = dailyCounts[index];
    const height = highestDailyCount ? Math.max(8, count / highestDailyCount * 100) : 0;
    const label = day.toLocaleDateString(undefined, { weekday: "short" });
    const accessibleLabel = `${day.toLocaleDateString(undefined, {
      weekday: "long", month: "long", day: "numeric"
    })}: ${count} check-in${count === 1 ? "" : "s"}`;
    return `<div class="trend-column" role="img" aria-label="${escapeHtml(accessibleLabel)}"><div class="trend-track"><span class="trend-bar" style="height:${height}%"></span></div><b>${count}</b><small>${escapeHtml(label)}</small></div>`;
  }).join("");

  const eventCounts = new Map(state.events.map(event => [event.id, 0]));
  for (const item of state.attendance) {
    if (eventCounts.has(item.eventId)) {
      eventCounts.set(item.eventId, eventCounts.get(item.eventId) + 1);
    }
  }
  const rankedEvents = state.events
    .map(event => ({ event, count: eventCounts.get(event.id) }))
    .sort((a, b) => b.count - a.count || a.event.name.localeCompare(b.event.name));
  const busiest = rankedEvents[0];
  document.querySelector("#analysis-busiest-event").textContent = busiest && busiest.count
    ? busiest.event.name
    : "No check-ins yet";
  document.querySelector("#analysis-busiest-count").textContent = busiest && busiest.count
    ? `${busiest.count} check-in${busiest.count === 1 ? "" : "s"}`
    : "Record attendance to see a leader";

  const topEvents = rankedEvents.slice(0, 5);
  const maximumEventCount = topEvents.reduce((maximum, item) => Math.max(maximum, item.count), 0);
  document.querySelector("#event-breakdown").innerHTML = topEvents.length
    ? topEvents.map(({ event, count }) => {
      const width = maximumEventCount ? count / maximumEventCount * 100 : 0;
      return `<div class="event-analysis-row"><div class="event-analysis-meta"><span title="${escapeHtml(event.name)}">${escapeHtml(event.name)}</span><b>${count}</b></div><div class="analysis-bar" role="img" aria-label="${escapeHtml(event.name)}: ${count} check-in${count === 1 ? "" : "s"}"><span style="width:${width}%"></span></div></div>`;
    }).join("")
    : '<div class="empty-state">Add an event to start analyzing attendance.</div>';
}

// Render employees, events, attendance tables, and event-calendar dates.
function attendanceRow(item) {
  return `<tr><td><div class="person-cell"><span class="person-avatar">${escapeHtml(initials(item.employeeName))}</span><span>${escapeHtml(item.employeeName)}<span class="sub-cell">${escapeHtml(item.department || "")}</span></span></div></td><td>${escapeHtml(item.eventName)}</td><td>${escapeHtml(localTime(item.time))}</td></tr>`;
}

function renderEmployees(filter = "") {
  const query = filter.toLocaleLowerCase();
  const employees = state.employees.filter(employee =>
    [employee.name, employee.employeeNumber, employee.department].some(value => value.toLocaleLowerCase().includes(query))
  );
  document.querySelector("#employee-count").textContent = `${state.employees.length} employee${state.employees.length === 1 ? "" : "s"} in your directory`;
  document.querySelector("#employee-table").innerHTML = employees.length
    ? `<table><thead><tr><th>EMPLOYEE</th><th>EMPLOYEE NO.</th><th>DEPARTMENT</th><th>QR PASS</th></tr></thead><tbody>${employees.map(employee => `<tr><td><div class="person-cell"><span class="person-avatar">${escapeHtml(initials(employee.name))}</span><span>${escapeHtml(employee.name)}</span></div></td><td>${escapeHtml(employee.employeeNumber)}</td><td>${escapeHtml(employee.department)}</td><td><span class="status-pill status-green">READY</span></td></tr>`).join("")}</tbody></table>`
    : `<div class="empty-state">${query ? "No employees match your search." : "Your directory is empty. Add an employee above."}</div>`;
}

function renderEvents() {
  document.querySelector("#events-grid").innerHTML = state.events.length
    ? state.events.map(event => `<article class="panel event-card"><div class="event-card-top"><h3>${escapeHtml(event.name)}</h3><span class="status-pill ${event.active === "true" ? "status-green" : "status-gray"}">${event.active === "true" ? "OPEN" : "CLOSED"}</span></div><div class="event-card-date">${escapeHtml(localDate(event.date))}</div><button class="text-button" data-toggle-event="${escapeHtml(event.id)}">${event.active === "true" ? "Close attendance" : "Reopen attendance"} →</button></article>`).join("")
    : '<div class="panel empty-state">No events yet. Create your first gathering above.</div>';
  renderCalendar();
  document.querySelectorAll("[data-toggle-event]").forEach(button => button.addEventListener("click", async () => {
    button.disabled = true;
    try {
      await api("/api/events/toggle", { method: "POST", headers: { "Content-Type": "application/x-www-form-urlencoded" }, body: new URLSearchParams({ id: button.dataset.toggleEvent }) });
      await loadData();
      toast("Event attendance settings updated.");
    } catch (error) {
      toast(error.message);
      button.disabled = false;
    }
  }));
}

function renderCalendar() {
  const year = calendarMonth.getFullYear();
  const month = calendarMonth.getMonth();
  const firstDay = new Date(year, month, 1);
  const dayCount = new Date(year, month + 1, 0).getDate();
  const cellCount = Math.ceil((firstDay.getDay() + dayCount) / 7) * 7;
  const today = dateKey(new Date());
  const eventsByDate = new Map();
  for (const event of state.events) {
    const dayEvents = eventsByDate.get(event.date) || [];
    dayEvents.push(event);
    eventsByDate.set(event.date, dayEvents);
  }

  document.querySelector("#calendar-month").textContent = calendarMonth.toLocaleDateString(undefined, {
    month: "long", year: "numeric"
  });
  document.querySelector(".calendar-weekdays").innerHTML = Array.from({ length: 7 }, (_, index) =>
    `<span>${new Date(2023, 0, index + 1).toLocaleDateString(undefined, { weekday: "short" })}</span>`
  ).join("");

  const cells = [];
  for (let index = 0; index < cellCount; index++) {
    const day = index - firstDay.getDay() + 1;
    if (day < 1 || day > dayCount) {
      cells.push('<span class="calendar-blank" aria-hidden="true"></span>');
      continue;
    }

    const date = new Date(year, month, day);
    const key = dateKey(date);
    const dayEvents = eventsByDate.get(key) || [];
    const eventNames = dayEvents.map(event => event.name).join(", ");
    const ariaLabel = `${date.toLocaleDateString(undefined, {
      weekday: "long", month: "long", day: "numeric", year: "numeric"
    })}${dayEvents.length ? `, ${dayEvents.length} event${dayEvents.length === 1 ? "" : "s"}: ${eventNames}` : ", no events"}`;
    const eventItems = dayEvents.slice(0, 2).map(event =>
      `<span class="calendar-event${event.active === "true" ? "" : " calendar-event-closed"}" title="${escapeHtml(event.name)}">${escapeHtml(event.name)}</span>`
    ).join("");
    const moreEvents = dayEvents.length > 2
      ? `<span class="calendar-more">+${dayEvents.length - 2} more</span>`
      : "";
    cells.push(`<button class="calendar-day${key === today ? " calendar-day-today" : ""}${key === calendarSelection ? " calendar-day-selected" : ""}" type="button" data-calendar-date="${key}" aria-label="${escapeHtml(ariaLabel)}" aria-pressed="${key === calendarSelection}"><span class="calendar-day-number">${day}</span>${eventItems}${moreEvents}</button>`);
  }
  document.querySelector("#event-calendar-grid").innerHTML = cells.join("");
}

// Calendar controls and admin forms that create or filter HR records.
document.querySelector("#calendar-prev").addEventListener("click", () => {
  calendarMonth = new Date(calendarMonth.getFullYear(), calendarMonth.getMonth() - 1, 1);
  renderCalendar();
});

document.querySelector("#calendar-next").addEventListener("click", () => {
  calendarMonth = new Date(calendarMonth.getFullYear(), calendarMonth.getMonth() + 1, 1);
  renderCalendar();
});

document.querySelector("#calendar-today").addEventListener("click", () => {
  const now = new Date();
  calendarMonth = new Date(now.getFullYear(), now.getMonth(), 1);
  renderCalendar();
});

document.querySelector("#event-calendar-grid").addEventListener("click", event => {
  const day = event.target.closest("[data-calendar-date]");
  if (!day) return;
  calendarSelection = day.dataset.calendarDate;
  document.querySelector("#event-date").value = calendarSelection;
  document.querySelector("#event-name").focus();
  renderCalendar();
});

function renderAttendance(filter = "") {
  const query = filter.toLocaleLowerCase();
  const rows = state.attendance.filter(item =>
    [item.employeeName, item.employeeNumber, item.department, item.eventName, item.time]
      .some(value => String(value || "").toLocaleLowerCase().includes(query))
  );
  document.querySelector("#attendance-count").textContent = `${state.attendance.length} verified check-in${state.attendance.length === 1 ? "" : "s"}`;
  document.querySelector("#attendance-table").innerHTML = rows.length
    ? `<table><thead><tr><th>EMPLOYEE</th><th>EMPLOYEE NO.</th><th>EVENT</th><th>EVENT DATE</th><th>CHECK-IN TIME</th></tr></thead><tbody>${rows.map(item => `<tr><td><div class="person-cell"><span class="person-avatar">${escapeHtml(initials(item.employeeName))}</span><span>${escapeHtml(item.employeeName)}<span class="sub-cell">${escapeHtml(item.department || "")}</span></span></div></td><td>${escapeHtml(item.employeeNumber || "—")}</td><td>${escapeHtml(item.eventName)}</td><td>${escapeHtml(localDate(item.eventDate))}</td><td>${escapeHtml(localTime(item.time))}</td></tr>`).join("")}</tbody></table>`
    : `<div class="empty-state">${query ? "No attendance matches your search." : "No attendance has been recorded yet."}</div>`;
}

document.querySelector("#employee-form").addEventListener("submit", async event => {
  event.preventDefault();
  const form = event.currentTarget;
  const button = form.querySelector("button");
  button.disabled = true;
  try {
    await api("/api/employees", formOptions(form));
    form.reset();
    await loadData();
    toast("Employee added. Their unique QR is ready in the QR studio.");
  } catch (error) {
    toast(error.message);
  } finally {
    button.disabled = false;
  }
});

document.querySelector("#event-form").addEventListener("submit", async event => {
  event.preventDefault();
  const form = event.currentTarget;
  const button = form.querySelector("button");
  button.disabled = true;
  try {
    await api("/api/events", formOptions(form));
    form.reset();
    await loadData();
    toast("Event created. Attendance is now open.");
  } catch (error) {
    toast(error.message);
  } finally {
    button.disabled = false;
  }
});

document.querySelector("#event-date").addEventListener("change", event => {
  if (!event.target.value) return;
  calendarSelection = event.target.value;
  const selected = new Date(`${calendarSelection}T12:00:00`);
  calendarMonth = new Date(selected.getFullYear(), selected.getMonth(), 1);
  renderCalendar();
});

document.querySelector("#employee-search").addEventListener("input", event => renderEmployees(event.target.value));
document.querySelector("#attendance-search").addEventListener("input", event => renderAttendance(event.target.value));

// Populate employee choices and generate/download private QR passes.
function fillEmployeeSelect() {
  const select = document.querySelector("#qr-employee");
  const current = select.value;
  select.innerHTML = state.employees.length
    ? state.employees.map(employee => `<option value="${escapeHtml(employee.id)}">${escapeHtml(employee.name)} · ${escapeHtml(employee.employeeNumber)}</option>`).join("")
    : '<option value="">Add an employee first</option>';
  select.disabled = state.employees.length === 0;
  if (state.employees.some(employee => employee.id === current)) select.value = current;
  document.querySelector("#qr-form").querySelector("button").disabled = state.employees.length === 0;
}

document.querySelector("#qr-form").addEventListener("submit", event => {
  event.preventDefault();
  const employee = state.employees.find(item => item.id === document.querySelector("#qr-employee").value);
  if (!employee) return;
  const checkinUrl = `${window.location.origin}/checkin.html?token=${encodeURIComponent(employee.token)}`;
  document.querySelector("#qr-canvas").innerHTML = "";
  new QRCode(document.querySelector("#qr-canvas"), {
    text: checkinUrl,
    width: 160,
    height: 160,
    colorDark: "#193b33",
    colorLight: "#ffffff",
    correctLevel: QRCode.CorrectLevel.M
  });
  document.querySelector("#qr-name").textContent = employee.name;
  document.querySelector("#qr-meta").textContent = `${employee.employeeNumber} · ${employee.department}`;
  document.querySelector("#qr-placeholder").classList.add("hidden");
  document.querySelector("#qr-result").classList.remove("hidden");
});

document.querySelector("#qr-download").addEventListener("click", () => {
  const image = document.querySelector("#qr-canvas img");
  const canvas = document.querySelector("#qr-canvas canvas");
  const href = image?.src || canvas?.toDataURL("image/png");
  if (!href) {
    toast("The QR code is still being prepared.");
    return;
  }
  const employee = state.employees.find(item => item.id === document.querySelector("#qr-employee").value);
  const link = document.createElement("a");
  link.href = href;
  link.download = `attendance-qr-${employee.employeeNumber}.png`;
  link.click();
});

// Scan QR data locally, then submit consented attendance to the server.
function fillScannerEventSelect() {
  const select = document.querySelector("#scanner-event");
  const consent = document.querySelector("#scanner-consent");
  const current = select.value;
  const openEvents = state.events.filter(event => event.active === "true");
  select.innerHTML = openEvents.length
    ? openEvents.map(event => `<option value="${escapeHtml(event.id)}">${escapeHtml(event.name)} · ${escapeHtml(localDate(event.date))}</option>`).join("")
    : '<option value="">No open events</option>';
  select.disabled = openEvents.length === 0;
  if (openEvents.some(event => event.id === current)) select.value = current;
  document.querySelector("#scanner-live").disabled = openEvents.length === 0 || !consent.checked || scannerProcessing;
  document.querySelector("#scanner-image").disabled = openEvents.length === 0 || !consent.checked || scannerProcessing;
  document.querySelector(".scanner-file-button").setAttribute(
    "aria-disabled",
    String(openEvents.length === 0 || !consent.checked || scannerProcessing)
  );
}

function stopScanner(message) {
  scannerRequestId++;
  if (scannerFrame) {
    cancelAnimationFrame(scannerFrame);
    scannerFrame = 0;
  }
  if (scannerStream) {
    scannerStream.getTracks().forEach(track => track.stop());
    scannerStream = null;
  }
  const video = document.querySelector("#scanner-video");
  if (video) {
    video.pause();
    video.srcObject = null;
    video.classList.add("hidden");
  }
  const placeholder = document.querySelector("#scanner-placeholder");
  if (placeholder) placeholder.classList.remove("hidden");
  const scanButton = document.querySelector("#scanner-live");
  const eventSelect = document.querySelector("#scanner-event");
  const consent = document.querySelector("#scanner-consent");
  if (scanButton) {
    scanButton.disabled = !state.events.some(event => event.active === "true")
      || !consent.checked || scannerProcessing;
    scanButton.textContent = "Scan QR code";
  }
  if (eventSelect) eventSelect.disabled = scannerProcessing || !state.events.some(event => event.active === "true");
  const imageInput = document.querySelector("#scanner-image");
  if (imageInput) {
    imageInput.disabled = scannerProcessing || !consent.checked
      || !state.events.some(event => event.active === "true");
    document.querySelector(".scanner-file-button").setAttribute("aria-disabled", String(imageInput.disabled));
  }
  if (message) document.querySelector("#scanner-status").textContent = message;
}

async function startScanner() {
  if (!document.querySelector("#scanner-consent").checked) {
    document.querySelector("#scanner-status").textContent = "Confirm attendance consent before scanning.";
    return;
  }
  if (!state.events.some(event => event.id === document.querySelector("#scanner-event").value && event.active === "true")) {
    document.querySelector("#scanner-status").textContent = "Create or reopen an event before scanning attendance.";
    return;
  }
  if (!navigator.mediaDevices?.getUserMedia) {
    document.querySelector("#scanner-status").textContent =
      "Camera access is unavailable here. Use HTTPS or localhost, or choose a QR image instead.";
    return;
  }
  if (typeof jsQR !== "function") {
    document.querySelector("#scanner-status").textContent = "The local QR scanner could not be loaded. Refresh and try again.";
    return;
  }
  document.querySelector("#scanner-live").disabled = true;
  document.querySelector("#scanner-live").textContent = "Scanning…";
  document.querySelector("#scanner-event").disabled = true;
  document.querySelector("#scanner-status").textContent = "Waiting for camera permission…";
  const requestId = ++scannerRequestId;
  try {
    const stream = await navigator.mediaDevices.getUserMedia({
      audio: false,
      video: { facingMode: { ideal: "environment" } }
    });
    if (requestId !== scannerRequestId) {
      stream.getTracks().forEach(track => track.stop());
      return;
    }
    scannerStream = stream;
    const video = document.querySelector("#scanner-video");
    video.srcObject = scannerStream;
    video.classList.remove("hidden");
    document.querySelector("#scanner-placeholder").classList.add("hidden");
    await video.play();
    if (requestId !== scannerRequestId || !scannerStream) return;
    document.querySelector("#scanner-status").textContent = "Camera is ready. Center an employee QR in the preview.";
    scannerLastFrame = 0;
    scannerFrame = requestAnimationFrame(scanVideoFrame);
  } catch (error) {
    if (requestId !== scannerRequestId) return;
    stopScanner();
    const reason = error.name === "NotAllowedError"
      ? "Camera permission was denied. Allow camera access or choose a QR image."
      : error.name === "NotFoundError"
        ? "No camera was found. Choose a QR image instead."
        : "Could not start the camera. Use HTTPS or localhost, check browser permissions, or choose a QR image.";
    document.querySelector("#scanner-status").textContent = reason;
  }
}

function scanVideoFrame(timestamp) {
  if (!scannerStream) return;
  scannerFrame = requestAnimationFrame(scanVideoFrame);
  if (timestamp - scannerLastFrame < 140) return;
  scannerLastFrame = timestamp;

  const video = document.querySelector("#scanner-video");
  if (video.readyState !== HTMLMediaElement.HAVE_ENOUGH_DATA || !video.videoWidth) return;
  const canvas = document.querySelector("#scanner-canvas");
  const scale = Math.min(1, 960 / video.videoWidth);
  canvas.width = Math.round(video.videoWidth * scale);
  canvas.height = Math.round(video.videoHeight * scale);
  const context = canvas.getContext("2d", { willReadFrequently: true });
  if (!context) {
    stopScanner("This browser cannot read camera frames. Choose a QR image instead.");
    return;
  }
  context.drawImage(video, 0, 0, canvas.width, canvas.height);
  const image = context.getImageData(0, 0, canvas.width, canvas.height);
  const decoded = jsQR(image.data, image.width, image.height, { inversionAttempts: "dontInvert" });
  if (decoded) {
    stopScanner("QR detected. Recording attendance…");
    recordScannedQr(decoded.data);
  }
}

async function scanImageFile(file) {
  if (!file) return;
  if (!document.querySelector("#scanner-consent").checked) {
    document.querySelector("#scanner-status").textContent = "Confirm attendance consent before scanning.";
    return;
  }
  if (!file.type.startsWith("image/") || file.size > 12 * 1024 * 1024) {
    document.querySelector("#scanner-status").textContent = "Choose an image file smaller than 12 MB.";
    return;
  }
  if (typeof jsQR !== "function") {
    document.querySelector("#scanner-status").textContent = "The local QR scanner could not be loaded. Refresh and try again.";
    return;
  }
  document.querySelector("#scanner-status").textContent = "Reading QR image on this device…";
  const image = new Image();
  const imageUrl = URL.createObjectURL(file);
  image.onload = () => {
    URL.revokeObjectURL(imageUrl);
    const canvas = document.querySelector("#scanner-canvas");
    const scale = Math.min(1, 1600 / image.naturalWidth, 1600 / image.naturalHeight);
    canvas.width = Math.max(1, Math.round(image.naturalWidth * scale));
    canvas.height = Math.max(1, Math.round(image.naturalHeight * scale));
    const context = canvas.getContext("2d", { willReadFrequently: true });
    if (!context) {
      document.querySelector("#scanner-status").textContent = "This browser cannot read the selected image.";
      return;
    }
    context.drawImage(image, 0, 0, canvas.width, canvas.height);
    const pixels = context.getImageData(0, 0, canvas.width, canvas.height);
    const decoded = jsQR(pixels.data, pixels.width, pixels.height);
    if (decoded) {
      recordScannedQr(decoded.data);
    } else {
      document.querySelector("#scanner-status").textContent = "No readable QR code found. Try a clearer image.";
    }
  };
  image.onerror = () => {
    URL.revokeObjectURL(imageUrl);
    document.querySelector("#scanner-status").textContent = "Could not open that image. Choose a different file.";
  };
  image.src = imageUrl;
}

async function recordScannedQr(value) {
  if (scannerProcessing) return;
  const consent = document.querySelector("#scanner-consent");
  if (!consent.checked) {
    document.querySelector("#scanner-status").textContent = "Confirm attendance consent before scanning.";
    return;
  }
  stopScanner();
  scannerProcessing = true;
  const resultBox = document.querySelector("#scanner-result");
  resultBox.className = "scanner-result hidden";
  document.querySelector("#scanner-live").disabled = true;
  document.querySelector("#scanner-image").disabled = true;
  document.querySelector("#scanner-event").disabled = true;
  document.querySelector("#scanner-status").textContent = "Checking QR and recording attendance…";
  let submittingAttendance = false;
  try {
    const scannedUrl = new URL(value);
    if (scannedUrl.origin !== window.location.origin || scannedUrl.pathname !== "/checkin.html") {
      throw new Error("This QR is not an employee attendance pass for this workspace.");
    }
    const token = scannedUrl.searchParams.get("token") || "";
    if (!/^[A-Za-z0-9_-]{32}$/.test(token)) {
      throw new Error("This employee QR code is invalid.");
    }
    const eventId = document.querySelector("#scanner-event").value;
    if (!eventId) throw new Error("Select an open event before scanning.");
    submittingAttendance = true;
    const controller = new AbortController();
    const timeout = setTimeout(() => controller.abort(), 10000);
    let result;
    try {
      result = await api("/api/checkin", {
        method: "POST",
        headers: { "Content-Type": "application/x-www-form-urlencoded" },
        body: new URLSearchParams({ token, eventId, attendanceConsent: "true" }),
        signal: controller.signal
      });
    } finally {
      clearTimeout(timeout);
    }
    resultBox.textContent = `Attendance confirmed for ${result.employeeName} · ${result.eventName}.`;
    resultBox.classList.remove("hidden");
    resultBox.classList.add("success");
    document.querySelector("#scanner-status").textContent = "Attendance recorded successfully.";
    await loadData();
  } catch (error) {
    const serverUnavailable = submittingAttendance
      && (error instanceof TypeError || error.name === "AbortError" || !navigator.onLine);
    const message = serverUnavailable
      ? "The attendance server is unavailable. No attendance was recorded. Reconnect and scan again."
      : error.message;
    resultBox.textContent = message;
    resultBox.classList.remove("hidden");
    resultBox.classList.add("error");
    document.querySelector("#scanner-status").textContent = message;
  } finally {
    scannerProcessing = false;
    consent.checked = false;
    fillScannerEventSelect();
  }
}

// Update scanner state when consent or network connectivity changes.
document.querySelector("#scanner-consent").addEventListener("change", event => {
  if (!event.currentTarget.checked) stopScanner("Confirm attendance consent before scanning.");
  fillScannerEventSelect();
});

window.addEventListener("offline", () => {
  if (!scannerProcessing) {
    document.querySelector("#scanner-status").textContent =
      "Offline. QR decoding still works here; attendance is not saved until you reconnect and rescan.";
  }
});

window.addEventListener("online", () => {
  const status = document.querySelector("#scanner-status");
  if (!scannerProcessing && status.textContent.startsWith("Offline.")) {
    status.textContent = "Connection restored. Scan again to record attendance.";
  }
});

document.querySelector("#scanner-live").addEventListener("click", startScanner);
document.querySelector("#scanner-image").addEventListener("change", event => {
  scanImageFile(event.currentTarget.files[0]);
  event.currentTarget.value = "";
});

// Progressive-web-app installation prompt and completion feedback.
let installPrompt = null;
const installButton = document.querySelector("#install-app");
window.addEventListener("beforeinstallprompt", event => {
  event.preventDefault();
  installPrompt = event;
  installButton.classList.remove("hidden");
});

installButton.addEventListener("click", async () => {
  if (!installPrompt) return;
  installButton.disabled = true;
  try {
    await installPrompt.prompt();
    const choice = await installPrompt.userChoice;
    if (choice.outcome === "accepted") toast("App installed successfully.");
    installPrompt = null;
    installButton.classList.add("hidden");
  } catch (error) {
    console.error("Could not open the app installation prompt.", error);
    toast("The app installation prompt could not be opened.");
  } finally {
    installButton.disabled = false;
  }
});

window.addEventListener("appinstalled", () => {
  installPrompt = null;
  installButton.classList.add("hidden");
  toast("SCC HUMAN RESOURCE is ready to use as an app.");
});

if ("serviceWorker" in navigator) {
  window.addEventListener("load", () => {
    navigator.serviceWorker.register("/service-worker.js")
      .catch(error => console.error("App support could not be enabled.", error));
  });
}

start();

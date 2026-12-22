// Read the employee token from the QR link and prepare the public check-in form.
const params = new URLSearchParams(window.location.search);
const token = params.get("token") || "";
const eventSelect = document.querySelector("#checkin-event");
const errorNode = document.querySelector("#checkin-error");
const form = document.querySelector("#checkin-form");

// Load currently open events and hide the form when the link or server is invalid.
async function loadEvents() {
  if (!token || token.length > 80) {
    errorNode.textContent = "This check-in link is invalid. Please ask HR for a new QR code.";
    form.hidden = true;
    return;
  }
  try {
    const response = await fetch("/api/events/public");
    const events = await response.json();
    if (!response.ok) throw new Error(events.error || "Could not load events.");
    if (!events.length) {
      errorNode.textContent = "There are no open events right now. Please check with HR.";
      form.hidden = true;
      return;
    }
    eventSelect.innerHTML = events.map(event =>
      `<option value="${escapeHtml(event.id)}">${escapeHtml(event.name)} · ${escapeHtml(event.date)}</option>`
    ).join("");
  } catch (error) {
    errorNode.textContent = error.message;
    form.hidden = true;
  }
}

// Record one consented check-in and show a success or error message.
form.addEventListener("submit", async event => {
  event.preventDefault();
  errorNode.textContent = "";
  const button = document.querySelector("#checkin-submit");
  button.disabled = true;
  try {
    const response = await fetch("/api/checkin", {
      method: "POST",
      headers: { "Content-Type": "application/x-www-form-urlencoded" },
      body: new URLSearchParams({
        token,
        eventId: eventSelect.value,
        attendanceConsent: document.querySelector("#attendance-consent").checked ? "true" : "false"
      })
    });
    const result = await response.json();
    if (!response.ok) throw new Error(result.error || "Could not record attendance.");
    document.querySelector("#checkin-form-wrap").classList.add("hidden");
    document.querySelector("#checkin-success-copy").textContent =
      `${result.employeeName}, your attendance for ${result.eventName} has been recorded.`;
    document.querySelector("#checkin-time").textContent =
      new Date(result.time).toLocaleString();
    document.querySelector("#checkin-success").classList.remove("hidden");
  } catch (error) {
    errorNode.textContent = error.message;
    button.disabled = false;
  }
});

// Escape server-provided event names before inserting them into option markup.
function escapeHtml(value) {
  return String(value).replace(/[&<>"']/g, character => ({
    "&": "&amp;", "<": "&lt;", ">": "&gt;", '"': "&quot;", "'": "&#39;"
  })[character]);
}

loadEvents();

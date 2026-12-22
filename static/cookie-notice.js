// Dismiss the essential-cookie explanation without storing a browser preference.
document.querySelectorAll(".cookie-notice-dismiss").forEach(button => {
  button.addEventListener("click", () => {
    button.closest(".cookie-notice").hidden = true;
  });
});

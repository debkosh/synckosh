const hidden = new WeakMap();
const toggle = (code, button) => {
  const open = hidden.has(code);
  if (open) { code.textContent = hidden.get(code); hidden.delete(code); }
  else { hidden.set(code, code.textContent); code.textContent = code.dataset.secret; }
  button.textContent = open ? "Show" : "Hide";
};
for (const code of document.querySelectorAll("code[data-open]")) toggle(code, code.parentNode.querySelector("[data-show]"));
document.addEventListener("click", async (e) => {
  const b = e.target.closest("button");
  if (!b) return;
  if ("show" in b.dataset) toggle(b.parentNode.querySelector("code"), b);
  if ("copy" in b.dataset) {
    try { await navigator.clipboard.writeText(b.dataset.copy); b.textContent = "Copied"; }
    catch { b.textContent = "Can't copy"; }
    setTimeout(() => { b.textContent = "Copy"; }, 1500);
  }
});
document.addEventListener("submit", (e) => {
  const ask = e.target.dataset.ask;
  if (ask && !confirm(ask)) e.preventDefault();
});

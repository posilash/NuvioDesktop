// Tooltips for the controls page's title attributes. A browser shell draws
// these (WebView2, WebKitGTK through GTK); WPE has no shell, so the page
// shows its own, the way one would: after a pause, near the pointer.
(() => {
  const SHOW_DELAY_MS = 600;
  const CHECK_MS = 200;
  const MARGIN = 8;

  const tip = document.createElement("div");
  tip.setAttribute("role", "tooltip");
  tip.style.cssText = [
    "position: fixed",
    "z-index: 2147483647",
    "pointer-events: none",
    "visibility: hidden",
    "opacity: 0",
    "transition: opacity 120ms ease-out",
    "max-width: 60vw",
    "overflow: hidden",
    "text-overflow: ellipsis",
    "white-space: nowrap",
    "padding: 5px 8px",
    "border-radius: 6px",
    "border: 1px solid rgba(255, 255, 255, 0.08)",
    "background: rgba(24, 24, 24, 0.94)",
    "box-shadow: 0 4px 14px rgba(0, 0, 0, 0.4)",
    "color: #f2f2f2",
    "font-size: 12px",
    "line-height: 1.3",
  ].join(";");

  let target = null;
  let showTimer = 0;
  let checkTimer = 0;
  let pointerX = 0;
  let pointerY = 0;

  const hide = () => {
    clearTimeout(showTimer);
    clearInterval(checkTimer);
    showTimer = 0;
    checkTimer = 0;
    target = null;
    tip.style.opacity = "0";
    tip.style.visibility = "hidden";
  };

  // Hovered and on screen: not hidden, and not faded out with the controls.
  const shown = (element) => {
    if (!element.isConnected || !element.matches(":hover")) return false;
    for (let e = element; e; e = e.parentElement) {
      const style = getComputedStyle(e);
      if (style.display === "none" || style.visibility === "hidden" || Number(style.opacity) === 0) return false;
    }
    return true;
  };

  const text = () => (target?.getAttribute("title") || "").trim();

  const place = () => {
    const box = tip.getBoundingClientRect();
    let left = pointerX + 12;
    let top = pointerY + 20;
    if (left + box.width > innerWidth - MARGIN) left = innerWidth - MARGIN - box.width;
    if (top + box.height > innerHeight - MARGIN) top = pointerY - box.height - 12;
    tip.style.left = `${Math.max(MARGIN, left)}px`;
    tip.style.top = `${Math.max(MARGIN, top)}px`;
  };

  const show = () => {
    if (!target || !shown(target) || !text()) return hide();
    if (!tip.isConnected) document.body.appendChild(tip);
    tip.textContent = text();
    tip.style.visibility = "visible";
    place();
    tip.style.opacity = "1";
    checkTimer = setInterval(() => {
      if (!target || !shown(target) || !text()) return hide();
      // The page relabels buttons as state changes (play, pause).
      if (tip.textContent !== text()) {
        tip.textContent = text();
        place();
      }
    }, CHECK_MS);
  };

  document.addEventListener("mouseover", (event) => {
    const element = event.target instanceof Element ? event.target.closest("[title]") : null;
    if (element === target) return;
    hide();
    if (!element) return;
    target = element;
    pointerX = event.clientX;
    pointerY = event.clientY;
    showTimer = setTimeout(show, SHOW_DELAY_MS);
  }, true);

  document.addEventListener("mousemove", (event) => {
    if (checkTimer) return;
    pointerX = event.clientX;
    pointerY = event.clientY;
  }, true);

  for (const type of ["mousedown", "keydown", "wheel"]) document.addEventListener(type, hide, true);
  document.addEventListener("mouseleave", hide);
  addEventListener("blur", hide);
})();

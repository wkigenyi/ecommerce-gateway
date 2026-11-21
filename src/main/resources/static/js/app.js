// Dashboard behaviour. Loaded as a same-origin script (CSP: script-src 'self'); no inline handlers.
(function () {
  "use strict";

  function meta(name) {
    var el = document.querySelector('meta[name="' + name + '"]');
    return el ? el.getAttribute("content") : null;
  }

  // Spring Security CSRF token on every htmx request.
  document.addEventListener("htmx:configRequest", function (e) {
    var header = meta("_csrf_header");
    var token = meta("_csrf");
    if (header && token) {
      e.detail.headers[header] = token;
    }
  });

  // An expired session redirects htmx requests to the login page: reload the whole page instead of
  // swapping the login form into a table cell.
  document.addEventListener("htmx:beforeSwap", function (e) {
    var url = e.detail.xhr && e.detail.xhr.responseURL;
    if (url && new URL(url).pathname === "/login") {
      e.detail.shouldSwap = false;
      window.location.href = url;
    }
  });

  // Copy-to-clipboard buttons: <button data-copy="element-id">.
  document.addEventListener("click", function (e) {
    var btn = e.target.closest("[data-copy]");
    if (!btn) return;
    var source = document.getElementById(btn.getAttribute("data-copy"));
    if (!source || !navigator.clipboard) return;
    navigator.clipboard.writeText(source.textContent.trim()).then(function () {
      var label = btn.textContent;
      btn.textContent = "Copied";
      setTimeout(function () { btn.textContent = label; }, 1500);
    });
  });

  // Confirmation for plain (non-htmx) forms: <form data-confirm="...">.
  document.addEventListener("submit", function (e) {
    var form = e.target;
    var message = form.getAttribute && form.getAttribute("data-confirm");
    if (message && !window.confirm(message)) {
      e.preventDefault();
    }
  });
})();

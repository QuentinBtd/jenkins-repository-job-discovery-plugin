// While a scan or dry run is queued or running, ask only whether it still is; reload the page once it is done.
(function () {
  function schedule() {
    if (!document.querySelector("[data-rjd-refresh]")) {
      return;
    }
    setTimeout(function () {
      fetch(new URL("running", window.location.href), { credentials: "same-origin" })
        .then(function (r) {
          return r.ok ? r.text() : "true";
        })
        .then(function (running) {
          var active = document.activeElement;
          // do not reload under someone typing a repository name
          if (running.trim() === "false" && !(active && active.tagName === "INPUT" && active.value)) {
            window.location.reload();
          } else {
            schedule();
          }
        })
        .catch(schedule);
    }, 2000);
  }
  if (document.readyState === "loading") {
    document.addEventListener("DOMContentLoaded", schedule);
  } else {
    schedule();
  }
})();

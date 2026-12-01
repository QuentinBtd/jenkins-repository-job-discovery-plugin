// Show each source field only for the providers that use it (.rjd-for[data-providers="a,b"]).
Behaviour.specify("select.rjd-source-type", "rjd-source-type", 0, function (select) {
  function update() {
    var chunk = select.closest(".repeated-chunk");
    var scope = chunk || select.closest("form");
    scope.querySelectorAll(".rjd-for").forEach(function (block) {
      // only this source's own fields, not those of nested repeatable chunks
      if (block.closest(".repeated-chunk") !== chunk) {
        return;
      }
      var providers = block.getAttribute("data-providers").split(",");
      block.style.display = providers.indexOf(select.value) >= 0 ? "" : "none";
    });
  }
  select.addEventListener("change", update);
  // the options are filled asynchronously; re-check once they are loaded
  select.addEventListener("filled", update);
  update();
});

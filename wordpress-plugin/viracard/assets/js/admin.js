(function () {
    var list = document.querySelector("[data-card-list]");
    var template = document.getElementById("vc-card-template");
    var add = document.querySelector("[data-add-card]");
    if (list && template && add) {
        add.addEventListener("click", function () {
            var index = list.querySelectorAll(".vc-card").length;
            var html = template.innerHTML.replace(/__i__/g, String(index));
            var holder = document.createElement("div");
            holder.innerHTML = html.trim();
            if (holder.firstElementChild) list.appendChild(holder.firstElementChild);
        });
        list.addEventListener("click", function (event) {
            var button = event.target.closest("[data-remove-card]");
            if (!button) return;
            var card = button.closest(".vc-card");
            if (card) card.remove();
        });
    }

    document.addEventListener("click", function (event) {
        var button = event.target.closest("[data-copy-target]");
        if (!button) return;
        var source = document.querySelector('[data-copy-source="' + button.getAttribute("data-copy-target") + '"]');
        if (!source) return;
        var value = source.value || "";
        if (navigator.clipboard && window.isSecureContext) {
            navigator.clipboard.writeText(value);
        } else {
            source.removeAttribute("readonly");
            source.select();
            try { document.execCommand("copy"); } catch (error) {}
            source.setAttribute("readonly", "readonly");
        }
        button.textContent = "کپی شد";
    });

    document.querySelectorAll("[data-make-token]").forEach(function (make) {
        make.addEventListener("click", function () {
            var name = make.getAttribute("data-make-token") || "api_token";
            var input = document.querySelector('input[name="' + name + '"]');
            if (!input) return;
            var bytes = new Uint8Array(24);
            if (window.crypto && window.crypto.getRandomValues) {
                window.crypto.getRandomValues(bytes);
            }
            var hex = Array.prototype.map.call(bytes, function (item) {
                return ("0" + item.toString(16)).slice(-2);
            }).join("");
            input.type = "text";
            input.value = hex;
            input.focus();
            input.select();
        });
    });
})();

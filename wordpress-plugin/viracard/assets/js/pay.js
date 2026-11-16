(function () {
    var root = document.querySelector("[data-vc-pay]");
    if (!root) return;

    function copyText(value) {
        if (navigator.clipboard && window.isSecureContext) {
            return navigator.clipboard.writeText(value);
        }
        return new Promise(function (resolve) {
            var area = document.createElement("textarea");
            area.value = value;
            document.body.appendChild(area);
            area.select();
            try { document.execCommand("copy"); } catch (error) {}
            document.body.removeChild(area);
            resolve();
        });
    }

    root.addEventListener("change", function (event) {
        var input = event.target.closest("[data-file]");
        if (!input) return;
        var name = root.querySelector("[data-file-name]");
        if (!name) return;
        name.textContent = input.files && input.files[0] ? input.files[0].name : "فایلی انتخاب نشده";
    });

    root.addEventListener("click", function (event) {
        var button = event.target.closest("[data-copy]");
        if (!button) return;
        var original = button.textContent;
        button.textContent = "کپی شد";
        button.setAttribute("data-copied", "1");
        window.setTimeout(function () { button.textContent = original; }, 1400);
        copyText(button.getAttribute("data-copy") || "");
    });

    var expires = parseInt(root.getAttribute("data-expires") || "0", 10);
    var started = parseInt(root.getAttribute("data-now") || "0", 10);
    var clock = root.querySelector("[data-clock]");
    var bar = root.querySelector("[data-bar]");
    var total = Math.max(1, expires - started);

    function paint() {
        var left = expires - Math.floor(Date.now() / 1000);
        if (left < 0) left = 0;
        var minutes = Math.floor(left / 60);
        var seconds = left % 60;
        var text = String(minutes).padStart(2, "0") + ":" + String(seconds).padStart(2, "0");
        text = text.replace(/[0-9]/g, function (digit) {
            return "۰۱۲۳۴۵۶۷۸۹"[digit];
        });
        if (clock) clock.textContent = text;
        if (bar) bar.style.width = Math.max(0, Math.min(100, (left / total) * 100)) + "%";
    }
    if (clock) {
        paint();
        window.setInterval(paint, 1000);
    }

    var statusUrl = root.getAttribute("data-status") || "";
    var label = root.querySelector("[data-state-label]");
    if (!statusUrl || root.getAttribute("data-state") === "paid") return;
    window.setInterval(function () {
        fetch(statusUrl, { credentials: "same-origin" }).then(function (response) {
            return response.json();
        }).then(function (data) {
            if (!data || !data.ok) return;
            if (label && data.label) label.textContent = "وضعیت: " + data.label;
            if (data.paid && data.redirect) window.location.assign(data.redirect);
        }).catch(function () {});
    }, 5000);
})();

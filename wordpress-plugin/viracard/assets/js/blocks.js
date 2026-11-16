(function () {
    var registry = window.wc && window.wc.wcBlocksRegistry;
    var settingsApi = window.wc && window.wc.wcSettings;
    var element = window.wp && window.wp.element;
    var entities = window.wp && window.wp.htmlEntities;
    if (!registry || !settingsApi || !element) return;
    var settings = settingsApi.getSetting("viracard_data", {});
    var decode = entities && entities.decodeEntities ? entities.decodeEntities : function (value) { return value; };
    var title = decode(settings.title || "کارت به کارت");
    var Content = function () {
        return element.createElement("div", {
            dir: "rtl",
            lang: "fa",
            style: { textAlign: "right", fontFamily: "Vazirmatn, Tahoma, sans-serif", lineHeight: "1.8" }
        }, decode(settings.description || "پرداخت کارت‌به‌کارت. بعد از ثبت سفارش، کارت و مبلغ دقیق نشان داده می‌شود."));
    };
    registry.registerPaymentMethod({
        name: "viracard",
        label: title,
        content: element.createElement(Content, null),
        edit: element.createElement(Content, null),
        canMakePayment: function () { return true; },
        ariaLabel: title,
        supports: { features: settings.supports || ["products"] }
    });
})();

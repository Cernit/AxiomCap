// Only stable rule IDs leave this handler. Field values never become evidence.
const enabled = key => axiom.settings.get(key);
const password = /^(password|passwd|pwd)$/;
const secret = /^(token|idtoken|accesstoken|refreshtoken|authtoken|apikey|clientsecret|secretkey|sessionid|jsessionid|phpsessid|otp|otpcode|verificationcode)$/;
const personal = /^(phone|mobile|phonenumber|email|idcard|idnumber|passport)$/;
const device = /^(imei|imsi|androidid|deviceid|oaid|idfa|advertisingid|latitude|longitude)$/;

function inspect(fields, key, value) {
    if (typeof value !== "string" && typeof value !== "number") return;
    const s = String(value).trim();
    if (!s || /^(?:null|undefined|redacted|\[redacted\]|[*•]+)$/i.test(s)) return;
    const name = key.toLowerCase().replace(/[-_]/g, "");
    if (password.test(name)) fields.password = true;
    if (password.test(name) || secret.test(name)) fields.secret = true;
    if (personal.test(name)) fields.personal = true;
    if (device.test(name)) fields.device = true;
}

function form(text) {
    const fields = {};
    for (const pair of text.split("&", 512)) {
        const pos = pair.indexOf("=");
        if (pos < 1) continue;
        try {
            inspect(fields, decodeURIComponent(pair.slice(0, pos)), decodeURIComponent(pair.slice(pos+1).replace(/\+/g, " ")));
        } catch (_) { /* malformed encoding in one field */ }
    }
    return fields;
}

function header(m, key) {
    const v = m.headers[key];
    return Array.isArray(v) ? v.join(",") : v || "";
}

function body(m) {
    if (!m.body) return {};
    if (/^application\/x-www-form-urlencoded\b/i.test(header(m, "content-type"))) return form(m.body);
    const fields = {};
    if (!/^\s*[[{]/.test(m.body)) return fields;
    try {
        const stack = [JSON.parse(m.body)];
        let budget = 2048;
        while (stack.length && budget > 0) {
            const obj = stack.pop();
            for (const key of Object.keys(obj)) {
                if (--budget < 0) break;
                const value = obj[key];
                if (value && typeof value === "object") stack.push(value);
                else inspect(fields, key, value);
            }
        }
    } catch (_) { /* body isn't a complete readable JSON value */ }
    return fields;
}

axiom.registerPassive("traffic", ctx => {
    const req = ctx.request, res = ctx.response, issues = [];
    const query = form(req.url.includes("?") ? req.url.slice(req.url.indexOf("?")+1) : "");
    const input = body(req), output = res ? body(res) : {};
    if (ctx.scheme === "http") {
        if (req.metadata.present.some(k => k !== "set-cookie")) issues.push("clearAuth");
        if (input.secret) issues.push("clearSecrets");
        if (output.secret) issues.push("clearResponse");
        if (!issues.length && enabled("plain")) issues.push("clearHttp");
    }
    if (query.secret) issues.push("querySecret");
    if (enabled("privacy")) {
        if (query.personal || query.device) issues.push("queryPrivate");
        if (input.device) issues.push("device");
    }
    if (!res) return issues;
    if (ctx.scheme === "https" && [301,302,303,307,308].includes(res.status) &&
        /^\s*http:\/\//i.test(header(res, "location"))) issues.push("downgrade");
    if (output.password) issues.push("password");
    const cache = header(res, "cache-control").toLowerCase().split(",").map(s => s.trim().split("=")[0]);
    if (output.secret && cache.includes("public") && !cache.includes("private") && !cache.includes("no-store"))
        issues.push("publicCache");
    if (enabled("cookies")) {
        const cookies = res.metadata.cookies;
        if (cookies.some(c => !c.secure && c.sameSiteNone)) issues.push("sameSite");
        else if (cookies.some(c => !c.secure)) issues.push("cookiePlain");
        if (cookies.some(c => !c.httpOnly)) issues.push("cookieScript");
    }
    if (enabled("diagnostics") && res.body) {
        const text = res.body.slice(0, 16384);
        if ((text.includes("Traceback (most recent call last)") && /File "[^"\n]{1,256}", line \d+/.test(text)) ||
            (/(?:Exception|Error)\b/.test(text) && /\bat [\w.$]{1,200}\([\w.]{1,100}:\d+\)/.test(text)) ||
            (text.includes("Stack trace:") && /#0 [^\n]{1,256}\.php\(\d+\)/.test(text)))
            issues.push("stackTrace");
    }
    return issues;
});

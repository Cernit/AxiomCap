// The host passes source and the exchange separately. Never evaluate traffic as code.
(function (source, input) {
    "use strict";
    const stringify = JSON.stringify;
    const run = new Function("request", "response", "context", "console", '"use strict";\n' + source);
    if (!input) return "{}"; // Syntax check only.

    function expose(message, readOnly) {
        if (!message) return null;
        const fields = Object.create(null);
        for (const [key, values] of Object.entries(message.headers)) {
            fields[key] = values.length === 1 ? values[0] : values;
            if (readOnly) Object.freeze(values);
        }
        message.headers = readOnly ? Object.freeze(fields) : fields;
        return readOnly ? Object.freeze(message) : Object.seal(message);
    }

    const request = expose(input.request, !!input.response);
    const response = expose(input.response, false);
    const message = response || request;
    let log = "";
    function print(...args) {
        if (!input.preview || log.length >= 4096) return;
        for (const value of args) {
            let text;
            try {
                text = typeof value === "object" ? stringify(value) : String(value);
            } catch {
                text = "[无法序列化]";
            }
            const separator = log && !log.endsWith("\n") ? " " : "";
            log += (separator + String(text)).slice(0, 4096 - log.length);
            if (log.length >= 4096) break;
        }
        log += "\n";
    }
    const console = Object.freeze({log: print, info: print, warn: print, error: print});
    const value = run(request, response, Object.freeze(input.context), console);
    if (value && typeof value.then === "function") throw new TypeError("只支持同步脚本");
    if (value !== undefined) print(value);

    if (response && !Number.isInteger(response.status))
        throw new TypeError("status 必须是整数");
    if (!response && (typeof request.method !== "string" || typeof request.url !== "string"))
        throw new TypeError("method 和 url 必须是字符串");
    if (message.body !== null && typeof message.body !== "string")
        throw new TypeError("body 必须是字符串");
    if (!message.headers || typeof message.headers !== "object" || Array.isArray(message.headers))
        throw new TypeError("headers 必须是对象");
    const fields = Object.create(null);
    for (const [key, field] of Object.entries(message.headers)) {
        const values = Array.isArray(field) ? field : [field];
        if (!values.length) throw new TypeError("请用 delete 删除头部");
        for (const v of values) {
            if (typeof v !== "string") throw new TypeError("头部值须为字符串或字符串数组");
        }
        fields[key] = values;
    }
    message.headers = fields;
    return stringify({Message: message, Log: log.trimEnd()});
})

// This driver receives only the capabilities and data selected by Go. No
// callback into the host, file loader, Android API or module import is exposed.
(function (_, input) {
    "use strict";
    const stringify = JSON.stringify;
    const own = Object.hasOwn;
    const modules = Object.create(null);
    const cache = Object.create(null);
    for (const [path, text] of Object.entries(input.files)) {
        modules[path] = new Function("axiom", "require", "module", "exports", '"use strict";\n' + text);
    }
    if (input.kind === "compile") return "{}";

    const registrations = Object.create(null);
    const settings = input.settings || {};
    const api = {
        settings: Object.freeze({get(key) { return own(settings, key) ? settings[key] : undefined; }})
    };
    const result = Object.create(null);
    function store(key, canWrite) {
        const obj = Object.assign(Object.create(null), input[key]);
        function write(k, value) {
            if (!canWrite) throw new Error("当前阶段不可写入存储");
            if (typeof k !== "string" || !k.length || k.length > 64) throw new Error("无效的存储键");
            if (value === undefined) delete obj[k];
            else obj[k] = value;
            result[key] = obj;
        }
        return Object.freeze({get: k => obj[k], set: write, remove: k => write(k)});
    }
    if (own(input, "storage")) api.storage = store("storage", input.kind === "tools" || input.kind === "analyzers" || input.kind === "inspectors");
    if (own(input, "session")) api.session = store("session", input.kind === "request" || input.kind === "response");

    const names = {
        Inspector: "inspectors", Annotation: "annotations",
        Decoder: "decoders", Encoder: "encoders", Tool: "tools",
        Analyzer: "analyzers", Exporter: "exporters", Request: "request", Response: "response",
        Passive: "passive", Responder: "responders", NetworkProfile: "networkProfiles"
    };
    for (const [name, kind] of Object.entries(names)) {
        const group = registrations[kind] = Object.create(null);
        api["register" + name] = (id, handler) => {
            if (typeof handler !== "function" || typeof id !== "string" || own(group, id) ||
                !input.contributes[kind]?.some(c => c.id === id))
                throw new Error("扩展未声明、重复注册或处理函数无效");
            group[id] = handler;
        };
    }
    Object.freeze(api);
    function load(path) {
        if (typeof path !== "string" || !own(modules, path)) throw new Error("找不到包内模块");
        if (!own(cache, path)) {
            const module = cache[path] = {exports: {}};
            const value = modules[path](api, load, module, module.exports);
            if (value && typeof value.then === "function") throw new TypeError("仅支持同步模块");
        }
        return cache[path].exports;
    }
    load(input.entry);
    for (const [name, group] of Object.entries(input.contributes)) {
        for (const item of group) {
            if (!own(registrations[name], item.id)) throw new Error("未注册扩展 " + name + "/" + item.id);
        }
    }
    if (input.kind === "register") return "{}";

    const ctx = input.ctx;
    const kind = input.kind;
    function prepare(message) {
        if (!message || !message.headers) return;
        const fields = Object.create(null);
        for (const [key, values] of Object.entries(message.headers))
            fields[key] = values.length === 1 ? values[0] : values;
        message.headers = fields;
    }
    const callback = registrations[kind][input.key];
    if (kind === "passive") {
        result.value = ctx.batch.map(row => {
            prepare(row.request);
            prepare(row.response);
            try {
                const issues = callback(row);
                return Array.isArray(issues) ? issues : null;
            } catch (_) {
                return null;
            }
        });
        return stringify(result);
    }
    prepare(ctx.request);
    prepare(ctx.response);
    const message = ctx[kind];
    const value = kind === "networkProfiles" ? callback() :
        kind === "decoders" || kind === "encoders" ? callback(ctx.text, ctx) : callback(ctx);
    if (value && typeof value.then === "function") throw new TypeError("仅支持同步插件");
    if (kind === "request" || kind === "response") {
        const patch = Object.create(null);
        for (const field of ["method", "url", "status", "body", "headers"]) {
            if (own(message, field)) patch[field] = message[field];
        }
        if (own(patch, "headers")) {
            if (!patch.headers || typeof patch.headers !== "object" || Array.isArray(patch.headers))
                throw new TypeError("无效的头部");
            const fields = Object.create(null);
            for (const [key, v] of Object.entries(patch.headers)) {
                const values = Array.isArray(v) ? v : [v];
                if (!values.every(item => typeof item === "string")) throw new TypeError("无效的头部值");
                fields[key] = values;
            }
            patch.headers = fields;
        }
        result.patch = patch;
    } else {
        result.value = value ?? null;
    }
    return stringify(result);
})

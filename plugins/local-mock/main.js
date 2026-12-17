const get = key => axiom.settings.get(key);
const object = v => v && typeof v === "object" && !Array.isArray(v);
function param(url, key) {
    const pos = url.indexOf("?");
    if (pos < 0) return null;
    for (const entry of url.slice(pos+1).split("&")) {
        const [name, ...rest] = entry.split("=");
        if (decodeURIComponent(name.replace(/\+/g," ")) === key)
            return decodeURIComponent(rest.join("=").replace(/\+/g," "));
    }
    return null;
}
function response(step) {
    if (!object(step)) throw Error("每项响应须为 JSON 对象");
    const headers = JSON.parse(get("headers"));
    if (!object(headers) || ("headers" in step && !object(step.headers))) throw Error("响应头须为对象");
    const reply = {
        status:Number(step.status ?? get("status")),
        headers:{...headers,...step.headers},
        delayMs:Number(step.delayMs ?? get("delay")),
        body:"body" in step ? step.body : get("body")
    };
    if (typeof reply.body !== "string") reply.body = JSON.stringify(reply.body);
    if ([204,205,304].includes(reply.status)) reply.body = "";
    if (!Number.isInteger(reply.status) || reply.status < 200 || reply.status > 599 || reply.status === 206)
        throw Error("状态码应为 200 至 599，暂不支持 206");
    if (!Number.isInteger(reply.delayMs) || reply.delayMs < 0 || reply.delayMs > 30000)
        throw Error("延迟应为 0 至 30000 毫秒的整数");
    return reply;
}
const mode = get("mode");
let steps, cases;
if (mode.startsWith("按顺序")) {
    const list = JSON.parse(get("steps"));
    if (!Array.isArray(list) || !list.length || list.length>64) throw Error("请填入 1 至 64 项响应");
    steps = list.map(response);
} else if (mode === "按查询参数") {
    cases = JSON.parse(get("cases"));
    if (!object(cases) || !get("key")) throw Error("请填写参数名和参数值对应的响应");
    Object.values(cases).forEach(response);
}
const fallback = response({});
axiom.registerResponder("local", ctx => {
    if (steps) {
        const n = ctx.sequence-1;
        return steps[mode.endsWith("循环") ? n%steps.length : Math.min(n,steps.length-1)];
    }
    if (cases) {
        const value = param(ctx.request.url, get("key"));
        if (value !== null && Object.hasOwn(cases,value)) return response(cases[value]);
    }
    return fallback;
});

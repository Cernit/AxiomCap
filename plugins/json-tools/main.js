const indent = Number(axiom.settings.get("indent"));
axiom.registerDecoder("unwrap", text => {
    if (text === null) throw Error();
    let value = JSON.parse(text);
    for (let i = 0; i < 8 && typeof value === "string"; i++) {
        try { value = JSON.parse(value); } catch { break; }
    }
    return JSON.stringify(value, null, indent);
});
axiom.registerEncoder("sort", text => {
    if (text === null) throw Error();
    return JSON.stringify(JSON.parse(text), (_, value) => {
        if (!value || Array.isArray(value) || typeof value !== "object") return value;
        return Object.fromEntries(Object.keys(value).sort().map(k => [k, value[k]]));
    }, indent);
});
axiom.registerTool("extract", ctx => {
    let value;
    try { value = JSON.parse(ctx.params.data); } catch {
        return {sections:[{warning:"请检查 JSON 文本。"}]};
    }
    const path = ctx.params.path.trim() || axiom.storage.get("path") || "items.0.name";
    for (const key of path.split(".")) {
        if (value === null || !Object.hasOwn(value, key))
            return {sections:[{warning:"找不到字段 " + path}]};
        value = value[key];
    }
    axiom.storage.set("path", path);
    return {sections:[{title:path, json:value}]};
});

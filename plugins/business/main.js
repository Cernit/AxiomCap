function read(ctx) {
    let data;
    try { data = JSON.parse(ctx.response?.body); } catch { return null; }
    const field = axiom.settings.get("field");
    if (!data || !Object.hasOwn(data, field)) return null;
    const code = data[field];
    if (typeof code !== "number" && typeof code !== "string") return null;
    return {
        code: String(code),
        success: String(code) === axiom.settings.get("success"),
        message: String(data.message ?? data.msg ?? "")
    };
}
axiom.registerAnnotation("status", ctx => {
    const result = read(ctx);
    if (!result || result.success && !axiom.settings.get("showOK")) return null;
    return result.success ? {text:"业务成功", color:"green"} :
        {text:("业务异常 " + result.code.slice(0, 20)).trim(), color:"red"};
});
axiom.registerInspector("detail", ctx => {
    const result = read(ctx);
    if (!result) return null;
    return {sections:[{
        title: result.success ? "业务成功" : "业务异常",
        rows: [["HTTP", String(ctx.status)], ["业务状态码", result.code]],
        text: result.message
    }]};
});
